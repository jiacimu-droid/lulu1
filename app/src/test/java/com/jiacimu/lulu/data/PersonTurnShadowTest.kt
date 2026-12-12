package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.PersonTurnShadow.Choice
import com.jiacimu.lulu.data.PersonTurnShadow.Progress
import com.jiacimu.lulu.data.PersonTurnShadow.Result
import com.jiacimu.lulu.data.PersonTurnShadow.Summary
import org.json.JSONArray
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PersonTurnShadowTest {
    private val role = "shadow-" + UUID.randomUUID()
    private val at = Instant.ofEpochMilli(System.currentTimeMillis() - 60_000)
    private lateinit var cause: SharedTimelineEvent

    @Before fun setup() {
        MemoryTestEnvironment.release()
        val context = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(context) }.isFailure)
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CommitmentTaskStore.initialize(context)
        cause = fact("$role-stimulus", "请留一首歌", at)
    }

    @After fun teardown() {
        CharacterInnerLifeStore.clear(role)
        CommitmentTaskStore.clearCharacter(role)
        MemoryTestEnvironment.release()
    }

    private fun fact(id: String, text: String, whenAt: Instant, request: String = ""): SharedTimelineEvent {
        val tool = request.isNotEmpty()
        SharedExperienceTimeline.record(id, role, if (tool) "工具" else "电话", "合成", text, whenAt,
            triggerExtraction = false, source = if (tool) "tool-router" else "message",
            evidenceKind = if (tool) EventEvidenceKind.ToolResult else EventEvidenceKind.UserStatement,
            taskId = request)
        return SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
    }

    private fun choose(request: String, action: String = "tool", report: Boolean? = null,
        steps: List<String> = emptyList(), id: String = request) {
        CharacterInnerLifeStore.recordDecision(role, id, action, "这是角色自己的决定", "", null,
            "不可信的总结：已经成功", report == true, at.plusMillis(1),
            causalEvidenceId = cause.id, executionRequestId = request,
            executionStepCount = steps.size, executionHasPrimary = action != "steps",
            executionState = if (report == null) "pending" else "reported", executionStepRequestIds = steps)
    }

    private fun receipt(request: String, status: String = "succeeded", inner: String = status,
        tool: String = "example", rejected: Boolean = false, whenAt: Instant = at.plusSeconds(3),
        fill: JSONObject.() -> Unit = {}, change: JSONObject.() -> Unit = {}): SharedTimelineEvent {
        val result = JSONObject().put("success", inner == "succeeded").put("status", inner).apply(fill)
        val body = JSONObject().put("characterId", role).put("causeEvidenceId", cause.id)
            .put("causeEvidenceRevision", cause.revision).put("requestId", request)
            .put("tool", tool).put("status", status).put("result", result.toString()).apply(change)
        if (rejected) body.put("stage", "rejected")
        val prefix = if (rejected) "tool-rejected-" else "tool-"
        return fact("$prefix$role-$request", body.toString(), whenAt, request)
    }

    private fun view(vararg hidden: String) = requireNotNull(
        CharacterCausalTrace.shadowTurn(role, role, cause, hidden.toSet()))
    private fun only(vararg hidden: String) = view(*hidden).turns.single().effects.single().result

    @Test fun thoughtIsNotAnActionAndSilenceRequiresAnActualChoice() {
        assertTrue(view().turns.isEmpty())
        CharacterInnerLifeStore.observe(role, cause.id, cause.content, JSONObject().put("thoughts",
            JSONArray().put(JSONObject().put("thought", "想哼歌，但让对方先休息"))), now = at.plusMillis(1))
        assertTrue(view().hasLinkedThought)
        assertTrue(view().turns.isEmpty())
        choose("quiet", "silent", true)
        receipt("quiet") // A stray request with a similar key is never silent-action delivery.
        val turn = view().turns.single()
        assertEquals(Choice.SILENCE, turn.choice)
        assertTrue(turn.effects.isEmpty())
        assertFalse(view().toString().contains("想哼歌"))
    }

    @Test fun interruptedTurnCanAcquireIndependentReceiptWithoutRewritingItsSummary() {
        choose("lost")
        assertEquals(Summary.UNFINISHED, view().turns.single().summary)
        assertEquals(Result.UNCONFIRMED, only())
        val actual = receipt("lost")
        assertEquals(Result.EXECUTED, only())
        assertEquals(Summary.UNFINISHED, view().turns.single().summary)
        assertEquals(Result.UNCONFIRMED, only(actual.id))
        assertEquals(Result.EXECUTED, only())
        fact(actual.id, actual.content + " \n ", actual.occurredAt.plusMillis(1), "lost")
        assertEquals(Result.UNCONFIRMED, only())
    }

    @Test fun explicitSlotsDoNotBorrowResultsFromPrimaryFallbackOrEachOther() {
        choose("base", "steps", true, listOf("first", "next", "later", "last"))
        receipt("base:step:0")
        receipt("next", "failed")
        receipt("later", "waiting_user", rejected = true)
        receipt("last", "pending")
        val turn = view().turns.single()
        assertEquals(Summary.POSITIVE, turn.summary)
        assertEquals(listOf(Result.UNCONFIRMED, Result.FAILED, Result.REJECTED, Result.IN_PROGRESS),
            turn.effects.map { it.result })
    }

    @Test fun untrustedVersionChronologyRoleAndContradictionsNeverBecomeSuccess() {
        val ids = listOf("foreign", "stale", "early", "wrong", "mismatch", "double")
        choose("origin", "steps", true, ids)
        receipt("foreign", change = { put("characterId", "other") })
        receipt("stale", change = { put("causeEvidenceRevision", 1.25) })
        receipt("early", whenAt = at)
        receipt("wrong", change = { put("causeEvidenceId", "other-source") })
        receipt("mismatch", inner = "pending")
        receipt("double")
        receipt("double", "failed", rejected = true)
        assertEquals(ids.map { Result.UNCONFIRMED }, view().turns.single().effects.map { it.result })
    }

    @Test fun retryCannotAttributeOneReceiptToTwoChoices() {
        choose("duplicate", id = "one")
        choose("duplicate", id = "two")
        receipt("duplicate")
        val turns = view().turns
        assertEquals(2, turns.size)
        assertTrue(turns.all { it.effects.single().result == Result.UNCONFIRMED })
    }

    @Test fun callerCannotSubstituteRolePreviewOrStaleSource() {
        choose("before")
        assertNull(CharacterCausalTrace.shadowTurn(role, "other", cause, emptySet()))
        assertNull(CharacterCausalTrace.shadowTurn("other", "other", cause, emptySet()))
        assertNull(CharacterCausalTrace.shadowTurn(role, role, cause.copy(content = "改写"), emptySet()))
        assertNull(CharacterCausalTrace.shadowTurn(role, role, cause, setOf(cause.id)))
        val changed = fact(cause.id, "不需要歌了", at)
        assertNull(CharacterCausalTrace.shadowTurn(role, role, cause, emptySet()))
        cause = changed
        assertTrue(view().turns.isEmpty())
        choose("after")
        assertEquals("after", view().turns.single().id)
        SharedExperienceTimeline.deleteEvent(cause.id)
        assertNull(CharacterCausalTrace.shadowTurn(role, role, cause, emptySet()))
    }

    @Test fun aRealChatDeliveryFromAPhoneStimulusIsNotProofOfListeningOrComfort() {
        choose("song")
        val room = MigratedDomainStores.chat.ensureConversation(role, "合成角色")
        val saved = MigratedDomainStores.chat.appendCharacterMessage(room.id, "一张合成的点播卡片", role)
        SharedExperienceTimeline.recordChatMessage(role, room.id, saved, triggerExtraction = false)
        val actual = receipt("song", tool = "sing_song", whenAt = saved.createdAt, fill = {
            put("sentToChat", true).put("conversationId", room.id)
            put("deliveredMessageIds", JSONArray().put(saved.id)).put("playbackStarted", false)
        })
        CommitmentTaskStore.save(task().copy(attemptCount = 1))
        val frame = view()
        assertEquals(Result.SENT, frame.turns.single().effects.single().result)
        assertEquals(Progress.ATTEMPTED, frame.duties.single().progress)
        CommitmentTaskStore.save(task().copy(status = CommitmentTaskStatus.Completed, verificationMode = "delivery",
            completionEvidenceIds = listOf(actual.id), lastVerificationReason = "已经有一条可验证的私聊投递回执"))
        assertEquals(Progress.VERIFIED_DELIVERY, view().duties.single().progress)
        assertEquals(Progress.UNVERIFIED, view(saved.id).duties.single().progress)
        assertEquals(Result.EXECUTED, only(saved.id))
        assertEquals(Result.SENT, only())
        SharedExperienceTimeline.deleteEvent(saved.id)
        assertEquals(Result.EXECUTED, only())
    }

    private fun task() = CommitmentTask(id = "$role-duty", characterId = role,
        sourceEventIds = listOf(cause.id), goal = "让对方放松", verificationMode = "subjective_report",
        status = CommitmentTaskStatus.Scheduled, createdAt = at, dueAt = at.plusSeconds(2))

    @Test fun promisedAttemptedAndVerifiedAreSeparateAndVerificationCanBeWithdrawn() {
        val t = task()
        CommitmentTaskStore.save(t)
        assertEquals(Progress.PROMISED, view().duties.single().progress)
        CommitmentTaskStore.save(t.copy(attemptCount = 1, status = CommitmentTaskStatus.WaitingForFeedback))
        val evidence = fact("$role-follow-up", "现在放松多了", at.plusSeconds(4))
        assertEquals(Progress.ATTEMPTED, view().duties.single().progress)
        CommitmentTaskStore.save(t.copy(status = CommitmentTaskStatus.Completed, attemptCount = 1,
            completionEvidenceIds = listOf(evidence.id), lastVerificationReason = "本人在后来主动确认了自己的体验"))
        assertEquals(Progress.VERIFIED_OUTCOME, view().duties.single().progress)
        assertEquals(Progress.UNVERIFIED, view(evidence.id).duties.single().progress)
        // Temporarily missing in this view: never change the authoritative task.
        assertEquals(CommitmentTaskStatus.Completed, CommitmentTaskStore.tasks.value.single { it.id == t.id }.status)
        assertEquals(Progress.VERIFIED_OUTCOME, view().duties.single().progress)
        // Real edit: existing invalidateCompletionEvidence reopens the duty, not this reader.
        fact(evidence.id, "刚才说的不对", evidence.occurredAt)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback,
            CommitmentTaskStore.tasks.value.single { it.id == t.id }.status)
        assertEquals(Progress.ATTEMPTED, view().duties.single().progress)
    }

    @Test fun successfulToolDoesNotProveDeliveryAndHiddenSourcesNeverRevealTheDuty() {
        choose("no-chat")
        val recorded = receipt("no-chat")
        val t = task().copy(status = CommitmentTaskStatus.Completed, verificationMode = "delivery",
            completionEvidenceIds = listOf(recorded.id), lastVerificationReason = "总结说已送达但只有普通工具的回执")
        CommitmentTaskStore.save(t)
        assertEquals(Result.EXECUTED, only())
        assertEquals(Progress.UNVERIFIED, view().duties.single().progress)
        val other = fact("$role-context", "只供本轮参考", at.plusMillis(5))
        CommitmentTaskStore.save(t.copy(sourceEventIds = listOf(cause.id, other.id)))
        assertTrue(view(other.id).duties.isEmpty())
        assertEquals(1, view().duties.size)
    }

    @Test fun matchingBareGroupIdIsHiddenBeforeReadingPrivateDecisions() {
        val bare = "$role-group-message"
        val id = "$bare:group:$role"
        SharedExperienceTimeline.record(id, role, "群聊·合成", "合成", "合成发言", at, triggerExtraction = false,
            sessionId = "sandbox", source = "message", evidenceKind = EventEvidenceKind.CharacterStatement)
        val event = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
        assertNull(CharacterCausalTrace.shadowTurn(role, role, event, setOf(bare)))
    }

    @Test fun yesterdayDoesNotAttemptTodayAndReplayIsReadOnly() {
        val t = task().copy(repeat = "daily", dailyAttempts = listOf(
            DailyCommitmentAttempt(at.minusSeconds(86400), "Completed", "昨天", 3)))
        CommitmentTaskStore.save(t)
        choose("walk", report = true)
        val oldTasks = CommitmentTaskStore.tasks.value
        val oldTimeline = SharedExperienceTimeline.revisions.value
        val oldMind = CharacterInnerLifeStore.revisionFor(role)
        val frame = view()
        assertEquals(t.dueAt, frame.duties.single().occurrence.dueAt)
        assertEquals(Progress.PROMISED, frame.duties.single().progress)
        assertEquals(Result.UNCONFIRMED, only())
        assertEquals(frame, view())
        assertSame(oldTasks, CommitmentTaskStore.tasks.value)
        assertEquals(oldMind, CharacterInnerLifeStore.revisionFor(role))
        assertEquals(oldTimeline, SharedExperienceTimeline.revisions.value)
    }
}
