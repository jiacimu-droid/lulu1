package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.retractCharacterMessage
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class AutonomousLearningRuntimeTest {
    private val role = "autonomous-learning-test"
    private lateinit var context: Context
    private val now = Instant.parse("2026-10-12T12:00:00Z")
    @Before fun before() {
        MemoryTestEnvironment.release()
        context = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterLearningAgenda.initialize(context)
        CharacterLearningAgenda.clearCharacter(role)
        CharacterLearningLedger.clearCharacter(role)
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .edit().putInt("$role:learning_daily_limit", 10).commit()
        SharedExperienceTimeline.record("learning-origin", role, "在线感知", "系统",
            "实际感知到本轮无新消息，可考虑自己的兴趣", now,
            triggerExtraction = false, source = "online-awareness", evidenceKind = EventEvidenceKind.Observation)
    }
    @After fun after() {
        CharacterLearningAgenda.clearCharacter(role)
        CharacterLearningLedger.clearCharacter(role)
        MemoryTestEnvironment.release()
    }
    private fun practicalTopic() = JSONObject().put("valueMotivation", "practical_method")
        .put("why", "想提高日常交流的自然度")
        .put("practicalUse", "在日常聊天中调整表达方式，观察用户是否觉得自然")

    private fun goal() = CharacterLearningAgenda.start(role, practicalTopic()
        .put("topic", "幽默表达").put("question", "如何用短铺垫创造意外反转")
        .put("sourceEvidenceId", "learning-origin"), now)
    private fun args(id: String, op: String) = JSONObject().put("goalId", id).put("op", op)
    private fun material() = LearningMaterial("幽默方法", "https://example.org/material",
        "这是真实传输层提供的测试材料，讨论铺垫、反转与人物语境。".repeat(12), "测试来源正文")
    private val note = """{"learning":{"topic":"幽默表达","understanding":"用短铺垫建立预期，再在真实语境中反转","uncertainty":"实际是否好笑仍需检验","applicableWhen":"适合讲笑话时"},"nextStep":"实际闲聊中试一次，听用户反馈"}"""

    @Test fun unavailableSourceHidesTheGoalWithoutRemovingItOrSpendingBudget() = runBlocking {
        val goal = goal()
        val id = goal.getString("id")
        val hidden = setOf("learning-origin")
        assertTrue(CharacterLearningAgenda.prompt(role, now).contains(id))
        assertFalse(CharacterLearningAgenda.prompt(role, now, unavailableEventIds = hidden).contains(id))
        assertFalse(AutonomousLearningRuntime.capabilityContext(context, role, hidden).contains(id))
        assertTrue(CharacterUnfinishedActionContext.candidates(context, role, now,
            unavailableEventIds = hidden).none { it.id == id })
        assertNull(CharacterLearningAgenda.get(role, id, now, hidden))
        val result = runCatching {
            AutonomousLearningRuntime.execute(context, role, args(id, "search"),
                searchWeb = { _, _ -> fail("本轮不可见的目标不能发起搜索"); emptyList() },
                unavailableEventIds = hidden)
        }
        assertTrue(result.isFailure)
        assertEquals(0, CharacterLearningAgenda.budget(role).used)

        SharedExperienceTimeline.record("learning-other-origin", role, "私聊", "主人",
            "另一项仍然可见的真实观察", now, triggerExtraction = false,
            evidenceKind = EventEvidenceKind.Observation)
        val other = CharacterLearningAgenda.start(role, practicalTopic().put("topic", "回话节奏")
            .put("question", "如何留出自然停顿").put("sourceEvidenceId", "learning-other-origin"), now, hidden)
        assertTrue(CharacterLearningAgenda.prompt(role, now, unavailableEventIds = hidden).contains(other.getString("id")))
        assertEquals(id, CharacterLearningAgenda.get(role, id, now)!!.getString("id"))
    }

    @Test fun retractedOwnerOnBehalfGroupSpeechCannotProjectOrStartLearning() = runBlocking {
        MigratedDomainStores.initialize(context)
        val actor = MigratedDomainStores.characters.create("发言角色", "测试人物")
        val listener = MigratedDomainStores.characters.create("旁听角色", "测试人物")
        val chat = MigratedDomainStores.chat
        val group = chat.createGroupConversation("学习起因撤回", listOf(actor.characterId, listener.characterId))
        val bubble = chat.appendCharacterMessage(group.id, "这是代发且随后撤回的学习线索",
            authorCharacterId = actor.characterId, onBehalfByOwner = true)
        val listenerId = listener.characterId
        val evidenceId = "${bubble.id}:group:$listenerId"
        val event = SharedExperienceTimeline.eventsByIds(listenerId, listOf(evidenceId)).single()
        assertEquals("owner-on-behalf", event.source)
        val request = practicalTopic().put("topic", "学习线索").put("question", "这份材料应该怎样展开")
            .put("sourceEvidenceId", evidenceId)
        val goal = CharacterLearningAgenda.start(listenerId, request, Instant.now())
        val id = goal.getString("id")
        assertTrue(CharacterLearningAgenda.prompt(listenerId).contains(id))

        assertTrue(chat.retractCharacterMessage(bubble.id, actor.displayName))
        assertEquals(listOf(event), SharedExperienceTimeline.eventsByIds(listenerId, listOf(evidenceId)))
        assertFalse(CharacterLearningAgenda.prompt(listenerId).contains(id))
        assertNull(CharacterLearningAgenda.get(listenerId, id))
        assertTrue(runCatching {
            AutonomousLearningRuntime.execute(context, listenerId, request.put("op", "start"))
        }.isFailure)
        assertEquals(0, CharacterLearningAgenda.budget(listenerId).used)
        val audit = context.getSharedPreferences("lulu_learning_agenda_v1", Context.MODE_PRIVATE)
        assertTrue(audit.getString(listenerId, "")!!.contains(id))
    }

    @Test fun failedQuestionAppearsInLifeRecordsAndManualRetryContinuesTheSameGoal() = runBlocking {
        val id = goal().getString("id")
        val failed = AutonomousLearningRuntime.execute(context, role,
            args(id, "study").put("query", "轻松表达的方法"),
            materialLoader = { _, _ -> error("connection closed") }, understand = { _, _ -> note })
        assertFalse(failed.success)
        val checkAt = Instant.now().plusSeconds(1)
        val record = CharacterLifeVisibility.matters(role, checkAt).single { it.learningGoalId == id }
        assertEquals("正在琢磨", record.category)
        assertTrue(record.detail.contains("connection closed"))
        assertFalse(record.detail.contains("已学会"))
        assertFalse(LearningCyclePolicy.available("failed",
            Instant.parse(CharacterLearningAgenda.get(role, id)!!.getString("retryAt")), checkAt))
        val retry = CharacterLearningAgenda.prepareUserRetry(role, id, checkAt)
        assertEquals("study", retry.getString("op"))
        assertEquals("轻松表达的方法", retry.getString("query"))
        val succeeded = AutonomousLearningRuntime.execute(context, role, retry,
            materialLoader = { _, _ -> material() }, understand = { _, _ -> note })
        assertTrue(succeeded.summary, succeeded.success)
        assertEquals(1, CharacterLearningAgenda.goals(role).size)
        assertEquals(id, CharacterLearningAgenda.goals(role).single().getString("id"))
        assertEquals(2, CharacterLearningAgenda.budget(role).used)
        assertTrue(CharacterLearningAgenda.get(role, id)!!.optString("error").isBlank())
    }

    @Test fun retryAfterUnderstandingFailureReusesTheAlreadyRetrievedMaterial() = runBlocking {
        val id = goal().getString("id")
        AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ -> error("connection closed") })
        val source = CharacterLearningAgenda.get(role, id)!!.getString("materialId")
        val retry = CharacterLearningAgenda.prepareUserRetry(role, id)
        assertEquals("understand", retry.getString("op"))
        val result = AutonomousLearningRuntime.execute(context, role, retry,
            materialLoader = { _, _ -> error("不应再次下载已有正文") }, understand = { _, _ -> note })
        assertTrue(result.summary, result.success)
        assertEquals(source, CharacterLearningAgenda.get(role, id)!!.getString("materialId"))
        CharacterLearningAgenda.update(role, id) { it.put("status", "paused") }
        assertTrue(runCatching { CharacterLearningAgenda.prepareUserRetry(role, id) }.isFailure)
        assertTrue(runCatching { CharacterLearningAgenda.prepareUserRetry("another-role", id) }.isFailure)
    }

    @Test fun savingMoreThanTwentyFourPausedQuestionsDoesNotDeleteOlderRecords() {
        repeat(27) { i ->
            val item = CharacterLearningAgenda.start(role, practicalTopic().put("topic", "独立课题$i")
                .put("question", "关于这个主题还想确认哪些问题")
                .put("sourceEvidenceId", "learning-origin"), now)
            CharacterLearningAgenda.update(role, item.getString("id")) { it.put("status", "paused") }
        }
        assertEquals(27, CharacterLearningAgenda.goals(role).size)
        assertEquals("独立课题0", CharacterLearningAgenda.goals(role).first().getString("topic"))
    }

    @Test fun chosenStudyActuallyRetrievesMaterialAndFeedsItToUnderstanding() = runBlocking {
        val id = goal().getString("id")
        var fetches = 0; var calls = 0
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> fetches++; material() }, understand = { facts, _ ->
                calls++; assertTrue(facts.contains(material().text)); note
            })
        assertTrue(result.summary, result.success)
        assertEquals(1, fetches); assertEquals(1, calls)
        val recalled = CharacterLearningLedger.context(role, "讲笑话")
        assertTrue(recalled.contains("[${result.evidenceId}] 幽默表达"))
        assertTrue(recalled.contains("来源=${material().url} · ${material().kind}（按已读内容）"))
        assertEquals("applicable", CharacterLearningAgenda.get(role, id)!!.optString("status"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(result.evidenceId)).isNotEmpty())
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, result.evidenceId))
        SharedExperienceTimeline.deleteEvent("learning-origin")
        assertNull(CharacterLearningAgenda.get(role, id))
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, result.evidenceId))
        assertEquals("", CharacterLearningLedger.context(role, "幽默"))
    }
    @Test fun newSubjectCanActuallyStudyInOneChosenToolAction() = runBlocking {
        var fetches = 0
        val result = AutonomousLearningRuntime.execute(context, role, practicalTopic()
            .put("op", "study").put("topic", "幽默表达")
            .put("question", "如何用短铺垫创造意外反转")
            .put("why", "想更自然地开玩笑")
            .put("sourceEvidenceId", "learning-origin"),
            materialLoader = { _, _ -> fetches++; material() },
            understand = { _, _ -> note })
        assertTrue(result.summary, result.success)
        assertEquals(1, fetches)
        assertEquals(1, CharacterLearningAgenda.goals(role).size)
        val goal = CharacterLearningAgenda.goals(role).single()
        assertEquals("applicable", goal.optString("status"))
        assertEquals(result.evidenceId, goal.optString("materialId"))
        assertEquals(1, CharacterLearningAgenda.budget(role).used)
    }

    @Test fun newSubjectWithoutRealOriginCannotCreateAnIllusoryStudy() = runBlocking {
        val result = runCatching {
            AutonomousLearningRuntime.execute(context, role, practicalTopic()
                .put("op", "study").put("topic", "幽默表达")
                .put("question", "如何用短铺垫创造意外反转"),
                materialLoader = { _, _ -> error("未授权起因时不能联网") })
        }
        assertTrue(result.isFailure)
        assertTrue(CharacterLearningAgenda.goals(role).isEmpty())
        assertEquals(0, CharacterLearningAgenda.budget(role).used)
    }

    @Test fun alreadyReadMaterialCanBeUnderstoodAfterModelFailureWithoutAnotherFetch() = runBlocking {
        val id = goal().getString("id")
        assertFalse(AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ -> "incomplete" }).success)
        val first = CharacterLearningAgenda.get(role, id)!!
        val source = first.getString("materialId")
        CharacterLearningAgenda.update(role, id) { it.put("retryAt", Instant.EPOCH.toString()) }
        assertTrue(CharacterLearningAgenda.prompt(role).contains("\"op\":\"understand\""))
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "understand"),
            materialLoader = { _, _ -> error("已有正文不能再次下载") },
            understand = { facts, _ -> assertTrue(facts.contains(material().text)); note })
        assertTrue(result.summary, result.success)
        assertEquals(source, result.evidenceId)
        assertTrue(CharacterLearningLedger.hasInsight(role, source))
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, source))
        SharedExperienceTimeline.deleteEvent(source)
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, source))
        assertEquals("", CharacterLearningLedger.context(role, "幽默"))
    }

    @Test fun searchCandidatesSurviveRestartButNotSourceDeletion() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "search"),
            searchWeb = { _, _ -> listOf(WebSearchHit("已发现的资料", "https://example.org/discovered", "仅摘要")) },
            understand = { _, _ -> error("搜索不应生成理解") })
        assertTrue(result.success)
        CharacterLearningAgenda::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        CharacterLearningAgenda.initialize(context)
        val restored = CharacterLearningAgenda.get(role, id)!!
        val receipt = SharedExperienceTimeline.eventsByIds(role, listOf(result.evidenceId)).single()
        assertEquals(result.evidenceId, restored.getString("lastSearchId"))
        assertEquals(receipt.revision, restored.getLong("lastSearchRevision"))
        val resumed = CharacterLearningAgenda.prompt(role)
        // Android JSON escapes URL slashes; match the quoted data representation.
        val quotedUrl = JSONObject.quote("https://example.org/discovered")
        assertTrue(resumed, resumed.contains(quotedUrl))
        assertTrue(resumed.contains("不是已读正文"))
        SharedExperienceTimeline.deleteEvent(result.evidenceId)
        val withdrawn = CharacterLearningAgenda.prompt(role)
        assertFalse(withdrawn, withdrawn.contains(quotedUrl))
        assertFalse(CharacterLearningAgenda.get(role, id)!!.has("lastSearchId"))
    }

    @Test fun pausedRecentGoalsCannotHideAnOlderExecutableQuestion() {
        val old = goal().getString("id")
        repeat(5) { index ->
            val g = CharacterLearningAgenda.start(role, practicalTopic().put("topic", "新主题$index")
                .put("question", "想要研究这个新问题$index").put("sourceEvidenceId", "learning-origin"), now.plusSeconds(index + 1L))
            CharacterLearningAgenda.update(role, g.getString("id")) { it.put("status", "paused") }
        }
        val prompt = CharacterLearningAgenda.prompt(role, now.plusSeconds(100))
        assertTrue(prompt.contains(old))
        assertTrue(prompt.contains("\"op\":\"study\""))
    }

    @Test fun exhaustedBudgetDoesNotOfferAnotherChargeableStep() {
        val id = goal().getString("id")
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .edit().putInt("$role:learning_daily_limit", 1).commit()
        CharacterLearningAgenda.begin(context, role, id, now)
        CharacterLearningAgenda.failed(role, id, "真实网络失败", now)
        val prompt = CharacterLearningAgenda.prompt(role, now.plusSeconds(3_600))
        assertTrue(prompt, prompt.contains("今日已用1/1"))
        assertFalse(prompt, prompt.contains("tool=learn_topic"))
        assertEquals(0, CharacterLearningAgenda.budget(role, now).remaining)
    }
    @Test fun webSearchOnlyDiscoversLinksWithoutCreatingKnowledge() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role,
            args(id, "search").put("query", "如何自然聊天"),
            searchWeb = { _, query ->
                assertEquals("如何自然聊天", query)
                listOf(WebSearchHit("实际来源标题", "https://example.org/page", "这只是摘要"))
            },
            understand = { _, _ -> error("搜索不应触发学习模型") })
        assertTrue(result.summary, result.success)
        assertTrue(result.summary.contains("尚未读过正文"))
        assertFalse(CharacterLearningLedger.hasInsight(role,
            CharacterLearningAgenda.get(role, id)!!.optString("lastSearchId")))
        assertEquals("planned", CharacterLearningAgenda.get(role, id)!!.optString("status"))
    }
    @Test fun usefulEmptyUnderstandingKeepsReadReceiptWithoutFalseSkill() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ ->
                """{"nextStep":"暂未看懂，试试换一份材料"}"""
            })
        assertTrue(result.summary, result.success)
        assertEquals("research", CharacterLearningAgenda.get(role, id)!!.optString("status"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(result.evidenceId)).isNotEmpty())
        assertFalse(CharacterLearningLedger.hasInsight(role, result.evidenceId))
    }
    @Test fun noMaterialAndNoModelResponseCannotCreateKnowledge() = runBlocking {
        val id = goal().getString("id")
        var calls = 0
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> error("网络不可用") }, understand = { _, _ -> calls++; note })
        assertFalse(result.success); assertEquals(0, calls)
        assertEquals("failed", CharacterLearningAgenda.get(role, id)!!.optString("status"))
        assertEquals("", CharacterLearningLedger.context(role, "幽默"))
    }
    @Test fun failedUnderstandingPreservesActualMaterialButNotPretendInsight() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ -> "格式不对" })
        assertFalse(result.success)
        val materialId = CharacterLearningAgenda.get(role, id)!!.getString("materialId")
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(materialId)).isNotEmpty())
        assertFalse(CharacterLearningLedger.hasInsight(role, materialId))
    }
    @Test fun completedUnderstandingOffersRealUseAndLegacyExerciseStaysReadable() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ -> note })
        assertTrue(result.success)
        assertFalse(CharacterLearningAgenda.canSuggestNext(role, CharacterLearningAgenda.get(role, id)!!))
        assertFalse(CharacterLearningAgenda.prompt(role).contains("tool=learn_topic"))
        assertTrue(CharacterLearningAgenda.prompt(role).contains("真实交流"))
        assertEquals("review", CharacterLearningAgenda.prepareUserRetry(role, id).getString("op"))
        val artifact = "今天的旧版练习笑话草稿"
        val receipt = "old-private-exercise"
        SharedExperienceTimeline.record(receipt, role, "自主学习·私人练习", "角色",
            JSONObject().put("artifact", artifact).put("sourceEvidenceId", result.evidenceId).toString(),
            Instant.now(), source = "learning-practice:$id", triggerExtraction = false,
            evidenceKind = EventEvidenceKind.CharacterStatement)
        assertTrue(CharacterLearningLedger.recordExercise(role, result.evidenceId, receipt, "practice"))
        CharacterLearningAgenda.update(role, id) {
            it.put("status", "practice").put("practiceMode", "text")
                .put("lastAttemptArgs", args(id, "practice"))
        }
        val used = CharacterLearningAgenda.budget(role).used
        val refused = AutonomousLearningRuntime.execute(context, role, args(id, "practice"),
            understand = { _, _ -> error("旧练习操作不能调用模型") })
        assertFalse(refused.success)
        assertEquals(used, CharacterLearningAgenda.budget(role).used)
        assertEquals("review", CharacterLearningAgenda.prepareUserRetry(role, id).getString("op"))
        val recalled = CharacterLearningLedger.context(role, "幽默")
        assertTrue(recalled.contains(artifact))
        assertFalse(recalled.contains("用户真实反馈ID="))
        SharedExperienceTimeline.deleteEvent(receipt)
        assertFalse(CharacterLearningLedger.context(role, "幽默").contains(artifact))
    }

    @Test fun explicitMaterialReviewDoesNotCountAsPrivateExercise() = runBlocking {
        val id = goal().getString("id")
        assertTrue(AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ -> note }).success)
        val review = AutonomousLearningRuntime.execute(context, role, args(id, "review"),
            materialLoader = { _, _ -> error("复习使用同一份材料") },
            understand = { _, _ -> """{"artifact":"回看确认先建立预期再反转","selfAssessment":"仍待真实语境验证"}""" })
        assertTrue(review.summary, review.success)
        val learned = CharacterLearningLedger.context(role, "幽默")
        assertTrue(learned.contains("复习摘要（证据=${review.evidenceId}）"))
        assertFalse(learned.contains("已私人练习"))
        assertFalse(CharacterLearningAgenda.canSuggestNext(role, CharacterLearningAgenda.get(role, id)!!))
    }

    @Test fun curiosityAloneDoesNotQualifyAndUserMotivationsNeedRealQuotes() = runBlocking {
        val physicalTopic = JSONObject().put("op", "study").put("topic", "具身智能")
            .put("question", "机械臂怎样操作现实物品").put("why", "我对它有兴趣")
            .put("valueMotivation", "curiosity").put("sourceEvidenceId", "learning-origin")
        assertTrue(runCatching {
            AutonomousLearningRuntime.execute(context, role, physicalTopic,
                materialLoader = { _, _ -> error("无当前用途的选题不应联网") })
        }.isFailure)
        assertEquals(0, CharacterLearningAgenda.budget(role).used)
        assertTrue(CharacterLearningAgenda.goals(role).isEmpty())
        assertTrue(AutonomousLearningRuntime.capabilityContext(context, role).contains("纯兴趣可用普通搜索/阅读"))

        val complaint = "你这样安慰我，我觉得有点敷衍"
        SharedExperienceTimeline.record("learning-user-complaint", role, "私聊", "用户", complaint, now,
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        val topic = practicalTopic().put("topic", "更自然地安慰")
            .put("question", "怎样先听懂她的真实感受").put("valueMotivation", "relationship_problem")
            .put("sourceEvidenceId", "learning-user-complaint").put("originQuote", "用户并未说过")
        assertTrue(runCatching { CharacterLearningAgenda.start(role, topic, now) }.isFailure)
        assertEquals("relationship_problem", CharacterLearningAgenda.start(role,
            topic.put("originQuote", complaint), now).optString("valueMotivation"))
        assertEquals("user_need", CharacterLearningAgenda.start(role,
            topic.put("topic", "先理解近期困扰").put("valueMotivation", "user_need"), now).optString("valueMotivation"))
        assertEquals("practical_method", goal().optString("valueMotivation"))
    }

    @Test fun materialDeletedWhileModelWorksWithdrawsLateResult() = runBlocking {
        val id = goal().getString("id")
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "study"),
            materialLoader = { _, _ -> material() }, understand = { _, _ ->
                SharedExperienceTimeline.deleteEvent(CharacterLearningAgenda.get(role, id)!!.getString("materialId"))
                note
            })
        assertFalse(result.success)
        assertEquals("", CharacterLearningLedger.context(role, "幽默"))
    }
    @Test fun budgetPauseAndRestartRecoveryDoNotInventCompletion() {
        val id = goal().getString("id")
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .edit().putInt("$role:learning_daily_limit", 0).commit()
        assertTrue(runCatching { CharacterLearningAgenda.begin(context, role, id, now) }.isFailure)
        CharacterLearningAgenda.update(role, id) { it.put("status", "paused") }
        assertEquals("paused", CharacterLearningAgenda.get(role, id, now.plusSeconds(1000))!!.getString("status"))
        CharacterLearningAgenda.update(role, id) { it.put("status", "running").put("startedAt", now.toString()) }
        // Reopen the same durable preferences; expired running work is not success.
        CharacterLearningAgenda::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        CharacterLearningAgenda.initialize(context)
        assertEquals("failed", CharacterLearningAgenda.get(role, id, now.plusSeconds(601))!!.getString("status"))
        assertTrue(CharacterLearningAgenda.prompt(role, now.plusSeconds(602)).contains("上次学习中断"))
        assertEquals("", CharacterLearningLedger.context(role, "幽默"))
    }

    @Test fun anActualXhsReadingCanJoinTheSameLearningGoalWithoutSearchingAgain() = runBlocking {
        val id = goal().getString("id")
        val source = "xhs-read-for-learning"
        SharedExperienceTimeline.record(source, role, "小红书阅读", "外部平台",
            JSONObject().put("title", "短铺垫与反转")
                .put("url", "https://www.xiaohongshu.com/explore/1234567890abcdef12345678")
                .put("text", "作者以一个简短铺垫和一个意外结尾讲解表达方法。")
                .put("discoveryMode", "search").toString(), now,
            source = "xiaohongshu-webview", triggerExtraction = false,
            evidenceKind = EventEvidenceKind.Observation)
        val attached = AutonomousLearningRuntime.execute(context, role,
            args(id, "attach").put("sourceEvidenceId", source),
            materialLoader = { _, _ -> error("已有小红书原文不能再次下载") },
            understand = { _, _ -> error("关联材料时不额外调用模型") })
        assertTrue(attached.summary, attached.success)
        assertEquals("research", CharacterLearningAgenda.get(role, id)!!.optString("status"))
        assertFalse(CharacterLearningLedger.hasInsight(role, source))
        val result = AutonomousLearningRuntime.execute(context, role, args(id, "understand"),
            materialLoader = { _, _ -> error("已有小红书原文不能再次下载") },
            understand = { facts, _ -> assertTrue(facts.contains("简短铺垫")); note })
        assertTrue(result.summary, result.success)
        assertEquals(source, result.evidenceId)
        assertTrue(CharacterLearningLedger.hasInsight(role, source))
        assertEquals("applicable", CharacterLearningAgenda.get(role, id)!!.optString("status"))
        SharedExperienceTimeline.deleteEvent(source)
        assertFalse(CharacterLearningLedger.hasInsight(role, source))
        assertTrue(CharacterLearningAgenda.get(role, id)!!.optString("materialId").isBlank())
    }
}
