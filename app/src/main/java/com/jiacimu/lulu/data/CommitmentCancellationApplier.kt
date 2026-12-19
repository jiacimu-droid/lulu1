package com.jiacimu.lulu.data

import com.jiacimu.lulu.data.CommitmentCancellation.Origin
import java.time.Instant

/** Only the originating turn can supply a user's words. The role interprets their
 * meaning and scope; the executor checks the author, version and exact original. */
internal suspend fun applyCommitmentCancellation(
    characterId: String,
    turnId: String,
    sourceIds: List<String>,
    draft: CommitmentTaskDraft,
    view: CommitmentProofView?,
): CommitmentDraftOutcome {
    fun failed(note: String) = CommitmentDraftOutcome(draft.action, draft.goal, null, note)
    val task = CommitmentTaskStore.active(characterId).singleOrNull {
        it.characterId == characterId && it.id == draft.targetTaskId
    } ?: return failed("没有选中本人原约定 ID，未取消")
    val skip = draft.action == "skip_occurrence"
    val due = draft.dueAt
    if (draft.needsClarification || (view != null && task !in view.tasks) ||
        (!skip && due != null && due != task.dueAt))
        return failed("原约定、时刻或条件已变化或不明确，未取消")
    if (skip && (task.repeat != "daily" || due == null))
        return failed("没有匹配到该角色的确切每日轮次，保留原安排")

    val now = Instant.now()
    fun save(decision: CommitmentCancellation): CommitmentTask? = if (skip)
        CommitmentTaskStore.skipDailyOccurrence(characterId, task.id, requireNotNull(due),
            emptyList(), now, decision, task)
    else CommitmentTaskStore.cancelIfUnchanged(task, decision)

    val saved = when (draft.cancelBy) {
        "character" -> {
            if (draft.verificationReason.isBlank()) return failed("角色自主取消缺少本人理由，保留原安排")
            save(CommitmentCancellation(Origin.Character, draft.verificationReason, now, turnId))
        }
        "user", null -> {
            // Compatibility for the old format requires a real turn and an
            // explanation too. It cannot establish who made the decision.
            val legacy = draft.cancelBy == null
            if (legacy && (draft.verificationReason.isBlank() || draft.evidenceQuote.isNotBlank()))
                return failed("未指明取消来源和理由，保留原安排")
            if (!legacy && draft.evidenceQuote.isBlank())
                return failed("缺少本轮用户明确停止的原话，保留原安排")
            val events = CommitmentOutcomeVerification.visibleEvidence(
                SharedExperienceTimeline.eventsByIds(characterId, sourceIds), view?.unavailable.orEmpty())
            val witness = events.lastOrNull { event ->
                event.characterId == characterId && event.source == "message" &&
                    event.evidenceKind == EventEvidenceKind.UserStatement &&
                    (event.taskId.isBlank() || event.taskId == task.id) &&
                    (view == null || view.evidence.firstOrNull { it.id == event.id } == event) &&
                    // A fragment can omit a negation or correction. Compare
                    // the exact original, without interpreting its meaning.
                    (legacy || event.content.trim() == draft.evidenceQuote.trim()) &&
                    TimelineStatementOwnership.involvesUser(event)
            } ?: return failed("未核对到本轮用户停止的原始消息，未取消")
            var result: CommitmentTask? = null
            SharedExperienceTimeline.commitIfEvidenceUnchanged(characterId, listOf(witness)) {
                if (TimelineStatementOwnership.involvesUser(witness)) {
                    // Link the original instead of copying private words into
                    // every receipt and keeping them around after a recall.
                    result = save(CommitmentCancellation(
                        if (legacy) Origin.Unspecified else Origin.UserStatement,
                        if (legacy) draft.verificationReason else "", now, turnId, witness.id))
                }
            }
            result
        }
        else -> return failed("取消来源无效，保留原安排")
    } ?: return failed("约定、证据或每日轮次已变化，未取消")
    CommitmentLexiconSync.syncTask(saved)
    // Replay must not relabel an earlier skip with a new explanation.
    val note = if (skip) {
        val attempt = saved.dailyAttempts.single { it.dueAt == due && it.status == DAILY_SKIP_STATUS }
        "$due：${attempt.cancellation?.receipt(occurrence = true) ?: attempt.readableResult()}"
    } else saved.readableLastResult()
    return CommitmentDraftOutcome(draft.action, draft.goal, saved.id, note)
}
