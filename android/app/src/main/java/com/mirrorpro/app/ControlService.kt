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
import java.util.concurrent.Executors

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

        /**
         * Turn Trackpad mode on or off. Any thread. [done] runs on the main thread with the REAL
         * result once the overlay is applied (audit M9: the page must get tp_ok only after the
         * mode is really on, not before). For on=false the result is true when the mode is off.
         */
        fun setTrackpadModeResult(on: Boolean, done: (Boolean) -> Unit) {
            val svc = instance
            if (svc == null) {
                trackpadOn = false
                try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                try { done(!on) } catch (_: Throwable) {}
                return
            }
            val run = Runnable {
                val ok = try { svc.applyTrackpad(on) } catch (_: Throwable) { false }
                try { done(if (on) ok else true) } catch (_: Throwable) {}
            }
            if (!svc.main.post(run)) {
                try { done(!on) } catch (_: Throwable) {}
            }
        }

        /** Turn Trackpad mode on or off. Any thread. */
        fun setTrackpadMode(on: Boolean) {
            setTrackpadModeResult(on) {}
        }

        /** Full real display size (including navigation bar and cutout). */
        fun displayGeometry(ctx: Context): DisplayGeometry {
            val (w, h) = displaySize(ctx)
            return DisplayGeometry(w, h, 0, 0, w, h)
        }

        /**
         * Best-effort display id of a MotionEvent. getDisplayId() is public on newer releases
         * and hidden on API 34; if unavailable, treat the event as the default display and let
         * the DisplayListener / configuration auto-off handle cover-display changes.
         */
        fun motionDisplayId(e: MotionEvent): Int {
            return try {
                val m = MotionEvent::class.java.getMethod("getDisplayId")
                (m.invoke(e) as? Int) ?: Display.DEFAULT_DISPLAY
            } catch (_: Throwable) {
                Display.DEFAULT_DISPLAY
            }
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
            // Audit L3: the default display can be null during a fold/display change. Never crash
            // (a throw here used to make the trackpad overlay fail permanently).
            try {
                val dm = ctx.getSystemService(DisplayManager::class.java)
                val d = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                if (d != null) {
                    val m = DisplayMetrics()
                    @Suppress("DEPRECATION") d.getRealMetrics(m)
                    if (m.widthPixels > 0 && m.heightPixels > 0) return Pair(m.widthPixels, m.heightPixels)
                }
            } catch (_: Throwable) {
            }
            return try {
                val fm = ctx.resources.displayMetrics
                Pair(fm.widthPixels.coerceAtLeast(1), fm.heightPixels.coerceAtLeast(1))
            } catch (_: Throwable) {
                Pair(1, 1)
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    // Hover pointer overlay (shown on the phone while the Chromebook mouse is over the picture).
    // Hover updates are coalesced: the input thread only stores the newest point and queues one
    // main-thread runnable, so a busy main thread never replays stale cursor positions.
    private var hoverOverlay: HoverOverlay? = null
    private val hideHoverRunnable = Runnable { hoverOverlay?.hide() }
    @Volatile private var hoverWantOn = false
    @Volatile private var hoverX = 0.5f
    @Volatile private var hoverY = 0.5f
    @Volatile private var hoverQueued = false
    private val hoverApply = Runnable {
        hoverQueued = false
        try { applyHover() } catch (_: Throwable) {}
    }

    // Only one SendJob runs at a time (main thread only).
    private var activeSend: SendJob? = null

    private enum class VerifyState { CLEARED, CHANGED, UNCHANGED }

    // Trackpad mode overlay: cursor on the phone's own screen, whole screen is the touch surface.
    private var trackpadOverlay: TrackpadOverlay? = null
    private var motionCaptureOn = false
    private var touchExplorationListener: AccessibilityManager.TouchExplorationStateChangeListener? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private val nodeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mirrorpro-nodeclick").apply { isDaemon = true }
    }

    // Drag state (continued strokes).
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragBusy = false
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragLastTime = 0L
    private var dragPendingX = Float.NaN
    private var dragPendingY = Float.NaN
    private var dragPendingUp = false
    /** M7: every dispatched drag segment gets a new generation; stale callbacks are ignored. */
    private var dragGen = 0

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

    override fun onCreate() {
        super.onCreate()
        registerTrackpadListeners()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // The accessibility framework resets motionEventSources when the service (re)connects.
        motionCaptureOn = false
        registerTrackpadListeners()
        AppState.setStatus(AppState.status) // poke UI
    }

    /**
     * Audit H3/L1/M5: turn Trackpad mode off automatically when touch exploration starts or the
     * active display changes (fold/cover display), so the service never swallows normal touches.
     */
    private fun registerTrackpadListeners() {
        if (touchExplorationListener == null) {
            try {
                val am = getSystemService(AccessibilityManager::class.java)
                val l = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
                    if (enabled) main.post { turnOffTrackpad("Trackpad mode off: touch exploration is on") }
                }
                am?.addTouchExplorationStateChangeListener(l)
                touchExplorationListener = l
            } catch (_: Throwable) {
            }
        }
        if (displayListener == null) {
            try {
                val dm = getSystemService(DisplayManager::class.java)
                val l = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) {
                        if (trackpadOn) main.post { turnOffTrackpad("Trackpad mode off: display changed") }
                    }
                    override fun onDisplayRemoved(displayId: Int) {
                        if (trackpadOn) main.post { turnOffTrackpad("Trackpad mode off: display changed") }
                    }
                    override fun onDisplayChanged(displayId: Int) {
                        if (displayId == Display.DEFAULT_DISPLAY) {
                            main.post {
                                try { hoverOverlay?.refreshSize() } catch (_: Throwable) {}
                                try { trackpadOverlay?.refresh() } catch (_: Throwable) {}
                            }
                        }
                    }
                }
                dm?.registerDisplayListener(l, main)
                displayListener = l
            } catch (_: Throwable) {
            }
        }
    }

    private fun unregisterTrackpadListeners() {
        try {
            touchExplorationListener?.let {
                getSystemService(AccessibilityManager::class.java)?.removeTouchExplorationStateChangeListener(it)
            }
        } catch (_: Throwable) {
        }
        touchExplorationListener = null
        try {
            displayListener?.let { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        } catch (_: Throwable) {
        }
        displayListener = null
    }

    override fun onDestroy() {
        unregisterTrackpadListeners()
        try { nodeExec.shutdownNow() } catch (_: Throwable) {}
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
        try { main.removeCallbacks(hoverApply) } catch (_: Throwable) {}
        hoverQueued = false
        hoverWantOn = false
        cancelActiveSendOnMain()
        try { hoverOverlay?.destroy() } catch (_: Throwable) {}
        hoverOverlay = null
        trackpadOn = false
        try { trackpadOverlay?.destroy() } catch (_: Throwable) {}
        trackpadOverlay = null
        stopMotionCapture()
        motionCaptureOn = false // unbind/destroy: the framework resets motionEventSources
        stopDragState()
        try { MirrorService.trackpad(false) } catch (_: Throwable) {}
    }

    /** Hide the hover pointer now (called when mirroring stops or the link drops). Any thread. */
    fun hideHover() {
        main.post {
            hoverWantOn = false
            main.removeCallbacks(hideHoverRunnable)
            hoverOverlay?.hide()
        }
    }

    /** Cancel any stuck drag (called when the browser disconnects). Any thread. */
    fun cancelDrag() {
        main.post {
            try { trackpadOverlay?.cancelActiveGesture() } catch (_: Throwable) {}
            forceEndDrag()
        }
    }

    /** Cancel a running verified Send job (called on cleanup/Stop). Any thread. */
    fun cancelSendJob() {
        main.post { cancelActiveSendOnMain() }
    }

    private fun cancelActiveSendOnMain() {
        val job = activeSend
        activeSend = null
        try { job?.cancel() } catch (_: Throwable) {}
    }

    /** Any thread: keep only the newest hover point and queue one main-thread apply. */
    private fun queueHover(m: JSONObject) {
        val on = m.optBoolean("on", true)
        hoverWantOn = on
        if (on) {
            hoverX = m.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f)
            hoverY = m.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f)
        }
        if (!hoverQueued) {
            hoverQueued = true
            if (!main.post(hoverApply)) hoverQueued = false
        }
    }

    /** Main thread: apply only the newest coalesced hover point. */
    private fun applyHover() {
        main.removeCallbacks(hideHoverRunnable)
        if (trackpadOn) { hoverOverlay?.hide(); return }
        if (!hoverWantOn) {
            hoverOverlay?.hide()
            return
        }
        val ov = hoverOverlay ?: HoverOverlay(this).also { hoverOverlay = it }
        ov.show(hoverX, hoverY)
        main.postDelayed(hideHoverRunnable, 1500)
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

    /** True while SOURCE_TOUCHSCREEN motion capture is active (used by the overlay on re-show). */
    fun isMotionCaptureActive(): Boolean = motionCaptureOn

    /**
     * Stop capturing touchscreen motion events (normal touches go to the phone again). Main thread.
     * Audit M10: clear [motionCaptureOn] only after the reset really succeeded. If the reset fails
     * (or serviceInfo is null), keep the flag so the next apply/hide retries; capture is not left
     * on with no overlay. cleanupOverlay()/onServiceConnected() reset it when the service leaves.
     */
    fun stopMotionCapture() {
        if (Build.VERSION.SDK_INT < 34) { motionCaptureOn = false; return }
        if (!motionCaptureOn) return
        try {
            val info = serviceInfo ?: return
            info.motionEventSources = 0
            setServiceInfo(info)
            motionCaptureOn = false
        } catch (_: Throwable) {
            // Keep motionCaptureOn = true: the next hide/apply retries the reset.
        }
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (Build.VERSION.SDK_INT >= 34 && trackpadOn) {
            // Audit M5: ignore touches from a cover/other display, and turn Trackpad mode off so
            // the cover display is not left unresponsive.
            if (motionDisplayId(event) != Display.DEFAULT_DISPLAY) {
                main.post { turnOffTrackpad("Trackpad mode off: display changed") }
                return
            }
            try {
                trackpadOverlay?.onMotionEvent(event)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post {
            try {
                val am = getSystemService(AccessibilityManager::class.java)
                if (trackpadOn && am?.isTouchExplorationEnabled == true) {
                    turnOffTrackpad("Trackpad mode off: touch exploration is on")
                    return@post
                }
            } catch (_: Throwable) {
            }
            try { hoverOverlay?.refreshSize() } catch (_: Throwable) {}
            try { trackpadOverlay?.refresh() } catch (_: Throwable) {}
        }
    }

    /** Turn Trackpad mode off (main thread) after touch exploration/display change/lock/disconnect. */
    private fun turnOffTrackpad(reason: String?) {
        if (!trackpadOn && trackpadOverlay == null) return
        try { applyTrackpad(false) } catch (_: Throwable) {}
        if (reason != null) AppState.setStatus(reason)
    }

    /** Show or hide the Trackpad mode cursor overlay. Main thread. Returns the REAL result. */
    private fun applyTrackpad(on: Boolean): Boolean {
        if (on) {
            val am = try { getSystemService(AccessibilityManager::class.java) } catch (_: Throwable) { null }
            if (am?.isTouchExplorationEnabled == true) {
                trackpadOn = false
                try { trackpadOverlay?.hide() } catch (_: Throwable) {}
                stopMotionCapture()
                try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                AppState.setStatus("Trackpad mode needs touch exploration off")
                return false
            }
            if (trackpadOn) {
                val ok = try { trackpadOverlay?.show() ?: false } catch (_: Throwable) { false }
                if (!ok) {
                    trackpadOn = false
                    try { trackpadOverlay?.hide() } catch (_: Throwable) {}
                    AppState.setStatus("Trackpad mode could not start (overlay blocked)")
                    try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                    return false
                }
                return true
            }
            val ov = trackpadOverlay ?: TrackpadOverlay(this).also { trackpadOverlay = it }
            val ok = try { ov.show() } catch (_: Throwable) { false }
            if (!ok) {
                trackpadOn = false
                try { ov.hide() } catch (_: Throwable) {}
                AppState.setStatus("Trackpad mode could not start (overlay blocked)")
                try { MirrorService.trackpad(false) } catch (_: Throwable) {}
                return false
            }
            trackpadOn = true
            main.removeCallbacks(hideHoverRunnable)
            hoverOverlay?.hide()
            try { MirrorService.trackpad(true) } catch (_: Throwable) {}
        } else {
            trackpadOn = false
            try { trackpadOverlay?.hide() } catch (_: Throwable) {}
            stopMotionCapture()
            try { MirrorService.trackpad(false) } catch (_: Throwable) {}
        }
        AppState.setStatus(AppState.status) // refresh the Trackpad mode button text in the app
        return true
    }

    // ---- gestures at the Trackpad cursor / touch mode (called on the main thread) ----

    /**
     * Tap at screen pixels (x, y). Audit H1/M6: a RAW dispatchGesture tap is primary, so the tap
     * lands on whatever is really topmost at that pixel (navigation bar, status bar, system
     * dialogs, install prompts, IME, apps, sliders/maps/cards at the exact spot). It never sorts
     * windows or walks past the top window. Only if dispatchGesture refuses the tap does a
     * bounded top-window ACTION_CLICK run, off the main thread (audit H2).
     */
    fun tapAt(x: Float, y: Float) {
        if (dispatchRawTap(x, y)) return
        scheduleNodeClickFallback(x, y)
    }

    private fun dispatchRawTap(x: Float, y: Float): Boolean {
        return try {
            stopDragState() // a normal tap cancels any page-touch drag
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(line(x, y, x, y), 0, 60))
                .build()
            dispatchGesture(g, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleNodeClickFallback(x: Float, y: Float) {
        try {
            nodeExec.execute {
                try { clickTopWindowNodeSync(x, y) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
    }

    fun longPressAt(x: Float, y: Float) { stroke(line(x, y, x, y), 650) }

    /** Raw swipe injected after the finger(s) lifted (trackpad buffered drag/scroll, page swipe). */
    fun swipeAt(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        stroke(line(x1, y1, x2, y2), ms.coerceIn(20, 5000))
    }

    fun dragDownAt(x: Float, y: Float) { dragDown(x, y) }

    fun dragMoveAt(x: Float, y: Float) { dragMove(x, y, false) }

    fun dragUpAt(x: Float, y: Float) { dragMove(x, y, true) }

    /**
     * Two-finger scroll at the trackpad cursor: dyPx > 0 means the fingers moved down. The swipe
     * path is decoupled from the cursor and kept inside the app area away from system gesture
     * edges, with a distance-scaled duration (audit M4).
     */
    fun scrollAt(x: Float, y: Float, dyPx: Float) {
        val (w, h) = displaySize(this)
        val sw = TrackpadGestureLogic.scrollSwipe(w, h, x, y, dyPx) ?: return
        stroke(line(sw.x1, sw.y1, sw.x2, sw.y2), sw.durationMs)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Entry point for input messages; may be called from any thread. */
    fun handle(m: JSONObject) {
        if (m.optString("t") == "hover") { queueHover(m); return }
        main.post {
            try {
                handleOnMain(m, null)
            } catch (_: Throwable) {
            }
        }
    }

    /** Verified Send routine from the page ({t:"send", id, s}); replies {t:"send", id, ok, how, err}. */
    fun handleSend(m: JSONObject, reply: (JSONObject) -> Unit) {
        main.post {
            try {
                startSend(m, reply)
            } catch (_: Throwable) {
                try {
                    reply(JSONObject().put("t", "send").put("id", m.optString("id"))
                        .put("ok", false).put("how", "").put("err", "send_failed"))
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Main thread. Starts one SendJob, or rejects with {err:"busy"} while another is active. */
    private fun startSend(m: JSONObject, reply: (JSONObject) -> Unit) {
        val cur = activeSend
        if (cur != null && !cur.isFinished()) {
            try {
                reply(JSONObject().put("t", "send").put("id", m.optString("id"))
                    .put("ok", false).put("how", "").put("err", "busy"))
            } catch (_: Throwable) {}
            return
        }
        val job = SendJob(m, reply)
        activeSend = job
        try {
            job.start()
        } catch (_: Throwable) {
            job.finish(false, "", "send_failed")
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
            "scroll" -> {
                // M1: old cached page v1.0.11 sends {t:"scroll", x, y, dy} with dy normalized
                // -0.6..0.6; dy > 0 means scroll down (content moves up, finger moves up).
                val (x, y) = px(m, "x", "y")
                val (_, h) = displaySize(this)
                val dist = (m.optDouble("dy", 0.0).coerceIn(-0.6, 0.6) * h).toFloat()
                val y2 = (y - dist).coerceIn(1f, h - 2f)
                if (kotlin.math.abs(y2 - y) >= 4f) stroke(line(x, y, x, y2), 280)
            }
            "down" -> { val (x, y) = px(m, "x", "y"); dragDown(x, y) }
            "move" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, false) }
            "up" -> { val (x, y) = px(m, "x", "y"); dragMove(x, y, true) }
            "key" -> key(m.optString("k"), reply)
            "text" -> typeText(m.optString("s"))
            "ime" -> typeText(m.optString("s"))
            "hover" -> { /* hover is coalesced in handle() */ }
        }
    }

    // ---- node click fallback (only when raw dispatchGesture refuses a tap; runs off main) ----

    /**
     * Audit H1/H2: click a tight clickable node ONLY in the topmost real window covering the point,
     * in getWindows() top-first order (never re-sort, never fall through to a covered window).
     * Only our own pointer overlays (identified by their window title) are skipped. Bounds are
     * pruned with strict right/bottom edges, the node count is capped, and AccessibilityNodeInfo
     * objects are recycled on API 29-32. Runs on the node worker thread.
     */
    private fun clickTopWindowNodeSync(x: Float, y: Float): Boolean {
        val wins = try { windows } catch (_: Throwable) { null } ?: return false
        val r = Rect()
        for (win in wins) {
            if (win == null) continue
            val title = try { win.title?.toString() ?: "" } catch (_: Throwable) { "" }
            if (title == "MirrorProTrackpad" || title == "MirrorProHover") continue // our pointer overlays
            val covers = try {
                win.getBoundsInScreen(r)
                r.width() > 0 && r.height() > 0 && x >= r.left && x < r.right && y >= r.top && y < r.bottom
            } catch (_: Throwable) { false }
            if (!covers) continue
            // Topmost real window covering the point: never look at lower windows.
            val root = try { win.root } catch (_: Throwable) { null } ?: return false
            val pkg = try { root.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
            if (pkg == packageName) {
                recycleNode(root)
                return false
            }
            val target = findClickableAt(root, x, y)
            if (target == null) {
                recycleNode(root)
                return false
            }
            var clicked = false
            try {
                target.refresh()
                clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
            }
            if (target !== root) recycleNode(target)
            recycleNode(root)
            return clicked
        }
        return false
    }

    private fun recycleNode(n: AccessibilityNodeInfo?) {
        if (n == null) return
        if (Build.VERSION.SDK_INT <= 32) {
            try { n.recycle() } catch (_: Throwable) {}
        }
    }

    /**
     * Find the smallest enabled, visible, clickable leaf node under the point. No parent walk:
     * only the node itself counts, so a container/list row is never clicked away from the exact
     * point (audit M6). Bounds are pruned before descending and strict right/bottom edges apply.
     */
    private fun findClickableAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        val r = Rect()
        while (queue.isNotEmpty() && seen < 500) {
            val n = queue.removeFirst()
            seen++
            try { n.getBoundsInScreen(r) } catch (_: Throwable) { recycleNode(n); continue }
            if (r.width() <= 0 || r.height() <= 0) { recycleNode(n); continue }
            // Bounds pruning: do not descend into subtrees that do not contain the point.
            if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) { recycleNode(n); continue }
            val kids = try { n.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until kids) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null) queue.add(c)
            }
            val clickable = try { n.isClickable } catch (_: Throwable) { false }
            val enabled = try { n.isEnabled } catch (_: Throwable) { false }
            val visible = try { n.isVisibleToUser } catch (_: Throwable) { false }
            if (clickable && enabled && visible) {
                val area = r.width().toLong() * r.height().toLong()
                if (area < bestArea) {
                    if (best != null && best !== root) recycleNode(best)
                    bestArea = area
                    best = n
                    continue
                }
            }
            if (n !== root) recycleNode(n)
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
        val gen = ++dragGen
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                if (gen != dragGen) return // stale callback from an older drag segment
                dragBusy = false
                flushDrag()
                if (dragStroke == null) main.removeCallbacks(dragWatchdog)
            }

            override fun onCancelled(d: GestureDescription?) {
                if (gen != dragGen) return // stale callback from an older drag segment
                dragBusy = false
                dragStroke = null
                main.removeCallbacks(dragWatchdog)
            }
        }, main)
        if (!ok) {
            if (gen == dragGen) {
                dragBusy = false
                dragStroke = null
                main.removeCallbacks(dragWatchdog)
            }
        }
    }

    private fun stopDragState() {
        dragGen++
        main.removeCallbacks(dragWatchdog)
        dragStroke = null
        dragBusy = false
        dragPendingX = Float.NaN
        dragPendingY = Float.NaN
        dragPendingUp = false
    }

    /**
     * End a stuck page-touch drag cleanly, with NO stray tap (audit H4). If no gesture segment is
     * in flight, finish the open continued stroke with its up continuation; if a segment IS in
     * flight, just clear the local state (the framework cancels/completes that segment). Also
     * cancels any buffered trackpad gesture without injecting anything.
     */
    private fun forceEndDrag() {
        dragGen++ // ignore any late callback from the segment being ended
        main.removeCallbacks(dragWatchdog)
        val prev = dragStroke
        val x = dragLastX
        val y = dragLastY
        dragPendingX = Float.NaN
        dragPendingY = Float.NaN
        dragPendingUp = false
        if (prev != null && !dragBusy) {
            dragStroke = null
            try {
                val upStroke = prev.continueStroke(line(x, y, x, y), 0, 1, false)
                val g = GestureDescription.Builder().addStroke(upStroke).build()
                dispatchGesture(g, null, null)
            } catch (_: Throwable) {
                stopDragState()
            }
        } else {
            stopDragState()
        }
        try { trackpadOverlay?.cancelActiveGesture() } catch (_: Throwable) {}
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
                    if (isMultiLineSafe(n)) typeText("\n")
                    else if (Build.VERSION.SDK_INT >= 30) {
                        val ok = try {
                            n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        } catch (_: Throwable) { false }
                        // Some Android 11+ builds return false without acting: fall back to the
                        // verified Send routine instead of silently doing nothing.
                        if (!ok) startSend(JSONObject(), {})
                    } else {
                        // API 29 has no ACTION_IME_ENTER: run the verified Send routine instead.
                        startSend(JSONObject(), {})
                    }
                }
            }
            "send" -> startSend(JSONObject(), reply ?: {})
            "space" -> typeText(" ")
            "tab" -> focusedEditable()?.let { n ->
                if (isMultiLineSafe(n)) typeText("\t")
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
        private var fieldNode: AccessibilityNodeInfo? = null
        private var fieldKey: String? = null
        private var fieldWindowId = -1
        private var fieldTries = 0
        private var typeTries = 0
        private var buttonTries = 0
        private var finished = false
        private var cancelled = false
        private var lastErr = "no_button"
        private val pending = ArrayList<Runnable>()

        fun isFinished(): Boolean = finished || cancelled


        fun start() {
            if (finished || cancelled) return
            val text = try { m.optString("s") } catch (_: Throwable) { "" }
            if (text.isNotEmpty()) {
                // The send message owns the typing: the page no longer sends a separate text
                // message, so the text can only be confirmed here before any send route runs.
                val ok = try { typeTextConfirmed(text) } catch (_: Throwable) { false }
                if (!ok) {
                    val f = try { focusedEditable() } catch (_: Throwable) { null }
                    if (f == null) {
                        if (++typeTries < 3) later(120L) { start() } else finish(false, "", "no_field")
                    } else {
                        finish(false, "", "text_failed")
                    }
                    return
                }
                later(140L) { begin() }
            } else {
                begin()
            }
        }

        /** Schedule a guarded step: cancelled on cleanup; an exception replies send_failed. */
        private fun later(delayMs: Long, step: () -> Unit) {
            if (finished || cancelled) return
            val r = Runnable {
                if (finished || cancelled) return@Runnable
                try {
                    step()
                } catch (_: Throwable) {
                    finish(false, "", "send_failed")
                }
            }
            pending.add(r)
            main.postDelayed(r, delayMs)
        }

        private fun removePending() {
            for (r in pending) { try { main.removeCallbacks(r) } catch (_: Throwable) {} }
            pending.clear()
        }

        fun cancel() {
            cancelled = true
            finished = true
            removePending()
            if (activeSend === this) activeSend = null
        }

        private fun begin() {
            if (finished || cancelled) return
            val f = try { focusedEditable() } catch (_: Throwable) { null }
            if (f == null) {
                if (++fieldTries < 3) {
                    later(100L) { begin() }
                } else {
                    finish(false, "", "no_field")
                }
                return
            }
            try { f.refresh() } catch (_: Throwable) {}
            fieldNode = f
            fieldKey = nodeKey(f)
            fieldWindowId = try { f.windowId } catch (_: Throwable) { -1 }
            before = currentText(f)
            val imeOk = Build.VERSION.SDK_INT >= 30 && try {
                f.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
            } catch (_: Throwable) {
                false
            }
            routes.addAll(SendPlanner.routeOrder(isMultiLineSafe(f), imeOk))
            nextRoute()
        }

        private fun nextRoute() {
            if (finished || cancelled) return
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

        fun finish(ok: Boolean, how: String, err: String) {
            if (finished) return
            finished = true
            removePending()
            if (activeSend === this) activeSend = null
            try {
                reply(JSONObject().put("t", "send").put("id", id).put("ok", ok).put("how", how).put("err", err))
            } catch (_: Throwable) {
            }
        }

        /**
         * Identity of an editable node. AccessibilityNodeInfo has no public source node id,
         * so use the platform unique id (API 33+) when the app supplies one, and otherwise a
         * stable signature of window + class + view id + bounds. If a field's signature
         * changes, [checkField] treats it as a different field (conservative: never verified).
         */
        private fun nodeKey(n: AccessibilityNodeInfo): String? {
            return try {
                val win = n.windowId
                if (Build.VERSION.SDK_INT >= 33) {
                    val uid = n.uniqueId
                    if (!uid.isNullOrEmpty()) return "u:$win:$uid"
                }
                val r = Rect()
                try { n.getBoundsInScreen(r) } catch (_: Throwable) {}
                val cls = n.className?.toString() ?: ""
                val vid = n.viewIdResourceName ?: ""
                "w:$win:$cls:$vid:${n.isEditable}:${r.left},${r.top},${r.right},${r.bottom}"
            } catch (_: Throwable) { null }
        }

        /**
         * Check the field after an action. Success only when the SAME field (same node key
         * + windowId) is still present and now empty, or the ORIGINAL field node is confirmed
         * removed from the tree. A non-empty change is CHANGED (never success; the caller
         * stops further routes to avoid a double send). A null focus lookup alone is not
         * proof of anything.
         */
        private fun checkField(): VerifyState {
            val b = before
            val orig = fieldNode
            val f = try { focusedEditable() } catch (_: Throwable) { null }
            if (f != null) {
                try { f.refresh() } catch (_: Throwable) {}
                // Same field = same window id AND same node key.
                val key = fieldKey
                val same = try {
                    key != null && f.windowId == fieldWindowId && nodeKey(f) == key
                } catch (_: Throwable) { false }
                if (!same) return VerifyState.UNCHANGED // some other field is focused: not verified
                val after = readNodeText(f)
                if (after != null && SendPlanner.verified(b, after, sameField = true, gone = false)) return VerifyState.CLEARED
                if (after != null && after != (b ?: "")) return VerifyState.CHANGED
                return VerifyState.UNCHANGED
            }
            if (orig != null) {
                val gone = try { !orig.refresh() } catch (_: Throwable) { false }
                if (gone && SendPlanner.verified(b, null, sameField = false, gone = true)) return VerifyState.CLEARED
            }
            return VerifyState.UNCHANGED
        }

        /** Poll for up to [totalMs] (every 100 ms) before running [onUnchanged]. */
        private fun pollVerify(how: String, totalMs: Long, onUnchanged: () -> Unit) {
            val deadline = SystemClock.uptimeMillis() + totalMs
            fun step() {
                if (finished || cancelled) return
                val st = try { checkField() } catch (_: Throwable) { VerifyState.UNCHANGED }
                when (st) {
                    VerifyState.CLEARED -> finish(true, how, "")
                    VerifyState.CHANGED -> finish(false, "", "not_cleared")
                    VerifyState.UNCHANGED -> {
                        if (SystemClock.uptimeMillis() >= deadline) onUnchanged()
                        else later(100L) { step() }
                    }
                }
            }
            later(100L) { step() }
        }

        private fun tryImeAction() {
            if (finished || cancelled) return
            val f = try { focusedEditable() } catch (_: Throwable) { null }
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
            // Compose often returns true and does nothing: poll, then try the next route.
            pollVerify("ime", 900L) {
                lastErr = "ime_no_effect"
                nextRoute()
            }
        }

        private fun tryButton() {
            if (finished || cancelled) return
            val f = try { focusedEditable() } catch (_: Throwable) { null }
            if (f == null) { lastErr = "no_field"; nextRoute(); return }
            try { f.refresh() } catch (_: Throwable) {}
            val fr = Rect()
            try { f.getBoundsInScreen(fr) } catch (_: Throwable) { lastErr = "no_button"; nextRoute(); return }
            val (sw, sh) = displaySize(this@ControlService)
            val fld = SendPlanner.Field(fr.left, fr.top, fr.right, fr.bottom, isMultiLineSafe(f))
            val target = findSendTarget(f, sw, sh, fld)
            if (target == null) {
                retryButton(); return
            }
            buttonTries = 0
            val ok = try {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                // ACTION_CLICK returned true: never raw-tap after it (that could send twice).
                pollVerify("button", 1000L) {
                    lastErr = "click_failed"
                    nextRoute()
                }
            } else {
                // Re-read the field before the raw-tap fallback: the click may have worked partially.
                val st = try { checkField() } catch (_: Throwable) { VerifyState.UNCHANGED }
                if (st == VerifyState.CLEARED) { finish(true, "button", ""); return }
                if (st == VerifyState.CHANGED) { finish(false, "", "not_cleared"); return }
                val r = Rect()
                try { target.getBoundsInScreen(r) } catch (_: Throwable) {}
                val cx = ((r.left + r.right) / 2f).coerceIn(1f, (sw - 2).toFloat())
                val cy = ((r.top + r.bottom) / 2f).coerceIn(1f, (sh - 2).toFloat())
                stroke(line(cx, cy, cx, cy), 60L)
                pollVerify("tap", 1000L) {
                    lastErr = "tap_no_effect"
                    nextRoute()
                }
            }
        }

        private fun retryButton() {
            if (++buttonTries < 3) {
                later(120L) { tryButton() }
            } else {
                lastErr = "no_button"
                nextRoute()
            }
        }

        private fun tryImeKey() {
            if (finished || cancelled) return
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
            val keyNode = try { imeWin.root?.let { findImeKey(it, wr) } } catch (_: Throwable) { null }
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
            pollVerify("ime_key", 900L) {
                lastErr = "ime_no_effect"
                finish(false, "", lastErr)
            }
        }
    }

    /**
     * Find the best Send target for the focused field. The field's own window is searched
     * first (Compose dialogs, popups and split-screen fields live in another window), then the
     * active window, then other app windows (never the IME, our overlays or our own package).
     * Each root is collected once and bounded.
     */
    private fun findSendTarget(
        f: AccessibilityNodeInfo,
        sw: Int,
        sh: Int,
        fld: SendPlanner.Field,
    ): AccessibilityNodeInfo? {
        val roots = ArrayList<AccessibilityNodeInfo>()
        fun addRoot(root: AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = try { root.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
            if (pkg == packageName) return
            for (x in roots) if (x == root) return
            roots.add(root)
        }
        val wins = try { windows } catch (_: Throwable) { null }
        if (wins != null) {
            val fw = try { f.windowId } catch (_: Throwable) { -1 }
            for (w in wins) {
                if (w.id == fw) addRoot(try { w.root } catch (_: Throwable) { null })
            }
        }
        addRoot(try { rootInActiveWindow } catch (_: Throwable) { null })
        if (wins != null) {
            for (w in wins) {
                val type = try { w.type } catch (_: Throwable) { -1 }
                if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                addRoot(try { w.root } catch (_: Throwable) { null })
            }
        }
        for (root in roots) {
            val targets = ArrayList<AccessibilityNodeInfo>()
            val cands = collectSendCandidates(root, f, fld, sh, targets)
            if (cands.isEmpty()) continue
            val best = SendPlanner.pickBest(fld, sw, sh, cands) ?: continue
            val t = targets.getOrNull(best.candidate.index) ?: continue
            return t
        }
        return null
    }

    /**
     * Collect visible nodes with a Send-like label around the focused field. Skips editable
     * nodes, the field itself and its ancestors/descendants, and clickable parents that are
     * editable or related to the field. Bounds are pruned to the composer band around the
     * field before walking children, and the traversal is capped.
     */
    private fun collectSendCandidates(
        root: AccessibilityNodeInfo,
        field: AccessibilityNodeInfo,
        fld: SendPlanner.Field,
        screenH: Int,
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
        val fh = fld.height.coerceAtLeast(1)
        val bandTop = fld.top - fh
        val bandBottom = fld.bottom + (screenH * 0.15f).toInt()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        val nr = Rect()
        while (queue.isNotEmpty() && seen < 1200) {
            val node = queue.removeFirst()
            seen++
            try { node.getBoundsInScreen(nr) } catch (_: Throwable) { continue }
            if (nr.width() <= 0 || nr.height() <= 0) continue
            if (nr.bottom < bandTop || nr.top > bandBottom) continue // prune outside the composer band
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
            val tVisible = try { target.isVisibleToUser } catch (_: Throwable) { false }
            if (tEditable || !tEnabled || !tVisible || related(target)) continue
            val r = Rect()
            try { target.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.width() <= 0 || r.height() <= 0) continue
            val cls = try { target.className?.toString() ?: "" } catch (_: Throwable) { "" }
            val buttonLike = cls.contains("button", ignoreCase = true) || cls.contains("chip", ignoreCase = true)
            val idx = out.size
            out.add(SendPlanner.Candidate(idx, desc, text, r.left, r.top, r.right, r.bottom, true, enabled, visible, editable, false, tEditable, buttonLike))
            targets.add(target)
        }
        return out
    }

    /**
     * Score the keyboard's Enter/Send key: prefer exact enter/send/done/go/search/return/submit
     * labels and viewIds containing enter/send/action, located near the bottom-right of the
     * keyboard window, ignoring the suggestion strip / toolbar at the top.
     */
    private fun findImeKey(root: AccessibilityNodeInfo, wr: Rect): AccessibilityNodeInfo? {
        val keys = listOf("enter", "send", "done", "go", "search", "action", "return", "submit")
        var best: AccessibilityNodeInfo? = null
        var bestScore = Float.NEGATIVE_INFINITY
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        val r = Rect()
        val hasWin = wr.width() > 0 && wr.height() > 0
        val wrW = wr.width().coerceAtLeast(1)
        val wrH = wr.height().coerceAtLeast(1)
        while (queue.isNotEmpty() && seen < 800) {
            val n = queue.removeFirst()
            seen++
            val kids = try { n.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until kids) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null) queue.add(c)
            }
            val vis = try { n.isVisibleToUser } catch (_: Throwable) { false }
            if (!vis) continue
            val enabled = try { n.isEnabled } catch (_: Throwable) { false }
            if (!enabled) continue
            val desc = try { n.contentDescription?.toString() ?: "" } catch (_: Throwable) { "" }
            val vid = try { n.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
            val label = (desc + " " + vid).lowercase()
            if (keys.none { label.contains(it) }) continue
            try { n.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.width() < 16 || r.height() < 16) continue
            if (hasWin) {
                if (r.left < wr.left - 2 || r.right > wr.right + 2 || r.top < wr.top - 2 || r.bottom > wr.bottom + 2) continue
            }
            val relY = if (hasWin) (r.centerY() - wr.top).toFloat() / wrH else 0.5f
            val relX = if (hasWin) (r.centerX() - wr.left).toFloat() / wrW else 0.5f
            // Keys live in the lower part of the keyboard: skip the suggestion strip / toolbar.
            if (hasWin && relY < 0.45f) continue
            var score = relX * 35f + relY * 55f // prefer the bottom-right corner
            val dl = desc.lowercase().trim()
            val exact = dl == "enter" || dl == "send" || dl == "done" || dl == "go" || dl == "search" || dl == "return" || dl == "submit"
            if (exact) score += 200f
            else if (dl.isNotEmpty()) score += 20f
            val vl = vid.lowercase()
            if (vl.contains("enter") || vl.contains("send") || vl.contains("ime_action") || vl.endsWith("action") || vl.endsWith("done")) score += 80f
            val clickable = try { n.isClickable } catch (_: Throwable) { false }
            if (clickable) score += 15f
            // Prefer an exact, clickable Enter/Send key in the lower keyboard area and stop at once.
            if (exact && clickable && relY >= 0.7f) return n
            if (score > bestScore) { bestScore = score; best = n }
        }
        return best
    }

    /** Selection of an editable node, clamped to its text; (len, len) when unknown. */
    private fun selection(n: AccessibilityNodeInfo, len: Int): Pair<Int, Int> {
        var a = try { n.textSelectionStart } catch (_: Throwable) { -1 }
        var b = try { n.textSelectionEnd } catch (_: Throwable) { -1 }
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

    private fun isMultiLineSafe(n: AccessibilityNodeInfo): Boolean =
        try { n.isMultiLine } catch (_: Throwable) { false }

    /** Current field text ("" when the hint is showing); null when the node cannot be read. */
    private fun readNodeText(n: AccessibilityNodeInfo): String? = try {
        if (n.isShowingHintText) "" else (n.text?.toString() ?: "")
    } catch (_: Throwable) { null }

    private fun isEditableNode(n: AccessibilityNodeInfo?): Boolean {
        if (n == null) return false
        return try { n.isEditable } catch (_: Throwable) { false }
    }

    private fun refreshNode(n: AccessibilityNodeInfo): AccessibilityNodeInfo? = try {
        n.refresh() // fresh text and cursor even when keys arrive quickly
        n
    } catch (_: Throwable) { null }

    /**
     * The focused editable node. Compose accessibility delegates can return null for
     * FOCUS_INPUT even when a field is focused, so besides the two focus lookups this falls
     * back to scanning the app windows: an editable node that is focused / accessibility-
     * focused, otherwise the visible editable node directly above the IME window.
     */
    private fun focusedEditable(): AccessibilityNodeInfo? {
        val direct = try { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null }
        if (direct != null && isEditableNode(direct)) refreshNode(direct)?.let { return it }
        val active = try { rootInActiveWindow } catch (_: Throwable) { null }
        val inActive = try { active?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null }
        if (inActive != null && isEditableNode(inActive)) refreshNode(inActive)?.let { return it }
        return scanFocusedEditableFallback(active)
    }

    private fun scanFocusedEditableFallback(activeRoot: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val wins = try { windows } catch (_: Throwable) { null }
        var imeTop = Int.MAX_VALUE
        if (wins != null) {
            val ime = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            if (ime != null) {
                val r = Rect()
                try {
                    ime.getBoundsInScreen(r)
                    if (r.height() > 0) imeTop = r.top
                } catch (_: Throwable) {}
            }
        }
        val roots = ArrayList<AccessibilityNodeInfo>()
        fun addRoot(root: AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = try { root.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
            if (pkg == packageName) return
            for (x in roots) if (x == root) return
            roots.add(root)
        }
        if (wins != null) {
            for (w in wins) {
                val type = try { w.type } catch (_: Throwable) { -1 }
                if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                addRoot(try { w.root } catch (_: Throwable) { null })
            }
        }
        addRoot(activeRoot)
        var bestAboveIme: AccessibilityNodeInfo? = null
        var bestBottom = -1
        for (root in roots) {
            val acc = try { root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) } catch (_: Throwable) { null }
            if (acc != null && isEditableNode(acc)) {
                val v = try { acc.isVisibleToUser } catch (_: Throwable) { false }
                if (v) refreshNode(acc)?.let { return it }
            }
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            val r = Rect()
            while (queue.isNotEmpty() && seen < 1200) {
                val n = queue.removeFirst()
                seen++
                val kids = try { n.childCount } catch (_: Throwable) { 0 }
                for (i in 0 until kids) {
                    val c = try { n.getChild(i) } catch (_: Throwable) { null }
                    if (c != null) queue.add(c)
                }
                if (!isEditableNode(n)) continue
                val vis = try { n.isVisibleToUser } catch (_: Throwable) { false }
                if (!vis) continue
                val focused = try { n.isFocused } catch (_: Throwable) { false }
                if (focused) refreshNode(n)?.let { return it }
                try { n.getBoundsInScreen(r) } catch (_: Throwable) { continue }
                if (r.width() <= 0 || r.height() <= 0) continue
                if (imeTop != Int.MAX_VALUE && r.bottom > imeTop + 4) continue // keyboard area, not app field
                if (r.bottom > bestBottom) { bestBottom = r.bottom; bestAboveIme = n }
            }
        }
        // "Directly above the IME window" only makes sense while the keyboard window exists.
        if (imeTop == Int.MAX_VALUE) return null
        return bestAboveIme?.let { refreshNode(it) }
    }

    private fun currentText(n: AccessibilityNodeInfo): String = readNodeText(n) ?: ""

    private fun setTextRaw(n: AccessibilityNodeInfo, s: String, cursor: Int = s.length): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        val ok = try { n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (_: Throwable) { false }
        select(n, cursor.coerceIn(0, s.length))
        return ok
    }

    private fun setText(n: AccessibilityNodeInfo, s: String, cursor: Int = s.length) {
        setTextRaw(n, s, cursor)
    }

    private fun select(n: AccessibilityNodeInfo, pos: Int) {
        try {
            val sel = Bundle()
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        } catch (_: Throwable) {}
    }

    /** Insert at the cursor (replacing any selection) in the focused field. */
    private fun typeText(s: String) {
        if (s.isEmpty()) return
        val n = focusedEditable() ?: return
        val cur = currentText(n)
        val (a, b) = selection(n, cur.length)
        setText(n, cur.substring(0, a) + s + cur.substring(b), a + s.length)
    }

    /**
     * Insert text into the focused field and CONFIRM by re-reading that the field now shows
     * the expected text. Retries once when the first ACTION_SET_TEXT had not settled.
     */
    private fun typeTextConfirmed(s: String): Boolean {
        if (s.isEmpty()) return true
        var n = focusedEditable() ?: return false
        var cur = currentText(n)
        var sel = selection(n, cur.length)
        var a = sel.first.coerceIn(0, cur.length)
        var b = sel.second.coerceIn(0, cur.length)
        var expected = cur.substring(0, a) + s + cur.substring(b)
        setTextRaw(n, expected, (a + s.length).coerceIn(0, expected.length))
        if (confirmText(n, expected)) return true
        // One retry after a fresh lookup: the first ACTION_SET_TEXT may have been settling.
        n = focusedEditable() ?: return false
        cur = currentText(n)
        if (cur == expected) return true
        sel = selection(n, cur.length)
        a = sel.first.coerceIn(0, cur.length)
        b = sel.second.coerceIn(0, cur.length)
        expected = cur.substring(0, a) + s + cur.substring(b)
        setTextRaw(n, expected, (a + s.length).coerceIn(0, expected.length))
        return confirmText(n, expected)
    }

    private fun confirmText(n: AccessibilityNodeInfo, expected: String): Boolean {
        try { n.refresh() } catch (_: Throwable) {}
        val got = readNodeText(n) ?: return false
        return got == expected
    }
}
