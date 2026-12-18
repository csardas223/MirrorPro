package com.mirrorpro.app

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure trackpad logic for the cursor that lives on the phone's own screen.
 *
 * No Android imports: [TrackpadOverlay] feeds touch samples in and draws/injects what comes out,
 * and JVM unit tests drive the same code (drag over the whole screen, equal axis speed, many small
 * samples, clamping over the FULL real display including the bottom navigation bar, tap landing
 * at the cursor position).
 *
 * The cursor is drawn at the arrow tip. The tip is clamped to the full real display rectangle
 * (0..W-1, 0..H-1, including the navigation bar and cutout area), so it can reach every pixel at
 * the bottom edge and every navigation button. The arrow itself may extend past an edge and is
 * simply clipped by the display there.
 */
class TrackpadCursor {
    var displayW = 1f
        private set
    var displayH = 1f
        private set
    private var extL = 0f
    private var extT = 0f
    private var extR = 0f
    private var extB = 0f
    var x = 0.5f
        private set
    var y = 0.5f
        private set
    private var placed = false

    /** Bounds of the whole pointer box (drawing and dirty rects). */
    val boxLeft: Float get() = x - extL
    val boxTop: Float get() = y - extT
    val boxRight: Float get() = x + extR
    val boxBottom: Float get() = y + extB

    /**
     * Full real display size in pixels (current rotation) and pointer scale (26dp / 22).
     * No inset is subtracted: the cursor tip can reach every pixel, including the bottom
     * navigation bar. On a size change (rotation) the relative position is kept, then clamped.
     */
    fun setBounds(displayW: Int, displayH: Int, scale: Float) {
        val oldW = this.displayW
        val oldH = this.displayH
        this.displayW = displayW.coerceAtLeast(1).toFloat()
        this.displayH = displayH.coerceAtLeast(1).toFloat()
        extL = 4f * scale
        extT = 2.5f * scale
        extR = 18f * scale
        extB = 19.5f * scale
        if (!placed) {
            x = this.displayW / 2f
            y = this.displayH / 2f
            placed = true
        } else if (oldW != this.displayW || oldH != this.displayH) {
            x = x / oldW * this.displayW
            y = y / oldH * this.displayH
        }
        clamp()
    }

    /** Move by a finger delta in screen pixels. 1:1 on both axes: same speed in every direction. */
    fun moveBy(dx: Float, dy: Float): Boolean {
        val ox = x
        val oy = y
        x += dx
        y += dy
        clamp()
        return x != ox || y != oy
    }

    fun moveTo(nx: Float, ny: Float) {
        x = nx
        y = ny
        clamp()
    }

    /** Keep the tip inside the real display: 0..W-1 and 0..H-1 (bottom edge included). */
    fun clamp() {
        x = x.coerceIn(0f, (displayW - 1f).coerceAtLeast(0f))
        y = y.coerceIn(0f, (displayH - 1f).coerceAtLeast(0f))
    }
}

/** A phone-side gesture the overlay has to perform at the cursor position. */
sealed class PadAction {
    data class Tap(val x: Float, val y: Float) : PadAction()
    data class LongPress(val x: Float, val y: Float) : PadAction()
    data class DragDown(val x: Float, val y: Float) : PadAction()
    data class DragMove(val x: Float, val y: Float) : PadAction()
    data class DragUp(val x: Float, val y: Float) : PadAction()
    data class Scroll(val x: Float, val y: Float, val dyPx: Float) : PadAction()
}

/**
 * Trackpad gestures on the whole phone screen:
 *  - one finger down and moved: the cursor glides with the finger (every sample, no dead zone);
 *    the app under the cursor is not touched.
 *  - quick single tap: tap the phone at the cursor position (not at the finger).
 *  - hold still about 0.5 s: long press at the cursor. Moving the finger after the hold turns it
 *    into a drag at the cursor.
 *  - tap, then touch again quickly and move: drag at the cursor.
 *  - two fingers: move them up/down to scroll the app at the cursor; a quick two-finger tap is a
 *    long press at the cursor.
 */
