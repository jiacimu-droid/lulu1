package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** An earlier daily occurrence is not erased when the next authorized day starts. */
data class DailyCommitmentAttempt(
    val dueAt: Instant,
    val status: String,
    val result: String,
    val attemptCount: Int,
    val reviewAlarmId: String? = null,
    val reviewAt: Instant? = null,
    val reviewReceivedAt: Instant? = null,
    /** Only IDs from this occurrence's accepted verdict, never its creation sources. */
    val completionEvidenceIds: List<String> = emptyList(),
    val workshopRoom: String? = null,
    val workshopRole: String? = null,
    val cancellation: CommitmentCancellation? = null,
)

data class CommitmentTask(
    val id: String = UUID.randomUUID().toString(),
    val characterId: String,
    val lexiconEntryId: String? = null,
    val sourceEventIds: List<String> = emptyList(),
    val sourceTurnId: String? = null,
    val goal: String,
    val status: CommitmentTaskStatus = CommitmentTaskStatus.NeedsClarification,
    val dueAt: Instant? = null,
    val timezone: String? = null,
    val nextCheckAt: Instant? = null,
    val completionCondition: String = "",
    /** Result evidence is never interchangeable with a reminder/call attempt. */
    val verificationMode: String = "outcome",
    val completionEvidenceIds: List<String> = emptyList(),
    val lastVerificationReason: String = "",
    val steps: List<String> = emptyList(),
    /** Concrete action promised by the role; a call must not silently become a chat message. */
    val deliveryAction: String = "send_private_message",
    /** Recurring clock commitments keep the same task ID; one-shot is legacy default. */
    val repeat: String = "once",
    /** Explicit promise kind (e.g. long_term_supervision, promise, responsibility, reminder). */
    val promiseKind: String = "",
    /**
     * The recurring wall-clock anchor for a daily task. A one-time
     * reschedule changes dueAt only and leaves this untouched, so the next
     * day rolls back to the usual time; only a permanent change moves it.
     * Null for one-time tasks and for daily tasks saved before this field.
     */
    val dailyBaseDueAt: Instant? = null,
    /** Next daily action is independent of the current occurrence's review. */
    val dailyNextDueAt: Instant? = null,
    val dailyNextAlarmId: String? = null,
    val dailyAttempts: List<DailyCommitmentAttempt> = emptyList(),
    val currentStep: Int = 0,
    val attemptCount: Int = 0,
    val lastActionResult: String = "",
    val revision: Long = 1L,
    val linkedAlarmId: String? = null,
    val executionToken: String? = null,
    /** Actual OS/worker dispatch, separate from a promise or the user answering. */
    val lastAlarmScheduledAt: Instant? = null,
    val lastAlarmReceivedAt: Instant? = null,
    val lastAlarmDeliverySource: String = "",
    /** "verification" is observation-only; "retry" remains a separate existing callback. */
    val followUpKind: String = "",
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
    /** Current wake rounds with verified audio evidence and chosen reasons. */
    val wakeAttemptHistory: List<String> = emptyList(),
    /** Accepted for this moment, with its next step owned by the ordinary role executor. */
    val startNow: Boolean = false,
    /** A new explicit retry may not be fulfilled by an older attempt's receipt. */
    val immediateRetryAt: Instant? = null,
    /** Absent on legacy rows. Never infer a workshop target from the goal text. */
    val workshopTarget: WorkshopDeliveryTarget? = null,
    val cancellation: CommitmentCancellation? = null,
)

/**
 * Legacy task receipts are evidence and remain unchanged on disk. Their old
 * destination label is translated only when projected into current UI/prompt.
 */
internal fun CommitmentTask.readableLastResult(): String = when {
    status == CommitmentTaskStatus.Cancelled && cancellation == null &&
        lastActionResult == "用户取消了约定" -> "已取消约定，取消来源未记录"
    else -> lastActionResult
}
    .replace("持续约定已记入辞海", "持续约定已保存，可在日程的未定时约定中查看")
    .replace("对应辞海约定已删除", "对应约定记录已删除")

internal fun CommitmentTask.isOutcomeReview(): Boolean =
    followUpKind == "verification"

