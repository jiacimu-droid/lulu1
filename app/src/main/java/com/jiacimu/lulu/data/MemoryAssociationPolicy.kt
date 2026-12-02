package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import java.time.Duration
import java.time.Instant
import kotlin.math.exp

internal data class MemoryAssociationHit(val memory: MemoryEntry, val viaId: String, val reason: String, val depth: Int)

/** Evidence graph, reconstructed from valid memories; no guessed causal relationships are stored. */
internal object MemoryAssociationPolicy {
    private val generic = setOf("用户", "角色", "本人", "我", "你", "偏好", "事实", "日常", "其他", "关系", "情绪")
    private fun normalized(value: String) = value.lowercase().filter(Char::isLetterOrDigit)
    private fun keys(memory: MemoryEntry): Set<String> = buildSet {
        // A legacy batch covers many unrelated turns: it must not make a giant clique.
        if (memory.source.startsWith("timeline-events:")) memory.sourceIds().forEach { add("evidence:$it") }
        val subject = normalized(memory.subject)
        val slot = normalized(memory.slot)
        if (subject.isNotBlank() && slot.length >= 2 && slot !in generic) add("slot:$subject:$slot")
        // Different details about the SAME specifically named person/object can
        // connect an objective episode to a personal reaction. Broad "user"/"role"
        // labels intentionally create no such edges.
        if (subject.length >= 2 && subject !in generic) add("subject:$subject")
        val scene = normalized(memory.sceneKey)
        if (scene.isNotBlank()) add("scene:$scene")
    }

    fun expand(memories: List<MemoryEntry>, seeds: List<MemoryEntry>, limit: Int = 16,
               replacements: Map<String, String> = emptyMap()): List<MemoryAssociationHit> {
        if (seeds.isEmpty() || limit <= 0) return emptyList()
        val index = mutableMapOf<String, MutableList<MemoryEntry>>()
        memories.forEach { memory -> keys(memory).forEach { index.getOrPut(it) { mutableListOf() }.add(memory) } }
        // Only edges connecting authorized records in this exact working set survive.
        // A replacement is evidence of revision, not proof that the old assertion was true.
        val byId = memories.associateBy(MemoryEntry::id)
        val revisions = mutableMapOf<String, MutableList<MemoryEntry>>()
        replacements.forEach { (oldId, newId) ->
            val old = byId[oldId]
            val new = byId[newId]
            if (old != null && new != null && oldId != newId && old.characterId == new.characterId) {
                revisions.getOrPut(oldId) { mutableListOf() }.add(new)
                revisions.getOrPut(newId) { mutableListOf() }.add(old)
            }
        }
        val seen = seeds.mapTo(mutableSetOf(), MemoryEntry::id)
        val hits = mutableListOf<MemoryAssociationHit>()
        // Bound weak fanout across the entire two-hop expansion, per owner and key.
        // A crowded topic still yields its best records; it is never dropped wholesale.
        val weakFanout = mutableMapOf<Pair<String, String>, Int>()
        var frontier = seeds.take(8)
        for (depth in 1..2) {
            val next = mutableListOf<MemoryEntry>()
            frontier.forEach { seed ->
                revisions[seed.id].orEmpty()
                    .filter { it.characterId == seed.characterId }
                    .sortedByDescending { it.occurredAt ?: it.createdAt }
                    .forEach { memory ->
                        if (hits.size < limit && seen.add(memory.id)) {
                            hits += MemoryAssociationHit(memory, seed.id, "同一事实的真实修订关系", depth)
                            next += memory
                        }
                    }
                keys(seed).sortedBy { if (it.startsWith("evidence:")) 0 else 1 }.forEach keyLoop@ { key ->
                    val linked = index[key].orEmpty().filter { it.characterId == seed.characterId }
                    val exact = key.startsWith("evidence:")
                    val ownerKey = seed.characterId to key
                    val maxPerKey = if (exact) limit else
                        ((if (key.startsWith("subject:")) 4 else 6) - (weakFanout[ownerKey] ?: 0))
                    if (maxPerKey <= 0) return@keyLoop
                    linked.filter { it.id !in seen }.sortedWith(compareByDescending<MemoryEntry> { it.strength }
                        .thenByDescending { it.occurredAt ?: it.createdAt }.thenBy { it.id }).take(maxPerKey).forEach { memory ->
                        if (hits.size < limit && seen.add(memory.id)) {
                            hits += MemoryAssociationHit(memory, seed.id,
                                when {
                                    key.startsWith("evidence:") -> "同一原始事件"
                                    key.startsWith("scene:") -> "同一场景"
                                    key.startsWith("subject:") -> "同一具体对象"
                                    else -> "同一对象的具体事实槽位"
                                }, depth)
                            next += memory
                            if (!exact) weakFanout[ownerKey] = (weakFanout[ownerKey] ?: 0) + 1
                        }
                    }
                }
            }
            frontier = next
        }
        return hits
    }

    /** Rank only provenance-backed edges; close evidence is stronger than a broad shared subject. */
    fun associationWeight(hit: MemoryAssociationHit): Double = (when (hit.reason) {
        "同一事实的真实修订关系" -> 0.98
        "同一原始事件" -> 0.95
        "同一场景" -> 0.70
        "同一具体对象" -> 0.60
        else -> 0.50
    } / hit.depth.coerceAtLeast(1)).coerceIn(0.0, 1.0)

    /** Importance and recency compete only among relevant/associated candidates. */
    fun priority(memory: MemoryEntry, relevance: Double, association: Double = 0.0,
                 now: Instant = Instant.now()): Double {
        val ageDays = Duration.between(memory.occurredAt ?: memory.createdAt, now).seconds.coerceAtLeast(0) / 86_400.0
        val recency = exp(-ageDays / 7.0)
        val importance = memory.strength.coerceIn(1, 10) / 10.0
        return relevance.coerceAtLeast(0.0) * 0.65 + importance * 0.20 + recency * 0.15 + association.coerceIn(0.0, 1.0) * 0.20
    }

    fun localRelevant(memories: List<MemoryEntry>, query: String, limit: Int = 18,
                      now: Instant = Instant.now()): List<MemoryEntry> {
        val terms = memorySearchTerms(query)
        if (terms.isEmpty()) return emptyList()
        val direct = memories.mapNotNull { memory ->
            val overlap = terms.intersect(memorySearchTerms(memory.content + " " + memory.subject + " " + memory.slot)).size
            if (overlap == 0) null else memory to priority(memory, overlap.toDouble() / (overlap + 3), now = now)
        }.sortedByDescending { it.second }.take(32)
        val graph = expand(memories, direct.map { it.first }, limit = 12)
        val scores = direct.associate { it.first.id to it.second }.toMutableMap()
        graph.forEach { hit -> scores[hit.memory.id] = maxOf(scores[hit.memory.id] ?: 0.0,
            priority(hit.memory, 0.10, associationWeight(hit), now)) }
        return (direct.map { it.first } + graph.map { it.memory }).distinctBy(MemoryEntry::id)
            .sortedByDescending { scores[it.id] }.take(limit.coerceAtLeast(0))
    }
}
