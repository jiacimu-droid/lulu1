package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/**
 * Tracks historical fact validity without deleting old memories.
 *
 * A superseded memory remains in the archive for inspection/provenance, but normal recall only uses
 * entries that are not present as keys here. The replacement ID is retained for audit/debugging.
 */
internal object MemoryValidityStore {
    private const val PREFS_NAME = "lulu_memory_validity_v1"
    private const val KEY_SUPERSEDED_BY = "superseded_by"
    private const val KEY_EQUIVALENT_BY = "equivalent_by"
    private const val KEY_PRUNED_REASON = "pruned_reason"

    private val changeCounter = MutableStateFlow(0L)
    val revisions: StateFlow<Long> = changeCounter.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null
    private var supersededBy: Map<String, String> = emptyMap()
    private var equivalentBy: Map<String, String> = emptyMap()
    private var prunedReason: Map<String, String> = emptyMap()

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        supersededBy = decode(prefs?.getString(KEY_SUPERSEDED_BY, null))
        equivalentBy = decode(prefs?.getString(KEY_EQUIVALENT_BY, null))
        prunedReason = decode(prefs?.getString(KEY_PRUNED_REASON, null))
    }

    @Synchronized
    fun isActive(memoryId: String): Boolean =
        replacementId(memoryId) == null && memoryId !in equivalentBy && memoryId !in prunedReason

    /** An equivalent summary does not revoke access to its original evidence. */
    @Synchronized
    fun isValidRawSource(memoryId: String): Boolean =
        replacementId(memoryId) == null && memoryId !in prunedReason

    /** Supersession is not equivalence. Old records may only re-enter a historical lookup. */
    @Synchronized
    fun isRecallable(memoryId: String, historical: Boolean): Boolean =
        memoryId !in equivalentBy && memoryId !in prunedReason && (replacementId(memoryId) == null || historical)

    @Synchronized
    fun historicalLabel(memoryId: String): String =
        if (replacementId(memoryId) != null) "旧记录，已更正/替代，非当前事实；" else ""

    @Synchronized
    fun replacementId(memoryId: String): String? =
        LuluRepositories.memory.extractedReplacement(memoryId) ?: supersededBy[memoryId]

    @Synchronized
    fun supersessionSnapshot(): Map<String, String> = supersededBy + LuluRepositories.memory.extractedReplacements()

    /** The canonical snapshot already committed both the summary and the edge. */
    fun extractionChanged() { changeCounter.update { it + 1 } }

    @Synchronized
    fun equivalenceSnapshot(): Map<String, String> = equivalentBy.toMap()

    /** Equivalent wording is not a change of fact. Keep old evidence separate. */
    fun markEquivalent(redundantIds: Collection<String>, keeperId: String) =
        markEquivalent(redundantIds.associateWith { keeperId })

    @Synchronized
    fun markEquivalent(replacements: Map<String, String>) {
        val clean = replacements.filter { (old, keeper) -> old.isNotBlank() && keeper.isNotBlank() && old != keeper }
        if (clean.isEmpty()) return
        val previous = equivalentBy
        equivalentBy = previous + clean
        try {
            persist()
        } catch (error: Exception) {
            equivalentBy = previous
            throw error
        }
        clean.keys.forEach(MemoryEmbeddingIndex::removeMemory)
    }

    /** Hide genuinely obsolete or trivial clutter from ordinary recall while preserving raw evidence. */
    @Synchronized
    fun markPruned(memoryIds: Collection<String>, reason: String = "过时或低价值琐碎记忆归档") {
        val ids = memoryIds.map(String::trim).filter(String::isNotBlank).distinct()
        if (ids.isEmpty()) return
        val cleanReason = reason.trim().ifBlank { "过时或低价值琐碎记忆归档" }.take(120)
        prunedReason = prunedReason + ids.associateWith { cleanReason }
        ids.forEach(MemoryEmbeddingIndex::removeMemory)
        persist()
    }

    fun markSuperseded(oldMemoryId: String, replacementMemoryId: String) =
        markSuperseded(listOf(oldMemoryId), replacementMemoryId)

    @Synchronized
    fun markSuperseded(oldMemoryIds: Collection<String>, replacementMemoryId: String) {
        val clean = oldMemoryIds.map(String::trim)
            .filter { it.isNotBlank() && it != replacementMemoryId }
            .distinct()
        if (clean.isEmpty() || replacementMemoryId.isBlank()) return
        val previous = supersededBy
        supersededBy = previous + clean.associateWith { replacementMemoryId }
        try {
            persist()
        } catch (error: Exception) {
            supersededBy = previous
            throw error
        }
        clean.forEach(MemoryEmbeddingIndex::removeMemory)
    }

    @Synchronized
    fun removeMemory(memoryId: String) {
        if (memoryId.isBlank()) return
        MemoryEmbeddingIndex.removeMemory(memoryId)
        val next = supersededBy
            .filterKeys { it != memoryId }
        val nextEquivalent = equivalentBy.filterKeys { it != memoryId }
        val nextPruned = prunedReason.filterKeys { it != memoryId }
            // Do not reactivate older false facts merely because the newer correction was deleted.
            // Historical invalidation is evidence about chronology, not ownership of the new entry.
        if (next != supersededBy || nextEquivalent != equivalentBy || nextPruned != prunedReason) {
            supersededBy = next
            equivalentBy = nextEquivalent
            prunedReason = nextPruned
            persist()
        }
    }

    @Synchronized
    fun debugContext(memoryIds: Collection<String>): String {
        val rows = memoryIds.mapNotNull { oldId -> replacementId(oldId)?.let { newId -> oldId to newId } }
        val equivalents = memoryIds.mapNotNull { oldId -> equivalentBy[oldId]?.let { keptId -> oldId to keptId } }
        if (rows.isEmpty() && equivalents.isEmpty()) return ""
        return buildString {
            if (rows.isNotEmpty()) {
                appendLine("【历史事实替代关系】")
                rows.forEach { (oldId, newId) -> appendLine("- 旧 memoryId=$oldId 已由 memoryId=$newId 替代；旧条目仅保留历史记录，不代表当前事实。") }
            }
            if (equivalents.isNotEmpty()) {
                appendLine("【同义记忆归档】")
                equivalents.forEach { (oldId, keptId) -> appendLine("- memoryId=$oldId 与 memoryId=$keptId 语义等价；旧来源仍可审计，不代表事实发生变化。") }
            }
        }.trim()
    }

    private fun persist() {
        val objectValue = JSONObject().apply {
            supersededBy.forEach { (oldId, newId) -> put(oldId, newId) }
        }
        val duplicates = JSONObject().apply {
            equivalentBy.forEach { (oldId, keptId) -> put(oldId, keptId) }
        }
        val pruned = JSONObject().apply {
            prunedReason.forEach { (oldId, reason) -> put(oldId, reason) }
        }
        prefs?.let {
            check(it.edit().putString(KEY_SUPERSEDED_BY, objectValue.toString())
                .putString(KEY_EQUIVALENT_BY, duplicates.toString())
                .putString(KEY_PRUNED_REASON, pruned.toString()).commit()) { "记忆失效关系未能持久保存" }
        }
        changeCounter.update { it + 1 }
    }

    private fun decode(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            buildMap {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val oldId = keys.next()
                    val newId = root.optString(oldId).trim()
                    if (oldId.isNotBlank() && newId.isNotBlank() && oldId != newId) put(oldId, newId)
                }
            }
        }.getOrDefault(emptyMap())
    }
}
