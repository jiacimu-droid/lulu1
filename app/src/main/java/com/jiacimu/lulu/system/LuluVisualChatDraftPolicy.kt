package com.jiacimu.lulu.system

/**
 * Screenshot-to-action contract for the zero-accessibility-tree case.
 *
 * Every coordinate is derived from fresh, on-device OCR of the actual owned
 * virtual display, never from a chat history list or a guessed fixed slot.
 * A visible draft is NOT evidence of a sent message.
 */
internal object LuluVisualChatDraftPolicy {
    data class Proof(val sendX: Int, val sendY: Int, val previousOutgoing: Int)
    data class ComposerPoint(val x: Int, val y: Int)

    private fun normalize(value: String): String =
        value.filterNot { it == '\u200b' || it == '\ufeff' }

    /** A point chosen by the role from the last full-frame screenshot.
     * The center-left lower area can focus an editor but cannot be a
     * right-aligned Send / payment / toolbar button. */
    fun composerPointSafe(x: Int, y: Int): Boolean =
        x in 120..780 && y >= 480 && LuluVirtualTextInputPolicy.inputPointSafe(x, y, null)

    fun nearComposerRow(y: Int, imeTop: Int?): Boolean =
        if (imeTop == null) y in 815..990 else y in (imeTop - 85)..(imeTop - 9)

    private fun isTextHint(
        line: LuluVirtualChatTitleOcr.Line, width: Int, height: Int,
    ): Boolean {
        val b = line.bounds
        return LuluVirtualChatSendPolicy.isTextComposerHint(line.text) &&
            b.left >= width / 10 && b.right <= width * 85 / 100 &&
            b.width in 1..width / 2 && b.height in 1..height / 17
    }

    fun bottomTextComposer(
        lines: List<LuluVirtualChatTitleOcr.Line>, width: Int, height: Int,
        imeTop: Int? = null,
    ): ComposerPoint? {
        if (width <= 0 || height <= 0) return null
        return lines.mapNotNull { line ->
            if (!isTextHint(line, width, height)) return@mapNotNull null
            val b = line.bounds
            val x = (b.centerX * 1000L / width).toInt()
            val y = (b.centerY * 1000L / height).toInt()
            ComposerPoint(x, y).takeIf { nearComposerRow(y, imeTop) && composerPointSafe(x, y) }
        }.singleOrNull()
    }

    /** Locate the actual WeChat text hint relative to the chosen footer
     * point. The move after the tap is evidence about the composer even on
     * ROMs that omit its editor and IME from the accessibility tree. */
    fun textComposerHintY(
        lines: List<LuluVirtualChatTitleOcr.Line>, width: Int, height: Int,
        x: Int, y: Int, afterTap: Boolean, allowUnmovedAfterTap: Boolean = false,
        imeBefore: Int? = null, imeAfter: Int? = null,
    ): Int? {
        if (width <= 0 || height <= 0 || !nearComposerRow(y, imeBefore) || !composerPointSafe(x, y)) return null
        val tapX = width * x / 1000
        return lines.mapNotNull { line ->
            val b = line.bounds
            if (!isTextHint(line, width, height) ||
                kotlin.math.abs(b.centerX - tapX) > width / 3) return@mapNotNull null
            val row = (b.centerY * 1000L / height).toInt()
            val nearOriginal = kotlin.math.abs(row - y) <= 32
            row.takeIf {
                if (!afterTap) nearOriginal
                else if (imeAfter != null) nearComposerRow(it, imeAfter) &&
                    (imeBefore == null || nearOriginal)
                else it in 480..(y - 55) || (allowUnmovedAfterTap && nearOriginal)
            }
        }.singleOrNull()
    }

    /** The text-mode Send label must be visible at the composer row.
     * Strict bounds prevent picking a quoted '发送' inside a message. */
    fun sendLabel(
        lines: List<LuluVirtualChatTitleOcr.Line>, width: Int, height: Int,
        imeTopY: Int = height, composerY: Int? = null,
    ): LuluVirtualChatTitleOcr.Line? {
        if (width <= 0 || height <= 0) return null
        return lines.filter { item ->
            val b = item.bounds
            val label = normalize(item.text)
            label in setOf("发送", "Send") &&
                b.width in 1..(width * 24 / 100).coerceAtLeast(1) &&
                b.height in 1..(height * 7 / 100).coerceAtLeast(1) &&
                b.centerX >= width * 70 / 100 &&
                b.centerY in (height * 46 / 100)..(height * 99 / 100) &&
                (composerY == null ||
                    kotlin.math.abs(b.centerY - composerY * height / 1000) <= height * 3 / 100) &&
                // The keyboard may itself offer a visually identical Send
                // action. Only the verified APP composer area may be tapped.
                b.bottom < imeTopY
        }.singleOrNull()
    }

