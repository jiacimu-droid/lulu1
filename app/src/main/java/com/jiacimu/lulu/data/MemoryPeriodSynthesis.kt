package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryPerspective
import com.jiacimu.lulu.core.MemoryTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Daily/weekly synthesis of already witnessed, source-valid episodes.
 * The only durable conclusions are ordinary MemoryEntry records. Preferences
 * store scheduling/audit metadata, never another copy of personal history.
 */
internal object MemoryPeriodSynthesis {
    private const val PREFS = "lulu_memory_period_schedule_v1"
    private val changes = MutableStateFlow(0L)
    val revisions = changes.asStateFlow()
    private val running = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal data class Period(val kind: String, val start: LocalDate, val end: LocalDate) {
        val key get() = "$kind:$start"
        val label get() = if (kind == "day") "日小结" else "周大结"
        fun range(zone: ZoneId) = start.atStartOfDay(zone).toInstant() to end.atStartOfDay(zone).toInstant()
    }

    internal fun closedPeriods(now: Instant, zone: ZoneId): List<Period> {
        val today = now.atZone(zone).toLocalDate()
        val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
        return listOf(Period("day", today.minusDays(1), today),
            Period("week", monday.minusWeeks(1), monday))
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun status(context: Context, role: String, kind: String): String {
        val value = prefs(context).getString("status:$role:$kind", null) ?: return "尚未完成过"
        return if (("正在归纳" in value || "正在分层归纳" in value) && role !in running) value.substringBefore(" · ") + " · 上次归纳中断，未标记完成" else value
    }

    fun clearRole(context: Context, role: String) {
        val editor = prefs(context).edit()
        for (kind in listOf("day", "week")) editor.remove("status:$role:$kind").remove("done:$role:$kind")
        editor.remove("attempt:$role").commit()
        changes.value += 1
    }

    private fun publish(context: Context, role: String, period: Period, text: String, completed: Boolean = false) {
        val editor = prefs(context).edit().putString("status:$role:${period.kind}", "${period.start} · $text")
        if (completed) editor.putString("done:$role:${period.kind}", period.key)
        check(editor.commit()) { "周期归纳检查点保存失败" }
        changes.value += 1
    }

    private data class Input(
        val period: Period, val events: List<SharedTimelineEvent>, val eligibleCount: Int,
        val memories: List<MemoryEntry>, val eligibleMemoryCount: Int,
        val rawAnchorIds: Set<String>,
    )

    private fun excerpt(body: String, limit: Int): String = if (body.length <= limit) body else
        body.take(limit / 2) + "【中间原文未提供】" + body.takeLast(limit / 2)

    private fun recordLine(memory: MemoryEntry): String =
        "[来源=${memory.sourceIds().joinToString(",")}] ${excerpt(memory.content, 320)}"

    private fun eventLine(event: SharedTimelineEvent, limit: Int, zone: ZoneId): String =
        "[id=${event.id}@${event.revision}][${memoryLocalTime(event.occurredAt, zone)}][${event.evidenceKind}][${event.channel}] ${event.speaker}：${excerpt(event.evidenceContent, limit)}"

    private fun periodCharacterBudget(period: Period): Int = if (period.kind == "day") 24_000 else 36_000

    /** Reuse extracted records, but never trust a summary as independent evidence.
     * Every offered record must have live original sources within this period. */
    internal fun selectLayeredRecords(
        memories: List<MemoryEntry>, events: List<SharedTimelineEvent>, period: Period, zone: ZoneId,
    ): Pair<List<MemoryEntry>, Int> {
        val byId = events.associateBy { it.id }
        val eligible = memories.filter { memory ->
            val ids = memory.sourceIds().distinct()
            memory.perspective == MemoryPerspective.Record &&
                !memory.slot.startsWith("周期归纳:week:") &&
                (period.kind == "week" || !memory.slot.startsWith("周期归纳:")) &&
                ids.size in 1..6 && ids.all { id ->
                    byId[id]?.let { event ->
                        memory.sourceRevisions[id] == event.revision
                    } == true
                }
        }.distinctBy { it.id }
        val ranked = eligible.sortedWith(compareByDescending<MemoryEntry> {
            period.kind == "week" && it.slot.startsWith("周期归纳:day:")
        }.thenByDescending { it.strength }.thenByDescending { it.occurredAt ?: it.createdAt })
        val ordered = memoryTemporalCoverage(ranked, period.range(zone),
            if (period.kind == "day") 72 else 108,
            { it.occurredAt ?: it.createdAt }, MemoryEntry::id) {
            if (period.kind == "week" && it.slot.startsWith("周期归纳:day:")) 100 else it.strength
        }
        val anchors = linkedSetOf<String>()
        val priorityOrder = if (period.kind == "week")
            ordered.filter { it.slot.startsWith("周期归纳:day:") } + ordered.filterNot { it.slot.startsWith("周期归纳:day:") }
        else ordered
        // Reserve room for raw experiences that the extractor did not select.
        var remaining = periodCharacterBudget(period) * 3 / 5
        val selected = priorityOrder.filter { memory ->
            val ids = memory.sourceIds()
            val cost = recordLine(memory).length + 1 +
                ids.filterNot(anchors::contains).sumOf { eventLine(byId.getValue(it), 160, zone).length + 1 }
            if (cost > remaining || (anchors + ids).size > (if (period.kind == "day") 96 else 144)) false
            else { anchors.addAll(ids); remaining -= cost; true }
        }
        return selected.sortedBy { it.occurredAt ?: it.createdAt } to eligible.size
    }

    /** One background request when either closed period has enough real material.
     * Daily and weekly share a call when due together. No whole-history billing on
     * upgrade; a stopped app checks the latest completed calendar periods. */
    suspend fun maintain(context: Context, role: String, now: Instant, protected: () -> Set<String>) {
        if (role.isBlank() || role.startsWith("resident:")) return
        val zone = ZoneId.systemDefault()
        val storage = prefs(context)
        val due = closedPeriods(now, zone).filter { storage.getString("done:$role:${it.kind}", null) != it.key }
        if (due.isEmpty()) return
        val attemptKey = "attempt:$role"
        val lastAttempt = storage.getString(attemptKey, null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (lastAttempt != null && !lastAttempt.isAfter(now) && Duration.between(lastAttempt, now) < Duration.ofHours(20)) return
        val protectedIds = protected()
        val records = LuluRepositories.memory.snapshot(role).filter { MemoryValidityStore.isActive(it.id) }
        val inputs = due.mapNotNull { period ->
            val range = period.range(zone)
            // Never bypass the user's recent-turn protection. If a closed period
            // still overlaps protected turns, leave it pending, not falsely done.
            val events = RawTimelineMemoryRecall.liveEvents(role, range = range)
                .filter { it.occurredAt < range.second && it.occurredAt <= now &&
                    it.source !in setOf("online-awareness", "background-awareness") &&
                    it.evidenceKind in setOf(EventEvidenceKind.UserStatement, EventEvidenceKind.CharacterStatement,
                        EventEvidenceKind.Observation, EventEvidenceKind.ToolResult) }
            if (events.any { it.id in protectedIds }) {
                publish(context, role, period, "等待近期保护窗口移出")
                return@mapNotNull null
            }
            val count = events.size
            val distinctDays = events.map { it.occurredAt.atZone(zone).toLocalDate() }.distinct().size
            if (count < 2 || (period.kind == "week" && distinctDays < 2)) {
                publish(context, role, period, "可归纳事件不足；未调用模型，原文保留", completed = true)
                return@mapNotNull null
            }
            val (layered, eligibleMemoryCount) = selectLayeredRecords(records, events, period, zone)
            val sourceIds = layered.flatMapTo(hashSetOf()) { it.sourceIds() }
            val candidates = events.filterNot { it.id in sourceIds }.sortedByDescending { it.occurredAt }
            val remainingChars = (periodCharacterBudget(period) -
                layered.sumOf { recordLine(it).length + 1 } -
                events.filter { it.id in sourceIds }.sumOf { eventLine(it, 160, zone).length + 1 }).coerceAtLeast(0)
            var limit = (if (period.kind == "day") 32 else 48) * (if (layered.isEmpty()) 2 else 1)
            var selected: List<SharedTimelineEvent>
            while (true) {
                selected = memoryTemporalCoverage(candidates, range, limit,
                    SharedTimelineEvent::occurredAt, SharedTimelineEvent::id) { event ->
                    when (event.evidenceKind) {
                        EventEvidenceKind.UserStatement -> 3
                        EventEvidenceKind.ToolResult -> 2
                        EventEvidenceKind.Observation -> 1
                        else -> 0
                    }
                }
                val chars = selected.sumOf { eventLine(it, 360, zone).length + 1 }
                if (chars <= remainingChars || limit == 0) break
                // Re-project across the whole time range instead of chopping the tail.
                limit = minOf(limit - 1, (selected.size.toLong() * remainingChars / chars).toInt())
            }
            val rawAnchorIds = selected.mapTo(hashSetOf()) { it.id }
            val offered = events.filter { it.id in sourceIds || it.id in rawAnchorIds }
            Input(period, offered, count, layered, eligibleMemoryCount, rawAnchorIds)
        }
        if (inputs.isEmpty()) return
        val connection = MemoryModelRuntime.extractionConnection()
        if (connection == null) {
            inputs.forEach { publish(context, role, it.period, "待配置后台记忆提取模型") }
            return
        }
        val evidence = inputs.joinToString("|") { input ->
            input.period.key + ":" + input.events.joinToString(",") { "${it.id}@${it.revision}" } +
                ":" + input.memories.joinToString(",") { "${it.id}:${it.content.hashCode()}" }
        }
        if (!BackgroundModelRequestBudget.claim(context, role, "记忆维护", "周期经历归纳", now, evidence)) return
        check(storage.edit().putString(attemptKey, now.toString()).commit()) { "周期归纳尝试未能保存" }
        running.add(role)
        try {
            inputs.forEach { publish(context, role, it.period,
                "正在分层归纳：记忆 ${it.memories.size}/${it.eligibleMemoryCount} · 原始来源 ${it.events.size}/${it.eligibleCount}") }
            val facts = inputs.joinToString("\n\n") { input ->
                "【period=${input.period.key}；${input.period.label}；${input.period.start} 至 ${input.period.end.minusDays(1)}；分层记忆 ${input.memories.size}/${input.eligibleMemoryCount}；原始来源 ${input.events.size}/${input.eligibleCount}，不能声称覆盖全部】\n" +
                    "【已有提取记忆/日小结（派生线索，不能替代原始证据）】\n" +
                    input.memories.joinToString("\n", transform = ::recordLine) +
                    "\n【对应原始来源及补充经历】\n" +
                    input.events.joinToString("\n") { event ->
                        eventLine(event, if (event.id in input.rawAnchorIds) 360 else 160, zone)
                    }
            }
            val reply = LuluAiServices.gateway.generate(
                characterId = role, facts = facts,
                instruction = """
                    按每个提供的 period 分别归纳本人真实可见的历史经历，目的是未来按话题和时间回忆，而不是记录新事实。
                    每个 period 返回一个对象，格式 {"periods":[{"period":"原样复制period","items":[{"topic":"具体主题","content":"带日期、人物、具体经历、条件与可确认的结果","sourceEventIds":["真实id1","真实id2"]}]}]}。
                    日小结最多8条，周大结最多10条；按重要主题归纳而不是凑数量，无值得跨事件串联的真实内容可返回 items=[]。已有提取记忆和日小结只是索引线索，必须核对提供的原始来源；若原文节选不足以支持某个细节，省略该细节。每条引用2至6个直接支持内容的不同事件ID，只能属于该 period，不可编造。
                    周归纳优先综合已有日小结，再由普通提取记忆和补充原文填补空白；每条至少有两个不同日期的事件，关注跨日延续、变化、重复经历和未解决的事，不重复逐日摘要。
                    日归纳关注同日不同事件之间有证据的联系，不按时间接近擅自推断因果。保留用户原话是陈述、角色说法是表达、真实工具回执才是执行结果的区别。
                    不把愿望、计划、主观印象、假设、虚构故事写成事实，不推断睡着、学习完成、满意或人格变化；不改变任何核心记忆、偏好或任务状态。
                    只能归纳实际收到的证据，不说本日/周只发生了这些事情；没有足够证据就留空。仅返回完整 JSON。
                """.trimIndent(), source = "记忆维护", title = "周期经历归纳",
                maxTokens = 6_000, contextMode = CompanionContextMode.Isolated,
                connectionOverride = connection,
            ).getOrThrow()
            val parsed = parse(reply.text, inputs.associate { it.period.key to it.events }, zone)
            // Revalidate the complete offered source set, not only returned IDs.
            // A withdrawn correction can invalidate the model's interpretation.
            val currentRecords = LuluRepositories.memory.snapshot(role).associateBy { it.id }
            inputs.forEach { input ->
                check(input.memories.all { currentRecords[it.id] == it && MemoryValidityStore.isActive(it.id) }) {
                    "归纳期间提取记忆已变化；保留待重试"
                }
                val latest = RawTimelineMemoryRecall.liveEvents(role, range = input.period.range(zone))
                    .associateBy { it.id }
                check(input.events.all { latest[it.id] == it }) { "归纳期间原始证据已变化；保留待重试" }
            }
            for (input in inputs) {
                val items = parsed.getValue(input.period.key)
                for (item in items) {
                    val sources = item.events
                    val key = UUID.nameUUIDFromBytes(("period:$role:${input.period.key}:" +
                        sources.map { it.id }.sorted().joinToString("|")).toByteArray(Charsets.UTF_8)).toString()
                    // Same period + same sources has a deterministic identity;
                    // retry after partial commit cannot multiply memories.
                    check(LuluRepositories.memory.upsertPeriod(MemoryEntry(
                        id = "period-$key", characterId = role,
                        content = "【${input.period.label} ${input.period.start}~${input.period.end.minusDays(1)}】${item.topic}：${item.content}",
                        kind = MemoryKind.Timeline,
                        source = "timeline-events:" + sources.joinToString("|") { it.id },
                        occurredAt = sources.maxOf { it.occurredAt }, createdAt = now,
                        strength = 5, pinned = false, canRecallProactively = true, tier = MemoryTier.Episode,
                        subject = item.topic, slot = "周期归纳:${input.period.key}",
                        sourceRevisions = sources.associate { it.id to it.revision },
                    ))) { "归纳来源已撤回或修订" }
                }
                val persisted = memoriesWithLiveSources(
                    LuluRepositories.memory.snapshot(role).filter {
                        it.slot == "周期归纳:${input.period.key}" && MemoryValidityStore.isActive(it.id)
                    },
                    role,
                ).size
                publish(context, role, input.period,
                    "已分层归纳：记忆 ${input.memories.size}/${input.eligibleMemoryCount} · 原始来源 ${input.events.size}/${input.eligibleCount}（有限覆盖）；当前有效小结 $persisted 条", completed = true)
            }
        } catch (cancelled: CancellationException) {
            inputs.filter { storage.getString("done:$role:${it.period.kind}", null) != it.period.key }
                .forEach { publish(context, role, it.period, "中断；原始证据保留") }
            throw cancelled
        } catch (_: Exception) {
            inputs.filter { storage.getString("done:$role:${it.period.kind}", null) != it.period.key }
                .forEach { publish(context, role, it.period, "归纳未完成（模型、格式或来源变化）；保留原文，按周期退避") }
        } finally {
            running.remove(role)
            changes.value += 1
        }
    }

    internal data class Summary(val topic: String, val content: String, val events: List<SharedTimelineEvent>)

    /** Reject malformed, hallucinated, cross-period and duplicate source groups. */
    internal fun parse(raw: String, offered: Map<String, List<SharedTimelineEvent>>,
        zone: ZoneId): Map<String, List<Summary>> {
        val root = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        val periods = root.getJSONArray("periods")
        val result = linkedMapOf<String, List<Summary>>()
        for (i in 0 until periods.length()) {
            val obj = periods.getJSONObject(i)
            val key = obj.getString("period")
            val sources = offered[key]?.associateBy { it.id } ?: error("未提供的周期")
            check(key !in result)
            val items = obj.getJSONArray("items")
            check(items.length() <= (if (key.startsWith("week:")) 10 else 8))
            val groups = hashSetOf<Set<String>>()
            result[key] = (0 until items.length()).map { index ->
                val item = items.getJSONObject(index)
                val topic = item.getString("topic").trim()
                val content = item.getString("content").trim()
                check(topic.isNotBlank() && topic.length <= 100 && content.isNotBlank() && content.length <= 1200)
                val ids = item.getJSONArray("sourceEventIds")
                val events = (0 until ids.length()).map { n ->
                    val rawId = ids.getString(n)
                    sources[rawId] ?: sources.values.singleOrNull { "${it.id}@${it.revision}" == rawId }
                        ?: error("无效的归纳证据")
                }
                check(events.size in 2..6 && events.map { it.id }.distinct().size == events.size)
                check(groups.add(events.mapTo(hashSetOf()) { it.id }))
                if (key.startsWith("week:")) check(events.map { it.occurredAt.atZone(zone).toLocalDate() }.distinct().size >= 2)
                Summary(topic, content, events.sortedBy { it.occurredAt })
            }
        }
        check(result.keys == offered.keys) { "缺少周期归纳结果" }
        return result
    }
}
