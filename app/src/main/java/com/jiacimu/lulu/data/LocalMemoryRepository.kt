package com.jiacimu.lulu.data

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryTier
import com.jiacimu.lulu.core.MemoryPerspective
import com.jiacimu.lulu.core.MemoryPolicy
import com.jiacimu.lulu.core.MemoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/** Preserve the original memory batch while a resident's activity is explicitly paused. */
internal class ResidentMemoryPaused(val resumeAt: Instant) :
    IllegalStateException("居民活动已暂停，未整理的记忆保留")

/**
 * Persistent memory store with retry-safe extraction checkpoints.
 * A batch is marked processed only after a valid model result has been parsed and saved.
 */
class LocalMemoryRepository internal constructor(
    private val extractionClock: () -> Instant,
) : MemoryRepository {
    constructor() : this(Instant::now)
    private val state = MutableStateFlow(MemoryStoreState())
    private val debugFlow = MutableStateFlow(MemoryDebugState())
    private val extractionLocks = mutableMapOf<String, Mutex>()
    private val historyGenerations = mutableMapOf<String, Long>()
    private var prefs: android.content.SharedPreferences? = null
    private var advancedPrefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    @Volatile private var recallProjection: MemoryRecallProjection? = null
    private val lock = Any()
    private var persistenceReadFailure: Exception? = null

    val debugState: StateFlow<MemoryDebugState> = debugFlow.asStateFlow()

    fun initialize(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            appContext = context.applicationContext
            recallProjection?.close()
            recallProjection = MemoryRecallProjection(context.applicationContext)
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            advancedPrefs = context.applicationContext.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
            state.value = try {
                val entries = mutableListOf<MemoryEntry>()
                val metadata = MemorySnapshotStorage.read(context.applicationContext, prefs!!) { item ->
                    entries.add(decodeEntry(item))
                }
                decode(metadata, entries)
            } catch (error: Exception) {
                // Never replace an unreadable archive with an empty snapshot.
                persistenceReadFailure = error
                android.util.Log.e("LocalMemoryRepository", "Memory archive could not be read; writes disabled", error)
                MemoryStoreState()
            }
            MemoryRecallUsageStore.initialize(context)
            MemoryInspectionStore.setChangeListener { characterId ->
                if (debugFlow.value.characterId == characterId) refreshInspection(characterId)
            }
            refreshDebug(if (persistenceReadFailure == null) "记忆存档已载入" else "记忆存档读取失败，已保护原文件不被覆盖", lastError = persistenceReadFailure?.message)
        }
    }

    override fun observeMemories(characterId: String): Flow<List<MemoryEntry>> = state.map { snapshot ->
        snapshot.entries
            .filter { entry -> entry.characterId == characterId }
            .sortedWith(
                compareByDescending<MemoryEntry> { entry -> entry.pinned }
                    .thenByDescending { entry -> entry.occurredAt ?: entry.createdAt },
            )
    }

    override fun observePolicy(characterId: String): Flow<MemoryPolicy> = state.map { snapshot ->
        snapshot.resolvedPolicy(characterId)
    }

    override suspend fun updatePolicy(characterId: String, policy: MemoryPolicy) {
        require(characterId.isNotBlank()) { "角色不能为空" }
        require(policy.excludedRecentMessages >= 0) { "最近消息排除数量不能为负数" }
        require(policy.readableThreshold > 0) { "总结阈值必须大于 0" }
        mutate { current -> current.copy(globalPolicy = policy) }
        if (appContext != null && policy.autoSummarize) {
            (MigratedDomainStores.characters.settings.value.keys + characterId).forEach { ChatMemoryAutomation.request(it) }
        }
        refreshDebug("已保存全部角色共用的记忆规则", characterId)
    }

    /** Personal settings override the global defaults without reviving obsolete policies. */
    suspend fun updatePersonalPolicy(characterId: String, policy: MemoryPolicy) {
        require(characterId.isNotBlank())
        require(policy.excludedRecentMessages >= 0 && policy.readableThreshold > 0)
        mutate { current -> current.copy(personalPolicies = current.personalPolicies + (characterId to policy)) }
        if (appContext != null && policy.autoSummarize) ChatMemoryAutomation.request(characterId)
        refreshDebug("已保存当前角色的记忆规则", characterId)
    }

    suspend fun followGlobalPolicy(characterId: String) {
        mutate { current -> current.copy(personalPolicies = current.personalPolicies - characterId) }
        if (appContext != null && state.value.resolvedPolicy(characterId).autoSummarize) ChatMemoryAutomation.request(characterId)
        refreshDebug("当前角色跟随统一记忆规则", characterId)
    }

    /** Clear history bookkeeping too, allowing the new life to learn the same fact again. */
    fun clearCharacterHistory(characterId: String) {
        mutate { current ->
            historyGenerations[characterId] = (historyGenerations[characterId] ?: 0L) + 1L
            current.copy(
                entries = current.entries.filterNot { it.characterId == characterId },
                processedMessageIds = current.processedMessageIds - characterId,
                extractionContinuationTurns = current.extractionContinuationTurns - characterId,
                deferredExtraction = current.deferredExtraction - characterId,
                immediateProcessedIds = current.immediateProcessedIds - characterId,
                forgottenSourceIds = current.forgottenSourceIds - characterId,
                deletedMemoryIds = current.deletedMemoryIds - characterId,
                deletedMemoryKeys = current.deletedMemoryKeys.filterNot { it.startsWith("$characterId:") }.toSet(),
            )
        }
        recallProjection?.forget(characterId)
        MemoryInspectionStore.clearCharacter(characterId)
        MemoryRecallUsageStore.clearCharacter(characterId)
        prefs?.edit()?.remove("lastExtractionAt:$characterId")?.commit()
        CoreMemoryInjectionAudit.clearCharacter(characterId)
        refreshDebug("经历与记忆已清空，角色资料与记忆设置保留", characterId)
    }

    internal suspend fun <T> withCharacterMemoryLock(characterId: String, block: suspend () -> T): T {
        val mutex = synchronized(extractionLocks) { extractionLocks.getOrPut(characterId) { Mutex() } }
        return mutex.withLock { block() }
    }

    override suspend fun summarizeNow(characterId: String) {
        require(characterId.isNotBlank()) { "角色不能为空" }
        withCharacterMemoryLock(characterId) {
            extractImmediateMemories(characterId)
            // The last N COMPLETE turns are protected even after an idle period.
            // Only an explicit flushNow may deliberately include that tail.
            summarizeContinuously(characterId, flushTail = false)
        }
    }

    /** Explicit user action drains even a partial protected tail. */
    suspend fun flushNow(characterId: String) {
        require(characterId.isNotBlank())
        val extractionLock = synchronized(extractionLocks) { extractionLocks.getOrPut(characterId) { Mutex() } }
        extractionLock.withLock {
            try {
                extractImmediateMemories(characterId)
                summarizeContinuously(characterId, flushTail = true)
            } catch (deferred: ResidentMemoryPaused) {
                // Keep a durable queue entry for the original, unprocessed tail.
                appContext?.let { MemoryExtractionJobStore.initialize(it) }
                val queued = MemoryExtractionJobStore.enqueue(characterId)
                MemoryExtractionJobStore.defer(queued, deferred.resumeAt)
                refreshDebug("居民活动已暂停；待处理原文和进度完整保留",
                    characterId, extracting = false)
            } catch (error: Exception) {
                refreshDebug("记忆整理失败，记录保留等待重试", characterId, lastError = error.message)
                throw error
            }
        }
    }

    private fun deferPausedResidentMemory(characterId: String, pendingCount: Int) {
        val context = appContext ?: return
        if (ResidentDailyPolicy.activityEnabled(context, characterId)) return
        refreshDebug("居民活动已暂停，待整理的 $pendingCount 条原文与进度保留。",
            characterId = characterId, pendingCount = pendingCount, extracting = false)
        throw ResidentMemoryPaused(BackgroundModelRequestBudget.retryAt())
    }

    private suspend fun extractImmediateMemories(characterId: String) {
        val generation = synchronized(lock) { historyGenerations[characterId] ?: 0L }
        while (true) {
            val events = memoryEligibleTimelineEvents(characterId)
            val done = state.value.immediateProcessedIds[characterId].orEmpty() +
                state.value.processedMessageIds[characterId].orEmpty()
            val deferred = state.value.deferredExtraction[characterId].orEmpty()
            val now = extractionClock()
            val targets = events.filter {
                it.id !in done && deferred[it.id]?.retryAt?.isAfter(now) != true &&
                    it.isUserMemoryStatement() && requestsImmediateMemory(it.content)
            }.take(8)
            if (targets.isEmpty()) return
            deferPausedResidentMemory(characterId, targets.size)
            val targetIds = targets.mapTo(mutableSetOf(), SharedTimelineEvent::id)
            // The immediate path must use the SAME semantic turns as regular
            // extraction: a hundred game moves cannot replace the preceding
            // five real exchanges in a user's important correction context.
            val turns = semanticTimelineTurns(characterId, events)
            val targetTurnIndices = turns.indices.filter { index ->
                turns[index].events.any { it.id in targetIds }
            }
            val nearby = turns.filterIndexed { index, _ ->
                targetTurnIndices.any { selected -> index in
                    ((selected - 5).coerceAtLeast(0)..(selected + 3).coerceAtMost(turns.lastIndex)) }
            }
            val view = MemoryExtractionTurnView.build(
                MemoryExtractionTurnView.fit(nearby, allowEmpty = true),
            )
            // Always preserve the explicitly targeted original statement.
            // The compact episode view is background, not permission to cite
            // game steps that were never presented to this model request.
            val targetFacts = targets.joinToString("\n") { event ->
                "[eventId=${event.id}@${event.revision}] [${event.occurredAt}]" +
                    " ${event.speaker}：${event.evidenceContent.take(2_400)}"
            }
            val selected = (view.visibleSources + targets).distinctBy { it.id }
            val canonical = SharedExperienceTimeline.eventsByIds(
                characterId, selected.mapTo(mutableSetOf(), SharedTimelineEvent::id))
                .associateBy { it.id }
            check(selected.all { canonical[it.id] == it }) {
                "即时记忆来源在准备期间改变；保留原话等待重试"
            }
            val context = selected
            val facts = view.text + "\n【需要立即理解的主人原话】\n" + targetFacts
            val prior = currentUnderstandingCandidates(characterId, facts)
            val result = LuluAiServices.gateway.generate(
                characterId = characterId,
                facts = facts + renderPriorUnderstanding(prior),
                instruction = """
                    判断目标用户事件 ${targetIds.joinToString("|")} 是否包含应立即保存的稳定事实、明确偏好、边界或重要长期安排。
                    信号词只用于筛选：必须结合上下文理解，反问、假设、引用、角色台词、虚构故事、临时状态都不能当成长期事实。
                    只返回可直接 JSON 解析的数组；没有就返回 []，不用 Markdown 或解释。
                    每项必填 {"kind":"Fact","content":"有主体和语境的一两句真实事实","sourceEventIds":["输入中真实事件ID"]}。
                    可选 tier(Core|Stable)、strength(1-10)、subject、slot、supersedes(旧事实ID数组)、occurredAt、
                    sceneKey、measureKind、measureValue、measureUnit；没有真实依据就省略这些可选字段，
                    绝不为凑齐长表格补虚构字段。用户明确要求长期记住的重要稳定事实应标 tier=Core；“记一下”“放在心上”等表达结合原话及相邻语境判断是否长期记忆，不要求用户必须使用“记住”二字。单次责任结果复查、无达标证据或尚待确认的巡检日志只能作当次经历，不得提炼为核心或长期事实。
                    一条记忆只记录一个可独立回忆的事实或完整条件约定；同一句话若有多个不同对象、偏好或时间点，分别返回条目并分别引用证据。不得拆散同一条件与结果、否定词或数值单位。subject 和 slot 尽量使用原话中明确且具体的对象及事实类型，方便后续按对象、事件和时间召回。
                    每条来源必须包含至少一个目标用户事件。Core 用于用户郑重要求持续遵守或长期牢记的稳定事实，包括重要边界、关系、安排及明确要求始终记住的偏好；普通喜好用 Stable。
                    相处中的条件约定要保留完整触发条件和表达要求，例如“做某种互动时要带上指定拟声”；不能摘要成笼统的“喜欢亲密”而丢掉具体要求。用户反复强调、明确拒绝的相处方式与稳定称呼应进入 Core。
                    ‘今天不吃辣’不是‘以后不喜欢辣’；真正约定的临时提醒归原责任系统；尚未接受的请求、重要的阶段性安排或经历可按事实及时间保留，不能虚构长期事实、责任或本人挂心。
                    只保存真实明确内容，不猜测、不扩写，不把角色答应行动当作完成。
                    场景与可量数字只有原话明确给才填：sceneKey 写“活动|地点|参与人|时段”的短串（如睡觉|卧室|自己|夜里），原话没给地点或时段就留空；measureKind 只用于原话明确说出的可量数字（睡多久填 sleep_hours、几点睡填 bedtime），measureValue 填数字（bedtime 用 24 小时制小数，如 23.5 表示 23:30），measureUnit 填“小时”或“时”；没有就留空或 null，绝不换算、绝不猜测。
                    ${understandingUpdateInstruction()}
                """.trimIndent(),
                source = "记忆", title = "重要信息即时记忆", maxTokens = 3_200,
                contextMode = CompanionContextMode.Isolated, streamResponse = true,
                connectionOverride = extractionConnection(),
                readTimeoutMillis = MEMORY_EXTRACTION_HTTP_DEADLINE_MILLIS,
            )
            val response = readExtractionResult(result, characterId, context)
            val parsed = response.updates.filter { update ->
                update.memory.kind == MemoryKind.Fact && update.memory.sourceIds().any(targetIds::contains)
            }
            check(SharedExperienceTimeline.commitIfEvidenceUnchanged(characterId, context) {
                mutate { current ->
                    if ((historyGenerations[characterId] ?: 0L) != generation) return@mutate current
                    integrateExtraction(current, characterId, parsed, prior, context).withExtractionRetry(
                        characterId, targetIds, response.hasRejectedRows, extractionClock(),
                    ).copy(immediateProcessedIds = if (response.hasRejectedRows) current.immediateProcessedIds
                        else current.immediateProcessedIds +
                            (characterId to (current.immediateProcessedIds[characterId].orEmpty() + targetIds)))
                }
            }) { "原始上下文已改变，重要信息保留等待重新理解" }
            if (synchronized(lock) { historyGenerations[characterId] ?: 0L } != generation) return
            if (response.hasRejectedRows) return
            maintain(characterId, silent = true)
        }
    }

    private suspend fun summarizeContinuously(characterId: String, flushTail: Boolean = false) {
        val generation = synchronized(lock) { historyGenerations[characterId] ?: 0L }
        val policy = state.value.resolvedPolicy(characterId)
        val threshold = policy.readableThreshold.coerceAtLeast(1)
        var processedTurnsThisRun = 0
        var extractedThisRun = 0
        // A size-bounded subrequest may finish only part of an eligible
        // 15-turn batch. The continuation count lives in the SAME durable
        // memory checkpoint, atomically committed with processed source IDs:
        // a crash after the first request cannot abandon the remaining turns.
        var triggeredTurnsRemaining =
            state.value.extractionContinuationTurns[characterId].orEmptyCount()

        while (true) {
            if (synchronized(lock) { historyGenerations[characterId] ?: 0L } != generation) return
            // Re-read every loop. A source event may be deleted while the model request is in flight;
            // a frozen readable list would otherwise keep retrying a no-longer-existing event.
            val readable = extractableTurns(characterId, policy, flushTail)
            val processed = state.value.processedMessageIds[characterId].orEmpty()
            // A group is pending if ANY of its original facts is unprocessed.
            // Always present the WHOLE conversation turn to extraction, even
            // when a legacy raw-message checkpoint split its three bubbles.
            // Marking the existing source IDs again is idempotent; dropping
            // the already-processed prefix would erase the context of the tail.
            val pending = readable.filter { turn ->
                turn.events.any { it.id !in processed }
            }
            val deferred = state.value.deferredExtraction[characterId].orEmpty()
            val (untried, retries) = pending.map { turn ->
                turn to turn.events.mapNotNull { deferred[it.id] }.maxByOrNull { it.retryAt }
            }.partition { (_, retry) -> retry == null }
            val fresh = untried.map { (turn, _) -> turn }
            // Committed source IDs define the starting point when the batch size changes.
            if (triggeredTurnsRemaining == 0 && fresh.size >= threshold) {
                triggeredTurnsRemaining = threshold
            }
            val freshReady = fresh.isNotEmpty() && (flushTail || triggeredTurnsRemaining > 0)
            val now = extractionClock()
            val dueRetry = retries.mapNotNull { (_, retry) -> retry }
                .filterNot { it.retryAt.isAfter(now) }.minByOrNull { it.retryAt }
            val retrying = !freshReady && dueRetry != null
            val requested = when {
                freshReady -> fresh.take(triggeredTurnsRemaining.takeIf { it > 0 } ?: threshold)
                dueRetry != null -> retries.filter { (_, retry) -> retry == dueRetry }.map { (turn, _) -> turn }
                    .take(when {
                        dueRetry.failures >= 3 -> 1
                        dueRetry.failures == 2 -> minOf(threshold, 5)
                        else -> threshold
                    })
                else -> emptyList()
            }

            if (requested.isEmpty()) {
                if (fresh.isEmpty() && triggeredTurnsRemaining > 0) {
                    mutate { current -> current.copy(
                        extractionContinuationTurns = current.extractionContinuationTurns - characterId,
                    ) }
                }
                if (processedTurnsThisRun > 0 || extractedThisRun > 0) maintain(characterId, silent = true)
                val deferredTurns = pending.size - fresh.size
                val freshCount = fresh.size
                refreshDebug(
                    message = if (deferredTurns > 0) {
                        "$deferredTurns 轮原话已保留，将自动补提取；$freshCount/$threshold 轮等待下一批"
                    } else if (processedTurnsThisRun > 0) {
                        "本次处理 $processedTurnsThisRun 轮，新增 $extractedThisRun 条记忆"
                    } else "可整理轮次 $freshCount/$threshold，等待下一批",
                    characterId = characterId, readableCount = readable.size,
                    pendingCount = pending.size, batchCount = 0, lastExtractedCount = extractedThisRun,
                )
                return
            }

            deferPausedResidentMemory(characterId, pending.size)
            val fitted = MemoryExtractionTurnView.fit(requested, allowEmpty = true)
            val batchTurns = fitted.ifEmpty { requested.take(1) }
            val batch = batchTurns.flatMap { it.events }
            val continuationAfterCommit = if (retrying) triggeredTurnsRemaining
                else (triggeredTurnsRemaining - batchTurns.size).coerceAtLeast(0)
            val batchCount = batchTurns.size
            val batchStart = processedTurnsThisRun + 1
            val batchEnd = processedTurnsThisRun + batchCount
            refreshDebug(
                message = if (retrying) "正在自动补提取 $batchCount 轮原话"
                    else "正在整理第 $batchStart-$batchEnd 轮真实交流与经历",
                characterId = characterId, readableCount = readable.size,
                pendingCount = pending.size, batchCount = batchCount,
                extracting = true, lastExtractedCount = extractedThisRun,
            )

            val batchIds = batch.mapTo(mutableSetOf(), SharedTimelineEvent::id)
            val batchEvents = SharedExperienceTimeline.eventsByIds(characterId, batchIds)
            // Some rows might have been deleted between selection and lookup.
            // Do not certify a partly missing episode as fully processed.
            check(batchEvents.size == batchIds.size) { "原始事件在准备总结时改变；保留整批等待重试" }
            // The input and commit guard MUST use one identical snapshot:
            // a source may be revised between selecting turns and fetching IDs.
            val canonical = batchEvents.associateBy { it.id }
            check(batchTurns.all { turn -> turn.events.all { event ->
                canonical[event.id] == event
            } }) { "原始来源或版本在轮次选择后改变；保留整批并重试" }
            val canonicalTurns = batchTurns.map { turn ->
                turn.copy(events = turn.events.map { event ->
                    canonical.getValue(event.id)
                })
            }
            val evidenceViews = if (fitted.isEmpty()) MemoryExtractionTurnView.splitLongTurn(canonicalTurns.single())
                else sequenceOf(MemoryExtractionTurnView.build(canonicalTurns))
            val responses = mutableListOf<ParsedMemoryResponse>()
            val allPrior = mutableListOf<MemoryEntry>()
            for (evidenceView in evidenceViews) {
                if (evidenceView.visibleSources.isEmpty()) {
                    responses += ParsedMemoryResponse(hasRejectedRows = true)
                    continue
                }
                val prior = currentUnderstandingCandidates(characterId, evidenceView.text)
                try {
                    responses += requestMemoryExtraction(characterId, evidenceView, prior)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    refreshDebug("后台记忆提取暂缓，原文已保留", characterId, lastError = error.message)
                    throw error
                }
                allPrior += prior
            }
            val parsed = ParsedMemoryResponse(responses.flatMap { it.updates }, responses.any { it.hasRejectedRows })
            val added = commitExtraction(
                characterId, generation, batchEvents, parsed, allPrior.distinctBy { it.id }, continuationAfterCommit,
            )
            if (synchronized(lock) { historyGenerations[characterId] ?: 0L } != generation) return
            if (!parsed.hasRejectedRows) processedTurnsThisRun += batchTurns.size
            triggeredTurnsRemaining = continuationAfterCommit
            extractedThisRun += added
        }
    }

    private suspend fun requestMemoryExtraction(
        characterId: String,
        evidenceView: MemoryExtractionTurnView.Batch,
        prior: List<MemoryEntry>,
    ): ParsedMemoryResponse {
        val result = LuluAiServices.gateway.generate(
            characterId = characterId,
            facts = memorySelectionPerspective(characterId) +
                "\n【待提取的真实事件｜只有这里的事件ID可用于记忆来源】\n" +
                evidenceView.text + renderPriorUnderstanding(prior),
            instruction = """
                把当事人日后可能回想起的真实经历、感受及稳定事实整理成简短记忆。只返回完整 JSON 数组。
                每条 {"kind":"Fact|Emotion|Timeline","content":"人物、事情及必要语境","sourceEventIds":["eventId"]}。
                Fact 保留明确的长期事实、偏好、关系、边界与安排。临时情况按当时经历记录。主人明确要求长久记住的稳定事实用 tier=Core（包括结合语境明确的“记一下”“放在心上”），普通偏好用 Stable，阶段性安排和经历保留实际时间及条件，用 Episode；不因请求记忆而推断角色已接受责任或产生挂心。单次责任结果复查和未确认状态只保留为当次经历，不写入核心或长期事实。
                每条是可独立检索的语义单元：不同事件、不同时间、不同对象或不同稳定事实分开，保留各自人物、条件、地点、结果和原话关键词；同一事件的因果或条件不得被切断，不重复写无新信息的摘要。明确区分事件发生时间与聊天提到该事件的时间；不清楚实际时间则不要编造 occurredAt。
                用户自述的原因写作“用户认为／用户说是因为”，实际观察与本人推断单独归属。阶段性状态写出其适用时期，跟同一件事相关的原因、结果与条件一起保留。
                Emotion 写明是谁、当时的感受、已知诱因。若前因或后果在本批另有原话或工具回执，可一起引用，方便从情绪想起整件事。
                Timeline 记录有辨识细节的真实经历，包括普通日常小事（例如一起吃了什么饭、提过的具体物品/物件、尚未做完或约定稍后再继续的事情）。若某件事明显未完成或留待后续，请在 content 里明确写清“尚未完成/待续”及具体对象。寒暄、重复陪伴、睡前故事、假设和虚构演绎不提取为现实经历。已交由任务系统执行的约定无需再摘录。
                perspective 默认为 Record，按原话或回执注明主体，区分当事人陈述、实际观察与执行结果。只有角色本人实际说出或在「此刻」记录的感受才能使用 Subjective，并引用本人那条记录。
                每条复制本批 1–6 个直接支持它的 eventId，允许带原文中的 @版本号。已有理解只供查重与修订。标记了原文范围时，只摘录该段能独立确认的内容。
                可选字段仅在有依据时填写：occurredAt 是明确发生的时间（ISO 8601），strength 是重要程度 1–10，subject 优先写具体物品/地点/餐食/事件主题（如“电风扇”“那顿火锅”“某项未完的事”，尽量不要笼统填“用户”），slot 是该对象的事实槽位，sceneKey 是活动|地点|参与人|时段。
                measureKind、measureValue、measureUnit 仅保存原话明确的量值，例如 sleep_hours（小时）或 bedtime（24 小时制，23:30 为 23.5）。没有可保存的内容就返回 []。
                ${understandingUpdateInstruction()}
            """.trimIndent(),
            source = "记忆",
            title = "连续记忆提取",
            streamResponse = true,
            maxTokens = (1_200 + evidenceView.turnCount.coerceAtMost(20) * 270).coerceIn(3_200, 8_000),
            contextMode = CompanionContextMode.Isolated,
            readTimeoutMillis = MEMORY_EXTRACTION_HTTP_DEADLINE_MILLIS,
            connectionOverride = extractionConnection(),
        )
        val offered = prior.mapTo(hashSetOf(), MemoryEntry::id)
        val decoded = readExtractionResult(result, characterId, evidenceView.visibleSources)
        return decoded.copy(updates = decoded.updates.map { update ->
            update.copy(supersedes = update.supersedes?.filter(offered::contains))
        })
    }

    private fun commitExtraction(
        characterId: String,
        generation: Long,
        batch: List<SharedTimelineEvent>,
        response: ParsedMemoryResponse,
        prior: List<MemoryEntry>,
        remainingTurns: Int,
    ): Int {
        val ids = batch.mapTo(hashSetOf(), SharedTimelineEvent::id)
        var added = 0
        var committed = false
        check(SharedExperienceTimeline.commitIfEvidenceUnchanged(characterId, batch) {
            mutate { current ->
                if ((historyGenerations[characterId] ?: 0L) != generation) return@mutate current
                val integrated = integrateExtraction(current, characterId, response.updates, prior, batch)
                added = (integrated.entries.size - current.entries.size).coerceAtLeast(0)
                committed = true
                integrated.withExtractionRetry(characterId, ids, response.hasRejectedRows, extractionClock()).copy(
                    processedMessageIds = if (response.hasRejectedRows) current.processedMessageIds else
                        current.processedMessageIds + (characterId to (current.processedMessageIds[characterId].orEmpty() + ids)),
                    extractionContinuationTurns = if (remainingTurns == 0)
                        current.extractionContinuationTurns - characterId
                    else current.extractionContinuationTurns + (characterId to remainingTurns),
                )
            }
        }) { "原始上下文已改变，整批保留等待重新理解" }
        // State and source checkpoint were committed first. Usage diagnostics
        // are best-effort: a failed timestamp write must not re-buy this batch.
        if (committed && !response.hasRejectedRows) runCatching {
            prefs?.edit()?.putString("lastExtractionAt:$characterId", extractionClock().toString())?.commit()
        }
        return added
    }

    fun lastSuccessfulExtraction(characterId: String): Instant? =
        prefs?.getString("lastExtractionAt:$characterId", null)
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private data class ExtractedMemoryUpdate(val memory: MemoryEntry, val supersedes: List<String>?)

    private data class ParsedMemoryResponse(
        val updates: List<ExtractedMemoryUpdate> = emptyList(),
        val hasRejectedRows: Boolean = false,
    )

    private suspend fun currentUnderstandingCandidates(characterId: String, query: String): List<MemoryEntry> =
        withContext(Dispatchers.IO) {
            val terms = memorySearchTerms(query)
            val valid = memoriesWithLiveSources(
                snapshot(characterId).filter { it.canReviseCurrentUnderstanding() && MemoryValidityStore.isActive(it.id) },
                characterId,
            )
            val matching = withRecallProjection(characterId, valid) { index ->
                index.lexical(terms).values.flatMapTo(hashSetOf()) { it }
            }
            val ranked = valid.map { memory ->
                val score = if (matching != null && memory.id !in matching) 0
                else terms.count(MemorySearchTermCache.memoryContentTerms(memory)::contains)
                memory to score
            }.filter { (memory, score) -> memory.kind == MemoryKind.Fact || score > 0 }
                .sortedByDescending { it.second }.map { it.first }
            selectMemoryWithinBudget(ranked, characterBudget = 6_000, safetyLimit = 20)
        }

    private fun renderPriorUnderstanding(prior: List<MemoryEntry>): String = if (prior.isEmpty()) "" else
        "\n已有当前理解（不是新的原始依据）：\n" + prior.joinToString("\n") {
            "memoryId=${it.id}；kind=${it.kind}；时间=${it.occurredAt ?: it.createdAt}；" +
                "perspective=${it.perspective}；subject=${it.subject}；slot=${it.slot}；${it.content}"
        }

    private fun understandingUpdateInstruction(): String =
        "新 Fact 明确纠正或更新同一稳定事实时，在 supersedes 中填旧 Fact 的真实 memoryId。" +
            "若用户明确报告同一阶段状态后来改变，使用 Timeline，并沿用该状态的 subject 和 slot，" +
            "以 supersedes 引用旧 Timeline。旧经历仍保留，日期与缘由须如实记录。" +
            "主题相似、补充细节、另一次独立经历或过去情绪都不算替代。不确定返回空数组。" +
            "旧理解仅供比较，不能作为新经历的事实来源。"

    /**
     * Called inside the raw timeline's evidence commit. Save the L1 summaries,
     * their validity transitions, and the extraction watermark in one snapshot.
     */
    private fun integrateExtraction(
        current: MemoryStoreState,
        characterId: String,
        updates: List<ExtractedMemoryUpdate>,
        prior: List<MemoryEntry>,
        batch: List<SharedTimelineEvent>,
    ): MemoryStoreState {
        val evidence = batch.associateBy(SharedTimelineEvent::id)
        val ids = mutableMapOf<String, String>()
        val entries = mergeExtractedEntries(current, updates.map { update ->
            val memory = update.memory
            memory.copy(sourceRevisions = memory.sourceIds().associateWith { evidence.getValue(it).revision })
        }, ids)
        val reviewed = updates.filter { it.supersedes != null && it.memory.canReviseCurrentUnderstanding() }
        if (reviewed.isEmpty() || ids.isEmpty()) return current.copy(entries = entries)

        val proposed = reviewed.flatMapTo(hashSetOf()) { it.supersedes.orEmpty() }
        val updatedIds = ids.values.toSet()
        val currentById = entries.asSequence().filter { it.id in proposed || it.id in updatedIds }
            .groupBy(MemoryEntry::id)
        val older = memoriesWithLiveSources(prior.filter { it.id in proposed && currentById[it.id]?.singleOrNull() == it },
            characterId).associateBy(MemoryEntry::id)
        val observedAt = SharedExperienceTimeline.eventsByIds(characterId, older.values.flatMap { it.sourceIds() })
            .associate { it.id to it.occurredAt }
        val eligibleReplacements = memoriesWithLiveSources(
            updatedIds.mapNotNull { currentById[it]?.singleOrNull()?.takeIf { entry -> entry.characterId == characterId } },
            characterId,
        ).associateBy(MemoryEntry::id)
        val replacements = current.extractedReplacements.toMutableMap()
        val reviewedIds = current.extractionReviewedIds.toMutableSet()
        for (update in reviewed) {
            val id = ids[update.memory.id] ?: continue
            val replacement = eligibleReplacements[id] ?: continue
            reviewedIds += id
            val at = update.memory.sourceIds().maxOf { evidence.getValue(it).occurredAt }
            for (oldId in update.supersedes.orEmpty()) {
                val old = older[oldId] ?: continue
                val oldAt = old.sourceIds().mapNotNull(observedAt::get).maxOrNull()
                    ?: old.occurredAt ?: old.createdAt
                // Timeline evidence is persisted at millisecond precision; compare both clocks
                // at that precision so a same-instant correction is not rejected as older.
                if (oldId == id || !replacement.canReviseCurrentUnderstanding() ||
                    old.kind != replacement.kind || old.perspective != replacement.perspective ||
                    (old.kind == MemoryKind.Timeline && (old.subject != replacement.subject || old.slot != replacement.slot)) ||
                    old.characterId != characterId || oldAt.toEpochMilli() > at.toEpochMilli() || oldId in replacements ||
                    id in replacements || !MemoryValidityStore.isActive(oldId) || !MemoryValidityStore.isActive(id)) continue
                replacements[oldId] = id
            }
        }
        return current.copy(entries = entries, extractedReplacements = replacements, extractionReviewedIds = reviewedIds)
    }

    private fun MemoryEntry.canReviseCurrentUnderstanding(): Boolean =
        kind == MemoryKind.Fact ||
            (kind == MemoryKind.Timeline && tier == MemoryTier.Episode && subject.isNotBlank() && slot.isNotBlank())

    internal fun extractedReplacement(memoryId: String): String? = state.value.extractedReplacements[memoryId]
    internal fun extractedReplacements(): Map<String, String> = state.value.extractedReplacements
    internal fun extractionReviewed(memoryId: String): Boolean = memoryId in state.value.extractionReviewedIds

    private fun mergeExtractedEntries(current: MemoryStoreState, incoming: List<MemoryEntry>, committedIds: MutableMap<String, String>): List<MemoryEntry> {
        if (incoming.isEmpty()) return current.entries
        val entries = current.entries.toMutableList()
        incoming.forEach { extracted ->
            val entry = CoreMemoryDelivery.withoutTransientCore(extracted)
            if (entry.isOwnerDeleted(current.deletedMemoryKeys) ||
                entry.sourceIds().any { it in current.forgottenSourceIds[entry.characterId].orEmpty() }) return@forEach
            val index = entries.indexOfFirst { existing ->
                MemoryValidityStore.isActive(existing.id) &&
                    memoriesEquivalentForMaintenance(existing, entry) &&
                    memoryHasLiveSources(existing, entry.characterId)
            }
            if (index < 0) {
                entries += entry
                committedIds[entry.id] = entry.id
            } else {
                entries[index] = mergeMemory(entries[index], entry)
                committedIds[entry.id] = entries[index].id
            }
        }
        return entries
    }

    private fun extractionConnection(): ModelConnection? {
        val settings = advancedPrefs ?: return null
        val baseUrl = settings.getString("memory_extract_url", "").orEmpty().trim().trimEnd('/')
        val apiKey = settings.getString("memory_extract_key", "").orEmpty().trim()
        val model = settings.getString("memory_extract_model", "").orEmpty().trim()
        return if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) null else ModelConnection(baseUrl, apiKey, model)
    }

    fun snapshot(characterId: String): List<MemoryEntry> = state.value.entries
        .filter { entry ->
            entry.characterId == characterId &&
                entry.canRecallProactively &&
                DigitalLifeProfileStore.allowsTimestamp(characterId, entry.occurredAt ?: entry.createdAt)
        }
        .sortedWith(
            compareByDescending<MemoryEntry> { entry -> entry.pinned }
                .thenByDescending { entry -> entry.strength }
                .thenByDescending { entry -> entry.occurredAt ?: entry.createdAt },
        )

    internal fun <T> withRecallProjection(
        characterId: String, eligible: List<MemoryEntry>, block: (MemoryRecallProjection.Reader) -> T,
    ): T? = recallProjection?.read(characterId, eligible, { state.value.entries }, block)

    internal fun associatedMemories(
        characterId: String,
        memories: List<MemoryEntry>,
        seeds: List<MemoryEntry>,
        limit: Int,
        replacements: Map<String, String> = emptyMap(),
    ): List<MemoryAssociationHit> {
        if (seeds.isEmpty()) return emptyList()
        return withRecallProjection(characterId, memories) {
            MemoryAssociationPolicy.expand(memories, seeds, limit, replacements, it)
        } ?: MemoryAssociationPolicy.expand(memories, seeds, limit, replacements)
    }

    internal fun locallyRelevantMemories(
        characterId: String, memories: List<MemoryEntry>, query: String, limit: Int, now: Instant = Instant.now(),
    ): List<MemoryEntry> = withRecallProjection(characterId, memories) {
        MemoryAssociationPolicy.localRelevant(memories, query, limit, now, it)
    } ?: MemoryAssociationPolicy.localRelevant(memories, query, limit, now)

    /** Explicit editor save may intentionally restore a previously deleted wording. */
    suspend fun save(entry: MemoryEntry) {
        saveInternal(entry, allowRestore = true)
    }

    /** Programmatic writes never resurrect a memory the user explicitly deleted. */
    suspend fun upsert(entry: MemoryEntry) {
        saveInternal(entry, allowRestore = false)
    }

    /** A period projection may never reintroduce hidden or changed evidence. */
    internal fun upsertPeriod(entry: MemoryEntry): Boolean = synchronized(SharedExperienceTimeline) {
        val events = SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.eventsByIds(entry.characterId, entry.sourceIds()))
        if (events.size != entry.sourceIds().distinct().size ||
            filterRawRecall(events).size != events.size ||
            events.any { entry.sourceRevisions[it.id] != it.revision }) return@synchronized false
        saveInternal(entry, allowRestore = false)
        true
    }

    private fun saveInternal(entry: MemoryEntry, allowRestore: Boolean) {
        require(entry.characterId.isNotBlank()) { "角色不能为空" }
        require(entry.content.isNotBlank()) { "记忆内容不能为空" }
        val clean = CoreMemoryDelivery.withoutTransientCore(entry.copy(
            content = entry.content.trim(),
            source = entry.source.trim().ifBlank { "手动" },
            strength = entry.strength.coerceIn(1, 10),
        ))
        val scopedKey = clean.scopedMemoryKey()
        var savedId = clean.id
        synchronized(SharedExperienceTimeline) {
            if (!memoryHasLiveSources(clean, clean.characterId)) return
            mutate { current ->
                if (!allowRestore && (clean.isOwnerDeleted(current.deletedMemoryKeys) || clean.id in current.deletedMemoryIds[clean.characterId].orEmpty())) return@mutate current
                if (current.entries.any { it.id == clean.id && it.characterId != clean.characterId }) return@mutate current
                val index = current.entries.indexOfFirst { item -> item.id == clean.id }
                val duplicate = if (index < 0 && (clean.kind == MemoryKind.Fact || clean.isCoreMemory())) {
                    current.entries.indexOfFirst { existing ->
                        MemoryValidityStore.isActive(existing.id) && (memoriesEquivalentForMaintenance(existing, clean) ||
                            existing.source == clean.source && clean.sourceIds().isEmpty() && sameLocalMemory(existing, clean)) &&
                            memoryHasLiveSources(existing, clean.characterId)
                    }
                } else -1
                val nextEntries = when {
                    duplicate >= 0 -> current.entries.toMutableList().apply {
                        savedId = get(duplicate).id
                        set(duplicate, mergeMemory(get(duplicate), clean))
                    }
                    index >= 0 -> current.entries.toMutableList().apply { set(index, clean) }
                    else -> current.entries + clean
                }
                current.copy(
                    entries = nextEntries,
                    deletedMemoryKeys = if (allowRestore)
                        current.deletedMemoryKeys - scopedKey - clean.legacyScopedMemoryKey() - clean.localDeletedKey()
                    else current.deletedMemoryKeys,
                    deletedMemoryIds = if (allowRestore) current.deletedMemoryIds +
                        (clean.characterId to (current.deletedMemoryIds[clean.characterId].orEmpty() - clean.id)) else current.deletedMemoryIds,
                )
            }
        }
        MemoryEmbeddingIndex.removeMemory(savedId)
        refreshDebug("记忆已保存", entry.characterId)
    }

    /** Delete only the concrete entry; internal cleanup callers use this form. */
    suspend fun delete(id: String) {
        deleteOwnedMemory(id)
    }

    internal fun deleteOwnedMemory(id: String, characterId: String? = null): Boolean {
        var target: MemoryEntry? = null
        mutate { current ->
            val memory = current.entries.firstOrNull {
                it.id == id && (characterId == null || it.characterId == characterId)
            } ?: return@mutate current
            target = memory
            current.copy(
                entries = current.entries.filterNot { it.id == id },
                deletedMemoryKeys = current.deletedMemoryKeys + memory.scopedMemoryKey() + memory.localDeletedKey(),
                deletedMemoryIds = current.deletedMemoryIds +
                    (memory.characterId to (current.deletedMemoryIds[memory.characterId].orEmpty() + id)),
            )
        }
        val removed = target ?: return false
        recallProjection?.forget(removed.characterId, setOf(id))
        CoreMemoryInjectionAudit.removeMemory(removed.characterId, id)
        MemoryValidityStore.removeMemory(id)
        MemoryRecallUsageStore.removeMemory(removed.characterId, id)
        refreshDebug("记忆已删除")
        return true
    }

    /**
     * Legacy method name: deleting a memory can retire semantically equivalent
     * copies ONLY inside its owning character's life. Similar content in another
     * role belongs to that person's independent history, even if the text matches.
     */
    suspend fun deleteEverywhereEquivalent(id: String): Int {
        val target = state.value.entries.firstOrNull { entry -> entry.id == id } ?: return 0
        val targetKey = target.memoryIdentityKey()
        var removed = 0
        var removedEntries = emptyList<MemoryEntry>()
        mutate { current ->
            val victims = current.entries.filter { entry ->
                entry.characterId == target.characterId && entry.kind == target.kind &&
                    entry.perspective == target.perspective && entry.memoryIdentityKey() == targetKey
            }
            removedEntries = victims
            removed = victims.size
            current.copy(
                entries = current.entries.filterNot { entry ->
                    entry.characterId == target.characterId && entry.kind == target.kind &&
                        entry.perspective == target.perspective && entry.memoryIdentityKey() == targetKey
                },
                deletedMemoryKeys = current.deletedMemoryKeys + victims.map(MemoryEntry::scopedMemoryKey) +
                    victims.map(MemoryEntry::localDeletedKey),
                deletedMemoryIds = current.deletedMemoryIds + victims.groupBy(MemoryEntry::characterId).mapValues { (role, entries) ->
                    current.deletedMemoryIds[role].orEmpty() + entries.map { it.id }
                },
                forgottenSourceIds = current.forgottenSourceIds + victims.groupBy(MemoryEntry::characterId).mapValues { (characterId, memories) ->
                    current.forgottenSourceIds[characterId].orEmpty() + memories.flatMap { it.sourceIds() }
                },
            )
        }
        removedEntries.groupBy(MemoryEntry::characterId).forEach { (role, entries) ->
            recallProjection?.forget(role, entries.mapTo(hashSetOf(), MemoryEntry::id))
        }
        removedEntries.forEach {
            CoreMemoryInjectionAudit.removeMemory(it.characterId, it.id)
            MemoryValidityStore.removeMemory(it.id)
            MemoryRecallUsageStore.removeMemory(it.characterId, it.id)
        }
        refreshDebug(if (removed > 1) "已删除本角色 $removed 条同内容记忆" else "记忆已删除")
        return removed
    }

    /**
     * Only discard very weak, automatically extracted routine summaries. Original evidence
     * and chat history remain authoritative and searchable; never use the raw-forget path.
     * Missing/corrupt counters, manual entries, stable facts, feelings and linked tasks
     * are not proof of expendability.
     */
    internal fun pruneStaleRoutineMemories(characterId: String, now: Instant = extractionClock()): Int {
        val observed = MemoryRecallUsageStore.observationStartedAt(characterId, now) ?: return 0
        val usage = MemoryRecallUsageStore.maintenanceSnapshot(characterId) ?: return 0
        val cutoff = now.minus(java.time.Duration.ofDays(30))
        val candidates = state.value.entries.asSequence()
            .filter { it.characterId == characterId && it.isStaleRoutineSummary(cutoff, observed, usage[it.id]) }
            .filter { MemoryValidityStore.isActive(it.id) }
            .sortedBy { it.createdAt }
            .filter { memory ->
                val ids = memory.sourceIds()
                val events = SharedExperienceTimeline.eventsByIds(characterId, ids)
                events.size == ids.distinct().size && events.all { event ->
                    memory.sourceRevisions[event.id] == event.revision &&
                        event.source == "message" && event.taskId.isBlank() &&
                        event.evidenceKind == EventEvidenceKind.CharacterStatement
                } && memoryHasLiveSources(memory, characterId)
            }.take(40).toList()
        if (candidates.isEmpty()) return 0
        var removed = emptyList<MemoryEntry>()
        // Serialize with the canonical event deletion/edit path. Recheck usage and
        // the complete entry before any removal, not merely the earlier candidate ID.
        synchronized(SharedExperienceTimeline) {
            val latestUsage = MemoryRecallUsageStore.maintenanceSnapshot(characterId) ?: return 0
            val selected = candidates.filter { memory ->
                memory.isStaleRoutineSummary(cutoff, observed, latestUsage[memory.id]) &&
                    MemoryValidityStore.isActive(memory.id) && memoryHasLiveSources(memory, characterId)
            }.toSet()
            if (selected.isEmpty()) return 0
            mutate { current ->
                removed = current.entries.filter { it in selected }
                val ids = removed.mapTo(hashSetOf(), MemoryEntry::id)
                if (ids.isEmpty()) current else current.copy(
                    entries = current.entries.filterNot { it.id in ids },
                    deletedMemoryKeys = current.deletedMemoryKeys + removed.map(MemoryEntry::scopedMemoryKey),
                    deletedMemoryIds = current.deletedMemoryIds + (characterId to
                        (current.deletedMemoryIds[characterId].orEmpty() + ids)),
                )
            }
        }
        removed.forEach { memory ->
            MemoryValidityStore.removeMemory(memory.id)
            MemoryRecallUsageStore.removeMemory(characterId, memory.id)
        }
        if (removed.isNotEmpty()) refreshDebug("已清理 ${removed.size} 条长期未使用的低价值摘要，原始记录保留", characterId)
        return removed.size
    }

    /** Conservative local maintenance: merge exact and very-high-similarity duplicates only. */
    suspend fun maintain(characterId: String): Int = maintain(characterId, silent = false)

    /** One user action maintains every role's memory library, including roles not currently open. */
    suspend fun maintainAll(): Int {
        val characterIds = state.value.entries.mapTo(linkedSetOf(), MemoryEntry::characterId)
        val removed = characterIds.sumOf { characterId -> maintain(characterId, silent = true) }
        refreshDebug(
            if (removed == 0) "全部角色记忆维护完成，没有发现可安全合并的重复项"
            else "全部角色记忆维护完成，合并了 $removed 条重复记忆",
        )
        return removed
    }

    private fun maintain(characterId: String, silent: Boolean): Int {
        val removed = synchronized(SharedExperienceTimeline) {
            synchronized(lock) {
                val target = state.value.entries.filter { it.characterId == characterId && MemoryValidityStore.isActive(it.id) }
                val corrected = target.map(CoreMemoryDelivery::withoutTransientCore)
                val corrections = target.zip(corrected).filter { (old, next) -> old != next }
                    .associate { (_, next) -> next.id to next }
                if (corrections.isNotEmpty()) mutate { current ->
                    current.copy(entries = current.entries.map { corrections[it.id] ?: it })
                }
                val live = memoriesWithLiveSources(corrected.filter { it.source.startsWith("timeline-events:") }, characterId)
                val buckets = live.groupBy {
                    Triple(MemorySemanticConsolidation.scopeKey(it),
                        MemorySemanticConsolidation.localDetailKey(it.content), it.canRecallProactively)
                }
                val replacements = mutableMapOf<String, String>()
                buckets.values.forEach { matches ->
                    if (matches.size < 2) return@forEach
                    val keepers = mutableListOf<MemoryEntry>()
                    for (candidate in matches.sortedWith(MemorySemanticConsolidation.keeperOrder)) {
                        val keeper = keepers.firstOrNull { memoriesEquivalentForMaintenance(it, candidate) }
                        if (keeper == null) keepers += candidate
                        else replacements[candidate.id] = keeper.id
                    }
                }
                MemoryValidityStore.markEquivalent(replacements)
                replacements.size
            }
        }
        if (!silent) refreshDebug(
            if (removed == 0) "记忆维护完成，没有发现可安全合并的重复项" else "记忆维护完成，归档了 $removed 条重复记忆",
            characterId,
        )
        return removed
    }

    /**
     * Legacy repair only, after canonical chat backfill. Compare batched source
     * revisions under the writer monitor, one bounded group at a time. Never
     * touch source-free/editor memories or overwrite an unreadable archive.
     */
    internal suspend fun reconcileLegacyDerivedSources(): Boolean {
        if (!SharedExperienceTimeline.isInitialized()) return false
        val knownRoles = MigratedDomainStores.characters.settings.value.keys
        val byRole = synchronized(lock) {
            if (prefs == null || persistenceReadFailure != null) return false
            // Keep the prior maintenance scope. Imported/unassigned role data
            // may not yet have a canonical timeline after an older restore.
            state.value.entries.filter { it.characterId in knownRoles && it.sourceIds().isNotEmpty() }
                .groupBy(MemoryEntry::characterId)
        }
        for ((role, entries) in byRole) {
            for (batch in entries.chunked(64)) {
                // Reuse the existing backfill priority contract. Suspension is
                // solely startup migration work, not a process-lifetime timer.
                ChatGenerationActivity.activities.first { it.isEmpty() }
                kotlinx.coroutines.yield()
                synchronized(SharedExperienceTimeline) {
                    // A revoked grant hides a memory; it does not delete the
                    // underlying event. Only a missing/edited/recalled source is stale.
                    val versions = SharedExperienceTimeline.revisionsForReconciliation(
                        role, batch.flatMap(MemoryEntry::sourceIds),
                    )
                    val invalid = batch.filter { entry ->
                        entry.sourceIds().any { id ->
                            versions[id]?.let { live -> entry.sourceRevisions[id]?.let { it == live } ?: true } != true
                        }
                    }.toSet()
                    if (invalid.isEmpty()) return@synchronized
                    var removed = emptyList<MemoryEntry>()
                    mutate { current ->
                        removed = current.entries.filter { it in invalid }
                        if (removed.isEmpty()) current else current.copy(
                            entries = current.entries.filterNot { it in invalid },
                        )
                    }
                    removed.forEach { memory ->
                        MemoryValidityStore.removeMemory(memory.id)
                        CoreMemoryInjectionAudit.removeMemory(memory.characterId, memory.id)
                    }
                }
            }
        }
        return true
    }

    suspend fun deleteDerivedFromEvent(eventId: String) = invalidateDerivedFromEvent(eventId)

    /** Called synchronously under the timeline lock on edit/delete/recall. */
    fun invalidateDerivedFromEvent(eventId: String) = invalidateDerivedFromEvents(setOf(eventId))

    internal fun invalidateDerivedFromEvents(eventIds: Set<String>) {
        val affected = eventIds.filterNot(String::isBlank).toSet()
        if (affected.isEmpty()) return
        var removedEntries = emptyList<MemoryEntry>()
        mutate { current ->
            removedEntries = current.entries.filter { entry ->
                entry.memorySourceEventIds().any(affected::contains)
            }
            val removed = removedEntries.toSet()
            current.copy(
                entries = if (removed.isEmpty()) current.entries else current.entries.filterNot(removed::contains),
                processedMessageIds = current.processedMessageIds.mapValues { (_, ids) -> ids - affected },
                immediateProcessedIds = current.immediateProcessedIds.mapValues { (_, ids) -> ids - affected },
                deferredExtraction = current.deferredExtraction.mapValues { (_, retries) -> retries - affected }
                    .filterValues { it.isNotEmpty() },
            )
        }
        removedEntries.groupBy(MemoryEntry::characterId).forEach { (role, entries) ->
            recallProjection?.forget(role, entries.mapTo(hashSetOf(), MemoryEntry::id))
        }
        removedEntries.forEach {
            CoreMemoryInjectionAudit.removeMemory(it.characterId, it.id)
            MemoryValidityStore.removeMemory(it.id)
            MemoryRecallUsageStore.removeMemory(it.characterId, it.id)
        }
        if (removedEntries.isNotEmpty()) refreshDebug("已撤销由删除或撤回内容产生的派生记忆")
    }

    suspend fun togglePinned(id: String) = synchronized(SharedExperienceTimeline) {
        synchronized(lock) update@{
            val target = state.value.entries.firstOrNull { it.id == id } ?: return@update
            if (target.isCoreMemory()) {
                clearCoreStatus(target.characterId, setOf(id))
                return@update
            }
            if (CoreMemoryDelivery.isTransientReview(target.content) ||
                !MemoryValidityStore.isActive(id) || !memoryHasLiveSources(target, target.characterId)) return@update
            val existing = state.value.entries.firstOrNull {
                it.id != id && CoreMemoryDelivery.eligible(it) && MemoryValidityStore.isActive(it.id) &&
                    it.canRecallProactively == target.canRecallProactively && sameLocalMemory(it, target) && memoryHasLiveSources(it, target.characterId)
            }
            if (existing == null) {
                mutate { current -> current.copy(entries = current.entries.map {
                    if (it.id == id) it.copy(pinned = true, tier = MemoryTier.Core) else it
                }) }
            } else {
                MemoryValidityStore.markEquivalent(listOf(id), existing.id)
            }
        }
    }

    /** Archived equivalent rows keep their independent source revisions. */
    internal fun equivalentSourceIds(characterId: String, memoryId: String): List<String> {
        val byKeeper = MemoryValidityStore.equivalenceSnapshot().entries.groupBy({ it.value }, { it.key })
        val archived = mutableSetOf<String>()
        val pending = ArrayDeque(byKeeper[memoryId].orEmpty())
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id != memoryId && archived.add(id)) pending.addAll(byKeeper[id].orEmpty())
        }
        if (archived.isEmpty()) return emptyList()
        val records = state.value.entries.filter { it.characterId == characterId && it.id in archived }
        return memoriesWithLiveSources(records, characterId).flatMap(MemoryEntry::sourceIds).distinct()
    }

    /** Idempotent cancellation never promotes a row concurrently demoted elsewhere. */
    internal fun clearCoreStatus(characterId: String, ids: Set<String>): Int {
        var changed = 0
        mutate { current ->
            val entries = current.entries.map { entry ->
                if (entry.characterId != characterId || entry.id !in ids || !entry.isCoreMemory()) entry
                else {
                    changed++
                    entry.copy(pinned = false, tier = if (entry.kind == MemoryKind.Fact &&
                        !CoreMemoryDelivery.isTransientReview(entry.content)) MemoryTier.Stable else MemoryTier.Episode)
                }
            }
            if (changed == 0) current else current.copy(entries = entries)
        }
        return changed
    }

    suspend fun toggleRecall(id: String) {
        mutate { current ->
            current.copy(
                entries = current.entries.map { entry ->
                    if (entry.id == id) entry.copy(canRecallProactively = !entry.canRecallProactively) else entry
                },
            )
        }
    }

    suspend fun replaceAll(entries: List<MemoryEntry>) {
        mutate { current -> current.copy(entries = entries) }
    }

    fun allowsRawRecall(event: SharedTimelineEvent): Boolean {
        // Old, already archived phone-navigation traces must not slip back
        // into the character's model through semantic recall after their
        // event producer and perception route were retired.
        if (event.source == "owner-phone-inspection" ||
            SharedGameOutcome.reserved(event) && !SharedGameOutcome.valid(event)) return false
        val current = state.value
        if (event.id in current.forgottenSourceIds[event.characterId].orEmpty()) return false
        return current.entries.none { memory ->
            memory.characterId == event.characterId && event.id in memory.sourceIds() &&
                (!memory.canRecallProactively || !MemoryValidityStore.isValidRawSource(memory.id))
        }
    }

    /** Compute source visibility once for a historical range. */
    internal fun filterRawRecall(events: List<SharedTimelineEvent>): List<SharedTimelineEvent> {
        if (events.isEmpty()) return emptyList()
        val current = state.value
        val roles = events.mapTo(hashSetOf()) { it.characterId }
        val blocked = current.entries.asSequence()
            .filter { it.characterId in roles && (!it.canRecallProactively || !MemoryValidityStore.isValidRawSource(it.id)) }
            .groupBy { it.characterId }.mapValues { (_, memories) ->
                memories.flatMapTo(hashSetOf()) { it.sourceIds() }
            }
        return events.filter { event -> event.source != "owner-phone-inspection" &&
            (!SharedGameOutcome.reserved(event) || SharedGameOutcome.valid(event)) &&
            event.id !in current.forgottenSourceIds[event.characterId].orEmpty() &&
            event.id !in blocked[event.characterId].orEmpty() }
    }

    fun shouldFlushPendingTail(characterId: String, now: Instant = Instant.now()): Boolean {
        val policy = state.value.resolvedPolicy(characterId)
        val readable = extractableTurns(characterId, policy, flushTail = false)
        val processed = state.value.processedMessageIds[characterId].orEmpty()
        val retries = state.value.deferredExtraction[characterId].orEmpty()
        if (retries.isNotEmpty()) {
            val due = retries.filterValues { !it.retryAt.isAfter(now) }.keys
            if (readable.any { turn -> turn.events.any { it.id in due && it.id !in processed } }) return true
            val immediate = state.value.immediateProcessedIds[characterId].orEmpty()
            if (SharedExperienceTimeline.eventsByIds(characterId, due).any {
                    it.id !in processed && it.id !in immediate && it.isUserMemoryStatement() &&
                        requestsImmediateMemory(it.content)
                }) return true
        }
        val fresh = readable.filter { turn ->
            turn.events.any { it.id !in processed } && turn.events.none { it.id in retries }
        }
        return fresh.size >= policy.readableThreshold &&
            shouldFlushPendingMemoryTail(fresh.flatMap { it.events }, processed, now)
    }

    internal fun deferredExtractionTurnCount(characterId: String): Int {
        val retries = state.value.deferredExtraction[characterId].orEmpty()
        if (retries.isEmpty()) return 0
        return extractableTurns(characterId).count { turn ->
            turn.events.any { it.id in retries }
        }
    }

    /** Single timeline scan for management diagnostics (backlog + deferred retries). */
    internal fun extractionQueueCounts(characterId: String): Pair<Int, Int> {
        val processed = state.value.processedMessageIds[characterId].orEmpty()
        val retries = state.value.deferredExtraction[characterId].orEmpty()
        var pending = 0
        var deferred = 0
        extractableTurns(characterId).forEach { turn ->
            if (turn.events.any { it.id !in processed }) pending++
            if (retries.isNotEmpty() && turn.events.any { it.id in retries }) deferred++
        }
        return pending to deferred
    }

    fun hasUnprocessedEvents(characterId: String): Boolean {
        // Use the SAME semantic projection as the 20-turn reader and
        // 15+5 extraction queue. Diagnostics like online-awareness remain in
        // the raw ledger, but cannot keep memory "dirty" forever by themselves.
        val processed = state.value.processedMessageIds[characterId].orEmpty()
        return semanticTimelineTurns(characterId).any { turn ->
            turn.events.any { it.id !in processed }
        }
    }

    /** Pending is measured in complete semantic turns; the API still returns
     * genuine source rows so old debug, source and deletion callers stay safe. */
    fun pendingMessageCount(characterId: String): Int {
        val processed = state.value.processedMessageIds[characterId].orEmpty()
        return extractableTurns(characterId).count { turn ->
            turn.events.any { it.id !in processed }
        }
    }

    fun pendingTimelineEvents(characterId: String): List<SharedTimelineEvent> {
        val processed = state.value.processedMessageIds[characterId].orEmpty()
        return extractableTurns(characterId).flatMap { turn ->
            turn.events.filterNot { it.id in processed }
        }
    }

    /**
     * Select complete semantic turns, NOT the last N raw action/perception
     * receipts. A long co-op game or phone navigation can contain hundreds of
     * immutable facts but must not evict the owner's last real exchange.
     */
    internal fun contextTimelineTurns(characterId: String): List<RecentSemanticTimeline.Turn> =
        semanticTimelineTurns(characterId)
            .takeLast(state.value.resolvedPolicy(characterId).rawContextMessageCount)

    /** Exactly the same grouping for the reader, extraction queue and recap.
     * Never reinterpret already saved message IDs or raw tool receipts. */
    private fun semanticTimelineTurns(
        characterId: String,
        eligible: List<SharedTimelineEvent> = memoryEligibleTimelineEvents(characterId),
    ): List<RecentSemanticTimeline.Turn> {
        val batchesByConversation = mutableMapOf<String, Map<String, String?>>()
        return RecentSemanticTimeline.select(eligible, Int.MAX_VALUE) { event ->
            if (event.source != "message" || event.sessionId.isBlank()) null
            else batchesByConversation.getOrPut(event.sessionId) {
                // Index the current immutable chat snapshot once per room. A
                // per-event lookup would scan the entire conversation again.
                buildMap {
                    for (message in MigratedDomainStores.chat.recordedMessages(event.sessionId)) {
                        if (!containsKey(message.id)) put(message.id, message.replyBatchId)
                    }
                }
            }[event.id.substringBefore(":group:")]
        }
    }

    private fun extractableTurns(
        characterId: String,
        policy: MemoryPolicy = state.value.resolvedPolicy(characterId),
        flushTail: Boolean = false,
    ): List<RecentSemanticTimeline.Turn> {
        val all = semanticTimelineTurns(characterId)
        return if (flushTail) all else
            all.dropLast(policy.excludedRecentMessages.coerceAtLeast(0))
    }

    /** Legacy event API still returns real original IDs, never synthetic rows. */
    fun contextTimelineEvents(characterId: String): List<SharedTimelineEvent> =
        contextTimelineTurns(characterId).flatMap { it.events }


    private fun memoryEligibleTimelineEvents(characterId: String): List<SharedTimelineEvent> =
        SharedExperienceTimeline.withoutRecalledGroupSpeech(SharedExperienceTimeline.all(characterId))
            .filterNot { event ->
                (event.channel == "私聊" && event.speaker == "系统") ||
                    event.source == "owner-phone-inspection"
            }

 
    private fun readExtractionResult(
        result: Result<com.jiacimu.lulu.ai.ModelReply>,
        characterId: String,
        sources: List<SharedTimelineEvent>,
    ): ParsedMemoryResponse {
        val reply = result.getOrElse { error ->
            if (error is IllegalStateException && error.message == "模型没有返回可读取的内容")
                return ParsedMemoryResponse(hasRejectedRows = true)
            throw error
        }
        val parsed = parseMemoryResponse(reply.text, characterId, sources)
        return if (reply.finishReason in setOf("length", "max_tokens"))
            parsed.copy(hasRejectedRows = true) else parsed
    }

    private fun parseMemoryResponse(
        raw: String,
        characterId: String,
        evidenceSnapshot: List<SharedTimelineEvent>,
    ): ParsedMemoryResponse {
        val array = runCatching { decodeMemoryResponseArray(raw) }.getOrElse {
            return ParsedMemoryResponse(hasRejectedRows = true)
        }
        val exactIds = evidenceSnapshot.associateBy { it.id }
        val versionedIds = evidenceSnapshot.associateBy { "${it.id}@${it.revision}" }
        var rejected = false
        val updates = buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val kind = when (item.optString("kind").trim().lowercase()) {
                    "fact" -> MemoryKind.Fact
                    "emotion" -> MemoryKind.Emotion
                    "timeline" -> MemoryKind.Timeline
                    else -> null
                }
                val content = item.optString("content").trim()
                val sourceArray = item.optJSONArray("sourceEventIds")
                val sources = sourceArray?.let { ids ->
                    (0 until ids.length()).map { position ->
                        val ref = (ids.opt(position) as? String)?.trim()
                        exactIds[ref] ?: versionedIds[ref]
                    }.distinct()
                }.orEmpty()
                if (kind == null || content.isBlank() || sources.size !in 1..6 || sources.any { it == null }) {
                    rejected = true
                    continue
                }
                val evidence = sources.filterNotNull()
                val sourceIds = evidence.map { it.id }
                val perspective = when (item.optString("perspective").trim().lowercase()) {
                    "subjective" -> MemoryPerspective.Subjective
                    else -> MemoryPerspective.Record // Legacy model output remains compatible.
                }
                // The timeline owner may merely be a group-chat witness. A different
                // speaker's words cannot become this character's own remembered feeling.
                if (perspective == MemoryPerspective.Subjective &&
                    evidence.none(SharedTimelineEvent::isOwnSubjectiveMemorySource)) continue
                val ownFeelingAt = if (kind == MemoryKind.Emotion && perspective == MemoryPerspective.Subjective)
                    evidence.firstOrNull { it.isOwnSubjectiveMemorySource() }?.occurredAt else null
                val observedAt = evidence.maxOf { it.occurredAt }
                val occurredAt = ownFeelingAt ?: item.optString("occurredAt").trim().takeIf(String::isNotBlank)
                    ?.let { value -> runCatching { Instant.parse(value) }.getOrNull() }
                    ?.takeUnless { it.isAfter(observedAt) }
                    ?: evidence.minOf { it.occurredAt }
                val attributedContent = if (evidence.isNotEmpty() && evidence.all {
                    it.evidenceLabel.startsWith("主观表达") || it.evidenceLabel.startsWith("对话记录")
                }) "[表达记录的摘要，非独立执行事实] $content" else content
                add(ExtractedMemoryUpdate(
                    MemoryEntry(
                        id = UUID.randomUUID().toString(),
                        characterId = characterId,
                        content = attributedContent,
                        kind = kind,
                        source = "timeline-events:${sourceIds.joinToString("|")}",
                        occurredAt = occurredAt,
                        createdAt = Instant.now(),
                        strength = item.optInt("strength", 5).coerceIn(1, 10),
                        pinned = false,
                        canRecallProactively = true,
                        tier = parseMemoryTier(item.optString("tier"), kind),
                        subject = item.optString("subject").trim().take(100),
                        slot = item.optString("slot").trim().take(100),
                        sceneKey = item.optString("sceneKey").trim().take(100),
                        measureKind = item.optString("measureKind").trim().take(60),
                        measureValue = if (item.has("measureValue") && !item.isNull("measureValue")) {
                            item.optDouble("measureValue")
                        } else null,
                        measureUnit = item.optString("measureUnit").trim().take(20),
                        perspective = perspective,
                    ),
                    item.optJSONArray("supersedes")?.let { ids ->
                        (0 until ids.length()).map { ids.optString(it) }.filter(String::isNotBlank).distinct()
                    },
                ))
            }
        }
        return ParsedMemoryResponse(updates, rejected)
    }

    private fun mutate(transform: (MemoryStoreState) -> MemoryStoreState) {
        synchronized(lock) {
            check(persistenceReadFailure == null) { "记忆存档读取失败，已禁止覆盖原记录" }
            val previous = state.value
            var next = transform(previous)
            if (next.entries !== previous.entries &&
                (next.extractedReplacements.isNotEmpty() || next.extractionReviewedIds.isNotEmpty())) {
                val retained = next.entries.mapTo(hashSetOf(), MemoryEntry::id)
                next = next.copy(
                    // Removing a correction keeps the older account historical.
                    extractedReplacements = next.extractedReplacements.filterKeys(retained::contains),
                    extractionReviewedIds = next.extractionReviewedIds.intersect(retained),
                )
            }
            // Maintenance and empty extraction frequently return the same state.
            // Do not allocate a second full archive for a no-op.
            if (next === previous || next == previous) return
            prefs?.let { storage ->
                MemorySnapshotStorage.write(
                    checkNotNull(appContext), storage,
                    encode(next.copy(entries = emptyList())),
                    next.entries.asSequence().map(::encodeEntry),
                )
            }
            state.value = next
            if (next.extractedReplacements != previous.extractedReplacements) MemoryValidityStore.extractionChanged()
        }
    }

    fun refreshInspection(characterId: String) {
        val current = debugFlow.value
        refreshDebug(
            message = current.message.substringBefore(INSPECTION_MARKER).trimEnd(),
            characterId = characterId,
            readableCount = current.readableCount,
            pendingCount = current.pendingCount,
            batchCount = current.batchCount,
            extracting = current.extracting,
            lastError = current.lastError,
            lastExtractedCount = current.lastExtractedCount,
        )
    }

    private fun refreshDebug(
        message: String,
        characterId: String = debugFlow.value.characterId,
        readableCount: Int = debugFlow.value.readableCount,
        pendingCount: Int = debugFlow.value.pendingCount,
        batchCount: Int = debugFlow.value.batchCount,
        extracting: Boolean = false,
        lastError: String? = null,
        lastExtractedCount: Int = debugFlow.value.lastExtractedCount,
    ) {
        val baseMessage = message.substringBefore(INSPECTION_MARKER).trimEnd()
        val inspection = inspectionText(characterId)
        debugFlow.value = MemoryDebugState(
            characterId = characterId,
            message = if (inspection.isBlank()) baseMessage else "$baseMessage$INSPECTION_MARKER\n$inspection",
            readableCount = readableCount,
            pendingCount = pendingCount,
            batchCount = batchCount,
            extracting = extracting,
            lastError = lastError,
            lastExtractedCount = lastExtractedCount,
            updatedAt = Instant.now(),
        )
    }

    private fun inspectionText(characterId: String): String {
        val entriesById = state.value.entries.associateBy(MemoryEntry::id)
        val supersessions = MemoryValidityStore.supersessionSnapshot()
            .mapNotNull { (oldId, newId) ->
                val old = entriesById[oldId] ?: return@mapNotNull null
                if (old.characterId != characterId) return@mapNotNull null
                val replacement = entriesById[newId]
                "- ${old.content.take(160)} → ${replacement?.content?.take(160) ?: "memoryId=$newId"}"
            }
            .takeLast(8)
        val jobs = MemoryExtractionJobStore.pending().filter { it.characterId == characterId }
        return buildString {
            appendLine("最近自动整理/状态：${debugFlow.value.lastExtractedCount} 条新增；待处理 ${debugFlow.value.pendingCount} 条。")
            if (supersessions.isEmpty()) appendLine("事实替代：暂无已确认的旧→新关系。")
            else {
                appendLine("事实替代：")
                supersessions.forEach(::appendLine)
            }
            appendLine(MemoryInspectionStore.render(characterId))
            if (jobs.isEmpty()) append("失败/重试作业：无。")
            else {
                appendLine("失败/重试作业：${jobs.size} 个")
                jobs.take(10).forEach { job ->
                    append("- ${job.id}；attempts=${job.attempts}")
                    if (job.lastError.isNotBlank()) append("；${job.lastError.take(180)}")
                    appendLine()
                }
            }
        }.trim()
    }

    private fun encode(value: MemoryStoreState): JSONObject = JSONObject()
        .put("entries", JSONArray().apply { value.entries.forEach { entry -> put(encodeEntry(entry)) } })
        .put(
            "policies",
            JSONObject().apply {
                value.policies.forEach { (characterId, policy) ->
                    put(
                        characterId,
                        encodePolicy(policy),
                    )
                }
            },
        )
        .put("globalPolicy", value.globalPolicy?.let(::encodePolicy) ?: JSONObject.NULL)
        .put("personalPolicies", JSONObject().apply {
            value.personalPolicies.forEach { (id, policy) -> put(id, encodePolicy(policy)) }
        })
        .put("extractionContinuationTurns", JSONObject().apply {
            value.extractionContinuationTurns.forEach { (id, remaining) ->
                if (remaining > 0) put(id, remaining)
            }
        })
        .put("deferredExtraction", JSONObject().apply {
            value.deferredExtraction.forEach { (characterId, retries) ->
                put(characterId, JSONObject().apply {
                    retries.forEach { (id, retry) ->
                        put(id, JSONObject().put("failures", retry.failures).put("retryAt", retry.retryAt.toString()))
                    }
                })
            }
        })
        .put(
            "processedMessageIds",
            JSONObject().apply {
                value.processedMessageIds.forEach { (characterId, ids) -> put(characterId, JSONArray(ids.toList())) }
            },
        )
        .put("forgottenSourceIds", JSONObject().apply {
            value.forgottenSourceIds.forEach { (characterId, ids) -> put(characterId, JSONArray(ids.toList())) }
        })
        .put("immediateProcessedIds", JSONObject().apply {
            value.immediateProcessedIds.forEach { (characterId, ids) -> put(characterId, JSONArray(ids.toList())) }
        })
        .put("extractedReplacements", JSONObject(value.extractedReplacements))
        .put("extractionReviewedIds", JSONArray(value.extractionReviewedIds.toList()))
        .put("deletedMemoryKeys", JSONArray(value.deletedMemoryKeys.toList()))
        .put("deletedMemoryIds", JSONObject().apply {
            value.deletedMemoryIds.forEach { (role, ids) -> put(role, JSONArray(ids.toList())) }
        })

    private fun decode(root: JSONObject, entries: List<MemoryEntry>): MemoryStoreState {
        return run {
            val policiesObject = root.optJSONObject("policies") ?: JSONObject()
            val policies = buildMap {
                val keys = policiesObject.keys()
                while (keys.hasNext()) {
                    val characterId = keys.next()
                    val item = policiesObject.optJSONObject(characterId) ?: continue
                    put(
                        characterId,
                        decodePolicy(item),
                    )
                }
            }
            val personalObject = root.optJSONObject("personalPolicies") ?: JSONObject()
            val personalPolicies = buildMap {
                val keys = personalObject.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    personalObject.optJSONObject(id)?.let { put(id, decodePolicy(it)) }
                }
            }
            val globalPolicy = root.optJSONObject("globalPolicy")?.let(::decodePolicy)
                ?: policies.values.maxByOrNull { policy -> policy.rawContextMessageCount }
            val processedObject = root.optJSONObject("processedMessageIds") ?: JSONObject()
            val processed = buildMap {
                val keys = processedObject.keys()
                while (keys.hasNext()) {
                    val characterId = keys.next()
                    val ids = processedObject.optJSONArray(characterId) ?: JSONArray()
                    put(
                        characterId,
                        buildSet {
                            for (index in 0 until ids.length()) ids.optString(index).takeIf(String::isNotBlank)?.let(::add)
                        },
                    )
                }
            }
            val immediateObject = root.optJSONObject("immediateProcessedIds") ?: JSONObject()
            val immediateProcessed = buildMap<String, Set<String>> {
                immediateObject.keys().forEach { id ->
                    val array = immediateObject.optJSONArray(id) ?: JSONArray()
                    put(id, (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank).toSet())
                }
            }
            val forgottenObject = root.optJSONObject("forgottenSourceIds") ?: JSONObject()
            val forgotten = buildMap<String, Set<String>> {
                forgottenObject.keys().forEach { id ->
                    val array = forgottenObject.optJSONArray(id) ?: JSONArray()
                    put(id, (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank).toSet())
                }
            }
            val deleted = buildSet {
                val array = root.optJSONArray("deletedMemoryKeys") ?: JSONArray()
                for (index in 0 until array.length()) array.optString(index).takeIf(String::isNotBlank)?.let(::add)
            }
            MemoryStoreState(
                entries = entries,
                policies = policies,
                globalPolicy = globalPolicy,
                personalPolicies = personalPolicies,
                extractionContinuationTurns = root.optJSONObject("extractionContinuationTurns")
                    ?.let { saved -> saved.keys().asSequence()
                        .associateWith { key -> saved.optInt(key, 0) }
                        .filterValues { it > 0 }
                    }.orEmpty(),
                deferredExtraction = root.optJSONObject("deferredExtraction")?.let { roles ->
                    roles.keys().asSequence().associateWith { role ->
                        val rows = roles.optJSONObject(role) ?: JSONObject()
                        buildMap {
                            rows.keys().forEach { id ->
                                val row = rows.optJSONObject(id) ?: return@forEach
                                val retryAt = runCatching { Instant.parse(row.optString("retryAt")) }.getOrNull()
                                    ?: return@forEach
                                put(id, DeferredMemoryExtraction(row.optInt("failures", 1).coerceIn(1, 5), retryAt))
                            }
                        }
                    }
                }.orEmpty(),
                processedMessageIds = processed,
                immediateProcessedIds = immediateProcessed,
                forgottenSourceIds = forgotten,
                deletedMemoryKeys = deleted,
                extractedReplacements = root.optJSONObject("extractedReplacements")?.let { rows ->
                    rows.keys().asSequence().filter(String::isNotBlank)
                        .associateWith { rows.optString(it) }.filter { (old, new) -> new.isNotBlank() && old != new }
                }.orEmpty(),
                extractionReviewedIds = root.optJSONArray("extractionReviewedIds")?.let { ids ->
                    (0 until ids.length()).map { ids.optString(it) }.filter(String::isNotBlank).toSet()
                }.orEmpty(),
                deletedMemoryIds = root.optJSONObject("deletedMemoryIds")?.let { roles ->
                    roles.keys().asSequence().associateWith { role ->
                        val ids = roles.optJSONArray(role) ?: JSONArray()
                        (0 until ids.length()).map { ids.optString(it) }.filter(String::isNotBlank).toSet()
                    }
                }.orEmpty(),
            )
        }
    }

    private fun encodePolicy(policy: MemoryPolicy): JSONObject = JSONObject()
        .put("excludedRecentMessages", policy.excludedRecentMessages)
        .put("readableThreshold", policy.readableThreshold)
        .put("autoSummarize", policy.autoSummarize)
        .put("semanticTurnPolicyVersion", 1)

    /** Old numbers counted raw events, so silently reusing them after the
     * semantic-turn migration would preserve a 25/20 configuration with a
     * completely different meaning. One-time migration uses the owner's
     * requested 5 protected + 15 extraction turns. Explicit future custom
     * settings are versioned and remain unchanged on app restart/import. */
    private fun decodePolicy(item: JSONObject): MemoryPolicy {
        val semantic = item.optInt("semanticTurnPolicyVersion", 0) >= 1
        return MemoryPolicy(
            excludedRecentMessages = if (semantic) item.optInt("excludedRecentMessages", 5)
                .coerceAtLeast(0) else 5,
            readableThreshold = if (semantic) item.optInt("readableThreshold", 15)
                .coerceAtLeast(1) else 15,
            autoSummarize = item.optBoolean("autoSummarize", true),
        )
    }

    private fun encodeEntry(entry: MemoryEntry): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("characterId", entry.characterId)
        .put("content", entry.content)
        .put("kind", entry.kind.name)
        .put("source", entry.source)
        .put("occurredAt", entry.occurredAt?.toString() ?: JSONObject.NULL)
        .put("createdAt", entry.createdAt.toString())
        .put("strength", entry.strength)
        .put("pinned", entry.pinned)
        .put("canRecallProactively", entry.canRecallProactively)
        .put("tier", entry.tier.name)
        .put("subject", entry.subject)
        .put("slot", entry.slot)
        .put("sceneKey", entry.sceneKey)
        .put("measureKind", entry.measureKind)
        .put("measureValue", entry.measureValue ?: JSONObject.NULL)
        .put("measureUnit", entry.measureUnit)
        .put("sourceRevisions", JSONObject(entry.sourceRevisions))
        .put("perspective", entry.perspective.name)

    private fun decodeEntry(item: JSONObject): MemoryEntry = MemoryEntry(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        characterId = item.optString("characterId").ifBlank { "lulu" },
        content = item.optString("content"),
        kind = runCatching { MemoryKind.valueOf(item.optString("kind")) }.getOrDefault(MemoryKind.Fact),
        source = item.optString("source").ifBlank { "未知" },
        occurredAt = item.nullableString("occurredAt")?.let { value -> runCatching { Instant.parse(value) }.getOrNull() },
        createdAt = item.optString("createdAt").let { value -> runCatching { Instant.parse(value) }.getOrDefault(Instant.now()) },
        strength = item.optInt("strength", 5).coerceIn(1, 10),
        pinned = item.optBoolean("pinned"),
        canRecallProactively = item.optBoolean("canRecallProactively", true),
        tier = parseMemoryTier(item.optString("tier"), runCatching { MemoryKind.valueOf(item.optString("kind")) }.getOrDefault(MemoryKind.Fact)),
        subject = item.optString("subject"),
        slot = item.optString("slot"),
        sceneKey = item.optString("sceneKey"),
        measureKind = item.optString("measureKind"),
        measureValue = if (item.has("measureValue") && !item.isNull("measureValue")) item.optDouble("measureValue") else null,
        measureUnit = item.optString("measureUnit"),
        perspective = runCatching { MemoryPerspective.valueOf(item.optString("perspective")) }
            .getOrDefault(MemoryPerspective.Record),
        sourceRevisions = item.optJSONObject("sourceRevisions")?.let { revisions ->
            revisions.keys().asSequence().associateWith { revisions.optLong(it) }
        }.orEmpty(),
    )

    private companion object {
        const val PREFS_NAME = "lulu_memory_store"
        const val INSPECTION_MARKER = "\n\n【记忆检查】"
    }
}


