package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** A durable character↔character inbox. Never alias these messages to the
 * real owner's QQ chat, and never let one character read another's inbox.
 * The original sender and provenance are recorded for later phone inspection.
 */
internal data class ResidentDirectMessage(
    val id: String, val fromId: String, val toId: String, val content: String,
    val createdAt: Instant, val author: String, val batchId: String? = null,
) {
    val displayContent: String get() = com.jiacimu.lulu.qqChatImageContextText(content) ?: content
}

/** A model-authored bubbles array is a sequence of actual Send presses.
 * Never split prose by punctuation, word count or display width. Legacy text
 * remains one bubble, not a heuristic to be divided by the executor.
 */
internal object ResidentMessageBubbles {
    fun texts(args: JSONObject, resolveSticker: (String) -> String = { "[stickerId:$it]" }): List<String> {
        if (!args.has("bubbles")) {
            val legacy = args.optString("text").trim()
            require(legacy.isNotBlank() && !legacy.contains("⟪CHAT_IMAGE:")) { "私信缺少有效 text 或 bubbles；图片须使用 stickerId" }
            return listOf(legacy)
        }
        require(args.optString("text").isBlank()) {
            "私信请只选择 bubbles 或 text，不要用两份正文重复发送"
        }
        val array = args.optJSONArray("bubbles")
        require(array != null && array.length() in 1..64) {
            "私信 bubbles 必须是包含 1 至 64 次真实发送的文字或表情包数组"
        }
        val result = (0 until array.length()).map { index ->
            val raw = array.opt(index)
            when (raw) {
                is String -> raw.trim().also {
                    require(it.isNotBlank() && !it.contains("⟪CHAT_IMAGE:")) { "bubbles[$index] 文字无效，图片须使用 stickerId" }
                }
                is JSONObject -> {
                    // Accept only unambiguous wire aliases, not arbitrary image
                    // objects or a guessed sticker. Preserve the authored bubble.
                    val kind = raw.opt("type")
                    val body = raw.opt("text")
                    val id = raw.opt("stickerId")
                    if (body is String && !raw.has("stickerId") &&
                        ((raw.length() == 1 && !raw.has("type")) ||
                            (raw.length() == 2 && kind == "text"))) {
                        body.trim().also {
                            require(it.isNotBlank() && !it.contains("⟪CHAT_IMAGE:")) { "bubbles[$index] 文字无效，图片须使用 stickerId" }
                        }
                    } else {
                        require(id is String && id.isNotBlank() &&
                            ((raw.length() == 1 && !raw.has("type")) ||
                                (raw.length() == 2 && kind == "sticker"))) {
                            "bubbles[$index] 须为文字字符串、明确 text 对象或仅含真实 stickerId 的表情包对象"
                        }
                        resolveSticker(id.trim())
                    }
                }
                else -> error("bubbles[$index] 必须是非空文字或 stickerId 对象")
            }
        }
        require(result.sumOf { it.length } <= 32_000) { "私信气泡总正文超出传输上限" }
        return result
    }

    fun contractError(args: JSONObject): String? =
        runCatching { texts(args) }.exceptionOrNull()?.message ?: null
}

internal object ResidentSocialMailbox {
    private const val PREFS = "lulu_native_social_mail_v1"
    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    private var messages: List<ResidentDirectMessage> = emptyList()
    private val changeCount = MutableStateFlow(0L)
    val revisions = changeCount.asStateFlow()
    private fun cursorKey(role: String) = "considered-incoming:$role"

