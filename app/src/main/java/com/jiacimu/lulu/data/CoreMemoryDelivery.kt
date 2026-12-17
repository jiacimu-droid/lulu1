package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryTier
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Role-world permanent memory is a separate, evidence-checked prompt channel. */
internal object CoreMemoryDelivery {
    private val reviewHeading = Regex("结果复查[：:｜|\\s]+[^。；;\\n]{0,30}")
    private val unverifiedResult = Regex("效果(?:仍|尚)?未确认|(?:尚|仍)?无达标证据|没有达标证据|未见达标证据")

    internal fun isTransientReview(content: String): Boolean =
        reviewHeading.findAll(content).any { unverifiedResult.containsMatchIn(it.value) }

    internal fun withoutTransientCore(memory: MemoryEntry): MemoryEntry =
        if ((memory.isCoreMemory() || memory.tier == MemoryTier.Stable) && isTransientReview(memory.content)) {
            memory.copy(pinned = false, tier = MemoryTier.Episode)
        } else memory

    internal fun eligible(memory: MemoryEntry): Boolean =
        memory.isCoreMemory() && !isTransientReview(memory.content)

    internal fun distinctCore(memories: List<MemoryEntry>): List<MemoryEntry> {
        val keepers = mutableMapOf<Pair<List<Any?>, String>, MutableList<MemoryEntry>>()
        val hidden = hashSetOf<String>()
        for (memory in memories.sortedWith(MemorySemanticConsolidation.keeperOrder)) {
            // Independent emotional experiences must not be conflated merely
            // because their wording is similar. Non-fact entries require the
            // exact same source versions, body and event time.
            val detail = if (memory.kind == MemoryKind.Fact)
                MemorySemanticConsolidation.localDetailKey(memory.content)
            else memory.content.trim()
            if (detail.isBlank()) continue
            val key = MemorySemanticConsolidation.scopeKey(memory) to detail
            val matching = keepers.getOrPut(key, ::mutableListOf)
            if (matching.any { equivalentWireFact(it, memory) }) hidden += memory.id
            else matching += memory
        }
        return memories.filter { it.id !in hidden }
    }

    private fun equivalentWireFact(a: MemoryEntry, b: MemoryEntry): Boolean {
        val sharedSources = a.sourceIds().toSet().intersect(b.sourceIds().toSet())
        // The same event at different explicit revisions is not equivalent,
        // even if a stale extractor happened to repeat the same sentence.
        if (sharedSources.any { id ->
            val av = a.sourceRevisions[id]
            val bv = b.sourceRevisions[id]
            av != null && bv != null && av != bv
        }) return false
        if (a.kind == MemoryKind.Fact)
            return MemorySemanticConsolidation.sameTimeScope(listOf(a, b))
        val sourceIds = a.sourceIds().filter(String::isNotBlank).toSet()
        return sourceIds.isNotEmpty() && sourceIds == b.sourceIds().toSet() &&
            sourceIds.all { id -> a.sourceRevisions[id] != null &&
                a.sourceRevisions[id] == b.sourceRevisions[id] } &&
            a.occurredAt != null && a.occurredAt == b.occurredAt
    }

    /** One request's canonical core and the exact equivalent rows represented
     * by it. Filter unavailable sources BEFORE picking a representative.
     * This is a wire projection only; no memory or evidence is rewritten. */
    internal data class Projection(
        val entries: List<MemoryEntry>,
        val representedIds: Set<String>,
    )

    internal fun project(memories: List<MemoryEntry>): Projection =
        Projection(distinctCore(memories), memories.mapTo(linkedSetOf()) { it.id })

    internal fun activeProjection(
        characterId: String,
        excluded: (MemoryEntry) -> Boolean = { false },
    ): Projection = project(if (characterId.isBlank()) emptyList() else memoriesWithLiveSources(
        LuluRepositories.memory.snapshot(characterId)
            .filter { eligible(it) && MemoryValidityStore.isActive(it.id) && !excluded(it) },
        characterId,
    ))

    fun active(characterId: String): List<MemoryEntry> = activeProjection(characterId).entries

    fun render(memories: List<MemoryEntry>): String =
        if (memories.isEmpty()) "" else buildString {
            appendLine("【持续生效的核心记忆｜独立于普通召回名额】")
            appendLine("仅在有关时自然使用，不逐条复述；当前明确纠正优先，临时状态不覆盖长期事实。")
            memories.forEach {
                // Core memories previously carried no time at all, so the
                // model could not tell a years-old fact from a fresh one.
                val at = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .format((it.occurredAt ?: it.createdAt).atZone(java.time.ZoneId.systemDefault()))
                appendLine("- （$at）${it.content.trim().replace("\n", " ")}")
            }
        }.trim()
}

/** A record of SUCCESSFUL character-model requests, not a guess based on recall.
 * Stores only IDs/metadata, never the private prompt, response or API key.
 * History survives app restart. Expired/deleted sources remain *historical* IDs,
 * and are not reintroduced into the next prompt. */
internal data class CoreMemoryInjectionReceipt(
    val at: Instant,
    val source: String,
    val contextMode: String,
    val coreIds: List<String>,
)

internal object CoreMemoryInjectionAudit {
    private const val PREFS = "lulu_core_memory_injection_audit_v1"
    private const val MAX_HISTORY = 12
    @Volatile private var preferences: android.content.SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun recent(characterId: String): List<CoreMemoryInjectionReceipt> {
        if (characterId.isBlank()) return emptyList()
        val raw = preferences?.getString("role:$characterId", null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val at = runCatching { Instant.parse(item.optString("at")) }.getOrNull()
                    ?: return@mapNotNull null
                val ids = item.optJSONArray("ids") ?: JSONArray()
                CoreMemoryInjectionReceipt(at, item.optString("source"),
                    item.optString("mode"), (0 until ids.length()).map { ids.optString(it) }
                        .filter(String::isNotBlank).distinct())
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized fun recordSuccess(
        characterId: String,
        source: String,
        contextMode: String,
        coreIds: List<String>,
        at: Instant = Instant.now(),
    ) {
        if (characterId.isBlank()) return
        if (preferences == null) return
        // A successful request with zero valid Core entries is still useful.
        val records = (listOf(CoreMemoryInjectionReceipt(at, source.take(100),
            contextMode.take(60), coreIds.distinct())) + recent(characterId)).take(MAX_HISTORY)
        persist(characterId, records)
    }

    /** Privacy invariant: deleting a memory also removes its IDs from audit history. */
    @Synchronized fun removeMemory(characterId: String, memoryId: String) {
        if (characterId.isBlank() || memoryId.isBlank()) return
        val old = recent(characterId)
        if (old.none { memoryId in it.coreIds }) return
        persist(characterId, old.map { it.copy(coreIds = it.coreIds - memoryId) })
    }

    /** A full character reset must forget the audit too. */
    @Synchronized fun clearCharacter(characterId: String) {
        if (characterId.isNotBlank()) preferences?.edit()?.remove("role:$characterId")?.apply()
    }

    private fun persist(characterId: String, records: List<CoreMemoryInjectionReceipt>) {
        val prefs = preferences ?: return
        val array = JSONArray()
        records.take(MAX_HISTORY).forEach { record ->
            val ids = JSONArray()
            record.coreIds.forEach { ids.put(it) }
            array.put(JSONObject().put("at", record.at.toString())
                .put("source", record.source).put("mode", record.contextMode)
                .put("ids", ids))
        }
        prefs.edit().putString("role:$characterId", array.toString()).apply()
    }
}

