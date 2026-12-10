package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry

/**
 * L0: a query-local, streaming lexical locator over an already-authorized snapshot.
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
    )

    internal fun mayContainAny(text: String, queryTerms: Set<String>): Boolean {
        if (queryTerms.isEmpty()) return false
        val lower = text.lowercase()
        return queryTerms.any(lower::contains)
    }

    private fun searchableText(memory: MemoryEntry): String =
        listOf(memory.subject, memory.slot, memory.sceneKey, memory.content).joinToString(" ")

    fun select(memories: List<MemoryEntry>, queryTerms: Set<String>): Selection {
        if (queryTerms.isEmpty() || memories.isEmpty())
            return Selection(queryTerms, emptySet(), memories.size, 0)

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
        val effective = if (memories.size < 20) queryTerms else queryTerms.filter { term ->
            (counts[term] ?: 0).toDouble() / memories.size <= 0.15
        }.toSet().ifEmpty { queryTerms }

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
}
