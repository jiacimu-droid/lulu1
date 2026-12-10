package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.abs

/** Role-owned retrieval preferences and associations, extending the normal memory ranking.
 * Legacy workshop-prefixed keys are retained on disk to preserve existing installations.
 * No independent memory body, model loop, or action authority.
 */
internal object PersonalMemoryRecall {
    private fun ok(summary: String) = JSONObject().put("success", true)
        .put("status", "succeeded").put("summary", summary)

    private fun arr(root: JSONObject, key: String): JSONArray =
        root.optJSONArray(key) ?: JSONArray()

    private fun rows(array: JSONArray): List<JSONObject> =
        (0 until array.length()).mapNotNull(array::optJSONObject)

    private fun fingerprint(memory: MemoryEntry): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((memory.source + "\n" + memory.content).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun associationVersion(memory: MemoryEntry): String = fingerprint(memory) + ":" +
        memory.sourceRevisions.toSortedMap().entries.joinToString(",") { "${it.key.length}:${it.key}:${it.value}" }

    private fun matchesPair(row: JSONObject, from: String, to: String): Boolean =
        row.optString("from") == from && row.optString("to") == to

    private fun validMemories(role: String, includeCore: Boolean = false): List<MemoryEntry> {
        val all = LuluRepositories.memory.snapshot(role)
        val valid = liveMemoryIds(all, role)
        return all.filter { it.characterId == role && it.id in valid &&
            it.canRecallProactively && (includeCore || !it.isCoreMemory()) && MemoryValidityStore.isActive(it.id) &&
            DigitalLifeProfileStore.allowsTimestamp(role, it.occurredAt ?: it.createdAt) }
    }

    /** Role-authored retrieval hints index existing memories, never create facts. */
    internal fun contextMatches(root: JSONObject, memories: List<MemoryEntry>, query: String): List<MemoryEntry> {
        val queryTerms = memorySearchTerms(query)
        if (queryTerms.isEmpty()) return emptyList()
        val byId = memories.associateBy { it.id }
        val normalizedQuery = query.lowercase().filter(Char::isLetterOrDigit)
        return rows(arr(root, "workshopMemoryCues")).mapNotNull { cue ->
            val memory = byId[cue.optString("id")] ?: return@mapNotNull null
            if (!matchesAssociationVersion(memory,cue.optString("revision"))) return@mapNotNull null
            val description = cue.optString("when")
            val normalized = description.lowercase().filter(Char::isLetterOrDigit)
            if (normalized.length < 4) return@mapNotNull null
            val terms = memorySearchTerms(description)
            val overlap = queryTerms.intersect(terms).size
            val exact = normalizedQuery.contains(normalized)
            if (!exact && (overlap < 2 || overlap.toDouble() / terms.size.coerceAtLeast(1) < 0.45)) return@mapNotNull null
            memory to (if (exact) 2.0 else overlap.toDouble() / terms.size.coerceAtLeast(1))
        }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.id }.take(4)
    }

    // Only currently valid candidates can be reached. An authored association is
    // a recall suggestion, not proof of causation or an automatic action.
    fun associations(root: JSONObject, memories: List<MemoryEntry>, seeds: List<MemoryEntry>,
                     now: Instant): List<MemoryAssociationHit> {
        val byId = memories.associateBy { it.id }
        val seedIds = seeds.take(8).mapTo(hashSetOf()) { it.id }
        val authored = rows(arr(root, "workshopLinks"))
        val learned = rows(arr(root, "workshopLearnedLinks")).filter { it.optInt("count") >= 2 }
        return (authored + learned).mapNotNull { link ->
            val from = byId[link.optString("from")] ?: return@mapNotNull null
            val to = byId[link.optString("to")] ?: return@mapNotNull null
            if (from.id !in seedIds || to.id in seedIds ||
                from.characterId != to.characterId ||
                !matchesAssociationVersion(from, link.optString("fromRevision")) ||
                !matchesAssociationVersion(to, link.optString("toRevision"))) return@mapNotNull null
            val at = runCatching { Instant.parse(link.optString("updatedAt")) }.getOrNull()
                ?: return@mapNotNull null
            val age = Duration.between(at, now).toDays().coerceAtLeast(0)
            if (exp(-age / 45.0) < 0.2) return@mapNotNull null
            MemoryAssociationHit(to, from.id, when {
                link.optString("kind") == "joint_use" -> "本人多次明确报告共同使用形成的联想（主观归因，非事实因果）"
                link.optString("kind") == "dmn_consolidation" -> "闲时跨经历回顾形成的个人联想（非事实因果）"
                link.has("count") -> "本人多次主动读取或报告使用形成的联想（非事实因果）"
                else -> "本人主动建立的联想（非事实因果）"
            }, 1)
        }.distinctBy { it.memory.id }.take(4)
    }

