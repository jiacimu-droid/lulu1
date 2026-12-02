package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.qqForwardContextText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

enum class CompanionOnlineReason {
    BackgroundPerception,
    PrivateWake,
    GroupWake,
    MomentsWake,
    NewActivity,
    ScheduledCommitment,
    SelfChosenExtension,
    SelfChosenSleep,
}

data class CompanionOnlineState(
    val characterId: String,
    val onlineUntil: Instant,
    val reason: CompanionOnlineReason,
    val lastSeenAt: Instant? = null,
    val historyFloorAt: Instant? = null,
    val seenIdsAtLastSeenAt: Set<String> = emptySet(),
) {
    fun isOnline(now: Instant = Instant.now()): Boolean =
        CompanionPresenceStore.isInCall(characterId) ||
            onlineUntil.isAfter(now) ||
            ChatGenerationActivity.isWorking(characterId) ||
            CompanionOnlineStore.isExpiryReviewRunning(characterId)
}

data class CompanionUnreadSnapshot(
    val text: String,
    val newestAt: Instant?,
    val conversationIds: Set<String> = emptySet(),
    val newestIds: Set<String> = emptySet(),
    /** All user photos in the unread turn, not merely the latest text bubble. */
    val imageEvidenceIds: Set<String> = emptySet(),
    /** Actual evidence in this frozen snapshot, not only IDs at its last timestamp. */
    val messageIds: Set<String> = emptySet(),
    /** Original private user bubbles whose prior turn failed or never settled. */
    val unresolvedReplyIds: Set<String> = emptySet(),
)

/**
 * One shared, durable definition of character online presence.
 *
 * A wake-up means five minutes of guaranteed perception, never a guaranteed reply. While a
 * character is online, new relevant chat events schedule an independent perception for that role.
 * User Moments are perceived through MomentsStore by the same online-state predicate.
 *
 * Every five-minute boundary is a decision opportunity, not an automatic forced logout
 * or an automatic renewal. The shared autonomous decision can choose one more five-minute
 * window with a concrete personal reason, or can go offline while preserving its concerns.
 * Each exact boundary is claimed at most once, even if foreground and WorkManager race.
 */
object CompanionOnlineStore {
    private const val PREFS_NAME = "lulu_companion_online_v1"
    private const val KEY_STATES = "states"
    private const val KEY_GROUP_FOCUS = "group_focus"
    private const val DELIVERY_MIGRATION_KEY = "delivered_reply_evidence_v1"
    private const val DELIVERY_KEY_PREFIX = "delivered_reply_ids:"
    private const val DELIVERY_CURSOR_PREFIX = "delivered_reply_cursor:"
    private const val UNRESOLVED_REPLY_PREFIX = "unresolved_private_reply_ids:"
    private const val MAX_DELIVERY_EVIDENCE = 600
    private val onlineDuration: Duration = Duration.ofMinutes(5)
    // One ordinary WorkManager watchdog interval to deliver a missed boundary.
    private val expiryDeliveryGrace: Duration = Duration.ofMinutes(15)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val expiryJobs = mutableMapOf<String, Job>()
    private val lifePulseJobs = mutableMapOf<String, Job>()
    private val lock = Any()
    private var appContext: Context? = null
    private var prefs: android.content.SharedPreferences? = null
    private val mutableStates = MutableStateFlow<Map<String, CompanionOnlineState>>(emptyMap())
    val states: StateFlow<Map<String, CompanionOnlineState>> = mutableStates.asStateFlow()
    // Transient, evidence-backed UI status for the *claimed* expiry model/task
    // still running. It is neither online lease renewal nor a new life state.
    // Never persist it across process death as a fictional active decision.
    private val mutableExpiryReviews = MutableStateFlow<Map<String, Long>>(emptyMap())
    val expiryReviews: StateFlow<Map<String, Long>> = mutableExpiryReviews.asStateFlow()
    // Not a new "awake timer": only the expired lease whose real tool/model
    // execution was still in progress. Clear on actual idle, never persist.
    private val workDeferredExpiries = mutableMapOf<String, Long>()

    internal fun isExpiryReviewRunning(characterId: String): Boolean =
        characterId in mutableExpiryReviews.value

    /**
     * A five-minute deadline must not record sleep while a real role execution
     * is running. The boundary stays pending and the SAME character appraises
     * continue/sleep after the last execution ends, not through another agent.
     */
    internal fun onRoleWorkFinished(characterId: String, now: Instant = Instant.now()) {
        synchronized(lock) {
            if (ChatGenerationActivity.isWorking(characterId)) return
            val current = mutableStates.value[characterId] ?: return
            if (current.reason == CompanionOnlineReason.SelfChosenSleep &&
                !CompanionPresenceStore.isInCall(characterId) &&
                !isExpiryReviewRunning(characterId)) {
                workDeferredExpiries.remove(characterId)
                // A sleep choice made during an execution lease becomes real
                // ONLY after the final accepted action has ended.
                EmbodiedBodyRuntime.onPresenceSleep(characterId, now)
                return
            }
            val pending = workDeferredExpiries.remove(characterId) ?: return
            if (current.onlineUntil.toEpochMilli() != pending ||
                CompanionPresenceStore.isInCall(characterId) ||
                isExpiryReviewRunning(characterId)) return
            // Technical grace for the deferred expiry worker, not a free new
            // 5-minute life window and not a role-authored renewal decision.
            val deadline = now.plusSeconds(3)
            mutableStates.value = mutableStates.value +
                (characterId to current.copy(onlineUntil = deadline))
            persistLocked()
            scheduleExpiryLocked(characterId)
        }
    }
    private var groupFocusUntil: Map<String, Instant> = emptyMap()

    private fun deliveredKey(characterId: String) = "${DELIVERY_KEY_PREFIX}$characterId"
    private fun unresolvedReplyKey(characterId: String) = "${UNRESOLVED_REPLY_PREFIX}$characterId"

    private fun unresolvedReplyIdsLocked(characterId: String): Set<String> {
        val json = runCatching {
            JSONArray(prefs?.getString(unresolvedReplyKey(characterId), "[]").orEmpty())
        }.getOrNull() ?: return emptySet()
        return (0 until json.length()).mapNotNull { index ->
            json.optString(index).takeIf(String::isNotBlank)
        }.toSet()
    }

    /** Keep original IDs, not a second copy of the chat. A failed request is not silence.
     * Freeze evidence at the attempted turn; newer input has its own normal unread route.
     * Only private owner messages are recovered here; group rounds keep their own coordinator.
     */
    internal fun retainUnresolvedPrivateReplies(characterId: String, snapshot: CompanionUnreadSnapshot) {
        if (snapshot.messageIds.isEmpty()) return
        val ids = MigratedDomainStores.chat.conversations.value.asSequence()
            .filter { it.groupChat == null && it.characterId == characterId &&
                it.id in snapshot.conversationIds && !it.id.endsWith("-study-focus") }
            .flatMap { room ->
                val messages = MigratedDomainStores.chat.messages(room.id).value
                val recalled = com.jiacimu.lulu.recalledMessageIds(messages)
                messages.asSequence().filter { it.id in snapshot.messageIds &&
                    it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent &&
                    it.id !in recalled && !it.id.startsWith("voice-") }
            }.map(LuluChatMessage::id).toSet()
        if (ids.isEmpty()) return
        synchronized(lock) {
            val p = prefs ?: return@synchronized
            val next = unresolvedReplyIdsLocked(characterId) + (ids - deliveredIdsLocked(characterId).toSet())
            check(p.edit().putString(unresolvedReplyKey(characterId), JSONArray(next.toList()).toString()).commit()) {
                "未完成私聊回复证据保存失败"
            }
        }
    }
    private fun deliveryCursorKey(characterId: String, conversationId: String) =
        "${DELIVERY_CURSOR_PREFIX}$characterId:$conversationId"

