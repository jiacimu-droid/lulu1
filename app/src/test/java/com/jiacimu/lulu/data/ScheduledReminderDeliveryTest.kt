package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ScheduledReminderDeliveryTest {
    @Test fun timedStudyPromiseUsesPopupAndRoleDecisionNotScriptedPrivateChat() {
        val task = CommitmentTask(
            characterId = "role",
            goal = "十点半准时来喊我学习",
            deliveryAction = "send_private_message",
            dueAt = Instant.parse("2026-10-24T02:30:00Z"),
            status = CommitmentTaskStatus.Running,
        )
        assertTrue(shouldShowScheduledReminderPopup(task))
        assertFalse(shouldShowScheduledReminderPopup(task.copy(dueAt = null)))
        assertFalse(shouldShowScheduledReminderPopup(task.copy(deliveryAction = "start_call")))
        assertFalse(shouldShowScheduledReminderPopup(task.copy(deliveryAction = "alarm_only")))
    }

    @Test fun acceptedRemindersShareOnlyTheUnchosenDefaultAndKeepLongOrShortChoices() {
        val now = Instant.parse("2026-12-08T01:00:00Z")
        for (goal in listOf("复习后核对错题", "监督入睡", "确认收货")) {
            for (action in listOf("send_private_message", "alarm_only", "start_call")) {
                val task = CommitmentTask(characterId = "role", goal = goal, deliveryAction = action,
                    dueAt = now.minusSeconds(86400), status = CommitmentTaskStatus.Running)
                assertEquals(300L, task.defaultResultReviewSeconds())
                for (minutes in listOf(1L, 50L, 180L)) {
                    val chosen = now.plusSeconds(minutes * 60)
                    assertEquals(chosen, task.boundResultReview(chosen, now))
                }
                if (action == "start_call") {
                    assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(task, 1, true))
                    assertNull(CommitmentCallRetryPolicy.nextDelaySeconds(task, 2, true))
                }
                for (status in listOf(CommitmentTaskStatus.Cancelled, CommitmentTaskStatus.Completed,
                        CommitmentTaskStatus.NeedsClarification, CommitmentTaskStatus.Expired)) {
                    assertNull(task.copy(status = status).defaultResultReviewSeconds())
                }
            }
        }
    }

    @Test fun standaloneAlarmLabelDoesNotAuthorizeWakePlanningOrOutcomePolling() {
        val standalone = CommitmentTask(id = "tool-task-tool-role-abc", characterId = "role",
            deliveryAction = "alarm_only", dueAt = Instant.parse("2026-12-08T01:00:00Z"),
            goal = "本机闹钟：叫醒我起床", status = CommitmentTaskStatus.Running)
        assertTrue(standalone.isStandaloneDeviceAlarm())
        assertFalse(standalone.isWakeResponsibility())
        assertNull(standalone.defaultResultReviewSeconds())
        assertNull(CommitmentCallRetryPolicy.nextDelaySeconds(standalone, 1, true))
        val accepted = standalone.copy(id = "accepted")
        assertTrue(accepted.isWakeResponsibility())
        assertTrue(shouldStartIndependentWakeAlarm(accepted, sameCall = false))
        assertEquals(300L, accepted.defaultResultReviewSeconds())
    }

    @Test fun bedtimeAndWakeUpHaveDifferentExecutionSemantics() {
        val timed = Instant.parse("2026-10-24T15:30:00Z")
        val bedtime = CommitmentTask(
            characterId = "role", goal = "每晚11点半喊我睡觉",
            dueAt = timed, deliveryAction = "send_private_message")
        val wake = bedtime.copy(goal = "早上九点叫醒我起床")
        assertTrue(shouldShowScheduledReminderPopup(bedtime))
        assertTrue(shouldShowScheduledReminderPopup(bedtime.copy(goal = "十点半叫我学习")))
        assertTrue(shouldShowScheduledReminderPopup(bedtime.copy(goal = "下午喊我回来")))
        assertFalse(shouldShowScheduledReminderPopup(wake))
    }
}
