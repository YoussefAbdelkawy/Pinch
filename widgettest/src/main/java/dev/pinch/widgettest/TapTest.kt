package dev.pinch.widgettest

import android.app.Activity
import android.app.Instrumentation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.SizeF
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File

class HostActivity : Activity() {
    lateinit var root: FrameLayout
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(60, 90, 120)) }
        setContentView(root)
    }
}

/**
 * For every widget size: place the widget, tap where the refresh arrow is, and check that the
 * numbers change, that something is seen at once, and that the app does not open.
 *
 *   adb shell appwidget grantbind --package dev.pinch.widgettest --user 0
 *   adb shell am instrument -w dev.pinch.widgettest/.TapTest
 */
class TapTest : Instrumentation() {
    private val pkg = "dev.pinch.app"
    private val sizes = listOf(
        "1x1" to (64 to 64), "1x2" to (64 to 140), "2x1" to (150 to 64), "4x1" to (340 to 64),
        "2x2" to (150 to 140), "2x3" to (150 to 220), "4x1.5" to (340 to 118), "4x2" to (340 to 150), "4x3" to (340 to 240),
        "4x4" to (340 to 330), "2x4" to (150 to 330)
    )
    private val out = StringBuilder()
    private var failures = 0

    override fun onCreate(args: Bundle?) { super.onCreate(args); start() }

    private fun log(s: String) { out.append(s).append('\n') }

