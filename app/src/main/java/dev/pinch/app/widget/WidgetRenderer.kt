package dev.pinch.app.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.SizeF
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.RemoteViews
import dev.pinch.app.Accounts
import dev.pinch.app.R
import dev.pinch.app.Settings
import dev.pinch.app.art.Clawd
import dev.pinch.app.art.Frame
import dev.pinch.app.art.Pix
import dev.pinch.app.art.Scenes
import dev.pinch.app.art.Skin
import dev.pinch.app.art.Stage
import dev.pinch.app.art.Theme
import dev.pinch.app.art.Themes
import dev.pinch.app.data.Level
import dev.pinch.app.data.Limit
import dev.pinch.app.data.UsageRepo
import dev.pinch.app.ui.MainActivity
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.stream.IntStream
import kotlin.math.ceil

/**
 * Builds the widget's RemoteViews. Home screen widgets cannot run animation code, so every
 * moving thing is a ViewFlipper of pre-drawn frames that the launcher flips on its own:
 * Clawd (120 ms frames), the scene overlay and the hearts.
 */
object WidgetRenderer {

    /** dp per logical pixel of Clawd and the scenes. */
    private const val DP_PER_PX = 2
    private const val CRAB_SCALE = 4
    private const val LEFT_COLUMN_DP = 76
    private const val SIDE_PADDING_DP = 28

    class Look(val theme: Theme, val skin: Skin)

    fun look(context: Context, account: String): Look {
        val theme = Settings.theme(context, account)
        return Look(theme, Settings.skin(context, account, theme))
    }

    /**
     * Which account a widget shows, among how many. With one account none of it shows and the
     * widget looks as it always did.
     * @param widgetId the widget, for its "next account" tap; -1 for the in-app preview.
     * @param signedOut positions of accounts that need signing in again, for their dots.
     */
    class Page(val account: String, val name: String, val index: Int, val count: Int, val signedOut: Set<Int>, val widgetId: Int) {
        val multi get() = count > 1

        companion object {
            fun of(context: Context, account: String, widgetId: Int): Page {
                val ids = Accounts.list(context)
                val out = ids.indices.filter { UsageRepo.cached(context, ids[it]).error == "auth_error" }.toSet()
                return Page(account, Accounts.label(context, account), ids.indexOf(account).coerceAtLeast(0), ids.size, out, widgetId)
            }
        }
    }

    /**
     * The widget's shapes. On Android 12+ the launcher is handed all of them and shows the one
     * closest to the widget's real size that fits, so every size from 1x1 to 5x5 gets a layout
     * made for it, and a launcher that briefly reports a small size gets a proper small widget
     * instead of a big one with its rows cut off. The percent and the reset time are in all of them.
     */
    private enum class Kind { MINI, STRIP, NARROW, WIDE }

    private class Variant(val kind: Kind, val w: Int, val h: Int)

    private val VARIANTS = listOf(
        Variant(Kind.MINI, 40, 40),       // 1x1: percent, bar, reset time
        Variant(Kind.MINI, 40, 110),      // 1x2: and the week
        Variant(Kind.STRIP, 110, 40),     // 2x1: one row, everything side by side
        Variant(Kind.STRIP, 200, 40),     // 3x1 to 5x1: the same with room for words
        Variant(Kind.NARROW, 110, 110),   // 2x2
        Variant(Kind.NARROW, 110, 200),   // 2x3 and taller: header, hearts, week reset
        Variant(Kind.WIDE, 200, 110),     // 3 wide and up: the crab's stage
        Variant(Kind.WIDE, 200, 130),
        Variant(Kind.WIDE, 200, 165),
        Variant(Kind.WIDE, 200, 195),
        Variant(Kind.WIDE, 200, 225)
    )

    /** Android's own rule: the variant closest to the size among those that fit, else the smallest. */
    private fun pick(w: Int, h: Int): Variant =
        VARIANTS.filter { it.w <= w && it.h <= h }.minByOrNull { (w - it.w) * (w - it.w) + (h - it.h) * (h - it.h) }
            ?: VARIANTS.first()

