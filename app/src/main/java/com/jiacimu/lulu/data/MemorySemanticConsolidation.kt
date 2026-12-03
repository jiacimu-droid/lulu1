package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.security.MessageDigest

/** A durable audit of an attempt. This is workflow metadata, not a second memory store. */
internal enum class MemoryReviewPhase { Idle, Waiting, Running, Partial, Completed, Skipped, Failed, Interrupted }

internal data class MemoryReviewStatus(
    val phase: MemoryReviewPhase = MemoryReviewPhase.Idle,
    val totalRecords: Int = 0,
    val eligibleRecords: Int = 0,
    val reviewedBatches: Int = 0,
    val totalBatches: Int = 0,
    val archived: Int = 0,
    val detail: String = "",
    val updatedAt: Instant = Instant.EPOCH,
)

/** Scheduling metadata only; no parallel store for facts or personality. */
internal object MemorySemanticConsolidation {
    private const val PREFS_NAME = "lulu_memory_maintenance_schedule_v1"
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manualJobs = mutableSetOf<String>()
    private val reportStore = MutableStateFlow<Map<String, MemoryReviewStatus>>(emptyMap())
    val reports: StateFlow<Map<String, MemoryReviewStatus>> = reportStore.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null

    /** Semantic maintenance is optional paid work, not a reason to submit
     * requests while the owner has paused the resident. */
    private fun residentActivityPaused(characterId: String): Boolean =
        appContext?.let { !ResidentDailyPolicy.activityEnabled(it, characterId) } == true

    /** Restores last result when the settings sheet is reopened; a killed run is not complete. */
    fun report(characterId: String): MemoryReviewStatus {
        reportStore.value[characterId]?.let { return it }
        val saved = prefs?.getString("report:$characterId", null) ?: return MemoryReviewStatus()
        return runCatching {
            val json = JSONObject(saved)
            val phase = MemoryReviewPhase.valueOf(json.optString("phase", "Idle"))
            MemoryReviewStatus(
                phase = if (phase == MemoryReviewPhase.Running || phase == MemoryReviewPhase.Waiting)
                    MemoryReviewPhase.Interrupted else phase,
                totalRecords = json.optInt("totalRecords"),
                eligibleRecords = json.optInt("eligibleRecords"),
                reviewedBatches = json.optInt("reviewedBatches"),
                totalBatches = json.optInt("totalBatches"),
                archived = json.optInt("archived"),
                detail = if (phase in setOf(MemoryReviewPhase.Running, MemoryReviewPhase.Waiting))
                    "上次整理被中断，不能视为已完成；可以继续审核。" else json.optString("detail"),
                updatedAt = runCatching { Instant.parse(json.optString("updatedAt")) }.getOrDefault(Instant.EPOCH),
            )
        }.getOrDefault(MemoryReviewStatus())
    }

    private fun publish(characterId: String, status: MemoryReviewStatus) {
        val fresh = status.copy(updatedAt = Instant.now())
        val json = JSONObject().apply {
            put("phase", fresh.phase.name)
            put("totalRecords", fresh.totalRecords)
            put("eligibleRecords", fresh.eligibleRecords)
            put("reviewedBatches", fresh.reviewedBatches)
            put("totalBatches", fresh.totalBatches)
            put("archived", fresh.archived)
            put("detail", fresh.detail)
            put("updatedAt", fresh.updatedAt.toString())
        }
        prefs?.let { check(it.edit().putString("report:$characterId", json.toString()).commit()) {
            "记忆维护结果未能持久保存"
        } }
        reportStore.value = reportStore.value + (characterId to fresh)
    }

    fun eligibleCount(characterId: String): Int = candidates(characterId).size

    /** Display the last successfully persisted daily check, not a guessed clock time. */
    fun lastDailyMaintenanceAt(characterId: String): Instant? =
        prefs?.getString("daily:$characterId", null)?.let { value ->
            runCatching { Instant.parse(value) }.getOrNull()
        }

