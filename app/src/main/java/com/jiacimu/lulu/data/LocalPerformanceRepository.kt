package com.jiacimu.lulu.data

import android.content.Context
import android.util.Log
import com.jiacimu.lulu.core.DurationSummary
import com.jiacimu.lulu.core.PerformanceRepository
import com.jiacimu.lulu.core.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ApiUsageSource(val label: String) {
    CHAT("聊天"),
    PHONE("电话"),
    GAME("游戏"),
    OTHER("其他");

    companion object {
        fun fromLabel(value: String): ApiUsageSource = when {
            value.contains("聊天") -> CHAT
            value.contains("电话") || value.contains("通话") -> PHONE
            value.contains("游戏") || value.contains("跑团") || value.contains("海龟汤") -> GAME
            else -> OTHER
        }
    }
}

data class ApiUsageRecord(
    val id: String = UUID.randomUUID().toString(),
    val source: ApiUsageSource,
    val title: String,
    val model: String,
    val provider: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val estimated: Boolean,
    val cacheReported: Boolean = cachedTokens > 0L,
)

data class ApiDailyRequestCount(
    val localDate: String,
    val source: String,
    val model: String,
    val attempts: Int,
)

data class ApiUsageSummary(
    val source: ApiUsageSource,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val callCount: Int,
) {
    val cacheRate: Float
        get() = if (promptTokens > 0L) cachedTokens.toFloat() / promptTokens.toFloat() else 0f
}

data class TokenBreakdownItem(
    val label: String,
    val chars: Int,
    val estimatedTokens: Int,
    /** Exact text bytes on new audits; old measurements remain unknown. */
    val utf8Bytes: Int? = null,
)

data class TokenConsoleRecord(
    val id: String = UUID.randomUUID().toString(),
    val source: ApiUsageSource,
    val title: String,
    val model: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val reportedInputTokens: Long,
    val reportedOutputTokens: Long,
    /** Nullable: the provider may not disclose internal reasoning usage. */
    val reportedReasoningTokens: Long? = null,
    /** Visible model result includes JSON/private fields, not just sent chat bubbles. */
    val modelOutputCharacters: Int = 0,
    val effectiveInputTokens: Long,
    val effectiveOutputTokens: Long,
    val cachedTokens: Long,
    val breakdown: List<TokenBreakdownItem>,
    /** Version 0 records predate the complete request audit; fields then are unknown. */
    val auditVersion: Int = 0,
    val textCharacters: Int = 0,
    val coveredTextCharacters: Long = 0L,
    val textUtf8Bytes: Long = 0L,
    val imageCount: Int = 0,
    val imageDataUrlBytes: Long = 0L,
    val requestBodyBytes: Long = 0L,
    val messageCount: Int = 0,
    val reducedRequest: Boolean = false,
    val providerHost: String = "",
    val requestSource: String = "",
    val contextMode: String = "",
    val streamedRequest: Boolean = false,
    /** Opaque per-turn link to planner/expression/delivery. No private message content. */
    val turnTraceId: String = "",
    val cacheReported: Boolean = cachedTokens > 0L,
    val outputReported: Boolean = reportedOutputTokens > 0L,
    val acpReply: AcpReplyDiagnostics? = null,
)

data class PerformanceTimingRecord(
    val id: String = UUID.randomUUID().toString(),
    val stage: String,
    val durationMillis: Long,
    val detail: String,
    val recordedAtMillis: Long = System.currentTimeMillis(),
    val traceId: String = "",
    /** One physical model generation attempt, independent of role/turn. */
    val requestId: String = "",
    val model: String = "",
    val source: String = "",
    val provider: String = "",
    val status: String = "",
    val requestBodyBytes: Long = 0L,
)

data class PerformanceErrorRecord(
    val id: String = UUID.randomUUID().toString(),
    val source: String,
    val title: String,
    val message: String,
    val requestUrl: String? = null,
    val durationMillis: Long? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
)

