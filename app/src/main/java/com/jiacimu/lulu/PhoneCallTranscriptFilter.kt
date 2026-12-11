package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import java.time.Instant

/**
 * A call is NOT the existing QQ history. Old chat bubbles must never become
 * subtitles just because the phone dialog is opened or restored.
 */
internal fun actualPhoneCaptions(
    messages: List<LuluChatMessage>,
    connectedAt: Instant?,
): List<LuluChatMessage> {
    val start = connectedAt ?: return emptyList()
    return messages.filter { item ->
        item.createdAt >= start && item.sender != LuluChatMessage.Sender.System
    }
}


// The producer gives actual spoken messages a call ID. Time alone is
// insufficient around clock adjustments or when the store is reconnected.
private val voiceCaptionId = Regex(
    """voice-(?:sleep-)?([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})-(?:user|agent)-.+"""
)

internal fun recentPhoneCaptions(
    messages: List<LuluChatMessage>,
    connectedAt: Instant?,
    limit: Int,
    callId: String? = null,
    conversationId: String? = null,
): List<LuluChatMessage> {
    if (limit <= 0 || (connectedAt == null && callId.isNullOrBlank())) return emptyList()
    val result = ArrayList<LuluChatMessage>(minOf(limit, messages.size))
    for (index in messages.indices.reversed()) {
        val item = messages[index]
        if (item.sender == LuluChatMessage.Sender.System ||
            (conversationId != null && item.conversationId != conversationId)) continue
        val ownerCall = if (callId != null && item.id.startsWith("voice-"))
            voiceCaptionId.matchEntire(item.id)?.groupValues?.get(1) else null
        val isCurrent = if (ownerCall != null) ownerCall == callId
            else connectedAt != null && item.createdAt >= connectedAt
        if (!isCurrent) continue
        result.add(item)
        if (result.size == limit) break
    }
    result.reverse()
    return result
}

/**
 * Cloud and on-device ASR occasionally hallucinate sound-effect captions from
 * room noise (e.g. （笑）（不幸）). These are not confirmed user words and must
 * not become user chat bubbles, emotional evidence or model turns.
 * Real spoken words OUTSIDE caption brackets are preserved verbatim.
 */
internal object PhoneTranscriptEvidence {
    private val captionToken = Regex(
        """(?:（[^（）]{1,24}）|\([^()]{1,24}\)|【[^【】]{1,24}】|\[[^\[\]]{1,24}\])"""
    )
    fun isConfirmedSpeech(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty()) return false
        if (!captionToken.containsMatchIn(value)) return true
        // A real sentence outside parentheses must survive; only isolated
        // non-speech captions have no lexical content after removing tokens.
        return captionToken.replace(value, "")
            .trim { it.isWhitespace() || it in "，,。.!！?？" }.isNotEmpty()
    }
}
