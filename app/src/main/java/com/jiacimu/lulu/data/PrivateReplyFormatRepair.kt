package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.ModelConversationMessage
import com.jiacimu.lulu.ai.ModelPostTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** The existing lightweight repair, not a second full role decision or a new tool lane. */
internal object PrivateReplyFormatRepair {
    private const val UNREAD_LIMIT = 1_400
    private const val CAPABILITY_LIMIT = 2_800

    fun ownerWords(
        roomId: String,
        unread: CompanionUnreadSnapshot,
        turn: ModelConversationMessage?,
    ): String? = turn?.takeIf {
        unread.conversationIds == setOf(roomId) && unread.messageIds.isNotEmpty() &&
            it.role == ModelConversationMessage.Role.USER && it.sourceMessageIds == unread.messageIds &&
            it.content.isNotBlank()
    }?.content

    fun facts(
        unreadText: String,
        ownerWords: String?,
        repairFacts: String,
        liveCapabilities: String,
        ownerGameGuide: String,
    ): String {
        val oldUnread = unreadText.takeLast(UNREAD_LIMIT)
        val oldCapabilities = liveCapabilities.take(CAPABILITY_LIMIT)
        fun render(words: String, tools: String) = buildString {
            if (unreadText.isNotBlank()) appendLine("当前仍待处理的真实用户消息：$words")
            append(repairFacts)
            appendLine("当前角色真正可以选择的操作：")
            appendLine(tools)
        }
        if (ownerWords.isNullOrBlank() || ownerGameGuide.isBlank()) return render(oldUnread, oldCapabilities)

        // Reorder an actually offered entry, not an application-wide permission
        // grant. Don't repeat this guide if it already survived the old prefix.
        val tools = liveCapabilities.lines()
        if (ownerGameGuide !in tools) return render(oldUnread, oldCapabilities)
        val remainder = tools.filterNot { it == ownerGameGuide }.joinToString("\n").take(CAPABILITY_LIMIT)

        // The untouched labels, draft and repair instructions keep their exact
        // wire shape. Only the two newline-delimited variable parts trade
        // space, within their *previous actual* UTF-16 and JSON/UTF-8 lengths.
        // The gateway trims trailing facts before embedding in the user message.
        val oldTrimmedTools = oldCapabilities.trimEnd()
        val charBudget = oldUnread.length + oldTrimmedTools.length
        val wireBudget = encodedBytes(oldUnread) + encodedBytes(oldTrimmedTools)
        // JSON escaping can pay for extra decoded bytes while the request stays
        // the same size. Reserve the original unescaped text bytes as well.
        val decodedBudget = utf8Bytes(oldUnread) + utf8Bytes(oldTrimmedTools)
        fun project(words: String): String? {
            val charLimit = minOf(CAPABILITY_LIMIT, charBudget - words.length)
            if (charLimit < ownerGameGuide.length) return null
            val byteLimit = wireBudget - encodedBytes(words)
            val decodedLimit = decodedBudget - utf8Bytes(words)
            if (encodedBytes(ownerGameGuide) > byteLimit || utf8Bytes(ownerGameGuide) > decodedLimit) return null
            // Empty remainder never adds a new blank line; the whole guide always fits.
            fun at(count: Int): String = if (count == 0) ownerGameGuide else
                (ownerGameGuide + "\n" + remainder.take(count).dropLastWhile(Char::isHighSurrogate)).trimEnd()
            var low = 0
            var high = minOf(remainder.length, (charLimit - ownerGameGuide.length - 1).coerceAtLeast(0))
            while (low < high) {
                val mid = (low + high + 1) / 2
                val tail = at(mid)
                if (encodedBytes(tail) <= byteLimit && utf8Bytes(tail) <= decodedLimit)
                    low = mid else high = mid - 1
            }
            return render(words, at(low))
        }
        // Don't replace an overlong authoritative turn with a *new* chopped
        // copy. Keep the legacy excerpt in that case, with the real guide
        // first when both fit. Full history never enters this projection.
        return project(ownerWords) ?: project(oldUnread) ?: render(oldUnread, oldCapabilities)
    }

    private fun utf8Bytes(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun encodedBytes(value: String): Int = utf8Bytes(JSONObject.quote(value))

    /** Reuse the existing per-request check right before the first body byte. */
    suspend fun <T> withCurrentSource(allowed: (() -> Boolean)?, send: suspend () -> T): T? {
        if (allowed == null) return send()
        if (!allowed()) return null
        return try {
            ModelPostTransport.withBodyCheck(allowed, send)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (allowed()) throw cancelled
            null
        }
    }
}
