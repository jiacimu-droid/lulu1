package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry

/**
 * L0: persisted exact term postings, with streaming lookup when unavailable.
 * L1: the canonical MemoryEntry summaries (ranked only when needed).
 * L2: the existing raw timeline evidence selected by UnifiedMemoryOrchestrator.
 *
 * This is derived data, not a second archive. No new model request, persisted text,
 * truncation of search terms or change to the configured memory budget. The substring
 * preflight is only a necessary condition; the same exact tokenizer decides every hit.
 * We intentionally do not keep an unbounded full-archive term map in the working set.
 */
internal object LayeredMemoryRecallIndex {
    internal data class Selection(
        val effectiveTerms: Set<String>,
        val matchingIds: Set<String>,
        val scannedRecords: Int,
        val verifiedRecords: Int,
        val persisted: Boolean = false,
    )

    internal fun mayContainAny(text: String, queryTerms: Set<String>): Boolean {
        if (queryTerms.isEmpty()) return false
        val lower = text.lowercase()
        return queryTerms.any(lower::contains)
    }

    private fun searchableText(memory: MemoryEntry): String =
        listOf(memory.subject, memory.slot, memory.sceneKey, memory.content).joinToString(" ")

    fun select(
        memories: List<MemoryEntry>, queryTerms: Set<String>, postings: MemoryRecallProjection.Reader? = null,
    ): Selection {
        if (queryTerms.isEmpty() || memories.isEmpty())
            return Selection(queryTerms, emptySet(), memories.size, 0)

        if (postings != null) {
            val eligible = memories.mapTo(hashSetOf(), MemoryEntry::id)
            val byTerm = postings.lexical(queryTerms).mapValues { (_, ids) -> ids.filter(eligible::contains) }
            val effective = effectiveTerms(queryTerms, memories.size) { byTerm[it].orEmpty().size }
            val selected = effective.flatMapTo(hashSetOf()) { byTerm[it].orEmpty() }
            return Selection(effective, selected, memories.size, 0, persisted = true)
        }

        val counts = hashMapOf<String, Int>()
        val matches = hashSetOf<String>()
        var verified = 0
        // Count document frequency against the WHOLE eligible set, not just hits.
        // Store IDs and per-query counts, never the full archive's tokenized texts.
        for (memory in memories) {
            if (!mayContainAny(searchableText(memory), queryTerms)) continue
            verified++
            val words = MemorySearchTermCache.memoryTextAndTerms(memory).second
            var matched = false
            for (term in queryTerms) {
                if (term in words) {
                    counts[term] = (counts[term] ?: 0) + 1
                    matched = true
                }
            }
            if (matched) matches += memory.id
        }
        val effective = effectiveTerms(queryTerms, memories.size) { counts[it] ?: 0 }

        // If frequent terms were removed, recheck only actual first-pass matches.
        // The bounded existing term cache handles warm reads. No full posting matrix.
        val selected = if (effective == queryTerms) matches else memories.asSequence()
            .filter { it.id in matches }
            .filter { mayContainAny(searchableText(it), effective) }
            .filter { memory ->
                val words = MemorySearchTermCache.memoryTextAndTerms(memory).second
                effective.any(words::contains)
            }
            .mapTo(hashSetOf(), MemoryEntry::id)
        return Selection(effective, selected, memories.size, verified)
    }

    private fun effectiveTerms(queryTerms: Set<String>, size: Int, frequency: (String) -> Int): Set<String> =
        if (size < 20) queryTerms else queryTerms.filterTo(linkedSetOf()) { term ->
            frequency(term).toDouble() / size <= 0.15
        }.ifEmpty { queryTerms }
}
