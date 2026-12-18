package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.retractCharacterMessage
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.core.LexiconSection
import com.jiacimu.lulu.core.PromiseKind
import com.jiacimu.lulu.system.LuluAlarmSystem
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentSemanticPersistenceTest {
    private lateinit var context: Context
    private lateinit var role: String
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before fun before() {
        MemoryTestEnvironment.release()
        context = RuntimeEnvironment.getApplication()
        // Config.NONE skips AndroidX startup. A newly accepted ongoing task
        // schedules its next plan even when this suite is run on its own.
        try {
            androidx.work.WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        }
        CommitmentTaskStore.snapshot().forEach { CommitmentTaskStore.remove(it.id) }
        resetTaskPreferences()
        context.getSharedPreferences("lulu_commitment_tasks", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lulu_semantic_commitment_turns", Context.MODE_PRIVATE).edit().clear().commit()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        LuluAiServices.initialize(context)
        CommitmentTaskStore.initialize(context)
        LuluAlarmSystem.initialize(context)
        role = MigratedDomainStores.characters.create("语义约定回归角色", "说话直接").characterId
    }

    private fun setProactiveCalls(enabled: Boolean) {
        val character = MigratedDomainStores.characters.get(role)
        MigratedDomainStores.characters.update(character.copy(
            contactPolicy = character.contactPolicy.copy(proactiveCallsEnabled = enabled)))
    }

    @After fun after() {
        CommitmentTaskStore.snapshot().forEach { CommitmentTaskStore.remove(it.id) }
        resetTaskPreferences()
        MemoryTestEnvironment.release()
    }

    private fun dueWake(secondsAgo: Long = 120, standing: Boolean = false): CommitmentTask {
        val now = Instant.now()
        return CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "叫醒并确认起床", completionCondition = "用户明确确认自己已起床",
            deliveryAction = "start_call", status = CommitmentTaskStatus.WaitingForFeedback,
            createdAt = now.minusSeconds(secondsAgo + 120), attemptCount = 1,
            dueAt = if (standing) null else now.minusSeconds(secondsAgo),
            promiseKind = if (standing) "long_term_supervision" else "responsibility",
        ))
    }

    @Test fun cancellationRequiresAnOriginalAndRetainsTheCharactersOwnReasonAfterReload() = runBlocking {
        val task = dueWake()
        val view = CommitmentProofView(listOf(task), emptyList())
        val change = JSONObject().put("action", "cancel").put("targetTaskId", task.id)
        val changes = JSONArray().put(change)
        change.put("cancelBy", "user").put("evidenceQuote", "停止")
        val failure = CommitmentDecisionRuntime.apply(context, role, "no-proof", emptyList(), changes, view)
        assertTrue(failure.contains("未落成"))
        assertEquals(task, CommitmentTaskStore.active(role).single())
        change.put("cancelBy", "character").remove("evidenceQuote")
        fun background() = CommitmentDecisionProtocol.backgroundOutcomeChanges(changes, listOf(task))
        assertEquals(0, background().length())
        change.put("verificationReason", "原活动已经取消，叫醒不再有必要")
        assertEquals(1, background().length())
        CommitmentDecisionRuntime.apply(context, role, "own", emptyList(), background(), view)
        resetTaskPreferences()
        CommitmentTaskStore.initialize(context)
        val saved = CommitmentTaskStore.snapshot(role).single()
        assertEquals(CommitmentTaskStatus.Cancelled, saved.status)
        assertEquals(CommitmentCancellation.Origin.Character, saved.cancellation?.origin)
        assertEquals("own", saved.cancellation?.turnId)
        assertEquals(task.id, saved.id)
        assertTrue(saved.readableLastResult().contains("原活动已经取消"))
        assertFalse(saved.readableLastResult().contains("用户取消"))
        assertTrue(saved.completionEvidenceIds.isEmpty())
    }

    private fun heardWake(): LuluChatMessage {
        MigratedDomainStores.initialize(context)
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成来电")
        return chat.appendVoiceMessage(room.id, "voice-wake-test-user-1", "这一趟我已经起来了。", false)
    }

    private fun completeWake(task: CommitmentTask, heard: LuluChatMessage) = JSONArray().put(JSONObject()
        .put("action", "complete").put("targetTaskId", task.id).put("dueAt", task.dueAt?.toString().orEmpty())
        .put("completionEvidenceIds", JSONArray().put(heard.id))
        .put("verificationReason", "用户已明确确认本次已经起床，不代表来电已播完"))

    private suspend fun wakeTurn(
        evidence: LuluChatMessage?, changes: JSONArray = JSONArray(), privateChat: Boolean = false,
        onRequest: () -> Unit = {},
    ) {
        com.jiacimu.lulu.system.LuluDeviceToolBridge.initialize(context)
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                onRequest()
                val content = JSONObject().put("action", "reply").put("text", "知道了。")
                    .put("mediaUnderstanding", JSONObject().put("wake", "confirmed").put("reason", "对方在本轮确认已经起床"))
                    .put("commitmentChanges", changes)
                return MockResponse().setHeader("Content-Type", "application/json")
                    .setBody(JSONObject().put("choices", JSONArray().put(JSONObject()
                        .put("message", JSONObject().put("content", content.toString()))
                        .put("finish_reason", "stop"))).toString())
            }
        }
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null, "test",
                server.url("/").toString(), "test-only")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            com.jiacimu.lulu.system.LuluDeviceToolBridge.respond(role, "", evidence?.content ?: "来电开场", "test",
                archiveId = archive.id, sceneContext = if (privateChat) "正在和用户进行文字聊天。" else "正在电话中",
                phoneCallId = if (privateChat) "" else "wake-test",
                phoneOpening = evidence == null, userEvidenceIds = listOfNotNull(evidence?.id)).getOrThrow()
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun phoneWakeDoesNotGuessAmongOverlappingDuties() = runBlocking {
        val first = dueWake(150)
        val second = dueWake()
        val ongoing = dueWake(standing = true)
        wakeTurn(heardWake())
        assertEquals(listOf(first, second, ongoing), CommitmentTaskStore.snapshot(role))
    }

    @Test(timeout = 60_000) fun phoneWakeRecordsTheActualUserSourceAndReopensOnCorrection() = runBlocking {
        val task = dueWake()
        val heard = heardWake()
        wakeTurn(heard, completeWake(task, heard))
        val completed = CommitmentTaskStore.snapshot(role).single()
        assertEquals(CommitmentTaskStatus.Completed, completed.status)
        assertEquals(listOf(heard.id), completed.completionEvidenceIds)
        MigratedDomainStores.chat.editMessage(heard.id, "刚刚那句识别错了。")
        val waiting = CommitmentTaskStore.snapshot(role).single()
        assertEquals(task.id, waiting.id)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, waiting.status)
        assertTrue(waiting.completionEvidenceIds.isEmpty())
    }

    @Test(timeout = 60_000) fun phoneWakeCannotApplyToACorrectedUtterance() = runBlocking {
        val task = dueWake()
        val heard = heardWake()
        wakeTurn(heard, completeWake(task, heard)) { MigratedDomainStores.chat.editMessage(heard.id, "刚刚那句识别错了。") }
        assertEquals(task, CommitmentTaskStore.snapshot(role).single())
    }

    @Test(timeout = 60_000) fun phoneWakeOrdinaryCallDoesNotClaimEvenOneUnboundDuty() = runBlocking {
        val task = dueWake()
        wakeTurn(heardWake())
        assertEquals(task, CommitmentTaskStore.snapshot(role).single())
    }

    @Test(timeout = 60_000) fun phoneWakeExplicitChoiceDoesNotCompleteOtherDutiesOrLoseTheOriginalOnDelete() = runBlocking {
        val older = dueWake(160)
        val selected = dueWake()
        val standing = dueWake(standing = true)
        val heard = heardWake()
        wakeTurn(heard, completeWake(selected, heard))
        val rows = CommitmentTaskStore.snapshot(role)
        assertEquals(older, rows.first())
        assertEquals(standing, rows.last())
        val done = rows.single { it.id == selected.id }
        assertEquals(CommitmentTaskStatus.Completed, done.status)
        assertEquals(listOf(heard.id), done.completionEvidenceIds)
        assertEquals(selected.sourceEventIds, done.sourceEventIds)
        assertTrue(MigratedDomainStores.chat.deleteMessage(heard.id))
        val reopened = CommitmentTaskStore.snapshot(role).single { it.id == selected.id }
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, reopened.status)
        assertEquals(selected.dueAt, reopened.dueAt)
        assertNull(reopened.linkedAlarmId)
    }

    @Test(timeout = 60_000) fun phoneWakeExplicitSingleReportDoesNotRetireTheStandingDuty() = runBlocking {
        MigratedDomainStores.initialize(context)
        val room = MigratedDomainStores.chat.ensureConversation(role, "合成监督")
        val request = MigratedDomainStores.chat.sendUserMessage(room.id, "今后请一直负责早上叫醒我。")
        CommitmentDecisionRuntime.apply(context, role, "standing:$role", listOf(request.id),
            JSONArray("""[{"action":"create","goal":"持续协助起床","promiseKind":"long_term_supervision",
                "dueAt":"","repeat":"once","needsClarification":false,
                "completionCondition":"每次核实起床情况后继续负责今后的叫醒"}]"""))
        val standing = CommitmentTaskStore.active(role).single()
        assertEquals("long_term_supervision", standing.promiseKind)
        assertNull(standing.dueAt)
        val heard = heardWake()
        val selected = completeWake(standing, heard)
        wakeTurn(heard, selected)
        assertEquals(standing, CommitmentTaskStore.snapshot(role).single())
        val report = SharedExperienceTimeline.eventsByIds(role, listOf(heard.id))
        val args = selected.getJSONObject(0).put("taskId", standing.id)
        suspend fun verify(task: CommitmentTask) = JSONObject(ToolRouter.execute(context, role,
            "verify_commitment", args, proofView = CommitmentProofView(listOf(task), report)))
        assertFalse(verify(standing).getBoolean("success"))
        // The pre-kind storage format still has a typed promise entry.
        val legacy = CommitmentTaskStore.save(standing.copy(promiseKind = ""))
        assertFalse(verify(legacy).getBoolean("success"))
        assertEquals(legacy, CommitmentTaskStore.snapshot(role).single())
        val stop = MigratedDomainStores.chat.sendUserMessage(room.id, "以后不需要叫我起床了。")
        CommitmentDecisionRuntime.apply(context, role, "stop:$role", listOf(stop.id),
            JSONArray().put(JSONObject().put("action", "cancel").put("targetTaskId", standing.id)
                .put("verificationReason", "用户已明确撤销整项叫醒约定")))
        assertEquals(CommitmentTaskStatus.Cancelled, CommitmentTaskStore.snapshot(role).single().status)
    }

    @Test(timeout = 60_000) fun phoneWakePrivateMessageCanVerifyLateAndCannotProvePlayback() = runBlocking {
        MigratedDomainStores.initialize(context)
        val task = dueWake(2 * 86_400L)
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成私聊")
        val heard = chat.sendUserMessage(room.id, "现在已经起床了。")
        wakeTurn(heard, completeWake(task, heard), privateChat = true)
        val saved = CommitmentTaskStore.snapshot(role).single()
        assertEquals(CommitmentTaskStatus.Completed, saved.status)
        assertEquals(task.dueAt, saved.dueAt)
        assertEquals(listOf(heard.id), saved.completionEvidenceIds)
        assertEquals(task.wakeAttemptHistory, saved.wakeAttemptHistory)
    }

    @Test(timeout = 60_000) fun phoneWakeStaleProposalCannotCloseAnEditedTaskWithTheSameIdAndClock() = runBlocking {
        val task = dueWake()
        val heard = heardWake()
        var revised: CommitmentTask? = null
        wakeTurn(heard, completeWake(task, heard)) {
            revised = CommitmentTaskStore.save(task.copy(completionCondition = "这次本人确认已经出门"))
        }
        assertEquals(task.revision, checkNotNull(revised).revision)
        assertEquals(revised, CommitmentTaskStore.snapshot(role).single())
    }

    private fun projections(task: CommitmentTask, view: CommitmentProofView): List<String> = listOf(
        CommitmentDecisionProtocol.context(listOf(task), Instant.now(), zone, proofView = view),
        CommitmentOutcomeVerification.sharedCandidateContext(listOf(task), view),
    )

    @Test fun onlyTheActualWorkshopSendCanCompleteDeliveryNotDraftOrDirectoryReads() = runBlocking {
        MigratedDomainStores.initialize(context)
        UserInteractionPresenceStore.initialize(context)
        CompanionPresenceStore.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterLifeStore.initialize(context)
        val room = MigratedDomainStores.chat.ensureConversation(role, "作品交付回归")
        val promise = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "把作品卡片发给我", completionCondition = "卡片已送到私聊",
            promiseKind = "promise", verificationMode = "delivery", createdAt = Instant.now().minusSeconds(90),
            status = CommitmentTaskStatus.WaitingForFeedback))
        fun current() = CommitmentTaskStore.snapshot(role).single { it.id == promise.id }
        suspend fun work(id: String, args: JSONObject): SharedTimelineEvent {
            val receipt = JSONObject(ToolRouter.execute(context, role, "self_workshop", args, requestId = id))
            assertTrue(receipt.toString(), receipt.getBoolean("success"))
            return SharedExperienceTimeline.eventsByIds(role, listOf(receipt.getString("evidenceId"))).single()
        }
        fun result(e: SharedTimelineEvent) = JSONObject(JSONObject(e.content).getString("result"))
        val draft = work("draft", JSONObject().put("op", "work_create").put("title", "信")
            .put("text", "一份测试作品。").put("publish", false))
        val draftView = CommitmentProofView(listOf(promise), listOf(draft))
        assertEquals("not_delivered", result(draft).getString("deliveryStatus"))
        projections(promise, draftView).forEach { assertFalse(it.contains(draft.id)) }
        assertFalse(CommitmentOutcomeVerification.settle(promise, listOf(draft.id),
            "错误声称保存草稿就完成了交付", draftView).accepted)
        assertTrue(current().status.isActive())
        assertTrue(MigratedDomainStores.chat.messages(room.id).value.isEmpty())

        val publish = JSONObject().put("op", "work_publish").put("id", result(draft).getString("id"))
            .put("expectedVersion", result(draft).getInt("version"))
        val sent = work("send", publish)
        val repeated = work("repeat", publish)
        val read = work("read", JSONObject().put("op", "work_read").put("id", publish.getString("id")))
        val card = MigratedDomainStores.chat.messages(room.id).value.single()
        assertEquals(card.id, result(sent).getJSONArray("deliveredMessageIds").getString(0))
        val events = listOf(draft, sent, repeated, read)
        val task = current()
        for (invalid in listOf(result(sent).put("deliveryStatus", "not_delivered"),
            result(sent).put("publishedVersion", result(sent).getInt("version") + 1),
            result(sent).put("id", "another-work"), result(sent).put("deliveredMessageIds", JSONArray()))) {
            val row = sent.copy(content = JSONObject(sent.content).put("result", invalid.toString()).toString())
            assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task, row))
        }
        for (blocked in listOf(setOf(card.id), setOf(sent.id))) {
            val hidden = CommitmentProofView(listOf(task), events, blocked)
            projections(task, hidden).forEach { assertFalse(it.contains(sent.id)) }
        }
        val visible = CommitmentProofView(listOf(task), events)
        projections(task, visible).forEach { text ->
            assertTrue(text.contains(sent.id))
            for (excluded in listOf(draft, repeated, read)) assertFalse(text.contains(excluded.id))
        }
        for (e in listOf(draft, repeated, read)) assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task, e))
        for (other in listOf(task.copy(goal = "她喜欢这封信", verificationMode = "subjective_report"),
            task.copy(goal = "她已经入睡", verificationMode = "outcome"))) {
            assertFalse(CommitmentOutcomeVerification.evaluate(other, listOf(sent.id),
                "误把投递成功当成实际效果", listOf(sent)).accepted)
        }
        assertTrue(CommitmentOutcomeVerification.settle(task, listOf(sent.id),
            "本次真实私聊卡片已经入库送达", visible).accepted)
        assertEquals(CommitmentTaskStatus.Completed, current().status)
        assertEquals(listOf(sent.id), current().completionEvidenceIds)
    }

    @Test fun withdrawnProxySpeechNeverReentersDutyPromptsAndScopedHidingExpires() {
        MigratedDomainStores.initialize(context)
        val chat = MigratedDomainStores.chat
        val peer = MigratedDomainStores.characters.create("群内同伴").characterId
        val outsider = MigratedDomainStores.characters.create("群外角色").characterId
        val group = chat.createGroupConversation("责任可见范围", listOf(role, peer))
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "确认昨天的进展", verificationMode = "outcome",
            status = CommitmentTaskStatus.WaitingForFeedback, createdAt = Instant.now().minusSeconds(100_000)))
        fun post(text: String, proxy: Boolean) = chat.appendCharacterMessage(group.id, text,
            authorCharacterId = peer, onBehalfByOwner = proxy)
        val kept = post("榛果仍在", true)
        val removed = post("薄荷要撤回", true)
        val ordinary = post("普通发言也撤回", false)
        val ids = listOf(kept, removed, ordinary).map { it.id + ":group:" + role }
        val initial = SharedExperienceTimeline.eventsByIds(role, ids)
        assertEquals(3, initial.size)
        assertTrue(SharedExperienceTimeline.eventsByIds(outsider, ids).isEmpty())
        val before = CommitmentProofView(listOf(task), initial)
        projections(task, before).forEach { text ->
            assertTrue(text.contains(kept.content))
            assertTrue(text.contains(removed.content))
        }
        val scoped = CommitmentProofView(listOf(task), initial, setOf(ids[1]))
        projections(task, scoped).forEach { text ->
            assertTrue(text.contains(kept.content))
            assertFalse(text.contains(removed.content))
        }
        assertFalse(CommitmentOutcomeVerification.settle(task, listOf(ids[1]),
            "本轮不应使用已经隐藏的记录", scoped).accepted)
        assertTrue(CommitmentOutcomeVerification.candidateContext(task, initial).contains(removed.content))
        assertTrue(chat.retractCharacterMessage(ordinary.id, "群内同伴"))
        assertTrue(chat.retractCharacterMessage(removed.id, "群内同伴"))
        assertEquals(initial, SharedExperienceTimeline.eventsByIds(role, ids))
        val after = CommitmentProofView(listOf(task), initial)
        assertEquals(listOf(ids[0]), after.candidates.map { it.id })
        val prompts = projections(task, after) + CommitmentDecisionProtocol.context(listOf(task), Instant.now(), zone)
        prompts.forEach { text ->
            assertTrue(text.contains(kept.content))
            assertFalse(text.contains(removed.content) || text.contains(ordinary.content) ||
                text.contains(ids[1]) || text.contains(ids[2]))
        }
        assertFalse(CommitmentOutcomeVerification.settle(task, listOf(ids[1]),
            "决策之后已撤回，不得凭旧快照结案", before).accepted)
        assertTrue(CommitmentTaskStore.active(role).any { it.id == task.id })
    }

    @Test fun phoneWakeVerifyToolHonorsScopeRevisionAndExplicitOccurrence() = runBlocking {
        val task = dueWake()
        val heard = heardWake()
        val source = SharedExperienceTimeline.eventsByIds(role, listOf(heard.id))
        val view = CommitmentProofView(listOf(task), source)
        val args = completeWake(task, heard).getJSONObject(0).put("taskId", task.id)
        suspend fun verify(input: JSONObject, snapshot: CommitmentProofView) = JSONObject(
            ToolRouter.execute(context, role, "verify_commitment", input, proofView = snapshot))
        val wrongDate = JSONObject(args.toString()).put("dueAt", task.dueAt!!.minusSeconds(86_400).toString())
        assertFalse(verify(wrongDate, view).getBoolean("success"))
        assertFalse(verify(args, CommitmentProofView(listOf(task), source, setOf(heard.id))).getBoolean("success"))
        assertTrue(MigratedDomainStores.chat.editMessage(heard.id, "我已经起来了，在门口。"))
        assertFalse(verify(args, view).getBoolean("success"))
        assertEquals(task, CommitmentTaskStore.snapshot(role).single())
        val fresh = SharedExperienceTimeline.eventsByIds(role, listOf(heard.id))
        assertNotEquals(source.single().revision, fresh.single().revision)
        val accepted = verify(args, CommitmentProofView(listOf(task), fresh))
        assertTrue(accepted.toString(), accepted.getBoolean("success"))
        assertEquals(listOf(heard.id), CommitmentTaskStore.snapshot(role).single().completionEvidenceIds)
    }

    @Test fun phoneWakeSameTaskNewOccurrenceDoesNotInheritDecisionOrMissingFeedback() = runBlocking {
        val old = dueWake(86_410L)
        val heard = heardWake()
        val source = SharedExperienceTimeline.eventsByIds(role, listOf(heard.id))
        val next = CommitmentTaskStore.save(old.copy(dueAt = Instant.now().minusSeconds(1)))
        val proposal = CommitmentTaskDraft(action = "complete", goal = old.goal, targetTaskId = old.id,
            verificationReason = "本人只核实了原版约定，不代表新轮次", completionEvidenceIds = listOf(heard.id))
        suspend fun settle(view: CommitmentProofView) = applyCommitmentTaskDrafts(
            role, "original", listOf(heard.id), listOf(proposal), view).single()
        assertNull(settle(CommitmentProofView(listOf(old), source)).appliedTaskId)
        assertNull(settle(CommitmentProofView(listOf(next), emptyList())).appliedTaskId)
        assertEquals(next, CommitmentTaskStore.snapshot(role).single())
    }

    @Test fun phoneWakeCannotUseAnObservationOrAnotherOccurrence() = runBlocking {
        val first = dueWake()
        val cue = "not-an-utterance"
        SharedExperienceTimeline.record(cue, role, "来电", "系统", "已响铃", source = "call",
            evidenceKind = EventEvidenceKind.Observation, triggerExtraction = false)
        fun complete(task: CommitmentTask, id: String) = CommitmentTaskDraft(
            action = "complete", goal = task.goal, targetTaskId = task.id, dueAt = task.dueAt,
            verificationReason = "本人判断用户已经明确表达起床", completionEvidenceIds = listOf(id))
        suspend fun apply(draft: CommitmentTaskDraft) = applyCommitmentTaskDrafts(
            role, "wake-test", emptyList(), listOf(draft)).single()
        assertNull(apply(complete(first, cue)).appliedTaskId)
        val heard = heardWake()
        assertNull(apply(complete(first, heard.id).copy(dueAt = first.dueAt!!.minusSeconds(86_400))).appliedTaskId)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, CommitmentTaskStore.snapshot(role).single().status)
    }

    @Test fun roleOwnDeliveredFollowUpSurvivesWithoutAClockAndDoesNotDuplicate() = runBlocking {
        MigratedDomainStores.initialize(context)
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "后续交付验收")
        val first = MigratedDomainStores.chat.appendCharacterMessage(
            conversation.id, "明天等你醒了我再给你补一份。", role)
        val second = MigratedDomainStores.chat.appendCharacterMessage(
            conversation.id, "等你醒了，答应补的那份我还记得。", role)
        val other = MigratedDomainStores.characters.create("别的角色").characterId
        val wrongRole = MigratedDomainStores.chat.appendCharacterMessage(
            conversation.id, "这不是本人说的。", other)
        val changes = JSONArray("""[{
            "action":"create","selfAuthored":true,"goal":"用户明天醒来后补送一份新作品",
            "promiseKind":"promise","repeat":"once","deliveryAction":"send_private_message",
            "completionCondition":"真实发送该新作品的站内交付回执","dueAt":"",
            "needsClarification":false,"verificationMode":"delivery"
        }]""")

        assertNull(CommitmentDecisionRuntime.applyDeliveredPrivatePromises(context, role,
            listOf(DeliveredRoleMessageRef(conversation.id, "not-a-delivered-message")), changes))
        assertNull(CommitmentDecisionRuntime.applyDeliveredPrivatePromises(context, role,
            listOf(DeliveredRoleMessageRef(conversation.id, wrongRole.id)), changes))
        assertTrue(CommitmentTaskStore.active(role).isEmpty())

        val delivery = listOf(DeliveredRoleMessageRef(conversation.id, first.id))
        assertNotNull(CommitmentDecisionRuntime.applyDeliveredPrivatePromises(context, role, delivery, changes))
        val pending = CommitmentTaskStore.snapshot(role).single()
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, pending.status)
        assertTrue(pending.needsUndatedActionReview())
        assertEquals(listOf(first.id), pending.sourceEventIds)
        assertNull(pending.dueAt)
        assertNull(pending.linkedAlarmId)

        CommitmentDecisionRuntime.applyDeliveredPrivatePromises(context, role, delivery, changes)
        CommitmentDecisionRuntime.applyDeliveredPrivatePromises(context, role,
            listOf(DeliveredRoleMessageRef(conversation.id, second.id)), changes)
        assertEquals(pending.id, CommitmentTaskStore.snapshot(role).single().id)
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, CommitmentTaskStore.snapshot(role).single().status)
        assertTrue(CommitmentTaskStore.snapshot(other).isEmpty())
    }

    @Test fun commitmentExtractionUsesBackgroundModelAndNeverPaysForChatArchive() = runBlocking {
        val chat = MockWebServer()
        val globalDefault = MockWebServer()
        val memoryExtraction = MockWebServer()
        globalDefault.enqueue(response("[]"))
        memoryExtraction.enqueue(response("[]"))
        chat.start(); globalDefault.start(); memoryExtraction.start()
        val advanced = context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
        try {
            val library = LuluAiServices.connectionStore
            val defaultConfig = library.saveConfiguration(null, "cheap-global-default",
                globalDefault.url("/").toString(), "default-test-key")
            val defaultArchive = library.addArchive(defaultConfig.id, "default-cheap-model")
            val chatConfig = library.saveConfiguration(null, "expensive-chat",
                chat.url("/").toString(), "chat-test-key")
            val chatArchive = library.addArchive(chatConfig.id, "expensive-chat-model")
            library.selectArchive(chatArchive.id, ModelUsage.Chat)
            library.selectArchive(defaultArchive.id)

            advanced.edit()
                .putString("memory_extract_url", memoryExtraction.url("/").toString())
                .putString("memory_extract_key", "memory-test-key")
                .putString("memory_extract_model", "memory-cheap-model")
                .commit()
            MemoryModelRuntime.initialize(context)
            assertTrue(extractCommitmentTaskDrafts(role, "你会记住这件事吗？",
                "会，我会记着。", emptyList()).isEmpty())
            val cheapRequest = memoryExtraction.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(cheapRequest.contains("用户本轮"))
            assertTrue(cheapRequest.contains("角色本轮完整回复"))
            assertTrue(cheapRequest.contains("memory-cheap-model"))
            assertEquals(0, chat.requestCount)
            assertEquals(0, globalDefault.requestCount)

            // No separate memory model configured: use the global active archive,
            // never the expensive per-chat selection.
            advanced.edit().remove("memory_extract_url").remove("memory_extract_key")
                .remove("memory_extract_model").commit()
            assertTrue(extractCommitmentTaskDrafts(role, "今天有新约定吗？",
                "没有。", emptyList()).isEmpty())
            val defaultRequest = globalDefault.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(defaultRequest.contains("default-cheap-model"))
            assertEquals(0, chat.requestCount)
            assertEquals(1, memoryExtraction.requestCount)
            assertEquals(1, globalDefault.requestCount)
        } finally {
            advanced.edit().remove("memory_extract_url").remove("memory_extract_key")
                .remove("memory_extract_model").commit()
            chat.shutdown(); globalDefault.shutdown(); memoryExtraction.shutdown()
        }
    }

    @Test fun modelInterpretsMidnightAndCorrectionWithoutCalendarOrKeywordShortcuts() = runBlocking {
        val server = MockWebServer()
        server.enqueue(response("""[{"action":"create","goal":"10月16日09:00 叫醒用户","dueAt":"2026-10-16T01:00:00Z","timezone":"Asia/Shanghai"}]"""))
        server.enqueue(response("""[{"action":"reschedule","targetTaskId":"old-wake","goal":"10月16日09:00 叫醒用户","dueAt":"2026-10-16T01:00:00Z","timezone":"Asia/Shanghai"}]"""))
        server.start()
        try {
            configure(server)
            val now = Instant.parse("2026-10-15T16:10:00Z")
            val drafts = extractCommitmentTaskDrafts(role, "明天9点叫我起床", "好", emptyList(),
                recentContext = "用户：我现在准备睡了", now = now, zone = zone)
            assertEquals(Instant.parse("2026-10-16T01:00:00Z"), drafts.single().dueAt)
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(request.contains("2026-10-16T00:10"))
            assertTrue(request.contains("我现在准备睡了"))
            val old = CommitmentTask(id = "old-wake", characterId = role, goal = "17号叫醒",
                dueAt = Instant.parse("2026-10-17T01:00:00Z"))
            val corrected = extractCommitmentTaskDrafts(role, "不是17号呀，是16号呀", "对对对", listOf(old), now = now, zone = zone)
            assertEquals("old-wake", corrected.single().targetTaskId)
            assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8().contains("不是17号呀"))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun rejectedCompletionKeepsExistingAlarmAndReportsNoAppliedChange() = runBlocking {
        val due = Instant.now().plusSeconds(90 * 60)
        val task = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "叫醒主人并确认她醒来了",
            dueAt = due, timezone = zone.id, status = CommitmentTaskStatus.Scheduled,
            deliveryAction = "alarm_only", completionCondition = "主人确实醒来",
            verificationMode = "outcome",
        ))
        val alarm = LuluAlarmSystem.create(role, "测试角色", due, task.goal,
            commitmentTaskId = task.id).getOrThrow()
        CommitmentTaskStore.update(task.id) { it.copy(linkedAlarmId = alarm.id) }
        val receiptId = "action-only-" + task.id
        SharedExperienceTimeline.record(
            eventId = receiptId, characterId = role, channel = "实际工具执行",
            speaker = "执行器",
            content = """{"status":"succeeded","result":"{\"success\":true}","tool":"create_alarm"}""",
            source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult,
            triggerExtraction = false,
        )
        val outcome = applyCommitmentTaskDrafts(
            role, "rejected-completion-" + task.id, listOf("user-request"),
            listOf(CommitmentTaskDraft(
                action = "complete", goal = task.goal, targetTaskId = task.id,
                completionEvidenceIds = listOf(receiptId),
                verificationReason = "闹钟确实创建成功但还不能证明主人已经醒来了",
            )),
        ).single()
        assertNull("Rejected completion must not be reported as an applied change",
            outcome.appliedTaskId)
        val retained = CommitmentTaskStore.snapshot(role).single { it.id == task.id }
        assertEquals(CommitmentTaskStatus.Scheduled, retained.status)
        assertEquals(alarm.id, retained.linkedAlarmId)
        assertEquals(listOf(alarm.id),
            LuluAlarmSystem.list().filter { it.commitmentTaskId == task.id }.map { it.id })
        assertTrue(retained.lastVerificationReason.contains("可靠证据"))
    }


    @Test fun interruptedWakeCanCloseFromRealLaterUserEvidenceWithoutTouchingFutureDuty() = runBlocking {
        val now = Instant.now()
        val due = now.minusSeconds(7 * 3600L)
        val interrupted = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "七点半打电话叫醒主人",
            dueAt = due, createdAt = due.minusSeconds(3600), timezone = zone.id,
            status = CommitmentTaskStatus.Blocked, deliveryAction = "start_call",
            completionCondition = "确认主人已经起床", verificationMode = "outcome",
            attemptCount = 1,
            lastActionResult = "应用上次在任务动作已领取后中断；无法确认附加消息/来电是否完成，为避免重复执行已停止自动重放，等待用户反馈",
        ))
        val tomorrow = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "明早打电话叫醒主人",
            dueAt = now.plusSeconds(18 * 3600L), timezone = zone.id,
            status = CommitmentTaskStatus.Scheduled, deliveryAction = "start_call",
            completionCondition = "确认主人已经起床",
        ))
        val evidenceId = "awake-after-interruption-" + interrupted.id
        SharedExperienceTimeline.record(
            eventId = evidenceId, characterId = role, channel = "私聊",
            speaker = "用户", content = "我早上已经起床了，现在坐着听歌。",
            source = "message", evidenceKind = EventEvidenceKind.UserStatement,
            triggerExtraction = false,
        )
        // A normal role decision can close an old blocked task using existing
        // evidence, without demanding a second confirmation or replaying a call.
        val outcome = applyCommitmentTaskDrafts(
            role, "verify-after-interruption-" + interrupted.id, emptyList(),
            listOf(CommitmentTaskDraft(
                action = "complete", goal = interrupted.goal, targetTaskId = interrupted.id,
                completionEvidenceIds = listOf(evidenceId),
                verificationReason = "用户明确确认本次早晨已经起床，来电结果仍未知",
            )),
        ).single()
        assertEquals(interrupted.id, outcome.appliedTaskId)
        val completed = CommitmentTaskStore.snapshot(role).single { it.id == interrupted.id }
        assertEquals(CommitmentTaskStatus.Completed, completed.status)
        assertEquals(listOf(evidenceId), completed.completionEvidenceIds)
        assertEquals(due, completed.dueAt)
        assertEquals(1, completed.attemptCount)
        assertNull(completed.nextCheckAt)
        assertNull(completed.linkedAlarmId)
        assertEquals(tomorrow, CommitmentTaskStore.snapshot(role).single { it.id == tomorrow.id })
        assertTrue(LuluAlarmSystem.list().none { it.commitmentTaskId == interrupted.id })
    }

    @Test fun sleepWakeWithoutCallPermissionDoesNotRegisterATextOrLocalAlarm() = runBlocking {
        setProactiveCalls(false)
        val due = Instant.now().plusSeconds(20 * 60L)
        // Even an unvalidated foreground draft must not bypass the audible-wake gate.
        val outcome = applyCommitmentTaskDrafts(role, "nap-without-ring", listOf("nap-user"),
            listOf(CommitmentTaskDraft(
                action = "create", goal = "20分钟后叫醒用户",
                dueAt = due, timezone = zone.id,
                deliveryAction = "send_private_message",
                needsClarification = false,
            ))).single()
        val pending = CommitmentTaskStore.snapshot(role).single { it.id == outcome.appliedTaskId }
        assertEquals(CommitmentTaskStatus.Blocked, pending.status)
        assertEquals("start_call", pending.deliveryAction)
        assertNull(pending.linkedAlarmId)
        assertTrue(pending.lastActionResult.contains("未开启主动来电"))
        assertFalse(LuluAlarmSystem.list().any { it.commitmentTaskId == pending.id })
    }

    @Test fun wakeRescheduleKeepsItsAudibleChannelAndFailedChangeKeepsOldAlarm() = runBlocking {
        setProactiveCalls(true)
        val due = Instant.now().plusSeconds(60 * 60L)
        val old = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "一小时后叫醒用户",
            dueAt = due, timezone = zone.id,
            status = CommitmentTaskStatus.Scheduled,
            deliveryAction = "alarm_only",
        ))
        val firstAlarm = LuluAlarmSystem.create(role, "测试角色", due, old.goal,
            commitmentTaskId = old.id).getOrThrow()
        CommitmentTaskStore.update(old.id) { it.copy(linkedAlarmId = firstAlarm.id) }
        val rejected = applyCommitmentTaskDrafts(role, "nap-unsure", listOf("nap-user"),
            listOf(CommitmentTaskDraft(
                action = "reschedule", targetTaskId = old.id,
                goal = "改到二十分钟后叫醒用户", dueAt = due.minusSeconds(40 * 60L),
                needsClarification = true,
            ))).single()
        assertNull(rejected.appliedTaskId)
        assertEquals(firstAlarm.id, CommitmentTaskStore.snapshot(role).single { it.id == old.id }.linkedAlarmId)
        assertEquals(CommitmentTaskStatus.Scheduled,
            CommitmentTaskStore.snapshot(role).single { it.id == old.id }.status)

        val newDue = due.minusSeconds(30 * 60L)
        val updated = applyCommitmentTaskDrafts(role, "nap-reschedule", listOf("nap-user"),
            listOf(CommitmentTaskDraft(
                action = "reschedule", targetTaskId = old.id,
                goal = "半小时后叫醒用户", dueAt = newDue,
                timezone = zone.id, deliveryAction = "send_private_message",
            ))).single()
        assertEquals(old.id, updated.appliedTaskId)
        val after = CommitmentTaskStore.snapshot(role).single { it.id == old.id }
        assertEquals("start_call", after.deliveryAction)
        assertEquals(newDue, after.dueAt)
        assertEquals(CommitmentTaskStatus.Scheduled, after.status)
        assertNotNull(after.linkedAlarmId)
        assertNotEquals(firstAlarm.id, after.linkedAlarmId)
        assertEquals(listOf(after.linkedAlarmId),
            LuluAlarmSystem.list().filter { it.commitmentTaskId == old.id }.map { it.id })
    }

    @Test fun acceptedTwentyMinuteWakeIsScheduledFromTheModelDraftAfterMainMissedIt() = runBlocking {
        setProactiveCalls(true)
        val due = Instant.now().plusSeconds(20 * 60)
        val evidence = "accepted-wake-user"
        // The full role decision produced a spoken promise but no typed change.
        CommitmentDecisionRuntime.apply(context, role, "chat:empty:$role",
            listOf(evidence), JSONArray())
        assertTrue(CommitmentTaskStore.active(role).isEmpty())

        val model = CommitmentTaskDraft(
            action = "create", goal = "20分钟后叫醒用户",
            dueAt = due, timezone = zone.id,
            deliveryAction = "alarm_only",
        )
        val first = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:$evidence:$role", listOf(evidence), listOf(model))
        assertEquals(1, first.size)
        val task = CommitmentTaskStore.active(role).single()
        assertEquals(due, task.dueAt)
        assertEquals("start_call", task.deliveryAction)
        assertEquals(CommitmentTaskStatus.Scheduled, task.status)
        assertEquals(task.id, LuluAlarmSystem.list().single {
            it.commitmentTaskId == task.id
        }.commitmentTaskId)
        // The same model output must not register another real alarm.
        val repeated = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:$evidence:$role", listOf(evidence), listOf(model))
        assertTrue(repeated.isEmpty())
        assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == task.id })
    }

    @Test fun acceptedWakeRecoveryRemainsIdempotentAfterStoreReloadAndCancellation() = runBlocking {
        setProactiveCalls(true)
        val due = Instant.now().plusSeconds(20 * 60L)
        val source = "wake-recovery-cold-reload"
        val turn = "chat:$source:$role"
        val modelDecision = CommitmentTaskDraft(
            action = "create", goal = "二十分钟后叫醒用户",
            dueAt = due, timezone = zone.id, deliveryAction = "alarm_only",
        )
        val first = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, turn, listOf(source), listOf(modelDecision))
        assertEquals(1, first.size)
        val original = CommitmentTaskStore.active(role).single()
        val alarmId = requireNotNull(original.linkedAlarmId)
        assertEquals(due, LuluAlarmSystem.list().single { it.id == alarmId }.triggerAt)

        // Rebuild the authoritative task store, not just the returned snapshot.
        resetTaskPreferences()
        CommitmentTaskStore.initialize(context)
        LuluAlarmSystem.initialize(context)
        assertEquals(original.id, CommitmentTaskStore.active(role).single().id)
        assertTrue(CommitmentDecisionRuntime.applyModelRecovery(
            context, role, turn, listOf(source), listOf(modelDecision)).isEmpty())
        assertEquals(1, CommitmentTaskStore.snapshot(role).size)
        assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == original.id })

        // A later explicit cancellation must not be undone by replaying the
        // already-handled recovery output, including after another reload.
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成测试")
        val stop = chat.sendUserMessage(room.id, "取消整项叫醒约定")
        val cancel = JSONArray().put(JSONObject().put("action", "cancel")
            .put("targetTaskId", original.id).put("goal", original.goal)
            .put("cancelBy", "user").put("evidenceQuote", "取消整项叫醒约定"))
        CommitmentDecisionRuntime.apply(context, role, "chat:cancel:$role",
            listOf(stop.id), cancel)
        assertEquals(stop.id, CommitmentTaskStore.snapshot(role).single().cancellation?.evidenceId)
        assertTrue(CommitmentTaskStore.active(role).none { it.id == original.id })
        resetTaskPreferences()
        CommitmentTaskStore.initialize(context)
        LuluAlarmSystem.initialize(context)
        assertTrue(CommitmentDecisionRuntime.applyModelRecovery(
            context, role, turn, listOf(source), listOf(modelDecision)).isEmpty())
        assertTrue(CommitmentTaskStore.active(role).none { it.id == original.id })
        assertFalse(LuluAlarmSystem.list().any { it.commitmentTaskId == original.id })
    }

    @Test fun sameUserTurnCanRecoverSeveralIndependentRecurringPromises() = runBlocking {
        setProactiveCalls(true)
        val evidence = "multi-duty-user"
        val turn = "chat:multi-duty:$role"
        val due = Instant.now().plusSeconds(26 * 3600L)
        val morning = CommitmentTaskDraft(action = "create", goal = "每天早上叫我起床",
            dueAt = due, timezone = zone.id, repeat = "daily", deliveryAction = "alarm_only")
        val learning = CommitmentTaskDraft(action = "create", goal = "每天监督专业课复习",
            dueAt = due.plusSeconds(3600L), timezone = zone.id,
            repeat = "daily", deliveryAction = "send_private_message")
        val meals = CommitmentTaskDraft(action = "create", goal = "长期关注我的饮食安排",
            promiseKind = "long_term_supervision", completionCondition = "每天依据真实进食反馈继续跟进")
        // Foreground already persisted one goal. The recovery must still retain
        // the OTHER goals from the same source, not filter out every create.
        CommitmentDecisionRuntime.apply(context, role, turn, listOf(evidence),
            commitmentDraftsToChanges(listOf(morning)))
        val recovered = CommitmentDecisionRuntime.applyModelRecovery(context, role,
            turn, listOf(evidence), listOf(morning, learning, meals))
        assertEquals(2, recovered.size)
        val tasks = CommitmentTaskStore.snapshot(role)
        assertEquals(3, tasks.size)
        assertEquals(2, tasks.count { it.repeat == "daily" })
        assertEquals(2, tasks.count { it.linkedAlarmId != null })
        assertEquals(1, tasks.count { it.dueAt == null && it.status == CommitmentTaskStatus.WaitingForFeedback })
        assertTrue(CommitmentDecisionRuntime.applyModelRecovery(context, role,
            turn, listOf(evidence), listOf(morning, learning, meals)).isEmpty())
        assertEquals(3, CommitmentTaskStore.snapshot(role).size)
    }

    @Test fun slowScannerRoundTripPreservesDailyAndVerificationDecisions() {
        val due = Instant.now().plusSeconds(4000L)
        val draft = CommitmentTaskDraft(action = "reschedule", goal = "以后每天提醒学习",
            targetTaskId = "existing", dueAt = due, timezone = zone.id,
            repeat = "daily", permanent = true, verificationMode = "outcome",
            completionCondition = "真实开始学习", completionEvidenceIds = listOf("real-1"),
            verificationReason = "来源已核实", deliveryAction = "alarm_only",
            steps = listOf("核对执行情况"))
        val replayed = parseCommitmentTaskDrafts(commitmentDraftsToChanges(listOf(draft)).toString()).single()
        assertEquals("daily", replayed.repeat)
        assertTrue(replayed.permanent)
        assertEquals(draft.targetTaskId, replayed.targetTaskId)
        assertEquals(draft.dueAt, replayed.dueAt)
        assertEquals(draft.verificationMode, replayed.verificationMode)
        assertEquals(draft.completionCondition, replayed.completionCondition)
        assertEquals(draft.completionEvidenceIds, replayed.completionEvidenceIds)
        assertEquals(draft.verificationReason, replayed.verificationReason)
        assertEquals(draft.steps, replayed.steps)
        assertEquals(draft.deliveryAction, replayed.deliveryAction)
        assertTrue(CommitmentDecisionProtocol.instruction.contains("多个责任要逐项落地"))
    }

    @Test fun modelDecidesDeliveryRouteAndTheExecutorRejectsQuietWake() = runBlocking {
        val due = Instant.now().plusSeconds(20 * 60)
        val quiet = parseCommitmentTaskDrafts(
            """[{"action":"create","goal":"叫醒用户","dueAt":"${due}","deliveryAction":"send_private_message"}]"""
        ).single()
        assertTrue(quiet.needsClarification)
        CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:quiet:$role", listOf("quiet"), listOf(quiet))
        val pending = CommitmentTaskStore.active(role).single()
        assertEquals(CommitmentTaskStatus.NeedsClarification, pending.status)
        assertNull(pending.linkedAlarmId)
        assertTrue(CommitmentDecisionProtocol.instruction.contains("自主决定"))
        assertTrue(CommitmentDecisionProtocol.instruction.contains("alarm_only"))
    }

    @Test fun modelRecoveryDoesNotInventCommitmentsOrRescheduleUnknownTargets() = runBlocking {
        val empty = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:no-promise:$role", listOf("no-promise"), emptyList())
        assertTrue(empty.isEmpty())
        assertTrue(CommitmentTaskStore.snapshot(role).isEmpty())
        val wrong = CommitmentTaskDraft(action = "reschedule",
            targetTaskId = "not-a-real-task", goal = "改为今晚叫醒",
            dueAt = Instant.now().plusSeconds(8000), deliveryAction = "alarm_only")
        assertTrue(runCatching {
            CommitmentDecisionRuntime.applyModelRecovery(context, role,
                "chat:bad:$role", listOf("bad"), listOf(wrong))
        }.isFailure)
        assertTrue(CommitmentTaskStore.snapshot(role).isEmpty())
    }

    @Test fun modelRecoveryUpdatesItsExactTargetAndCancelsTheWrongAlarm() = runBlocking {
        setProactiveCalls(true)
        val later = Instant.now().plusSeconds(27 * 3600L)
        val agreed = Instant.now().plusSeconds(3 * 3600L)
        val original = CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "明天8点叫醒", dueAt = later,
            status = CommitmentTaskStatus.Scheduled,
            timezone = zone.id, deliveryAction = "alarm_only",
            sourceEventIds = listOf("older-user"),
        ))
        val old = LuluAlarmSystem.create(role, "测试角色", later, original.goal,
            commitmentTaskId = original.id).getOrThrow()
        CommitmentTaskStore.update(original.id) { it.copy(linkedAlarmId = old.id) }
        val newDraft = CommitmentTaskDraft(action = "reschedule",
            targetTaskId = original.id, dueAt = agreed,
            goal = "今天8点叫醒", timezone = zone.id,
            deliveryAction = "alarm_only")
        // No Kotlin code reads or interprets these Chinese time words.
        val changed = CommitmentDecisionRuntime.applyModelRecovery(context, role,
            "chat:model-correction:$role", listOf("new-user"), listOf(newDraft))
        assertEquals(1, changed.size)
        assertEquals(original.id, changed.single().id)
        assertEquals(agreed, changed.single().dueAt)
        assertFalse(LuluAlarmSystem.list().any { it.id == old.id })
        assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == original.id })
        assertEquals(1, CommitmentTaskStore.snapshot(role).count { it.id == original.id })
    }

    @Test fun absentWakeChannelFromMainModelStaysPendingUntilRoleChooses() = runBlocking {
        val due = Instant.now().plusSeconds(20 * 60)
        val json = JSONArray().put(JSONObject()
            .put("action", "create").put("goal", "20分钟后叫醒用户")
            .put("dueAt", due.toString()).put("timezone", zone.id))
        val receipt = CommitmentDecisionRuntime.apply(context, role,
            "chat:pending:$role", listOf("pending-wake"), json)
        val pending = CommitmentTaskStore.snapshot(role).single()
        assertEquals(CommitmentTaskStatus.NeedsClarification, pending.status)
        assertNull(pending.linkedAlarmId)
        assertFalse(LuluAlarmSystem.list().any { it.commitmentTaskId == pending.id })
        assertTrue(receipt.contains("NeedsClarification"))
    }

    @Test fun recoveredRoutineSupervisionRemainsUndatedAndEligibleForOwnersNextPlan() = runBlocking {
        val evidence = "routine-supervision-user"
        val draft = parseCommitmentTaskDrafts(
            """[{"action":"create","goal":"持续监督学习、睡觉、起床、按时吃饭",
                "promiseKind":"long_term_supervision",
                "completionCondition":"从实际观察与反馈跟进进度"}]"""
        ).single()
        assertFalse(draft.needsClarification)
        val changed = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:routine:$role", listOf(evidence), listOf(draft))
        assertEquals(1, changed.size)
        val task = CommitmentTaskStore.active(role).single()
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, task.status)
        assertNull(task.dueAt)
        assertNull(task.linkedAlarmId)
        assertNull("No failure receipt should claim a missing native wake alarm",
            wakeScheduleReceipt(task))
        assertTrue("The existing character planner can now choose a real next step",
            RoleDayScheduleStore.undatedCommitmentsToPlan(context, role).any { it.id == task.id })
        assertEquals(1, CommitmentTaskStore.snapshot(role).count { it.id == task.id })
        val repeated = CommitmentDecisionRuntime.applyModelRecovery(
            context, role, "chat:routine:$role", listOf(evidence), listOf(draft))
        assertTrue(repeated.isEmpty())
    }

    @Test fun modelChosenOngoingResponsibilityIsVisibleWithoutInventingAnAlarm() = runBlocking {
        // The executor does not parse these words: it receives a typed model decision.
        val changes = JSONArray("""[{"action":"create","goal":"关注备考进展，低落时一起调整","promiseKind":"long_term_supervision","needsClarification":false,"completionCondition":"根据真实进展持续跟进"}]""")
        val receipt = CommitmentDecisionRuntime.apply(context, role, "chat:study:$role", listOf("study-user"), changes)
        val task = CommitmentTaskStore.active(role).single()
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, task.status)
        assertNull(task.dueAt)
        assertNull(task.linkedAlarmId)
        val entry = LuluRepositories.lexicon.snapshot(role).single { it.id == task.lexiconEntryId }
        assertEquals(LexiconSection.Promise, entry.section)
        assertEquals(PromiseKind.LongTermSupervision, entry.promiseKind)
        assertTrue(entry.content.contains("关注备考进展"))
        assertTrue(receipt.contains("持续约定已保存"))
        assertTrue(receipt.contains("日程的未定时约定"))
        assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf("study-user")))
        CommitmentDecisionRuntime.apply(context, role, "chat:study:$role", listOf("study-user"), changes)
        assertEquals(1, CommitmentTaskStore.active(role).size)
        val persisted = context.getSharedPreferences("lulu_commitment_tasks", Context.MODE_PRIVATE).getString("tasks_v1", null)
        assertEquals(task.id, decodeCommitmentTasks(persisted).single().id)
    }

    @Test fun modelCorrectionReplacesAlarmAndUpdatesTheSameLexiconEntry() = runBlocking {
        setProactiveCalls(true)
        val now = Instant.now()
        val newDue = now.atZone(zone).plusDays(1).withHour(9).withMinute(0).withSecond(0).withNano(0)
        val oldDue = newDue.plusDays(1)
        val format = DateTimeFormatter.ofPattern("M月d日HH:mm")
        val create = JSONArray().put(JSONObject().put("action", "create").put("goal", "${oldDue.format(format)} 叫醒")
            .put("dueAt", oldDue.toInstant().toString()).put("timezone", zone.id).put("deliveryAction", "alarm_only"))
        CommitmentDecisionRuntime.apply(context, role, "chat:old:$role", listOf("old-user"), create)
        val old = CommitmentTaskStore.active(role).single()
        val oldAlarm = old.linkedAlarmId!!
        val change = JSONArray().put(JSONObject().put("action", "reschedule").put("targetTaskId", old.id)
            .put("goal", "${newDue.format(format)} 叫醒").put("dueAt", newDue.toInstant().toString())
            .put("timezone", zone.id).put("deliveryAction", "alarm_only"))
        CommitmentDecisionRuntime.apply(context, role, "chat:correction:$role", listOf("correction-user"), change)
        val updated = CommitmentTaskStore.active(role).single()
        assertEquals(old.id, updated.id)
        assertEquals(old.lexiconEntryId, updated.lexiconEntryId)
        assertEquals("start_call", updated.deliveryAction)
        assertEquals(newDue.toInstant(), updated.dueAt)
        assertFalse(LuluAlarmSystem.list().any { it.id == oldAlarm })
        assertEquals(newDue.toInstant(), LuluAlarmSystem.list().single { it.id == updated.linkedAlarmId }.triggerAt)
        val entry = LuluRepositories.lexicon.snapshot(role).single { it.id == updated.lexiconEntryId }
        assertTrue(entry.title.contains(newDue.format(format)))
        assertTrue(entry.content.contains(newDue.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))))
        assertFalse(entry.title.contains(oldDue.format(format)))
    }

    @Test fun anUnacceptedWishDoesNotBecomeATaskAndWrongIdsCannotEditAnotherTask() = runBlocking {
        CommitmentDecisionRuntime.apply(context, role, "chat:wish:$role", listOf("wish-user:group:$role"), JSONArray())
        assertTrue(CommitmentTaskStore.active(role).isEmpty())
        assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf("wish-user")))
        val invalid = JSONArray("""[{"action":"reschedule","targetTaskId":"nonexistent","goal":"改期"}]""")
        val result = runCatching { CommitmentDecisionRuntime.apply(context, role, "chat:bad:$role", listOf("bad-user"), invalid) }
        assertTrue(result.isFailure)
        assertFalse(CommitmentDecisionRuntime.handled(context, role, listOf("bad-user")))
        assertTrue(CommitmentTaskStore.active(role).isEmpty())
    }

    @Test(timeout = 60_000) fun reaffirmedDutiesAndOneMorningCallSurvivePrivatePlannerAndReload() = runBlocking {
        setProactiveCalls(true)
        val old = listOf("跟进课程复习", "完成阶段后给予鼓励")
        CommitmentDecisionRuntime.apply(context, role, "previous:$role", listOf("previous"),
            commitmentDraftsToChanges(old.map { CommitmentTaskDraft(action = "create", goal = it,
                promiseKind = "long_term_supervision", completionCondition = "根据实际进度跟进") }))
        val tomorrow = Instant.now().atZone(zone).toLocalDate().plusDays(1)
            .atTime(7, 30).atZone(zone).toInstant()
        val server = MockWebServer()
        server.enqueue(response("""{"action":"reply","speechIntent":"重新明确两份责任与这次安排","reason":"愿意继续承担",
            "dialogueMove":{"type":"acknowledge","target":"本轮托付","contentIntent":"接受并说明这次时间","maxBubbles":1},
            "commitmentChanges":[
              {"action":"create","goal":"睡前持续陪伴","promiseKind":"long_term_supervision","dueAt":null,
               "repeat":"once","needsClarification":false,"completionCondition":"依据真实入睡反馈持续跟进"},
              {"action":"create","goal":"协助起床","promiseKind":"long_term_supervision","dueAt":"",
               "repeat":"once","needsClarification":false,"completionCondition":"结合每次作息持续核对"},
              {"action":"create","goal":"协助起床","promiseKind":"responsibility","dueAt":"$tomorrow",
               "timezone":"Asia/Shanghai","repeat":"once","deliveryAction":"start_call","completionCondition":"这次已起床"}],
            "bubbles":[{"text":"两件事都交给我，这次早上七点半我来叫你。"}]}"""))
        server.enqueue(response("""{"action":"reply","speechIntent":"尊重本次通话限制","reason":"本次改用文字",
            "dialogueMove":{"type":"acknowledge","target":"本次通话","contentIntent":"换用文字","maxBubbles":1},
            "commitmentChanges":[],"bubbles":[{"text":"那今晚就打字陪你。"}]}"""))
        server.start()
        try {
            configure(server)
            val bridge = com.jiacimu.lulu.system.LuluDeviceToolBridge
            bridge.initialize(context)
            com.jiacimu.lulu.study.StarWishStores.initialize(context)
            suspend fun turn(id: String, text: String) {
                SharedExperienceTimeline.record(id, role, "私聊", "用户", text, sessionId = "duty-chat",
                    triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
                bridge.respond(role, "", text, "test", userEvidenceIds = listOf(id)).getOrThrow()
            }
            turn("reaffirm", "你忘了你负责陪我入睡、叫我起床吗？明早七点半要起。")
            val saved = CommitmentTaskStore.active(role)
            assertEquals(5, saved.size)
            assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf("reaffirm")))
            turn("unavailable", "只限今晚，这里不能接电话。")
            assertEquals(2, server.requestCount)
            val first = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(first.contains(CommitmentDecisionProtocol.standingDutyGuide))
            val second = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(second.contains("promiseKind=long_term_supervision"))
            resetTaskPreferences()
            CommitmentTaskStore.initialize(context)
            val tasks = CommitmentTaskStore.active(role)
            assertEquals(saved.map { it.id }.toSet(), tasks.map { it.id }.toSet())
            val cards = CharacterLifeVisibility.commitmentMatters(role, tasks, Instant.now())
            assertEquals((old + listOf("睡前持续陪伴", "协助起床")).toSet(), cards.map { it.title }.toSet())
            assertEquals(4, cards.size)
            val wake = tasks.single { it.dueAt != null }
            assertEquals(tomorrow, wake.dueAt)
            assertEquals("once", wake.repeat)
            assertEquals("start_call", wake.deliveryAction)
            assertEquals(1, LuluAlarmSystem.list().count { it.commitmentTaskId == wake.id })
            assertTrue(tasks.filter { it.id != wake.id }.all {
                it.status == CommitmentTaskStatus.WaitingForFeedback && it.linkedAlarmId == null
            })
            assertFalse(cards.any { it.sourceId == wake.id })
            assertEquals(3, tasks.count { it.sourceEventIds == listOf("reaffirm") })
            assertEquals(5, tasks.mapNotNull { it.lexiconEntryId }.distinct().size)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun callDecisionKeepsStandingDutySeparateFromThisCall() = runBlocking {
        val server = MockWebServer()
        val plan = """{"action":"reply","text":"好，以后我会陪你收心。","commitmentChanges":[
            {"action":"create","goal":"睡前陪伴","promiseKind":"long_term_supervision","repeat":"once",
             "dueAt":null,"needsClarification":false,"completionCondition":"结合实际作息持续确认"}]}"""
        val frame = JSONObject().put("choices", JSONArray().put(
            JSONObject().put("delta", JSONObject().put("content", plan))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("data: $frame\n\ndata: [DONE]\n\n"))
        server.start()
        try {
            configure(server)
            val bridge = com.jiacimu.lulu.system.LuluDeviceToolBridge
            bridge.initialize(context)
            com.jiacimu.lulu.study.StarWishStores.initialize(context)
            val text = "一直陪我做睡前放松，可以吗？"
            SharedExperienceTimeline.record("spoken-duty", role, "电话", "用户", text,
                sessionId = "duty-call", source = "message", triggerExtraction = false,
                evidenceKind = EventEvidenceKind.UserStatement)
            bridge.respond(role, "", text, "test", sceneContext = "正在与用户进行一对一实时电话",
                phoneCallId = "duty-call", userEvidenceIds = listOf("spoken-duty")).getOrThrow()
            val duty = CommitmentTaskStore.active(role).single()
            assertEquals("long_term_supervision", duty.promiseKind)
            assertEquals(listOf("spoken-duty"), duty.sourceEventIds)
            assertNull(duty.linkedAlarmId)
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
                .contains(CommitmentDecisionProtocol.standingDutyGuide))
        } finally { server.shutdown() }
    }


    @Test fun sameTitleOnceAndStandingDoNotSwallowEachOtherOnCreateOrRecovery() = runBlocking {
        val once = CommitmentTaskDraft(action = "create", goal = "睡前陪伴", promiseKind = "promise",
            completionCondition = "发送约好的文字", deliveryAction = "send_private_message",
            repeat = "once", verificationMode = "delivery", needsClarification = false)
        val standing = once.copy(promiseKind = "long_term_supervision", verificationMode = "outcome",
            completionCondition = "每晚结合实际情况持续跟进")
        val evidence = listOf("shared-turn")
        val turn = "chat:same-title:$role"
        CommitmentDecisionRuntime.apply(context, role, turn, evidence, commitmentDraftsToChanges(listOf(once)))
        val original = CommitmentTaskStore.active(role).single()
        assertTrue(CharacterLifeVisibility.commitmentMatters(role, listOf(original), Instant.now()).isEmpty())
        val added = CommitmentDecisionRuntime.applyModelRecovery(context, role, turn, evidence, listOf(once, standing))
        assertEquals(1, added.size)
        assertEquals("long_term_supervision", added.single().promiseKind)
        assertNotEquals(original.lexiconEntryId, added.single().lexiconEntryId)
        val all = CommitmentTaskStore.active(role)
        assertEquals(2, all.size)
        assertEquals(original, all.single { it.id == original.id })
        assertEquals(added.single().id,
            CharacterLifeVisibility.commitmentMatters(role, all, Instant.now()).single().sourceId)
        assertFalse(matchesExistingCommitmentCreation(added.single(), once))
        assertFalse(matchesExistingCommitmentCreation(original, standing))
        val legacy = added.single().copy(promiseKind = "")
        assertTrue(matchesExistingCommitmentCreation(legacy, standing))
        assertFalse(matchesExistingCommitmentCreation(legacy, once))
        CommitmentDecisionRuntime.apply(context, role, "again:$role", listOf("again"),
            commitmentDraftsToChanges(listOf(standing, once)))
        assertEquals(2, CommitmentTaskStore.active(role).size)
    }

    @Test fun noStandingDutyInventedFromSingleOccurrenceOrUnacceptedReminder() = runBlocking {
        setProactiveCalls(true)
        val source = listOf("one-off")
        val due = Instant.now().plusSeconds(2400)
        val once = CommitmentTaskDraft(action = "create", goal = "本轮叫我起床", dueAt = due,
            promiseKind = "responsibility", repeat = "once", deliveryAction = "alarm_only")
        CommitmentDecisionRuntime.apply(context, role, "chat:one-off:$role", source, commitmentDraftsToChanges(listOf(once)))
        CommitmentDecisionRuntime.apply(context, role, "chat:talk:$role", listOf("talk"), JSONArray())
        val tasks = CommitmentTaskStore.active(role)
        assertEquals(1, tasks.size)
        assertTrue(CharacterLifeVisibility.commitmentMatters(role, tasks, Instant.now()).isEmpty())
        val malformed = JSONArray("""[{"action":"create","goal":"睡前陪伴","promiseKind":"long_term_supervision","dueAt":"null"}]""")
        assertTrue(runCatching { CommitmentDecisionProtocol.drafts(malformed, tasks) }.isFailure)
        assertTrue(listOf(onlineTurnCommitmentInstruction(true), onlineTurnCommitmentInstruction(false),
            CommitmentDecisionProtocol.instruction).all { it.contains(CommitmentDecisionProtocol.standingDutyGuide) })
    }


    @Test(timeout = 60_000) fun mainChatPlannerSavesASemanticAgreementWithoutAnotherExtractionRequest() = runBlocking {
        val server = MockWebServer()
        server.enqueue(response("""{"action":"reply","speechIntent":"接受以后一起面对备考低落时刻的约定","reason":"这件事我想认真放在心上","dialogueMove":{"type":"acknowledge","target":"本轮约定","contentIntent":"接受这份托付","maxBubbles":1},"commitmentChanges":[{"action":"create","goal":"备考低落时一起调整，持续关注进展","promiseKind":"long_term_supervision","needsClarification":false,"completionCondition":"在后续真实互动里持续跟进"}],"bubbles":[{"text":"好，这件事我记着了。"}]}"""))
        server.start()
        try {
            configure(server)
            com.jiacimu.lulu.system.LuluDeviceToolBridge.initialize(context)
            com.jiacimu.lulu.study.StarWishStores.initialize(context)
            val text = "以后低落的时候拉我一把，别让我掉队。"
            SharedExperienceTimeline.record("semantic-user", role, "私聊", "用户", text,
                triggerExtraction = false, sessionId = "semantic-chat", source = "message",
                evidenceKind = EventEvidenceKind.UserStatement)
            val result = com.jiacimu.lulu.system.LuluDeviceToolBridge.respond(role, "", text, "test",
                userEvidenceIds = listOf("semantic-user")).getOrThrow()
            assertTrue(result.text.contains("记着了"))
            assertEquals("备考低落时一起调整，持续关注进展", CommitmentTaskStore.active(role).single().goal)
            assertEquals(1, server.requestCount)
            val plannerRequest = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(plannerRequest.contains("commitmentChanges"))
            assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf("semantic-user")))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun mixedTimelineEvidencePersistsOnlyTheCurrentRolesVerifiedSource() = runBlocking {
        val server = MockWebServer()
        server.enqueue(response("""{"action":"reply","speechIntent":"接受这项持续责任","reason":"我愿意负责","dialogueMove":{"type":"acknowledge","target":"约定","contentIntent":"接受"},"commitmentChanges":[{"action":"create","goal":"持续关注本轮学习进展","promiseKind":"long_term_supervision","completionCondition":"依据后续真实反馈继续跟进"}],"bubbles":[{"text":"我记着这件事。"}]}"""))
        server.start()
        try {
            configure(server)
            com.jiacimu.lulu.system.LuluDeviceToolBridge.initialize(context)
            com.jiacimu.lulu.study.StarWishStores.initialize(context)
            val otherRole = MigratedDomainStores.characters.create("另一角色", "独立人格").characterId
            val text = "以后请持续关注我的学习进展。"
            SharedExperienceTimeline.record("verified-current-user", role, "私聊", "用户", text,
                triggerExtraction = false, source = "message",
                evidenceKind = EventEvidenceKind.UserStatement)
            SharedExperienceTimeline.record("other-role-user", otherRole, "私聊", "用户", text,
                triggerExtraction = false, source = "message",
                evidenceKind = EventEvidenceKind.UserStatement)
            // The caller can supply stale, cross-role and valid IDs together.
            // Only the verified current-role UserStatement may become a task source.
            com.jiacimu.lulu.system.LuluDeviceToolBridge.respond(role, "", text, "test",
                userEvidenceIds = listOf("other-role-user", "missing-user", "verified-current-user"))
                .getOrThrow()
            val task = CommitmentTaskStore.active(role).single()
            assertEquals(listOf("verified-current-user"), task.sourceEventIds)
            assertTrue(CommitmentDecisionRuntime.handled(context, role, listOf("verified-current-user")))
            assertFalse(CommitmentDecisionRuntime.handled(context, role, listOf("other-role-user")))
            assertFalse(CommitmentDecisionRuntime.handled(context, role, listOf("missing-user")))
            assertTrue(CommitmentTaskStore.snapshot(otherRole).isEmpty())
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    private fun response(content: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
            JSONObject().put("content", content)).put("finish_reason", "stop"))).toString())

    private fun configure(server: MockWebServer) {
        val config = LuluAiServices.connectionStore.saveConfiguration(null, "test", server.url("/").toString(), "test-only")
        LuluAiServices.connectionStore.addArchive(config.id, "test")
    }

    private fun resetTaskPreferences() = CommitmentTaskStore::class.java.getDeclaredField("prefs")
        .apply { isAccessible = true }.set(CommitmentTaskStore, null)
}
