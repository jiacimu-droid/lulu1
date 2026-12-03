package com.jiacimu.lulu.data

import com.jiacimu.lulu.system.LuluAlarmSystem
import java.time.Instant

/** A model-selected result check retains the original goal, date and attempt budget. */
internal suspend fun scheduleCommitmentReview(characterId: String, draft: CommitmentTaskDraft,
    now: Instant = Instant.now()): CommitmentDraftOutcome {
    fun failed(note: String) = CommitmentDraftOutcome("review", draft.goal, null, note)
    val task = CommitmentTaskStore.active(characterId).firstOrNull { it.id == draft.targetTaskId }
        ?: return failed("没有找到本角色仍未完成的原任务")
    val requested = draft.dueAt ?: return failed("结果复查缺少角色选定的明确ISO时间")
    if (!requested.isAfter(now) || draft.verificationReason.isBlank())
        return failed("结果复查需要未来时间及本人的具体理由")
    if (task.status == CommitmentTaskStatus.Scheduled &&
        task.linkedAlarmId != null && task.followUpKind.isBlank())
        return failed("这轮原定提醒还未执行；不会用复查覆盖原定提醒")
    if (task.status == CommitmentTaskStatus.Running)
        return failed("原任务执行器仍在运行，等待实际回执后再安排复查")
    val end = task.resultWindowEnd()
    val existingReview = task.nextCheckAt?.takeIf { existing ->
        task.followUpKind == "verification" && existing.isAfter(now) &&
            end?.let { existing.isBefore(it) } != false &&
            LuluAlarmSystem.list().any { it.id == task.linkedAlarmId &&
                it.characterId == characterId && it.commitmentTaskId == task.id &&
                it.triggerAt == existing }
    }
    // Keep the role's exact valid bedtime choice. If it misses the boundary,
    // preserve an already armed review; otherwise use a single bounded check
    // with time for the receiver to run before the occurrence expires.
    val at = if (task.isBedtimeResponsibility()) {
        when {
            requested.isAfter(now.plusSeconds(5)) &&
                end?.let { requested.isBefore(it) } != false -> requested
            existingReview != null -> null
            end != null && !requested.isBefore(end) ->
                end.minusSeconds(60).takeIf { it.isAfter(now.plusSeconds(5)) }
            else -> null
        }
    } else task.boundResultReview(requested, now)
    if (at == null) return failed(
        "复查时间超出可用范围；当前=$now，原请求=$requested，最晚须早于${end ?: "无固定上限"}；" +
            (existingReview?.let { "已有有效复查=$it，原安排保持不变" }
                ?: "原安排保持不变；若已无有效复查时间，请结合当前事实决定下一步，不重复提交过期时刻"))
    val adjustment = if (at != requested) "；原请求=$requested，因责任有效窗口限制实际复查=$at" else ""
    if (task.followUpKind == "verification" && task.nextCheckAt == at &&
        LuluAlarmSystem.list().any { it.id == task.linkedAlarmId &&
            it.characterId == characterId && it.commitmentTaskId == task.id })
        return CommitmentDraftOutcome("review", task.goal, task.id, "相同结果复查已保存，没有重复创建")
    val name = MigratedDomainStores.characters.get(characterId).displayName
    val alarm = LuluAlarmSystem.create(characterId, name, at,
        "${task.goal.take(90)}（角色自主复查）", silentCallback = true,
        commitmentTaskId = task.id).getOrElse {
        return failed("复查未能安排：${it.message.orEmpty().take(150)}；原有任务及后续安排保留")
    }
    val updated = CommitmentTaskStore.update(task.id) { current ->
        if (current.revision != task.revision || !current.status.isActive()) current
        else current.copy(status = CommitmentTaskStatus.WaitingForFeedback,
            linkedAlarmId = alarm.id, nextCheckAt = at, followUpKind = "verification",
            // Scheduling alone must not overwrite the outcome of the last real attempt.
            lastActionResult = current.lastActionResult.ifBlank { "尚无可核实的实际结果" })
    }
    if (updated?.linkedAlarmId != alarm.id) {
        LuluAlarmSystem.cancel(alarm.id)
        return failed("保存复查时原任务已改变；未覆盖新决定，也未取消原有安排")
    }
    task.linkedAlarmId?.takeIf { it != alarm.id }?.let(LuluAlarmSystem::cancel)
    CommitmentLexiconSync.syncTask(updated)
    return CommitmentDraftOutcome("review", task.goal, task.id, "同一约定下次结果复查=$at；理由：${draft.verificationReason.take(160)}；不会自动重拨，原定时间与尝试记录不变$adjustment")
}