    /** The application scope survives closing the bottom sheet. One manual request per role. */
    @Synchronized
    fun startManual(characterId: String): Boolean {
        if (characterId.isBlank() || !manualJobs.add(characterId)) return false
        val old = report(characterId)
        publish(characterId, old.copy(phase = MemoryReviewPhase.Waiting, detail = "已提交整理任务，等待后台审核"))
        scope.launch {
            try {
                consolidateNow(characterId)
            } catch (cancelled: CancellationException) {
                publish(characterId, report(characterId).copy(phase = MemoryReviewPhase.Interrupted,
                    detail = "任务中断，未审核的部分保留，下次可以继续"))
                throw cancelled
            } catch (error: Exception) {
                publish(characterId, report(characterId).copy(phase = MemoryReviewPhase.Failed,
                    detail = error.message?.take(240) ?: "后台记忆审核失败，请检查线路后重试"))
            } finally {
                synchronized(this@MemorySemanticConsolidation) { manualJobs.remove(characterId) }
            }
        }
        return true
    }

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        // Initialization is idempotent for one application, but also supports
        // a recreated application context without retaining its old storage.
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** Opportunistic and restart-safe: work missed while Android stopped us runs on next launch. */
    suspend fun maintainWhenDue(characterId: String) {
        if (characterId.isBlank()) return
        lock.withLock {
            val storage = prefs ?: return@withLock
            if (!LuluRepositories.memory.observePolicy(characterId).first().autoSummarize) return@withLock
            val now = Instant.now()
            val dailyKey = "daily:$characterId"
            if (due(storage.getString(dailyKey, null), now, Duration.ofDays(1))) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    LuluRepositories.memory.maintain(characterId)
                    LuluRepositories.memory.pruneStaleRoutineMemories(characterId, now)
                }
                check(storage.edit().putString(dailyKey, now.toString()).commit()) { "每日维护进度保存失败" }
                // Reuse the existing evidence-linked user habit learning engine.
                CharacterDevelopmentRuntime.request(characterId)
            }
            // Calendar synthesis is independent of duplicate audit checkpoints.
            // A stopped application resumes on the next normal maintenance check.
            appContext?.let { app ->
                if (!residentActivityPaused(characterId)) {
                    val policy = LuluRepositories.memory.observePolicy(characterId).first()
                    MemoryPeriodSynthesis.maintain(app, characterId, now) {
                        LuluRepositories.memory.contextTimelineTurns(characterId)
                            .takeLast(policy.excludedRecentMessages.coerceAtLeast(0))
                            .flatMap { it.events }.mapTo(hashSetOf()) { it.id }
                    }
                }
            }
            val weeklyKey = "weekly:$characterId"
            val previous = storage.getString(weeklyKey, null)
            if (previous == null) {
                // Upgrade must not unexpectedly start a paid full-library review.
                storage.edit().putString(weeklyKey, now.toString()).commit()
                return@withLock
            }
            if (due(previous, now, Duration.ofDays(7))) {
                if (MemoryModelRuntime.extractionConnection() == null) return@withLock
                // A quota pause is NOT an unsuccessful weekly paid attempt.
                // Keep pending candidate checkpoints and resume when eligible.
                if (residentActivityPaused(characterId)) return@withLock
                val retryKey = "weeklyAttempt:$characterId"
                if (!due(storage.getString(retryKey, null), now, Duration.ofHours(24))) return@withLock
                // Record attempts BEFORE the paid call to avoid hourly retry storms after crashes.
                check(storage.edit().putString(retryKey, now.toString()).commit()) { "每周尝试时间保存失败" }
                try {
                    consolidateUnderLock(characterId, false)
                    // Partial batches must resume next time, not mark the week done.
                    if (report(characterId).phase in setOf(MemoryReviewPhase.Completed, MemoryReviewPhase.Skipped)) {
                        check(storage.edit().putString(weeklyKey, now.toString()).remove(retryKey).commit()) { "每周维护进度保存失败" }
                        CharacterDevelopmentRuntime.request(characterId)
                    }
                } catch (cancelled: CancellationException) {
                    publish(characterId, report(characterId).copy(phase = MemoryReviewPhase.Interrupted,
                        detail = "后台维护被中断，未完成的批次保留"))
                    throw cancelled
                } catch (error: Exception) {
                    publish(characterId, report(characterId).copy(phase = MemoryReviewPhase.Failed,
                        detail = error.message?.take(240) ?: "周期整理失败"))
                    throw error
                }
            }
        }
    }

    fun clearPeriodHistory(characterId: String) { appContext?.let { MemoryPeriodSynthesis.clearRole(it, characterId) } }

    fun pendingBatches(characterId: String): Int = prefs?.getInt("remaining:$characterId", 0) ?: 0

    /** Manual action reviews the existing backlog; old evidence stays inspectable. */
    suspend fun consolidateNow(characterId: String): Int = lock.withLock {
        require(characterId.isNotBlank())
        val archived = consolidateUnderLock(characterId, true)
        if (report(characterId).phase in setOf(MemoryReviewPhase.Completed, MemoryReviewPhase.Skipped)) {
            prefs?.edit()?.putString("weekly:$characterId", Instant.now().toString())?.commit()
            CharacterDevelopmentRuntime.request(characterId)
        }
        archived
    }

    private suspend fun consolidateUnderLock(characterId: String, force: Boolean): Int {
        val storage = prefs ?: error("记忆维护尚未初始化")
        val allMemories = LuluRepositories.memory.snapshot(characterId)
        val activeFacts = candidates(characterId)
        val totalRecords = allMemories.size
        // Checkpoints are per candidate pair and exact revisions, not offsets in
        // a mutable whole-library list. New memories only add new comparisons.
        val reviewedKey = "reviewedPairsV3:$characterId"
        val allPairs = paidReviewPairs(activeFacts)
        val activeKeys = allPairs.mapTo(hashSetOf()) { it.key }
        val reviewed = storage.getStringSet(reviewedKey, emptySet()).orEmpty()
            .filterTo(hashSetOf()) { it in activeKeys }
        val pending = allPairs.filterNot { it.key in reviewed }
        val windows = pending.chunked(35)
        val totalBatches = windows.size
        if (windows.isEmpty()) {
            check(storage.edit().putStringSet(reviewedKey, reviewed.toSet())
                .putInt("remaining:$characterId", 0).commit())
            val pruned = pruneObsoleteClutterUnderLock(characterId, storage, activeFacts)
            if (pruned > 0) {
                publish(characterId, MemoryReviewStatus(phase = MemoryReviewPhase.Completed,
                    totalRecords = totalRecords, eligibleRecords = activeFacts.size,
                    archived = pruned,
                    detail = "无新增同义候选；本轮精简归档过时/琐碎低价值记忆 $pruned 条，原始证据保留"))
                return pruned
            }
            publish(characterId, MemoryReviewStatus(phase = MemoryReviewPhase.Skipped,
                totalRecords = totalRecords, eligibleRecords = activeFacts.size,
                detail = "没有新增同义或待精简的低价值候选；未调用模型"))
            return 0
        }
        if (residentActivityPaused(characterId)) {
            publish(characterId, MemoryReviewStatus(phase = MemoryReviewPhase.Partial,
                totalRecords = totalRecords, eligibleRecords = activeFacts.size,
                totalBatches = totalBatches, detail = "居民活动已暂停；待审核候选保留"))
            return 0
        }
        val connection = MemoryModelRuntime.extractionConnection()
            ?: error("请先配置后台「记忆提取」模型，本次未调用前台聊天 API")
        val start = 0
        // Automatic maintenance buys at most one batch per role per day.
        // Explicit manual review can continue three batches; neither loses evidence.
        val end = minOf(if (force) 3 else 1, totalBatches)
        check(storage.edit().putInt("remaining:$characterId", totalBatches).commit())
        var archived = 0
        publish(characterId, MemoryReviewStatus(phase = MemoryReviewPhase.Running,
            totalRecords = totalRecords, eligibleRecords = activeFacts.size,
            reviewedBatches = start, totalBatches = windows.size,
            detail = "正在审核第 ${start + 1} / ${windows.size} 批有效来源记忆"))
        for ((offset, batch) in windows.subList(start, end).withIndex()) {
            val window = batch.flatMap { listOf(it.first, it.second) }.distinctBy { it.id }
            val allowedPairs = batch.mapTo(hashSetOf()) { setOf(it.first.id, it.second.id) }
            // The owner can pause this resident between
            // batches. Never buy a request merely to receive quota rejection.
            if (residentActivityPaused(characterId)) {
                publish(characterId, report(characterId).copy(
                    phase = MemoryReviewPhase.Partial,
                    archived = archived,
                    detail = "居民活动已暂停，剩余语义审核已保留"))
                return archived
            }
            val evidence = window.joinToString("\n") { memory ->
                "id=${memory.id} | 视角=${memory.perspective} | 类型=${memory.kind} | 来源=${memory.sourceIds().joinToString(",")} | 对象=${memory.subject} | 槽位=${memory.slot} | 时间=${memory.occurredAt ?: memory.createdAt} | ${memory.content.replace('\n', ' ')}"
            }
            val reply = LuluAiServices.gateway.generate(
                characterId = characterId,
                facts = evidence + "\n【仅审核这些候选对】\n" + batch.joinToString("\n") { "${it.first.id} ↔ ${it.second.id}" },
                instruction = """
                    对当前列表中有真实来源的记忆做严格语义去重，不修改、不推测任何事实。
                    输出完整 JSON 对象 {"groups":[["idA","idB"]]}，没有可确证的重复返回 {"groups":[]}。
                    每组至少两个真实 id，同一 id 不得出现在两组。仅审核指定候选对；每条被合并记录与保留者须为候选对。
                    只把同一人物、记忆视角（客观记录/本人主观）、类型、含义、适用条件和时间完全一致的记录归为一组。主观感受不可当成客观事件合并。
                    经历与情绪必须指向同一个原始事件；不同时间的重复经历与不同情绪不合并。
                    相似主题、相反偏好、纠正和事实过期、主观印象、互相补充的细节都不是重复。
                    不确定就不合并。无需输出说明。
                """.trimIndent(),
                source = "记忆维护", title = "记忆语义去重", maxTokens = 2_000,
                contextMode = CompanionContextMode.Isolated, connectionOverride = connection,
            ).getOrThrow()
            // A malformed provider response is a retryable failure, not "no duplicates".
            val cleanReply = reply.text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            check(runCatching { JSONObject(cleanReply).getJSONArray("groups") }.isSuccess) {
                "记忆语义审核结果格式错误，将在后续重试"
            }
            val groups = parseGroups(reply.text, window.mapTo(mutableSetOf(), MemoryEntry::id))
            for (group in groups) {
                synchronized(SharedExperienceTimeline) {
                    // Do not commit stale model judgments after an edit, deletion or extraction.
                    val current = candidates(characterId).filter { it.id in group }
                    val originallyReviewed = window.filter { it.id in group }
                    if (current.size != group.size || current.toSet() != originallyReviewed.toSet() ||
                        current.size < 2 || !equivalentScope(current)) return@synchronized
                    // A language model's "same meaning" judgment is not
                    // permission to discard a distinct condition, timestamp or
                    // scene detail. The keeper must itself contain the wording
                    // of every record being hidden from ordinary recall.
                    val keeper = safeKeeperForEquivalentGroup(current) ?: return@synchronized
                    val redundant = current.filter { it.id != keeper.id && setOf(it.id, keeper.id) in allowedPairs }
                    if (redundant.isNotEmpty()) {
                        MemoryValidityStore.markEquivalent(redundant.map { it.id }, keeper.id)
                        archived += redundant.size
                    }
                }
            }
            // A valid negative answer is also a completed comparison. On failure
            // the exact pair remains pending; an edited record has a new key.
            reviewed.addAll(batch.map { it.key })
            check(storage.edit().putStringSet(reviewedKey, reviewed.toSet())
                .putInt("remaining:$characterId", windows.size - start - offset - 1).commit()) {
                "当前批次进度未能保存，后续可重新审核"
            }
            publish(characterId, MemoryReviewStatus(phase = MemoryReviewPhase.Running,
                totalRecords = totalRecords, eligibleRecords = activeFacts.size,
                reviewedBatches = start + offset + 1, totalBatches = windows.size,
                archived = archived,
                detail = "已审核 ${start + offset + 1} / ${windows.size} 批，本轮确认同义归档 ${archived} 条"))
        }
        archived += pruneObsoleteClutterUnderLock(characterId, storage, candidates(characterId))
        val remainingPairs = paidReviewPairs(candidates(characterId)).filterNot { it.key in reviewed }
        val remainingBatches = (remainingPairs.size + 34) / 35
        val fullyReviewed = remainingPairs.isEmpty()
        check(storage.edit().putInt("remaining:$characterId", remainingBatches).commit()) {
            "语义整理检查点保存失败"
        }
        publish(characterId, MemoryReviewStatus(
            phase = if (fullyReviewed) MemoryReviewPhase.Completed else MemoryReviewPhase.Partial,
            totalRecords = totalRecords, eligibleRecords = activeFacts.size,
            reviewedBatches = end, totalBatches = end + remainingBatches,
            archived = archived,
            detail = if (fullyReviewed) "新增候选已审核与精简，共归档 $archived 条；原始证据保留"
                else "本轮归档 $archived 条，剩余 $remainingBatches 批候选；可手动继续或次日自动处理",
        ))
        return archived
    }

    /** Separate bounded pass that retires genuinely obsolete/trivial clutter (>7 days old, non-core)
     * without deleting raw timeline evidence. */
    private suspend fun pruneObsoleteClutterUnderLock(
        characterId: String,
        storage: android.content.SharedPreferences,
        activeFacts: List<MemoryEntry>,
    ): Int {
        if (residentActivityPaused(characterId)) return 0
        val connection = MemoryModelRuntime.extractionConnection() ?: return 0
        val now = Instant.now()
        val cutoff = now.minus(Duration.ofDays(7))
        val reviewedClutterKey = "reviewedClutterV1:$characterId"
        val reviewedIds = storage.getStringSet(reviewedClutterKey, emptySet()).orEmpty().toMutableSet()
        val eligible = activeFacts.filter { memory ->
            !memory.isCoreMemory() &&
                memory.id !in reviewedIds &&
                (memory.occurredAt ?: memory.createdAt).isBefore(cutoff)
        }.take(35)
        if (eligible.isEmpty()) return 0
        val listing = eligible.joinToString("\n") { memory ->
            "id=${memory.id} | 类型=${memory.kind} | 时间=${memory.occurredAt ?: memory.createdAt} | ${memory.content.replace('\n', ' ').take(180)}"
        }
        val reply = runCatching {
            LuluAiServices.gateway.generate(
                characterId = characterId,
                facts = listing,
                instruction = """
                    审核以下已超过7天的非核心记忆，挑出确实过时、一次性流水账或毫无长期留存价值的琐碎条目（例如早已结束的某次临时状态、随口寒暄、无意义的界面动作），将它们归档精简。
                    严格保留：用户长期偏好、作息习惯、人物关系、重要事件、承诺/责任、有效教训、值得珍藏的情感经历。宁缺毋滥，不确定就保留。
                    仅输出 JSON 对象：{"prune":[{"id":"真实id","reason":"简短原因"}]}，没有需要精简的返回 {"prune":[]}。
                """.trimIndent(),
                source = "记忆维护", title = "记忆过时琐碎精简", maxTokens = 1_500,
                contextMode = CompanionContextMode.Isolated, connectionOverride = connection,
            ).getOrThrow()
        }.getOrNull() ?: return 0
        val clean = reply.text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val parsed = runCatching { JSONObject(clean).optJSONArray("prune") }.getOrNull() ?: return 0
        val allowedIds = eligible.mapTo(hashSetOf()) { it.id }
        val toPrune = mutableListOf<Pair<String, String>>()
        for (i in 0 until parsed.length()) {
            val row = parsed.optJSONObject(i) ?: continue
            val id = row.optString("id").trim()
            if (id in allowedIds) {
                toPrune += id to row.optString("reason").trim().ifBlank { "过时琐碎记忆精简" }
            }
        }
        var count = 0
        synchronized(SharedExperienceTimeline) {
            val live = candidates(characterId).mapTo(hashSetOf()) { it.id }
            toPrune.filter { it.first in live }.forEach { (id, reason) ->
                MemoryValidityStore.markPruned(listOf(id), reason)
                count++
            }
        }
        reviewedIds.addAll(eligible.map { it.id })
        storage.edit().putStringSet(reviewedClutterKey, reviewedIds.toSet()).commit()
        return count
    }

    private fun candidates(characterId: String): List<MemoryEntry> =
        memoriesWithLiveSources(
            LuluRepositories.memory.snapshot(characterId).filter {
                it.source.startsWith("timeline-events:") && MemoryValidityStore.isActive(it.id)
            },
            characterId,
        ).sortedWith(compareBy<MemoryEntry> { it.kind.name }.thenBy { it.subject }
            .thenBy { it.slot }.thenBy { it.content })

    /** Larger collections are batched by kind and overlap; for 71-140 entries
     * an extra bridge lets even distant near-duplicates reach the model. */
    internal fun <T> overlappingReviewWindows(items: List<T>, size: Int = 70): List<List<T>> {
        if (items.size < 2) return emptyList()
        if (items.size <= size) return listOf(items)
        val windows = items.windowed(size, size / 2, partialWindows = true)
            .filter { it.size >= 2 }.toMutableList()
        if (items.size in (size + 1)..(size * 2)) {
            val half = size / 2
            windows += items.take(half) + items.takeLast(size - half)
        }
        return windows.distinct()
    }

    internal fun reviewWindows(items: List<MemoryEntry>): List<List<MemoryEntry>> =
        items.groupBy { it.kind to it.perspective }.values.flatMap { overlappingReviewWindows(it) }

    internal data class PaidReviewPair(val first: MemoryEntry, val second: MemoryEntry, val key: String)

    /**
     * The existing commit guard refuses any pair without equal scope and
     * lossless text containment. Do not pay a model to compare pairs it could
     * never archive. Scope buckets avoid a cross-library quadratic scan.
     */
    internal fun paidReviewPairs(items: List<MemoryEntry>): List<PaidReviewPair> {
        val normalized = items.associate { it.id to normalizeDetailText(it.content) }
        val revisions = items.associate { memory ->
            memory.id to MessageDigest.getInstance("SHA-256")
                .digest(memory.copy(sourceRevisions = memory.sourceRevisions.toSortedMap()).toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
        return buildList {
            items.groupBy { memory ->
                listOf(memory.characterId, memory.kind, memory.perspective, memory.subject.trim(),
                    memory.slot.trim(), memory.sceneKey.trim(), memory.measureKind.trim(),
                    memory.measureValue, memory.measureUnit.trim())
            }.values.forEach { bucket ->
                val sorted = bucket.sortedBy { it.id }
                for (i in sorted.indices) for (j in i + 1 until sorted.size) {
                    val first = sorted[i]
                    val second = sorted[j]
                    val firstText = normalized.getValue(first.id)
                    val secondText = normalized.getValue(second.id)
                    if (firstText.isBlank() || secondText.isBlank() ||
                        (!firstText.contains(secondText) && !secondText.contains(firstText))) continue
                    if (safeKeeperForEquivalentGroup(listOf(first, second)) == null) continue
                    add(PaidReviewPair(first, second,
                        "${revisions.getValue(first.id)}:${revisions.getValue(second.id)}"))
                }
            }
        }
    }

    /**
     * Two records can share a topic without being interchangeable. Keep
     * provenance and every distinct piece of context accessible to retrieval.
     * An autonomous weekly review may only retire text already present,
     * without loss, in the exact surviving entry. All sources remain archived.
     */
    internal fun safeKeeperForEquivalentGroup(memories: List<MemoryEntry>): MemoryEntry? {
        if (memories.size < 2 || !equivalentScope(memories)) return null
        val keeper = memories.sortedWith(compareByDescending<MemoryEntry> { it.isCoreMemory() }
            .thenByDescending { it.pinned }
            .thenByDescending { it.content.length }
            .thenByDescending { it.strength }
            .thenByDescending { it.createdAt }).first()
        val keeperText = normalizeDetailText(keeper.content)
        if (keeperText.isBlank() ||
            memories.any { memory ->
                val detail = normalizeDetailText(memory.content)
                detail.isBlank() || !keeperText.contains(detail)
            }) return null
        return keeper
    }

    private fun normalizeDetailText(text: String): String =
        text.lowercase().replace(Regex("[\\p{P}\\p{S}\\s]+"), "")

    private fun equivalentScope(memories: List<MemoryEntry>): Boolean {
        val first = memories.firstOrNull() ?: return false
        // An empty field is NOT proof of the other entry's known value.
        // Collapsing an unscoped memory into a scoped one loses context.
        if (memories.any { memory ->
                memory.characterId != first.characterId ||
                    memory.perspective != first.perspective ||
                    memory.kind != first.kind ||
                    memory.subject.trim() != first.subject.trim() ||
                    memory.slot.trim() != first.slot.trim() ||
                    memory.sceneKey.trim() != first.sceneKey.trim() ||
                    memory.measureKind.trim() != first.measureKind.trim() ||
                    memory.measureValue != first.measureValue ||
                    memory.measureUnit.trim() != first.measureUnit.trim() ||
                    (memory.occurredAt != null && first.occurredAt != null &&
                        memory.occurredAt != first.occurredAt)
            }) return false
        // Ordinary lived episodes and emotions must also have a common
        // original event; two similar days are still two real experiences.
        return first.kind == MemoryKind.Fact ||
            memories.map { it.sourceIds().toSet() }
                .reduce { left, right -> left.intersect(right) }.isNotEmpty()
    }

    internal fun parseGroups(raw: String, allowed: Set<String>): List<List<String>> = runCatching {
        val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val groups = JSONObject(clean).getJSONArray("groups")
        val seen = mutableSetOf<String>()
        buildList {
            for (index in 0 until groups.length()) {
                val array = groups.optJSONArray(index) ?: continue
                val ids = (0 until array.length()).map { array.optString(it).trim() }.distinct()
                if (ids.size >= 2 && ids.all { it in allowed && it !in seen }) {
                    add(ids)
                    seen.addAll(ids)
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun due(previous: String?, now: Instant, interval: Duration): Boolean =
        previous == null || runCatching { Duration.between(Instant.parse(previous), now) >= interval }.getOrDefault(true)
}
