package com.jiacimu.lulu.data

import com.jiacimu.lulu.study.ReadingNoticeWithdrawal
import com.jiacimu.lulu.study.ReadingReflectionRecord
import com.jiacimu.lulu.study.ReadingReflectionStore

import android.content.Context
import com.jiacimu.lulu.CharacterOutgoingBubble
import com.jiacimu.lulu.ReplySourceWatermark
import com.jiacimu.lulu.isReplySourceWatermarkCurrent
import com.jiacimu.lulu.VoicePerformance
import com.jiacimu.lulu.isReanswerableRoleBubble
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class LuluChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val conversationId: String,
    val sender: Sender,
    val content: String,
    val createdAt: Instant = Instant.now(),
    val status: Status = Status.Sent,
    val favorite: Boolean = false,
    val authorCharacterId: String? = null,
    val replyToMessageId: String? = null,
    /** Actual role-generation turn; consecutive bubbles in the same turn share one avatar. */
    val replyBatchId: String? = null,
    /** Character-chosen voice note with original text as its transcript. */
    val voiceNote: Boolean = false,
    /** TTS-only tag-bearing performance: original message text remains the transcript. */
    val voiceSpeechText: String = "",
    /** Account sender is the role, but the words were sent by the owner inspecting its phone. */
    val onBehalfByOwner: Boolean = false,
) {
    enum class Sender { User, Character, System }
    enum class Status { Sending, Sent, Failed }
}

enum class LuluGroupRole { Owner, Admin, Member }

data class LuluGroupMember(
    val characterId: String,
    val groupNickname: String = "",
    val role: LuluGroupRole = LuluGroupRole.Member,
)

data class LuluGroupChat(
    val name: String,
    val avatarUri: String? = null,
    val announcement: String = "",
    val userGroupNickname: String = "我",
    val members: List<LuluGroupMember>,
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val showMemberNames: Boolean = true,
    val allowCharacterConversation: Boolean = true,
    val maxAutoReplies: Int = 6,
    /** Legacy owner-created QQ groups include the user. Role-created groups do not. */
    val ownerIncluded: Boolean = true,
    val creatorCharacterId: String = "",
) {
    fun normalized(): LuluGroupChat = copy(
        name = name.trim().ifBlank { "新群聊" },
        announcement = announcement.trim(),
        userGroupNickname = userGroupNickname.trim().ifBlank { "我" },
        members = members.distinctBy(LuluGroupMember::characterId).map { member ->
            member.copy(groupNickname = member.groupNickname.trim())
        },
        maxAutoReplies = maxAutoReplies.coerceIn(1, 8),
    )
}

data class LuluConversation(
    val id: String,
    val characterId: String,
    val title: String,
    val lastMessage: String = "",
    val updatedAt: Instant = Instant.now(),
    val unreadCount: Int = 0,
    val groupChat: LuluGroupChat? = null,
    val pinned: Boolean = false,
)

interface LuluChatStore {
    val conversations: StateFlow<List<LuluConversation>>
    fun messages(conversationId: String): StateFlow<List<LuluChatMessage>>
    fun ensureConversation(characterId: String, title: String): LuluConversation
    fun createGroupConversation(
        name: String, memberIds: List<String>,
        ownerIncluded: Boolean = true,
    ): LuluConversation
    fun updateGroupConversation(conversationId: String, groupChat: LuluGroupChat): Boolean
    fun setConversationPinned(conversationId: String, pinned: Boolean): Boolean
    fun deleteConversation(conversationId: String): Boolean
    fun clearConversationMessages(conversationId: String): Boolean
    fun appendVoiceMessage(conversationId: String, eventId: String, text: String, character: Boolean): LuluChatMessage
    fun sendUserMessage(conversationId: String, content: String, replyToMessageId: String? = null): LuluChatMessage
    fun sendUserVoiceNote(conversationId: String, transcript: String, pcm: ByteArray,
        replyToMessageId: String? = null): LuluChatMessage
    fun appendCharacterMessage(
        conversationId: String,
        content: String,
        authorCharacterId: String? = null,
        replyToMessageId: String? = null,
        replyBatchId: String? = null,
        voiceNote: Boolean = false,
        voiceSpeechText: String = "",
        onBehalfByOwner: Boolean = false,
    ): LuluChatMessage
    fun appendSystemMessage(conversationId: String, content: String): LuluChatMessage
    fun appendPrivateActivityNotice(characterId: String, content: String, incidentId: String? = null): LuluChatMessage
    fun markFailed(messageId: String)
    fun markConversationRead(conversationId: String)
    fun editMessage(messageId: String, content: String): Boolean
    fun deleteMessage(messageId: String): Boolean
    fun replaceCharacterReply(conversationId: String, originalIds: List<String>, contents: List<String>): List<LuluChatMessage>?
    fun toggleFavorite(messageId: String): Boolean
}

/** Only the owner-targeted speech may be repaired with owner-specific
 * address preferences. Group peers can quote one another freely without
 * inheriting the sender's private relationship preferences toward the owner. */
internal fun shouldApplyOwnerRelationshipRepair(
    group: LuluGroupChat?,
    quotedMessageId: String?,
    publicMessages: List<LuluChatMessage>,
): Boolean = group == null || quotedMessageId != null && publicMessages.any { message ->
    message.id == quotedMessageId && message.sender == LuluChatMessage.Sender.User &&
        message.status == LuluChatMessage.Status.Sent
}

/** Retains the old class name while using persistent local storage. */
class InMemoryLuluChatStore(private val incrementalStorage: Boolean = false) : LuluChatStore {
    // Standalone legacy-format clients/tests may opt out; the app singleton
    // always uses the row database. Keep the last committed immutable views
    // for precise row diffs, not a second copy of the history payloads.
    private var savedConversations: List<LuluConversation> = emptyList()
    private var savedMessages: Map<String, List<LuluChatMessage>> = emptyMap()
    private val conversationState = MutableStateFlow<List<LuluConversation>>(emptyList())
    private val messageStates = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<List<LuluChatMessage>>>()
    private var prefs: android.content.SharedPreferences? = null
    // A present but unreadable legacy snapshot must never be overwritten by defaults.
    private var unreadableChatSnapshot = false
    private var appContext: Context? = null
    private val lock = Any()

    override val conversations: StateFlow<List<LuluConversation>> = conversationState.asStateFlow()

    fun initialize(context: Context) = initialize(context, null)

    internal fun initialize(context: Context, prepared: LegacyConversationMigration.PreparedSnapshot?) {
        LuluDataBackup.requireStableGeneration(context)
        synchronized(lock) {
            val application = context.applicationContext
            // Robolectric and process-restoration test hosts can supply a new
            // Application while this Store object survives. Do not keep writing
            // to an older Context's preferences: the UI would see a receipt that
            // disappears when a fresh Store reads the current application's disk.
            if (prefs != null && appContext === application) return
            UserMessageFavorites.initialize(application)
            appContext = application
            prefs = application.getSharedPreferences(CHAT_PREFS, Context.MODE_PRIVATE)
            unreadableChatSnapshot = false
            val storage = checkNotNull(prefs)
            val rowsReady = incrementalStorage && storage.getBoolean(ChatRowStorage.MARKER, false)
            val loaded = if (rowsReady) {
                try {
                    ChatRowStorage.read(application, ::decodeConversation, ::decodeMessage)
                } catch (error: Exception) {
                    unreadableChatSnapshot = true
                    android.util.Log.e("LuluChatStore", "聊天数据库读取失败，禁止覆盖", error)
                    emptyList<LuluConversation>() to emptyMap()
                }
            } else decode(storage.getString(CHAT_STATE, null), prepared)
            if (incrementalStorage && !rowsReady && !unreadableChatSnapshot) {
                // Do not publish an empty/default store on migration failure.
                ChatRowStorage.migrate(application, storage, loaded.first, loaded.second,
                    ::encodeConversation, ::encodeMessage)
            }
            savedConversations = loaded.first
            savedMessages = loaded.second
            conversationState.value = loaded.first
                .map { conversation ->
                    val lastMessage = loaded.second[conversation.id]
                        .orEmpty()
                        .asSequence().filter { it.status == LuluChatMessage.Status.Sent }
                        .maxByOrNull(LuluChatMessage::createdAt)
                    if (lastMessage == null) {
                        conversation
                    } else {
                        conversation.copy(
                            lastMessage = lastMessage.content,
                            updatedAt = lastMessage.createdAt,
                        )
                    }
                }
                .sortedWith(conversationOrdering())
            // A crash can occur after the chat flag was durably cleared but before
            // the independent favorite archive accepted removal. The archive keeps
            // the irreplaceable saved content (including voice); reconcile only
            // this conservative direction, without deleting either source.
            val restored = loaded.second.mapValues { (_, messages) ->
                messages.map { message ->
                    if (!message.favorite && UserMessageFavorites.store.contains(message.id))
                        message.copy(favorite = true)
                    else message
                }
            }
            if (restored != loaded.second) {
                // The independent archive is still durable even when repairing the
                // chat projection fails (e.g. storage is temporarily read-only).
                // Keep the surviving favorite visible in this process and retry
                // the durable repair on the next initialization; never discard
                // the only surviving archive or its original voice recording.
                runCatching {
                    if (incrementalStorage) persistLocked(durable = true, conversations = loaded.first, messages = restored)
                    else prefs?.edit()?.putString(CHAT_STATE, encode(loaded.first, restored).toString())?.commit()
                }
            }
            messageStates.clear()
            restored.forEach { (conversationId, messages) ->
                messageStates[conversationId] = MutableStateFlow(messages)
            }
            if (incrementalStorage) loaded.first.forEach { conversation ->
                messageStates.putIfAbsent(conversation.id, MutableStateFlow(emptyList()))
            }
        }
    }

    override fun messages(conversationId: String): StateFlow<List<LuluChatMessage>> {
        // Existing immutable StateFlow snapshots are safe during a durable
        // write. Opening a chat must not wait for full-history serialization.
        messageStates[conversationId]?.let { return it.asStateFlow() }
        return synchronized(lock) {
            messageStates.getOrPut(conversationId) { MutableStateFlow(emptyList()) }.asStateFlow()
        }
    }

