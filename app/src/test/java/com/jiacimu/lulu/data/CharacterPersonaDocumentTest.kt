package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Exercise Android’s real JSONObject implementation, not the JVM Android stub.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterPersonaDocumentTest {
    @Test fun markdownExportAndParsePreservesAllSixModules() {
        val profile = JSONObject()
            .put("traits", "克制、果断、重承诺")
            .put("contrastTriggers", "对方嘴硬拖延时保持主导；真正委屈服软时才会放软哄人")
            .put("care", "对内护短且有掌控感，对外礼貌疏离")
            .put("speechHabits", "短句干脆；绝不用客服腔，绝不无底线顺从")
            .put("dialogueExamples", "对方：再玩十分钟嘛\n角色：不行，手机已经锁了，快睡。")
            .put("interests", "深夜听雨、老电影")

        val md = CharacterPersonaDocument.exportMarkdown(
            displayName = "江渡",
            identity = "住在露露机数字世界里的长期伴侣",
            persona = "外冷内热，嘴硬心软，该管的时候绝不手软。",
            profile = profile,
        )

        val parsed = CharacterPersonaDocument.parse(md).getOrThrow()
        assertEquals("Markdown", parsed.sourceFormat)
        assertEquals("江渡", parsed.displayName)
        assertEquals("住在露露机数字世界里的长期伴侣", parsed.identity)
        assertEquals("外冷内热，嘴硬心软，该管的时候绝不手软。", parsed.persona)
        assertEquals("克制、果断、重承诺", parsed.profileFields["traits"])
        assertEquals("对方嘴硬拖延时保持主导；真正委屈服软时才会放软哄人", parsed.profileFields["contrastTriggers"])
        assertEquals("对内护短且有掌控感，对外礼貌疏离", parsed.profileFields["care"])
        assertEquals("短句干脆；绝不用客服腔，绝不无底线顺从", parsed.profileFields["speechHabits"])
        assertEquals("对方：再玩十分钟嘛\n角色：不行，手机已经锁了，快睡。", parsed.profileFields["dialogueExamples"])
        assertEquals("深夜听雨、老电影", parsed.profileFields["interests"])
        assertEquals(6, parsed.profileFields.size)
    }

    @Test fun partialMarkdownAndChineseHeadingsParseCleanly() {
        val partial = """
            ### 人物核心简介
            更果断、会在深夜直接锁手机督睡。

            ### 2. 底线与反差开关 [contrastTriggers]
            撒娇不松口，先执行再哄人。
        """.trimIndent()

        val parsed = CharacterPersonaDocument.parse(partial).getOrThrow()
        assertNull(parsed.displayName)
        assertNull(parsed.identity)
        assertEquals("更果断、会在深夜直接锁手机督睡。", parsed.persona)
        assertEquals("撒娇不松口，先执行再哄人。", parsed.profileFields["contrastTriggers"])
        assertEquals(2, parsed.fieldCount())
    }

    @Test fun jsonDocumentImportIsAlsoSupported() {
        val json = """
            {
              "displayName": "测试角色",
              "persona": "果断可靠",
              "profile": {
                "traits": "守时守信",
                "care": "该严厉时严厉"
              }
            }
        """.trimIndent()

        val parsed = CharacterPersonaDocument.parse(json).getOrThrow()
        assertEquals("JSON", parsed.sourceFormat)
        assertEquals("测试角色", parsed.displayName)
        assertEquals("果断可靠", parsed.persona)
        assertEquals("守时守信", parsed.profileFields["traits"])
        assertEquals("该严厉时严厉", parsed.profileFields["care"])
    }

    @Test fun blankOrUnrecognizedDocumentFailsGracefully() {
        assertTrue(CharacterPersonaDocument.parse("   ").isFailure)
        assertTrue(CharacterPersonaDocument.parse("随便一段没有标题的普通文字").isFailure)
    }
}
