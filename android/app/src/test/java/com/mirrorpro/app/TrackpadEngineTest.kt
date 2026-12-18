package com.mirrorpro.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // Keep dragging from the bottom-right corner of the screen: still moves the cursor.
        val x1 = c.x
        val y1 = c.y
        e.onMove(402f, 352f, 32L)
        assertEquals(x1 + 300f, c.x, 0.001f)
        assertEquals(y1 + 300f, c.y, 0.001f)
        assertTrue(e.onUp(402f, 352f, 48L).isEmpty())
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
        // Drag the cursor to the bottom navigation bar (Home button area), then release.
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
        // Drag the cursor to a known spot (the finger is somewhere else on the screen).
        e.onDown(100f, 100f, 0L)
        e.onMove(300f, 500f, 16L)
        e.onUp(300f, 500f, 32L)
        val cx = c.x
        val cy = c.y
        assertEquals(740f, cx, 0.001f) // center 540 + drag delta 200
        assertEquals(1600f, cy, 0.001f) // center 1200 + drag delta 400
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
    fun holdLongPressesAtCursorThenMoveDrags() {
        val e = engine()
        val c = e.cursor
        c.moveTo(400f, 900f)
        e.onDown(50f, 50f, 0L)
        assertTrue(e.onMove(52f, 51f, 100L).isEmpty()) // tiny jitter inside slop
        val hold = e.onHold()
        assertEquals(1, hold.size)
        val lp = hold[0] as PadAction.LongPress
        assertEquals(c.x, lp.x, 0.001f)
        assertEquals(c.y, lp.y, 0.001f)
        // Move after the hold: drag at the cursor.
        val mv = e.onMove(150f, 50f, 700L)
        assertEquals(2, mv.size)
        assertTrue(mv[0] is PadAction.DragDown)
        assertTrue(mv[1] is PadAction.DragMove)
        val dm = mv[1] as PadAction.DragMove
        assertEquals(c.x, dm.x, 0.001f)
        assertEquals(c.y, dm.y, 0.001f)
        val up = e.onUp(150f, 50f, 800L)
        assertEquals(1, up.size)
        assertTrue(up[0] is PadAction.DragUp)
    }

    @Test
    fun tapThenQuickSecondTouchDrags() {
        val e = engine()
        val c = e.cursor
        c.moveTo(500f, 1000f)
        e.onDown(100f, 100f, 0L)
        val tap = e.onUp(100f, 100f, 50L)
        assertTrue(tap[0] is PadAction.Tap)
        // Second touch within doubleTapMs, then move: drag starts at the cursor.
        e.onDown(100f, 100f, 200L)
        val mv = e.onMove(160f, 100f, 260L)
        assertEquals(2, mv.size)
        assertTrue(mv[0] is PadAction.DragDown)
        assertTrue(mv[1] is PadAction.DragMove)
        assertEquals(560f, c.x, 0.001f)
        val up = e.onUp(160f, 100f, 300L)
        assertTrue(up[0] is PadAction.DragUp)
    }

    @Test
    fun twoFingerScrollAndTwoFingerTap() {
        val e = engine()
        val c = e.cursor
        c.moveTo(540f, 1200f)
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        // Move both fingers down 25 px twice: 50 px total -> one scroll step down.
        var acts = e.onTwoFingerMove(325f, 1025f, 300f, 1025f, 40L)
        assertTrue(acts.isEmpty())
        acts = e.onTwoFingerMove(325f, 1050f, 300f, 1050f, 60L)
        assertEquals(1, acts.size)
        val sc = acts[0] as PadAction.Scroll
        assertEquals(c.x, sc.x, 0.001f)
        assertEquals(c.y, sc.y, 0.001f)
        assertTrue(sc.dyPx > 0f) // fingers down -> scroll down
        e.onPointerUp(80L)
        assertTrue(e.onUp(350f, 1050f, 100L).isEmpty())
        // Quick two-finger tap (no movement): long press at the cursor.
        e.onDown(300f, 1000f, 1000L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 1020L)
        e.onPointerUp(1060L)
        val lp = e.onUp(350f, 1000f, 1080L)
        assertEquals(1, lp.size)
        assertTrue(lp[0] is PadAction.LongPress)
        val p = lp[0] as PadAction.LongPress
        assertEquals(c.x, p.x, 0.001f)
        assertEquals(c.y, p.y, 0.001f)
    }

    @Test
    fun twoFingerMoveComparesFirstFingerWithItsOwnDownPosition() {
        val e = engine()
        // Finger 0 stays near its down position (20 px right) while finger 1 moves far (200 px).
        // The old bug compared the midpoint with finger 0's down point, so it wrongly saw movement.
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        e.onTwoFingerMove(325f, 1012f, 300f, 1012f, 40L)
        e.onPointerUp(50L)
        val up = e.onUp(325f, 1012f, 70L)
        // first finger moved 10 px > slop -> not a two-finger tap, so no long press is emitted.
        assertTrue(up.isEmpty())
    }

    @Test
    fun twoFingerTapRightClickNotEmittedWhenFingerMoved() {
        val e = engine()
        // Finger 0 moves 3 px from its down point; finger 1 stays. Midpoint moves 1.5 px only.
        // The comparison must use finger 0's own position (3 <= 8 slop) -> still a tap.
        e.onDown(300f, 1000f, 0L)
        e.onSecondDown(325f, 1000f, 300f, 1000f, 20L)
        e.onTwoFingerMove(326.5f, 1000f, 303f, 1000f, 40L) // finger0 at 303 (3 px), finger1 at 350
        e.onPointerUp(50L)
        val up = e.onUp(326.5f, 1000f, 70L)
        assertEquals(1, up.size)
        assertTrue(up[0] is PadAction.LongPress)
    }

    @Test
    fun dragCancelSendsDragUp() {
        val e = engine()
        e.onDown(100f, 100f, 0L)
        e.onHold() // long press, then move: phone drag
        e.onMove(200f, 100f, 600L)
        e.onMove(260f, 100f, 616L)
        val acts = e.onCancel()
        assertEquals(1, acts.size)
        assertTrue(acts[0] is PadAction.DragUp)
        assertEquals(TrackpadEngine.State.IDLE, e.state)
        assertFalse(e.movedPastSlop)
    }
}
