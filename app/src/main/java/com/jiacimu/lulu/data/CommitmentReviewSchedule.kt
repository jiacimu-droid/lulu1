package com.jiacimu.lulu.data

import com.jiacimu.lulu.system.LuluAlarmSystem
import java.time.Instant

/** A model-selected result check retains the original goal, date and attempt budget. */
internal suspend fun scheduleCommitmentReview(characterId: String, draft: CommitmentTaskDraft,
    now: Instant = Instant.now(), proofView: CommitmentProofView? = null): CommitmentDraftOutcome {
    fun failed(note: String) = CommitmentDraftOutcome("review", draft.goal, null, note)
    val task = CommitmentTaskStore.active(characterId).firstOrNull { it.id == draft.targetTaskId }
        ?: return failed("没有找到本角色仍未完成的原任务")
    // A daily id can now belong to tomorrow's occurrence, even with the
    // same revision after a replacement. Check the row the role actually saw.
    if (proofView != null && task !in proofView.tasks)
        return failed("原任务或轮次已变化；保留当前安排")
    val requested = draft.dueAt ?: return failed("结果复查缺少角色选定的明确ISO时间")
    if (!requested.isAfter(now) || draft.verificationReason.isBlank())
        return failed("结果复查需要未来时间及本人的具体理由")
    if (task.status == CommitmentTaskStatus.Scheduled &&
        task.linkedAlarmId != null && task.followUpKind.isBlank())
        return failed("这轮原定提醒还未执行；不会用复查覆盖原定提醒")
    if (task.status == CommitmentTaskStatus.Running)
        return failed("原任务执行器仍在运行，等待实际回执后再安排复查")
    if (!task.retainsUnverifiedResponsibility()) return failed("只有已接下的责任可以安排结果复查")
    val at = task.boundResultReview(requested, now)
        ?: return failed("复查时间过近，未改变原安排；当前=$now，原请求=$requested")
    if (task.followUpKind == "verification" && task.nextCheckAt == at &&
        LuluAlarmSystem.list().any { it.id == task.linkedAlarmId &&
            it.characterId == characterId && it.commitmentTaskId == task.id && it.triggerAt == at })
        return CommitmentDraftOutcome("review", task.goal, task.id, "相同结果复查已保存，没有重复创建")
    val name = MigratedDomainStores.characters.get(characterId).displayName
    val alarm = LuluAlarmSystem.create(characterId, name, at,
        "${task.goal.take(90)}（角色自主复查）", silentCallback = true,
        commitmentTaskId = task.id).getOrElse {
        return failed("复查未能安排：${it.message.orEmpty().take(150)}；原有任务及后续安排保留")
    }
    val updated = CommitmentTaskStore.updateIfUnchanged(task) { current ->
        current.copy(status = CommitmentTaskStatus.WaitingForFeedback,
            linkedAlarmId = alarm.id, nextCheckAt = at, followUpKind = "verification",
            // Scheduling alone must not overwrite the outcome of the last real attempt.
            lastActionResult = current.lastActionResult.ifBlank { "尚无可核实的实际结果" })
    }
    if (updated?.linkedAlarmId != alarm.id) {
        LuluAlarmSystem.cancelCommitmentAlarm(alarm.id, characterId, task.id)
        return failed("保存复查时原任务已改变；未覆盖新决定，也未取消原有安排")
    }
    task.linkedAlarmId?.takeIf { it != alarm.id }?.let {
        LuluAlarmSystem.cancelCommitmentAlarm(it, characterId, task.id)
    }
    CommitmentLexiconSync.syncTask(updated)
    return CommitmentDraftOutcome("review", task.goal, task.id, "同一约定下次结果复查=$at；理由：${draft.verificationReason.take(160)}；不会自动重拨，原定时间与尝试记录不变")
}
