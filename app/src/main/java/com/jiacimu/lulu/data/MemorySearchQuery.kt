package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryPerspective
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

private val memoryFieldPrefix = Regex("(?m)^(当前输入|当前场景|近期上下文|拟采取行动|任务意图|用户本轮|本轮用户)[：:]")
private val memoryNonWord = Regex("[^\\p{L}\\p{N}]+")
private val memoryWordSeparator = Regex("\\s+")
private val memoryStopWords = setOf("当前", "输入", "用户", "角色", "场景", "上下", "下文", "近期", "记忆", "记得", "之前", "上个", "个月", "什么", "这个", "那个", "我们", "事情", "时候", "知道", "可以", "需要", "一下", "今天", "昨天", "以前", "现在", "你说", "的话")

internal fun memorySearchTerms(text: String): Set<String> {
    val normalized = text.lowercase()
        .replace(memoryFieldPrefix, "")
        .replace(memoryNonWord, " ")
    return buildSet {
        normalized.splitToSequence(memoryWordSeparator).filter { it.length >= 2 }.forEach { token ->
            add(token)
            if (token.any { it.code > 127 }) {
                for (start in 0 until token.length - 1) add(token.substring(start, start + 2))
                for (start in 0 until token.length - 2) add(token.substring(start, start + 3))
            }
        }
        removeAll(memoryStopWords)
    }
}

/**
 * Bounded, thread-safe memoization for the expensive Regex + Chinese 2/3-gram
 * tokenization used by lifetime memory/timeline recall.
 *
 * The map key carries the owner, record id and (for timeline events) revision.
 * A hit is accepted only when every source field is exactly equal to the
 * cached source, so a revision that forgot to bump a version can never return
 * stale terms. Deleted records are pruned from the owner's full snapshot by
 * [retainMemories]/[retainEvents]; even before pruning, a deleted record is
 * absent from the caller's candidate list and therefore cannot be recalled.
 * This is process-local derived data only: no persisted format changes.
 */
internal class BoundedMemorySearchTermCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxWeight: Int = DEFAULT_MAX_WEIGHT,
) {
    private data class Key(
        val namespace: String,
        val ownerId: String,
        val id: String,
        val revision: Long,
    )

    private data class Entry(
        val sourceParts: List<String>,
        val text: String,
        val terms: Set<String>,
        val weight: Int,
    )

    private val entries = LinkedHashMap<Key, Entry>(256, 0.75f, true)
    private var totalWeight = 0

    /** Returns the exact searchable text and its terms for [memory]. */
    fun memoryTextAndTerms(memory: MemoryEntry): Pair<String, Set<String>> {
        val parts = listOf(memory.subject, memory.slot, memory.sceneKey, memory.content)
        val entry = getOrPut(Key(MEMORY_NAMESPACE, memory.characterId, memory.id, 0L), parts) {
            parts.joinToString(" ")
        }
        return entry.text to entry.terms
    }

    fun memoryContentTerms(memory: MemoryEntry): Set<String> =
        getOrPut(
            Key(MEMORY_CONTENT_NAMESPACE, memory.characterId, memory.id, 0L),
            listOf(memory.content),
        ) { memory.content }.terms

    fun eventTerms(event: SharedTimelineEvent): Set<String> =
        getOrPut(
            Key(EVENT_NAMESPACE, event.characterId, event.id, event.revision),
            listOf(event.content),
        ) { event.content }.terms

    fun eventEvidenceTerms(event: SharedTimelineEvent): Set<String> {
        val label = event.evidenceLabel
        return getOrPut(
            Key(EVENT_EVIDENCE_NAMESPACE, event.characterId, event.id, event.revision),
            listOf(event.channel, event.speaker, label, event.content),
        ) { "${event.channel} ${event.speaker} [$label] ${event.content}" }.terms
    }

    /** Overlap cannot contain a term absent from lowercase raw text:
     * normalization only removes field prefixes/splits on punctuation and
     * tokenization takes contiguous substrings. A failed preflight is not an
     * index hit and cannot reject affect, exact-topic or date-only matches. */
    fun eventTermsForOverlap(event: SharedTimelineEvent, queryTerms: Set<String>): Set<String> {
        val key = Key(EVENT_NAMESPACE, event.characterId, event.id, event.revision)
        val parts = listOf(event.content)
        synchronized(entries) {
            entries[key]?.takeIf { it.sourceParts == parts }?.let { return it.terms }
        }
        val lowercase = event.content.lowercase()
        if (queryTerms.none(lowercase::contains)) return emptySet()
        return getOrPut(key, parts) { event.content }.terms
    }

    /** Drops cached terms for memories that no longer exist for [ownerId]. */
    fun retainMemories(ownerId: String, liveIds: Set<String>) {
        retain(ownerId, liveIds, setOf(MEMORY_NAMESPACE, MEMORY_CONTENT_NAMESPACE))
    }

    /** Drops cached terms for timeline events that no longer exist for [ownerId]. */
    fun retainEvents(ownerId: String, liveIds: Set<String>) {
        retain(ownerId, liveIds, setOf(EVENT_NAMESPACE, EVENT_EVIDENCE_NAMESPACE))
    }

    internal fun clear() {
        synchronized(entries) {
            entries.clear()
            totalWeight = 0
        }
    }

    internal fun size(): Int = synchronized(entries) { entries.size }

    private fun retain(ownerId: String, liveIds: Set<String>, namespaces: Set<String>) {
        synchronized(entries) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (key, entry) = iterator.next()
                if (key.ownerId == ownerId && key.namespace in namespaces && key.id !in liveIds) {
                    iterator.remove()
                    totalWeight -= entry.weight
                }
            }
        }
    }

    private fun getOrPut(key: Key, sourceParts: List<String>, buildText: () -> String): Entry {
        synchronized(entries) {
            entries[key]?.takeIf { it.sourceParts == sourceParts }?.let { return it }
        }

        // Tokenize outside the lock so concurrent recalls are not serialized
        // behind Regex/n-gram work. Duplicate computation under a race is
        // harmless: the exact-source check below prevents stale publication.
        val text = buildText()
        val terms = java.util.Collections.unmodifiableSet(LinkedHashSet(memorySearchTerms(text)))
        val weight = text.length + sourceParts.sumOf(String::length) +
            terms.sumOf { it.length + TERM_OVERHEAD }
        val computed = Entry(sourceParts, text, terms, weight)
        if (weight > maxWeight || maxEntries <= 0) return computed

        synchronized(entries) {
            entries[key]?.takeIf { it.sourceParts == sourceParts }?.let { return it }
            entries.remove(key)?.let { totalWeight -= it.weight }
            entries[key] = computed
            totalWeight += weight
            val iterator = entries.entries.iterator()
            while ((entries.size > maxEntries || totalWeight > maxWeight) && iterator.hasNext()) {
                val eldest = iterator.next()
                // The just-inserted entry is most-recently-used; with a
                // positive entry bound it is evicted only if it alone is
                // over the weight bound, which was handled above.
                iterator.remove()
                totalWeight -= eldest.value.weight
            }
            return entries[key] ?: computed
        }
    }

    companion object {
        // Enough for several thousand lifetime records while keeping the
        // derived strings/sets to a phone-appropriate, hard-bounded cache.
        private const val DEFAULT_MAX_ENTRIES = 4_096
        private const val DEFAULT_MAX_WEIGHT = 8_000_000
        private const val TERM_OVERHEAD = 16
        private const val MEMORY_NAMESPACE = "memory"
        private const val MEMORY_CONTENT_NAMESPACE = "memory-content"
        private const val EVENT_NAMESPACE = "event"
        private const val EVENT_EVIDENCE_NAMESPACE = "event-evidence"
    }
}

internal object MemorySearchTermCache {
    private val shared = BoundedMemorySearchTermCache()

    fun memoryTextAndTerms(memory: MemoryEntry): Pair<String, Set<String>> =
        shared.memoryTextAndTerms(memory)

    fun memoryContentTerms(memory: MemoryEntry): Set<String> =
        shared.memoryContentTerms(memory)

    fun eventTerms(event: SharedTimelineEvent): Set<String> = shared.eventTerms(event)

