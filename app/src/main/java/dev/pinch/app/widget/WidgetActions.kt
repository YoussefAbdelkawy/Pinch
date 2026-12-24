package dev.pinch.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import dev.pinch.app.Accounts
import dev.pinch.app.Haptics
import dev.pinch.app.art.Clawd
import dev.pinch.app.auth.ClaudeAuth
import dev.pinch.app.data.UsageRepo
import dev.pinch.app.widget.WidgetRenderer.Note
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The widget's buttons. Not exported: only the widget's own PendingIntents (sent with this
 * app's identity) can reach it, so other apps cannot poke the refresh or the animations.
 */
class WidgetActions : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REFRESH -> {
                val app = context.applicationContext
                Haptics.tick(app)
                // A second tap while the first is still at work: that one's answer is on its way.
                if (!refreshing.compareAndSet(false, true)) return
                val pending = goAsync()
                Thread {
                    try {
                        refresh(app)
                    } catch (_: Exception) {
                        // Whatever went wrong, never leave the arrow turning.
                        try {
                            ClawdWidget.updateAll(app)
                        } catch (_: Exception) {
                        }
                    } finally {
                        refreshing.set(false)
                        pending.finish()
                    }
                }.start()
            }
            ACTION_NEXT -> {
                // The name or the dots: this widget moves on to the next account, and stays there.
                val app = context.applicationContext
                val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
                Accounts.setForWidget(app, id, Accounts.next(app, Accounts.forWidget(app, id)))
                Haptics.tick(app)
                val pending = goAsync()
                Thread {
                    try {
                        ClawdWidget.updateAll(app, only = id)
                    } catch (_: Exception) {
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
            ACTION_TAP -> {
                // Tapping Clawd plays one of Claude Code's click animations, then he goes back to his mood.
                val name = Clawd.TAP_ACTS.random()
                val frames = Clawd.SEQS.getValue(name)
                val app = context.applicationContext
                val pending = goAsync()
                Thread {
                    try {
                        ClawdWidget.updateAll(app, act = frames)
                        Thread.sleep((frames.size * Clawd.FRAME_MS + 300).coerceAtMost(8_000))
                        ClawdWidget.updateAll(app)
                    } catch (_: Exception) {
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
        }
    }

    /**
     * A tap on refresh, from start to finish, without the app ever opening. Two light redraws
     * answer at once (the arrow turns, then the numbers with a word on how it went) and one full
     * redraw ends it. The fetch runs right here, while the tap keeps the app awake: a job could
     * be held back for many minutes by Battery Saver, Doze or a "sleeping" app.
     */
    private fun refresh(app: Context) {
        if (!ClaudeAuth.isSignedIn(app)) return ClawdWidget.updateAll(app)
        val fetch = FutureTask { UsageRepo.refreshAll(app, waitMs = TAP_WAIT_MS) }
        Thread(fetch).start()
        ClawdWidget.updateAll(app, note = Note.WAIT, light = true)
        val states = try {
            fetch.get(TAP_WAIT_MS + 500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        }
        // No way through from here though there is a network (the system held it back, or it is
        // slow): hand over to a job, which gets the network as soon as it may.
        val stuck = (states == null || states.values.any { it.error == "offline" }) && RefreshJob.hasNetwork(app)
        if (stuck) RefreshJob.refreshFromTap(app)
        val errors = states?.values?.mapNotNull { it.error }.orEmpty()
        val note = when {
            stuck -> Note.TRYING
            states == null || "offline" in errors -> Note.OFFLINE
            "rate_limited" in errors -> Note.BUSY
            errors.any { it != "auth_error" } -> Note.FAILED
            else -> Note.DONE
        }
        ClawdWidget.updateAll(app, states, note = note, light = true)
        val shownAt = SystemClock.elapsedRealtime()
        if (states != null) FastRefresh.armReset(app, RefreshJob.nextReset(states))
        ClawdWidget.prepare(app)
        Thread.sleep((NOTE_MS - (SystemClock.elapsedRealtime() - shownAt)).coerceIn(0, NOTE_MS))
        ClawdWidget.updateAll(app)
    }

    companion object {
        const val ACTION_REFRESH = "dev.pinch.app.action.REFRESH"
        const val ACTION_TAP = "dev.pinch.app.action.TAP"
        const val ACTION_NEXT = "dev.pinch.app.action.NEXT_ACCOUNT"

        private val refreshing = AtomicBoolean(false)

        /**
         * How long a tap waits for the numbers before handing over to a job. The tap comes as a
         * foreground broadcast, which must be done in 10 seconds: this and [NOTE_MS] leave room.
         */
        private const val TAP_WAIT_MS = 5_000L
        /** How long the word on how a refresh went stays up. */
        private const val NOTE_MS = 1_500L

        /**
         * Refresh goes as a foreground broadcast: someone is looking at the widget with a finger on
         * it, and as an ordinary one it waits its turn behind whatever else the phone is telling
         * its apps. The crab's trick stays ordinary, as it may take longer than the 10 seconds.
         * (The request code is not the one from before 1.5: Android would hand back the old intent.)
         */
        fun pending(context: Context, action: String): PendingIntent = PendingIntent.getBroadcast(
            context, action.hashCode() + 1,
            Intent(context, WidgetActions::class.java).setAction(action)
                .apply { if (action == ACTION_REFRESH) addFlags(Intent.FLAG_RECEIVER_FOREGROUND) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        /** "Next account" for one widget: each widget has its own, so each keeps its own page. */
        fun next(context: Context, widgetId: Int): PendingIntent = PendingIntent.getBroadcast(
            context, ACTION_NEXT.hashCode() + widgetId,
            Intent(context, WidgetActions::class.java).setAction(ACTION_NEXT)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
