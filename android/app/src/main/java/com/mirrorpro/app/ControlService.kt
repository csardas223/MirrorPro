package com.mirrorpro.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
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
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * "Mirror Pro control": performs taps, swipes, drags, global keys and text entry
 * requested by the paired browser. Coordinates arrive normalized 0..1.
 */
class ControlService : AccessibilityService() {

    /** Real display rectangle (kept for compatibility; always the full display). */
    data class DisplayGeometry(val w: Int, val h: Int, val safeLeft: Int, val safeTop: Int, val safeRight: Int, val safeBottom: Int)

    companion object {
        private const val DRAG_WATCHDOG_MS = 3000L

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

        /** Full real display size (including navigation bar and cutout). */
        fun displayGeometry(ctx: Context): DisplayGeometry {
            val (w, h) = displaySize(ctx)
            return DisplayGeometry(w, h, 0, 0, w, h)
        }

        /** True when "Mirror Pro control" is on, also for the short component form some phones store. */
        fun isEnabled(ctx: Context): Boolean {
            val want = ComponentName(ctx, ControlService::class.java)
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { entry ->
                val e = entry.trim()
                if (e.isEmpty()) return@any false
                if (e.equals(want.flattenToString(), true)) return@any true
                if (e.equals(want.flattenToShortString(), true)) return@any true
                val cn = ComponentName.unflattenFromString(e)
                cn != null && cn.packageName.equals(want.packageName, true) && cn.className.equals(want.className, true)
            }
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
    private var motionCaptureOn = false

    // Drag state (continued strokes).
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragBusy = false
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragLastTime = 0L
    private var dragPendingX = Float.NaN
    private var dragPendingY = Float.NaN
    private var dragPendingUp = false

    private val dragWatchdog = object : Runnable {
        override fun run() {
            if (dragStroke != null && SystemClock.uptimeMillis() - dragLastTime > DRAG_WATCHDOG_MS) {
                // The finger stayed "down" with no movement and no end: end it cleanly.
                forceEndDrag()
                return
            }
            if (dragStroke != null || dragBusy) main.postDelayed(this, 500L)
        }
    }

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
        try { main.removeCallbacks(dragWatchdog) } catch (_: Throwable) {}
        try { hoverOverlay?.destroy() } catch (_: Throwable) {}
        hoverOverlay = null
        trackpadOn = false
        try { trackpadOverlay?.destroy() } catch (_: Throwable) {}
        trackpadOverlay = null
        stopMotionCapture()
        stopDragState()
        try { MirrorService.trackpad(false) } catch (_: Throwable) {}
    }

    /** Hide the hover pointer now (called when mirroring stops). Any thread. */
    fun hideHover() {
        main.post {
            main.removeCallbacks(hideHoverRunnable)
            hoverOverlay?.hide()
        }
    }

    /** Cancel any stuck drag (called when the browser disconnects). Any thread. */
    fun cancelDrag() {
        main.post { forceEndDrag() }
    }

    /**
     * Request touchscreen motion events on Android 14+ (API 34) so the trackpad cursor overlay
     * can stay FLAG_NOT_TOUCHABLE the whole time. Returns false when unsupported, when touch
     * exploration is on, or on any error: the caller then uses the touchable overlay fallback.
     */
    fun startMotionCapture(): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return try {
            val am = getSystemService(AccessibilityManager::class.java)
            if (am?.isTouchExplorationEnabled == true) return false
            val info = serviceInfo ?: return false
            if ((info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE) != 0) return false
            info.motionEventSources = InputDevice.SOURCE_TOUCHSCREEN
            setServiceInfo(info)
            motionCaptureOn = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Stop capturing touchscreen motion events (normal touches go to the phone again). Main thread. */
    fun stopMotionCapture() {
        if (Build.VERSION.SDK_INT < 34) { motionCaptureOn = false; return }
        if (!motionCaptureOn) return
        motionCaptureOn = false
        try {
            val info = serviceInfo ?: return
            info.motionEventSources = 0
            setServiceInfo(info)
        } catch (_: Throwable) {
        }
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (Build.VERSION.SDK_INT >= 34 && trackpadOn) {
            try {
                trackpadOverlay?.onMotionEvent(event)
            } catch (_: Throwable) {
            }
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
            stopMotionCapture()
            try { MirrorService.trackpad(false) } catch (_: Throwable) {}
        }
        AppState.setStatus(AppState.status) // refresh the Trackpad mode button text in the app
    }

    // ---- gestures at the Trackpad cursor / touch mode (called on the main thread) ----

    /**
     * Tap at screen pixels (x, y). First hit-tests clickable nodes under the point across ALL
     * interactive windows (application, system, IME, install dialog; skips our own overlay) and
     * clicks the clickable node or its clickable parent with ACTION_CLICK. Raw touch still works
     * in normal apps and system windows when no node is clicked.
     */
    fun tapAt(x: Float, y: Float) {
        if (tryNodeClickAt(x, y)) return
        stroke(line(x, y, x, y), 60)
    }

    fun longPressAt(x: Float, y: Float) { stroke(line(x, y, x, y), 650) }

    fun dragDownAt(x: Float, y: Float) { dragDown(x, y) }

    fun dragMoveAt(x: Float, y: Float) { dragMove(x, y, false) }

    fun dragUpAt(x: Float, y: Float) { dragMove(x, y, true) }

    /** Two-finger scroll at the trackpad cursor: dyPx > 0 means the fingers moved down. */
    fun scrollAt(x: Float, y: Float, dyPx: Float) {
        val (_, h) = displaySize(this)
        val y2 = (y + dyPx).coerceIn(1f, h - 2f)
        if (abs(y2 - y) >= 4f) stroke(line(x, y, x, y2), 160)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Entry point for input messages; may be called from any thread. */
    fun handle(m: JSONObject) {
        main.post {
            try {
                handleOnMain(m, null)
            } catch (_: Throwable) {
            }
        }
    }

    /** Verified Send routine from the page ({t:"send", id}); replies {t:"send", id, ok, how, err}. */
    fun handleSend(m: JSONObject, reply: (JSONObject) -> Unit) {
        main.post {
            try {
                SendJob(m, reply).start()
            } catch (_: Throwable) {
                try {
                    reply(JSONObject().put("t", "send").put("id", m.optString("id"))
                        .put("ok", false).put("how", "").put("err", "send_failed"))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun px(m: JSONObject, kx: String, ky: String): Pair<Float, Float> {
        val (w, h) = displaySize(this)
        val x = (m.optDouble(kx, 0.5).coerceIn(0.0, 1.0) * (w - 1)).toFloat()
        val y = (m.optDouble(ky, 0.5).coerceIn(0.0, 1.0) * (h - 1)).toFloat()
        return Pair(x, y)
    }

    private fun handleOnMain(m: JSONObject, reply: ((JSONObject) -> Unit)?) {
        when (m.optString("t")) {
            "tap" -> { val (x, y) = px(m, "x", "y"); tapAt(x, y) }
            "long" -> { val (x, y) = px(m, "x", "y"); longPressAt(x, y) }
            "swipe" -> {
                val (x1, y1) = px(m, "x1", "y1"); val (x2, y2) = px(m, "x2", "y2")
                stroke(line(x1, y1, x2, y2), m.optLong("ms", 250).coerceIn(30, 5000))
            }
            "down" -> { val (x, y) = px(m, "x", "y"); dragDown(x, y) }
            "move" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, false) }
            "up" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, true) }
            "key" -> key(m.optString("k"), reply)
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

    // ---- node click fallback across all interactive windows ----

    private val systemPackages = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
        "com.samsung.android.packageinstaller",
        "com.android.packageinstaller.handheld",
        "com.google.android.permissioncontroller.pixel",
    )

    private fun isSystemPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (pkg in systemPackages) return true
        return pkg == "android" || pkg.contains("installer") || pkg.contains("permissioncontroller") || pkg.contains("settings")
    }

    private fun windowPackage(win: AccessibilityWindowInfo): String {
        return try {
            win.root?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * True when a clickable node (or its clickable parent) under (x, y) in ANY interactive window
     * was clicked. System / installer / IME windows are tried first, then application windows.
     * Our own overlay windows are skipped. Nodes are refreshed before the click.
     */
    private fun tryNodeClickAt(x: Float, y: Float): Boolean {
        val wins = try { windows } catch (_: Throwable) { null } ?: return false
        val ordered = wins.sortedByDescending { w ->
            when {
                w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD -> 3
                w.type == AccessibilityWindowInfo.TYPE_SYSTEM -> 2
                isSystemPackage(windowPackage(w)) -> 2
                else -> 0
            }
        }
        for (win in ordered) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val pkg = windowPackage(win)
            if (pkg == packageName) continue // never hit-test our own windows
            val root = try { win.root } catch (_: Throwable) { null } ?: continue
            val target = findClickableAt(root, x, y) ?: continue
            try {
                target.refresh()
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /** Find the innermost enabled, visible, clickable node (or close clickable parent) under the point. */
    private fun findClickableAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        val r = Rect()
        while (queue.isNotEmpty() && seen < 2400) {
            val n = queue.removeFirst()
            seen++
            val kids = try { n.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until kids) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null) queue.add(c)
            }
            val visible = try { n.isVisibleToUser } catch (_: Throwable) { false }
            if (!visible) continue
            try { n.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.width() <= 0 || r.height() <= 0) continue
            if (x < r.left || x > r.right || y < r.top || y > r.bottom) continue
            // Walk from this node up to a clickable enabled parent (max 5 levels).
            var cur: AccessibilityNodeInfo? = n
            var depth = 0
            while (cur != null && depth <= 5) {
                val clickable = try { cur.isClickable } catch (_: Throwable) { false }
                val enabled = try { cur.isEnabled } catch (_: Throwable) { false }
                if (clickable && enabled) {
                    val cr = Rect()
                    try { cur.getBoundsInScreen(cr) } catch (_: Throwable) { break }
                    if (cr.width() > 0 && cr.height() > 0 && x >= cr.left && x <= cr.right && y >= cr.top && y <= cr.bottom) {
                        val area = cr.width().toLong() * cr.height().toLong()
                        if (area < bestArea) {
                            bestArea = area
                            best = cur
                        }
                    }
                    break
                }
                val par = try { cur.parent } catch (_: Throwable) { null }
                cur = par
                depth++
            }
        }
        return best
    }

    private fun line(x1: Float, y1: Float, x2: Float, y2: Float) = Path().apply {
        moveTo(x1, y1); if (x1 != x2 || y1 != y2) lineTo(x2, y2)
    }

    private fun stroke(p: Path, ms: Long) {
        stopDragState() // a normal gesture cancels any drag
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms)).build()
        dispatchGesture(g, null, null)
    }

    // ---- drag with continued strokes (API 26+) ----

    private fun dragDown(x: Float, y: Float) {
        main.removeCallbacks(dragWatchdog)
        dragPendingX = Float.NaN; dragPendingY = Float.NaN; dragPendingUp = false
        dragLastX = x; dragLastY = y; dragLastTime = SystemClock.uptimeMillis()
        val s = GestureDescription.StrokeDescription(line(x, y, x, y), 0, 1, true)
        dragStroke = s
        sendDrag(s)
        main.postDelayed(dragWatchdog, 500L)
    }

    private fun dragMove(x: Float, y: Float, up: Boolean) {
        if (dragStroke == null) {
            if (up) return
            dragDown(x, y); return
        }
        dragPendingX = x; dragPendingY = y
        if (up) dragPendingUp = true
        dragLastTime = SystemClock.uptimeMillis()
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
        if (dragStroke == null) main.removeCallbacks(dragWatchdog)
    }

    private fun sendDrag(s: GestureDescription.StrokeDescription) {
        dragBusy = true
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                dragBusy = false
                flushDrag()
                if (dragStroke == null) main.removeCallbacks(dragWatchdog)
            }

            override fun onCancelled(d: GestureDescription?) {
                dragBusy = false
                dragStroke = null
                main.removeCallbacks(dragWatchdog)
            }
        }, main)
        if (!ok) { dragBusy = false; dragStroke = null; main.removeCallbacks(dragWatchdog) }
    }

    private fun stopDragState() {
        main.removeCallbacks(dragWatchdog)
        dragStroke = null
        dragBusy = false
        dragPendingX = Float.NaN
        dragPendingY = Float.NaN
        dragPendingUp = false
    }

    /** End a stuck drag and cancel its touch stream with a tiny tap gesture. Main thread. */
    private fun forceEndDrag() {
        val had = dragStroke != null || dragBusy
        val x = dragLastX
        val y = dragLastY
        stopDragState()
        if (had) {
            try {
                val (w, h) = displaySize(this)
                val cx = x.coerceIn(1f, (w - 2).toFloat())
                val cy = y.coerceIn(1f, (h - 2).toFloat())
                val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(line(cx, cy, cx, cy), 0, 60)).build()
                dispatchGesture(g, null, null)
            } catch (_: Throwable) {
            }
        }
    }

    // ---- keys and text ----

    private fun key(k: String, reply: ((JSONObject) -> Unit)? = null) {
        when (k) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "lock" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            "power_dialog" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            "enter" -> {
                val n = focusedEditable()
                if (n != null) {
                    // Multi-line fields get a newline; single-line ones get the keyboard's action (search, send, go).
                    if (n.isMultiLine) typeText("\n")
                    else if (Build.VERSION.SDK_INT >= 30) {
                        n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    } else {
                        // API 29 has no ACTION_IME_ENTER: run the verified Send routine instead.
                        SendJob(JSONObject(), {}).start()
                    }
                }
            }
            "send" -> SendJob(JSONObject(), reply ?: {}).start()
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
     * Verified Send routine for messaging and AI apps (ChatGPT, Freebuff, WhatsApp, Messages...).
     * Tries routes in the order from [SendPlanner.routeOrder] and verifies after each action that
     * the field really cleared or changed; a true return from ACTION_IME_ENTER is not trusted.
     * Background taps go straight to the button and never move the touch-mode hover cursor.
     */
    private inner class SendJob(private val m: JSONObject, private val reply: (JSONObject) -> Unit) {
        private val id = m.optString("id")
        private val routes = ArrayList<SendPlanner.Route>(3)
        private var before: String? = null
        private var fieldTries = 0
        private var buttonTries = 0
        private var finished = false
        private var lastErr = "no_button"

        fun start() {
            val text = m.optString("s")
            if (text.isNotEmpty()) {
                typeText(text)
                main.postDelayed({ begin() }, 180L)
            } else {
                begin()
            }
        }

        private fun begin() {
            val f = focusedEditable()
            if (f == null) {
                if (++fieldTries < 3) {
                    main.postDelayed({ begin() }, 100L)
                } else {
                    finish(false, "", "no_field")
                }
                return
            }
            try { f.refresh() } catch (_: Throwable) {}
            before = currentText(f)
            val imeOk = Build.VERSION.SDK_INT >= 30 && try {
                f.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
            } catch (_: Throwable) {
                false
            }
            routes.addAll(SendPlanner.routeOrder(f.isMultiLine, imeOk))
            nextRoute()
        }

        private fun nextRoute() {
            if (finished) return
            if (routes.isEmpty()) {
                finish(false, "", lastErr)
                return
            }
            when (routes.removeAt(0)) {
                SendPlanner.Route.IME_ACTION -> tryImeAction()
                SendPlanner.Route.SEND_BUTTON -> tryButton()
                SendPlanner.Route.IME_KEY -> tryImeKey()
            }
        }

        private fun finish(ok: Boolean, how: String, err: String) {
            if (finished) return
            finished = true
            try {
                reply(JSONObject().put("t", "send").put("id", id).put("ok", ok).put("how", how).put("err", err))
            } catch (_: Throwable) {
            }
        }

        /** Wait, then check that the focused editable cleared, changed or disappeared. */
        private fun verifyAfter(delayMs: Long, how: String, onFail: () -> Unit) {
            main.postDelayed({
                if (finished) return@postDelayed
                val f = focusedEditable()
                val gone = f == null
                val after = if (f != null) {
                    try { f.refresh() } catch (_: Throwable) {}
                    currentText(f)
                } else null
                if (SendPlanner.verified(before, after, gone)) finish(true, how, "") else onFail()
            }, delayMs)
        }

        private fun tryImeAction() {
            if (finished) return
            val f = focusedEditable()
            if (f == null) { lastErr = "no_field"; nextRoute(); return }
            val ok = try {
                f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                lastErr = "ime_no_effect"
                nextRoute(); return
            }
            // Compose often returns true and does nothing: verify, then try the next route.
            verifyAfter(280L, "ime") {
                lastErr = "ime_no_effect"
                nextRoute()
            }
        }

        private fun tryButton() {
            if (finished) return
            val f = focusedEditable()
            if (f == null) { lastErr = "no_field"; nextRoute(); return }
            try { f.refresh() } catch (_: Throwable) {}
            val fr = Rect()
            try { f.getBoundsInScreen(fr) } catch (_: Throwable) { lastErr = "no_button"; nextRoute(); return }
            val root = try { rootInActiveWindow } catch (_: Throwable) { null }
            if (root == null) {
                retryButton(); return
            }
            val (sw, sh) = displaySize(this@ControlService)
            val fld = SendPlanner.Field(fr.left, fr.top, fr.right, fr.bottom, f.isMultiLine)
            val targets = ArrayList<AccessibilityNodeInfo>()
            val cands = collectSendCandidates(root, f, targets)
            val best = SendPlanner.pickBest(fld, sw, sh, cands)
            if (best == null) {
                retryButton(); return
            }
            buttonTries = 0
            val target = targets.getOrNull(best.candidate.index)
            if (target == null) {
                retryButton(); return
            }
            val ok = try {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                // ACTION_CLICK returned true: never raw-tap after it (that could send twice).
                verifyAfter(250L, "button") {
                    lastErr = "click_failed"
                    nextRoute()
                }
            } else {
                val r = Rect()
                try { target.getBoundsInScreen(r) } catch (_: Throwable) {}
                val cx = ((r.left + r.right) / 2f).coerceIn(1f, (sw - 2).toFloat())
                val cy = ((r.top + r.bottom) / 2f).coerceIn(1f, (sh - 2).toFloat())
                stroke(line(cx, cy, cx, cy), 60L)
                verifyAfter(300L, "tap") {
                    lastErr = "tap_no_effect"
                    nextRoute()
                }
            }
        }

        private fun retryButton() {
            if (++buttonTries < 3) {
                main.postDelayed({ tryButton() }, 120L)
            } else {
                lastErr = "no_button"
                nextRoute()
            }
        }

        private fun tryImeKey() {
            if (finished) return
            val imeWin = try {
                windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            } catch (_: Throwable) {
                null
            }
            if (imeWin == null) {
                lastErr = "ime_no_effect"
                finish(false, "", lastErr)
                return
            }
            val (sw, sh) = displaySize(this@ControlService)
            val wr = Rect()
            try { imeWin.getBoundsInScreen(wr) } catch (_: Throwable) {}
            val keyNode = try { imeWin.root?.let { findImeKey(it) } } catch (_: Throwable) { null }
            val cx: Float
            val cy: Float
            if (keyNode != null) {
                val r = Rect()
                try { keyNode.getBoundsInScreen(r) } catch (_: Throwable) {}
                cx = ((r.left + r.right) / 2f).coerceIn(1f, (sw - 2).toFloat())
                cy = ((r.top + r.bottom) / 2f).coerceIn(1f, (sh - 2).toFloat())
            } else {
                // Fallback: bottom-right of the keyboard window, where Enter/Send usually sits.
                cx = (wr.right - wr.width() * 0.12f).coerceIn(1f, (sw - 2).toFloat())
                cy = (wr.bottom - wr.height() * 0.12f).coerceIn(1f, (sh - 2).toFloat())
            }
            stroke(line(cx, cy, cx, cy), 60L)
            verifyAfter(300L, "ime_key") {
                lastErr = "ime_no_effect"
                finish(false, "", lastErr)
            }
        }
    }

    /**
     * Collect visible nodes with a Send-like label around the focused field. Skips editable
     * nodes, the field itself and its ancestors/descendants, and clickable parents that are
     * editable or related to the field.
     */
    private fun collectSendCandidates(
        root: AccessibilityNodeInfo,
        field: AccessibilityNodeInfo,
        targets: MutableList<AccessibilityNodeInfo>,
    ): List<SendPlanner.Candidate> {
        val out = ArrayList<SendPlanner.Candidate>()
        val fieldAnc = ArrayList<AccessibilityNodeInfo>()
        var a: AccessibilityNodeInfo? = field
        var ad = 0
        while (ad <= 8) {
            val cur = a ?: break
            fieldAnc.add(cur)
            a = try { cur.parent } catch (_: Throwable) { null }
            ad++
        }
        fun related(n: AccessibilityNodeInfo): Boolean {
            if (fieldAnc.any { it == n }) return true
            var c: AccessibilityNodeInfo? = n
            var depth = 0
            while (depth <= 8) {
                val cur = c ?: break
                if (cur == field) return true
                c = try { cur.parent } catch (_: Throwable) { null }
                depth++
            }
            return false
        }
        fun clickableTarget(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            var c: AccessibilityNodeInfo? = n
            var depth = 0
            while (depth <= 5) {
                val cur = c ?: break
                if (try { cur.isClickable } catch (_: Throwable) { false }) return cur
                c = try { cur.parent } catch (_: Throwable) { null }
                depth++
            }
            return null
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 1800) {
            val node = queue.removeFirst()
            seen++
            val kids = try { node.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until kids) {
                val c = try { node.getChild(i) } catch (_: Throwable) { null }
                if (c != null) queue.add(c)
            }
            val visible = try { node.isVisibleToUser } catch (_: Throwable) { false }
            val enabled = try { node.isEnabled } catch (_: Throwable) { false }
            val editable = try { node.isEditable } catch (_: Throwable) { false }
            if (!visible || !enabled || editable) continue
            if (related(node)) continue
            val desc = try { node.contentDescription?.toString() ?: "" } catch (_: Throwable) { "" }
            val text = try { node.text?.toString() ?: "" } catch (_: Throwable) { "" }
            if (!SendPlanner.matchesLabel(desc, text, editable)) continue
            val target = clickableTarget(node) ?: continue
            val tEditable = try { target.isEditable } catch (_: Throwable) { false }
            val tEnabled = try { target.isEnabled } catch (_: Throwable) { false }
            if (tEditable || !tEnabled || related(target)) continue
            val r = Rect()
            try { target.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.width() <= 0 || r.height() <= 0) continue
            val idx = out.size
            out.add(SendPlanner.Candidate(idx, desc, text, r.left, r.top, r.right, r.bottom, true, enabled, visible, editable, false, tEditable))
            targets.add(target)
        }
        return out
    }

    private fun findImeKey(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val keys = listOf("enter", "send", "done", "go", "search", "action", "return", "submit")
        var best: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 1200) {
            val n = queue.removeFirst()
            seen++
            val kids = try { n.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until kids) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null) queue.add(c)
            }
            val vis = try { n.isVisibleToUser } catch (_: Throwable) { false }
            if (!vis) continue
            val label = ((try { n.contentDescription?.toString() ?: "" } catch (_: Throwable) { "" }) + " " +
                (try { n.viewIdResourceName ?: "" } catch (_: Throwable) { "" })).lowercase()
            if (keys.none { label.contains(it) }) continue
            val r = Rect()
            try { n.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.width() <= 0 || r.height() <= 0) continue
            best = n
        }
        return best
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