/**
 * The preference file keeps the migration marker and extraction timestamps;
 * memory snapshots are streamed into a private, atomically replaced file.
 * A marker is committed only after the complete new file is durable. Old
 * backups without a marker continue to read the legacy preference value.
 */
internal object MemorySnapshotStorage {
    const val PREFS_NAME = "lulu_memory_store"
    const val LEGACY_KEY = "state_v1"
    const val FILE_KEY = "state_file_v2"
    private const val FILE_NAME = "memory-state-v2.json"
    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun read(
        context: Context,
        prefs: android.content.SharedPreferences,
        onEntry: (JSONObject) -> Unit,
    ): JSONObject {
        val metadata = JSONObject()
        val source = if (prefs.getBoolean(FILE_KEY, false)) {
            file(context).bufferedReader(Charsets.UTF_8)
        } else {
            val raw = prefs.getString(LEGACY_KEY, null)
            if (raw.isNullOrBlank()) return metadata
            raw.reader()
        }
        JsonReader(source).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (name == "entries") {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                    } else {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            val item = readValue(reader)
                            if (item is JSONObject) onEntry(item)
                        }
                        reader.endArray()
                    }
                } else {
                    metadata.put(name, readValue(reader))
                }
            }
            reader.endObject()
            check(reader.peek() == JsonToken.END_DOCUMENT) { "记忆存档存在未读取数据" }
        }
        return metadata
    }

    // Only the explicit legacy import/JSON export paths need a materialized root.
    fun readRoot(context: Context, prefs: android.content.SharedPreferences): JSONObject {
        val entries = JSONArray()
        return read(context, prefs) { entries.put(it) }.put("entries", entries)
    }

    fun legacyExport(context: Context, prefs: android.content.SharedPreferences): String? =
        if (prefs.getBoolean(FILE_KEY, false)) file(context).readText(Charsets.UTF_8)
        else prefs.getString(LEGACY_KEY, null)

    fun writeRoot(context: Context, prefs: android.content.SharedPreferences, root: JSONObject) {
        val entries = root.optJSONArray("entries") ?: JSONArray()
        write(context, prefs, root, (0 until entries.length()).asSequence().mapNotNull { entries.optJSONObject(it) })
    }

    @Synchronized
    fun write(
        context: Context,
        prefs: android.content.SharedPreferences,
        metadata: JSONObject,
        entries: Sequence<JSONObject>,
    ) {
        val target = file(context)
        val temp = File.createTempFile("memory-state-", ".tmp", target.parentFile)
        try {
            FileOutputStream(temp).use { output ->
                val writer = JsonWriter(output.writer(Charsets.UTF_8).buffered())
                writer.beginObject()
                writer.name("entries").beginArray()
                entries.forEach { writeValue(writer, it) }
                writer.endArray()
                metadata.keys().forEach { key ->
                    if (key != "entries") {
                        writer.name(key)
                        writeValue(writer, metadata.get(key))
                    }
                }
                writer.endObject()
                writer.flush()
                output.fd.sync()
            }
            // The old archive stays readable if serialization or the disk fails.
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (!prefs.getBoolean(FILE_KEY, false) || prefs.contains(LEGACY_KEY)) {
                check(prefs.edit().putBoolean(FILE_KEY, true).remove(LEGACY_KEY).commit()) {
                    "记忆存档迁移标记保存失败，保留批次等待重试"
                }
            }
        } finally {
            temp.delete()
        }
    }

    private fun writeValue(writer: JsonWriter, value: Any?) {
        when {
            value == null || value === JSONObject.NULL -> writer.nullValue()
            value is JSONObject -> {
                writer.beginObject()
                value.keys().forEach { key ->
                    writer.name(key)
                    writeValue(writer, value.get(key))
                }
                writer.endObject()
            }
            value is JSONArray -> {
                writer.beginArray()
                for (i in 0 until value.length()) writeValue(writer, value.get(i))
                writer.endArray()
            }
            value is Boolean -> writer.value(value)
            value is Number -> writer.value(value)
            value is String -> writer.value(value)
            else -> error("Unsupported memory JSON value")
        }
    }

    private fun readValue(reader: JsonReader): Any = when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) put(reader.nextName(), readValue(reader))
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray()
            while (reader.hasNext()) put(readValue(reader))
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString()
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NUMBER -> reader.nextString().let { number ->
            number.toLongOrNull() ?: number.toDouble()
        }
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("Invalid memory JSON token: ${reader.peek()}")
    }
}

