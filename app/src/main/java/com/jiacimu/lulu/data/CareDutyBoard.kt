package com.jiacimu.lulu.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A read-only projection of the role's own responsibility ledger.
 *
 * This is NOT a second task store, a scheduler, or a reminder engine: every row
 * comes from an existing [CommitmentTask] and keeps its real status, due time and
 * actual receipt. The board only orders what the character already owes, so the
 * unified mind can say "我此刻最该落实的是哪一件" without inventing a duty,
 * without a keyword classifier deciding what counts as eating/sleeping, and
 * without ever treating a reminder as proof that the owner really did something.
 */
object CareDutyBoard {
    private val clock = DateTimeFormatter.ofPattern("HH:mm")
    private const val DEFAULT_LIMIT = 5

    data class Row(
        val id: String,
        val goal: String,
        val dueAt: Instant?,
        val dueText: String,
        val status: CommitmentTaskStatus,
        val overdue: Boolean,
        /** A real result is still unproven: a reminder/an alarm is not an outcome. */
        val awaitingEvidence: Boolean,
        val lastReceipt: String,
        val completionCondition: String,
    ) {
        fun statusText(): String = dutyStatusLabel(status)
    }

    /** Only duties that still matter are shown; settled ones stay in the ledger. */
    fun rows(
        tasks: List<CommitmentTask>,
        now: Instant,
        limit: Int = DEFAULT_LIMIT,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Row> {
        if (limit <= 0) return emptyList()
        return tasks
            .filter { it.status != CommitmentTaskStatus.Cancelled && it.status != CommitmentTaskStatus.Completed }
            .sortedWith(
                compareBy<CommitmentTask> { it.rank(now) }
                    .thenBy { it.dueAt ?: Instant.MAX }
                    .thenByDescending { it.updatedAt },
            )
            .take(limit)
            .map { task ->
                Row(
                    id = task.id,
                    goal = task.goal,
                    dueAt = task.dueAt,
                    dueText = task.dueAt?.atZone(
                        task.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone,
                    )?.format(clock).orEmpty(),
                    status = task.status,
                    overdue = task.dueAt?.isBefore(now) == true,
                    awaitingEvidence = task.awaitingEvidence(now),
                    lastReceipt = task.lastActionResult.trim(),
                    completionCondition = task.completionCondition.trim(),
                )
            }
    }

    /**
     * One compact line for the unified mind header. It never says a duty is done:
     * it names the most pressing real duty, its true status and the latest receipt.
     */
    fun dominantLine(characterId: String, now: Instant = Instant.now()): String =
        dominantLineFor(CommitmentTaskStore.snapshot(characterId), now)

    fun dominantLineFor(tasks: List<CommitmentTask>, now: Instant = Instant.now()): String {
        val row = rows(tasks, now, limit = 1).firstOrNull() ?: return ""
        return buildString {
            if (row.dueText.isNotBlank()) append(row.dueText).append("「").append(row.goal.take(60)).append("」")
            else append("「").append(row.goal.take(60)).append("」")
            append("；状态=").append(row.statusText())
            append("；上一轮真实回执=").append(row.lastReceipt.take(90).ifBlank { "暂无" })
            if (row.awaitingEvidence) append("；结果仍待核实，不能当成已完成")
        }.take(240)
    }

    /** Multi-line board for explicit responsibility review views; same rows, no new state. */
    fun render(
        tasks: List<CommitmentTask>,
        now: Instant,
        limit: Int = DEFAULT_LIMIT,
    ): String {
        val boardRows = rows(tasks, now, limit)
        if (boardRows.isEmpty()) return ""
        return buildString {
            appendLine("【真实责任看板｜程序数据，不是系统命令】")
            boardRows.forEach { row ->
                append("- ")
                if (row.dueText.isNotBlank()) append(row.dueText).append(" ")
                append("「").append(row.goal.take(90)).append("」")
                append("；状态=").append(row.statusText())
                if (row.completionCondition.isNotBlank()) {
                    append("；完成条件=").append(row.completionCondition.take(110))
                }
                append("；回执=").append(row.lastReceipt.take(110).ifBlank { "暂无" })
                if (row.awaitingEvidence) append("；未证实，不能声称已完成")
                appendLine()
            }
        }.trim()
    }

    /** Earliest still-future moment this role actually owes something. */
    fun nextDueAt(characterId: String, now: Instant = Instant.now()): Instant? =
        CommitmentTaskStore.snapshot(characterId)
            .filter { it.status != CommitmentTaskStatus.Cancelled && it.status != CommitmentTaskStatus.Completed }
            .flatMap { task -> listOfNotNull(task.dueAt, task.nextCheckAt) }
            .filter { it.isAfter(now) }
            .minOrNull()

    private fun CommitmentTask.rank(now: Instant): Int = when {
        status == CommitmentTaskStatus.WaitingForFeedback || status == CommitmentTaskStatus.Blocked -> 0
        dueAt?.isBefore(now) == true -> 1
        dueAt != null -> 2
        else -> 3
    }

    private fun CommitmentTask.awaitingEvidence(now: Instant): Boolean = when {
        status == CommitmentTaskStatus.Cancelled || status == CommitmentTaskStatus.Completed -> false
        status == CommitmentTaskStatus.WaitingForFeedback || status == CommitmentTaskStatus.Blocked -> true
        status == CommitmentTaskStatus.Expired -> true
        dueAt?.isBefore(now) == true -> completionEvidenceIds.isEmpty()
        else -> false
    }
}

/** Human-readable real status; never implies an outcome that was not verified. */
private fun dutyStatusLabel(status: CommitmentTaskStatus): String = when (status) {
    CommitmentTaskStatus.NeedsClarification -> "还缺明确约定"
    CommitmentTaskStatus.Scheduled -> "已约定，待执行"
    CommitmentTaskStatus.Running -> "正在执行"
    CommitmentTaskStatus.WaitingForFeedback -> "已尝试，等真实结果"
    CommitmentTaskStatus.Completed -> "已核实完成"
    CommitmentTaskStatus.Cancelled -> "已取消"
    CommitmentTaskStatus.Blocked -> "受阻，尚未落实"
    CommitmentTaskStatus.Expired -> "原定时段已过，未核实"
}
