package com.mirrorpro.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The mouse pointer shown on the phone's own screen while the Chromebook mouse hovers over the
 * mirrored picture (touch mode). It is drawn in a TYPE_ACCESSIBILITY_OVERLAY window, which an
 * accessibility service may add without any extra permission. The window is not focusable and not
 * touchable, so it never blocks taps or typing.
 *
 * It uses the same drawing code as the Trackpad mode cursor ([PointerArt]): a sleek rounded arrow,
 * orange fill with a white outline. Coordinates are normalized 0..1 over the FULL real display
 * (including the navigation bar), so it follows rotation, folding, and can point at the bottom
 * navigation buttons. Every position is applied immediately. Only the union of the old and new
 * pointer rectangles is invalidated, the display size is cached until the configuration changes,
 * and the window is never relaid out per move, so moving the pointer stays smooth.
 */
class HoverOverlay(private val svc: AccessibilityService) {
    private var wm: WindowManager? = null
    private var view: PointerView? = null
    private var params: WindowManager.LayoutParams? = null
    private var failed = false
    private var failedAt = 0L
    private var size: Pair<Int, Int>? = null
    private val density = svc.resources.displayMetrics.density
    private val scale = 26f * density / 22f

    private fun displaySize(): Pair<Int, Int> {
        var s = size
        if (s == null) {
            s = ControlService.displaySize(svc)
            size = s
        }
        return s
    }

    /**
     * Configuration change (rotation, fold): read the display size again on the next show and
     * clear a transient window failure so the hover pointer can come back.
     */
    fun refreshSize() {
        size = null
        failed = false
        failedAt = 0L
    }

    /** Show the pointer at normalized (nx, ny). Call on the main thread. */
    fun show(nx: Float, ny: Float) {
        if (failed) {
            // Retry after a short cool-down instead of staying disabled for the whole session.
            if (android.os.SystemClock.uptimeMillis() - failedAt < 1500L) return
            failed = false
        }
        try {
            val v = view ?: add()
            val (w, h) = displaySize()
            val p = params
            if (p != null && (p.width != w || p.height != h)) {
                p.width = w
                p.height = h
                wm?.updateViewLayout(v, p)
            }
            // Clamp the tip to the FULL real display (navigation bar and cutout included).
            // Use the same (w - 1)/(h - 1) mapping as ControlService.px so hover matches taps.
            val px = (nx * (w - 1)).coerceIn(0f, (w - 1).toFloat())
            val py = (ny * (h - 1)).coerceIn(0f, (h - 1).toFloat())
            v.place(px, py)
            if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
        } catch (_: Throwable) {
            failed = true
            failedAt = android.os.SystemClock.uptimeMillis()
        }
    }

    fun hide() {
        try {
            view?.let { if (it.visibility != View.INVISIBLE) it.visibility = View.INVISIBLE }
        } catch (_: Throwable) {
        }
    }

    fun destroy() {
        try {
            view?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        view = null
        params = null
        wm = null
    }

    private fun add(): PointerView {
        val w = svc.getSystemService(WindowManager::class.java)
        val (dw, dh) = displaySize()
        val v = PointerView(svc)
        val lp = WindowManager.LayoutParams(
            dw, dh,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.title = "MirrorProHover"
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        w.addView(v, lp)
        wm = w
        params = lp
        view = v
        return v
    }

    private inner class PointerView(ctx: Context) : View(ctx) {
        private val fill: Paint = PointerArt.newFill()
        private val stroke: Paint = PointerArt.newStroke()
        private val path: Path = PointerArt.buildPath()
        private var px = -1f
        private var py = -1f

        fun place(x: Float, y: Float) {
            val ox = px
            val oy = py
            px = x
            py = y
            if (ox < 0f) {
                invalidate()
                return
            }
            if (ox == x && oy == y) return
            // Only the union of the old and new cursor boxes is redrawn.
            val pad = 2.5f * scale
            val l = (minOf(ox, x) - 4f * scale - pad).toInt().coerceAtLeast(0)
            val t = (minOf(oy, y) - 2.5f * scale - pad).toInt().coerceAtLeast(0)
            val r = (maxOf(ox, x) + 18f * scale + pad).toInt().coerceAtMost(width)
            val b = (maxOf(oy, y) + 19.5f * scale + pad).toInt().coerceAtMost(height)
            if (r > l && b > t) invalidate(l, t, r, b) else invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (px < 0f) return
            PointerArt.draw(canvas, fill, stroke, path, px, py, scale)
        }
    }
}
