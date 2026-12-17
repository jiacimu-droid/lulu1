package com.jiacimu.lulu.ai

/**
 * Prefix reuse without losing any live context.
 * TOP/NORMAL/BOTTOM worldbook placement is preserved. The only memory
 * promoted to the stable prefix is the explicit, always-delivered core.
 */
internal object PromptCacheSectionOrder {
    // A brief reminder of approved fields, never a new persona or a history excerpt.
    fun voiceAnchor(
        speechHabits: String,
        legacyAntiOoc: String = "",
        contrastTriggers: String = "",
    ): String {
        fun excerpt(value: String, limit: Int): String {
            val text = value.trim().replace(Regex("\\s+"), " ")
            return if (text.length <= limit) text else
                text.take(limit * 2 / 3) + "…" + text.takeLast(limit - limit * 2 / 3 - 1)
        }
        return listOfNotNull(
            excerpt(speechHabits, 200).takeIf(String::isNotBlank)?.let { "本人说话味道：$it" },
            excerpt(contrastTriggers, 420).takeIf(String::isNotBlank)?.let { "本人反差与软化开关：$it" },
            excerpt(legacyAntiOoc, 100).takeIf(String::isNotBlank)?.let { "本人原反OOC禁区：$it" },
        ).joinToString("\n")
    }

    fun personaReminder(hasPersona: Boolean, examples: String, voiceAnchor: String = ""): String {
        if (!hasPersona && examples.isBlank() && voiceAnchor.isBlank()) return ""
        return buildString {
            appendLine("【开口前的本人立场与语感提醒】")
            if (hasPersona) appendLine("以先前完整人设为准，用自己的性格、棱角、口语和底线说话，记得反OOC禁区。")
            if (voiceAnchor.isNotBlank()) appendLine("本人现行语感摘录（不完整，以完整人设为准）：\n$voiceAnchor")
            if (examples.isNotBlank())
                appendLine("【高张力对话样本｜虚构示范，仅参考表达与情境反应，不是实际经历】\n$examples")
            append("有自己的主意就按本人方式说或提具体小事；情绪真正上来时按本人性格真实流露，允许破开平时的从容，不把真情磨成工整总结句，也不照搬旧消息里的套话。已有决定就保留原意与行动取舍；真实责任照常落实。")
        }
    }

    private val stableOrder = listOf("统一人物协议", "不随现场变化的证据规则", "用户资料", "角色人设")

    private const val STATIC_TOOLS = "固定任务规则"

    // This is the actual contiguous prefix of SYSTEM on the wire, not a hash
    // of a selection stitched across varying sections. It is advisory only.
    fun contiguousStablePrefix(sections: List<Pair<String, String>>): String = sections.asSequence()
        .filter { it.second.isNotBlank() }
        .takeWhile { it.first in stableOrder || it.first == "核心记忆" || it.first == STATIC_TOOLS }
        .joinToString("\n\n") { it.second }

    private val liveActorLabels = setOf(
        "主人今日计划与时间约束", "当前状态", "近期自身行动连续性", "跨场景连续性锚点",
        "成长与持续动机", "候选工具已有经验", "本人可见的社交与数字世界现场",
    )

    fun arrange(
        topWorldBooks: List<Pair<String, String>>,
        fixedSections: List<Pair<String, String>>,
        normalWorldBooks: List<Pair<String, String>>,
        memorySections: List<Pair<String, String>>,
        liveScene: List<Pair<String, String>>,
        dynamicTail: List<Pair<String, String>>,
        bottomWorldBooks: List<Pair<String, String>>,
        autonomousCacheOrder: Boolean = false,
    ): List<Pair<String, String>> {
        val core = memorySections.filter { it.first == "核心记忆" }
        val otherMemory = memorySections.filterNot { it.first == "核心记忆" }
        // The device-ownership rules are constant. Persona contains the current
        // approved profile, so put constant rules before it. Keep core before
        // the identity projection (live rhythms/location) and changing relations.
        val stable = stableOrder.flatMap { label -> fixedSections.filter { it.first == label } }
        val (toolRules, remainingFixed) = fixedSections
            .filterNot { it.first in stableOrder }
            .partition { it.first == "任务规则/工具协议" || it.first == STATIC_TOOLS }
        // Object-specific relationships usually change less often than live identity.
        // Keep unknown future sections rather than dropping or treating them as static.
        val (relationships, varying) = remainingFixed.partition { it.first == "当前人物关系" }
        val (responsibilities, recallAndState) = otherMemory.partition { it.first == "未完成责任" }
        val staticTools = toolRules.filter { it.first == STATIC_TOOLS }
        val currentTools = toolRules.filterNot { it.first == STATIC_TOOLS }
        if (autonomousCacheOrder) {
            // Stable envelope first; then the already selected historical
            // working set; finish with current relationship, tools and scene.
            // The three world-book slots remain reference data downstream.
            val historical = recallAndState.filter { it.first !in liveActorLabels }
            val liveActor = recallAndState.filter { it.first in liveActorLabels }
            return topWorldBooks + stable + staticTools + normalWorldBooks + core + historical +
                relationships + responsibilities + varying + currentTools + liveActor + liveScene + dynamicTail + bottomWorldBooks
        }
        // Tool selection can change every turn. Preserve low-frequency commitments
        // before it, and keep current scene/clock and current turn near the end.
        // Move only whole sections; never alter their text, scope or budget.
        return topWorldBooks + stable + staticTools + normalWorldBooks + core +
            relationships + responsibilities + varying + currentTools +
            recallAndState + liveScene + dynamicTail + bottomWorldBooks
    }
}
