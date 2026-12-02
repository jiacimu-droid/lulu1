package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class ConversationDominantImpulseTest {
    @Test fun lexicalCasualCueNeverInjectsCharacterLines() {
        val guide = ConversationDominantImpulse.planningGuidance("喂")
        assertTrue(guide.contains("主导交流动作"))
        assertTrue(guide.contains("复杂求助"))
        assertFalse(guide.contains("怎么啦宝宝？"))
        assertFalse(guide.contains("歪？"))
        assertEquals(guide, ConversationDominantImpulse.planningGuidance("求救"))
    }

    @Test fun seriousOrSubstantiveUserRequestsAreNotGivenCuteSamples() {
        assertFalse(ConversationDominantImpulse.planningGuidance("我很难受").contains("歪？"))
        assertFalse(ConversationDominantImpulse.planningGuidance(
            "请详细分析六个方案各自的优缺点和风险").contains("歪？"))
        assertTrue(ConversationDominantImpulse.causalRule.contains("复杂求助"))
    }

    @Test fun oneCommonDecisionMaintainsPluralThoughtsAndMultiActionSupport() {
        assertTrue(CharacterDecisionProtocol.causalPrinciples.contains("并存的私人想法与心声有不同职责"))
        assertTrue(CharacterDecisionProtocol.causalPrinciples.contains("action/text/sideActions"))
        assertTrue(ConversationDominantImpulse.expressionRule.contains("speechIntent / dialogueMove"))
    }

    @Test fun onlineChatUsesTheSameShortTurnSelectionGuidance() {
        val privateChat = privateConversationInstruction("宝宝？", "上条在讨论头像")
        assertFalse(privateChat.contains("怎么啦宝宝？"))
        assertTrue(privateChat.contains("主导交流动作"))
        assertTrue(privateChat.contains("text 会原样进入聊天气泡"))
    }
}