data class MemoryDebugState(
    val characterId: String = "lulu",
    val message: String = "尚未执行整理",
    val readableCount: Int = 0,
    val pendingCount: Int = 0,
    val batchCount: Int = 0,
    val extracting: Boolean = false,
    val lastError: String? = null,
    val lastExtractedCount: Int = 0,
    val updatedAt: Instant = Instant.now(),
)

private data class MemoryStoreState(
    val entries: List<MemoryEntry> = emptyList(),
    val policies: Map<String, MemoryPolicy> = emptyMap(),
    val globalPolicy: MemoryPolicy? = null,
    val personalPolicies: Map<String, MemoryPolicy> = emptyMap(),
    val processedMessageIds: Map<String, Set<String>> = emptyMap(),
    val extractionContinuationTurns: Map<String, Int> = emptyMap(),
    val deferredExtraction: Map<String, Map<String, DeferredMemoryExtraction>> = emptyMap(),
    val immediateProcessedIds: Map<String, Set<String>> = emptyMap(),
    val forgottenSourceIds: Map<String, Set<String>> = emptyMap(),
    val deletedMemoryKeys: Set<String> = emptySet(),
    val deletedMemoryIds: Map<String, Set<String>> = emptyMap(),
    val extractedReplacements: Map<String, String> = emptyMap(),
    val extractionReviewedIds: Set<String> = emptySet(),
)