    private data class DeliveryCursor(val throughMillis: Long, val idsAtBoundary: Set<String>)

    private fun deliveryCursorLocked(characterId: String, conversationId: String): DeliveryCursor {
        val json = runCatching {
            JSONObject(prefs?.getString(deliveryCursorKey(characterId, conversationId), "{}").orEmpty())
        }.getOrNull() ?: return DeliveryCursor(Long.MIN_VALUE, emptySet())
        val ids = json.optJSONArray("ids")
        return DeliveryCursor(
            json.optLong("throughMillis", Long.MIN_VALUE),
            (0 until (ids?.length() ?: 0)).mapNotNull { i ->
                ids?.optString(i)?.takeIf(String::isNotBlank)
            }.toSet(),
        )
    }

    private fun cursorJson(cursor: DeliveryCursor) = JSONObject().apply {
        put("throughMillis", cursor.throughMillis)
        put("ids", JSONArray(cursor.idsAtBoundary.toList()))
    }.toString()

    private fun updatedDeliveryCursor(
        previous: DeliveryCursor, confirmed: List<LuluChatMessage>,
    ): DeliveryCursor {
        if (confirmed.isEmpty()) return previous
        val latestMillis = confirmed.maxOf { it.createdAt.toEpochMilli() }
        return when {
            latestMillis > previous.throughMillis -> DeliveryCursor(
                latestMillis, confirmed.filter {
                    it.createdAt.toEpochMilli() == latestMillis
                }.map(LuluChatMessage::id).toSet())
            latestMillis == previous.throughMillis -> previous.copy(
                idsAtBoundary = previous.idsAtBoundary +
                    confirmed.filter { it.createdAt.toEpochMilli() == latestMillis }
                        .map(LuluChatMessage::id))
            else -> previous
        }
    }

