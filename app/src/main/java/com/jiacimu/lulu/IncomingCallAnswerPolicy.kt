package com.jiacimu.lulu

import com.jiacimu.lulu.data.CharacterSettings
import com.jiacimu.lulu.data.CommitmentTask
import com.jiacimu.lulu.data.LuluConversation
import com.jiacimu.lulu.data.ProactiveIncomingCall
import com.jiacimu.lulu.data.isActive
import com.jiacimu.lulu.data.ProactiveIncomingCallStore
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A retry gets a fresh attempt. Nothing here is restored as a connected call. */
internal class IncomingAnswer(
    val invitation: ProactiveIncomingCall,
    val experienceId: String,
    private val dialAtMillis: Long,
) {
    fun owns(state: LuluVoiceCallState): Boolean =
        state.incomingAnswer === this && experienceId.isNotBlank() &&
            state.callExperienceId == experienceId &&
            state.conversationId == invitation.conversationId &&
            state.characterId == invitation.characterId &&
            state.incomingCommitmentTaskId == invitation.commitmentTaskId &&
            state.incomingReason == invitation.reason

    suspend fun awaitLoss(now: Instant, elapsed: Long) {
        withTimeoutOrNull(remaining(now, elapsed)) {
            ProactiveIncomingCallStore.pending.first { it != invitation }
        }
    }

    /** Keep the existing 30-second connection timeout, not a new call/goal limit. */
    fun remaining(now: Instant, elapsed: Long): Long {
        val age = elapsed - dialAtMillis
        if (age !in 0L until 30_000L || !invitation.active(now)) return 0
        return minOf(30_000L - age, Duration.between(now, invitation.expiresAt).toMillis())
    }
}

internal object IncomingCallAnswerPolicy {
    // Check the original recipient and the same per-role setting as start_call.
    // Reviews and deadlines are not new validity limits on the underlying goal.
    fun recipientAvailable(
        call: ProactiveIncomingCall, role: CharacterSettings?, chats: List<LuluConversation>,
        tasks: List<CommitmentTask>,
    ): Boolean {
        if (role == null || role.characterId != call.characterId || !role.contactPolicy.proactiveCallsEnabled)
            return false
        if (chats.none { it.id == call.conversationId && it.characterId == role.characterId && it.groupChat == null })
            return false
        val taskId = call.commitmentTaskId ?: return true
        return tasks.any { it.id == taskId && it.characterId == role.characterId && it.status.isActive() }
    }

    /** Android may deliver an old permission result after the UI has been recreated. */
    fun permissionTarget(
        invitationId: String?, sessionEpoch: String?, pending: ProactiveIncomingCall?,
        currentEpoch: String, granted: Boolean, now: Instant = Instant.now(),
    ): ProactiveIncomingCall? = pending?.takeIf {
        granted && it.invitationId == invitationId && it.active(now) && sessionEpoch == currentEpoch
    }

    fun genuinelyConnected(
        invited: ProactiveIncomingCall,
        pending: ProactiveIncomingCall?,
        actual: LuluVoiceCallState,
        now: Instant = Instant.now(),
    ): Boolean {
        val answer = actual.incomingAnswer ?: return false
        return pending == invited && invited.active(now) && answer.invitation == invited &&
            answer.owns(actual) && actual.phase == CallPhase.Connected && actual.callStartedAt != null
    }

    /** Called by both the system timer and the first provider-ready callback.
     * The store serializes this small CAS with replacement, refusal and expiry.
     * No recording, model call, timer, window or opening runs under that lock. */
    fun connect(
        answer: IncomingAnswer,
        state: MutableStateFlow<LuluVoiceCallState>,
        ready: LuluVoiceCallState,
        permitted: () -> Boolean,
        elapsed: () -> Long,
    ): Boolean = ProactiveIncomingCallStore.confirmConnection(answer.invitation) {
        val dialing = state.value
        if (dialing.phase != CallPhase.Dialing || !answer.owns(dialing) ||
            ready.incomingAnswer !== answer || !permitted()) return@confirmConnection false
        val now = Instant.now()
        if (answer.remaining(now, elapsed()) <= 0L) return@confirmConnection false
        val connected = ready.copy(phase = CallPhase.Connected, callStartedAt = now, everConnected = true)
        genuinelyConnected(answer.invitation, ProactiveIncomingCallStore.pending.value, connected, now) &&
            state.compareAndSet(dialing, connected)
    }

    /** No end-of-call side effects or post-call appraisals for an unanswered attempt. */
    fun retire(
        answer: IncomingAnswer,
        state: MutableStateFlow<LuluVoiceCallState>,
        message: String,
    ): Boolean {
        val call = state.value
        if (call.phase !in setOf(CallPhase.Dialing, CallPhase.Ready) || !answer.owns(call)) return false
        return state.compareAndSet(call, LuluVoiceCallState(incomingAnswer = answer, errorMessage = message))
    }
}