    private fun matchesAssociationVersion(memory: MemoryEntry, recorded: String): Boolean =
        if (':' in recorded) associationVersion(memory) == recorded else fingerprint(memory) == recorded

    internal fun removeAssociation(root: JSONObject, from: String, to: String,
        valid: Map<String, MemoryEntry>,
    ): Boolean {
        val links = rows(arr(root, "workshopLinks"))
        val learned = rows(arr(root, "workshopLearnedLinks"))
        val authoredRemaining = links.filterNot { matchesPair(it, from, to) }
        val learnedRemaining = learned.filterNot { matchesPair(it, from, to) }
        val fromMemory = valid[from]
        val toMemory = valid[to]
        var addedRejection = false
        if (fromMemory != null && toMemory != null) {
            val blocked = rows(arr(root, "workshopRejectedLinks")).filter { row ->
                val a = valid[row.optString("from")] ?: return@filter false
                val b = valid[row.optString("to")] ?: return@filter false
                associationVersion(a) == row.optString("fromRevision") &&
                    associationVersion(b) == row.optString("toRevision")
            }
            if (blocked.none { matchesPair(it, from, to) }) {
                require(blocked.size < 160) { "已达有效撤下联想上限" }
                root.put("workshopRejectedLinks", JSONArray(blocked + JSONObject()
                    .put("from", from).put("to", to)
                    .put("fromRevision", associationVersion(fromMemory))
                    .put("toRevision", associationVersion(toMemory))))
                addedRejection = true
            }
        }
        if (!addedRejection && authoredRemaining.size == links.size && learnedRemaining.size == learned.size) return false
        root.put("workshopLinks", JSONArray(authoredRemaining))
        root.put("workshopLearnedLinks", JSONArray(learnedRemaining))
        return true
    }

    /** A voluntary model attribution is subjective evidence of joint use, not
     * proof of comprehension, successful action, or causation. Only IDs really
     * delivered in this response are eligible; malformed/overlarge reports fail closed. */
    internal fun reportedMemoryIds(raw: String, injected: Collection<String>): List<String> {
        val clean = raw.trim()
        val json = runCatching {
            if (clean.startsWith("```json") && clean.endsWith("```"))
                JSONObject(clean.removePrefix("```json").removeSuffix("```").trim())
            else JSONObject(clean)
        }.getOrNull() ?: return emptyList()
        val ids = json.optJSONArray("memoryUseIds") ?: return emptyList()
        if (ids.length() !in 2..3) return emptyList()
        val allowed = injected.filter { it.startsWith("memory:") }.mapTo(hashSetOf()) { it.removePrefix("memory:") }
        val requested = (0 until ids.length()).map {
            (ids.opt(it) as? String)?.trim()?.takeIf { id -> id in allowed } ?: return emptyList()
        }.distinct()
        return requested.takeIf { it.size >= 2 }.orEmpty()
    }

