package dev.pinch.app.data

import android.content.Context
import android.content.SharedPreferences
import dev.pinch.app.Accounts
import dev.pinch.app.Alerts
import dev.pinch.app.Settings
import dev.pinch.app.auth.ClaudeAuth
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Fetches usage and remembers the last good numbers, per account. Only non-secret data lives
 * here (percentages, reset times, status text) in app-private storage. The service status is
 * one for everyone.
 */
object UsageRepo {

    private const val USAGE_URL = "https://api.anthropic.com/api/oauth/usage"
    private const val PROFILE_URL = "https://api.anthropic.com/api/oauth/profile"
    private const val STATUS_URL = "https://status.claude.com/api/v2/summary.json"
    private const val PREFS = "usage_cache"
    private const val STATUS_WAIT_MS = 300L
    private const val USAGE_WAIT_MS = 30_000L
    /** A plan changes rarely: ask twice a day, or sooner again after an attempt that failed. */
    private const val PLAN_EVERY_MS = 12 * 3_600_000L
    private const val PLAN_RETRY_MS = 3_600_000L
    /** Only the very first time do the numbers wait for the plan's name. */
    private const val PLAN_WAIT_MS = 1_500L

    data class State(
        val usage: Usage?,
        /** null, or "auth_error" / "offline" / "rate_limited" / "http_nnn" from the last attempt. */
        val error: String?,
        val status: ServiceStatus?,
        /** The 5-hour window just reset: Clawd celebrates. */
        val justReset: Boolean = false
    )

    data class ServiceStatus(val indicator: String, val description: String)

    /** The last numbers of [account], settled to now: a window whose reset time has passed shows as reset. */
    fun cached(context: Context, account: String): State = raw(context, account).let { it.copy(usage = it.usage?.settled()) }

    /** Every account's last numbers. */
    fun cachedAll(context: Context): Map<String, State> = Accounts.list(context).associateWith { cached(context, it) }

    /** The last numbers exactly as fetched. */
    private fun raw(context: Context, account: String): State {
        val p = prefs(context, account)
        // The plan is kept apart from the numbers. Up to 1.5 it was guessed and stored with them;
        // that guess called Pro with extra usage "Max", so it is not shown any more.
        val usage = p.getString("usage", null)?.let { Usage.fromCache(it) }?.copy(plan = p.getString("plan", "") ?: "")
        return State(usage, p.getString("error", null), status(context))
    }

    private fun status(context: Context): ServiceStatus? {
        val p = prefs(context, Accounts.FIRST)
        return p.getString("status_indicator", null)?.let { ServiceStatus(it, p.getString("status_desc", "") ?: "") }
    }

    private fun saveStatus(context: Context, s: ServiceStatus) =
        prefs(context, Accounts.FIRST).edit().putString("status_indicator", s.indicator).putString("status_desc", s.description).apply()

    /** Stores numbers as if just fetched; used by the debug demo hook. */
    fun store(context: Context, account: String, usage: Usage, status: ServiceStatus?, error: String? = null) {
        prefs(context, account).edit().putString("usage", usage.toJson()).putString("plan", usage.plan).putString("error", error).apply()
        status?.let { saveStatus(context, it) }
    }

    /** Fetches one account (and the status page). */
    fun refresh(context: Context, account: String): State = refreshAll(context, listOf(account)).getValue(account)