    @Synchronized fun initialize(context: Context) {
        if (prefs != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        messages = runCatching {
            val all = JSONArray(prefs?.getString("messages", "[]"))
            (0 until all.length()).mapNotNull { i ->
                val o = all.optJSONObject(i) ?: return@mapNotNull null
                val from = o.optString("fromId")
                val to = o.optString("toId")
                if (from.isBlank() || to.isBlank() || from == to) return@mapNotNull null
                ResidentDirectMessage(o.optString("id"), from, to,
                    o.optString("content"), Instant.parse(o.optString("createdAt")),
                    o.optString("author", "character"), o.optString("batchId").takeIf(String::isNotBlank))
            }
        }.getOrDefault(emptyList())
        changeCount.value += 1
    }

    fun contactsOf(characterId: String): Set<String> = synchronized(this) {
        liveMessages(characterId, messages.filter { it.fromId == characterId || it.toId == characterId }).asSequence()
            .map { if (it.fromId == characterId) it.toId else it.fromId }.toSet()
    }

    /** A character knows only their own confirmed messages, not others' DMs. */
    fun inbox(characterId: String, max: Int = 12): List<ResidentDirectMessage> = synchronized(this) {
        liveMessages(characterId, messages.filter { it.fromId == characterId || it.toId == characterId })
            .takeLast(max.coerceIn(1, 60))
    }

    /** Latest delivered message for EACH peer, independent of global inbox traffic.
     * Same ACL and withdrawal projection as the phone; no shadow relationship state. */
    @Synchronized fun latestByContact(characterId: String): Map<String, ResidentDirectMessage> =
        historyForInspection(characterId).associateBy {
            if (it.fromId == characterId) it.toId else it.fromId
        }

    /** Full saved real message history for the owner's phone viewer.
     * Unlike the compact context inbox, it does not silently stop at 60 items.
     * A withdrawn timeline source is not shown as a delivered message.
     */
    @Synchronized fun historyForInspection(characterId: String): List<ResidentDirectMessage> {
        if (characterId.isBlank()) return emptyList()
        return liveMessages(characterId, messages.filter {
            it.fromId == characterId || it.toId == characterId
        }).sortedBy(ResidentDirectMessage::createdAt)
    }

    /** A new peer DM is a current conversational stimulus, not an old owner message.
     * Only the recipient's actual incoming snapshot and own delivered thread are visible. */
    internal fun incomingRecallText(characterId: String, pending: List<ResidentDirectMessage>): String =
        pending.filter { it.toId == characterId }.joinToString("\n") {
            val name = MigratedDomainStores.characters.get(it.fromId).displayName
            "$name（联系人ID=${it.fromId}）发来的消息：${it.displayContent}"
        }

    internal fun incomingThreadContext(
        characterId: String,
        pending: List<ResidentDirectMessage>,
        onVisibleOlderLine: ((ResidentDirectMessage, String) -> Unit)? = null,
    ): String {
        val peers = pending.filter { it.toId == characterId }.map { it.fromId }.distinct()
        if (peers.isEmpty()) return ""
        val unread = pending.mapTo(hashSetOf()) { it.id }
        val history = historyForInspection(characterId)
        return buildString {
            appendLine("【当前数字人物私聊现场｜与主人私聊是不同的收件人，但本人身份、关系与记忆不变】")
            appendLine("下面来信者是联系人账号；转述、玩笑、假设或代发内容不能自动变成真实身份与关系约定。结合本人当前关系和原始经历理解称谓所指。想回应联系人用 send_character_message，不能把联系人误作用户。")
            appendLine(CharacterExpressionGuide.residentPrivateChatDelivery)
            peers.forEach { peer ->
                appendLine("联系人：${MigratedDomainStores.characters.get(peer).displayName}（$peer）")
                history.filter { (it.fromId == peer && it.toId == characterId) ||
                    (it.fromId == characterId && it.toId == peer) }
                    .filterNot { it.id in unread }.takeLast(24).forEach { msg ->
                        val speaker = if (msg.fromId == characterId) "本人" else "联系人"
                        val line = "[此前已送达 ${msg.createdAt}] $speaker：${msg.displayContent}"
                        onVisibleOlderLine?.invoke(msg, line)
                        appendLine(line)
                    }
            }
            appendLine("本轮新来信见本人的未读消息现场；此前已送达的消息不等于新的未读。")
        }.trim()
    }

    fun evidenceId(message: ResidentDirectMessage, viewer: String): String =
        "native-mail-${message.id}-viewer-$viewer"

    /** The mailbox is not a second recall path around timeline withdrawal.
     * A deleted or edited original must not reappear as the old private letter. */
    private fun liveMessages(viewer: String, candidates: List<ResidentDirectMessage>): List<ResidentDirectMessage> {
        val live = SharedExperienceTimeline.eventsByIds(viewer, candidates.map { evidenceId(it, viewer) })
            .filter { it.revision == 1L && it.channel == "数字人物私信" &&
                it.source in setOf("character-message", "owner-on-behalf") }
            .mapTo(hashSetOf()) { it.id }
        return candidates.filter { evidenceId(it, viewer) in live }
    }

    /** Resolve participants from the saved delivery, never a model-supplied name. */
    @Synchronized internal fun witnessedMessage(event: SharedTimelineEvent): ResidentDirectMessage? {
        if (event.channel != "数字人物私信" || event.revision != 1L ||
            event.evidenceKind != EventEvidenceKind.Observation ||
            event.source !in setOf("character-message", "owner-on-behalf")) return null
        return messages.firstOrNull { message ->
            event.characterId in setOf(message.fromId, message.toId) &&
                evidenceId(message, event.characterId) == event.id
        }
    }

    /**
     * An incoming letter is a new event, not a completed conversation.
     * The cursor is advanced only after the recipient's OWN successful decision;
     * an interrupted model call leaves the same letter available on the next wake.
     */
    internal fun unconsidered(incoming: List<ResidentDirectMessage>,
        throughId: String, max: Int = 8): List<ResidentDirectMessage> {
        val index = incoming.indexOfLast { it.id == throughId }
        return incoming.drop(if (index >= 0) index + 1 else 0).take(max.coerceAtLeast(1))
    }

    /** A single durable cursor can only cross a contiguous decided prefix.
     * A reply attempted without a completed delivery receipt leaves that
     * letter and any later letters available for the role's next decision. */
    internal fun consideredPrefix(pending: List<ResidentDirectMessage>,
        incompleteReplyTargets: Set<String>): List<ResidentDirectMessage> =
        pending.takeWhile { it.fromId !in incompleteReplyTargets }

    @Synchronized fun pendingIncoming(role: String, max: Int = 8): List<ResidentDirectMessage> {
        val incoming = messages.filter { it.toId == role }
        return liveMessages(role, unconsidered(incoming,
            prefs?.getString(cursorKey(role), "").orEmpty(), Int.MAX_VALUE)).take(max.coerceAtLeast(1))
    }

    @Synchronized fun hasPendingEvidence(role: String, id: String): Boolean =
        pendingIncoming(role, Int.MAX_VALUE).any { evidenceId(it, role) == id }

    @Synchronized fun acknowledgeIncoming(role: String, messageId: String): Boolean {
        if (role.isBlank()) return false
        val incoming = messages.filter { it.toId == role }
        val through = incoming.indexOfLast { it.id == messageId }
        if (through < 0) return false
        val previousId = prefs?.getString(cursorKey(role), "").orEmpty()
        // A slower daily/foreground decision can finish after a newer one.
        // Acknowledgement must never move backwards and resurrect old mail.
        if (incoming.indexOfLast { it.id == previousId } >= through) return true
        return prefs?.edit()?.putString(cursorKey(role), messageId)?.commit() == true
    }

    /** Physical co-presence, a real meeting, or an existing two-way thread
     * permits first contact. No arbitrary messaging of invisible strangers. */
    fun canContact(from: String, to: String): Boolean {
        if (from.isBlank() || to.isBlank() || from == to ||
            MigratedDomainStores.characters.settings.value[from] == null ||
            MigratedDomainStores.characters.settings.value[to] == null) return false
        if (to in contactsOf(from)) return true
        // A friendship confirmed through the existing QQ friend-request store
        // is sufficient permission to initiate a private conversation even
        // when the pair have not exchanged their first message or met today.
        if (MomentFriendAccess.areFriends(from, to)) return true
        if (CharacterSocialRelationship.knowsEachOther(from, to)) return true
        // An unresolved/real-world label is not observed digital co-presence.
        // Historical encounters, mail and confirmed friends above still permit
        // legitimate contact independently of today's life-form or location.
        if (!DigitalLifeProfileStore.isEnabled(from) || !DigitalLifeProfileStore.isEnabled(to)) return false
        val a = DigitalWorldStore.locationOf(from)
        return a.isNotBlank() && a == DigitalWorldStore.locationOf(to) &&
            !a.startsWith("home:") && !a.startsWith("resident-home:")
    }

    fun visibleContacts(characterId: String): List<String> =
        MigratedDomainStores.characters.settings.value.keys.filter { it != characterId &&
            DigitalLifeProfileStore.isEnabled(it) && canContact(characterId, it) }.take(16)

    /** Ordinary recipients need a resolved digital life; native recipients
     * additionally need an open window before mail can trigger a decision. */
    @Synchronized
    internal fun mailWakeEnabled(to: String): Boolean =
        if (to.startsWith("resident:")) true else DigitalLifeProfileStore.isEnabled(to)

    // Serialize the durable append AND both participants' observation records.
    // Readers/cursors share this monitor, so they cannot acknowledge a later
    // message while an earlier append has not yet become a delivered event.
    @Synchronized
    fun send(from: String, to: String, content: String,
        author: String = "character", at: Instant = Instant.now(),
        requestPeerReview: Boolean = true): ResidentDirectMessage =
        sendBubbles(from, to, listOf(content), author, at, requestPeerReview).single()

    /** One model choice can contain many independently authored chat bubbles.
     * Commit the whole set as ONE durable mailbox write before exposing any
     * bubble, so an interrupted decision cannot publish only a prefix and
     * replay the remainder as another conversation.
     */
    @Synchronized
    fun sendBubbles(from: String, to: String, bubbles: List<String>,
        author: String = "character", at: Instant = Instant.now(),
        requestPeerReview: Boolean = true): List<ResidentDirectMessage> {
        require(author in setOf("character", "owner-on-behalf")) { "发送来源不合法" }
        require(bubbles.isNotEmpty() && bubbles.size <= 64 &&
            bubbles.all { it.trim().isNotEmpty() } &&
            bubbles.sumOf { it.length } <= 32_000) { "私信气泡正文不合法" }
        require(canContact(from, to)) { "双方尚未真实认识或同处现场，不能凭空通信" }
        require(DigitalLifeProfileStore.allowsTimestamp(from, at) &&
            DigitalLifeProfileStore.allowsTimestamp(to, at)) {
            "发送时间早于通信参与者的数字生命诞生时间，消息未发送"
        }
        val batchId = UUID.randomUUID().toString()
        val delivered = bubbles.mapIndexed { index, content ->
            ResidentDirectMessage(UUID.randomUUID().toString(), from, to,
                content.trim(), at.plusMillis(index.toLong()), author, batchId)
        }
        // Context budgets belong in inbox()/pendingIncoming(); never trim the
        // durable letters or erase the original model-authored boundaries.
        val updated = messages + delivered
        val array = JSONArray()
        updated.forEach { msg ->
            array.put(JSONObject().put("id", msg.id).put("fromId", msg.fromId)
                .put("toId", msg.toId).put("content", msg.content)
                .put("createdAt", msg.createdAt.toString()).put("author", msg.author).put("batchId", msg.batchId))
        }
        check(prefs?.edit()?.putString("messages", array.toString())?.commit() == true) {
            "居民私信尚未持久化，不能报告发送成功"
        }
        messages = updated
        val sender = MigratedDomainStores.characters.get(from).displayName
        val recipient = MigratedDomainStores.characters.get(to).displayName
        for (message in delivered) {
            for (viewer in setOf(from, to)) {
                SharedExperienceTimeline.record(
                    eventId = evidenceId(message, viewer),
                    characterId = viewer, channel = "数字人物私信",
                    sessionId = "native-thread:${listOf(from, to).sorted().joinToString(":")}",
                    source = if (author == "character") "character-message" else "owner-on-behalf",
                    speaker = sender,
                    content = "$sender 向 $recipient 发了私信：${message.displayContent}" +
                        if (author == "owner-on-behalf") "（实际由用户代发；对方暂未必知晓）" else "",
                    occurredAt = message.createdAt, triggerExtraction = false,
                    evidenceKind = EventEvidenceKind.Observation,
                )
            }
        }
        appContext?.let { context ->
            val mayReview = if (to.startsWith("resident:"))
                CompanionOnlineStore.renewResidentWindow(context, to, at)
            else mailWakeEnabled(to)
            if (mayReview && requestPeerReview) {
                runCatching {
                    // A batch is one conversational turn and needs one wake,
                    // even though it is several separately visible bubbles.
                    ProactivePerceptionScheduler.scheduleResidentMail(
                        context, to, evidenceId(delivered.last(), to))
                }.onFailure { android.util.Log.w("ResidentMail", "Mail wake scheduling failed", it) }
            }
        }
        changeCount.value += 1
        return delivered
    }

    @Synchronized fun removeCharacter(characterId: String) {
        val clean = characterId.trim()
        if (clean.isBlank()) return
        val remaining = messages.filterNot { it.fromId == clean || it.toId == clean }
        val storage = prefs
        if (storage != null) {
            val array = JSONArray()
            remaining.forEach { message ->
                array.put(JSONObject().put("id", message.id).put("fromId", message.fromId)
                    .put("toId", message.toId).put("content", message.content)
                    .put("createdAt", message.createdAt.toString())
                    .put("author", message.author).put("batchId", message.batchId.orEmpty()))
            }
            storage.edit().putString("messages", array.toString())
                .remove(cursorKey(clean)).commit()
        }
        messages = remaining
        changeCount.value += 1
    }

}
