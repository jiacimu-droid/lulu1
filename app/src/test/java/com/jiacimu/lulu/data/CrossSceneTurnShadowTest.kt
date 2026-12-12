package com.jiacimu.lulu.data

import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.CallReplyAudioTail
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.LuluVoiceCallState
import com.jiacimu.lulu.data.CareLessonShadow.Care
import com.jiacimu.lulu.data.CareLessonShadow.Medium
import com.jiacimu.lulu.data.CareLessonShadow.Ref
import com.jiacimu.lulu.data.CareLessonShadow.Scope
import com.jiacimu.lulu.data.CrossSceneTurnShadow.Output
import com.jiacimu.lulu.data.CrossSceneTurnShadow.Pin
import com.jiacimu.lulu.data.CrossSceneTurnShadow.Request
import com.jiacimu.lulu.data.CrossSceneTurnShadow.inspect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

/** Synthetic Robolectric stores; no actual model, call engine, notification or remote receiver. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CrossSceneTurnShadowTest {
    private val role = "probe-" + UUID.randomUUID()
    private val library = Scope(role, "subject-a", "library")
    private val call = "call-" + UUID.randomUUID()
    private val chat get() = MigratedDomainStores.chat
    private lateinit var room: LuluConversation

    @Before fun before() {
        MemoryTestEnvironment.release()
        val context = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(context) }.isFailure)
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterLearningLedger.initialize(context)
        // This fixture never creates a duty. Do not bind the global task store to
        // a disposable Robolectric Application or leak its prefs into a later test.
        room = chat.ensureConversation(role, "合成")
    }

    @After fun after() {
        CharacterLearningLedger.clearCharacter(role)
        CharacterInnerLifeStore.clear(role)
        MemoryTestEnvironment.release()
    }

    private fun event(id: String) = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
    private fun pin(message: LuluChatMessage): Pin {
        val saved = event(message.id)
        return Pin(Ref(saved.id, saved.revision), chat.recordedMessages(room.id).indexOfFirst {
            it.id == message.id
        }.also { check(it >= 0) }, library)
    }
    private fun voice(n: Int) = pin(chat.appendVoiceMessage(room.id, "voice-$call-user-$n", "现在可以说话吗", false))
    private fun ask(here: Pin, vararg facts: Pin) = Request(role, role, room.id,
        chat.conversations.value.indexOfFirst { it.id == room.id }, here, facts.toList(), emptySet())
    private fun cues() = CharacterLearningLedger.decisionCues(role, "能陪我吗", setOf("send_private_message"))
    private suspend fun project(query: Request) = inspect(query) { cues() }.second
    private fun choice(source: Pin, id: String, action: String, pending: Boolean = false) {
        CharacterInnerLifeStore.recordDecision(role, "choice-$id", action, "本人的选择", "", null,
            "文字总结不作证据", false, causalEvidenceId = source.ref.id,
            executionRequestId = if (pending) id else "", executionState = if (pending) "pending" else "reported")
    }

    @Test fun absentChoiceIsNeitherIntentionalSilenceNorAFailedAction() = runBlocking {
        val said = voice(1)
        val request = ask(said)
        assertTrue(project(request)!!.turn.turns.isEmpty())
        choice(said, "quiet", "silent")
        val quiet = project(request)!!.turn.turns.single()
        assertEquals(PersonTurnShadow.Choice.SILENCE, quiet.choice)
        assertEquals(PersonTurnShadow.Summary.NOT_APPLICABLE, quiet.summary)
        assertTrue(quiet.effects.isEmpty())
        val next = pin(chat.sendUserMessage(room.id, "这次我想写字"))
        choice(next, "halt", "tool", true)
        val interrupted = project(ask(next))!!.turn.turns.single()
        assertEquals(PersonTurnShadow.Summary.UNFINISHED, interrupted.summary)
        assertEquals(PersonTurnShadow.Result.UNCONFIRMED, interrupted.effects.single().result)
    }

    @Test fun realCallDrainSeparatesTerminalFailureFromRetryInterruptionAndPlayback() = runBlocking {
        val said = voice(2)
        val request = ask(said)
        suspend fun trace(live: Boolean, pending: Boolean, ok: Boolean, generation: Long = 2L) =
            inspect(request) {
                val state = MutableStateFlow(LuluVoiceCallState(phase = CallPhase.Connected, characterId = role,
                    conversationId = room.id, callExperienceId = call, generatedTranscript = "还没播"))
                val tail = CallReplyAudioTail(state, { live }, { pending })
                tail.bindShadow(generation, listOf(said.ref.id))
                tail.allSubmitted()
                tail.settled(ok)
            }.second!!
        assertFalse(trace(true, true, false).terminalAudioFailure)
        assertFalse(trace(false, false, false).terminalAudioFailure)
        assertFalse(trace(true, false, false, 3L).terminalAudioFailure)
        val failed = trace(true, false, false)
        assertTrue(failed.terminalAudioFailure)
        assertTrue(failed.direct.isEmpty())
        assertTrue(trace(true, false, true).direct.isEmpty())
        assertFalse(project(request)!!.terminalAudioFailure)
        val initial = CharacterConversationAgency.receipt(said.ref.id, "让对方知道我在", "", "", null, "")
        val played = chat.appendVoiceMessage(room.id, "voice-$call-agent-1", "我在听", true)
        val actual = ask(said, pin(played))
        assertTrue(project(actual)!!.direct.isEmpty())
        CharacterConversationAgency.delivered(role, initial, played.id, played.content, phone = true)
        val replay = project(actual)!!
        assertEquals(Output.CALL_PLAYED, replay.direct.single().kind)
        assertNull(replay.direct.single().repliedBy)
        assertFalse(replay.terminalAudioFailure)
        assertTrue(project(actual.copy(unavailable = setOf(played.id)))!!.direct.isEmpty())
    }

    @Test fun chatReceiptRequiresExplicitAcknowledgementAndCurrentPrivateOriginals() = runBlocking {
        val here = pin(chat.sendUserMessage(room.id, "这周见面吗"))
        val raw = CharacterConversationAgency.receipt(here.ref.id, "回应邀请", "", "", null, "")
        val sent = chat.appendCharacterMessage(room.id, "我很期待", role)
        CharacterConversationAgency.delivered(role, raw, sent.id, sent.content)
        val noLink = pin(chat.sendUserMessage(room.id, "好"))
        val request = ask(here, pin(sent), noLink)
        val delivered = project(request)!!.direct.single()
        assertEquals(Output.CHAT_SENT, delivered.kind)
        assertNull(delivered.repliedBy)
        val reply = pin(chat.sendUserMessage(room.id, "收到", sent.id))
        val confirmed = request.copy(related = request.related + reply)
        assertEquals(reply.ref, project(confirmed)!!.direct.single().repliedBy)
        assertNull(project(confirmed.copy(unavailable = setOf(reply.ref.id)))!!.direct.single().repliedBy)
        assertNull(project(confirmed.copy(audienceRoleId = "other")))
        assertNull(project(confirmed.copy(roomId = "wrong")))
        assertNull(project(confirmed.copy(current = here.copy(messageSlot = reply.messageSlot))))
        assertNull(project(confirmed.copy(related = confirmed.related + reply)))
        assertTrue(chat.editMessage(sent.id, "改了"))
        assertTrue(project(confirmed)!!.direct.isEmpty())
        assertTrue(chat.editMessage(here.ref.id, "不是原先的邀请"))
        assertNull(project(confirmed))
    }

    private fun episode(care: Care, source: Pin, useVoice: Boolean): List<Pin> {
        val id = if (useVoice) "first" else "second"
        val text = if (useVoice) "这里听不了" else "写成文字我就能看见了"
        choice(source, id, "tool", true)
        val sent = chat.appendCharacterMessage(room.id, "给你打气", role, voiceNote = useVoice)
        val delivery = CompanionActionResult(true, "只是送达", room.id, sent.id, deliveredMessageIds = listOf(sent.id))
        val body = JSONObject().put("tool", "send_private_message").put("status", "succeeded")
            .put("characterId", role).put("requestId", id).put("concernId", care.threadId)
            .put("causeEvidenceId", source.ref.id).put("causeEvidenceRevision", source.ref.revision)
            .put("result", delivery.asJson())
        val receipt = "tool-$role-$id"
        SharedExperienceTimeline.record(receipt, role, "工具", "执行器", body.toString(), sent.createdAt,
            triggerExtraction = false, source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult, taskId = id)
        val feedback = if (useVoice) chat.sendUserMessage(room.id, text, sent.id)
            else chat.appendVoiceMessage(room.id, "voice-$call-user-9", text, false)
        assertTrue(CharacterLearningLedger.recordExperience(role,
            JSONObject().put("actionEvidenceId", receipt).put("situationEvidenceId", source.ref.id)
                .put("topic", "陪伴").put("understanding", "需要根据现场再判断")
                .put("applicableWhen", "需要陪伴时").put("feedbackEvidenceId", feedback.id)
                .put("feedbackQuote", text).put("targetGoal", "给予支持")
                .put("goalOutcome", if (useVoice) "unhelpful" else "helped"), feedback.createdAt))
        return listOf(source, pin(sent), Pin(Ref(receipt, event(receipt).revision), null, library), pin(feedback))
    }

    private fun history(): Request {
        val start = voice(3)
        CharacterInnerLifeStore.recordCausalTransition(role, start.ref.id, JSONObject().put("pendingConcern",
            JSONObject().put("focus", "想知道紧张是否缓和").put("whyItMatters", "有点紧张")),
            null, null, "reply", "", "当时想安慰", Instant.now())
        val concern = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").getJSONObject(0)
        val care = Care(library, concern.getString("id"), start.ref)
        val negative = episode(care, start, true)
        val positive = episode(care, pin(chat.sendUserMessage(room.id, "现在怎么办")), false)
        return ask(voice(12), *(negative + positive).toTypedArray()).copy(care = care)
    }

    @Test fun existingDecisionReadProjectsRealAppraisalAndLearningButChangesNoCuesOrFacts() = runBlocking {
        val request = history()
        val baseline = cues()
        val original = chat.recordedMessages(room.id)
        fun snapshot() = listOf(SharedExperienceTimeline.revisions.value, CharacterInnerLifeStore.revisionFor(role),
            CharacterLearningLedger.revisions.value)
        val revisions = snapshot()
        val (result, view) = inspect(request) { cues() }
        assertEquals(baseline, result)
        val lesson = requireNotNull(view?.lesson)
        assertEquals(Medium.VOICE_NOTE, lesson.counterexamples.single().medium)
        assertEquals(Medium.PLAIN_MESSAGE, lesson.supported.single().medium)
        assertEquals(request.related.last().ref, lesson.supported.single().feedback)
        val atAction = project(ask(request.related.first(), *request.related.drop(1).toTypedArray()))!!
        assertEquals(PersonTurnShadow.Result.SENT, atAction.turn.turns.single().effects.single().result)
        assertEquals(PersonTurnShadow.Summary.UNFINISHED, atAction.turn.turns.single().summary)
        assertNull(project(request.copy(current = request.current.copy(context = null)))!!.lesson)
        assertNull(project(request.copy(current = request.current.copy(context = library.copy(situationId = "home"))))!!.lesson)
        assertNull(project(request.copy(current = request.current.copy(context = library.copy(subjectId = "visitor"))))!!.lesson)
        assertNull(project(request.copy(audienceRoleId = "outsider")))
        assertNull(inspect(request) { Unit }.second!!.lesson)
        assertNull(inspect(request) { cues(); cues() }.second!!.lesson)
        assertEquals(lesson, project(request)!!.lesson)
        assertSame(original, chat.recordedMessages(room.id))
        assertEquals(revisions, snapshot())
        assertFalse(view.toString().contains("写成文字"))
    }

    @Test fun withdrawingEditingOrRebindingOneWitnessCannotTransferOrResurrectItsLesson() = runBlocking {
        val request = history()
        val feedback = request.related.last()
        val hidden = request.copy(unavailable = setOf(feedback.ref.id))
        assertTrue(project(hidden)!!.lesson!!.supported.isEmpty())
        assertEquals(1, project(request)!!.lesson!!.supported.size)
        for (pin in request.related.takeLast(4)) {
            val moved = request.copy(related = request.related.map {
                if (it == pin) it.copy(context = library.copy(situationId = "home")) else it
            })
            assertTrue(project(moved)!!.lesson!!.supported.isEmpty())
        }
        assertTrue(chat.editMessage(feedback.ref.id, "其实不适合"))
        val after = project(request)!!.lesson!!
        assertTrue(after.supported.isEmpty())
        assertEquals(1, after.counterexamples.size)
        assertTrue(event(feedback.ref.id).revision > 1L)
        val withdrawn = request.related[3].ref.id
        assertTrue(chat.deleteMessage(withdrawn))
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(withdrawn)).isEmpty())
        // Deletion shifts the remaining message slots. The old frame must fail closed,
        // not substitute the message now occupying a previously captured position.
        assertNull(project(request))
        val positions = chat.recordedMessages(room.id).withIndex().associate { it.value.id to it.index }
        fun locate(old: Pin): Pin? = if (old.messageSlot == null) old
            else positions[old.ref.id]?.let { old.copy(messageSlot = it) } // Never bump the evidence revision.
        val rebound = ask(requireNotNull(locate(request.current)),
            *request.related.mapNotNull(::locate).toTypedArray()).copy(care = request.care)
        val current = requireNotNull(project(rebound))
        assertEquals(request.current.ref.id, current.turn.cause.id)
        val emptied = requireNotNull(current.lesson)
        assertTrue(emptied.counterexamples.isEmpty())
        assertTrue(emptied.supported.isEmpty())
        assertTrue(chat.recordedMessages(room.id).any { it.id == request.current.ref.id })
    }

    @Test fun staleDecisionSelectionCannotOutliveItsEvidenceOrStealAnotherRequest() = runBlocking {
        val request = history()
        val review = inspect(request) {
            assertNull(inspect(request) { Unit }.second)
            cues()
            // Even an unrelated canonical update means these two observations are
            // from different versions. A fresh read may safely recover the view.
            chat.sendUserMessage(room.id, "只是在谈另一件事")
        }.second
        assertNull(requireNotNull(review).lesson)
        val fresh = requireNotNull(project(request)?.lesson)
        assertEquals(Medium.PLAIN_MESSAGE, fresh.supported.single().medium)
        assertEquals(Medium.VOICE_NOTE, fresh.counterexamples.single().medium)
    }

    @Test fun uncommittedBatchesCannotLeakAndExceptionDetachesTheObserver() = runBlocking {
        val request = ask(voice(4))
        val failure = IllegalStateException("synthetic")
        var runs = 0
        val thrown = runCatching { inspect(request) { runs++; throw failure } }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals(1, runs)
        CharacterInnerLifeStore.withBatchCommit(role) {
            choice(request.current, "tentative", "silent")
            assertNull(project(request))
        }
        assertEquals(PersonTurnShadow.Choice.SILENCE, project(request)!!.turn.turns.single().choice)
    }
}
