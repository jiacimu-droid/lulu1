package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** A daily id survives rollover; revision also changes on a normal delivery receipt.
 * Keep only the stable identity of this occurrence and its actual attempt. */
internal data class IncomingCallOccurrence(
    val id: String, val role: String, val createdAt: Instant, val dueAt: Instant?,
    val repeat: String, val executionToken: String?,
) {
    constructor(task: CommitmentTask) : this(task.id, task.characterId, task.createdAt, task.dueAt,
        task.repeat, task.executionToken)

    fun matches(task: CommitmentTask) = task.status.isActive() && this == IncomingCallOccurrence(task)

    // Sidecar, not a change to the old invitation payload. Bind it to exactly
    // one invitation so an old writer cannot reuse a previous offer's proof.
    fun stamp(invitation: String): String = JSONArray().put(invitation).put(id).put(role)
        .put(createdAt.toString()).put(dueAt?.toString() ?: JSONObject.NULL)
        .put(repeat).put(executionToken ?: JSONObject.NULL).toString()
}

data class ProactiveIncomingCall(
    val characterId: String,
    val conversationId: String,
    val reason: String,
    val createdAt: Instant,
    val expiresAt: Instant,
    val commitmentTaskId: String? = null,
    /** Explicit character choice. Existing saved invitations remain voice calls. */
    val mediaMode: String = "voice",
    /** Two offers may share role, task, reason and the same millisecond. */
    val invitationId: String = java.util.UUID.randomUUID().toString(),
) {
    init { require(mediaMode == "voice" || mediaMode == "video") }
    fun active(now: Instant = Instant.now()): Boolean = expiresAt.isAfter(now)

    // Process-local witness only. Do not change the invitation wire format or
    // infer an old invitation's occurrence from the current row on restore.
    internal var wakeAtOffer: CommitmentTask? = null
        private set

    internal var occurrence: IncomingCallOccurrence? = null
        private set

    internal fun matchesTask(task: CommitmentTask): Boolean =
        task.id == commitmentTaskId && task.characterId == characterId && occurrence?.matches(task) == true

    internal fun bindTask(restored: Boolean, stamp: String? = null, claimed: CommitmentTask? = null): Boolean {
        val id = commitmentTaskId ?: return claimed == null
        val task = CommitmentTaskStore.tasks.value.singleOrNull {
            it.id == id && it.characterId == characterId && it.status.isActive()
        } ?: return false
        val identity = IncomingCallOccurrence(task)
        if (claimed != null && (claimed.status != CommitmentTaskStatus.Running ||
                task.status != CommitmentTaskStatus.Running || !identity.matches(claimed))) return false
        if (restored) {
            if (stamp != null) {
                if (stamp != identity.stamp(invitationId)) return false
            } else {
                // Pre-upgrade daily rows reuse an id; no evidence of which day rang.
                if (task.repeat != "once" || task.createdAt.truncatedTo(ChronoUnit.MILLIS) > createdAt ||
                    task.dueAt == null || task.dueAt.truncatedTo(ChronoUnit.MILLIS) > createdAt ||
                    task.status !in setOf(CommitmentTaskStatus.Running, CommitmentTaskStatus.WaitingForFeedback))
                    return false
            }
        } else {
            wakeAtOffer = task.takeIf {
                it.dueAt != null && it.deliveryAction == "start_call" && it.requiresWakeFeedback() &&
                    it.promiseKind != "long_term_supervision" && WakeGoalVerification.eligibleToComplete(it, createdAt)
            }
        }
        occurrence = identity
        return true
    }

    internal fun isCurrent() = commitmentTaskId == null || CommitmentTaskStore.tasks.value.any(::matchesTask)
}

/** Durable hand-off between background autonomous actions, notifications and the chat/call UI. */
object ProactiveIncomingCallStore {
    private const val PREFS_NAME = "lulu_incoming_call_v1"
    private const val KEY_PENDING = "pending"
    private const val KEY_OCCURRENCE = "pending_occurrence"
    private val lifetime = Duration.ofMinutes(2)
    private var prefs: android.content.SharedPreferences? = null
    private var application: Context? = null
    private val mutablePending = MutableStateFlow<ProactiveIncomingCall?>(null)
    private data class Resolution(val early: IncomingCallOccurrence?, val outcome: CallOutcome)
    private val resolvedTaskCalls = mutableMapOf<String, Resolution>()
    val pending: StateFlow<ProactiveIncomingCall?> = mutablePending.asStateFlow()

    // No task lock for independent calls. Task recovery only reads pending.value,
    // never the synchronized incoming store in the reverse direction.
    private inline fun <T> withTaskLock(call: ProactiveIncomingCall?, block: () -> T): T =
        if (call?.commitmentTaskId == null) block() else synchronized(CommitmentTaskStore, block)