class TrackpadEngine(
    val cursor: TrackpadCursor = TrackpadCursor(),
    var slopPx: Float = 24f,
    var holdMs: Long = 500L,
    var doubleTapMs: Long = 300L,
    var scrollStepPx: Float = 48f,
) {
    enum class State { IDLE, PENDING, MOVE, HOLD, DRAG, SCROLL, IGNORE }

    var state = State.IDLE
        private set

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var lastTapUp = Long.MIN_VALUE
    private var pendingDrag = false
    private var twoStartX = 0f
    private var twoStartY = 0f
    private var twoLastY = 0f
    private var twoFirstDownX = 0f
    private var twoFirstDownY = 0f
    private var twoAcc = 0f
    private var twoMoved = false
    private var twoDownAt = 0L
    private var twoTapPending = false

    /** True while a single finger has moved past the tap slop (a cursor drag, not a tap). */
    val movedPastSlop: Boolean get() = state == State.MOVE || state == State.HOLD || state == State.DRAG

    fun onDown(x: Float, y: Float, t: Long) {
        downX = x
        downY = y
        lastX = x
        lastY = y
        downTime = t
        pendingDrag = lastTapUp != Long.MIN_VALUE && t - lastTapUp in 1..doubleTapMs
        twoTapPending = false
        state = State.PENDING
    }

    /** One finger sample: historical samples and the current sample are fed one by one, in order. */
    fun onMove(x: Float, y: Float, t: Long): List<PadAction> {
        val dx = x - lastX
        val dy = y - lastY
        lastX = x
        lastY = y
        when (state) {
            State.PENDING -> {
                val dist = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                if (dist > slopPx && pendingDrag) {
                    // Tap then quick second touch and move: start dragging at the cursor.
                    val out = ArrayList<PadAction>(2)
                    out.add(PadAction.DragDown(cursor.x, cursor.y))
                    cursor.moveBy(dx, dy)
                    state = State.DRAG
                    out.add(PadAction.DragMove(cursor.x, cursor.y))
                    return out
                }
                if (dist > slopPx) state = State.MOVE
                cursor.moveBy(dx, dy)
                return emptyList()
            }
            State.MOVE -> {
                cursor.moveBy(dx, dy)
                return emptyList()
            }
            State.HOLD -> {
                val dist = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                if (dist > slopPx) {
                    // Hold then move: the long press becomes a drag at the cursor.
                    val out = ArrayList<PadAction>(2)
                    out.add(PadAction.DragDown(cursor.x, cursor.y))
                    cursor.moveBy(dx, dy)
                    state = State.DRAG
                    out.add(PadAction.DragMove(cursor.x, cursor.y))
                    return out
                }
                cursor.moveBy(dx, dy)
                return emptyList()
            }
            State.DRAG -> {
                cursor.moveBy(dx, dy)
                return listOf(PadAction.DragMove(cursor.x, cursor.y))
            }
            else -> return emptyList()
        }
    }

    /** Hold timer (about holdMs after down) while the finger stayed inside the slop. */
    fun onHold(): List<PadAction> {
        if (state != State.PENDING) return emptyList()
        state = State.HOLD
        return listOf(PadAction.LongPress(cursor.x, cursor.y))
    }

    fun onUp(x: Float, y: Float, t: Long): List<PadAction> {
        val s = state
        state = State.IDLE
        val out = ArrayList<PadAction>(2)
        when (s) {
            State.PENDING -> {
                if (t - downTime >= holdMs) {
                    out.add(PadAction.LongPress(cursor.x, cursor.y))
                } else {
                    out.add(PadAction.Tap(cursor.x, cursor.y))
                    lastTapUp = t
                }
            }
            State.HOLD -> lastTapUp = Long.MIN_VALUE // the long press was already sent on hold
            State.DRAG -> out.add(PadAction.DragUp(cursor.x, cursor.y))
            State.SCROLL, State.IGNORE -> {
                if (twoAcc != 0f) {
                    out.add(PadAction.Scroll(cursor.x, cursor.y, twoAcc))
                    twoAcc = 0f
                }
                if (twoTapPending) out.add(PadAction.LongPress(cursor.x, cursor.y))
            }
            else -> {}
        }
        pendingDrag = false
        twoTapPending = false
        return out
    }

    fun onCancel(): List<PadAction> {
        val out = ArrayList<PadAction>(1)
        if (state == State.DRAG) out.add(PadAction.DragUp(cursor.x, cursor.y))
        state = State.IDLE
        pendingDrag = false
        twoTapPending = false
        twoAcc = 0f
        return out
    }

    /** Second finger down: scroll mode. While a phone drag is active, the second finger is ignored. */
    fun onSecondDown(avgX: Float, avgY: Float, firstX: Float, firstY: Float, t: Long): List<PadAction> {
        if (state == State.DRAG) return emptyList()
        val out = ArrayList<PadAction>(1)
        state = State.SCROLL
        twoDownAt = t
        twoStartX = avgX
        twoStartY = avgY
        twoLastY = avgY
        twoFirstDownX = firstX
        twoFirstDownY = firstY
        twoAcc = 0f
        twoMoved = false
        twoTapPending = false
        return out
    }

    /** Average point of the two fingers while scrolling. [firstX]/[firstY] are finger 0. */
    fun onTwoFingerMove(avgX: Float, avgY: Float, firstX: Float, firstY: Float, t: Long): List<PadAction> {
        if (state != State.SCROLL) return emptyList()
        val dy = avgY - twoLastY
        twoLastY = avgY
        // Audit fix: compare the first finger with its own down position (not the midpoint with
        // the first finger's down position, which missed movement when both fingers moved).
        if (hypot((firstX - twoFirstDownX).toDouble(), (firstY - twoFirstDownY).toDouble()).toFloat() > slopPx) twoMoved = true
        twoAcc += dy
        if (abs(twoAcc) >= scrollStepPx) {
            val a = PadAction.Scroll(cursor.x, cursor.y, twoAcc)
            twoAcc = 0f
            twoMoved = true
            return listOf(a)
        }
        return emptyList()
    }

    /** One of the two fingers lifted; the other stays down (ignored) until all fingers are up. */
    fun onPointerUp(t: Long): List<PadAction> {
        val out = ArrayList<PadAction>(1)
        if (state == State.SCROLL) {
            if (twoAcc != 0f) {
                out.add(PadAction.Scroll(cursor.x, cursor.y, twoAcc))
                twoAcc = 0f
            }
            twoTapPending = !twoMoved && t - twoDownAt < 400L
            state = State.IGNORE
        }
        return out
    }
}
