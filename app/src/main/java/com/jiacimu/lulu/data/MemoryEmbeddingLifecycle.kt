package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val characterJobs = mutableMapOf<String, Job>()
    private val signatures = ConcurrentHashMap<String, Map<String, Int>>()
    private val indexMutex = Mutex()
    private var started = false
    private var appContext: Context? = null
    private val manualJobs = ConcurrentHashMap.newKeySet<String>()
    private val manualStop = ConcurrentHashMap.newKeySet<String>()
    fun stopManual(role: String) { if (role in manualJobs) manualStop.add(role) }
    private val manual = MutableStateFlow<Set<String>>(emptySet())
    val manualState = manual.asStateFlow()
    private var configRefresh: Job? = null
    private val configurationListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("memory_vector_enabled", "memory_embedding_url", "memory_embedding_key", "memory_embedding_model")) {
            configRefresh?.cancel()
            configRefresh = scope.launch {
                delay(800)
                MigratedDomainStores.characters.settings.value.keys.forEach { role ->
                    if (role !in manualJobs) safeSync(role)
                }
            }
        }
    }
    private val coverage = MutableStateFlow<Map<String, String>>(emptyMap())
    val coverageState = coverage.asStateFlow()
    @Synchronized
    private fun updateCoverage(role: String, message: String) { coverage.value = coverage.value + (role to message) }

    private suspend fun safeSync(role: String): Int? = try {
        sync(role, LuluRepositories.memory.observeMemories(role).first())
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) {
        updateCoverage(role, "向量维护中断；原始记忆保留，稍后重试")
        null
    }

    /** Explicit user action: test the selected provider, then resume only missing vectors.
     * The application-owned job survives closing the settings page; stops on failure/no progress. */
    @Synchronized
    fun startManual(role: String): Boolean {
        if (role.isBlank() || role.startsWith("resident:") || !manualJobs.add(role)) return false
        manualStop.remove(role)
        manual.value = manualJobs.toSet()
        scope.launch {
            try {
                val connection = MemoryModelRuntime.embeddingConnection()
                if (!MemoryModelRuntime.vectorEnabled() || connection == null) {
                    updateCoverage(role, "请先开启并配置 Embedding 模型")
                    return@launch
                }
                val ok = indexMutex.withLock {
                    updateCoverage(role, "正在测试 Embedding 连接…")
                    val result = com.jiacimu.lulu.ai.LuluAiServices.gateway.embed(connection, listOf("记忆检索连接测试"))
                    val failure = result.exceptionOrNull()
                    if (failure is CancellationException) throw failure
                    if (MemoryModelRuntime.embeddingConnection() != connection || !MemoryModelRuntime.vectorEnabled())
                        return@withLock false
                    if (!MemoryModelRuntime.validEmbeddingBatch(result.getOrNull(), 1)) {
                        MemoryModelRuntime.noteEmbeddingFailure(connection)
                        updateCoverage(role, "Embedding 连接测试失败：${failure?.message?.take(120) ?: "返回向量无效"}；原始记忆保留")
                        false
                    } else {
                        MemoryModelRuntime.noteEmbeddingSuccess(connection)
                        updateCoverage(role, "连接测试通过，开始补建缺失向量")
                        true
                    }
                }
                if (!ok) return@launch
                var previous = Int.MAX_VALUE
                while (role !in manualStop && MemoryModelRuntime.vectorEnabled() && MemoryModelRuntime.embeddingConnection() == connection &&
                    role in MigratedDomainStores.characters.settings.value.keys) {
                    val remaining = safeSync(role) ?: break
                    if (remaining == 0 || remaining >= previous) break
                    previous = remaining
                    delay(2_000)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { updateCoverage(role, "向量补建中断；已完成索引及原始记忆保留") }
            finally {
                synchronized(this@MemoryEmbeddingLifecycle) {
                    manualJobs.remove(role)
                    manualStop.remove(role)
                    manual.value = manualJobs.toSet()
                }
            }
        }
        return true
    }
    private fun manifest(context: Context) = context.getSharedPreferences("lulu_memory_index_manifest_v1", Context.MODE_PRIVATE)
    fun clearRole(role: String) {
        stopManual(role)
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
        context.applicationContext.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(configurationListener)
        scope.launch {
            while (true) {
                delay(15L * 60_000L)
                MigratedDomainStores.characters.settings.value.keys.forEach { characterId ->
                    if (characterId !in manualJobs) safeSync(characterId)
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
                        LuluRepositories.memory.observeMemories(characterId).conflate().collect { memories ->
                            if (characterId in manualJobs) return@collect
                            try { sync(characterId, memories) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* keep the observer alive for retries */ }
                        }
                    }
                }
            }
        }
    }

    private suspend fun sync(characterId: String, memories: List<MemoryEntry>): Int? = indexMutex.withLock {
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
        val app = appContext ?: return@withLock null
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
            return@withLock null
        }
        val connection = MemoryModelRuntime.embeddingConnection() ?: run {
            updateCoverage(characterId, "待配置 Embedding 模型")
            return@withLock null
        }
        // Residents retain full local evidence search; this optional indexing
        // must not secretly consume their owner-selected daily model slots.
        if (characterId.startsWith("resident:")) {
            updateCoverage(characterId, "居民使用本地检索，避免额外向量收费")
            return@withLock null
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
        if (missing.isNotEmpty() && MemoryModelRuntime.embeddingBackoffMillis(connection) > 0) {
            report(missing.size, "向量线路退避中；本地召回仍可用")
            return@withLock null
        }
        val batchLimit = if (characterId in manualJobs) BATCH_SIZE * 4 else BATCH_SIZE * 2
        // Bounded incremental migration avoids billing a whole library on the
        // first app launch. Subsequent emissions and periodic scans resume it.
        missing.take(batchLimit).chunked(BATCH_SIZE).forEach { batch ->
            if (!MemoryModelRuntime.vectorEnabled() || MemoryModelRuntime.embeddingConnection() != connection ||
                characterId in manualStop) return@withLock null
            val evidence = batch.joinToString("|") { it.second.key }
            if (!BackgroundModelRequestBudget.claim(app, characterId,
                    "向量索引", "缺失记忆向量", evidence = evidence)) {
                report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) },
                    "相同批次退避等待重试；暂不重复请求")
                return@withLock null
            }
            val embedResult = com.jiacimu.lulu.ai.LuluAiServices.gateway
                .embed(connection, batch.map { it.second.text })
            val failure = embedResult.exceptionOrNull()
            if (failure is CancellationException) throw failure
            val vectors = embedResult.getOrNull()?.takeIf { MemoryModelRuntime.validEmbeddingBatch(it, batch.size) } ?: run {
                MemoryModelRuntime.noteEmbeddingFailure(connection)
                val reason = embedResult.exceptionOrNull()?.message?.trim()?.take(80)
                    ?.ifBlank { "嵌入接口请求失败" } ?: "嵌入返回数量不匹配"
                report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) },
                    "最近失败：$reason")
                return@withLock null
            }
            MemoryModelRuntime.noteEmbeddingSuccess(connection)
            if (!MemoryModelRuntime.vectorEnabled() || MemoryModelRuntime.embeddingConnection() != connection) return@withLock null
            val currentAux = if (batch.any { MemoryAuxiliaryIndex.isAuxiliary(it.first.id) })
                MemoryAuxiliaryIndex.entries(characterId).associateBy { it.id } else emptyMap()
            synchronized(SharedExperienceTimeline) {
                val currentOrdinary = LuluRepositories.memory.snapshot(characterId).associateBy { it.id }
                val currentValidIds = liveMemoryIds(batch.map { it.first }.distinctBy { it.id }, characterId)
                batch.forEachIndexed { index, (memory, document) ->
                    if (MemoryModelRuntime.vectorEnabled() &&
                        MemoryModelRuntime.embeddingConnection() == connection &&
                        memory.id in currentValidIds && MemoryValidityStore.isActive(memory.id) &&
                        (if (MemoryAuxiliaryIndex.isAuxiliary(memory.id)) currentAux[memory.id] == memory
                            else currentOrdinary[memory.id] == memory)) {
                        MemoryEmbeddingIndex.put(document.key, memory.id, vectors[index])
                    }
                }
            }
            report(missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) })
        }
        val touched = missing.take(batchLimit).mapTo(hashSetOf()) { it.first.id }
        active.filter { it.id in touched || previous[it.id] != current[it.id] }.forEach { memory ->
            val keys = documents.getValue(memory.id).mapTo(hashSetOf()) { it.key }
            if (keys.isNotEmpty() && keys.all { MemoryEmbeddingIndex.has(it, memory.id) }) {
                MemoryEmbeddingIndex.retain(memory.id, keys)
            }
        }
        signatures[characterId] = current
        val remaining = missing.count { (memory, document) -> !MemoryEmbeddingIndex.has(document.key, memory.id) }
        report(remaining)
        remaining
    }

    private fun signature(memory: MemoryEntry): Int = 31 * memory.content.hashCode() +
        17 * memory.content.length + memory.canRecallProactively.hashCode() +
        31 * memory.subject.hashCode() + 17 * memory.slot.hashCode() + memory.sceneKey.hashCode()
}
