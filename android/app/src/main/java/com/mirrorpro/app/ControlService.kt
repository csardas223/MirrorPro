package com.mirrorpro.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * "Mirror Pro control": performs taps, swipes, drags, global keys and text entry
 * requested by the paired browser. Coordinates arrive normalized 0..1.
 */
class ControlService : AccessibilityService() {

    /** Real display rectangle and the safe area inside system bars and cutouts (px). */
    data class DisplayGeometry(val w: Int, val h: Int, val safeLeft: Int, val safeTop: Int, val safeRight: Int, val safeBottom: Int)

    companion object {
        @Volatile var instance: ControlService? = null
            private set

        /** True while Trackpad mode is on (cursor on the phone screen). */
        @Volatile var trackpadOn = false
            private set

        /** Turn Trackpad mode on or off. Any thread. */
        fun setTrackpadMode(on: Boolean) {
            val svc = instance
            if (svc == null) {
                trackpadOn = false
                try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                return
            }
            svc.main.post { svc.applyTrackpad(on) }
        }

        /** Display size plus the safe rectangle (without status/navigation bars and cutouts). */
        fun displayGeometry(ctx: Context): DisplayGeometry {
            val (w, h) = displaySize(ctx)
            var l = 0
            var t = 0
            var r = w
            var b = h
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    val wm = ctx.getSystemService(WindowManager::class.java)
                    val ins = wm.maximumWindowMetrics.windowInsets
                        .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    val nl = ins.left.coerceAtLeast(0)
                    val nt = ins.top.coerceAtLeast(0)
                    val nr = ins.right.coerceAtLeast(0)
                    val nb = ins.bottom.coerceAtLeast(0)
                    if (w - nl - nr > w / 2 && h - nt - nb > h / 2) {
                        l = nl; t = nt; r = w - nr; b = h - nb
                    }
                } catch (_: Throwable) {
                }
            }
            return DisplayGeometry(w, h, l, t, r, b)
        }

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

    // Hover pointer overlay (shown on the phone while the Chromebook mouse is over the picture).
    private var hoverOverlay: HoverOverlay? = null
    private val hideHoverRunnable = Runnable { hoverOverlay?.hide() }

    // Trackpad mode overlay: cursor on the phone's own screen, whole screen is the touch surface.
    private var trackpadOverlay: TrackpadOverlay? = null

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
        cleanupOverlay()
        instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        cleanupOverlay()
        instance = null
        return super.onUnbind(intent)
    }

    private fun cleanupOverlay() {
        try { main.removeCallbacks(hideHoverRunnable) } catch (_: Throwable) {}
        try { hoverOverlay?.destroy() } catch (_: Throwable) {}
        hoverOverlay = null
        trackpadOn = false
        try { trackpadOverlay?.destroy() } catch (_: Throwable) {}
        trackpadOverlay = null
        try { MirrorService.trackpad(false) } catch (_: Throwable) {}
    }

    /** Hide the hover pointer now (called when mirroring stops). Any thread. */
    fun hideHover() {
        main.post {
            main.removeCallbacks(hideHoverRunnable)
            hoverOverlay?.hide()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post {
            try { hoverOverlay?.refreshSize() } catch (_: Throwable) {}
            try { trackpadOverlay?.refresh() } catch (_: Throwable) {}
        }
    }

    /** Show or hide the Trackpad mode cursor overlay. Main thread. */
    private fun applyTrackpad(on: Boolean) {
        if (on) {
            if (trackpadOn) {
                trackpadOverlay?.show()
                return
            }
            val ov = trackpadOverlay ?: TrackpadOverlay(this).also { trackpadOverlay = it }
            if (!ov.show()) {
                trackpadOn = false
                AppState.setStatus("Trackpad mode could not start (overlay blocked)")
                try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                return
            }
            trackpadOn = true
            main.removeCallbacks(hideHoverRunnable)
            hoverOverlay?.hide()
            try { MirrorService.trackpad(true) } catch (_: Throwable) {}
        } else {
            trackpadOn = false
            trackpadOverlay?.hide()
            try { MirrorService.trackpad(false) } catch (_: Throwable) {}
        }
        AppState.setStatus(AppState.status) // refresh the Trackpad mode button text in the app
    }

    // ---- gestures at the Trackpad cursor (called by TrackpadOverlay on the main thread) ----

    fun tapAt(x: Float, y: Float) { stroke(line(x, y, x, y), 60) }

    fun longPressAt(x: Float, y: Float) { stroke(line(x, y, x, y), 650) }

    fun dragDownAt(x: Float, y: Float) { dragDown(x, y) }

    fun dragMoveAt(x: Float, y: Float) { dragMove(x, y, false) }

    fun dragUpAt(x: Float, y: Float) { dragMove(x, y, true) }

    /** Two-finger scroll: dyPx > 0 means the fingers moved down, so the swipe goes down too. */
    fun scrollAt(x: Float, y: Float, dyPx: Float) {
        val (_, h) = displaySize(this)
        val y2 = (y + dyPx).coerceIn(1f, h - 2f)
        if (kotlin.math.abs(y2 - y) >= 4f) stroke(line(x, y, x, y2), 160)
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
            "ime" -> typeText(m.optString("s"))
            "hover" -> {
                if (trackpadOn) return
                val ov = hoverOverlay ?: HoverOverlay(this).also { hoverOverlay = it }
                if (m.optBoolean("on", true)) {
                    ov.show(m.optDouble("x", 0.5).toFloat(), m.optDouble("y", 0.5).toFloat())
                    main.removeCallbacks(hideHoverRunnable)
                    main.postDelayed(hideHoverRunnable, 1500)
                } else {
                    main.removeCallbacks(hideHoverRunnable)
                    ov.hide()
                }
            }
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
            "enter" -> focusedEditable()?.let { n ->
                // Multi-line fields get a newline; single-line ones get the keyboard's action (search, send, go).
                if (n.isMultiLine) typeText("\n")
                else if (android.os.Build.VERSION.SDK_INT >= 30) {
                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
            "send" -> main.postDelayed({ sendAction() }, 80) // let the app process the text just set
            "space" -> typeText(" ")
            "tab" -> focusedEditable()?.let { n ->
                if (n.isMultiLine) typeText("\t")
                else n.focusSearch(android.view.View.FOCUS_FORWARD)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            "backspace" -> deleteChar(before = true)
            "del" -> deleteChar(before = false)
            "arrow_left" -> moveCursor(-1)
            "arrow_right" -> moveCursor(1)
            "arrow_up", "arrow_down" -> focusedEditable()?.let { n ->
                val args = Bundle()
                args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE)
                args.putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN, false)
                n.performAction(
                    if (k == "arrow_up") AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY
                    else AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY, args
                )
            }
        }
    }

    /**
     * "Send" for messaging and AI apps: trigger the app's send action on the focused text field.
     * Multi-line fields (ChatGPT, WhatsApp, Messages) usually have a Send button next to the
     * field, so try that first; single-line fields use the keyboard action (ACTION_IME_ENTER).
     * Falls back to the other route when the first one is not available.
     */
    private fun sendAction() {
        val n = focusedEditable() ?: return
        if (n.isMultiLine && clickSendButton(n)) return
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val ok = try {
                n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (_: Throwable) { false }
            if (ok) return
        }
        clickSendButton(n)
    }

    private val sendLabel = Regex("\\b(send|enviar|senden|envoyer|invia|отправить)\\b")

    /** Find a clickable "Send" control near the focused field and click it. */
    private fun clickSendButton(field: AccessibilityNodeInfo): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val (screenW, screenH) = displaySize(this)
            val fr = Rect(); field.getBoundsInScreen(fr)
            val fx = (fr.left + fr.right) / 2f
            val fy = (fr.top + fr.bottom) / 2f
            var best: AccessibilityNodeInfo? = null
            var bestDist = Float.MAX_VALUE
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 1500) {
                val node = queue.removeFirst()
                seen++
                val kids = try { node.childCount } catch (_: Throwable) { 0 }
                for (i in 0 until kids) {
                    val c = try { node.getChild(i) } catch (_: Throwable) { null }
                    if (c != null) queue.add(c)
                }
                if (!node.isVisibleToUser || !node.isEnabled) continue
                val label = ((node.contentDescription?.toString() ?: "") + " " + (node.text?.toString() ?: "")).lowercase()
                if (label.isBlank() || !sendLabel.containsMatchIn(label) || label.contains("send to")) continue
                val clickable = clickableAncestor(node) ?: continue
                val r = Rect(); clickable.getBoundsInScreen(r)
                if (r.width() <= 0 || r.height() <= 0) continue
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                val d = kotlin.math.hypot((cx - fx).toDouble(), (cy - fy).toDouble()).toFloat()
                if (d < bestDist && d <= screenH * 0.75f) { bestDist = d; best = clickable }
            }
            val target = best ?: return false
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val r = Rect(); target.getBoundsInScreen(r)
            val cx = ((r.left + r.right) / 2f).coerceIn(1f, screenW - 2f)
            val cy = ((r.top + r.bottom) / 2f).coerceIn(1f, screenH - 2f)
            stroke(line(cx, cy, cx, cy), 60)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun clickableAncestor(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth <= 3) {
            if (cur.isClickable) return cur
            cur = try { cur.parent } catch (_: Throwable) { null }
            depth++
        }
        return null
    }

    /** Selection of an editable node, clamped to its text; (len, len) when unknown. */
    private fun selection(n: AccessibilityNodeInfo, len: Int): Pair<Int, Int> {
        var a = n.textSelectionStart
        var b = n.textSelectionEnd
        if (a < 0 || b < 0) { a = len; b = len }
        a = a.coerceIn(0, len); b = b.coerceIn(0, len)
        return Pair(minOf(a, b), maxOf(a, b))
    }

    private fun deleteChar(before: Boolean) {
        val n = focusedEditable() ?: return
        val cur = currentText(n)
        val (a, b) = selection(n, cur.length)
        if (a != b) { setText(n, cur.removeRange(a, b), a); return }
        if (before && a > 0) {
            val from = Character.offsetByCodePoints(cur, a, -1)
            setText(n, cur.removeRange(from, a), from)
        } else if (!before && a < cur.length) {
            val to = Character.offsetByCodePoints(cur, a, 1)
            setText(n, cur.removeRange(a, to), a)
        }
    }

    private fun moveCursor(d: Int) {
        val n = focusedEditable() ?: return
        val cur = currentText(n)
        val (a, b) = selection(n, cur.length)
        val pos = when {
            a != b -> if (d < 0) a else b
            d < 0 && a > 0 -> Character.offsetByCodePoints(cur, a, -1)
            d > 0 && a < cur.length -> Character.offsetByCodePoints(cur, a, 1)
            else -> a
        }
        select(n, pos)
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (n == null || !n.isEditable) return null
        n.refresh() // fresh text and cursor even when keys arrive quickly
        return n
    }

    private fun currentText(n: AccessibilityNodeInfo): String =
        if (n.isShowingHintText) "" else (n.text?.toString() ?: "")

    private fun setText(n: AccessibilityNodeInfo, s: String, cursor: Int = s.length) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        select(n, cursor.coerceIn(0, s.length))
    }

    private fun select(n: AccessibilityNodeInfo, pos: Int) {
        val sel = Bundle()
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    /** Insert at the cursor (replacing any selection) in the focused field. */
    private fun typeText(s: String) {
        if (s.isEmpty()) return
        val n = focusedEditable() ?: return
        val cur = currentText(n)
        val (a, b) = selection(n, cur.length)
        setText(n, cur.substring(0, a) + s + cur.substring(b), a + s.length)
    }
}