    internal fun repairTimelineIfCurrent(conversation: LuluConversation, message: LuluChatMessage) {
        synchronized(lock) {
            val live = conversationState.value.firstOrNull { it.id == conversation.id } ?: return
            if (live.characterId != conversation.characterId || live.groupChat != conversation.groupChat) return
            if (messageStates[live.id]?.value?.firstOrNull { it.id == message.id } != message) return
            SharedExperienceTimeline.recordConversationMessage(live, message, triggerExtraction = false)
        }
    }

    /** Read the existing authority without acquiring a mutation lease or creating defaults.
     * Receipt/inner-life stores can already hold their own lock here; edits hold
     * the chat lock while withdrawing those same stores' evidence. Concurrent map
     * lookup + immutable StateFlow value avoids reversing that lock order. */
    internal fun recordedMessages(conversationId: String): List<LuluChatMessage> =
        messageStates[conversationId]?.value.orEmpty()

    internal fun recordedMessage(conversationId: String, messageId: String): LuluChatMessage? =
        recordedMessages(conversationId).firstOrNull { it.id == messageId }

    /**
     * Attach a ticket to a committed source, never to the transient candidate of a rejected edit.
     * Lock order: chat -> ticket registry. [attach] may only register the ticket, never enqueue
     * to an immediate dispatcher or start, cancel or stop audio under the chat lock.
     */
    internal fun <T> attachVoiceTicket(
        room: String?, messageId: String, attach: (String, LuluChatMessage) -> T,
    ): T? = synchronized(lock) {
        for (conversation in conversationState.value) {
            if (room != null && conversation.id != room) continue
            val messages = recordedMessages(conversation.id)
            for (index in messages.indices.reversed()) {
                val item = messages[index]
                // A recall receipt follows the original. Keep the source and audio for history
                // but don't let an old delivery callback play the now-hidden bubble.
                if (item.sender == LuluChatMessage.Sender.System &&
                    com.jiacimu.lulu.recalledMessageIdFromReceipt(item.content) == messageId) break
                if (item.id != messageId) continue
                if (item.conversationId != conversation.id || item.sender == LuluChatMessage.Sender.System) break
                val role = item.authorCharacterId?.takeIf(String::isNotBlank) ?: conversation.characterId
                return@synchronized attach(role, item)
            }
        }
        null
    }

    override fun ensureConversation(characterId: String, title: String): LuluConversation {
        val cleanCharacterId = characterId.trim()
        require(cleanCharacterId.isNotBlank()) { "角色 ID 不能为空" }
        val cleanTitle = title.trim().ifBlank { "未命名角色" }
        synchronized(lock) {
            check(!MigratedDomainStores.characters.isDeleted(cleanCharacterId)) { "此角色已删除" }
            conversationState.value
                .filter { it.characterId == cleanCharacterId && it.groupChat == null }
                .maxByOrNull(LuluConversation::updatedAt)
                ?.let { return it }

            val conversation = LuluConversation(
                id = UUID.randomUUID().toString(),
                characterId = cleanCharacterId,
                title = cleanTitle,
                lastMessage = "",
                updatedAt = Instant.now(),
            )
            val updated = (listOf(conversation) + conversationState.value)
                .sortedByDescending(LuluConversation::updatedAt)
            // Do not expose a newly created conversation until its first durable
            // snapshot is accepted. A rejected write must not create a phantom
            // conversation that disappears after process restart.
            messageStates[conversation.id] = MutableStateFlow(emptyList())
            try {
                persistLocked(durable = true, conversations = updated)
            } catch (failure: Throwable) {
                messageStates.remove(conversation.id)
                throw failure
            }
            conversationState.value = updated
            return conversation
        }
    }

    override fun createGroupConversation(
        name: String, memberIds: List<String>, ownerIncluded: Boolean,
    ): LuluConversation {
        val members = memberIds.map(String::trim).filter(String::isNotBlank).distinct()
        require(members.size >= 2) { "群聊至少需要两个角色" }
        val conversation = synchronized(lock) {
            val conversation = LuluConversation(
                id = UUID.randomUUID().toString(),
                characterId = members.first(),
                title = name.trim().ifBlank { "新群聊" },
                updatedAt = Instant.now(),
                groupChat = LuluGroupChat(
                    name = name,
                    members = members.mapIndexed { index, characterId ->
                        LuluGroupMember(characterId = characterId,
                            role = if (!ownerIncluded && index == 0) LuluGroupRole.Owner
                                else LuluGroupRole.Member)
                    },
                    ownerIncluded = ownerIncluded,
                    creatorCharacterId = if (ownerIncluded) "" else members.first(),
                ).normalized(),
            )
            val updated = (listOf(conversation) + conversationState.value)
                .sortedWith(conversationOrdering())
            // Group creation has the same durability boundary as a direct chat:
            // no membership awareness or invitation may escape a rejected snapshot.
            messageStates[conversation.id] = MutableStateFlow(emptyList())
            try {
                persistLocked(durable = true, conversations = updated)
            } catch (failure: Throwable) {
                messageStates.remove(conversation.id)
                throw failure
            }
            conversationState.value = updated
            conversation
        }
        recordGroupMembershipAwareness(conversation)
        if (!ownerIncluded) {
            val creator = MigratedDomainStores.characters.get(members.first()).displayName
            appendSystemMessage(conversation.id,
                "[群聊通知] $creator 创建了《${conversation.groupChat?.name}》，邀请了 ${members.drop(1).size} 位好友加入。")
        }
        return conversation
    }

    override fun updateGroupConversation(conversationId: String, groupChat: LuluGroupChat): Boolean {
        val normalized = groupChat.normalized()
        if (normalized.members.size < 2) return false
        val membershipChanges = synchronized(lock) {
            val previous = conversationState.value.firstOrNull { it.id == conversationId }?.groupChat
                ?: return false
            val previousIds = previous.members.map(LuluGroupMember::characterId).toSet()
            val normalizedIds = normalized.members.map(LuluGroupMember::characterId).toSet()
            val added = normalizedIds - previousIds
            val removed = previousIds - normalizedIds
            val updated = conversationState.value.map { conversation ->
                if (conversation.id == conversationId && conversation.groupChat != null) {
                    conversation.copy(
                        characterId = normalized.members.first().characterId,
                        title = normalized.name,
                        groupChat = normalized,
                        pinned = normalized.pinned,
                    )
                } else {
                    conversation
                }
            }.sortedWith(conversationOrdering())
            // A membership change must be durable before it becomes visible or
            // generates an invitation/removal receipt.
            persistLocked(durable = true, conversations = updated)
            conversationState.value = updated
            added to removed
        }
        val (addedMemberIds, removedMemberIds) = membershipChanges
        if (addedMemberIds.isNotEmpty() || removedMemberIds.isNotEmpty()) {
            conversationState.value.firstOrNull { it.id == conversationId }?.let { conversation ->
                val eventParts = buildList {
                    if (addedMemberIds.isNotEmpty()) {
                        val names = addedMemberIds.joinToString("、") { MigratedDomainStores.characters.get(it).displayName }
                        add(if (normalized.ownerIncluded) "用户邀请 $names 加入了群聊"
                            else "${MigratedDomainStores.characters.get(normalized.creatorCharacterId).displayName}邀请 $names 加入了群聊")
                    }
                    if (removedMemberIds.isNotEmpty()) {
                        val names = removedMemberIds.joinToString("、") { MigratedDomainStores.characters.get(it).displayName }
                        add(if (normalized.ownerIncluded) "用户将 $names 移出了群聊"
                            else "${MigratedDomainStores.characters.get(normalized.creatorCharacterId).displayName}将 $names 移出了群聊")
                    }
                }
                val actualNotice = appendSystemMessageDurably(conversationId,
                    "[群成员变更] ${eventParts.joinToString("；")}。当前群成员：${normalized.members.size + if (normalized.ownerIncluded) 1 else 0} 人。")
                // A character can leave and rejoin the SAME group. This real, persisted
                // membership change message is the unique evidence for the new invitation,
                // not the previous conversation.updatedAt (which may be stale).
                recordGroupMembershipAwareness(conversation, addedMemberIds,
                    invitationId = actualNotice.id, invitationAt = actualNotice.createdAt)
                removedMemberIds.forEach { characterId ->
                    SharedExperienceTimeline.record(
                        eventId = "group-removed-${conversation.id}-$characterId-${actualNotice.id}",
                        characterId = characterId,
                        channel = "群聊·${normalized.name}",
                        sessionId = conversation.id,
                        source = "group-membership",
                        speaker = "系统事件",
                        content = (if (normalized.ownerIncluded) "用户"
                            else "${MigratedDomainStores.characters.get(normalized.creatorCharacterId).displayName}") +
                            "将你移出了群聊《${normalized.name}》。你保留此前真实经历，但不再是群成员，也不会读取或参与此后的群聊消息。",
                        occurredAt = actualNotice.createdAt,
                        triggerExtraction = false,
                        evidenceKind = EventEvidenceKind.Observation,
                    )
                }
            }
        }
        return true
    }

    override fun setConversationPinned(conversationId: String, pinned: Boolean): Boolean = synchronized(lock) {
        val current = conversationState.value.firstOrNull { it.id == conversationId }
            ?: return@synchronized false
        if (current.pinned == pinned) return@synchronized false
        val updated = conversationState.value.map { conversation ->
            if (conversation.id != conversationId) {
                conversation
            } else {
                conversation.copy(
                    pinned = pinned,
                    groupChat = conversation.groupChat?.copy(pinned = pinned),
                )
            }
        }.sortedWith(conversationOrdering())
        persistLocked(durable = true, conversations = updated)
        conversationState.value = updated
        true
    }