    /**
     * What a tap on refresh is told, in place of the reset time for a moment. Without it a refresh
     * that brought the same numbers looked like a button that does nothing.
     */
    enum class Note(val long: Int, val short: Int, val color: Int) {
        WAIT(R.string.note_wait, R.string.note_wait_short, 0),
        DONE(R.string.note_done, R.string.note_done_short, Themes.OK),
        OFFLINE(R.string.note_offline, R.string.note_offline_short, Themes.WARN),
        BUSY(R.string.note_busy, R.string.note_busy_short, Themes.WARN),
        TRYING(R.string.note_trying, R.string.note_trying_short, Themes.WARN),
        FAILED(R.string.note_failed, R.string.note_failed_short, Themes.WARN)
    }

    /**
     * The variants to hand over for a widget the launcher shows at [sizes] (upright, sideways).
     * The small ones are always there and cost nothing. Each wide one carries the whole crab
     * loop, 120 frames to unpack, so only those in use go along; a resize redraws anyway.
     */
    private fun variantsFor(sizes: List<SizeF>): List<Variant> {
        if (sizes.isEmpty()) return VARIANTS
        val used = sizes.map { pick(ceil(it.width).toInt(), ceil(it.height).toInt()) }
        return VARIANTS.filter { it.kind != Kind.WIDE || it in used }
    }

    /** Pictures shared by every size variant, drawn once (the launcher stores each only once). */
    private class Art(val stage: List<Bitmap>, val flipMs: Int, val hearts: List<Bitmap>)

    /**
     * @param act a one-shot animation to play instead of the mood loop (a tap, a celebration).
     */
    fun build(
        context: Context,
        state: UsageRepo.State,
        signedIn: Boolean,
        widthDp: Int,
        heightDp: Int,
        act: List<Frame>? = null,
        look: Look,
        /** False for the in-app preview, which has a fixed size and wants that one layout. */
        responsive: Boolean = true,
        page: Page,
        /** The sizes the launcher shows the widget at, when it says (Android 12+). */
        sizes: List<SizeF> = emptyList(),
        note: Note? = null,
        /**
         * Words and numbers only: the crab and the hearts are not mentioned at all, so on a widget
         * already on screen they just carry on. A few kilobytes instead of ten megabytes, for an
         * instant answer to a tap. A full redraw has to follow, as the launcher keeps the last one.
         */
        light: Boolean = false
    ): RemoteViews {
        val variants = variants(widthDp, heightDp, sizes, responsive)
        val art = if (light) null else art(context, state, signedIn, widthDp, act, look, variants)
        if (responsive && Build.VERSION.SDK_INT >= 31) {
            return RemoteViews(variants.associate { k ->
                SizeF(k.w.toFloat(), k.h.toFloat()) to one(context, state, signedIn, k, look, art, page, note)
            })
        }
        return one(context, state, signedIn, variants.single(), look, art, page, note)
    }

    private fun variants(widthDp: Int, heightDp: Int, sizes: List<SizeF>, responsive: Boolean = true): List<Variant> =
        if (responsive && Build.VERSION.SDK_INT >= 31) variantsFor(sizes) else listOf(pick(widthDp, heightDp))

    /** Draws the crab's loop ahead of time, so the full redraw that needs it is ready at once. */
    fun prepare(context: Context, state: UsageRepo.State, signedIn: Boolean, widthDp: Int, heightDp: Int, sizes: List<SizeF>, look: Look) {
        art(context, state, signedIn, widthDp, null, look, variants(widthDp, heightDp, sizes))
    }

