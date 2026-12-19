package com.mirrorpro.app

import kotlin.math.hypot

/**
 * Pure logic for the verified "Send" routine (no Android imports, unit tested on the JVM).
 *
 * The accessibility service collects candidate nodes around the focused text field and asks
 * this object which one is the app's Send button, in which order to try the send routes, and
 * whether the field really changed after an action.
 */
object SendPlanner {
    enum class Route { IME_ACTION, SEND_BUTTON, IME_KEY }

    data class Field(val left: Int, val top: Int, val right: Int, val bottom: Int, val multiLine: Boolean) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val cx: Float get() = (left + right) / 2f
        val cy: Float get() = (top + bottom) / 2f
    }

    /**
     * One visible node that has a Send-like label. [index] points back to the real node in the
     * caller's list. [clickable] is true when the node or a close ancestor can be clicked.
     * [editable] / [relatedToField] / [clickableEditable] mark nodes that must never be chosen
     * (the text field itself, its ancestors/descendants, or another editable control).
     */
    data class Candidate(
        val index: Int,
        val desc: String,
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val enabled: Boolean,
        val visible: Boolean,
        val editable: Boolean,
        val relatedToField: Boolean,
        val clickableEditable: Boolean,
        val buttonLike: Boolean = true,
    )

    data class Ranked(val candidate: Candidate, val score: Float)

    private const val MAX_LABEL = 40

    // Labels that mean "send" in the languages Mirror Pro is likely to meet.
    private val EXACT = setOf(
        "send", "send message", "send prompt", "send now", "submit", "ask", "go",
        "enviar", "senden", "envoyer", "invia", "отправить", "送信", "发送", "إرسال",
    )
    private val PREFIX = listOf(
        "send", "submit", "enviar", "senden", "envoyer", "invia", "отправить", "送信", "发送", "إرسال",
    )
    private val CJK = listOf("送信", "发送", "發送", "送出")
    private val BAD = listOf(
        "send to", "send feedback", "send file", "send photo", "send picture", "send image",
        "send location", "send voice", "send audio", "send video", "send contact", "send money",
        "send payment", "send invite", "send gift", "send poll", "send sticker", "send gif",
        "send message to", "send email to", "send sms to", "share", "attach", "attachment",
        "mic", "microphone", "camera", "emoji", "sticker", "gif", "voice", "photo", "gallery",
        "location", "contact", "invite", "gift", "poll", "payment", "money", "feedback",
        "schedule", "later", "remind", "translate", "search", "call", "video call",
    )

    private fun norm(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun labelMatches(label: String): Boolean {
        if (label.isEmpty() || label.length > MAX_LABEL) return false
        for (b in BAD) if (label.contains(b)) return false
        if (label in EXACT) return true
        for (p in PREFIX) if (label == p || label.startsWith("$p ") || label.startsWith("$p:")) return true
        for (c in CJK) if (label.contains(c)) return true
        return false
    }

    /** True when the node's contentDescription (preferred) or non-editable text is a Send label. */
    fun matchesLabel(desc: String, text: String, editable: Boolean): Boolean {
        val d = norm(desc)
        if (d.isNotEmpty() && labelMatches(d)) return true
        if (editable) return false
        val t = norm(text)
        return t.isNotEmpty() && labelMatches(t)
    }

    /**
     * True only when the send action is verified by the text field itself.
     *
     * The field must have had text before the action, and afterwards the SAME field
     * (same sourceNodeId and windowId, passed as [sameField]) must still be present and
     * show no text (empty or hint). [gone] means the ORIGINAL field node was confirmed
     * removed from the tree (refresh() returned false) — merely losing focus or getting
     * null from the focus lookup is not [gone]. A non-empty change (newline inserted,
     * autocorrect, a different field) is not success: the caller reports not_cleared.
     */
    fun verified(before: String?, after: String?, sameField: Boolean, gone: Boolean): Boolean {
        if (before.isNullOrEmpty()) return false
        if (gone) return true
        if (!sameField) return false
        if (after == null) return false
        return after.isEmpty()
    }

    /**
     * Route order: multi-line fields (ChatGPT, WhatsApp, Messages) usually have a Send button,
     * so try that first; single-line fields use the keyboard action first. The keyboard's own
     * Send/Enter key is always the last resort.
     */
    fun routeOrder(multiLine: Boolean, imeActionAvailable: Boolean): List<Route> {
        val out = ArrayList<Route>(3)
        if (multiLine) {
            out.add(Route.SEND_BUTTON)
            if (imeActionAvailable) out.add(Route.IME_ACTION)
        } else {
            if (imeActionAvailable) out.add(Route.IME_ACTION)
            out.add(Route.SEND_BUTTON)
        }
        out.add(Route.IME_KEY)
        return out
    }

    /**
     * Score a candidate against the focused field, or return null when it must be skipped.
     * Higher is better. The button must be in the composer area (just above the field down to
     * a little below it), button-sized, enabled, visible, not editable and not the field.
     */
    fun rank(field: Field, screenW: Int, screenH: Int, c: Candidate): Float? {
        if (!c.visible || !c.enabled || !c.clickable) return null
        if (c.editable || c.relatedToField || c.clickableEditable) return null
        val w = c.right - c.left
        val h = c.bottom - c.top
        if (w <= 0 || h <= 0) return null
        if (w < 24 || h < 24) return null // too small to be a tappable Send button
        if (w > screenW * 0.5f || h > screenH * 0.25f) return null
        val desc = norm(c.desc)
        val text = norm(c.text)
        val descMatch = desc.isNotEmpty() && labelMatches(desc)
        val textMatch = !descMatch && text.isNotEmpty() && labelMatches(text)
        if (!descMatch && !textMatch) return null

        val fh = field.height.coerceAtLeast(1)
        val topLimit = field.top - fh
        val bottomLimit = field.bottom + (screenH * 0.15f).toInt()
        if (c.top < topLimit || c.bottom > bottomLimit) return null
        val cx = (c.left + c.right) / 2f
        val cy = (c.top + c.bottom) / 2f
        val dist = hypot((cx - field.cx).toDouble(), (cy - field.cy).toDouble()).toFloat()
        val maxDist = maxOf(screenH * 0.25f, fh * 4f)
        if (dist > maxDist) return null

        var score = 0f
        val label = if (descMatch) desc else text
        if (label == "send") score += 100f
        else if (label.startsWith("send")) score += 70f
        else if (label in EXACT) score += 60f
        else score += 40f
        if (descMatch) score += 20f
        if (c.buttonLike) score += 15f // real button role (Button / MaterialButton / ImageButton)
        if (cx >= field.left) score += 10f // right of the field start
        if (cy >= field.top) score += 5f  // below the field top
        if (kotlin.math.abs(cy - field.cy) <= fh) score += 10f // same row as the field
        score -= (dist / maxDist) * 30f
        return score
    }

    /** Best candidate by score, or null when none is valid. */
    fun pickBest(field: Field, screenW: Int, screenH: Int, candidates: List<Candidate>): Ranked? {
        var best: Ranked? = null
        for (c in candidates) {
            val s = rank(field, screenW, screenH, c) ?: continue
            if (best == null || s > best.score) best = Ranked(c, s)
        }
        return best
    }
}
