package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class CareDutyBoardTest {

    private val now: Instant = Instant.parse("2026-12-02T13:00:00Z")

    @Test
    fun unverifiedResultIsRankedBeforeAFutureDuty() {
        val overdue = CommitmentTask(
            id = "duty-overdue", characterId = "duty-role",
            goal = "让她早点睡", status = CommitmentTaskStatus.WaitingForFeedback,
            dueAt = now.minusSeconds(3600), lastActionResult = "已打过电话，未接通",
        )
        val future = CommitmentTask(
            id = "duty-future", characterId = "duty-role",
            goal = "提醒喝水", status = CommitmentTaskStatus.Scheduled,
            dueAt = now.plusSeconds(7200),
        )
        val rows = CareDutyBoard.rows(listOf(future, overdue), now)
        assertEquals("duty-overdue", rows.first().id)
        assertTrue(rows.first().awaitingEvidence)
        assertFalse(rows.last().awaitingEvidence)
        assertTrue(rows.first().statusText().contains("等真实结果"))
    }

    @Test
    fun settledDutiesAreNotProjectedAsPending() {
        val done = CommitmentTask(
            id = "duty-done", characterId = "duty-role", goal = "叫她起床",
            status = CommitmentTaskStatus.Completed, dueAt = now.minusSeconds(7200),
            completionEvidenceIds = listOf("receipt-1"),
        )
        assertTrue(CareDutyBoard.rows(listOf(done), now).isEmpty())
    }

    @Test
    fun overdueDutyWithoutEvidenceIsNotPresentedAsCompleted() {
        val overdue = CommitmentTask(
            id = "duty-missed", characterId = "duty-role", goal = "监督学习",
            status = CommitmentTaskStatus.Scheduled, dueAt = now.minusSeconds(600),
        )
        val line = CareDutyBoard.dominantLineFor(listOf(overdue), now)
        assertTrue(line.contains("监督学习"))
        assertTrue(line.contains("不能当成已完成"))
    }
}
