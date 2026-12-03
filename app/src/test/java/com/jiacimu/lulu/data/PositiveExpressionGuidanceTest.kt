package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

/** Contracts for the actual prompt sections, independent of superseded examples and headings. */
class PositiveExpressionGuidanceTest {
    @Test fun privateDecisionAndRenderingAllowFollowUpsWithoutImposingABubbleQuota() {
        val planner = CharacterExpressionGuide.forGeneration("普通聊天")
        val renderer = CharacterExpressionGuide.forGeneration("聊天表达渲染")

        for (prompt in listOf(planner, renderer)) {
            assertTrue(prompt.contains(CharacterExpressionGuide.livingLanguagePrinciples))
            assertTrue(prompt.contains("不必等待新回复"))
            assertTrue(prompt.contains("对方的反应以真实消息为准"))
            assertTrue(prompt.contains("各是一个 bubbles 元素"))
            assertTrue(prompt.contains("不硬拆、不凑整句或标点"))
            assertTrue(prompt.contains("必要答案、条件、否定与不确定性完整保留"))
            assertTrue("Keep common expression guidance compact", prompt.length <= 1200)
            assertFalse(prompt.contains("最多回复"))
        }
    }

    @Test fun sharedTurnTakingCanBeOmittedWithoutLosingBubbleContract() {
        for (source in listOf("普通聊天", "聊天表达渲染")) {
            val reduced = CharacterExpressionGuide.forGeneration(source, includeTurnTaking = false)
            assertTrue(reduced.contains(CharacterExpressionGuide.livingLanguagePrinciples))
            assertFalse(reduced.contains(CharacterExpressionGuide.casualChatRhythm))
            assertTrue(reduced.contains("必要答案、条件、否定与不确定性完整保留"))
        }
    }

    @Test fun worldbookSupportsThePlannerAndRendererFollowsSelectedMeaning() {
        val planner = CharacterExpressionGuide.forGeneration("普通聊天")
        val renderer = CharacterExpressionGuide.forGeneration("聊天表达渲染")
        assertEquals(1, planner.split(CharacterExpressionGuide.personalityOrigin).size - 1)
        assertTrue(planner.contains("世界书提供背景，不替代人格"))
        assertTrue(renderer.contains("承接本轮已选的交流意图、立场与感受"))
        assertTrue(renderer.contains("必要答案、条件、否定与不确定性完整保留"))
        assertTrue(renderer.contains(CharacterExpressionGuide.rendererInstruction))
        assertFalse(renderer.contains("重新选择行动"))
    }

    @Test fun deliveryChannelsRetainActualMediumAndPrivacyRules() {
        val group = CharacterExpressionGuide.channelNote(CharacterSpeechChannel.GROUP_CHAT)
        val phone = CharacterExpressionGuide.channelNote(CharacterSpeechChannel.PHONE)
        val privateChat = CharacterExpressionGuide.channelNote(CharacterSpeechChannel.PRIVATE_CHAT)
        assertTrue(group.contains("各自按性格"))
        assertTrue(group.contains("不泄露私密经历"))
        assertTrue(phone.contains("低延迟、可打断"))
        assertTrue(privateChat.contains("想起什么再发一条"))
        CharacterSpeechChannel.entries.forEach {
            val prompt = CharacterExpressionGuide.channelNote(it)
            assertFalse(prompt.contains("必须温柔"))
            assertFalse(prompt.contains("必须幽默"))
            assertFalse(prompt.contains("每泡必须完整"))
        }
    }

    @Test fun formalGameTurnsAndSubstantiveRequestsKeepRoomForNormalSpeech() {
        val prompt = CharacterExpressionGuide.forGeneration("游戏")
        assertTrue(prompt.contains("游戏遵守实际轮次"))
        assertTrue(prompt.contains("复杂问题、多项需求可充分讲清"))
        assertTrue(prompt.contains("认真答疑、创作和故事充分展开"))
        assertFalse(prompt.contains("每条不超过"))
    }

