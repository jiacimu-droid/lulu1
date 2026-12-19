package com.jiacimu.lulu.data

import com.jiacimu.lulu.study.ReadingReflectionStore
import com.jiacimu.lulu.study.ReadingWithdrawal

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.qqForwardContextText
import com.jiacimu.lulu.recalledMessageIds
import com.jiacimu.lulu.recalledMessageIdFromReceipt
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

data class SharedTimelineEvent(
    val id: String,
    val characterId: String,
    val channel: String,
    val speaker: String,
    val content: String,
    val occurredAt: Instant,
    val sessionId: String = "",
    val source: String = "legacy",
    val evidenceKind: EventEvidenceKind = EventEvidenceKind.Legacy,
    val taskId: String = "",
    val revision: Long = 1,
)

/** Durable, raw, chronological record shared by every companion feature. */
object SharedExperienceTimeline {
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions: kotlinx.coroutines.flow.StateFlow<Long> = changes
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var helper: TimelineDatabase? = null
    internal fun isInitialized(): Boolean = helper != null

    // Includes existing health-sleep-* rows written as Legacy by older APKs.
    // Match the producer's reserved identity, never message text or keywords.
    private const val HEALTH_PREFIX = "health-sleep-"
    private fun healthAllowed(role: String) =
        helper?.let { RoleDeviceGrants.allowed(it.app, role, RoleDeviceGrants.HEALTH) } == true

    private fun List<SharedTimelineEvent>.visibleHealth(role: String): List<SharedTimelineEvent> =
        if (none { it.id.startsWith(HEALTH_PREFIX) } || healthAllowed(role)) this
        else filterNot { it.id.startsWith(HEALTH_PREFIX) }

    @Synchronized
    fun initialize(context: Context) {
        if (helper != null) return
        val application = context.applicationContext
        helper = TimelineDatabase(application)
        helper?.writableDatabase
        CharacterRelationshipPreferences.invalidate()
        MemoryExtractionJobStore.initialize(application)
        CharacterLifeFollowThroughStore.initialize(application)
        DigitalWorldResidentEpisodeStore.initialize(application)
        CharacterLearningLedger.initialize(application)
        CharacterLearningAgenda.initialize(application)
        com.jiacimu.lulu.study.ReadingReflectionStore.initialize(application)
    }

    // Chat writes already own C before they enter this monitor T. A timeline edit
    // may invalidate a reading under R, but must never then synchronously enter C.
    // Include recursive receipt withdrawal, bulk deletes and guarded commits.
    private var mutationDepth = 0
    private var readingWithdrawals: MutableList<ReadingWithdrawal>? = null

    private inline fun <A> mutate(block: () -> A): A {
        var after: List<ReadingWithdrawal>? = null
        try {
            return synchronized(this) {
                mutationDepth++
                try { block() } finally {
                    if (--mutationDepth == 0) {
                        after = readingWithdrawals
                        readingWithdrawals = null
                    }
                }
            }
        } finally {
            after?.let { ReadingReflectionStore.finishWithdrawals(it) }
        }
    }

    private fun withdrawReading(id: String) {
        val work = ReadingReflectionStore.invalidateForTimeline(id) ?: return
        (readingWithdrawals ?: mutableListOf<ReadingWithdrawal>().also { readingWithdrawals = it }).add(work)
    }

    suspend fun backfillChatHistoryCooperatively(context: Context) {
        MigratedDomainStores.chat.conversations.value.forEach { conversation ->
            val messages = MigratedDomainStores.chat.messages(conversation.id).value
            for (batch in messages.asSequence().chunked(120)) {
                // Never run a lifetime repair ahead of a live reply. Do not
                // drop old source records; resume from this batch when idle.
                while (ChatGenerationActivity.activities.value.isNotEmpty() ||
                    OnlineChatBatchStore.pendingChats(context).isNotEmpty()) {
                    kotlinx.coroutines.delay(500L)
                }
                kotlinx.coroutines.delay(25L)
                // Query existing canonical events in bounded batches. Missing,
                // changed or legacy rows still go through the original repair
                // path, including ownership, birth and withdrawal checks.
                val group = conversation.groupChat
                val owners = if (group == null) batch.map {
                    it.authorCharacterId ?: conversation.characterId
                }.distinct() else group.members.map(LuluGroupMember::characterId).distinct()
                val existing = owners.associateWith { owner ->
                    val ids = if (group == null) batch.filter {
                        (it.authorCharacterId ?: conversation.characterId) == owner
                    }.map { it.id } else batch.map { "${it.id}:group:$owner" }
                    eventsByIds(owner, ids).associateBy { it.id }
                }
                for (message in batch) {
                    if (message.sender == LuluChatMessage.Sender.System &&
                        (message.content.startsWith("[共同活动]") ||
                            message.content.startsWith("[群聊通知]"))) continue
                    if (!message.onBehalfByOwner && message.sender == LuluChatMessage.Sender.Character &&
                        message.id.startsWith("voice-sleep-")) continue
                    val expectedOwners = if (group == null)
                        listOf(message.authorCharacterId ?: conversation.characterId) else owners
                    val content = qqForwardContextText(message.content).trim()
                    val unchanged = expectedOwners.all { owner ->
                        val id = if (group == null) message.id else "${message.id}:group:$owner"
                        val prior = existing[owner]?.get(id)
                        prior != null && isCompleteChatBackfill(prior, message, content)
                    }
                    if (!unchanged) MigratedDomainStores.chat.repairTimelineIfCurrent(conversation, message)
                }
            }
        }
    }

    internal fun isCompleteChatBackfill(
        prior: SharedTimelineEvent,
        message: LuluChatMessage,
        readableContent: String,
    ): Boolean = prior.content == readableContent &&
        prior.occurredAt.toEpochMilli() == message.createdAt.toEpochMilli() &&
        prior.sessionId.isNotBlank() && prior.evidenceKind != EventEvidenceKind.Legacy

    fun recordConversationMessage(
        conversation: LuluConversation,
        message: LuluChatMessage,
        triggerExtraction: Boolean = true,
    ) {
        if (message.sender == LuluChatMessage.Sender.System &&
            (message.content.startsWith("[共同活动]") ||
                message.content.startsWith("[群聊通知]"))) return
        val group = conversation.groupChat
        if (group == null) {
            if (message.sender == LuluChatMessage.Sender.System) {
                recalledMessageIdFromReceipt(message.content)?.let { card ->
                    val original = MigratedDomainStores.chat.recordedMessage(conversation.id, card)
                    if (original?.sender == LuluChatMessage.Sender.Character &&
                        WorkshopHtmlWorks.giftRef(original.content) != null) {
                        // Serialize withdrawal with settlement. The chat write may have
                        // happened between its last card read and the task CAS.
                        mutate {
                            CommitmentTaskStore.invalidateCompletionEvidence(card, conversation.id, conversation.characterId)
                        }
                    }
                }
            }
            recordChatMessage(
                characterId = message.authorCharacterId ?: conversation.characterId,
                conversationId = conversation.id,
                message = message,
                triggerExtraction = triggerExtraction,
            )
            return
        }
        if (message.sender == LuluChatMessage.Sender.System) {
            recalledMessageIdFromReceipt(message.content)?.let { bubbleId ->
                invalidateRecalledGroupMemory(conversation.id, bubbleId)
            }
        }
        val speaker = when (message.sender) {
            LuluChatMessage.Sender.User -> group.userGroupNickname
            LuluChatMessage.Sender.Character -> {
                val authorId = message.authorCharacterId ?: conversation.characterId
                group.members.firstOrNull { it.characterId == authorId }
                    ?.groupNickname
                    ?.takeIf(String::isNotBlank)
                    ?: MigratedDomainStores.characters.get(authorId).displayName
            }
            LuluChatMessage.Sender.System -> "系统"
        }
        group.members.map(LuluGroupMember::characterId).distinct().forEach { memberId ->
            recordChatMessage(
                characterId = memberId,
                conversationId = conversation.id,
                message = message.copy(id = "${message.id}:group:$memberId"),
                channelOverride = "群聊·${group.name}",
                speakerOverride = speaker,
                triggerExtraction = triggerExtraction,
            )
        }
    }

