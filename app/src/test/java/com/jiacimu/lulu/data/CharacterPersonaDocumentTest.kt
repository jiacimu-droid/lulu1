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

    @Test fun markdownBodiesCannotCreateFieldsOrTruncateEachOther() {
        val body = "α🍀\n## 碎片\n保留\n### 角色名称\n不能改名\n### 人物核心简介 [persona]\n末尾"
        val traits = "左\n    ## 缩进\n### 台词 [speechHabits]\n右\n## 核心人格"
        val identity = "记录\n```md\n### 角色名称\n```\n\\## 原有转义\n\\\\路径\n<!-- lulu-persona-doc:v1 -->"
        val doc = CharacterPersonaDocument.exportMarkdown("原名", identity, body, JSONObject().put("traits", traits))
        val parsed = CharacterPersonaDocument.parse("\uFEFF" + doc.replace("\n", "\r\n")).getOrThrow()
        assertEquals("原名", parsed.displayName)
        assertEquals(identity, parsed.identity)
        assertEquals(body, parsed.persona)
        assertEquals(mapOf("traits" to traits), parsed.profileFields)
        assertEquals(4, parsed.fieldCount())
        assertEquals(2, parsed.fieldCount(allowIdentityEdit = false))
    }

    @Test fun existingV1AndHandwrittenBodiesKeepUnknownHeadingsFencesAndBackslashes() {
        val body = "第一行\n## 旧笔记\n\\## 不动\n    ### 角色名称\n~~~md\n### 标签 [persona]\n~~~\n末行"
        for (marker in listOf("", "<!-- lulu-persona-doc:v1 -->\n")) {
            val doc = marker + "### 人物核心简介\n$body\n\n## 核心人格\n\n### 1. 核心底色与棱角 [traits]\n冷静\n## 核心人格\n### 其他 [care]\n珍惜"
            val draft = CharacterPersonaDocument.parse(doc).getOrThrow()
            assertEquals(body, draft.persona)
            assertNull(draft.displayName)
            assertEquals(mapOf("traits" to "冷静\n## 核心人格", "care" to "珍惜"), draft.profileFields)
        }
        val ordinary = CharacterPersonaDocument.exportMarkdown("原名", "", "正文", JSONObject())
        assertTrue(ordinary.contains("<!-- lulu-persona-doc:v1 -->"))
        assertEquals("正文", CharacterPersonaDocument.parse(ordinary).getOrThrow().persona)
    }

    @Test fun ambiguousOrUnclosedLegacyTextNeverReachesConfirmation() {
        val full = "<!-- lulu-persona-doc:v1 -->\n### 角色名称 [displayName]\n原名\n### 人物核心简介\n原始内容"
        listOf("### 角色名称", "## 别名 [displayName]", "### 人物核心简介 [persona]", "```md").forEach { line ->
            assertTrue(line, CharacterPersonaDocument.parse("$full\n$line\n误写").isFailure)
        }
    }

    @Test fun nullNeverWritesTextOrResurrectsShadowedFields() {
        val json = """{"displayName":null,"identity":null,"persona":null,"traits":"旧项","profile":{"traits":null,"care":"文本"}}"""
        val draft = CharacterPersonaDocument.parse(json).getOrThrow()
        assertNull(draft.displayName)
        assertNull(draft.identity)
        assertNull(draft.persona)
        assertEquals(mapOf("care" to "文本"), draft.profileFields)
        assertEquals(1, draft.fieldCount())
        assertTrue(CharacterPersonaDocument.parse("""{"persona":null}""").isFailure)
        val exported = CharacterPersonaDocument.exportMarkdown("原名", "", "正文", JSONObject().put("care", JSONObject.NULL))
        assertTrue(CharacterPersonaDocument.parse(exported).getOrThrow().profileFields.isEmpty())
    }

    @Test fun invalidJsonTextFieldsRejectTheWholeDraftBeforeAnyWrite() {
        for ((key, entry) in listOf(
            "displayName" to """"displayName":false""",
            "persona" to """"persona":123""",
            "identity" to """"identity":["不应写入"]""",
            "traits" to """"profile":{"traits":{"text":"不应写入"}}""",
            "profile" to """"profile":"不应写入"""",
            "interests" to """"interests":true""",
        )) {
            val parsed = CharacterPersonaDocument.parse("""{"care":"有效项",$entry}""")
            assertTrue(key, parsed.isFailure)
            assertTrue(key, parsed.exceptionOrNull()?.message.orEmpty().contains("[$key]"))
        }
    }

    @Test fun literalStringsNestedPriorityAndBlankOmissionsArePreserved() {
        val draft = CharacterPersonaDocument.parse(
            """{"displayName":"null","identity":" ","persona":"null","traits":"旧","profile":{"traits":"新","care":"暂无"}}""",
        ).getOrThrow()
        assertEquals("null", draft.displayName)
        assertNull(draft.identity)
        assertEquals("null", draft.persona)
        assertEquals(mapOf("traits" to "新"), draft.profileFields)
        assertEquals(3, draft.fieldCount())
    }
}
