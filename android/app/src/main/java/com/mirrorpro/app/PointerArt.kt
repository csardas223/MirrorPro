package com.mirrorpro.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/**
 * The one drawing path for both pointers on the phone: the mouse hover pointer sent from the
 * Chromebook page and the Trackpad mode cursor. A sleek rounded arrow, orange fill with a white
 * outline, in a 22x22 unit box with the tip at (4, 2.5). Both overlays draw this exact path.
 */
object PointerArt {
    const val BOX = 22f
    const val TIP_X = 4f
    const val TIP_Y = 2.5f
    /** The visible arrow spans x 3..16 and y 1..20.5 units (plus half the stroke). */
    const val VISIBLE_LEFT = 2.5f
    const val VISIBLE_TOP = 0.5f
    const val VISIBLE_RIGHT = 17f
    const val VISIBLE_BOTTOM = 21f

    fun buildPath(): Path = Path().apply {
        moveTo(4.99f, 3.35f)
        quadTo(4f, 2.5f, 4f, 1.2f)
        lineTo(4f, 15.7f)
        quadTo(4f, 17f, 4.98f, 16.15f)
        lineTo(6.92f, 14.45f)
        quadTo(7.9f, 13.6f, 8.4f, 14.8f)
        lineTo(9.9f, 18.4f)
        quadTo(10.4f, 19.6f, 11.59f, 19.08f)
        lineTo(11.71f, 19.02f)
        quadTo(12.9f, 18.5f, 12.39f, 17.3f)
        lineTo(10.91f, 13.8f)
        quadTo(10.4f, 12.6f, 11.7f, 12.6f)
        lineTo(14.5f, 12.6f)
        quadTo(15.8f, 12.6f, 14.81f, 11.76f)
        close()
    }

    fun newFill(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF8A1E.toInt()
        style = Paint.Style.FILL
    }

    fun newStroke(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    /** Draw the pointer with its tip at (tipX, tipY) in canvas pixels. */
    fun draw(canvas: Canvas, fill: Paint, stroke: Paint, path: Path, tipX: Float, tipY: Float, scale: Float) {
        canvas.save()
        canvas.translate(tipX - TIP_X * scale, tipY - TIP_Y * scale)
        canvas.scale(scale, scale)
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
        canvas.restore()
    }

    /**
     * Draw the Trackpad cursor so the arrow stays visible at the right and bottom screen edges
     * (audit M11). The hotspot tip stays clamped at (tipX, tipY), but when the arrow body would
     * extend past the right/bottom edge it is mirrored around the tip so the body extends inward.
     */
    fun drawClamped(canvas: Canvas, fill: Paint, stroke: Paint, path: Path, tipX: Float, tipY: Float, scale: Float, displayW: Int, displayH: Int) {
        val mirror = TrackpadGestureLogic.mirrorForEdge(tipX, tipY, scale, displayW, displayH)
        canvas.save()
        canvas.translate(tipX, tipY)
        if (mirror.flipX || mirror.flipY) {
            canvas.scale(if (mirror.flipX) -1f else 1f, if (mirror.flipY) -1f else 1f)
        }
        canvas.translate(-TIP_X * scale, -TIP_Y * scale)
        canvas.scale(scale, scale)
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
        canvas.restore()
    }
}