    @Synchronized
    fun initialize(context: Context) {
        val currentApplication = context.applicationContext
        if (prefs != null && application === currentApplication) return
        // A long-lived runtime Store must not mix a new application's
        // notification context with the previous application's pending-call
        // preferences. Restore only offers actually saved by this application.
        if (prefs != null) {
            com.jiacimu.lulu.LuluCallRingtone.stopIncoming()
            mutablePending.value = null
            resolvedTaskCalls.clear()
        }
        application = currentApplication
        prefs = currentApplication.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = decode(prefs?.getString(KEY_PENDING, null))
        if (saved?.commitmentTaskId != null) CommitmentTaskStore.initialize(currentApplication)
        withTaskLock(saved) {
            mutablePending.value = saved?.takeIf {
                val stamp = runCatching { prefs?.getString(KEY_OCCURRENCE, null) }.getOrDefault("")
                it.bindTask(restored = true, stamp = stamp)
            }
            if (saved != null && mutablePending.value == null) {
                // A discarded invitation is not a missed call, refusal or fresh attempt.
                ProactivePerceptionRuntime.cancelCallNotification(currentApplication, saved.conversationId)
            }
            mutablePending.value?.takeIf { it.active() }?.let { call ->
                com.jiacimu.lulu.LuluCallRingtone.startIncoming(context, call.invitationId,
                    Duration.between(Instant.now(), call.expiresAt).toMillis())
            }
        }
        if (mutablePending.value == null) prefs?.edit()?.remove(KEY_PENDING)?.remove(KEY_OCCURRENCE)?.apply()
        else reconcileExpired()
    }

    @Synchronized fun offer(
        context: Context,
        characterId: String,
        conversationId: String,
        reason: String,
        now: Instant = Instant.now(),
        commitmentTaskId: String? = null,
        mediaMode: String = "voice",
        claimedTask: CommitmentTask? = null,
    ): ProactiveIncomingCall {
        require(mediaMode == "voice" || mediaMode == "video") { "来电类型必须是 voice 或 video" }
        initialize(context)
        reconcileExpired(now)
        val call = ProactiveIncomingCall(
            characterId = characterId,
            conversationId = conversationId,
            reason = reason.trim().take(300),
            createdAt = now,
            expiresAt = now.plus(lifetime),
            commitmentTaskId = commitmentTaskId,
            mediaMode = mediaMode,
        )
        if (commitmentTaskId != null) CommitmentTaskStore.initialize(context)
        check(call.bindTask(restored = false, claimed = claimedTask)) { "原来电约定已变化，未拨号" }
        // Never silently erase a previous invitation when two calls overlap.
        mutablePending.value?.let { previous ->
            check(previous.active(now)) { "过期来电未能保存回执，不能覆盖原始记录" }
            if (previous.isCurrent()) recordUnconnectedCall(previous, "replaced")
            clear(previous)
            resolve(previous, CallOutcome.Replaced)
        }
        withTaskLock(call) {
            check(call.isCurrent()) { "原来电约定已变化，未拨号" }
            val edit = prefs!!.edit().putString(KEY_PENDING, encode(call))
                .putString(KEY_OCCURRENCE, call.occurrence?.stamp(call.invitationId))
            check(edit.commit()) { "来电状态未能保存" }
            commitmentTaskId?.let(resolvedTaskCalls::remove)
            mutablePending.value = call
            com.jiacimu.lulu.LuluCallRingtone.startIncoming(context, call.invitationId, lifetime.toMillis())
        }
        return call
    }

    fun activeFor(conversationId: String, now: Instant = Instant.now()): ProactiveIncomingCall? {
        val call = mutablePending.value ?: return null
        if (!call.active(now)) {
            reconcileExpired(now)
            return null
        }
        return call.takeIf { it.conversationId == conversationId && it.isCurrent() }
    }

    /** No UI lifecycle dependency: resolve once as part of publishing Connected.
     * A failed/stale transition leaves the pending invitation untouched. */
    @Synchronized internal fun confirmConnection(
        call: ProactiveIncomingCall,
        publish: () -> Boolean,
    ): Boolean {
        val current = mutablePending.value?.takeIf { it == call } ?: return false
        withTaskLock(current) {
            if (!current.active() || !current.isCurrent() || !publish()) return false
        }
        respond(current, answered = true)
        return true
    }

    @Synchronized internal fun silenceIfCurrent(call: ProactiveIncomingCall) {
        if (mutablePending.value == call) com.jiacimu.lulu.LuluCallRingtone.stopIncoming()
    }

    @Synchronized fun respond(call: ProactiveIncomingCall, answered: Boolean) {
        val current = mutablePending.value?.takeIf { it == call } ?: return
        // User refusal is not a timeout, nor a successfully connected call.
        // A storage error must never trap the owner behind an unclosable
        // incoming-call overlay. Other outcomes retry before clearing instead.
        if (!answered) runCatching { recordUnconnectedCall(call, "declined") }
            .onFailure { android.util.Log.w("LuluIncomingCall", "未能保存拒接回执", it) }
        clear(current)
        resolve(current, if (answered) CallOutcome.Connected else CallOutcome.Declined)
        if (!answered && current.isCurrent()) WakeMusicCoordinator.onDeclinedCall(
            application, call.characterId, call.commitmentTaskId,
        )
    }

