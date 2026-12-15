package com.jiacimu.lulu

import android.content.Context
import android.content.ContextWrapper
import com.jiacimu.lulu.data.CharacterSettings
import com.jiacimu.lulu.data.CharacterContactPolicy
import com.jiacimu.lulu.data.LuluConversation
import com.jiacimu.lulu.data.CommitmentTask
import com.jiacimu.lulu.data.CommitmentTaskStatus
import com.jiacimu.lulu.data.CommitmentTaskStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ProactiveIncomingCall
import com.jiacimu.lulu.data.ProactiveIncomingCallStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real invitation store, synthetic audio-ready events. No Service, recorder or model. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class IncomingCallRaceTest {
    private val store = ProactiveIncomingCallStore
    private val gate = IncomingCallAnswerPolicy
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var chat: String
    private val now = Instant.ofEpochMilli(Instant.now().toEpochMilli())
    private val epoch = "synthetic-prepare"

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("voice_call_ringtone_enabled", false).commit()
        MigratedDomainStores.initialize(app)
        role = "incoming-race-" + UUID.randomUUID()
        chat = MigratedDomainStores.chat.ensureConversation(role, "合成会话").id
        releaseTaskPreferences()
        CommitmentTaskStore.initialize(app)
        store.initialize(app)
        store.clear()
    }

    @After fun clear() {
        store.clear()
        CommitmentTaskStore.snapshot(role).forEach { CommitmentTaskStore.remove(it.id) }
        releaseTaskPreferences()
    }

    // Robolectric replaces the Application but retains SDK singletons across classes.
    private fun releaseTaskPreferences() {
        CommitmentTaskStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CommitmentTaskStore, null)
    }

    private fun offer(task: String? = null, at: Instant = now): ProactiveIncomingCall {
        // Linked invitations now require a real occurrence, including on cold restore.
        if (task != null && CommitmentTaskStore.snapshot(role).none { it.id == task }) {
            CommitmentTaskStore.save(CommitmentTask(id = task, characterId = role, goal = "合成",
                createdAt = at.minusSeconds(30), dueAt = at.minusSeconds(15),
                status = CommitmentTaskStatus.Running))
        }
        return store.offer(app, role, chat, "合成来电", at, task, "video")
    }

    private fun dialing(answer: IncomingAnswer) = LuluVoiceCallState(
        conversationId = chat, characterId = role, phase = CallPhase.Dialing,
        incomingReason = answer.invitation.reason, incomingCommitmentTaskId = answer.invitation.commitmentTaskId,
        incomingAnswer = answer, callExperienceId = answer.experienceId,
    )

    private fun ready(answer: IncomingAnswer, state: MutableStateFlow<LuluVoiceCallState>,
        provider: Boolean, granted: Boolean = true, elapsed: Long = 350L) =
        gate.connect(answer, state, dialing(answer).copy(inputMeterAvailable = provider),
            permitted = { granted }, elapsed = { elapsed })

    private fun receipts() = MigratedDomainStores.chat.messages(chat).value.filter {
        it.sender == LuluChatMessage.Sender.System && it.id.startsWith("incoming-call-unconnected-")
    }

    @Test fun refusalBeforeBothReadySignalsDoesNotConnectOrGenerateASecondReceipt() {
        for (provider in listOf(true, false)) {
            val invite = offer("task-$provider")
            val attempt = IncomingAnswer(invite, "A", 0L)
            val state = MutableStateFlow(dialing(attempt))
            store.respond(invite, answered = false)
            assertFalse(ready(attempt, state, provider))
            assertTrue(gate.retire(attempt, state, "撤销"))
            assertFalse(ready(attempt, state, !provider))
            assertFalse(state.value.everConnected)
            assertFalse(gate.retire(attempt, state, "迟到的超时"))
            assertEquals(false, store.responseForTask("task-$provider"))
        }
        assertEquals(2, receipts().size)
        assertTrue(receipts().all { it.content.contains("已拒接") })
    }

    @Test fun identicalOfferInSameMillisecondStillRejectsOldPermissionAndOldTimer() {
        for (task in listOf(null, "same-task")) {
            val a = offer(task)
            val old = IncomingAnswer(a, "old", 0L)
            val state = MutableStateFlow(dialing(old))
            val b = offer(task)
            assertNotEquals(a.invitationId, b.invitationId)
            assertNull(gate.permissionTarget(a.invitationId, epoch, b, epoch, true))
            assertNull(gate.permissionTarget(b.invitationId, epoch, b, "new-session", true))
            assertNull(gate.permissionTarget(b.invitationId, epoch, b, epoch, false))
            assertNull(gate.permissionTarget(b.invitationId, epoch, b, epoch, true, b.expiresAt))
            assertEquals(b, gate.permissionTarget(b.invitationId, epoch, b, epoch, true))
            assertFalse(ready(old, state, false))
            assertTrue(gate.retire(old, state, "A 已失效"))
            val fresh = IncomingAnswer(b, "fresh", 0L)
            state.value = dialing(fresh)
            store.respond(a, answered = false)
            assertFalse(ready(old, state, true))
            assertFalse(gate.retire(old, state, "A 超时"))
            assertEquals(b, store.pending.value)
            assertTrue(ready(fresh, state, true))
            assertTrue(state.value.connected)
            assertTrue(state.value.everConnected)
            assertEquals("fresh", state.value.callExperienceId)
            assertNotNull(state.value.callStartedAt)
            assertTrue(state.value.inputMeterAvailable)
            assertNull(store.pending.value)
            assertFalse(ready(fresh, state, true))
            assertFalse(gate.retire(fresh, state, "已成功连接不可撤销"))
            if (task != null) assertEquals(true, store.responseForTask(task))
        }
        assertEquals(2, receipts().size)
        assertTrue(receipts().all { it.content.contains("替换") })
    }

    @Test fun expiredOrClearedOfferCannotOpenEvenBeforeOrWithoutAnActivity() {
        val past = offer("expired", now.minusSeconds(121))
        val late = IncomingAnswer(past, "late", 0L)
        assertFalse(ready(late, MutableStateFlow(dialing(late)), false))
        assertNull(store.responseForTask("expired"))
        store.reconcileExpired(now)
        assertNull(store.pending.value)
        assertTrue(receipts().single().content.contains("超时"))
        val call = offer()
        val owner = IncomingAnswer(call, "deleted", 0L)
        val state = MutableStateFlow(dialing(owner))
        store.clear(call)
        assertFalse(ready(owner, state, true))
        assertFalse(state.value.connected)
    }

    @Test fun timeoutDoesNotCountAsAnswerAndFreshRetryOwnsItsConnection() {
        val call = offer("retry")
        val a = IncomingAnswer(call, "first", 0L)
        val state = MutableStateFlow(dialing(a))
        assertFalse(ready(a, state, true, elapsed = 30_000))
        assertFalse(ready(a, state, false, granted = false))
        assertNull(store.responseForTask("retry"))
        assertTrue(gate.retire(a, state, "超时"))
        assertEquals(call, store.pending.value)
        val b = IncomingAnswer(call, "second", 30_001L)
        state.value = dialing(b)
        assertFalse(gate.retire(a, state, "旧超时"))
        assertFalse(ready(a, state, false))
        assertTrue(ready(b, state, false, elapsed = 30_351))
        store.respond(call, answered = false)
        assertEquals(true, store.responseForTask("retry"))
        assertFalse(state.value.inputMeterAvailable)
        assertTrue(receipts().isEmpty())
    }

    @Test fun wrongRoleTaskConversationReasonOrSessionNeverConsumesAnOffer() {
        val call = offer("only-this-task")
        val a = IncomingAnswer(call, "attempt", 100)
        val valid = dialing(a)
        for (other in listOf(
            valid.copy(characterId = "someone-else"), valid.copy(conversationId = "other"),
            valid.copy(incomingCommitmentTaskId = "other"), valid.copy(incomingCommitmentTaskId = null),
            valid.copy(incomingReason = "other"), valid.copy(callExperienceId = "other"),
            valid.copy(incomingAnswer = null), valid.copy(phase = CallPhase.Ready),
            valid.copy(phase = CallPhase.Ended), valid.copy(phase = CallPhase.Connected),
        )) {
            val state = MutableStateFlow(other)
            assertFalse(ready(a, state, false))
            assertSame(other, state.value)
            assertEquals(call, store.pending.value)
        }
        // An unrelated outbound phone never belongs to this timeout.
        val outbound = MutableStateFlow(valid.copy(incomingAnswer = null, incomingCommitmentTaskId = null))
        assertFalse(gate.retire(a, outbound, "wrong"))
        assertEquals(CallPhase.Dialing, outbound.value.phase)
        assertTrue(ready(a, MutableStateFlow(valid), false))
    }

    @Test fun recipientAndTaskAreRecheckedWithoutExpiringReviewsOrSpontaneousCalls() {
        val granted = CharacterContactPolicy(proactiveCallsEnabled = true)
        val settings = CharacterSettings(role, "合成", contactPolicy = granted)
        val conversation = LuluConversation(chat, role, "合成")
        val call = offer("task")
        val task = CommitmentTaskStore.snapshot(role).single { it.id == call.commitmentTaskId }
        fun available(
            target: CharacterSettings? = settings,
            targetChat: LuluConversation = conversation,
            targetTask: CommitmentTask = task,
        ) = gate.recipientAvailable(call, target, listOf(targetChat), listOf(targetTask))
        assertTrue(available())
        assertTrue(available(targetTask = task.copy(status = CommitmentTaskStatus.WaitingForFeedback)))
        assertFalse(available(null))
        assertFalse(available(settings.copy(characterId = "other")))
        assertFalse(available(settings.copy(contactPolicy = granted.copy(proactiveCallsEnabled = false))))
        assertFalse(available(targetChat = conversation.copy(characterId = "other")))
        assertFalse(available(targetTask = task.copy(characterId = "other")))
        assertFalse(available(targetTask = task.copy(id = "other")))
        assertFalse(available(targetTask = task.copy(status = CommitmentTaskStatus.Cancelled)))
        assertTrue(gate.recipientAvailable(call.copy(commitmentTaskId = null),
            settings, listOf(conversation), emptyList()))
    }

    @Test fun noActivityNeededForRevocationAndSuccessfulPublicationDoesNotUndoItself() = runBlocking {
        for (declined in listOf(true, false)) {
            val invite = offer()
            val answer = IncomingAnswer(invite, "attempt", 0L)
            val state = MutableStateFlow(dialing(answer))
            val watch = async(start = CoroutineStart.UNDISPATCHED) {
                answer.awaitLoss(now, 350L)
                gate.retire(answer, state, "lost")
            }
            assertFalse(watch.isCompleted)
            if (declined) store.respond(invite, answered = false)
            else assertTrue(ready(answer, state, provider = false))
            assertEquals(declined, withTimeout(5_000L) { watch.await() })
            assertEquals(if (declined) CallPhase.Idle else CallPhase.Connected, state.value.phase)
        }
    }

    @Test fun stateChangesDuringPermissionValidationCannotPublishStaleConnection() {
        val invite = offer()
        val a = IncomingAnswer(invite, "A", 0L)
        val b = IncomingAnswer(invite, "B", 25L)
        val state = MutableStateFlow(dialing(a))
        assertFalse(gate.connect(a, state, dialing(a), permitted = {
            state.value = dialing(b)
            true
        }, elapsed = { 350L }))
        assertFalse(gate.retire(a, state, "lost"))
        assertEquals(invite, store.pending.value)
        assertTrue(b.owns(state.value))
        assertTrue(ready(b, state, true))
    }

    @Test fun restoredInvitesKeepTheirIdentityAndPreUpgradeSnapshotsRemainUsable() {
        val saved = offer("restore")
        fun reload(): ProactiveIncomingCall {
            store.initialize(object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
            })
            return checkNotNull(store.pending.value)
        }
        assertEquals(saved, reload())
        val prefs = app.getSharedPreferences("lulu_incoming_call_v1", Context.MODE_PRIVATE)
        val old = JSONObject(prefs.getString("pending", null)!!).apply { remove("invitationId") }
        assertTrue(prefs.edit().clear().putString("pending", old.toString()).commit())
        val legacy = reload()
        assertTrue(legacy.invitationId.startsWith("legacy:"))
        assertEquals(legacy, reload())
        val answer = IncomingAnswer(legacy, "answer-after-restart", 0)
        assertTrue(ready(answer, MutableStateFlow(dialing(answer)), true))
        assertEquals(true, store.responseForTask("restore"))
    }
}