    fun eventEvidenceTerms(event: SharedTimelineEvent): Set<String> = shared.eventEvidenceTerms(event)

    fun eventTermsForOverlap(event: SharedTimelineEvent, queryTerms: Set<String>): Set<String> =
        shared.eventTermsForOverlap(event, queryTerms)

    fun retainMemories(ownerId: String, liveIds: Set<String>) =
        shared.retainMemories(ownerId, liveIds)

    fun retainEvents(ownerId: String, liveIds: Set<String>) =
        shared.retainEvents(ownerId, liveIds)

    internal fun clear() = shared.clear()
    internal fun size(): Int = shared.size()
}

internal fun memoryTemporalQuery(query: String): String = query.lineSequence().lastOrNull {
    Regex("^(当前输入|用户本轮|本轮用户|这一刻用户|用户刚刚)[：:]").containsMatchIn(it)
}?.replaceFirst(Regex("^[^：:]+[：:]"), "") ?: query

/** Retrieval intent only; never a claim that an old record was true or still applies.
 * Inspect the literal current input rather than historical context carried in the prompt. */
internal fun historicalMemoryQuery(query: String, now: Instant = Instant.now()): Boolean {
    val literal = memoryTemporalQuery(query)
    // Structured prompts without an actual user utterance cannot reopen old facts.
    if (literal == query && query.lineSequence().any {
            it.startsWith("当前场景：") || it.startsWith("近期上下文：") || it.startsWith("任务意图：")
        }) return false
    val period = memoryTimeRange(literal, now)
    if (period != null && period.second <= now) return true
    val retrospective = Regex("以前|之前|过去|曾经|最初|原先|那时|当时|上次|历来|变化|变迁|怎么变|如何变|改过")
    val question = Regex("记得|回忆|回顾|什么|怎么|怎样|如何|哪|是否|吗|呢|[？?]|变化|变迁")
    return retrospective.containsMatchIn(literal) && question.containsMatchIn(literal)
}

