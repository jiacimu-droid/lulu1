package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluVoiceCallState
import java.time.Instant

/**
 * Delivering a ringtone or talking is a recorded *attempt*; only clear user
 * confirmation can finish the wake-up goal. Silence is not proof of sleep.
 */
// @LOCKED-LOGIC [L-01] 未确认醒来不得结案。
// @LOCKED-LOGIC [L-03] 仅真实用户确认完成，不能撤销未来尚未到期的叫醒。
internal object WakeGoalVerification {
    /** Only confirm an already due or attempted wake-up; do not cancel future alarms. */
    internal fun eligibleToComplete(task: CommitmentTask, now: Instant): Boolean =
        task.isWakeResponsibility() && task.isCurrentResponsibility(now) &&
            (task.dueAt == null || !task.dueAt.isAfter(now)) &&
            (task.attemptCount > 0 || task.dueAt != null)

    /** Compatibility for the old unscoped wake=confirmed signal, not a second
     * way to select tasks. Ordinary calls still have the explicit complete tool. */
    fun confirmFromModel(
        characterId: String, callId: String, call: LuluVoiceCallState,
        turn: List<SharedTimelineEvent>, explanation: String, view: CommitmentProofView,
    ): Boolean {
        val answer = call.incomingAnswer ?: return false
        if (!call.connected || !answer.owns(call) || call.characterId != characterId ||
            call.callExperienceId != callId) return false
        val connectedAt = call.callStartedAt ?: return false
        val offered = answer.invitation.wakeAtOffer ?: return false
        val task = view.tasks.singleOrNull { it.id == offered.id && it.characterId == characterId }
            ?: return false
        // A recurring task uses the same ID on different days. Call/audio
        // receipts can legitimately change status and revision after offer.
        if (task.dueAt != offered.dueAt || task.createdAt != offered.createdAt ||
            task.goal != offered.goal || task.completionCondition != offered.completionCondition ||
            task.deliveryAction != offered.deliveryAction || task.promiseKind != offered.promiseKind ||
            task.verificationMode != offered.verificationMode || task.repeat != offered.repeat ||
            task.status == CommitmentTaskStatus.NeedsClarification) return false
        val report = turn.singleOrNull() ?: return false
        if (report.channel != "电话" || report.sessionId != call.conversationId ||
            !report.id.startsWith("voice-$callId-user-") ||
            report.occurredAt.toEpochMilli() < connectedAt.toEpochMilli() ||
            !eligibleToComplete(task, report.occurredAt)) return false
        val result = CommitmentOutcomeVerification.settle(
            task, listOf(report.id), explanation, view, offered.dueAt)
        if (!result.accepted) return false
        CommitmentTaskStore.advanceCompletedDaily(task.id)
        return true
    }
}