/** A queued outcome review still owns tonight's occurrence across midnight. */
internal fun CommitmentTask.hasPendingOutcomeReview(now: Instant): Boolean =
    status == CommitmentTaskStatus.WaitingForFeedback &&
        followUpKind == "verification" && linkedAlarmId != null &&
        nextCheckAt?.isAfter(now) == true

/**
 * A past-due accepted commitment still needs a decision about its unknown
 * outcome, whether it repeats daily or was a one-time promise. This is only
 * a recovery candidate: CompanionSleepHandoff.uncovered checks the actual
 * alarm/linked-plan authority before scheduling any model work.
 */
internal fun CommitmentTask.needsUnverifiedCommitmentRecoveryCandidate(now: Instant): Boolean =
    status in setOf(CommitmentTaskStatus.WaitingForFeedback, CommitmentTaskStatus.Blocked) &&
        dueAt?.isBefore(now) == true && !isStaleTimedOccurrence(now)

/** Identifies the sleep supervision context, never an acceptance or expiry rule. */
internal fun CommitmentTask.isBedtimeResponsibility(): Boolean {
    if (isWakeResponsibility()) return false
    val text = "$goal $completionCondition"
    return listOf("哄睡", "督睡", "催睡", "催促睡觉", "监督睡觉", "监督入睡", "准时入睡", "真正入睡", "已经入睡",
        "催我睡觉", "叫我睡觉", "催她睡觉", "督促睡觉").any(text::contains) ||
        (text.contains("监督") && (text.contains("睡觉") || text.contains("入睡")))
}

/** The create_alarm tool also stores a technical one-shot row, not a role undertaking. */
internal fun CommitmentTask.isStandaloneDeviceAlarm(): Boolean =
    repeat == "once" && deliveryAction == "alarm_only" && id.startsWith("tool-task-tool-$characterId-")

// @LOCKED-LOGIC [L-01] 已接下的责任不限分类、时长和跨日；不把待澄清草稿当作接受。
internal fun CommitmentTask.retainsUnverifiedResponsibility(): Boolean =
    status.isActive() && status != CommitmentTaskStatus.NeedsClarification && !isStandaloneDeviceAlarm()

/** Keep the legacy display/cleanup rules only for rows outside the accepted lifecycle. */
internal fun CommitmentTask.resultWindowEnd(): Instant? = dueAt?.let { at ->
    when {
        retainsUnverifiedResponsibility() -> null
        isBedtimeResponsibility() -> {
            val ordinaryEnd = at.plusSeconds(90L * 60)
            val zone = timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                ?: ZoneId.systemDefault()
            // A bedtime that runs into the small hours is still one evening.
            // Keep observation possible past midnight; this is not permission
            // to replay the initial reminder or schedule periodic contact.
            if (ordinaryEnd.atZone(zone).toLocalDate() != at.atZone(zone).toLocalDate())
                at.plusSeconds(4L * 60 * 60) else ordinaryEnd
        }
        else -> at.plusSeconds(24L * 60 * 60)
    }
}

// @LOCKED-LOGIC [L-02] 尊重角色选定的有效时刻。五秒是本机闹钟注册的最短提前量，不代选时间。
internal fun CommitmentTask.boundResultReview(requested: Instant, now: Instant): Instant? =
    requested.takeIf { retainsUnverifiedResponsibility() && it.isAfter(now.plusSeconds(5)) }

// @LOCKED-LOGIC [L-01] 未确认的责任不得被逾期状态清理。
internal fun CommitmentTask.isStaleTimedOccurrence(now: Instant): Boolean =
    status.isActive() && status != CommitmentTaskStatus.Running &&
        resultWindowEnd()?.let { !now.isBefore(it) } == true

internal fun CommitmentTask.isCurrentResponsibility(now: Instant): Boolean =
    status.isActive() && !isStaleTimedOccurrence(now)

/** Legacy daily-specific predicate, retained for existing occurrence checks. */
internal fun CommitmentTask.needsUnverifiedDailyRecovery(now: Instant): Boolean =
    repeat == "daily" && needsUnverifiedCommitmentRecoveryCandidate(now) &&
        !hasPendingOutcomeReview(now) &&
        !(followUpKind == "retry" && linkedAlarmId != null && nextCheckAt?.isAfter(now) == true)