// At or below the transport's short-request threshold, this is a total
// HTTP deadline, not an idle SSE read timeout renewed by each event.
internal const val MEMORY_EXTRACTION_HTTP_DEADLINE_MILLIS = 120_000

private data class DeferredMemoryExtraction(val failures: Int, val retryAt: Instant)

private fun MemoryStoreState.withExtractionRetry(
    characterId: String,
    sourceIds: Set<String>,
    deferred: Boolean,
    now: Instant,
): MemoryStoreState {
    val previous = deferredExtraction[characterId].orEmpty()
    val next = if (!deferred) previous - sourceIds else {
        val failures = ((sourceIds.mapNotNull(previous::get).maxOfOrNull { it.failures } ?: 0) + 1).coerceAtMost(5)
        val delay = when (failures) {
            1 -> 15L
            2 -> 60L
            3 -> 240L
            4 -> 720L
            else -> 1440L
        }
        previous + sourceIds.associateWith { DeferredMemoryExtraction(failures, now.plusSeconds(delay * 60)) }
    }
    return copy(deferredExtraction = if (next.isEmpty()) deferredExtraction - characterId
        else deferredExtraction + (characterId to next))
}

private fun Int?.orEmptyCount(): Int = (this ?: 0).coerceAtLeast(0)

private fun MemoryStoreState.resolvedPolicy(characterId: String): MemoryPolicy =
    personalPolicies[characterId] ?: globalPolicy ?: policies[characterId] ?: MemoryPolicy()

