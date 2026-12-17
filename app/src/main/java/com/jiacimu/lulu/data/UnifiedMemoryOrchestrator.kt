package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import java.time.Instant
import kotlinx.coroutines.async

data class UnifiedMemoryRequest(
    val currentInput: String = "",
    val sceneContext: String = "",
    val recentContext: String = "",
    val taskIntent: String = "",
    val actionContext: String = "",
    // Added last to preserve older positional constructor calls.
    // Already-sent evidence is only used for source de-duplication, never
    // included in semantic retrievalQuery().
    val alreadyPresentedEvidence: String = "",
    // The clicked "retry answer" must not recall the original reply as if it
    // had already happened. Never remove this evidence from persistent storage.
    val excludedEventIds: Set<String> = emptySet(),
    // Scoped visibility from the current conversation, independent of re-answer mode.
    val hiddenEventIds: Set<String> = emptySet(),
    // Optional System-1 salience hints to guide associative retrieval without leaking scores.
    val intuitiveHints: String = "",
) {
    val unavailableEventIds: Set<String> get() = excludedEventIds + hiddenEventIds

    fun retrievalQuery(): String = buildString {
        if (currentInput.isNotBlank()) appendLine("当前输入：${currentInput.trim()}")
        if (sceneContext.isNotBlank()) appendLine("当前场景：${sceneContext.trim()}")
        if (recentContext.isNotBlank()) appendLine("近期上下文：${recentContext.trim()}")
        if (taskIntent.isNotBlank()) appendLine("任务意图：${taskIntent.trim()}")
        if (actionContext.isNotBlank()) appendLine("拟采取行动：${actionContext.trim().take(320)}")
        if (intuitiveHints.isNotBlank()) appendLine("直觉联想线索：${intuitiveHints.trim().take(260)}")
    }.trim()

    companion object {
        fun legacy(facts: String, instruction: String): UnifiedMemoryRequest = UnifiedMemoryRequest(
            recentContext = facts,
            taskIntent = instruction,
        )
    }
}

