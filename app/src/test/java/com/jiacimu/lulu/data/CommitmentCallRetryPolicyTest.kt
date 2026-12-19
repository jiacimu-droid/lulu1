package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class CommitmentCallRetryPolicyTest {
    @Test fun connectedCallWakeReviewDoesNotStopAtThreeRounds() {
        assertEquals(300L, CommitmentCallRetryPolicy.nextInCallWakeReviewSeconds(1))
        assertEquals(300L, CommitmentCallRetryPolicy.nextInCallWakeReviewSeconds(2))
        assertEquals(300L, CommitmentCallRetryPolicy.nextInCallWakeReviewSeconds(3))
        assertEquals(300L, CommitmentCallRetryPolicy.nextInCallWakeReviewSeconds(4))
        assertEquals(300L, CommitmentCallRetryPolicy.nextInCallWakeReviewSeconds(100))
        val messageOnlyWake = CommitmentTask(characterId = "role",
            goal = "二十分钟后叫醒我", deliveryAction = "send_private_message")
        assertFalse(CommitmentCallRetryPolicy.isFinalCheck(messageOnlyWake, 4, false))
    }

    @Test fun eachWakeStageSchedulesAnIndependentDecision() {
        assertEquals("retry", CommitmentCallRetryPolicy.followUpKindForWakeRound(1, true))
        assertEquals("retry", CommitmentCallRetryPolicy.followUpKindForWakeRound(2, true))
        assertEquals("retry", CommitmentCallRetryPolicy.followUpKindForWakeRound(3, true))
        assertEquals("retry", CommitmentCallRetryPolicy.followUpKindForWakeRound(100, true))
        assertEquals("", CommitmentCallRetryPolicy.followUpKindForWakeRound(1, false))
    }

    @Test fun doNotInterruptEarlierWakeVoiceWhileItIsStillPlaying() {
        assertTrue(CommitmentCallRetryPolicy.shouldDeferInCallWakeDecision(
            "retry", true, thinking = false, speaking = true, opening = false))
        assertTrue(CommitmentCallRetryPolicy.shouldDeferInCallWakeDecision(
            "retry", true, thinking = true, speaking = false, opening = false))
        assertFalse(CommitmentCallRetryPolicy.shouldDeferInCallWakeDecision(
            "retry", true, thinking = false, speaking = false, opening = false))
        assertFalse(CommitmentCallRetryPolicy.shouldDeferInCallWakeDecision(
            "verification", true, thinking = false, speaking = true, opening = false))
        assertFalse(CommitmentCallRetryPolicy.shouldDeferInCallWakeDecision(
            "retry", false, thinking = false, speaking = true, opening = false))
    }

    @Test fun laterWakeContactMustComeFromCharacterRatherThanAttemptCount() {
        assertEquals("start_call", CommitmentCallRetryPolicy.wakeContactAction(
            1, "start_call", null, true))
        assertEquals("start_call", CommitmentCallRetryPolicy.wakeContactAction(
            1, "send_private_message", null, true))
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            1, "start_call", null, false))
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", null, true))
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.WAIT, true))
        assertEquals("start_call", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.CALL, true))
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.CALL, false))
        assertEquals("send_private_message", CommitmentCallRetryPolicy.wakeContactAction(
            3, "start_call", WakeActionPlanner.Contact.MESSAGE, true))
        // Contradictory fields do not authorize the executor to dial or text:
        // cue=WAIT owns the decision even when contact is stale/malformed.
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.CALL, true,
            WakeActionPlanner.Cue.WAIT))
        assertEquals("", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.MESSAGE, true,
            WakeActionPlanner.Cue.WAIT))
        assertEquals("start_call", CommitmentCallRetryPolicy.wakeContactAction(
            2, "start_call", WakeActionPlanner.Contact.CALL, true,
            WakeActionPlanner.Cue.RING))
    }

    @Test fun wakeAndAcceptedResponsibilitiesRetainRoleChosenReview() {
        val due = java.time.Instant.parse("2026-12-02T01:00:00Z")
        val wake = CommitmentTask(characterId = "role", goal = "九点叫醒我起床",
            dueAt = due, status = CommitmentTaskStatus.WaitingForFeedback)
        assertEquals(due.plusSeconds(18000), wake.boundResultReview(due.plusSeconds(18000), due))
        assertFalse(wake.isStaleTimedOccurrence(due.plusSeconds(1800)))
        assertFalse(wake.isStaleTimedOccurrence(due.plusSeconds(86400 * 2)))
        assertEquals(due.plusSeconds(18000), wake.boundResultReview(due.plusSeconds(18000), due.plusSeconds(1800)))
        assertFalse(wake.copy(goal = "监督学习", promiseKind = "responsibility").isStaleTimedOccurrence(due.plusSeconds(86400 * 2)))
        val sleep = wake.copy(goal = "今晚监督睡觉，确认真正入睡", timezone = "Asia/Shanghai")
        assertEquals(due.plusSeconds(18000), sleep.boundResultReview(due.plusSeconds(18000), due))
        assertFalse(sleep.isStaleTimedOccurrence(due.plusSeconds(5400)))
        val ordinary = wake.copy(goal = "核实包裹是否送达")
        assertEquals(due.plusSeconds(18000), ordinary.boundResultReview(due.plusSeconds(18000), due))
        assertFalse(ordinary.isStaleTimedOccurrence(due.plusSeconds(1800)))
        assertFalse(sleep.copy(dueAt = null).isStaleTimedOccurrence(due.plusSeconds(86400)))
    }

    @Test fun ongoingEveningBedtimeRemainsEligibleAt0030OnTheSameNight() {
        val at23 = java.time.Instant.parse("2026-12-02T15:00:00Z")
        val afterMidnight = java.time.Instant.parse("2026-12-02T16:30:00Z")
        val sleep = CommitmentTask(characterId = "role", goal = "督睡到实际入睡",
            dueAt = at23, timezone = "Asia/Shanghai", repeat = "daily",
            status = CommitmentTaskStatus.WaitingForFeedback)
        assertFalse(sleep.isStaleTimedOccurrence(afterMidnight))
        assertFalse(sleep.copy(dueAt = at23.plusSeconds(1800)).isStaleTimedOccurrence(afterMidnight))
        assertEquals(afterMidnight.plusSeconds(120),
            sleep.boundResultReview(afterMidnight.plusSeconds(120), afterMidnight))
        assertFalse(sleep.isStaleTimedOccurrence(at23.plusSeconds(4 * 3600L)))
    }

    private val phoneWake = CommitmentTask(
        characterId = "role", goal = "明天8点叫醒我",
        deliveryAction = "start_call",
    )
    private val simpleCall = CommitmentTask(
        characterId = "role", goal = "明天8点联系",
        deliveryAction = "start_call", status = CommitmentTaskStatus.Running,
    )

    @Test fun wakeCallRetriesContinueUntilOutcomeOrCancellation() {
        assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(phoneWake, 1, true))
        assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(phoneWake, 2, true))
        assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(phoneWake, 3, true))
        assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(phoneWake, 4, true))
        assertFalse(CommitmentCallRetryPolicy.isFinalCheck(phoneWake, 3, true))
        assertFalse(CommitmentCallRetryPolicy.isFinalCheck(phoneWake, 4, true))
        assertFalse(CommitmentCallRetryPolicy.isFinalCheck(phoneWake, 100, true))
    }

    @Test fun normalPromisedPhoneDoesNotRedial() {
        assertEquals(300L, CommitmentCallRetryPolicy.nextDelaySeconds(simpleCall, 1, true))
        assertNull(CommitmentCallRetryPolicy.nextDelaySeconds(simpleCall, 2, true))
        assertNull(CommitmentCallRetryPolicy.nextDelaySeconds(
            simpleCall.copy(status = CommitmentTaskStatus.NeedsClarification), 1, true))
        assertTrue(CommitmentCallRetryPolicy.isFinalCheck(simpleCall, 2, true))
    }
    @Test fun promisedWakeCallAndLocalAlarmAreComplementaryOnlyAtFirstDeadline() {
        val wakeCall = CommitmentTask(
            characterId = "role", goal = "早上七点叫醒我起床",
            deliveryAction = "start_call", attemptCount = 0)
        assertTrue(shouldStartIndependentWakeAlarm(wakeCall, sameCall = false))
        assertTrue(shouldStartIndependentWakeAlarm(
            wakeCall.copy(deliveryAction = "alarm_only"), sameCall = false))
        assertFalse(shouldStartIndependentWakeAlarm(wakeCall, sameCall = true))
        assertFalse(shouldStartIndependentWakeAlarm(
            wakeCall.copy(attemptCount = 1), sameCall = false))
        assertFalse(shouldStartIndependentWakeAlarm(
            wakeCall.copy(followUpKind = "verification"), sameCall = false))
        assertFalse(shouldStartIndependentWakeAlarm(
            wakeCall.copy(followUpKind = "retry"), sameCall = false))
        assertFalse(shouldStartIndependentWakeAlarm(
            wakeCall.copy(goal = "早上七点给我打电话"), sameCall = false))
        assertFalse(shouldStartIndependentWakeAlarm(
            wakeCall.copy(deliveryAction = "send_private_message"), sameCall = false))
    }

}
