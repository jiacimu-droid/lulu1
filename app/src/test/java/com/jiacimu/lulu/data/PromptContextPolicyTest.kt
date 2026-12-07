package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PromptContextPolicyTest {
    @Test fun quietAutonomousPulseAvoidsPaidRerankWithoutDisablingNewMessageRecall() {
        assertFalse(PromptContextPolicy.paidRankingFor("后台主动感知", UnifiedMemoryRequest(
            sceneContext = "本轮实际世界状态", taskIntent = "观察并自主决定")))
        assertTrue(PromptContextPolicy.paidRankingFor("后台主动感知", UnifiedMemoryRequest(
            currentInput = "你还记得昨天的事吗？")))
        assertTrue(PromptContextPolicy.paidRankingFor("电话回复", UnifiedMemoryRequest()))
        assertTrue(PromptContextPolicy.paidRankingFor("聊天工具规划",
            UnifiedMemoryRequest(currentInput = "随便聊聊")))
    }

    @Test fun normalChatKeepsASmallBoundedEvidenceWindowWithoutBecomingHeavyweight() {
        val b = PromptContextPolicy.forRequest("聊天工具规划",
            UnifiedMemoryRequest(currentInput = "你看，这只小猫真可爱", sceneContext = "私聊"))
        assertEquals(2_000, b.evidenceCharacters)
        assertTrue(b.memoryCharacters >= 6_000)
        assertTrue(b.workingSetCharacters >= 18_000)
        assertTrue(b.evidenceCharacters < b.memoryCharacters)
        assertTrue(b.memoryCharacters > 0)
        assertTrue(b.recentCharacters > 0)
        assertFalse(b.worldDetails)
        assertFalse(b.richInnerLife)
    }

    @Test fun promisesAndExactQuotesGainOriginalEvidence() {
        val b = PromptContextPolicy.forRequest("聊天工具规划",
            UnifiedMemoryRequest(currentInput = "你上次说过要叫醒我，实际执行了吗？"))
        assertTrue(b.precise)
        assertTrue(b.evidenceCharacters >= 4_000)
        assertTrue(b.richInnerLife)
    }

    @Test fun anOldTopicDoesNotForceDetailedWorldOnEveryNewTurn() {
        val b = PromptContextPolicy.forRequest("聊天工具规划",
            UnifiedMemoryRequest(currentInput = "嗨", recentContext = "昨天我们聊了家具和约定"))
        assertFalse(b.precise)
        assertFalse(b.worldDetails)
    }

    @Test fun longTopMemoryStillGetsPromptSpaceWithoutMutatingOriginal() {
        val hugeText = "一段确实发生的共同经历".repeat(500)
        val long = com.jiacimu.lulu.core.MemoryEntry(
            id = "top", characterId = "role", content = hugeText,
            kind = com.jiacimu.lulu.core.MemoryKind.Fact, source = "test",
            occurredAt = null, createdAt = java.time.Instant.EPOCH,
            strength = 3, pinned = false, canRecallProactively = true,
        )
        val short = long.copy(id = "other", content = "另一条应当保留的真实记忆")
        val result = PromptMemoryRenderer.render(listOf(long, short), 1_400)
        assertTrue(result.contains("一段确实发生"))
        assertTrue(result.contains("另一条应当保留"))
        assertTrue(result.length <= 1_400)
        assertEquals(hugeText, long.content)
    }

    @Test fun worldNeedsExpandOnlyWhenSceneReallyRequiresIt() {
        val meeting = PromptContextPolicy.forRequest("数字世界见面",
            UnifiedMemoryRequest(currentInput = "这个桌子能搬吗"))
        val background = PromptContextPolicy.forRequest("后台主动感知", UnifiedMemoryRequest())
        assertTrue(meeting.worldDetails)
        assertFalse("A quiet autonomous reflection should not copy the full world registry", background.worldDetails)
        assertTrue(PromptContextPolicy.forRequest("后台主动感知",
            UnifiedMemoryRequest(currentInput = "想看看家里的书架能不能移动")).worldDetails)
        assertTrue(meeting.richInnerLife)
        assertTrue(background.evidenceCharacters >= 5_000)
        assertTrue(background.workingSetCharacters >= 26_500)
        assertTrue(meeting.memoryCharacters >= 7_800)
        assertEquals(10, background.recallLimit)
    }
    @Test fun privateAndSoloLivesShareOneRichMemoryTierAndPrioritizeOwnerDialogue() {
        val input = UnifiedMemoryRequest(
            currentInput = "我想再聊聊刚才做的事",
            sceneContext = "普通生活中的当前聊天与自主选择",
        )
        val independent = PromptContextPolicy.forRequest("后台主动感知", input)
        val chatting = PromptContextPolicy.forRequest(
            "后台主动感知", input, hasLiveConversation = true)
        val ordinaryChat = PromptContextPolicy.forRequest("私聊", input)
        assertTrue(independent.richInnerLife)
        assertTrue(chatting.richInnerLife)
        assertTrue(ordinaryChat.richInnerLife)
        assertEquals(independent.recallLimit, chatting.recallLimit)
        assertEquals(independent.recentCharacters, chatting.recentCharacters)
        assertEquals(independent.lexiconCharacters, chatting.lexiconCharacters)
        assertEquals(independent.worldDetails, chatting.worldDetails)
        assertFalse(independent.worldDetails)
        // Speaking with the owner must not reduce how much the person knows.
        assertTrue(chatting.memoryCharacters >= independent.memoryCharacters)
        assertTrue(chatting.evidenceCharacters >= independent.evidenceCharacters)
        assertTrue(chatting.workingSetCharacters >= independent.workingSetCharacters)
        assertTrue(chatting.workingSetCharacters - independent.workingSetCharacters <= 1_000)
        assertEquals(ordinaryChat.memoryCharacters, chatting.memoryCharacters)
        assertEquals(ordinaryChat.workingSetCharacters, chatting.workingSetCharacters)
        val game = PromptContextPolicy.forRequest("游戏 · 方块小岛自主同行", input)
        assertTrue(game.richInnerLife)
        assertEquals(independent.workingSetCharacters, game.workingSetCharacters)
        assertEquals(0, game.recentCharacters)
    }

    @Test fun actualWorldOrPromiseEvidenceCanExpandWithoutChangingTheSharedPerson() {
        val source = "后台主动感知"
        val world = UnifiedMemoryRequest(currentInput = "去数字世界的庭院用真实物品")
        val precise = UnifiedMemoryRequest(currentInput = "你上次答应我的叫醒真正做到了吗？")
        for (conversation in listOf(false, true)) {
            val situated = PromptContextPolicy.forRequest(source, world,
                hasLiveConversation = conversation)
            val verifying = PromptContextPolicy.forRequest(source, precise,
                hasLiveConversation = conversation)
            assertTrue(situated.worldDetails)
            assertTrue(situated.richInnerLife)
            assertTrue(verifying.precise)
            assertEquals(situated.evidenceCharacters, verifying.evidenceCharacters)
            assertEquals(situated.memoryCharacters, verifying.memoryCharacters)
            assertEquals(situated.recentCharacters, verifying.recentCharacters)
            assertEquals(situated.workingSetCharacters, verifying.workingSetCharacters)
        }
    }

    @Test fun nonGameFullActorsKeepIdenticalHistoricalRecallBudget() {
        val request = UnifiedMemoryRequest(
            currentInput = "我在想今天那些真实经历",
            sceneContext = "这个角色本人的当前场景",
            taskIntent = "按已有真实经历独立做决定",
        )
        // All Full decisions retain the complete actor. The owner's game-only
        // optimization is limited to optional historical retrieval; ordinary
        // Full scenes continue to share one budget.
        val realScenes = listOf(
            "后台主动感知",
            "私聊",
            "聊天工具规划",
            "群聊本人发言",
            "朋友圈独立感知",
            "数字世界见面",
            "数字世界居民交流",
            "一起看",
            "原住民个人日程到点",
        )
        val budgets = realScenes.map { scene ->
            PromptContextPolicy.forRequest(
                scene, request, fullCharacterDecision = true,
            )
        }
        val first = budgets.first()
        budgets.forEachIndexed { index, actual ->
            assertEquals(realScenes[index], first.recallLimit, actual.recallLimit)
            assertEquals(realScenes[index], first.memoryCharacters, actual.memoryCharacters)
            assertEquals(realScenes[index], first.evidenceCharacters, actual.evidenceCharacters)
            assertEquals(realScenes[index], first.recentCharacters, actual.recentCharacters)
            assertEquals(realScenes[index], first.lexiconCharacters, actual.lexiconCharacters)
            assertEquals(realScenes[index], first.workingSetCharacters, actual.workingSetCharacters)
            assertTrue(realScenes[index], actual.richInnerLife)
            assertEquals(30_000, actual.workingSetCharacters)
        }
        // Distinct actual scenes can require different authoritative world
        // inventories; this is not a second personality or a different memory tier.
        assertFalse(budgets.first().worldDetails)
        assertTrue(budgets[5].worldDetails)
        // A real new owner message cannot lower the person's memory.
        assertEquals(first, PromptContextPolicy.forRequest(
            "后台主动感知", request, hasLiveConversation = true,
            fullCharacterDecision = true))
    }

    @Test fun phoneAndPrivateChatShareCognitiveSchemaAndRecallBudget() {
        val request = UnifiedMemoryRequest(currentInput = "今天想一起聊聊")
        val sources = listOf("电话回复", "聊天工具规划", "后台主动感知")
        val budgets = sources.map {
            PromptContextPolicy.forRequest(it, request, fullCharacterDecision = true)
        }
        assertEquals(1, budgets.distinct().size)
        assertEquals(30_000, budgets.first().workingSetCharacters)
        for (signal in listOf<Boolean?>(null, false, true)) {
            val projected = budgets.map { PromptContextPolicy.actorRecallBudget(it, 90_000L, signal) }
            assertEquals(1, projected.distinct().size)
        }
        val contracts = sources.map(ActorTurnProtocol::primaryActorContract)
        assertEquals(1, contracts.distinct().size)
        assertTrue(contracts.first().contains("appraisal.privateIdeas"))
        assertTrue(contracts.first().contains("commitmentChanges"))
        assertTrue(contracts.first().contains("真实工具"))
        // All scenes temporarily share STANDARD tier under the unified architecture.
        assertEquals(ActorSpeedTier.STANDARD, ActorTurnProtocol.speedTier("电话回复"))
        assertEquals(ActorSpeedTier.STANDARD, ActorTurnProtocol.speedTier("聊天工具规划"))
        assertEquals(ActorSpeedTier.STANDARD, ActorTurnProtocol.speedTier("游戏 · 快艇骰子本人决策"))
        assertEquals(contracts.first(), ActorTurnProtocol.primaryActorContract("群聊本人发言"))
    }

    @Test fun decisionFallbackDoesNotConfuseNoRouteWithAnEmptyShortlist() {
        val allowed = setOf("look_camera", "capture_screen")
        assertEquals(allowed, ActorTurnProtocol.offeredCapabilities(allowed, null))
        assertEquals(emptySet<String>(), ActorTurnProtocol.offeredCapabilities(allowed, emptySet()))
        assertEquals(setOf("look_camera"), ActorTurnProtocol.offeredCapabilities(
            allowed, setOf("look_camera", "retired_tool")))
        assertEquals(2_400, ActorTurnProtocol.sceneEvidenceCharacters(allowed, true))
        assertEquals(Int.MAX_VALUE, ActorTurnProtocol.sceneEvidenceCharacters(null, true))
        assertEquals(Int.MAX_VALUE, ActorTurnProtocol.sceneEvidenceCharacters(allowed, false))
    }

    @Test fun realGameActorSharesUnifiedFullActorRecallTier() {
        val request = UnifiedMemoryRequest(
            currentInput = "我们刚刚结束了上一局，现在一起玩这个",
            sceneContext = "同一人正在和主人继续玩游戏",
        )
        listOf("游戏", "游戏 · 海龟汤同伴推理", "游戏 · 快艇骰子本人决策",
            "游戏 · 迷雾摸金自主同行").forEach { scene ->
            val budget = PromptContextPolicy.forRequest(scene, request, fullCharacterDecision = true)
            assertEquals(10, budget.recallLimit)
            assertEquals(11_000, budget.memoryCharacters)
            assertEquals(6_500, budget.evidenceCharacters)
            assertEquals(4_000, budget.lexiconCharacters)
            assertEquals(30_000, budget.workingSetCharacters)
            assertEquals(0, budget.recentCharacters)
            assertTrue(budget.richInnerLife)
            assertFalse(budget.worldDetails)
        }
        // These same actors still use the normal full-evidence tier for a
        // direct request to verify an old promise, instead of dropping proof.
        val exact = PromptContextPolicy.forRequest(
            "游戏 · 海龟汤同伴推理",
            UnifiedMemoryRequest(currentInput = "你上次答应的事，实际执行了吗？"),
            fullCharacterDecision = true)
        assertTrue(exact.precise)
        assertEquals(30_000, exact.workingSetCharacters)
        assertEquals(16, exact.recallLimit)
        assertEquals(0, exact.recentCharacters)
    }

    @Test fun sharedActorStillExpandsSourceEvidenceWhenActualPromiseMustBeChecked() {
        val request = UnifiedMemoryRequest(
            currentInput = "你答应过的那次电话，实际完成了吗？")
        listOf("后台主动感知", "电话回复", "游戏 · 方块小岛自主同行").forEach { scene ->
            val budget = PromptContextPolicy.forRequest(
                scene, request, fullCharacterDecision = true)
            assertTrue(budget.precise)
            assertTrue(budget.richInnerLife)
            assertEquals(6_500, budget.evidenceCharacters)
            assertEquals(11_000, budget.memoryCharacters)
            assertEquals(4_000, budget.lexiconCharacters)
            // Owner-configured recent turns are complete and outside the work set.
            assertEquals(0, budget.recentCharacters)
            assertEquals(30_000, budget.workingSetCharacters)
        }
    }

    @Test fun sharedLifeUsesOneBalancedBudgetAndNeverChargesForRecentTurns() {
        val request = UnifiedMemoryRequest(currentInput = "想跟你随便聊聊")
        val channels = listOf("私聊", "后台主动感知", "群聊本人发言",
            "数字世界见面")
        val configured = channels.map {
            PromptContextPolicy.forRequest(it, request, fullCharacterDecision = true)
        }
        configured.forEach { budget ->
            assertEquals(30_000, budget.workingSetCharacters)
            assertEquals(11_000, budget.memoryCharacters)
            assertEquals(6_500, budget.evidenceCharacters)
            assertEquals(4_000, budget.lexiconCharacters)
            assertEquals(0, budget.recentCharacters)
            assertEquals(10, budget.recallLimit)
            assertFalse(budget.precise)
        }
    }

    @Test fun explicitEvidenceRecallUsesTheSameExpandedBudgetInEveryFullActorScene() {
        val sources = listOf("私聊", "后台主动感知", "电话回复", "游戏 · 迷雾摸金")
        val budgets = sources.map { source ->
            PromptContextPolicy.forRequest(source,
                UnifiedMemoryRequest(currentInput = "能核对一下当时的原话吗？"),
                fullCharacterDecision = true)
        }
        budgets.forEach { budget ->
            assertEquals(16, budget.recallLimit)
            assertEquals(30_000, budget.workingSetCharacters)
            assertEquals(11_000, budget.memoryCharacters)
            assertEquals(6_500, budget.evidenceCharacters)
            assertEquals(0, budget.recentCharacters)
            assertTrue(budget.precise)
        }
    }

    @Test fun alreadySentSceneEvidenceDoesNotPolluteRecallQuery() {
        val normal = UnifiedMemoryRequest(
            currentInput = "还记得我们约好的事吗？",
            recentContext = "昨天说过明天提醒",
            taskIntent = "按实际经历决定",
        )
        val alreadySent = normal.copy(
            alreadyPresentedEvidence = "这里是已经作为本轮场景发送的另一份原始记录")
        assertEquals(normal.retrievalQuery(), alreadySent.retrievalQuery())
    }

}
