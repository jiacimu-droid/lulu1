package com.jiacimu.lulu.study

import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Receipt id alone isn't an identity. A later chapter may reuse that bubble.
 * Only identifiers, the edition and a digest are durable; never persist the text. */
internal data class ReadingNoticeWithdrawal(
    val role: String, val readingId: String, val revision: Long, val generation: Long,
    val chatId: String, val messageId: String, val created: Long, val digest: String,
) {
    fun matches(message: LuluChatMessage): Boolean =
        message.id == messageId && message.conversationId == chatId &&
            message.createdAt.toEpochMilli() == created && links(message, readingId) &&
            fingerprint(message.content) == digest

    companion object {
        const val KEY = "pending_notice_cleanup"
        private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun links(m: LuluChatMessage, id: String) =
            m.sender == LuluChatMessage.Sender.System &&
                m.content.trimStart().removePrefix("[共同活动]").trimStart().startsWith("[阅读记录|$id]")

        /** Lock-free snapshots of this reader's already published private rows, never messages()
         * (which can acquire the chat lock to create a missing slot). No scan per chat write. */
        fun capture(record: ReadingReflectionRecord, generation: Long): Set<ReadingNoticeWithdrawal> {
            val chat = MigratedDomainStores.chat
            return buildSet {
                for (room in chat.conversations.value) {
                    if (room.characterId != record.characterId || room.groupChat != null) continue
                    for (message in chat.recordedMessages(room.id)) {
                        if (links(message, record.id)) add(ReadingNoticeWithdrawal(
                            record.characterId, record.id, record.sourceRevision, generation,
                            room.id, message.id, message.createdAt.toEpochMilli(), fingerprint(message.content)))
                    }
                }
            }
        }

        fun encode(items: Set<ReadingNoticeWithdrawal>): String = JSONArray().apply {
            items.forEach { item ->
                put(JSONObject().put("role", item.role).put("reading", item.readingId)
                    .put("revision", item.revision).put("generation", item.generation)
                    .put("chat", item.chatId).put("message", item.messageId)
                    .put("created", item.created).put("digest", item.digest))
            }
        }.toString()

        fun decode(raw: String?): Set<ReadingNoticeWithdrawal> {
            val array = raw?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptySet()
            return (0 until array.length()).mapNotNullTo(mutableSetOf()) { i ->
                runCatching {
                    val item = array.getJSONObject(i)
                    ReadingNoticeWithdrawal(item.getString("role"), item.getString("reading"),
                        item.getLong("revision"), item.getLong("generation"), item.getString("chat"),
                        item.getString("message"), item.getLong("created"), item.getString("digest"))
                }.getOrNull()
            }
        }
    }
}

internal data class ReadingWithdrawal(
    val role: String, val id: String, val notices: Set<ReadingNoticeWithdrawal>,
)
