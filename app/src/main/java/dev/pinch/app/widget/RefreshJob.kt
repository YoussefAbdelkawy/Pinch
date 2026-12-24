package dev.pinch.app.widget

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import dev.pinch.app.Settings
import dev.pinch.app.art.Clawd
import dev.pinch.app.auth.ClaudeAuth
import dev.pinch.app.data.UsageRepo
import java.io.File

/**
 * Fetches usage in the background and redraws the widgets. Android's own job scheduler, with no
 * library on top: a library brought its own database, a start-up step in every process and more
 * code than the rest of the app put together.
 */
class RefreshJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        Thread {
            val again = try {
                run(app, params.jobId)
            } catch (_: Exception) {
                false
            }
            jobFinished(params, again)
        }.start()
        return true
    }

    /** Cut off by the system (network lost, out of time): the periodic job comes round again by itself. */
    override fun onStopJob(params: JobParameters): Boolean = params.jobId != PERIODIC

    /** @return true to have the system try again a little later. */
    private fun run(ctx: Context, job: Int): Boolean {
        if (!ClaudeAuth.isSignedIn(ctx)) {
            ClawdWidget.updateAll(ctx)
            return false
        }
        // Keeps a 5-minute alarm alive, e.g. after a reboot (alarms do not survive one).
        if (Settings.intervalMinutes(ctx) < 15) FastRefresh.arm(ctx)
        val states = UsageRepo.refreshAll(ctx)
        FastRefresh.armReset(ctx, nextReset(states))
        val reset = states.filterValues { it.justReset }.keys
        if (reset.isNotEmpty()) {
            // A window reset: Clawd jumps for joy with confetti on that account's widgets, then settles.
            val party = Clawd.celebrate()
            ClawdWidget.updateAll(ctx, states, party, actFor = reset)
            Thread.sleep(party.size * Clawd.FRAME_MS + 300)
            ClawdWidget.updateAll(ctx)
        } else ClawdWidget.updateAll(ctx, states)
        val errors = states.values.mapNotNull { it.error }
        // The phone has a network but this job was not let onto it: hand over to a plain job,
        // which the system runs as soon as it may use the network.
        if (job == TAP && "offline" in errors && hasNetwork(ctx)) refreshNow(ctx)
        // Only the periodic job tries again. Signed out is not fixed by it, and asking again
        // soon after "too many requests" only makes that last longer.
        return job == PERIODIC && errors.any { it != "auth_error" && it != "rate_limited" }
    }

    companion object {
        private const val PERIODIC = 7001
        private const val NOW = 7002
        private const val TAP = 7003
        private const val MINUTE = 60_000L

        /** The soonest reset of any account: the widget wakes for each one. */
        fun nextReset(states: Map<String, UsageRepo.State>): Long? = states.values.mapNotNull { it.usage?.nextReset }.minOrNull()

        private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)

        private fun job(context: Context, id: Int) = JobInfo.Builder(id, ComponentName(context, RefreshJob::class.java))

        /** The background refresh, every so many minutes. Leaves one that is already set as it is. */
        fun schedule(context: Context) {
            forgetWorkManager(context)
            FastRefresh.arm(context)
            FastRefresh.armReset(context, nextReset(UsageRepo.cachedAll(context)))
            val every = Settings.intervalMinutes(context).coerceAtLeast(15) * MINUTE
            val js = scheduler(context)
            if (js.getPendingJob(PERIODIC)?.intervalMillis == every) return
            js.schedule(
                job(context, PERIODIC).setPeriodic(every)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setBackoffCriteria(5 * MINUTE, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build()
            )
        }

        /**
         * A background refresh (the 5-minute alarm, a new widget). One that is already waiting or
         * running is left alone: replacing it would cut its network call off halfway.
         * @param delayMs waits this long first (right after a reset, Anthropic needs a moment).
         */
        fun refreshNow(context: Context, delayMs: Long = 0) {
            val js = scheduler(context)
            if (js.getPendingJob(NOW) != null) return
            js.schedule(
                job(context, NOW).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(delayMs)
                    .build()
            )
        }

        /**
         * For a tap on the widget that could not get through by itself: on Battery Saver, in Doze
         * or for a "sleeping" app, only a job that asks for the network is let onto it. Android 12+
         * runs an expedited one right away; without quota left for that, or before 12, a plain one.
         */
        fun refreshFromTap(context: Context) {
            val js = scheduler(context)
            fun build(expedited: Boolean) = job(context, TAP).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .apply { if (expedited && Build.VERSION.SDK_INT >= 31) setExpedited(true) }
                .build()
            if (Build.VERSION.SDK_INT < 31 || js.schedule(build(true)) != JobScheduler.RESULT_SUCCESS) js.schedule(build(false))
        }

        fun hasNetwork(context: Context): Boolean =
            context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

        fun cancel(context: Context) {
            FastRefresh.cancel(context)
            for (id in intArrayOf(PERIODIC, NOW, TAP)) scheduler(context).cancel(id)
        }

        /**
         * Up to 1.4.1 background refreshes went through the WorkManager library. Its jobs point at
         * code that is gone, and its database only takes up room: remove both, once.
         */
        private fun forgetWorkManager(context: Context) {
            val db = File(context.noBackupFilesDir, "androidx.work.workdb")
            if (!db.exists()) return
            scheduler(context).cancelAll()
            for (end in listOf("-wal", "-shm", "-journal")) File(db.path + end).delete()
            context.deleteSharedPreferences("androidx.work.util.preferences")
            db.delete()
        }
    }
}
