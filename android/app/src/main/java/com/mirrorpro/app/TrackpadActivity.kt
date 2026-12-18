package com.mirrorpro.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.abs

/**
 * Trackpad mode: the phone's screen becomes a touch pad for the phone picture on the page.
 * Touches are sent as {t:"tp"} JSON over the running link (Wi-Fi data channel or Bluetooth INFO
 * notify): move (relative dx, dy), click, right, scroll (dy), down/move/up (drag).
 * The browser clamps its pointer inside the phone picture and maps it to phone screen
 * coordinates, so a tap taps the phone at the pointer, a drag drags on the phone and a
 * two-finger scroll scrolls the phone at the pointer.
 *
 * Speed: dx and dy are both fractions of the pad's WIDTH (one common scale for both axes), so
 * the same finger distance moves the pointer the same distance in every direction. The pad is
 * portrait (small width, large height), so dividing dy by the height would make vertical moves
 * much slower. Scroll uses the same width unit.
 *
 * One finger: move, tap = tap the phone at the pointer, hold ~0.5 s = drag, tap then quick
 * second touch + move = drag. Two fingers: scroll the phone; quick two-finger tap = long press
 * (context menu) on the phone. Exit returns to the app.
 */
class TrackpadActivity : Activity() {
    private var active = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppState.running) {
            finish()
            return
        }
        current = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // ScreenDim makes the phone screen almost black while mirroring; a trackpad must be visible.
        val lp = window.attributes
        lp.screenBrightness = 0.35f
        window.attributes = lp

        val root = FrameLayout(this)
        root.addView(PadView(this), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.argb(130, 0, 0, 0))
        }
        val title = TextView(this).apply {
            text = "Trackpad: tap click · hold drag · 2 fingers scroll / right-click"
            setTextColor(Color.WHITE)
            textSize = 11f
        }
        val exit = Button(this).apply {
            text = "Exit"
            setOnClickListener { finish() }
        }
        bar.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(exit)
        root.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP
        ))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        active = true
        MirrorService.trackpad(true)
    }

    override fun onPause() {
        if (active) {
            active = false
            MirrorService.trackpad(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private inner class PadView(ctx: Context) : View(ctx) {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val handler = Handler(Looper.getMainLooper())

        private var mode = NONE
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var lastTapUp = 0L
        private var pendingDrag = false
        private var accX = 0f
        private var accY = 0f
        private var lastSend = 0L
        private var twoFinger = false
        private var twoDownAt = 0L
        private var twoStartX = 0f
        private var twoStartY = 0f
        private var twoLastY = 0f
        private var twoMoved = false
        private var accScroll = 0f

        private val longPress = Runnable {
            if (mode == NONE) {
                mode = DRAG
                send("down")
                try { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
            }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            // Keep Android's back gesture from eating swipes that start at the screen edges.
            if (Build.VERSION.SDK_INT >= 29) {
                val edge = (200 * resources.displayMetrics.density).toInt()
                val w = width
                val h = height
                if (w > 0 && h > 0) {
                    try {
                        systemGestureExclusionRects = listOf(
                            Rect(0, 0, minOf(edge, w / 2), h),
                            Rect(maxOf(w - edge, w / 2), 0, w, h)
                        )
                    } catch (_: Throwable) {}
                }
            }
        }

        private fun send(a: String, o: JSONObject = JSONObject()) {
            val m = JSONObject().put("t", "tp").put("a", a)
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                m.put(k, o.get(k))
            }
            MirrorService.trackpadEvent(m)
        }

        private fun r4(v: Float) = Math.round(v * 10000.0) / 10000.0

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val w = width.coerceAtLeast(1).toFloat()
            val h = height.coerceAtLeast(1).toFloat()
            val now = SystemClock.uptimeMillis()
            val oldMode = mode
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                    accX = 0f; accY = 0f; accScroll = 0f
                    lastSend = now
                    mode = NONE
                    twoFinger = false
                    pendingDrag = now - lastTapUp in 1..300
                    handler.removeCallbacks(longPress)
                    handler.postDelayed(longPress, 500)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    handler.removeCallbacks(longPress)
                    if (e.pointerCount >= 2) {
                        twoFinger = true
                        mode = SCROLL
                        twoDownAt = now
                        val p0 = e.findPointerIndex(e.getPointerId(0))
                        val p1 = e.findPointerIndex(e.getPointerId(1))
                        if (p0 >= 0 && p1 >= 0) {
                            val x0 = e.getX(p0); val y0 = e.getY(p0)
                            val x1 = e.getX(p1); val y1 = e.getY(p1)
                            twoStartX = (x0 + x1) / 2f
                            twoStartY = (y0 + y1) / 2f
                            twoLastY = twoStartY
                            // A first finger that already moved means this is a scroll, not a tap.
                            twoMoved = abs(twoStartX - downX) > slop || abs(twoStartY - downY) > slop
                        }
                        accScroll = 0f
                        lastSend = now
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == SCROLL && e.pointerCount >= 2) {
                        val p0 = e.findPointerIndex(e.getPointerId(0))
                        val p1 = e.findPointerIndex(e.getPointerId(1))
                        if (p0 >= 0 && p1 >= 0) {
                            val ax = (e.getX(p0) + e.getX(p1)) / 2f
                            val ay = (e.getY(p0) + e.getY(p1)) / 2f
                            if (!twoMoved && (abs(ax - twoStartX) > slop || abs(ay - twoStartY) > slop)) twoMoved = true
                            accScroll += (ay - twoLastY) / w // width unit, same as move
                            twoLastY = ay
                            if (now - lastSend >= 16L && abs(accScroll) > 0.0001f) {
                                send("scroll", JSONObject().put("dy", r4(accScroll)))
                                accScroll = 0f
                                lastSend = now
                            }
                        }
                        return true
                    }
                    if (mode == IGNORE) return true
                    val x = e.x
                    val y = e.y
                    if (mode == NONE && Math.hypot((x - downX).toDouble(), (y - downY).toDouble()) > slop) {
                        handler.removeCallbacks(longPress)
                        if (pendingDrag) {
                            mode = DRAG
                            send("down")
                        } else {
                            mode = MOVE
                        }
                    }
                    if (mode == MOVE || mode == DRAG) {
                        // Same divisor (pad width) for both axes: equal pointer speed up/down and left/right.
                        accX += (x - lastX) / w
                        accY += (y - lastY) / w
                        if (now - lastSend >= 16L && (abs(accX) > 0.0001f || abs(accY) > 0.0001f)) {
                            send("move", JSONObject().put("dx", r4(accX)).put("dy", r4(accY)))
                            accX = 0f
                            accY = 0f
                            lastSend = now
                        }
                    }
                    lastX = x; lastY = y
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (mode == SCROLL) mode = IGNORE
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (oldMode == DRAG) {
                        send("up")
                    } else if (oldMode == SCROLL || oldMode == IGNORE) {
                        if (abs(accScroll) > 0.0001f) send("scroll", JSONObject().put("dy", r4(accScroll)))
                        if (twoFinger && !twoMoved && now - twoDownAt < 400L) send("right")
                    } else if (oldMode == NONE) {
                        // Tap (including a tap-and-a-half that did not move): click.
                        send("click")
                        lastTapUp = now
                    } else if (oldMode == MOVE && (abs(accX) > 0.0001f || abs(accY) > 0.0001f)) {
                        send("move", JSONObject().put("dx", r4(accX)).put("dy", r4(accY)))
                    }
                    mode = NONE
                    twoFinger = false
                    pendingDrag = false
                    accX = 0f; accY = 0f; accScroll = 0f
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (oldMode == DRAG) send("up")
                    mode = NONE
                    twoFinger = false
                    pendingDrag = false
                    accX = 0f; accY = 0f; accScroll = 0f
                }
            }
            return true
        }
    }

    companion object {
        const val NONE = 0
        const val MOVE = 1
        const val DRAG = 2
        const val SCROLL = 3
        const val IGNORE = 4

        @Volatile private var current: TrackpadActivity? = null

        /** Close the pad (the page's "Touch" button asks for this). Any thread. */
        fun finishCurrent() {
            try { current?.finish() } catch (_: Throwable) {}
        }
    }
}