    private fun deliveredIdsLocked(characterId: String): List<String> {
        val raw = prefs?.getString(deliveredKey(characterId), "[]").orEmpty().ifBlank { "[]" }
        val json = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until json.length()).mapNotNull { index ->
            json.optString(index).takeIf(String::isNotBlank)
        }.distinct()
    }

    /**
     * Confirm only the concrete user bubbles frozen at the start of a reply.
     * A newer bubble arriving while the character is typing MUST remain unread,
     * even when it appears between two delivered semantic bubbles.
     */
    internal fun acknowledgeDeliveredReply(
        characterId: String, conversationId: String, userMessageIds: Set<String>,
    ): Boolean {
        if (characterId.isBlank() || userMessageIds.isEmpty()) return false
        val conversation = MigratedDomainStores.chat.conversations.value
            .firstOrNull { it.id == conversationId } ?: return false
        if (conversation.groupChat?.members?.any { it.characterId == characterId } != true &&
            (conversation.groupChat != null || conversation.characterId != characterId)) return false
        val confirmed = MigratedDomainStores.chat.messages(conversationId).value
            .filter { it.id in userMessageIds &&
                it.status == LuluChatMessage.Status.Sent &&
                it.sender == LuluChatMessage.Sender.User }
        if (confirmed.isEmpty()) return false
        return synchronized(lock) {
            val p = prefs ?: return@synchronized false
            val next = (deliveredIdsLocked(characterId) + confirmed.map(LuluChatMessage::id))
                .distinct().takeLast(MAX_DELIVERY_EVIDENCE)
            val cursor = updatedDeliveryCursor(
                deliveryCursorLocked(characterId, conversationId), confirmed)
            // The bounded ID cache is only an optimization. This durable
            // per-conversation checkpoint prevents old answered bubbles from
            // becoming unread again when the cache eventually evicts them.
            p.edit().putString(deliveredKey(characterId), JSONArray(next).toString())
                .putString(deliveryCursorKey(characterId, conversationId), cursorJson(cursor))
                .putString(unresolvedReplyKey(characterId), JSONArray(
                    (unresolvedReplyIdsLocked(characterId) - confirmed.map(LuluChatMessage::id).toSet()).toList()
                ).toString())
                .commit()
        }
    }

    /**
     * Pre-upgrade replies were delivered before explicit evidence receipts existed.
     * Backfill conservatively only the user messages before the FIRST bubble of
     * the last completed role turn. Never swallow user bubbles interleaved into
     * that outgoing multi-bubble turn or those sent after it.
     */
    private fun migrateDeliveredRepliesLocked() {
        val p = prefs ?: return
        if (p.getBoolean(DELIVERY_MIGRATION_KEY, false)) return
        val recovered = mutableMapOf<String, MutableList<String>>()
        val recoveredCursors = mutableMapOf<Pair<String, String>, List<LuluChatMessage>>()
        MigratedDomainStores.chat.conversations.value.forEach { conversation ->
            val messages = MigratedDomainStores.chat.messages(conversation.id).value
            val characters = conversation.groupChat?.members?.map(LuluGroupMember::characterId)
                ?: listOf(conversation.characterId)
            characters.distinct().filter(String::isNotBlank).forEach { characterId ->
                val last = messages.indexOfLast {
                    it.status == LuluChatMessage.Status.Sent &&
                        it.sender == LuluChatMessage.Sender.Character &&
                        (it.authorCharacterId ?: conversation.characterId) == characterId
                }
                if (last < 0) return@forEach
                val batchId = messages[last].replyBatchId
                val first = if (!batchId.isNullOrBlank()) messages.indexOfFirst {
                    it.replyBatchId == batchId &&
                        it.sender == LuluChatMessage.Sender.Character &&
                        (it.authorCharacterId ?: conversation.characterId) == characterId
                }.takeIf { it in 0..last } ?: last else last
                // An interleaved user turn cannot be proved handled by this old reply.
                if (messages.subList(first + 1, last + 1).any {
                        it.sender == LuluChatMessage.Sender.User }) return@forEach
                val answered = messages.take(first).filter {
                    it.status == LuluChatMessage.Status.Sent &&
                        it.sender == LuluChatMessage.Sender.User
                }
                recovered.getOrPut(characterId) { mutableListOf() }
                    .addAll(answered.map(LuluChatMessage::id))
                recoveredCursors[characterId to conversation.id] = answered
            }
        }
        val editor = p.edit()
        recovered.forEach { (characterId, ids) ->
            val combined = (deliveredIdsLocked(characterId) + ids)
                .distinct().takeLast(MAX_DELIVERY_EVIDENCE)
            editor.putString(deliveredKey(characterId), JSONArray(combined).toString())
        }
        recoveredCursors.forEach { (key, answered) ->
            val (characterId, conversationId) = key
            val cursor = updatedDeliveryCursor(
                deliveryCursorLocked(characterId, conversationId), answered)
            if (cursor.throughMillis != Long.MIN_VALUE) {
                editor.putString(deliveryCursorKey(characterId, conversationId), cursorJson(cursor))
            }
        }
        check(editor.putBoolean(DELIVERY_MIGRATION_KEY, true).commit()) {
            "旧聊天回复状态迁移失败"
        }
    }

    /** The original messages must still be pending after an asynchronous model call. */
    internal fun hasOriginalUnreadEvidence(
        original: CompanionUnreadSnapshot, current: CompanionUnreadSnapshot,
    ): Boolean = original.messageIds.any { it in current.messageIds }

    fun initialize(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            appContext = context.applicationContext
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = Instant.now()
            val loaded = decodeStates(prefs?.getString(KEY_STATES, null)).toMutableMap()
            MigratedDomainStores.characters.settings.value.keys.forEach { characterId ->
                loaded.putIfAbsent(
                    characterId,
                    CompanionOnlineState(
                        characterId = characterId,
                        onlineUntil = now,
                        reason = CompanionOnlineReason.BackgroundPerception,
                        lastSeenAt = latestRelevantChatAt(characterId),
                    ),
                )
            }
            mutableStates.value = loaded
            closePausedResidentWindows(context, now)
            migrateDeliveredRepliesLocked()
            loaded.values.filter { it.isOnline(now) }.forEach { scheduleLifePulseLocked(it.characterId) }
            groupFocusUntil = decodeGroupFocus(prefs?.getString(KEY_GROUP_FOCUS, null))
                .filterValues { it.isAfter(now) }
            persistLocked()
            mutableStates.value.keys.forEach(::scheduleExpiryLocked)
        }
    }

    fun isOnline(characterId: String, now: Instant = Instant.now()): Boolean =
        mutableStates.value[characterId]?.isOnline(now) == true ||
            ChatGenerationActivity.isWorking(characterId) ||
            isExpiryReviewRunning(characterId)

    internal fun residentIsAwake(context: Context, characterId: String,
        now: Instant = Instant.now()): Boolean =
        ResidentDailyPolicy.activityEnabled(context, characterId) && isOnline(characterId, now)

    internal fun openResidentWindow(context: Context, characterId: String, at: Instant) {
        initialize(context)
        synchronized(lock) {
            if (!ResidentDailyPolicy.activityEnabled(context, characterId)) return
            val previous = mutableStates.value[characterId]
            EmbodiedBodyRuntime.onPresenceWake(characterId, previous, at)
            val prior = previous
                ?: CompanionOnlineState(characterId, at, CompanionOnlineReason.ScheduledCommitment)
            mutableStates.value = mutableStates.value + (characterId to prior.copy(
                onlineUntil = maxOf(prior.onlineUntil, at.plus(onlineDuration)),
                reason = CompanionOnlineReason.ScheduledCommitment))
            persistLocked()
        }
    }

    /** An actual event can extend an open resident window, never start one. */
    internal fun renewResidentWindow(context: Context, characterId: String, at: Instant): Boolean {
        synchronized(lock) {
            val current = mutableStates.value[characterId] ?: return false
            if (!residentIsAwake(context, characterId, at) ||
                at.isBefore(current.onlineUntil.minus(onlineDuration))) return false
            val until = at.plus(onlineDuration)
            if (until.isAfter(current.onlineUntil)) {
                mutableStates.value = mutableStates.value + (characterId to current.copy(
                    onlineUntil = until, reason = CompanionOnlineReason.NewActivity))
                persistLocked()
            }
            return true
        }
    }

    internal fun closePausedResidentWindows(context: Context, at: Instant = Instant.now()) {
        synchronized(lock) {
            val paused = mutableStates.value.filter { (id, state) ->
                id.startsWith("resident:") && state.onlineUntil.isAfter(at) &&
                    !ResidentDailyPolicy.activityEnabled(context, id)
            }
            if (paused.isEmpty()) return
            mutableStates.value = mutableStates.value + paused.mapValues { (id, state) ->
                EmbodiedBodyRuntime.onPresenceSleep(id, at)
                state.copy(onlineUntil = at)
            }
            persistLocked()
        }
    }

    fun wakeCharacter(
        characterId: String,
        reason: CompanionOnlineReason,
        trigger: String,
        perceiveNow: Boolean = true,
        now: Instant = Instant.now(),
    ) {
        if (characterId.isBlank() || characterId.startsWith("resident:")) return
        synchronized(lock) {
            val previous = mutableStates.value[characterId]
            EmbodiedBodyRuntime.onPresenceWake(characterId, previous, now)
            val state = (previous ?: CompanionOnlineState(characterId, now, reason)).copy(
                onlineUntil = now.plus(onlineDuration),
                reason = reason,
            )
            mutableStates.value = mutableStates.value + (characterId to state)
            scheduleLifePulseLocked(characterId)
            persistLocked()
            scheduleExpiryLocked(characterId)
        }
        CharacterDevelopmentRuntime.resumePending(characterId)
        if (perceiveNow) {
            appContext?.let { ProactivePerceptionScheduler.scheduleOnline(it, characterId, trigger, collectMessages = true) }
        }
    }

    /** One real role-selected sleep action. Old expiry jobs see an obsolete lease. */
    fun goOfflineByChoice(characterId: String, now: Instant = Instant.now(),
                          nextChecks: JSONArray? = null): Boolean {
        val context = appContext ?: return false
        if (characterId.isBlank() || CompanionPresenceStore.isInCall(characterId) ||
            mutableStates.value[characterId] == null) return false
        val handoff = CompanionSleepHandoff.ensure(context, characterId, nextChecks, now)
        if (!handoff.ok) {
            CompanionPresenceStore.recordPerceptionAttempt(characterId,
                "自主休眠未执行：${handoff.reason}", now)
            return false
        }
        val wentOffline = synchronized(lock) {
            if (characterId.isBlank() || CompanionPresenceStore.isInCall(characterId))
                return@synchronized false
            val current = mutableStates.value[characterId] ?: return@synchronized false
            if (!current.isOnline(now)) {
                EmbodiedBodyRuntime.onPresenceSleep(characterId, current.onlineUntil)
                return@synchronized true
            }
            // Actual execution means awake, even if its owner has already
            // chosen to rest AFTER completion. Record the choice now; settle
            // the sleep clock only when the last real tool lease ends.
            if (!ChatGenerationActivity.isWorking(characterId) &&
                !isExpiryReviewRunning(characterId))
                EmbodiedBodyRuntime.onPresenceSleep(characterId, now)
            mutableStates.value = mutableStates.value + (characterId to current.copy(
                onlineUntil = now, reason = CompanionOnlineReason.SelfChosenSleep,
            ))
            // Do not cancel the active model worker that is executing this tool.
            lifePulseJobs.remove(characterId)?.cancel()
            expiryJobs.remove(characterId)?.cancel()
            persistLocked()
            true
        }
        if (wentOffline) appContext?.let(ProactivePerceptionScheduler::scheduleNextDue)
        return wentOffline
    }

    fun recordActivity(characterId: String, now: Instant = Instant.now()) {
        if (characterId.isBlank()) return
        if (characterId.startsWith("resident:")) {
            appContext?.let { renewResidentWindow(it, characterId, now) }
            return
        }
        synchronized(lock) {
            val previous = mutableStates.value[characterId]
                ?: CompanionOnlineState(characterId, now, CompanionOnlineReason.NewActivity)
            EmbodiedBodyRuntime.onPresenceWake(characterId, mutableStates.value[characterId], now)
            val updated = previous.copy(
                onlineUntil = maxOf(previous.onlineUntil, now.plus(onlineDuration)),
                reason = CompanionOnlineReason.NewActivity,
            )
            mutableStates.value = mutableStates.value + (characterId to updated)
            scheduleLifePulseLocked(characterId)
            persistLocked()
            scheduleExpiryLocked(characterId)
        }
    }

    fun wakeGroup(
        conversation: LuluConversation,
        trigger: String = "用户在群聊呼唤全员上线",
        now: Instant = Instant.now(),
    ) {
        val memberIds = conversation.groupChat?.members.orEmpty().map(LuluGroupMember::characterId).distinct()
            .filterNot { it.startsWith("resident:") }
        if (memberIds.isEmpty()) return
        synchronized(lock) {
            groupFocusUntil = groupFocusUntil + (conversation.id to now.plus(onlineDuration))
            memberIds.forEach { characterId ->
                val previous = mutableStates.value[characterId]
                EmbodiedBodyRuntime.onPresenceWake(characterId, previous, now)
                val state = (previous ?: CompanionOnlineState(characterId, now, CompanionOnlineReason.GroupWake)).copy(
                    onlineUntil = now.plus(onlineDuration),
                    reason = CompanionOnlineReason.GroupWake,
                )
                mutableStates.value = mutableStates.value + (characterId to state)
                scheduleLifePulseLocked(characterId)
                scheduleExpiryLocked(characterId)
            }
            persistLocked()
        }
        memberIds.forEach { characterId ->
            CharacterDevelopmentRuntime.resumePending(characterId)
            appContext?.let { ProactivePerceptionScheduler.scheduleOnline(it, characterId, trigger, collectMessages = true) }
        }
    }

    /**
     * A new USER bubble invites an immediate chat decision. A character's delivered
     * group bubble remains readable by the other members, but must not launch
     * another immediate generation for everyone who is online: that creates
     * unbounded A→B→A→B reply chains and makes the group permanently "typing".
     * Independent scheduled perception, explicit group wakes and real user
     * messages still give each role a fresh opportunity to speak.
     */
    internal fun startsImmediateChatReply(message: LuluChatMessage): Boolean =
        message.sender == LuluChatMessage.Sender.User &&
            message.status == LuluChatMessage.Status.Sent &&
            !message.id.startsWith("voice-")

    /**
     * Public-message transport decision, not a judgement of any character's intent.
     * Foreground presence is nullable after process restart until the lifecycle
     * reports a real visibility signal. Unknown is not proof of foreground:
     * keep the existing background delivery path rather than starting a
     * foreground group coordinator from a stale/absent observation.
     */
    internal fun shouldCoordinateGroupTurn(
        isGroup: Boolean, userMessage: Boolean, appVisible: Boolean?,
        inGroupCall: Boolean,
    ): Boolean = isGroup && userMessage && !inGroupCall

    /** Called after a chat or private activity event is durably appended. */
    fun onConversationMessage(conversation: LuluConversation, message: LuluChatMessage) {
        if (message.status != LuluChatMessage.Status.Sent) return
        if (conversation.groupChat == null && message.sender == LuluChatMessage.Sender.User) {
            // A real incoming user signal supersedes the pre-arranged goal
            // check, including inside a voice call. It is NOT proof the
            // longer-term goal is achieved or the user has forgiven the role.
            CharacterLifeStore.observeUserGoalEvidence(
                conversation.characterId, message.id, message.content, message.createdAt)
        }
        if (message.id.startsWith("voice-")) {
            val participants = conversation.groupChat?.members?.map(LuluGroupMember::characterId)
                ?: listOf(conversation.characterId)
            participants.forEach { recordActivity(it, message.createdAt) }
            return // Phone speech never enters the text reply queue.
        }
        // Group delivery is a phone inbox event, not an individual reply batch.
        // Only the owner's message opens the serial member perception job.
        if (conversation.groupChat != null) {
            if (message.sender == LuluChatMessage.Sender.User &&
                !com.jiacimu.lulu.LuluVoiceCallSession.isActiveForChat(conversation.id)) {
                appContext?.let { ProactivePerceptionScheduler.scheduleOwnerGroup(it, conversation.id) }
            }
            return
        }
        val now = message.createdAt
        // While the app is visible, an owner-written group bubble has ONE
        // coordinator, not simultaneous independent online generators for
        // every member. Calls and background deliveries keep their own paths.
        val coordinatedGroupTurn = shouldCoordinateGroupTurn(
            isGroup = conversation.groupChat != null,
            userMessage = message.sender == LuluChatMessage.Sender.User,
            appVisible = UserInteractionPresenceStore.state.value.appVisible,
            inGroupCall = conversation.groupChat?.members?.any {
                CompanionPresenceStore.isInCall(it.characterId)
            } == true,
        )
        if (message.sender == LuluChatMessage.Sender.User) {
            // Open the quiet window at the FIRST bubble even if the character is
            // still offline. Pressing the wake button later must reuse this
            // timestamp rather than pretending a new message arrived at wake.
            val readers = conversation.groupChat?.members.orEmpty().map(LuluGroupMember::characterId)
                .takeIf { it.isNotEmpty() } ?: listOf(conversation.characterId)
            // A stable spoken-name preference is a relationship fact, distinct from
            // a character's private contact remark. Only the addressee's genuine
            // one-to-one user message can update it.
            if (conversation.groupChat == null) {
                CharacterAddressPreference.observeUserMessage(
                    conversation.characterId, message.content, message.id
                )
            }
            // A connected call owns text replies to its own private conversation.
            // Do not start a second asynchronous QQ reply for the same message.
            if (conversation.groupChat == null &&
                com.jiacimu.lulu.LuluVoiceCallSession.isActiveForChat(conversation.id)) {
                recordActivity(conversation.characterId, now)
                return
            }
            if (!coordinatedGroupTurn) appContext?.let { context ->
                readers.distinct().filter(String::isNotBlank).forEach { reader ->
                    OnlineChatBatchStore.onUserBubble(context, reader, atMillis = now.toEpochMilli())
                }
            }
            // Incoming user content is an independent perception event, even when
            // the character was OFFLINE. The five-minute clock is an online lease,
            // never a cooldown for reading new messages. Do not enqueue here:
            // recipients below schedule one debounced worker for each reader.
            readers.distinct().filter(String::isNotBlank).forEach { reader ->
                if (reader.startsWith("resident:")) {
                    appContext?.let { renewResidentWindow(it, reader, now) }
                    return@forEach
                }
                wakeCharacter(
                    characterId = reader,
                    reason = CompanionOnlineReason.NewActivity,
                    trigger = "收到真实用户新消息",
                    perceiveNow = false,
                    now = now,
                )
            }
        }

        if (coordinatedGroupTurn) {
            com.jiacimu.lulu.GroupChatRoundCoordinator.schedule(conversation.id)
            return
        }

        // Per-role message delivery already writes independent witnessed history.
        // A group member's own reply is NOT another user prompt to all peers.
        // Otherwise a pair of characters can keep each other generating forever.
        // This gate affects only the immediate chat trigger, never the stored
        // message, group participation, later perception or autonomous activities.
        if (!startsImmediateChatReply(message)) return

        // Sending a message is a real expression, NOT an implicit decision to
        // stay online another five minutes. The expiry decision belongs to
        // the character's cognition, not to a chat append side effect.
        val members = conversation.groupChat?.members.orEmpty().map(LuluGroupMember::characterId).distinct()
        val recipients: List<String>
        synchronized(lock) {
            val focused = groupFocusUntil[conversation.id]?.isAfter(now) == true
            if (focused && members.isNotEmpty() &&
                message.sender == LuluChatMessage.Sender.User) {
                groupFocusUntil = groupFocusUntil + (conversation.id to now.plus(onlineDuration))
                members.filterNot { it.startsWith("resident:") }.forEach { characterId ->
                    val previous = mutableStates.value[characterId]
                    EmbodiedBodyRuntime.onPresenceWake(characterId, previous, now)
                    val state = (previous ?: CompanionOnlineState(characterId, now, CompanionOnlineReason.NewActivity)).copy(
                        onlineUntil = now.plus(onlineDuration),
                        reason = CompanionOnlineReason.NewActivity,
                    )
                    mutableStates.value = mutableStates.value + (characterId to state)
                    scheduleExpiryLocked(characterId)
                }
                persistLocked()
            }
            if (conversation.groupChat == null &&
                message.sender == LuluChatMessage.Sender.User &&
                isOnline(conversation.characterId, now)) {
                val current = mutableStates.value[conversation.characterId]
                if (current != null) {
                    val updated = current.copy(
                        onlineUntil = maxOf(current.onlineUntil, now.plus(onlineDuration)),
                        reason = CompanionOnlineReason.NewActivity,
                    )
                    mutableStates.value = mutableStates.value + (conversation.characterId to updated)
                    scheduleLifePulseLocked(conversation.characterId)
                    scheduleExpiryLocked(conversation.characterId)
                    persistLocked()
                }
            }
            recipients = if (conversation.groupChat != null) {
                members.filter { characterId ->
                    isOnline(characterId, now)
                }
            } else {
                listOf(conversation.characterId).filter { characterId -> isOnline(characterId, now) }
            }
        }
        recipients.forEach { characterId ->
            appContext?.let {
                ProactivePerceptionScheduler.scheduleOnline(
                    it,
                    characterId,
                    if (conversation.groupChat == null) "在线期间收到私聊新消息" else "在线期间群聊出现新消息",
                    collectMessages = true,
                    requiresUnread = true,
                )
            }
        }
    }

    /** Same-millisecond messages sent during a multi-bubble reply cannot be lost. */
    internal fun isUnreadAtCursor(
        id: String, timestamp: Instant, after: Instant?,
        cursorAt: Instant?, seenIds: Set<String>,
    ): Boolean = after == null || timestamp.isAfter(after) ||
        (timestamp == after && cursorAt == after && id !in seenIds)

    /**
     * Text sent before/during a voice call can be consumed by that same
     * character's spoken turn. Freeze only truly unread user messages from
     * this private conversation at the start of the phone model decision.
     * A subsequent text bubble or another scene must never be acknowledged
     * by an earlier call response.
     */
    internal fun pendingPrivateCallTextIds(
        characterId: String, conversationId: String, observedThrough: Instant,
    ): Set<String> {
        val conversation = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == conversationId && it.groupChat == null && it.characterId == characterId
        } ?: return emptySet()
        val unreadIds = unreadChatSnapshot(characterId).messageIds
        if (unreadIds.isEmpty()) return emptySet()
        return MigratedDomainStores.chat.messages(conversation.id).value.asSequence()
            .filter { it.id in unreadIds &&
                it.sender == LuluChatMessage.Sender.User &&
                it.status == LuluChatMessage.Status.Sent &&
                !it.createdAt.isAfter(observedThrough) }
            .map { it.id }.toSet()
    }

    fun unreadChatSnapshot(characterId: String, limit: Int = 30): CompanionUnreadSnapshot {
        val (acknowledged, unresolved) = synchronized(lock) {
            deliveredIdsLocked(characterId).toHashSet() to unresolvedReplyIdsLocked(characterId)
        }
        val state = mutableStates.value[characterId]
        val after = listOfNotNull(state?.lastSeenAt, state?.historyFloorAt).maxOrNull()
        val events = MigratedDomainStores.chat.conversations.value.asSequence()
            .filter { conversation ->
                conversation.groupChat?.members?.any { it.characterId == characterId } == true ||
                    (conversation.groupChat == null && conversation.characterId == characterId && !conversation.id.endsWith("-study-focus"))
            }
            .flatMap { conversation ->
                val deliveryCursor = synchronized(lock) {
                    deliveryCursorLocked(characterId, conversation.id)
                }
                val history = MigratedDomainStores.chat.messages(conversation.id).value
                val recalled = com.jiacimu.lulu.recalledMessageIds(history)
                history.asSequence()
                    .filter { message ->
                        message.status == LuluChatMessage.Status.Sent && message.id !in recalled &&
                            DigitalLifeProfileStore.allowsTimestamp(characterId, message.createdAt) &&
                            !message.id.startsWith("voice-") &&
                            message.sender != LuluChatMessage.Sender.System &&
                            // Legacy private role bubbles may lack authorCharacterId.
                            // Their conversation already establishes the author; never
                            // feed the role its own speech as fresh incoming evidence.
                            (message.sender != LuluChatMessage.Sender.Character ||
                                (conversation.groupChat != null && message.authorCharacterId != characterId)) &&
                            message.id !in acknowledged &&
                            ((conversation.groupChat == null && message.id in unresolved &&
                                (state?.historyFloorAt?.let { message.createdAt.isAfter(it) } != false)) ||
                                ((message.createdAt.toEpochMilli() > deliveryCursor.throughMillis ||
                                    (message.createdAt.toEpochMilli() == deliveryCursor.throughMillis &&
                                        message.id !in deliveryCursor.idsAtBoundary)) &&
                                    isUnreadAtCursor(message.id, message.createdAt, after,
                                        state?.lastSeenAt, state?.seenIdsAtLastSeenAt.orEmpty())))
                    }
                    .filter { message -> conversation.groupChat == null ||
                        SharedExperienceTimeline.eventsByIds(characterId, listOf("${message.id}:group:$characterId"))
                            .any { it.sessionId == conversation.id && it.source in setOf("message", "owner-on-behalf") } }
                    .map { message -> conversation to message }
            }
            .toList()
            .sortedBy { (_, message) -> message.createdAt }
            .let { ordered ->
                // An older failed turn must not disappear behind the ordinary recent-message cap.
                val recent = ordered.takeLast(limit)
                (ordered.filter { it.second.id in unresolved } + recent)
                    .distinctBy { it.second.id }.sortedBy { it.second.createdAt }
            }
        val text = events.joinToString("\n") { (conversation, message) ->
            val scene = conversation.groupChat?.name?.let { "群聊《$it》 groupId=${conversation.id}" } ?: "私聊"
            val speaker = when (message.sender) {
                LuluChatMessage.Sender.User -> UserProfileContext.displayLabel()
                LuluChatMessage.Sender.Character -> message.authorCharacterId
                    ?.let { MigratedDomainStores.characters.get(it).displayName }
                    .orEmpty().ifBlank { "角色" }
                LuluChatMessage.Sender.System -> "系统"
            }
            "- ${message.createdAt}｜$scene｜$speaker：${qqForwardContextText(message.content).take(600)}"
        }
        val newest = events.maxOfOrNull { (_, message) -> message.createdAt }
        return CompanionUnreadSnapshot(
            text, newest, events.mapTo(mutableSetOf()) { it.first.id },
            events.filter { it.second.createdAt == newest }.mapTo(mutableSetOf()) { it.second.id },
            events.filter { (_, message) ->
                message.sender == LuluChatMessage.Sender.User &&
                    com.jiacimu.lulu.decodeQqChatImage(message.content)?.sticker == false
            }.mapTo(mutableSetOf()) { it.second.id },
            events.mapTo(mutableSetOf()) { it.second.id },
            events.map { it.second.id }.filter { it in unresolved }.toSet(),
        )
    }

    /** Private incoming owner messages have their own urgent chat batch.
     * A passive unread group bubble must never suppress the five-minute wake. */
    fun hasUnreadPrivateOwnerMessage(characterId: String): Boolean {
        val unread = unreadChatSnapshot(characterId).messageIds
        return MigratedDomainStores.chat.conversations.value.any { conversation ->
            conversation.groupChat == null && conversation.characterId == characterId &&
                MigratedDomainStores.chat.messages(conversation.id).value.any {
                    it.id in unread && it.sender == LuluChatMessage.Sender.User
                }
        }
    }

    /** A snapshot is frozen BEFORE executing/model output; only its actual IDs are marked read. */
    fun markSeen(characterId: String, snapshot: CompanionUnreadSnapshot,
                 explicitlySettledReplyIds: Set<String> = emptySet()) {
        val seenThrough = snapshot.newestAt ?: return
        if (characterId.isBlank()) return
        synchronized(lock) {
            val current = mutableStates.value[characterId] ?: return
            // An unrelated seen cursor never clears unresolved replies. Only the
            // original model's explicit silence or matching delivery may settle them.
            val settled = explicitlySettledReplyIds.intersect(snapshot.messageIds)
            if (settled.isNotEmpty()) {
                val p = prefs ?: return
                val remaining = unresolvedReplyIdsLocked(characterId) - settled
                check(p.edit().putString(unresolvedReplyKey(characterId),
                    JSONArray(remaining.toList()).toString()).commit()) { "未完成回复状态保存失败" }
            }
            if (current.lastSeenAt != null && current.lastSeenAt.isAfter(seenThrough)) return
            val seenIds = if (current.lastSeenAt == seenThrough)
                current.seenIdsAtLastSeenAt + snapshot.newestIds else snapshot.newestIds
            mutableStates.value = mutableStates.value + (characterId to current.copy(
                lastSeenAt = seenThrough, seenIdsAtLastSeenAt = seenIds.take(100).toSet(),
            ))
            persistLocked()
        }
    }

    fun resetCharacter(characterId: String, now: Instant = Instant.now()) {
        if (characterId.isBlank()) return
        synchronized(lock) {
            expiryJobs.remove(characterId)?.cancel()
            lifePulseJobs.remove(characterId)?.cancel()
            mutableStates.value = mutableStates.value + (
                characterId to CompanionOnlineState(
                    characterId = characterId,
                    onlineUntil = now,
                    reason = CompanionOnlineReason.BackgroundPerception,
                    lastSeenAt = now,
                    historyFloorAt = now,
                )
            )
            val editor = prefs?.edit()?.remove(deliveredKey(characterId))
                ?.remove(unresolvedReplyKey(characterId))
            MigratedDomainStores.chat.conversations.value.forEach { conversation ->
                editor?.remove(deliveryCursorKey(characterId, conversation.id))
            }
            editor?.commit()
            persistLocked()
        }
    }

    /**
     * The role may go offline in five minutes, but its newly saved unresolved
     * thoughts should still receive one durable later decision opportunity.
     * Call after the character's private state has been durably committed.
     * It does not extend online time or automatically contact the user.
     */
    fun schedulePersistedConcernReview(characterId: String, now: Instant = Instant.now()) {
        val app = appContext ?: return
        if (!CharacterInnerLifeStore.needsPostOnlineReflection(characterId, now)) return
        val until = mutableStates.value[characterId]?.onlineUntil
        val remaining = until?.let { Duration.between(now, it).toMillis().coerceAtLeast(0L) } ?: 0L
        runCatching {
            ProactivePerceptionScheduler.scheduleEmotionalAftercare(
                app, characterId, delayMillis = remaining + 90_000L,
            )
        }
    }

    /**
     * Only the exact, still-current five-minute boundary may be evaluated.
     * Persist the claim BEFORE any paid model request. An older queued worker
     * cannot renew a character who received another message or a newer wake.
     */
    fun claimOnlineExpiry(characterId: String, expectedUntilMs: Long,
                          now: Instant = Instant.now()): Boolean = synchronized(lock) {
        val state = mutableStates.value[characterId] ?: return@synchronized false
        if (prefs == null || expectedUntilMs <= 0L ||
            state.onlineUntil.toEpochMilli() != expectedUntilMs ||
            now.isBefore(state.onlineUntil) ||
            state.reason == CompanionOnlineReason.SelfChosenSleep ||
            CompanionPresenceStore.isInCall(characterId) ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return@synchronized false
        if (ChatGenerationActivity.isWorking(characterId)) {
            // Record a real in-flight task even when Android delivers a
            // WorkManager backup late.
            if (!isExpiryReviewRunning(characterId))
                workDeferredExpiries[characterId] = expectedUntilMs
            return@synchronized false
        }
        val key = "expiry_decision_claim:$characterId"
        if (prefs?.getLong(key, Long.MIN_VALUE) == expectedUntilMs) return@synchronized false
        val claimed = prefs?.edit()?.putLong(key, expectedUntilMs)?.commit() == true
        if (claimed && now.isAfter(state.onlineUntil.plus(expiryDeliveryGrace))) {
            scope.launch {
                CompanionPresenceStore.recordPerceptionAttempt(characterId,
                    "在线窗口的后台评估投递过晚，未执行原到期复查", now)
                schedulePersistedConcernReview(characterId, now)
            }
            return@synchronized false
        }
        if (claimed) mutableExpiryReviews.value = mutableExpiryReviews.value +
            (characterId to expectedUntilMs)
        claimed
    }

    /** A model/executor call genuinely ended (or was cancelled). No invented
     * online status remains after it; a newer lease's review cannot be cleared
     * by an older worker's finally block.
     */
    fun finishOnlineExpiryReview(characterId: String, expectedUntilMs: Long) =
        synchronized(lock) {
            if (mutableExpiryReviews.value[characterId] != expectedUntilMs)
                return@synchronized
            mutableExpiryReviews.value = mutableExpiryReviews.value - characterId
            val now = Instant.now()
            val current = mutableStates.value[characterId]
            // Never mark a character sleeping before their final model and
            // tools have actually finished. If the model chose continue, its
            // newer onlineUntil protects it from this old expiry reviewer.
            if (current != null &&
                current.onlineUntil.toEpochMilli() == expectedUntilMs &&
                !ChatGenerationActivity.isWorking(characterId) &&
                !CompanionPresenceStore.isInCall(characterId)) {
                EmbodiedBodyRuntime.onPresenceSleep(characterId, now)
            }
        }

    /** Record a real model-authored sleep choice; execution continues awake
     * until the same role's current tool lease and expiry review finish.
     */
    internal fun acceptSleepAtExpiry(characterId: String, expectedUntilMs: Long): Boolean =
        synchronized(lock) {
            val current = mutableStates.value[characterId] ?: return@synchronized false
            if (current.onlineUntil.toEpochMilli() != expectedUntilMs ||
                mutableExpiryReviews.value[characterId] != expectedUntilMs) return@synchronized false
            mutableStates.value = mutableStates.value + (characterId to
                current.copy(reason = CompanionOnlineReason.SelfChosenSleep))
            persistLocked()
            true
        }

    /** Apply ONLY the character's own 'continue' decision, never a timer heuristic. */
    fun extendByOwnChoice(characterId: String, expectedUntilMs: Long, reason: String,
                          now: Instant = Instant.now()): Boolean = synchronized(lock) {
        val current = mutableStates.value[characterId] ?: return@synchronized false
        if (reason.isBlank() || current.onlineUntil.toEpochMilli() != expectedUntilMs ||
            mutableExpiryReviews.value[characterId] != expectedUntilMs ||
            current.reason == CompanionOnlineReason.SelfChosenSleep ||
            CompanionPresenceStore.isInCall(characterId)) return@synchronized false
        // New activity may already have awakened the character. If so, the stale
        // expiry cannot overwrite that session's purpose or expiry.
        // The expiry decision itself has a live generation lease: that
        // doesn't mean its old five-minute deadline was actually renewed.
        if (current.onlineUntil.isAfter(now)) return@synchronized false
        EmbodiedBodyRuntime.onPresenceWake(characterId, current, now)
        mutableStates.value = mutableStates.value + (characterId to current.copy(
            onlineUntil = now.plus(onlineDuration),
            reason = CompanionOnlineReason.SelfChosenExtension,
        ))
        persistLocked()
        scheduleLifePulseLocked(characterId)
        scheduleExpiryLocked(characterId)
        true
    }

    /**
     * Event-driven online awareness: new messages, true world/device events
     * and explicit commitments already use independent event/AlarmManager
     * scheduling. The five-minute expiry is the sole no-new-event appraisal
     * and lets the character choose to continue or sleep.
     *
     * Do not buy an extra generic model call every 150 seconds while the user
     * is asleep, or wake repeatedly just because a call remains connected.
     */
    private fun scheduleLifePulseLocked(characterId: String) {
        lifePulseJobs.remove(characterId)?.cancel()
    }

    private fun scheduleExpiryLocked(characterId: String) {
        expiryJobs.remove(characterId)?.cancel()
        // Resident windows expire by timestamp; planning and scheduled activity
        // are their only autonomous wake sources.
        if (characterId.startsWith("resident:")) return
        val until = mutableStates.value[characterId]?.onlineUntil ?: return
        // On cold start all existing expired windows (including the original
        // default offline state) are NOT fresh five-minute sessions. Their
        // previous durable worker may resume, but initialization itself must
        // never create a paid expiry model call.
        if (!until.isAfter(Instant.now())) return
        val waitMillis = Duration.between(Instant.now(), until).toMillis().coerceAtLeast(0L)
        // Persist a backup deadline for when Android kills the app process.
        // Each work has a boundary-specific identity; stale work only checks
        // the timestamp and never asks the model to renew an old session.
        if (until.isAfter(Instant.now())) {
            appContext?.let { context ->
                runCatching {
                    ProactivePerceptionScheduler.scheduleOnlineExpiryDecision(
                        context, characterId, until.toEpochMilli(),
                    )
                }
            }
        }
        expiryJobs[characterId] = scope.launch {
            delay(waitMillis + 50L)
            val ended = synchronized(lock) {
                val current = mutableStates.value[characterId]
                if (current == null || current.onlineUntil.toEpochMilli() != until.toEpochMilli() ||
                    CompanionPresenceStore.isInCall(characterId)) false
                else if (ChatGenerationActivity.isWorking(characterId) ||
                    isExpiryReviewRunning(characterId)) {
                    if (!isExpiryReviewRunning(characterId))
                        workDeferredExpiries[characterId] = until.toEpochMilli()
                    false
                } else {
                    // Defer the physical sleep settlement until the *same*
                    // expired role has decided continue/sleep or the appraisal
                    // fails. A bare timer is not an authored sleep decision.
                    if (!ProactivePerceptionPolicyStore.get(characterId).enabled)
                        EmbodiedBodyRuntime.onPresenceSleep(characterId, until)
                    mutableStates.value = mutableStates.value + (
                        // Keep the original persisted deadline: the background
                        // expiry worker must still recognize this same boundary.
                        characterId to current
                    )
                    lifePulseJobs.remove(characterId)?.cancel()
                    persistLocked()
                    expiryJobs.remove(characterId)
                    true
                }
            }
            if (ended) {
                appContext?.let { context ->
                    // Fast foreground path, competing safely with the durable work.
                    scope.launch {
                        runCatching {
                            ProactivePerceptionRuntime.runDueCycle(
                                context, trigger = "五分钟在线到期，自主决定继续醒着或休眠",
                                targetCharacterId = characterId, force = true,
                                preserveOffline = true, onlineExpiryAtMillis = until.toEpochMilli(),
                            )
                        }
                    }
                    runCatching { ProactivePerceptionScheduler.scheduleEmotionalAftercare(context, characterId) }
                }
            }
        }
    }

    private fun persistLocked() {
        prefs?.edit()
            ?.putString(KEY_STATES, encodeStates(mutableStates.value))
            ?.putString(KEY_GROUP_FOCUS, encodeGroupFocus(groupFocusUntil))
            ?.apply()
    }

    private fun encodeStates(states: Map<String, CompanionOnlineState>): String = JSONArray().apply {
        states.values.forEach { state ->
            put(JSONObject().apply {
                put("characterId", state.characterId)
                put("onlineUntil", state.onlineUntil.toEpochMilli())
                put("reason", state.reason.name)
                state.lastSeenAt?.let { put("lastSeenAt", it.toEpochMilli()) }
                if (state.seenIdsAtLastSeenAt.isNotEmpty())
                    put("seenIdsAtLastSeenAt", JSONArray(state.seenIdsAtLastSeenAt.toList()))
                state.historyFloorAt?.let { put("historyFloorAt", it.toEpochMilli()) }
            })
        }
    }.toString()

    private fun latestRelevantChatAt(characterId: String): Instant? =
        MigratedDomainStores.chat.conversations.value.asSequence()
            .filter { conversation ->
                conversation.groupChat?.members?.any { it.characterId == characterId } == true ||
                    (conversation.groupChat == null && conversation.characterId == characterId)
            }
            .flatMap { conversation -> MigratedDomainStores.chat.messages(conversation.id).value.asSequence() }
            .filter { it.status == LuluChatMessage.Status.Sent }
            .maxOfOrNull(LuluChatMessage::createdAt)

    private fun decodeStates(raw: String?): Map<String, CompanionOnlineState> = runCatching {
        val array = JSONArray(raw ?: "[]")
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val characterId = item.optString("characterId").trim()
                if (characterId.isBlank()) continue
                put(
                    characterId,
                    CompanionOnlineState(
                        characterId = characterId,
                        onlineUntil = Instant.ofEpochMilli(item.optLong("onlineUntil")),
                        reason = runCatching { CompanionOnlineReason.valueOf(item.optString("reason")) }
                            .getOrDefault(CompanionOnlineReason.BackgroundPerception),
                        lastSeenAt = item.optLong("lastSeenAt").takeIf { it > 0L }?.let(Instant::ofEpochMilli),
                        historyFloorAt = item.optLong("historyFloorAt").takeIf { it > 0L }?.let(Instant::ofEpochMilli),
                        seenIdsAtLastSeenAt = item.optJSONArray("seenIdsAtLastSeenAt")?.let { ids ->
                            (0 until ids.length()).mapNotNull { i ->
                                ids.optString(i).takeIf(String::isNotBlank)
                            }.toSet()
                        }.orEmpty(),
                    ),
                )
            }
        }
    }.getOrDefault(emptyMap())

    private fun encodeGroupFocus(values: Map<String, Instant>): String = JSONObject().apply {
        values.forEach { (groupId, until) -> put(groupId, until.toEpochMilli()) }
    }.toString()

    private fun decodeGroupFocus(raw: String?): Map<String, Instant> = runCatching {
        val json = JSONObject(raw ?: "{}")
        buildMap {
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                json.optLong(key).takeIf { it > 0L }?.let { put(key, Instant.ofEpochMilli(it)) }
            }
        }
    }.getOrDefault(emptyMap())
}