    private fun recordGroupMembershipAwareness(
        conversation: LuluConversation,
        onlyCharacterIds: Set<String>? = null,
        invitationId: String = conversation.updatedAt.toEpochMilli().toString(),
        invitationAt: Instant = conversation.updatedAt,
    ) {
        val group = conversation.groupChat ?: return
        val characterNames = group.members.map { member ->
            val character = MigratedDomainStores.characters.get(member.characterId)
            member.groupNickname.ifBlank { character.displayName }
        }
        val memberSummary =
            ((if (group.ownerIncluded) listOf(group.userGroupNickname) else emptyList()) +
                characterNames).joinToString("、")
        group.members
            .filter { member -> onlyCharacterIds == null || member.characterId in onlyCharacterIds }
            .forEach { member ->
                SharedExperienceTimeline.record(
                    eventId = "group-joined-${conversation.id}-${member.characterId}-$invitationId",
                    characterId = member.characterId,
                    channel = "群聊·${group.name}",
                    sessionId = conversation.id,
                    source = "group-membership",
                    speaker = "系统事件",
                    content = (if (group.ownerIncluded)
                        "用户把你拉进了群聊《${group.name}》。群成员：$memberSummary。你知道自己现在是这个群的成员，可以阅读并参与群内对话。"
                    else if (member.characterId == group.creatorCharacterId)
                        "你创建了群聊《${group.name}》。群成员：$memberSummary。可以在群里聊天，其他人自行决定是否回应。"
                    else "${MigratedDomainStores.characters.get(group.creatorCharacterId).displayName}邀请你加入了群聊《${group.name}》。群成员：$memberSummary。你可以自己决定是否回应。")
                        + "这里是系统公开的群成员名单，只说明这些人被列入同一群，不代表你已经与他们相遇、交谈、成为好友或知道他们的私生活；后续以你真正看见的发言和经历形成认识。",
                    occurredAt = invitationAt,
                    triggerExtraction = false,
                    evidenceKind = EventEvidenceKind.Observation,
                )
            }
    }

    /** A surviving message may still reference the same private image bytes. */
    private fun discardDeletedChatPhotos(deleted: List<LuluChatMessage>) {
        val context = appContext ?: return
        val uris = deleted.mapNotNull {
            com.jiacimu.lulu.decodeQqChatImage(it.content)?.imageUri
        }.distinct()
        uris.forEach { uri ->
            val stillUsed = synchronized(lock) {
                messageStates.values.any { state ->
                    state.value.any { item ->
                        com.jiacimu.lulu.decodeQqChatImage(item.content)?.imageUri == uri
                    }
                }
            }
            if (!stillUsed) com.jiacimu.lulu.QqChatPhotoAttachmentStore.deleteIfOwned(context, uri)
        }
    }

    override fun deleteConversation(conversationId: String): Boolean {
        val deleted = synchronized(lock) {
            val conversation = conversationState.value.firstOrNull { it.id == conversationId } ?: return false
            val messages = messageStates[conversationId]?.value.orEmpty()
            if (conversationState.value.none { it.id == conversationId }) return false
            // Commit the candidate snapshot before publishing the deletion.
            // A failed disk write must never briefly expose an empty chat to UI collectors.
            val updatedConversations = conversationState.value.filterNot { it.id == conversationId }
            persistLocked(
                durable = true,
                conversations = updatedConversations,
                messages = messageStates.mapValues { it.value.value }.filterKeys { it != conversationId },
            )
            messageStates.remove(conversationId)
            conversationState.value = updatedConversations
            com.jiacimu.lulu.ChatAutoVoicePlayback.withdraw(messages.map { it.id })
            conversation to messages
        }
        SharedExperienceTimeline.deleteConversationData(deleted.first, deleted.second)
        deleted.second.forEach {
            CompanionPresenceStore.forgetDeliveredMessage(it.id)
            com.jiacimu.lulu.ChatAutoVoicePlayback.removeDeletedFiles(it.id)
        }
        discardDeletedChatPhotos(deleted.second)
        appContext?.let { CharacterMessageNotifications.cancel(it, conversationId) }
        return true
    }

    override fun clearConversationMessages(conversationId: String): Boolean {
        val cleared = synchronized(lock) {
            val conversation = conversationState.value.firstOrNull { it.id == conversationId } ?: return false
            val state = messageStates[conversationId] ?: return false
            val messages = state.value
            val updatedConversations = conversationState.value.map { current ->
                if (current.id == conversationId) current.copy(lastMessage = "", unreadCount = 0, updatedAt = Instant.now()) else current
            }.sortedWith(conversationOrdering())
            // Persist the candidate snapshot before publishing either Flow. A
            // collector must never observe cleared messages while the disk still
            // contains the original conversation (including a rejected write).
            persistLocked(
                durable = true,
                conversations = updatedConversations,
                messages = messageStates.mapValues { (id, flow) ->
                    if (id == conversationId) emptyList() else flow.value
                },
            )
            state.value = emptyList()
            conversationState.value = updatedConversations
            com.jiacimu.lulu.ChatAutoVoicePlayback.withdraw(messages.map { it.id })
            conversation to messages
        }
        SharedExperienceTimeline.deleteConversationData(cleared.first, cleared.second)
        cleared.second.forEach {
            CompanionPresenceStore.forgetDeliveredMessage(it.id)
            com.jiacimu.lulu.ChatAutoVoicePlayback.removeDeletedFiles(it.id)
        }
        discardDeletedChatPhotos(cleared.second)
        appContext?.let { CharacterMessageNotifications.cancel(it, conversationId) }
        return true
    }

    override fun appendVoiceMessage(conversationId: String, eventId: String, text: String, character: Boolean): LuluChatMessage {
        val existing = messages(conversationId).value.firstOrNull { it.id == eventId }
        if (existing != null) {
            if (existing.content != text) editMessage(eventId, text)
            return existing.copy(content = text)
        }
        val message = LuluChatMessage(id = eventId, conversationId = conversationId,
            sender = if (character) LuluChatMessage.Sender.Character else LuluChatMessage.Sender.User,
            content = text, createdAt = Instant.now())
        append(conversationId, message, incrementUnread = false)
        val current = conversations.value.first { it.id == conversationId }
        SharedExperienceTimeline.recordChatMessage(current.characterId, conversationId, message, channelOverride = "电话")
        return message
    }

    override fun sendUserMessage(
        conversationId: String,
        content: String,
        replyToMessageId: String?,
    ): LuluChatMessage = sendOwnerMessageObserved(conversationId, content, replyToMessageId, null)

    internal fun sendOwnerMessageObserved(
        conversationId: String, content: String, replyToMessageId: String?,
        afterWrite: ((LuluChatMessage) -> Unit)?,
    ): LuluChatMessage {
        val clean = content.trim()
        require(clean.isNotEmpty()) { "Message content cannot be blank" }
        return LuluChatMessage(
            conversationId = conversationId,
            sender = LuluChatMessage.Sender.User,
            content = clean,
            replyToMessageId = replyToMessageId,
        ).also { message ->
            append(conversationId, message, incrementUnread = false, ownerWriteObserver = afterWrite)
            com.jiacimu.lulu.LuluVoiceCallSession.onTextChatMessage(conversationId, message.content, message.id)
        }
    }

    /** Record original audio before posting the message, and only publish a
     * voice bubble once its transcript and recording are both durable. */
    override fun sendUserVoiceNote(
        conversationId: String, transcript: String, pcm: ByteArray,
        replyToMessageId: String?,
    ): LuluChatMessage = sendOwnerVoiceNoteObserved(conversationId, transcript, pcm, replyToMessageId, null)

    internal fun sendOwnerVoiceNoteObserved(
        conversationId: String, transcript: String, pcm: ByteArray, replyToMessageId: String?,
        afterWrite: ((LuluChatMessage) -> Unit)?,
    ): LuluChatMessage {
        val words = transcript.trim()
        require(words.isNotBlank()) { "语音转写为空，不能冒充已识别的发言" }
        val message = LuluChatMessage(
            conversationId = conversationId,
            sender = LuluChatMessage.Sender.User,
            content = words,
            replyToMessageId = replyToMessageId,
            voiceNote = true,
        )
        val context = checkNotNull(appContext) { "聊天存储尚未初始化" }
        val savedAudio = com.jiacimu.lulu.ChatAutoVoicePlayback
            .saveOwnerVoiceNote(context, message.id, pcm)
        try {
            append(conversationId, message, incrementUnread = false, durable = true,
                ownerWriteObserver = afterWrite)
        } catch (error: Exception) {
            // An uncommitted message must never leave orphaned private audio.
            savedAudio.delete()
            throw error
        }
        com.jiacimu.lulu.LuluVoiceCallSession.onTextChatMessage(conversationId, words, message.id)
        return message
    }

    override fun appendCharacterMessage(
        conversationId: String,
        content: String,
        authorCharacterId: String?,
        replyToMessageId: String?,
        replyBatchId: String?,
        voiceNote: Boolean,
        voiceSpeechText: String,
        onBehalfByOwner: Boolean,
    ): LuluChatMessage = appendAuthoredRoleMessage(
        conversationId, content, authorCharacterId, replyToMessageId, replyBatchId,
        voiceNote, voiceSpeechText, onBehalfByOwner,
    )