    fun outgoingCount(
        lines: List<LuluVirtualChatTitleOcr.Line>, message: String,
        width: Int, height: Int, composerY: Int? = null,
    ): Int {
        if (width <= 0 || height <= 0 || message.isBlank()) return 0
        val expected = normalize(message)
        val belowChat = composerY?.let { height * (it - 20) / 1000 } ?: height * 87 / 100
        // Exact recognized message in the right half, below the toolbar.
        // Deliberately conservative: split multi-line bubbles remain unknown.
        return lines.count {
            val b = it.bounds
            normalize(it.text) == expected &&
                // Long incoming bubbles may extend past the midpoint.
                // Only right-column OCR hits can be outgoing evidence.
                b.right >= width * 75 / 100 &&
                b.centerX >= width * 48 / 100 &&
                b.centerY in (height * 18 / 100) until belowChat
        }
    }

    fun verifiedDraft(
        lines: List<LuluVirtualChatTitleOcr.Line>, recipient: String, message: String,
        width: Int, height: Int, imeTopY: Int? = height, composerY: Int? = null,
        observedComposerY: Int? = null,
    ): Proof? {
        if (!LuluVirtualChatSendPolicy.validRecipient(recipient) ||
            !LuluVirtualChatSendPolicy.validMessage(message) ||
            !LuluVirtualChatTitleOcr.hasExactToolbarTitle(
                lines, recipient, width, height, centeredToolbar = true)) return null
        val send = verifiedComposer(
            lines, message, width, height, imeTopY, composerY, observedComposerY) ?: return null
        val b = send.bounds
        val sendY = (b.centerY * 1000L / height).toInt().coerceIn(0, 1000)
        return Proof(
            (b.centerX * 1000L / width).toInt().coerceIn(0, 1000),
            sendY,
            outgoingCount(lines, message, width, height, sendY),
        )
    }

    /** Without the Android IME boundary, anchor draft and Send to the
     * text composer row established before writing the draft. */
    fun verifiedComposer(
        lines: List<LuluVirtualChatTitleOcr.Line>, message: String, width: Int, height: Int,
        imeTopY: Int?, composerY: Int?,
        observedComposerY: Int? = null,
    ): LuluVirtualChatTitleOcr.Line? {
        val keyboardBoundary = imeTopY?.takeIf { it in 1 until height }
            ?.let { (it * 1000L / height).toInt() }
        val footerY = if (imeTopY == null) observedComposerY?.takeIf { it in 480..990 }
            ?: composerY?.takeIf { it in 815..990 } ?: return null
            else observedComposerY ?: composerY?.takeIf {
                keyboardBoundary != null && nearComposerRow(it, keyboardBoundary)
            }
        val send = sendLabel(lines, width, height, imeTopY ?: height, footerY) ?: return null
        val b = send.bounds
        if (keyboardBoundary != null && !nearComposerRow(
                (b.centerY * 1000L / height).toInt(), keyboardBoundary)) return null
        // Text from the actual input area is to the LEFT of the send button
        // and close to its row, even when the keyboard resized the app.
        val above = if (imeTopY != null) height * 19 / 100 else height * 3 / 100
        val below = if (imeTopY != null) height * 5 / 100 else height * 2 / 100
        val draft = lines.filter { line ->
            val r = line.bounds
            line !== send && r.centerX in (width * 8 / 100)..(width * 82 / 100) &&
                r.right <= b.left + width * 7 / 100 &&
                r.centerY in (b.centerY - above)..(b.centerY + below)
        }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .joinToString("") { normalize(it.text) }
        // A substring is not proof that the editor contains exactly this draft.
        // Otherwise a longer stale/quoted message could authorize Send.
        return send.takeIf { message.isNotBlank() && draft == normalize(message) }
    }
}
