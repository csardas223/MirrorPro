package com.mirrorpro.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackpadEngineTest {
    private val scale = 26f / 22f // 26dp pointer at density 1

    private fun engine(w: Int = 1080, h: Int = 2400): TrackpadEngine {
        val c = TrackpadCursor()
        c.setBounds(w, h, scale)
        return TrackpadEngine(c, slopPx = 8f, holdMs = 500L, doubleTapMs = 300L, scrollStepPx = 40f)
    }

    @Test
    fun dragAnywhereOnWholeScreenMovesCursorOneToOne() {
        val e = engine()
        val c = e.cursor
        // Start a drag at the very top-left corner of the screen, not only in the middle.
        e.onDown(2f, 2f, 0L)
        val x0 = c.x
        val y0 = c.y
        e.onMove(102f, 52f, 16L)
        assertEquals(x0 + 100f, c.x, 0.001f)
        assertEquals(y0 + 50f, c.y, 0.001f)
        // Keep moving from the bottom-right corner of the screen: cursor still moves.
        val x1 = c.x
        val y1 = c.y
        e.onMove(402f, 352f, 32L)
        assertEquals(x1 + 300f, c.x, 0.001f)
        assertEquals(y1 + 300f, c.y, 0.001f)
        assertTrue(e.onUp(402f, 352f, 48L).isEmpty()) // cursor-only movement never touches the app
    }

    @Test
    fun equalAxisSpeedInEveryDirection() {
        val e = engine()
        val c = e.cursor
        c.moveTo(500f, 1200f)
        c.moveBy(100f, 0f)
        val dx = c.x - 500f
        c.moveTo(500f, 1200f)
        c.moveBy(0f, 100f)
        val dy = c.y - 1200f
        assertEquals(100f, dx, 0.001f)
        assertEquals(100f, dy, 0.001f)
        // Diagonal: same 1:1 speed on both axes.
        c.moveTo(500f, 1200f)
        c.moveBy(-37f, 37f)
        assertEquals(463f, c.x, 0.001f)
        assertEquals(1237f, c.y, 0.001f)
    }

    @Test
    fun manySmallMovesAreAllAppliedWithoutLoss() {
        val e = engine()
        val c = e.cursor
        c.moveTo(200f, 1200f)
        e.onDown(500f, 1200f, 0L)
        var x = 500f
        var y = 1200f
        var t = 0L
        var actions = 0
        // 2000 tiny samples (0.25 px each): the cursor must follow the full finger path.
        for (i in 0 until 2000) {
            x += 0.25f
            y += 0.125f
            t += 4L
            actions += e.onMove(x, y, t).size
        }
        assertEquals(0, actions) // cursor-only drag never touches the app
        assertEquals(200f + 500f, c.x, 0.05f)
        assertEquals(1200f + 250f, c.y, 0.05f)
    }

    @Test
    fun cursorTipReachesBottomNavigationBarEdgeInPortrait() {
        val e = engine(1080, 2400) // full display, no safe-area inset
        val c = e.cursor
        // Default start is the screen center.
        assertEquals(540f, c.x, 0.001f)
        assertEquals(1200f, c.y, 0.001f)
        // Push the cursor far past the bottom-right: the TIP must reach the real last pixel
        // (1080-1, 2400-1), including the navigation bar / gesture area at the bottom edge.
        c.moveBy(5000f, 5000f)
        assertEquals(1079f, c.x, 0.001f)
        assertEquals(2399f, c.y, 0.001f)
        // The pointer box extends past the edge and is clipped by the display there.
        assertTrue(c.boxRight > 1080f)
        assertTrue(c.boxBottom > 2400f)
        // Back to the top-left corner: tip reaches pixel 0,0.
        c.moveBy(-9000f, -9000f)
        assertEquals(0f, c.x, 0.001f)
        assertEquals(0f, c.y, 0.001f)
        // Bottom nav buttons are reachable: drag the cursor onto the Back button at bottom-left.
        c.moveTo(80f, 2399f)
        assertEquals(80f, c.x, 0.001f)
        assertEquals(2399f, c.y, 0.001f)
    }

    @Test
    fun tapAtBottomEdgeLandsOnNavigationArea() {
        val e = engine(1080, 2400)
        val c = e.cursor
        // Move the cursor to the bottom navigation bar (Home button area), then release.
        e.onDown(500f, 1800f, 0L)
        e.onMove(500f, 3000f, 16L) // finger drags down past the edge -> tip clamps to last bottom pixel
        e.onUp(500f, 3000f, 32L)
        assertEquals(2399f, c.y, 0.001f)
        // Tap with the finger somewhere else on the screen: the tap must land at the cursor tip
        // on the navigation bar, not at the finger.
        e.onDown(10f, 10f, 1000L)
        val acts = e.onUp(10f, 10f, 1060L)
        assertEquals(1, acts.size)
        val tap = acts[0] as PadAction.Tap
        assertEquals(c.x, tap.x, 0.001f)
        assertEquals(2399f, tap.y, 0.001f)
        assertTrue("tap is not at the finger", tap.x != 10f || tap.y != 10f)
    }

    @Test
    fun cursorStaysInsideFullDisplayInLandscapeAndAfterRotation() {
        val e = engine(1080, 2400)
        val c = e.cursor
        // Put the cursor near the bottom-right corner in portrait.
        c.moveTo(5000f, 5000f)
        assertEquals(2400 - 1f, c.y, 0.001f)
        // Rotate to landscape: full display 2400x1080, no safe-area inset.
        c.setBounds(2400, 1080, scale)
        // Relative position kept (near bottom-right), then clamped to the full display.
        assertTrue(c.x > 1200f && c.y > 540f)
        assertTrue(c.x <= 2399f && c.y <= 1079f)
        // Drag far past every edge in landscape.
        c.moveBy(9000f, 9000f)
        assertEquals(2399f, c.x, 0.001f)
        assertEquals(1079f, c.y, 0.001f)
        c.moveBy(-9000f, -9000f)
        assertEquals(0f, c.x, 0.001f)
        assertEquals(0f, c.y, 0.001f)
        // Rotate back to portrait: still inside.
        c.setBounds(1080, 2400, scale)
        assertTrue(c.x in 0f..1079f && c.y in 0f..2399f)
        c.clamp()
        assertTrue(c.x <= 1079f && c.y <= 2399f)
    }

    @Test
    fun tapLandsAtCursorNotAtFinger() {
        val e = engine()
        val c = e.cursor
        // Move the cursor to a known spot (the finger is somewhere else on the screen).
        e.onDown(100f, 100f, 0L)
        e.onMove(300f, 500f, 16L)
        e.onUp(300f, 500f, 32L)
        val cx = c.x
        val cy = c.y
        assertEquals(740f, cx, 0.001f) // center 540 + move delta 200
        assertEquals(1600f, cy, 0.001f) // center 1200 + move delta 400
        // Now tap with the finger at the top-left corner: the tap must land at the cursor.
        e.onDown(10f, 10f, 1000L)
        val acts = e.onUp(10f, 10f, 1060L)
        assertEquals(1, acts.size)
        val tap = acts[0] as PadAction.Tap
        assertEquals(cx, tap.x, 0.001f)
        assertEquals(cy, tap.y, 0.001f)
        assertTrue("tap is not at the finger", tap.x != 10f || tap.y != 10f)
    }

    @Test
    fun holdNeverInjectsWhileFingerDownAndLongPressFiresOnLift() {
        val e = engine()
        val c = e.cursor
        c.moveTo(400f, 900f)
        e.onDown(50f, 50f, 0L)
        assertTrue(e.onMove(52f, 51f, 100L).isEmpty()) // tiny jitter inside slop
        // Audit C1: the hold timer must NOT inject a long press while the finger is still down.
        assertTrue("no gesture while the finger is down", e.onHold().isEmpty())
        assertEquals(TrackpadEngine.State.HOLD, e.state)
        // Lift after the hold: now the long press is emitted, at the cursor.
        val up = e.onUp(52f, 51f, 700L)
        assertEquals(1, up.size)
        val lp = up[0] as PadAction.LongPress
        assertEquals(c.x, lp.x, 0.001f)
        assertEquals(c.y, lp.y, 0.001f)
    }

    @Test
    fun holdThenMoveBuffersDragAndInjectsOneSwipeOnLift() {
        val e = engine()
        val c = e.cursor
        c.moveTo(400f, 900f)
        e.onDown(50f, 50f, 0L)
        assertTrue(e.onHold().isEmpty()) // finger down: only enters HOLD
        // Move after the hold: buffered drag; nothing is injected while the finger is down.
        assertTrue(e.onMove(150f, 50f, 700L).isEmpty())
        assertTrue(e.onMove(250f, 120f, 760L).isEmpty())
        assertEquals(TrackpadEngine.State.DRAG, e.state)
        assertEquals(600f, c.x, 0.001f)
        assertEquals(970f, c.y, 0.001f)
        // Lift: ONE buffered drag from the start point to the release point.
        val up = e.onUp(250f, 120f, 800L)
        assertEquals(1, up.size)
        val d = up[0] as PadAction.Drag
        assertEquals(400f, d.x1, 0.001f)
        assertEquals(900f, d.y1, 0.001f)
        assertEquals(600f, d.x2, 0.001f)
        assertEquals(970f, d.y2, 0.001f)
        assertTrue(d.durationMs in 100..500)
    }

    @Test
    fun tapThenQuickSecondTouchBuffersDragUntilLift() {
        val e = engine()
        val c = e.cursor
        c.moveTo(500f, 1000f)
        e.onDown(100f, 100f, 0L)
        val tap = e.onUp(100f, 100f, 50L)
        assertTrue(tap[0] is PadAction.Tap)
        // Second touch within doubleTapMs, then move: buffered drag starts at the cursor.
        e.onDown(100f, 100f, 200L)
        val mv = e.onMove(160f, 100f, 260L)
        assertTrue("no live injection while finger is down", mv.isEmpty())
        assertEquals(TrackpadEngine.State.DRAG, e.state)
        assertEquals(560f, c.x, 0.001f)
        val up = e.onUp(160f, 100f, 300L)
        assertEquals(1, up.size)
        val d = up[0] as PadAction.Drag
        assertEquals(500f, d.x1, 0.001f)
        assertEquals(1000f, d.y1, 0.001f)
        assertEquals(560f, d.x2, 0.001f)
        assertEquals(1000f, d.y2, 0.001f)
    }

    @Test
    fun twoFingerScrollBuffersTotalDeltaUntilAllFingersAreUp() {
        val e = engine()
        val c = e.cursor
        c.moveTo(540f, 1200f)
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        // Move both fingers down 25 px twice: buffered, no injection while fingers are down.
        assertTrue(e.onTwoFingerMove(325f, 1025f, 300f, 1025f, 40L).isEmpty())
        assertTrue(e.onTwoFingerMove(325f, 1050f, 300f, 1050f, 60L).isEmpty())
        // First finger lifts: still nothing (one finger is still down).
        assertTrue(e.onPointerUp(80L).isEmpty())
        // Last finger lifts: ONE scroll action with the total buffered delta.
        val up = e.onUp(350f, 1050f, 100L)
        assertEquals(1, up.size)
        val sc = up[0] as PadAction.Scroll
        assertEquals(c.x, sc.x, 0.001f)
        assertEquals(c.y, sc.y, 0.001f)
        assertEquals(50f, sc.dyPx, 0.001f) // fingers down -> positive scroll delta
    }

    @Test
    fun twoFingerTapEmitsOnlyLongPressAfterAllFingersLift() {
        val e = engine()
        val c = e.cursor
        c.moveTo(540f, 1200f)
        e.onDown(300f, 1000f, 1000L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 1020L)
        // First finger up: still no gesture.
        assertEquals(0, e.onPointerUp(1060L).size)
        // Last finger up: exactly one LongPress at the cursor.
        val up = e.onUp(325f, 1000f, 1080L)
        assertEquals(1, up.size)
        val p = up[0] as PadAction.LongPress
        assertEquals(c.x, p.x, 0.001f)
        assertEquals(c.y, p.y, 0.001f)
    }

    @Test
    fun twoFingerSmallMoveEmitsOnlyScrollNotLongPress() {
        val e = engine()
        // Audit M1: finger 0 moves 6 px (inside slop 8), both fingers total 6 px (above the 4 px
        // scroll threshold). The old engine emitted a residual Scroll AND a LongPress.
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        assertTrue(e.onTwoFingerMove(325f, 1006f, 300f, 1006f, 40L).isEmpty())
        // Pointer up: sets scroll-emitted and clears the two-finger tap flag; emits nothing yet.
        assertTrue(e.onPointerUp(60L).isEmpty())
        val up = e.onUp(325f, 1006f, 80L)
        assertEquals(1, up.size)
        assertTrue(up[0] is PadAction.Scroll)
        assertFalse(up.any { it is PadAction.LongPress })
    }

    @Test
    fun twoFingerTinyJitterUnderScrollThresholdIsStillATap() {
        val e = engine()
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        // Finger 0 moves 3 px (inside slop), total 1.5 px (below the 4 px scroll threshold).
        assertTrue(e.onTwoFingerMove(326.5f, 1001.5f, 301.5f, 1001.5f, 40L).isEmpty())
        assertTrue(e.onPointerUp(50L).isEmpty())
        val up = e.onUp(326.5f, 1001.5f, 70L)
        assertEquals(1, up.size)
        assertTrue(up[0] is PadAction.LongPress)
    }

    @Test
    fun twoFingerMovePastSlopWithZeroNetScrollEmitsNothing() {
        val e = engine()
        // Finger 0 moves 20 px past slop, then the fingers come back to the start point: not a tap,
        // no net scroll, so no gesture at all.
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        e.onTwoFingerMove(325f, 1020f, 300f, 1020f, 40L)
        e.onTwoFingerMove(325f, 1000f, 300f, 1000f, 60L)
        assertTrue(e.onPointerUp(80L).isEmpty())
        assertTrue(e.onUp(325f, 1000f, 100L).isEmpty())
    }

    @Test
    fun secondFingerDuringDragDoesNotJumpCursor() {
        val e = engine()
        val c = e.cursor
        c.moveTo(540f, 1200f)
        e.onDown(100f, 100f, 0L)
        e.onHold() // long press is deferred to lift
        e.onMove(150f, 100f, 600L) // starts buffered drag: cursor +50
        assertEquals(TrackpadEngine.State.DRAG, e.state)
        assertEquals(590f, c.x, 0.001f)
        // Second finger down during the drag: ignored, stays DRAG, resync to finger 0.
        assertTrue(e.onSecondDown(175f, 100f, 150f, 100f, 640L).isEmpty())
        assertEquals(TrackpadEngine.State.DRAG, e.state)
        e.resyncPointer(150f, 100f)
        // While two fingers are down the moves are ignored. The second finger lifts: resync to
        // the remaining finger at its current position (155, 100) without moving the cursor.
        e.resyncPointer(155f, 100f)
        assertEquals(590f, c.x, 0.001f)
        // The small next move of the remaining finger moves the cursor by only 2 px (no jump).
        e.onMove(157f, 100f, 720L)
        assertEquals(592f, c.x, 0.001f)
        assertEquals(1200f, c.y, 0.001f)
        val up = e.onUp(157f, 100f, 760L)
        assertEquals(1, up.size)
        val d = up[0] as PadAction.Drag
        assertEquals(540f, d.x1, 0.001f)
        assertEquals(592f, d.x2, 0.001f)
    }

    @Test
    fun cancelDiscardsBufferedDragAndNeverInjectsAStrayGesture() {
        val e = engine()
        e.onDown(100f, 100f, 0L)
        e.onHold()
        e.onMove(200f, 100f, 600L)
        e.onMove(260f, 100f, 616L)
        assertEquals(TrackpadEngine.State.DRAG, e.state)
        // Audit H4: cancel must not inject a tap or a drag.
        assertTrue(e.onCancel().isEmpty())
        assertEquals(TrackpadEngine.State.IDLE, e.state)
        assertFalse(e.movedPastSlop)
        // A later up with no new down also emits nothing.
        assertTrue(e.onUp(260f, 100f, 700L).isEmpty())
    }

    @Test
    fun scrollSwipePathAtEdgesStaysInAppAreaAndScalesDuration() {
        // Cursor on the very bottom pixel, fingers move down 300 px (audit M4).
        val bottom = TrackpadGestureLogic.scrollSwipe(1080, 2400, 1079f, 2399f, 300f)
        assertNotNull(bottom)
        bottom!!
        assertEquals(1080f * 0.90f, bottom.x1, 0.01f) // away from the right edge gesture area
        assertEquals(2400f * 0.82f, bottom.y2, 0.01f) // ends above the bottom gesture area
        assertEquals(300f, bottom.y2 - bottom.y1, 0.01f) // full delta kept
        assertTrue(bottom.y1 >= 2400f * 0.06f)
        assertTrue(bottom.durationMs in 60..400)
        // Cursor on the very top pixel, fingers move up 300 px: path shifts down into the app area.
        val top = TrackpadGestureLogic.scrollSwipe(1080, 2400, 0f, 0f, -300f)
        assertNotNull(top)
        top!!
        assertEquals(1080f * 0.10f, top.x1, 0.01f)
        assertEquals(2400f * 0.06f, top.y2, 0.01f)
        assertEquals(-300f, top.y2 - top.y1, 0.01f)
        // Tiny jitter is ignored.
        assertNull(TrackpadGestureLogic.scrollSwipe(1080, 2400, 540f, 1200f, 2f))
        // Huge delta is clamped to the safe band, still one swipe, duration capped at 400 ms.
        val huge = TrackpadGestureLogic.scrollSwipe(1080, 2400, 540f, 1200f, 5000f)
        assertNotNull(huge)
        huge!!
        assertTrue(huge.y2 <= 2400f * 0.82f + 0.01f)
        assertTrue(huge.y1 >= 2400f * 0.06f - 0.01f)
        assertTrue(huge.durationMs <= 400)
        // Duration grows with distance.
        val short = TrackpadGestureLogic.scrollSwipe(1080, 2400, 540f, 1200f, 40f)!!
        val long = TrackpadGestureLogic.scrollSwipe(1080, 2400, 540f, 1200f, 800f)!!
        assertTrue(long.durationMs > short.durationMs)
        assertTrue(short.durationMs >= 60)
    }

    @Test
    fun dragSwipeClampsToDisplayAndRejectsTinyMovement() {
        val sw = TrackpadGestureLogic.dragSwipe(1080, 2400, 10f, 20f, 500f, 700f)
        assertNotNull(sw)
        sw!!
        assertEquals(10f, sw.x1, 0.001f)
        assertEquals(500f, sw.x2, 0.001f)
        assertTrue(sw.durationMs in 100..500)
        // Clamped inside the display when the buffered path ends at the last pixel.
        val edge = TrackpadGestureLogic.dragSwipe(1080, 2400, 0f, 0f, 1079f, 2399f)!!
        assertTrue(edge.x1 >= 1f && edge.y1 >= 1f)
        assertTrue(edge.x2 <= 1078f && edge.y2 <= 2398f)
        // A drag that returns to its start point injects nothing (never a stray tap).
        assertNull(TrackpadGestureLogic.dragSwipe(1080, 2400, 500f, 700f, 500f, 700f))
    }

    @Test
    fun pointerMirrorsAtRightAndBottomEdgeSoItStaysVisible() {
        val normal = TrackpadGestureLogic.mirrorForEdge(500f, 1200f, scale, 1080, 2400)
        assertFalse(normal.flipX)
        assertFalse(normal.flipY)
        val right = TrackpadGestureLogic.mirrorForEdge(1079f, 1200f, scale, 1080, 2400)
        assertTrue(right.flipX)
        assertFalse(right.flipY)
        val bottom = TrackpadGestureLogic.mirrorForEdge(500f, 2399f, scale, 1080, 2400)
        assertFalse(bottom.flipX)
        assertTrue(bottom.flipY)
        val corner = TrackpadGestureLogic.mirrorForEdge(1079f, 2399f, scale, 1080, 2400)
        assertTrue(corner.flipX)
        assertTrue(corner.flipY)
        // The hotspot itself still stays clamped to the last pixel.
        val c = TrackpadCursor()
        c.setBounds(1080, 2400, scale)
        c.moveTo(5000f, 5000f)
        assertEquals(1079f, c.x, 0.001f)
        assertEquals(2399f, c.y, 0.001f)
    }

    @Test
    fun holdThenSecondFingerThenQuickLiftEmitsOneLongPress() {
        val e = engine()
        e.onDown(500f, 1000f, 0L)
        assertTrue(e.onHold().isEmpty())
        e.onSecondDown(500f, 1000f, 500f, 1000f, 500L)
        assertTrue(e.onPointerUp(520L).isEmpty())
        val actions = e.onUp(500f, 1000f, 560L)
        assertEquals(1, actions.size)
        assertTrue(actions[0] is PadAction.LongPress)
    }

    @Test
    fun quickTwoFingerTapRightAfterLongPressDoesNotEmitSecondLongPress() {
        val e = engine()
        e.onDown(500f, 1000f, 0L)
        e.onHold()
        val first = e.onUp(500f, 1000f, 520L)
        assertEquals(1, first.size)
        assertTrue(first[0] is PadAction.LongPress)
        // Quick two-finger tap within doubleTapMs: suppressed.
        e.onDown(500f, 1000f, 600L)
        e.onSecondDown(500f, 1000f, 500f, 1000f, 610L)
        e.onPointerUp(640L)
        assertTrue(e.onUp(500f, 1000f, 660L).isEmpty())
        // After doubleTapMs a new two-finger tap works again.
        e.onDown(500f, 1000f, 1000L)
        e.onSecondDown(500f, 1000f, 500f, 1000f, 1010L)
        e.onPointerUp(1040L)
        val later = e.onUp(500f, 1000f, 1060L)
        assertEquals(1, later.size)
        assertTrue(later[0] is PadAction.LongPress)
    }
}
