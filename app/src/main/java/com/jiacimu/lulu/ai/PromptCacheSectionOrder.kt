package com.jiacimu.lulu.ai

/**
 * Prefix reuse without losing any live context.
 * TOP/NORMAL/BOTTOM worldbook placement is preserved. The only memory
 * promoted to the stable prefix is the explicit, always-delivered core.
 */
internal object PromptCacheSectionOrder {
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
        // The gateway's common rule block contains scene-specific expression guidance
        // and conditional memory-use instructions. Relationship and game capability
        // can change with current state/Decision. Keep these intact but after core.
        // The identity projection also includes current rhythms, life day and resident location.
        val varyingLabels = setOf("角色身份", "任务规则/工具协议", "当前人物关系", "当前真实游戏能力")
        val (stable, varying) = fixedSections.partition { it.first !in varyingLabels }
        return topWorldBooks + stable + normalWorldBooks + core +
            varying + liveScene + otherMemory + dynamicTail + bottomWorldBooks
    }
}