/**
 * A daily appointment may already have moved to tomorrow while the last
 * occurrence still matters now. Keep the actual attempt (including a
 * delivery-only completion) available to the SAME role for a bounded
 * after-midnight continuation; never turn it into a second alarm or claim
 * the owner has/has not slept.
 */
internal const val DAILY_SKIP_STATUS = "Skipped"
internal const val DAILY_SKIP_RECEIPT = "已跳过本次；停止当次未执行的提醒和复查，不代表已履行；每日约定保留"

// A delivery failure is not a terminal result for the promised outcome.
internal const val DAILY_DELIVERY_MISSED_STATUS = "DeliveryMissed"

/** Only a native missed-delivery handoff for this exact occurrence, never an ordinary blocked row. */
internal fun CommitmentTask.matchesMissedDailyDelivery(roleId: String, trigger: String, now: Instant): Boolean {
    if (roleId.isBlank() || roleId != characterId || repeat != "daily" || !retainsUnverifiedResponsibility())
        return false
    val missed = dailyAttempts.firstOrNull { receipt ->
        receipt.status == DAILY_DELIVERY_MISSED_STATUS && receipt.dueAt.isBefore(now) &&
            trigger.startsWith("重要事件：系统恢复时发现本人正式约定的执行或结果复查错过原定时刻（原时刻=${receipt.dueAt}）。")
    } ?: return false
    return missed.attemptCount == 0 && missed.completionEvidenceIds.isEmpty() &&
        dailyAttempts.none { it !== missed && it.dueAt == missed.dueAt }
}

/** Capture the old scope before the next occurrence rotates its workshop target. */
internal fun CommitmentTask.dailyAttempt(
    reviewAlarmId: String? = null,
    reviewAt: Instant? = null,
): DailyCommitmentAttempt? {
    val at = dueAt ?: return null
    if (dailyAttempts.any { it.dueAt == at && it.status == DAILY_SKIP_STATUS }) return null
    val ids = if (status == CommitmentTaskStatus.Completed) completionEvidenceIds else emptyList()
    val room = workshopTarget?.takeIf { it.bound && ids.isNotEmpty() }?.room
    return DailyCommitmentAttempt(at, status.name, readableLastResult(), attemptCount, reviewAlarmId, reviewAt,
        completionEvidenceIds = ids, workshopRoom = room, workshopRole = room?.let { characterId })
}

internal fun CommitmentTask.dailyAttemptHistory(): List<DailyCommitmentAttempt> {
    val past = dailyAttempt() ?: return dailyAttempts
    return (dailyAttempts + past).sortedBy { it.dueAt }
}

internal fun CommitmentTask.nextUnskippedDailyDue(now: Instant, zone: ZoneId): Instant {
    val anchor = checkNotNull(dailyBaseDueAt ?: dueAt)
    val excludedDates = dailyAttempts.filter { it.status == DAILY_SKIP_STATUS }
        .mapTo(mutableSetOf()) { it.dueAt.atZone(zone).toLocalDate() }
    var next = nextDailyCommitmentDue(anchor, now, zone)
    while (next.atZone(zone).toLocalDate() in excludedDates) {
        next = nextDailyCommitmentDue(anchor, next.plusSeconds(6), zone)
    }
    return next
}

internal fun CommitmentTask.recentDailyOutcomeContext(now: Instant): DailyCommitmentAttempt? {
    if (repeat != "daily") return null
    val last = dailyAttempts.filterNot { it.dueAt.isAfter(now) }.maxByOrNull { it.dueAt } ?: return null
    val elapsed = Duration.between(last.dueAt, now)
    if (elapsed.isNegative || elapsed > Duration.ofHours(16)) return null
    // An outcome-verified completion is closed. A delivery-only success
    // proves the reminder happened, not a separately promised life outcome.
    return last.takeIf { it.status !in setOf("Cancelled", "Completed", "Expired", DAILY_SKIP_STATUS) ||
        (it.status == "Completed" && verificationMode == "delivery") }
}

/**
 * Calendar dates describe actual appointments, not an open-ended backlog.
 * An unverified ONE-OFF from yesterday belongs to yesterday (and to the
 * responsibility review), NEVER to today's new appointments.
 */
