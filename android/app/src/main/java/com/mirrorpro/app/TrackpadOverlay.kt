package com.mirrorpro.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/**
 * Trackpad mode on the phone's own screen. No pad screen: the phone keeps showing its home screen
 * or whatever app is open, and a cursor is drawn on top of it in a TYPE_ACCESSIBILITY_OVERLAY
 * window. The whole phone screen, edge to edge (including the bottom navigation bar), is the
 * touch surface for that cursor.
 *
 * Android 14/15 cancels any pending injected gesture as soon as a real finger touches the screen
 * again (AccessibilityInputFilter cancels pending MotionEventInjector gestures on every real
 * touchscreen event). Therefore this overlay NEVER injects a gesture while a finger is down:
 * taps, long presses, buffered drags and buffered two-finger scrolls are all injected only AFTER
 * the last finger lifts. Nothing is injected from a hold timer or while a finger is moving.
 *
 * Android 14+ (API 34): touches are captured with AccessibilityService.onMotionEvent and
 * motionEventSources = SOURCE_TOUCHSCREEN. The cursor overlay stays FLAG_NOT_TOUCHABLE the whole
 * time, so injected gestures reach the app / system window under the cursor directly and there is
 * no click-through relayout per tap.
 *
 * Android 10-13 (fallback): the overlay itself takes the touches. A raw tap/swipe is dispatched
 * only after lift, while the window is briefly click-through (FLAG_NOT_TOUCHABLE), then made
 * touchable again when the injection finishes. The guard window swallows every overlay touch
 * until the finger lifts and marks a near-cursor touch as a possible echo of our own injection
 * (retry at most twice). Node-click-only taps never toggle click-through.
 *
 * Cursor drawing: prebuilt Path and Paints, no allocation in onDraw, no animators, no window
 * relayout per move. Every historical touch sample is applied in order and only the union dirty
 * rect of the old and new cursor boxes is invalidated. Near the right/bottom screen edge the
 * arrow is mirrored around the hotspot tip so it stays visible (the tip itself is always clamped
 * to the FULL real display, including the bottom navigation bar).
 */
class TrackpadOverlay(private val svc: ControlService) {
    private val main = Handler(Looper.getMainLooper())
    private val density = svc.resources.displayMetrics.density
    private val scale = 26f * density / 22f
    val cursor = TrackpadCursor()
    private val engine = TrackpadEngine(
        cursor,
        slopPx = 8f * density,
        holdMs = 500L,
        doubleTapMs = 250L,
        scrollStepPx = 40f * density,
    )

    private var wm: WindowManager? = null
    private var view: PadView? = null
    private var params: WindowManager.LayoutParams? = null
    private var failed = false

    /** True when API 34+ onMotionEvent capture is active (overlay always NOT_TOUCHABLE). */
    private var motionMode = false

    // Legacy (touchable overlay) click-through bookkeeping for injected gestures.
    private var clickThrough = false
    private var clickThroughSince = 0L
    private var pending: Injection? = null
    private var guardUntil = 0L
    private var guardX = 0f
    private var guardY = 0f
    private var swallowing = false
    private val guardRadius = 8f * density

    private class LegacyRequest(val action: () -> Unit, val guardMs: Long)

    private class Injection(val action: () -> Unit, val restoreMs: Long, val guardMs: Long) {
        var dispatched = false
        var swallowed = false
        var attempt = 0
    }

    private val legacyQueue = ArrayDeque<LegacyRequest>()

    // The hold timer only moves PENDING -> HOLD. No gesture is injected while the finger is down.
    private val holdRunnable = Runnable {
        try { engine.onHold() } catch (_: Throwable) {}
    }

    /** Add/show the overlay window. Returns false if the overlay cannot be added (retried next time). */
    fun show(): Boolean {
        failed = false
        return try {
            val (w, h) = ControlService.displaySize(svc)
            val v = view
            if (v == null) {
                // Prefer the Android 14+ touch-capture path (overlay never takes touches).
                motionMode = svc.startMotionCapture()
                cursor.setBounds(w, h, scale)
                val nv = add(w, h)
                if (nv == null) {
                    if (motionMode) { motionMode = false; try { svc.stopMotionCapture() } catch (_: Throwable) {} }
                    failed = true
                    return false
                }
                nv.invalidate()
            } else {
                cursor.setBounds(w, h, scale)
                updateWindowSize(w, h)
                v.invalidate()
            }
            true
        } catch (_: Throwable) {
            failed = true
            cleanupPartial()
            false
        }
    }

