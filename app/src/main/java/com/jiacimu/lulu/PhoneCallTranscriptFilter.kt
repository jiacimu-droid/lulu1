package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import java.time.Instant

/**
 * The chat retains both speech and its recall receipt for audit. Resolve the
 * receipt inside its own room BEFORE applying either display/history limit.
 * Imported receipts need not occur after their source in list/clock order.
 */
internal class PhoneTranscriptWindow(
    private val messages: List<LuluChatMessage>,
    private val conversationId: String? = null,
) {
    private val recalls = mutableMapOf<String, MutableSet<String>>()

    init {
        for (row in messages) {
            if (row.sender != LuluChatMessage.Sender.System ||
                (conversationId != null && row.conversationId != conversationId)) continue
            val target = recalledMessageIdFromReceipt(row.content) ?: continue
            recalls.getOrPut(row.conversationId) { hashSetOf() }.add(target)
        }
    }

    // A receipt alone cannot hide an arbitrary event in another room. Supply
    // only real matching message IDs to this call's existing memory filter.
    fun hiddenEventIds(): Set<String> {
        val room = conversationId ?: return emptySet()
        val targets = recalls[room] ?: return emptySet()
        return messages.asSequence().filter {
            it.conversationId == room && it.sender != LuluChatMessage.Sender.System && it.id in targets
        }.mapTo(hashSetOf()) { it.id }
    }

    fun recent(limit: Int, include: (LuluChatMessage) -> Boolean): List<LuluChatMessage> {
        if (limit <= 0) return emptyList()
        val result = ArrayList<LuluChatMessage>(minOf(limit, messages.size))
        for (index in messages.indices.reversed()) {
            val row = messages[index]
            if (row.sender == LuluChatMessage.Sender.System ||
                (conversationId != null && row.conversationId != conversationId) ||
                recalls[row.conversationId]?.contains(row.id) == true || !include(row)) continue
            result.add(row)
            if (result.size == limit) break
        }
        result.reverse()
        return result
    }
}

/** Old QQ bubbles must not become captions merely by opening the call. */
internal fun actualPhoneCaptions(
    messages: List<LuluChatMessage>,
    connectedAt: Instant?,
): List<LuluChatMessage> = recentPhoneCaptions(messages, connectedAt, messages.size)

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
    return PhoneTranscriptWindow(messages, conversationId).recent(limit) { item ->
        val ownerCall = if (callId != null && item.id.startsWith("voice-"))
            voiceCaptionId.matchEntire(item.id)?.groupValues?.get(1) else null
        if (ownerCall != null) ownerCall == callId
        else connectedAt != null && item.createdAt >= connectedAt
    }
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