data class UnifiedMemoryContext(
    val memories: List<MemoryEntry> = emptyList(),
    val coreMemories: List<MemoryEntry> = emptyList(),
    val sourceEvents: List<SharedTimelineEvent> = emptyList(),
    val recentEvents: List<SharedTimelineEvent> = emptyList(),
    val activeTaskContext: String = "",
    private val evidenceCharacterBudget: Int = 9_000,
    private val recentCharacterBudget: Int = 7_000,
    val characterId: String = "",
    val inspectionId: String = "",
    /** A learned understanding is part of this person's memory, not a second biography. */
    val understandingContext: String = "",
    /** Literal retrieval focus only; never a second interpretation of the user. */
    val retrievalFocus: String = "",
    /** Read-only groups of existing event IDs, not another fact store. */
    val recentTurns: List<RecentSemanticTimeline.Turn> = emptyList(),
    /** Exact matching vector slices are transient retrieval hints, not edited memories. */
    val matchedExcerpts: Map<String, String> = emptyMap(),
    val auxiliaryHits: Set<String> = emptySet(),
) {
    // A context object is also passed between scenes and low-budget renderers.
    // Never trust the incoming lists as already scoped: even if an adapter
    // accidentally supplies a mixed chat/group batch, the final prompt
    // must contain only records owned by the current character.
    // Existing manually constructed/legacy working contexts can omit a
    // characterId. Accept them only if EVERY supplied record belongs to the
    // same one person; if two owners appear, fail closed instead of rendering
    // the union. Normal gateway calls always specify the expected owner.
    internal val effectiveOwner: String
        get() = characterId.takeIf(String::isNotBlank) ?: (
            memories.map { it.characterId } +
                coreMemories.map { it.characterId } +
                sourceEvents.map { it.characterId } +
                recentEvents.map { it.characterId }
            ).filter(String::isNotBlank).distinct().singleOrNull().orEmpty()

    internal val ownedMemories: List<MemoryEntry>
        get() = memories.filter { effectiveOwner.isNotBlank() && it.characterId == effectiveOwner }
    internal val ownedCoreMemories: List<MemoryEntry>
        get() = coreMemories.filter { effectiveOwner.isNotBlank() && it.characterId == effectiveOwner }
    internal val ownedSourceEvents: List<SharedTimelineEvent>
        get() = sourceEvents.filter { effectiveOwner.isNotBlank() && it.characterId == effectiveOwner }
    internal val ownedRecentEvents: List<SharedTimelineEvent>
        get() = recentEvents.filter { effectiveOwner.isNotBlank() && it.characterId == effectiveOwner }
    internal val ownedRecentTurns: List<RecentSemanticTimeline.Turn>
        get() = if (recentTurns.isNotEmpty()) recentTurns.mapNotNull { turn ->
            val owned = turn.events.filter { effectiveOwner.isNotBlank() && it.characterId == effectiveOwner }
            if (owned.isEmpty()) null else turn.copy(events = owned)
        } else RecentSemanticTimeline.select(ownedRecentEvents, ownedRecentEvents.size)

    val coreMemorySection: String get() = CoreMemoryDelivery.render(ownedCoreMemories)

    /** Retrieval supplies evidence, not a new conversational obligation. Shared
     * by compact decisions and the full gateway; no separate memory judge call. */
    val recallUseGuidance: String get() = if (ownedMemories.isEmpty() && ownedSourceEvents.isEmpty() &&
        understandingContext.isBlank()) "" else
        "【回忆的使用分寸】先看旧事与当前话题、对象和最新原话是否相关，区分当时感受与现在状态、明确偏好与推测。" +
        "可自然带出、只影响自己的理解、需要时核实，或这次不提；召回不等于对方想重谈，也不要求每轮展示记得多少。" +
        "已说开、拒绝或修订的事按较新证据理解；被更正的旧记录不一定曾经为真，观测日期不等于事实实际生效日期。未知保持未知，不用旧印象替代此刻倾听，不把判断标签念给对方。"

    private fun evidenceRendered(budget: Int = evidenceCharacterBudget): RenderedMemorySection {
        val header = "召回记忆对应的原始时间线证据：\n事实、措辞和时间以这些原始记录为准；摘要只用于检索。\n"
        val rendered = MemoryEvidenceSelection.render(ownedSourceEvents, (budget - header.length).coerceAtLeast(0), retrievalFocus)
        return if (rendered.text.isBlank()) rendered else rendered.copy(text = header + rendered.text)
    }

    private fun recentRendered(budget: Int = recentCharacterBudget): RenderedMemorySection {
        val kept = mutableListOf<String>()
        val ids = mutableListOf<String>()
        val truncated = mutableListOf<String>()
        var remaining = budget
        ownedRecentTurns.asReversed().forEachIndexed { index, turn ->
            val room = minOf(remaining, when {
                index < 6 -> 700
                index < 18 -> 330
                else -> 180
            })
            val line = RecentSemanticTimeline.render(turn, room, retrievalFocus)
            if (line.isBlank()) return@forEachIndexed
            remaining -= line.length + 1
            kept.add(line)
            turn.events.forEach { event ->
                if (line.contains("eventId=${event.id}@${event.revision}")) ids.add(event.id)
                else truncated.add(event.id)
            }
        }
        return RenderedMemorySection(kept.asReversed().joinToString("\n"), ids, truncated)
    }

    val sourceEvidence: String get() = evidenceRendered().text
    val recentTimeline: String get() = listOf(activeTaskContext, recentRendered().text)
        .filter(String::isNotBlank).joinToString("\n")

    internal fun recordActualPrompt(summary: RenderedMemorySection, evidenceBudget: Int = evidenceCharacterBudget,
                           recentBudget: Int = recentCharacterBudget) {
        val evidence = evidenceRendered(evidenceBudget)
        val recent = recentRendered(recentBudget)
        val omitted = linkedMapOf<String, String>()
        ownedMemories.filterNot { it.id in summary.ids }.forEach { omitted[it.id] = "摘要上下文字数预算" }
        ownedSourceEvents.filterNot { it.id in evidence.ids }.forEach { omitted["event:${it.id}"] = "原始证据上下文字数预算" }
        ownedRecentEvents.filterNot { it.id in recent.ids }.forEach { omitted["recent:${it.id}"] = "近期原始窗口字数预算" }
        MemoryInspectionStore.recordInjection(characterId, inspectionId,
            ownedCoreMemories.map { "core:${it.id}" } + summary.ids.map { "memory:$it" } +
                evidence.ids.map { "event:$it" } + recent.ids.map { "recent:$it" }, omitted,
            summary.truncatedIds + evidence.truncatedIds + recent.truncatedIds)
    }

    fun compactPromptSection(characterBudget: Int = 4_800): String {
        if (ownedCoreMemories.isEmpty() && ownedMemories.isEmpty() && ownedSourceEvents.isEmpty() && ownedRecentEvents.isEmpty() && activeTaskContext.isBlank() && understandingContext.isBlank()) return ""
        val safeBudget = characterBudget.coerceAtLeast(900)
        val knowledgeBudget = if (understandingContext.isBlank()) 0 else (safeBudget * 0.25).toInt()
        val remainingBudget = safeBudget - knowledgeBudget
        val recentBudget = (remainingBudget * 0.42).toInt()
        val evidenceBudget = (remainingBudget * 0.36).toInt()
        val summaryBudget = (remainingBudget - recentBudget - evidenceBudget).coerceAtLeast(120)
        val summary = PromptMemoryRenderer.renderWithTrace(ownedMemories, summaryBudget, matchedExcerpts)
        recordActualPrompt(summary, evidenceBudget, recentBudget)
        // 同类记录统计只给事实（次数、日期、数值），怎么说由模型自己决定；本轮没有可量同类记录时为空。
        val patternNote = MemoryPatternNotes.build(ownedMemories, LuluRepositories.memory.snapshot(characterId), characterId)
        return listOf(coreMemorySection, activeTaskContext, recallUseGuidance,
            recentRendered(recentBudget).text.takeIf(String::isNotBlank)?.let { "这个角色最近亲历的原始时间线：\n$it" }.orEmpty(),
            evidenceRendered(evidenceBudget).text, summary.text, patternNote, understandingContext.take(knowledgeBudget),
        ).filter(String::isNotBlank).joinToString("\n")
    }
}