private val memoryIdentityPrefixPattern = Regex("^(用户明确表达过边界|用户纠正过一件事|用户明确表达过偏好)[：:]?")
private val memoryIdentityNoisePattern = Regex("[\\p{P}\\p{S}\\s]+")

private fun MemoryEntry.legacyScopedMemoryKey(): String = characterId + ":" + memoryIdentityKey()
private fun MemoryEntry.scopedMemoryKey(): String =
    characterId + ":" + kind.name + ":" + perspective.name + ":" + memoryIdentityKey()

private fun MemoryEntry.localDeletedKey(): String =
    "local:$characterId:${kind.name}:${perspective.name}:${MemorySemanticConsolidation.localDetailKey(content)}"

/** Existing users' old unscoped tombstones remain effective after this migration. */
private fun MemoryEntry.isOwnerDeleted(deletedKeys: Set<String>): Boolean =
    scopedMemoryKey() in deletedKeys || legacyScopedMemoryKey() in deletedKeys || localDeletedKey() in deletedKeys

private fun MemoryEntry.memorySourceEventIds(): List<String> = when {
    source.startsWith("timeline-events:") -> source.removePrefix("timeline-events:").split('|')
    source.startsWith("timeline-batch:") -> source.removePrefix("timeline-batch:").split('|')
    else -> emptyList()
}.map(String::trim).filter(String::isNotBlank).distinct()

