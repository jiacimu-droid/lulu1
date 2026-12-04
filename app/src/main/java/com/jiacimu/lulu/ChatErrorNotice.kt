package com.jiacimu.lulu

internal fun sanitizeChatError(raw: String): String = raw.replace(Regex("(?i)Bearer\\s+[^\\s\"']+"), "Bearer [隐藏]")
        .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "[密钥隐藏]").take(1000)

/** Diagnostic metadata only; never include the raw model text or private thoughts. */
internal fun structuredReplyFailureMetadata(finishReason: String?, outputChars: Int, outputTokens: Int): String {
    val reason = finishReason?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) }
    return "finish_reason=${reason ?: "未提供"}；正文字符=${outputChars.coerceAtLeast(0)}；输出Token=${outputTokens.takeIf { it > 0 } ?: "未提供"}"
}

internal fun chatErrorNotice(raw: String): String {
    val message = sanitizeChatError(raw)
    if (message.contains("本地 CLI 文本超过暂定传输保护上限") ||
        message.contains("Local ACP input too large", ignoreCase = true)) {
        return "本地 CLI 输入超过传输保护上限，本次未发送；原始消息和记忆保留"
    }
    if (message.contains("本地 CLI 输入被截断") ||
        message.contains("ACP reported truncated input", ignoreCase = true)) {
        return "本地 CLI 输入被截断；未采用本次回复，原始消息保留；可能已计费"
    }
    // These are failures AFTER a model response, not network/API outages.
    // Never hide their stage behind a generic "reply failed" notice.
    if (message.startsWith("已生成决定，但发送阶段未完成") ||
        message.startsWith("已生成决定，但发送阶段未完成：")) {
        return message.take(150)
    }
    if (Regex("模型输出格式不完整|模型回复格式不完整|模型未返回有效工具|新消息的模型决定无效")
            .containsMatchIn(message)) {
        if (Regex("(?i)finish_reason=(?:length|max_tokens|max_output_tokens)(?:[；;\\s]|$)").containsMatchIn(message)) {
            return "模型输出达到长度上限，回复格式未通过解析；详情见报错日志"
        }
        val reason = listOf("消息缺少正文", "工具名未注册", "JSON不完整", "action字段无法识别",
            "模型没有返回内容", "个人日程缺少或填错实际参数", "建设家具缺少实际参数",
            "后台手机缺少有效 args.action").firstOrNull { message.contains(it) }
        return if (reason != null) "模型回复未通过解析：$reason；详情见报错日志"
        else "模型已返回，但回复格式未通过解析；原消息未丢失，可点「回复」重试"
    }
    if (Regex("未知能力|tool.*(?:缺失|为空)|无效(?:的)?工具|未提供有效的操作类型|action=tool")
            .containsMatchIn(message)) {
        return "模型选择的工具名称无效，回复未发送；原消息还在，可点「回复」重试"
    }
    // A completed HTTP/SSE response with zero public text is a terminal
    // provider/protocol failure, never a character still composing a message.
    // Upstream may have charged even though local Token usage cannot be saved.
    if (Regex("流式结束标记.*没有可显示的正文|流式数据无法完整解析|提前结束流式连接|没有发送可解析的流式数据|模型没有返回可读取的内容|模型没有返回正文|接口返回了空内容")
            .containsMatchIn(message)) {
        return "接口结束但没有返回可用正文；可能已计费，本次未自动重试"
    }
    if (Regex("等待响应时连接中断或超时|服务端生成结果未知|请求正文已发送|中转站.*超时")
            .containsMatchIn(message)) {
        return "接口响应中断或超时，结果未能确认；可能已计费，本次未自动重试"
    }
    if (message.contains("local_acp_transport_closed", ignoreCase = true) ||
        message.contains("ACP process closed the transport", ignoreCase = true)) {
        return if (message.contains("any_prompt_bytes_sent=0")) {
            "本地 CLI 连接已断开，本轮正文尚未交给 CLI"
        } else {
            "本地 CLI 连接已断开，本轮生成结果未确认，可能已计费"
        }
    }
    if (Regex("""(?i)broken pipe|\bEPIPE\b""").containsMatchIn(message)) {
        return if (message.contains("请求正文尚未发送")) "接口连接已断开，本轮请求正文尚未发送"
        else "接口连接已断开，本轮生成结果未确认，可能已计费"
    }
    val hint = when {
        Regex("(?i)insufficient_quota|quota[_ -](?:exceeded|exhausted)|quota.*(?:used up|depleted)|额度已耗尽|配额耗尽").containsMatchIn(message) -> "模型额度已用完"
        Regex("(?i)Local ACP busy|local_acp_busy").containsMatchIn(message) -> "本地 CLI 正在处理其他请求"
        Regex("(?i)resource_exhausted|resource exhausted").containsMatchIn(message) -> "上游资源或配额受限"
        Regex("(?i)insufficient|balance|quota exceeded|余额|额度不足|402").containsMatchIn(message) -> "账户余额或额度不足"
        Regex("(?i)no available|no channel|无可用|没有可用|渠道不可用").containsMatchIn(message) -> "没有可用模型渠道"
        Regex("401|403|(?i)unauthorized|invalid.*key").containsMatchIn(message) -> "账号密钥或访问权限不可用"
        Regex("429|(?i)rate.limit").containsMatchIn(message) -> "请求频率受限"
        Regex("(?i)timeout|timed out|network|connect|超时|网络").containsMatchIn(message) -> "网络连接或请求超时"
        else -> "回复失败"
    }
    return when (hint) {
        "回复失败" -> "回复暂时失败，详情见报错日志"
        "模型额度已用完" -> "模型额度已用完，请等待额度恢复或手动更换模型"
        "本地 CLI 正在处理其他请求" -> "本地 CLI 正在处理其他请求，稍后再试"
        else -> "$hint，请检查连接后重试"
    }
}
