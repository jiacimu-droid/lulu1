package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.ModelConversationMessage
import com.jiacimu.lulu.ai.PromptCacheSectionOrder
import com.jiacimu.lulu.ai.PromptInputAudit
import org.junit.Assert.*
import org.junit.Test

class TokenInputAuditExportTest {
    private fun sample() = TokenConsoleRecord(
        id = "PRIVATE-row-id",
        source = ApiUsageSource.CHAT,
        title = "PRIVATE-entry-title",
        model = "PRIVATE-model",
        reportedInputTokens = 99844,
        reportedOutputTokens = 947,
        reportedReasoningTokens = 418,
        effectiveInputTokens = 99844,
        effectiveOutputTokens = 947,
        cachedTokens = 0,
        breakdown = listOf(
            TokenBreakdownItem("本轮任务指令 / 【PRIVATE-heading】", 900, 500),
            TokenBreakdownItem("未完成责任", 101, 55),
            TokenBreakdownItem("近期原始时间线 / 近期完整交流", 300, 167),
        ),
        providerHost = "https://PRIVATE-host.invalid/?token=FAKESECRET",
        requestSource = "聊天工具规划",
        contextMode = "PRIVATE-mode",
        turnTraceId = "PRIVATE-turn",
    )

    @Test fun fourLayersCountActualWireTextAndKeepDuplicateEvidenceWithoutExportingIt() {
        val repeated = "PRIVATE-原话与真实回执 📝"
        val sections = PromptCacheSectionOrder.arrange(
            topWorldBooks = emptyList(), normalWorldBooks = emptyList(), bottomWorldBooks = emptyList(),
            fixedSections = listOf("角色人设" to repeated, "统一人物协议" to "以真实回执为准"),
            memorySections = listOf("核心记忆" to repeated, "未完成责任" to repeated,
                "召回记忆摘要" to repeated, "候选工具已有经验" to repeated),
            liveScene = listOf("任务规则/工具协议" to "PRIVATE-可用工具"),
            dynamicTail = listOf("PRIVATE-未知来源" to repeated))
        val history = listOf(ModelConversationMessage(ModelConversationMessage.Role.USER, repeated),
            ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT, repeated))
        val system = sections.joinToString("\n\n") { it.second }
        val audit = PromptInputAudit.inspect(sections, system, repeated, history, emptyList())
        val layers = TokenConsolePresentation.inputLayers(audit.breakdown)
        assertEquals(audit.textCharacters.toLong(), layers.sumOf { it.chars })
        assertEquals(audit.textUtf8Bytes, layers.flatMap { it.items }.sumOf { it.utf8Bytes!!.toLong() })
        assertEquals(audit.breakdown.groupingBy { it }.eachCount(),
            layers.flatMap { it.items }.groupingBy { it }.eachCount())
        val byName = layers.associateBy { it.title }
        assertEquals(3, byName.getValue("常驻层").items.size)
        assertEquals(4L * repeated.length, byName.getValue("连续层").chars)
        assertEquals(2L * repeated.length, byName.getValue("检索层").chars)
        assertEquals("PRIVATE-可用工具".length.toLong(), byName.getValue("场景层").chars)
        assertEquals(2, byName.getValue("未归类与分隔符").items.size)
        val text = TokenInputAuditExport.format(sample().copy(breakdown = audit.breakdown))
        for (layer in layers) assertTrue(text.contains("- ${layer.title}：${layer.items.size} 项，${layer.chars} 字符"))
        assertTrue(text.contains("候选工具已有经验") || text.contains("候选工具背景"))
        assertFalse(text.contains("PRIVATE"))
    }

    @Test fun unknownByteCountersStayUnknownAndLargeLegacyLayersDoNotOverflow() {
        val row = TokenBreakdownItem("角色人设 / PRIVATE", Int.MAX_VALUE, 0, Int.MAX_VALUE)
        val mixed = listOf(row, row, row.copy(utf8Bytes = null), row.copy(utf8Bytes = -1))
        val text = TokenInputAuditExport.format(sample().copy(breakdown = mixed))
        assertTrue(text.contains("常驻层：4 项，8589934588 字符，4294967294 UTF-8 字节（仅 2 项，其余未知）"))
        assertFalse(text.contains("PRIVATE"))
        assertFalse(TokenInputAuditExport.format(sample().copy(breakdown = emptyList())).contains("输入分层"))
    }

    @Test fun legacyKeepsProviderTotalsAndSourceCountsWithoutInventingByteOrRepeatEvidence() {
        val export = TokenInputAuditExport.format(sample())
        assertTrue(export.contains("来源类型：聊天 · 主请求"))
        assertTrue(export.contains("输入 99844 tok；输出 947 tok"))
        assertTrue(export.contains("推理 418 tok"))
        assertTrue(export.contains("缓存读取 未上报"))
        assertTrue(export.contains("本轮任务指令：1 项，900 字符，UTF-8 字节未知，粗估 500 tok"))
        assertTrue(export.contains("未完成责任：1 项，101 字符"))
        assertTrue(export.contains("近期完整交流：1 项，300 字符"))
        assertTrue(export.contains("逐字重复：本笔未采集"))
        assertFalse(export.contains("本机发送文本："))
        assertFalse(export.contains("PRIVATE") || export.contains("FAKESECRET"))
    }

    @Test fun unknownAndMaliciousStringsAndIdentifiersCannotEscapeFixedCategories() {
        val record = sample().copy(
            source = ApiUsageSource.OTHER,
            requestSource = "工具 Decision\nAuthorization: FAKE_KEY",
            breakdown = listOf(
                TokenBreakdownItem("本轮背景依据 / 【FAKE_SCREEN】", 10, 5, 30),
                TokenBreakdownItem("https://FAKE_HOST?key=SECRET / FAKE_ALT", 20, 10),
                TokenBreakdownItem("角色人设 / FAKE_PERSONA", 100, 50, 300),
                TokenBreakdownItem("历史对话 #123 / FAKE_CHAT", 40, 22, 60),
            ),
        )
        val text = TokenInputAuditExport.format(record)
        assertTrue(text.contains("来源类型：其他"))
        assertTrue(text.contains("本轮背景依据：1 项，10 字符，30 UTF-8 字节"))
        assertTrue(text.contains("10 字符，30 UTF-8 字节"))
        assertTrue(text.contains("30 UTF-8 字节（仅 1 项，其余未知）"))
        assertTrue(text.contains("角色人设：1 项，100 字符，300 UTF-8 字节"))
        assertTrue(text.contains("真实聊天与历史：1 项，40 字符"))
        listOf("FAKE", "SECRET", "PRIVATE", "Authorization", "http", "#123").forEach {
            assertFalse("raw field escaped: $it", text.contains(it))
        }
    }

    @Test fun retainedZeroAndMissingCountersStayDifferentAndEstimatesAreSeparate() {
        val missing = sample().copy(
            reportedInputTokens = 0, reportedOutputTokens = 0, reportedReasoningTokens = null,
            outputReported = false, cacheReported = false,
            effectiveInputTokens = 44444, effectiveOutputTokens = 55,
        )
        val unknownText = TokenInputAuditExport.format(missing)
        assertTrue(unknownText.contains("输入 未上报；输出 未上报"))
        assertTrue(unknownText.contains("输入 · 本地粗估：44444 tok"))
        assertTrue(unknownText.contains("输出 · 本地粗估：55 tok"))
        val knownText = TokenInputAuditExport.format(missing.copy(
            outputReported = true, cachedTokens = 0, cacheReported = true, reportedReasoningTokens = 0,
        ))
        assertTrue(knownText.contains("输入 未上报；输出 0 tok"))
        assertTrue(knownText.contains("缓存读取 0 tok；推理 0 tok"))
        assertFalse(knownText.contains("输出 · 本地粗估"))
    }

    @Test fun mediaAndBridgeCountsDoNotPretendToBeTextOrLeakPayloads() {
        val export = TokenInputAuditExport.format(sample().copy(
            auditVersion = 1, textCharacters = 1301, coveredTextCharacters = 1301,
            textUtf8Bytes = 3903, requestBodyBytes = 123456, imageCount = 1,
            imageDataUrlBytes = 83652,
            acpReply = AcpReplyDiagnostics(input = 700, output = 8, cached = 0, reasoning = 5, submittedBytes = 98765),
        ))
        assertTrue(export.contains("1301 字符 / 3903 UTF-8 字节；分项覆盖 1301 字符"))
        assertTrue(export.contains("请求 JSON：123456 字节"))
        assertTrue(export.contains("本笔含图片；分项只列文本"))
        assertTrue(export.contains("桥接正式回复（不含预加载，单列）：输入 700 tok；输出 8 tok；缓存读取 0 tok；推理 5 tok"))
        assertTrue(export.contains("接口上报 · 整笔：输入 99844 tok；输出 947 tok"))
        assertFalse(export.contains("83652") || export.contains("98765") || export.contains("data:"))
    }

    @Test fun decisionUsesOnlyNativeRowAndNeverSilentlyReconcilesCharacterEstimates() {
        val export = TokenInputAuditExport.format(sample().copy(
            requestSource = "工具 Decision", requestBodyBytes = 12546,
            reportedInputTokens = 11200, reportedOutputTokens = 0, outputReported = true,
            breakdown = listOf(TokenBreakdownItem("Decision 现场与共同标准", 3100, 1722),
                TokenBreakdownItem("Decision 工具问题", 1700, 944)),
        ))
        assertTrue(export.contains("来源类型：Decision"))
        assertTrue(export.contains("输入 11200 tok；输出 0 tok"))
        assertTrue(export.contains("Decision 输入：2 项，4800 字符"))
        assertTrue(export.contains("Decision 工具问题：1 项，1700 字符"))
        assertTrue(export.contains("请求 JSON：12546 字节"))
        assertFalse(export.contains("99844"))
    }
}