private fun MemoryEntry.memoryIdentityKey(): String = content
    .lowercase()
    .replace(memoryIdentityPrefixPattern, "")
    .replace(memoryIdentityNoisePattern, "")
    .take(320)

/** Lossless local key. Model review handles arbitrary paraphrases. */
private fun sameLocalMemory(left: MemoryEntry, right: MemoryEntry): Boolean =
    MemorySemanticConsolidation.scopeKey(left) == MemorySemanticConsolidation.scopeKey(right) &&
        MemorySemanticConsolidation.sameTimeScope(listOf(left, right)) &&
        MemorySemanticConsolidation.localDetailKey(left.content).let {
            it.isNotBlank() && it == MemorySemanticConsolidation.localDetailKey(right.content)
        } &&
        (left.kind == MemoryKind.Fact || left.occurredAt == right.occurredAt &&
            left.sourceIds().intersect(right.sourceIds().toSet()).isNotEmpty())

internal fun memoriesEquivalentForMaintenance(left: MemoryEntry, right: MemoryEntry): Boolean =
    left.source.startsWith("timeline-events:") && right.source.startsWith("timeline-events:") &&
        sameLocalMemory(left, right)

private fun mergeMemory(primary: MemoryEntry, duplicate: MemoryEntry): MemoryEntry {
    val preferred = when {
        primary.pinned && !duplicate.pinned -> primary
        duplicate.pinned && !primary.pinned -> duplicate
        duplicate.content.length > primary.content.length -> duplicate
        primary.content.length > duplicate.content.length -> primary
        (duplicate.occurredAt ?: duplicate.createdAt) > (primary.occurredAt ?: primary.createdAt) -> duplicate
        else -> primary
    }
    return primary.copy(
        content = preferred.content,
        strength = maxOf(primary.strength, duplicate.strength),
        pinned = primary.pinned || duplicate.pinned,
        tier = if (primary.tier == MemoryTier.Core || duplicate.tier == MemoryTier.Core) MemoryTier.Core else primary.tier,
        subject = primary.subject.ifBlank { duplicate.subject },
        slot = primary.slot.ifBlank { duplicate.slot },
        // Never restore recall permission merely because a duplicate was extracted later.
        canRecallProactively = primary.canRecallProactively && duplicate.canRecallProactively,
        source = mergeMemoryProvenance(primary.source, duplicate.source),
        sourceRevisions = primary.sourceRevisions + duplicate.sourceRevisions,
        occurredAt = if (primary.kind == MemoryKind.Fact) preferred.occurredAt else primary.occurredAt,
        createdAt = minOf(primary.createdAt, duplicate.createdAt),
    )
}

