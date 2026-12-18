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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/**
 * Trackpad mode on the phone's own screen. No pad screen: the phone keeps showing its home screen
 * or whatever app is open, and a cursor is drawn on top of it in a TYPE_ACCESSIBILITY_OVERLAY
 * window. The whole phone screen, edge to edge, is the touch surface for that cursor.
 *
 *  - One finger drag anywhere moves the cursor with the finger (1:1 on both axes, every touch
 *    sample applied in order, drawn once per frame). The app under the finger is not touched.
 *  - Quick tap: a real tap on the phone at the cursor position (never the finger position).
 *  - Hold still ~0.5 s: long press at the cursor. Moving after the hold drags at the cursor.
 *  - Tap, then a quick second touch and move: drag at the cursor.
 *  - Two fingers up/down: scroll the app at the cursor; quick two-finger tap: long press.
 *
 * The cursor never leaves the display: [TrackpadCursor] clamps the whole pointer box inside the
 * safe display rectangle (without system bar / cutout insets), in portrait and in landscape.
 *
 * Injected touches (dispatchGesture) only reach the app below when this overlay does not take
 * them, so every gesture that starts a new touch stream is dispatched while the window is briefly
 * click-through (FLAG_NOT_TOUCHABLE). A finger that is already down keeps being delivered to the
 * overlay (Android only cancels a touch when its window is removed), so holds and drags keep
 * tracking. Continued drag strokes go to the app touch stream that was already started.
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
        doubleTapMs = 300L,
        scrollStepPx = 40f * density,
    )

    private var wm: WindowManager? = null
    private var view: PadView? = null
    private var params: WindowManager.LayoutParams? = null
    private var failed = false

    // Click-through bookkeeping for injected gestures.
    private var clickThrough = false
    private var clickThroughSince = 0L
    private var pending: Injection? = null
    private var guardUntil = 0L
    private var guardX = 0f
    private var guardY = 0f
    private var swallowing = false
    private var dragDownSent = false
    private var dragUpWaiting = false
    private val guardRadius = 6f * density

    private class Injection(val actions: ArrayList<() -> Unit>, val restoreMs: Long) {
        var dispatched = false
        var swallowed = false
        var attempt = 0
    }

    private val holdRunnable = Runnable { runActions(engine.onHold()) }

    /** Add/show the overlay window. Returns false if the overlay cannot be added. */
    fun show(): Boolean {
        if (failed) return false
        return try {
            val g = ControlService.displayGeometry(svc)
            cursor.setBounds(g.w, g.h, g.safeLeft, g.safeTop, g.safeRight, g.safeBottom, scale)
            val v = view
            if (v == null) {
                val nv = add(g) ?: return false
                nv.invalidate()
            } else {
                updateWindowSize(g)
                v.invalidate()
            }
            true
        } catch (_: Throwable) {
            failed = true
            false
        }
    }

    /** Display size or rotation changed: resize the window, keep the relative cursor place and clamp. */
    fun refresh() {
        val v = view ?: return
        if (failed) return
        try {
            val g = ControlService.displayGeometry(svc)
            val ox = cursor.x
            val oy = cursor.y
            cursor.setBounds(g.w, g.h, g.safeLeft, g.safeTop, g.safeRight, g.safeBottom, scale)
            updateWindowSize(g)
            v.invalidateDirty(ox, oy, cursor.x, cursor.y)
        } catch (_: Throwable) {
        }
    }

    fun hide() {
        main.removeCallbacks(holdRunnable)
        pending = null
        val wasDragging = dragDownSent
        dragDownSent = false
        dragUpWaiting = false
        try {
            engine.onCancel()
        } catch (_: Throwable) {
        }
        if (wasDragging) {
            try {
                svc.dragUpAt(cursor.x, cursor.y)
            } catch (_: Throwable) {
            }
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
    }

    fun destroy() = hide()

    private fun add(g: ControlService.DisplayGeometry): PadView? {
        val w = svc.getSystemService(WindowManager::class.java) ?: return null
        val v = PadView(svc)
        val lp = WindowManager.LayoutParams(
            g.w, g.h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.title = "MirrorProTrackpad"
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        w.addView(v, lp)
        wm = w
        params = lp
        view = v
        return v
    }

    private fun updateWindowSize(g: ControlService.DisplayGeometry) {
        val v = view ?: return
        val p = params ?: return
        if (p.width != g.w || p.height != g.h) {
            p.width = g.w
            p.height = g.h
            try {
                wm?.updateViewLayout(v, p)
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------- touch surface ----------------

    private fun handleTouch(e: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        val action = e.actionMasked
        if (swallowing) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        if (action == MotionEvent.ACTION_DOWN && pending != null && now <= guardUntil &&
            abs(e.x - guardX) <= guardRadius && abs(e.y - guardY) <= guardRadius) {
            // Our own injected tap landed on the overlay (window not click-through yet): ignore
            // this touch stream and retry the gesture after a longer wait.
            pending?.swallowed = true
            swallowing = true
            return true
        }
        val oldX = cursor.x
        val oldY = cursor.y
        val t = e.eventTime
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                main.removeCallbacks(holdRunnable)
                engine.onDown(e.x, e.y, t)
                main.postDelayed(holdRunnable, engine.holdMs)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                main.removeCallbacks(holdRunnable)
                if (e.pointerCount >= 2) {
                    val ax = (e.getX(0) + e.getX(1)) / 2f
                    val ay = (e.getY(0) + e.getY(1)) / 2f
                    runActions(engine.onSecondDown(ax, ay, t))
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (engine.state == TrackpadEngine.State.SCROLL && e.pointerCount >= 2) {
                    val hs = e.historySize
                    for (h in 0 until hs) {
                        val ax = (e.getHistoricalX(0, h) + e.getHistoricalX(1, h)) / 2f
                        val ay = (e.getHistoricalY(0, h) + e.getHistoricalY(1, h)) / 2f
                        runActions(engine.onTwoFingerMove(ax, ay, e.getHistoricalEventTime(h)))
                    }
                    val ax = (e.getX(0) + e.getX(1)) / 2f
                    val ay = (e.getY(0) + e.getY(1)) / 2f
                    runActions(engine.onTwoFingerMove(ax, ay, t))
                } else if (e.pointerCount == 1) {
                    val hs = e.historySize
                    for (h in 0 until hs) {
                        runActions(engine.onMove(e.getHistoricalX(0, h), e.getHistoricalY(0, h), e.getHistoricalEventTime(h)))
                    }
                    runActions(engine.onMove(e.x, e.y, t))
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                main.removeCallbacks(holdRunnable)
                runActions(engine.onPointerUp(t))
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(holdRunnable)
                runActions(engine.onUp(e.x, e.y, t))
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(holdRunnable)
                runActions(engine.onCancel())
            }
        }
        val v = view ?: return true
        if (cursor.x != oldX || cursor.y != oldY) v.invalidateDirty(oldX, oldY, cursor.x, cursor.y)
        return true
    }

    private fun runActions(actions: List<PadAction>) {
        for (a in actions) when (a) {
            is PadAction.Tap -> injectNew({ svc.tapAt(cursor.x, cursor.y) })
            is PadAction.LongPress -> injectNew({ svc.longPressAt(cursor.x, cursor.y) })
            is PadAction.DragDown -> {
                dragUpWaiting = false
                injectNew({ dragStartAction() })
            }
            is PadAction.DragMove -> if (dragDownSent) svc.dragMoveAt(cursor.x, cursor.y)
            is PadAction.DragUp -> {
                if (dragDownSent) {
                    dragDownSent = false
                    svc.dragUpAt(cursor.x, cursor.y)
                } else {
                    dragUpWaiting = true
                }
            }
            is PadAction.Scroll -> {
                val dy = a.dyPx
                injectNew({ svc.scrollAt(cursor.x, cursor.y, dy) })
            }
        }
    }

    private fun dragStartAction() {
        val x = cursor.x
        val y = cursor.y
        svc.dragDownAt(x, y)
        dragDownSent = true
        if (dragUpWaiting) {
            dragUpWaiting = false
            dragDownSent = false
            svc.dragUpAt(x, y)
        }
    }

    // ---------------- click-through injection ----------------

    private fun injectNew(action: () -> Unit, restoreMs: Long = 90L) {
        val p = pending
        if (p != null && !p.dispatched) {
            // Still waiting for the window to become click-through: run together.
            p.actions.add(action)
            return
        }
        val inj = Injection(arrayListOf(action), restoreMs)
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
        guardUntil = now + GUARD_MS
        guardX = cursor.x
        guardY = cursor.y
        inj.dispatched = true
        inj.swallowed = false
        for (a in inj.actions) {
            try {
                a()
            } catch (_: Throwable) {
            }
        }
        main.postDelayed({ finishInjection(inj) }, inj.restoreMs)
    }

    private fun finishInjection(inj: Injection) {
        if (pending !== inj) return
        if (inj.swallowed && inj.attempt < 2) {
            inj.attempt++
            inj.dispatched = false
            inj.swallowed = false
            main.postDelayed({ dispatchInjection(inj) }, RETRY_WAIT_MS)
            return
        }
        pending = null
        setClickThrough(false)
    }

    private fun setClickThrough(on: Boolean) {
        if (on == clickThrough) return
        clickThrough = on
        clickThroughSince = SystemClock.uptimeMillis()
        applyWindowFlags()
    }

    private fun applyWindowFlags() {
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

        fun invalidateDirty(ax: Float, ay: Float, bx: Float, by: Float) {
            val pad = 2.5f * scale
            val l = (minOf(ax, bx) - 4f * scale - pad).toInt().coerceAtLeast(0)
            val t = (minOf(ay, by) - 2.5f * scale - pad).toInt().coerceAtLeast(0)
            val r = (maxOf(ax, bx) + 18f * scale + pad).toInt().coerceAtMost(width)
            val b = (maxOf(ay, by) + 19.5f * scale + pad).toInt().coerceAtMost(height)
            if (r > l && b > t) invalidate(l, t, r, b) else invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            PointerArt.draw(canvas, fill, stroke, path, cursor.x, cursor.y, scale)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean = handleTouch(event)
    }

    companion object {
        private const val RELAYOUT_WAIT_MS = 36L
        private const val RETRY_WAIT_MS = 140L
        private const val GUARD_MS = 60L
    }
}