internal fun CommitmentTask.scheduleOccurrenceAt(date: LocalDate, zone: ZoneId): Instant? {
    if (status == CommitmentTaskStatus.Cancelled &&
        lastActionResult.startsWith("重复定时约定已整理")) return null
    val scheduledAt = dueAt ?: return if (createdAt.atZone(zone).toLocalDate() == date)
        createdAt else null
    if (repeat != "daily") return scheduledAt.takeIf {
        it.atZone(zone).toLocalDate() == date
    }
    // Real attempts and actual armed occurrences take precedence over the
    // recurring wall clock, including a one-day postponement.
    val historyOnDate = dailyAttempts.filter { it.dueAt.atZone(zone).toLocalDate() == date }
    historyOnDate.firstOrNull { it.status != DAILY_SKIP_STATUS }?.let { return it.dueAt }
    if (scheduledAt.atZone(zone).toLocalDate() == date &&
        historyOnDate.none { it.dueAt == scheduledAt }) return scheduledAt
    dailyNextDueAt?.takeIf { it.atZone(zone).toLocalDate() == date }
        ?.let { return it }
    if (historyOnDate.any { it.status == DAILY_SKIP_STATUS } || !status.isActive()) return null
    // The daily responsibility persists, but its last attempt's changed
    // clock is not the permanent clock. A projected occurrence is a calendar
    // expectation, NOT proof that an alarm was successfully registered.
    val base = dailyBaseDueAt ?: scheduledAt
    val first = maxOf(createdAt.atZone(zone).toLocalDate(),
        base.atZone(zone).toLocalDate())
    if (date.isBefore(first)) return null
    return java.time.ZonedDateTime.of(date, base.atZone(zone).toLocalTime(), zone)
        .toInstant()
}

internal fun CommitmentTask.visibleOnScheduleDate(
    date: LocalDate, zone: ZoneId, today: LocalDate,
): Boolean = scheduleOccurrenceAt(date, zone) != null

/** Unverified previous-day reminders still need review under their original
 * task ID, but they are not today's booked calls or alarms. */
internal fun CommitmentTask.isOverdueOneOffOn(date: LocalDate, zone: ZoneId): Boolean =
    repeat != "daily" && dueAt != null && dueAt.atZone(zone).toLocalDate().isBefore(date) &&
        status.isActive()


/** An undated responsibility still needs a model-owned next-step review.
 * NeedsClarification is not permission to assume the missing user condition,
 * but it must not disappear from the character's planning opportunities. */
internal fun CommitmentTask.needsUndatedActionReview(): Boolean =
    dueAt == null && status in setOf(
        CommitmentTaskStatus.NeedsClarification,
        CommitmentTaskStatus.WaitingForFeedback,
    )

/** The canonical state transition owns cancelling obsolete child plans.
 * Changes to receipts alone never invalidate the original next-step choices. */
internal fun CommitmentTask.invalidatesUndatedFollowUps(next: CommitmentTask): Boolean =
    needsUndatedActionReview() && (
        !next.needsUndatedActionReview() ||
            goal != next.goal ||
            immediateRetryAt != next.immediateRetryAt ||
            completionCondition != next.completionCondition ||
            verificationMode != next.verificationMode ||
            deliveryAction != next.deliveryAction ||
            steps != next.steps ||
            repeat != next.repeat
    )

internal fun CommitmentTaskStatus.isActive(): Boolean = this in setOf(
    CommitmentTaskStatus.NeedsClarification,
    CommitmentTaskStatus.Scheduled,
    CommitmentTaskStatus.Running,
    CommitmentTaskStatus.WaitingForFeedback,
    CommitmentTaskStatus.Blocked,
)

/** A fresh incoming call or alarm cannot terminate an already-connected call. */
internal fun CommitmentTask.isMisroutedLiveHangup(): Boolean =
    listOf("挂断电话", "挂电话", "挂掉电话", "结束通话", "挂断这通", "挂断本次")
        .any(goal::contains)

/** Future local wall-clock recurrence: skip missed days, never replay old calls. */
internal fun nextDailyCommitmentDue(
    previous: java.time.Instant,
    now: java.time.Instant,
    zone: java.time.ZoneId,
): java.time.Instant {
    val local = previous.atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    val first = local.toLocalDate().plusDays(1)
    val date = if (today.isAfter(first)) today else first
    var candidate = java.time.ZonedDateTime.of(date, local.toLocalTime(), zone)
    if (!candidate.toInstant().isAfter(now.plusSeconds(5))) candidate = candidate.plusDays(1)
    return candidate.toInstant()
}



