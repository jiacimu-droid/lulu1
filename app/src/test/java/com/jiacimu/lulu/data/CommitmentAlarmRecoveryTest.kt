package com.jiacimu.lulu.data

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import com.jiacimu.lulu.system.CommitmentAlarmDelivery
import com.jiacimu.lulu.system.CommitmentAlarmService
import com.jiacimu.lulu.system.LuluAlarmReceiver
import com.jiacimu.lulu.system.LuluAlarmSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentAlarmRecoveryTest {
    private lateinit var context: Context

    @Before fun before() {
        MemoryTestEnvironment.release()
        context = RuntimeEnvironment.getApplication()
        // Manifest-free Robolectric does not start the WorkManager initializer.
        runCatching {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        }
        detach(CommitmentTaskStore, "prefs")
        @Suppress("UNCHECKED_CAST")
        (CommitmentTaskStore.javaClass.getDeclaredField("inFlight").apply { isAccessible = true }
            .get(CommitmentTaskStore) as MutableMap<String, String>).clear()
        context.getSharedPreferences("lulu_commitment_tasks", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE).edit().clear().commit()
        ProactiveIncomingCallStore.clear()
        detach(ProactiveIncomingCallStore, "prefs")
        ProactiveIncomingCallStore.initialize(context)
        CommitmentTaskStore.initialize(context)
        LuluAlarmSystem.initialize(context)
    }

    @After fun after() {
        ProactiveIncomingCallStore.clear()
        CommitmentTaskStore.snapshot().forEach {
            CommitmentTaskStore.finishAlarmExecution(it.id, it.executionToken)
            CommitmentTaskStore.remove(it.id)
        }
        detach(CommitmentTaskStore, "prefs")
        detach(ProactiveIncomingCallStore, "prefs")
        MemoryTestEnvironment.release()
    }

    @Test fun modelResultReviewKeepsOriginalDeadlineAndAttemptBudgetAndSurvivesReload() = runBlocking {
        val task = saveTask(Instant.now().minusSeconds(600))
        val original = CommitmentTaskStore.update(task.id) { it.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            attemptCount = 3, linkedAlarmId = null, nextCheckAt = null) }!!
        val at = Instant.now().plusSeconds(240)
        val draft = CommitmentTaskDraft(action = "review", goal = "",
            targetTaskId = task.id, dueAt = at, verificationReason = "仍缺少醒来证据，稍后检查实际反馈")
        assertEquals(task.id, scheduleCommitmentReview(task.characterId, draft).appliedTaskId)
        val reviewed = current(task)
        assertEquals(original.dueAt, reviewed.dueAt)
        assertEquals(3, reviewed.attemptCount)
        assertEquals(original.completionCondition, reviewed.completionCondition)
        assertEquals("verification", reviewed.followUpKind)
        assertEquals(at, reviewed.nextCheckAt)
        assertTrue(LuluAlarmSystem.list().single { it.id == reviewed.linkedAlarmId }.silentCallback)
        assertEquals(task.id, scheduleCommitmentReview(task.characterId, draft).appliedTaskId)
        assertEquals(reviewed.linkedAlarmId, current(task).linkedAlarmId)
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        assertEquals(reviewed.nextCheckAt, current(task).nextCheckAt)
        assertEquals(3, current(task).attemptCount)
    }

    @Test fun actualAlarmExecutionSeparatesOneShotClocksFromUnverifiedDuties() = runBlocking {
        val now = Instant.now()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val sound = context.getSystemService(android.media.AudioManager::class.java)
        val alarmStream = android.media.AudioManager.STREAM_ALARM
        val previousVolume = sound.getStreamVolume(alarmStream)
        // A posted notification is observable, but cannot prove the alarm was
        // audible or that a user performed the task.
        sound.setStreamVolume(alarmStream, 0, 0)
        try {
            suspend fun deliver(id: String, title: String): CommitmentTask {
                val task = CommitmentTaskStore.save(CommitmentTask(id = id, characterId = "role",
                    goal = title, dueAt = now, status = CommitmentTaskStatus.Running,
                    deliveryAction = "alarm_only", executionToken = "claimed-$id"))
                CommitmentExecutor.onAlarm(context, task, "合成角色", now)
                val delivered = current(task)
                assertEquals(1, delivered.attemptCount)
                assertTrue(manager.activeNotifications.any { it.id == id.hashCode() })
                assertNotEquals(CommitmentTaskStatus.Completed, delivered.status)
                assertTrue(delivered.completionEvidenceIds.isEmpty())
                assertTrue(delivered.wakeAttemptHistory.isEmpty())
                assertTrue(delivered.lastActionResult.contains("音频未成功播放"))
                assertTrue(delivered.lastActionResult.contains("已显示通知"))
                assertFalse(delivered.lastActionResult.contains("角色选择"))
                assertFalse(delivered.lastActionResult.contains("重试"))
                return delivered
            }
            val clock = deliver("tool-task-tool-role-test", "本机闹钟：叫醒我起床")
            assertTrue(clock.lastActionResult.contains("独立闹钟仅投递一次"))
            assertNull(clock.linkedAlarmId)
            assertNull(clock.nextCheckAt)
            assertTrue(LuluAlarmSystem.list().isEmpty())
            val duty = deliver("exam-duty", "核对报名结果")
            assertTrue(duty.lastActionResult.contains("已安排结果复查，目标仍未核实"))
            val review = LuluAlarmSystem.list().single()
            assertEquals(duty.id, review.commitmentTaskId)
            assertEquals(duty.linkedAlarmId, review.id)
            assertEquals(now.plusSeconds(300), review.triggerAt)
            assertEquals(review.triggerAt, duty.nextCheckAt)
            assertTrue(review.silentCallback)
            assertEquals("verification", duty.followUpKind)
            assertEquals(CommitmentTaskStatus.WaitingForFeedback, duty.status)
            assertTrue(duty.retainsUnverifiedResponsibility())
        } finally {
            sound.setStreamVolume(alarmStream, previousVolume, 0)
            manager.cancelAll()
        }
    }

    @Test fun oldUnclassifiedDutyKeepsExactChosenTimeAndOnlyOneSilentReviewAcrossRestarts() = runBlocking {
        val now = Instant.now()
        val original = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "核对报销到账",
            dueAt = now.minusSeconds(4L * 86400), status = CommitmentTaskStatus.WaitingForFeedback,
            attemptCount = 2, lastActionResult = "仅提交过申请", promiseKind = ""))
        val unrelated = LuluAlarmSystem.create("role", "本人", now.plusSeconds(900), "独立安排").getOrThrow()
        for (minutes in listOf(1L, 50L, 180L)) {
            val at = now.plusSeconds(minutes * 60)
            val draft = CommitmentTaskDraft("review", "", targetTaskId = original.id,
                dueAt = at, verificationReason = "回执待核查")
            val view = CommitmentProofView(listOf(current(original)), emptyList())
            assertEquals(original.id, scheduleCommitmentReview("role", draft, now, view).appliedTaskId)
            val saved = current(original)
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            CommitmentTaskStore.reconcileAfterRestart(now)
            val reloaded = current(original)
            assertEquals(saved, reloaded)
            assertTrue(reloaded.isCurrentResponsibility(now))
            assertNull(reloaded.resultWindowEnd())
            assertEquals(original.dueAt, reloaded.dueAt)
            assertEquals(original.attemptCount, reloaded.attemptCount)
            assertEquals(original.lastActionResult, reloaded.lastActionResult)
            assertEquals(at, reloaded.nextCheckAt)
            val alarm = LuluAlarmSystem.list().single { it.commitmentTaskId == original.id }
            assertEquals(saved.linkedAlarmId, alarm.id)
            assertTrue(alarm.silentCallback)
            assertEquals(at, alarm.triggerAt)
            assertEquals(unrelated, LuluAlarmSystem.find(context, unrelated.id))
        }
    }

    @Test fun staleReviewCannotReplaceAnotherOccurrenceOrCancelReusedAlarmId() = runBlocking {
        val now = Instant.now()
        val other = LuluAlarmSystem.create("other", "他人", now.plusSeconds(900), "别的约定",
            commitmentTaskId = "foreign").getOrThrow()
        val old = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "复查",
            status = CommitmentTaskStatus.WaitingForFeedback, repeat = "daily",
            dueAt = now.minusSeconds(86400), linkedAlarmId = other.id))
        val stale = CommitmentProofView(listOf(old), emptyList())
        val replacement = CommitmentTaskStore.save(old.copy(dueAt = now.minusSeconds(60)))
        assertEquals(old.revision, replacement.revision)
        val draft = CommitmentTaskDraft("review", "", targetTaskId = old.id, dueAt = now.plusSeconds(600),
            verificationReason = "核对实际进展")
        for (recovery in listOf(false, true)) {
            val outcome = applyCommitmentTaskDrafts("role", "turn", emptyList(), listOf(draft),
                proofView = if (recovery) null else stale, cancellationView = stale).single()
            assertNull(outcome.appliedTaskId)
            assertEquals(replacement, current(old))
            assertEquals(listOf(other), LuluAlarmSystem.list())
        }
        assertEquals(old.id, scheduleCommitmentReview("role", draft, now,
            CommitmentProofView(listOf(replacement), emptyList())).appliedTaskId)
        assertNotEquals(other.id, current(old).linkedAlarmId)
        assertEquals(other, LuluAlarmSystem.find(context, other.id))
    }

    @Test fun restartBetweenSavingTodaysSkipAndPromotingTomorrowKeepsTheRegisteredAlarmOnce() {
        val now = Instant.now()
        val due = now.minusSeconds(600)
        val next = due.plusSeconds(86400)
        val original = CommitmentTask(characterId = "role", goal = "核对练习", dueAt = due, repeat = "daily")
        val alarm = LuluAlarmSystem.create("role", "本人", next, original.goal,
            commitmentTaskId = original.id).getOrThrow()
        val skip = DailyCommitmentAttempt(due, DAILY_SKIP_STATUS, "仅跳过这次", 1)
        val interrupted = CommitmentTaskStore.save(original.copy(status = CommitmentTaskStatus.Expired,
            dailyBaseDueAt = due, dailyAttempts = listOf(skip), dailyNextDueAt = next, dailyNextAlarmId = alarm.id))
        repeat(2) {
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            CommitmentTaskStore.reconcileAfterRestart(now)
            val restored = current(original)
            assertEquals(CommitmentTaskStatus.Scheduled, restored.status)
            assertEquals(interrupted.revision + 1, restored.revision)
            assertEquals(next, restored.dueAt)
            assertEquals(next, restored.nextCheckAt)
            assertEquals(alarm.id, restored.linkedAlarmId)
            assertNull(restored.dailyNextAlarmId)
            assertEquals(listOf(skip), restored.dailyAttempts)
            assertEquals(listOf(alarm), LuluAlarmSystem.list())
        }
    }

    @Test fun bedtimeChoosesExactNextReviewOnSameCardAndReplacesOnlyItsOldCallback() = runBlocking {
        val now = Instant.now()
        val first = now.minusSeconds(60)
        val original = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "今晚督睡", repeat = "daily",
            dueAt = first, dailyBaseDueAt = first,
            status = CommitmentTaskStatus.WaitingForFeedback, attemptCount = 1,
            lastActionResult = "已提醒，未确认入睡"))
        val draft = CommitmentTaskDraft(action = "review", goal = "", targetTaskId = original.id,
            dueAt = first.plusSeconds(35 * 60L), verificationReason = "等她放下手机，再决定是否继续")
        assertEquals(original.id, scheduleCommitmentReview("role", draft, now).appliedTaskId)
        val at35 = current(original)
        assertEquals(draft.dueAt, at35.nextCheckAt)
        assertNotNull(at35.linkedAlarmId)
        val moved = draft.copy(dueAt = first.plusSeconds(40 * 60L))
        assertEquals(original.id, scheduleCommitmentReview("role", moved, now).appliedTaskId)
        val at40 = current(original)
        assertEquals(moved.dueAt, at40.nextCheckAt)
        assertEquals(first, at40.dueAt)
        assertEquals(first, at40.dailyBaseDueAt)
        assertEquals(original.lastActionResult, at40.lastActionResult)
        assertEquals(1, at40.attemptCount)
        assertEquals(listOf(original.id), CommitmentTaskStore.snapshot("role").map { it.id })
        assertNull(LuluAlarmSystem.find(context, at35.linkedAlarmId!!))
        assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == original.id && it.silentCallback })
        val afterDay = moved.copy(dueAt = first.plusSeconds(24 * 3600L))
        assertEquals(original.id, scheduleCommitmentReview("role", afterDay, now).appliedTaskId)
        val at24h = current(original)
        assertEquals(afterDay.dueAt, at24h.nextCheckAt)
        assertNull(LuluAlarmSystem.find(context, at40.linkedAlarmId!!))
        assertNull(scheduleCommitmentReview("role", moved.copy(dueAt = now.plusSeconds(5)), now).appliedTaskId)
        assertEquals(at24h, current(original))
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        assertEquals(at24h, current(original))
    }

    @Test fun bedtimeReviewWithoutExistingAlarmKeepsTheExactMidnightChoice() = runBlocking {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val first = Instant.now().atZone(zone).toLocalDate().plusDays(1)
            .atTime(21, 0).atZone(zone).toInstant()
        val now = first.plusSeconds(60)
        val original = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "今晚督睡", repeat = "daily",
            dueAt = first, dailyBaseDueAt = first, timezone = zone.id,
            status = CommitmentTaskStatus.WaitingForFeedback, attemptCount = 1,
            lastActionResult = "已提醒，未确认入睡"))
        assertNull(original.resultWindowEnd())
        val draft = CommitmentTaskDraft(action = "review", goal = "", targetTaskId = original.id,
            dueAt = first.plusSeconds(3 * 3600L), verificationReason = "还需要核实是否入睡")
        val outcome = scheduleCommitmentReview("role", draft, now)
        assertEquals(original.id, outcome.appliedTaskId)
        val reviewed = current(original)
        assertEquals(draft.dueAt, reviewed.nextCheckAt)
        assertEquals(first, reviewed.dueAt)
        assertEquals(first, reviewed.dailyBaseDueAt)
        assertEquals(1, reviewed.attemptCount)
        assertEquals(original.lastActionResult, reviewed.lastActionResult)
        val alarm = LuluAlarmSystem.list().single { it.id == reviewed.linkedAlarmId }
        assertTrue(alarm.silentCallback)
        assertEquals(reviewed.nextCheckAt, alarm.triggerAt)
        assertEquals(original.id, alarm.commitmentTaskId)
        assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == original.id })
        CommitmentTaskStore.reconcileExpiredResponsibilities(first.plusSeconds(90 * 60))
        assertEquals(original.id, scheduleCommitmentReview("role", draft, now).appliedTaskId)
        assertEquals(reviewed, current(original))
    }

    @Test fun resultReviewCannotReplaceAStillPendingInitialBedtimeReminder() = runBlocking {
        val now = Instant.now()
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role",
            goal = "今晚督睡", status = CommitmentTaskStatus.Scheduled, dueAt = now.plusSeconds(300),
            linkedAlarmId = "alarm", nextCheckAt = now.plusSeconds(300)))
        writeAlarm(task)
        val draft = CommitmentTaskDraft(action = "review", goal = "", targetTaskId = task.id,
            dueAt = now.plusSeconds(1800), verificationReason = "先等一些时候再查看")
        assertNull(scheduleCommitmentReview("role", draft, now).appliedTaskId)
        assertEquals(task, current(task))
        assertNotNull(LuluAlarmSystem.find(context, "alarm"))
    }

    @Test fun invalidReviewCannotErasePriorAlarmOrModifyAnotherRole() = runBlocking {
        val task = saveTask(Instant.now().minusSeconds(60))
        CommitmentTaskStore.update(task.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
        val before = current(task)
        val draft = CommitmentTaskDraft(action = "review", goal = "", targetTaskId = task.id,
            dueAt = Instant.now().minusSeconds(1), verificationReason = "核查")
        assertNull(scheduleCommitmentReview(task.characterId, draft).appliedTaskId)
        assertNull(scheduleCommitmentReview("other-role", draft.copy(dueAt = Instant.now().plusSeconds(600))).appliedTaskId)
        assertNull(scheduleCommitmentReview(task.characterId,
            draft.copy(dueAt = Instant.now().plusSeconds(600), verificationReason = "")).appliedTaskId)
        assertEquals(before, current(task))
    }

    @Test fun answeringDoesNotEraseThePersistedWakeFollowUp() {
        val task = saveTask(Instant.now().minusSeconds(1))
        val reviewAt = Instant.now().plusSeconds(300)
        CommitmentTaskStore.update(task.id) { it.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            followUpKind = "retry", linkedAlarmId = "wake-review", nextCheckAt = reviewAt) }
        CommitmentCallFeedback.resolve(IncomingCallOccurrence(task), CallOutcome.Connected)
        assertEquals("wake-review", current(task).linkedAlarmId)
        assertEquals(reviewAt, current(task).nextCheckAt)
        assertEquals("retry", current(task).followUpKind)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        CommitmentCallFeedback.resolve(IncomingCallOccurrence(task), CallOutcome.Declined)
        assertNull(current(task).linkedAlarmId)
        assertNull(current(task).nextCheckAt)
        assertEquals(CommitmentTaskStatus.Blocked, current(task).status)
    }

    @Test fun openingActivityAtDeadlineKeepsBothUnclaimedAndLiveExecutions() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(1))
        writeAlarm(task)
        LuluAlarmSystem.restoreFutureAlarms(context)
        LuluAlarmSystem.list()
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(CommitmentTaskStatus.Scheduled, current(task).status)
        assertNotNull(LuluAlarmSystem.find(context, "alarm"))
        val claimed = CommitmentTaskStore.claimAlarmExecution("alarm", task.dueAt, now)!!
        // Metadata syncing may increase revision while the same execution is still alive.
        CommitmentTaskStore.update(task.id) { it.copy(lexiconEntryId = "promise") }
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(1))
        assertEquals(CommitmentTaskStatus.Running, current(task).status)
        assertEquals(claimed.executionToken, current(task).executionToken)
        assertNull(CommitmentTaskStore.claimAlarmExecution("alarm", task.dueAt, now))
    }

    @Test fun actualInterruptedClaimIsBlockedWithoutRedialing() {
        val now = Instant.now()
        val task = saveTask(now)
        val claimed = CommitmentTaskStore.claimAlarmExecution("alarm", now, now)!!
        CommitmentTaskStore.finishAlarmExecution(task.id, claimed.executionToken)
        // Reload the real persisted task as a new process would.
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(5))
        assertEquals(CommitmentTaskStatus.Blocked, current(task).status)
        assertNull(current(task).linkedAlarmId)
    }

    @Test fun legacyInterruptedWakeIsReopenedForVerificationWithoutReplayingAlarm() {
        val now = Instant.now()
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "叫醒起床", dueAt = now.minusSeconds(8 * 3600L),
            status = CommitmentTaskStatus.Blocked, attemptCount = 1,
            lastActionResult = "应用上次在任务动作已领取后中断；无法确认附加消息/来电是否完成，为避免重复执行已停止自动重放，等待用户反馈",
        ))
        CommitmentTaskStore.reconcileAfterRestart(now)
        val recovered = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, recovered.status)
        assertEquals(task.dueAt, recovered.dueAt)
        assertEquals(task.attemptCount, recovered.attemptCount)
        assertNull(recovered.linkedAlarmId)
        assertTrue(recovered.completionEvidenceIds.isEmpty())
        assertTrue(recovered.lastActionResult.contains("核对目标证据"))
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(1))
        assertEquals(recovered.revision, current(task).revision)
    }

    @Test fun coldBroadcastStartsIndependentServiceWithoutActivityBootstrap() {
        val task = saveTask(Instant.now().minusSeconds(1))
        writeAlarm(task)
        detach(LuluAlarmSystem, "context")
        LuluAlarmReceiver().onReceive(context, Intent("app.lulu.ALARM_TRIGGER").putExtra("alarm_id", "alarm"))
        val started = requireNotNull(shadowOf(context as android.app.Application).nextStartedService)
        assertEquals(CommitmentAlarmService::class.java.name, started.component!!.className)
        assertEquals("alarm", started.getStringExtra("alarm_id"))
        assertEquals(CommitmentTaskStatus.Scheduled, current(task).status)
        LuluAlarmSystem.initialize(context)
    }

    @Test fun alarmAndWorkerCanConsumeOnlyOneDurableToken() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(2))
        writeAlarm(task)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = (1..2).map { pool.submit<Boolean> {
                LuluAlarmSystem.takeForDelivery(context, "alarm", now) != null
            } }.map { it.get() }
            assertEquals(1, attempts.count { it })
        } finally { pool.shutdownNow() }
        assertNotNull(CommitmentTaskStore.claimAlarmExecution("alarm", task.dueAt, now))
        assertNull(CommitmentTaskStore.claimAlarmExecution("alarm", task.dueAt, now))
    }

    @Test fun coldStartSixMinutesLateStillDispatchesOriginalAuthorizedCall() {
        val now = Instant.now()
        val agreed = now.minusSeconds(6 * 60)
        val task = saveTask(agreed)
        writeAlarm(task)
        // Android opened the app minutes after the exact alarm; this is still
        // delivery of the ORIGINAL commitment, not a model-invented new call.
        LuluAlarmSystem.restoreFutureAlarms(context)
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(CommitmentTaskStatus.Scheduled, current(task).status)
        assertTrue(CommitmentAlarmTiming.due(agreed, now))
        val claimed = CommitmentTaskStore.claimAlarmExecution("alarm", agreed, now)
        assertNotNull(claimed)
        assertEquals(CommitmentTaskStatus.Running, claimed!!.status)
        assertEquals(agreed, claimed.dueAt)
        assertEquals(agreed, claimed.lastAlarmScheduledAt)
        assertEquals(now, claimed.lastAlarmReceivedAt)
        assertNull("System receiver and backup cannot trigger two calls",
            CommitmentTaskStore.claimAlarmExecution("alarm", agreed, now))
    }

    @Test fun lateCallbackWithinResultWindowKeepsOriginalTaskForRoleRecovery() {
        val now = Instant.now()
        val agreed = now.minusSeconds(25 * 60)
        val task = saveTask(agreed)
        writeAlarm(task)
        assertTrue(CommitmentAlarmTiming.expired(agreed, now))
        assertNull(CommitmentTaskStore.claimAlarmExecution("alarm", agreed, now))
        val blocked = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, blocked.status)
        assertEquals(agreed, blocked.dueAt)
        assertNull(blocked.linkedAlarmId)
        assertEquals(now, blocked.lastAlarmReceivedAt)
        assertTrue(blocked.needsUnverifiedCommitmentRecoveryCandidate(now))
        assertTrue(blocked.lastActionResult.contains("交由本人"))
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun lateHourOldCallbacksNeverBecomeANewWakeCall() = runBlocking {
        val task = saveTask(Instant.now().minusSeconds(86 * 60L))
        writeAlarm(task)
        CommitmentAlarmDelivery.execute(context, "alarm", "系统任务补偿")
        val expired = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, expired.status)
        assertEquals(task.dueAt, expired.dueAt)
        assertTrue(expired.needsUnverifiedCommitmentRecoveryCandidate(Instant.now()))
        assertNull(expired.linkedAlarmId)
        assertNotNull(expired.lastAlarmReceivedAt)
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun recoveryLeavesBrieflyDueRetryAndKeepsMissedOneOffActionable() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(25 * 60))
        CommitmentTaskStore.update(task.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback,
            nextCheckAt = now.minusSeconds(1)) }
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        assertNotNull(CommitmentTaskStore.claimAlarmExecution("alarm", now.minusSeconds(1), now))
        val expired = CommitmentTaskStore.save(CommitmentTask(characterId = "other", goal = "09:30 叫醒",
            status = CommitmentTaskStatus.Scheduled, dueAt = now.minusSeconds(25 * 60)))
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(CommitmentTaskStatus.Blocked, current(expired).status)
        assertTrue(current(expired).needsUnverifiedCommitmentRecoveryCandidate(now))
    }

    @Test fun missedSecondWakeRetryRemainsOwnedByOriginalTask() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(29 * 60))
        val secondAttemptAt = now.minusSeconds(24 * 60)
        CommitmentTaskStore.update(task.id) { original -> original.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            linkedAlarmId = "second-wake-retry",
            nextCheckAt = secondAttemptAt,
            followUpKind = "retry",
            attemptCount = 1,
            lastActionResult = "首次叫醒确实尝试，但是否醒来未知",
        ) }
        CommitmentTaskStore.reconcileAfterRestart(now)
        val missed = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, missed.status)
        assertEquals(task.dueAt, missed.dueAt)
        assertNull(missed.nextCheckAt)
        assertNull(missed.linkedAlarmId)
        assertEquals("", missed.followUpKind)
        assertTrue(missed.needsUnverifiedCommitmentRecoveryCandidate(now))
        assertTrue(missed.lastActionResult.contains("目标结果仍未确认"))
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun legacyTwoMinuteExpiryIsReopenedForExactlyOneRoleOwnedReview() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(10 * 60))
        CommitmentTaskStore.update(task.id) { it.copy(
            status = CommitmentTaskStatus.Expired,
            linkedAlarmId = null,
            lastActionResult = "系统回调迟于约定超过两分钟；未补拨，目标完成情况仍未知，需另行安排",
        ) }
        CommitmentTaskStore.reconcileAfterRestart(now)
        val reopened = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, reopened.status)
        assertEquals(task.dueAt, reopened.dueAt)
        assertNull(reopened.linkedAlarmId)
        assertTrue(reopened.lastActionResult.contains("旧版两分钟丢弃记录已恢复"))
        assertTrue(reopened.needsUnverifiedCommitmentRecoveryCandidate(now))
        assertNull(ProactiveIncomingCallStore.pending.value)
        // Re-opening the app is not another migration or another phone call.
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(3))
        assertEquals(reopened.revision, current(task).revision)
    }

    @Test fun legacyMissedWakeOutsideTheOldResultWindowRemainsActionable() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(3600))
        val expired = CommitmentTaskStore.update(task.id) { it.copy(
            status = CommitmentTaskStatus.Expired, linkedAlarmId = null, nextCheckAt = null,
            lastActionResult = "系统回调迟于约定超过两分钟；未补拨，目标完成情况仍未知",
        ) }!!
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(CommitmentTaskStatus.Blocked, current(task).status)
        assertEquals(expired.dueAt, current(task).dueAt)
        assertTrue(current(task).needsUnverifiedCommitmentRecoveryCandidate(now))
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun missingReviewAlarmKeepsJustDueTokenButRecoversAfterTwoMinutesWithoutBlindReplay() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(25 * 60))
        CommitmentTaskStore.update(task.id) { original -> original.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            nextCheckAt = now,
            linkedAlarmId = "missing-result-review",
            followUpKind = "verification",
            lastActionResult = "此前实际提醒过，但结果未知",
        ) }
        // A just-due result check may still be arriving from AlarmManager.
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(1))
        assertEquals(now, current(task).nextCheckAt)
        assertEquals("missing-result-review", current(task).linkedAlarmId)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        // The physical alarm is absent and >2m late; do not let the 20m
        // INITIAL-delivery allowance hide a missed feedback obligation.
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(125))
        val recovered = current(task)
        assertNull(recovered.nextCheckAt)
        assertNull(recovered.linkedAlarmId)
        assertEquals("", recovered.followUpKind)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, recovered.status)
        assertTrue(recovered.lastActionResult.contains("目标结果仍未确认"))
        assertEquals(task.dueAt, recovered.dueAt)
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun registeredReviewRemainsClaimableMoreThanTwoMinutesAfterItsTime() {
        val now = Instant.now()
        val reviewAt = now.minusSeconds(125)
        val task = saveTask(now.minusSeconds(25 * 60))
        CommitmentTaskStore.update(task.id) { it.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            nextCheckAt = reviewAt, followUpKind = "verification") }
        writeAlarm(task.copy(dueAt = reviewAt))
        assertFalse(LuluAlarmSystem.list().any { it.id == "alarm" })
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals("alarm", current(task).linkedAlarmId)
        assertEquals(reviewAt, current(task).nextCheckAt)
        assertNotNull(CommitmentTaskStore.claimAlarmExecution("alarm", reviewAt, now))
    }

    @Test fun coldStartKeepsMissedOneOffVerificationUnfinishedAndEligibleForRecovery() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(25 * 60))
        val missedReviewAt = now.minusSeconds(10 * 60)
        CommitmentTaskStore.update(task.id) { original -> original.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            nextCheckAt = missedReviewAt,
            linkedAlarmId = "one-off-missed-review",
            followUpKind = "verification",
            lastActionResult = "最初提醒已发出，结果尚未知",
        ) }
        assertTrue(current(task).needsUnverifiedCommitmentRecoveryCandidate(now))
        // Reconciliation may discard the stale physical alarm, but it must
        // keep the original responsibility and let the same role choose a
        // new step instead of silently treating a missed review as success.
        CommitmentTaskStore.reconcileAfterRestart(now)
        val recovered = current(task)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, recovered.status)
        assertNull(recovered.nextCheckAt)
        assertNull(recovered.linkedAlarmId)
        assertEquals("", recovered.followUpKind)
        assertTrue(recovered.lastActionResult.contains("目标结果仍未确认"))
        assertTrue(CompanionSleepHandoff.uncovered(context, task.characterId, now)
            .any { it.id == task.id })
        assertTrue(recovered.needsUnverifiedCommitmentRecoveryCandidate(now))
        assertFalse(recovered.needsUnverifiedDailyRecovery(now))
    }

    @Test fun cancelledAlarmCannotBeHandedToForegroundService() {
        val task = saveTask(Instant.now().minusSeconds(1))
        writeAlarm(task)
        CommitmentTaskStore.cancel(task.id, "取消叫醒")
        LuluAlarmReceiver().onReceive(context, Intent().putExtra("alarm_id", "alarm"))
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
        assertNull(LuluAlarmSystem.find(context, "alarm"))
    }

    @Test fun missingRoleNeverBecomesAnotherCharactersAlarmOnCreateOrRestore() {
        val due = Instant.now().plusSeconds(3600)
        val requestedId = "ownerless-" + java.util.UUID.randomUUID()
        val rejected = LuluAlarmSystem.create("", "", due, "没有归属的提醒", requestedId)
        assertTrue(rejected.isFailure)
        assertTrue(LuluAlarmSystem.list().isEmpty())

        val corrupted = JSONObject().put("id", requestedId)
            .put("characterName", "旧系统的默认名称")
            .put("triggerAt", due.toString())
            .put("label", "不能误投给星禾")
        val owned = JSONObject().put("id", requestedId + "-own")
            .put("characterId", "person-b")
            .put("triggerAt", due.plusSeconds(180).toString())
            .put("label", "B自己的提醒")
        context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE).edit()
            .putString("alarms_v1", JSONArray().put(corrupted).put(owned).toString())
            .commit()
        val decoded = LuluAlarmSystem.list()
        assertEquals(1, decoded.size)
        assertEquals("person-b", decoded.single().characterId)
        assertEquals("person-b", decoded.single().characterName)
        assertNull(LuluAlarmSystem.find(context, requestedId))
        // Do not overwrite or delete the malformed original persisted bytes:
        // users should be able to inspect a backup and recover genuine owner.
        val raw = context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE)
            .getString("alarms_v1", "")!!
        assertTrue(raw.contains("不能误投给星禾"))
        assertFalse(decoded.any { it.characterId == "lulu" })

        val own = LuluAlarmSystem.create("person-a", "", due.plusSeconds(300), "A自己的提醒")
            .getOrThrow()
        assertEquals("person-a", own.characterId)
        assertEquals("person-a", own.characterName)
        assertFalse(LuluAlarmSystem.list().any { it.characterId == "lulu" })
        assertTrue(context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE)
            .getString("alarms_v1", "").orEmpty().contains("不能误投给星禾"))
        LuluAlarmSystem.cancel(own.id)
        assertTrue(context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE)
            .getString("alarms_v1", "").orEmpty().contains("不能误投给星禾"))
    }

    @Test fun futureAlarmAndSilentReviewSurviveRegistrationRestore() {
        val due = Instant.now().plusSeconds(3600)
        val alarm = LuluAlarmSystem.create("role", "角色", due, "叫醒结果复查", silentCallback = true).getOrThrow()
        LuluAlarmSystem.initialize(context)
        assertEquals(alarm.id, LuluAlarmSystem.list().single().id)
        assertEquals(due.toEpochMilli(), context.getSystemService(AlarmManager::class.java).nextAlarmClock!!.triggerTime)
        assertEquals(1, shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
    }

    @Test fun legacyLocalWakeUsesRealCallAndKeepsDispatchEvidenceAfterRestart() {
        val now = Instant.now()
        val task = saveTask(now.minusSeconds(15))
        CommitmentTaskStore.update(task.id) { it.copy(deliveryAction = "alarm_only") }
        val claimed = CommitmentTaskStore.claimAlarmExecution("alarm", task.dueAt, now, "系统任务补偿")!!
        val restored = decodeCommitmentTasks(encodeCommitmentTasks(listOf(claimed))).single()
        assertEquals("start_call", restored.deliveryAction)
        assertEquals(now, restored.lastAlarmReceivedAt)
        assertEquals(task.dueAt, restored.lastAlarmScheduledAt)
        assertEquals("系统任务补偿", restored.lastAlarmDeliverySource)
        assertEquals("alarm", restored.executionToken)
    }

    @Test(timeout = 30_000) fun interruptedRestoreDefersTheExactAlarmUntilItsOriginalGenerationIsSafe() = runBlocking {
        detach(MigratedDomainStores.characters, "prefs")
        detach(MigratedDomainStores.chat, "prefs")
        MigratedDomainStores.initialize(context)
        val role = MigratedDomainStores.characters.create("恢复测试角色")
        MigratedDomainStores.characters.update(role.copy(contactPolicy = role.contactPolicy.copy(proactiveCallsEnabled = true)))
        val task = saveTask(Instant.now().minusSeconds(1), role.characterId)
        writeAlarm(task)
        val alarm = LuluAlarmSystem.find(context, "alarm")!!
        val restore = BlockedRestore(context)
        restore.interrupt()
        val worker = com.jiacimu.lulu.system.CommitmentAlarmWorker(context, restore.parameters())
        assertEquals(androidx.work.ListenableWorker.Result.retry(), worker.doWork())
        assertEquals(task, current(task))
        assertEquals(alarm.triggerAt, LuluAlarmSystem.find(context, "alarm")!!.triggerAt)
        assertNull(ProactiveIncomingCallStore.pending.value)
        restore.recover()
        val execution = async(Dispatchers.Default) {
            com.jiacimu.lulu.system.CommitmentAlarmWorker(context, restore.parameters()).doWork()
        }
        withTimeout(15_000) {
            while (ProactiveIncomingCallStore.pending.value == null ||
                current(task).status != CommitmentTaskStatus.WaitingForFeedback) delay(10)
        }
        val call = ProactiveIncomingCallStore.pending.value!!
        assertEquals(task.id, call.commitmentTaskId)
        assertEquals(role.characterId, call.characterId)
        assertEquals(1, current(task).attemptCount)
        CommitmentAlarmDelivery.execute(context, "alarm", "系统闹钟")
        assertEquals(call, ProactiveIncomingCallStore.pending.value)
        ProactiveIncomingCallStore.respond(call, answered = false)
        assertEquals(androidx.work.ListenableWorker.Result.success(), execution.await())
        assertNull(LuluAlarmSystem.find(context, "alarm"))
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test(timeout = 30_000) fun coldDeliveryOffersOneRealCallAndStopsOnDecline() = runBlocking {
        detach(MigratedDomainStores.characters, "prefs")
        detach(MigratedDomainStores.chat, "prefs")
        MigratedDomainStores.initialize(context)
        val role = MigratedDomainStores.characters.create("冷启动角色")
        MigratedDomainStores.characters.update(role.copy(contactPolicy = role.contactPolicy.copy(proactiveCallsEnabled = true)))
        val task = saveTask(Instant.now().minusSeconds(1), role.characterId)
        writeAlarm(task)
        val execution = async(Dispatchers.Default) { CommitmentAlarmDelivery.execute(context, "alarm", "系统闹钟") }
        withTimeout(15_000) {
            while (ProactiveIncomingCallStore.pending.value == null || current(task).status != CommitmentTaskStatus.WaitingForFeedback) delay(10)
        }
        val call = ProactiveIncomingCallStore.pending.value!!
        assertEquals(task.id, call.commitmentTaskId)
        assertEquals(role.characterId, call.characterId)
        assertEquals(1, current(task).attemptCount)
        // A concurrent fallback sees the consumed token and cannot offer another call.
        CommitmentAlarmDelivery.execute(context, "alarm", "系统任务补偿")
        assertEquals(call, ProactiveIncomingCallStore.pending.value)
        ProactiveIncomingCallStore.respond(call, answered = false)
        execution.await()
        assertNull(ProactiveIncomingCallStore.pending.value)
        assertEquals(CommitmentTaskStatus.Blocked, current(task).status)
        assertNull(current(task).linkedAlarmId)
    }

    @Test fun audibleWakeReceiptIsSeparateFromAnswerAndActualWaking() {
        com.jiacimu.lulu.LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("voice_call_ringtone_enabled", false).commit()
        val actor = MigratedDomainStores.characters.create("合成来电", "平静")
        val task = saveTask(Instant.now().minusSeconds(2), actor.characterId)
        CommitmentTaskStore.update(task.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(task.characterId, "合成来电")
        val invitation = ProactiveIncomingCallStore.offer(context, task.characterId, room.id, "合成测试",
            commitmentTaskId = task.id)
        val answer = com.jiacimu.lulu.IncomingAnswer(invitation, "session-1", 0)
        val dialing = com.jiacimu.lulu.LuluVoiceCallState(
            conversationId = room.id, characterId = task.characterId, phase = com.jiacimu.lulu.CallPhase.Dialing,
            incomingReason = invitation.reason, incomingCommitmentTaskId = task.id,
            incomingAnswer = answer, callExperienceId = answer.experienceId)
        val state = kotlinx.coroutines.flow.MutableStateFlow(dialing)
        assertTrue(com.jiacimu.lulu.IncomingCallAnswerPolicy.connect(
            answer, state, dialing, permitted = { true }, elapsed = { 20L }))
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        assertTrue(current(task).lastActionResult.contains("连接"))
        CommitmentCallFeedback.onVoiceStarted(task.id, "session-1")
        assertTrue(current(task).lastActionResult.contains("开始播放"))
        CommitmentCallFeedback.onVoiceDelivered(task.id, "session-1")
        assertTrue(current(task).lastActionResult.contains("完整"))
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        // The character model has confirmed a genuine current-turn wake acknowledgement.
        val heard = chat.appendVoiceMessage(room.id, "voice-session-1-user-1", "我已经起床了。", false)
        val source = SharedExperienceTimeline.eventsByIds(task.characterId, listOf(heard.id))
        val view = CommitmentProofView(CommitmentTaskStore.active(task.characterId), source)
        fun confirm(call: com.jiacimu.lulu.LuluVoiceCallState, turn: List<SharedTimelineEvent>) =
            WakeGoalVerification.confirmFromModel(task.characterId, answer.experienceId, call,
                turn, "对方本轮确认自己已经起床", view)
        assertFalse(confirm(dialing, source))
        assertFalse(confirm(state.value, emptyList()))
        assertFalse(confirm(state.value.copy(callExperienceId = "another"), source))
        assertTrue(confirm(state.value, source))
        assertEquals(listOf(heard.id), current(task).completionEvidenceIds)
        assertFalse(confirm(state.value, source))
        assertEquals(CommitmentTaskStatus.Completed, current(task).status)
        CommitmentCallFeedback.onVoiceFailed(task.id, "session-1", "late callback")
        assertEquals(CommitmentTaskStatus.Completed, current(task).status)
    }

    @Test fun failedWakeVoiceMustNotCountAsSuccessfulAlarm() {
        val task = saveTask(Instant.now().minusSeconds(2))
        CommitmentTaskStore.update(task.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
        CommitmentCallFeedback.resolve(IncomingCallOccurrence(task), CallOutcome.Connected)
        CommitmentCallFeedback.onVoiceFailed(task.id, "session-2", "tts offline")
        assertEquals(CommitmentTaskStatus.Blocked, current(task).status)
        assertTrue(current(task).lastActionResult.contains("播放失败"))
        assertFalse(current(task).lastActionResult.contains("已确认醒来"))
    }

    @Test fun failedWakeVoiceReceiptSurvivesColdReloadAndRemainsVisibleToNextDecision() {
        val task = saveTask(Instant.now().minusSeconds(2))
        CommitmentTaskStore.update(task.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
        CommitmentCallFeedback.resolve(IncomingCallOccurrence(task), CallOutcome.Connected)
        CommitmentCallFeedback.onVoiceFailed(task.id, "session-failed-reload", "tts offline")
        val failure = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, failure.status)
        assertTrue(failure.lastActionResult.contains("播放失败"))
        assertFalse(failure.lastActionResult.contains("已确认醒来"))

        // A fresh runtime must receive the actual failed delivery, not a
        // fabricated wake acknowledgement or a silently completed promise.
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        val restored = current(task)
        assertEquals(CommitmentTaskStatus.Blocked, restored.status)
        assertEquals(failure.lastActionResult, restored.lastActionResult)
        assertEquals(failure.attemptCount, restored.attemptCount)
        val nextDecisionContext = ActiveCommitmentAttention.render(listOf(restored), Instant.now())
        assertTrue(nextDecisionContext.contains(task.id))
        assertTrue(nextDecisionContext.contains("播放失败"))
        assertFalse(nextDecisionContext.contains("已确认醒来"))
    }

    @Test fun dailyAttemptWithoutReviewCannotEraseTonightsUnverifiedResponsibility() {
        val now = Instant.now()
        for (status in listOf(CommitmentTaskStatus.WaitingForFeedback, CommitmentTaskStatus.Blocked)) {
            val task = CommitmentTaskStore.save(CommitmentTask(
                characterId = "role", goal = "每天23:30监督入睡",
                repeat = "daily", status = status,
                dueAt = now.minusSeconds(3600), executionToken = "attempt-$status",
                deliveryAction = "send_private_message", attemptCount = 1,
                lastActionResult = "提醒已尝试；尚无入睡证据"))
            // The real delivery finally block invokes this even when no model
            // review was scheduled, or when the notification failed.
            CommitmentTaskStore.advanceDailyAfterAttempt(context, task.id, task.executionToken, now)
            val kept = current(task)
            assertEquals(task.dueAt, kept.dueAt)
            assertEquals(status, kept.status)
            assertEquals(task.lastActionResult, kept.lastActionResult)
            assertEquals(task.attemptCount, kept.attemptCount)
            assertNotNull("Tomorrow must be armed even without outcome proof", kept.dailyNextAlarmId)
            assertEquals(nextDailyCommitmentDue(task.dueAt!!, now, java.time.ZoneId.systemDefault()),
                kept.dailyNextDueAt)
            assertTrue(CompanionSleepHandoff.uncovered(context, "role", now).any { it.id == task.id })
            assertTrue(task.needsUnverifiedDailyRecovery(now))
            // Restart recovery must not roll Blocked (or WaitingForFeedback)
            // forward and make tomorrow's alarm look like coverage for tonight.
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            CommitmentTaskStore.reconcileAfterRestart(now)
            assertEquals(task.dueAt, current(task).dueAt)
            assertEquals(status, current(task).status)
            assertEquals(task.executionToken, current(task).executionToken)
            assertNotNull(current(task).dailyNextAlarmId)
            assertEquals(1, current(task).attemptCount)
            assertTrue(ActiveCommitmentAttention.render(listOf(current(task)), now).contains(task.id))
        }
    }

    @Test fun nextDailyExecutionKeepsUnverifiedPastAndItsOwnLateReview() {
        val now = Instant.now()
        val yesterday = now.minusSeconds(3600)
        // Postponed occurrence: the original review overlaps the next regular action.
        val anchor = yesterday.minusSeconds(3 * 3600)
        val next = nextDailyCommitmentDue(anchor, now, java.time.ZoneOffset.UTC)
        val reviewAt = next.plusSeconds(3600)
        val review = LuluAlarmSystem.create("role", "角色", reviewAt,
            "旧结果复查", silentCallback = true).getOrThrow()
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "每天监督专业课", repeat = "daily",
            status = CommitmentTaskStatus.WaitingForFeedback, dueAt = yesterday,
            dailyBaseDueAt = anchor, timezone = "UTC",
            linkedAlarmId = review.id, nextCheckAt = reviewAt,
            followUpKind = "verification", attemptCount = 2,
            lastActionResult = "昨天监督已尝试，但仍无可靠学习结果",
            executionToken = "yesterday"))
        CommitmentTaskStore.advanceDailyAfterAttempt(context, task.id, "yesterday", now)
        val dueAlarm = current(task).dailyNextAlarmId
        assertNotNull(dueAlarm)
        assertTrue(LuluAlarmSystem.list().any { it.id == review.id })
        val claimed = CommitmentTaskStore.claimAlarmExecution(dueAlarm!!, next, next)!!
        assertEquals(CommitmentTaskStatus.Running, claimed.status)
        assertEquals(next, claimed.dueAt)
        assertEquals(0, claimed.attemptCount)
        assertEquals(1, claimed.dailyAttempts.size)
        assertEquals(yesterday, claimed.dailyAttempts.single().dueAt)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback.name,
            claimed.dailyAttempts.single().status)
        assertEquals(review.id, claimed.dailyAttempts.single().reviewAlarmId)
        assertNull(CommitmentTaskStore.claimPastDailyReview(review.id, reviewAt, reviewAt.minusSeconds(1)))
        assertNull(CommitmentTaskStore.claimPastDailyReview(review.id, reviewAt.minusSeconds(1), reviewAt))
        assertEquals(review.id, current(task).dailyAttempts.single().reviewAlarmId)
        val past = CommitmentTaskStore.claimPastDailyReview(review.id, reviewAt, reviewAt)!!
        assertEquals(yesterday, past.second.dueAt)
        assertEquals(CommitmentTaskStatus.Running, current(task).status)
        assertEquals(claimed.executionToken, current(task).executionToken)
        assertNull(current(task).dailyAttempts.single().reviewAlarmId)
        assertNull(CommitmentTaskStore.claimPastDailyReview(review.id, reviewAt, reviewAt))
    }

    @Test fun acceptedRowsDoNotDependOnTheLabelAndNeverReplayExpiredActions() = runBlocking {
        val now = Instant.now()
        val start = now.minusSeconds(12 * 86400L)
        for ((i, kind) in listOf("", "promise", "reminder", "responsibility", "long_term_supervision").withIndex()) {
            val role = "r-$i"
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "核实目标-$i",
                dueAt = start, promiseKind = kind, completionCondition = "确认实际结果",
                status = CommitmentTaskStatus.WaitingForFeedback))
            val at = now.plusSeconds(if (i == 0) 60L else 26 * 3600L)
            val draft = CommitmentTaskDraft(action = "review", goal = task.goal,
                targetTaskId = task.id, dueAt = at, verificationReason = "等本人实际反馈")
            assertEquals(task.id, CommitmentTaskStore.active(role).single().id)
            assertEquals(task.id, scheduleCommitmentReview(role, draft, now).appliedTaskId)
            val scheduled = current(task)
            assertEquals(at, scheduled.nextCheckAt)
            assertEquals(task.id, scheduleCommitmentReview(role, draft, now).appliedTaskId)
            assertEquals(scheduled, current(task))
            assertTrue(LuluAlarmSystem.find(context, scheduled.linkedAlarmId!!)!!.silentCallback)
        }
        val lost = CommitmentTaskStore.save(CommitmentTask(characterId = "missed", goal = "约定",
            dueAt = start, status = CommitmentTaskStatus.Scheduled, linkedAlarmId = "missed-device"))
        val pending = CommitmentTaskStore.snapshot().filterNot { it.id == lost.id }
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(pending, CommitmentTaskStore.snapshot().filterNot { it.id == lost.id })
        assertEquals(CommitmentTaskStatus.Blocked, current(lost).status)
        assertEquals(start, current(lost).dueAt)
        assertNull(current(lost).linkedAlarmId)
        assertNull(CommitmentTaskStore.claimAlarmExecution("missed-device", start, now))
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun onlyIdentifiableOldAutomaticExpiryCanReopenNeverADraftAlarmOrTerminal() = runBlocking {
        val now = Instant.now()
        val start = now.minusSeconds(10 * 86400L)
        val receipt = "已提醒；原定轮次已超有效窗口，未核实结果已归档，不视为完成"
        val source = CommitmentTask(characterId = "role", goal = "旧责任", dueAt = start,
            status = CommitmentTaskStatus.Expired, attemptCount = 1, lastActionResult = receipt)
        val eligible = CommitmentTaskStore.save(source)
        val unchanged = listOf(
            source.copy(id = "no-proof", attemptCount = 0, goal = "叫醒", promiseKind = "responsibility"),
            source.copy(id = "unknown", lastActionResult = "无相关记录"),
            source.copy(id = "confirmed", completionEvidenceIds = listOf("actual")),
            source.copy(id = "skipped", dailyAttempts = listOf(DailyCommitmentAttempt(start, DAILY_SKIP_STATUS, "", 0))),
            source.copy(id = "tool-task-tool-role-a", deliveryAction = "alarm_only"),
            source.copy(id = "done", status = CommitmentTaskStatus.Completed),
            source.copy(id = "cancelled", status = CommitmentTaskStatus.Cancelled)
        ).map { CommitmentTaskStore.save(it.copy(goal = it.goal + it.id)) }
        val draft = CommitmentTaskStore.save(source.copy(id = "draft", dueAt = now, attemptCount = 0,
            lastActionResult = "", status = CommitmentTaskStatus.NeedsClarification))
        assertNull(scheduleCommitmentReview("role", CommitmentTaskDraft(action = "review", goal = "旧责任",
            dueAt = now.plusSeconds(90), targetTaskId = draft.id, verificationReason = "复查"), now).appliedTaskId)
        CommitmentTaskStore.reconcileAfterRestart(now)
        val reopened = current(eligible)
        assertEquals(CommitmentTaskStatus.Blocked, reopened.status)
        assertEquals(start, reopened.dueAt)
        assertTrue(reopened.lastActionResult.startsWith(receipt))
        assertNull(reopened.linkedAlarmId)
        assertEquals(draft, current(draft))
        CommitmentTaskStore.reconcileAfterRestart(now.plusSeconds(5))
        assertEquals(reopened, current(eligible))
        unchanged.forEach { assertEquals(it, current(it)) }
        assertNull(ProactiveIncomingCallStore.pending.value)
    }

    @Test fun laterDailyActionDoesNotCancelOrConsumeOldDayReview() = runBlocking {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val due = Instant.now().atZone(zone).toLocalDate().plusDays(1).atTime(21, 0).atZone(zone).toInstant()
        val now = due.plusSeconds(60)
        val next = due.plusSeconds(86400)
        for ((i, seconds) in listOf(26 * 3600L, 86400L, 86400L - 60, 4 * 86400L).withIndex()) {
            val role = "daily-$i"
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "每天监督专业课",
                status = CommitmentTaskStatus.WaitingForFeedback, repeat = "daily", timezone = zone.id,
                promiseKind = "responsibility", dueAt = due, dailyBaseDueAt = due,
                executionToken = "yesterday", lastActionResult = "昨天尚未确认", attemptCount = 3))
            CommitmentTaskStore.advanceDailyAfterAttempt(context, task.id, "yesterday", now)
            val at = due.plusSeconds(seconds)
            val draft = CommitmentTaskDraft(action = "review", goal = task.goal,
                targetTaskId = task.id, dueAt = at, verificationReason = "等本人实际反馈")
            assertEquals(task.id, scheduleCommitmentReview(role, draft, now).appliedTaskId)
            val old = current(task)
            val alarm = old.linkedAlarmId!!
            assertEquals(next, old.dailyNextDueAt)
            assertEquals(at, old.nextCheckAt)
            val action = old.dailyNextAlarmId!!
            val claimed = CommitmentTaskStore.claimAlarmExecution(action, next, next)!!
            assertEquals(alarm, claimed.dailyAttempts.single().reviewAlarmId)
            assertEquals(at, claimed.dailyAttempts.single().reviewAt)
            assertEquals(next, claimed.dueAt)
            assertEquals(action, claimed.executionToken)
            val received = maxOf(next, at).plusSeconds(45)
            CommitmentTaskStore.reconcileExpiredResponsibilities(received)
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            assertEquals(claimed, current(task))
            assertNotNull(LuluAlarmSystem.find(context, alarm))
            assertNull(CommitmentTaskStore.claimPastDailyReview(alarm, at, at.minusSeconds(1)))
            assertNull(CommitmentTaskStore.claimPastDailyReview(alarm, at.minusSeconds(1), received))
            val (_, earlier) = CommitmentTaskStore.claimPastDailyReview(alarm, at, received)!!
            assertEquals(due, earlier.dueAt)
            assertEquals("昨天尚未确认", earlier.result)
            assertEquals(3, earlier.attemptCount)
            assertEquals(claimed.copy(dailyAttempts = listOf(earlier.copy(
                reviewAlarmId = null, reviewReceivedAt = received))), current(task))
            assertNull(LuluAlarmSystem.find(context, alarm))
            assertNull(CommitmentTaskStore.claimPastDailyReview(alarm, at, received))
            assertNull(CommitmentTaskStore.claimAlarmExecution(action, next, received))
            assertNull(ProactiveIncomingCallStore.pending.value)
        }
    }

    @Test fun cancelledSkippedOrTransportExpiredHistoryCannotTriggerOrChangeNewRound() {
        val due = Instant.now().plusSeconds(86400)
        val at = due.plusSeconds(26 * 3600)
        val old = DailyCommitmentAttempt(due, "WaitingForFeedback", "旧轮证据", 1, "review", at)
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "每日查看",
            status = CommitmentTaskStatus.Running, repeat = "daily", dueAt = due.plusSeconds(86400),
            executionToken = "new", dailyAttempts = listOf(old)))
        val late = at.plusSeconds(CommitmentAlarmTiming.DELIVERY_WINDOW_SECONDS + 1)
        CommitmentTaskStore.reconcileExpiredResponsibilities(late)
        assertEquals(task.copy(dailyAttempts = listOf(old.copy(reviewAlarmId = null))), current(task))
        assertNull(CommitmentTaskStore.claimPastDailyReview("review", at, late))
        for (status in listOf(DAILY_SKIP_STATUS, "Completed", "Cancelled")) {
            val blocked = CommitmentTaskStore.save(task.copy(dailyAttempts = listOf(old.copy(status = status))))
            assertNull(CommitmentTaskStore.claimPastDailyReview("review", at, at))
            assertEquals(blocked, current(task))
        }
        CommitmentTaskStore.save(task)
        CommitmentTaskStore.cancel(task.id, "明确取消")
        assertNull(CommitmentTaskStore.claimPastDailyReview("review", at, at))
        assertNull(current(task).dailyAttempts.single().reviewAlarmId)
    }

    @Test fun coldRecoveryRecordsMissedTomorrowWithoutForgettingYesterday() {
        val now = Instant.now()
        val original = now.minusSeconds(25 * 3600)
        val missed = now.minusSeconds(3600)
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "每日监督专业课",
            repeat = "daily", dueAt = original,
            status = CommitmentTaskStatus.WaitingForFeedback,
            lastActionResult = "前一天学习结果仍未知",
            dailyNextDueAt = missed, dailyNextAlarmId = "missing-next-alarm"))
        CommitmentTaskStore.reconcileAfterRestart(now)
        val restored = current(task)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, restored.status)
        assertEquals(original, restored.dueAt)
        assertTrue(restored.dailyNextDueAt!!.isAfter(now))
        assertTrue(LuluAlarmSystem.list().any { it.id == restored.dailyNextAlarmId && it.commitmentTaskId == task.id })
        assertEquals(listOf(missed), restored.dailyAttempts.map { it.dueAt })
        assertEquals(DAILY_DELIVERY_MISSED_STATUS, restored.dailyAttempts.single().status)
        assertTrue(restored.lastActionResult.contains("前一天学习结果仍未知"))
        assertEquals(0, restored.dailyAttempts.last().attemptCount)
        assertTrue(restored.completionEvidenceIds.isEmpty())
        CommitmentTaskStore.reconcileAfterRestart(now)
        assertEquals(restored.dailyAttempts, current(task).dailyAttempts)
        assertEquals(restored.dailyNextAlarmId, current(task).dailyNextAlarmId)
    }

    @Test fun lateDailyDeliveryRemainsVisibleWithoutGrantingAnOrdinaryAutonomyWake() {
        com.jiacimu.lulu.LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val now = Instant.now()
        val missed = now.minusSeconds(3600)
        val prior = missed.minusSeconds(86400)
        val role = "missed-review"
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "每日复盘", verificationMode = "subjective_report",
            status = CommitmentTaskStatus.WaitingForFeedback, repeat = "daily", dueAt = prior,
            dailyBaseDueAt = prior, dailyNextDueAt = missed, dailyNextAlarmId = "late", attemptCount = 1,
            createdAt = prior.minusSeconds(600), lastActionResult = "原轮已尝试，需核实"))
        assertNull(CommitmentTaskStore.claimAlarmExecution("late", missed, now))
        SharedExperienceTimeline.record("prior-confirmed", role, "私聊", "用户", "昨天那一轮已完成",
            now.minusSeconds(1), false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val verdict = CommitmentOutcomeVerification.settle(current(task), listOf("prior-confirmed"),
            "主人明确确认上一轮目标已完成，与今轮无关", null, prior)
        assertTrue(verdict.reason, verdict.accepted)
        CommitmentTaskStore.advanceCompletedDaily(task.id, now)
        val row = decodeCommitmentTasks(encodeCommitmentTasks(listOf(current(task)))).single()
        assertEquals(CommitmentTaskStatus.Scheduled, row.status)
        assertTrue(row.dueAt!!.isAfter(now))
        assertEquals("Completed", row.dailyAttempts.single { it.dueAt == prior }.status)
        val receipt = row.dailyAttempts.single { it.dueAt == missed }
        assertEquals(DAILY_DELIVERY_MISSED_STATUS, receipt.status)
        assertEquals(receipt, row.recentDailyOutcomeContext(now))
        assertTrue(ActiveCommitmentAttention.render(listOf(row), now).contains("priorUnverified=1"))
        val view = com.jiacimu.lulu.PresenceGoalPresentation.read(JSONObject(), null, now, tasks = listOf(row))
        assertTrue(view.responsibilities.single().lines.any { it.contains(receipt.result) })
        val trigger = "重要事件：系统恢复时发现本人正式约定的执行或结果复查错过原定时刻（原时刻=$missed）。"
        fun matches(t: CommitmentTask) = t.matchesMissedDailyDelivery(role, trigger, now)
        assertTrue(matches(row))
        assertFalse(row.matchesMissedDailyDelivery("other", trigger, now))
        assertFalse(row.matchesMissedDailyDelivery(role, "普通感知", now))
        assertFalse(row.matchesMissedDailyDelivery(role, trigger.replace(missed.toString(), prior.toString()), now))
        assertFalse(row.matchesMissedDailyDelivery(role, trigger, missed))
        for (status in listOf("Blocked", DAILY_SKIP_STATUS, "Cancelled", "Completed"))
            assertFalse(matches(row.copy(dailyAttempts = listOf(receipt.copy(status = status)))))
        assertFalse(matches(row.copy(dailyAttempts = listOf(receipt.copy(attemptCount = 1)))))
        assertFalse(matches(row.copy(dailyAttempts = listOf(receipt.copy(completionEvidenceIds = listOf("real"))))))
        assertFalse(matches(row.copy(dailyAttempts = row.dailyAttempts + receipt.copy(status = DAILY_SKIP_STATUS))))
        assertFalse(matches(row.copy(status = CommitmentTaskStatus.Completed)))
        CommitmentTaskStore.cancel(task.id, "明确取消")
        assertFalse(matches(current(task)))
    }

    @Test fun brieflyDueNextDayAlarmSurvivesRecoveryWithoutSkipping() {
        val now = Instant.now()
        val due = now.minusSeconds(30)
        val yesterday = due.minusSeconds(24 * 3600L)
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "每天定时监督",
            repeat = "daily", dueAt = yesterday,
            status = CommitmentTaskStatus.WaitingForFeedback,
            dailyNextDueAt = due, dailyNextAlarmId = "alarm",
            executionToken = "yesterday"))
        writeAlarm(task.copy(dueAt = due))
        assertFalse(LuluAlarmSystem.list().any { it.id == "alarm" })
        CommitmentTaskStore.reconcileAfterRestart(now)
        CommitmentTaskStore.ensureNextDailyOccurrence(context, task.id, now)
        val after = current(task)
        assertEquals("alarm", after.dailyNextAlarmId)
        assertEquals(due, after.dailyNextDueAt)
        assertEquals(task.dailyAttempts, after.dailyAttempts)
        assertNotNull(CommitmentTaskStore.claimAlarmExecution("alarm", due, now))
    }

    @Test fun verifiedDailyOccurrenceStillSchedulesTomorrowUsingOriginalClock() {
        val now = Instant.now()
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "每天23:30监督入睡", repeat = "daily",
            dueAt = now.minusSeconds(3600), dailyBaseDueAt = now.minusSeconds(7200),
            timezone = "Asia/Shanghai", status = CommitmentTaskStatus.Completed,
            deliveryAction = "send_private_message", executionToken = "confirmed-attempt",
            completionEvidenceIds = listOf("real-outcome"), attemptCount = 1))
        CommitmentTaskStore.advanceDailyAfterAttempt(context, task.id, task.executionToken, now)
        val next = current(task)
        assertEquals(CommitmentTaskStatus.Scheduled, next.status)
        assertEquals(nextDailyCommitmentDue(task.dailyBaseDueAt!!, now,
            java.time.ZoneId.of("Asia/Shanghai")), next.dueAt)
        assertEquals(task.id, next.id)
        assertEquals(task.dailyBaseDueAt, next.dailyBaseDueAt)
        assertTrue(LuluAlarmSystem.list().any { it.id == next.linkedAlarmId && it.commitmentTaskId == task.id })
        assertNull(next.executionToken)
        assertEquals(listOf("real-outcome"), next.dailyAttempts.single().completionEvidenceIds)
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        val alarms = LuluAlarmSystem.list()
        CommitmentTaskStore.invalidateCompletionEvidence("real-outcome")
        assertOnlyHistoryCorrected(next)
        assertEquals(alarms, LuluAlarmSystem.list())
    }

    private fun assertOnlyHistoryCorrected(before: CommitmentTask) {
        val after = current(before)
        assertEquals(before.copy(dailyAttempts = after.dailyAttempts), after)
        val history = after.dailyAttempts.single()
        assertEquals(before.dailyAttempts.single().copy(status = "WaitingForFeedback",
            result = history.result, completionEvidenceIds = emptyList()), history)
        assertTrue(history.result.contains("待重新核实"))
        val view = com.jiacimu.lulu.PresenceGoalPresentation.read(JSONObject(), null,
            Instant.now(), tasks = listOf(after))
        val row = view.responsibilityHistory.single { it.id == after.id + ":" + history.dueAt }
        assertEquals("历史轮次 · 未确认完成", row.status)
        assertTrue(history.result in row.lines)
    }

    @Test fun restartingOrPromotingTheAlreadyRegisteredAlarmArchivesProofOnceWithoutCarryingTheVerdict() {
        val now = Instant.now()
        for (registered in listOf(false, true)) {
            val role = "role-$registered"
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "每日复盘",
                repeat = "daily", dueAt = now.minusSeconds(3600), timezone = "UTC",
                status = CommitmentTaskStatus.Completed, completionEvidenceIds = listOf("proof-$role"),
                lastVerificationReason = "旧核实内容", lastActionResult = "旧核实内容"))
            if (registered) {
                val alarm = LuluAlarmSystem.create(role, "合成", now.plusSeconds(600),
                    task.goal, commitmentTaskId = task.id).getOrThrow()
                CommitmentTaskStore.update(task.id) { it.copy(dailyNextAlarmId = alarm.id,
                    dailyNextDueAt = alarm.triggerAt) }
                CommitmentTaskStore.ensureNextDailyOccurrence(context, task.id, now)
                assertEquals(alarm.id, current(task).linkedAlarmId)
            } else {
                CommitmentTaskStore.reconcileAfterRestart(now)
            }
            val next = current(task)
            assertEquals(CommitmentTaskStatus.Scheduled, next.status)
            assertEquals(task.completionEvidenceIds, next.dailyAttempts.single().completionEvidenceIds)
            assertEquals("", next.lastVerificationReason)
            assertFalse(next.lastActionResult.contains("旧核实内容"))
            assertTrue(next.completionEvidenceIds.isEmpty())
            val clocks = LuluAlarmSystem.list()
            CommitmentTaskStore.invalidateCompletionEvidence("proof-$role")
            assertOnlyHistoryCorrected(next)
            assertFalse(current(task).dailyAttempts.single().result.contains("旧核实内容"))
            assertEquals(clocks, LuluAlarmSystem.list())
        }
    }

    @Test fun editingOrDeletingAnActualStatementAfterRollCorrectsOnlyTheSettledDayAcrossReload() {
        com.jiacimu.lulu.LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = MigratedDomainStores.characters.create("本地模拟", "仅测试").characterId
        val tick = Instant.now().plusSeconds(86400)
        for (edit in listOf(false, true)) {
            val id = "proof-$edit"
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "每日复盘",
                repeat = "daily", dueAt = tick.minusSeconds(86400), dailyNextAlarmId = "next-$id",
                createdAt = tick.minusSeconds(86500), dailyNextDueAt = tick, sourceEventIds = listOf("accepted-$id"),
                verificationMode = "subjective_report", status = CommitmentTaskStatus.WaitingForFeedback))
            fun post(text: String) = SharedExperienceTimeline.record(id, role, "电话", "本人",
                text, tick.minusSeconds(86400), triggerExtraction = false, source = "message",
                evidenceKind = EventEvidenceKind.UserStatement)
            post("本轮复盘真的做完了")
            val settled = CommitmentOutcomeVerification.settle(task, listOf(id), "本人已确认本轮复盘做完了", null)
            assertTrue(settled.reason, settled.accepted)
            val live = requireNotNull(CommitmentTaskStore.claimAlarmExecution("next-$id", tick, tick))
            assertEquals(listOf(id), live.dailyAttempts.single().completionEvidenceIds)
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            if (edit) post("还没有做完") else SharedExperienceTimeline.deleteEvent(id)
            assertOnlyHistoryCorrected(live)
            val corrected = current(task)
            assertFalse(corrected.dailyAttempts.single().result.contains(id))
            CommitmentTaskStore.invalidateCompletionEvidence(id)
            detach(CommitmentTaskStore, "prefs")
            CommitmentTaskStore.initialize(context)
            assertEquals(corrected, current(task))
            assertNull(CommitmentTaskStore.claimAlarmExecution("next-$id", tick, tick))
            CommitmentTaskStore.finishAlarmExecution(live.id, live.executionToken)
        }
    }

    @Test fun oldFreeTextSkippedRowsAndOtherWitnessesAreNotReverseParsedOrReopened() {
        val now = Instant.now()
        val legacy = DailyCommitmentAttempt(now.minusSeconds(345600), "Completed", "核验：shared", 2)
        val skipped = legacy.copy(dueAt = now.minusSeconds(259200), status = DAILY_SKIP_STATUS)
        val other = legacy.copy(dueAt = now.minusSeconds(172800), completionEvidenceIds = listOf("other"))
        val exact = legacy.copy(dueAt = now.minusSeconds(86400), reviewReceivedAt = now.minusSeconds(81000),
            completionEvidenceIds = listOf("joint", "shared"))
        val task = CommitmentTask(characterId = "role", goal = "每日复盘", repeat = "daily", dueAt = now,
            status = CommitmentTaskStatus.Completed, completionEvidenceIds = listOf("new"),
            dailyAttempts = listOf(legacy, skipped, other, exact))
        val raw = encodeCommitmentTasks(listOf(task))
        assertFalse(JSONArray(raw).getJSONObject(0).getJSONArray("dailyAttempts")
            .getJSONObject(0).has("completionEvidenceIds"))
        val before = CommitmentTaskStore.save(decodeCommitmentTasks(raw).single())
        CommitmentTaskStore.invalidateCompletionEvidence("shared")
        val after = current(task)
        val changed = after.dailyAttempts.last()
        assertEquals("WaitingForFeedback", changed.status)
        assertEquals(exact.reviewReceivedAt, changed.reviewReceivedAt)
        assertEquals(before.copy(dailyAttempts = listOf(legacy, skipped, other, changed)), after)
        CommitmentTaskStore.invalidateCompletionEvidence("new")
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(task).status)
        assertEquals(after.dailyAttempts, current(task).dailyAttempts)
    }

    @Test fun skippingTonightSurvivesReloadRejectsOldAlarmAndKeepsTomorrow() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val tonight = Instant.now().atZone(zone).toLocalDate().plusDays(1)
            .atTime(23, 0).atZone(zone).toInstant()
        val afterMidnight = tonight.plusSeconds(90 * 60)
        val t = CommitmentTaskStore.save(CommitmentTask(
            characterId = "role", goal = "每天催睡", repeat = "daily", dueAt = tonight,
            timezone = "Asia/Shanghai", status = CommitmentTaskStatus.WaitingForFeedback,
            nextCheckAt = afterMidnight.plusSeconds(60), linkedAlarmId = "alarm",
            executionToken = "old-run", followUpKind = "verification", attemptCount = 1,
            lastActionResult = "已实际发过提醒，尚不知道是否睡着"))
        writeAlarm(t.copy(dueAt = t.nextCheckAt))
        assertTrue(CommitmentClockFacts.render(t, afterMidnight, java.time.ZoneId.of("Asia/Shanghai"))
            .contains("仍是上一晚这次督睡"))
        assertTrue(t.needsUnverifiedCommitmentRecoveryCandidate(afterMidnight))
        assertNull(CommitmentTaskStore.skipDailyOccurrence("other", t.id, tonight, emptyList(), afterMidnight))
        assertNull(CommitmentTaskStore.skipDailyOccurrence("role", t.id, tonight.plusSeconds(60), emptyList(), afterMidnight))
        assertEquals(t, current(t))

        val skipped = CommitmentTaskStore.skipDailyOccurrence(
            "role", t.id, tonight, listOf("phone-correction"), afterMidnight)!!
        assertEquals("daily", skipped.repeat)
        assertEquals(tonight, skipped.dailyBaseDueAt)
        assertEquals(1, skipped.dailyAttempts.count { it.status == DAILY_SKIP_STATUS })
        assertTrue(skipped.dailyAttempts.single { it.status == DAILY_SKIP_STATUS }.result.contains("已实际发过提醒"))
        assertNull(skipped.executionToken)
        assertNull(CommitmentTaskStore.claimAlarmExecution("alarm", t.nextCheckAt, t.nextCheckAt!!))
        assertNotNull(skipped.linkedAlarmId)
        assertNotEquals("alarm", skipped.linkedAlarmId)
        assertEquals(tonight.plusSeconds(24 * 3600L), skipped.dueAt)
        assertNull(skipped.scheduleOccurrenceAt(tonight.atZone(zone).toLocalDate(), zone))
        assertNull(skipped.recentDailyOutcomeContext(afterMidnight))
        assertTrue("phone-correction" in skipped.sourceEventIds)
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        assertEquals(skipped, current(t))
        assertEquals(skipped, CommitmentTaskStore.skipDailyOccurrence(
            "role", t.id, tonight, listOf("replay"), afterMidnight))
    }

    @Test fun skippingNextDailyAlarmDoesNotEraseThisNightsFeedbackOrItsReview() {
        val now = Instant.now()
        val today = now.minusSeconds(60)
        val tomorrow = today.plusSeconds(24 * 3600L)
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role",
            goal = "每晚督睡", repeat = "daily", dueAt = today, timezone = "Asia/Shanghai",
            status = CommitmentTaskStatus.WaitingForFeedback, followUpKind = "verification",
            linkedAlarmId = "review-tonight", nextCheckAt = now.plusSeconds(40),
            dailyNextDueAt = tomorrow, dailyNextAlarmId = "alarm",
            lastActionResult = "收到提示，是否入睡仍未知"))
        writeAlarm(task.copy(dueAt = tomorrow))
        val updated = CommitmentTaskStore.skipDailyOccurrence("role", task.id, tomorrow, emptyList(), now)!!
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, updated.status)
        assertEquals("review-tonight", updated.linkedAlarmId)
        assertEquals(task.nextCheckAt, updated.nextCheckAt)
        assertEquals(task.lastActionResult, updated.lastActionResult)
        assertEquals(tomorrow.plusSeconds(24 * 3600L), updated.dailyNextDueAt)
        assertNull(CommitmentTaskStore.claimAlarmExecution("alarm", tomorrow, tomorrow))
        assertEquals(tomorrow, updated.dailyAttempts.single().dueAt)
        assertEquals(DAILY_SKIP_STATUS, updated.dailyAttempts.single().status)
    }

    /** Existing backups can have day plans tied to a recurring task, even
     * though new personal plans are normally linked to undated tasks. */
    private fun skipPlans(task: CommitmentTask, at: Instant, end: Instant): List<RoleDayPlan> {
        fun row(id: String, dueAt: Instant, status: String = "planned", role: String = task.characterId,
            parent: String = task.id) = JSONObject()
            .put("id", id).put("characterId", role).put("commitmentTaskId", parent)
            .put("title", id).put("createdAt", task.createdAt.toString()).put("dueAt", dueAt.toString())
            .put("status", status).put("resultEvidenceId", if (status == "completed") "original" else "")
        val plans = JSONArray()
            .put(row("previous", at.minusSeconds(60)))
            .put(row("first", at, "due"))
            .put(row("last", end.minusSeconds(1)))
            .put(row("next", end))
            .put(row("later", end.plusSeconds(86_400)))
            .put(row("history", at, "completed"))
            .put(row("foreign", at, role = "someone-else"))
            .put(row("independent", at, parent = "another-task"))
        check(context.getSharedPreferences("lulu_role_day_plans_v1", Context.MODE_PRIVATE)
            .edit().putString("plans", plans.toString()).commit())
        return linkedAndUnrelatedPlans(task).also { assertEquals(8, it.size) }
    }

    private fun linkedAndUnrelatedPlans(task: CommitmentTask) =
        RoleDayScheduleStore.storedPlans(context, task.characterId) +
            RoleDayScheduleStore.storedPlans(context, "someone-else")

    private fun assertRegistered(role: String, id: String, at: Instant?) {
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        val matches = alarms.filter { registered ->
            val intent = shadowOf(registered.operation ?: return@filter false).savedIntent
            intent.action == "app.lulu.ALARM_TRIGGER" && intent.getStringExtra("alarm_id") == id &&
                intent.getStringExtra("character_id") == role
        }
        assertEquals(listOfNotNull(at?.toEpochMilli()), matches.map { it.triggerAtMs })
    }

    private fun assertOnlyThisOccurrenceChanged(task: CommitmentTask, before: List<RoleDayPlan>) {
        val after = linkedAndUnrelatedPlans(task).associateBy { it.id }
        assertEquals(before.size, after.size)
        for (plan in before) {
            val actual = after.getValue(plan.id)
            if (plan.id == "first" || plan.id == "last") {
                assertNotNull(actual.resolvedAt)
                assertEquals(plan.copy(status = "cancelled", resolvedAt = actual.resolvedAt,
                    resultSummary = DAILY_SKIP_RECEIPT), actual)
            } else assertEquals(plan, actual)
        }
    }

    @Test fun skippingOpenWakeThroughDecisionPromotesTheActualNextAlarmOnce() = runBlocking {
        com.jiacimu.lulu.LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = MigratedDomainStores.characters.create("合成测试", "仅本地").characterId
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val at = Instant.now().atZone(zone).toLocalDate().plusDays(1).atTime(23, 30).atZone(zone).toInstant()
        val next = at.atZone(zone).plusDays(1).minusHours(2).toInstant()
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "每日叫醒",
            repeat = "daily", timezone = zone.id, dueAt = at, deliveryAction = "start_call",
            linkedAlarmId = "today", status = CommitmentTaskStatus.Scheduled, nextCheckAt = at,
            dailyNextDueAt = next, dailyNextAlarmId = "tomorrow", sourceEventIds = listOf("original"),
            dailyAttempts = listOf(DailyCommitmentAttempt(at.minusSeconds(86_400),
                "WaitingForFeedback", "仍未确认", 2, "previous-review", at.plusSeconds(300)))))
        fun alarm(id: String, due: Instant) = LuluAlarmSystem.create(role, "合成", due, task.goal,
            id = id, commitmentTaskId = task.id).getOrThrow()
        alarm("today", at)
        val upcoming = alarm("tomorrow", next)
        val previous = alarm("previous-review", at.plusSeconds(300))
        val plans = skipPlans(task, at, next)
        assertNull(task.resultWindowEnd())
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成测试")
        val skip = chat.sendUserMessage(room.id, "只跳过这一轮")
        val changes = JSONArray().put(JSONObject().put("action", "skip_occurrence")
            .put("targetTaskId", task.id).put("dueAt", at.toString())
            .put("cancelBy", "user").put("evidenceQuote", "只跳过这一轮"))
        suspend fun apply() = CommitmentDecisionRuntime.apply(context, role, "turn", listOf(skip.id), changes)
        val outcome = apply()
        assertTrue(outcome.contains(task.id) && outcome.contains(DAILY_SKIP_RECEIPT))
        assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf(skip.id)))
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf("commitment:turn")).single()
            .content.contains(DAILY_SKIP_RECEIPT))
        val result = current(task)
        assertEquals(CommitmentTaskStatus.Scheduled, result.status)
        assertEquals(next, result.dueAt)
        assertEquals(upcoming.id, result.linkedAlarmId)
        assertNull(result.resultWindowEnd())
        assertEquals(listOf("original"), result.sourceEventIds)
        val decision = result.dailyAttempts.single { it.dueAt == at }.cancellation!!
        assertEquals(CommitmentCancellation.Origin.UserStatement, decision.origin)
        assertEquals(skip.id, decision.evidenceId)
        CommitmentTaskStore.removeBySourceEvent(skip.id)
        assertEquals(result, current(task))
        assertEquals(task.dailyAttempts.single(), result.dailyAttempts.first())
        assertEquals(DAILY_SKIP_STATUS, result.dailyAttempts.single { it.dueAt == at }.status)
        assertTrue(com.jiacimu.lulu.LuluRepositories.lexicon.snapshot(role).any { it.id == result.lexiconEntryId })
        assertOnlyThisOccurrenceChanged(task, plans)
        assertEquals(listOf(previous, upcoming), LuluAlarmSystem.list().filter { it.commitmentTaskId == task.id })
        val saved = linkedAndUnrelatedPlans(task)
        detach(CommitmentTaskStore, "prefs")
        CommitmentTaskStore.initialize(context)
        assertTrue(apply().contains("未重复执行"))
        assertEquals(result, CommitmentTaskStore.skipDailyOccurrence(role, task.id, at, listOf("replay")))
        assertEquals(result, current(task))
        assertEquals(saved, linkedAndUnrelatedPlans(task))
        assertRegistered(role, previous.id, previous.triggerAt)
        assertRegistered(role, upcoming.id, next)
        assertRegistered(role, "today", null)
        assertEquals(listOf(previous, upcoming), LuluAlarmSystem.list().filter { it.commitmentTaskId == task.id })
    }

    @Test fun skippingOpenUpcomingKeepsLastNightsReviewAndRearmsAtTheLocalAnchorAcrossDst() {
        val zone = java.time.ZoneId.of("America/New_York")
        val spring = java.time.LocalDate.of(Instant.now().atZone(zone).year + 1, 3, 1)
            .with(java.time.temporal.TemporalAdjusters.dayOfWeekInMonth(2, java.time.DayOfWeek.SUNDAY))
        val base = spring.minusDays(2).atTime(23, 0).atZone(zone).toInstant()
        val at = spring.minusDays(1).atTime(23, 30).atZone(zone).toInstant()
        val next = spring.atTime(23, 0).atZone(zone).toInstant()
        val now = base.plusSeconds(7_200)
        for (kind in listOf("responsibility", "long_term_supervision")) {
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "每天监督学习",
                promiseKind = kind, repeat = "daily", timezone = zone.id, dueAt = base,
                status = CommitmentTaskStatus.WaitingForFeedback, linkedAlarmId = "review-$kind",
                nextCheckAt = now.plusSeconds(7_200), followUpKind = "verification", attemptCount = 2,
                lastActionResult = "真实回执，尚未确认完成", dailyNextDueAt = at, dailyNextAlarmId = "skip-$kind"))
            val review = LuluAlarmSystem.create(task.characterId, "合成", task.nextCheckAt!!, task.goal,
                id = task.linkedAlarmId!!, silentCallback = true, commitmentTaskId = task.id).getOrThrow()
            val skipped = LuluAlarmSystem.create(task.characterId, "合成", at, task.goal,
                id = task.dailyNextAlarmId!!, commitmentTaskId = task.id).getOrThrow()
            val plans = skipPlans(task, at, next)
            assertNull(task.resultWindowEnd())
            fun skip(role: String, target: Instant) =
                CommitmentTaskStore.skipDailyOccurrence(role, task.id, target, listOf("explicit"), now)
            assertNull(skip("someone-else", at))
            assertNull(skip(task.characterId, at.plusSeconds(1)))
            assertEquals(task, current(task))
            assertEquals(plans, linkedAndUnrelatedPlans(task))
            val result = skip(task.characterId, at)!!
            assertEquals(task.status, result.status)
            assertEquals(task.dueAt, result.dueAt)
            assertEquals(task.nextCheckAt, result.nextCheckAt)
            assertEquals(task.followUpKind, result.followUpKind)
            assertEquals(task.attemptCount, result.attemptCount)
            assertEquals(task.lastActionResult, result.lastActionResult)
            assertEquals(review.id, result.linkedAlarmId)
            assertEquals(review, LuluAlarmSystem.find(context, review.id))
            assertNull(LuluAlarmSystem.find(context, skipped.id))
            assertEquals(at, result.dailyAttempts.single().dueAt)
            assertEquals(DAILY_SKIP_STATUS, result.dailyAttempts.single().status)
            assertEquals(next, result.dailyNextDueAt)
            val armed = LuluAlarmSystem.find(context, result.dailyNextAlarmId!!)!!
            assertEquals(next, armed.triggerAt)
            assertEquals(task.id, armed.commitmentTaskId)
            assertEquals(task.characterId, armed.characterId)
            assertOnlyThisOccurrenceChanged(task, plans)
            assertEquals(result, skip(task.characterId, at))
            assertRegistered(task.characterId, review.id, review.triggerAt)
            assertRegistered(task.characterId, armed.id, next)
            assertRegistered(task.characterId, skipped.id, null)
            assertEquals(listOf(review, armed), LuluAlarmSystem.list().filter { it.commitmentTaskId == task.id })
        }
    }

    @Test fun skippingOpenOverdueReviewCannotSweepTheGapBeforeTheNextRegisteredAlarm() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val now = Instant.now()
        val day = now.atZone(zone).toLocalDate()
        val at = day.minusDays(6).atTime(22, 0).atZone(zone).toInstant()
        val boundary = at.atZone(zone).plusDays(1).toInstant()
        val next = day.plusDays(1).atTime(21, 0).atZone(zone).toInstant()
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "每日叫醒",
            repeat = "daily", timezone = zone.id, dueAt = at, deliveryAction = "start_call",
            status = CommitmentTaskStatus.WaitingForFeedback, lastActionResult = "曾来电，未确认",
            linkedAlarmId = "old-review", nextCheckAt = now.plusSeconds(600),
            followUpKind = "verification", dailyNextDueAt = next, dailyNextAlarmId = "future"))
        val role = task.characterId
        LuluAlarmSystem.create(role, "合成", task.nextCheckAt!!, task.goal, id = task.linkedAlarmId!!,
            commitmentTaskId = task.id).getOrThrow()
        val future = LuluAlarmSystem.create(role, "合成", next, task.goal, id = task.dailyNextAlarmId!!,
            commitmentTaskId = task.id).getOrThrow()
        val plans = skipPlans(task, at, boundary)
        val result = CommitmentTaskStore.skipDailyOccurrence(role, task.id, at, listOf("explicit"), now)!!
        assertOnlyThisOccurrenceChanged(task, plans)
        assertEquals(next, result.dueAt)
        assertEquals(future.id, result.linkedAlarmId)
        assertEquals(DAILY_SKIP_STATUS, result.dailyAttempts.single().status)
        assertTrue(result.dailyAttempts.single().result.contains(task.lastActionResult))
        assertEquals(listOf(future), LuluAlarmSystem.list().filter { it.commitmentTaskId == task.id })
        assertRegistered(role, future.id, next)
        assertRegistered(role, task.linkedAlarmId!!, null)
    }

    @Test fun skippingOpenUnrepresentableLegacySlotDoesNotWriteASkipOrCancelAnAlarm() {
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = "role", goal = "每日叫醒",
            repeat = "daily", timezone = "Asia/Shanghai", dueAt = Instant.MAX,
            linkedAlarmId = "review", status = CommitmentTaskStatus.WaitingForFeedback))
        val review = LuluAlarmSystem.create(task.characterId, "合成", Instant.now().plusSeconds(180),
            task.goal, id = task.linkedAlarmId!!, commitmentTaskId = task.id).getOrThrow()
        assertNull(CommitmentTaskStore.skipDailyOccurrence(task.characterId, task.id, Instant.MAX, listOf("skip")))
        assertEquals(task, current(task))
        assertRegistered(task.characterId, review.id, review.triggerAt)
    }

    private fun saveTask(due: Instant, role: String = "role") = CommitmentTaskStore.save(CommitmentTask(
        characterId = role, goal = "09:30 打电话叫醒", status = CommitmentTaskStatus.Scheduled,
        dueAt = due, nextCheckAt = due, linkedAlarmId = "alarm", deliveryAction = "start_call"))

    private fun current(task: CommitmentTask) = CommitmentTaskStore.snapshot().single { it.id == task.id }

    private fun writeAlarm(task: CommitmentTask) {
        val alarm = JSONObject().put("id", "alarm").put("characterId", task.characterId)
            .put("characterName", "角色").put("triggerAt", task.dueAt.toString())
            .put("label", task.goal).put("commitmentTaskId", task.id)
        context.getSharedPreferences("lulu_alarm_store", Context.MODE_PRIVATE).edit()
            .putString("alarms_v1", JSONArray().put(alarm).toString()).commit()
    }

    private fun detach(target: Any, name: String) = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(target, null)
}