private fun mergeMemoryProvenance(first: String, second: String): String {
    fun ids(source: String, prefix: String): List<String> =
        source.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.split('|')?.filter(String::isNotBlank).orEmpty()
    val precise = (ids(first, "timeline-events:") + ids(second, "timeline-events:")).distinct()
    if (precise.isNotEmpty()) return "timeline-events:${precise.joinToString("|")}"
    val batch = (ids(first, "timeline-batch:") + ids(second, "timeline-batch:")).distinct()
    if (batch.isNotEmpty()) return "timeline-batch:${batch.joinToString("|")}"
    return first.ifBlank { second }
}

private fun <T> JSONArray?.decodeObjects(transform: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList {
        for (index in 0 until length()) {
            val item = optJSONObject(index) ?: continue
            runCatching { transform(item) }.getOrNull()?.let { decoded -> add(decoded) }
        }
    }
}

private fun JSONObject.nullableString(key: String): String? =
    takeUnless { json -> json.isNull(key) }?.optString(key)?.takeIf(String::isNotBlank)

/** Tolerate prose/fences around a complete array, but never salvage truncated JSON. */
/** Decode a model-authored JSON array without paying for a second request
 * simply because the relay wrapped it in prose, fences, or a conventional
 * object envelope. Only accept complete arrays of objects (or genuine []).
 * Individual factual/source validity is still checked by the caller. */