    private fun appendAuthoredRoleMessage(
        conversationId: String, content: String, authorCharacterId: String?,
        replyToMessageId: String?, replyBatchId: String?, voiceNote: Boolean,
        voiceSpeechText: String, onBehalfByOwner: Boolean,
        messageId: String = UUID.randomUUID().toString(),
        requiredPublication: WorkshopHtmlWorks.GiftRef? = null,
    ): LuluChatMessage {
        val quoteRegex = Regex("⟪QUOTE\\s*:\\s*([^⟫]+)⟫", RegexOption.IGNORE_CASE)
        val favoriteRegex = Regex("⟪FAVORITE\\s*:\\s*([^⟫]+)⟫", RegexOption.IGNORE_CASE)
        val markerQuoteId = quoteRegex.find(content)?.groupValues?.getOrNull(1)?.trim()?.takeIf(String::isNotBlank)
        val markerFavoriteId = favoriteRegex.find(content)?.groupValues?.getOrNull(1)?.trim()?.takeIf(String::isNotBlank)
        val rawClean = content.replace(quoteRegex, "").replace(favoriteRegex, "").trim()
        val conversation = conversationState.value.firstOrNull { it.id == conversationId }
        val actualAuthor = authorCharacterId ?: conversation?.characterId ?: "lulu"
        val originalMessages = messageStates[conversationId]?.value.orEmpty()
        val effectiveReplyId = replyToMessageId ?: markerQuoteId?.takeIf { candidateId ->
            originalMessages.any { message -> message.id == candidateId && message.sender == LuluChatMessage.Sender.User }
        }
        // A group reply quoting another CHARACTER is not a direct address to the owner.
        // Their private relationship preferences must never rewrite peer-directed speech.
        val directedAtUser = shouldApplyOwnerRelationshipRepair(
            conversation?.groupChat, effectiveReplyId, originalMessages)
        // An LLM may insert a formatting newline mid-word. Neither that nor
        // a paragraph newline is a new message; smooth only mid-Han fragments.
        val readableBody = ModelStructuredOutput.smoothInlineBreaks(rawClean)
        val clean = if (directedAtUser && !onBehalfByOwner)
            RelationshipExpressionGuard.apply(actualAuthor, readableBody) else readableBody
        require(clean.isNotEmpty()) { "Message content cannot be blank" }
        val favoriteTarget = markerFavoriteId?.let { candidateId ->
            originalMessages.firstOrNull { message -> message.id == candidateId && message.sender == LuluChatMessage.Sender.User }
        }
        // Exactly ONE persisted message per caller-selected semantic bubble.
        // The caller owns message boundaries (structured JSON bubbles); newlines
        // are layout inside that bubble, NEVER another send event.
        // Previously splitting by \\n+ turned "肯赏脸说\\n句可以" into TWO messages,
        // breaking both the visual chat and a single TTS utterance.
        val effectiveAuthorId = authorCharacterId
            ?: conversationState.value.firstOrNull { it.id == conversationId }?.characterId
            ?: "lulu"
        val effectiveBatchId = replyBatchId?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val created = LuluChatMessage(
            id = messageId,
            conversationId = conversationId,
            sender = LuluChatMessage.Sender.Character,
            content = clean.replace("\r\n", "\n"),
            authorCharacterId = authorCharacterId,
            replyToMessageId = effectiveReplyId,
            replyBatchId = effectiveBatchId,
            voiceNote = voiceNote,
            voiceSpeechText = if (voiceNote) voiceSpeechText else "",
            onBehalfByOwner = onBehalfByOwner,
        ).also { message ->
            val visible = CharacterMessageNotifications.visibleConversation(conversationId)
            append(conversationId, message, incrementUnread = !visible,
                durable = !visible || requiredPublication != null || WorkshopHtmlWorks.giftRef(message.content) != null ||
                    com.jiacimu.lulu.RoleSongChatCard.fileName(message.content) != null,
                requiredPublication = requiredPublication)
            if (!onBehalfByOwner) {
                // Freeze the exact decision's authored heart voice as soon as
                // this bubble is real. Tool-first turns can keep operating for
                // minutes after the first reply; waiting for their final receipt
                // makes the avatar incorrectly claim there is no bound moment.
                val turnMoment = CompanionPresenceStore.deliveryMomentFor(effectiveAuthorId)
                if (turnMoment != null) {
                    CompanionPresenceStore.bindVerifiedDeliveredMessageMoment(
                        effectiveAuthorId, message.id, turnMoment,
                    )
                } else {
                    CompanionPresenceStore.bindDeliveredMessage(
                        effectiveAuthorId, message.id, message.createdAt,
                    )
                }
            }
            appContext?.let { context ->
                conversationState.value.firstOrNull { it.id == conversationId }?.let { savedConversation ->
                    runCatching { CharacterMessageNotifications.onSaved(context, savedConversation, message) }
                        .onFailure { android.util.Log.w("LuluMessages", "Chat saved; notification failed", it) }
                }
            }
        }
        if (!onBehalfByOwner) favoriteTarget?.let { target ->
            CharacterMessageFavorites.favorite(effectiveAuthorId, conversationId, target)
        }
        // The reply has now been durably appended. Do not infer a promise
        // from draft text, private thoughts, or the model's planned speech.
        // Real accepted timed wake requests can register their native alarm
        // immediately, even if the user soon backgrounds the chat.
        if (!onBehalfByOwner) appContext?.let { context ->
            CommitmentTurnAutomation.onDeliveredCharacterMessage(
                context, conversationId, effectiveAuthorId
            )
        }
        return created
    }

    /**
     * Commit the final reply-source check and the chat message under the SAME
     * conversation-store lock. Checking in the pacing coroutine alone leaves
     * a race where an edit/new user turn can commit between check and append.
     * The predicate must be read-only; it inspects the existing chat/timeline
     * evidence and must not request a model or execute a tool.
     *
     * Every user-message mutation uses this store lock. An edit that wins
     * first invalidates the predicate; an edit that arrives later waits until
     * this message has really been committed. No new delivery state is stored.
     */
    internal fun appendCharacterMessageIfSourceCurrent(
        conversationId: String,
        content: String,
        authorCharacterId: String,
        replyToMessageId: String?,
        replyBatchId: String,
        voiceNote: Boolean,
        voiceSpeechText: String,
        onExistingWorkCard: () -> Unit = {},
        sourceStillCurrent: () -> Boolean,
    ): LuluChatMessage? = synchronized(lock) {
        if (!sourceStillCurrent()) return@synchronized null
        // Different receipt/perception request IDs can still represent the
        // same published gift. Check persisted chat under the insertion lock.
        val room = conversationState.value.firstOrNull { it.id == conversationId }
        val gift = WorkshopHtmlWorks.giftRef(content)
        if (gift != null && room != null && room.groupChat == null && room.characterId == authorCharacterId) {
            val history = messageStates[conversationId]?.value.orEmpty()
            val recalled = com.jiacimu.lulu.recalledMessageIds(history)
            history.asSequence().firstOrNull {
                it.sender == LuluChatMessage.Sender.Character &&
                    it.status == LuluChatMessage.Status.Sent && !it.onBehalfByOwner &&
                    it.id !in recalled &&
                    (it.authorCharacterId ?: room.characterId) == authorCharacterId &&
                    WorkshopHtmlWorks.giftRef(it.content) == gift
            }?.let {
                onExistingWorkCard()
                return@synchronized it
            }
        }
        appendCharacterMessage(
            conversationId, content, authorCharacterId, replyToMessageId,
            replyBatchId, voiceNote, voiceSpeechText,
        )
    }

    /** An explicit resend is the only call that skips the ordinary same-version
     * card dedupe. It still owns one deterministic native message per user turn. */
    internal fun appendPublishedWorkshopResend(
        source: ReplySourceWatermark, ref: WorkshopHtmlWorks.GiftRef, messageId: String,
        sourceStillCurrent: () -> Boolean,
    ): Pair<LuluChatMessage, Boolean> = synchronized(lock) {
        val role = source.characterId
        val room = conversationState.value.singleOrNull { it.id == source.conversationId } ?: error("原私聊已不存在")
        require(room.characterId == role && room.groupChat == null && room.parentConversationId == null &&
            !room.id.endsWith("-study-focus") && source.visibleGroupScene == null) { "只能送到本次同角色的原私聊" }
        val history = messageStates[room.id]?.value.orEmpty()
        val recalled = com.jiacimu.lulu.recalledMessageIds(history)
        require(source.latestUserMessageId?.let { it !in recalled } == true && sourceStillCurrent() &&
            isReplySourceWatermarkCurrent(source, this)) { "原用户消息已更正、撤回或不再是当前私聊轮次" }
        fun ownsCard(message: LuluChatMessage): Boolean =
            message.id == messageId && message.conversationId == room.id &&
                message.sender == LuluChatMessage.Sender.Character && message.authorCharacterId == role &&
                message.status == LuluChatMessage.Status.Sent && !message.onBehalfByOwner && !message.voiceNote &&
                WorkshopHtmlWorks.giftRef(message.content) == ref

        history.singleOrNull { it.id == messageId }?.let { existing ->
            require(ownsCard(existing) && existing.id !in recalled &&
                WorkshopHtmlWorks.isPublished(CharacterLifeStore.state(role), ref)) {
                "本轮已有记录但不再可用，不自动补发"
            }
            // Reconcile an interrupted optional timeline projection from the
            // same native row; never post this card again.
            if (!SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(messageId))
                runCatching { repairTimelineIfCurrent(room, existing) }
            return@synchronized existing to false
        }
        require(!SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(messageId)) {
            "本轮卡片已有记录或已撤回，不自动补发"
        }
        val delivered = try {
            appendAuthoredRoleMessage(
                room.id, "[作品|${ref.id}|${ref.version}]", role, null, messageId,
                voiceNote = false, voiceSpeechText = "", onBehalfByOwner = false, messageId = messageId,
                requiredPublication = ref,
            )
        } catch (failure: Exception) {
            // A failed native commit restores the live chat projection before
            // throwing. Only a genuinely committed card can still be here
            // after a later timeline/notification/online callback fails.
            val committed = recordedMessage(room.id, messageId)?.takeIf(::ownsCard) ?: throw failure
            android.util.Log.w("LuluMessages", "Workshop resend saved; post-delivery projection failed")
            runCatching { repairTimelineIfCurrent(room, committed) }
            committed
        }
        delivered to true
    }

    internal fun appendSystemReceipt(conversationId: String, eventId: String, content: String): LuluChatMessage = synchronized(lock) {
        messageStates[conversationId]?.value?.firstOrNull { it.id == eventId }?.let { return@synchronized it }
        val message = LuluChatMessage(id = eventId, conversationId = conversationId,
            sender = LuluChatMessage.Sender.System, content = content.trim())
        append(conversationId, message, incrementUnread = false, durable = true)
        message
    }

    override fun appendSystemMessage(conversationId: String, content: String): LuluChatMessage {
        val clean = content.trim()
        require(clean.isNotEmpty()) { "Message content cannot be blank" }
        val requested = conversationState.value.firstOrNull { it.id == conversationId }
        val effectiveConversationId = if (clean.startsWith("[共同活动]") && requested?.groupChat != null) {
            val character = MigratedDomainStores.characters.get(requested.characterId)
            ensureConversation(requested.characterId, character.displayName).id
        } else {
            conversationId
        }
        return LuluChatMessage(
            conversationId = effectiveConversationId,
            sender = LuluChatMessage.Sender.System,
            content = clean,
        ).also { message -> append(effectiveConversationId, message, incrementUnread = false) }
    }

    // Membership evidence must be on disk before invitation/removal receipts are emitted.
    // A failed commit rolls back the message projection in append(), and callers must
    // not publish awareness or removal events for an undelivered notice.
    private fun appendSystemMessageDurably(conversationId: String, content: String): LuluChatMessage {
        val message = LuluChatMessage(
            conversationId = conversationId,
            sender = LuluChatMessage.Sender.System,
            content = content.trim().also { require(it.isNotEmpty()) },
        )
        append(conversationId, message, incrementUnread = false, durable = true)
        return message
    }

