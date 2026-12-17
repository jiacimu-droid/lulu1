package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CharacterLearningAgenda
import com.jiacimu.lulu.data.CharacterMotiveDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActorPromptStaticCopiesTest {
    @Test fun contextCompilerPreservesActualSourcesAndRechecksFallback() {
        val rule = com.jiacimu.lulu.data.CharacterThoughtActionHandoff.runtimeGuidance
        val body = listOf("【本人已有的未竟事 → 本轮可选行动】",
            "若真想推进，选择本轮action/steps或真实未来安排，并关联准确ID；",
            rule, "想稍后做时，在本轮steps选择tool=plan_personal_activity，args={}",
            "真实用户信息与任务ID不得改写").joinToString("\n")
        val sections = listOf("统一人物协议" to rule, "角色人设" to "原始人格全文",
            "未完成责任" to "taskId=keep;status=WaitingForFeedback")
        val compiler = ActorContextCompiler("聊天工具规划", true, false)
        val normal = compiler.compile(sections, body)
        assertEquals(sections, normal.sections)
        assertEquals(body.replace("\n$rule", ""), normal.scene)
        assertTrue(normal.removedCharacters > 0)
        val reduced = compiler.compile(sections.drop(1), body)
        assertEquals(body, reduced.scene)
        assertEquals(0, reduced.removedCharacters)
        assertEquals(body, ActorContextCompiler("电话回复", true, false).compile(sections, body).scene)
        assertEquals(body, ActorContextCompiler("聊天工具规划", false, false).compile(sections, body).scene)
    }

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