/** One ephemeral role-turn history snapshot, not another memory store.
 * Core, recent dialogue, responsibilities and live state are always fresh. */
class ActorRecallSession : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ActorRecallSession>
    @ConsistentCopyVisibility
    internal data class RecallKey private constructor(
        val role: String,
        val query: String,
        val unavailable: Set<String>,
        val recallLimit: Int,
        val evidenceLimit: Int,
        val evidenceCharacterBudget: Int,
        val recentCharacterBudget: Int,
        val memoryCharacterBudget: Int,
        val paidRanking: Boolean,
    ) {
        companion object {
            fun of(role: String, query: String, unavailable: Set<String>, recallLimit: Int,
                evidenceLimit: Int, evidenceCharacterBudget: Int, recentCharacterBudget: Int,
                memoryCharacterBudget: Int, paidRanking: Boolean): RecallKey = RecallKey(
                role, query, java.util.Collections.unmodifiableSet(LinkedHashSet(unavailable)),
                recallLimit, evidenceLimit, evidenceCharacterBudget, recentCharacterBudget,
                memoryCharacterBudget, paidRanking,
            )
        }
    }

    private data class Seed(val key: RecallKey, val createdAt: Long, val context: UnifiedMemoryContext)
    @Volatile private var seed: Seed? = null
    private data class RankedSeed(val role: String, val query: String, val unavailable: Set<String>,
        val paid: Boolean, val limit: Int, val result: kotlinx.coroutines.Deferred<MemoryRecallResult?>)
    private var rankedSeed: RankedSeed? = null

    /**
     * Let routing and actor context assembly proceed while ranking runs.
     * Only the memory branch awaits the candidates, then validates them against
     * the current scope. The structured scope owns cancellation on newer input.
     */
    internal suspend fun <T> withPrefetchedRanking(role: String, request: UnifiedMemoryRequest,
        source: String,
        rank: (suspend (Int, Boolean) -> MemoryRecallResult)? = null,
        block: suspend () -> T): T = kotlinx.coroutines.coroutineScope {
        val paid = !role.startsWith("resident:") && PromptContextPolicy.paidRankingFor(source, request)
        val limit = maxOf(PromptContextPolicy.forRequest(source, request, fullCharacterDecision = true).recallLimit, 48)
        val query = request.retrievalQuery()
        val unavailable = request.unavailableEventIds.toSet()
        val recall = async(kotlinx.coroutines.Dispatchers.IO) {
            try {
                if (rank == null) RelevantMemoryRecall.recallDetailed(role, query, limit,
                    paidRanking = paid, excludedEvidence = unavailable)
                else rank(limit, paid)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // The existing gateway can still perform normal recall.
            }
        }
        rankedSeed = RankedSeed(role, query, unavailable, paid, limit, recall)
        try {
            block()
        } finally {
            // A routed/shortened/failed turn can finish without consuming its
            // speculative rank. Do not retain an unused job or join it at the
            // end of an otherwise complete reply.
            if (rankedSeed?.result === recall) {
                rankedSeed = null
                recall.cancel()
            }
        }
    }

    internal suspend fun takeRanked(role: String, request: UnifiedMemoryRequest, paid: Boolean,
        limit: Int): MemoryRecallResult? {
        val saved = rankedSeed ?: return null
        rankedSeed = null
        if (saved.role != role || saved.query != request.retrievalQuery() ||
            saved.unavailable != request.unavailableEventIds || saved.paid != paid || limit > saved.limit) {
            saved.result.cancel()
            return null
        }
        val ranked = saved.result.await() ?: return null
        val current = if (ranked.memories.isEmpty()) emptyMap() else
            LuluRepositories.memory.snapshot(role).associateBy { it.id }
        val valid = ranked.memories.filter { current[it.id] == it }
        return ranked.copy(memories = valid.take(limit.coerceIn(1, 128)),
            notes = ranked.notes + "工具路由并行召回；最终来源与预算在感知前复核")
    }

    internal fun reusable(key: RecallKey): UnifiedMemoryContext? {
        val saved = seed ?: return null
        val age = android.os.SystemClock.elapsedRealtime() - saved.createdAt
        if (saved.key != key || age !in 0..180_000L) return null
        val original = saved.context
        val role = key.role
        val current = if (original.memories.isEmpty()) emptyMap()
            else LuluRepositories.memory.snapshot(role).associateBy { it.id }
        val historical = historicalMemoryQuery(RelevantMemoryRecall.focusQuery(key.query))
        if (!original.memories.all { memory ->
                memory.characterId == role && current[memory.id] == memory &&
                    MemoryValidityStore.isRecallable(memory.id, historical) &&
                    DigitalLifeProfileStore.allowsTimestamp(role, memory.occurredAt ?: memory.createdAt) &&
                    memory.sourceIds().none(key.unavailable::contains)
            } || memoriesWithLiveSources(original.memories, role).size != original.memories.size ||
            !RawTimelineMemoryRecall.matchesLiveSnapshot(role, original.sourceEvents, key.unavailable)) return null
        return original
    }

    internal fun remember(key: RecallKey, context: UnifiedMemoryContext) {
        seed = Seed(key, android.os.SystemClock.elapsedRealtime(), context)
    }
}

