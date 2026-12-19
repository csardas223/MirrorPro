package com.mirrorpro.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendPlannerTest {
    private val field = SendPlanner.Field(40, 2000, 900, 2140, multiLine = true)
    private val screenW = 1080
    private val screenH = 2400

    private fun cand(
        index: Int = 0,
        desc: String = "",
        text: String = "",
        l: Int = 930, t: Int = 2040, r: Int = 1040, b: Int = 2120,
        clickable: Boolean = true, enabled: Boolean = true, visible: Boolean = true,
        editable: Boolean = false, related: Boolean = false, clickEditable: Boolean = false,
        buttonLike: Boolean = true,
    ) = SendPlanner.Candidate(index, desc, text, l, t, r, b, clickable, enabled, visible, editable, related, clickEditable, buttonLike)

    @Test
    fun labelsMatchSendButNotFieldTextOrLongText() {
        assertTrue(SendPlanner.matchesLabel("Send", "", false))
        assertTrue(SendPlanner.matchesLabel("Send message", "", false))
        assertTrue(SendPlanner.matchesLabel("Submit", "", false))
        assertTrue(SendPlanner.matchesLabel("Enviar", "", false))
        assertTrue(SendPlanner.matchesLabel("送信", "", false))
        assertTrue(SendPlanner.matchesLabel("", "Send", false))
        // Editable text is never a label source (the field itself may contain "send").
        assertFalse(SendPlanner.matchesLabel("", "please send the file", true))
        // Excluded actions and long text (message bubbles that mention send).
        assertFalse(SendPlanner.matchesLabel("Send to", "", false))
        assertFalse(SendPlanner.matchesLabel("Send feedback", "", false))
        assertFalse(SendPlanner.matchesLabel("Share", "", false))
        assertFalse(SendPlanner.matchesLabel("", "I will send you the message soon", false))
        // Long labels (over MAX_LABEL = 40 chars) are not button labels even if they start with Send.
        assertFalse(SendPlanner.matchesLabel("", "Please send this very long message to someone soon", false))
        assertFalse(SendPlanner.matchesLabel("Send this very long descriptive accessibility label now", "", false))
    }

    @Test
    fun rankingSkipsFieldBubblesEditableRelatedDisabledAndTinyButtons() {
        val ok = cand(index = 0, desc = "Send")
        assertNotNull(SendPlanner.rank(field, screenW, screenH, ok))
        // Text field itself (editable) and its ancestors are skipped.
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", editable = true)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", related = true)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", clickEditable = true)))
        // Message bubble with "send" text above the composer, and a huge container.
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(text = "send it now", t = 2000 - 900, b = 2000 - 820)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", l = 0, t = 1900, r = 1080, b = 2300)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", enabled = false)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", visible = false)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", clickable = false)))
        assertNull(SendPlanner.rank(field, screenW, screenH, cand(desc = "Send", l = 10, t = 2080, r = 12, b = 2090)))
    }

    @Test
    fun exactSendDescriptionWinsOverLocalizedOrTextMatch() {
        val exact = cand(index = 0, desc = "Send", l = 950, t = 2060, r = 1040, b = 2140)
        val localized = cand(index = 1, desc = "Enviar", l = 930, t = 2040, r = 1040, b = 2120)
        val text = cand(index = 2, text = "Send", l = 935, t = 2045, r = 1040, b = 2125)
        val best = SendPlanner.pickBest(field, screenW, screenH, listOf(localized, text, exact))
        assertEquals(0, best!!.candidate.index)
    }

    @Test
    fun buttonLikeSameRowAndDescriptionBeatPlainTextCandidates() {
        // Same label, same size: a button-role node on the field row beats a plain clickable
        // View far above the field and a text-only bubble.
        val realButton = cand(index = 0, desc = "Send", l = 940, t = 2050, r = 1040, b = 2130, buttonLike = true)
        val plainView = cand(index = 1, desc = "Send", l = 940, t = 1900, r = 1040, b = 1980, buttonLike = false)
        val textOnly = cand(index = 2, text = "Send", l = 940, t = 2050, r = 1040, b = 2130, buttonLike = false)
        val best = SendPlanner.pickBest(field, screenW, screenH, listOf(plainView, textOnly, realButton))
        assertEquals(0, best!!.candidate.index)
        val plainScore = SendPlanner.rank(field, screenW, screenH, realButton)!!
        val noButtonScore = SendPlanner.rank(field, screenW, screenH, cand(index = 0, desc = "Send", l = 940, t = 2050, r = 1040, b = 2130, buttonLike = false))!!
        assertTrue(plainScore > noButtonScore)
    }

    @Test
    fun routeOrderPutsButtonFirstForMultiLineAndImeFirstForSingleLine() {
        assertEquals(
            listOf(SendPlanner.Route.SEND_BUTTON, SendPlanner.Route.IME_ACTION, SendPlanner.Route.IME_KEY),
            SendPlanner.routeOrder(multiLine = true, imeActionAvailable = true),
        )
        assertEquals(
            listOf(SendPlanner.Route.SEND_BUTTON, SendPlanner.Route.IME_KEY),
            SendPlanner.routeOrder(multiLine = true, imeActionAvailable = false),
        )
        assertEquals(
            listOf(SendPlanner.Route.IME_ACTION, SendPlanner.Route.SEND_BUTTON, SendPlanner.Route.IME_KEY),
            SendPlanner.routeOrder(multiLine = false, imeActionAvailable = true),
        )
        assertEquals(
            listOf(SendPlanner.Route.SEND_BUTTON, SendPlanner.Route.IME_KEY),
            SendPlanner.routeOrder(multiLine = false, imeActionAvailable = false),
        )
    }

    @Test
    fun verificationRequiresSameFieldClearedOrConfirmedRemoved() {
        // Same field present and now empty (or showing the hint) after having text: success.
        assertTrue(SendPlanner.verified("hello", "", sameField = true, gone = false))
        assertTrue(SendPlanner.verified("hello", null, sameField = true, gone = true))
        // The original field node itself is confirmed removed from the tree: success.
        assertTrue(SendPlanner.verified("hello", null, sameField = false, gone = true))
        // Losing focus (focus lookup null is not confirmed removal) is NOT success.
        assertFalse(SendPlanner.verified("hello", null, sameField = false, gone = false))
        assertFalse(SendPlanner.verified("hello", "", sameField = false, gone = false))
        // Non-empty change (newline, autocorrect, wrong key, another field's text): not success.
        assertFalse(SendPlanner.verified("hello", "hello again", sameField = true, gone = false))
        assertFalse(SendPlanner.verified("hello", "hello\n", sameField = true, gone = false))
        assertFalse(SendPlanner.verified("hello", "hello", sameField = true, gone = false))
        // An empty field before the action proves nothing.
        assertFalse(SendPlanner.verified("", "", sameField = true, gone = false))
        assertFalse(SendPlanner.verified("", "", sameField = true, gone = true))
        assertFalse(SendPlanner.verified(null, "", sameField = true, gone = false))
        assertFalse(SendPlanner.verified(null, null, sameField = true, gone = true))
    }
}
