package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.ai.CompanionContextMode
import org.json.JSONObject
import com.jiacimu.lulu.core.MemoryEntry
import java.time.Duration
import java.time.Instant
import kotlin.math.ln
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Associative memory recall over the character's complete valid memory set.
 *
 * Lexical relevance, persistent full-set vectors, temporal intent and pinned memories contribute
 * candidates. Rerank only reorders already-relevant candidates; it never forces unrelated memory
 * into context. Returning zero memories is an intentional valid result.
 */
data class MemoryRecallResult(
    val memories: List<MemoryEntry> = emptyList(),
    val candidates: List<MemoryEntry> = emptyList(),
    val reasons: Map<String, String> = emptyMap(),
    val notes: List<String> = emptyList(),
    val excluded: Map<String, String> = emptyMap(),
    val matchedExcerpts: Map<String, String> = emptyMap(),
    val auxiliaryHits: Set<String> = emptySet(),
)

/**
 * The role's CURRENT subjective emotion may draw a little extra attention to
 * a memory sourced from that exact same witnessed event. This is a read-only
 * tie-breaker applied only AFTER ordinary relevance and provenance checks.
 * A historical batch is too broad to establish the same-event relationship.
 */
internal object MemoryAffectAttention {
    fun bonus(
        memory: MemoryEntry,
        characterId: String,
        emotion: JSONObject?,
        influence: CharacterInnerLifeStore.EmotionInfluence?,
        moodValence: Double? = null,
        valenceByEvidence: Map<String, Double> = emptyMap(),
    ): Double {
        if (memory.characterId != characterId || !memory.source.startsWith("timeline-events:")) return 0.0
        val ids = memory.sourceIds()
        if (influence != null && emotion != null) {
            val source = emotion.optString("evidenceId").trim()
            if (source.isNotBlank() && source in ids) {
                return 0.12 * (influence.remainingStrength /
                    influence.initialStrength.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            }
        }
        // Subtle mood-congruent tie-breaker ONLY among already-relevant, source-valid candidates.
        val activeValence = influence?.valence ?: moodValence
        if (activeValence != null && kotlin.math.abs(activeValence) >= 0.20 && valenceByEvidence.isNotEmpty()) {
            val matched = ids.mapNotNull(valenceByEvidence::get)
            if (matched.isNotEmpty()) {
                val avgMemValence = matched.average()
                val congruence = avgMemValence * activeValence
                if (congruence >= 0.08) {
                    return 0.06 * kotlin.math.min(1.0, congruence * 2.0)
                }
            }
        }
        return 0.0
    }
}

object RelevantMemoryRecall {
    private data class EmbeddingRankResult(
        val ranked: List<MemoryEntry> = emptyList(),
        val similarities: Map<String, Double> = emptyMap(),
        val notes: List<String> = emptyList(),
        val matchedExcerpts: Map<String, String> = emptyMap(),
    )

    /** Request-side vectors are invariant for an exact model + query.
     * Cache only successful embeddings; never persist conversation wording. */
    private val queryEmbeddingCache = object : LinkedHashMap<String, FloatArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > 64
    }