    override fun appendPrivateActivityNotice(characterId: String, content: String, incidentId: String?): LuluChatMessage {
        val cleanCharacterId = characterId.trim().ifBlank { "lulu" }
        val character = MigratedDomainStores.characters.get(cleanCharacterId)
        val conversation = ensureConversation(cleanCharacterId, character.displayName)
        val gameNotice = content.trim().startsWith("[独自游戏]")
        val activityPrefix = if (gameNotice) "[游戏记录]" else "[共同活动]"
        val marker = incidentId?.takeIf { it.matches(Regex("[A-Za-z0-9-]+")) }?.let {
            "[${if (gameNotice) "游戏事件" else "世界事件"}|$it] "
        }.orEmpty()
        val notice = (marker + content.trim()).let { text ->
            if (marker.isBlank() && (text.startsWith("[共同活动]") || text.startsWith("[游戏记录]")))
                text
            else "$activityPrefix $text"
        }
        if (marker.isNotBlank()) {
            synchronized(lock) {
                val existing = messageStates[conversation.id]?.value?.lastOrNull {
                    it.sender == LuluChatMessage.Sender.System && it.content.startsWith("$activityPrefix $marker")
                }
                if (existing != null) {
                    // An incident update is not delivered until the chat snapshot accepts it.
                    // Never return a fabricated updated receipt when the edit was rejected.
                    check(editMessage(existing.id, notice)) { "生活事件回执未能更新" }
                    return recordedMessage(conversation.id, existing.id)
                        ?: error("生活事件回执更新后无法读取")
                }
            }
        }
        return appendSystemMessage(conversation.id, notice)
    }

    /** The check and merge share the same chat lease as any manual edit.
     * The projection can disappear while the actual durable write runs. */
    internal fun deliverReadingNotice(record: ReadingReflectionRecord, title: String, chapter: String, brief: String) {
        synchronized(lock) {
            if (ReadingReflectionStore.get(record.id) !== record) return
            val conversation = conversations.value
                .filter { it.characterId == record.characterId && it.groupChat == null }
                .maxByOrNull(LuluConversation::updatedAt)
            val last = conversation?.let { recordedMessages(it.id).lastOrNull() }
            if (last?.sender == LuluChatMessage.Sender.System &&
                ReadingChatReceiptFormatter.preview(last.content)?.recordId == record.id) return
            val recentSameBook = last != null &&
                last.sender == LuluChatMessage.Sender.System &&
                !last.favorite &&
                ReadingChatReceiptFormatter.isReadingNotice(last.content) &&
                last.content.contains("《$title》") &&
                java.time.Duration.between(last.createdAt, Instant.now()).toMillis() in 0L..180_000L
            val count = if (recentSameBook) ReadingChatReceiptFormatter.consecutiveCount(last!!.content) + 1 else 1
            val receipt = ReadingChatReceiptFormatter.create(record.id, title, chapter, brief, count)
            val updated = recentSameBook && editMessage(last!!.id, "[共同活动] $receipt")
            if (!updated) appendPrivateActivityNotice(record.characterId, receipt)
            // If invalidation happened before the notice became visible in the
            // chat snapshot, wait only for its own R commit and catch this row.
            ReadingReflectionStore.withdrawIfStale(record)
        }
    }

    /** Called with neither R nor T held. An older queued deletion must never
     * remove a later chapter that took over the same system bubble. */
    internal fun removeReadingNoticeIfCurrent(item: ReadingNoticeWithdrawal): Boolean = synchronized(lock) {
        if (prefs == null || unreadableChatSnapshot) return@synchronized false
        if (ReadingReflectionStore.get(item.readingId) != null) return@synchronized true
        val room = conversationState.value.firstOrNull { it.id == item.chatId } ?: return@synchronized true
        if (room.characterId != item.role || room.groupChat != null) return@synchronized true
        val live = recordedMessage(room.id, item.messageId) ?: return@synchronized true
        if (!item.matches(live)) return@synchronized true
        deleteKnownMessage(live.id, room, live, room.id)
    }

    override fun markFailed(messageId: String) {
        mutateMessagesContaining(messageId) { messages ->
            messages.map { message ->
                if (message.id == messageId) message.copy(status = LuluChatMessage.Status.Failed) else message
            }
        }
    }

    override fun markConversationRead(conversationId: String) {
        synchronized(lock) {
            // Opening the chat and receiving every new bubble both call
            // markRead. An already-zero counter must not serialize EVERY
            // conversation's multi-year chat history again on the UI thread.
            if (conversationState.value.any { it.id == conversationId && it.unreadCount > 0 }) {
                val previousConversations = conversationState.value
                conversationState.value = previousConversations.map { conversation ->
                    if (conversation.id == conversationId) conversation.copy(unreadCount = 0) else conversation
                }
                try {
                    // Read acknowledgement must survive a restart before cancelling
                    // its notification; otherwise unread messages silently reappear.
                    persistLocked(durable = true)
                } catch (failure: Throwable) {
                    conversationState.value = previousConversations
                    throw failure
                }
            }
        }
        appContext?.let { CharacterMessageNotifications.cancel(it, conversationId) }
    }

    override fun editMessage(messageId: String, content: String): Boolean = synchronized(lock) {
        // Keep the original chat text AND its timeline revision in one
        // mutation lease. Otherwise edit -> restore-original can expose the
        // old text with the old revision before the asynchronous evidence
        // update, allowing a stale model bubble through the final guard.
        val clean = content.trim()
        if (clean.isBlank()) return false
        val changed = mutateMessagesContaining(messageId) { messages ->
            messages.map { message ->
                if (message.id == messageId) message.copy(content = clean, status = LuluChatMessage.Status.Sent) else message
            }
        }
        if (changed) {
            conversationState.value.firstOrNull { conversation ->
                messageStates[conversation.id]?.value?.any { it.id == messageId } == true
            }?.let { conversation ->
                messageStates[conversation.id]?.value?.firstOrNull { it.id == messageId }?.let { message ->
                    SharedExperienceTimeline.recordConversationMessage(conversation, message)
                }
            }
        }
        return changed
    }

    override fun replaceCharacterReply(conversationId: String, originalIds: List<String>, contents: List<String>): List<LuluChatMessage>? =
        replaceCharacterReplyBubbles(conversationId, originalIds, contents.map { CharacterOutgoingBubble(it, false) })

    internal fun replaceCharacterReplyBubbles(conversationId: String, originalIds: List<String>,
        bubbles: List<CharacterOutgoingBubble>): List<LuluChatMessage>? = synchronized(lock) {
        val conversation = conversationState.value.firstOrNull { it.id == conversationId } ?: return@synchronized null
        val state = messageStates[conversationId] ?: return@synchronized null
        val ids = originalIds.toSet()
        val originals = state.value.filter { it.id in ids }
        val clean = bubbles.map { it.copy(text = ModelStructuredOutput.smoothInlineBreaks(it.text)) }
            .filter { it.text.isNotBlank() }
        if (ids.isEmpty() || originals.size != ids.size || clean.isEmpty() ||
            originals.any { !isReanswerableRoleBubble(it) }) return@synchronized null
        val insertion = state.value.indexOfFirst { it.id in ids }
        // A newly received message means this result was generated against stale history.
        val last = state.value.indexOfLast { it.id in ids }
        if (state.value.drop(last + 1).any { it.sender != LuluChatMessage.Sender.System }) return@synchronized null
        val batch = java.util.UUID.randomUUID().toString()
        // An attachment has its own renderer and is never a playable speech transcript.
        if (clean.any { it.voiceNote && (com.jiacimu.lulu.decodeQqChatImage(it.text) != null ||
            WorkshopHtmlWorks.giftRef(it.text) != null) }) return@synchronized null
        val replacements = clean.map { bubble ->
            originals.first().copy(
                id = java.util.UUID.randomUUID().toString(), content = bubble.text,
                replyBatchId = batch, favorite = false, status = LuluChatMessage.Status.Sent,
                voiceNote = bubble.voiceNote,
                voiceSpeechText = bubble.speechText.takeIf { bubble.voiceNote && VoicePerformance.plain(it) == bubble.text }.orEmpty(),
            )
        }
        val next = state.value.filterNot { it.id in ids }.toMutableList()
        next.addAll(insertion, replacements)
        val previousMessages = state.value
        val previousConversations = conversationState.value
        state.value = next
        refreshConversationLocked(conversationId)
        try {
            persistLocked(durable = true)
        } catch (failure: Throwable) {
            state.value = previousMessages
            conversationState.value = previousConversations
            throw failure
        }
        // External source rebinding and timeline removal must only follow a durable replacement.
        com.jiacimu.lulu.ChatAutoVoicePlayback.withdraw(ids)
        CommitmentTaskStore.rebindReplySources(ids, replacements.first().id)
        originals.forEach { old ->
            SharedExperienceTimeline.deleteConversationMessage(conversation, old.id)
            CompanionPresenceStore.forgetDeliveredMessage(old.id)
            com.jiacimu.lulu.ChatAutoVoicePlayback.removeDeletedFiles(old.id)
        }
        replacements.forEach { SharedExperienceTimeline.recordConversationMessage(conversation, it) }
        replacements
    }

    override fun deleteMessage(messageId: String): Boolean {
        val deleted = messageStates.values.asSequence()
            .flatMap { it.value.asSequence() }.firstOrNull { it.id == messageId }
        val conversation = conversationState.value.firstOrNull { current ->
            messageStates[current.id]?.value?.any { it.id == messageId } == true
        }
        return deleteKnownMessage(messageId, conversation, deleted)
    }

    private fun deleteKnownMessage(
        messageId: String, conversation: LuluConversation?, deleted: LuluChatMessage?, onlyRoom: String? = null,
    ): Boolean {
        val changed = mutateMessagesContaining(messageId, onlyRoom) { messages ->
            messages.filterNot { message -> message.id == messageId }
        }
        if (changed && conversation != null) {
            SharedExperienceTimeline.deleteConversationMessage(conversation, messageId)
            CompanionPresenceStore.forgetDeliveredMessage(messageId)
            com.jiacimu.lulu.ChatAutoVoicePlayback.removeDeletedFiles(messageId)
            deleted?.let { discardDeletedChatPhotos(listOf(it)) }
        }
        return changed
    }