/**
 * A voluntary offline decision may release attention, never an accepted duty.
 * Existing dated alarms and role-owned linked plans are already durable successors.
 * An uncovered responsibility needs the SAME role decision to select its next
 * check time. No keyword parser, default timer, or second promise ledger.
 */
internal object CompanionSleepHandoff {
    data class Result(val ok: Boolean, val reason: String = "")

    fun uncovered(context: Context, characterId: String, now: Instant): List<CommitmentTask> =
        reviewCandidates(context, characterId, now).filter { it.dueAt != null }

    /** Undated duties do not force an alarm, but an explicitly chosen review
     * must reach the same real scheduler rather than be silently discarded. */
    private fun reviewCandidates(context: Context, characterId: String, now: Instant): List<CommitmentTask> {
        val linkedPlans = RoleDayScheduleStore.plans(context, characterId).asSequence()
            .filter { it.status == "planned" && it.dueAt.isAfter(now) }
            .map { it.commitmentTaskId }.filter(String::isNotBlank).toSet()
        return CommitmentTaskStore.active(characterId).filter { task ->
            // An undated ongoing responsibility lives in the durable duty
            // ledger and returns to attention at future natural awakenings.
            // It does not by itself authorize a forced alarm every sleep.
            // The role can still schedule a real review or activity when it
            // chooses an actual future step; dated promises remain protected.
            // An already-running executor owns its current action. Do not race
            // it by registering an independent copy before its real receipt.
            if (task.status == CommitmentTaskStatus.Running) return@filter false
            val alarmDue = task.nextCheckAt ?: task.dueAt
            val existingAlarm = task.linkedAlarmId != null &&
                alarmDue?.isAfter(now) == true &&
                com.jiacimu.lulu.system.LuluAlarmSystem.list().any {
                    it.id == task.linkedAlarmId && it.characterId == characterId &&
                        it.commitmentTaskId == task.id
                }
            !existingAlarm && task.id !in linkedPlans
        }
    }

