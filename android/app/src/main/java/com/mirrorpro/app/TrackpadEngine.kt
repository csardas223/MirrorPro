package com.mirrorpro.app

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure trackpad logic for the cursor that lives on the phone's own screen.
 *
 * No Android imports: [TrackpadOverlay] feeds touch samples in and injects what comes out, and
 * JVM unit tests drive the same code (cursor movement, clamping over the FULL real display
 * including the bottom navigation bar, tap landing at the cursor position).
 *
 * Android 14/15 cancels every pending injected gesture as soon as a real finger touches the
 * screen again. So this engine NEVER asks for an injection while a finger is down:
 *  - taps are emitted on ACTION_UP;
 *  - a 0.5 s hold marks HOLD and the long press is emitted on ACTION_UP (after the finger lifts);
 *  - drags (hold-then-move and tap-then-move) buffer the movement and emit ONE [PadAction.Drag]
 *    swipe on release;
 *  - two-finger scrolling buffers the total delta and emits ONE [PadAction.Scroll] after ALL
 *    fingers are up (a quick two-finger tap emits a long press on ACTION_UP).
 *
 * The cursor tip is clamped to the full real display rectangle (0..W-1, 0..H-1, including the
 * navigation bar and cutout area), so it can reach every pixel at the bottom edge and every
 * navigation button.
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

/**
 * A phone-side gesture the overlay performs AFTER the real finger(s) have lifted.
 * Nothing in this list may be injected while a finger is still down (Android 14/15 cancels it).
 */
sealed class PadAction {
    data class Tap(val x: Float, val y: Float) : PadAction()
    data class LongPress(val x: Float, val y: Float) : PadAction()
    /** Buffered drag from where it started (x1,y1) to where it was released (x2,y2). */
    data class Drag(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val durationMs: Long) : PadAction()
    /** Buffered total two-finger scroll delta; overlay turns it into one safe swipe after lift. */
    data class Scroll(val x: Float, val y: Float, val dyPx: Float) : PadAction()
}

/**
 * Trackpad gestures on the whole phone screen:
 *  - one finger down and moved: the cursor glides with the finger (every sample, no dead zone);
 *    the app under the cursor is not touched.
 *  - quick single tap: after lift, tap the phone at the cursor position (not at the finger).
 *  - hold still about 0.5 s: after lift, long press at the cursor. Moving the finger after the
 *    hold turns it into a buffered drag at the cursor.
 *  - tap, then touch again quickly and move: buffered drag at the cursor.
 *  - two fingers: move them up/down to scroll the app at the cursor; the total delta is buffered
 *    and sent as one swipe after both fingers lift. A quick still two-finger tap is a long press
 *    after lift.
 */