    /**
     * Fetches every account side by side, and the status page once, so switching accounts on
     * the widget always shows numbers as fresh as the last refresh.
     * @param waitMs how long to wait for the numbers before calling an account "offline" (its
     *   fetch goes on in the background and still saves what it gets).
     */
    fun refreshAll(
        context: Context,
        accounts: List<String> = Accounts.list(context),
        waitMs: Long = USAGE_WAIT_MS
    ): Map<String, State> {
        if (Settings.demo(context)) return accounts.associateWith { demoFetch(context, it) }
        val before = status(context)
        // The status page must not hold up the numbers: a slow one shows from the next redraw on.
        val statusTask = FutureTask { fetchStatus()?.also { saveStatus(context, it) } }.also { Thread(it).start() }
        val tasks = accounts.associateWith { a -> FutureTask { refreshOne(context, a) }.also { Thread(it).start() } }
        val results = tasks.mapValues { (a, t) ->
            try {
                t.get(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                raw(context, a).let { it.copy(usage = it.usage?.settled(), error = "offline") }
            }
        }
        val status = try {
            statusTask.get(STATUS_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        }
        val shown = status ?: before
        return results.mapValues { it.value.copy(status = shown) }
    }

    /** Debug builds with made-up numbers: a refresh is a short wait and one more percent. */
    private fun demoFetch(context: Context, account: String): State {
        Thread.sleep(300)
        val now = cached(context, account)
        val u = now.usage ?: return now
        val s = u.session
        val next = u.copy(session = s?.copy(percent = (s.percent + 1).coerceAtMost(100)), fetchedAt = System.currentTimeMillis())
        store(context, account, next, null)
        return now.copy(usage = next, error = null)
    }

    private val locks = ConcurrentHashMap<String, Any>()

    private fun refreshOne(context: Context, account: String): State = synchronized(locks.getOrPut(account) { Any() }) {
        val before = raw(context, account)
        val result = fetchUsage(context, account)
        val p = prefs(context, account).edit()
        if (result.second != null) {
            p.putString("error", result.second).apply()
            return before.copy(usage = before.usage?.settled(), error = result.second)
        }
        val usage = result.first!!
        p.putString("usage", usage.toJson()).remove("error").apply()
        History.record(context, account, usage)
        try {
            Alerts.check(context, account, usage.settled(), reset(before.usage?.session, usage.session))
        } catch (_: Exception) {
            // A notification that fails must never cost the numbers.
        }

        // Same rule as Clawd: the reset time moved forward and the percent dropped. The week
        // resetting counts too: after a maxed-out week that is the bigger relief.
        val justReset = reset(before.usage?.session, usage.session) || reset(before.usage?.weekly, usage.weekly)
        return State(usage.settled(), null, null, justReset = justReset)
    }

    private fun reset(old: Limit?, new: Limit?) = old?.resetsAt != null && new != null &&
        !sameWindow(old.resetsAt, new.resetsAt) && (new.resetsAt == null || new.resetsAt > old.resetsAt) && new.percent < old.percent

    /** Forgets an account's numbers (it was removed). The shared status stays. */
    fun clear(context: Context, account: String) = prefs(context, account).edit().remove("usage").remove("error")
        .remove("plan").remove("plan_next").commit()

    /** After a sign-in, which may be to another Claude account: ask for the plan afresh. */
    fun forgetPlan(context: Context, account: String) = prefs(context, account).edit().remove("plan").remove("plan_next").commit()

    /**
     * Asks for the plan's name when it is time to, beside the numbers so it costs them nothing.
     * Of the whole profile only that name is kept.
     */
    private fun askPlan(context: Context, account: String, token: String): FutureTask<Unit>? {
        val p = prefs(context, account)
        val now = System.currentTimeMillis()
        // Further off than ever set: the phone's clock was turned back.
        if (p.getLong("plan_next", 0) - now in 1..PLAN_EVERY_MS) return null
        return FutureTask {
            val r = Http.get(PROFILE_URL, headers(token))
            val name = try {
                if (r.code == 200 && r.body != null) Plan.nameFrom(JSONObject(r.body)) else null
            } catch (_: Exception) {
                null
            }
            val edit = p.edit().putLong("plan_next", now + if (name == null) PLAN_RETRY_MS else PLAN_EVERY_MS)
            // An attempt that failed leaves the name from before.
            if (name != null) edit.putString("plan", name)
            edit.apply()
        }.also { Thread(it).start() }
    }

    /**
     * Told whenever stored numbers change (a refresh from the widget or the background), for
     * any account. Keep a reference: it is held weakly.
     */
    fun listen(context: Context, l: SharedPreferences.OnSharedPreferenceChangeListener) =
        allPrefs(context).forEach { it.registerOnSharedPreferenceChangeListener(l) }

    fun unlisten(context: Context, l: SharedPreferences.OnSharedPreferenceChangeListener) =
        allPrefs(context).forEach { it.unregisterOnSharedPreferenceChangeListener(l) }

    private fun allPrefs(context: Context) = listOf("a1", "a2", "a3").map { prefs(context, it) }

    private fun fetchUsage(context: Context, account: String): Pair<Usage?, String?> {
        val token = ClaudeAuth.accessToken(context, account)
            ?: return null to (ClaudeAuth.lastError(account) ?: "auth_error")
        var plan = askPlan(context, account, token)
        var r = callUsage(token)
        if (r.code == 401 || r.code == 403) {
            val fresh = ClaudeAuth.refresh(context, account, force = true)
                ?: return null to (ClaudeAuth.lastError(account) ?: "auth_error")
            // The old token got no plan either.
            if (plan != null) {
                await(plan)
                prefs(context, account).edit().remove("plan_next").apply()
                plan = askPlan(context, account, fresh)
            }
            r = callUsage(fresh)
        }
        return when {
            r.code == 200 && r.body != null -> try {
                val p = prefs(context, account)
                if (plan != null && !p.contains("plan")) await(plan)
                val u = Usage.parse(JSONObject(r.body), p.getString("plan", "") ?: "")
                // A 200 with none of the fields we know means Anthropic reshaped the endpoint:
                // say so plainly instead of showing old numbers as if nothing happened.
                if (u.session == null && u.weekly == null && u.models.isEmpty()) null to "format_changed" else u to null
            } catch (_: Exception) {
                null to "format_changed"
            }
            r.code == -1 -> null to "offline"
            r.code == 401 || r.code == 403 -> null to "auth_error"
            r.code == 429 || r.body?.contains("rate_limit_error") == true -> null to "rate_limited"
            else -> null to "http_${r.code}"
        }
    }

    private fun callUsage(token: String) = Http.get(USAGE_URL, headers(token))

    private fun headers(token: String) = mapOf("Authorization" to "Bearer $token", "anthropic-beta" to "oauth-2025-04-20")

    private fun await(plan: FutureTask<Unit>) {
        try {
            plan.get(PLAN_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Slow: the name shows from the next redraw on.
        }
    }

    private fun fetchStatus(): ServiceStatus? {
        val r = Http.get(STATUS_URL)
        if (r.code != 200 || r.body == null) return null
        return try {
            val s = JSONObject(r.body).getJSONObject("status")
            ServiceStatus(s.optString("indicator", "none"), s.optString("description", ""))
        } catch (_: Exception) {
            null
        }
    }

    /** The first account keeps the file from before there were several. */
    private fun prefs(context: Context, account: String) = context.applicationContext.getSharedPreferences(
        if (account == Accounts.FIRST) PREFS else "${PREFS}_$account", Context.MODE_PRIVATE
    )
}
