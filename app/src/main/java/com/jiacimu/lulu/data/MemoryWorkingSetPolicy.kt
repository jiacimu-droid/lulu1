package com.jiacimu.lulu.data

internal data class MemoryPromptCandidate(
    val id: String,
    val section: String,
    val text: String,
    val priority: Int,
    val payload: String = text,
    val sources: Set<String> = emptySet(),
    val originalEvidence: Boolean = false,
    val derivedSummary: Boolean = false,
    val occurredAt: java.time.Instant? = null,
)

internal data class MemoryWorkingSelection(
    val sections: Map<String, String>,
    val selected: List<String>,
    val omitted: Map<String, String>,
    val usedCharacters: Int,
    val budget: Int,
    val protectedCharacters: Int,
    /** Ephemeral exact rendered snippets; never persisted in diagnostic records. */
    val selectedFragments: Map<String, Pair<String, String>> = emptyMap(),
    /** Only changed section renderings, to preserve legacy ranking when a fallback trims text. */
    val rankedSectionOverrides: Map<String, String> = emptyMap(),
)

/** One budget for the memory family. Core and executable responsibilities are never silently cut. */
internal object MemoryWorkingSetPolicy {
    /** State headers carry authority/time scope. Select their complete blocks,
     * never independent lines that can outlive the qualification above them. */
    fun auxiliaryCandidates(auxiliary: List<Pair<String, String>>): List<MemoryPromptCandidate> = buildList {
        auxiliary.forEachIndexed { group, (label, text) ->
            val block = mutableListOf<String>()
            var index = 0
            fun flush() {
                val body = block.joinToString("\n").trim()
                if (body.isNotBlank()) {
                    add(MemoryPromptCandidate("state:$group:${index++}", label, body, 900 - group * 35))
                }
                block.clear()
            }
            text.lineSequence().forEach { line ->
                // Authored renderers delimit context sections with these
                // headings; this is structure, not interpretation of intent.
                if (line.startsWith("【") && line.contains('】')) flush()
                block += line
            }
            flush()
        }
    }

    fun select(candidates: List<MemoryPromptCandidate>, budget: Int, protectedCharacters: Int = 0,
               sectionLimits: Map<String, Int> = emptyMap(),
               borrowUnusedSectionBudget: Boolean = false,
               nonBorrowableSections: Set<String> = emptySet(),
               chronologicalOutput: Boolean = false): MemoryWorkingSelection {
        val sections = linkedMapOf<String, MutableList<MemoryPromptCandidate>>()
        val omitted = linkedMapOf<String, String>()
        val selected = mutableListOf<String>()
        val selectedFragments = linkedMapOf<String, Pair<String, String>>()
        // Identical words from two different event IDs are two independent facts.
        // Only collapse a payload when its provenance set is also identical.
        val payloadSources = mutableMapOf<String, MutableSet<Set<String>>>()
        val originals = mutableSetOf<String>()
        val sectionCosts = mutableMapOf<String, Int>()
        var used = 0
        val available = (budget - protectedCharacters).coerceAtLeast(0)
        val ranked = candidates.sortedByDescending { it.priority }.distinctBy { it.id }
        fun trySelect(candidate: MemoryPromptCandidate, borrowing: Boolean) {
            if (candidate.id in selected) return
            val key = candidate.payload.trim().replace(Regex("\\s+"), " ")
            val duplicate = (candidate.sources in (payloadSources[key] ?: emptySet())) ||
                (candidate.derivedSummary && candidate.sources.isNotEmpty() &&
                candidate.sources.all(originals::contains))
            val sectionCost = candidate.text.length +
                if (candidate.section in sections) 1 else candidate.section.length + 1
            val cost = sectionCost + if (candidate.section !in sections && sections.isNotEmpty()) 2 else 0
            val reason = when {
                duplicate -> "同一原文已提供，不重复注入派生摘要"
                used + cost > available -> "统一记忆上下文字数预算"
                !borrowing && (sectionCosts[candidate.section] ?: 0) + sectionCost >
                    (sectionLimits[candidate.section] ?: Int.MAX_VALUE) -> "类别上下文字数预算"
                else -> null
            }
            if (reason != null) omitted[candidate.id] = reason
            else {
                sections.getOrPut(candidate.section) { mutableListOf() }.add(candidate)
                used += cost
                sectionCosts[candidate.section] = (sectionCosts[candidate.section] ?: 0) + sectionCost
                payloadSources.getOrPut(key) { mutableSetOf() }.add(candidate.sources.toSet())
                if (candidate.originalEvidence) originals.addAll(candidate.sources)
                selected.add(candidate.id)
                selectedFragments[candidate.id] = candidate.section to candidate.text
                omitted.remove(candidate.id)
            }
        }
        // Pass one gives each evidence family its own room, and keeps current
        // state/continuity ahead of low-priority historical summaries.
        ranked.forEach { trySelect(it, borrowing = false) }
        // Pass two only borrows *unused* room from the same overall budget.
        // A category's first-pass target must not waste available context when
        // no other eligible facts need it. Previously omitted facts remain
        // visible in diagnostics until genuinely injected.
        if (borrowUnusedSectionBudget && used < available) {
            // Positive section targets are soft and may borrow spare space.
            // An explicit ZERO is a disabled source channel, never a borrow target.
            // Full owner-configured recent turns live outside this bounded family.
            ranked.filter { omitted[it.id] == "类别上下文字数预算" &&
                (sectionLimits[it.section] ?: Int.MAX_VALUE) > 0 && it.section !in nonBorrowableSections }
                .forEach { trySelect(it, borrowing = true) }
        }
        val rankedOverrides = mutableMapOf<String, String>()
        val rendered = sections.mapValues { (title, candidatesInSection) ->
            val ordered = if (chronologicalOutput && candidatesInSection.all { it.occurredAt != null })
                candidatesInSection.sortedWith(compareBy<MemoryPromptCandidate> { it.occurredAt }.thenBy { it.id })
                else candidatesInSection
            if (ordered != candidatesInSection)
                rankedOverrides[title] = title + "\n" + candidatesInSection.joinToString("\n") { it.text }
            title + "\n" + ordered.joinToString("\n") { it.text }
        }
        return MemoryWorkingSelection(rendered, selected, omitted, used, budget,
            protectedCharacters, selectedFragments, rankedOverrides)
    }

    /** Actual sections sent to the provider can differ from the working-set draft
     * after relay memory-pressure reduction. Match intact candidate snippets in
     * the exact outgoing sections: never infer delivery from ranking or budget.
     * This returns opaque IDs only; source text stays transient in memory.
     */
    fun actuallyInjectedIds(selection: MemoryWorkingSelection,
                            outgoingSections: List<Pair<String, String>>): List<String> {
        val renderedBySection = outgoingSections.groupBy({ it.first }, { it.second })
        return selection.selected.filter { id ->
            val fragment = selection.selectedFragments[id] ?: return@filter false
            renderedBySection[fragment.first]?.any { it.contains(fragment.second) } == true
        }
    }
}