    private fun resolve(call: ProactiveIncomingCall, outcome: CallOutcome) {
        val occurrence = call.occurrence ?: return
        val early = CommitmentCallFeedback.resolve(occurrence, outcome) ?: return
        if (early || outcome.answered != null)
            resolvedTaskCalls[occurrence.id] = Resolution(occurrence.takeIf { early }, outcome)
    }

    @Synchronized fun responseForTask(taskId: String): Boolean? = resolvedTaskCalls[taskId]?.outcome?.answered

    /** Only a response received while this exact claim was Running needs replay. */
    @Synchronized internal fun reconcileResponse(claimed: CommitmentTask) {
        val response = resolvedTaskCalls[claimed.id] ?: return
        val occurrence = response.early?.takeIf { it.matches(claimed) } ?: return
        if (CommitmentCallFeedback.resolve(occurrence, response.outcome) != true)
            resolvedTaskCalls[claimed.id] = response.copy(early = null)
    }

    /** Reconciled both by the visible UI and when a background alarm fires. */
    @Synchronized fun reconcileExpired(now: Instant = Instant.now()) {
        val call = mutablePending.value?.takeIf { !it.active(now) } ?: return
        if (!call.isCurrent()) return clear(call)
        // Persist a deduplicated real outcome BEFORE deleting the only pending
        // snapshot. If chat storage fails, leave the expired offer for retry.
        if (runCatching { recordUnconnectedCall(call, "expired") }
                .onFailure { android.util.Log.w("LuluIncomingCall", "未能保存未接来电，保留待恢复", it) }
                .isFailure) return
        clear(call)
        resolve(call, CallOutcome.TimedOut)
        if (call.isCurrent()) WakeMusicCoordinator.onMissedCall(application, call.characterId, call.commitmentTaskId)
    }

    @Synchronized fun clear(call: ProactiveIncomingCall? = null) {
        val current = mutablePending.value
        if (call != null && current != call) return
        mutablePending.value = null
        prefs?.edit()?.remove(KEY_PENDING)?.remove(KEY_OCCURRENCE)?.commit()
        current?.let { active -> application?.let { ProactivePerceptionRuntime.cancelCallNotification(it, active.conversationId) } }
        com.jiacimu.lulu.LuluCallRingtone.stopIncoming()
    }

    /** A phone offer never proves the Android banner or ringtone was delivered.
     * A system receipt enters the existing chat + shared experience timeline,
     * without paying for another autonomous model turn.
     */
    private fun recordUnconnectedCall(call: ProactiveIncomingCall, outcome: String) {
        val context = application ?: error("主动来电上下文未初始化")
        MigratedDomainStores.chat.initialize(context)
        val conversation = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == call.conversationId && it.groupChat == null && it.characterId == call.characterId
        } ?: return // Do not resurrect a deleted conversation.
        val time = DateTimeFormatter.ofPattern("M月d日 HH:mm")
            .withZone(ZoneId.systemDefault()).format(call.createdAt)
        val media = if (call.mediaMode == "video") "视频" else "语音"
        val detail = when (outcome) {
            "declined" -> "已拒接（用户选择拒接，未建立通话）"
            "replaced" -> "未接通（被下一通来电替换）"
            else -> "未接通（来电邀请超时，无接听记录）"
        }
        val fact = "[共同活动] $time ${conversation.title}发起的${media}来电${detail}；手机来电通知实际显示与否尚未确认"
        MigratedDomainStores.chat.appendSystemReceipt(
            call.conversationId,
            "incoming-call-unconnected-${call.characterId}-${call.createdAt.toEpochMilli()}" +
                if (call.invitationId.startsWith("legacy:")) "" else "-${call.invitationId}",
            fact,
        )
    }

    private fun encode(call: ProactiveIncomingCall): String = JSONObject()
        .put("characterId", call.characterId)
        .put("conversationId", call.conversationId)
        .put("reason", call.reason)
        .put("createdAt", call.createdAt.toEpochMilli())
        .put("expiresAt", call.expiresAt.toEpochMilli())
        .put("commitmentTaskId", call.commitmentTaskId ?: JSONObject.NULL)
        .put("mediaMode", call.mediaMode)
        .put("invitationId", call.invitationId)
        .toString()

    private fun decode(raw: String?): ProactiveIncomingCall? = runCatching {
        val json = JSONObject(raw ?: return@runCatching null)
        val characterId = json.optString("characterId").trim()
        val conversationId = json.optString("conversationId").trim()
        if (characterId.isBlank() || conversationId.isBlank()) return@runCatching null
        ProactiveIncomingCall(
            characterId = characterId,
            conversationId = conversationId,
            reason = json.optString("reason").trim(),
            createdAt = Instant.ofEpochMilli(json.optLong("createdAt")),
            expiresAt = Instant.ofEpochMilli(json.optLong("expiresAt")),
            commitmentTaskId = if (json.isNull("commitmentTaskId")) null
                else json.optString("commitmentTaskId").takeIf(String::isNotBlank),
            mediaMode = json.optString("mediaMode", "voice").takeIf { it == "video" } ?: "voice",
            invitationId = json.optString("invitationId").takeIf { it.isNotBlank() && it != "null" }
                ?: "legacy:$characterId:$conversationId:${json.optLong("createdAt")}",
        )
    }.getOrNull()
}
