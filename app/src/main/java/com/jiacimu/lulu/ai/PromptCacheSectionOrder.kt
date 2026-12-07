package com.jiacimu.lulu.ai

/**
 * Prefix reuse without losing any live context.
 * TOP/NORMAL/BOTTOM worldbook placement is preserved. The only memory
 * promoted to the stable prefix is the explicit, always-delivered core.
 */
internal object PromptCacheSectionOrder {
    fun personaReminder(hasPersona: Boolean, examples: String): String {
        if (!hasPersona && examples.isBlank()) return ""
        return buildString {
            appendLine("【开口前的本人立场与语感提醒】")
            if (hasPersona) appendLine("以先前完整人设为准，落实相关立场、明确底线和反OOC禁区。")
            if (examples.isNotBlank())
                appendLine("【高张力对话样本｜虚构示范，仅参考表达与情境反应，不是实际经历】\n$examples")
            append("以本人身份自然判断、行动与表达。")
        }
    }

    private val stableOrder = listOf("统一人物协议", "不随现场变化的证据规则", "用户资料", "角色人设")

    // This is the actual contiguous prefix of SYSTEM on the wire, not a hash
    // of a selection stitched across varying sections. It is advisory only.
    fun contiguousStablePrefix(sections: List<Pair<String, String>>): String = sections.asSequence()
        .filter { it.second.isNotBlank() }
        .takeWhile { it.first in stableOrder || it.first == "核心记忆" }
        .joinToString("\n\n") { it.second }

    fun arrange(
        topWorldBooks: List<Pair<String, String>>,
        fixedSections: List<Pair<String, String>>,
        normalWorldBooks: List<Pair<String, String>>,
        memorySections: List<Pair<String, String>>,
        liveScene: List<Pair<String, String>>,
        dynamicTail: List<Pair<String, String>>,
        bottomWorldBooks: List<Pair<String, String>>,
    ): List<Pair<String, String>> {
        val core = memorySections.filter { it.first == "核心记忆" }
        val otherMemory = memorySections.filterNot { it.first == "核心记忆" }
        // The device-ownership rules are constant. Persona contains the current
        // approved profile, so put constant rules before it. Keep core before
        // the identity projection (live rhythms/location) and changing relations.
        val stable = stableOrder.flatMap { label -> fixedSections.filter { it.first == label } }
        val (toolRules, remainingFixed) = fixedSections
            .filterNot { it.first in stableOrder }
            .partition { it.first == "任务规则/工具协议" }
        // Object-specific relationships usually change less often than live identity.
        // Keep unknown future sections rather than dropping or treating them as static.
        val (relationships, varying) = remainingFixed.partition { it.first == "当前人物关系" }
        val (responsibilities, recallAndState) = otherMemory.partition { it.first == "未完成责任" }
        // Tool selection can change every turn. Preserve low-frequency commitments
        // before it, and keep current scene/clock and current turn near the end.
        // Move only whole sections; never alter their text, scope or budget.
        return topWorldBooks + stable + normalWorldBooks + core +
            relationships + responsibilities + varying + toolRules +
            recallAndState + liveScene + dynamicTail + bottomWorldBooks
    }
}
