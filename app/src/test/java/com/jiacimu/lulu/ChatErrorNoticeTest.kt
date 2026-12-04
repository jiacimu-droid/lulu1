package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class ChatErrorNoticeTest {
    @Test fun modelDidReturnButDeliveryFailedIsNotCalledApiFailure() {
        val hint = chatErrorNotice(
            "已生成决定，但发送阶段未完成：角色本轮没有提出行动动机；消息仍待处理，可重试")
        assertTrue(hint.contains("发送阶段未完成"))
        assertTrue(hint.contains("行动动机"))
        assertFalse(hint.contains("网络连接"))
    }

    @Test fun invalidJsonAndToolNameHaveDifferentReasons() {
        assertTrue(chatErrorNotice("模型输出格式不完整，消息仍未回复")
            .contains("格式未通过解析"))
        assertTrue(chatErrorNotice("未知能力：x")
            .contains("工具名称无效"))
    }

    @Test fun billedButEmptyStreamHasSpecificTerminalError() {
        val message = chatErrorNotice("中转站发送了流式结束标记，但没有可显示的正文")
        assertTrue(message.contains("没有返回可用正文"))
        assertTrue(message.contains("可能已计费"))
        assertTrue(message.contains("未自动重试"))
        assertFalse(message.contains("正在输入"))
    }

    @Test fun uncertainTransportDoesNotSuggestBlindPaidReplay() {
        val message = chatErrorNotice("请求正文已发送，等待响应时连接中断或超时，服务端生成结果未知")
        assertTrue(message.contains("结果未能确认"))
        assertTrue(message.contains("可能已计费"))
        assertFalse(message.contains("点「回复」重试"))
    }

    @Test fun closedPipeDistinguishesNoCliHandoffFromAnUnconfirmedGeneration() {
        assertTrue(chatErrorNotice("HTTP 502 local_acp_transport_closed [ACP closed_pipe=stdin any_prompt_bytes_sent=0]")
            .contains("尚未交给 CLI"))
        assertTrue(chatErrorNotice("HTTP 502 local_acp_transport_closed [ACP closed_pipe=stdout any_prompt_bytes_sent=1]")
            .contains("可能已计费"))
        assertTrue(chatErrorNotice("write failed: Broken pipe").contains("连接已断开"))
        assertTrue(chatErrorNotice("write failed: EPIPE，请求正文尚未发送").contains("正文尚未发送"))
    }

    @Test fun redNoticeAndLogReceiveSameSanitizedFailure() {
        val logged = mutableListOf<String>()
        val task = ChatReplyTaskManager.TaskContext("persist-error-test", { message -> logged.add(message); Unit })
        task.reportError("模型输出格式不完整 Bearer secret_token_here")
        val visible = ChatReplyTaskManager.state("persist-error-test").lastError
        assertEquals(visible, logged.single())
        assertFalse(logged.single().contains("secret_token_here"))
        assertTrue(chatErrorNotice(logged.single()).contains("格式未通过解析"))
    }

    @Test fun quotaIsDistinctFromBusyAndRateLimit() {
        assertTrue(chatErrorNotice("HTTP 429 insufficient_quota").contains("额度已用完"))
        assertTrue(chatErrorNotice("Local ACP busy").contains("CLI 正在处理"))
        assertTrue(chatErrorNotice("HTTP 429 rate limit").contains("频率受限"))
        assertTrue(chatErrorNotice("RESOURCE_EXHAUSTED").contains("资源或配额受限"))
    }

    @Test fun invalidDecisionDistinguishesTruncationFromSchemaFailure() {
        val metadata = structuredReplyFailureMetadata("length", 420, 0)
        assertTrue(metadata.contains("输出Token=未提供"))
        assertTrue(chatErrorNotice("新消息的模型决定无效（JSON不完整）；$metadata").contains("长度上限"))
        assertTrue(chatErrorNotice("新消息的模型决定无效（action字段无法识别）；finish_reason=stop").contains("action字段无法识别"))
        assertFalse(structuredReplyFailureMetadata("private text not a protocol marker", 0, 0).contains("private text"))
    }

    @Test fun secretTokensStayRedacted() {
        val hint = chatErrorNotice(
            "已生成决定，但发送阶段未完成：Bearer secret_token_here")
        assertFalse(hint.contains("secret_token_here"))
        assertTrue(hint.contains("[隐藏]"))
    }
}
