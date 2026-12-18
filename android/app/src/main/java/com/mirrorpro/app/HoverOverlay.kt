package com.mirrorpro.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The mouse pointer shown on the phone's own screen while the Chromebook mouse hovers over the
 * mirrored picture. It is drawn in a TYPE_ACCESSIBILITY_OVERLAY window, which an accessibility
 * service may add without any extra permission. The window is not focusable and not touchable,
 * so it never blocks taps or typing.
 *
 * Same look as the pointer on the web page: a rounded arrow, orange fill with a white outline.
 * Coordinates are normalized 0..1 over the real display, so it follows rotation and folding.
 */
class HoverOverlay(private val svc: AccessibilityService) {
    private var wm: WindowManager? = null
    private var view: PointerView? = null
    private var params: WindowManager.LayoutParams? = null
    private var failed = false

    /** Show the pointer at normalized (nx, ny). Any thread (call on the main thread). */
    fun show(nx: Float, ny: Float) {
        if (failed) return
        try {
            val v = view ?: add()
            val (w, h) = ControlService.displaySize(svc)
            val p = params
            if (p != null && (p.width != w || p.height != h)) {
                p.width = w; p.height = h
                wm?.updateViewLayout(v, p)
            }
            v.setPos(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
            if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
            v.invalidate()
        } catch (_: Throwable) {
            failed = true
        }
    }

    fun hide() {
        try { view?.let { if (it.visibility != View.INVISIBLE) it.visibility = View.INVISIBLE } } catch (_: Throwable) {}
    }

    fun destroy() {
        try { view?.let { wm?.removeView(it) } } catch (_: Throwable) {}
        view = null; params = null; wm = null
    }

    private fun add(): PointerView {
        val w = svc.getSystemService(WindowManager::class.java)
        val (dw, dh) = ControlService.displaySize(svc)
        val v = PointerView(svc)
        val lp = WindowManager.LayoutParams(
            dw, dh,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.title = "MirrorProHover"
        w.addView(v, lp)
        wm = w; params = lp; view = v
        return v
    }

    private class PointerView(ctx: Context) : View(ctx) {
        private val density = resources.displayMetrics.density
        private val sizePx = 26f * density
        private val scale = sizePx / 22f
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF8A1E.toInt()
            style = Paint.Style.FILL
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val path = Path()
        private var nx = 0.5f
        private var ny = 0.5f

        init {
            // Same shape as the web page pointer: 22-unit box, tip at (4.0, 2.5).
            path.moveTo(4.99f, 3.35f)
            path.quadTo(4f, 2.5f, 4f, 1.2f)
            path.lineTo(4f, 15.7f)
            path.quadTo(4f, 17f, 4.98f, 16.15f)
            path.lineTo(6.92f, 14.45f)
            path.quadTo(7.9f, 13.6f, 8.4f, 14.8f)
            path.lineTo(9.9f, 18.4f)
            path.quadTo(10.4f, 19.6f, 11.59f, 19.08f)
            path.lineTo(11.71f, 19.02f)
            path.quadTo(12.9f, 18.5f, 12.39f, 17.3f)
            path.lineTo(10.91f, 13.8f)
            path.quadTo(10.4f, 12.6f, 11.7f, 12.6f)
            path.lineTo(14.5f, 12.6f)
            path.quadTo(15.8f, 12.6f, 14.81f, 11.76f)
            path.close()
        }

        fun setPos(x: Float, y: Float) { nx = x; ny = y }

        override fun onDraw(canvas: Canvas) {
            val tx = nx * width - 4f * scale
            val ty = ny * height - 2.5f * scale
            canvas.save()
            canvas.translate(tx, ty)
            canvas.scale(scale, scale)
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
            canvas.restore()
        }
    }
}