internal fun decodeMemoryResponseArray(raw: String): JSONArray {
    val clean = raw.trim()
    fun valid(rows: JSONArray): Boolean = (0 until rows.length())
        .all { index -> rows.optJSONObject(index) != null }
    runCatching { JSONArray(clean) }.getOrNull()?.takeIf(::valid)?.let { return it }
    val objectText = clean.removePrefix("```json").removePrefix("```")
        .removeSuffix("```").trim()
    runCatching { JSONObject(objectText) }.getOrNull()?.let { envelope ->
        for (name in listOf("memories", "entries", "items", "result", "data",
            "updates", "changes")) {
            envelope.optJSONArray(name)?.takeIf(::valid)?.let { return it }
        }
    }
    // Recover a complete outer array surrounded by display prose. An inner
    // array from a truncated reply is never an empty successful extraction.
    var start = -1
    var depth = 0
    var quoted = false
    var escaped = false
    for ((index, ch) in clean.withIndex()) {
        if (quoted) {
            if (escaped) escaped = false
            else if (ch == '\\') escaped = true
            else if (ch == '"') quoted = false
            continue
        }
        if (depth > 0 && ch == '"') quoted = true
        if (ch == '[' || ch == '{') {
            if (depth == 0) start = index
            depth++
        } else if (depth > 0 && (ch == ']' || ch == '}')) {
            depth--
            if (depth == 0 && clean[start] == '[' && ch == ']') {
                runCatching { JSONArray(clean.substring(start, index + 1)) }
                    .getOrNull()?.takeIf(::valid)?.let { return it }
            }
        }
    }
    throw IllegalArgumentException("模型未返回完整且有效的记忆 JSON 数组")
}


internal fun parseMemoryTier(raw: String, kind: MemoryKind): MemoryTier =
    if (kind != MemoryKind.Fact) MemoryTier.Episode else when (raw.lowercase()) {
        "core" -> MemoryTier.Core
        else -> MemoryTier.Stable
    }


/** Pure policy for daily housekeeping; age starts at creation and verified last use. */
internal fun MemoryEntry.isStaleRoutineSummary(
    cutoff: Instant, observationStartedAt: Instant, usage: MemoryRecallUsage?,
): Boolean {
    if (isCoreMemory() || tier != MemoryTier.Episode || kind != MemoryKind.Timeline ||
        perspective != MemoryPerspective.Record || strength > 2 || !canRecallProactively ||
        subject.isNotBlank() || slot.isNotBlank() || measureKind.isNotBlank() ||
        !source.startsWith("timeline-events:") || sourceIds().isEmpty() ||
        !sourceIds().all(sourceRevisions::containsKey)) return false
    val lastUse = usage?.lastInjectedAt ?: observationStartedAt
    return !createdAt.isAfter(cutoff) && !(occurredAt ?: createdAt).isAfter(cutoff) &&
        !lastUse.isAfter(cutoff)
}