    /** A group recall hides role-scoped projections without deleting the raw
     * original. Find the actual witnesses at delivery, not today's members. */
    @Synchronized
    private fun invalidateRecalledGroupMemory(conversationId: String, bubbleId: String) {
        val database = helper?.readableDatabase ?: return
        val prefix = "$bubbleId:group:"
        val ids = database.query("timeline_events", arrayOf("id", "character_id"),
            "session_id = ? AND id >= ? AND id < ? AND (evidence_kind = ? OR source = ?)",
            arrayOf(conversationId, prefix, prefix + "\uFFFF",
                EventEvidenceKind.CharacterStatement.name, "owner-on-behalf"),
            null, null, null).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    if (id == prefix + cursor.getString(1)) add(id)
                }
            }
        }
        LuluRepositories.memory.invalidateDerivedFromEvents(ids)
    }

    fun recordChatMessage(
        characterId: String,
        conversationId: String,
        message: LuluChatMessage,
        channelOverride: String? = null,
        speakerOverride: String? = null,
        triggerExtraction: Boolean = true,
    ) {
        val channel = channelOverride ?: "私聊"
        val speaker = speakerOverride ?: when (message.sender) {
            LuluChatMessage.Sender.User -> UserProfileContext.displayLabel()
            LuluChatMessage.Sender.Character -> "角色"
            LuluChatMessage.Sender.System -> "系统"
        }
        // The phone's durable conversation keeps each actually delivered bedtime
        // narration for subtitles/replay. These long guided stories and body scans
        // are NOT lived events for the character's shared autobiographical
        // timeline. The call's genuine sleep-mode start/end, user replies,
        // delivery receipts and any real tools retain their separate evidence.
        // Do not mistake an owner-authored message for generated narration.
        if (!message.onBehalfByOwner &&
            message.sender == LuluChatMessage.Sender.Character &&
            message.id.startsWith("voice-sleep-")) return
        val readableContent = qqForwardContextText(message.content)
        val shouldExtract = triggerExtraction && !message.onBehalfByOwner
        val attributedSpeaker = if (message.onBehalfByOwner) "主人（代$speaker）" else speaker
        record(message.id, characterId, channel, attributedSpeaker, readableContent,
            message.createdAt, shouldExtract,
            sessionId = conversationId,
            source = if (message.onBehalfByOwner) "owner-on-behalf" else "message",
            evidenceKind = when {
                message.onBehalfByOwner -> EventEvidenceKind.Observation
                message.sender == LuluChatMessage.Sender.User -> EventEvidenceKind.UserStatement
                message.sender == LuluChatMessage.Sender.Character -> EventEvidenceKind.CharacterStatement
                else -> EventEvidenceKind.Observation
            })
    }

    /** One explicit, editable user evaluation per actual private character reply.
     * Uses the original timeline, never sends a fake chat bubble or requests a new model call. */
    fun recordPersonaFeedback(characterId: String, messageId: String, liked: Boolean, comment: String,
        expectedReply: String? = null,
    ): Boolean = mutate {
        val original = eventsByIds(characterId, listOf(messageId)).singleOrNull() ?: return false
        if (original.evidenceKind != EventEvidenceKind.CharacterStatement || original.channel != "私聊") return false
        if (expectedReply != null && original.content != expectedReply.trim()) return false
        val id = "persona-feedback:$messageId:${original.revision}"
        val text = "用户评价角色回复：" + (if (liked) "点赞" else "点踩") +
            "\n原回复：" + original.content.take(150) +
            "\n用户评价：" + comment.trim().take(500)
        if (eventsByIds(characterId, listOf(id)).singleOrNull()?.content == text.trim()) return true
        record(id, characterId, "人格反馈", "用户", text, triggerExtraction = false,
            source = "persona-feedback", evidenceKind = EventEvidenceKind.UserStatement)
        val saved = eventsByIds(characterId, listOf(id)).singleOrNull()?.content == text.trim()
        if (saved) CharacterDevelopmentRuntime.request(characterId)
        return saved
    }

    fun record(
        eventId: String,
        characterId: String,
        channel: String,
        speaker: String,
        content: String,
        occurredAt: Instant = Instant.now(),
        triggerExtraction: Boolean = true,
        sessionId: String = "",
        source: String = "legacy",
        evidenceKind: EventEvidenceKind = EventEvidenceKind.Legacy,
        taskId: String = "",
        expectedRevision: Long? = null,
    ): Unit = mutate {
        val clean = content.trim()
        val database = helper?.writableDatabase ?: return
        if (eventId.isBlank() || characterId.isBlank() || clean.isBlank()) return
        if (!DigitalLifeProfileStore.allowsTimestamp(characterId, occurredAt)) return
        if (eventId.startsWith("game-reply-")) return
        if (eventId.startsWith(HEALTH_PREFIX) && !healthAllowed(characterId)) return
        val deleted = database.query(
            "deleted_timeline_events",
            arrayOf("event_id"),
            "event_id = ?",
            arrayOf(eventId),
            null,
            null,
            null,
            "1",
        ).use { it.moveToFirst() }
        if (deleted) return
        val previous = eventsByIds(characterId, listOf(eventId)).firstOrNull()
        // An event ID belongs to one character. Reject accidental cross-role reassignment.
        val owner = database.query("timeline_events", arrayOf("character_id"), "id = ?",
            arrayOf(eventId), null, null, null, "1").use { if (it.moveToFirst()) it.getString(0) else null }
        if (owner != null && owner != characterId) return
        if (expectedRevision != null && (previous?.revision ?: 0) != expectedRevision) return
        val album = source in SharedGameOutcome.sources || SharedGameOutcome.isAlbumId(eventId)
        // Only the album adapter's create-if-absent call can originate a new receipt.
        // Ordinary edits still invalidate all existing projections below.
        if (album && previous == null && (triggerExtraction || expectedRevision != 0L ||
                !SharedGameOutcome.valid(SharedTimelineEvent(eventId, characterId, channel, speaker,
                    clean, occurredAt, sessionId, source, evidenceKind, taskId)))) return
        // Backfill and scene aliases must never rewrite a canonical event or queue extraction again.
        if (previous != null && previous.content == clean && previous.occurredAt.toEpochMilli() == occurredAt.toEpochMilli()) {
            val metadata = ContentValues()
            if (previous.sessionId.isBlank() && sessionId.isNotBlank()) metadata.put("session_id", sessionId)
            // The task association can arrive after the canonical message.
            // Enrich only an empty link; a replay cannot silently reassign it
            // or manufacture a new content revision/extraction.
            if (previous.taskId.isBlank() && taskId.isNotBlank()) metadata.put("task_id", taskId)
            if (previous.evidenceKind == EventEvidenceKind.Legacy && evidenceKind != EventEvidenceKind.Legacy) {
                metadata.put("evidence_kind", evidenceKind.name)
                metadata.put("source", source)
            }
            if (previous.channel == "私聊" && channel.contains("电话")) metadata.put("channel", channel)
            if (metadata.size() > 0) {
                database.update("timeline_events", metadata, "id = ? AND character_id = ?", arrayOf(eventId, characterId))
                CharacterRelationshipPreferences.invalidate()
                changes.value += 1
            }
            return
        }
        val values = ContentValues().apply {
            put("id", eventId)
            put("character_id", characterId)
            put("channel", channel.trim().ifBlank { "共同经历" })
            put("speaker", speaker.trim().ifBlank { "事件" })
            put("content", clean)
            put("occurred_at", occurredAt.toEpochMilli())
            put("session_id", sessionId.ifBlank { previous?.sessionId.orEmpty() })
            put("source", if (source == "legacy") previous?.source ?: source else source)
            put("evidence_kind", if (evidenceKind == EventEvidenceKind.Legacy) previous?.evidenceKind?.name ?: evidenceKind.name else evidenceKind.name)
            put("task_id", taskId.ifBlank { previous?.taskId.orEmpty() })
            put("revision", (previous?.revision ?: 0) + 1)
        }
        if (eventId.startsWith(HEALTH_PREFIX)) {
            val app = helper?.app ?: return
            val written = RoleDeviceGrants.publishHealth(app, characterId) {
                database.insertWithOnConflict("timeline_events", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
            }
            if (!written) return
        } else database.insertWithOnConflict("timeline_events", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        changes.value += 1
        if (evidenceKind == EventEvidenceKind.UserStatement || previous?.isUserMemoryStatement() == true ||
            evidenceKind == EventEvidenceKind.Legacy) CharacterRelationshipPreferences.invalidate()
        // This is the single canonical gate from REAL timeline events to
        // the role's possible future sharing and curiosity. Chat claims,
        // fictional stories, and mere model intentions never enter this queue.
        val verifiedLifeEvent = source in setOf("xiaohongshu-webview", "xiaohongshu-mcp") ||
            CharacterPerceptionContext.personalOutcome(source, clean) != null ||
            source == "digital-world" ||
            source.startsWith("reading:") ||
            (channel.startsWith("独自") && source !in setOf("legacy", "message")) ||
            (channel.startsWith("数字世界") && source !in setOf("legacy", "message"))
        // Ordinary native actions/explicit observations are real life even when
        // their adapter deliberately disables extra paid extraction. They join
        // the same opportunity queue passively, for the next existing decision.
        val nativeEverydayLife = (album && previous == null) || channel == "数字世界" && (
            (source == "legacy" && evidenceKind == EventEvidenceKind.Legacy && eventId.startsWith("world-fact-")) ||
            (source == "digital-world" && evidenceKind == EventEvidenceKind.Observation && eventId.startsWith("world-observe-")))
        val nativeOutcome = CharacterPerceptionContext.outcomeEvidenceId(source, clean).orEmpty()
        // A tool envelope for an already registered native experience is not a second life event.
        val representedByNative = (nativeOutcome.startsWith("world-fact-") || nativeOutcome.startsWith("world-observe-")) &&
            CharacterLifeFollowThroughStore.hasOpenOpportunity(characterId, nativeOutcome)
        val offerLife = !representedByNative && (nativeEverydayLife || !album && triggerExtraction && verifiedLifeEvent) &&
            evidenceKind !in setOf(EventEvidenceKind.CharacterStatement, EventEvidenceKind.UserStatement, EventEvidenceKind.Inference)
        if (previous == null && offerLife) {
            CharacterLifeFollowThroughStore.register(
                characterId, eventId, channel, CharacterPerceptionContext.personalOutcome(source, clean) ?: clean, occurredAt,
                sourceEvidenceId = nativeOutcome, requestReview = triggerExtraction && !nativeEverydayLife,
            )
        }
        if (previous != null) {
            withdrawDependentPersonalReceipts(eventId)
            // An edit re-offers the event: drop the old revision's seen checkpoint,
            // otherwise the previous revision's claim keeps the new revision hidden.
            PerceptionStimulusLedger.invalidate(eventId)
            CharacterDevelopmentStore.invalidateEvidence(characterId, eventId)
            CharacterLearningLedger.invalidateEvidence(eventId)
            CharacterLearningAgenda.invalidateEvidence(eventId)
            withdrawReading(eventId)
            CharacterLifeStore.invalidateReceipt(eventId)
            CharacterInnerLifeStore.invalidateEvidence(eventId, preserveHistoricalChoices = true)
            CommitmentTaskStore.invalidateCompletionEvidence(eventId)
            // Recreate an opportunity only from the freshly edited factual event.
            if (offerLife) {
                CharacterLifeFollowThroughStore.register(
                    characterId, eventId, channel, CharacterPerceptionContext.personalOutcome(source, clean) ?: clean, occurredAt,
                    sourceEvidenceId = nativeOutcome, requestReview = triggerExtraction && !nativeEverydayLife,
                )
            }
            LuluRepositories.lexicon.invalidateSource(eventId)
            LuluRepositories.memory.invalidateDerivedFromEvent(eventId)
        }
        // Preserve the original or edited album in the archive, but an edit
        // cannot become owner feedback, schedule extraction or spawn a model turn.
        if (album) return
        // One authoritative gate for later USER relationship feedback, whether
        // it arrived in private chat, a voice call or a digital-world meeting.
        // This never treats the character's apology or a tool receipt as forgiveness.
        // Backfilled older statements cannot settle a newer repair goal.
        if (evidenceKind == EventEvidenceKind.UserStatement &&
            RelationshipRepairContinuity.userExplicitlySettled(clean) &&
            (channel == "私聊" || channel.contains("电话") || channel.contains("见面"))) {
            CharacterLifeStore.observeUserGoalEvidence(characterId, eventId, clean, occurredAt)
        }
        if (triggerExtraction && SharedTimelineEvent(eventId, characterId, channel, speaker, clean, occurredAt,
                sessionId, source, evidenceKind).supportsDevelopmentReflection()) {
            CharacterDevelopmentRuntime.request(characterId)
        }
        if (triggerExtraction) {
            ChatMemoryAutomation.request(characterId, eventId)
        }
    }

    fun all(characterId: String): List<SharedTimelineEvent> =
        query(characterId, null).sortedBy(SharedTimelineEvent::occurredAt)

    /** Birth estimation uses ledger time, not transient role permissions. */
    internal fun earliestRecordedAt(characterId: String): Instant? {
        val database = helper?.readableDatabase ?: return null
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = if (birth == null) "character_id = ?" else "character_id = ? AND occurred_at >= ?"
        val args = if (birth == null) arrayOf(characterId) else arrayOf(characterId, birth.toEpochMilli().toString())
        return database.query("timeline_events", arrayOf("occurred_at"), selection, args,
            null, null, "occurred_at ASC", "1").use {
            if (it.moveToFirst()) Instant.ofEpochMilli(it.getLong(0)) else null
        }
    }

    /** Exact existing IDs for execution attribution; no historical bodies or sorting. */
    internal fun eventIdSnapshot(characterId: String): Set<String> {
        val db = helper?.readableDatabase ?: return emptySet()
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = if (birth == null) "character_id = ?" else "character_id = ? AND occurred_at >= ?"
        val args = if (birth == null) arrayOf(characterId)
            else arrayOf(characterId, birth.toEpochMilli().toString())
        return db.query("timeline_events", arrayOf("id"), selection, args,
            null, null, null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }

    internal data class PerceptionKey(val id: String, val occurredAt: Instant, val revision: Long)

    /** Read only checkpoint keys, not old photo/receipt/conversation payloads. */
    internal fun perceptionKeyPage(
        characterId: String, now: Instant, after: PerceptionKey? = null, limit: Int = 192,
        sources: Set<String> = emptySet(), newestFirst: Boolean = false,
        perceptibleOnly: Boolean = false,
    ): List<PerceptionKey> {
        if (characterId.isBlank()) return emptyList()
        val db = helper?.readableDatabase ?: return emptyList()
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = buildList {
            add("character_id = ?")
            add("occurred_at <= ?")
            if (perceptibleOnly && sources.isEmpty()) {
                add(
                    "((evidence_kind = ? AND (" +
                        "source IN (${PERCEPTIBLE_OBSERVATION_SOURCES.joinToString(",") { "?" }}) " +
                        "OR (source = ? AND occurred_at >= ?) " +
                        "OR (source IN (?, ?) AND occurred_at >= ?) " +
                        "OR source LIKE 'reading:%' " +
                        "OR channel LIKE '数字世界事件%')) " +
                        "OR (evidence_kind = ? AND source IN (?, ?, ?)))",
                )
            } else {
                add("evidence_kind IN (?, ?)")
                if (sources.isNotEmpty()) add("source IN (${sources.joinToString(",") { "?" }})")
            }
            if (birth != null) add("occurred_at >= ?")
            // Make the lower bound explicit so each page seeks into the time index.
            // The ID still breaks ties between events with the same millisecond.
            if (after != null) {
                val cmp = if (newestFirst) "<" else ">"
                add("occurred_at ${cmp}= ? AND (occurred_at $cmp ? OR id $cmp ?)")
            }
        }.joinToString(" AND ")
        val args = buildList {
            add(characterId)
            add(now.toEpochMilli().toString())
            if (perceptibleOnly && sources.isEmpty()) {
                add(EventEvidenceKind.Observation.name)
                addAll(PERCEPTIBLE_OBSERVATION_SOURCES)
                add(HomeLocationAwareness.SOURCE)
                add(now.minusSeconds(2 * 3600L).toEpochMilli().toString())
                add("study-watch")
                add(com.jiacimu.lulu.LuluCameraLook.SOURCE)
                add(now.minusSeconds(90L).toEpochMilli().toString())
                add(EventEvidenceKind.ToolResult.name)
                add("tool-router")
                add("meeting")
                add("solo-game")
            } else {
                add(EventEvidenceKind.Observation.name)
                add(EventEvidenceKind.ToolResult.name)
                addAll(sources)
            }
            if (birth != null) add(birth.toEpochMilli().toString())
            if (after != null) {
                add(after.occurredAt.toEpochMilli().toString())
                add(after.occurredAt.toEpochMilli().toString())
                add(after.id)
            }
        }.toTypedArray()
        return db.query("timeline_events", arrayOf("id", "occurred_at", "revision"),
            selection, args, null, null,
            if (newestFirst) "occurred_at DESC, id DESC" else "occurred_at ASC, id ASC",
            limit.coerceIn(1, 256).toString()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(PerceptionKey(cursor.getString(0),
                    Instant.ofEpochMilli(cursor.getLong(1)), cursor.getLong(2)))
            }
        }
    }

    private val PERCEPTIBLE_OBSERVATION_SOURCES = listOf(
        "digital-world", "digital-environment", "meeting",
        InteractionSignalBridge.SOURCE, "xiaohongshu-webview", "xiaohongshu-mcp",
        "group-membership", "phone:friend",
        "game-invitation-accepted", "game-party-joined",
        "game-party-started", "game-party-left",
        "game-match-result", "duel-game", "duel-invite",
        "character-message", "owner-on-behalf",
    ) + SharedGameOutcome.sources

    internal fun recentRoleLife(characterId: String, limit: Int = 5): List<SharedTimelineEvent> =
        query(characterId, limit, channelPrefixes = listOf("数字世界", "独自阅读", "独自游戏", "现实世界窗口"))
            .asReversed()

    /** Same visible raw recall candidate order as all()/eventsInRange(), but
     * don't decode routine perception receipt bodies just to discard them.
     * The canonical ledger and all its other consumers stay unchanged. */
    internal fun rawRecallEvents(characterId: String, range: Pair<Instant, Instant>?): List<SharedTimelineEvent> =
        if (characterId.isBlank() || (range != null && !range.first.isBefore(range.second))) emptyList()
        else query(characterId, null, after = range?.first, until = range?.second?.minusMillis(1),
            excludeRoutineRecall = true).sortedBy(SharedTimelineEvent::occurredAt)

    /** Indexed day/week lookup without loading the character's entire life. */
    fun eventsInRange(characterId: String, from: Instant, untilExclusive: Instant): List<SharedTimelineEvent> =
        if (characterId.isBlank() || !from.isBefore(untilExclusive)) emptyList()
        else query(characterId, null, after = from, until = untilExclusive.minusMillis(1))
            .sortedBy(SharedTimelineEvent::occurredAt)

    /** Descending, bounded receipts for experience conditions. The extra row detects truncation. */
    internal fun recentExperienceReceiptEvents(characterId: String, from: Instant, through: Instant,
        limit: Int): List<SharedTimelineEvent> =
        if (characterId.isBlank() || from.isAfter(through) || limit <= 0) emptyList()
        else query(characterId, limit, after = from, until = through,
            sources = CharacterExperienceLearning.receiptSources)

    /** A recall receipt changes evidence visibility, not the raw ledger. Read
     * each relevant room once from the existing immutable chat snapshot. */
    internal fun withoutRecalledGroupSpeech(events: List<SharedTimelineEvent>): List<SharedTimelineEvent> {
        val recallsByRoom = mutableMapOf<String, Set<String>>()
        return events.filterNot { event ->
            val suffix = ":group:${event.characterId}"
            event.channel.startsWith("群聊·") && event.id.endsWith(suffix) &&
                (event.evidenceKind == EventEvidenceKind.CharacterStatement || event.source == "owner-on-behalf") &&
                event.id.removeSuffix(suffix) in recallsByRoom.getOrPut(event.sessionId) {
                    recalledMessageIds(MigratedDomainStores.chat.recordedMessages(event.sessionId))
                }
        }
    }

    /** A stable decision's rejected action must not become newly executable on replay.
     * A withdrawn rejection still happened: deleting its visible evidence is not
     * permission to revive the old choice. This is a read-only lookup against
     * the canonical event ledger and its existing deletion tombstones. */
    internal fun hasRecordedOrWithdrawnEvent(eventId: String): Boolean {
        if (eventId.isBlank()) return false
        val database = helper?.readableDatabase ?: return false
        val args = arrayOf(eventId)
        return database.query("timeline_events", arrayOf("id"), "id = ?",
            args, null, null, null, "1").use { it.moveToFirst() } ||
            database.query("deleted_timeline_events", arrayOf("event_id"), "event_id = ?",
                args, null, null, null, "1").use { it.moveToFirst() }
    }

    /** Tombstones are the durable record of a user's already-completed delete.
     * Used to reconcile old heart-voice snapshots on app restart, even when
     * the raw timeline row was removed by an older APK version. */
    internal fun isDeletedEvent(eventId: String): Boolean {
        if (eventId.isBlank()) return false
        val db = helper?.readableDatabase ?: return false
        return db.query("deleted_timeline_events", arrayOf("event_id"), "event_id = ?",
            arrayOf(eventId), null, null, null, "1").use { it.moveToFirst() }
    }

    /** Raw prefix lookup shared by history and deletion. This must not use SQL LIKE:
     * imported stable IDs can contain '%'/'_' and LIKE also folds ASCII case.
     * Read raw IDs, not profile-filtered events: deletion must include hidden history. */
    private fun rawEventIdsByPrefix(characterId: String, prefix: String): List<String> {
        if (characterId.isBlank() || prefix.isBlank()) return emptyList()
        val database = helper?.readableDatabase ?: return emptyList()
        // Stable evidence IDs are ASCII. The primary-key range treats '_' and
        // '%' literally, unlike an unescaped SQL LIKE wildcard.
        return database.query("timeline_events", arrayOf("id"),
            "character_id = ? AND id >= ? AND id < ?",
            arrayOf(characterId, prefix, prefix + "\uFFFF"),
            null, null, "id ASC").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    if (id.startsWith(prefix)) add(id)
                }
            }
        }
    }

    /** Read the durable children of one stable evidence ID without scanning
     * years of unrelated timeline pages. The original role/profile visibility
     * rules remain enforced by eventsByIds. */
    internal fun eventsByIdPrefix(characterId: String, prefix: String): List<SharedTimelineEvent> =
        eventsByIds(characterId, rawEventIdsByPrefix(characterId, prefix))

    internal fun witnessedGroupMessageIds(
        viewerId: String, conversationId: String, messageIds: Collection<String>,
        originalOnly: Boolean = false,
    ): Set<String> {
        val suffix = ":group:$viewerId"
        // A witness row survives recall for audit. It cannot authorize
        // replay in the group directory, tool targets or unread context.
        val events = eventsByIds(viewerId, messageIds.map { it + suffix })
        return withoutRecalledGroupSpeech(events).asSequence()
            .filter { it.sessionId == conversationId && it.source in setOf("message", "owner-on-behalf") }
            .filter { !originalOnly || it.revision == 1L }
            .mapTo(hashSetOf()) { it.id.removeSuffix(suffix) }
    }

    fun eventsByIds(characterId: String, eventIds: Collection<String>): List<SharedTimelineEvent> {
        val ids = if (eventIds.none { it.trim().startsWith(HEALTH_PREFIX) } || healthAllowed(characterId))
            eventIds else eventIds.filterNot { it.trim().startsWith(HEALTH_PREFIX) }
        return canonicalEventsByIds(characterId, ids).visibleHealth(characterId)
    }

    /** Visibility is not deletion. Maintenance may compare source versions, but
     * never expose the text of a hidden event to a role. */
    internal fun revisionsForReconciliation(characterId: String, ids: Collection<String>): Map<String, Long> =
        withoutRecalledGroupSpeech(canonicalEventsByIds(characterId, ids)).associate { it.id to it.revision }

    private fun canonicalEventsByIds(characterId: String, eventIds: Collection<String>): List<SharedTimelineEvent> {
        val ids = eventIds.map(String::trim).filter(String::isNotBlank).distinct()
        if (ids.size > 120) return ids.chunked(120).flatMap { canonicalEventsByIds(characterId, it) }
            .sortedBy(SharedTimelineEvent::occurredAt)
        val database = helper?.readableDatabase ?: return emptyList()
        if (characterId.isBlank() || ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        val args = arrayOf(characterId, *ids.toTypedArray())
        return database.query(
            "timeline_events",
            EVENT_COLUMNS,
            "character_id = ? AND id IN ($placeholders)",
            args,
            null,
            null,
            "occurred_at ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val event = SharedTimelineEvent(
                        id = cursor.getString(0),
                        characterId = cursor.getString(1),
                        channel = cursor.getString(2),
                        speaker = cursor.getString(3),
                        content = cursor.getString(4),
                        occurredAt = Instant.ofEpochMilli(cursor.getLong(5)),
                        sessionId = cursor.getString(6),
                        source = cursor.getString(7),
                        evidenceKind = runCatching { EventEvidenceKind.valueOf(cursor.getString(8)) }.getOrDefault(EventEvidenceKind.Legacy),
                        taskId = cursor.getString(9),
                        revision = cursor.getLong(10),
                    )
                    if (DigitalLifeProfileStore.allowsTimestamp(characterId, event.occurredAt)) add(event)
                }
            }
        }
    }

    /** Validate every event the model read, including contextual neighbours, and commit under the
     * same monitor as edits/deletes. No network work is allowed inside this callback. */
    internal fun commitIfEvidenceUnchanged(characterId: String, expected: List<SharedTimelineEvent>, commit: () -> Unit): Boolean = mutate {
        if (expected.isEmpty() || expected.any { it.characterId != characterId }) return false
        val live = withoutRecalledGroupSpeech(eventsByIds(characterId, expected.map { it.id }))
            .associateBy { it.id }
        if (expected.any { live[it.id] != it }) return false
        commit()
        return true
    }

    fun deleteEvent(eventId: String): Unit = mutate {
        if (eventId.isBlank()) return
        val database = helper?.writableDatabase ?: return
        val presenceOwner = database.query("timeline_events",
            arrayOf("character_id", "source"), "id = ?", arrayOf(eventId),
            null, null, null, "1").use { cursor ->
            if (cursor.moveToFirst() && cursor.getString(1) == "presence") cursor.getString(0)
            else ""
        }
        database.beginTransaction()
        try {
            database.delete("timeline_events", "id = ?", arrayOf(eventId))
            database.insertWithOnConflict(
                "deleted_timeline_events",
                null,
                ContentValues().apply {
                    put("event_id", eventId)
                    put("deleted_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            )
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        withdrawDependentPersonalReceipts(eventId)
        // Reverse cascade for a manually deleted raw "此刻" record. The presence
        // store knows the exact native snapshot ID and can withdraw its hot/cold
        // private projections without erasing the originating chat message.
        if (presenceOwner.isNotBlank()) CompanionPresenceStore.forgetTimelineMoment(eventId, presenceOwner)
        CompanionPresenceStore.forgetEvidence(eventId)
        CharacterRelationshipPreferences.invalidate()
        // Deletion invalidates every downstream owner immediately: retry job, executable promise
        // and derived memory/vector lifecycle. Late model responses are additionally checked by the
        // repository integrity guard before they can survive in recall.
        CharacterDevelopmentStore.invalidateEvidenceForAll(eventId)
        CharacterLearningLedger.invalidateEvidence(eventId)
        CharacterLearningAgenda.invalidateEvidence(eventId)
        withdrawReading(eventId)
        CharacterLifeStore.invalidateReceipt(eventId)
        CharacterInnerLifeStore.invalidateEvidence(eventId)
        CommitmentTaskStore.invalidateCompletionEvidence(eventId)
        MemoryExtractionJobStore.removeBySourceEvent(eventId)
        LuluRepositories.lexicon.invalidateSource(eventId)
        CommitmentTaskStore.removeBySourceEvent(eventId)
        LuluRepositories.memory.invalidateDerivedFromEvent(eventId)
        changes.value += 1
    }

    /** A copied executor summary must not outlive the native experience it references. */
    private fun withdrawDependentPersonalReceipts(eventId: String) {
        val database = helper?.readableDatabase ?: return
        // A rating belongs to the exact source message revision, never to a replacement reply.
        val ratings = database.query("timeline_events", arrayOf("id"),
            "source = ? AND id LIKE ? ESCAPE '\\'", arrayOf("persona-feedback", escapedPrefix("persona-feedback:$eventId:")),
            null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        ratings.filterNot { it == eventId }.forEach(::deleteEvent)
        // Committed digital-world plots are derived from a precise original anchor.
        val stories = database.query("timeline_events", arrayOf("id"),
            "source IN (?, ?) AND task_id = ?", arrayOf(WorldLifeStoryCommit.source, WorldLifeStoryCommit.relationshipSource, eventId),
            null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        stories.filterNot { it == eventId }.forEach(::deleteEvent)
        val rawMessageId = eventId.substringBefore(":group:")
        val dependents = database.query("timeline_events", arrayOf("id", "content"),
            "source = ? AND (content LIKE ? OR content LIKE ?)",
            arrayOf("tool-router", "%$eventId%", "%$rawMessageId%"),
            null, null, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val execution = runCatching { JSONObject(cursor.getString(1)) }.getOrNull()
                        ?: continue
                    // Outbound group results contain the shared bubble ID while each
                    // witness holds a role-scoped "<bubble>:group:<member>" event.
                    val delivered = runCatching {
                        JSONObject(execution.optString("result")).optString("evidenceId")
                    }.getOrNull().orEmpty()
                    val exactGroupCopy = execution.optString("tool") == "send_group_message" &&
                        delivered.isNotBlank() && eventId.startsWith("$delivered:group:")
                    if (id != eventId && (delivered == eventId || exactGroupCopy)) add(id)
                }
            }
        }
        dependents.forEach(::deleteEvent)
    }

    /** Clear the raw ledger, including records hidden by an earlier birth boundary. */
    fun deleteCharacterEvents(characterId: String) {
        if (characterId.isBlank()) return
        val database = helper?.readableDatabase ?: return
        val ids = database.query("timeline_events", arrayOf("id"), "character_id = ?", arrayOf(characterId),
            null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        ids.forEach(::deleteEvent)
    }

    /** Delete only literal, case-sensitive IDs belonging to this character.
     * Reuse the same indexed raw lookup as history; deleting through a profile
     * view would leave old hidden evidence and its derived memories behind. */
    fun deleteEventsByIdPrefix(characterId: String, eventIdPrefix: String): Unit = mutate {
        rawEventIdsByPrefix(characterId, eventIdPrefix).forEach(::deleteEvent)
    }

    private fun escapedPrefix(value: String): String = value.replace("\\", "\\\\")
        .replace("%", "\\%").replace("_", "\\_") + "%"

    fun deleteConversationMessage(conversation: LuluConversation, messageId: String) {
        if (conversation.groupChat == null) { deleteEvent(messageId); return }
        val database = helper?.readableDatabase ?: return
        // Perspectives belong to the membership AT DELIVERY, including people
        // who have since left. Current members cannot define deletion scope.
        val ids = database.query("timeline_events", arrayOf("id"),
            "id = ? OR id LIKE ? ESCAPE '\\'", arrayOf(messageId, escapedPrefix("$messageId:group:")),
            null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        ids.forEach(::deleteEvent)
    }

    fun deleteConversationData(conversation: LuluConversation, messages: List<LuluChatMessage>) {
        messages.forEach { message -> deleteConversationMessage(conversation, message.id) }
        if (conversation.groupChat == null) return
        val database = helper?.readableDatabase ?: return
        // Names can be duplicated or changed. The immutable conversation id
        // owns messages, membership changes and newly recorded group calls.
        val ids = database.query("timeline_events", arrayOf("id"),
            "session_id = ? OR id LIKE ? ESCAPE '\\' OR id LIKE ? ESCAPE '\\' OR id = ?",
            arrayOf(conversation.id, escapedPrefix("group-joined-${conversation.id}-"),
                escapedPrefix("group-removed-${conversation.id}-"), "group-joined-${conversation.id}"),
            null, null, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        // Earlier releases did not stamp the group session on tool-router receipts.
        // Match their persisted result.conversationId exactly; never erase another
        // group with the same display name or a private tool action.
        val legacyToolIds = database.query("timeline_events", arrayOf("id", "content"),
            "source = ? AND session_id = ?", arrayOf("tool-router", ""),
            null, null, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val execution = runCatching { JSONObject(cursor.getString(1)) }.getOrNull()
                        ?: continue
                    if (execution.optString("tool") != "send_group_message") continue
                    val result = runCatching { JSONObject(execution.optString("result")) }.getOrNull()
                    if (result?.optString("conversationId") == conversation.id)
                        add(cursor.getString(0))
                }
            }
        }
        (ids + legacyToolIds).distinct().forEach(::deleteEvent)
    }

    internal data class ToolResultKey(val id: String, val revision: Long, val occurredAt: Instant)

    /** Scan receipt metadata, not old webpage bodies or unrelated chat rows. */
    internal fun toolResultKeyPage(characterId: String, now: Instant,
        after: ToolResultKey? = null, limit: Int = 128,
    ): List<ToolResultKey> {
        if (characterId.isBlank()) return emptyList()
        val database = helper?.readableDatabase ?: return emptyList()
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = buildList {
            add("character_id = ? AND source = 'tool-router' AND evidence_kind = ? AND occurred_at <= ?")
            if (birth != null) add("occurred_at >= ?")
            if (after != null) add("(occurred_at > ? OR (occurred_at = ? AND id > ?))")
        }.joinToString(" AND ")
        val args = buildList {
            add(characterId)
            add(EventEvidenceKind.ToolResult.name)
            add(now.toEpochMilli().toString())
            birth?.let { add(it.toEpochMilli().toString()) }
            if (after != null) {
                add(after.occurredAt.toEpochMilli().toString())
                add(after.occurredAt.toEpochMilli().toString())
                add(after.id)
            }
        }.toTypedArray()
        return database.query("timeline_events", arrayOf("id", "revision", "occurred_at"),
            selection, args, null, null, "occurred_at ASC, id ASC",
            limit.coerceIn(1, 128).toString()).use { cursor ->
            buildList {
                while (cursor.moveToNext())
                    add(ToolResultKey(cursor.getString(0), cursor.getLong(1), Instant.ofEpochMilli(cursor.getLong(2))))
            }
        }
    }

    internal fun recentToolResults(characterId: String, now: Instant, limit: Int): List<SharedTimelineEvent> =
        query(characterId, limit, until = now, sources = CharacterExperienceLearning.receiptSources)

    /** Select verified-navigation candidates before the working-set limit.
     * Parsed validation and owner/source revision gates remain in the caller. */
    internal fun recentNavigationResults(characterId: String, now: Instant,
        packageName: String? = null): List<SharedTimelineEvent> =
        query(characterId, if (packageName == null) 24 else 64, until = now, sources = setOf("tool-router"),
            contentContains = "navigationCompleted", contentContainsAlso = packageName)

    /** Read the original action sources directly, so unrelated chats cannot hide receipts. */
    internal fun recentPhoneActionEvidence(characterId: String, limit: Int): List<SharedTimelineEvent> {
        if (characterId.isBlank() || limit <= 0) return emptyList()
        val native = setOf("strict-mode", "app-lock-attempt", "app-lock-interception", "study-watch-consent", "study-watch",
            "screen-consent", "online-awareness", "background-awareness")
        val sources = native.flatMap { query(characterId, limit * 3, sources = setOf(it)) }
        return sources + query(characterId, limit * 8, sources = setOf("tool-router"))
    }

    /** Fresh external anchors for voluntary short concern checks. A model's
     * own timer-generated review is not new external evidence. */
    internal fun latestQuickConcernAnchor(characterId: String, now: Instant): Instant? {
        val statement = recentStatementEvents(characterId, now, 80)
            .lastOrNull { it.evidenceKind == EventEvidenceKind.UserStatement }?.occurredAt
        val observed = query(characterId, 40, until = now,
            sources = setOf("app-lock-attempt", "app-lock-interception", "study-watch", "online-awareness", "background-awareness"))
            .filter { it.evidenceKind == EventEvidenceKind.Observation ||
                it.evidenceKind == EventEvidenceKind.ToolResult }
            .maxOfOrNull { it.occurredAt }
        return listOfNotNull(statement, observed).maxOrNull()
    }

    fun recentEvents(characterId: String, limit: Int): List<SharedTimelineEvent> =
        if (limit <= 0) emptyList() else query(characterId, limit).sortedBy(SharedTimelineEvent::occurredAt)

    /** Bounded, source-filtered everyday recall; game/search bursts cannot evict an entire domain. */
    internal fun recentEverydayEvents(characterId: String, now: Instant, sources: Set<String>,
        channelLike: String? = null, limit: Int = 24): List<SharedTimelineEvent> =
        if (limit <= 0 || sources.isEmpty()) emptyList() else query(characterId, limit,
            until = now, after = now.minusSeconds(7 * 86_400L), sources = sources, channelLike = channelLike)
            .sortedBy(SharedTimelineEvent::occurredAt)

    /** Read dialogue anchors from the authoritative timeline before applying the
     * limit. Background observations and tool receipts must not evict the last
     * actual exchange from a character's continuity snapshot. */
    internal fun recentStatementEvents(
        characterId: String, now: Instant, limit: Int,
    ): List<SharedTimelineEvent> =
        if (limit <= 0) emptyList() else query(characterId, limit,
            until = now, statementOnly = true).sortedBy(SharedTimelineEvent::occurredAt)

    /**
     * Read older statement candidates without skipping same-millisecond rows.
     * Group witnesses can include other people's speech; the caller verifies
     * canonical authorship before treating a statement as the role's own.
     */
    internal fun statementPageBefore(
        characterId: String, now: Instant,
        beforeTime: Instant, beforeId: String, limit: Int = 160,
    ): List<SharedTimelineEvent> {
        val database = helper?.readableDatabase ?: return emptyList()
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = buildList {
            add("character_id = ?")
            add("occurred_at <= ?")
            add("(occurred_at < ? OR (occurred_at = ? AND id < ?))")
            add("evidence_kind IN (?, ?)")
            if (birth != null) add("occurred_at >= ?")
        }.joinToString(" AND ")
        val args = buildList {
            add(characterId)
            add(now.toEpochMilli().toString())
            add(beforeTime.toEpochMilli().toString())
            add(beforeTime.toEpochMilli().toString())
            add(beforeId)
            add(EventEvidenceKind.UserStatement.name)
            add(EventEvidenceKind.CharacterStatement.name)
            if (birth != null) add(birth.toEpochMilli().toString())
        }.toTypedArray()
        return database.query("timeline_events", EVENT_COLUMNS, selection, args,
            null, null, "occurred_at DESC, id DESC", limit.coerceIn(1, 256).toString()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(SharedTimelineEvent(
                        id = cursor.getString(0), characterId = cursor.getString(1),
                        channel = cursor.getString(2), speaker = cursor.getString(3),
                        content = cursor.getString(4),
                        occurredAt = Instant.ofEpochMilli(cursor.getLong(5)),
                        sessionId = cursor.getString(6), source = cursor.getString(7),
                        evidenceKind = runCatching {
                            EventEvidenceKind.valueOf(cursor.getString(8))
                        }.getOrDefault(EventEvidenceKind.Legacy),
                        taskId = cursor.getString(9), revision = cursor.getLong(10),
                    ))
                }
            }
        }
    }

    /**
     * Read real perceptible evidence in chronological pages, including older
     * unacknowledged events. The caller checks the existing exact perception
     * ledger before placing a small batch in the model prompt.
     *
     * A (occurred_at, id) keyset avoids losing same-millisecond records or
     * skipping earlier rows when new events arrive during paging. This is a
     * read-only projection; it does not advance a cursor or claim an event.
     */
    internal fun perceptionPage(
        characterId: String,
        now: Instant,
        afterTime: Instant? = null,
        afterId: String = "",
        limit: Int = 192,
        sources: Set<String> = emptySet(),
    ): List<SharedTimelineEvent> {
        if (characterId.isBlank()) return emptyList()
        val db = helper?.readableDatabase ?: return emptyList()
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = buildList {
            add("character_id = ?")
            add("occurred_at <= ?")
            add("evidence_kind IN (?, ?)")
            if (sources.isNotEmpty()) add("source IN (${sources.joinToString(",") { "?" }})")
            if (birth != null) add("occurred_at >= ?")
            if (afterTime != null) add("(occurred_at > ? OR (occurred_at = ? AND id > ?))")
        }.joinToString(" AND ")
        val args = buildList {
            add(characterId)
            add(now.toEpochMilli().toString())
            add(EventEvidenceKind.Observation.name)
            add(EventEvidenceKind.ToolResult.name)
            addAll(sources)
            if (birth != null) add(birth.toEpochMilli().toString())
            if (afterTime != null) {
                add(afterTime.toEpochMilli().toString())
                add(afterTime.toEpochMilli().toString())
                add(afterId)
            }
        }.toTypedArray()
        return db.query(
            "timeline_events", EVENT_COLUMNS, selection, args,
            null, null, "occurred_at ASC, id ASC", limit.coerceIn(1, 256).toString(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(SharedTimelineEvent(
                        id = cursor.getString(0),
                        characterId = cursor.getString(1),
                        channel = cursor.getString(2),
                        speaker = cursor.getString(3),
                        content = cursor.getString(4),
                        occurredAt = Instant.ofEpochMilli(cursor.getLong(5)),
                        sessionId = cursor.getString(6),
                        source = cursor.getString(7),
                        evidenceKind = runCatching {
                            EventEvidenceKind.valueOf(cursor.getString(8))
                        }.getOrDefault(EventEvidenceKind.Legacy),
                        taskId = cursor.getString(9),
                        revision = cursor.getLong(10),
                    ))
                }
            }
        }
    }

    /**
     * Authorization check for pre-rendered perception stimuli. Direct input
     * may come from a live call (no stored event ID) OR be a wrapped canonical
     * timeline event. An actual row with another owner must never be consumed
     * as this character's personal experience, even when an adapter omitted
     * that row from its observed list.
     *
     * Read-only exact-ID lookup against the existing global primary key;
     * synthetic, unstored stimulus IDs are not rejected by this check.
     */
    internal fun foreignEvidenceIds(characterId: String, eventIds: Collection<String>): Set<String> {
        if (characterId.isBlank() || eventIds.isEmpty()) return emptySet()
        val db = helper?.readableDatabase ?: return emptySet()
        val foreign = hashSetOf<String>()
        eventIds.asSequence().filter(String::isNotBlank).distinct().chunked(200).forEach { chunk ->
            val placeholders = List(chunk.size) { "?" }.joinToString(",")
            db.rawQuery(
                "SELECT id FROM timeline_events WHERE id IN ($placeholders) AND character_id != ?",
                (chunk + characterId).toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) foreign.add(cursor.getString(0))
            }
        }
        return foreign
    }

    /** Indexed, bounded projection of actual user-facing activity, not a second habit store. */
    fun recentUserActivities(characterId: String, now: Instant = Instant.now()): List<SharedTimelineEvent> =
        query(characterId, 240, sourceLike = "user-activity:%:start",
            after = now.minus(java.time.Duration.ofDays(45))).sortedBy(SharedTimelineEvent::occurredAt)

    /**
     * Read-only cross-character Xiaohongshu receipts directly from canonical evidence.
     * Deletion/retraction is automatically reflected; no duplicate preference history.
     * The bounded indexed query does not scan unrelated conversation payloads.
     */
    fun recentXhsReadings(limit: Int = 12): List<SharedTimelineEvent> {
        if (limit <= 0) return emptyList()
        val db = helper?.readableDatabase ?: return emptyList()
        return db.query(
            "timeline_events",
            EVENT_COLUMNS,
            "channel = ? AND source IN (?, ?) AND evidence_kind = ?",
            arrayOf("小红书阅读", "xiaohongshu-webview", "xiaohongshu-mcp", EventEvidenceKind.Observation.name),
            null, null, "occurred_at DESC",
            limit.coerceAtMost(120).toString(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(SharedTimelineEvent(
                        id = cursor.getString(0),
                        characterId = cursor.getString(1),
                        channel = cursor.getString(2),
                        speaker = cursor.getString(3),
                        content = cursor.getString(4),
                        occurredAt = Instant.ofEpochMilli(cursor.getLong(5)),
                        sessionId = cursor.getString(6),
                        source = cursor.getString(7),
                        evidenceKind = EventEvidenceKind.valueOf(cursor.getString(8)),
                        taskId = cursor.getString(9),
                        revision = cursor.getLong(10),
                    ))
                }
            }
        }
    }

    /** Query one real shared activity without loading years of unrelated conversations. */
    fun sessionEvents(characterId: String, sessionId: String, limit: Int = 160): List<SharedTimelineEvent> =
        if (characterId.isBlank() || sessionId.isBlank() || limit <= 0) emptyList()
        // The limited query returns newest-first (timestamp, insertion order).
        // Reverse BOTH keys: sorting only by millisecond timestamp would keep
        // tied records in descending order and invert actual game dialogue.
        else query(characterId, limit, sessionId).asReversed()

    /** Query speech BEFORE applying the limit: game combat/movement/tool ticks must
     * not evict the latest actual player/companion dialogue from a live session. */
    fun sessionStatementEvents(characterId: String, sessionId: String, limit: Int = 12): List<SharedTimelineEvent> =
        if (characterId.isBlank() || sessionId.isBlank() || limit <= 0) emptyList()
        else query(characterId, limit, sessionId, statementOnly = true)
            .asReversed()

    fun recentContext(characterId: String, limit: Int = 24, characterBudget: Int = 7_000): String {
        val events = recentEvents(characterId, limit)
        if (events.isEmpty()) return ""
        val lines = events.map { event ->
            "[${event.occurredAt}] [${event.channel}] ${event.speaker}：${event.evidenceContent.take(1_200)}"
        }
        val kept = mutableListOf<String>()
        var used = 0
        for (line in lines.asReversed()) {
            if (used + line.length > characterBudget && kept.isNotEmpty()) break
            kept += line
            used += line.length
        }
        return kept.asReversed().joinToString("\n")
    }

    fun remember(
        memoryId: String,
        characterId: String,
        label: String,
        detail: String,
        occurredAt: Instant = Instant.now(),
        strength: Int = 5,
        sourceEventIds: List<String>,
    ) {
        val cleanDetail = detail.trim()
        if (memoryId.isBlank() || characterId.isBlank() || cleanDetail.isBlank()) return
        if (!DigitalLifeProfileStore.allowsTimestamp(characterId, occurredAt)) return
        val evidence = eventsByIds(characterId, sourceEventIds)
        if (sourceEventIds.isEmpty() || evidence.size != sourceEventIds.distinct().size) return
        scope.launch {
            LuluRepositories.memory.upsert(
                MemoryEntry(
                    id = memoryId,
                    characterId = characterId,
                    content = "$label：${cleanDetail.take(2_400)}",
                    kind = MemoryKind.Timeline,
                    source = "timeline-events:${sourceEventIds.distinct().joinToString("|")}",
                    sourceRevisions = evidence.associate { it.id to it.revision },
                    occurredAt = occurredAt,
                    createdAt = Instant.now(),
                    strength = strength.coerceIn(1, 10),
                    pinned = false,
                    canRecallProactively = true,
                ),
            )
        }
    }

    /** Bounded newest-first browser, including the displayed text of structured receipts. */
    internal suspend fun browseEvents(characterId: String, search: String, limit: Int): List<SharedTimelineEvent> {
        if (limit <= 0 || characterId.isBlank()) return emptyList()
        val term = search.trim()
        if (term.isEmpty()) return query(characterId, limit, ownerView = true)
        val matches = mutableListOf<SharedTimelineEvent>()
        var before: SharedTimelineEvent? = null
        while (matches.size < limit) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val page = query(characterId, 160, before = before, ownerView = true)
            if (page.isEmpty()) break
            for (event in page) {
                if ((event.channel + event.speaker + CharacterRecordProjection.eventText(event)).contains(term, true)) {
                    matches.add(event)
                    if (matches.size == limit) break
                }
            }
            if (page.size < 160) break
            before = page.last()
        }
        return matches
    }

    private fun query(characterId: String, limit: Int?, sessionId: String? = null,
        sourceLike: String? = null, after: Instant? = null,
        until: Instant? = null, statementOnly: Boolean = false,
        sources: Set<String> = emptySet(), before: SharedTimelineEvent? = null,
        contentContains: String? = null, contentContainsAlso: String? = null,
        channelLike: String? = null, channelPrefixes: List<String> = emptyList(),
        excludeRoutineRecall: Boolean = false, ownerView: Boolean = false): List<SharedTimelineEvent> {
        val database = helper?.readableDatabase ?: return emptyList()
        // Session conversations must preserve the observed INSERT sequence
        // for events sharing one millisecond. IDs are opaque and are NOT a
        // chronological key (e.g. game role-1 sorts after owner-1).
        // Preserve ID-based keyset ordering for other timeline consumers.
        val order = when {
            limit == null -> "occurred_at ASC"
            sessionId != null || channelPrefixes.isNotEmpty() -> "occurred_at DESC, rowid DESC"
            else -> "occurred_at DESC, id DESC"
        }
        val birth = DigitalLifeProfileStore.birthAt(characterId)
        val selection = buildList {
            add("character_id = ?")
            if (birth != null) add("occurred_at >= ?")
            if (!ownerView && !healthAllowed(characterId)) add("id NOT GLOB '$HEALTH_PREFIX*'")
            if (sessionId != null) add("session_id = ?")
            if (sourceLike != null) add("source LIKE ?")
            if (channelLike != null) add("channel LIKE ?")
            if (channelPrefixes.isNotEmpty()) add(channelPrefixes.joinToString(" OR ", "(", ")") { "channel GLOB ?" })
            if (sources.isNotEmpty()) add("source IN (${sources.joinToString(",") { "?" }})")
            if (after != null) add("occurred_at >= ?")
            if (until != null) add("occurred_at <= ?")
            if (statementOnly) add("evidence_kind IN (?, ?)")
            if (excludeRoutineRecall) {
                val placeholders = MemoryEvidenceSelection.routinePerceptionSources.joinToString(",") { "?" }
                add("NOT (evidence_kind = ? AND source IN ($placeholders))")
            }
            if (contentContains != null) add("instr(content, ?) > 0")
            if (contentContainsAlso != null) add("instr(content, ?) > 0")
            if (before != null) add("(occurred_at < ? OR (occurred_at = ? AND id < ?))")
        }.joinToString(" AND ")
        val args = buildList {
            add(characterId)
            if (birth != null) add(birth.toEpochMilli().toString())
            if (sessionId != null) add(sessionId)
            if (sourceLike != null) add(sourceLike)
            if (channelLike != null) add(channelLike)
            addAll(channelPrefixes.map { "$it*" })
            addAll(sources)
            if (after != null) add(after.toEpochMilli().toString())
            if (until != null) add(until.toEpochMilli().toString())
            if (statementOnly) {
                add(EventEvidenceKind.UserStatement.name)
                add(EventEvidenceKind.CharacterStatement.name)
            }
            if (excludeRoutineRecall) {
                add(EventEvidenceKind.Observation.name)
                addAll(MemoryEvidenceSelection.routinePerceptionSources)
            }
            if (contentContains != null) add(contentContains)
            if (contentContainsAlso != null) add(contentContainsAlso)
            if (before != null) {
                add(before.occurredAt.toEpochMilli().toString())
                add(before.occurredAt.toEpochMilli().toString())
                add(before.id)
            }
        }.toTypedArray()
        return database.query(
            "timeline_events",
            EVENT_COLUMNS,
            selection,
            args,
            null,
            null,
            order,
            limit?.toString(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SharedTimelineEvent(
                            id = cursor.getString(0),
                            characterId = cursor.getString(1),
                            channel = cursor.getString(2),
                            speaker = cursor.getString(3),
                            content = cursor.getString(4),
                            occurredAt = Instant.ofEpochMilli(cursor.getLong(5)),
                        sessionId = cursor.getString(6),
                        source = cursor.getString(7),
                        evidenceKind = runCatching { EventEvidenceKind.valueOf(cursor.getString(8)) }.getOrDefault(EventEvidenceKind.Legacy),
                        taskId = cursor.getString(9),
                        revision = cursor.getLong(10),
                        ),
                    )
                }
            }
        }.let { rows -> if (ownerView) rows else rows.visibleHealth(characterId) }
    }

    /** JSON backup includes the raw SQLite ledger and deletion tombstones, not just preferences. */
    @Synchronized
    fun exportBackup(): JSONObject {
        val db = helper?.readableDatabase ?: return JSONObject()
        val events = JSONArray()
        db.query("timeline_events", EVENT_COLUMNS, null, null, null, null, "occurred_at ASC").use { c ->
            while (c.moveToNext()) events.put(JSONObject().apply {
                EVENT_COLUMNS.forEachIndexed { i, key ->
                    put(key, if (key == "occurred_at" || key == "revision") c.getLong(i) else c.getString(i))
                }
            })
        }
        val deleted = JSONArray()
        db.query("deleted_timeline_events", arrayOf("event_id", "deleted_at"), null, null, null, null, null).use { c ->
            while (c.moveToNext()) deleted.put(JSONObject().put("event_id", c.getString(0)).put("deleted_at", c.getLong(1)))
        }
        return JSONObject().put("events", events).put("deleted", deleted)
    }

    fun importBackup(root: JSONObject): Unit = mutate {
        val db = helper?.writableDatabase ?: error("时间线尚未初始化")
        val events = root.optJSONArray("events") ?: JSONArray()
        val deleted = root.optJSONArray("deleted") ?: JSONArray()
        // Validate before starting any mutation. Import merges; it never clears existing records.
        val validated = (0 until events.length()).map { index ->
            val item = events.getJSONObject(index)
            require(item.getString("id").isNotBlank() && item.getString("character_id").isNotBlank())
            item.getLong("occurred_at")
            item
        }
        val changedSources = mutableSetOf<String>()
        db.beginTransaction()
        try {
            for (i in 0 until deleted.length()) {
                val item = deleted.getJSONObject(i)
                val id = item.getString("event_id")
                db.insertWithOnConflict("deleted_timeline_events", null, ContentValues().apply {
                    put("event_id", id); put("deleted_at", item.getLong("deleted_at"))
                }, SQLiteDatabase.CONFLICT_IGNORE)
                db.delete("timeline_events", "id = ?", arrayOf(id))
            }
            validated.forEach { item ->
                if (!DigitalLifeProfileStore.allowsTimestamp(item.getString("character_id"), Instant.ofEpochMilli(item.getLong("occurred_at")))) return@forEach
                val id = item.getString("id")
                val tombstoned = db.query("deleted_timeline_events", arrayOf("event_id"), "event_id = ?", arrayOf(id), null, null, null).use { it.moveToFirst() }
                if (tombstoned) return@forEach
                val existing = db.query("timeline_events", arrayOf("character_id", "revision"), "id = ?", arrayOf(id), null, null, null).use {
                    if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null
                }
                val incomingRevision = item.optLong("revision", 1)
                if (existing != null && (existing.first != item.getString("character_id") || existing.second >= incomingRevision)) return@forEach
                if (existing != null) changedSources.add(id)
                db.insertWithOnConflict("timeline_events", null, ContentValues().apply {
                    EVENT_COLUMNS.forEach { key ->
                        when (key) {
                            "occurred_at" -> put(key, item.getLong(key))
                            "revision" -> put(key, incomingRevision)
                            "source" -> put(key, item.optString(key, "legacy"))
                            "evidence_kind" -> put(key, item.optString(key, "Legacy"))
                            else -> put(key, item.optString(key))
                        }
                    }
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        CharacterRelationshipPreferences.invalidate()
        val invalidated = changedSources + (0 until deleted.length()).map { deleted.getJSONObject(it).getString("event_id") }
        for (id in invalidated) {
            CharacterDevelopmentStore.invalidateEvidenceForAll(id)
            CharacterLearningLedger.invalidateEvidence(id)
            CharacterLearningAgenda.invalidateEvidence(id)
            withdrawReading(id)
            CharacterInnerLifeStore.invalidateEvidence(id)
            CharacterLifeStore.invalidateReceipt(id)
            MemoryExtractionJobStore.removeBySourceEvent(id)
            CommitmentTaskStore.removeBySourceEvent(id)
            LuluRepositories.lexicon.invalidateSource(id)
            LuluRepositories.memory.invalidateDerivedFromEvent(id)
        }
        validated.map { it.getString("character_id") }.distinct().forEach { ChatMemoryAutomation.request(it) }
        changes.value += 1
    }

    private val EVENT_COLUMNS = arrayOf("id", "character_id", "channel", "speaker", "content", "occurred_at",
        "session_id", "source", "evidence_kind", "task_id", "revision")

    private class TimelineDatabase(val app: Context) : SQLiteOpenHelper(app, "shared_experience_timeline.db", null, 6) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE timeline_events (
                    id TEXT PRIMARY KEY NOT NULL,
                    character_id TEXT NOT NULL,
                    channel TEXT NOT NULL,
                    speaker TEXT NOT NULL,
                    content TEXT NOT NULL,
                    occurred_at INTEGER NOT NULL,
                    session_id TEXT NOT NULL DEFAULT '',
                    source TEXT NOT NULL DEFAULT 'legacy',
                    evidence_kind TEXT NOT NULL DEFAULT 'Legacy',
                    task_id TEXT NOT NULL DEFAULT '',
                    revision INTEGER NOT NULL DEFAULT 1
                )""".trimIndent(),
            )
            db.execSQL("CREATE INDEX timeline_character_time ON timeline_events(character_id, occurred_at)")
            db.execSQL("CREATE INDEX timeline_source_time ON timeline_events(source, occurred_at DESC)")
            createToolReceiptIndex(db)
            createPerceptionScanIndex(db)
            createDeletionTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) createDeletionTable(db)
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE timeline_events ADD COLUMN session_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE timeline_events ADD COLUMN source TEXT NOT NULL DEFAULT 'legacy'")
                db.execSQL("ALTER TABLE timeline_events ADD COLUMN evidence_kind TEXT NOT NULL DEFAULT 'Legacy'")
                db.execSQL("ALTER TABLE timeline_events ADD COLUMN task_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE timeline_events ADD COLUMN revision INTEGER NOT NULL DEFAULT 1")
            }
            if (oldVersion < 4) {
                db.execSQL("CREATE INDEX IF NOT EXISTS timeline_source_time ON timeline_events(source, occurred_at DESC)")
            }
            if (oldVersion < 5) createToolReceiptIndex(db)
            if (oldVersion < 6) createPerceptionScanIndex(db)
        }

        private fun createToolReceiptIndex(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS timeline_role_receipt_time ON " +
                "timeline_events(character_id, source, evidence_kind, occurred_at, id, revision)")
        }

        private fun createPerceptionScanIndex(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS timeline_role_kind_time ON " +
                "timeline_events(character_id, evidence_kind, occurred_at, id, revision, source)")
        }

        private fun createDeletionTable(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS deleted_timeline_events (
                    event_id TEXT PRIMARY KEY NOT NULL,
                    deleted_at INTEGER NOT NULL
                )""".trimIndent(),
            )
        }
    }
}
