package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import kotlin.math.exp
import kotlin.math.abs

/**
 * Role-authored, bounded data-only programs. No eval, reflection, I/O, external
 * calls, permissions, Android context or arbitrary code execution.
 * Stored inside the existing character life record, not a separate personality.
 */
internal object SelfWorkshop {
    private val identifier = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")
    private val operators = setOf("+", "-", "*", "/", "min", "max", "abs")

    internal fun calculate(program: JSONArray, inputs: JSONObject): Double {
        require(program.length() in 1..64 && inputs.length() <= 16) { "程序或输入超出限制" }
        val stack = mutableListOf<Double>()
        fun push(value: Double) {
            require(value.isFinite() && abs(value) <= 1e15) { "数值超出安全范围" }
            stack.add(value)
        }
        fun pop(): Double {
            require(stack.isNotEmpty()) { "表达式缺少操作数" }
            return stack.removeAt(stack.lastIndex)
        }
        for (i in 0 until program.length()) {
            when (val item = program.get(i)) {
                is Number -> push(item.toDouble())
                is String -> {
                    if (item in operators) {
                        val b = pop()
                        if (item == "abs") push(abs(b))
                        else {
                            val a = pop()
                            push(when (item) {
                                "+" -> a + b
                                "-" -> a - b
                                "*" -> a * b
                                "/" -> { require(b != 0.0) { "不能除以零" }; a / b }
                                "min" -> minOf(a,b)
                                else -> maxOf(a,b)
                            })
                        }
                    } else {
                        require(identifier.matches(item)) { "不支持的指令" }
                        val value = inputs.opt(item)
                        require(value is Number) { "缺少数字输入：" + item }
                        push(value.toDouble())
                    }
                }
                else -> error("只支持数值、变量和指定算术指令")
            }
        }
        require(stack.size == 1) { "表达式必须只留下一个结果" }
        return stack.single()
    }

    private fun evaluateSamples(program: JSONArray, tests: JSONArray): List<JSONObject> {
        require(tests.length() in 2..8 && tests.toString().length <= 8192 && program.toString().length <= 2048)
        return (0 until tests.length()).map { index ->
            val test = tests.getJSONObject(index)
            val inputs = test.getJSONObject("inputs")
            val expected = (test.get("expected") as? Number)?.toDouble() ?: error("期望结果必须是数字")
            require(expected.isFinite()) { "期望结果必须为有限数字" }
            val outcome = JSONObject().put("sample", index + 1).put("expected", expected)
            runCatching { calculate(program, inputs) }.fold(
                onSuccess = { actual -> outcome.put("actual", actual)
                    .put("passed", abs(actual - expected) <= 1e-8 * maxOf(1.0, abs(expected))) },
                onFailure = { error -> outcome.put("passed", false)
                    .put("error", error.message.orEmpty().take(160)) },
            )
        }
    }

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

