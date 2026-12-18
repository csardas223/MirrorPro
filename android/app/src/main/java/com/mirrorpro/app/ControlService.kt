package com.mirrorpro.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * "Mirror Pro control": performs taps, swipes, drags, global keys and text entry
 * requested by the paired browser. Coordinates arrive normalized 0..1.
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: ControlService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            val want = ComponentName(ctx, ControlService::class.java).flattenToString()
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(want, ignoreCase = true) }
        }

        /**
         * Real size of the default display in pixels, in its current rotation. This is the
         * coordinate space of both the screen capture and dispatchGesture. Display.getRealMetrics
         * is used (rather than WindowManager.currentWindowMetrics) because it works on API 29 and
         * from non-activity contexts such as the services here, and follows fold/rotation changes.
         */
        fun displaySize(ctx: Context): Pair<Int, Int> {
            val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(m)
            return Pair(m.widthPixels, m.heightPixels)
        }
    }

    private val main = Handler(Looper.getMainLooper())

    // Drag state (continued strokes).
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragBusy = false
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragLastTime = 0L
    private var dragPendingX = Float.NaN
    private var dragPendingY = Float.NaN
    private var dragPendingUp = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppState.setStatus(AppState.status) // poke UI
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Entry point; may be called from any thread. */
    fun handle(m: JSONObject) {
        main.post {
            try {
                handleOnMain(m)
            } catch (_: Throwable) {
            }
        }
    }

    private fun px(m: JSONObject, kx: String, ky: String): Pair<Float, Float> {
        val (w, h) = displaySize(this)
        val x = (m.optDouble(kx, 0.5).coerceIn(0.0, 1.0) * (w - 1)).toFloat()
        val y = (m.optDouble(ky, 0.5).coerceIn(0.0, 1.0) * (h - 1)).toFloat()
        return Pair(x, y)
    }

    private fun handleOnMain(m: JSONObject) {
        when (m.optString("t")) {
            "tap" -> { val (x, y) = px(m, "x", "y"); stroke(line(x, y, x, y), 60) }
            "long" -> { val (x, y) = px(m, "x", "y"); stroke(line(x, y, x, y), 650) }
            "swipe" -> {
                val (x1, y1) = px(m, "x1", "y1"); val (x2, y2) = px(m, "x2", "y2")
                stroke(line(x1, y1, x2, y2), m.optLong("ms", 250).coerceIn(30, 5000))
            }
            "scroll" -> {
                val (x, y) = px(m, "x", "y")
                val (_, h) = displaySize(this)
                // dy > 0 means "scroll down" (content moves up), so the finger moves up.
                val dist = (m.optDouble("dy", 0.0).coerceIn(-0.6, 0.6) * h).toFloat()
                val y2 = (y - dist).coerceIn(1f, h - 2f)
                if (kotlin.math.abs(y2 - y) >= 4f) stroke(line(x, y, x, y2), 280)
            }
            "down" -> { val (x, y) = px(m, "x", "y"); dragDown(x, y) }
            "move" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, false) }
            "up" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, true) }
            "key" -> key(m.optString("k"))
            "text" -> typeText(m.optString("s"))
        }
    }

    private fun line(x1: Float, y1: Float, x2: Float, y2: Float) = Path().apply {
        moveTo(x1, y1); if (x1 != x2 || y1 != y2) lineTo(x2, y2)
    }

    private fun stroke(p: Path, ms: Long) {
        dragStroke = null; dragBusy = false // a normal gesture cancels any drag
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms)).build()
        dispatchGesture(g, null, null)
    }

    // ---- drag with continued strokes (API 26+) ----

    private fun dragDown(x: Float, y: Float) {
        dragPendingX = Float.NaN; dragPendingUp = false
        dragLastX = x; dragLastY = y; dragLastTime = SystemClock.uptimeMillis()
        val s = GestureDescription.StrokeDescription(line(x, y, x, y), 0, 1, true)
        dragStroke = s
        sendDrag(s)
    }

    private fun dragMove(x: Float, y: Float, up: Boolean) {
        if (dragStroke == null) {
            if (up) return
            dragDown(x, y); return
        }
        dragPendingX = x; dragPendingY = y
        if (up) dragPendingUp = true
        if (!dragBusy) flushDrag()
    }

    private fun flushDrag() {
        val prev = dragStroke ?: return
        if (dragPendingX.isNaN() && !dragPendingUp) return
        val x = if (dragPendingX.isNaN()) dragLastX else dragPendingX
        val y = if (dragPendingY.isNaN()) dragLastY else dragPendingY
        val up = dragPendingUp
        dragPendingX = Float.NaN; dragPendingY = Float.NaN; dragPendingUp = false
        val now = SystemClock.uptimeMillis()
        val dur = (now - dragLastTime).coerceIn(8, 100)
        val s = try {
            prev.continueStroke(line(dragLastX, dragLastY, x, y), 0, dur, !up)
        } catch (_: Throwable) {
            dragStroke = null; return
        }
        dragLastX = x; dragLastY = y; dragLastTime = now
        dragStroke = if (up) null else s
        sendDrag(s)
    }

    private fun sendDrag(s: GestureDescription.StrokeDescription) {
        dragBusy = true
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                dragBusy = false
                flushDrag()
            }

            override fun onCancelled(d: GestureDescription?) {
                dragBusy = false
                dragStroke = null
            }
        }, main)
        if (!ok) { dragBusy = false; dragStroke = null }
    }

    // ---- keys and text ----

    private fun key(k: String) {
        when (k) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "lock" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            "power_dialog" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            "enter" -> focusedEditable()?.let {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    it.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
            "backspace" -> focusedEditable()?.let { n ->
                val cur = currentText(n)
                if (cur.isNotEmpty()) setText(n, cur.substring(0, cur.length - 1))
            }
        }
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return if (n != null && n.isEditable) n else null
    }

    private fun currentText(n: AccessibilityNodeInfo): String =
        if (n.isShowingHintText) "" else (n.text?.toString() ?: "")

    private fun setText(n: AccessibilityNodeInfo, s: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        val sel = Bundle()
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, s.length)
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, s.length)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    private fun typeText(s: String) {
        if (s.isEmpty()) return
        val n = focusedEditable() ?: return
        setText(n, currentText(n) + s)
    }
}