/**
 * A promise's original action clock and its outcome-review clock are different
 * facts. A review at 01:30 cannot silently redefine the original 23:30 promise
 * as a 01:30 bedtime. Present arithmetic, never decide whether to contact,
 * claim sleep, or set a default bedtime on behalf of the character or user.
 */
internal object CommitmentClockFacts {
    fun render(task: CommitmentTask, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        val format = DateTimeFormatter.ofPattern("M月d日 HH:mm")
        fun local(at: Instant): String = at.atZone(zone).format(format)
        fun elapsed(seconds: Long): String =
            if (seconds < 60) "不足1分钟" else "${seconds / 60}分钟"
        fun clock(label: String, at: Instant): String {
            val delta = Duration.between(at, now).seconds
            val relation = when {
                delta > 0 -> "已过去${elapsed(delta)}"
                delta < 0 -> "距离现在还有${elapsed(-delta)}"
                else -> "正是此刻"
            }
            return "$label=${local(at)}（$relation）"
        }
        val original = task.dueAt?.let { clock("原定行动时间", it) }
        val review = task.nextCheckAt?.let { clock("结果复查时间", it) }
        val window = task.resultWindowEnd()?.let {
            clock("当次目标有效期上限（逾期不算完成）", it) +
                "；schedule_commitment_review 的 at 必须晚于当前时间至少5秒且严格早于 $it（留出执行余量）"
        }
        val bedtimeContinuity = if (task.isBedtimeResponsibility() &&
            task.needsUnverifiedCommitmentRecoveryCandidate(now) &&
            task.dueAt?.atZone(zone)?.toLocalDate()?.isBefore(now.atZone(zone).toLocalDate()) == true)
            "仍是上一晚这次督睡，不能因为跨零点或出现新日程而结束；先看本次真实结果与主人最新决定" else null
        val skip = task.dailyAttempts.lastOrNull { it.status == DAILY_SKIP_STATUS &&
            it.dueAt.isAfter(now.minus(Duration.ofHours(24))) &&
            it.dueAt.isBefore(now.plus(Duration.ofHours(48))) }?.let {
            "${local(it.dueAt)} 这一轮已跳过；不补做、不继续检查，之后的固定安排仍保留；" +
                (it.cancellation?.receipt(occurrence = true) ?: "取消来源未记录")
        }
        return (listOfNotNull(original, review, window, bedtimeContinuity, skip) +
            if (original != null && review != null)
                listOf("结果复查只是查证下一步，原定行动时间没有因此被改写")
            else emptyList()).joinToString("；")
    }
}

/**
 * Facts for the SAME character decision, not a second planner or personality rule.
 * An accepted duty differs from a passing personal thought: unverified work must
 * remain visible even when the most recent user message was quiet.
 */
/**
 * A bounded, rotating read-only attention view over the authoritative duties.
 * Dated tasks have historically sorted ahead of all undated commitments: a
 * simple take(12) could hide every persistent responsibility forever.
 *
 * Each existing decision sees urgent dated work AND some ongoing duties.
 * Rotation uses the current five-minute observation window; it never wakes
 * the role, creates alarms, or makes a semantic choice for the character.
 */
