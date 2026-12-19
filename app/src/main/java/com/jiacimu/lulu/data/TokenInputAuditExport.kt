package com.jiacimu.lulu.data

/**
 * User-initiated export of one console row. This is an allowlist, not a scrub of
 * its human-facing detail: model aliases, IDs, times, routing metadata and every
 * arbitrary string are excluded even if they look safe.
 */
internal object TokenInputAuditExport {
    private val fixedSectionNames = setOf(
        "统一人物协议", "基础身份与通用规则", "角色身份", "角色人设", "当前人物关系", "用户资料",
        "本轮背景依据", "本轮背景依据（后台事实输入，非用户发言）", "本轮任务指令", "任务规则/工具协议",
        "不随现场变化的证据规则", "固定任务规则", "尾部人格语感锚点", "主人今日计划与时间约束",
        "核心记忆", "未完成责任", "近期时间线/未完成责任", "近期原始时间线", "近期时间线",
        "召回的原始依据", "召回原始证据", "召回记忆摘要", "历史对话",
        "本轮完整输入", "本轮完整用户输入", "本次感知/聊天素材",
        "数字世界权威状态", "全局世界书", "角色世界书",
        "Decision 现场与共同标准", "Decision 工具问题",
    )

    fun format(record: TokenConsoleRecord): String = buildString {
        appendLine("露露机 · 单次输入审计（脱敏）")
        appendLine("来源类型：" + when (record.requestSource) {
            "工具 Decision" -> "Decision"
            "聊天工具规划" -> "聊天 · 主请求"
            "聊天重新回复" -> "聊天 · 重新回复"
            "聊天工具结果" -> "聊天 · 工具结果"
            "电话回复" -> "电话 · 回复"
            else -> record.source.label
        })
        val input = record.reportedInputTokens.takeIf { it > 0 }
        val output = record.reportedOutputTokens.takeIf { record.outputReported && it >= 0 }
        appendLine("接口上报 · 整笔：输入 " + tokens(input) + "；输出 " + tokens(output))
        appendLine("单列接口字段：缓存读取 " + tokens(record.cachedTokens.takeIf { record.cacheReported }) +
            "；推理 " + tokens(record.reportedReasoningTokens) + "（分列保留，不作相加）")
        if (input == null && record.effectiveInputTokens > 0)
            appendLine("输入 · 本地粗估：" + tokens(record.effectiveInputTokens))
        if (output == null && record.effectiveOutputTokens > 0)
            appendLine("输出 · 本地粗估：" + tokens(record.effectiveOutputTokens))
        if (record.modelOutputCharacters > 0)
            appendLine("模型返回正文（含结构字段）：" + record.modelOutputCharacters + " 字符")
        record.acpReply?.let { reply ->
            appendLine("桥接正式回复（不含预加载，单列）：输入 " + tokens(reply.input) +
                "；输出 " + tokens(reply.output) + "；缓存读取 " + tokens(reply.cached) +
                "；推理 " + tokens(reply.reasoning))
        }

        if (record.auditVersion > 0) {
            appendLine("本机发送文本：" + record.textCharacters + " 字符 / " + record.textUtf8Bytes +
                " UTF-8 字节；分项覆盖 " + record.coveredTextCharacters + " 字符")
            if (record.reducedRequest) appendLine("本笔记录的是实际发送的精简请求。")
            if (record.imageCount > 0) appendLine("本笔含图片；分项只列文本。")
        } else {
            appendLine("本笔没有完整的发送文本审计，仅列仍保存的统计。")
        }
        if (record.requestBodyBytes > 0)
            appendLine("本机请求 JSON：" + record.requestBodyBytes + " 字节（含结构，不等于 Token）")

        val layers = TokenConsolePresentation.inputLayers(record.breakdown)
        if (layers.isNotEmpty()) {
            appendLine("输入分层（按留存分项归类，和下方来源明细为同一笔文本，缓存以接口上报为准）")
            for (layer in layers) {
                appendInventory("- ", layer.title, layer.items)
                // Only the fixed category names may escape, never a raw heading.
                val sources = TokenConsolePresentation.groups(layer.items).flatMap { group ->
                    group.items.map { item ->
                        item.label.substringBefore(" / ").takeIf { it in fixedSectionNames } ?: group.title
                    }
                }.distinct()
                appendLine("  来源分组 · " + sources.joinToString("、"))
            }
        }
        val groups = TokenConsolePresentation.groups(record.breakdown)
            .sortedByDescending { it.chars }
        appendLine("输入来源（字符与已有 UTF-8 字节；各项 Token 是字符粗估，不是接口分项）")
        if (groups.isEmpty()) appendLine("没有留存分项。")
        for (group in groups) {
            appendInventory("- ", group.title, group.items)
            val memory = TokenConsolePresentation.memorySubgroups(group)
            val sections = if (memory.isNotEmpty()) memory else group.items
                .groupBy { item ->
                    val candidate = item.label.substringBefore(" / ")
                    if (candidate in fixedSectionNames) candidate else "未细分"
                }
                .map { (name, items) -> TokenSourceGroup(name, items) }
                .sortedByDescending { it.chars }
            sections.filter { it.title != "未细分" || sections.size > 1 }
                .forEach { appendInventory("  · ", it.title, it.items) }
        }
        append("逐字重复：本笔未采集，不能由统计反推正文或判断是否重复。")
    }

    private fun tokens(value: Long?): String = value?.takeIf { it >= 0 }?.let { "$it tok" } ?: "未上报"

    private fun StringBuilder.appendInventory(prefix: String, label: String, items: List<TokenBreakdownItem>) {
        append(prefix).append(label).append("：").append(items.size).append(" 项，")
            .append(items.sumOf { it.chars.toLong() }).append(" 字符，")
        val bytes = items.mapNotNull { it.utf8Bytes?.takeIf { n -> n >= 0 } }
        when {
            bytes.isEmpty() -> append("UTF-8 字节未知")
            bytes.size == items.size -> append(bytes.sumOf { it.toLong() }).append(" UTF-8 字节")
            else -> append(bytes.sumOf { it.toLong() }).append(" UTF-8 字节（仅 ")
                .append(bytes.size).append(" 项，其余未知）")
        }
        append("，粗估 ").append(items.sumOf { it.estimatedTokens.toLong() }).appendLine(" tok")
    }
}