    @Test fun spontaneousAndReflectiveRepliesHaveTheSameOwnerWithoutKeywordSamples() {
        val plan = ConversationDominantImpulse.planningGuidance("真的吗")
        val render = ConversationDominantImpulse.expressionRule
        assertEquals(plan, ConversationDominantImpulse.planningGuidance("请完整讲解法律问题"))
        assertFalse(plan.contains("真的吗"))
        assertTrue(plan.contains("直觉反应与审慎回应，都出自同一人物"))
        assertTrue(plan.contains("不必每轮推演"))
        assertTrue(plan.contains("复杂求助"))
        assertTrue(plan.contains("保留权限、真实事实和完整答案"))
        assertTrue(render.contains("短反应保持轻快"))
        assertTrue(render.contains("保留事实、条件与分寸"))
    }

    @Test fun onlineChatSchemaSeparatesPrivateIdeasFromRoleAuthoredBubbleCount() {
        val prompt = proactiveDecisionInstruction("style-example-check", directPrivateChat = true)
        assertTrue(prompt.contains("message 用 text 或按本人真实打字停顿填写 bubbles"))
        assertTrue(prompt.contains("气泡可是一声反应、半句或完整意思"))
        assertTrue(prompt.contains("无数量配额"))
        assertTrue(prompt.contains("appraisal.privateIdeas"))
        assertTrue(spontaneousInnerVoiceGuide.contains("无新变化就留空"))
        assertFalse(prompt.contains("bubbles=[{\"text\":\"第一句\""))
    }

    @Test fun optionalHumanSpeechTechniquesAreSharedWithoutBecomingCharacterScripts() {
        val sources = listOf("普通聊天", "后台主动感知", "群聊", "普通电话", "视频电话",
            "见面", "聊天表达渲染", "聊天表达自然度修复", "工具结果·聊天自然表达修复",
            CharacterExpressionGuide.PHONE_INTENT_RENDERING)
        for (source in sources) {
            val prompt = CharacterExpressionGuide.forGeneration(source)
            assertEquals(source, 1, prompt.split(CharacterExpressionGuide.subtextPrinciples).size - 1)
            assertTrue(source, prompt.contains("随本人取用，不是每轮清单"))
            assertTrue(source, prompt.contains("也允许坦率直说"))
            assertTrue(source, prompt.contains("不为制造反差而假装嫌弃"))
            assertTrue(source, prompt.contains("认真求答、重要约定与边界要说清"))
            assertTrue(source, prompt.contains("不总把焦点放在对方身上"))
            assertTrue(source, prompt.contains("避免连续多轮复用相同起手式"))
            assertTrue(source, prompt.contains("保留本人有辨识度的口癖"))
            assertTrue(source, prompt.contains("有意义的复述、确认或回调"))
            assertTrue(source, prompt.contains("不为求变化而变人设"))
            assertTrue(source, prompt.contains("误会就澄清"))
            assertTrue(source, prompt.contains("不作词表硬禁"))
            assertTrue(source, prompt.contains("不套共情—转折—建议或首尾总结模板"))
            assertTrue(source, prompt.contains("确有来源的旧梗"))
            assertTrue(source, prompt.contains("虚构示范，只学原理，不照抄"))
            assertTrue(source, prompt.contains("示例不是人设、真实经历或固定台词"))
            assertTrue(source, prompt.contains("行动成败以真实回执为准"))
            if (source == CharacterExpressionGuide.PHONE_INTENT_RENDERING) {
                assertFalse(source, prompt.contains(CharacterExpressionGuide.livingLanguagePrinciples))
                assertTrue(source, prompt.contains("实时通话优先低延迟、可打断"))
            } else {
                assertTrue(source, prompt.contains("先发本能反应，再补充、拐弯或改口，也可一泡说完"))
                assertTrue(source, prompt.contains("必要答案、条件、否定与不确定性完整保留"))
            }
        }
    }
}