    /** Remove anything a failed show() may have created, without latching the failure (audit M7). */
    private fun cleanupPartial() {
        try {
            view?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        view = null
        params = null
        wm = null
        clickThrough = false
        pending = null
        legacyQueue.clear()
        swallowing = false
        if (motionMode) {
            motionMode = false
            try { svc.stopMotionCapture() } catch (_: Throwable) {}
        }
    }

    /**
     * Display size/rotation changed: cancel pending hold/injection (no stray gesture, audit L2),
     * resize the window, keep the relative cursor place and clamp.
     */
    fun refresh() {
        cancelActiveGestureState()
        val v = view ?: return
        try {
            val (w, h) = ControlService.displaySize(svc)
            cursor.setBounds(w, h, scale)
            updateWindowSize(w, h)
            v.invalidate()
        } catch (_: Throwable) {
        }
    }

    fun hide() {
        cancelActiveGestureState()
        if (motionMode) {
            motionMode = false
            try { svc.stopMotionCapture() } catch (_: Throwable) {}
        }
        try {
            view?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        view = null
        params = null
        wm = null
        clickThrough = false
        swallowing = false
        failed = false // audit M7: never latch; a later show() can try again
    }

    fun destroy() = hide()

    /**
     * Cancel any in-progress hold, buffered drag/scroll/long press and queued injection without
     * injecting anything (browser disconnect, touch exploration, display change, hide, refresh).
     */
    fun cancelActiveGesture() {
        cancelActiveGestureState()
        try { view?.invalidate() } catch (_: Throwable) {}
    }

    private fun cancelActiveGestureState() {
        try { main.removeCallbacks(holdRunnable) } catch (_: Throwable) {}
        pending = null
        legacyQueue.clear()
        swallowing = false
        guardUntil = 0L
        try { engine.onCancel() } catch (_: Throwable) {}
        if (!motionMode && clickThrough) setClickThrough(false)
    }

    private fun add(w: Int, h: Int): PadView? {
        val win = svc.getSystemService(WindowManager::class.java) ?: return null
        val v = PadView(svc)
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (motionMode) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.title = "MirrorProTrackpad"
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            // API 29: SHORT_EDGES lets the overlay cover the cutout in landscape too (audit M8).
            @Suppress("DEPRECATION")
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        win.addView(v, lp)
        wm = win
        params = lp
        view = v
        return v
    }

    private fun updateWindowSize(w: Int, h: Int) {
        val v = view ?: return
        val p = params ?: return
        if (p.width != w || p.height != h) {
            p.width = w
            p.height = h
            try {
                wm?.updateViewLayout(v, p)
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------- touch capture ----------------

    /** Called by ControlService.onMotionEvent on API 34+ when motion capture is active. */
    fun onMotionEvent(e: MotionEvent) {
        if (!motionMode || view == null) return
        handleTouch(e)
    }

    /** Screen coordinates: rawX/rawY work even when the legacy window origin is offset (audit M8). */
    private fun rawX(e: MotionEvent, index: Int = 0): Float {
        return try { e.getRawX(index) } catch (_: Throwable) {
            try { e.getX(index) } catch (_: Throwable) { 0f }
        }
    }

    private fun rawY(e: MotionEvent, index: Int = 0): Float {
        return try { e.getRawY(index) } catch (_: Throwable) {
            try { e.getY(index) } catch (_: Throwable) { 0f }
        }
    }

    // MotionEvent has no public historical raw coordinates. The window origin offset
    // (rawX - x) is constant for a stream, so add it to each historical window coordinate.
    private fun histRawX(e: MotionEvent, index: Int, pos: Int): Float {
        return try {
            e.getHistoricalX(index, pos) + (e.rawX - e.x)
        } catch (_: Throwable) {
            try { e.getHistoricalX(index, pos) } catch (_: Throwable) { rawX(e, index) }
        }
    }

    private fun histRawY(e: MotionEvent, index: Int, pos: Int): Float {
        return try {
            e.getHistoricalY(index, pos) + (e.rawY - e.y)
        } catch (_: Throwable) {
            try { e.getHistoricalY(index, pos) } catch (_: Throwable) { rawY(e, index) }
        }
    }

    private fun handleTouch(e: MotionEvent): Boolean {
        // Cover-display / other-display touches must never move the main-display cursor (audit M5).
        if (ControlService.motionDisplayId(e) != Display.DEFAULT_DISPLAY) return true
        val now = SystemClock.uptimeMillis()
        val action = e.actionMasked

        if (!motionMode) {
            // Swallow the whole touch stream while an injection's guard window is active. A
            // touch near the injected point is a possible echo of our own gesture; mark it so
            // the injection can retry (at most twice).
            if (swallowing) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) swallowing = false
                return true
            }
            if (action == MotionEvent.ACTION_DOWN && pending != null && now <= guardUntil) {
                val rx = rawX(e, 0)
                val ry = rawY(e, 0)
                val near = abs(rx - guardX) <= guardRadius && abs(ry - guardY) <= guardRadius
                if (near) pending?.swallowed = true
                swallowing = true
                return true
            }
        }

        val oldX = cursor.x
        val oldY = cursor.y
        var minX = oldX
        var maxX = oldX
        var minY = oldY
        var maxY = oldY
        var moved = false
        fun took(): Boolean {
            val x = cursor.x
            val y = cursor.y
            moved = true
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            return x != oldX || y != oldY
        }
        val t = e.eventTime
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                main.removeCallbacks(holdRunnable)
                engine.onDown(rawX(e, 0), rawY(e, 0), t)
                main.postDelayed(holdRunnable, engine.holdMs)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                main.removeCallbacks(holdRunnable)
                if (e.pointerCount >= 2) {
                    if (engine.state == TrackpadEngine.State.DRAG) {
                        // Second finger during a buffered drag: ignore it and resync the
                        // reference point to finger 0 without moving the cursor (audit M3).
                        engine.resyncPointer(rawX(e, 0), rawY(e, 0))
                    } else {
                        val ax = (rawX(e, 0) + rawX(e, 1)) / 2f
                        val ay = (rawY(e, 0) + rawY(e, 1)) / 2f
                        engine.onSecondDown(ax, ay, rawX(e, 0), rawY(e, 0), t)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (engine.state == TrackpadEngine.State.DRAG) {
                    if (e.pointerCount >= 2) {
                        // Ignore movement while a second finger is down; keep finger 0's latest
                        // point as the reference so lifting the second finger cannot jump.
                        engine.resyncPointer(rawX(e, 0), rawY(e, 0))
                    } else {
                        val hs = e.historySize
                        for (h in 0 until hs) {
                            engine.onMove(histRawX(e, 0, h), histRawY(e, 0, h), e.getHistoricalEventTime(h))
                            took()
                        }
                        engine.onMove(rawX(e, 0), rawY(e, 0), t)
                        took()
                    }
                } else if (engine.state == TrackpadEngine.State.SCROLL && e.pointerCount >= 2) {
                    val hs = e.historySize
                    for (h in 0 until hs) {
                        val f0x = histRawX(e, 0, h)
                        val f0y = histRawY(e, 0, h)
                        val ax = (f0x + histRawX(e, 1, h)) / 2f
                        val ay = (f0y + histRawY(e, 1, h)) / 2f
                        engine.onTwoFingerMove(ax, ay, f0x, f0y, e.getHistoricalEventTime(h))
                    }
                    val f0x = rawX(e, 0)
                    val f0y = rawY(e, 0)
                    val ax = (f0x + rawX(e, 1)) / 2f
                    val ay = (f0y + rawY(e, 1)) / 2f
                    engine.onTwoFingerMove(ax, ay, f0x, f0y, t)
                } else if (e.pointerCount == 1) {
                    val hs = e.historySize
                    for (h in 0 until hs) {
                        engine.onMove(histRawX(e, 0, h), histRawY(e, 0, h), e.getHistoricalEventTime(h))
                        took()
                    }
                    engine.onMove(rawX(e, 0), rawY(e, 0), t)
                    took()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                main.removeCallbacks(holdRunnable)
                if (engine.state == TrackpadEngine.State.SCROLL) {
                    engine.onPointerUp(t)
                } else if (engine.state == TrackpadEngine.State.DRAG) {
                    // Resync to the remaining finger without moving the cursor (audit M3).
                    val upIdx = e.actionIndex
                    val remaining = if (upIdx == 0) 1 else 0
                    if (remaining in 0 until e.pointerCount) {
                        engine.resyncPointer(rawX(e, remaining), rawY(e, remaining))
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(holdRunnable)
                // All buffered gestures fire here, after the last finger is up (audit C1).
                val actions = engine.onUp(rawX(e, 0), rawY(e, 0), t)
                runActions(actions)
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(holdRunnable)
                // Drop buffered work; never inject a stray tap/drag on cancel (audit H4).
                engine.onCancel()
            }
        }
        val v = view ?: return true
        if (moved) v.invalidateDirty(minX, minY, maxX, maxY)
        return true
    }

    private fun runActions(actions: List<PadAction>) {
        for (a in actions) when (a) {
            is PadAction.Tap -> injectAction(guardMs = 240L) { svc.tapAt(a.x, a.y) }
            is PadAction.LongPress -> injectAction(guardMs = 950L) { svc.longPressAt(a.x, a.y) }
            is PadAction.Drag -> {
                val (w, h) = ControlService.displaySize(svc)
                val sw = TrackpadGestureLogic.dragSwipe(w, h, a.x1, a.y1, a.x2, a.y2) ?: continue
                injectAction(guardMs = sw.durationMs + 260L) {
                    svc.swipeAt(sw.x1, sw.y1, sw.x2, sw.y2, sw.durationMs)
                }
            }
            is PadAction.Scroll -> {
                val (w, h) = ControlService.displaySize(svc)
                val sw = TrackpadGestureLogic.scrollSwipe(w, h, a.x, a.y, a.dyPx) ?: continue
                injectAction(guardMs = sw.durationMs + 260L) {
                    svc.swipeAt(sw.x1, sw.y1, sw.x2, sw.y2, sw.durationMs)
                }
            }
        }
    }

    // ---------------- injection (always after lift) ----------------

    /** API 34+ motion mode: inject directly (overlay stays NOT_TOUCHABLE). Legacy: click-through. */
    private fun injectAction(guardMs: Long, action: () -> Unit) {
        if (motionMode) {
            try { action() } catch (_: Throwable) {}
            return
        }
        val req = LegacyRequest(action, guardMs)
        if (pending != null) {
            legacyQueue.add(req)
            return
        }
        startLegacy(req)
    }

    private fun startLegacy(req: LegacyRequest) {
        val inj = Injection(req.action, restoreMs = 90L, guardMs = req.guardMs)
        pending = inj
        if (!clickThrough) setClickThrough(true)
        val now = SystemClock.uptimeMillis()
        val wait = (RELAYOUT_WAIT_MS - (now - clickThroughSince)).coerceAtLeast(0L)
        main.postDelayed({ dispatchInjection(inj) }, wait)
    }

    private fun dispatchInjection(inj: Injection) {
        if (pending !== inj) return
        if (clickThrough) applyWindowFlags() // re-assert click-through (also on a retry)
        val now = SystemClock.uptimeMillis()
        guardUntil = now + inj.guardMs
        guardX = cursor.x
        guardY = cursor.y
        inj.dispatched = true
        inj.swallowed = false
        try {
            inj.action()
        } catch (_: Throwable) {
        }
        main.postDelayed({ finishInjection(inj) }, inj.restoreMs)
    }

    private fun finishInjection(inj: Injection) {
        if (pending !== inj) return
        if (inj.swallowed && inj.attempt < 2) {
            // Our injected gesture landed on the still-touchable overlay: retry after a wait.
            inj.attempt++
            inj.dispatched = false
            inj.swallowed = false
            main.postDelayed({ dispatchInjection(inj) }, RETRY_WAIT_MS)
            return
        }
        pending = null
        setClickThrough(false)
        val next = if (legacyQueue.isNotEmpty()) legacyQueue.removeFirst() else null
        if (next != null) startLegacy(next)
    }

    private fun setClickThrough(on: Boolean) {
        if (motionMode) return
        if (on == clickThrough) return
        clickThrough = on
        clickThroughSince = SystemClock.uptimeMillis()
        applyWindowFlags()
    }

    private fun applyWindowFlags() {
        if (motionMode) return
        val v = view ?: return
        val p = params ?: return
        val w = wm ?: return
        if (clickThrough) {
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        try {
            w.updateViewLayout(v, p)
        } catch (_: Throwable) {
        }
    }

    private inner class PadView(ctx: Context) : View(ctx) {
        private val fill: Paint = PointerArt.newFill()
        private val stroke: Paint = PointerArt.newStroke()
        private val path: Path = PointerArt.buildPath()

        init {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /**
         * Invalidate the union dirty rectangle of the old and new cursor boxes. The margin is
         * large on all sides because the arrow is mirrored near the right/bottom edge (M11).
         */
        fun invalidateDirty(ax: Float, ay: Float, bx: Float, by: Float) {
            val pad = 21f * scale
            val l = (minOf(ax, bx) - pad).toInt().coerceAtLeast(0)
            val t = (minOf(ay, by) - pad).toInt().coerceAtLeast(0)
            val r = (maxOf(ax, bx) + pad).toInt().coerceAtMost(width)
            val b = (maxOf(ay, by) + pad).toInt().coerceAtMost(height)
            if (r > l && b > t) invalidate(l, t, r, b) else invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            PointerArt.drawClamped(canvas, fill, stroke, path, cursor.x, cursor.y, scale, width, height)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (motionMode) return false
            return handleTouch(event)
        }
    }

    companion object {
        private const val RELAYOUT_WAIT_MS = 36L
        private const val RETRY_WAIT_MS = 140L
    }
}