object UnifiedMemoryOrchestrator {
    fun empty(): UnifiedMemoryContext = UnifiedMemoryContext()

    suspend fun assemble(
        characterId: String,
        request: UnifiedMemoryRequest,
        recallLimit: Int = 96,
        evidenceLimit: Int = 32,
        evidenceCharacterBudget: Int = 9_000,
        recentCharacterBudget: Int = 7_000,
        memoryCharacterBudget: Int = 9_000,
        localOnly: Boolean = false,
        paidRanking: Boolean = true,
        recallSession: ActorRecallSession? = null,
    ): UnifiedMemoryContext {
        if (characterId.isBlank()) return empty()
        val excluded = request.unavailableEventIds
        val recentTurns = if (localOnly) emptyList() else LuluRepositories.memory
            .contextTimelineTurns(characterId).mapNotNull { turn ->
                val valid = turn.events.filterNot { it.id in excluded }
                if (valid.isEmpty()) null else turn.copy(events = valid)
            }
        val recentEvents = recentTurns.flatMap { it.events }
        // Full owner-configured recent turns are delivered independently.
        // Plain-text substring matching against scene facts is NOT proof that
        // the exact source record will survive the final relay projection;
        // silently excluding it here can leave a configured turn unread.
        // Only explicit source/revision exclusions above may remove a turn.
        val promptRecentTurns = recentTurns
        val promptRecentEvents = recentEvents
        val seenIds = emptySet<String>()
        val query = request.retrievalQuery()
        val coreProjection = CoreMemoryDelivery.activeProjection(characterId) { memory ->
            shouldExcludeReplyDerivedMemory(memory.source, excluded)
        }
        val core = coreProjection.entries
        val coreIds = core.mapTo(mutableSetOf(), MemoryEntry::id)
        val recallKey = if (localOnly || recallSession == null) null else ActorRecallSession.RecallKey.of(
            characterId, query, excluded, recallLimit, evidenceLimit, evidenceCharacterBudget,
            recentCharacterBudget, memoryCharacterBudget, paidRanking,
        )
        val prior = recallKey?.let { recallSession?.reusable(it) }
        val recall = prior?.let {
            MemoryRecallResult(memories = it.memories, candidates = it.memories,
                notes = listOf("同一角色本轮历史召回复用；当前事实与有效来源已复核"),
                matchedExcerpts = it.matchedExcerpts, auxiliaryHits = it.auxiliaryHits)
        } ?: (if (localOnly) null else recallSession?.takeRanked(characterId, request, paidRanking, recallLimit))
            ?: RelevantMemoryRecall.recallDetailed(characterId, query, recallLimit, localOnly = localOnly, paidRanking = paidRanking, excludedEvidence = excluded)
        val historical = historicalMemoryQuery(RelevantMemoryRecall.focusQuery(query))
        // An equivalent core fact must not return through the summary channel
        // on ordinary turns. Explicit historical queries can still retrieve
        // the individual dated record and its original sources.
        val representedCoreIds = if (historical) coreIds else coreProjection.representedIds
        val current = if (recall.memories.isEmpty()) emptyMap() else
            LuluRepositories.memory.snapshot(characterId).associateBy(MemoryEntry::id)
        val recalled = memoriesWithLiveSources(
            recall.memories.filter { memory ->
                current[memory.id] == memory && MemoryValidityStore.isRecallable(memory.id, historical)
            },
            characterId,
        )
            .filterNot { memory -> shouldExcludeReplyDerivedMemory(memory.source, excluded) }
        val memories = selectMemoryWithinBudget(recalled.filterNot { it.id in representedCoreIds }.filter { memory ->
            val sourceIds = memory.sourceEventIds()
            sourceIds.isEmpty() || sourceIds.any { sourceId -> sourceId !in seenIds }
        }, characterBudget = memoryCharacterBudget.coerceAtLeast(0), safetyLimit = recallLimit,
            projectedLengths = recall.matchedExcerpts.mapValues { it.value.length })
        val focus = RelevantMemoryRecall.focusQuery(query)
        val dateRange = memoryTimeRange(focus)
        // Explicit dates follow the character/time SQLite index instead of
        // reading every raw event accumulated during the character's life.
        val evidenceRange = dateRange?.let { range ->
            if (java.time.Duration.between(range.first, range.second).toMinutes() == 1L)
                range.first.minusSeconds(900) to range.second.plusSeconds(900) else range
        }
        val sourceEvents = if (prior != null) {
            prior.sourceEvents.take(evidenceLimit.coerceAtLeast(0))
        } else {
            val liveEvents = RawTimelineMemoryRecall.liveEvents(characterId, excluded, evidenceRange)
            val rawLimit = if (dateRange != null) 32 else 16
            val rawMatches = RawTimelineMemoryRecall.find(query, liveEvents, limit = rawLimit)
            val summarySources = RelevantMemoryRecall.sourceEvidenceEvents(
                characterId = characterId, query = query, memories = memories, limit = evidenceLimit)
            val focusedRecall = dateRange != null || MemoryAffectCue.from(focus) != null
            val directSourceEvents = (if (focusedRecall) rawMatches.take(if (dateRange != null) 16 else 8) + summarySources + rawMatches
                else summarySources + rawMatches).distinctBy(SharedTimelineEvent::id)
                .filterNot { event -> event.id in seenIds || event.id in excluded }
            MemoryEvidenceSelection.expand(directSourceEvents, liveEvents, evidenceLimit)
                .filterNot { it.id in seenIds || it.id in excluded }
        }
        val activeTasks = if (localOnly) "" else renderActiveCommitmentTasks(characterId)
        val retained = memories.mapTo(mutableSetOf(), MemoryEntry::id)
        val eligibleIds = recalled.mapTo(mutableSetOf(), MemoryEntry::id)
        val omissions = recall.excluded + recall.candidates.filterNot { it.id in retained }.associate { memory -> memory.id to when {
            memory.id !in eligibleIds -> "来源无效/召回名额上限"
            memory.id in representedCoreIds -> "已在独立核心通道（含同范围等价事实）"
            memory.sourceIds().isNotEmpty() && memory.sourceIds().all { it in seenIds } -> "原话已在本轮聊天素材，不重复注入摘要"
            else -> "摘要字数预算"
        } }
        val inspectionId = MemoryInspectionStore.recordRecall(characterId, query, memories, sourceEvents,
            recall.candidates, recall.reasons, omissions, recall.notes)
        // Preserve all authorized recent source turns in the character's
        // model context, even when separately presented dialogue happens to
        // quote some of the same words. Excluded/revoked IDs stay excluded.
        val assembled = UnifiedMemoryContext(
            memories = memories,
            coreMemories = core,
            sourceEvents = sourceEvents,
            recentEvents = promptRecentEvents,
            recentTurns = promptRecentTurns,
            matchedExcerpts = recall.matchedExcerpts.filterKeys(retained::contains),
            auxiliaryHits = recall.auxiliaryHits,
            activeTaskContext = activeTasks,
            evidenceCharacterBudget = evidenceCharacterBudget,
            recentCharacterBudget = recentCharacterBudget,
            characterId = characterId,
            inspectionId = inspectionId,
            retrievalFocus = request.currentInput.ifBlank { request.taskIntent.ifBlank { query } },
            understandingContext = CharacterLearningLedger.context(characterId, query,
                compact = memoryCharacterBudget < 6_000, excludedEvidence = excluded, semanticIds = recall.auxiliaryHits),
        )
        if (prior == null && recallKey != null) recallSession?.remember(recallKey, assembled)
        return assembled
    }