    private fun art(
        context: Context, state: UsageRepo.State, signedIn: Boolean, widthDp: Int, act: List<Frame>?, look: Look,
        variants: List<Variant>
    ): Art {
        val theme = look.theme
        val usage = state.usage
        val session = usage?.session
        val authProblem = !signedIn || state.error == "auth_error"
        val halves = if (authProblem) null else usage?.heartHalves
        val hearts = when {
            halves == null -> emptyList()
            // Last bit of health: the hearts beat.
            halves in 1..2 -> hearts(halves, 1f).let { still -> listOf(still, hearts(halves, 0.6f)) + List(5) { still } }
            else -> listOf(hearts(halves, 1f))
        }

        // Too small for the crab in every shape it takes: nothing to draw.
        if (variants.none { it.kind == Kind.WIDE }) return Art(emptyList(), 0, hearts)

        // The stage: one seamless loop of composed frames (scene + moving things + crab).
        // The stage spans the full width, under the big number too, so Clawd can roam all of it.
        val stageDp = (widthDp - SIDE_PADDING_DP).coerceAtLeast(80 + LEFT_COLUMN_DP)
        val stageW = stageDp / DP_PER_PX
        val hour = LocalDateTime.now().hour
        val mood = moodOf(state, signedIn)
        val home = Stage.home(stageW, if (authProblem) null else session?.percent, from = LEFT_COLUMN_DP / DP_PER_PX)
        val dm = context.resources.displayMetrics
        // Drawing the loop is the slow part of a redraw. A refresh that changed only text (or
        // nothing) reuses the last loop, so its numbers show at once. One-shot acts are not kept.
        val key = "${theme.id}|${look.skin.id}|$stageW|$hour|$mood|$halves|$home|${dm.widthPixels}x${dm.heightPixels}"
        if (act == null) synchronized(lastArt) { lastArt[key] }?.let { return it }
        val beats = if (act != null) Stage.act(act, home, stageW) else Stage.loop(mood, halves ?: 6, home, stageW, look.skin.id)
        // The launcher caps a widget's bitmaps at about 1.5 screens of pixels: pick the
        // sharpest scale that keeps the loop inside 70% of that, else skip every other frame.
        val budget = dm.widthPixels.toLong() * dm.heightPixels * 4 * 3 / 2 * 7 / 10
        fun cost(scale: Int, frames: Int) = stageW.toLong() * scale * Scenes.H * scale * 2 * frames
        val scale = (4 downTo 2).firstOrNull { cost(it, beats.size) <= budget } ?: 2
        val stride = if (cost(scale, beats.size) <= budget) 1 else 2
        val bg = Scenes.background(theme.scene, stageW, hour)
        // The frames do not depend on each other: draw them on every core at once.
        val frames = arrayOfNulls<Bitmap>((beats.size + stride - 1) / stride)
        IntStream.range(0, frames.size).parallel().forEach { i ->
            val t = i * stride
            frames[i] = Stage.compose(bg, theme.scene, hour, t, beats.size, beats[t], look.skin).toBitmap565(scale)
        }
        return Art(frames.map { it!! }, (Stage.FRAME_MS * stride).toInt(), hearts).also { if (act == null) synchronized(lastArt) { lastArt[key] = it } }
    }