    private val embeddingCache = object : LinkedHashMap<String, FloatArray>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > MAX_EMBEDDING_CACHE
    }

    suspend fun recall(
        characterId: String,
        query: String,
        limit: Int = 96,
        now: Instant = Instant.now(),
    ): List<MemoryEntry> = recallDetailed(characterId, query, limit, now).memories

    suspend fun recallDetailed(
        characterId: String, query: String, limit: Int = 96,
        now: Instant = Instant.now(), localOnly: Boolean = false,
        paidRanking: Boolean = true, excludedEvidence: Set<String> = emptySet(),
    ): MemoryRecallResult {
        val cleanQuery = focusQuery(query)
        if (cleanQuery.isBlank()) return MemoryRecallResult()
        val range = memoryTimeRange(cleanQuery, now)
        val historical = historicalMemoryQuery(cleanQuery, now)
        val temporalQuery = memoryTemporalQuery(cleanQuery)
        val recentCue = listOf("刚才", "刚刚", "最近").any(temporalQuery::contains)
        val affect = MemoryAffectCue.from(cleanQuery, range != null)
        val queryTerms = terms(if (range != null || affect != null) temporalQuery else cleanQuery)
        val allMemories = LuluRepositories.memory.snapshot(characterId)
        MemorySearchTermCache.retainMemories(characterId, allMemories.mapTo(hashSetOf(), MemoryEntry::id))
        val validIds = liveMemoryIds(allMemories, characterId)
        val replacements = if (historical) MemoryValidityStore.supersessionSnapshot() else emptyMap()
        val byId = if (historical && range != null && replacements.isNotEmpty())
            allMemories.associateBy(MemoryEntry::id) else emptyMap()
        val periodOverview = range != null && isMemoryPeriodOverview(cleanQuery)
        val excluded = mutableMapOf<String, String>()
        val softRange = range?.let { it.first.minusSeconds(3 * 3600L) to it.second.plusSeconds(3 * 3600L) }
        val memories = allMemories
            .asSequence()
            .filter { memory ->
                if (memory.isCoreMemory()) return@filter false // Always delivered through the core channel.
                val reason = when {
                    !memory.canRecallProactively -> "已关闭普通召回"
                    !MemoryValidityStore.isRecallable(memory.id, historical) -> "已被新事实替代/失效"
                    memory.id !in validIds -> "原始来源已删除/修订"
                    !DigitalLifeProfileStore.allowsTimestamp(characterId, memory.occurredAt ?: memory.createdAt) -> "角色经历时间边界之外"
                    else -> null
                }
                if (reason != null) excluded[memory.id] = reason
                reason == null
            }
            .filter { memory -> excludedEvidence.isEmpty() || memory.sourceIds().none(excludedEvidence::contains) }
            .filter { memory ->
                val at = memory.occurredAt ?: memory.createdAt
                at <= now && (range == null || (softRange != null && softRange.includes(at)) ||
                    (historical && !periodOverview && hasLexicalSignal(memory, queryTerms) &&
                        replacements[memory.id]?.let(byId::get)?.let { successor ->
                            successor.id in validIds && successor.sourceIds().none(excludedEvidence::contains) &&
                                DigitalLifeProfileStore.allowsTimestamp(characterId, successor.occurredAt ?: successor.createdAt) &&
                                (successor.occurredAt ?: successor.createdAt) <= now &&
                                observedRevisionOverlaps(memory, successor, range)
                        } == true))
            }
            .toList()
        val auxiliary = if (!localOnly && paidRanking && MemoryModelRuntime.vectorEnabled())
            MemoryAuxiliaryIndex.entries(characterId, excludedEvidence, now).filter { range == null || range.includes(it.occurredAt ?: it.createdAt) }
            else emptyList()
        if (memories.isEmpty() && auxiliary.isEmpty()) return MemoryRecallResult(excluded = excluded)

        // 超高频词没有区分度：出现在 15% 以上候选记忆里的词会让通用记忆挤掉具体记忆，
        // 所以先把它从关键词集合里拿掉。记忆太少时频率没有意义，直接跳过；如果拿掉后一个词
        // 都不剩，就保留原集合，绝不因为过滤把查询变成无词查询。
        // L0 locates exact lexical candidates without retaining every archive summary's
        // token set. Temporal/affect/vector/pinned paths remain independently eligible.
        val lexicalSelection = withContext(Dispatchers.IO) {
            if (queryTerms.isEmpty()) LayeredMemoryRecallIndex.select(memories, queryTerms)
            else LuluRepositories.memory.withRecallProjection(characterId, memories) {
                LayeredMemoryRecallIndex.select(memories, queryTerms, it)
            } ?: LayeredMemoryRecallIndex.select(memories, queryTerms)
        }
        val effectiveTerms = lexicalSelection.effectiveTerms
        val lexicalMatches = lexicalSelection.matchingIds
        val affectRanked = if (affect == null) emptyList() else memories.filter(affect::matches)
            .map { memory ->
                val words = MemorySearchTermCache.memoryContentTerms(memory)
                memory to effectiveTerms.count(words::contains)
            }
            .sortedWith(compareByDescending<Pair<MemoryEntry, Int>> { it.second }
                .thenByDescending { (memory, _) -> memory.occurredAt ?: memory.createdAt })
            .map { it.first }
        val affectIds = affectRanked.mapTo(mutableSetOf(), MemoryEntry::id)
        val usage = MemoryRecallUsageStore.snapshot(characterId)
        val threeDays = Duration.ofDays(3)
        val recentCutoff = now.minus(threeDays)
        // Scores of ordinary non-matches are never read by lexical ranking.
        // Temporal ranking does consume them, even when the term set is empty.
        val lexicalScores = memories.asSequence().filter { memory ->
            range != null || memory.pinned || memory.id in lexicalMatches ||
                (recentCue && (memory.occurredAt ?: memory.createdAt) >= recentCutoff)
        }.associate { memory ->
            // L1 only materializes the summary's terms when this ranking actually needs them.
            val (text, words) = MemorySearchTermCache.memoryTextAndTerms(memory)
            memory.id to score(memory, text, words, effectiveTerms, recentCue, now,
                usage[memory.id]?.successfulInjections ?: 0)
        }
        // Soft aging changes only ordinary lexical priority, never the relevance gate,
        // date/affect lookup, vector eligibility, or the protected core channel.
        val observedSince = MemoryRecallUsageStore.observedSince(characterId) ?: now
        val olderCutoff = now.minus(Duration.ofDays(60))
        val oldCutoff = now.minus(Duration.ofDays(30))
        val priority = if (range != null || affect != null) lexicalScores else memories.asSequence()
            .filter { it.id in lexicalScores }
            .associate { memory ->
                val penalty = when {
                    memory.isStaleRoutineSummary(olderCutoff, observedSince, usage[memory.id]) -> 0.35
                    memory.isStaleRoutineSummary(oldCutoff, observedSince, usage[memory.id]) -> 0.15
                    else -> 0.0
                }
                memory.id to (lexicalScores.getValue(memory.id) - penalty)
            }
        val lexicalRanked = memories
            .asSequence()
            .filter { memory ->
                memory.pinned || (
                    memory.id in lexicalMatches &&
                        (lexicalScores[memory.id] ?: 0.0) > MIN_RELEVANCE_SCORE
                    )
            }
            .sortedWith(
                compareByDescending<MemoryEntry>(MemoryEntry::pinned)
                    .thenByDescending { memory -> priority[memory.id] ?: 0.0 }
                    .thenByDescending { memory -> memory.occurredAt ?: memory.createdAt },
            )
            .take(LEXICAL_CANDIDATES)
            .toList()
        val lexicalPositiveIds = lexicalRanked
            .asSequence()
            .filterNot(MemoryEntry::pinned)
            .filter { memory -> memory.id in lexicalMatches }
            .map(MemoryEntry::id)
            .toSet()

        val contextRanked = if (range == null && affect == null)
            PersonalMemoryRecall.contextMatches(CharacterLifeStore.state(characterId),memories,cleanQuery)
            else emptyList()
        val contextIds = contextRanked.mapTo(hashSetOf()) { it.id }
        val notes = mutableListOf<String>()
        val locator = if (lexicalSelection.persisted) "L0 持久索引" else
            "L0 逐条定位，词项精确核对 ${lexicalSelection.verifiedRecords} 条"
        notes += "分层本地定位：$locator，有效摘要 ${lexicalSelection.scannedRecords} 条，关键词候选 ${lexicalMatches.size} 条（时间、向量、置顶及关联通道独立）"
        if (contextRanked.isNotEmpty()) notes += "命中本人设置的召回情境 " + contextRanked.size + " 条"
        val embeddingResult = if (!localOnly && paidRanking && MemoryModelRuntime.vectorEnabled()) {
            val connection = MemoryModelRuntime.embeddingConnection()
            if (connection == null) EmbeddingRankResult(notes = listOf("向量召回未配置连接，已使用本地检索")) else {
                val auxiliaryLexical = auxiliary.filter { hasLexicalSignal(it, effectiveTerms) }.mapTo(hashSetOf()) { it.id }
                rankByEmbedding(characterId, connection, cleanQuery,
                    memories.filter { MemoryValidityStore.isActive(it.id) } + auxiliary,
                    lexicalPositiveIds + auxiliaryLexical)
            }
        } else EmbeddingRankResult()
        notes += embeddingResult.notes
        val auxiliaryHits = embeddingResult.ranked.filter { MemoryAuxiliaryIndex.isAuxiliary(it.id) &&
            it.id in embeddingResult.similarities }.mapTo(hashSetOf()) { it.id }
        val vectorRanked = embeddingResult.ranked.filterNot { MemoryAuxiliaryIndex.isAuxiliary(it.id) }
        if (auxiliaryHits.isNotEmpty()) notes += "联合向量检索匹配成长/学习/工具经验 ${auxiliaryHits.size} 条（仍按原有来源和上下文预算筛选）"
        val pinnedRanked = memories.filter(MemoryEntry::pinned)
            .sortedByDescending { it.occurredAt ?: it.createdAt }

        // Recency is not an independent excuse to inject unrelated memories. It participates only
        // when the user is explicitly referring to recent time, in which case date proximity itself
        // is semantic evidence.
        val recentLimit = if (range != null) DATE_RECENT_CANDIDATES else RECENT_CANDIDATES
        val recentRanked = if (range != null || recentCue) {
            val relevantPeriod = memories
                .filter { range != null || (it.occurredAt ?: it.createdAt) >= recentCutoff }
                .sortedWith(compareByDescending<MemoryEntry> { lexicalScores[it.id] ?: 0.0 }
                    .thenByDescending { it.occurredAt ?: it.createdAt })
            if (range != null && isMemoryPeriodOverview(cleanQuery)) memoryTemporalCoverage(
                relevantPeriod, range, recentLimit, { it.occurredAt ?: it.createdAt },
                MemoryEntry::id,
            ) else relevantPeriod.take(recentLimit)
        } else emptyList()

        var candidates = fuseRankings(
            memories = memories,
            rankings = listOf(
                lexicalRanked to 3.2,
                contextRanked to 2.8,
                vectorRanked to 4.2,
                recentRanked to (if (range == null) 1.15 else 3.2),
                affectRanked to 7.0,
                pinnedRanked to 5.0,
            ),
        ).take(RERANK_POOL)
        if (candidates.isEmpty()) return MemoryRecallResult(notes = notes, excluded = excluded, auxiliaryHits = auxiliaryHits)

        // Reranking every proactive pulse is not a memory requirement. A
        // vector-free shortlist already has lexical and source-graph ordering;
        // paying to rerank it also contradicts the UI's "vector rerank" label.
        if (!localOnly && paidRanking && vectorRanked.isNotEmpty() &&
            MemoryModelRuntime.rerankEnabled() && candidates.size > 2) {
            val connection = MemoryModelRuntime.rerankConnection()
            if (connection != null) {
                val rerankResult = com.jiacimu.lulu.ai.LuluAiServices.gateway
                    .rerank(connection, cleanQuery, candidates.map { it.content })
                if (rerankResult.isFailure) notes += "重排失败，保留联合召回顺序：" + rerankResult.exceptionOrNull()?.message.orEmpty().take(160)
                val order = rerankResult.getOrNull()
                if (!order.isNullOrEmpty()) {
                    val reranked = order.mapNotNull { index -> candidates.getOrNull(index) }
                        .distinctBy(MemoryEntry::id)
                    // The reranker supplies ordering, not a calibrated relevance score. Therefore it
                    // can reorder the candidate set but cannot revive memories rejected above.
                    candidates = fuseRankings(
                        memories = candidates,
                        rankings = listOf(
                            candidates to 2.1,
                            reranked to 5.0,
                        ),
                    ).take(RERANK_POOL)
                }
            }
        }

        val graphSeeds = (affectRanked + candidates).distinctBy(MemoryEntry::id)
        val authored = if (affect == null) PersonalMemoryRecall.associations(
            CharacterLifeStore.state(characterId), memories,
            graphSeeds.filter {
                range != null || it.id in lexicalPositiveIds || it.id in contextIds ||
                    vectorRanked.any { ranked -> ranked.id == it.id }
            }, now)
            else emptyList()
        val graph = (withContext(Dispatchers.IO) {
            LuluRepositories.memory.associatedMemories(characterId, memories, graphSeeds, 24, replacements)
        } + authored).distinctBy { it.memory.id }
        // No extra recall, no synthetic emotions and no permanent memory edits:
        // only same-event evidence already in the relevant working set gets
        // a modest preference while this role's recorded feeling is still active.
        val innerMind = CharacterInnerLifeStore.snapshot(characterId)
        val currentEmotion = innerMind.optJSONObject("emotion")
        val emotionInfluence = CharacterInnerLifeStore.emotionInfluence(currentEmotion, now)
        val moodBaseline = CharacterInnerLifeStore.moodBaseline(characterId, innerMind, now)
        val valenceByEvidence = CharacterInnerLifeStore.emotionValenceByEvidence(innerMind)
        val directRanks = candidates.withIndex().associate { it.value.id to it.index }
        val graphById = graph.associateBy { it.memory.id }
        val ranked = (candidates + graph.map { it.memory }).distinctBy(MemoryEntry::id)
            .sortedByDescending { memory ->
                val directRank = directRanks[memory.id]
                val hit = graphById[memory.id]
                MemoryAssociationPolicy.priority(memory,
                    if (directRank != null) 1.0 / (1.0 + directRank * 0.12) else 0.12,
                    if (hit != null) MemoryAssociationPolicy.associationWeight(hit) else 0.0, now) +
                    MemoryAffectAttention.bonus(memory, characterId, currentEmotion, emotionInfluence,
                        moodBaseline?.valence, valenceByEvidence) +
                    (if (memory.id in affectIds) 0.3 else if (hit?.viaId in affectIds) 0.2 else 0.0)
            }
        val reasons = ranked.associate { memory -> memory.id to buildString {
            val affectBonus = MemoryAffectAttention.bonus(memory, characterId, currentEmotion, emotionInfluence,
                moodBaseline?.valence, valenceByEvidence)
            if (affectBonus >= 0.07)
                append("与本角色当前情绪同源的真实经历，注意力略提高；")
            else if (affectBonus > 0.0)
                append("与本角色当前心境底色同向的真实经历，排序略靠前；")
            if (memory.id in affectIds) append("当时的情绪记录；")
            if (range != null) append(if (range.includes(memory.occurredAt ?: memory.createdAt))
                "时间范围命中；" else "历史修订的观测区间与查询日期相交（不保证旧说法当时为真）；")
            append(MemoryValidityStore.historicalLabel(memory.id))
            if (memory.id in lexicalPositiveIds) append("关键词/情境相关；")
            if (memory.id in contextIds) append("本人设置的召回情境相关；")
            if (vectorRanked.any { it.id == memory.id }) append("语义相关；")
            graphById[memory.id]?.let { append("关联自=${it.viaId}，${it.reason}，${it.depth}跳；") }
            append("重要性=${memory.strength}；发生时间=${memory.occurredAt ?: memory.createdAt}")
        } }
        return MemoryRecallResult(ranked.take(limit.coerceIn(1, 128)), ranked, reasons, notes, excluded,
            embeddingResult.matchedExcerpts.filterKeys { !MemoryAuxiliaryIndex.isAuxiliary(it) }, auxiliaryHits)
    }

    /**
     * A vector hit is only a pointer. Expand its provenance back to raw timeline evidence so the
     * model receives the exact words and chronology instead of treating a summary as the record.
     */
    fun sourceEvidenceEvents(
        characterId: String,
        query: String,
        memories: List<MemoryEntry>,
        limit: Int = 10,
    ): List<SharedTimelineEvent> {
        if (memories.isEmpty()) return emptyList()
        val focused = focusQuery(query)
        val queryTerms = terms(focused)
        val sourceIds = memories.map { memory -> memory.sourceIds().map(String::trim).distinct() }
        val sourceRows = SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.eventsByIds(characterId, sourceIds.flatten()),
        )
        val sourceOrder = sourceRows.withIndex().associateBy { it.value.id }
        val sourceTerms = mutableMapOf<String, Set<String>>()
        val ranked = mutableMapOf<String, Pair<SharedTimelineEvent, Double>>()
        memories.forEachIndexed { memoryRank, memory ->
            if (memory.characterId != characterId) return@forEachIndexed
            val rows = sourceIds[memoryRank].mapNotNull(sourceOrder::get).sortedBy { it.index }
            if (rows.isEmpty()) return@forEachIndexed
            val precise = memory.source.startsWith("timeline-events:")
            val semanticTerms = queryTerms + MemorySearchTermCache.memoryContentTerms(memory)
            rows.forEach { (_, event) ->
                if (memory.sourceRevisions[event.id]?.let { it != event.revision } == true) return@forEach
                val eventTerms = sourceTerms.getOrPut(event.id) {
                    MemorySearchTermCache.eventEvidenceTerms(event)
                }
                val overlap = if (semanticTerms.isEmpty() || eventTerms.isEmpty()) 0.0 else
                    semanticTerms.count(eventTerms::contains).toDouble() / semanticTerms.size
                val score = (12.0 / (memoryRank + 1.0)) + overlap * 18.0 + if (precise) 8.0 else 0.0
                val previous = ranked[event.id]
                if (previous == null || score > previous.second) ranked[event.id] = event to score
            }
        }
        return ranked.values
            .sortedWith(compareByDescending<Pair<SharedTimelineEvent, Double>> { it.second }.thenByDescending { it.first.occurredAt })
            .take(limit.coerceIn(1, 64))
            .map(Pair<SharedTimelineEvent, Double>::first)
    }

    fun sourceEvidenceForPrompt(
        characterId: String,
        query: String,
        memories: List<MemoryEntry>,
        limit: Int = 10,
        characterBudget: Int = 4_200,
    ): String {
        val selected = sourceEvidenceEvents(characterId, query, memories, limit)
        if (selected.isEmpty()) return ""
        val lines = selected.map { event ->
            "[${event.occurredAt}] [${event.channel}] ${event.speaker}：${event.evidenceContent.take(1_200)}"
        }
        val kept = mutableListOf<String>()
        var used = 0
        for (line in lines) {
            if (used + line.length > characterBudget && kept.isNotEmpty()) break
            kept += line
            used += line.length
        }
        return buildString {
            appendLine("召回记忆对应的原始时间线证据：")
            appendLine("以下是摘要所指向的真实原始记录；事实、措辞和时间以原始记录为准，摘要仅用于检索。")
            kept.forEach(::appendLine)
        }.trim()
    }

    fun formatForPrompt(memories: List<MemoryEntry>): String = if (memories.isEmpty()) {
        ""
    } else {
        buildString {
            appendLine("与当前对话相关的连续记忆：")
            appendLine("- 这些记忆不是彼此孤立的关键词。请结合当前新消息理解它们之间的时间、因果、澄清和同一事件关系。")
            appendLine("- 如果当前消息是在补充、解释或明确以前较模糊的信息，要自然联想到旧记忆。例如旧记忆只知道用户某处不舒服，而当前消息说明了具体原因/症状，可以理解为对旧经历的进一步说明。")
            appendLine("- 对已经知道一部分的事情，不要表现得像第一次听说；可以对新增细节有反应，并自然表达‘原来之前那件事是这样’。")
            appendLine("- 可以做有当前消息直接支撑的关联，但不能把没有依据的猜测当作旧事实，也不能虚构未发生经历。")
            memories.forEach { memory ->
                append("- [")
                append(memory.kind.name)
                append("][")
                append(if (memory.occurredAt != null) "发生=" else "记录=")
                append(memory.occurredAt ?: memory.createdAt)
                append("] ")
                append(MemoryValidityStore.historicalLabel(memory.id))
                appendLine(memory.content.take(MAX_MEMORY_CHARS))
            }
        }.trim()
    }

    private suspend fun rankByEmbedding(
        characterId: String,
        connection: ModelConnection,
        cleanQuery: String,
        memories: List<MemoryEntry>,
        lexicalPositiveIds: Set<String>,
    ): EmbeddingRankResult {
        if (cleanQuery.isBlank() || memories.isEmpty()) return EmbeddingRankResult()
        // An explicit vector option does not authorize hundreds of surprise
        // memory backfill POSTs inside a SINGLE live perception. The durable
        // indexer owns missing vectors; the reply may use cached vectors and
        // local lexical recall immediately without waiting for backfill.
        // Check availability before paying for a query. Never retain an array
        // of every historical embedding in RAM: score one memory at a time.
        val indexed = withContext(Dispatchers.IO) {
            memories.any { memory ->
                MemoryEmbeddingIndex.documents(connection, memory).any { document ->
                    synchronized(embeddingCache) { embeddingCache.containsKey(document.key) } ||
                        MemoryEmbeddingIndex.has(document.key, memory.id)
                } || MemoryEmbeddingIndex.hasLegacy(MemoryEmbeddingIndex.legacyKey(connection, memory), memory.id)
            }
        }
        if (!indexed) return EmbeddingRankResult(
            notes = listOf("向量索引尚未生成，本次使用本地关键词与来源召回"))
        val notes = mutableListOf<String>()
        // Embed the user's focused current turn utterance when present so scene/history blocks do not dilute recall.
        val embedQuery = memoryTemporalQuery(cleanQuery).trim().takeIf { it.length >= 2 } ?: cleanQuery
        val queryKey = connection.baseUrl.trimEnd('/') + "|" + connection.model + "|" + embedQuery
        val cachedQuery = synchronized(queryEmbeddingCache) { queryEmbeddingCache[queryKey] }
        if (cachedQuery == null && MemoryModelRuntime.embeddingBackoffMillis(connection) > 0)
            return EmbeddingRankResult(notes = notes + "向量线路退避中，本次使用本地召回")
        val queryResult = if (cachedQuery == null) {
            com.jiacimu.lulu.ai.LuluAiServices.gateway.embed(connection, listOf(embedQuery))
        } else null
        val failure = queryResult?.exceptionOrNull()
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        val queryVector = cachedQuery ?: queryResult?.getOrNull()?.singleOrNull()
        if (queryVector == null || !MemoryModelRuntime.validEmbeddingBatch(listOf(queryVector), 1)) {
            MemoryModelRuntime.noteEmbeddingFailure(connection)
            return EmbeddingRankResult(notes = notes + "查询向量失败或无效，保留本地召回")
        }
        if (cachedQuery == null) {
            MemoryModelRuntime.noteEmbeddingSuccess(connection)
            synchronized(queryEmbeddingCache) { queryEmbeddingCache[queryKey] = queryVector }
        }

        val matchedExcerpts = mutableMapOf<String, String>()
        var missingCount = 0
        val similarities = withContext(Dispatchers.IO) {
            buildMap<String, Double> {
                for (memory in memories) {
                    val documents = MemoryEmbeddingIndex.documents(connection, memory)
                    var best: Double? = null
                    var excerpt: String? = null
                    var available = 0
                    for (document in documents) {
                        val hot = synchronized(embeddingCache) { embeddingCache[document.key] }
                        val vector = hot ?: MemoryEmbeddingIndex.get(document.key, memory.id) ?: continue
                        if (vector.size != queryVector.size) continue
                        available++
                        if (hot == null) synchronized(embeddingCache) { embeddingCache[document.key] = vector }
                        val score = cosine(queryVector, vector)
                        if (score.isFinite() && (best == null || score > best)) {
                            best = score
                            excerpt = document.exactExcerpt
                        }
                    }
                    if (available < documents.size) missingCount++
                    if (available == 0) {
                        val fallback = MemoryEmbeddingIndex.get(MemoryEmbeddingIndex.legacyKey(connection, memory), memory.id)
                        if (fallback != null && fallback.size == queryVector.size) {
                            best = cosine(queryVector, fallback).takeIf { it.isFinite() }
                        }
                    }
                    best?.let { put(memory.id, it) }
                    excerpt?.let { matchedExcerpts[memory.id] = it }
                }
            }
        }
        if (missingCount > 0) notes += "剩余 $missingCount 条记忆的部分或全部向量由后台补齐，不在聊天感知中收费回填"
        if (cachedQuery == null) MemoryVectorCalibrationStore.recordPositiveSamples(
            connection,
            lexicalPositiveIds.mapNotNull(similarities::get),
        )
        val relativeFloor = querySeparationFloor(similarities.values)
        val queryFloor = MemoryVectorCalibrationStore.effectiveFloor(connection, relativeFloor)
        // The embedding rank and a source-grounded, query-relative confidence
        // threshold are sufficient to nominate related memories.
        val vectorOnlyIds = memories.asSequence()
            .filter { it.id !in lexicalPositiveIds &&
                (similarities[it.id] ?: -1.0) >= queryFloor }
            .sortedByDescending { similarities[it.id] ?: -1.0 }
            .groupBy { MemoryAuxiliaryIndex.isAuxiliary(it.id) }.values
            .flatMap { it.take(10) }.map(MemoryEntry::id).toSet()

        val ranked = memories
            .asSequence()
            .filter { memory ->
                memory.pinned ||
                    memory.id in lexicalPositiveIds ||
                    memory.id in vectorOnlyIds
            }
            .sortedWith(
                compareByDescending<MemoryEntry>(MemoryEntry::pinned)
                    .thenByDescending { memory -> similarities[memory.id] ?: -1.0 }
                    .thenByDescending { memory -> memory.occurredAt ?: memory.createdAt },
            )
            .toList().groupBy { MemoryAuxiliaryIndex.isAuxiliary(it.id) }.values
            .flatMap { group -> group.take(if (group.firstOrNull()?.let { MemoryAuxiliaryIndex.isAuxiliary(it.id) } == true) 32 else VECTOR_CANDIDATES) }
        return EmbeddingRankResult(ranked, similarities, notes,
            matchedExcerpts.filterKeys { id -> ranked.any { it.id == id } })
    }

    /**
     * Per-query separation keeps a generally high-scoring model from flooding the candidate set.
     * It is deliberately relative to this query's own score distribution rather than a global
     * cosine constant. Vector-only nominations require a calibrated or
     * sufficiently populated per-query separation threshold; no extra LLM call.
     */
    private fun querySeparationFloor(values: Collection<Double>): Double? {
        val sorted = values.filter { it.isFinite() && it in -1.0..1.0 }.sorted()
        if (sorted.size < 4) return null
        val median = sorted[sorted.size / 2]
        val upperQuartile = sorted[((sorted.size - 1) * 3) / 4]
        val top = sorted.last()
        return maxOf(upperQuartile, median + (top - median) * 0.45)
    }

    private fun fuseRankings(
        memories: List<MemoryEntry>,
        rankings: List<Pair<List<MemoryEntry>, Double>>,
    ): List<MemoryEntry> {
        if (rankings.all { (items, _) -> items.isEmpty() }) return emptyList()
        val scores = mutableMapOf<String, Double>()
        rankings.forEach { (items, weight) ->
            items.forEachIndexed { index, memory ->
                val contribution = weight / (RRF_K + index + 1.0)
                scores[memory.id] = scores.getOrDefault(memory.id, 0.0) + contribution
            }
        }
        return memories
            .filter { memory -> memory.id in scores }
            .sortedWith(
                compareByDescending<MemoryEntry> { memory -> memory.pinned }
                    .thenByDescending { memory -> scores[memory.id] ?: 0.0 }
                    .thenByDescending { memory -> memory.strength }
                    .thenByDescending { memory -> memory.occurredAt ?: memory.createdAt },
            )
    }

    /**
     * 超高频词过滤：候选记忆少于 20 条时不做（频率没有意义）；词出现在 15% 以上候选记忆
     * 里时拿掉；拿掉后为空则返回原集合。只影响关键词这一条腿，不动时间、向量与置顶。
     */
    internal fun gateCommonTerms(queryTerms: Set<String>, memories: List<MemoryEntry>): Set<String> {
        return LayeredMemoryRecallIndex.select(memories, queryTerms).effectiveTerms
    }

    private fun hasLexicalSignal(memory: MemoryEntry, queryTerms: Set<String>): Boolean =
        memory.pinned || queryTerms.any(MemorySearchTermCache.memoryTextAndTerms(memory).second::contains)

    private fun score(
        memory: MemoryEntry,
        text: String,
        memoryTerms: Set<String>,
        queryTerms: Set<String>,
        recentCue: Boolean,
        now: Instant,
        successfulInjections: Int,
    ): Double {
        val intersection = queryTerms.count(memoryTerms::contains)
        val union = queryTerms.size + memoryTerms.size - intersection
        val overlap = intersection.toDouble() / union.coerceAtLeast(1)
        val exactBoost = queryTerms.asSequence().filter { term ->
            term.length >= 2 && text.contains(term, ignoreCase = true)
        }.take(5).count() * 0.72
        val anchorText = listOf(memory.subject, memory.slot, memory.sceneKey)
            .filter(String::isNotBlank).joinToString(" ")
        val entityAnchorBoost = if (anchorText.isBlank()) 0.0 else {
            val anchorHits = queryTerms.asSequence().filter { term ->
                term.length >= 2 && anchorText.contains(term, ignoreCase = true)
            }.take(2).count()
            anchorHits * 1.1
        }
        val strengthBoost = memory.strength.coerceIn(1, 10) / 10.0
        val ageDays = Duration.between(memory.occurredAt ?: memory.createdAt, now)
            .toDays()
            .coerceAtLeast(0)
        val recencyBoost = 1.0 / (1.0 + ln(2.0 + ageDays.toDouble())) + when (ageDays) {
            0L, 1L -> 0.30
            2L -> 0.20
            3L -> 0.10
            else -> 0.0
        }
        val temporalIntentBoost = if (recentCue) {
            when (ageDays) {
                0L -> 1.25
                1L -> 1.1
                2L -> 0.8
                3L -> 0.55
                else -> 0.0
            }
        } else {
            0.0
        }
        val pinnedBoost = if (memory.pinned) 3.0 else 0.0
        // Actual past use is a slight tiebreaker, not an excuse to suppress
        // never-recalled memories or override an explicit date/topic query.
        val useBoost = (ln(1.0 + successfulInjections.coerceAtLeast(0)) / 5.0).coerceIn(0.0, 1.0) * 0.25
        return overlap * 8.5 + exactBoost + entityAnchorBoost + strengthBoost + recencyBoost +
            temporalIntentBoost + pinnedBoost + useBoost
    }

    /**
     * Long generic response instructions can dominate embeddings/rerank and drown out the actual
     * user topic. Prefer explicit current-user lines and a compact recent semantic window.
     */
    internal fun focusQuery(raw: String): String {
        val lines = raw
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotBlank)
            .toList()
        if (lines.isEmpty()) return raw.trim().takeLast(MAX_QUERY_CHARS)

        val userLines = lines.filter(::looksLikeUserLine)
        val currentLines = userLines.filter {
            it.startsWith("当前输入") || it.startsWith("用户本轮") || it.startsWith("本轮用户") || it.startsWith("这一刻用户") || it.startsWith("用户刚刚")
        }
        val selected = if (userLines.isNotEmpty()) {
            val context = lines.filter { it.startsWith("当前场景") || it.startsWith("近期上下文") }.takeLast(2).map { it.takeLast(400) }
            val previous = userLines.filterNot { it in currentLines }.takeLast(4).map { it.takeLast(200) }
            // Keep the actual input last so the hard query budget trims context before the question.
            val action = lines.filter { it.startsWith("拟采取行动") }.takeLast(1).map { it.take(320) }
            context + previous + action + currentLines.takeLast(2).map { it.takeLast(800) }
        } else {
            lines.filterNot(::looksLikeInstructionLine).takeLast(12)
        }
        return selected
            .joinToString("\n")
            .takeLast(MAX_QUERY_CHARS)
            .ifBlank { raw.trim().takeLast(MAX_QUERY_CHARS) }
    }

    private fun looksLikeUserLine(line: String): Boolean {
        val lower = line.lowercase()
        return line.startsWith("用户：") ||
            line.startsWith("用户:") ||
            line.startsWith("你：") ||
            line.startsWith("当前用户") ||
            line.startsWith("用户本轮") ||
            line.startsWith("本轮用户") ||
            line.startsWith("这一刻用户") ||
            line.startsWith("用户刚刚") ||
            line.startsWith("当前输入") ||
            lower.startsWith("user:") ||
            lower.startsWith("user：")
    }

    private fun looksLikeInstructionLine(line: String): Boolean {
        val normalized = line.removePrefix("-").trim()
        return normalized.startsWith("任务意图") || normalized.startsWith("请") ||
            normalized.startsWith("必须") ||
            normalized.startsWith("不要") ||
            normalized.startsWith("不得") ||
            normalized.startsWith("回复") ||
            normalized.startsWith("输出") ||
            normalized.startsWith("保持") ||
            normalized.startsWith("只输出") ||
            normalized.startsWith("以角色") ||
            normalized.startsWith("你需要") ||
            normalized.startsWith("规则") ||
            normalized.startsWith("instruction", ignoreCase = true)
    }

    private fun cosine(left: FloatArray, right: FloatArray): Double {
        if (left.size != right.size || left.isEmpty()) return -1.0
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        for (index in left.indices) {
            val l = left[index].toDouble()
            val r = right[index].toDouble()
            dot += l * r
            leftNorm += l * l
            rightNorm += r * r
        }
        return if (leftNorm == 0.0 || rightNorm == 0.0) -1.0 else {
            dot / kotlin.math.sqrt(leftNorm * rightNorm)
        }
    }

    private fun terms(text: String): Set<String> = memorySearchTerms(text)

    private const val LEXICAL_CANDIDATES = 128
    private const val VECTOR_CANDIDATES = 128
    private const val RECENT_CANDIDATES = 24
    private const val DATE_RECENT_CANDIDATES = 40
    private const val RERANK_POOL = 128
    private const val EMBEDDING_BATCH_SIZE = 24
    private const val MAX_QUERY_CHARS = 1800
    private const val MAX_MEMORY_CHARS = 520
    private const val MAX_EMBEDDING_CACHE = 600
    private const val RRF_K = 50.0
    private const val MIN_RELEVANCE_SCORE = 0.72
}
