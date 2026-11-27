package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryTier
import java.time.Instant
import java.util.UUID

/** Ephemeral index documents, not duplicate stored memories. */
internal object MemoryAuxiliaryIndex {
    private const val PREFIX = "memory-aux:"
    private fun id(role: String, category: String, originalId: String) =
        PREFIX + category + ":" + UUID.nameUUIDFromBytes("$role\u0000$category\u0000$originalId".toByteArray(Charsets.UTF_8))
    fun learningId(role: String, originalId: String) = id(role, "learning", originalId)
    fun developmentId(role: String, originalId: String) = id(role, "growth", originalId)
    fun isAuxiliary(id: String) = id.startsWith(PREFIX)

    fun entries(role: String, excluded: Set<String> = emptySet(), now: Instant = Instant.now()): List<MemoryEntry> {
        if (role.isBlank() || role.startsWith("resident:")) return emptyList()
        val learning = CharacterLearningLedger.embeddingEntries(role)
        val growth = CharacterDevelopmentStore.active(role).mapNotNull { item ->
            val evidence = item.evidence + item.counterEvidence
            if (item.personaField.isNotBlank() || evidence.isEmpty() || item.createdAt > now) return@mapNotNull null
            MemoryEntry(developmentId(role, item.id), role,
                "${item.kind.label}；${item.slot}；${item.content}",
                MemoryKind.Fact, "timeline-events:" + evidence.keys.joinToString("|"),
                item.createdAt, item.createdAt, 5, false, true,
                tier = MemoryTier.Stable, subject = item.kind.label, slot = item.slot,
                sourceRevisions = evidence)
        }
        val combined = learning + growth
        val events = LuluRepositories.memory.filterRawRecall(SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.eventsByIds(role, combined.flatMap(MemoryEntry::sourceIds).distinct())
        )).associateBy { it.id }
        return combined.filter { memory ->
            (memory.occurredAt ?: memory.createdAt) <= now && memory.sourceIds().isNotEmpty() &&
                memory.sourceIds().all { sourceId ->
                    sourceId !in excluded && events[sourceId]?.let { event ->
                        memory.sourceRevisions[sourceId] == event.revision
                    } == true
                }
        }
    }
}