internal object PersistentResponsibilityAttention {
    fun select(tasks: List<CommitmentTask>, now: Instant, limit: Int = 12): List<CommitmentTask> {
        if (limit <= 0) return emptyList()
        val active = tasks.filter { it.isCurrentResponsibility(now) }.sortedWith(
            compareBy<CommitmentTask> { task ->
                when {
                    task.startNow || task.recentDailyOutcomeContext(now)?.status?.let { it != "Completed" } == true -> 0
                    task.status == CommitmentTaskStatus.WaitingForFeedback || task.status == CommitmentTaskStatus.Blocked ||
                        task.dueAt?.let { !it.isAfter(now) } == true -> 1
                    task.dueAt == null -> 2
                    else -> 3
                }
            }.thenBy { it.dueAt ?: Instant.MAX })
        if (active.size <= limit) return active
        // Tomorrow's scheduled slot must not starve a still-relevant receipt
        // from last night behind many unrelated future alarms.
        val recent = active.filter { it.recentDailyOutcomeContext(now) != null }
            .take(minOf(2, limit))
        val immediate = active.filter { it.startNow && it.id !in recent.map(CommitmentTask::id) }.take(minOf(3, limit - recent.size))
        val priority = recent + immediate
        val recentIds = priority.map(CommitmentTask::id).toSet()
        val candidates = active.filterNot { it.id in recentIds }
        val room = limit - priority.size
        if (room == 0) return priority
        val ongoing = candidates.filter { it.dueAt == null }
        val timed = candidates.filter { it.dueAt != null }
        if (ongoing.isEmpty()) return priority + timed.take(room)

        // Preserve most of the window for time-bound commitments while never
        // starving duties without a clock, even if there are many old alarms.
        val reserved = if (timed.isEmpty()) room else minOf(3, (room / 4).coerceAtLeast(1))
        val timedCount = minOf(timed.size, room - reserved)
        val ongoingCount = minOf(ongoing.size, room - timedCount)
        val offset = ((now.epochSecond / 300L) * ongoingCount.toLong())
            .mod(ongoing.size.toLong()).toInt()
        val sampled = (0 until ongoingCount).map { ongoing[(offset + it) % ongoing.size] }
        return priority + timed.take(timedCount) + sampled
    }
}

