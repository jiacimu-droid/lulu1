package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.IncomingAnswer
import com.jiacimu.lulu.IncomingCallAnswerPolicy
import com.jiacimu.lulu.LuluVoiceCallState
import com.jiacimu.lulu.system.CommitmentAlarmDelivery
import com.jiacimu.lulu.system.LuluAlarmSystem
import java.time.Instant
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real stores; synthetic ready signals only. No device audio, mic, provider or network. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentInvitationTest {
    private val calls = ProactiveIncomingCallStore
    private val tasks = CommitmentTaskStore
    private val now = Instant.ofEpochMilli(Instant.now().toEpochMilli())
    private lateinit var role: String
    private lateinit var app: Context
    private lateinit var room: LuluConversation
    private val prefs get() = app.getSharedPreferences("lulu_incoming_call_v1", Context.MODE_PRIVATE)

    private fun detach(store: Any) = store.javaClass.getDeclaredField("prefs")
        .apply { isAccessible = true }.set(store, null)

    @Before fun setup() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        app.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("voice_call_ringtone_enabled", false).commit()
        detach(MigratedDomainStores.characters)
        detach(MigratedDomainStores.chat)
        MigratedDomainStores.initialize(app)
        val actor = MigratedDomainStores.characters.create("合成来电测试")
        role = actor.characterId
        MigratedDomainStores.characters.update(actor.copy(contactPolicy =
            actor.contactPolicy.copy(proactiveCallsEnabled = true)))
        room = MigratedDomainStores.chat.ensureConversation(role, "测试")
        calls.clear()
        detach(calls)
        detach(tasks)
        calls.initialize(app)
        tasks.initialize(app)
        LuluAlarmSystem.initialize(app)
    }

    @After fun tearDown() {
        calls.clear()
        tasks.snapshot(role).forEach {
            tasks.finishAlarmExecution(it.id, it.executionToken)
            tasks.remove(it.id)
        }
        detach(tasks)
        detach(calls)
        MemoryTestEnvironment.release()
    }

    private fun task(daily: Boolean = true, running: Boolean = false): CommitmentTask {
        val due = now.minusSeconds(60)
        val task = tasks.save(CommitmentTask(characterId = role, goal = "监督复习",
            status = if (running) CommitmentTaskStatus.Running else CommitmentTaskStatus.WaitingForFeedback,
            createdAt = due.minusSeconds(120), dueAt = due, deliveryAction = "start_call",
            promiseKind = "responsibility", repeat = if (daily) "daily" else "once",
            dailyBaseDueAt = due.takeIf { daily }, executionToken = "first"))
        if (daily && !running) tasks.advanceDailyAfterAttempt(app, task.id, task.executionToken, now)
        return current(task)
    }

    private fun current(task: CommitmentTask) = tasks.snapshot(role).single { it.id == task.id }
    private fun offer(task: CommitmentTask? = null) =
        calls.offer(app, role, room.id, "合成来电", now, task?.id)
    private fun skip(task: CommitmentTask) =
        tasks.skipDailyOccurrence(role, task.id, task.dueAt!!, listOf("skip-today"), now)!!

    private fun coldStart() {
        // As in MigrationActivity, the invitation store starts before task recovery.
        detach(calls)
        detach(tasks)
        @Suppress("UNCHECKED_CAST")
        (calls.javaClass.getDeclaredField("mutablePending").apply { isAccessible = true }
            .get(calls) as MutableStateFlow<ProactiveIncomingCall?>).value = null
        @Suppress("UNCHECKED_CAST")
        (tasks.javaClass.getDeclaredField("mutableTasks").apply { isAccessible = true }
            .get(tasks) as MutableStateFlow<List<CommitmentTask>>).value = emptyList()
        calls.initialize(app)
        tasks.initialize(app)
    }

    private fun canAnswer(call: ProactiveIncomingCall) = IncomingCallAnswerPolicy.recipientAvailable(
        call, MigratedDomainStores.characters.get(role),
        listOf(room), tasks.snapshot())

    private fun connect(call: ProactiveIncomingCall, state: MutableStateFlow<LuluVoiceCallState>): Boolean {
        val answer = IncomingAnswer(call, "offer", 0L)
        val dialing = LuluVoiceCallState(conversationId = room.id, characterId = role, phase = CallPhase.Dialing,
            incomingReason = call.reason, incomingCommitmentTaskId = call.commitmentTaskId,
            incomingAnswer = answer, callExperienceId = answer.experienceId)
        state.value = dialing
        return IncomingCallAnswerPolicy.connect(answer, state, dialing, { canAnswer(call) }, { 20L })
    }

    @Test fun skippedDayCannotAuthorizeOldInvitationBeforeOrAfterRestart() {
        val t = task()
        val invitation = offer(t)
        val tomorrow = skip(t)
        assertFalse(canAnswer(invitation))
        assertFalse(connect(invitation, MutableStateFlow(LuluVoiceCallState())))
        coldStart()
        assertNull(calls.pending.value)
        assertFalse(prefs.contains("pending"))
        assertEquals(tomorrow, current(t))
        assertTomorrow(tomorrow)
    }

    @Test fun cancelledOrDeletedInvitationsAreNotRestoredAsTimeouts() {
        for (delete in listOf(false, true)) {
            val t = task(daily = false)
            offer(t)
            if (delete) tasks.remove(t.id) else tasks.cancel(t.id, "明确取消")
            coldStart()
            assertNull(calls.pending.value)
            if (!delete) assertEquals(CommitmentTaskStatus.Cancelled, current(t).status)
        }
        assertTrue(receipts().isEmpty())
    }

    @Test fun sameOccurrenceRestoresThenConnectsOnceWithoutClaimingTheOutcome() {
        val t = task()
        val invitation = offer(t)
        coldStart()
        val restored = checkNotNull(calls.pending.value)
        assertEquals(invitation, restored)
        assertNull(restored.wakeAtOffer)
        assertTrue(canAnswer(restored))
        val state = MutableStateFlow(LuluVoiceCallState())
        assertTrue(connect(restored, state))
        assertTrue(state.value.connected)
        assertNull(calls.pending.value)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(t).status)
        assertTrue(current(t).lastActionResult.contains("连接"))
        assertTrue(current(t).completionEvidenceIds.isEmpty())
        skip(t)
        assertTrue(state.value.connected) // revoking a future invitation never hangs up a real call
        coldStart()
        assertNull(calls.pending.value)
    }

    @Test fun legacyDailyWithoutOccurrenceIsNotGuessed() {
        val t = task()
        offer(t)
        assertTrue(prefs.edit().remove("pending_occurrence").commit())
        coldStart()
        assertNull(calls.pending.value)
        assertEquals(t, current(t))
    }

    @Test fun genuineLegacyOnceAndIndependentCallStillRestoreAndConnect() {
        for (t in listOf(task(false), null)) {
            val invitation = offer(t)
            assertTrue(prefs.edit().remove("pending_occurrence").commit())
            coldStart()
            assertEquals(invitation, calls.pending.value)
            assertTrue(connect(checkNotNull(calls.pending.value), MutableStateFlow(LuluVoiceCallState())))
            assertNull(calls.pending.value)
            if (t != null) assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(t).status)
        }
    }

    @Test fun coldRingtoneOwnerRetainedOnlyForAnUnrevokedOccurrence() {
        // Robolectric's shadow audio, assert the actual local ringtone owner, not phone audibility.
        val ringer = com.jiacimu.lulu.LuluCallRingtone
        val key = ringer.javaClass.getDeclaredField("incomingKey").apply { isAccessible = true }
        val settings = app.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
        settings.edit().putBoolean("voice_call_ringtone_enabled", true).commit()
        try {
            val t = task()
            val invitation = offer(t)
            assertEquals(invitation.invitationId, key.get(ringer))
            ringer.stopIncoming()
            coldStart()
            assertEquals(invitation.invitationId, key.get(ringer))
            skip(t)
            ringer.stopIncoming()
            coldStart()
            assertNull(key.get(ringer))
            assertNull(calls.pending.value)
        } finally {
            ringer.stopIncoming()
            settings.edit().putBoolean("voice_call_ringtone_enabled", false).commit()
        }
    }

    @Test fun sameTaskIdButChangedDueOrExecutionCannotInheritCall() {
        for (changeDue in listOf(true, false)) {
            val t = task()
            val call = offer(t)
            val changed = tasks.update(t.id) {
                if (changeDue) it.copy(dueAt = now.minusSeconds(5)) else it.copy(executionToken = "other")
            }!!
            assertFalse(canAnswer(call))
            coldStart()
            assertNull(calls.pending.value)
            assertEquals(changed, current(t))
        }
    }

    private fun receipts() = MigratedDomainStores.chat.messages(room.id).value
        .filter { it.id.startsWith("incoming-call-unconnected-") }

    @Test fun replacementIsNotTimeoutAndCannotAffectTheNextOffer() {
        val t = task()
        val first = offer(t)
        val next = offer()
        assertTrue(current(t).lastActionResult.contains("替换"))
        assertFalse(current(t).lastActionResult.contains("超时"))
        assertTrue(receipts().single().content.contains("替换"))
        calls.respond(first, false)
        assertEquals(next, calls.pending.value)
        assertTrue(canAnswer(next))
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(t).status)
    }

    @Test fun genuineTimeoutStillHasOneReceipt() {
        val t = task()
        val call = offer(t)
        repeat(2) { calls.reconcileExpired(call.expiresAt) }
        assertNull(calls.pending.value)
        assertTrue(receipts().single().content.contains("超时"))
        assertTrue(current(t).lastActionResult.contains("超时"))
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, current(t).status)
    }

    private fun assertTomorrow(tomorrow: CommitmentTask) {
        assertEquals(CommitmentTaskStatus.Scheduled, tomorrow.status)
        val alarm = tomorrow.linkedAlarmId!!
        assertNotNull(LuluAlarmSystem.find(app, alarm))
        val at = tomorrow.dueAt!!
        assertNotNull(tasks.claimAlarmExecution(alarm, at, at))
        assertNull(tasks.claimAlarmExecution(alarm, at, at))
    }

    // Explicit barrier on the real store, not a timed guess at a narrow race.
    private fun interleave(action: () -> Unit, change: () -> Unit) {
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val ui = synchronized(tasks) {
            val caller = thread { runCatching(action).onFailure { failure.set(it) } }
            val until = System.nanoTime() + 4_000_000_000L
            fun blocked() = caller.state == Thread.State.BLOCKED && caller.stackTrace.let { trace ->
                trace.any { it.methodName == "respond" } && trace.any {
                    it.className == CommitmentCallFeedback::class.java.name
                }
            }
            while (!blocked() && caller.isAlive && System.nanoTime() < until) Thread.yield()
            assertTrue("response must reach the real task write barrier", blocked())
            change()
            caller
        }
        ui.join(4_000L)
        assertFalse(ui.isAlive)
        assertNull(failure.get())
    }

    @Test fun cancellationBeforeDuringAndAfterDeclineWinsEvenWithAReview() {
        for (order in 0..2) {
            val t = task(false)
            val draft = CommitmentTaskDraft(action = "review", goal = "", targetTaskId = t.id,
                dueAt = now.plusSeconds(600), verificationReason = "确认实际结果")
            assertEquals(t.id, runBlocking { scheduleCommitmentReview(role, draft, now) }.appliedTaskId)
            val call = offer(t)
            fun cancel() { tasks.cancel(t.id, "明确取消")!! }
            fun decline() { calls.respond(call, false) }
            when (order) {
                0 -> { cancel(); decline() }
                1 -> interleave(::decline, ::cancel)
                else -> {
                    decline()
                    assertNotNull(current(t).linkedAlarmId)
                    assertTrue(current(t).lastActionResult.contains("拒接"))
                    cancel()
                }
            }
            assertEquals(CommitmentTaskStatus.Cancelled, current(t).status)
            assertTrue(tasks.active(role).none { it.id == t.id })
        }
    }

    @Test fun skipDuringDeclineNeverRemovesTomorrowsAlarm() {
        val t = task()
        val call = offer(t)
        lateinit var tomorrow: CommitmentTask
        interleave({ calls.respond(call, false) }, { tomorrow = skip(t) })
        assertEquals(tomorrow, current(t))
        assertTomorrow(tomorrow)
    }

    @Test fun fastDispositionAppliesOnlyOnceAndOnlyToTheClaimThatRang() {
        for (outcome in CallOutcome.entries) {
            val claim = task(false, running = true)
            val first = offer(claim)
            when (outcome) {
                CallOutcome.Connected -> assertTrue(connect(first, MutableStateFlow(LuluVoiceCallState())))
                CallOutcome.Declined -> calls.respond(first, false)
                CallOutcome.TimedOut -> calls.reconcileExpired(first.expiresAt)
                CallOutcome.Replaced -> { offer(); calls.clear() }
            }
            assertEquals(claim, current(claim))
            tasks.update(claim.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
            calls.reconcileResponse(claim)
            val receipt = current(claim)
            val text = when (outcome) {
                CallOutcome.Connected -> "连接"
                CallOutcome.Declined -> "拒接"
                CallOutcome.TimedOut -> "超时"
                CallOutcome.Replaced -> "替换"
            }
            assertTrue(receipt.lastActionResult.contains(text))
            assertTrue(receipt.completionEvidenceIds.isEmpty())
            calls.reconcileResponse(claim)
            assertEquals(receipt, current(claim))
        }
        val old = task(running = true)
        calls.respond(offer(old), false)
        val next = tasks.update(old.id) {
            it.copy(status = CommitmentTaskStatus.WaitingForFeedback, executionToken = "new")
        }!!
        calls.reconcileResponse(old)
        calls.reconcileResponse(next)
        assertEquals(next, current(old))
    }

    @Test fun staleProducerCannotReplaceAnUnrelatedInvitationOrBindToTheFollowingClaim() {
        val old = task(running = true)
        val previous = offer()
        val fresh = tasks.update(old.id) { it.copy(executionToken = "new", dueAt = now) }!!
        assertTrue(runCatching {
            calls.offer(app, role, room.id, "过时拨号", now, old.id, claimedTask = old)
        }.isFailure)
        assertEquals(previous, calls.pending.value)
        assertTrue(receipts().isEmpty())
        val issued = calls.offer(app, role, room.id, "实际拨号", now, fresh.id, claimedTask = fresh)
        assertTrue(canAnswer(issued))
        tasks.update(old.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
        assertTrue(canAnswer(issued))
    }

    @Test fun staleWorkerCannotWaitForOrDismissTheNextInvitation() = runBlocking {
        val t = task()
        val first = offer(t)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { CommitmentAlarmDelivery.awaitPendingCall(t) }
        val second = tasks.update(t.id) { it.copy(executionToken = "next", dueAt = now) }!!
        val secondCall = offer(second)
        withTimeout(3_000) {
            waiting.join()
            CommitmentAlarmDelivery.awaitPendingCall(t)
        }
        assertEquals(secondCall, calls.pending.value)
        assertFalse(canAnswer(first))
        assertTrue(canAnswer(secondCall))
        assertEquals(second, current(second))
        val original = launch(start = CoroutineStart.UNDISPATCHED) {
            CommitmentAlarmDelivery.awaitPendingCall(second)
        }
        tasks.cancel(t.id, "取消本次")
        withTimeout(3_000) { original.join() }
        assertNull(calls.pending.value)
    }

    @Test fun anotherInvitationsStampNeverAuthenticatesThePendingCall() {
        val old = offer(task())
        val oldStamp = checkNotNull(prefs.getString("pending_occurrence", null))
        val t = task()
        val newer = offer(t)
        assertNotEquals(old.invitationId, newer.invitationId)
        assertTrue(prefs.edit().putString("pending_occurrence", oldStamp).commit())
        coldStart()
        assertNull(calls.pending.value)
        assertEquals(t, current(t))
    }
}