    private data class NextCheck(
        val taskId: String,
        val threadId: String,
        val topicKey: String,
        val at: Instant,
        val reason: String,
    )

    private fun readChecks(checks: JSONArray?, now: Instant): List<NextCheck> {
        if (checks == null) return emptyList()
        return (0 until checks.length()).map { index ->
            val item = requireNotNull(checks.optJSONObject(index)) { "复查安排缺少有效条目" }
            val taskId = item.optString("taskId").trim()
            val threadId = item.optString("threadId").trim()
            val topicKey = item.optString("topicKey").trim().lowercase()
            require(listOf(taskId, threadId, topicKey).count(String::isNotBlank) == 1) {
                "每项复查须指明一个原责任 taskId、原挂心 threadId 或本轮新建挂心的 topicKey"
            }
            val at = runCatching { java.time.OffsetDateTime.parse(item.optString("at").trim()).toInstant() }
                .getOrNull()
            val reason = item.optString("reason").trim()
            require(at != null && at.isAfter(now.plusSeconds(60)) && reason.isNotBlank()) {
                "复查需要本人选择的未来时间、时区和理由"
            }
            NextCheck(taskId, threadId, topicKey, at, reason)
        }.also { planned ->
            require(planned.distinctBy { Triple(it.taskId, it.threadId, it.topicKey) }.size == planned.size) {
                "同一件事只需安排一次复查"
            }
        }
    }