fun List<ApiUsageRecord>.summarizeApiUsage(): List<ApiUsageSummary> =
    groupBy { record -> record.source }
        .map { (source, records) ->
            ApiUsageSummary(
                source = source,
                promptTokens = records.sumOf { record -> record.promptTokens },
                completionTokens = records.sumOf { record -> record.completionTokens },
                cachedTokens = records.sumOf { record -> record.cachedTokens },
                callCount = records.size,
            )
        }
        .sortedBy { summary -> summary.source.ordinal }

class LocalPerformanceRepository internal constructor(
    context: Context,
    writerScope: CoroutineScope,
    private val batchWindowMillis: Long,
    private val persistSnapshot: ((String) -> Boolean)? = null,
) : PerformanceRepository {
    constructor(context: Context) : this(
        context, CoroutineScope(SupervisorJob() + Dispatchers.IO), batchWindowMillis = 180L,
    )

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val state = MutableStateFlow(load())
    private var generation = 0L // guarded by lock
    private val persistedGeneration = MutableStateFlow(0L)
    private val dirtySignal = Channel<Unit>(Channel.CONFLATED)

    // A request's stage records, response/usage and error batches share one
    // immutable snapshot. A short window also folds nearby single-stage marks
    // into that write. The window starts on the first mark (not a sliding
    // debounce), so a continuous stream cannot starve persistence. No polling
    // when idle; producers never encode or touch disk and never await this job.
    private val writer = writerScope.launch(start = CoroutineStart.LAZY) {
        for (ignored in dirtySignal) {
            delay(batchWindowMillis)
            // Consume signals already represented by the next snapshot. A
            // subsequent change, including during encoding/commit, wakes us again.
            dirtySignal.tryReceive()
            if (!writeLatest()) {
                // Bounded recovery: preserve the live state and try once more.
                // If storage is still unavailable, retry on the next real update.
                delay(1_000)
                writeLatest()
            }
        }
    }

    private suspend fun writeLatest(): Boolean {
        val (version, snapshot) = synchronized(lock) { generation to state.value }
        if (version <= persistedGeneration.value) return true
        return try {
            val payload = encode(snapshot)
            val committed = persistSnapshot?.invoke(payload)
                ?: prefs.edit().putString(KEY_STATE, payload).commit()
            if (committed) persistedGeneration.value = version
            else Log.w("LuluPerformance", "Diagnostic persistence failed")
            committed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("LuluPerformance", "Diagnostic persistence failed", error)
            false
        }
    }

    /** Explicit durability boundary for persistence tests, never used on the reply path. */
    internal suspend fun awaitPersistence() {
        val expected = synchronized(lock) { generation }
        persistedGeneration.first { it >= expected }
    }

    // Diagnostic rows are immutable. Reuse their serialized form while they
    // remain in the bounded ring instead of encoding the entire history on
    // every model handoff or timing marker.
    private class EncodedRows<T : Any>(private val encodeRow: (T) -> JSONObject) {
        private var previous: List<T>? = null
        private var previousJson = "[]"
        private var rows = java.util.IdentityHashMap<T, String>()

        fun encode(values: List<T>): String {
            if (previous === values) return previousJson
            val next = java.util.IdentityHashMap<T, String>()
            val json = values.joinToString(",", "[", "]") { row ->
                (rows[row] ?: encodeRow(row).toString()).also { next[row] = it }
            }
            rows = next
            previous = values
            previousJson = json
            return json
        }
    }

    private val encodedErrors = EncodedRows(::encodeError)
    private val encodedUsage = EncodedRows(::encodeUsage)
    private val encodedConsole = EncodedRows(::encodeConsole)
    private val encodedTimings = EncodedRows(::encodeTiming)
    private val encodedDaily = EncodedRows<ApiDailyRequestCount> { item ->
        JSONObject().put("localDate", item.localDate).put("source", item.source)
            .put("model", item.model).put("attempts", item.attempts)
    }

    val errorRecords: Flow<List<PerformanceErrorRecord>> = state
        .map { snapshot -> snapshot.errors }
        .distinctUntilChanged()
    val usageRecords: Flow<List<ApiUsageRecord>> = state
        .map { snapshot -> snapshot.usageRecords }
        .distinctUntilChanged()
    val consoleRecords: Flow<List<TokenConsoleRecord>> = state
        .map { snapshot -> snapshot.consoleRecords }
        .distinctUntilChanged()
    val dailyRequestCounts: Flow<List<ApiDailyRequestCount>> = state
        .map { snapshot -> snapshot.dailyRequestCounts }
        .distinctUntilChanged()
    val timingRecords: Flow<List<PerformanceTimingRecord>> = state
        .map { snapshot -> snapshot.timings }
        .distinctUntilChanged()

    override fun observeErrors(): Flow<List<String>> = errorRecords.map { records ->
        records.map { record ->
            buildString {
                append(record.source)
                if (record.title.isNotBlank()) append(" · ${record.title}")
                append("：${record.message}")
            }
        }
    }

    override fun observeTokenUsage(): Flow<TokenUsage> = state.map { snapshot ->
        TokenUsage(
            input = snapshot.usageRecords.sumOf { record -> record.promptTokens },
            output = snapshot.usageRecords.sumOf { record -> record.completionTokens },
            cached = snapshot.usageRecords.sumOf { record -> record.cachedTokens },
            model = snapshot.usageRecords.firstOrNull()?.model,
        )
    }.distinctUntilChanged()

    override fun observeDurations(): Flow<DurationSummary> = state
        .map { snapshot -> snapshot.durations }
        .distinctUntilChanged()

    override suspend fun clearErrors() {
        update { current -> current.copy(errors = emptyList()) }
    }

    override suspend fun clearCache() {
        update { current -> current.copy(usageRecords = emptyList()) }
    }

    suspend fun clearConsole() {
        update { current -> current.copy(consoleRecords = emptyList()) }
    }

    suspend fun clearTimings() {
        update { current -> current.copy(timings = emptyList()) }
    }

    suspend fun recordError(message: String) {
        recordError(source = "系统", title = "", message = message)
    }

    fun recordChatReplyError(message: String) {
        appendError(source = "聊天回复", title = "聊天红框 · ${com.jiacimu.lulu.chatErrorNotice(message)}", message = message)
    }

    suspend fun recordError(
        source: String,
        title: String,
        message: String,
        requestUrl: String? = null,
        durationMillis: Long? = null,
    ) {
        appendError(source, title, message, requestUrl, durationMillis)
    }

    private fun appendError(
        source: String,
        title: String,
        message: String,
        requestUrl: String? = null,
        durationMillis: Long? = null,
    ) {
        if (message.isBlank()) return
        val record = PerformanceErrorRecord(
            source = source.ifBlank { "系统" },
            title = title,
            message = message,
            requestUrl = requestUrl,
            durationMillis = durationMillis?.coerceAtLeast(0L),
        )
        update { current ->
            current.copy(errors = (listOf(record) + current.errors).take(ERROR_RECORD_LIMIT))
        }
    }

    /** Uses the existing persisted timing stream; no second diagnostic store. */
    suspend fun recordTiming(stage: String, durationMillis: Long, detail: String, traceId: String = "") {
        val timing = PerformanceTimingRecord(stage = stage,
            durationMillis = durationMillis.coerceAtLeast(0L), detail = detail, traceId = traceId)
        recordTimings(listOf(timing))
    }

    /** Write the related measurements in one persistence update. */
    internal fun recordTimings(timings: List<PerformanceTimingRecord>) {
        update { current -> current.copy(timings = (timings.asReversed() + current.timings).take(TIMING_RECORD_LIMIT)) }
    }

    /** Failure is still a visible request; never assume the relay did not bill it. */
    suspend fun recordFailedGeneration(
        source: String, title: String, model: String, provider: String,
        durationMillis: Long, requestId: String, traceId: String,
        networkStages: List<Pair<String, Long>> = emptyList(),
        failureStatus: String = "失败",
        requestBodyBytes: Long = 0L,
        errorDetails: String? = null,
        requestUrl: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val stages = networkStages.map { (stage, duration) ->
            PerformanceTimingRecord(stage = stage, durationMillis = duration,
                detail = title, recordedAtMillis = now, traceId = traceId,
                requestId = requestId, model = model, source = source, provider = provider,
                status = failureStatus)
        } + PerformanceTimingRecord(stage = "API调用失败", durationMillis = durationMillis,
            detail = title, recordedAtMillis = now, traceId = traceId,
            requestId = requestId, model = model, source = source, provider = provider,
            status = failureStatus, requestBodyBytes = requestBodyBytes.coerceAtLeast(0L))
        update { current ->
            val summary = "模型=$model；服务=$provider；状态=$failureStatus；trace=$traceId；request=$requestId"
            val error = PerformanceErrorRecord(
                source = source,
                title = if (!errorDetails.isNullOrBlank() && model.isNotBlank()) "$title · $model" else title,
                message = if (errorDetails.isNullOrBlank()) summary else "$errorDetails\n$summary",
                requestUrl = requestUrl,
                durationMillis = durationMillis.coerceAtLeast(0L),
            )
            current.copy(timings = (stages + current.timings).take(TIMING_RECORD_LIMIT),
                errors = (listOf(error) + current.errors).take(ERROR_RECORD_LIMIT))
        }
    }

    /** One count per outbound model HTTP handoff, including failed/ambiguous ones.
     * No message text, auth headers, URL or person IDs are stored. Provider
     * billing is not observable: attempted does not mean charged/succeeded. */
    fun recordModelHandoff(source: String, model: String) {
        val today = java.time.LocalDate.now(java.time.ZoneId.systemDefault())
        val day = today.toString()
        val minDay = today.minusDays(13).toString()
        val name = source.trim().ifBlank { "未标记请求" }.take(80)
        val modelName = model.trim().take(90)
        update { current ->
            val recent = current.dailyRequestCounts.filter { it.localDate >= minDay }
            val same = recent.firstOrNull { it.localDate == day && it.source == name && it.model == modelName }
            val next = ApiDailyRequestCount(day, name, modelName, (same?.attempts ?: 0) + 1)
            current.copy(dailyRequestCounts =
                (listOf(next) + recent.filterNot { it.localDate == day && it.source == name && it.model == modelName }).take(500))
        }
    }

    suspend fun recordGeneration(
        source: String,
        title: String,
        model: String,
        provider: String,
        reportedInputTokens: Int,
        reportedOutputTokens: Int,
        reportedReasoningTokens: Int? = null,
        modelOutputCharacters: Int = 0,
        cachedTokens: Int,
        estimatedInputTokens: Int,
        estimatedOutputTokens: Int,
        breakdown: List<TokenBreakdownItem>,
        promptMillis: Long,
        modelMillis: Long,
        totalMillis: Long,
        auditVersion: Int = 0,
        textCharacters: Int = 0,
        coveredTextCharacters: Long = 0L,
        textUtf8Bytes: Long = 0L,
        imageCount: Int = 0,
        imageDataUrlBytes: Long = 0L,
        requestBodyBytes: Long = 0L,
        messageCount: Int = 0,
        reducedRequest: Boolean = false,
        contextMode: String = "",
        streamedRequest: Boolean = false,
        turnTraceId: String = "",
        requestId: String = UUID.randomUUID().toString(),
        cacheReported: Boolean = cachedTokens > 0,
        networkStages: List<Pair<String, Long>> = emptyList(),
        outputReported: Boolean = reportedOutputTokens > 0,
        acpReply: AcpReplyDiagnostics? = null,
    ) {
        val effectiveInput = reportedInputTokens.takeIf { value -> value > 0 }
            ?: estimatedInputTokens.coerceAtLeast(0)
        val effectiveOutput = reportedOutputTokens.takeIf { outputReported && it >= 0 }
            ?: estimatedOutputTokens.coerceAtLeast(0)
        val usageSource = ApiUsageSource.fromLabel(source)
        val now = System.currentTimeMillis()
        val usage = ApiUsageRecord(
            id = requestId,
            source = usageSource,
            title = title,
            model = model,
            provider = provider,
            createdAtMillis = now,
            promptTokens = effectiveInput.toLong(),
            completionTokens = effectiveOutput.toLong(),
            cachedTokens = cachedTokens.coerceAtLeast(0).toLong(),
            cacheReported = cacheReported,
            estimated = reportedInputTokens <= 0 || !outputReported,
        )
        val console = TokenConsoleRecord(
            id = requestId,
            source = usageSource,
            title = title,
            model = model,
            createdAtMillis = now,
            reportedInputTokens = reportedInputTokens.coerceAtLeast(0).toLong(),
            reportedOutputTokens = reportedOutputTokens.coerceAtLeast(0).toLong(),
            reportedReasoningTokens = reportedReasoningTokens?.coerceAtLeast(0)?.toLong(),
            modelOutputCharacters = modelOutputCharacters.coerceAtLeast(0),
            effectiveInputTokens = effectiveInput.toLong(),
            effectiveOutputTokens = effectiveOutput.toLong(),
            cachedTokens = cachedTokens.coerceAtLeast(0).toLong(),
            cacheReported = cacheReported,
            outputReported = outputReported,
            acpReply = acpReply,
            breakdown = breakdown,
            auditVersion = auditVersion,
            textCharacters = textCharacters,
            coveredTextCharacters = coveredTextCharacters,
            textUtf8Bytes = textUtf8Bytes,
            imageCount = imageCount,
            imageDataUrlBytes = imageDataUrlBytes,
            requestBodyBytes = requestBodyBytes,
            messageCount = messageCount,
            reducedRequest = reducedRequest,
            providerHost = provider,
            requestSource = source,
            contextMode = contextMode,
            streamedRequest = streamedRequest,
            turnTraceId = turnTraceId,
        )
        val timings = listOf(
            PerformanceTimingRecord(
                stage = "Prompt",
                durationMillis = promptMillis.coerceAtLeast(0L),
                detail = title,
                recordedAtMillis = now,
                traceId = turnTraceId, requestId = requestId,
                model = model, source = source, provider = provider,
            ),
            PerformanceTimingRecord(
                stage = "模型请求",
                durationMillis = modelMillis.coerceAtLeast(0L),
                detail = "$source · $title · $model",
                recordedAtMillis = now,
                traceId = turnTraceId, requestId = requestId,
                model = model, source = source, provider = provider,
            ),
            PerformanceTimingRecord(
                stage = "总耗时",
                durationMillis = totalMillis.coerceAtLeast(0L),
                detail = "$source · $title",
                recordedAtMillis = now,
                traceId = turnTraceId, requestId = requestId,
                model = model, source = source, provider = provider,
                status = "成功", requestBodyBytes = requestBodyBytes.coerceAtLeast(0L),
            ),
        ) + networkStages.map { (stage, duration) ->
            PerformanceTimingRecord(stage = stage, durationMillis = duration,
                detail = title, recordedAtMillis = now, traceId = turnTraceId,
                requestId = requestId, model = model, source = source, provider = provider,
                status = "成功")
        }
        update { current ->
            current.copy(
                usageRecords = (listOf(usage) + current.usageRecords).take(API_USAGE_RECORD_LIMIT),
                consoleRecords = (listOf(console) + current.consoleRecords).take(CONSOLE_RECORD_LIMIT),
                timings = (timings + current.timings).take(TIMING_RECORD_LIMIT),
            )
        }
    }

    suspend fun addTokenUsage(input: Int, output: Int, cached: Int = 0) {
        recordGeneration(
            source = "其他",
            title = "未标记调用",
            model = "",
            provider = "",
            reportedInputTokens = input,
            reportedOutputTokens = output,
            cachedTokens = cached,
            estimatedInputTokens = input,
            estimatedOutputTokens = output,
            breakdown = emptyList(),
            promptMillis = 0L,
            modelMillis = 0L,
            totalMillis = 0L,
        )
    }

    fun updateDurations(summary: DurationSummary) {
        update { current ->
            current.copy(
                durations = summary.copy(
                    studyMinutes = summary.studyMinutes.coerceAtLeast(0),
                    chatMinutes = summary.chatMinutes.coerceAtLeast(0),
                    callMinutes = summary.callMinutes.coerceAtLeast(0),
                ),
            )
        }
    }

    private fun update(transform: (PerformanceState) -> PerformanceState) {
        synchronized(lock) {
            val current = state.value
            val next = transform(current)
            if (next == current) return
            state.value = next
            generation++
        }
        dirtySignal.trySend(Unit)
        writer.start()
    }

    private fun load(): PerformanceState {
        val raw = prefs.getString(KEY_STATE, null)
        return if (raw.isNullOrBlank()) {
            PerformanceState()
        } else {
            runCatching { decode(JSONObject(raw)) }.getOrDefault(PerformanceState())
        }
    }

    private fun encode(value: PerformanceState): String = buildString {
        append("{\"errors\":").append(encodedErrors.encode(value.errors))
        append(",\"usageRecords\":").append(encodedUsage.encode(value.usageRecords))
        append(",\"consoleRecords\":").append(encodedConsole.encode(value.consoleRecords))
        append(",\"dailyRequestCounts\":").append(encodedDaily.encode(value.dailyRequestCounts))
        append(",\"timings\":").append(encodedTimings.encode(value.timings))
        append(",\"durations\":").append(JSONObject()
            .put("studyMinutes", value.durations.studyMinutes)
            .put("chatMinutes", value.durations.chatMinutes)
            .put("callMinutes", value.durations.callMinutes))
        append('}')
    }

    private fun decode(root: JSONObject): PerformanceState = PerformanceState(
        errors = root.optJSONArray("errors").decodeObjects { item -> decodeError(item) }
            .take(ERROR_RECORD_LIMIT),
        usageRecords = root.optJSONArray("usageRecords").decodeObjects { item -> decodeUsage(item) }
            .take(API_USAGE_RECORD_LIMIT),
        consoleRecords = root.optJSONArray("consoleRecords").decodeObjects { item -> decodeConsole(item) }
            .take(CONSOLE_RECORD_LIMIT),
        dailyRequestCounts = root.optJSONArray("dailyRequestCounts").decodeObjects { item ->
            ApiDailyRequestCount(item.optString("localDate"), item.optString("source"),
                item.optString("model"), item.optInt("attempts").coerceAtLeast(0))
        }.take(500),
        timings = root.optJSONArray("timings").decodeObjects { item -> decodeTiming(item) }
            .take(TIMING_RECORD_LIMIT),
        durations = root.optJSONObject("durations")?.let { item ->
            DurationSummary(
                studyMinutes = item.optInt("studyMinutes").coerceAtLeast(0),
                chatMinutes = item.optInt("chatMinutes").coerceAtLeast(0),
                callMinutes = item.optInt("callMinutes").coerceAtLeast(0),
            )
        } ?: DurationSummary(0, 0, 0),
    )

    private fun encodeError(value: PerformanceErrorRecord): JSONObject = JSONObject()
        .put("id", value.id)
        .put("source", value.source)
        .put("title", value.title)
        .put("message", value.message)
        .put("requestUrl", value.requestUrl ?: JSONObject.NULL)
        .put("durationMillis", value.durationMillis ?: JSONObject.NULL)
        .put("createdAtMillis", value.createdAtMillis)

    private fun decodeError(item: JSONObject): PerformanceErrorRecord = PerformanceErrorRecord(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        source = item.optString("source").ifBlank { "系统" },
        title = item.optString("title"),
        message = item.optString("message"),
        requestUrl = item.nullableString("requestUrl"),
        durationMillis = item.nullableLong("durationMillis"),
        createdAtMillis = item.optLong("createdAtMillis", System.currentTimeMillis()),
    )

    private fun encodeUsage(value: ApiUsageRecord): JSONObject = JSONObject()
        .put("id", value.id)
        .put("source", value.source.name)
        .put("title", value.title)
        .put("model", value.model)
        .put("provider", value.provider)
        .put("createdAtMillis", value.createdAtMillis)
        .put("promptTokens", value.promptTokens)
        .put("completionTokens", value.completionTokens)
        .put("cachedTokens", value.cachedTokens)
        .put("cacheReported", value.cacheReported)
        .put("estimated", value.estimated)

    private fun decodeUsage(item: JSONObject): ApiUsageRecord = ApiUsageRecord(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        source = runCatching { ApiUsageSource.valueOf(item.optString("source")) }
            .getOrDefault(ApiUsageSource.OTHER),
        title = item.optString("title"),
        model = item.optString("model"),
        provider = item.optString("provider"),
        createdAtMillis = item.optLong("createdAtMillis", System.currentTimeMillis()),
        promptTokens = item.optLong("promptTokens").coerceAtLeast(0L),
        completionTokens = item.optLong("completionTokens").coerceAtLeast(0L),
        cachedTokens = item.optLong("cachedTokens").coerceAtLeast(0L),
        cacheReported = item.optBoolean("cacheReported", item.optLong("cachedTokens") > 0L),
        estimated = item.optBoolean("estimated"),
    )

    private fun encodeConsole(value: TokenConsoleRecord): JSONObject = JSONObject()
        .put("id", value.id)
        .put("source", value.source.name)
        .put("title", value.title)
        .put("model", value.model)
        .put("createdAtMillis", value.createdAtMillis)
        .put("reportedInputTokens", value.reportedInputTokens)
        .put("reportedOutputTokens", value.reportedOutputTokens)
        .put("reportedReasoningTokens", value.reportedReasoningTokens)
        .put("modelOutputCharacters", value.modelOutputCharacters)
        .put("effectiveInputTokens", value.effectiveInputTokens)
        .put("effectiveOutputTokens", value.effectiveOutputTokens)
        .put("cachedTokens", value.cachedTokens)
        .put("cacheReported", value.cacheReported)
        .put("outputReported", value.outputReported)
        .put("acpReply", value.acpReply?.encode())
        .put("auditVersion", value.auditVersion)
        .put("textCharacters", value.textCharacters)
        .put("coveredTextCharacters", value.coveredTextCharacters)
        .put("textUtf8Bytes", value.textUtf8Bytes)
        .put("imageCount", value.imageCount)
        .put("imageDataUrlBytes", value.imageDataUrlBytes)
        .put("requestBodyBytes", value.requestBodyBytes)
        .put("messageCount", value.messageCount)
        .put("reducedRequest", value.reducedRequest)
        .put("providerHost", value.providerHost)
        .put("requestSource", value.requestSource)
        .put("contextMode", value.contextMode)
        .put("streamedRequest", value.streamedRequest)
        .put("turnTraceId", value.turnTraceId)
        .put(
            "breakdown",
            JSONArray().apply {
                value.breakdown.forEach { part ->
                    put(
                        JSONObject()
                            .put("label", part.label)
                            .put("chars", part.chars)
                            .put("estimatedTokens", part.estimatedTokens)
                            .put("utf8Bytes", part.utf8Bytes as Any?),
                    )
                }
            },
        )

    private fun decodeConsole(item: JSONObject): TokenConsoleRecord = TokenConsoleRecord(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        source = runCatching { ApiUsageSource.valueOf(item.optString("source")) }
            .getOrDefault(ApiUsageSource.OTHER),
        title = item.optString("title"),
        model = item.optString("model"),
        createdAtMillis = item.optLong("createdAtMillis", System.currentTimeMillis()),
        reportedInputTokens = item.optLong("reportedInputTokens").coerceAtLeast(0L),
        reportedOutputTokens = item.optLong("reportedOutputTokens").coerceAtLeast(0L),
        reportedReasoningTokens = if (item.has("reportedReasoningTokens") && !item.isNull("reportedReasoningTokens"))
            item.optLong("reportedReasoningTokens").coerceAtLeast(0L) else null,
        modelOutputCharacters = item.optInt("modelOutputCharacters").coerceAtLeast(0),
        effectiveInputTokens = item.optLong("effectiveInputTokens").coerceAtLeast(0L),
        effectiveOutputTokens = item.optLong("effectiveOutputTokens").coerceAtLeast(0L),
        cachedTokens = item.optLong("cachedTokens").coerceAtLeast(0L),
        cacheReported = item.optBoolean("cacheReported", item.optLong("cachedTokens") > 0L),
        outputReported = item.optBoolean("outputReported", item.optLong("reportedOutputTokens") > 0L),
        acpReply = item.optJSONObject("acpReply")?.let(AcpReplyDiagnostics::decode),
        auditVersion = item.optInt("auditVersion"),
        textCharacters = item.optInt("textCharacters").coerceAtLeast(0),
        coveredTextCharacters = item.optLong("coveredTextCharacters").coerceAtLeast(0L),
        textUtf8Bytes = item.optLong("textUtf8Bytes").coerceAtLeast(0L),
        imageCount = item.optInt("imageCount").coerceAtLeast(0),
        imageDataUrlBytes = item.optLong("imageDataUrlBytes").coerceAtLeast(0L),
        requestBodyBytes = item.optLong("requestBodyBytes").coerceAtLeast(0L),
        messageCount = item.optInt("messageCount").coerceAtLeast(0),
        reducedRequest = item.optBoolean("reducedRequest"),
        providerHost = item.optString("providerHost"),
        requestSource = item.optString("requestSource"),
        contextMode = item.optString("contextMode"),
        streamedRequest = item.optBoolean("streamedRequest"),
        turnTraceId = item.optString("turnTraceId"),
        breakdown = item.optJSONArray("breakdown").decodeObjects { part ->
            TokenBreakdownItem(
                label = part.optString("label"),
                chars = part.optInt("chars").coerceAtLeast(0),
                estimatedTokens = part.optInt("estimatedTokens").coerceAtLeast(0),
                utf8Bytes = part.optInt("utf8Bytes", -1).takeIf { it >= 0 },
            )
        },
    )

    private fun encodeTiming(value: PerformanceTimingRecord): JSONObject = JSONObject()
        .put("id", value.id)
        .put("stage", value.stage)
        .put("durationMillis", value.durationMillis)
        .put("detail", value.detail)
        .put("recordedAtMillis", value.recordedAtMillis)
        .put("traceId", value.traceId)
        .put("requestId", value.requestId)
        .put("model", value.model)
        .put("source", value.source)
        .put("provider", value.provider)
        .put("status", value.status)
        .put("requestBodyBytes", value.requestBodyBytes)

    private fun decodeTiming(item: JSONObject): PerformanceTimingRecord = PerformanceTimingRecord(
        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
        stage = item.optString("stage"),
        durationMillis = item.optLong("durationMillis").coerceAtLeast(0L),
        detail = item.optString("detail"),
        recordedAtMillis = item.optLong("recordedAtMillis", System.currentTimeMillis()),
        traceId = item.optString("traceId"),
        requestId = item.optString("requestId"),
        model = item.optString("model"),
        source = item.optString("source"),
        provider = item.optString("provider"),
        status = item.optString("status"),
        requestBodyBytes = item.optLong("requestBodyBytes").coerceAtLeast(0L),
    )

    private companion object {
        const val PREFS_NAME = "lulu_performance_monitor"
        const val KEY_STATE = "state_v1"
        const val ERROR_RECORD_LIMIT = 200
        const val API_USAGE_RECORD_LIMIT = 500
        const val CONSOLE_RECORD_LIMIT = 200
        const val TIMING_RECORD_LIMIT = 500
    }
}

private data class PerformanceState(
    val errors: List<PerformanceErrorRecord> = emptyList(),
    val usageRecords: List<ApiUsageRecord> = emptyList(),
    val consoleRecords: List<TokenConsoleRecord> = emptyList(),
    val dailyRequestCounts: List<ApiDailyRequestCount> = emptyList(),
    val timings: List<PerformanceTimingRecord> = emptyList(),
    val durations: DurationSummary = DurationSummary(0, 0, 0),
)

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
    takeUnless { json -> json.isNull(key) }
        ?.optString(key)
        ?.takeIf { value -> value.isNotBlank() }

private fun JSONObject.nullableLong(key: String): Long? =
    takeUnless { json -> json.isNull(key) }?.optLong(key)
