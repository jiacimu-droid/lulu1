package com.jiacimu.lulu.data

import com.jiacimu.lulu.system.LuluAlarmSystem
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

    /** Invoked after the role's normal semantic decision confirms this NEW user turn. */
    fun confirmFromModel(characterId: String, now: Instant = Instant.now()): Boolean {
        val outstanding = CommitmentTaskStore.snapshot(characterId).filter {
            eligibleToComplete(it, now)
        }
        outstanding.forEach { task ->
            task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
            CommitmentTaskStore.update(task.id) { previous ->
                previous.copy(status = CommitmentTaskStatus.Completed,
                    nextCheckAt = null, linkedAlarmId = null, followUpKind = "",
                    lastActionResult = "用户明确回复已经醒来，叫醒目标确认完成；后续提醒已取消")
            }
            CommitmentTaskStore.advanceCompletedDaily(task.id, now)
        }
        return outstanding.isNotEmpty()
    }
}
