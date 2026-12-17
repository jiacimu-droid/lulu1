package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.LuluSticker
import com.jiacimu.lulu.StickerLibraryStore
import com.jiacimu.lulu.ai.ToolDecision
import org.json.JSONArray
import org.json.JSONObject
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
class PromptLosslessSlimmingTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Before
    fun init() {
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        DigitalLifeProfileStore.initialize(app)
        DigitalWorldExpansionStore.initialize(app)
        DigitalWorldStore.initialize(app)
        ResidentSocialMailbox.initialize(app)
        MomentsStore.initialize(app)
        CharacterFriendRequests.initialize(app)
        CharacterInnerLifeStore.initialize(app)
    }

    @Test
    fun onDemandDecisionInstructionDropsUnselectedToolProtocolsAndRestoresSelectedOnes() {
        val role = "slimming-role"
        val full = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = null, supportsAudioTags = true)
        val routedEmpty = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = emptySet(), supportsAudioTags = false)

        // Substantial static reduction when ToolDecision selects no tools and TTS has no audio tags.
        assertTrue("Expected >= 4000 char reduction, got ${full.length} -> ${routedEmpty.length}",
            full.length - routedEmpty.length >= 4_000)

        // Unselected tool protocols are omitted.
        assertFalse(routedEmpty.contains("build_home_item"))
        assertFalse(routedEmpty.contains("start_call"))
        assertFalse(routedEmpty.contains("start_study_watch"))
        assertFalse(routedEmpty.contains("send_character_message"))
        assertFalse(routedEmpty.contains("【开放式 Audio Tags】"))

        // Core living-human continuity & structured decision mechanics remain intact.
        assertTrue(full.contains(continuingLifeDecisionGuide))
        assertTrue(full.contains(sharedFullLifeDecisionGuide))
        assertTrue(routedEmpty.contains("【同一人的连续私聊决定】"))
        assertTrue(routedEmpty.contains("appraisal.pendingConcerns"))

        // Selecting start_call (e.g. via ToolDecision or expandCapabilities) immediately restores call protocol only.
        val routedCall = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = setOf("start_call"), supportsAudioTags = false)
        assertTrue(routedCall.contains("start_call"))
        assertTrue(routedCall.contains("mediaMode"))
        assertFalse(routedCall.contains("build_home_item"))
        assertFalse(routedCall.contains("start_study_watch"))

        // Tool-free affordance wrapper collapses cleanly to empty string.
        val emptyAffordance = AutonomousAffordanceContext.render(
            digital = true, location = "home:$role", books = emptyList(), groups = emptyList(),
            selectedTools = emptySet(),
        )
        assertEquals("", emptyAffordance)
    }

    @Test
    fun gatewayDeduplicatedPrivateInstructionRemovesDuplicatePlayfulEssayAndBreaksStiffInertia() {
        val standalone = privateConversationInstruction("今晚吃啥", "上一轮在聊晚饭", gatewayExpressionIncluded = false)
        val dedup = privateConversationInstruction("今晚吃啥", "上一轮在聊晚饭", gatewayExpressionIncluded = true)

        assertTrue(standalone.length - dedup.length >= 180)
        assertTrue(dedup.contains("text 会原样进入聊天气泡"))
        assertTrue(dedup.contains("主导交流动作"))
        assertTrue(dedup.contains("appraisal.expression"))
        assertTrue(dedup.contains("不模仿旧口吻"))
        assertFalse(dedup.contains("不要只在 mood 里写心情"))
    }

    @Test
    fun runtimePrinciplesStayUnderBudgetAndCompactCommitmentGuidesPreserveSchemas() {
        assertTrue("runtimePrinciples must stay < 3000 chars, was ${CharacterDecisionProtocol.runtimePrinciples.length}",
            CharacterDecisionProtocol.runtimePrinciples.length < 3_000)

        val fullCommit = onlineTurnCommitmentInstruction(compact = false)
        val compactCommit = onlineTurnCommitmentInstruction(compact = true)
        val fullLife = onlineTurnLifeInstruction(compact = false)
        val compactLife = onlineTurnLifeInstruction(compact = true)
        assertTrue((fullCommit.length + fullLife.length) - (compactCommit.length + compactLife.length) >= 1_200)
        assertTrue(compactCommit.contains("commitmentChanges"))
        assertTrue(compactCommit.contains("start_call"))
        assertTrue(compactCommit.contains("targetTaskId"))
        assertTrue(compactLife.contains("lifeChanges"))
        assertTrue(compactLife.contains("sourceEventId"))
        assertTrue(compactLife.contains("evidenceQuote"))
    }

    @Test
    fun wantsDeepMemoryRequiresStrongSignalAndDoesNotFalseTriggerOnEverydayAffect() {
        val baseMaterials = ToolDecision.materialQuestions.keys.associate { "material_$it" to 0.10 }
        val casualEmotional = ToolDecision.routeFromScores(
            baseMaterials + mapOf(
                "cognition_deliberation" to 0.30,
                "cognition_deep_memory" to 0.45,
                "cognition_affect_salience" to 0.80,
                "cognition_spontaneous_chat" to 0.60,
                "cognition_temporal_horizon" to 0.20,
                "cognition_model_update" to 0.20,
            ),
            setOf("web_search"), emptyList(),
        )
        assertFalse("Everyday emotional chat (deep_memory=0.45) must not force 30k working set",
            casualEmotional.wantsDeepMemory)

        val trueRecall = ToolDecision.routeFromScores(
            baseMaterials + mapOf(
                "cognition_deliberation" to 0.30,
                "cognition_deep_memory" to 0.65,
                "cognition_affect_salience" to 0.20,
                "cognition_spontaneous_chat" to 0.20,
                "cognition_temporal_horizon" to 0.20,
                "cognition_model_update" to 0.20,
            ),
            setOf("web_search"), emptyList(),
        )
        assertTrue(trueRecall.wantsDeepMemory)
    }

    @Test
    fun casualWorkingSetKeepsSpokenTurnsVerbatimWhileBoundingRawNonSpeechToolLogs() {
        val at = Instant.parse("2026-12-01T06:00:00Z")
        val speech = SharedTimelineEvent(
            id = "speech-1", characterId = "role-recent", channel = "私聊",
            speaker = "用户", content = "完整私聊开头：" + "真实对话原文".repeat(300) + "结尾纠正不能丢",
            occurredAt = at, source = "message", sessionId = "private-chat",
            evidenceKind = EventEvidenceKind.UserStatement,
        )
        val hugeToolLog = SharedTimelineEvent(
            id = "tool-log-1", characterId = "role-recent", channel = "网页检索",
            speaker = "工具回执", content = "超长网页正文抓取结果：".repeat(400),
            occurredAt = at.plusSeconds(10), source = "tool-router", taskId = "task-web-1",
            evidenceKind = EventEvidenceKind.ToolResult,
        )
        val turns = RecentSemanticTimeline.select(listOf(speech, hugeToolLog), 15)
        val casualBudget = PromptContextBudget(24, 6_500, 3_000, 0, false, true, 2_500, precise = false, workingSetCharacters = 12_000)
        val casual = MemoryWorkingSet.assemble(
            UnifiedMemoryContext(characterId = "role-recent", recentEvents = listOf(speech, hugeToolLog), recentTurns = turns),
            emptyList(), emptyList(), casualBudget, "",
        )
        val recentText = casual.sections[MemoryWorkingSet.RECENT].orEmpty()
        assertTrue("Spoken turn must stay 100% verbatim", recentText.contains("结尾纠正不能丢"))
        assertTrue("Non-speech tool log should be bounded on casual turns (got ${recentText.length})",
            recentText.length < speech.content.length + 1_600)

        val precise = MemoryWorkingSet.assemble(
            UnifiedMemoryContext(characterId = "role-recent", recentEvents = listOf(speech, hugeToolLog), recentTurns = turns),
            emptyList(), emptyList(), casualBudget.copy(precise = true), "",
        )
        val preciseText = precise.sections[MemoryWorkingSet.RECENT].orEmpty()
        assertTrue(preciseText.contains("结尾纠正不能丢"))
        assertTrue(preciseText.contains("eventId=${hugeToolLog.id}@${hugeToolLog.revision}"))
        assertTrue(preciseText.contains("超长网页正文抓取结果"))
        assertTrue("Raw tool payload stays out of the fixed recent preview",
            !preciseText.contains(hugeToolLog.content))
    }

    @Test
    fun perceptionRenderAndInnerLifeUnfocusedMotivesStayBoundedUnderRouting() {
        val role = "bounded-perception-role-${UUID.randomUUID().toString().take(6)}"
        val now = Instant.parse("2026-12-01T06:00:00Z")
        val events = (1..12).map { i ->
            SharedTimelineEvent(
                id = "obs-$i", characterId = role, channel = "数字世界",
                speaker = "系统", content = "第${i}条较长观察记录内容".repeat(45),
                occurredAt = now.plusSeconds(i.toLong()), source = "digital-world",
                evidenceKind = EventEvidenceKind.Observation,
            )
        }
        val fullObs = CharacterPerceptionContext.render(role, events)
        val boundedObs = CharacterPerceptionContext.render(role, events, maxTotalCharacters = 2_400)
        assertTrue("Expected bounded perception <= 2500 chars, got ${boundedObs.length} (full=${fullObs.length})",
            boundedObs.length <= 2_500 && boundedObs.length < fullObs.length / 2)
        assertTrue(boundedObs.contains("evidenceId=obs-12"))

        CharacterInnerLifeStore.clear(role)
        val distinctAims = listOf(
            "整理书架并把常看的散文放到顺手位置",
            "学做焦糖布丁和低糖小点心",
            "给阳台多肉换盆并记录浇水周期",
            "写完周末短途散步路线清单",
            "研究手冲咖啡水温与研磨度差别",
            "挑一部口碑不错的老电影晚上看",
            "画一张橘猫打盹的轻速写草图",
            "查清楚明天降温幅度和通勤穿搭",
        )
        distinctAims.forEachIndexed { i, aim ->
            CharacterInnerLifeStore.observe(
                role, "ev-motive-$i", "测试独立目标$i",
                JSONObject().put("motives", JSONArray().put(JSONObject()
                    .put("op", "start")
                    .put("aim", aim)
                    .put("why", "这是关于「$aim」的详细背景缘由说明文字".repeat(3))
                    .put("successCondition", "需要核实关于「$aim」的明确完成依据与真实反馈条件".repeat(2))
                    .put("blocker", "当前推进「$aim」存在的若干阻碍因素说明".repeat(2))
                    .put("strategyIfStalled", "推进「$aim」效果不佳时可切换的备选策略说明".repeat(2))
                    .put("targetAt", now.plusSeconds(3600L * (i + 1)).toString()))),
                now = now.plusSeconds(i.toLong()),
            )
        }
        val fullInner = CharacterInnerLifeStore.context(role, now = now.plusSeconds(20), attention = null)
        val routedInner = CharacterInnerLifeStore.context(role, now = now.plusSeconds(20), attention = emptySet())
        assertTrue("Expected routed inner life (${routedInner.length}) significantly smaller than full (${fullInner.length})",
            routedInner.length < fullInner.length * 2 / 3)
        assertTrue(routedInner.contains("查清楚明天降温幅度和通勤穿搭"))
    }

    @Test
    fun compactStickerPromptPreservesIdsAndMeaningWhileCuttingVerboseOverhead() {
        val stickers = (1..5).map { idx ->
            LuluSticker(
                id = "stk-$idx",
                uri = "content://stickers/$idx",
                name = "开心小猫$idx",
                favorite = idx == 1,
                pack = "默认表情",
                visualDescription = "一只圆滚滚的橘猫举着爪子开心转圈圈，周围飘着小星星和爱心特效，画面线条干净柔和、背景是浅米色暖光，表情带一点得意又有点想求夸夸的感觉。".repeat(3),
                usageHint = "表示特别开心、撒娇或者顺嘴夸对方的时候使用，适合轻松接梗和互动场景",
            )
        }
        val verbose = StickerLibraryStore.prompt(stickers, compact = false)
        val compact = StickerLibraryStore.prompt(stickers, compact = true)

        assertTrue("Expected compact sticker prompt to be significantly shorter (${verbose.length} -> ${compact.length})",
            compact.length < verbose.length * 2 / 3)
        stickers.forEach { sticker ->
            assertTrue(compact.contains("stickerId=${sticker.id}"))
            assertTrue(compact.contains(sticker.name))
        }
        assertTrue(compact.contains("收藏"))
    }

    @Test
    fun compactWorldAndSocialAuthorityStayLeanAndTruthful() {
        val actor = MigratedDomainStores.characters.create("瘦身角色-${UUID.randomUUID().toString().take(6)}")
        val friend = MigratedDomainStores.characters.create("瘦身好友-${UUID.randomUUID().toString().take(6)}")
        DigitalLifeProfileStore.registerNewLife(actor.characterId, actor.displayName, "数字生命", Instant.now())
        DigitalLifeProfileStore.registerNewLife(friend.characterId, friend.displayName, "数字生命", Instant.now())
        assertTrue(MomentFriendAccess.setFriends(actor.characterId, friend.characterId, true))

        val compactWorld = PromptContextPolicy.compactWorld(actor.characterId)
        val briefWorld = PromptContextPolicy.briefWorld(actor.characterId)
        assertTrue("briefWorld (${briefWorld.length}) should be shorter than compactWorld (${compactWorld.length})",
            briefWorld.length < compactWorld.length)
        assertTrue(briefWorld.contains("数字世界现况"))
        assertTrue(briefWorld.contains("不编造物品或碰面"))

        val fullSocial = CharacterEverydaySocialContext.currentSocialAuthority(actor.characterId)
        val compactSocial = CharacterEverydaySocialContext.compactSocialAuthority(actor.characterId)
        assertTrue("compactSocial (${compactSocial.length}) should be much shorter than fullSocial (${fullSocial.length})",
            compactSocial.length < fullSocial.length / 2)
        assertTrue(compactSocial.contains("本人当前确认QQ好友"))
        assertTrue(compactSocial.contains(friend.characterId))
        assertTrue(compactSocial.contains("未列出人物不自称好友"))
    }

    @Test
    fun elasticRecallBudgetContractsOnCasualTurnsAndExpandsToFullOnDeepMemory() {
        val base = PromptContextPolicy.forRequest("后台主动感知", UnifiedMemoryRequest())
        // ToolDecision OFF (null): legacy behavior untouched.
        assertEquals(18_000, PromptContextPolicy.actorRecallBudget(base, 20_000, deepMemorySignal = null).workingSetCharacters)
        // ToolDecision ON + casual turn (false): contracts cleanly to 12,000 without touching core/recent 15 turns.
        assertEquals(12_000, PromptContextPolicy.actorRecallBudget(base, 20_000, deepMemorySignal = false).workingSetCharacters)
        assertEquals(8_000, PromptContextPolicy.actorRecallBudget(base, 160_000, deepMemorySignal = false).workingSetCharacters)
        // ToolDecision ON + deep memory needed (true): unlocks full 30,000 recall capacity!
        val deep = base.copy(precise = true, workingSetCharacters = 30_000)
        assertEquals(30_000, PromptContextPolicy.actorRecallBudget(deep, 20_000, deepMemorySignal = true).workingSetCharacters)
        assertEquals(16_000, PromptContextPolicy.actorRecallBudget(deep, 160_000, deepMemorySignal = true).workingSetCharacters)
    }

    @Test fun repeatedResponsibilityReceiptTextIsInternedWithoutMergingTasks() {
        val same = "已进行客观复查；原始行动和目标达成仍须各自核实，不能因为同样的回执文字而把不同任务当作同一个结果"
        val different = same + "；新证据尚未确认"
        val input = listOf(same, different, same, "", same, same)
        val view = ActiveCommitmentReceiptProjection.render(input)
        assertTrue(view.legend.contains("各任务回执及证据仍独立"))
        assertEquals(input.size, view.rows.size)
        assertEquals("同文R1", view.rows[0])
        assertEquals(view.rows[0], view.rows[2])
        assertEquals(view.rows[0], view.rows[4])
        assertEquals(view.rows[0], view.rows[5])
        assertEquals(different, view.rows[1])
        assertEquals("", view.rows[3])
        assertTrue(view.legend.contains("同文R1=$same"))
        assertTrue(view.legend.length + view.rows.sumOf { it.length } < input.sumOf { it.length })
    }

    @Test fun uniqueOrShortReceiptTextStaysVerbatim() {
        val rows = listOf("待核实", "待核实", "不同结果", "")
        val view = ActiveCommitmentReceiptProjection.render(rows)
        assertEquals("", view.legend)
        assertEquals(rows, view.rows)
    }

}