    /** Validate the wire format before action; a new concern's ID only exists
     * once the same model turn has durably saved its private state. */
    fun proposalIssue(context: Context, characterId: String,
                      checks: JSONArray?, now: Instant): String? {
        val selected = runCatching { readChecks(checks, now) }
            .getOrElse { return it.message }
        val outstanding = uncovered(context, characterId, now).map(CommitmentTask::id).toSet()
        val taskIds = selected.map(NextCheck::taskId).filter(String::isNotBlank).toSet()
        val known = CommitmentTaskStore.snapshot(characterId).mapTo(mutableSetOf(), CommitmentTask::id)
        return if (taskIds.containsAll(outstanding) && known.containsAll(taskIds)) null
            else "nextChecks 未覆盖所有尚未交接的本人责任或引用了其他任务"
    }

    /** Write quiet concern reviews to the existing personal calendar and
     * obligation checks to the existing commitment scheduler. */
    @Synchronized
    fun ensure(context: Context, characterId: String, checks: JSONArray?,
               now: Instant = Instant.now()): Result {
        CommitmentTaskStore.initialize(context)
        com.jiacimu.lulu.system.LuluAlarmSystem.initialize(context)
        val candidates = reviewCandidates(context, characterId, now)
        val allChecks = runCatching { readChecks(checks, now) }.getOrElse {
            return Result(false, it.message.orEmpty())
        }
        val selected = allChecks.filter { it.taskId.isNotBlank() }.associateBy(NextCheck::taskId)
        val outstanding = candidates.filter { it.dueAt != null || it.id in selected }
        val knownTasks = CommitmentTaskStore.snapshot(characterId).mapTo(mutableSetOf(), CommitmentTask::id)
        if (outstanding.any { it.id !in selected } || !knownTasks.containsAll(selected.keys)) {
            return Result(false, "还有未交接的责任，或引用的任务不属于本人")
        }

        val concernChecks = allChecks.filter { it.taskId.isBlank() }
        if (concernChecks.isNotEmpty()) {
            val active = CharacterOpenConcernRuntime.active(
                CharacterInnerLifeStore.snapshot(characterId).optJSONArray("openConcerns"), now)
            val groundedIds = CharacterPerceptionContext.liveEvidenceIds(
                characterId, active.map { it.optString("evidenceId") })
            val reviews = concernChecks.map { check ->
                val concern = active.singleOrNull {
                    it.optString("evidenceId") in groundedIds &&
                        (if (check.threadId.isNotBlank()) it.optString("id") == check.threadId
                         else it.optString("topicKey") == check.topicKey)
                } ?: return Result(false, "尚未找到本人这条挂心的有效记录，复查未登记")
                concern to check
            }
            if (reviews.map { it.first.optString("id") }.distinct().size != reviews.size)
                return Result(false, "同一条挂心只需一次复查")
            val alreadyPlanned = RoleDayScheduleStore.futureConcernChecks(context, characterId, now)
            for ((concern, check) in reviews) {
                val threadId = concern.getString("id")
                if (threadId in alreadyPlanned) continue
                runCatching {
                    RoleDayScheduleStore.arrange(
                        context, characterId, "回看挂心 · " + concern.optString("focus").take(80),
                        ("回看缘由：" + check.reason).take(300),
                        check.at, now, selfInitiated = true, concernId = threadId,
                    )
                }.onFailure { return Result(false, "挂心复查未保存：${it.message.orEmpty().take(120)}") }
            }
        }
        // Sleep changes presence, not the lifetime of an unresolved objective.
        // Preserve authored plans; recover once for a recent actionable goal.
        if (ProactivePerceptionPolicyStore.get(characterId).enabled) {
            runCatching {
                CharacterInnerLifeStore.ensureMotiveSleepHandoff(characterId, now)
                RoleDayScheduleStore.ensureConcernSleepHandoff(context, characterId, now)
            }.onFailure {
                return Result(false, "目标休眠交接未保存：${it.message.orEmpty().take(100)}")
            }
        }
        if (outstanding.isEmpty()) return Result(true)
        val name = MigratedDomainStores.characters.get(characterId).displayName
        val created = mutableListOf<com.jiacimu.lulu.system.LuluAlarm>()
        for (task in outstanding) {
            val at = selected.getValue(task.id).at
            val scheduled = com.jiacimu.lulu.system.LuluAlarmSystem.create(
                characterId, name, at, "${task.goal.take(90)}（角色自主复查）",
                silentCallback = true, commitmentTaskId = task.id,
            ).getOrElse { error ->
                created.forEach { com.jiacimu.lulu.system.LuluAlarmSystem.cancel(it.id) }
                return Result(false, "复查闹钟未能持久保存：${error.message.orEmpty().take(110)}")
            }
            created += scheduled
        }
        // The owner may edit/cancel a promise while Android is registering alarms.
        // Never install an old choice over the newer revision.
        val fresh = CommitmentTaskStore.snapshot(characterId).associateBy(CommitmentTask::id)
        if (outstanding.any { task ->
                fresh[task.id]?.revision != task.revision ||
                    fresh[task.id]?.status?.isActive() != true
            }) {
            created.forEach { com.jiacimu.lulu.system.LuluAlarmSystem.cancel(it.id) }
            return Result(false, "后续安排保存前，原责任已经变化；请重新决策")
        }
        val committed = mutableListOf<Pair<CommitmentTask, com.jiacimu.lulu.system.LuluAlarm>>()
        outstanding.zip(created).forEach { (task, alarm) ->
            val roleReason = selected.getValue(task.id).reason
            val updated = CommitmentTaskStore.update(task.id) { old ->
                if (old.revision != task.revision || !old.status.isActive()) old
                else old.copy(
                    status = CommitmentTaskStatus.WaitingForFeedback,
                    nextCheckAt = alarm.triggerAt,
                    linkedAlarmId = alarm.id,
                    followUpKind = "verification",
                    lastActionResult = "上次执行：${old.lastActionResult.takeLast(85)}；" +
                        "角色休眠前已实际安排${alarm.triggerAt}复查；" +
                        "本人理由：${roleReason.take(100)}；目标仍未确认",
                )
            }
            if (updated?.linkedAlarmId != alarm.id) {
                created.forEach { com.jiacimu.lulu.system.LuluAlarmSystem.cancel(it.id) }
                committed.forEach { (original, savedAlarm) ->
                    CommitmentTaskStore.update(original.id) { current ->
                        if (current.linkedAlarmId != savedAlarm.id) current
                        else current.copy(
                            status = original.status, linkedAlarmId = original.linkedAlarmId,
                            nextCheckAt = original.nextCheckAt, followUpKind = original.followUpKind,
                            lastActionResult = original.lastActionResult,
                        )
                    }
                }
                return Result(false, "保存时原责任已改变，休眠交接未完成")
            }
            committed += task to alarm
        }
        committed.forEach { (original, savedAlarm) ->
            original.linkedAlarmId?.takeIf { it != savedAlarm.id }
                ?.let(com.jiacimu.lulu.system.LuluAlarmSystem::cancel)
        }
        return Result(true, "未完成责任已有实际持久复查闹钟")
    }
}
