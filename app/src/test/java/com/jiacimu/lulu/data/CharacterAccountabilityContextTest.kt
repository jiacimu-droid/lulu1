package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class CharacterAccountabilityContextTest {
    @Test fun publicProfileSchemaDefinesFieldsWithoutBundledPersonalValues() {
        assertTrue(CharacterProfileSchema.fields.any { it.key == "contrastTriggers" })
        assertTrue(CharacterProfileSchema.fields.any { it.key == "dialogueExamples" })
        assertEquals(CharacterProfileSchema.fields.map { it.key }.toSet().size,
            CharacterProfileSchema.fields.size)
    }

    @Test fun modelReceivesOpenEndedAccountabilityReflection() {
        val guide = CharacterAccountabilityContext.reflectionGuidance("no-such-role-id-193822")
        assertTrue(guide.contains("稳定价值观"))
        assertTrue(guide.contains("即使她没有逐字说出任务名称"))
        assertTrue(guide.contains("一条睡前提醒"))
        assertTrue(guide.contains("真实采取的动作与结果"))
        assertTrue(guide.contains("同一次思考"))
        assertTrue(guide.contains("不规定台词"))
        assertTrue(guide.contains("不强制道歉"))
        assertTrue(guide.contains("责任与核实是内在行动标准，不是对外检讨台词"))
        assertTrue(guide.contains("未执行的念头和口头保证不能充当履行证据"))
    }

    @Test fun missingReceiptsCannotBeTreatedAsSuccessfulDelivery() {
        val context = CharacterAccountabilityContext.prompt("no-such-role-id-193822")
        assertTrue(context.contains("没有可验证的结构化任务回执") ||
            context.contains("未证实按约履行"))
        assertTrue(context.contains("不能") || context.contains("不能声称"))
    }

    @Test fun reflectionDoesNotUseKeywordSpecificVetoOrDemandOneEmotion() {
        val guide = CharacterAccountabilityContext.reflectionGuidance("no-such-role-id-193822")
        assertTrue(guide.contains("根据确切证据和自己的人格"))
        assertTrue(guide.contains("表达分歧"))
        assertTrue(guide.contains("现在行动"))
        assertFalse(guide.contains("倒打一耙"))
        assertFalse(guide.contains("甩锅"))
        // Model-authored inner thoughts are no longer rejected by phrase matching.
        assertFalse(CharacterAccountabilityContext::class.java.declaredMethods
            .any { it.name in setOf("guardUnfairBlame", "guardUnfoundedInnerBlame",
                "containsUnfoundedBlame", "challengeGuidance", "isUnmetPromiseChallenge") })
    }

    @Test fun languageQuirksHaveTheirOwnPerRolePersonaSlotNotGlobalWorldbook() {
        val field = CharacterProfileSchema.fields.single { it.key == "speechHabits" }
        assertTrue(field.label.contains("说话") && field.label.contains("反 OOC"))
        assertEquals("核心人格", field.group)
        assertTrue(CharacterProfileSchema.groupedFields()
            .flatMap { it.second }.any { it.key == "speechHabits" })
        assertTrue(CharacterProfileSchema.groupedFields()
            .flatMap { it.second }.none { it.key == "typing" })
        assertEquals(6, CharacterProfileSchema.fields.size)
        assertEquals(CharacterProfileSchema.fields.size,
            CharacterProfileSchema.fields.map { it.key }.distinct().size)
    }

    @Test fun expressionGuidePreservesIndependenceWithoutUnjustifiedCondescension() {
        val guide = CharacterExpressionGuide.promptSection()
        assertTrue(guide.contains("从自己的性格、脾气、兴趣和真实关系出发"))
        assertTrue(guide.contains("行动成败以真实回执为准"))
        assertTrue(guide.contains("复杂问题、多项需求可充分讲清"))
        // Protect the guidance, not the wording of a previous editorial draft.
        val spoken = guide.lineSequence().single { it.startsWith("【活人口语】") }
        assertTrue(spoken.contains("用自己的选词、语气与停顿承载情绪"))
        assertTrue(spoken.contains("没说出口的私人念头留在心声"))
        assertTrue(spoken.contains("按本人习惯"))
        val subtext = guide.lineSequence().single { it.startsWith("2. 潜台词：") }
        assertTrue(subtext.contains("不为制造反差而假装嫌弃"))
        assertTrue(subtext.contains("或曲解拒绝"))
        val autonomous = CharacterExpressionGuide.channelNote(CharacterSpeechChannel.AUTONOMOUS)
        assertTrue(autonomous.contains("发自内心想分享再发"))
        assertTrue(autonomous.contains("区分朋友圈、私聊和日记体裁"))
    }

}
