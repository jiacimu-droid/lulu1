package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the persistent embedding index aligned with memory lifecycle events.
 *
 * New or edited memories are embedded ahead of recall, while deleted, disabled or superseded
 * memories lose their vector files. Recall still has a bounded on-demand fallback for resilience.
 */
internal object MemoryEmbeddingLifecycle {
    private const val BATCH_SIZE = 24
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val characterJobs = mutableMapOf<String, Job>()
    private val signatures = ConcurrentHashMap<String, Map<String, Int>>()
    private val indexMutex = Mutex()
    private var started = false
    private var appContext: Context? = null
    private val coverage = MutableStateFlow<Map<String, String>>(emptyMap())
    val coverageState = coverage.asStateFlow()
    private fun updateCoverage(role: String, message: String) { coverage.value = coverage.value + (role to message) }
    private fun manifest(context: Context) = context.getSharedPreferences("lulu_memory_index_manifest_v1", Context.MODE_PRIVATE)
    fun clearRole(role: String) {
        val app = appContext ?: return
        val storage = manifest(app)
        (storage.getStringSet(role, emptySet()).orEmpty() + signatures.remove(role).orEmpty().keys)
            .forEach(MemoryEmbeddingIndex::removeMemory)
        storage.edit().remove(role).commit()
        updateCoverage(role, "已清除旧索引")
    }

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (started) return
        started = true
        scope.launch {
            while (true) {
                delay(15L * 60_000L)
                MigratedDomainStores.characters.settings.value.keys.forEach { characterId ->
                    try { sync(characterId, LuluRepositories.memory.observeMemories(characterId).first()) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* next scheduled scan retries missing documents */ }
                }
            }
        }
        scope.launch {
            MigratedDomainStores.characters.settings.collectLatest { settings ->
                val live = settings.keys
                characterJobs.keys.filterNot(live::contains).forEach { characterId ->
                    characterJobs.remove(characterId)?.cancel()
                    clearRole(characterId)
                }
                live.forEach { characterId ->
                    if (characterId in characterJobs) return@forEach
                    characterJobs[characterId] = scope.launch {
                        LuluRepositories.memory.observeMemories(characterId).collectLatest { memories ->
                            try { sync(characterId, memories) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* keep the observer alive for retries */ }
                        }
                    }
                }
            }
        }
    }

    private suspend fun sync(characterId: String, memories: List<MemoryEntry>) = indexMutex.withLock {
        val validIds = liveMemoryIds(memories, characterId)
        val ordinary = memories.filter { memory ->
            memory.canRecallProactively && !memory.isCoreMemory() &&
                MemoryValidityStore.isActive(memory.id) && memory.id in validIds &&
                DigitalLifeProfileStore.allowsTimestamp(characterId, memory.occurredAt ?: memory.createdAt)
        }
        val auxiliary = MemoryAuxiliaryIndex.entries(characterId)
        val active = ordinary + auxiliary
        val previous = signatures[characterId].orEmpty()
        val model = MemoryModelRuntime.embeddingConnection()
        val modelKey = "${model?.baseUrl}|${model?.model}"
        val current = active.associate { memory -> memory.id to (31 * signature(memory) + modelKey.hashCode()) }
        val app = appContext ?: return@withLock
        val manifest = manifest(app)
        val previousIds = previous.keys + manifest.getStringSet(characterId, emptySet()).orEmpty()
        val liveIds = current.keys
        (previousIds - liveIds).forEach(MemoryEmbeddingIndex::removeMemory)
        if (manifest.getStringSet(characterId, emptySet()).orEmpty() != liveIds)
            check(manifest.edit().putStringSet(characterId, liveIds.toSet()).commit())

        if (!MemoryModelRuntime.vectorEnabled()) {
            // Do not mark the active memories as indexed while vectors are disabled. If the setting
            // is later enabled, the next memory emission or app restart will index the full set.
            signatures[characterId] = previous.filterKeys(current::containsKey)
            updateCoverage(characterId, "向量检索未开启；原始记忆和本地检索仍可用")
            return@withLock
        }
        val connection = MemoryModelRuntime.embeddingConnection() ?: run {
            updateCoverage(characterId, "待配置 Embedding 模型")
            return@withLock
        }
        // Residents retain full local evidence search; this optional indexing
        // must not secretly consume their owner-selected daily model slots.
        if (characterId.startsWith("resident:")) {
            updateCoverage(characterId, "居民使用本地检索，避免额外向量收费")
            return@withLock
        }
        // Recheck actual disk coverage, not just in-process signatures. Old
        // caches, failed writes and interrupted migrations must recover.
        val documents = active.associate { memory -> memory.id to MemoryEmbeddingIndex.documents(connection, memory) }
        val missing = active.sortedByDescending { it.occurredAt ?: it.createdAt }.flatMap { memory ->
            documents.getValue(memory.id).mapIndexedNotNull { index, document ->
                if (MemoryEmbeddingIndex.has(document.key, memory.id)) null else Triple(index, memory, document)
            }
        }.sortedBy { it.first }.map { it.second to it.third }
        val total = documents.values.sumOf { it.size }
        fun report(pending: Int, note: String = "") = updateCoverage(characterId,
            "已索引向量 ${(total - pending).coerceAtLeast(0)}/$total · 普通记忆 ${ordinary.size} 条 · 成长/学习/工具经验 ${auxiliary.size} 条 · 待补 $pending" +
                if (note.isBlank()) "" else " · $note")
        report(missing.size)
        // Bounded incremental migration avoids billing a whole library on the
        // first app launch. Subsequent emissions and periodic scans resume it.
        missing.take(BATCH_SIZE * 2).chunked(BATCH_SIZE).forEach { batch ->
            val evidence = batch.joinToString("|") { it.second.key }
            if (!BackgroundModelRequestBudget.claim(app, characterId,
                    "向量索引", "缺失记忆向量", evidence = evidence)) {
                report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) },
                    "退避等待重试")
                return@withLock
            }
            val embedResult = com.jiacimu.lulu.ai.LuluAiServices.gateway
                .embed(connection, batch.map { it.second.text })
            val vectors = embedResult.getOrNull()?.takeIf { it.size == batch.size } ?: run {
                val reason = embedResult.exceptionOrNull()?.message?.trim()?.take(80)
                    ?.ifBlank { "嵌入接口请求失败" } ?: "嵌入返回数量不匹配"
                report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) },
                    "最近失败：$reason")
                return@withLock
            }
            val currentAux = if (batch.any { MemoryAuxiliaryIndex.isAuxiliary(it.first.id) })
                MemoryAuxiliaryIndex.entries(characterId).associateBy { it.id } else emptyMap()
            batch.forEachIndexed { index, (memory, document) ->
                synchronized(SharedExperienceTimeline) {
                    if (MemoryModelRuntime.vectorEnabled() &&
                        MemoryModelRuntime.embeddingConnection() == connection &&
                        memoryHasLiveSources(memory, characterId) && MemoryValidityStore.isActive(memory.id) &&
                        (if (MemoryAuxiliaryIndex.isAuxiliary(memory.id)) currentAux[memory.id] == memory
                            else LuluRepositories.memory.snapshot(characterId).any { it == memory })) {
                        MemoryEmbeddingIndex.put(document.key, memory.id, vectors[index])
                    }
                }
            }
        }
        val touched = missing.take(BATCH_SIZE * 2).mapTo(hashSetOf()) { it.first.id }
        active.filter { it.id in touched || previous[it.id] != current[it.id] }.forEach { memory ->
            val keys = documents.getValue(memory.id).mapTo(hashSetOf()) { it.key }
            if (keys.isNotEmpty() && keys.all { MemoryEmbeddingIndex.has(it, memory.id) }) {
                MemoryEmbeddingIndex.retain(memory.id, keys)
            }
        }
        signatures[characterId] = current
        report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) })
    }

    private fun signature(memory: MemoryEntry): Int = 31 * memory.content.hashCode() +
        17 * memory.content.length + memory.canRecallProactively.hashCode() +
        31 * memory.subject.hashCode() + 17 * memory.slot.hashCode() + memory.sceneKey.hashCode()
}