    suspend fun assemble(
        characterId: String,
        query: String,
        recallLimit: Int = 96,
        evidenceLimit: Int = 32,
        evidenceCharacterBudget: Int = 9_000,
        recentCharacterBudget: Int = 7_000,
    ): UnifiedMemoryContext = assemble(
        characterId,
        UnifiedMemoryRequest(currentInput = query),
        recallLimit,
        evidenceLimit,
        evidenceCharacterBudget,
        recentCharacterBudget,
    )
}

/**
 * Request-local receipt text interning. Equal wording does not imply equal
 * events, evidence, status, or results: each task retains its own row.
 * Only exact duplicates with a net text saving are represented by an alias.
 */
internal object ActiveCommitmentReceiptProjection {
    data class View(val legend: String, val rows: List<String>)

    fun render(results: List<String>): View {
        val introduction = "最近结果的同文索引（仅共用文本，各任务回执及证据仍独立）：\n"
        val aliases = linkedMapOf<String, String>()
        val definitions = mutableListOf<String>()
        var savings = 0
        results.groupingBy { it }.eachCount().forEach { (body, count) ->
            if (body.isBlank() || count < 2) return@forEach
            val alias = "同文R${aliases.size + 1}"
            val definition = "$alias=$body"
            val saved = count * (body.length - alias.length) - definition.length - 1
            if (saved > 0) {
                aliases[body] = alias
                definitions += definition
                savings += saved
            }
        }
        if (savings <= introduction.length) return View("", results)
        return View(introduction + definitions.joinToString("\n"),
            results.map { aliases[it] ?: it })
    }
}