    /**
     * The last mood loops drawn, by what they were drawn from: two, so two widgets on different
     * accounts do not redraw each other's loop on every refresh. Loops are big; two is the cap.
     */
    private val lastArt = object : LinkedHashMap<String, Art>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Art>?) = size > 2
    }

    private fun one(
        context: Context, state: UsageRepo.State, signedIn: Boolean, k: Variant, look: Look, art: Art?,
        page: Page, note: Note?
    ): RemoteViews {
        val theme = look.theme
        val v = RemoteViews(
            context.packageName,
            when (k.kind) {
                Kind.MINI, Kind.NARROW -> R.layout.widget_compact
                Kind.STRIP -> R.layout.widget_strip
                Kind.WIDE -> R.layout.widget
            }
        )
        // Everything but the full layout is short of width: notes there are the short ones.
        val small = k.kind != Kind.WIDE
        val nudge = note == Note.WAIT
        val tiny = k.kind == Kind.MINI || (k.kind == Kind.STRIP && k.w < 200)
        val usage = state.usage
        val session = usage?.session
        val week = usage?.weekly
        val authProblem = !signedIn || state.error == "auth_error"
        // Signed out of Claude but with numbers from before: they stay, greyed, so the page
        // still says something while it asks to sign in again.
        val stale = signedIn && authProblem && usage != null
        val numbers = !authProblem || stale
        // The week is used up: that, not the session, is what says whether Claude can be used.
        val blocked = !authProblem && usage?.weekMaxed == true

        // ---- colours (a view a layout does not have is skipped by the launcher)
        v.setInt(R.id.bg, "setColorFilter", theme.bg)
        val pattern = patternRes(theme.id)
        if (pattern != 0) {
            v.setImageViewResource(R.id.pattern, pattern)
            v.setViewVisibility(R.id.pattern, View.VISIBLE)
        } else v.setViewVisibility(R.id.pattern, View.GONE)
        for (id in intArrayOf(R.id.title, R.id.week_label, R.id.model_label)) v.setTextColor(id, theme.muted.brighter())
        for (id in intArrayOf(R.id.plan, R.id.left_text, R.id.session_label, R.id.week_reset)) v.setTextColor(id, theme.muted)
        for (id in intArrayOf(R.id.pct, R.id.week_pct)) v.setTextColor(id, theme.textHi)
        for (id in intArrayOf(R.id.session_reset, R.id.session_note, R.id.model_value, R.id.status)) v.setTextColor(id, theme.text)
        v.setTextColor(R.id.updated, theme.faint.brighter())
        v.setInt(R.id.refresh, "setColorFilter", theme.muted)
        v.setViewVisibility(R.id.refresh, if (nudge) View.GONE else View.VISIBLE)
        v.setViewVisibility(R.id.refresh_nudge, if (nudge) View.VISIBLE else View.GONE)
        if (Build.VERSION.SDK_INT >= 31) {
            v.setColorStateList(R.id.refresh_nudge, "setIndeterminateTintList", ColorStateList.valueOf(theme.muted))
        }

        // ---- header: with several accounts the account's name stands where "Claude usage" was
        v.setTextViewText(R.id.plan, usage?.plan?.takeIf { it.isNotEmpty() }?.let { "· $it" } ?: "")
        if (page.multi) v.setTextViewText(R.id.title, page.name.uppercase())

        // ---- big number: the session used and what is left, or the week once it is used up
        when {
            blocked -> {
                v.setTextViewText(R.id.pct, "${week!!.percent}%")
                v.setTextColor(R.id.pct, Themes.CRIT)
                v.setTextViewText(R.id.left_text, context.getString(R.string.week_used_up))
            }
            session != null && numbers -> {
                // A small muted "used" says which way the big number counts (it is not what is left).
                val big = SpannableStringBuilder("${session.percent}%")
                if (!tiny) {
                    val at = big.length
                    big.append(" ").append(context.getString(R.string.used))
                    big.setSpan(android.text.style.RelativeSizeSpan(0.42f), at, big.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    big.setSpan(ForegroundColorSpan(theme.muted), at, big.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                v.setTextViewText(R.id.pct, big)
                v.setTextColor(R.id.pct, when {
                    stale -> theme.muted
                    session.percent >= 85 -> levelColor(session.percent)
                    else -> theme.textHi
                })
                v.setTextViewText(R.id.left_text, context.getString(R.string.pct_left, (100 - session.percent).coerceAtLeast(0)))
            }
            else -> {
                v.setTextViewText(R.id.pct, context.getString(R.string.dash_pct))
                v.setTextViewText(R.id.left_text, "")
            }
        }
        when (k.kind) {
            Kind.MINI -> {
                // One cell is about 60 dp: slim edges, so "100%" and the reset time fit whole.
                val side = dp(context, 4)
                v.setViewPadding(R.id.content, side, dp(context, 6), side, dp(context, 6))
                v.setTextViewTextSize(R.id.pct, TypedValue.COMPLEX_UNIT_SP, 21f)
            }
            Kind.STRIP -> if (tiny) {
                v.setViewPadding(R.id.content, dp(context, 12), dp(context, 6), dp(context, 30), dp(context, 6))
                v.setTextViewTextSize(R.id.pct, TypedValue.COMPLEX_UNIT_SP, 20f)
                for (id in intArrayOf(R.id.session_reset, R.id.session_note)) v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            Kind.NARROW -> v.setTextViewTextSize(R.id.pct, TypedValue.COMPLEX_UNIT_SP, 30f)
            else -> {}
        }

        // ---- hearts and the stage
        if (art != null) {
            v.removeAllViews(R.id.hearts)
            v.setViewVisibility(R.id.hearts, if (art.hearts.isEmpty()) View.GONE else View.VISIBLE)
            for (h in art.hearts) v.addView(R.id.hearts, frame(context, h))
        }
        if (art != null && k.kind == Kind.WIDE) {
            v.removeAllViews(R.id.stage_anim)
            for (f in art.stage) v.addView(R.id.stage_anim, frame(context, f))
            v.setInt(R.id.stage_anim, "setFlipInterval", art.flipMs)
        }

        // ---- session bar and its reset countdown
        bar(v, "session", if (blocked) 100 else session?.percent, !numbers, grey = stale)
        v.setViewVisibility(R.id.session_reset, View.GONE)
        v.setViewVisibility(R.id.session_note, View.VISIBLE)
        fun say(long: Int, short: Int, color: Int, vararg args: Any) =
            note(v, context.getString(if (small) short else long, *args), color)
        when {
            note != null && !(authProblem && note != Note.WAIT) -> say(note.long, note.short, if (note.color == 0) theme.text else note.color)
            !signedIn -> say(R.string.tap_to_sign_in, R.string.tap_to_sign_in_short, Themes.WARN)
            state.error == "auth_error" -> say(R.string.sign_in_again, R.string.sign_in_again_short, if (page.multi) Themes.WARN else Themes.CRIT)
            state.error == "format_changed" -> say(R.string.api_changed, R.string.api_changed_short, Themes.WARN)
            session == null && week == null -> say(
                if (state.error != null) R.string.no_data_offline else R.string.loading,
                if (state.error != null) R.string.offline_short else R.string.loading, theme.text
            )
            blocked -> say(
                R.string.week_full, R.string.week_full_short, Themes.CRIT,
                if (small) dayText(context, week!!.resetsAt) else whenText(context, week!!.resetsAt)
            )
            session?.resetsAt == null -> say(R.string.window_not_started, R.string.not_started_short, theme.text)
            else -> {
                v.setViewVisibility(R.id.session_note, View.GONE)
                v.setViewVisibility(R.id.session_reset, View.VISIBLE)
                val base = SystemClock.elapsedRealtime() + (session.resetsAt - System.currentTimeMillis())
                v.setChronometer(
                    R.id.session_reset, base,
                    context.getString(if (tiny) R.string.resets_in_chrono_short else R.string.resets_in_chrono), true
                )
                v.setChronometerCountDown(R.id.session_reset, true)
            }
        }

        // ---- week
        if (week != null && numbers) {
            v.setTextViewText(R.id.week_pct, "${week.percent}%")
            if (stale) v.setTextColor(R.id.week_pct, theme.muted)
            else if (week.percent >= 85) v.setTextColor(R.id.week_pct, levelColor(week.percent))
            v.setTextViewText(R.id.week_reset, resetText(context, week))
        } else {
            v.setTextViewText(R.id.week_pct, "")
            v.setTextViewText(R.id.week_reset, context.getString(R.string.no_data))
        }
        bar(v, "week", week?.percent, !numbers, grey = stale)

        // ---- the model used most this week
        val top = usage?.topModel
        v.setTextViewText(
            R.id.model_value,
            if (top != null && numbers) "${top.label} · ${top.percent}%" else context.getString(R.string.no_data)
        )
        if (stale) v.setTextColor(R.id.model_value, theme.muted)

        // ---- footer
        val status = state.status
        val (dot, statusText) = when (status?.indicator) {
            null -> null to ""
            "none" -> Themes.OK to context.getString(R.string.status_ok)
            "minor" -> Themes.WARN to status.description
            else -> Themes.CRIT to status.description
        }
        v.setTextViewText(R.id.status, if (dot != null) "●  $statusText" else statusText)
        if (dot != null) v.setTextColor(R.id.status, dot)
        v.setTextViewText(R.id.updated, updatedText(context, state))

        // ---- fit the space: rows drop away as it shrinks; the percent and reset time never do
        fun show(id: Int, on: Boolean) = v.setViewVisibility(id, if (on) View.VISIBLE else View.GONE)
        val hasWeek = week != null && numbers
        val headerShown = when (k.kind) {
            Kind.MINI, Kind.STRIP -> false
            Kind.NARROW -> k.h >= 200
            Kind.WIDE -> k.h >= 130
        }
        when (k.kind) {
            Kind.MINI -> {
                show(R.id.header, false)
                show(R.id.hearts, false)
                show(R.id.left_text, k.h >= 110)
                show(R.id.week_row, k.h >= 110 && hasWeek)
                show(R.id.week_bars, false)
                show(R.id.week_reset, false)
                v.setInt(R.id.body, "setGravity", Gravity.CENTER)
            }
            Kind.NARROW -> {
                val tall = k.h >= 200
                show(R.id.header, tall)
                if (!tall) show(R.id.hearts, false)
                show(R.id.week_row, hasWeek)
                show(R.id.week_bars, tall && hasWeek)
                show(R.id.week_reset, tall && hasWeek)
                v.setInt(R.id.body, "setGravity", Gravity.CENTER_VERTICAL or Gravity.START)
            }
            Kind.STRIP -> show(R.id.week_row, hasWeek)
            Kind.WIDE -> {
                show(R.id.header, k.h >= 130)
                val showWeek = k.h >= 165
                show(R.id.week_row, showWeek)
                show(R.id.week_bars, showWeek)
                // Anthropic only reports per-model numbers on plans with per-model limits (Max). On Pro
                // every model shares one limit, so the row would have nothing true to say: hide it.
                val hasModels = usage == null || authProblem || usage.models.isNotEmpty()
                show(R.id.model_row, k.h >= 195 && hasModels)
                show(R.id.footer, k.h >= 225 && status != null)
            }
        }

        // ---- several accounts: the name, the dots, or at the smallest sizes the account's letter
        // The refresh button is there at every size. At the smallest there is room for only one
        // thing to tap, so the whole widget is the button (and the app has its own icon).
        show(R.id.refresh_hit, k.kind != Kind.MINI)
        show(R.id.dots, page.multi && k.kind == Kind.WIDE && headerShown)
        show(R.id.badge, page.multi && !headerShown && (k.kind == Kind.MINI || k.kind == Kind.WIDE))
        show(R.id.badge_low, page.multi && !headerShown && k.kind == Kind.NARROW)
        if (page.multi) {
            v.setTextViewText(R.id.dots, dots(page, theme))
            for (id in intArrayOf(R.id.badge, R.id.badge_low)) {
                v.setTextViewText(id, page.name.take(1).uppercase())
                v.setTextColor(id, if (page.index in page.signedOut) Themes.WARN else theme.text)
            }
            // One row tall: the name takes the place of "58% left".
            if (k.kind == Kind.STRIP) {
                v.setTextViewText(R.id.left_text, page.name.uppercase())
                v.setTextColor(R.id.left_text, theme.muted.brighter())
            }
        }
        v.setContentDescription(
            R.id.content,
            spoken(context, state, signedIn).let { if (page.multi) "${page.name}. $it" else it }
        )

        // ---- taps
        val open = PendingIntent.getActivity(
            context, page.account.hashCode(),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_ACCOUNT, page.account),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val refresh = WidgetActions.pending(context, WidgetActions.ACTION_REFRESH)
        v.setOnClickPendingIntent(R.id.content, if (k.kind == Kind.MINI && !authProblem) refresh else open)
        if (page.multi && page.widgetId >= 0) {
            val next = WidgetActions.next(context, page.widgetId)
            for (id in intArrayOf(R.id.title, R.id.plan, R.id.dots, R.id.badge, R.id.badge_low)) v.setOnClickPendingIntent(id, next)
            if (k.kind == Kind.STRIP) v.setOnClickPendingIntent(R.id.left_text, next)
        }
        // One button, always the same view, whether its arrow rests or turns.
        v.setOnClickPendingIntent(R.id.refresh_hit, refresh)
        if (k.kind == Kind.WIDE) v.setOnClickPendingIntent(
            R.id.stage,
            if (authProblem) open else WidgetActions.pending(context, WidgetActions.ACTION_TAP)
        )
        return v
    }

    /** The widget read out by a screen reader, in one sentence. */
    private fun spoken(context: Context, state: UsageRepo.State, signedIn: Boolean): String {
        val u = state.usage
        if (!signedIn || state.error == "auth_error" || u == null) return context.getString(R.string.widget_name)
        val parts = mutableListOf<String>()
        u.session?.let { s ->
            parts += context.getString(R.string.say_session, s.percent)
            s.resetsAt?.let { parts += context.getString(R.string.say_resets, whenText(context, it)) }
        }
        u.weekly?.let { parts += context.getString(R.string.say_week, it.percent) }
        return parts.joinToString(". ")
    }

    /** How the crab feels, from the numbers. */
    fun moodOf(state: UsageRepo.State, signedIn: Boolean): Clawd.Mood {
        val session = state.usage?.session
        return when {
            !signedIn || state.error == "auth_error" || session == null -> Clawd.Mood.SLEEP
            // Out of either limit, he is out: a maxed week stops Claude as surely as a maxed session.
            session.percent >= 100 || state.usage.weekMaxed -> Clawd.Mood.DEAD
            session.resetsAt == null -> Clawd.Mood.SLEEP // the 5-hour window has not started
            session.percent >= 85 -> Clawd.Mood.CRIT
            else -> Clawd.Mood.IDLE
        }
    }

    /** Clawd's frame with the ground rows under him, so his feet land on the stage's ground. */
    fun crabBitmap(f: Frame, skin: Skin, sand: Int): Bitmap =
        Pix(Clawd.CANVAS_W, Clawd.CANVAS_H + Scenes.GROUND)
            .also { Clawd.draw(it, f, skin, Clawd.ORIGIN_X, Clawd.ORIGIN_Y, sand) }
            .toBitmap(CRAB_SCALE)

    // ---------------------------------------------------------------- pieces ----

    private fun frame(context: Context, bmp: Bitmap) =
        RemoteViews(context.packageName, R.layout.widget_frame).apply { setImageViewBitmap(R.id.frame, bmp) }

    private fun dp(context: Context, v: Int) = (v * context.resources.displayMetrics.density).toInt()

    private fun note(v: RemoteViews, text: String, color: Int) {
        v.setTextViewText(R.id.session_note, text)
        v.setTextColor(R.id.session_note, color)
    }

    /** One dot per account, the shown one lit; one that needs signing in again is yellow. */
    private fun dots(page: Page, theme: Theme): CharSequence {
        val s = SpannableStringBuilder()
        for (i in 0 until page.count) {
            if (i > 0) s.append(' ')
            val color = when {
                i in page.signedOut -> if (i == page.index) Themes.WARN else Pix.withAlpha(Themes.WARN, 0.6f)
                i == page.index -> theme.textHi
                else -> Pix.withAlpha(theme.muted, 0.45f)
            }
            val start = s.length
            s.append('●')
            s.setSpan(ForegroundColorSpan(color), start, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    /** @param grey the old numbers of a signed-out account: shown, but in grey. */
    private fun bar(v: RemoteViews, name: String, pct: Int?, off: Boolean, grey: Boolean = false) {
        val ids = barIds(name)
        val level = if (pct == null || off) null else Level.of(pct)
        val shown = when {
            grey && level != null -> 3
            else -> when (level) {
                null, Level.OK -> 0
                Level.WARN -> 1
                // A used-up limit is red, the loudest level: a grey full bar read as an empty one.
                Level.CRIT, Level.DEAD -> 2
            }
        }
        ids.forEachIndexed { i, id ->
            v.setViewVisibility(id, if (i == shown) View.VISIBLE else View.GONE)
            v.setProgressBar(id, 100, if (level == null) 0 else pct!!.coerceIn(0, 100), false)
        }
    }

    private fun barIds(name: String) = if (name == "session")
        intArrayOf(R.id.session_bar_ok, R.id.session_bar_warn, R.id.session_bar_crit, R.id.session_bar_dead)
    else intArrayOf(R.id.week_bar_ok, R.id.week_bar_warn, R.id.week_bar_crit, R.id.week_bar_dead)

    fun levelColor(pct: Int) = when (Level.of(pct)) {
        Level.OK -> Themes.OK
        Level.WARN -> Themes.WARN
        Level.CRIT, Level.DEAD -> Themes.CRIT
    }

    private val HEART = listOf(".##.##.", "#######", "#######", ".#####.", "..###..", "...#...")
    private val HEART_ON = Pix.color("#F87171")
    private val HEART_OFF = Pix.color("#4D52525B")

    /** Three hearts with halves, as in Clawd. [glow] < 1 dims them for the heartbeat. */
    fun hearts(halves: Int, glow: Float): Bitmap {
        val p = Pix(23, 6)
        for (i in 0 until 3) {
            val h = halves - 2 * i
            for ((y, row) in HEART.withIndex()) for (x in row.indices) {
                if (row[x] != '#') continue
                val on = h >= 2 || (h == 1 && x <= 3)
                p.set(i * 8 + x, y, if (on) Pix.withAlpha(HEART_ON, glow) else HEART_OFF)
            }
        }
        return p.toBitmap(4)
    }

    private fun resetText(context: Context, l: Limit): String {
        val at = l.resetsAt ?: return context.getString(R.string.not_started)
        val ms = at - System.currentTimeMillis()
        if (ms <= 0) return context.getString(R.string.resetting)
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val span = if (h >= 24) "${h / 24}d ${h % 24}h" else if (h >= 1) "${h}h ${m}m" else "${m}m"
        return context.getString(R.string.resets_span, span, whenText(context, at))
    }

    /** "Tue 3:00 PM", or just the time when it is today. */
    fun whenText(context: Context, at: Long?): String {
        if (at == null) return context.getString(R.string.not_started)
        val time = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
        val clock = time.format(DateTimeFormatter.ofPattern(if (android.text.format.DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"))
        if (time.toLocalDate() == LocalDate.now()) return clock
        return "${time.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())} $clock"
    }

    /** "Fri", or the time when it is today: for the small sizes. */
    private fun dayText(context: Context, at: Long?): String {
        if (at == null) return context.getString(R.string.not_started)
        val time = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
        if (time.toLocalDate() == LocalDate.now()) return whenText(context, at)
        return time.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
    }

    private fun updatedText(context: Context, state: UsageRepo.State): String {
        val at = state.usage?.fetchedAt ?: return ""
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
        val then = Calendar.getInstance().apply { timeInMillis = at }
        val today = Calendar.getInstance()
        val sameDay = then.get(Calendar.YEAR) == today.get(Calendar.YEAR) &&
            then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
        val stamp = if (sameDay) time else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
        return when (state.error) {
            null -> stamp
            "offline" -> context.getString(R.string.offline_since, stamp)
            "auth_error" -> stamp
            else -> context.getString(R.string.stale_since, stamp)
        }
    }

    private fun patternRes(themeId: String): Int = when (themeId) {
        "halloween" -> R.drawable.pat_halloween
        "christmas" -> R.drawable.pat_christmas
        "valentine" -> R.drawable.pat_valentine
        "spring" -> R.drawable.pat_spring
        "summer" -> R.drawable.pat_summer
        "space" -> R.drawable.pat_space
        "ocean" -> R.drawable.pat_ocean
        "cyberpunk" -> R.drawable.pat_cyberpunk
        else -> 0
    }


    /** A notch lighter, for labels that should read a bit stronger than captions. */
    private fun Int.brighter(): Int = Pix.mix(this, 0xFFFFFFFF.toInt(), 0.25f)
}
