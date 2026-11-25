package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
    private val signatures = mutableMapOf<String, Map<String, Int>>()
    private val indexMutex = Mutex()
    private var started = false
    private var appContext: Context? = null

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
                    signatures.remove(characterId)?.keys?.forEach(MemoryEmbeddingIndex::removeMemory)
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
        val active = memories.filter { memory ->
            memory.canRecallProactively &&
                MemoryValidityStore.isActive(memory.id) && memoryHasLiveSources(memory, characterId) &&
                DigitalLifeProfileStore.allowsTimestamp(characterId, memory.occurredAt ?: memory.createdAt)
        }
        val previous = signatures[characterId].orEmpty()
        val model = MemoryModelRuntime.embeddingConnection()
        val modelKey = "${model?.baseUrl}|${model?.model}"
        val current = active.associate { memory -> memory.id to (31 * signature(memory) + modelKey.hashCode()) }
        (previous.keys - current.keys).forEach(MemoryEmbeddingIndex::removeMemory)

        if (!MemoryModelRuntime.vectorEnabled()) {
            // Do not mark the active memories as indexed while vectors are disabled. If the setting
            // is later enabled, the next memory emission or app restart will index the full set.
            signatures[characterId] = previous.filterKeys(current::containsKey)
            return@withLock
        }
        val connection = MemoryModelRuntime.embeddingConnection() ?: return@withLock
        val app = appContext ?: return@withLock
        // Residents retain full local evidence search; this optional indexing
        // must not secretly consume their owner-selected daily model slots.
        if (characterId.startsWith("resident:")) return@withLock
        // Recheck actual disk coverage, not just in-process signatures. Old
        // caches, failed writes and interrupted migrations must recover.
        val documents = active.associate { memory -> memory.id to MemoryEmbeddingIndex.documents(connection, memory) }
        val missing = active.sortedByDescending { it.occurredAt ?: it.createdAt }.flatMap { memory ->
            documents.getValue(memory.id).filterNot { MemoryEmbeddingIndex.has(it.key, memory.id) }
                .map { memory to it }
        }
        // Bounded incremental migration avoids billing a whole library on the
        // first app launch. Subsequent emissions and periodic scans resume it.
        missing.take(BATCH_SIZE * 2).chunked(BATCH_SIZE).forEach { batch ->
            val evidence = batch.joinToString("|") { it.second.key }
            if (!BackgroundModelRequestBudget.claim(app, characterId,
                    "向量索引", "缺失记忆向量", evidence = evidence)) return@withLock
            val vectors = com.jiacimu.lulu.ai.LuluAiServices.gateway
                .embed(connection, batch.map { it.second.text })
                .getOrNull()?.takeIf { it.size == batch.size } ?: return@withLock
            batch.forEachIndexed { index, (memory, document) ->
                synchronized(SharedExperienceTimeline) {
                    if (MemoryModelRuntime.vectorEnabled() &&
                        MemoryModelRuntime.embeddingConnection() == connection &&
                        memoryHasLiveSources(memory, characterId) && MemoryValidityStore.isActive(memory.id) &&
                        LuluRepositories.memory.snapshot(characterId).any { it == memory }) {
                        MemoryEmbeddingIndex.put(document.key, memory.id, vectors[index])
                    }
                }
            }
        }
        active.forEach { memory ->
            val keys = documents.getValue(memory.id).mapTo(hashSetOf()) { it.key }
            if (keys.isNotEmpty() && keys.all { MemoryEmbeddingIndex.has(it, memory.id) }) {
                MemoryEmbeddingIndex.retain(memory.id, keys)
            }
        }
        signatures[characterId] = current
    }

    private fun signature(memory: MemoryEntry): Int = 31 * memory.content.hashCode() +
        17 * memory.content.length + memory.canRecallProactively.hashCode()
}