    private fun validMemories(role: String): List<MemoryEntry> {
        val all = LuluRepositories.memory.snapshot(role)
        val valid = liveMemoryIds(all, role)
        return all.filter { it.characterId == role && it.id in valid &&
            it.canRecallProactively && !it.isCoreMemory() && MemoryValidityStore.isActive(it.id) &&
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

    private fun liveReceipt(event: SharedTimelineEvent): CharacterExperienceLearning.Receipt? {
        val receipt = CharacterExperienceLearning.receipt(event) ?: return null
        val dependencies = listOf(receipt.causeId, receipt.requestEvidenceId, receipt.backingEvidenceId)
            .filter(String::isNotBlank).toSet()
        if (!CharacterPerceptionContext.liveEvidenceIds(event.characterId, dependencies).containsAll(dependencies)) return null
        if (receipt.causeRevision > 0 &&
            CharacterActionEvidence.resolve(event.characterId, receipt.causeId)?.revision != receipt.causeRevision) return null
        return receipt
    }

    internal data class ReceiptCondition(val tool: String, val operation: String, val status: String)
    private fun condition(receipt: CharacterExperienceLearning.Receipt) =
        ReceiptCondition(receipt.tool,receipt.operation,receipt.status)

    /** Only current observed receipts count; sequence advances on distinct observations. */
    internal fun matchConditions(mode: String, required: List<ReceiptCondition>,
        inhibitors: List<ReceiptCondition>, observed: List<ReceiptCondition>): Boolean {
        if (required.isEmpty() || observed.any { it in inhibitors }) return false
        return when (mode) {
            "any" -> required.any { it in observed }
            "all" -> required.groupingBy { it }.eachCount().all { (condition,count) ->
                observed.count { it == condition } >= count
            }
            "sequence" -> {
                var index = 0
                observed.forEach { if (index < required.size && required[index] == it) index++ }
                index == required.size
            }
            else -> false
        }
    }

    private fun resolveCondition(role: String, ref: JSONObject): ReceiptCondition? {
        val event = CharacterActionEvidence.resolve(role,ref.optString("source")) ?: return null
        if (event.revision != ref.optLong("revision")) return null
        return liveReceipt(event)?.let(::condition)
    }

    private fun makeConditionRefs(role: String, ids: JSONArray?): JSONArray {
        require((ids?.length() ?: 0) <= 3) { "最多三个附加条件" }
        val result = JSONArray()
        val seen = mutableSetOf<String>()
        for (i in 0 until (ids?.length() ?: 0)) {
            val event = CharacterActionEvidence.resolve(role,ids!!.getString(i)) ?: error("条件回执不是本人有效证据")
            val receipt = liveReceipt(event) ?: error("条件回执已失效")
            require(receipt.tool != "self_workshop" && seen.add(event.id)) { "条件须为不同的真实外部工具回执" }
            result.put(JSONObject().put("source",event.id).put("revision",event.revision))
        }
        return result
    }

    /** An explicit bounded cross-frame window supplements the current observed receipts.
     * History can support a cue but cannot trigger one alone. */
    internal fun windowMatches(mode: String, required: List<ReceiptCondition>, inhibitors: List<ReceiptCondition>,
        current: List<ReceiptCondition>, orderedHistoryAndCurrent: List<ReceiptCondition>): Boolean =
        current.any { it in required } && matchConditions(mode,required,inhibitors,orderedHistoryAndCurrent)

    /** Project experience against the receipts in this decision's perception frame. */
    internal fun cueContext(role: String, root: JSONObject, observed: List<SharedTimelineEvent>): String {
        val rules = rows(arr(root, "workshopRules")).filterNot { it.optBoolean("retired") }
        if (rules.isEmpty() || observed.isEmpty()) return ""
        val events = observed.asReversed().mapNotNull { event ->
            if (event.characterId != role) return@mapNotNull null
            val current = CharacterActionEvidence.resolve(role, event.id)
                ?.takeIf { it.id == event.id && it.revision == event.revision } ?: return@mapNotNull null
            liveReceipt(current)?.let { current to it }
        }
        if (events.isEmpty()) return ""
        val maxWindow = rules.maxOf { it.optInt("windowHours").coerceIn(0,24) }
        val newest = events.maxOf { it.first.occurredAt }
        val recent by lazy {
            if (maxWindow == 0) emptyList() else SharedExperienceTimeline.recentExperienceReceiptEvents(
                role, newest.minusSeconds(maxWindow * 3600L), newest, limit = 161)
        }
        val cues = rules.asReversed().asSequence().mapNotNull { rule ->
            val source = CharacterActionEvidence.resolve(role, rule.optString("source")) ?: return@mapNotNull null
            if (source.revision != rule.optLong("revision")) return@mapNotNull null
            val original = liveReceipt(source) ?: return@mapNotNull null
            val created = runCatching { Instant.parse(rule.optString("createdAt")) }.getOrNull()
                ?: return@mapNotNull null
            val extra = rows(arr(rule,"conditions"))
            val inhibit = rows(arr(rule,"inhibitors"))
            val required = listOf(condition(original)) + extra.map { resolveCondition(role,it) ?: return@mapNotNull null }
            val inhibitors = inhibit.map { resolveCondition(role,it) ?: return@mapNotNull null }
            val sourceIds = (extra + inhibit).mapTo(hashSetOf(source.id)) { it.optString("source") }
            val current = events.filter { (event, _) -> event.id !in sourceIds && event.occurredAt.isAfter(created) }
                .distinctBy { it.first.id }.sortedBy { it.first.occurredAt }
            val mode = rule.optString("mode","all")
            val hours = rule.optInt("windowHours").coerceIn(0,24)
            val anchor = current.lastOrNull { condition(it.second) in required }?.first ?: return@mapNotNull null
            val since = newest.minusSeconds(hours * 3600L)
            if (hours > 0 && (anchor.occurredAt.isBefore(since) ||
                    recent.size > 160 && !recent.last().occurredAt.isBefore(since))) return@mapNotNull null
            val historical = if (hours == 0) emptyList() else recent.filter { !it.occurredAt.isBefore(since) }
                .mapNotNull { event -> liveReceipt(event)?.let { event to it } }
            val combined = if (hours == 0) current else (historical + current).filter { (event, _) ->
                event.id !in sourceIds && event.occurredAt.isAfter(created) &&
                    !event.occurredAt.isBefore(since) &&
                    !event.occurredAt.isAfter(newest)
            }.distinctBy { it.first.id }.sortedBy { it.first.occurredAt }
            // A tie cannot establish a strict chronological sequence.
            if (mode == "sequence" && combined.filter { condition(it.second) in required }
                    .groupBy { it.first.occurredAt }.any { it.value.size > 1 }) return@mapNotNull null
            if (!windowMatches(mode,required,inhibitors,current.map { condition(it.second) },combined.map { condition(it.second) })) return@mapNotNull null
            val matched = combined.filter { condition(it.second) in required }
            val event = anchor
            val linked = rule.optString("learningEvidenceId").ifBlank {
                source.id.takeIf { CharacterLearningLedger.hasStoredCircuitInsight(role,it) }.orEmpty()
            }
            val insight = if (linked.isNotBlank()) CharacterLearningLedger.circuitInsight(role,linked)
                ?: return@mapNotNull null else rule.optString("advice").take(240)
            val application = if (linked.isNotBlank())
                "；若实际采用，请用已有 learningApplication 标注 sourceEvidenceId=$linked 和 howApplied，结果及反馈由成长台账核验"
                else ""
            event.id to "经验=${rule.optString("id")}；当前回执=${matched.joinToString(",") { it.first.id }}；原回执=${source.id}；$insight$application"
        }.distinctBy { it.first }.take(3).map { it.second }.toList()
        return if (cues.isEmpty()) "" else "【本人过去写下的经验｜供这次判断参考】\n" + cues.joinToString("\n")
    }

    /** Keep only exact source references in persisted read receipts. Rendering
     * them never observes another read or reruns the original tool. */
    internal fun memoryReceiptRefs(role: String, result: JSONObject, op: String): JSONArray {
        val ids = if (op == "memory_read") listOf(result.optString("id")) else
            rows(arr(result,"memories")).map { it.optString("id") }
        val byId = validMemories(role).associateBy { it.id }
        return JSONArray(ids.distinct().take(8).mapNotNull { id ->
            byId[id]?.let { JSONObject().put("id",id).put("revision",associationVersion(it)) }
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
        return renderMemoryRefs(refs,validMemories(role))
    }

    /** Cheap intuition catalogue: titles/purposes only, no programs or memories. */
    internal fun decisionContext(root: JSONObject): String = listOf(WorkshopHtmlWorks.context(root),
        rows(arr(root,"workshopTools")).filterNot { it.optBoolean("retired") }
            .takeLast(12).mapNotNull { item ->
                val history = item.optJSONArray("versions") ?: return@mapNotNull null
                val version = history.optJSONObject(history.length()-1) ?: return@mapNotNull null
                version.optString("title").take(36) + "：" + version.optString("purpose").take(70)
            }.joinToString("；")).filter(String::isNotBlank).joinToString("；").take(1500)

    internal fun context(role: String, root: JSONObject): String {
        val tools = rows(arr(root,"workshopTools")).filterNot { it.optBoolean("retired") }.takeLast(4)
        val works = WorkshopHtmlWorks.context(root).takeIf(String::isNotBlank)?.let { "【本人HTML作品目录】$it" }.orEmpty()
        if (tools.isEmpty()) return works
        return works + "\n" + tools.joinToString("\n",prefix="【本人已研发的工具】\n") {
            val versions = it.getJSONArray("versions")
            val current = versions.getJSONObject(versions.length()-1)
            "id=" + it.optString("id") + "；" + current.optString("title").take(80) +
                "；用途=" + current.optString("purpose").take(120)
        }
    }

    internal fun execute(role: String, root: JSONObject, args: JSONObject): Pair<JSONObject, Boolean> {
        val op = args.getString("op")
        if (op.startsWith("work_")) return WorkshopHtmlWorks.execute(root,args)
        val tools = arr(root, "workshopTools")
        val links = arr(root, "workshopLinks")
        val rules = arr(root, "workshopRules")
        val memoryCues = arr(root,"workshopMemoryCues")
        val id = args.optString("id").trim()
        val found = rows(tools).firstOrNull { it.optString("id") == id }
        val versions = found?.optJSONArray("versions")
        val current = versions?.optJSONObject(versions.length() - 1)
        when (op) {
            "list" -> {
                val list = JSONArray()
                rows(tools).forEach { item ->
                    val all = item.optJSONArray("versions") ?: return@forEach
                    val last = all.optJSONObject(all.length()-1) ?: return@forEach
                    list.put(JSONObject().put("id",item.optString("id"))
                        .put("title",last.optString("title")).put("purpose",last.optString("purpose"))
                        .put("version",all.length()).put("retired",item.optBoolean("retired")))
                }
                return ok("已读取本人研发工具目录").put("tools",list)
                    .put("links", JSONArray(rows(links).map { JSONObject().put("from", it.optString("from")).put("to", it.optString("to")) }))
                    .put("rules", rules)
                    .put("memoryCueIds",JSONArray(rows(memoryCues).map { it.optString("id") })) to false
            }
            "audit" -> {
                val valid = validMemories(role).associateBy { it.id }
                val issues = JSONArray()
                rows(memoryCues).forEach { cue ->
                    val memory = valid[cue.optString("id")]
                    if (memory == null || !matchesAssociationVersion(memory,cue.optString("revision")))
                        issues.put(JSONObject().put("kind","stale_memory_cue").put("id",cue.optString("id")))
                }
                rows(rules).filterNot { it.optBoolean("retired") }.forEach { rule ->
                    val source = CharacterActionEvidence.resolve(role,rule.optString("source"))
                    if (source == null || source.revision != rule.optLong("revision") || liveReceipt(source)==null ||
                        (rows(arr(rule,"conditions")) + rows(arr(rule,"inhibitors"))).any { resolveCondition(role,it)==null })
                        issues.put(JSONObject().put("kind","stale_rule").put("id",rule.optString("id")))
                    else {
                        val linked = rule.optString("learningEvidenceId")
                        if (linked.isBlank()) {
                            issues.put(JSONObject().put("kind","legacy_rule_needs_review").put("id",rule.optString("id"))
                                .put("sourceEvidenceId",rule.optString("source")))
                        } else {
                            val review = CharacterLearningLedger.circuitReview(role, linked)
                            val kind = when {
                                review == null -> "stale_learning_reference"
                                review.withheldReason.isNotBlank() -> "learning_feedback_needs_review"
                                else -> null
                            }
                            if (kind != null) issues.put(JSONObject().put("kind", kind).put("id",rule.optString("id"))
                                .put("learningEvidenceId", linked).put("reason", review?.withheldReason.orEmpty()))
                        }
                    }
                }
                (rows(links) + rows(arr(root,"workshopLearnedLinks"))).forEach { link ->
                    val a = valid[link.optString("from")]
                    val b = valid[link.optString("to")]
                    if (a == null || b == null || !matchesAssociationVersion(a,link.optString("fromRevision")) ||
                        !matchesAssociationVersion(b,link.optString("toRevision")))
                        issues.put(JSONObject().put("kind","stale_link").put("from",link.optString("from")).put("to",link.optString("to")))
                }
                return ok("已检查来源完整性；仅列问题，不删除原始记录")
                    .put("issueCount",issues.length()).put("issues",JSONArray(rows(issues).take(20))) to false
            }
            "memory_cue_set", "memory_cue_clear" -> {
                require(id.isNotBlank())
                val remaining = rows(memoryCues).filterNot { it.optString("id")==id }
                if (op == "memory_cue_clear") {
                    root.put("workshopMemoryCues",JSONArray(remaining))
                    return ok("已撤下该召回情境，不改变记忆原文") to (remaining.size != memoryCues.length())
                }
                val memory = validMemories(role).firstOrNull { it.id==id } ?: error("不是本人有效记忆")
                val whenToRead = args.getString("whenToRead").trim()
                require(whenToRead.length in 4..160 && remaining.size < 64)
                root.put("workshopMemoryCues",JSONArray(remaining + JSONObject().put("id",id)
                    .put("revision",associationVersion(memory)).put("when",whenToRead)))
                return ok("已设置召回情境，不改变原记忆") to true
            }
            "memory_search" -> {
                val query = args.getString("query").trim()
                require(query.length in 1..160)
                val valid = validMemories(role)
                val hits = (contextMatches(root,valid,query) + MemoryAssociationPolicy.localRelevant(valid,query,8))
                    .distinctBy { it.id }.take(8)
                val result = JSONArray()
                hits.forEach { result.put(JSONObject().put("id",it.id).put("content",it.content.take(350))) }
                return ok("已本地检索有效记忆").put("memories",result) to false
            }
            "memory_read" -> {
                val memory = validMemories(role).firstOrNull { it.id == id } ?: error("不是本人有效记忆")
                observeRead(root,memory,Instant.now())
                return ok("已主动读取本人有效记忆").put("id",memory.id)
                    .put("content",memory.content.take(1000))
                    .put("whenToRead", rows(memoryCues).firstOrNull {
                        it.optString("id")==id && matchesAssociationVersion(memory,it.optString("revision"))
                    }?.optString("when").orEmpty()) to true
            }
            "rule_create" -> {
                val source = CharacterActionEvidence.resolve(role,args.getString("sourceEvidenceId"))
                    ?: error("没有本人的实际工具回执")
                val receipt = liveReceipt(source) ?: error("来源不是有效的工具回执")
                require(receipt.tool != "self_workshop" && receipt.status in setOf(
                    "succeeded", "observed", "verified", "failed", "unverified", "requested_unverified", "waiting_user",
                )) {
                    "只支持已有终态或明确未证实的真实工具反馈"
                }
                val linked = args.optString("learningEvidenceId").trim().ifBlank {
                    source.id.takeIf { CharacterLearningLedger.hasStoredCircuitInsight(role,it) }.orEmpty()
                }
                if (linked.isNotBlank()) require(CharacterLearningLedger.circuitInsight(role,linked) != null) {
                    "原成长认识已失效、修订或存在反证；先在成长系统核实"
                }
                val advice = if (linked.isBlank()) args.optString("advice").trim() else ""
                require((linked.isNotBlank() || advice.length in 5..240) && rules.length() < 32)
                val canonicalId = linked.ifBlank { source.id }
                val existing = rows(rules).filterNot { it.optBoolean("retired") }
                val revisesId = args.optString("revisesRuleId").trim()
                val revises = if (revisesId.isBlank()) null else {
                    existing.firstOrNull { it.optString("id") == revisesId }
                        ?: error("要修订的经验规则不存在或已停用")
                }
                if (revises != null) {
                    require(revises.optString("tool") == receipt.tool) { "修订须引用同一工具的回执" }
                    val previous = CharacterActionEvidence.resolve(role, revises.optString("source"))
                        ?.takeIf { it.revision == revises.optLong("revision") }?.let(::liveReceipt)
                    val previousOperation = previous?.operation ?: revises.optString("operation")
                    require(previousOperation.isBlank() || previousOperation == receipt.operation) { "修订须引用同一具体操作的回执" }
                }
                require(existing.none { it !== revises &&
                    it.optString("source")==source.id &&
                    (it.optString("learningEvidenceId")==canonicalId ||
                        it.optString("learningEvidenceId").isBlank() && it.optString("advice")==advice) }) { "已有相同经验规则" }
                val mode = args.optString("mode","all")
                require(mode in setOf("all","any","sequence")) { "未知组合条件" }
                val window = args.optInt("windowHours",0)
                require(window in 0..24 && (!args.has("windowHours") || args.opt("windowHours") is Number &&
                    args.optDouble("windowHours") == window.toDouble())) { "组合窗口须为0至24整小时，0为当前感知" }
                val conditions = makeConditionRefs(role,args.optJSONArray("conditionEvidenceIds"))
                val inhibitors = makeConditionRefs(role,args.optJSONArray("inhibitEvidenceIds"))
                require(rows(conditions).none { it.optString("source")==source.id }) { "主回执不可重复作为附加条件" }
                val positive = listOf(condition(receipt)) + rows(conditions).map { resolveCondition(role,it) ?: error("条件已失效") }
                require(rows(inhibitors).none { resolveCondition(role,it) in positive }) { "抑制条件与正向条件冲突" }
                // Validate the entire trigger first. New experience text belongs
                // exclusively to the existing evidence-validated learning ledger.
                // If the ledger write succeeds but the life-record write fails,
                // the valid insight remains available; retry can reference it.
                if (linked.isBlank()) {
                    val previousLearningId = revises?.optString("learningEvidenceId").orEmpty()
                    val previousTopic = previousLearningId.takeIf { it.isNotBlank() && it != source.id }
                        ?.let { CharacterLearningLedger.circuitRevisionTopic(role,it) }
                    val proposal = JSONObject().put("actionEvidenceId",source.id)
                        .put("topic",previousTopic ?: args.optString("topic").trim().take(90)
                            .ifBlank { receipt.tool + " " + receipt.operation.take(60) })
                        .put("understanding",advice).put("methodImpression",advice)
                        .put("applicableWhen",args.optString("applicableWhen").trim().take(180)
                            .ifBlank { "再次遇到同一实际操作的相应结果时，结合当时情境复核" })
                        .put("avoidWhen",args.optString("avoidWhen").trim().take(180))
                        .put("uncertainty","本人对真实回执的暂定认识，尚需实际应用及反馈检验")
                    if (previousTopic != null) proposal.put("revisesEvidenceId",previousLearningId)
                    require(CharacterLearningLedger.recordExperience(role,proposal) &&
                        CharacterLearningLedger.circuitInsight(role,canonicalId) != null) {
                        "经验未通过原成长台账来源校验，未创建触发规则"
                    }
                }
                val rule = JSONObject().put("id",java.util.UUID.randomUUID().toString())
                    .put("source",source.id).put("revision",source.revision)
                    .put("tool",receipt.tool).put("status",receipt.status)
                    .put("operation", receipt.operation)
                    .put("mode",mode).put("windowHours",window).put("conditions",conditions).put("inhibitors",inhibitors)
                    .put("learningEvidenceId",canonicalId).put("createdAt",Instant.now().toString())
                if (revises != null) {
                    revises.put("retired", true)
                    rule.put("revisesRuleId", revisesId)
                }
                rules.put(rule)
                root.put("workshopRules",rules)
                return ok("已保存经验提醒：新感知实际回执触发，按本人选择的有界窗口核实组合和抑制条件，仅供判断参考")
                    .put("id",rule.getString("id")).put("learningEvidenceId",canonicalId) to true
            }
            "rule_retire" -> {
                val rule = rows(rules).firstOrNull { it.optString("id")==id } ?: error("经验规则不存在")
                rule.put("retired",true)
                root.put("workshopRules",rules)
                return ok("已停用经验规则，历史保留") to true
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
            "test" -> {
                val outcomes = evaluateSamples(args.getJSONArray("program"), args.getJSONArray("tests"))
                return ok("已实际试算样例")
                    .put("passed", outcomes.all { it.getBoolean("passed") })
                    .put("samples", JSONArray(outcomes)) to false
            }
            "create", "revise", "rollback" -> {
                require(if (op == "create") id.isBlank() && tools.length() < 32 else found != null && !found.optBoolean("retired"))
                require((versions?.length() ?: 0) < 20) { "版本数已达上限" }
                val next = if (op == "rollback") {
                    val old = versions!!.getJSONObject(args.getInt("version") - 1)
                    JSONObject(old.toString())
                } else {
                    val title = args.getString("title").trim()
                    val purpose = args.getString("purpose").trim()
                    require(title.length in 1..80 && purpose.length in 1..240)
                    val program = args.getJSONArray("program")
                    val tests = args.getJSONArray("tests")
                    val failure = evaluateSamples(program, tests).firstOrNull { !it.getBoolean("passed") }
                    require(failure == null) {
                        "样例 ${failure?.optInt("sample")} 失败，候选未保存：" +
                            (failure?.opt("actual") ?: failure?.optString("error"))
                    }
                    JSONObject().put("title",title).put("purpose",purpose)
                        .put("program",program).put("tests",tests)
                }
                next.put("savedAt",Instant.now().toString())
                val item = found ?: JSONObject().put("id",java.util.UUID.randomUUID().toString())
                    .put("versions",JSONArray()).put("retired",false).also { tools.put(it) }
                val history = item.getJSONArray("versions")
                history.put(next)
                root.put("workshopTools",tools)
                return ok("已保存经过样例测试的工具版本（样例通过不代表所有输入均正确）")
                    .put("id",item.getString("id")).put("version",history.length()) to true
            }
            "read" -> {
                require(found != null && current != null)
                return ok("已读取本人工具定义").put("tool",found) to false
            }
            "run" -> {
                require(found != null && current != null && !found.optBoolean("retired")) { "工具不存在或已停用" }
                val value = calculate(current.getJSONArray("program"),args.getJSONObject("inputs"))
                return ok("已在本地实际计算").put("id",id).put("version",versions!!.length()).put("value",value) to false
            }
            "retire" -> {
                require(found != null)
                found.put("retired",true)
                root.put("workshopTools",tools)
                return ok("已停用工具，保留原版本") to true
            }
            else -> error("未知工坊操作")
        }
    }
}
