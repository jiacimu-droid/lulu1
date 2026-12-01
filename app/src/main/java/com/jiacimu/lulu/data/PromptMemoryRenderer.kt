package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry

/** Bounded *view* of ranked recalled memories. Originals and provenance remain untouched.
 * A long highest-ranked record must not silently evict every smaller relevant memory.
 */
internal object PromptMemoryRenderer {
    fun render(memories: List<MemoryEntry>, characterBudget: Int): String = renderWithTrace(memories, characterBudget).text

    fun renderWithTrace(memories: List<MemoryEntry>, characterBudget: Int,
                        matchedExcerpts: Map<String, String> = emptyMap()): RenderedMemorySection {
        if (memories.isEmpty() || characterBudget < 140) return RenderedMemorySection()
        val header = "相关经历摘要（仅供联想；时间、原话与结果以权威记录为准）："
        val lines = mutableListOf(header)
        val ids = mutableListOf<String>()
        val truncated = mutableListOf<String>()
        var remaining = characterBudget - header.length - 1
        val perEntry = if (characterBudget >= 6_000) 1_500 else 850
        for (memory in memories) {
            // Previously a raw UTC instant (e.g. 2026-10-27T02:15:00Z), which
            // reads 8 hours off local time in Shanghai and misleads exactly
            // the night-to-morning reasoning. Render local readable time.
            val at = memoryLocalTime(memory.occurredAt ?: memory.createdAt)
            val prefix = "- （$at）[${memory.perspective.label}] " + MemoryValidityStore.historicalLabel(memory.id)
            val space = (remaining - prefix.length - 1).coerceAtLeast(0)
            if (space < 65) break
            val clean = (matchedExcerpts[memory.id] ?: memory.content).trim().replace(Regex("\\s+"), " ")
            val allowance = minOf(space, perEntry)
            val shown = if (clean.length <= allowance) clean else clean.take(allowance - 1) + "…"
            lines += prefix + shown
            ids += memory.id
            if (memory.id in matchedExcerpts || shown.length < clean.length) truncated += memory.id
            remaining -= prefix.length + shown.length + 1
        }
        return if (lines.size <= 1) RenderedMemorySection() else RenderedMemorySection(lines.joinToString("\n"), ids, truncated)
    }
}

