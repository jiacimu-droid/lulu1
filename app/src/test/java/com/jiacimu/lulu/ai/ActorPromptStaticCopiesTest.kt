package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CharacterLearningAgenda
import com.jiacimu.lulu.data.CharacterMotiveDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActorPromptStaticCopiesTest {
    @Test fun dialogueAndBatchOnly() {
        assertTrue(ActorPromptStaticCopies.applicable("聊天工具规划", true, false))
        assertTrue(ActorPromptStaticCopies.applicable("后台主动感知", true, false))
        assertFalse(ActorPromptStaticCopies.applicable("电话回复", true, false))
        assertFalse(ActorPromptStaticCopies.applicable("聊天工具规划", false, false))
        assertFalse(ActorPromptStaticCopies.applicable("后台主动感知", true, true))
    }

    @Test fun keepIdentityCopyUnlessTheRetainedProtocolActuallyContainsIt() {
        val guidance = CharacterMotiveDrive.momentGuidance
        val identity = listOf(
            "【生活节奏与未展开的可能性｜软驱动力，不是任务清单】",
            "动态欲求状态和角色原话",
            guidance,
            "自主、胜任与联结是理解具体愿望的线索；合成动态事实",
        ).joinToString("\n")
        val identityOnly = listOf("角色身份" to identity)
        assertEquals(identityOnly, ActorPromptStaticCopies.system(identityOnly))
        val selected = listOf("统一人物协议" to guidance) + identityOnly + ("角色人设" to "保留人设")
        val expected = selected.map { (label, value) ->
            label to if (label == "角色身份") value.replace("\n$guidance", "") else value
        }
        assertEquals(expected, ActorPromptStaticCopies.system(selected))
    }

    @Test fun preserveTheExistingLearningLineWhenItsFullContractIsNotProjected() {
        val guide = "- learn_topic：有当前用途的结构化学习。" + CharacterLearningAgenda.valueRule
        val teaser = "【候选工具调用参数】\n$guide"
        val full = "$guide\n新主题 args={}\n原目标 goalId，今日已用 1/5"
        assertEquals(teaser, ActorPromptStaticCopies.scene(teaser))
        assertEquals(full, ActorPromptStaticCopies.scene(full))
        val lostParameters = "$teaser\n【完整工具】\n$guide\n只有标题"
        assertEquals(lostParameters, ActorPromptStaticCopies.scene(lostParameters))
        val complete = "$teaser\n【完整工具】\n$full"
        assertEquals("【候选工具调用参数】\n【完整工具】\n$full", ActorPromptStaticCopies.scene(complete))
        assertEquals("$complete\n$guide", ActorPromptStaticCopies.scene("$complete\n$guide"))
    }
}