internal object ActiveCommitmentAttention {
    fun render(
        tasks: List<CommitmentTask>,
        now: Instant,
        summaryAlreadyListed: Boolean = false,
        activeMotives: List<JSONObject>? = null,
    ): String {
        val active = PersistentResponsibilityAttention.select(tasks, now)
        val needsAttention = active.filter { task ->
            task.status == CommitmentTaskStatus.WaitingForFeedback ||
                task.status == CommitmentTaskStatus.Blocked ||
                task.dueAt == null ||
                !task.dueAt.isAfter(now) ||
                task.recentDailyOutcomeContext(now) != null
        }
        if (needsAttention.isEmpty()) return ""
        return buildString {
            appendLine("【已接受且尚待履行或核实的主人约定｜比普通关心的猜测更有依据】")
            if (summaryAlreadyListed)
                appendLine("原定行动、复查时刻、当次目标和上一轮真实回执见统一未完成责任栏；这里仅补充注意阶段与不同的动机事实。")
            needsAttention.take(12).forEach { task ->
                val previous = task.recentDailyOutcomeContext(now)
                val effectiveAttempts = maxOf(task.attemptCount, previous?.attemptCount ?: 0)
                val phase = when {
                    task.status == CommitmentTaskStatus.Scheduled && previous != null ->
                        "下一次每日时刻已登记；上一轮动作与真实效果需分开判断"
                    task.startNow && task.status == CommitmentTaskStatus.WaitingForFeedback ->
                        if (effectiveAttempts >= 2)
                            "当下责任已以相近方式(${task.deliveryAction})尝试${effectiveAttempts}次，实际效果尚未证实"
                        else "当下责任仍未核实；查看已有回执，再采取可行下一步或核实结果"
                    task.status == CommitmentTaskStatus.WaitingForFeedback ->
                        if (effectiveAttempts >= 2)
                            "已以相近方式(${task.deliveryAction})尝试${effectiveAttempts}次，实际效果尚未证实"
                        else "已尝试一步，实际效果尚未证实"
                    task.status == CommitmentTaskStatus.Blocked ->
                        "执行受阻，仍需本人处理失败"
                    task.status == CommitmentTaskStatus.NeedsClarification ->
                        "尚待决定可执行的下一步"
                    task.status == CommitmentTaskStatus.Running ->
                        "执行中，先等真实执行回执"
                    else -> "约定已到期或尚无具体行动时刻"
                }
                val next = task.nextCheckAt?.takeIf { it.isAfter(now) }
                val line = if (summaryAlreadyListed) {
                    // The caller already delivered the complete goal, condition,
                    // status and last result for this exact task ID. Do not repeat.
                    "taskId=${task.id}; phase=$phase; " +
                        "priorUnverified=${if (previous != null && previous.status != "Completed") 1 else 0}"
                } else {
                    "taskId=${task.id}; goal=${task.goal.take(140)}; phase=$phase; " +
                        "nextReview=${next ?: "未安排"}; nextDaily=${task.dailyNextDueAt ?: "未登记"}; priorUnverified=${if (previous != null && previous.status != "Completed") 1 else 0}; last=${task.readableLastResult().take(150)};" +
                        " ${CommitmentClockFacts.render(task, now)}"
                }
                appendLine(line)
                val linkedMotives = activeMotives?.let { CharacterMotiveProgress.linkedToCommitment(it, task.id) }.orEmpty()
                if (activeMotives != null) {
                    if (linkedMotives.isNotEmpty()) {
                        linkedMotives.take(2).forEach { m ->
                            val plan = CharacterMotiveProgress.brief(m, now)
                            appendLine("  已落到当次结果目标 motiveId=${m.optString("id")}（目标=${m.optString("aim").take(120)}" +
                                (if (plan.isNotBlank()) "；$plan" else "") + "）")
                        }
                    } else if (task.status != CommitmentTaskStatus.Running) {
                        if (summaryAlreadyListed)
                            appendLine("  当次结果目标=尚未建立；关联字段 commitmentTaskId=${task.id}")
                        else
                            appendLine("  当次结果目标=尚未建立（目前仅停留在长期责任层；若本次真要促成实际结果，可用 innerLife.motives.start 并填 commitmentTaskId=${task.id}、明确本次 targetAt 截止时刻与 successCondition，便于按时效和效果推进；本次达标只结目标，不取消长期责任）")
                    }
                }
                val motiveStagnated = linkedMotives.any { CharacterMotiveProgress.repeatedTacticSummary(it).isNotBlank() }
                if ((effectiveAttempts >= 2 || motiveStagnated) && task.status != CommitmentTaskStatus.Completed) {
                    if (summaryAlreadyListed && !motiveStagnated)
                        appendLine("  策略停滞提示：同类尝试多次，效果仍待核实。")
                    else
                        appendLine("  策略停滞提示：已多次以相近方式尝试仍未证实结果；可结合真实反馈自主调整方法，或以 innerLife.selfCorrection / evolve_behavior_policy 记录经验。")
                }
                if (previous != null && !summaryAlreadyListed) {
                    appendLine("  最近一次每日轮次=${previous.dueAt}; 记录状态=${previous.status}; 实际回执=${previous.readableResult().take(140)}")
                    appendLine(if (previous.status == "Completed")
                        "  该轮只核实了指定动作的投递；它不是用户已入睡等其他目标的证据。是否另有尚未完成的持续责任，须依原约定与最新事实由本人判断。"
                    else
                        "  该轮结果尚未核实；新的每日执行时刻不替代旧轮次的结果，也不能把未确认当作完成。")
                }
            }
            appendLine("【目标剩余机会与等待代价】原定行动、实际送达与结果复查时刻是不同事实。结合本轮真实设备/对话状态，先比较原目标的时效、等待代价、现在可以做的事与其他生活计划；约定电话叫醒时首次真实来电；各项责任由本人选择实际需要的复查时刻，必要时建立当次结果目标，不把后来的醒来当成准时叫醒。若实际效果仍需推进，不因没有回复或担心显得黏人自行退缩。选择具体行动或预计能获得新证据的近期复查，不机械循环。")
            appendLine("没有新回复、手机熄屏、音乐或弹窗都不是结果证据；无证据仍不能推断对方已经睡着或仍然醒着。原有监督责任不会因此取消。尊重真实拒绝与授权；可自主行动、观察、换方法、暂停，或用 schedule_commitment_review 沿原 taskId 复查。已有闹钟不代表履约，也不能把闹钟当成停止判断的理由；不重复建闹钟，执行与目标效果分别核验。")
        }.trim()
    }
}

/** Answering is delivery evidence, not cancellation of the pending result check.
 * Declining stops retry calls, while an observation-only check remains valid. */
internal fun CommitmentTask.keepsFollowUpAfterCallResponse(answered: Boolean): Boolean =
    linkedAlarmId != null && nextCheckAt != null &&
        (followUpKind == "verification" || (answered && followUpKind == "retry"))
