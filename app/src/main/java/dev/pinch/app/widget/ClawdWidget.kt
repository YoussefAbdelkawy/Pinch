package dev.pinch.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import dev.pinch.app.Accounts
import dev.pinch.app.art.Frame
import dev.pinch.app.auth.ClaudeAuth
import dev.pinch.app.data.UsageRepo

/**
 * The home screen widget. It only draws what is cached; the network work happens in
 * [RefreshJob]. Its own receiver handles nothing but the system's widget broadcasts,
 * the widget's buttons go to the non-exported [WidgetActions].
 *
 * With several accounts each widget shows one of them (see [Accounts.forWidget]); a tap on
 * its name or dots moves it to the next.
 */
class ClawdWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        RefreshJob.schedule(context)
        RefreshJob.refreshNow(context)
    }

    override fun onDisabled(context: Context) = RefreshJob.cancel(context)

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) Accounts.forgetWidget(context, id)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        RefreshJob.schedule(context)
        inBackground(context) { for (id in ids) updateAll(it, only = id) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        inBackground(context) { updateAll(it, only = id) }
    }

    /**
     * Drawing the stage is a few hundred milliseconds to seconds of bitmap work: off the main
     * thread, where it held up the app (and, after a reboot or a resize, risked an ANR). Goes
     * through [updateAll]'s lock so it cannot paint over a newer redraw.
     */
    private fun inBackground(context: Context, block: (Context) -> Unit) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                block(app)
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, ClawdWidget::class.java))

        /**
         * Redraws every Clawd widget, optionally playing a one-shot animation.
         * @param states fresh numbers per account; any account missing is read from the cache.
         * @param actFor plays [act] only on widgets showing one of these accounts (null: all).
         * @param only redraws just this widget.
         * @param note a word on how a refresh is going, in place of the reset time.
         * @param light words and numbers only, for an instant answer; see [WidgetRenderer.build].
         */
        fun updateAll(
            context: Context,
            states: Map<String, UsageRepo.State>? = null,
            act: List<Frame>? = null,
            actFor: Set<String>? = null,
            only: Int? = null,
            note: WidgetRenderer.Note? = null,
            light: Boolean = false
        ) = synchronized(lock) {
            // One redraw at a time, and the cached numbers read inside the lock: a redraw that
            // waited for a refresh's redraw draws the new numbers, never the old ones over them.
            val manager = AppWidgetManager.getInstance(context)
            for (id in ids(context)) {
                if (only != null && id != only) continue
                val account = Accounts.forWidget(context, id)
                val play = act?.takeIf { actFor == null || account in actFor }
                render(context, manager, id, states?.get(account), play, note, light)
            }
        }

        private val lock = Any()

        /** Draws what the next full redraw will need, without touching the widgets. */
        fun prepare(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in ids(context)) {
                val o = manager.getAppWidgetOptions(id)
                val account = Accounts.forWidget(context, id)
                val signedIn = ClaudeAuth.hasTokens(context, account) && ClaudeAuth.isSignedIn(context)
                WidgetRenderer.prepare(context, UsageRepo.cached(context, account), signedIn, widthOf(o), heightOf(o), sizesOf(o), WidgetRenderer.look(context, account))
            }
        }

        /** Portrait: width is the minimum, height the maximum the launcher reports. */
        private fun widthOf(o: Bundle) = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).takeIf { it > 0 } ?: 300
        private fun heightOf(o: Bundle) = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 0 } ?: 200

        /** Every size the launcher shows it at (upright, sideways), where it says so. */
        @Suppress("DEPRECATION")
        private fun sizesOf(o: Bundle): List<SizeF> =
            if (Build.VERSION.SDK_INT >= 31) o.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty() else emptyList()

        private fun render(
            context: Context, manager: AppWidgetManager, id: Int,
            fresh: UsageRepo.State?, act: List<Frame>?, note: WidgetRenderer.Note?, light: Boolean
        ) {
            val account = Accounts.forWidget(context, id)
            val state = fresh ?: UsageRepo.cached(context, account)
            val signedIn = ClaudeAuth.hasTokens(context, account) && ClaudeAuth.isSignedIn(context)
            val page = WidgetRenderer.Page.of(context, account, id)
            val o = manager.getAppWidgetOptions(id)
            val w = widthOf(o)
            val h = heightOf(o)
            val sizes = sizesOf(o)
            val look = WidgetRenderer.look(context, account)
            fun views(act: List<Frame>?) =
                WidgetRenderer.build(context, state, signedIn, w, h, act, look, page = page, sizes = sizes, note = note, light = light)
            try {
                manager.updateAppWidget(id, views(act))
            } catch (_: RuntimeException) {
                // Too much for the launcher (bitmap budget): fall back to a still Clawd.
                manager.updateAppWidget(id, views((act ?: listOf(Frame())).take(1)))
            }
        }
    }
}