private val calendarDate = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})[日号]""")
private val isoDate = Regex("""\d{4}-\d{2}-\d{2}""")
private val daysAgo = Regex("""(\d{1,3})天前""")
private val weekDay = Regex("""(上上周|上上星期|上周|上星期|这周|本周|这个星期)([一二三四五六日天])""")
private val weeksAgo = Regex("""(\d{1,3})个?(?:周|星期)前""")
private val monthsAgo = Regex("""(\d{1,3})个?月前""")
private val calendarMonth = Regex("""(?:(\d{4})年)?(\d{1,2})月(?:份)?(?![\d日号])""")
private val clockTime = Regex("""(?<!\d)(\d{1,2})(?:[:：](\d{2})|(?:点|时)(?:(\d{1,2})分?|半)?)(?!\d)""")
private val morning = Regex("早上|上午|清晨|今早|昨早")
private val evening = Regex("晚上|夜里|昨晚|昨夜|今晚|夜间|夜晚")

internal fun memoryTimeRange(
    query: String, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
): Pair<Instant, Instant>? {
    val focused = memoryTemporalQuery(query)
    val today = now.atZone(zone).toLocalDate()
    val yesterday = today.minusDays(1)
    val weekStart = today.minusDays((today.dayOfWeek.value - 1).toLong())
    val month = YearMonth.from(today)
    val exact = isoDate.find(focused)?.value?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?: calendarDate.find(focused)?.destructured?.let { (year, monthNumber, day) ->
            val date = runCatching {
                LocalDate.of(year.toIntOrNull() ?: today.year, monthNumber.toInt(), day.toInt())
            }.getOrNull()
            if (date != null && year.isBlank() && date > today) date.minusYears(1) else date
        }
    val weekday = weekDay.find(focused)?.destructured?.let { (week, weekday) ->
        val offset = when { week.startsWith("上上") -> 14L; week.startsWith("上") -> 7L; else -> 0L }
        val number = "一二三四五六日".indexOf(if (weekday == "天") '日' else weekday.single())
        weekStart.minusDays(offset).plusDays(number.toLong())
    }
    val day = exact ?: weekday ?: when {
        "大前天" in focused -> yesterday.minusDays(2)
        "前天" in focused -> yesterday.minusDays(1)
        listOf("昨天", "昨晚", "昨夜", "昨早").any(focused::contains) -> yesterday
        listOf("今天", "今早", "今晚").any(focused::contains) -> today
        else -> daysAgo.find(focused)?.groupValues?.get(1)?.toLongOrNull()?.let(today::minusDays)
    }
    if (day != null) {
        val clock = clockTime.find(focused)
        val hour = clock?.groupValues?.get(1)?.toIntOrNull()
        val minute = clock?.let {
            it.groupValues[2].toIntOrNull() ?: it.groupValues[3].toIntOrNull()
                ?: if (it.value.endsWith("半")) 30 else 0
        } ?: 0
        val afternoon = "凌晨" !in focused && ("下午" in focused || evening.containsMatchIn(focused))
        val normalizedHour = hour?.let { if (afternoon && it in 1..11) it + 12 else it }
        if (normalizedHour != null && normalizedHour in 0..23 && minute in 0..59) {
            val clockDay = if ("凌晨" in focused && evening.containsMatchIn(focused)) day.plusDays(1) else day
            val start = clockDay.atTime(normalizedHour, minute).atZone(zone)
            val end = if (clock!!.groupValues.drop(2).any(String::isNotBlank) || clock.value.endsWith("半"))
                start.plusMinutes(1) else start.plusHours(1)
            return start.toInstant() to end.toInstant()
        }
        val (start, end) = when {
            evening.containsMatchIn(focused) -> day.atTime(18, 0) to day.plusDays(1).atTime(6, 0)
            "凌晨" in focused -> day.atStartOfDay() to day.atTime(6, 0)
            morning.containsMatchIn(focused) -> day.atTime(6, 0) to day.atTime(12, 0)
            "下午" in focused -> day.atTime(12, 0) to day.atTime(18, 0)
            else -> day.atStartOfDay() to day.plusDays(1).atStartOfDay()
        }
        return start.atZone(zone).toInstant() to end.atZone(zone).toInstant()
    }
    val explicitMonth = calendarMonth.find(focused)?.destructured?.let { (year, number) ->
        runCatching {
            val value = YearMonth.of(year.toIntOrNull() ?: today.year, number.toInt())
            if (year.isBlank() && value > month) value.minusYears(1) else value
        }.getOrNull()
    }
    val relativeMonth = monthsAgo.find(focused)?.groupValues?.get(1)?.toLongOrNull()?.let(month::minusMonths)
    val relativeWeek = weeksAgo.find(focused)?.groupValues?.get(1)?.toLongOrNull()?.let { weekStart.minusWeeks(it) }
    val (start, end) = when {
        relativeMonth != null -> relativeMonth.atDay(1) to relativeMonth.plusMonths(1).atDay(1)
        explicitMonth != null -> explicitMonth.atDay(1) to explicitMonth.plusMonths(1).atDay(1)
        relativeWeek != null -> relativeWeek to relativeWeek.plusWeeks(1)
        "上上个月" in focused -> month.minusMonths(2).atDay(1) to month.minusMonths(1).atDay(1)
        "上上周" in focused || "上上星期" in focused -> weekStart.minusWeeks(2) to weekStart.minusWeeks(1)
        "上个月" in focused -> month.minusMonths(1).atDay(1) to month.atDay(1)
        "这个月" in focused || "本月" in focused -> month.atDay(1) to month.plusMonths(1).atDay(1)
        "上周" in focused || "上星期" in focused -> weekStart.minusDays(7) to weekStart
        "这周" in focused || "本周" in focused -> weekStart to weekStart.plusDays(7)
        listOf("近三天", "最近三天", "这三天", "前几天", "这几天", "最近几天").any(focused::contains) ->
            today.minusDays(3) to today.plusDays(1)
        else -> return null
    }
    return start.atStartOfDay(zone).toInstant() to end.atStartOfDay(zone).toInstant()
}

internal fun Pair<Instant, Instant>.includes(moment: Instant): Boolean =
    moment >= first && moment < second

/**
 * Observed revision interval, NOT a claimed real-world validity interval.
 * No boundary is invented for undated imports or backdated/corrected assertions.
 */
internal fun observedRevisionOverlaps(
    old: MemoryEntry, replacement: MemoryEntry, period: Pair<Instant, Instant>,
): Boolean {
    val from = old.occurredAt ?: return false
    val to = replacement.occurredAt ?: return false
    return old.id != replacement.id && old.characterId == replacement.characterId &&
        old.kind == MemoryKind.Fact && replacement.kind == MemoryKind.Fact &&
        from < to && from < period.second && to > period.first
}

/** A broad historical question needs the entire requested period, not only its tail. */
internal fun isMemoryPeriodOverview(query: String): Boolean =
    Regex("做了?什么|聊了?什么|聊过什么|发生了?什么|有什么事|干了?什么|记得吗|还记得|没完成|未完成|没做完|说过什么|答应")
        .containsMatchIn(memoryTemporalQuery(query))

/** One deterministic time index projection, shared by summary and original-evidence retrieval. */
internal fun <T> memoryTemporalCoverage(
    ranked: List<T>, range: Pair<Instant, Instant>, limit: Int,
    occurredAt: (T) -> Instant, id: (T) -> String,
    anchorPriority: (T) -> Int = { 0 },
): List<T> {
    if (limit <= 0 || ranked.isEmpty()) return emptyList()
    if (ranked.size <= limit) return ranked.sortedBy(occurredAt)
    val slices = minOf(limit, 12).coerceAtLeast(1)
    val minutes = Duration.between(range.first, range.second).toMinutes().coerceAtLeast(1)
    val groups = ranked.groupBy { item ->
        val offset = Duration.between(range.first, occurredAt(item)).toMinutes().coerceIn(0, minutes - 1)
        ((offset * slices) / minutes).toInt().coerceIn(0, slices - 1)
    }
    // Every nonempty time slice retains at least one real source before spare
    // places are filled by relevance. Time never licenses a fabricated event.
    val anchors = groups.toSortedMap().values.mapNotNull { slice -> slice.maxByOrNull(anchorPriority) }
    return (anchors + ranked).distinctBy(id).take(limit).sortedBy(occurredAt)
}

/** Literal and synonymous search hints. The role interprets the returned words in context. */
internal class MemoryAffectCue private constructor(
    private val synonyms: Set<String>,
    private val speaker: Speaker,
) {
    private enum class Speaker { Owner, Character, Any }

    private fun matches(text: String): Boolean = synonyms.any(text::contains)

    fun matches(memory: MemoryEntry): Boolean =
        memory.kind == MemoryKind.Emotion && matches(memory.content) && when (speaker) {
            Speaker.Any -> true
            Speaker.Character -> memory.perspective == MemoryPerspective.Subjective ||
                SharedExperienceTimeline.eventsByIds(memory.characterId, memory.sourceIds())
                    .any { matches(it) }
            Speaker.Owner -> memory.perspective == MemoryPerspective.Record &&
                (memory.sourceIds().isEmpty() || SharedExperienceTimeline.eventsByIds(memory.characterId, memory.sourceIds())
                    .any { matches(it) })
        }

    fun matches(event: SharedTimelineEvent): Boolean {
        if (!matches(event.content)) return false
        if (speaker != Speaker.Character && event.isUserMemoryStatement() &&
            (speaker == Speaker.Owner || "我" in event.content)) return true
        if (speaker == Speaker.Owner || !event.isOwnSubjectiveMemorySource()) return false
        if (event.source == "presence") {
            return matches(event.content.substringAfter("心情：", event.content).substringBefore('；')) ||
                matches(event.content.substringAfter("心声：", ""))
        }
        return selfExpression.findAll(event.content).any { matches(it.value) }
    }

    companion object {
        private val vocabulary = listOf(
            setOf("生气", "愤怒", "恼火", "气恼", "火大", "发火", "窝火", "气坏", "气得", "来气", "不爽"),
            setOf("难过", "伤心", "悲伤", "失落", "沮丧", "委屈", "心酸"),
            setOf("开心", "高兴", "快乐", "喜悦", "欢喜", "兴奋", "雀跃"),
            setOf("担心", "焦虑", "紧张", "忐忑", "不安", "害怕", "恐惧"),
            setOf("吃醋", "嫉妒"),
            setOf("惊讶", "震惊", "吃惊", "诧异"),
        )

        private val selfExpression = Regex("我[^，。！？；]{0,20}")
        private val historicalCue = Regex("之前|以前|过去|上次|有一次|那一次|那次|那天|当时|曾经|刚才|刚刚|记得")

        fun from(query: String, dated: Boolean = false): MemoryAffectCue? {
            val literal = memoryTemporalQuery(query)
            if (!dated && !historicalCue.containsMatchIn(literal)) return null
            val match = vocabulary.firstOrNull { words -> words.any(literal::contains) } ?: return null
            val cueAt = match.minOf { literal.indexOf(it).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }
            val prefix = literal.substring(0, cueAt).takeLast(18)
            val you = prefix.lastIndexOf('你')
            val me = prefix.lastIndexOf('我')
            val speaker = when {
                you > me -> Speaker.Character
                me > you -> Speaker.Owner
                else -> Speaker.Any
            }
            return MemoryAffectCue(match, speaker)
        }
    }
}

/** Searches evidence directly so a failed extractor cannot hide an older relevant event. */
internal object RawTimelineMemoryRecall {
    private val timeQuestion = Regex("""^([\p{L}\p{N}]{2,16}?)(?:是)?(?:什么时候|什么时间|几点)[吗呢呀？?]*$""")
    private val overview = Regex("做了?什么|聊了?什么|聊过什么|发生了?什么|有什么事|干了?什么|记得吗|还记得|没完成|未完成|没做完|说过什么|答应")
    private val recallFillerTerms = setOf(
        "你还", "还记", "记得", "得我", "们之", "之前", "以前", "那个", "那顿", "那天", "那次",
        "有没有", "没有", "什么", "事情", "东西", "吗", "呢", "啊", "吧", "我们", "咱们",
        "昨天", "前天", "大前", "前几", "这几", "最近", "完成", "没完", "未完",
    )

    fun liveEvents(
        characterId: String, excluded: Set<String> = emptySet(),
        range: Pair<Instant, Instant>? = null,
    ): List<SharedTimelineEvent> {
        val candidates = SharedExperienceTimeline.rawRecallEvents(characterId, range)
        // A full candidate snapshot is authoritative for deletion pruning.
        // A ranged lookup must not evict valid out-of-range terms.
        if (range == null) MemorySearchTermCache.retainEvents(characterId,
            candidates.mapTo(hashSetOf(), SharedTimelineEvent::id))
        val live = LuluRepositories.memory.filterRawRecall(
            SharedExperienceTimeline.withoutRecalledGroupSpeech(candidates).filter {
                it.id !in excluded && DigitalLifeProfileStore.allowsTimestamp(characterId, it.occurredAt)
            })
        val liveIds = live.mapTo(mutableSetOf(), SharedTimelineEvent::id)
        return live.filter { event -> event.presenceParentEventId()?.let(liveIds::contains) != false }
    }

    /** Exact revalidation of already selected sources without a lifetime scan. */
    internal fun matchesLiveSnapshot(characterId: String, events: List<SharedTimelineEvent>,
        excluded: Set<String>): Boolean {
        if (events.isEmpty()) return true
        val ids = events.map { it.id } + events.mapNotNull { it.presenceParentEventId() }
        val candidates = SharedExperienceTimeline.eventsByIds(characterId, ids.distinct())
        val live = LuluRepositories.memory.filterRawRecall(
            SharedExperienceTimeline.withoutRecalledGroupSpeech(candidates).filter {
                it.id !in excluded && DigitalLifeProfileStore.allowsTimestamp(characterId, it.occurredAt)
            }).associateBy { it.id }
        return events.all { event ->
            event.characterId == characterId && live[event.id] == event &&
                event.presenceParentEventId()?.let { it in live } != false
        }
    }

    fun find(characterId: String, query: String, limit: Int = 16): List<SharedTimelineEvent> =
        find(query, liveEvents(characterId,
            range = memoryTimeRange(RelevantMemoryRecall.focusQuery(query))?.let { range ->
                if (Duration.between(range.first, range.second).toMinutes() == 1L)
                    range.first.minusSeconds(900) to range.second.plusSeconds(900) else range
            }), limit)

    fun find(
        query: String, live: List<SharedTimelineEvent>, limit: Int = 16,
        now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
    ): List<SharedTimelineEvent> {
        if (limit <= 0 || query.isBlank()) return emptyList()
        val currentInput = memoryTemporalQuery(RelevantMemoryRecall.focusQuery(query)).trim()
        val range = memoryTimeRange(currentInput, now, zone)
        val affect = MemoryAffectCue.from(currentInput, range != null)
        val terms = if (range != null && overview.containsMatchIn(currentInput) && affect == null)
            emptySet() else memorySearchTerms(currentInput)
        val timeTopic = timeQuestion.matchEntire(currentInput)?.groupValues?.get(1)
        if (terms.isEmpty() && range == null) return emptyList()
        val eligible = live.asSequence().filter { event ->
            !event.occurredAt.isAfter(now) &&
                event.source != "online-awareness" && event.source != "background-awareness"
        }
        val dateOverview = range != null && overview.containsMatchIn(currentInput) && affect == null
        val distinctiveTerms = terms - recallFillerTerms
        fun ranked(window: Pair<Instant, Instant>?, allForOverview: Boolean = false) =
            eligible.filter { window == null || window.includes(it.occurredAt) }
            .mapNotNull { event ->
                val exactTopic = timeTopic != null && event.content.contains(timeTopic, ignoreCase = true)
                val eventTerms = if (terms.isEmpty()) emptySet()
                    else MemorySearchTermCache.eventTermsForOverlap(event, terms)
                val overlap = terms.count(eventTerms::contains)
                val distinctiveOverlap = distinctiveTerms.count(eventTerms::contains)
                val emotion = affect?.matches(event) == true
                val relevant = emotion || exactTopic ||
                    (terms.isNotEmpty() && overlap >= minOf(2, terms.size)) ||
                    (distinctiveOverlap >= 1 && distinctiveTerms.size <= 4) ||
                    (window != null && (terms.isEmpty() || overlap > 0))
                if (!relevant) null else event to (overlap + distinctiveOverlap * 3 + if (emotion) 20 else 0)
            }.sortedWith(compareByDescending<Pair<SharedTimelineEvent, Int>> { it.second }
                .thenByDescending { it.first.occurredAt })
            .take(if (allForOverview) Int.MAX_VALUE else limit.coerceAtMost(64))
            .map { it.first }.toList()
        val hits = ranked(range, allForOverview = dateOverview)
        if (dateOverview && range != null) return memoryTemporalCoverage(
            hits, range, limit, SharedTimelineEvent::occurredAt, SharedTimelineEvent::id,
        ) { event -> when (event.evidenceKind) {
            EventEvidenceKind.UserStatement -> 2
            EventEvidenceKind.ToolResult -> 1
            else -> 0
        } }
        // Historical clocks are often approximate. Try the immediate neighborhood for minute-specific
        // searches, or fall back to same-day temporal coverage (with ±3h midnight cushion) when a
        // date query like "昨天吃的那个东西" has no literal lexical overlap.
        if (hits.isEmpty() && range != null) {
            if (Duration.between(range.first, range.second).toMinutes() == 1L) {
                return ranked(range.first.minusSeconds(900) to range.second.plusSeconds(900))
            }
            val softRange = range.first.minusSeconds(3 * 3600L) to range.second.plusSeconds(3 * 3600L)
            val fallbackEvents = eligible.filter { softRange.includes(it.occurredAt) }.toList()
            if (fallbackEvents.isNotEmpty()) {
                return memoryTemporalCoverage(
                    fallbackEvents, softRange, limit, SharedTimelineEvent::occurredAt, SharedTimelineEvent::id,
                ) { event -> when (event.evidenceKind) {
                    EventEvidenceKind.UserStatement -> 2
                    EventEvidenceKind.ToolResult -> 1
                    else -> 0
                } }
            }
        }
        return hits
    }
}