    override fun toggleFavorite(messageId: String): Boolean = synchronized(lock) {
        val conversation = conversationState.value.firstOrNull { conversation ->
            messageStates[conversation.id]?.value?.any { it.id == messageId } == true
        } ?: return false
        val message = messages(conversation.id).value.firstOrNull { it.id == messageId } ?: return false
        // The chat snapshot is the authority for the visible favorite flag.
        // Never mutate the independent favorite archive before the chat commit:
        // a rejected chat write must not leave an orphaned archive entry or
        // irreversibly delete the archived voice recording.
        val nextFavorite = !message.favorite
        val changed = mutateMessagesContaining(messageId) { messages -> messages.map {
            if (it.id == messageId) it.copy(favorite = nextFavorite) else it
        } }
        if (!changed) return false
        val saved = runCatching {
            if (message.favorite) UserMessageFavorites.store.remove(messageId)
            else saveUserFavorite(conversation, message)
        }.getOrDefault(false)
        if (!saved) {
            // The archive rejected its write. Restore the chat projection too;
            // if this compensating disk write fails, surface the error rather
            // than claiming that both independent stores were committed.
            mutateMessagesContaining(messageId) { messages -> messages.map {
                if (it.id == messageId) it.copy(favorite = message.favorite) else it
            } }
            return false
        }
        true
    }

    private fun saveUserFavorite(conversation: LuluConversation, message: LuluChatMessage): Boolean {
        val id = message.authorCharacterId?.takeIf(String::isNotBlank) ?: conversation.characterId
        val author = MigratedDomainStores.characters.get(id)
        return UserMessageFavorites.store.save(message, id,
            if (message.sender == LuluChatMessage.Sender.User) "我" else author.displayName,
            if (message.sender == LuluChatMessage.Sender.User) null else author.avatarUri,
            conversation.groupChat?.name ?: conversation.title,
            com.jiacimu.lulu.ChatAutoVoicePlayback.cachedFile(message.id))
    }

    /** Upgrade existing starred messages without turning another character's lexicon into ours. */
    fun migrateUserFavorites() {
        synchronized(lock) {
            conversationState.value.forEach { conversation ->
                messages(conversation.id).value.filter { it.favorite }.forEach { message ->
                    if (!UserMessageFavorites.store.contains(message.id)) runCatching { saveUserFavorite(conversation, message) }
                }
            }
        }
    }

    fun removeUserFavorite(messageId: String): Boolean = synchronized(lock) {
        // The archive can also contain entries whose original chat was deleted.
        // For a live message, commit its visible flag before deleting archive
        // content (which may include a voice file that cannot be reconstructed).
        val existing = conversationState.value.firstNotNullOfOrNull { conversation ->
            messageStates[conversation.id]?.value?.firstOrNull { it.id == messageId }
        }
        if (existing == null) return UserMessageFavorites.store.remove(messageId)
        if (!existing.favorite) return UserMessageFavorites.store.remove(messageId)
        val changed = mutateMessagesContaining(messageId) { messages -> messages.map {
            if (it.id == messageId) it.copy(favorite = false) else it
        } }
        if (!changed) return false
        val removed = runCatching { UserMessageFavorites.store.remove(messageId) }.getOrDefault(false)
        if (!removed) {
            // Never report success when only one of the two stores changed.
            // A failed compensating commit must propagate instead of hiding
            // a potentially inconsistent state from the caller.
            mutateMessagesContaining(messageId) { messages -> messages.map {
                if (it.id == messageId) it.copy(favorite = existing.favorite) else it
            } }
            return false
        }
        true
    }

    private fun append(
        conversationId: String, message: LuluChatMessage, incrementUnread: Boolean, durable: Boolean = false,
        requiredPublication: WorkshopHtmlWorks.GiftRef? = null,
        ownerWriteObserver: ((LuluChatMessage) -> Unit)? = null,
    ) {
        lateinit var appendedConversation: LuluConversation
        synchronized(lock) {
            val current = conversationState.value.firstOrNull { conversation -> conversation.id == conversationId }
                ?: error("会话不存在：$conversationId。请先通过 ensureConversation 建立角色会话。")
            val deletedPrivateRole = current.groupChat == null &&
                MigratedDomainStores.characters.isDeleted(current.characterId)
            val deletedAuthor = message.authorCharacterId?.let(MigratedDomainStores.characters::isDeleted) == true
            check(!deletedPrivateRole && !deletedAuthor) { "此角色已删除" }
            appendedConversation = current
            val state = messageStates.getOrPut(conversationId) { MutableStateFlow(emptyList()) }
            val previousMessages = state.value
            val previousConversations = conversationState.value
            fun persistChat() {
                state.value = previousMessages + message
                val updated = current.copy(
                    lastMessage = message.content,
                    updatedAt = message.createdAt,
                    unreadCount = if (incrementUnread) current.unreadCount + 1 else current.unreadCount,
                )
                conversationState.value = (listOf(updated) + conversationState.value.filterNot { it.id == conversationId })
                    .sortedWith(conversationOrdering())
                try {
                    persistLocked(durable)
                } catch (failure: Throwable) {
                    // A rejected durable write is not a delivered message. Roll back
                    // both projections before any timeline, notification or online side effect.
                    state.value = previousMessages
                    conversationState.value = previousConversations
                    throw failure
                }
            }
            if (requiredPublication == null) persistChat()
            else synchronized(CharacterLifeStore) {
                // Serialize just the native chat write with publication/withdrawal.
                // Release the publication monitor before the timeline or notification
                // paths, which may themselves read/write the same life store.
                val author = requireNotNull(message.authorCharacterId)
                require(WorkshopHtmlWorks.isPublished(CharacterLifeStore.state(author), requiredPublication)) {
                    "此作品或指定版本未发布、已撤下或已替换，未发送卡片"
                }
                persistChat()
            }
            if (message.sender == LuluChatMessage.Sender.System) {
                com.jiacimu.lulu.recalledMessageIdFromReceipt(message.content)?.let { recalled ->
                    if (previousMessages.any { it.id == recalled }) {
                        com.jiacimu.lulu.ChatAutoVoicePlayback.withdraw(listOf(recalled))
                    }
                }
            }
            SharedExperienceTimeline.recordConversationMessage(current, message)
        }
        // Bind only the explicitly observed owner write, after the existing
        // successful append/timeline and before the online worker can be woken.
        // A local diagnostic failure must never change the actual message send.
        if (ownerWriteObserver != null) runCatching { ownerWriteObserver(message) }
        CompanionOnlineStore.onConversationMessage(appendedConversation, message)
    }

    private fun mutateMessagesContaining(
        messageId: String,
        onlyRoom: String? = null,
        transform: (List<LuluChatMessage>) -> List<LuluChatMessage>,
    ): Boolean {
        synchronized(lock) {
            val entry = messageStates.entries.firstOrNull { (id, state) ->
                (onlyRoom == null || onlyRoom == id) && state.value.any { message -> message.id == messageId }
            } ?: return false
            val previousMessages = entry.value.value
            val previousConversations = conversationState.value
            entry.value.value = transform(previousMessages)
            refreshConversationLocked(entry.key)
            try {
                // Editing or deleting an existing message changes the only durable
                // source for later memory/timeline withdrawal. Do not publish the
                // mutation or trigger deletion side effects on a rejected write.
                persistLocked(durable = true)
            } catch (failure: Throwable) {
                entry.value.value = previousMessages
                conversationState.value = previousConversations
                throw failure
            }
            val original = previousMessages.first { it.id == messageId }
            val current = entry.value.value.firstOrNull { it.id == messageId }
            val audio = com.jiacimu.lulu.ChatAutoVoicePlayback
            if (current == null) {
                audio.withdraw(listOf(messageId))
            } else if (original.content != current.content || original.voiceSpeechText != current.voiceSpeechText) {
                if (original.sender == LuluChatMessage.Sender.Character && !messageId.startsWith("voice-")) {
                    audio.withdraw(listOf(messageId))
                    audio.removeGenerated(messageId)
                } else if (current.sender == LuluChatMessage.Sender.System) {
                    com.jiacimu.lulu.recalledMessageIdFromReceipt(current.content)?.let { recalled ->
                        if (entry.value.value.any { it.id == recalled }) audio.withdraw(listOf(recalled))
                    }
                }
            }
            return true
        }
    }

    private fun refreshConversationLocked(conversationId: String) {
        val messages = messageStates[conversationId]?.value.orEmpty()
        conversationState.value = conversationState.value.map { conversation ->
            if (conversation.id == conversationId) {
                conversation.copy(
                    lastMessage = messages.lastOrNull()?.content.orEmpty(),
                    updatedAt = messages.lastOrNull()?.createdAt ?: conversation.updatedAt,
                )
            } else {
                conversation
            }
        }.sortedWith(conversationOrdering())
    }

    private fun persistLocked(
        durable: Boolean = false,
        conversations: List<LuluConversation> = conversationState.value,
        messages: Map<String, List<LuluChatMessage>> = messageStates.mapValues { (_, state) -> state.value },
    ) {
        check(!unreadableChatSnapshot) { "聊天历史无法读取，已保护原始数据，禁止覆盖" }
        if (incrementalStorage) {
            val context = checkNotNull(appContext) { "聊天存储尚未初始化" }
            val storage = checkNotNull(prefs)
            check(storage.getBoolean(ChatRowStorage.MARKER, false)) { "聊天数据库迁移尚未完成" }
            ChatRowStorage.update(context, storage, savedConversations, savedMessages, conversations, messages,
                ::encodeConversation, ::encodeMessage)
            savedConversations = conversations
            savedMessages = messages
            return
        }
        val editor = prefs?.edit()?.putString(
            CHAT_STATE,
            encode(conversations, messages).toString(),
        ) ?: return
        if (durable) check(editor.commit()) { "消息未能保存到手机" } else editor.apply()
    }

    private fun encode(
        conversations: List<LuluConversation>,
        messages: Map<String, List<LuluChatMessage>>,
    ): JSONObject = JSONObject()
        .put(
            "conversations",
            JSONArray().apply {
                conversations.forEach { conversation -> put(encodeConversation(conversation)) }
            },
        )
        .put(
            "messages",
            JSONObject().apply {
                messages.forEach { (conversationId, values) ->
                    put(conversationId, JSONArray().apply { values.forEach { message -> put(encodeMessage(message)) } })
                }
            },
        )