class TrackpadEngine(
    val cursor: TrackpadCursor = TrackpadCursor(),
    var slopPx: Float = 24f,
    var holdMs: Long = 500L,
    var doubleTapMs: Long = 250L,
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
    private var dragStartX = 0f
    private var dragStartY = 0f
    /** Time of the last emitted LongPress; suppresses a quick two-finger tap right after it. */
    private var longPressAt = Long.MIN_VALUE

    /** True while a single finger has moved past the tap slop (a cursor drag, not a tap). */
    val movedPastSlop: Boolean get() = state == State.MOVE || state == State.HOLD || state == State.DRAG

    /** True while the one-finger cursor is active (useful for tests/overlay). */
    val dragging: Boolean get() = state == State.DRAG

    fun onDown(x: Float, y: Float, t: Long) {
        downX = x
        downY = y
        lastX = x
        lastY = y
        downTime = t
        pendingDrag = lastTapUp != Long.MIN_VALUE && t - lastTapUp in 1..doubleTapMs
        twoTapPending = false
        twoAcc = 0f
        twoMoved = false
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
                    // Tap then quick second touch and move: start a buffered drag at the cursor.
                    dragStartX = cursor.x
                    dragStartY = cursor.y
                    cursor.moveBy(dx, dy)
                    state = State.DRAG
                    return emptyList()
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
                    // Hold then move: the hold becomes a buffered drag at the cursor.
                    dragStartX = cursor.x
                    dragStartY = cursor.y
                    cursor.moveBy(dx, dy)
                    state = State.DRAG
                    return emptyList()
                }
                cursor.moveBy(dx, dy)
                return emptyList()
            }
            State.DRAG -> {
                // Buffer the drag path; nothing is injected until the finger lifts.
                cursor.moveBy(dx, dy)
                return emptyList()
            }
            else -> return emptyList()
        }
    }

    /**
     * Hold timer fired (about holdMs after down) while the finger stayed inside the slop.
     * No gesture is injected while the finger is down: this only moves PENDING -> HOLD and the
     * long press is emitted on ACTION_UP. (A second finger still turns it into a scroll.)
     */
    fun onHold(): List<PadAction> {
        if (state != State.PENDING) return emptyList()
        state = State.HOLD
        return emptyList()
    }

    fun onUp(x: Float, y: Float, t: Long): List<PadAction> {
        val s = state
        state = State.IDLE
        val out = ArrayList<PadAction>(1)
        when (s) {
            State.PENDING -> {
                if (t - downTime >= holdMs) {
                    out.add(PadAction.LongPress(cursor.x, cursor.y))
                    longPressAt = t
                    lastTapUp = Long.MIN_VALUE
                } else {
                    out.add(PadAction.Tap(cursor.x, cursor.y))
                    lastTapUp = t
                }
            }
            State.HOLD -> {
                // Held still for holdMs and lifted: long press now (after the finger is up).
                out.add(PadAction.LongPress(cursor.x, cursor.y))
                longPressAt = t
                lastTapUp = Long.MIN_VALUE
            }
            State.DRAG -> {
                val dist = hypot((cursor.x - dragStartX).toDouble(), (cursor.y - dragStartY).toDouble()).toFloat()
                val duration = TrackpadGestureLogic.dragDuration(dist)
                out.add(PadAction.Drag(dragStartX, dragStartY, cursor.x, cursor.y, duration))
                lastTapUp = Long.MIN_VALUE
            }
            State.SCROLL, State.IGNORE -> {
                val wantsScroll = abs(twoAcc) >= TrackpadGestureLogic.MIN_SCROLL_DELTA_PX
                if (wantsScroll) {
                    out.add(PadAction.Scroll(cursor.x, cursor.y, twoAcc))
                } else if (twoTapPending && (longPressAt == Long.MIN_VALUE || t - longPressAt > doubleTapMs)) {
                    // Low: never emit a second long press from a quick two-finger tap right after
                    // a long press was already sent.
                    out.add(PadAction.LongPress(cursor.x, cursor.y))
                    longPressAt = t
                    lastTapUp = Long.MIN_VALUE
                }
            }
            State.MOVE -> lastTapUp = Long.MIN_VALUE
            else -> {}
        }
        pendingDrag = false
        twoTapPending = false
        twoAcc = 0f
        twoMoved = false
        return out
    }

    /** ACTION_CANCEL: throw away buffered drag/scroll/long press; never inject a stray gesture. */
    fun onCancel(): List<PadAction> {
        state = State.IDLE
        pendingDrag = false
        twoTapPending = false
        twoAcc = 0f
        twoMoved = false
        longPressAt = Long.MIN_VALUE
        return emptyList()
    }

    /** Second finger down: scroll mode. While a phone drag is active, the second finger is ignored. */
    fun onSecondDown(avgX: Float, avgY: Float, firstX: Float, firstY: Float, t: Long): List<PadAction> {
        if (state == State.DRAG || state == State.IGNORE) return emptyList()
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
        return emptyList()
    }

    /** Average point of the two fingers while scrolling. Deltas are buffered; no action yet. */
    fun onTwoFingerMove(avgX: Float, avgY: Float, firstX: Float, firstY: Float, t: Long): List<PadAction> {
        if (state != State.SCROLL) return emptyList()
        val dy = avgY - twoLastY
        twoLastY = avgY
        // Compare the first finger with its own down position (not the midpoint with the
        // first finger's down position, which missed movement when both fingers moved).
        if (hypot((firstX - twoFirstDownX).toDouble(), (firstY - twoFirstDownY).toDouble()).toFloat() > slopPx) twoMoved = true
        twoAcc += dy
        return emptyList()
    }

    /**
     * One of the two fingers lifted; the other stays down (ignored) until all fingers are up.
     * Nothing is emitted here: the buffered scroll or two-finger long press fires on ACTION_UP.
     */
    fun onPointerUp(t: Long): List<PadAction> {
        if (state == State.SCROLL) {
            // Audit M1: whenever a scroll will be emitted, it is not also a two-finger tap.
            if (abs(twoAcc) >= TrackpadGestureLogic.MIN_SCROLL_DELTA_PX) twoMoved = true
            twoTapPending = !twoMoved && t - twoDownAt < 400L
            state = State.IGNORE
        }
        return emptyList()
    }

    /**
     * Resync the single-finger reference point without moving the cursor. Called when a second
     * finger touches or lifts during a buffered drag, so the remaining finger never makes the
     * cursor jump (audit M3).
     */
    fun resyncPointer(x: Float, y: Float) {
        lastX = x
        lastY = y
    }
}