    internal fun observeJointUse(root: JSONObject, memories: List<MemoryEntry>, now: Instant): Boolean {
        val distinct = memories.distinctBy { it.id }
        if (distinct.size !in 2..3 || distinct.map { it.characterId }.distinct().size != 1) return false
        var changed = false
        val edges = rows(arr(root,"workshopLearnedLinks")).toMutableList()
        val rejected = rows(arr(root,"workshopRejectedLinks"))
        for (a in distinct) for (b in distinct) {
            if (a.id == b.id) continue
            val av = associationVersion(a)
            val bv = associationVersion(b)
            if (rejected.any { matchesPair(it,a.id,b.id) && it.optString("fromRevision")==av &&
                    it.optString("toRevision")==bv }) continue
            val previous = edges.firstOrNull { matchesPair(it,a.id,b.id) }
            val last = previous?.optString("updatedAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            if (last != null && Duration.between(last,now).seconds < 300) continue
            val count = if (previous != null && last != null &&
                previous.optString("fromRevision")==av && previous.optString("toRevision")==bv &&
                Duration.between(last,now).toDays() <= 45) previous.optInt("count").coerceIn(0,19) else 0
            edges.removeAll { matchesPair(it,a.id,b.id) }
            edges.add(JSONObject().put("from",a.id).put("to",b.id)
                .put("fromRevision",av).put("toRevision",bv).put("count",count+1)
                .put("kind","joint_use").put("updatedAt",now.toString()))
            changed = true
        }
        if (changed) root.put("workshopLearnedLinks",JSONArray(edges.takeLast(96)))
        return changed
    }

    internal fun observeReportedUse(role: String, root: JSONObject, raw: String,
        injected: Collection<String>, presented: List<MemoryEntry>, now: Instant): Boolean {
        val ids = reportedMemoryIds(raw,injected)
        if (ids.size < 2) return false
        val supplied = presented.associateBy { it.id }
        val live = validMemories(role).associateBy { it.id }
        val memories = ids.map { id ->
            val before = supplied[id] ?: return false
            val current = live[id] ?: return false
            if (before.characterId != role || associationVersion(before)!=associationVersion(current)) return false
            current
        }
        return observeJointUse(root,memories,now)
    }

    // Explicit memory_read is an attention observation. Search hits,
    // automatically injected memories and repeated delivery do not count.
    internal fun observeRead(root: JSONObject, current: MemoryEntry, now: Instant) {
        val previous = root.optJSONObject("workshopLastRead")
        val previousId = previous?.optString("id").orEmpty()
        val previousAt = previous?.optString("at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (previousId == current.id && previousAt != null && Duration.between(previousAt, now).seconds in 0..1800) return
        if (previousId.isNotBlank() && previousId != current.id && previousAt != null &&
            Duration.between(previousAt, now).seconds in 1..1800) {
            val fromRevision = previous?.optString("revision").orEmpty()
            val toRevision = associationVersion(current)
            val rejected = rows(arr(root, "workshopRejectedLinks")).any {
                matchesPair(it, previousId, current.id) &&
                    (if (':' in fromRevision) it.optString("fromRevision") == fromRevision
                    else it.optString("fromRevision").substringBefore(':') == fromRevision) &&
                    it.optString("toRevision") == toRevision
            }
            val prior = rows(arr(root, "workshopLearnedLinks"))
            val existing = prior.firstOrNull { matchesPair(it, previousId, current.id) }
            val last = existing?.optString("updatedAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            // At least five minutes between observations of the same edge:
            // alternating calls in one agent loop cannot manufacture a strong link.
            if (!rejected && (last == null || Duration.between(last, now).seconds >= 300)) {
                val count = if (existing != null && existing.optString("fromRevision") == fromRevision &&
                    existing.optString("toRevision") == toRevision && last != null &&
                    Duration.between(last, now).toDays() <= 45) existing.optInt("count").coerceIn(0, 19) else 0
                val next = JSONObject().put("from",previousId).put("to",current.id)
                    .put("fromRevision",fromRevision).put("toRevision",toRevision)
                    .put("count",count+1).put("updatedAt",now.toString())
                val others = prior.filterNot { matchesPair(it, previousId, current.id) }
                root.put("workshopLearnedLinks",JSONArray((others + next).takeLast(96)))
            }
        }
        root.put("workshopLastRead",JSONObject().put("id",current.id)
            .put("revision",associationVersion(current)).put("at",now.toString()))
    }

    /** Keep only exact source references in persisted read receipts. Rendering
     * them never observes another read or reruns the original tool. */
    internal fun memoryReceiptRefs(role: String, result: JSONObject, op: String): JSONArray {
        val ids = if (op == "memory_read") listOf(result.optString("id")) else
            rows(arr(result,"memories")).map { it.optString("id") }
        val reading = op == "memory_read"
        val byId = validMemories(role, includeCore = reading).associateBy { it.id }
        return JSONArray(ids.distinct().take(8).mapNotNull { id ->
            val memory = byId[id] ?: return@mapNotNull null
            val revision = associationVersion(memory)
            if (reading && !matchesAssociationVersion(memory, result.optString("memoryRevision", revision)))
                return@mapNotNull null
            JSONObject().put("id", id).put("revision", revision)
        })
    }

    internal fun renderMemoryRefs(refs: JSONArray, memories: List<MemoryEntry>): String {
        val byId = memories.associateBy { it.id }
        return rows(refs).take(8).mapNotNull { ref ->
            val memory = byId[ref.optString("id")] ?: return@mapNotNull null
            if (!matchesAssociationVersion(memory,ref.optString("revision"))) return@mapNotNull null
            "id=" + memory.id + "；" + memory.content.take(if (refs.length()==1) 1000 else 350)
        }.joinToString("\n").ifBlank { "原查询来源已失效或不可召回；没有可用正文。" }
    }

    internal fun memoryFeedback(role: String, result: JSONObject): String {
        val refs = result.optJSONArray("memoryRefs") ?: return "旧回执未保存有效引用；若仍需要可主动重新查询。"
        val query = result.optJSONObject("sourceRef")
        val memories = validMemories(role, includeCore = true)
        val readRef = refs.optJSONObject(0)
        if (query != null) {
            val memory = readRef?.let { ref ->
                memories.firstOrNull {
                    it.id == ref.optString("id") && matchesAssociationVersion(it, ref.optString("revision"))
                }
            } ?: return "原文来源已失效或不可召回。"
            val page = readEvidencePage(role, memory, query) ?: return "原文来源已失效或不可召回。"
            return "memoryId=${memory.id} eventId=${page.getString("eventId")}@${page.getLong("revision")}；" +
                "[${page.getString("evidenceLabel")}] 原文范围 [${page.getInt("offset")}, " +
                "${page.getInt("endOffset")})／${page.getInt("length")}：\n" +
                page.getString("excerpt")
        }
        val summary = renderMemoryRefs(refs, memories)
        if (!result.optBoolean("readSources") || readRef == null) return summary
        val memory = memories.firstOrNull {
            it.id == readRef.optString("id") && matchesAssociationVersion(it, readRef.optString("revision"))
        } ?: return summary
        val sources = visibleSources(role, memory, memory.sourceIds().take(6))
        if (sources.isEmpty()) return summary
        return summary + "\n有效原文编号：" + sources.joinToString("；") { "${it.id}@${it.revision}（${it.channel}）" }
    }

    private fun visibleSources(role: String, memory: MemoryEntry, ids: Collection<String>): List<SharedTimelineEvent> =
        SharedExperienceTimeline.eventsByIds(role, ids).filter { event ->
            memory.sourceRevisions[event.id]?.let { it == event.revision } != false &&
                !event.occurredAt.isAfter(Instant.now()) &&
                RawTimelineMemoryRecall.matchesLiveSnapshot(role, listOf(event), emptySet())
        }

    private fun readEvidencePage(role: String, memory: MemoryEntry, args: JSONObject): JSONObject? {
        val id = args.optString("eventId").trim()
        val expected = args.optLong("revision", -1L)
        val requested = args.optInt("offset", 0)
        if (id !in memory.sourceIds() || expected < 1 || requested < 0) return null
        val event = visibleSources(role, memory, listOf(id)).singleOrNull { it.revision == expected } ?: return null
        val text = event.content
        if (requested >= text.length) return null
        // Page boundaries never divide a supplementary Unicode character.
        val start = if (requested > 0 && Character.isLowSurrogate(text[requested])) requested - 1 else requested
        val bound = start + minOf(1_000, text.length - start)
        val end = if (bound < text.length && Character.isLowSurrogate(text[bound])) bound - 1 else bound
        return JSONObject().put("eventId", id).put("revision", event.revision)
            .put("channel", event.channel).put("occurredAt", event.occurredAt.toString())
            .put("evidenceLabel", event.evidenceLabel).put("offset", start).put("endOffset", end).put("length", text.length)
            .put("excerpt", text.substring(start, end))
    }

    /** Resolve an explicit or natural dateWindow for character-initiated active memory recall. */
    internal fun resolveRecallDateRange(
        rawDateRange: String,
        query: String,
        now: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<Instant, Instant>? {
        val clean = rawDateRange.trim()
        val today = now.atZone(zone).toLocalDate()
        fun daySpan(date: LocalDate): Pair<Instant, Instant> =
            date.atStartOfDay(zone).toInstant() to date.plusDays(1).atStartOfDay(zone).toInstant()
        if (clean.isNotBlank()) {
            when (clean.lowercase()) {
                "today", "今天" -> return daySpan(today)
                "yesterday", "昨天" -> return daySpan(today.minusDays(1))
                "2_days_ago", "day_before_yesterday", "前天" -> return daySpan(today.minusDays(2))
                "3_days_ago", "大前天" -> return daySpan(today.minusDays(3))
                "recent_3_days", "近三天", "最近三天", "这三天" ->
                    return today.minusDays(3).atStartOfDay(zone).toInstant() to today.plusDays(1).atStartOfDay(zone).toInstant()
                "all", "全部" -> return null
            }
            runCatching { LocalDate.parse(clean) }.getOrNull()?.let { return daySpan(it) }
            memoryTimeRange(clean, now, zone)?.let { return it }
        }
        if (query.isNotBlank()) {
            memoryTimeRange(query, now, zone)?.let { return it }
        }
        return null
    }

    /**
     * Character-initiated active recall over its own authoritative memory + raw timeline + graph.
     * Zero shadow stores; strictly role-scoped and live-evidence-verified.
     */
    internal fun recallActive(
        role: String,
        root: JSONObject,
        args: JSONObject,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<JSONObject, Boolean> {
        val valid = validMemories(role)
        val byId = valid.associateBy { it.id }
        val targetId = args.optString("memoryId").ifBlank { args.optString("id") }.trim()
        if (targetId.isNotBlank()) {
            val memory = byId[targetId] ?: error("不是本人有效记忆")
            observeRead(root, memory, now)
            val graphNeighbors = (LuluRepositories.memory.associatedMemories(role, valid, listOf(memory), 6) +
                associations(root, valid, listOf(memory), now))
                .distinctBy { it.memory.id }.take(6)
            val sourceEvents = SharedExperienceTimeline.eventsByIds(role, memory.sourceIds())
                .filter { LuluRepositories.memory.allowsRawRecall(it) && !it.occurredAt.isAfter(now) }
                .take(6)
            val neighborsArr = JSONArray().apply {
                graphNeighbors.forEach { hit ->
                    put(JSONObject().put("id", hit.memory.id)
                        .put("reason", hit.reason)
                        .put("content", hit.memory.content.take(260)))
                }
            }
            val eventsArr = JSONArray().apply {
                sourceEvents.forEach { ev ->
                    put(JSONObject().put("eventId", ev.id).put("revision", ev.revision)
                        .put("occurredAt", ev.occurredAt.toString())
                        .put("speaker", ev.speaker)
                        .put("excerpt", ev.content.take(280)))
                }
            }
            return ok("已主动翻阅记忆及关联图谱")
                .put("id", memory.id)
                .put("occurredAt", (memory.occurredAt ?: memory.createdAt).toString())
                .put("subject", memory.subject)
                .put("slot", memory.slot)
                .put("content", memory.content.take(1000))
                .put("linkedMemories", neighborsArr)
                .put("rawEvents", eventsArr) to true
        }

        val query = args.optString("query").trim().take(160)
        val rawDate = args.optString("dateRange").ifBlank { args.optString("date") }.trim().take(60)
        val includeRaw = args.optBoolean("includeRaw", true)
        val explicitRange = resolveRecallDateRange(rawDate, query, now, zone)
        // If the character asks broadly without specifying a date or query, default to recent 3 days.
        val range = if (explicitRange == null && query.isBlank()) {
            val today = now.atZone(zone).toLocalDate()
            today.minusDays(3).atStartOfDay(zone).toInstant() to today.plusDays(1).atStartOfDay(zone).toInstant()
        } else explicitRange

        val datedMemories = if (range == null) valid else valid.filter {
            val at = it.occurredAt ?: it.createdAt
            !at.isAfter(now) && range.includes(at)
        }
        val directMemories = when {
            query.isNotBlank() && range != null -> {
                val matched = (contextMatches(root, datedMemories, query) +
                    LuluRepositories.memory.locallyRelevantMemories(role, datedMemories, query, 10, now))
                    .distinctBy { it.id }
                val coverage = memoryTemporalCoverage(
                    datedMemories.sortedByDescending { it.strength },
                    range, 10, { it.occurredAt ?: it.createdAt }, MemoryEntry::id,
                )
                (matched + coverage).distinctBy { it.id }.take(12)
            }
            query.isNotBlank() -> {
                val matched = (contextMatches(root, valid, query) +
                    LuluRepositories.memory.locallyRelevantMemories(role, valid, query, 10, now))
                    .distinctBy { it.id }
                val graph = (LuluRepositories.memory.associatedMemories(role, valid, matched, 6) +
                    associations(root, valid, matched, now)).map { it.memory }
                (matched + graph).distinctBy { it.id }.take(12)
            }
            range != null -> memoryTemporalCoverage(
                datedMemories.sortedByDescending { it.strength },
                range, 12, { it.occurredAt ?: it.createdAt }, MemoryEntry::id,
            )
            else -> emptyList()
        }
        val rawEvents = if (!includeRaw) emptyList() else {
            val live = RawTimelineMemoryRecall.liveEvents(role, range = range)
                .filter { !it.occurredAt.isAfter(now) &&
                    it.source !in setOf("online-awareness", "background-awareness") }
            when {
                query.isNotBlank() -> {
                    val found = RawTimelineMemoryRecall.find(query, live, limit = 16, now = now, zone = zone)
                    if (found.isNotEmpty() || range == null) found
                    else memoryTemporalCoverage(live, range, 14, SharedTimelineEvent::occurredAt, SharedTimelineEvent::id)
                }
                range != null -> memoryTemporalCoverage(
                    live, range, 16, SharedTimelineEvent::occurredAt, SharedTimelineEvent::id,
                ) { ev -> if (ev.evidenceKind == EventEvidenceKind.UserStatement) 2 else 1 }
                else -> emptyList()
            }
        }
        val memArr = JSONArray().apply {
            directMemories.forEach { m ->
                put(JSONObject().put("id", m.id)
                    .put("occurredAt", (m.occurredAt ?: m.createdAt).toString())
                    .put("subject", m.subject)
                    .put("content", m.content.take(320)))
            }
        }
        val evArr = JSONArray().apply {
            rawEvents.forEach { ev ->
                put(JSONObject().put("eventId", ev.id).put("revision", ev.revision)
                    .put("occurredAt", ev.occurredAt.toString())
                    .put("channel", ev.channel)
                    .put("speaker", ev.speaker)
                    .put("excerpt", ev.content.take(260)))
            }
        }
        return ok("已翻看本人记忆（命中摘要${directMemories.size}条，原始记录${rawEvents.size}条）")
            .put("dateWindow", range?.let { "${it.first}..${it.second}" }.orEmpty())
            .put("memories", memArr)
            .put("rawEvents", evArr) to false
    }

    /** Versioned provenance refs for recall_memory receipts so deleted/edited records never linger. */
    internal fun recallReceiptRefs(role: String, result: JSONObject): Pair<JSONArray, JSONArray> {
        val memIds = buildList {
            result.optString("id").takeIf(String::isNotBlank)?.let(::add)
            rows(arr(result, "memories")).forEach { it.optString("id").takeIf(String::isNotBlank)?.let(::add) }
            rows(arr(result, "linkedMemories")).forEach { it.optString("id").takeIf(String::isNotBlank)?.let(::add) }
        }.distinct().take(12)
        val byId = validMemories(role).associateBy { it.id }
        val memRefs = JSONArray(memIds.mapNotNull { id ->
            byId[id]?.let { JSONObject().put("id", id).put("revision", associationVersion(it)) }
        })
        val evRefs = JSONArray(rows(arr(result, "rawEvents")).take(16).mapNotNull { row ->
            val id = row.optString("eventId").trim()
            if (id.isBlank()) null else JSONObject().put("eventId", id).put("revision", row.optLong("revision", 0L))
        })
        return memRefs to evRefs
    }

    internal fun recallFeedback(role: String, result: JSONObject): String {
        val memRefs = result.optJSONArray("memoryRefs") ?: JSONArray()
        val evRefs = result.optJSONArray("eventRefs") ?: JSONArray()
        val parts = mutableListOf<String>()
        if (memRefs.length() > 0) {
            val rendered = renderMemoryRefs(memRefs, validMemories(role))
            if (rendered.isNotBlank() && !rendered.startsWith("原查询来源已失效")) {
                parts += "【翻出的本人有效记忆】\n$rendered"
            }
        }
        if (evRefs.length() > 0) {
            val wanted = rows(evRefs).associate { it.optString("eventId") to it.optLong("revision", 0L) }
            val live = SharedExperienceTimeline.eventsByIds(role, wanted.keys.toList())
                .filter { ev ->
                    LuluRepositories.memory.allowsRawRecall(ev) &&
                        (wanted[ev.id] == 0L || ev.revision == wanted[ev.id])
                }
                .sortedBy { it.occurredAt }
            if (live.isNotEmpty()) {
                parts += "【翻出的原始对话/时间线记录】\n" + live.joinToString("\n") { ev ->
                    "- [${memoryLocalTime(ev.occurredAt)}] [${ev.channel}] ${ev.speaker}：${ev.content.take(240)}"
                }
            }
        }
        return if (parts.isEmpty()) "本次翻看未找到仍有效的对应记录，请如实保留未知、不要编造。"
        else parts.joinToString("\n\n")
    }

    /** Persist a cross-episode association discovered during low-frequency idle/sleep consolidation.
     * Reuses the canonical workshopLinks graph, version checks, and rejected-link guards. */
    internal fun linkConsolidatedAssociation(
        role: String,
        root: JSONObject,
        fromMemoryId: String,
        toMemoryId: String,
        why: String,
        now: Instant = Instant.now(),
        validOverride: List<MemoryEntry>? = null,
        expected: Map<String, MemoryEntry>? = null,
    ): Boolean {
        val from = fromMemoryId.trim()
        val to = toMemoryId.trim()
        val reason = why.trim()
        if (role.isBlank() || from.isBlank() || to.isBlank() || from == to || reason.length !in 2..240) return false
        val all = (validOverride ?: validMemories(role)).filter { it.characterId == role }.associateBy { it.id }
        val a = all[from] ?: return false
        val b = all[to] ?: return false
        if (expected != null && (expected[from] != a || expected[to] != b)) return false
        val av = associationVersion(a)
        val bv = associationVersion(b)
        val rejected = rows(arr(root, "workshopRejectedLinks"))
        if (rejected.any { matchesPair(it, from, to) && it.optString("fromRevision") == av &&
                it.optString("toRevision") == bv }) return false
        val existing = rows(arr(root, "workshopLinks"))
        val remaining = existing.filterNot { matchesPair(it, from, to) }
        if (remaining.size >= 64) return false
        val next = JSONObject()
            .put("from", from).put("to", to).put("why", reason)
            .put("kind", "dmn_consolidation")
            .put("fromRevision", av).put("toRevision", bv)
            .put("updatedAt", now.toString())
        root.put("workshopLinks", JSONArray(remaining + next))
        return true
    }

    internal fun audit(role: String, root: JSONObject, issues: JSONArray) {
        val valid = validMemories(role).associateBy { it.id }
        val links = arr(root, "workshopLinks")
        val memoryCues = arr(root, "workshopMemoryCues")
                rows(memoryCues).forEach { cue ->
                    val memory = valid[cue.optString("id")]
                    if (memory == null || !matchesAssociationVersion(memory,cue.optString("revision")))
                        issues.put(JSONObject().put("kind","stale_memory_cue").put("id",cue.optString("id")))
                }
                (rows(links) + rows(arr(root,"workshopLearnedLinks"))).forEach { link ->
                    val a = valid[link.optString("from")]
                    val b = valid[link.optString("to")]
                    if (a == null || b == null || !matchesAssociationVersion(a,link.optString("fromRevision")) ||
                        !matchesAssociationVersion(b,link.optString("toRevision")))
                        issues.put(JSONObject().put("kind","stale_link").put("from",link.optString("from")).put("to",link.optString("to")))
                }
    }

    internal fun execute(role: String, root: JSONObject, args: JSONObject): Pair<JSONObject, Boolean> {
        val op = args.getString("op")
        val id = args.optString("id").trim()
        val links = arr(root, "workshopLinks")
        val memoryCues = arr(root, "workshopMemoryCues")
        when (op) {
            "memory_cue_set", "memory_cue_clear" -> {
                require(id.isNotBlank())
                val remaining = rows(memoryCues).filterNot { it.optString("id")==id }
                if (op == "memory_cue_clear") {
                    root.put("workshopMemoryCues",JSONArray(remaining))
                    return ok("已撤下该召回情境，不改变记忆原文") to (remaining.size != memoryCues.length())
                }
                val memory = validMemories(role).firstOrNull { it.id==id } ?: error("不是本人有效记忆")
                val recallContext = args.optString("recallContext", args.optString("whenToRead")).trim()
                require(recallContext.length in 4..160 && remaining.size < 64)
                root.put("workshopMemoryCues",JSONArray(remaining + JSONObject().put("id",id)
                    .put("revision",associationVersion(memory)).put("when",recallContext)))
                return ok("已设置召回情境，不改变原记忆") to true
            }
            "memory_search" -> {
                val query = args.getString("query").trim()
                require(query.length in 1..160)
                val valid = validMemories(role)
                val hits = (contextMatches(root,valid,query) + LuluRepositories.memory.locallyRelevantMemories(role, valid, query, 8))
                    .distinctBy { it.id }.take(8)
                val result = JSONArray()
                hits.forEach { result.put(JSONObject().put("id",it.id).put("content",it.content.take(350))) }
                return ok("已本地检索有效记忆").put("memories",result) to false
            }
            "memory_read" -> {
                val memory = validMemories(role, includeCore = true).firstOrNull { it.id == id }
                    ?: error("不是本人有效记忆")
                val result = ok("已主动读取本人有效记忆").put("id", memory.id)
                    .put("memoryRevision", associationVersion(memory))
                if (args.optString("eventId").isNotBlank()) {
                    val page = readEvidencePage(role, memory, args) ?: error("原文版本、范围或访问权限已失效")
                    return result.put("sourcePage", page) to false
                }
                observeRead(root, memory, Instant.now())
                val sources = visibleSources(role, memory, memory.sourceIds().take(6))
                return result.put("content", memory.content.take(1000)).put("readSources", true)
                    .put("rawSources", JSONArray(sources.map {
                        JSONObject().put("eventId", it.id).put("revision", it.revision).put("channel", it.channel)
                    }))
                    .put("recallContext", rows(memoryCues).firstOrNull {
                        it.optString("id") == id && matchesAssociationVersion(memory,it.optString("revision"))
                    }?.optString("when").orEmpty()) to true
            }
            "link", "unlink" -> {
                val from = args.getString("from")
                val to = args.getString("to")
                require(from != to && from.isNotBlank() && to.isNotBlank())
                val all = validMemories(role).associateBy { it.id }
                if (op == "unlink") {
                    val changed = removeAssociation(root, from, to, all)
                    return ok("已撤下本人联想").put("changed",changed) to changed
                }
                val remaining = rows(links).filterNot { matchesPair(it, from, to) }
                val a = all[from] ?: error("起点不是本角色有效记忆")
                val b = all[to] ?: error("终点不是本角色有效记忆")
                val why = args.getString("why").trim()
                require(why.length in 1..240 && remaining.size < 64)
                val next = JSONObject().put("from",from).put("to",to).put("why",why)
                    .put("fromRevision",associationVersion(a)).put("toRevision",associationVersion(b))
                    .put("updatedAt",Instant.now().toString())
                root.put("workshopLinks",JSONArray(remaining + next))
                if (root.has("workshopRejectedLinks")) root.put("workshopRejectedLinks", JSONArray(
                    rows(arr(root, "workshopRejectedLinks")).filterNot { matchesPair(it, from, to) }))
                return ok("已建立本人联想；相关起点被召回时可提供目标记忆，不会自动执行行动") to true
            }
            else -> error("未知记忆维护操作")
        }
    }
}