private fun renderActiveCommitmentTasks(characterId: String): String {
    val tasks = CommitmentTaskStore.active(characterId)
    return buildString {
        appendLine("【责任连续性规则｜持久化任务优先于随口生成】")
        appendLine("- 定时责任缺少必要时间时自然问清，不能猜测；持续关心、监督等责任可以没有固定时刻，不强行要求用户设置闹钟。")
        appendLine("- 已经接受的责任不能因为换页面、聊天变多或普通后台感知而失效；任务完成只能依据程序执行结果和用户明确反馈。没有回复只代表尚未确认。")
        appendLine("- 本轮新对话也是目标反馈：即使用户只在闲聊、没有再次提出任务名称，也要结合当前真实时刻、原目标、实际回执及新话语重新判断相关未完责任；出现真实未达成的反馈时优先考虑有意义的下一步或沿原 taskId 安排结果复查。发不发消息、是否在线、是否履行目标分别判断。不虚构已经睡着等事实，不把拒绝当作继续施压的理由。")
        if (tasks.isEmpty()) {
            append("当前没有未完成责任。")
            return@buildString
        }
        // Shared instructions are rendered once, not multiplied by the number
        // of outstanding responsibilities. Every row still carries its own
        // complete goal, condition, status, clock and real result.
        appendLine("责任行解释：当次结果目标=未立时，若本人真要促成结果，可用 innerLife.motives.start 并填该行原 taskId 为 commitmentTaskId，以及 targetAt/successCondition。")
        appendLine("下一步依状态自主判断：NeedsClarification=区分须用户确认的条件与可自行制定的步骤，必要时询问或安排不依赖该条件的行动，不编造用户决定；WaitingForFeedback=可自主跟进或选以后具体时间，按真实结果核验，沉默不算完成；Blocked=说明受阻事实或等待可执行条件，不假装成功。")
        appendLine("以下是当前全部未完成责任，直接来自任务 Store，不依赖语义召回或生活记录条目数量：")
        val observationAt = Instant.now()
        val activeMotives = CharacterMotiveState.active(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"))
        // This is the responsibility contract used for decisions, not a UI preview.
        // Late conditions and failed outcomes must survive the same protected
        // task context in full and compact model requests.
        val receiptView = ActiveCommitmentReceiptProjection.render(tasks.map { task ->
            if (task.lastActionResult.isNotBlank()) task.readableLastResult() else ""
        })
        if (receiptView.legend.isNotBlank()) appendLine(receiptView.legend)
        tasks.forEachIndexed { index, task ->
            append("- taskId=${task.id}；revision=${task.revision}；status=${task.status.name}；目标=${task.goal}；动作=${task.deliveryAction}；promiseKind=${task.promiseKind.ifBlank { "unknown" }}；repeat=${task.repeat}；系统闹钟=${if (task.linkedAlarmId == null) "无当前记录" else "有记录"}")
            task.dueAt?.let { append("；dueAt=$it") }
            task.dailyNextDueAt?.let { append("；dailyNextDueAt=$it") }
            task.timezone?.takeIf(String::isNotBlank)?.let { append("；timezone=$it") }
            task.nextCheckAt?.let { append("；nextCheckAt=$it") }
            if (task.steps.isNotEmpty()) append("；step=${task.currentStep}/${task.steps.size}")
            if (task.attemptCount > 0) append("；attempts=${task.attemptCount}")
            if (task.completionCondition.isNotBlank()) append("；完成条件=${task.completionCondition}")
            append("；核验方式=${task.verificationMode}")
            val linked = CharacterMotiveProgress.linkedToCommitment(activeMotives, task.id)
            if (linked.isNotEmpty()) {
                val first = linked.first()
                append("；已落当次目标motiveId=${first.optString("id")}")
                first.optString("targetAt").trim().takeIf(String::isNotBlank)?.let { append("(targetAt=$it)") }
            } else if (task.status != CommitmentTaskStatus.Running) {
                append("；当次结果目标=未立")
            }
            if (task.attemptCount >= 2 && task.status != CommitmentTaskStatus.Completed) {
                append("；策略提示=已以相近方式尝试${task.attemptCount}次仍未证实结果，可在已获授权能力内自主换办法而非原地重复")
            }
            task.recentDailyOutcomeContext(observationAt)?.let { old ->
                append("；上一轮原定时刻=${old.dueAt}；上一轮状态=${old.status}；上一轮真实回执=${old.result}；上一轮复查=${old.reviewAt ?: "未登记"}")
                append(if (old.status == "Completed") "；上一轮仅验证动作送达，不证明实际生活效果"
                    else "；上一轮实际结果仍待核实，不因下一轮闹钟已登记而结束")
            }
            if (task.lastActionResult.isNotBlank()) append("；最近结果=${receiptView.rows[index]}")
            CommitmentClockFacts.render(task, observationAt)
                .takeIf(String::isNotBlank)?.let { append("；时限进度=$it") }
            appendLine()
        }
    }.trim()
}

/**
 * A summary built from any superseded message is not valid evidence for the
 * same reply's alternate first draft, even when other live sources exist.
 * The original memory remains persistent and available to later normal turns.
 */
internal fun shouldExcludeReplyDerivedMemory(source: String, excluded: Set<String>): Boolean {
    if (excluded.isEmpty()) return false
    val ids = when {
        source.startsWith("timeline-events:") ->
            source.removePrefix("timeline-events:").split('|')
        source.startsWith("timeline-batch:") ->
            source.removePrefix("timeline-batch:").split('|')
        else -> emptyList()
    }
    return ids.any { it in excluded }
}

private fun MemoryEntry.sourceEventIds(): List<String> = when {
    source.startsWith("timeline-events:") -> source.removePrefix("timeline-events:").split('|')
    source.startsWith("timeline-batch:") -> source.removePrefix("timeline-batch:").split('|')
    else -> emptyList()
}.filter(String::isNotBlank)

private fun renderMemorySummaries(memories: List<MemoryEntry>, characterBudget: Int): String {
    if (memories.isEmpty() || characterBudget < 80) return ""
    val header = "用于关联检索的记忆摘要（事实以原始记录为准）："
    val lines = mutableListOf<String>()
    var used = header.length + 1
    memories.forEach { memory ->
        val memoryTime = memory.occurredAt ?: memory.createdAt
        val line = "- [$memoryTime] ${MemoryValidityStore.historicalLabel(memory.id)}${memory.content.trim().replace("\n", " ")}"
        if (used + line.length + 1 <= characterBudget) {
            lines += line
            used += line.length + 1
        }
    }
    return if (lines.isEmpty()) "" else (listOf(header) + lines).joinToString("\n")
}

private fun renderEventSection(
    title: String,
    note: String,
    events: List<SharedTimelineEvent>,
    characterBudget: Int,
): String {
    if (events.isEmpty() || characterBudget < title.length + 40) return ""
    val lines = renderEventLines(events, (characterBudget - title.length - note.length - 2).coerceAtLeast(0))
    if (lines.isEmpty()) return ""
    return buildString {
        appendLine(title)
        if (note.isNotBlank()) appendLine(note)
        append(lines.joinToString("\n"))
    }
}

internal fun renderEventLines(events: List<SharedTimelineEvent>, characterBudget: Int): List<String> {
    if (events.isEmpty() || characterBudget <= 0) return emptyList()
    val kept = mutableListOf<String>()
    var remaining = characterBudget
    // Keep newest useful events. A character budget is a hard ceiling, even with a large backlog.
    for (event in events.asReversed()) {
        val prefix = "[${event.occurredAt}] [${event.channel}] ${event.speaker}："
        val room = remaining - prefix.length - if (kept.isEmpty()) 0 else 1
        if (room < 48) break
        val content = event.evidenceContent.trim().replace("\n", " ")
        val limit = minOf(room, 1_200)
        val line = prefix + if (content.length <= limit) content else content.take(limit - 1) + "…"
        kept += line
        remaining -= line.length + if (kept.size == 1) 0 else 1
    }
    return kept.asReversed()
}