    private fun decode(
        raw: String?,
        prepared: LegacyConversationMigration.PreparedSnapshot? = null,
    ): Pair<List<LuluConversation>, Map<String, List<LuluChatMessage>>> {
        if (raw == null) return emptyList<LuluConversation>() to emptyMap()
        // A present but blank state_v1 is unreadable data, not a fresh install.
        // Route it through the existing decode failure guard so later writes
        // cannot overwrite the only surviving snapshot.
        return runCatching {
            val root = prepared?.takeIf { it.raw == raw }?.root ?: JSONObject(raw)
            require(root.optJSONArray("conversations") != null && root.optJSONObject("messages") != null) {
                "聊天历史结构不完整"
            }
            // Chat history is an authority, not a best-effort import. The shared
            // decodeObjects helper intentionally skips malformed entries, which would
            // silently erase them on the next full state_v1 rewrite.
            fun <T> decodeAll(array: JSONArray, parse: (JSONObject) -> T): List<T> =
                (0 until array.length()).map { index ->
                    parse(array.getJSONObject(index))
                }
            // Preserve authority: missing IDs or ownership cannot be reconstructed.
            // The permissive per-field decoders are retained for non-authoritative
            // imports, but must not fabricate IDs while reading the sole state_v1 copy.
            val conversations = decodeAll(root.getJSONArray("conversations")) { item ->
                require(item.optString("id").isNotBlank()) { "会话缺少原始 ID" }
                // The permissive decoder substitutes now() for a malformed updatedAt.
                // Do not rewrite the sole authoritative snapshot with an invented time.
                require(runCatching { Instant.parse(item.getString("updatedAt")) }.isSuccess) {
                    "会话原始时间无效"
                }
                decodeConversation(item)
            }
            val messagesObject = root.getJSONObject("messages")
            val senders = LuluChatMessage.Sender.entries.mapTo(hashSetOf()) { it.name }
            val statuses = LuluChatMessage.Status.entries.mapTo(hashSetOf()) { it.name }
            val messages = buildMap {
                val keys = messagesObject.keys()
                while (keys.hasNext()) {
                    val conversationId = keys.next()
                    put(conversationId, decodeAll(messagesObject.getJSONArray(conversationId)) { item ->
                        require(item.optString("id").isNotBlank()) { "消息缺少原始 ID" }
                        // A missing/null body is not an intentionally empty message. The
                        // permissive decoder would replace it with "", destroying evidence.
                        require(item.has("content") && !item.isNull("content") && item.opt("content") is String) {
                            "消息原始正文缺失或类型无效"
                        }
                        require(item.optString("conversationId") == conversationId) { "消息归属与会话不一致" }
                        require(item.optString("sender") in senders) {
                            "消息发送者无效"
                        }
                        require(item.optString("status") in statuses) {
                            "消息状态无效"
                        }
                        // The permissive decoder substitutes now() for an invalid time.
                        // Never turn that guess into authoritative persisted history.
                        require(runCatching { Instant.parse(item.getString("createdAt")) }.isSuccess) {
                            "消息原始时间无效"
                        }
                        decodeMessage(item)
                    })
                }
            }
            conversations.sortedByDescending(LuluConversation::updatedAt) to messages
        }.getOrElse {
            unreadableChatSnapshot = true
            emptyList<LuluConversation>() to emptyMap()
        }
    }

    private fun encodeConversation(value: LuluConversation): JSONObject = JSONObject()
        .put("id", value.id)
        .put("characterId", value.characterId)
        .put("title", value.title)
        .put("lastMessage", value.lastMessage)
        .put("updatedAt", value.updatedAt.toString())
        .put("unreadCount", value.unreadCount)
        .put("pinned", value.pinned)
        .put("groupChat", value.groupChat?.let(::encodeGroupChat) ?: JSONObject.NULL)

    private fun decodeConversation(item: JSONObject): LuluConversation {
        val groupChat = item.optJSONObject("groupChat")?.let(::decodeGroupChat)
        val pinned = if (item.has("pinned")) item.optBoolean("pinned") else groupChat?.pinned == true
        return LuluConversation(
            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
            characterId = item.optString("characterId").ifBlank { "lulu" },
            title = item.optString("title").ifBlank { "露露" },
            lastMessage = item.optString("lastMessage"),
            updatedAt = item.optString("updatedAt").toInstantOrNow(),
            unreadCount = item.optInt("unreadCount").coerceAtLeast(0),
            groupChat = groupChat?.copy(pinned = pinned),
            pinned = pinned,
        )
    }

    private fun encodeGroupChat(value: LuluGroupChat): JSONObject = JSONObject()
        .put("name", value.name)
        .put("avatarUri", value.avatarUri.orEmpty())
        .put("announcement", value.announcement)
        .put("userGroupNickname", value.userGroupNickname)
        .put("pinned", value.pinned)
        .put("muted", value.muted)
        .put("showMemberNames", value.showMemberNames)
        .put("allowCharacterConversation", value.allowCharacterConversation)
        .put("maxAutoReplies", value.maxAutoReplies)
        .put("ownerIncluded", value.ownerIncluded)
        .put("creatorCharacterId", value.creatorCharacterId)
        .put(
            "members",
            JSONArray().apply {
                value.members.forEach { member ->
                    put(
                        JSONObject()
                            .put("characterId", member.characterId)
                            .put("groupNickname", member.groupNickname)
                            .put("role", member.role.name),
                    )
                }
            },
        )

    private fun decodeGroupChat(item: JSONObject): LuluGroupChat? = runCatching {
        val members = item.optJSONArray("members").decodeObjects { member ->
            LuluGroupMember(
                characterId = member.optString("characterId"),
                groupNickname = member.optString("groupNickname"),
                role = runCatching { LuluGroupRole.valueOf(member.optString("role")) }.getOrDefault(LuluGroupRole.Member),
            )
        }.filter { it.characterId.isNotBlank() }
        if (members.size < 2) return@runCatching null
        LuluGroupChat(
            name = item.optString("name").ifBlank { "群聊" },
            avatarUri = item.optString("avatarUri").takeIf(String::isNotBlank),
            announcement = item.optString("announcement"),
            userGroupNickname = item.optString("userGroupNickname").ifBlank { "我" },
            members = members,
            pinned = item.optBoolean("pinned"),
            muted = item.optBoolean("muted"),
            showMemberNames = item.optBoolean("showMemberNames", true),
            allowCharacterConversation = item.optBoolean("allowCharacterConversation", true),
            maxAutoReplies = item.optInt("maxAutoReplies", 6).coerceIn(1, 8),
            ownerIncluded = item.optBoolean("ownerIncluded", true),
            creatorCharacterId = item.optString("creatorCharacterId"),
        ).normalized()
    }.getOrNull()

    private fun encodeMessage(value: LuluChatMessage): JSONObject = JSONObject()
        .put("id", value.id)
        .put("conversationId", value.conversationId)
        .put("sender", value.sender.name)
        .put("content", value.content)
        .put("createdAt", value.createdAt.toString())
        .put("status", value.status.name)
        .put("favorite", value.favorite)
        .put("authorCharacterId", value.authorCharacterId ?: JSONObject.NULL)
        .put("replyToMessageId", value.replyToMessageId ?: JSONObject.NULL)
        .put("replyBatchId", value.replyBatchId ?: JSONObject.NULL)
        .put("voiceNote", value.voiceNote)
        .put("voiceSpeechText", value.voiceSpeechText)
        .put("onBehalfByOwner", value.onBehalfByOwner)

    private fun decodeMessage(item: JSONObject): LuluChatMessage = LuluChatMessage(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        conversationId = item.optString("conversationId").ifBlank { "lulu-main" },
        sender = runCatching { LuluChatMessage.Sender.valueOf(item.optString("sender")) }.getOrDefault(LuluChatMessage.Sender.System),
        content = item.optString("content"),
        createdAt = item.optString("createdAt").toInstantOrNow(),
        status = runCatching { LuluChatMessage.Status.valueOf(item.optString("status")) }.getOrDefault(LuluChatMessage.Status.Sent),
        favorite = item.optBoolean("favorite"),
        authorCharacterId = item.nullableString("authorCharacterId"),
        replyToMessageId = item.nullableString("replyToMessageId"),
        replyBatchId = item.nullableString("replyBatchId"),
        voiceNote = item.optBoolean("voiceNote", false),
        voiceSpeechText = item.optString("voiceSpeechText"),
        onBehalfByOwner = item.optBoolean("onBehalfByOwner", false),
    )

    private fun conversationOrdering(): Comparator<LuluConversation> =
        compareByDescending<LuluConversation> { it.pinned }
            .thenByDescending(LuluConversation::updatedAt)

    private companion object {
        const val CHAT_PREFS = "lulu_chat_store"
        const val CHAT_STATE = "state_v1"


    }
}

data class CharacterContactPolicy(
    val enabled: Boolean = true,
    val adaptiveFrequency: Boolean = true,
    val quietHoursEnabled: Boolean = true,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val proactiveCallsEnabled: Boolean = false,
    val callWindowStartHour: Int = 9,
    val callWindowEndHour: Int = 22,
) {
    init {
        require(quietStartHour in 0..23)
        require(quietEndHour in 0..23)
        require(callWindowStartHour in 0..23)
        require(callWindowEndHour in 0..23)
    }
}

data class CharacterSettings(
    val characterId: String,
    val displayName: String,
    val avatarUri: String? = null,
    val persona: String = "",
    val contactPolicy: CharacterContactPolicy = CharacterContactPolicy(),
    val defaultWorldBookIds: Set<String> = emptySet(),
)

class CharacterSettingsStore {
    private val state = MutableStateFlow<Map<String, CharacterSettings>>(emptyMap())
    private var prefs: android.content.SharedPreferences? = null
    private val lock = Any()
    private var application: Context? = null
    private val unconfirmedProfileWrites = mutableSetOf<String>()
    @Volatile private var deletedIds: Set<String> = emptySet()
    val settings: StateFlow<Map<String, CharacterSettings>> = state.asStateFlow()

