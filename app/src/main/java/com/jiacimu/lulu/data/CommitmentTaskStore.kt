package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.system.LuluAlarmSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

object CommitmentTaskStore {
    private const val PREFS_NAME = "lulu_commitment_tasks"
    private const val KEY_TASKS = "tasks_v1"

    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    // Same immutable String already in preferences. Compare only at the cross-
    // store handoff; decoding old rows again would synthesize missing timestamps.
    private var publishedPayload: String? = null
    private val mutableTasks = MutableStateFlow<List<CommitmentTask>>(emptyList())
    private val inFlight = mutableMapOf<String, String>()
    val tasks: StateFlow<List<CommitmentTask>> = mutableTasks.asStateFlow()

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        publishedPayload = prefs?.getString(KEY_TASKS, null)
        mutableTasks.value = decodeCommitmentTasks(publishedPayload)
    }

    fun snapshot(characterId: String? = null): List<CommitmentTask> = mutableTasks.value
        .filter { characterId.isNullOrBlank() || it.characterId == characterId }
        .sortedWith(compareBy<CommitmentTask> { it.dueAt ?: Instant.MAX }.thenByDescending { it.updatedAt })

    fun active(characterId: String): List<CommitmentTask> {
        val now = Instant.now()
        return snapshot(characterId).filter { it.isCurrentResponsibility(now) }
    }

    /** Retire stale non-duty rows and obsolete transport tokens, never an accepted outcome. */
    @Synchronized
    // @LOCKED-LOGIC [L-01] 过期清理不得关闭未核实的责任。
    internal fun reconcileExpiredResponsibilities(now: Instant = Instant.now()) {
        mutableTasks.value.toList().forEach { task ->
            if (task.isStaleTimedOccurrence(now) &&
                !(task.repeat == "daily" && task.dailyNextAlarmId != null &&
                    task.dailyNextDueAt?.let { CommitmentAlarmTiming.due(it, now) } == true)) {
                task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
                val closed = update(task.id) { old ->
                    if (!old.isStaleTimedOccurrence(now)) old else old.copy(
                        status = CommitmentTaskStatus.Expired,
                        linkedAlarmId = null, nextCheckAt = null, followUpKind = "",
                        executionToken = null, startNow = false, immediateRetryAt = null,
                        lastActionResult = old.readableLastResult() +
                            "；原定轮次已超有效窗口，未核实结果已归档，不视为完成",
                    )
                }
                if (closed?.status == CommitmentTaskStatus.Expired) {
                    revokePendingLinkedPlans(task.id, "原定轮次已过期，不再执行旧计划")
                    if (closed.repeat == "daily")
                        appContext?.let { ensureNextDailyOccurrence(it, task.id, now) }
                }
            }
        }
        // An older review can be scheduled for hours or days after the next daily action.
        // Only its own transport window expires; preserve the open outcome and original time.
        mutableTasks.value.forEach { task ->
            if (task.dailyAttempts.any { it.staleReview(now) }) {
                saveHistoryOnly(task, task.dailyAttempts.map {
                    if (it.staleReview(now)) it.copy(reviewAlarmId = null) else it
                })
            }
        }
    }

    private fun DailyCommitmentAttempt.staleReview(now: Instant): Boolean =
        reviewAlarmId != null && (reviewAt == null || CommitmentAlarmTiming.expired(reviewAt, now))

    /** Already under the store lock. Historical callbacks never revise an in-flight new action. */
    private fun saveHistoryOnly(task: CommitmentTask, history: List<DailyCommitmentAttempt>) {
        persist(mutableTasks.value.map { if (it === task) it.copy(dailyAttempts = history) else it })
        val keep = history.mapNotNull { it.reviewAlarmId }.toSet()
        task.dailyAttempts.mapNotNull { it.reviewAlarmId }.filterNot(keep::contains)
            .filterNot { id -> mutableTasks.value.any { row ->
                id == row.linkedAlarmId || id == row.dailyNextAlarmId || row.dailyAttempts.any { it.reviewAlarmId == id }
            } }
            .forEach(LuluAlarmSystem::cancel)
    }

    internal fun advanceCompletedDaily(taskId: String, now: Instant = Instant.now()) {
        appContext?.let { ensureNextDailyOccurrence(it, taskId, now) }
    }

    @Synchronized
    fun save(task: CommitmentTask): CommitmentTask {
        val current = mutableTasks.value.firstOrNull { it.id == task.id }
        val normalized = task.copy(
            revision = current?.revision ?: task.revision.coerceAtLeast(1L),
            workshopTarget = if (current == null) task.workshopTarget
                else WorkshopDelivery.transition(current, task.copy(workshopTarget = current.workshopTarget)),
            createdAt = current?.createdAt ?: task.createdAt,
            updatedAt = Instant.now(),
        )
        persist(listOf(normalized) + mutableTasks.value.filterNot { it.id == normalized.id })
        return normalized
    }

    @Synchronized
    fun update(id: String, transform: (CommitmentTask) -> CommitmentTask): CommitmentTask? =
        updateLocked(id, transform = transform)

    // A recurring id can point at a different occurrence by the time a model
    // returns. save() can also replace a row without changing the revision.
    @Synchronized
    internal fun updateIfUnchanged(expected: CommitmentTask,
        transform: (CommitmentTask) -> CommitmentTask,
    ): CommitmentTask? {
        if (mutableTasks.value.none { it == expected } || !expected.status.isActive()) return null
        return updateLocked(expected.id, verifyWrite = true, transform = transform)
    }

    private fun updateLocked(id: String, verifyWrite: Boolean = false,
        transform: (CommitmentTask) -> CommitmentTask,
    ): CommitmentTask? {
        val current = mutableTasks.value.firstOrNull { it.id == id } ?: return null
        val proposed = transform(current)
        val cancelled = proposed.status == CommitmentTaskStatus.Cancelled
        val next = proposed.copy(
            id = current.id,
            characterId = current.characterId,
            workshopTarget = WorkshopDelivery.transition(current, proposed),
            createdAt = current.createdAt,
            revision = current.revision + 1L,
            updatedAt = Instant.now(),
            dailyNextAlarmId = if (cancelled) null else proposed.dailyNextAlarmId,
            dailyNextDueAt = if (cancelled) null else proposed.dailyNextDueAt,
            dailyAttempts = if (cancelled) proposed.dailyAttempts.map {
                it.copy(reviewAlarmId = null)
            } else proposed.dailyAttempts,
        )
        if (!persist(listOf(next) + mutableTasks.value.filterNot { it.id == id }, verifyWrite)) return null
        if (current.dailyNextAlarmId != next.dailyNextAlarmId &&
            current.dailyNextAlarmId != next.linkedAlarmId)
            current.dailyNextAlarmId?.let { cancelOwnedAlarm(current, it) }
        val retainedReviews = next.dailyAttempts.mapNotNull { it.reviewAlarmId }.toSet()
        current.dailyAttempts.mapNotNull { it.reviewAlarmId }
            .filterNot(retainedReviews::contains).forEach { cancelOwnedAlarm(current, it) }
        // Every completion/cancellation path (tool verification, model turns,
        // wake confirmation and UI) passes through this single durable store.
        // The old pending child wakeups cannot outlive their parent contract.
        if (cancelled && current.status != CommitmentTaskStatus.Cancelled) {
            // Both the UI and the role's structured cancel flow use update().
            // Stop child plans for either route without deleting real receipts.
            revokePendingLinkedPlans(id, "原约定已取消，关联未来行动一并停止")
        } else if (current.invalidatesUndatedFollowUps(next)) {
            revokePendingLinkedPlans(id,
                "原约定已改变或不再需要后续执行；保留已经发生的结果")
        }
        return next
    }

    /**
     * App/boot recovery only. Do not call this from the alarm receiver itself: a receiver may be the
     * process entry point exactly when a due alarm fires, and must get a chance to claim that token.
     *
     * Opening the Activity is not proof of process death. Keep live executions and briefly due
     * tokens intact, including when a full-screen call notification starts that Activity.
     * An abandoned claimed step is blocked rather than blindly dialing twice.
     */
    fun reconcileAfterRestart(now: Instant = Instant.now()) {
        val retired = mutableListOf<RoleDayPlan>()
        try {
            reconcileAfterRestartLocked(now, retired)
        } finally {
            if (retired.isNotEmpty()) appContext?.let { RoleDayScheduleStore.finishCoveredPlans(it, retired) }
        }
    }

    @Synchronized
    private fun reconcileAfterRestartLocked(now: Instant, retired: MutableList<RoleDayPlan>) {
        reconcileExpiredResponsibilities(now)
        var changed = false
        // These are real missed deliveries, not inferred from goal wording.
        // Preserve their original due times while the daily task advances.
        val missedByRole = linkedMapOf<String, Instant>()
        val interruptedRoles = mutableSetOf<String>()
        val next = mutableTasks.value.map { task ->
            when {
                // Old releases could schedule a new call for an instruction to
                // END the currently connected call. Revoke that stale alarm on
                // upgrade without deleting the original conversation evidence.
                task.status == CommitmentTaskStatus.Scheduled &&
                    task.isMisroutedLiveHangup() -> {
                    task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
                    changed = true
                    task.copy(
                        status = CommitmentTaskStatus.Blocked,
                        nextCheckAt = null,
                        linkedAlarmId = null,
                        revision = task.revision + 1L,
                        updatedAt = now,
                        lastActionResult = "旧版误将当前电话的挂断登记为新来电；已取消错误闹钟，请在通话中重新安排",
                    )
                }
                task.status == CommitmentTaskStatus.Running &&
                    (task.executionToken == null || inFlight[task.id] != task.executionToken) -> {
                    changed = true
                    val pending = ProactiveIncomingCallStore.pending.value
                        ?.takeIf { it.matchesTask(task) && it.active(now) }
                    if (pending == null) {
                        // A claimed action with no receipt is a real recovery event,
                        // not a failed goal. Do not replay it or let a different
                        // personal plan stand in for outcome verification.
                        missedByRole.putIfAbsent(task.characterId, task.dueAt ?: now)
                        interruptedRoles.add(task.characterId)
                    }
                    task.copy(
                        status = if (pending != null) CommitmentTaskStatus.WaitingForFeedback else CommitmentTaskStatus.Blocked,
                        nextCheckAt = null,
                        linkedAlarmId = null,
                        revision = task.revision + 1L,
                        updatedAt = now,
                        lastActionResult = if (pending != null) "已恢复此前实际发出的来电，等待接听；没有重新拨号"
                            else "应用上次在任务动作已领取后中断；动作结果未知，不自动重放；已交回原角色核对目标证据并决定后续",
                    )
                }
                task.status == CommitmentTaskStatus.Blocked &&
                    task.linkedAlarmId == null && task.nextCheckAt == null &&
                    task.lastActionResult == "应用上次在任务动作已领取后中断；无法确认附加消息/来电是否完成，为避免重复执行已停止自动重放，等待用户反馈" -> {
                    // Migrate the old stranded receipt once, including already
                    // persisted cards. No new alarm, call, or proof is invented.
                    changed = true
                    missedByRole.putIfAbsent(task.characterId, task.dueAt ?: now)
                    interruptedRoles.add(task.characterId)
                    task.copy(revision = task.revision + 1L, updatedAt = now,
                        lastActionResult = "应用上次在任务动作已领取后中断；动作结果未知，不自动重放；已交回原角色核对目标证据并决定后续")
                }
                task.status == CommitmentTaskStatus.Scheduled &&
                    task.dueAt?.let { CommitmentAlarmTiming.expired(it, now) } == true -> {
                    task.dueAt?.let { missedByRole.putIfAbsent(task.characterId, it) }
                    task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
                    changed = true
                    task.copy(
                        // A one-shot missed duty remains actionable via its
                        // original taskId. Daily history is rolled separately.
                        status = if (task.repeat == "daily" && !task.retainsUnverifiedResponsibility()) CommitmentTaskStatus.Expired
                            else CommitmentTaskStatus.Blocked,
                        nextCheckAt = null,
                        linkedAlarmId = null,
                        revision = task.revision + 1L,
                        updatedAt = now,
                        lastActionResult = "恢复时发现原定执行窗口已错过；未收到实际执行回执，" +
                            "未自动重播旧动作，须由本人根据当前时刻决定补救；目标未证实",
                    )
                }
                task.status == CommitmentTaskStatus.Expired &&
                    task.repeat != "daily" && task.dueAt?.isBefore(now) == true &&
                    !task.isStandaloneDeviceAlarm() && task.completionEvidenceIds.isEmpty() &&
                    task.dailyAttempts.none { it.dueAt == task.dueAt } &&
                    (task.lastActionResult.startsWith("系统回调迟于约定超过两分钟") ||
                        task.lastActionResult.startsWith("恢复时已超出定时执行窗口") ||
                        task.lastActionResult.startsWith("约定时间已经过去，不能把补救当作准时履约") ||
                        // This old suffix was also written on unconfirmed drafts. Require
                        // a real attempt, not a goal keyword or a promiseKind, before recovery.
                        ((task.attemptCount > 0 || task.lastAlarmReceivedAt != null) &&
                            task.lastActionResult.endsWith("；原定轮次已超有效窗口，未核实结果已归档，不视为完成"))) -> {
                    // Old execution/missed-delivery receipts only. Never re-arm a past action.
                    task.dueAt?.let { missedByRole.putIfAbsent(task.characterId, it) }
                    task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
                    changed = true
                    task.copy(
                        status = CommitmentTaskStatus.Blocked,
                        nextCheckAt = null,
                        linkedAlarmId = null,
                        revision = task.revision + 1L,
                        updatedAt = now,
                        lastActionResult = task.lastActionResult +
                            (if (task.lastActionResult.endsWith("未核实结果已归档，不视为完成")) "；旧版超时归档已恢复"
                                else "；旧版两分钟丢弃记录已恢复") +
                            "为待本人决定补救；保留此前执行回执，目标仍未核实",
                    )
                }
                task.status == CommitmentTaskStatus.WaitingForFeedback &&
                    task.nextCheckAt != null &&
                    task.linkedAlarmId != null &&
                    (CommitmentAlarmTiming.expired(task.nextCheckAt, now) ||
                        // The 20-minute transport grace applies to a real
                        // registered alarm. A missing physical result-check
                        // token is allowed a short 2-minute recovery window
                        // (a just-due callback must still be claimable), then
                        // is handed back to the role as missed/unverified.
                        (task.nextCheckAt.isBefore(now.minusSeconds(120)) &&
                            appContext?.let { LuluAlarmSystem.find(it, task.linkedAlarmId) }
                                ?.let { alarm -> alarm.characterId == task.characterId &&
                                    alarm.commitmentTaskId == task.id && alarm.triggerAt == task.nextCheckAt } != true)) -> {
                    // A missed RESULT check is also a missed time-bound
                    // responsibility, not an action to quietly forget. The
                    // original check must not be replayed or deemed successful.
                    if (task.followUpKind in setOf("verification", "retry"))
                        task.nextCheckAt?.let { missedByRole.putIfAbsent(task.characterId, it) }
                    task.linkedAlarmId.let(LuluAlarmSystem::cancel)
                    changed = true
                    task.copy(
                        // A late verification or role-selected retry is NOT a
                        // verified outcome or an invitation to blindly redial.
                        // Keep the goal actionable under its original task ID.
                        status = if (task.followUpKind == "verification")
                            CommitmentTaskStatus.WaitingForFeedback else CommitmentTaskStatus.Blocked,
                        nextCheckAt = null,
                        linkedAlarmId = null,
                        followUpKind = "",
                        revision = task.revision + 1L,
                        updatedAt = now,
                        lastActionResult = "应用恢复时发现复查或有限重试时点已经错过；目标结果仍未确认，不擅自补拨；等待角色重新安排",
                    )
                }
                else -> task
            }
        }
        if (changed) persist(next)
        reconcileExpiredResponsibilities(now)
        // Older extractors could register the same wake-up twice when one goal
        // contained a parenthetical date. Keep the authoritative attempt and
        // all stored receipts, but retire the extra armed callback.
        mergeDuplicateTimedCommitments()
        // One-time migration of unequivocal duplicate daily self-plan/call tasks.
        // No chat events or independent commitments are deleted.
        appContext?.let {
            RoleDayScheduleStore.collectCoveredPlans(it, retired)
            restoreMissedDailyCalls(it, now)
            mutableTasks.value.filter { task ->
                task.repeat == "daily" && task.dueAt != null &&
                    task.status in setOf(CommitmentTaskStatus.WaitingForFeedback,
                        CommitmentTaskStatus.Blocked, CommitmentTaskStatus.Completed,
                        CommitmentTaskStatus.Expired) &&
                    (task.dailyNextAlarmId == null ||
                        task.dailyNextDueAt?.let { due -> CommitmentAlarmTiming.expired(due, now) } == true ||
                        task.dailyNextAlarmId?.let { id -> LuluAlarmSystem.find(it, id) == null } == true ||
                        task.status == CommitmentTaskStatus.Completed ||
                        // A crash can split the durable skip from promotion of
                        // tomorrow's already registered alarm. Only an explicit
                        // skip for this exact slot authorizes that transition.
                        (task.status == CommitmentTaskStatus.Expired && task.dailyAttempts.any {
                            it.dueAt == task.dueAt && it.status == DAILY_SKIP_STATUS
                        }))
            }.forEach { task -> ensureNextDailyOccurrence(it, task.id, now) }
            // Unknown outcomes of one-time AND daily promises must survive
            // process death. The next daily alarm is not last night's result;
            // nor is a missed one-time result check a completed task.
            // Check the real alarm/linked-plan authority before a bounded
            // SAME-role recovery decision. Missed native callbacks already
            // have an immediate coalesced role wake below.
            mutableTasks.value.filter { task ->
                task.needsUnverifiedCommitmentRecoveryCandidate(now)
            }.map(CommitmentTask::characterId).distinct()
                .filterNot(missedByRole::containsKey)
                .filter { role ->
                    CompanionSleepHandoff.uncovered(it, role, now).any { task ->
                        task.needsUnverifiedCommitmentRecoveryCandidate(now)
                    }
                }.forEach { role ->
                    ProactivePerceptionScheduler.scheduleUnfinishedCommitmentRecovery(it, role)
                }
            missedByRole.filter { (role, at) ->
                role in interruptedRoles || at.isAfter(now.minusSeconds(24 * 60 * 60L)) ||
                    mutableTasks.value.any { task -> task.characterId == role &&
                        task.retainsUnverifiedResponsibility() && task.needsUnverifiedCommitmentRecoveryCandidate(now) }
            }.forEach { (characterId, missedAt) ->
                runCatching {
                    ProactivePerceptionScheduler.scheduleMissedCommitmentReview(
                        it, characterId, missedAt)
                }.onFailure { error ->
                    android.util.Log.w("LuluCommitment",
                        "Missed commitment decision handoff could not be queued for $characterId", error)
                }
            }
        }
    }

    /**
     * Never replay an alarm missed while the app was stopped. The recurrence
     * itself survives restart: move directly to the next future local slot.
     * An in-flight call is left intact, even when the Activity reopens.
     */
    @Synchronized
    private fun restoreMissedDailyCalls(context: Context, now: Instant) {
        val overdue = mutableTasks.value.filter { task ->
            task.repeat == "daily" && task.dueAt != null &&
                // A pending effect-verification has not finished this night.
                // Only a completed/expired initial attempt may advance the
                // daily clock; otherwise the original responsibility vanishes.
                task.status in setOf(CommitmentTaskStatus.Completed, CommitmentTaskStatus.Expired) &&
                !task.dueAt.isAfter(now.minusSeconds(CommitmentAlarmTiming.DELIVERY_WINDOW_SECONDS)) &&
                (task.executionToken == null || inFlight[task.id] != task.executionToken) &&
                task.dailyNextAlarmId == null
        }
        overdue.forEach { task ->
            val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: java.time.ZoneId.systemDefault()
            // Roll from the daily anchor, not from a one-off override,
            // so a single postponed day does not permanently move the task.
            val next = task.nextUnskippedDailyDue(now, zone)
            task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
            val character = MigratedDomainStores.characters.get(task.characterId)
            if (task.deliveryAction == "start_call" &&
                !character.contactPolicy.proactiveCallsEnabled) {
                update(task.id) { old -> old.copy(status = CommitmentTaskStatus.Blocked,
                    linkedAlarmId = null, nextCheckAt = null, executionToken = null,
                    lastActionResult = "每日来电权限关闭；没有登记新的电话") }
                return@forEach
            }
            LuluAlarmSystem.create(task.characterId, character.displayName, next,
                task.goal, commitmentTaskId = task.id).onSuccess { alarm ->
                update(task.id) { old -> old.copy(status = CommitmentTaskStatus.Scheduled,
                    dueAt = next, nextCheckAt = next, linkedAlarmId = alarm.id,
                    dailyAttempts = old.dailyAttemptHistory(),
                    executionToken = null, attemptCount = 0,
                    completionEvidenceIds = emptyList(), lastVerificationReason = "",
                    wakeAttemptHistory = emptyList(),
                    lastActionResult = "已恢复下一次每日安排；上一轮时间=${task.dueAt?.atZone(zone)}；" +
                        (if (old.status == CommitmentTaskStatus.Completed && old.completionEvidenceIds.isNotEmpty())
                            "上一轮核验记录已归档；"
                        else "上一轮状态=${task.status}；上一轮真实回执=${task.lastActionResult.take(160)}；") +
                        "本次没有补拨旧电话，也不能据此认定主人已经睡着") }
            }.onFailure { error ->
                update(task.id) { old -> old.copy(status = CommitmentTaskStatus.Blocked,
                    linkedAlarmId = null, nextCheckAt = null, executionToken = null,
                    lastActionResult = "每日安排恢复失败：${error.message.orEmpty().take(120)}") }
            }
        }
    }

    /**
     * Atomically claims exactly one alarm-backed step. linkedAlarmId is a one-shot execution token:
     * the first receiver switches the task to Running and clears it; duplicate broadcasts therefore
     * cannot execute the same task revision again.
     */
    @Synchronized
    fun claimAlarmExecution(
        alarmId: String,
        scheduledAt: Instant? = null,
        receivedAt: Instant = Instant.now(),
        deliverySource: String = "系统闹钟",
    ): CommitmentTask? {
        if (alarmId.isBlank()) return null
        val current = mutableTasks.value.firstOrNull {
            (it.linkedAlarmId == alarmId && it.status.isActive()) ||
                (it.repeat == "daily" && it.dailyNextAlarmId == alarmId &&
                    it.status != CommitmentTaskStatus.Cancelled)
        } ?: return null
        val isNewDaily = current.dailyNextAlarmId == alarmId
        if (!isNewDaily && current.isStaleTimedOccurrence(receivedAt)) {
            reconcileExpiredResponsibilities(receivedAt)
            update(current.id) { expired ->
                if (expired.status != CommitmentTaskStatus.Expired || expired.dueAt != current.dueAt) expired
                else expired.copy(
                    lastAlarmScheduledAt = scheduledAt ?: current.nextCheckAt ?: current.dueAt,
                    lastAlarmReceivedAt = receivedAt,
                    lastAlarmDeliverySource = deliverySource,
                )
            }
            return null
        }
        // The alarm receiver can launch the process before Activity recovery.
        // Never let a legacy misrouted alarm trigger an unwanted new call.
        if (current.isMisroutedLiveHangup()) {
            current.linkedAlarmId?.let(LuluAlarmSystem::cancel)
            update(current.id) { task -> task.copy(
                status = CommitmentTaskStatus.Blocked, linkedAlarmId = null, nextCheckAt = null,
                lastActionResult = "旧版错误定时挂断已阻止，不能使用来电闹钟挂断当前电话",
            ) }
            return null
        }
        val deadline = scheduledAt ?: if (isNewDaily) current.dailyNextDueAt
            else current.nextCheckAt ?: current.dueAt
        if (deadline != null && !CommitmentAlarmTiming.due(deadline, receivedAt)) {
            if (CommitmentAlarmTiming.expired(deadline, receivedAt)) {
                if (isNewDaily) {
                    update(current.id) { old -> old.copy(
                        dailyNextDueAt = null, dailyNextAlarmId = null,
                        dailyAttempts = old.dailyAttempts + DailyCommitmentAttempt(
                            deadline, DAILY_DELIVERY_MISSED_STATUS, "下一次每日闹钟逾期，未补做或假称完成", 0),
                        lastActionResult = old.lastActionResult +
                            "；${deadline} 的每日执行因系统回调过期而错过",
                    ) }
                    appContext?.let { ensureNextDailyOccurrence(it, current.id, receivedAt) }
                } else update(current.id) { old -> old.copy(
                    status = when {
                        old.followUpKind == "verification" -> CommitmentTaskStatus.WaitingForFeedback
                        old.repeat == "daily" && !old.retainsUnverifiedResponsibility() -> CommitmentTaskStatus.Expired
                        else -> CommitmentTaskStatus.Blocked
                    },
                    linkedAlarmId = null, nextCheckAt = null, followUpKind = "",
                    lastAlarmScheduledAt = deadline, lastAlarmReceivedAt = receivedAt,
                    lastAlarmDeliverySource = deliverySource,
                    lastActionResult = "系统回调晚于原定执行窗口；没有擅自重拨，" +
                        "现交由本人依据当前时间、原责任与真实状态决定补救；目标仍未知",
                ) }
                // The missed native broadcast must still enter the existing
                // role-owned recovery decision. App restart already does this,
                // but that recovery path is not guaranteed to run before a
                // WorkManager backup callback consumes the late alarm.
                appContext?.let { context ->
                    runCatching {
                        ProactivePerceptionScheduler.scheduleMissedCommitmentReview(
                            context, current.characterId, deadline)
                    }.onFailure { error ->
                        android.util.Log.w("LuluCommitment",
                            "Could not hand off missed alarm for ${current.id}", error)
                    }
                }
            }
            return null
        }
        // Tomorrow is a distinct occurrence, even when yesterday's evidence
        // remains unknown or its explicitly selected review is still pending.
        val keepReview = isNewDaily && current.status == CommitmentTaskStatus.WaitingForFeedback &&
            current.isOutcomeReview() && current.linkedAlarmId != null &&
            current.nextCheckAt?.let { !CommitmentAlarmTiming.expired(it, receivedAt) } == true
        val past = if (isNewDaily) current.dailyAttempt(
            if (keepReview) current.linkedAlarmId else null,
            if (keepReview) current.nextCheckAt else null,
        ) else null
        if (isNewDaily && past?.reviewAlarmId == null) current.linkedAlarmId?.let(LuluAlarmSystem::cancel)
        val claimed = current.copy(
            status = CommitmentTaskStatus.Running,
            // Existing alarm-only wake duties must also use the real call
            // channel. The call runtime still checks the role's authorization.
            deliveryAction = if (current.isWakeResponsibility() &&
                (isNewDaily || current.followUpKind != "verification")) "start_call" else current.deliveryAction,
            dueAt = if (isNewDaily) deadline else current.dueAt,
            dailyNextDueAt = if (isNewDaily) null else current.dailyNextDueAt,
            dailyNextAlarmId = if (isNewDaily) null else current.dailyNextAlarmId,
            dailyAttempts = if (past == null) current.dailyAttempts else current.dailyAttempts + past,
            linkedAlarmId = null,
            nextCheckAt = if (isNewDaily) null else current.nextCheckAt,
            followUpKind = if (isNewDaily) "" else current.followUpKind,
            attemptCount = if (isNewDaily) 0 else current.attemptCount,
            wakeAttemptHistory = if (isNewDaily) emptyList() else current.wakeAttemptHistory,
            completionEvidenceIds = if (isNewDaily) emptyList() else current.completionEvidenceIds,
            lastVerificationReason = if (isNewDaily) "" else current.lastVerificationReason,
            executionToken = alarmId,
            revision = current.revision + 1L,
            updatedAt = receivedAt,
            lastAlarmScheduledAt = deadline,
            lastAlarmReceivedAt = receivedAt,
            lastAlarmDeliverySource = deliverySource,
            lastActionResult = "到期步骤已领取，正在执行",
        )
        val occurrence = if (isNewDaily && current.workshopTarget?.declared == true)
            claimed.copy(workshopTarget = WorkshopDelivery.transition(current, claimed)) else claimed
        inFlight[current.id] = alarmId
        try {
            persist(listOf(occurrence) + mutableTasks.value.filterNot { it.id == current.id })
        } catch (error: Exception) {
            inFlight.remove(current.id)
            throw error
        }
        return occurrence
    }

    /** A late verification callback cannot consume another day's action token. */
    @Synchronized
    internal fun claimPastDailyReview(alarmId: String, scheduledAt: Instant,
        receivedAt: Instant): Pair<CommitmentTask, DailyCommitmentAttempt>? {
        if (alarmId.isBlank() || scheduledAt.isAfter(receivedAt)) return null
        val task = mutableTasks.value.singleOrNull { row ->
            row.dailyAttempts.any { it.reviewAlarmId == alarmId }
        } ?: return null
        if (task.status == CommitmentTaskStatus.Cancelled || task.repeat != "daily" ||
            mutableTasks.value.any { alarmId == it.linkedAlarmId || alarmId == it.dailyNextAlarmId }) return null
        val past = task.dailyAttempts.singleOrNull { it.reviewAlarmId == alarmId } ?: return null
        if (past.reviewAt != scheduledAt || past.reviewReceivedAt != null ||
            past.status != CommitmentTaskStatus.WaitingForFeedback.name ||
            task.dailyAttempts.any { it !== past && it.dueAt == past.dueAt }) return null
        saveHistoryOnly(task, task.dailyAttempts.map { old ->
            if (old === past) old.copy(reviewAlarmId = null, reviewReceivedAt = receivedAt) else old
        })
        return if (CommitmentAlarmTiming.due(scheduledAt, receivedAt)) task to past else null
    }

    @Synchronized
    internal fun finishAlarmExecution(taskId: String, token: String?) {
        if (inFlight[taskId] == token) inFlight.remove(taskId)
    }

    /** The generic alarm tool does not decide the scope of a recurring
     * responsibility, a delivery, or an outstanding result review. */
    @Synchronized
    internal fun cancelStandaloneAlarm(context: Context, characterId: String, id: String): Boolean {
        initialize(context)
        val alarm = LuluAlarmSystem.find(context, id) ?: return false
        if (alarm.characterId != characterId || !alarm.triggerAt.isAfter(Instant.now())) return false
        val linked = mutableTasks.value.filter { task ->
            task.id == alarm.commitmentTaskId || task.linkedAlarmId == id || task.dailyNextAlarmId == id ||
                task.dailyAttempts.any { it.reviewAlarmId == id }
        }
        if (linked.isEmpty() && alarm.commitmentTaskId == null)
            return LuluAlarmSystem.cancelUnlinkedAlarm(id, characterId)
        val task = linked.singleOrNull() ?: return false
        if (task.characterId != characterId || !task.isStandaloneDeviceAlarm() ||
            task.id != alarm.commitmentTaskId || task.linkedAlarmId != id ||
            task.dueAt != alarm.triggerAt || task.isOutcomeReview()) return false
        return cancel(task.id, "通过取消闹钟工具停止独立本机闹钟") != null &&
            LuluAlarmSystem.find(context, id) == null
    }

    @Synchronized
    fun cancel(id: String, reason: String): CommitmentTask? {
        val current = mutableTasks.value.singleOrNull { it.id == id } ?: return null
        return stopIfUnchanged(current, reason, null)
    }

    internal fun cancelByUser(expected: CommitmentTask, action: String): CommitmentTask? =
        cancelIfUnchanged(expected, CommitmentCancellation(
            CommitmentCancellation.Origin.UserControl, action, Instant.now()))

    internal fun cancelIfUnchanged(expected: CommitmentTask, decision: CommitmentCancellation): CommitmentTask? =
        stopIfUnchanged(expected, decision.receipt(occurrence = false),
            decision.copy(previousResult = expected.lastActionResult))

    @Synchronized
    private fun stopIfUnchanged(expected: CommitmentTask, receipt: String,
        decision: CommitmentCancellation?,
        retireDuplicate: Boolean = false,
    ): CommitmentTask? {
        // Only duplicate reconciliation can retire an old, already expired
        // registration. A stale user/model decision cannot rewrite history.
        if (mutableTasks.value.singleOrNull { it.id == expected.id } != expected) return null
        if (!expected.status.isActive() &&
            !(retireDuplicate && expected.status == CommitmentTaskStatus.Expired)) return null
        val saved = updateLocked(expected.id, verifyWrite = true) { task ->
            task.copy(status = CommitmentTaskStatus.Cancelled, nextCheckAt = null,
                linkedAlarmId = null, executionToken = null, followUpKind = "",
                startNow = false, immediateRetryAt = null, lastActionResult = receipt,
                cancellation = decision)
        } ?: return null
        expected.linkedAlarmId?.let { cancelOwnedAlarm(expected, it) }
        inFlight.remove(expected.id)
        com.jiacimu.lulu.system.LuluAudibleWakeRinger.stop(expected.id)
        return saved
    }

    private fun cancelOwnedAlarm(task: CommitmentTask, alarmId: String) {
        LuluAlarmSystem.cancelCommitmentAlarm(alarmId, task.characterId, task.id)
    }

    /**
     * The model supplies the exact configured occurrence, never a date word.
     * Write the skip before revoking callbacks so process death cannot restore it.
     * Yesterday's actual delivery and its own review are not tomorrow's task.
     */
    @Synchronized
    internal fun skipDailyOccurrence(characterId: String, id: String, at: Instant,
        evidenceIds: List<String>, now: Instant = Instant.now(),
        decision: CommitmentCancellation? = null,
        expected: CommitmentTask? = null,
    ): CommitmentTask? {
        val task = mutableTasks.value.firstOrNull {
            it.id == id && it.characterId == characterId && it.repeat == "daily" &&
                it.status != CommitmentTaskStatus.Cancelled
        } ?: return null
        if (expected != null && task != expected) return null
        if (task.dailyAttempts.any { it.dueAt == at && it.status == DAILY_SKIP_STATUS }) return task
        val upcoming = task.dailyNextDueAt == at
        val current = task.dueAt == at && task.isCurrentResponsibility(now)
        if (!upcoming && !current) return null
        // Resolve the exact child-plan interval before committing Skipped or revoking alarms.
        // This interval is only for an explicit skip, never a deadline on the responsibility.
        val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            ?: java.time.ZoneId.systemDefault()
        val (after, before) = try {
            val day = at.atZone(zone).toLocalDate()
            val following = task.dailyNextDueAt?.takeIf { it.isAfter(at) }
            val end = task.copy(dueAt = at).resultWindowEnd()
            if (end == null) {
                // Midnight can still belong to yesterday's review. Respect a retimed
                // next occurrence, but never sweep the gap after missed/skipped days.
                val base = task.dailyBaseDueAt ?: task.dueAt ?: return null
                val tomorrow = day.plusDays(1)
                val next = following?.takeUnless { it.atZone(zone).toLocalDate().isAfter(tomorrow) }
                    ?: tomorrow.atTime(base.atZone(zone).toLocalTime()).atZone(zone).toInstant()
                at to next
            } else {
                val localStart = day.atStartOfDay(zone).toInstant()
                val previousEnd = if (upcoming) task.resultWindowEnd() else null
                val start = maxOf(localStart, previousEnd?.let { minOf(it, at) } ?: localStart)
                start to minOf(end, following ?: end)
            }
        } catch (_: java.time.DateTimeException) {
            return null // An unrepresentable legacy slot cannot safely identify a plan range.
        }
        val receipt = decision?.receipt(occurrence = true) ?: DAILY_SKIP_RECEIPT
        val previous = if (current) task.lastActionResult else ""
        // A correction from a different conversation must never become a
        // creation source whose removal would delete the whole daily task.
        val result = updateLocked(id, verifyWrite = true) { old ->
            val saved = old.copy(
                dailyBaseDueAt = old.dailyBaseDueAt ?: old.dueAt,
                dailyAttempts = (old.dailyAttempts + DailyCommitmentAttempt(at, DAILY_SKIP_STATUS,
                    listOf(previous, receipt).filter(String::isNotBlank).joinToString("；"),
                    if (current) old.attemptCount else 0, cancellation = decision)).sortedBy { it.dueAt },
                sourceEventIds = if (decision == null) (old.sourceEventIds + evidenceIds).distinct()
                    else old.sourceEventIds,
            )
            if (upcoming) saved.copy(dailyNextDueAt = null, dailyNextAlarmId = null)
            else saved.copy(status = CommitmentTaskStatus.Expired, linkedAlarmId = null,
                executionToken = null, nextCheckAt = null, followUpKind = "", startNow = false,
                immediateRetryAt = null, lastActionResult = receipt)
        } ?: return null
        if (current && !upcoming) {
            task.linkedAlarmId?.let { cancelOwnedAlarm(task, it) }
            inFlight.remove(id)
            com.jiacimu.lulu.system.LuluAudibleWakeRinger.stop(id)
        }
        appContext?.let { context ->
            RoleDayScheduleStore.cancelPendingLinkedCommitmentPlans(context, characterId, id,
                DAILY_SKIP_RECEIPT, now, from = after, until = before)
            ensureNextDailyOccurrence(context, id, now)
        }
        return mutableTasks.value.firstOrNull { it.id == id } ?: result
    }

    /** Parent changes revoke only pending executions; completed evidence stays. */
    internal fun revokePendingLinkedPlans(id: String, reason: String) {
        val task = mutableTasks.value.firstOrNull { it.id == id } ?: return
        appContext?.let { context ->
            RoleDayScheduleStore.cancelPendingLinkedCommitmentPlans(
                context, task.characterId, id, reason)
        }
    }

    /**
     * A recurring authorized clock is independent of the result verification.
     * Both belong to this one existing task ID, never to two fake promises.
     */
    @Synchronized
    internal fun advanceDailyAfterAttempt(
        context: Context, taskId: String, executionToken: String?,
        now: Instant = Instant.now(), outcomeReview: Boolean = false,
    ) {
        if (outcomeReview) return
        val task = mutableTasks.value.firstOrNull { it.id == taskId } ?: return
        if (task.repeat != "daily" || task.executionToken == null ||
            task.executionToken != executionToken) return
        ensureNextDailyOccurrence(context, taskId, now)
    }

    @Synchronized
    internal fun ensureNextDailyOccurrence(context: Context, taskId: String,
        now: Instant = Instant.now(),
    ) {
        val task = mutableTasks.value.firstOrNull { it.id == taskId } ?: return
        if (task.repeat != "daily" || task.dueAt == null ||
            task.status in setOf(CommitmentTaskStatus.Cancelled, CommitmentTaskStatus.NeedsClarification))
            return
        if (task.status == CommitmentTaskStatus.Scheduled && task.linkedAlarmId != null)
            return

        val existing = task.dailyNextAlarmId
        val registered = existing?.let { LuluAlarmSystem.find(context, it) }
        if (registered != null && task.dailyNextDueAt == registered.triggerAt &&
            !CommitmentAlarmTiming.expired(registered.triggerAt, now) &&
            registered.characterId == task.characterId && registered.commitmentTaskId == task.id) {
            if (task.status in setOf(CommitmentTaskStatus.Completed, CommitmentTaskStatus.Expired)) {
                update(taskId) { old -> old.copy(
                    status = CommitmentTaskStatus.Scheduled, dueAt = old.dailyNextDueAt,
                    nextCheckAt = old.dailyNextDueAt, linkedAlarmId = old.dailyNextAlarmId,
                    dailyAttempts = old.dailyAttemptHistory(),
                    dailyNextDueAt = null, dailyNextAlarmId = null,
                    executionToken = null, attemptCount = 0, followUpKind = "",
                    completionEvidenceIds = emptyList(), lastVerificationReason = "",
                    wakeAttemptHistory = emptyList(),
                    lastActionResult = "下一次每日行动已登记；上一轮真实回执已归档")
                }
            }
            return
        }
        if (existing != null) {
            cancelOwnedAlarm(task, existing)
            update(taskId) { old ->
                val skipped = old.dailyNextDueAt
                    ?.takeIf { CommitmentAlarmTiming.expired(it, now) }
                old.copy(dailyNextDueAt = null, dailyNextAlarmId = null,
                    dailyAttempts = if (skipped == null) old.dailyAttempts
                        else old.dailyAttempts + DailyCommitmentAttempt(
                            skipped, DAILY_DELIVERY_MISSED_STATUS, "设备恢复时已错过本轮每日时刻；未补发、未算履行", 0))
            }
        }
        val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            ?: java.time.ZoneId.systemDefault()
        val next = task.nextUnskippedDailyDue(now, zone)
        if (task.deliveryAction == "start_call" &&
            !MigratedDomainStores.characters.get(task.characterId).contactPolicy.proactiveCallsEnabled) {
            update(taskId) { old -> old.copy(lastActionResult =
                old.lastActionResult.take(220) + "；下一次每日来电未登记：主动来电权限关闭") }
            return
        }
        val characterName = MigratedDomainStores.characters.get(task.characterId).displayName
        LuluAlarmSystem.create(task.characterId, characterName, next, task.goal,
            commitmentTaskId = task.id).onSuccess { alarm ->
            val latest = mutableTasks.value.firstOrNull { it.id == taskId }
            if (latest == null || latest.status == CommitmentTaskStatus.Cancelled ||
                latest.dailyNextAlarmId != null) {
                LuluAlarmSystem.cancel(alarm.id)
                return@onSuccess
            }
            update(taskId) { current ->
                if (current.status in setOf(CommitmentTaskStatus.Completed, CommitmentTaskStatus.Expired))
                    current.copy(status = CommitmentTaskStatus.Scheduled,
                        dueAt = next, nextCheckAt = next, linkedAlarmId = alarm.id,
                        dailyAttempts = current.dailyAttemptHistory(),
                        executionToken = null, attemptCount = 0, followUpKind = "",
                        completionEvidenceIds = emptyList(), lastVerificationReason = "",
                        wakeAttemptHistory = emptyList(),
                        lastActionResult = "下一次每日行动已登记；上一轮真实回执已归档")
                else current.copy(dailyNextDueAt = next, dailyNextAlarmId = alarm.id)
            }
        }.onFailure { error ->
            update(taskId) { old -> old.copy(lastActionResult =
                old.lastActionResult.take(220) +
                    "；下次每日执行登记失败：" + error.message.orEmpty().take(120)) }
        }
    }

    /**
     * Existing stored appointments are reconciled without erasing real attempts.
     * A second date-annotated copy of exactly the same action/time/goal must
     * not leave a second wake-up or calendar card. Distinct goals and executed
     * occurrences remain independent.
     */
    @Synchronized
    internal fun mergeDuplicateTimedCommitments() {
        val candidates = mutableTasks.value.filter {
            it.dueAt != null && it.status in setOf(
                CommitmentTaskStatus.Scheduled, CommitmentTaskStatus.WaitingForFeedback,
                CommitmentTaskStatus.Blocked, CommitmentTaskStatus.Expired,
                CommitmentTaskStatus.Completed)
        }.sortedWith(compareByDescending<CommitmentTask> {
            it.status == CommitmentTaskStatus.Completed
        }.thenByDescending { it.lastAlarmReceivedAt != null }
            .thenByDescending { it.attemptCount }
            // If neither has execution evidence, the recurring reminder is
            // the canonical record. Do not throw away tomorrow's occurrence.
            .thenByDescending { it.repeat == "daily" }
            .thenBy { it.createdAt })
        val kept = mutableListOf<CommitmentTask>()
        candidates.forEach { task ->
            val original = kept.firstOrNull { sameRecordedTimedCommitment(it, task) }
            if (original == null) {
                kept.add(task)
            } else if (task.status == CommitmentTaskStatus.Completed ||
                (task.lastAlarmReceivedAt != null && original.lastAlarmReceivedAt != null) ||
                // Two separately claimed/delivered occurrences are real
                // independent receipts even when an old repeated goal has
                // identical text and clock time. Only *unexecuted* duplicate
                // registrations may be safely retired here.
                (task.attemptCount > 0 && original.attemptCount > 0 &&
                    !task.executionToken.isNullOrBlank() &&
                    !original.executionToken.isNullOrBlank() &&
                    task.executionToken != original.executionToken)) {
                // Two independently executed calls must retain their separate
                // factual results; de-duplication cannot rewrite real history.
                kept.add(task)
            } else {
                // Old versions could create a once-only and a daily record
                // for the same accepted reminder. If the one-off has the
                // authoritative delivery receipt, keep its ID and upgrade its
                // recurrence rather than cancelling the only daily promise.
                if (task.repeat == "daily" && original.repeat != "daily") {
                    update(original.id) { current ->
                        current.copy(repeat = "daily",
                            dailyBaseDueAt = current.dailyBaseDueAt ?: task.dailyBaseDueAt ?: task.dueAt,
                            sourceEventIds = (current.sourceEventIds + task.sourceEventIds).distinct())
                    }
                }
                stopIfUnchanged(task, "重复定时约定已整理：保留原约定 ${original.id}；" +
                    "旧任务回执：${task.readableLastResult()}", decision = null, retireDuplicate = true)
            }
        }
    }

    /** A genuine missed, accepted task gets one same-role recovery opportunity.
     * App/boot callback paths share this bridge; no second model lane is added. */
    internal fun handoffMissedCommitment(characterId: String, originalDueAt: Instant) {
        appContext?.let { context ->
            runCatching {
                ProactivePerceptionScheduler.scheduleMissedCommitmentReview(
                    context, characterId, originalDueAt)
            }.onFailure { error ->
                android.util.Log.w("LuluCommitment",
                    "Missed commitment decision handoff failed for $characterId", error)
            }
        }
    }

    /**
     * The one coupled transaction is entered in Task -> Plan order. The caller
     * already holds both monitors and has reloaded the entire plan. Never call
     * update { current } for a rejected attempt: even that advances revision.
     */
    internal fun confirmPlanOwnerLocked(expected: CommitmentTask, inheritDaily: Boolean): Boolean {
        check(Thread.holdsLock(this) && Thread.holdsLock(RoleDayScheduleStore))
        val storage = prefs ?: return false
        val current = mutableTasks.value.singleOrNull { it.id == expected.id } ?: return false
        if (current != expected || !isAuthoritativeScheduledReminder(current)) return false
        if (publishedPayload == null || storage.getString(KEY_TASKS, null) != publishedPayload) return false
        if (!inheritDaily) return true
        if (current.repeat != "once" || current.status != CommitmentTaskStatus.Scheduled ||
            current.dueAt == null || current.linkedAlarmId.isNullOrBlank()) return false
        // This changes recurrence ONLY. No new alarm, success, token or evidence.
        // The durable write must precede removal, so a partial write can be retried.
        val accepted = updateLocked(current.id, verifyWrite = true) { it.copy(repeat = "daily") } ?: return false
        return mutableTasks.value.singleOrNull { it.id == expected.id } == accepted &&
            storage.getString(KEY_TASKS, null) == publishedPayload
    }

    /** Keep the daily self-plan and clock reminder stores from double-firing. */
    internal fun mergeDailyDuplicates() {
        mergeDuplicateTimedCommitments()
        appContext?.let(RoleDayScheduleStore::mergeMatchingDailyCallPlans)
    }

    /** Removing a 辞海 promise removes the executable obligation and alarm. */
    @Synchronized
    fun remove(id: String): Boolean {
        val current = mutableTasks.value.firstOrNull { it.id == id } ?: return false
        current.linkedAlarmId?.let(LuluAlarmSystem::cancel)
        current.dailyNextAlarmId?.let(LuluAlarmSystem::cancel)
        current.dailyAttempts.mapNotNull { it.reviewAlarmId }.forEach(LuluAlarmSystem::cancel)
        appContext?.let { RoleDayScheduleStore.removeLinkedCommitmentPlans(it, current.characterId, id) }
        persist(mutableTasks.value.filterNot { it.id == id })
        return true
    }

    /** Rephrasing an already-delivered promise does not undo its real alarm or call plan. */
    @Synchronized fun rebindReplySources(oldIds: Set<String>, newId: String) {
        if (newId.isBlank()) return
        val next = mutableTasks.value.map { task ->
            if (task.sourceEventIds.none(oldIds::contains)) task else task.copy(
                sourceEventIds = (task.sourceEventIds.filterNot(oldIds::contains) + newId).distinct(),
            )
        }
        persist(next)
    }

    /** A deleted/revised witness cannot keep an outcome falsely marked verified. */
    @Synchronized
    internal fun invalidateCompletionEvidence(eventId: String, recalledWorkRoom: String? = null, role: String? = null) {
        if (eventId.isBlank()) return
        fun DailyCommitmentAttempt.affected() = status == CommitmentTaskStatus.Completed.name &&
            eventId in completionEvidenceIds && (recalledWorkRoom == null ||
            (workshopRoom == recalledWorkRoom && workshopRole != null && workshopRole == role))

        val historyOnly = java.util.IdentityHashMap<CommitmentTask, List<DailyCommitmentAttempt>>()
        mutableTasks.value.forEach { task ->
            if (recalledWorkRoom != null && task.characterId != role) return@forEach
            val live = task.status == CommitmentTaskStatus.Completed && eventId in task.completionEvidenceIds &&
                (recalledWorkRoom == null || (task.workshopTarget?.bound == true &&
                    task.workshopTarget.room == recalledWorkRoom))
            // A verdict can depend jointly on several citations, as for the current
            // round. Do not independently re-judge it from the remaining citations.
            val history = if (task.dailyAttempts.none { it.affected() }) task.dailyAttempts
                else task.dailyAttempts.map { past ->
                    if (!past.affected()) past else past.copy(
                        status = CommitmentTaskStatus.WaitingForFeedback.name,
                        result = "本轮核验证据已被撤回或修改，结果待重新核实",
                        completionEvidenceIds = emptyList(), workshopRoom = null, workshopRole = null,
                    )
                }
            if (live) {
                update(task.id) { old -> old.copy(
                    status = CommitmentTaskStatus.WaitingForFeedback,
                    completionEvidenceIds = emptyList(),
                    lastVerificationReason = "原核验证据已被撤回或修改，需要重新判断",
                    lastActionResult = "原核验证据已失效，重新进入待核实；不自动重拨或重启旧闹钟",
                    dailyAttempts = history,
                ) }
            } else if (history !== task.dailyAttempts) historyOnly[task] = history
        }
        // A historical correction is not a new revision of the current action.
        // Preserve its token, alarms, review, plans and even its updated time.
        if (historyOnly.isNotEmpty()) persist(mutableTasks.value.map { task ->
            historyOnly[task]?.let { task.copy(dailyAttempts = it) } ?: task
        })
    }

    @Synchronized
    fun removeBySourceEvent(eventId: String) {
        val affected = mutableTasks.value.filter { eventId in it.sourceEventIds }
        affected.forEach { task ->
            task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
            task.dailyNextAlarmId?.let(LuluAlarmSystem::cancel)
            task.dailyAttempts.mapNotNull { it.reviewAlarmId }.forEach(LuluAlarmSystem::cancel)
        }
        persist(mutableTasks.value.filterNot { eventId in it.sourceEventIds })
    }

    @Synchronized
    fun clearCharacter(characterId: String) {
        mutableTasks.value.filter { it.characterId == characterId }
            .forEach { task ->
                task.linkedAlarmId?.let(LuluAlarmSystem::cancel)
                task.dailyNextAlarmId?.let(LuluAlarmSystem::cancel)
                task.dailyAttempts.mapNotNull { it.reviewAlarmId }.forEach(LuluAlarmSystem::cancel)
            }
        persist(mutableTasks.value.filterNot { it.characterId == characterId })
    }

    private fun persist(values: List<CommitmentTask>, verifyWrite: Boolean = false): Boolean {
        val next = values.sortedByDescending(CommitmentTask::updatedAt)
        prefs?.let {
            val raw = encodeCommitmentTasks(next)
            check(it.edit().putString(KEY_TASKS, raw).commit()) { "定时约定未能保存" }
            // Never let a later hot retry mistake an unconfirmed upgrade for
            // an already-saved daily owner. Other task writes retain their cost.
            if (verifyWrite && it.getString(KEY_TASKS, null) != raw) return false
            publishedPayload = raw
        }
        mutableTasks.value = next
        return true
    }
}

