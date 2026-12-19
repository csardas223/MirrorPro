package com.mirrorpro.app

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure geometry and duration helpers for the Trackpad mode's after-lift gestures and pointer
 * drawing. No Android imports, so JVM unit tests cover the edge cases (bottom/right screen edges,
 * safe scroll path away from system gesture areas, distance-scaled swipe duration, mirrored
 * pointer near the right/bottom edge).
 */
object TrackpadGestureLogic {
    data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val durationMs: Long)

    /** Ignore tiny scroll jitter: a swipe shorter than this is not injected. */
    const val MIN_SWIPE_PX = 4f

    /** Smallest accumulated two-finger delta that counts as a scroll (instead of a tap). */
    const val MIN_SCROLL_DELTA_PX = 4f

    /**
     * Build ONE swipe for a buffered two-finger scroll after all fingers are up.
     *
     * The swipe path is decoupled from the cursor: the cursor can sit on the bottom navigation
     * bar or the right edge, but the swipe happens inside the app area, clear of the top status
     * pull-down and the bottom/side system gesture zones. The path length keeps the full finger
     * delta when it fits in the safe band. Duration grows with the distance (about 60-400 ms)
     * instead of a fixed 160 ms flick.
     */
    fun scrollSwipe(displayW: Int, displayH: Int, cursorX: Float, cursorY: Float, dyPx: Float): Swipe? {
        val w = displayW.coerceAtLeast(1).toFloat()
        val h = displayH.coerceAtLeast(1).toFloat()
        if (abs(dyPx) < MIN_SWIPE_PX) return null
        val minY = h * 0.06f
        val maxY = h * 0.82f
        val band = (maxY - minY).coerceAtLeast(1f)
        val travel = dyPx.coerceIn(-band, band)
        if (abs(travel) < MIN_SWIPE_PX) return null
        // Keep the horizontal path away from the left/right edge gesture areas.
        val x = cursorX.coerceIn(w * 0.10f, w * 0.90f)
        // Shift the [cursorY, cursorY + travel] segment as a whole into [minY, maxY].
        val segMin = minOf(cursorY, cursorY + travel)
        val segMax = maxOf(cursorY, cursorY + travel)
        var startY = cursorY
        if (segMax > maxY) startY -= (segMax - maxY)
        if (segMin + (startY - cursorY) < minY) startY += minY - (segMin + (startY - cursorY))
        val endY = startY + travel
        val dist = abs(endY - startY)
        if (dist < MIN_SWIPE_PX) return null
        val duration = (60f + dist * 0.35f).coerceIn(60f, 400f).toLong()
        return Swipe(
            x,
            startY.coerceIn(1f, (h - 2f).coerceAtLeast(1f)),
            x,
            endY.coerceIn(1f, (h - 2f).coerceAtLeast(1f)),
            duration,
        )
    }

    /** Build ONE swipe from the buffered drag path (start point to release point) after lift. */
    fun dragSwipe(displayW: Int, displayH: Int, x1: Float, y1: Float, x2: Float, y2: Float): Swipe? {
        val w = displayW.coerceAtLeast(1).toFloat()
        val h = displayH.coerceAtLeast(1).toFloat()
        val ax = x1.coerceIn(1f, (w - 2f).coerceAtLeast(1f))
        val ay = y1.coerceIn(1f, (h - 2f).coerceAtLeast(1f))
        val bx = x2.coerceIn(1f, (w - 2f).coerceAtLeast(1f))
        val by = y2.coerceIn(1f, (h - 2f).coerceAtLeast(1f))
        val dist = hypot((bx - ax).toDouble(), (by - ay).toDouble()).toFloat()
        if (dist < MIN_SWIPE_PX) return null
        return Swipe(ax, ay, bx, by, dragDuration(dist))
    }

    /** Drag swipe duration: scales with distance, clamped to a smooth range. */
    fun dragDuration(distancePx: Float): Long = (100f + distancePx * 0.30f).coerceIn(100f, 500f).toLong()

    /** Where the cursor arrow must be mirrored so its body stays visible at the right/bottom edge. */
    data class Mirror(val flipX: Boolean, val flipY: Boolean)

    fun mirrorForEdge(tipX: Float, tipY: Float, scale: Float, displayW: Int, displayH: Int): Mirror {
        val extR = 18f * scale
        val extB = 19.5f * scale
        return Mirror(
            flipX = tipX + extR > displayW,
            flipY = tipY + extB > displayH,
        )
    }
}