    fun initialize(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            prefs = context.applicationContext.getSharedPreferences(CHARACTER_PREFS, Context.MODE_PRIVATE)
            application = context.applicationContext
            unconfirmedProfileWrites.clear()
            deletedIds = prefs?.getStringSet(DELETED_CHARACTERS, emptySet()).orEmpty().toSet()
            state.value = decodeSettings(prefs?.getString(CHARACTER_STATE, null)).filterKeys { it !in deletedIds }
        }
    }

    /**
     * Called after the source monitor is released. Only the current, real role
     * may accept data. The source predicate must never take a store monitor.
     */
    internal fun acceptLegacyProfile(
        app: Context,
        fields: LegacyPersonaFields,
        sourceIsCurrent: () -> Boolean,
    ): Set<String>? = synchronized(lock) {
        val storage = prefs ?: return null
        val id = fields.characterId
        if (application !== app || isDeleted(id)) return null
        val person = state.value[id] ?: return null // get(id) invents a placeholder
        val old = runCatching { storage.getString(CHARACTER_STATE, null) }.getOrNull() ?: return null
        val removed = runCatching { storage.getStringSet(DELETED_CHARACTERS, emptySet()) }.getOrNull() ?: return null
        if (id in removed) return null

        // Patch this one real row only; preserve all siblings and unknown legacy properties.
        val records = runCatching { JSONArray(old) }.getOrNull() ?: return null
        val row = (0 until records.length()).asSequence().mapNotNull(records::optJSONObject)
            .singleOrNull { it.opt("characterId") == id } ?: return null
        if ((row.has("persona") && row.opt("persona") !is String) ||
            row.optString("persona") != person.persona) return null
        if (!sourceIsCurrent()) return null
        if (fields.values.isEmpty()) return emptySet()

        val key = fields.receiptKey
        if (storage.contains(key)) {
            if (key in unconfirmedProfileWrites) return null
            val receipt = runCatching { storage.getStringSet(key, null)?.toSet() }.getOrNull() ?: return null
            // A user may since have edited or removed the paragraph. Do not re-add it.
            return fields.confirmed(receipt)
        }
        val text = fields.appendTo(person.persona) ?: return null
        val receipt = fields.hashes.values.toSet()
        val next = if (text == person.persona) old else {
            row.put("persona", text)
            records.toString()
        }
        unconfirmedProfileWrites.add(key)
        val committed = runCatching {
            storage.edit().putString(CHARACTER_STATE, next).putStringSet(key, receipt).commit()
        }.getOrDefault(false)
        if (!committed) {
            // Do not trust the in-process view of a failed disk write. Do not
            // roll back intervening owner edits or a newly recorded deletion.
            runCatching {
                val edit = storage.edit().remove(key)
                if (state.value[id] == person && !isDeleted(id) && storage.getString(CHARACTER_STATE, null) == next)
                    edit.putString(CHARACTER_STATE, old)
                edit.commit()
            }
            return null
        }
        val confirmed = runCatching {
            storage.getString(CHARACTER_STATE, null) == next && storage.getStringSet(key, null) == receipt
        }.getOrDefault(false)
        if (!confirmed || state.value[id] != person || isDeleted(id)) return null
        unconfirmedProfileWrites.remove(key)
        if (text != person.persona) state.value = state.value + (id to person.copy(persona = text))
        fields.values.keys
    }

    fun update(settings: CharacterSettings) {
        require(settings.characterId.isNotBlank()) { "角色 ID 不能为空" }
        synchronized(lock) {
            if (isDeleted(settings.characterId)) return
            state.value = state.value + (settings.characterId to settings)
            persistLocked()
        }
    }

    fun create(displayName: String, persona: String = ""): CharacterSettings {
        val character = CharacterSettings(
            characterId = UUID.randomUUID().toString(),
            displayName = displayName.trim().ifBlank { "未命名角色" },
            persona = persona.trim(),
        )
        update(character)
        return character
    }

    fun delete(characterId: String): Boolean {
        synchronized(lock) {
            if (characterId !in state.value) return false
            state.value = state.value - characterId
            persistLocked()
            return true
        }
    }

    fun isDeleted(characterId: String): Boolean = characterId in deletedIds

    fun canDeleteUserCharacter(characterId: String): Boolean =
        characterId.isNotBlank() && characterId in state.value && !isDeleted(characterId)

    fun deleteUserCharacter(characterId: String): Boolean = synchronized(lock) {
        if (!canDeleteUserCharacter(characterId)) return@synchronized false
        persistPermanentDeletionLocked(characterId)
    }

    // Native-world removal also retires IDs whose role was not created yet.
    internal fun retireNativeCharacter(characterId: String): Boolean = synchronized(lock) {
        if (!characterId.startsWith("resident:") || characterId == "resident:") return@synchronized false
        if (isDeleted(characterId)) return@synchronized true
        persistPermanentDeletionLocked(characterId)
    }

    private fun persistPermanentDeletionLocked(characterId: String): Boolean {
        val next = state.value - characterId
        val removed = deletedIds + characterId
        val storage = prefs ?: return false
        // One durable write before publishing either state. A stale editor or
        // an in-flight callback may not re-create a retired ID.
        val committed = storage.edit()
            .putString(CHARACTER_STATE, encodeSettings(next))
            .putStringSet(DELETED_CHARACTERS, removed)
            .commit()
        if (!committed) {
            // SharedPreferences can update its in-memory snapshot even on
            // failed disk writes. Restore the last accepted values there too.
            storage.edit()
                .putString(CHARACTER_STATE, encodeSettings(state.value))
                .putStringSet(DELETED_CHARACTERS, deletedIds)
                .commit()
            return false
        }
        deletedIds = removed
        state.value = next
        return true
    }

    fun get(characterId: String): CharacterSettings = state.value[characterId] ?: CharacterSettings(characterId, characterId)

    private fun persistLocked() {
        prefs?.edit()?.putString(
            CHARACTER_STATE,
            encodeSettings(state.value),
        )?.apply()
    }

    private fun encodeSettings(snapshot: Map<String, CharacterSettings>): String =
        JSONArray().apply { snapshot.values.forEach { put(encodeCharacter(it)) } }.toString()

    private fun encodeCharacter(value: CharacterSettings): JSONObject = JSONObject()
        .put("characterId", value.characterId)
        .put("displayName", value.displayName)
        .put("avatarUri", value.avatarUri.orEmpty())
        .put("persona", value.persona)
        .put(
            "contactPolicy",
            JSONObject()
                .put("enabled", value.contactPolicy.enabled)
                .put("adaptiveFrequency", value.contactPolicy.adaptiveFrequency)
                .put("quietHoursEnabled", value.contactPolicy.quietHoursEnabled)
                .put("quietStartHour", value.contactPolicy.quietStartHour)
                .put("quietEndHour", value.contactPolicy.quietEndHour)
                .put("proactiveCallsEnabled", value.contactPolicy.proactiveCallsEnabled)
                .put("callWindowStartHour", value.contactPolicy.callWindowStartHour)
                .put("callWindowEndHour", value.contactPolicy.callWindowEndHour),
        )
        .put("defaultWorldBookIds", JSONArray(value.defaultWorldBookIds.toList()))

    private fun decodeSettings(raw: String?): Map<String, CharacterSettings> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val array = JSONArray(raw)
            buildMap {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val characterId = item.optString("characterId")
                    if (characterId.isBlank()) continue
                    val policy = item.optJSONObject("contactPolicy") ?: JSONObject()
                    val worldBooks = buildSet {
                        val ids = item.optJSONArray("defaultWorldBookIds") ?: JSONArray()
                        for (idIndex in 0 until ids.length()) ids.optString(idIndex).takeIf(String::isNotBlank)?.let(::add)
                    }
                    put(
                        characterId,
                        CharacterSettings(
                            characterId = characterId,
                            displayName = item.optString("displayName").ifBlank { characterId },
                            avatarUri = item.optString("avatarUri").takeIf(String::isNotBlank),
                            persona = item.optString("persona"),
                            contactPolicy = CharacterContactPolicy(
                                enabled = policy.optBoolean("enabled", true),
                                adaptiveFrequency = policy.optBoolean("adaptiveFrequency", true),
                                quietHoursEnabled = policy.optBoolean("quietHoursEnabled", true),
                                quietStartHour = policy.optInt("quietStartHour", 23).coerceIn(0, 23),
                                quietEndHour = policy.optInt("quietEndHour", 7).coerceIn(0, 23),
                                proactiveCallsEnabled = policy.optBoolean("proactiveCallsEnabled", false),
                                callWindowStartHour = policy.optInt("callWindowStartHour", 9).coerceIn(0, 23),
                                callWindowEndHour = policy.optInt("callWindowEndHour", 22).coerceIn(0, 23),
                            ),
                            defaultWorldBookIds = worldBooks,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    private companion object {
        const val CHARACTER_PREFS = "lulu_character_store"
        const val CHARACTER_STATE = "state_v1"
        const val DELETED_CHARACTERS = "deleted_user_character_ids_v1"


    }
}

data class CharacterWorldBookRule(
    val worldBookId: String,
    val characterId: String,
    val enabled: Boolean,
)

class CharacterWorldBookRuleStore {
    private val state = MutableStateFlow<List<CharacterWorldBookRule>>(emptyList())
    val rules: StateFlow<List<CharacterWorldBookRule>> = state.asStateFlow()

    fun setEnabled(worldBookId: String, characterId: String, enabled: Boolean) {
        state.update { rules ->
            rules.filterNot { rule -> rule.worldBookId == worldBookId && rule.characterId == characterId } +
                CharacterWorldBookRule(worldBookId, characterId, enabled)
        }
    }

    fun isEnabled(worldBookId: String, characterId: String, globalEnabled: Boolean): Boolean {
        val override = state.value.lastOrNull { rule -> rule.worldBookId == worldBookId && rule.characterId == characterId }
        return override?.enabled ?: globalEnabled
    }
}

object MigratedDomainStores {
    val chat = InMemoryLuluChatStore(incrementalStorage = true)
    val characters = CharacterSettingsStore()
    val worldBookRules = CharacterWorldBookRuleStore()

    fun initialize(context: Context) = initialize(context, null)

    internal fun initialize(context: Context, prepared: LegacyConversationMigration.PreparedSnapshot?) {
        chat.initialize(context, prepared)
        characters.initialize(context)
        chat.migrateUserFavorites()
        ReadingReflectionStore.resumeWithdrawals()
    }
}

private fun <T> JSONArray?.decodeObjects(transform: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList {
        for (index in 0 until length()) {
            val item = optJSONObject(index) ?: continue
            runCatching { transform(item) }.getOrNull()?.let(::add)
        }
    }
}

private fun JSONObject.nullableString(key: String): String? =
    takeUnless { json -> json.isNull(key) }?.optString(key)?.takeIf(String::isNotBlank)

private fun String.toInstantOrNow(): Instant = runCatching { Instant.parse(this) }.getOrDefault(Instant.now())