    override fun onStart() {
        try { run() } catch (e: Throwable) { failures++; log("CRASH " + android.util.Log.getStackTraceString(e)) }
        finish(if (failures == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "\n$out\n" + if (failures == 0) "WIDGET-TEST PASSED" else "WIDGET-TEST FAILED ($failures)")
        })
    }

    private fun sh(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(cmd)).bufferedReader().use { it.readText() }

    private fun demo(session: Int) = sh("am broadcast -n $pkg/.DemoReceiver --ei session $session --ei week 31 --es theme classic --es plan Pro --ez app true")

    private fun <T> onMain(f: () -> T): T { var r: T? = null; runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }

    private fun find(host: View, name: String): View? {
        val id = targetContext.packageManager.getResourcesForApplication(pkg).getIdentifier(name, "id", pkg)
        return if (id == 0) null else host.findViewById(id)
    }

    private fun shown(v: View?) = v != null && v.isShown && v.width > 0 && v.height > 0

    private fun waitFor(ms: Long, f: () -> Boolean): Long {
        val t0 = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - t0 < ms) {
            if (onMain(f)) return SystemClock.uptimeMillis() - t0
            SystemClock.sleep(8)
        }
        return -1
    }

    private fun tap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        for (a in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(t, SystemClock.uptimeMillis(), a, x, y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            uiAutomation.injectInputEvent(e, true)
            e.recycle()
            if (a == MotionEvent.ACTION_DOWN) SystemClock.sleep(40)
        }
    }

    private fun shot(name: String) {
        val b = uiAutomation.takeScreenshot() ?: return
        File(targetContext.getExternalFilesDir(null), "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    private fun open(): HostActivity =
        startActivitySync(Intent(targetContext, HostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as HostActivity

    private fun appOnTop() = sh("dumpsys activity activities").lines().any { "ResumedActivity" in it && "$pkg/" in it }

    private fun run() {
        val d = targetContext.resources.displayMetrics.density
        val mgr = AppWidgetManager.getInstance(targetContext)
        demo(42)
        for (cold in listOf(false, true)) for ((name, size) in sizes) {
            val (w, h) = size
            demo(42)
            val act = open()
            val host = onMain { AppWidgetHost(act, 7).also { it.startListening() } }
            val id = host.allocateAppWidgetId()
            val opts = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                if (android.os.Build.VERSION.SDK_INT >= 31) putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(w.toFloat(), h.toFloat())))
            }
            check(mgr.bindAppWidgetIdIfAllowed(id, ComponentName(pkg, "$pkg.widget.ClawdWidget"), opts)) { "not allowed to bind: run appwidget grantbind" }
            val view: AppWidgetHostView = onMain {
                host.createView(act, id, mgr.getAppWidgetInfo(id)).also {
                    it.setPadding(0, 0, 0, 0)
                    act.root.addView(it, FrameLayout.LayoutParams((w * d).toInt(), (h * d).toInt()).apply { leftMargin = (24 * d).toInt(); topMargin = (120 * d).toInt() })
                }
            }
            fun pct() = (find(view, "pct") as? TextView)?.text?.toString() ?: ""
            val first = waitFor(20_000) { pct().startsWith("4") }
            // A new widget also refreshes by itself: tap only once the numbers have been still for a
            // while, so that what changes afterwards is the tap's doing.
            var last = ""; var still = SystemClock.uptimeMillis()
            val limit = still + 15_000
            while (SystemClock.uptimeMillis() - still < 2_500 && SystemClock.uptimeMillis() < limit) {
                val now = onMain { pct() }
                if (now != last) { last = now; still = SystemClock.uptimeMillis() }
                SystemClock.sleep(50)
            }
            val tag = "${if (cold) "cold" else "warm"}-$name"
            shot(tag)
            if (cold) { sh("am kill $pkg"); SystemClock.sleep(700) }
            // Where a person would tap: on the arrow; with no arrow, the top right corner.
            val arrow = onMain { find(view, "refresh").let { if (shown(it)) it else null } }
            val at = IntArray(2)
            val (x, y) = onMain {
                if (arrow != null) { arrow.getLocationOnScreen(at); at[0] + arrow.width * 0.6f to at[1] + arrow.height * 0.5f }
                else { view.getLocationOnScreen(at); at[0] + view.width - 14 * d to at[1] + 14 * d }
            }
            val gone = sh("pidof $pkg").isBlank()
            val before = onMain { pct() }
            val note0 = onMain { (find(view, "session_note") as? TextView)?.let { if (shown(it)) it.text.toString() else "" } ?: "" }
            var seen = -1L; var done = -1L
            tap(x, y)
            val t0 = SystemClock.uptimeMillis()
            while (SystemClock.uptimeMillis() - t0 < 12_000 && done < 0) {
                onMain {
                    val now = SystemClock.uptimeMillis() - t0
                    val note = (find(view, "session_note") as? TextView)?.let { if (shown(it)) it.text.toString() else "" } ?: ""
                    if (seen < 0 && (shown(find(view, "refresh_nudge")) || note != note0 || pct() != before)) { seen = now }
                    if (pct() != before) done = now
                }
                if (done < 0 && SystemClock.uptimeMillis() - t0 > 2500 && appOnTop()) break
                SystemClock.sleep(8)
            }
            val opened = appOnTop()
            if (done >= 0) shot("$tag-after")
            SystemClock.sleep(3000)
            val stage = onMain { (find(view, "stage_anim") as? ViewGroup)?.childCount ?: 0 }
            val spinnerLeft = onMain { shown(find(view, "refresh_nudge")) }
            val needStage = w >= 200 && h >= 110
            val ok = first >= 0 && done >= 0 && !opened && !spinnerLeft && (!needStage || stage > 1)
            if (!ok) failures++
            log("%-4s %-11s arrow=%-5s appOpened=%-5s firstDraw=%5dms feedback=%5dms newNumbers=%5dms %s->%s stage=%d spinnerLeft=%s wasDead=%s".format(
                if (ok) "ok" else "FAIL", tag, arrow != null, opened, first, seen, done, before.take(3), onMain { pct() }.take(3), stage, spinnerLeft, gone))
            shot("$tag-end")
            onMain { host.stopListening() }
            host.deleteAppWidgetId(id)
            onMain { act.finish() }
            sh("input keyevent HOME")
            SystemClock.sleep(400)
        }
    }
}
