package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import com.jiacimu.lulu.system.LuluBackgroundPhoneArgumentPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlinx.coroutines.flow.asStateFlow

/** Evidence-linked reading AND everyday experience, applications and actual feedback. */
internal object CharacterLearningLedger {
    private var prefs: SharedPreferences? = null
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions = changes.asStateFlow()

    @Synchronized fun initialize(context: Context) {
        if (prefs == null) prefs = context.applicationContext
            .getSharedPreferences("lulu_learning_ledger_v1", Context.MODE_PRIVATE)
    }

    @Synchronized fun clearCharacter(characterId: String) {
        if (prefs?.edit()?.remove(characterId)?.remove(experienceCardsKey(characterId))?.commit() == true)
            changes.value += 1
    }

    data class InsightRow(
        val sourceEvidenceId: String,
        val topic: String,
        val understanding: String,
        val occurredAt: Instant = Instant.EPOCH,
        val uncertainty: String = "",
        val question: String = "",
        val applicableWhen: String = "",
        val fromExperience: Boolean = false,
        val avoidWhen: String = "",
        val sourceIds: List<String> = emptyList(),
        val sourceLabel: String = "",
        val sourceExcerpt: String = "",
        val interactionReflection: Boolean = false,
    )

    /** UI and recall use the same current, source-validated understanding.
     * Revised conclusions remain in the ledger but cannot compete with their replacement. */
    private fun activeRecords(characterId: String, tap: CrossSceneTurnShadow.Selection? = null): List<JSONObject> {
        val all = records(characterId)
        if (all.isEmpty()) return emptyList()
        // Keep evidence reads fresh and role scoped. Bound each batch so
        // a large ledger does not retain every original evidence body at once.
        val valid = all.chunked(24).flatMap { batch ->
            val roots = batch.asSequence().flatMap {
                sequenceOf(it.optString("sourceEvidenceId"), it.optString("revisesEvidenceId"))
            }.filter(String::isNotBlank).toSet()
            val references = batch.asSequence().flatMap {
                it.optJSONObject("evidenceRevisions")?.keys()?.asSequence() ?: emptySequence()
            }.toSet()
            val wanted = roots.flatMap { listOf(it, "$it:group:$characterId") } + references
            val evidence = SharedExperienceTimeline.withoutRecalledGroupSpeech(
                SharedExperienceTimeline.eventsByIds(characterId, wanted),
            ).associateBy(SharedTimelineEvent::id)
            val sourceLookup = { id: String ->
                val direct = evidence[id.trim()]
                val group = evidence["$id:group:$characterId"]
                when {
                    id !in roots -> source(characterId, id)
                    direct == null -> group
                    group == null -> direct
                    direct.occurredAt == group.occurredAt -> source(characterId, id)
                    direct.occurredAt < group.occurredAt -> direct
                    else -> group
                }
            }
            val dependencyLookup = { ids: Collection<String> ->
                if (ids.all { it in references }) {
                    ids.map(String::trim).filter(String::isNotBlank).distinct().mapNotNull(evidence::get)
                } else {
                    SharedExperienceTimeline.withoutRecalledGroupSpeech(
                        SharedExperienceTimeline.eventsByIds(characterId, ids),
                    )
                }
            }
            batch.filter {
                valid(characterId, it, all, sourceLookup = sourceLookup, dependencyLookup = dependencyLookup)
            }
        }
        val replaced = valid.mapTo(hashSetOf()) { it.optString("revisesEvidenceId") }
        return valid.filter { item ->
            val current = item.optString("sourceEvidenceId") !in replaced
            if (current) tap?.accept(item)
            current
        }
    }

    private data class ApplicationReview(val attempt: JSONObject, val feedback: List<JSONObject>)

    private fun liveStatements(characterId: String, entries: JSONArray?, excluded: Set<String>): List<JSONObject> =
        (0 until (entries?.length() ?: 0)).mapNotNull { index ->
            val item = entries?.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("evidenceId")
            if (id in excluded) return@mapNotNull null
            item.takeIf { source(characterId, id)?.let { event ->
                event.evidenceKind == EventEvidenceKind.UserStatement &&
                    event.revision == item.optLong("revision", -1L)
            } == true }
        }

    private fun openChallenges(characterId: String, row: JSONObject, excluded: Set<String> = emptySet()) =
        liveStatements(characterId, row.optJSONArray("challenges"), excluded)

    private fun applicationReviews(characterId: String, row: JSONObject, excluded: Set<String>): List<ApplicationReview> {
        val applications = row.optJSONArray("applications") ?: return emptyList()
        return (0 until applications.length()).mapNotNull(applications::optJSONObject)
            .filter { validApplication(characterId, it, excluded) }
            .map { ApplicationReview(it, liveStatements(characterId, it.optJSONArray("feedback"), excluded)) }
    }

    private fun adverseFeedback(reviews: List<ApplicationReview>): Boolean =
        reviews.any { review -> review.feedback.any { it.optString("evaluation") in setOf("unhelpful", "mixed") } }

    private fun methodOutcome(row: JSONObject, reviews: List<ApplicationReview>, challenged: Boolean): String = when {
        challenged -> "有待核对的反证"
        adverseFeedback(reviews) -> "有不适合或混合反馈，复用前重新判断情境"
        reviews.lastOrNull()?.attempt?.optString("executionStatus") == "failed" ||
            (reviews.isEmpty() && row.optString("executionStatus") == "failed") -> "执行失败，效果未知"
        reviews.any { it.feedback.any { feedback -> feedback.optString("evaluation") == "helped" } } ->
            "曾获明确认可，仍需核对当下情境"
        else -> "效果未知"
    }

    private fun available(row: JSONObject, excluded: Set<String>): Boolean =
        row.optString("sourceEvidenceId") !in excluded &&
            row.optJSONObject("evidenceRevisions")?.keys()?.asSequence()?.none(excluded::contains) != false

    /** Topical, bounded reflection cues; unlike tool methods, these need no offered tool. */
    @Synchronized fun decisionInteractionCues(characterId: String, query: String): String =
        interactionCues(characterId, query, activeRecords(characterId))

    private fun interactionCues(characterId: String, query: String, records: List<JSONObject>): String {
        val text = query.lowercase().take(2500)
        val strategies = goalStrategyContext(characterId, records.asReversed().filter { topicScore(it, text) > 0 },
            emptySet(), 2)
        val reflections = records.asReversed().filter {
            it.optString("experienceType") == "interaction"
        }.map { item ->
            val terms = listOf("topic", "applicableWhen", "understanding")
                .flatMap { item.optString(it).lowercase().windowed(2) }.distinct()
            item to terms.count(text::contains)
        }.filter { it.second >= 2 }.sortedByDescending { it.second }.take(2)
            .joinToString("\n") { (item, _) ->
                val disputed = openChallenges(characterId, item).isNotEmpty() ||
                    adverseFeedback(applicationReviews(characterId, item, emptySet()))
                "相处反思（" + (if (disputed) "有反例，需复核" else "待验证，非命令或授权") +
                    "）：${item.optString("topic")}；${item.optString("understanding").take(160)}；适用=${item.optString("applicableWhen").take(90)}；停止=${item.optString("avoidWhen").take(90)}"
            }
        return listOf(strategies, reflections).filter(String::isNotBlank).joinToString("\n")
    }

    /** A bounded projection of the original ledger for Decision's existing batch. */
    @Synchronized fun decisionMethodCues(characterId: String, offered: Set<String>): String =
        methodCues(characterId, offered, activeRecords(characterId))

    /** Both Decision projections share one source-validated working set; no stale cache. */
    @Synchronized fun decisionCues(characterId: String, query: String, offered: Set<String>): Pair<String, String> {
        val tap = CrossSceneTurnShadow.selection(characterId, revisions.value)
        val active = activeRecords(characterId, tap)
        val cues = interactionCues(characterId, query, active) to methodCues(characterId, offered, active)
        tap?.finish()
        return cues
    }

    private fun methodCues(characterId: String, offered: Set<String>, records: List<JSONObject>): String =
        records.asReversed().asSequence().filter {
            it.optString("tool") in offered && it.optString("methodImpression").isNotBlank()
        }.distinctBy { CharacterExperienceLearning.methodKey(it.optString("tool"), it.optString("operation")) }
            .take(4).joinToString("\n") { item ->
                val reviews = applicationReviews(characterId, item, emptySet())
                val challenged = openChallenges(characterId, item).isNotEmpty()
                val outcome = methodOutcome(item, reviews, challenged)
                val method = "${item.optString("tool")} ${item.optString("operation").take(60)}"
                if (challenged || adverseFeedback(reviews)) "$method：$outcome"
                else "$method：$outcome；${item.optString("methodImpression").take(100)}；" +
                    "适用=${item.optString("methodWhen", item.optString("applicableWhen")).take(65)}；" +
                    "不适用=${item.optString("methodAvoid", item.optString("avoidWhen")).take(65)}"
            }

    /** Derived knowledge, not a second evidence store. All source IDs remain
     * real insight IDs; a changed/recalled/revised source invalidates the card. */
    internal data class MethodReviewSource(val id: String, val tool: String,
        val body: String, val conditions: String, val stamp: String, val caution: Boolean)

    private fun methodReviewSource(characterId: String, row: JSONObject,
        excluded: Set<String>): MethodReviewSource {
        val id = row.optString("sourceEvidenceId")
        val tool = row.optString("tool")
        val reviews = applicationReviews(characterId, row, excluded)
        val challenged = openChallenges(characterId, row, excluded).isNotEmpty()
        val outcome = methodOutcome(row, reviews, challenged)
        val goalOutcome = row.optString("goalOutcome")
        val impression = row.optString("methodImpression").ifBlank { row.optString("understanding") }
        val conditions = buildString {
            append("操作=${row.optString("operation").take(80)}；效果=$outcome")
            append("；适用=${row.optString("methodWhen", row.optString("applicableWhen")).take(160)}")
            append("；不适用=${row.optString("methodAvoid", row.optString("avoidWhen")).take(160)}")
            if (goalOutcome in setOf("helped", "unhelpful") && row.optString("feedbackEvidenceId").isNotBlank())
                append("；目标=${row.optString("targetGoal").take(60)}；真实反馈=$goalOutcome")
        }
        val body = "$conditions；认识=${impression.take(300)}"
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
            .digest((row.toString() + "\n" + body).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return MethodReviewSource(id, tool, body, conditions, fingerprint,
            challenged || adverseFeedback(reviews) || goalOutcome == "unhelpful" ||
                row.optString("executionStatus") in setOf("failed", "denied", "unverified", "requested_unverified"))
    }

    private fun hasToolExperience(row: JSONObject): Boolean =
        row.optString("tool").isNotBlank() &&
            (row.optString("methodImpression").isNotBlank() ||
                row.optString("kind") == "experience" && row.optString("understanding").isNotBlank())

    private fun experienceCardsKey(characterId: String) = "experience-cards-v1:$characterId"

    private fun experienceCards(characterId: String): List<JSONObject> {
        val array = runCatching { JSONArray(prefs?.getString(experienceCardsKey(characterId), "[]")) }
            .getOrDefault(JSONArray())
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }

    private fun cardSourceIds(card: JSONObject): Set<String> =
        card.optJSONObject("sources")?.keys()?.asSequence()?.toSet().orEmpty()

    private fun validCard(card: JSONObject, sources: Map<String, MethodReviewSource>): Boolean {
        val stamps = card.optJSONObject("sources") ?: return false
        val ids = cardSourceIds(card)
        return ids.size >= 2 && ids.all { id ->
            sources[id]?.let { it.tool == card.optString("tool") && it.stamp == stamps.optString(id) } == true
        }
    }

    /** One small optional batch in the EXISTING low-frequency reflection.
     * Prioritize tools with the largest uncovered backlog; no new API call. */
    @Synchronized fun methodConsolidationBatch(characterId: String): List<MethodReviewSource> {
        val groups = activeRecords(characterId).asReversed().filter(::hasToolExperience)
            .groupBy { it.optString("tool") }.values.sortedByDescending { it.size }
        val cards = experienceCards(characterId)
        for (rows in groups) {
            if (rows.size < 2) continue
            val sources = rows.map { methodReviewSource(characterId, it, emptySet()) }
            val byId = sources.associateBy { it.id }
            val valid = cards.filter { validCard(it, byId) }
            val covered = valid.flatMap { cardSourceIds(it) }.toSet()
            val pending = sources.filter { it.id !in covered }
            if (pending.isEmpty()) continue
            // A new insight may extend an existing compact card. Reuse its
            // complete sources, rather than waiting for four more raw records.
            if (pending.size < 8) {
                val expandable = valid.firstOrNull { cardSourceIds(it).size in 2..7 }
                if (expandable != null) {
                    val prior = cardSourceIds(expandable).map(byId::getValue)
                    return pending.take(8 - prior.size) + prior
                }
            }
            if (pending.size >= 2) return pending.take(8)
        }
        return emptyList()
    }

    /** Model proposes a synthesis of already validated insights. It cannot
     * rewrite or retire the original insights, grant permissions or fabricate
     * new evidence. Only exact offered source snapshots may be committed. */
    @Synchronized fun recordMethodConsolidation(characterId: String, proposal: JSONObject,
        offered: List<MethodReviewSource>): Boolean {
        val storage = prefs ?: return false
        val array = proposal.optJSONArray("sourceExperienceIds") ?: return false
        if (array.length() !in 2..8) return false
        val ids = (0 until array.length()).map { array.optString(it).trim() }.toSet()
        if (ids.size != array.length() || ids.any(String::isBlank)) return false
        val tool = proposal.optString("tool").trim()
        val summary = proposal.optString("summary").trim()
        if (summary.length !in 10..700 || tool.isBlank()) return false
        val allowed = offered.associateBy { it.id }
        if (ids.any { allowed[it]?.tool != tool }) return false
        val live = activeRecords(characterId).filter { it.optString("sourceEvidenceId") in ids && hasToolExperience(it) }
            .map { methodReviewSource(characterId, it, emptySet()) }.associateBy { it.id }
        if (ids.any { live[it] != allowed[it] }) return false
        // Preserve exact conditions and outcome distinctions separately in
        // the projection; a generated summary is only a revisable synthesis.
        val stamps = JSONObject().apply { ids.forEach { put(it, live.getValue(it).stamp) } }
        val card = JSONObject().put("tool", tool).put("summary", summary).put("sources", stamps)
        val previous = experienceCards(characterId)
        if (previous.any { it.toString() == card.toString() }) return false
        // A partial overlap must not discard the untouched part of an
        // existing synthesis. Old invalid cards may safely fall back to raw.
        val overlapping = previous.filter { cardSourceIds(it).intersect(ids).isNotEmpty() }
        val otherIds = overlapping.flatMap { cardSourceIds(it) }.toSet() - ids
        if (otherIds.isNotEmpty()) {
            val otherLive = activeRecords(characterId).filter {
                it.optString("sourceEvidenceId") in otherIds && hasToolExperience(it)
            }.map { methodReviewSource(characterId, it, emptySet()) }.associateBy { it.id }
            if (overlapping.any { validCard(it, live + otherLive) && !ids.containsAll(cardSourceIds(it)) })
                return false
        }
        val next = JSONArray(previous.filter { cardSourceIds(it).intersect(ids).isEmpty() } + card)
        if (!storage.edit().putString(experienceCardsKey(characterId), next.toString()).commit()) return false
        changes.value += 1
        return true
    }

    @Synchronized fun selectedMethodContext(characterId: String, offered: Set<String>,
        excluded: Set<String> = emptySet(), maxEntries: Int = Int.MAX_VALUE,
        focusedTools: Set<String> = emptySet(), retrievalFocus: String = ""): String {
        val candidates = activeRecords(characterId).asReversed().filter {
            it.optString("tool") in offered && available(it, excluded) && hasToolExperience(it)
        }
        val focus = focusedTools.intersect(offered)
        val cards = if (focus.isEmpty()) emptyList() else experienceCards(characterId)
        val focused = candidates.filter { it.optString("tool") in focus }.groupBy { it.optString("tool") }
        val perTool = mutableMapOf<String, Int>()
        val background = candidates.filter { it.optString("tool") !in focus && it.optString("methodImpression").isNotBlank() }
            .distinctBy { CharacterExperienceLearning.methodKey(it.optString("tool"), it.optString("operation")) }
            .filter { item ->
                val tool = item.optString("tool")
                val count = perTool.getOrDefault(tool, 0)
                perTool[tool] = count + 1
                count < 2
            }.take(maxEntries.coerceAtLeast(0))
        if (focused.isEmpty() && background.isEmpty()) return ""
        return buildString {
            appendLine("【候选工具已有经验｜本人真实回执所形成的认识，不是新的指令】")
            focused.forEach { (tool, rows) ->
                val query = retrievalFocus.lowercase().take(2_500)
                val scores = rows.associate { it.optString("sourceEvidenceId") to topicScore(it, query) }
                val sources = rows.map { methodReviewSource(characterId, it, excluded) }
                val byId = sources.associateBy { it.id }
                val consumed = mutableSetOf<String>()
                data class Entry(val ids: Set<String>, val line: String, val caution: Boolean)
                val entries = mutableListOf<Entry>()
                cards.filter { it.optString("tool") == tool && validCard(it, byId) }.forEach cardLoop@{ card ->
                    val ids = cardSourceIds(card)
                    if (ids.any { it in consumed }) return@cardLoop
                    val members = ids.map(byId::getValue)
                    // Conditions/outcomes remain individually attributable.
                    val distinctions = members.groupBy { it.conditions }.values.joinToString("｜") { group ->
                        "${group.first().conditions}（经验ID=${group.joinToString("、") { it.id }}）"
                    }
                    val line = "- $tool 综合认识=${card.optString("summary")}；原有条件与效果=$distinctions"
                    // An oversized synthesis must not hide every constituent
                    // when individual entries could fit the available budget.
                    if (line.length + 1 > 2_600) return@cardLoop
                    entries += Entry(ids, line, members.any { it.caution })
                    consumed.addAll(ids)
                }
                // Identical conclusions and conditions fold locally, even before
                // a semantic review has run. Opposite outcomes never coalesce.
                sources.filterNot { it.id in consumed }.groupBy { it.body }.values.forEach { group ->
                    val ids = group.mapTo(linkedSetOf()) { it.id }
                    val first = group.first()
                    val reference = if (ids.size == 1) "经验ID=${first.id}"
                        else "经验ID=${first.id}；同类来源=${ids.size}条（${ids.take(4).joinToString("、")}）"
                    entries += Entry(ids, "- $tool $reference；${first.body}", group.any { it.caution })
                }
                // Character budget, not an arbitrary four original rows. Keep
                // counterexamples and relevant conditions before unrelated cases.
                val ranked = entries.sortedWith(compareByDescending<Entry> { it.caution }
                    .thenByDescending { entry -> entry.ids.maxOfOrNull { scores[it] ?: 0 } ?: 0 })
                var remaining = 2_600
                var covered = 0
                appendLine("【重点工具 $tool｜${sources.size}条有效来源，已按经验整理】")
                ranked.forEach { entry ->
                    if (entry.line.length + 1 <= remaining) {
                        appendLine(entry.line)
                        remaining -= entry.line.length + 1
                        covered += entry.ids.size
                    }
                }
                if (covered < sources.size)
                    appendLine("另有${sources.size - covered}条来源未展开；旧经验仍在原台账，不能视为遗忘或失效。")
            }
            background.forEach { item ->
                val row = methodReviewSource(characterId, item, excluded)
                appendLine("- ${row.tool} 经验ID=${row.id}；${row.body}")
            }
        }.trim()
    }

    /** Project active, evidence-linked learning into the common index. */
    @Synchronized fun embeddingEntries(characterId: String): List<com.jiacimu.lulu.core.MemoryEntry> =
        activeRecords(characterId).mapNotNull { item ->
            val id = item.optString("sourceEvidenceId")
            val main = source(characterId, id) ?: return@mapNotNull null
            val dependencies = linkedMapOf(main.id to main.revision)
            val versions = item.optJSONObject("evidenceRevisions")
            if (versions != null) {
                for (key in versions.keys().asSequence()) {
                    val event = source(characterId, key) ?: return@mapNotNull null
                    if (event.revision != versions.optLong(key, -1L)) return@mapNotNull null
                    dependencies[event.id] = event.revision
                }
            }
            val fields = listOf("topic", "understanding", "question", "uncertainty",
                "applicableWhen", "avoidWhen", "tool", "operation", "executionStatus",
                "methodImpression", "methodWhen", "methodAvoid", "feedbackQuote")
                .mapNotNull { key -> item.optString(key).trim().takeIf(String::isNotBlank) }
            if (fields.isEmpty()) return@mapNotNull null
            com.jiacimu.lulu.core.MemoryEntry(
                MemoryAuxiliaryIndex.learningId(characterId, id), characterId,
                fields.joinToString("；"), com.jiacimu.lulu.core.MemoryKind.Fact,
                "timeline-events:" + dependencies.keys.joinToString("|"), main.occurredAt,
                main.occurredAt, 5, false, true, subject = item.optString("topic"),
                slot = if (item.optString("kind") == "experience") "工具与相处经验" else "学习理解",
                sourceRevisions = dependencies)
        }

    /** Material text and real source stay intact; this only erases this role's
     * interpretation and all revisions that depended on it. */
    @Synchronized fun listInsights(characterId: String): List<InsightRow> {
        return activeRecords(characterId).asReversed()
            .mapNotNull { entry ->
                val id = entry.optString("sourceEvidenceId")
                if (id.isBlank()) null else InsightRow(
                    id, entry.optString("topic"),
                    entry.optString("understanding").ifBlank { entry.optString("question") },
                    source(characterId, id)?.occurredAt ?: Instant.EPOCH,
                    entry.optString("uncertainty"), entry.optString("question"),
                    entry.optString("applicableWhen"), entry.optString("kind") == "experience",
                    entry.optString("avoidWhen"),
                    entry.optJSONObject("evidenceRevisions")?.keys()?.asSequence()?.toList() ?: listOf(id),
                    sourceLabel = if (entry.optString("experienceType") == "interaction") "用户真实反馈 · 新办法尚待验证" else virtualReadingLabel(entry),
                    sourceExcerpt = if (entry.optString("experienceType") == "interaction") entry.optString("feedbackQuote") else entry.optString("virtualExcerpt"),
                    interactionReflection = entry.optString("experienceType") == "interaction")
            }
    }

    @Synchronized fun deleteInsight(characterId: String, sourceEvidenceId: String): Boolean {
        if (prefs == null || sourceEvidenceId.isBlank()) return false
        val all = records(characterId)
        val removed = mutableSetOf(sourceEvidenceId)
        var previousSize: Int
        var remaining = all.toList()
        do {
            previousSize = remaining.size
            remaining = remaining.filterNot { item ->
                val id = item.optString("sourceEvidenceId")
                val direct = id in removed || item.optString("revisesEvidenceId") in removed
                if (direct) removed += id
                direct
            }
        } while (remaining.size < previousSize)
        if (remaining.size == all.size) return false
        save(characterId, remaining)
        // Only the learning stage is reset; original sources remain available as
        // genuinely read material without the rejected model conclusion.
        CharacterLearningAgenda.withdrawInsight(characterId, removed)
        return true
    }

    private fun records(characterId: String): MutableList<JSONObject> {
        val raw = runCatching { JSONArray(prefs?.getString(characterId, "[]")) }.getOrDefault(JSONArray())
        return (0 until raw.length()).mapNotNull(raw::optJSONObject).toMutableList()
    }

    private fun save(characterId: String, items: List<JSONObject>) {
        val value = JSONArray()
        // A working-set limit belongs in recall, not in durable lifelong learning.
        items.forEach(value::put)
        check(prefs!!.edit().putString(characterId, value.toString()).commit()) {
            "学习记录未能保存"
        }
        changes.value += 1
    }

    private fun source(characterId: String, id: String): SharedTimelineEvent? =
        if (id.isBlank()) null else SharedExperienceTimeline.withoutRecalledGroupSpeech(SharedExperienceTimeline.eventsByIds(
            characterId, listOf(id, "$id:group:$characterId"),
        )).firstOrNull()

    private fun materialSource(role: String, event: SharedTimelineEvent): Boolean {
        if (event.source in setOf("xiaohongshu-webview", "xiaohongshu-mcp") &&
            event.evidenceKind == EventEvidenceKind.Observation) {
            val material = runCatching { JSONObject(event.content) }.getOrNull() ?: return false
            // Genuine XHS cards carry xsec_source/xsec_token in the query.
            // Do not reject an actually read post merely for the platform's
            // official parameters; validate the trusted scheme, host and
            // canonical note path separately, never with a full-URL regex.
            val url = runCatching {
                android.net.Uri.parse(material.optString("url"))
            }.getOrNull() ?: return false
            return material.optString("text").isNotBlank() &&
                url.scheme.equals("https", ignoreCase = true) &&
                url.host.equals("www.xiaohongshu.com", ignoreCase = true) &&
                Regex("^/explore/[a-zA-Z0-9]{12,40}/?$").matches(url.path.orEmpty())
        }
        if (event.source.startsWith("reading:")) return true // Existing authoritative reading compatibility.
        if (!event.source.startsWith("learning-material:") ||
            event.evidenceKind != EventEvidenceKind.Observation) return false
        val payload = runCatching { JSONObject(event.content) }.getOrNull() ?: return false
        val origin = source(role, payload.optString("originId")) ?: return false
        return origin.revision == payload.optLong("originRevision", -1) &&
            payload.optString("text").length >= 120 && payload.optString("url").startsWith("https://")
    }

    private fun virtualScreenResult(event: SharedTimelineEvent): JSONObject? {
        if (event.taskId.isBlank() || event.id != "tool-${event.characterId}-${event.taskId}") return null
        val receipt = CharacterExperienceLearning.receipt(event) ?: return null
        if (receipt.tool != "background_phone" || !receipt.success) return null
        val envelope = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
        val result = envelope.optJSONObject("result") ?:
            runCatching { JSONObject(envelope.optString("result")) }.getOrNull() ?: return null
        return result.takeIf {
            it.optString("mode") == LuluBackgroundPhoneArgumentPolicy.INDEPENDENT_MODE &&
                it.optInt("displayId") > 0 && it.optString("packageName").isNotBlank() &&
                it.optBoolean("targetWindowVerified") && it.optString("screenSnapshotId").isNotBlank() &&
                !it.optBoolean("actionFrameUnverified") && !it.optBoolean("replayedHistoricalReceipt")
        }
    }

    private fun comparableExcerpt(text: String): String = text.filterNot(Char::isWhitespace)

    private fun matchesVirtualText(result: JSONObject, excerpt: String): Boolean {
        val reference = comparableExcerpt(excerpt)
        return reference.length >= 8 && result.optString("visibleText").let(::comparableExcerpt).contains(reference)
    }

    private fun hasVirtualImage(result: JSONObject): Boolean =
        result.optBoolean("frameValidated") && result.optBoolean("imageForwardedToRole") &&
            !result.optBoolean("frameBlack")

    private fun virtualReadingLabel(entry: JSONObject): String = when (entry.optString("virtualReading")) {
        "text" -> "后台虚拟屏 · 已核对可见原文"
        "image" -> "后台虚拟屏 · 画面心得"
        else -> ""
    }

    private fun storedVirtualReadingValid(result: JSONObject?, entry: JSONObject): Boolean {
        if (result == null) return false
        return when (entry.optString("virtualReading")) {
            "text" -> matchesVirtualText(result, entry.optString("virtualExcerpt"))
            "image" -> hasVirtualImage(result) && entry.optString("virtualExcerpt").isBlank()
            else -> false
        }
    }

    /** Same evidence rules for attaching already-read material and later recall. */
    fun isMaterialEvidence(characterId: String, evidenceId: String): Boolean =
        source(characterId, evidenceId)?.let { materialSource(characterId, it) } == true

    private fun valid(
        characterId: String, item: JSONObject, all: List<JSONObject> = records(characterId),
        visited: Set<String> = emptySet(),
        sourceLookup: (String) -> SharedTimelineEvent? = { source(characterId, it) },
        dependencyLookup: ((Collection<String>) -> List<SharedTimelineEvent>)? = null,
    ): Boolean {
        val id = item.optString("sourceEvidenceId")
        if (id.isBlank() || id in visited) return false
        val event = sourceLookup(id) ?: return false
        val experience = item.optString("kind") == "experience"
        if ((if (experience) (if (item.optString("experienceType") == "interaction")
                event.evidenceKind != EventEvidenceKind.UserStatement || item.optString("feedbackQuote").isBlank() ||
                    !event.content.contains(item.optString("feedbackQuote"))
                else CharacterExperienceLearning.receipt(event) == null) ||
                !(if (dependencyLookup == null) CharacterExperienceLearning.dependenciesValid(characterId, item)
                    else CharacterExperienceLearning.dependenciesValid(characterId, item, dependencyLookup))
            else if (item.optString("virtualReading").isNotBlank())
                !storedVirtualReadingValid(virtualScreenResult(event), item)
            else !materialSource(characterId, event)) ||
            event.revision != item.optLong("sourceRevision", -1L)) return false
        val previousId = item.optString("revisesEvidenceId")
        if (previousId.isBlank()) return true
        val previous = all.firstOrNull {
            it.optString("sourceEvidenceId") == previousId &&
                it.optString("topic").equals(item.optString("topic"), ignoreCase = true)
        } ?: return false
        val previousEvent = sourceLookup(previousId) ?: return false
        return previousEvent.occurredAt.isBefore(event.occurredAt) &&
            valid(characterId, previous, all, visited + id, sourceLookup, dependencyLookup)
    }

    internal data class ExperienceApplicationReview(val insight: String, val withheldReason: String)

    /** The circuit indexes this authoritative insight. A live counterexample pauses its projection. */
    @Synchronized internal fun experienceApplicationReview(role: String, id: String): ExperienceApplicationReview? {
        val row = activeRecords(role).firstOrNull {
            it.optString("sourceEvidenceId") == id
        } ?: return null
        val text = row.optString("methodImpression").ifBlank { row.optString("understanding") }
            .trim().take(300).takeIf(String::isNotBlank) ?: return null
        val challenged = openChallenges(role, row).isNotEmpty()
        val reviews = applicationReviews(role, row, emptySet())
        val reason = if (challenged || adverseFeedback(reviews)) methodOutcome(row, reviews, challenged) else ""
        return ExperienceApplicationReview(text, reason)
    }

    internal fun applicableExperienceInsight(role: String, id: String): String? =
        experienceApplicationReview(role, id)?.takeIf { it.withheldReason.isEmpty() }?.insight

    /** Retain the topic identity when a new witnessed attempt explicitly revises
     * an older circuit's experience, rather than create competing advice. */
    @Synchronized internal fun experienceRevisionTopic(role: String, id: String): String? =
        activeRecords(role).firstOrNull {
            it.optString("sourceEvidenceId") == id && it.optString("kind") == "experience"
        }?.optString("topic")?.takeIf(String::isNotBlank)

    @Synchronized internal fun hasStoredExperienceInsight(role: String, id: String): Boolean =
        records(role).any { it.optString("sourceEvidenceId") == id }

    @Synchronized fun hasInsight(role: String, id: String): Boolean {
        val all = records(role)
        return all.any { it.optString("sourceEvidenceId") == id && valid(role, it, all) }
    }

    /** Accept only a receipt offered to this role in this result-bearing turn. */
    @Synchronized fun recordMethod(role: String, method: JSONObject?, offered: Collection<String>) {
        if (method == null || prefs == null) return
        val id = method.optString("actionEvidenceId").trim()
        if (id.isBlank() || id !in offered) return
        val impression = method.optString("methodImpression").trim().take(400)
        val proposal = JSONObject().put("actionEvidenceId", id)
            .put("topic", method.optString("topic").trim().take(90))
            .put("understanding", impression).put("methodImpression", impression)
            .put("applicableWhen", method.optString("applicableWhen").trim().take(180))
            .put("avoidWhen", method.optString("avoidWhen").trim().take(180))
        val items = records(role)
        val existing = items.firstOrNull { it.optString("sourceEvidenceId") == id &&
            (it.optString("virtualReading").isNotBlank() || it.optString("kind") == "experience") }
        if (existing == null) {
            recordExperience(role, proposal)
            return
        }
        val note = CharacterExperienceLearning.prepare(role, proposal, Instant.now()) ?: return
        if (!valid(role, existing, items)) return
        existing.put("methodImpression", impression).put("tool", note.getString("tool"))
            .put("operation", note.optString("operation"))
            .put("methodWhen", note.getString("applicableWhen")).put("methodAvoid", note.getString("avoidWhen"))
        save(role, items)
    }

    /** Same ledger and withdrawal rules as reading; no website prerequisite. */
    @Synchronized fun recordExperience(characterId: String, proposal: JSONObject?,
        now: Instant = Instant.now()): Boolean {
        if (prefs == null || proposal == null) return false
        val next = CharacterExperienceLearning.prepare(characterId, proposal, now) ?: return false
        val items = records(characterId)
        val id = next.getString("sourceEvidenceId")
        val old = items.firstOrNull { it.optString("sourceEvidenceId") == id }
        if (old != null && (old.optString("kind") != "experience" ||
            old.optString("experienceType") != next.optString("experienceType"))) return false
        val oldValid = old != null && valid(characterId, old, items)
        if (old != null && oldValid && next.optString("revisesEvidenceId").isBlank() &&
            old.optString("revisesEvidenceId").isNotBlank()) {
            next.put("revisesEvidenceId", old.optString("revisesEvidenceId"))
                .put("revisionReason", old.optString("revisionReason"))
            val counters = old.optJSONArray("counterIds") ?: JSONArray()
            next.put("counterIds", counters)
            for (i in 0 until counters.length()) {
                val counterId = counters.getString(i)
                next.getJSONObject("evidenceRevisions").put(counterId,
                    old.getJSONObject("evidenceRevisions").getLong(counterId))
            }
        }
        val previousId = next.optString("revisesEvidenceId")
        if (previousId.isNotBlank()) {
            if (items.none { it.optString("sourceEvidenceId") == previousId &&
                it.optString("kind") == "experience" && it.optString("topic") == next.optString("topic") &&
                valid(characterId, it, items) }) return false
            val previousAt = source(characterId, previousId)?.occurredAt ?: return false
            val nextAt = source(characterId, id)?.occurredAt ?: return false
            if (!previousAt.isBefore(nextAt)) return false
            val counters = next.optJSONArray("counterIds") ?: JSONArray()
            if ((0 until counters.length()).any { index ->
                    source(characterId, counters.optString(index))?.occurredAt?.isAfter(previousAt) != true
                }) return false
        }
        if (old != null) {
            if (oldValid && old.optString("feedbackEvidenceId").isNotBlank() &&
                next.optString("feedbackEvidenceId").isBlank()) {
                next.put("feedbackEvidenceId", old.optString("feedbackEvidenceId"))
                    .put("feedbackQuote", old.optString("feedbackQuote"))
                val id = old.optString("feedbackEvidenceId")
                next.getJSONObject("evidenceRevisions").put(id,
                    old.getJSONObject("evidenceRevisions").getLong(id))
            }
            if (!proposal.has("methodImpression")) {
                listOf("methodImpression", "methodWhen", "methodAvoid").forEach { field ->
                    if (old.has(field)) next.put(field, old.optString(field))
                }
            }
            val proposedGoal = next.optString("targetGoal")
            if (oldValid && (proposedGoal.isBlank() ||
                    proposedGoal == old.optString("targetGoal") && next.optString("goalOutcome") == "unknown") &&
                old.optString("feedbackEvidenceId") == next.optString("feedbackEvidenceId") &&
                old.optString("feedbackQuote") == next.optString("feedbackQuote")) {
                goalStrategyFields.forEach { field ->
                    if (old.has(field)) next.put(field, old.optString(field))
                }
            }
            if ((listOf("methodImpression", "topic", "understanding", "applicableWhen", "avoidWhen", "uncertainty",
                    "feedbackEvidenceId", "feedbackQuote", "revisesEvidenceId", "revisionReason") + goalStrategyFields).all {
                    old.optString(it) == next.optString(it) } &&
                (old.optJSONArray("counterIds") ?: JSONArray()).toString() == next.getJSONArray("counterIds").toString() &&
                oldValid) return false
            // Reinterpreting the same attempt does not invent another application.
            next.put("applications", old.optJSONArray("applications") ?: JSONArray())
                .put("challenges", old.optJSONArray("challenges") ?: JSONArray())
            next.put("revisions", (old.optJSONArray("revisions") ?: JSONArray()).put(
                JSONObject(old.toString()).apply { remove("applications"); remove("challenges"); remove("revisions") }))
            items.remove(old)
        }
        items += next
        save(characterId, items)
        return true
    }

    /** Both input adapters pass actual user IDs; none may use a combined/synthetic stimulus. */
    fun observeInteraction(characterId: String, experience: JSONObject?, feedback: JSONObject?,
        challenge: JSONObject?, userEvidenceIds: Collection<String>) {
        runCatching {
            val users = userEvidenceIds.distinct().mapNotNull { source(characterId, it) }
                .filter { it.evidenceKind == EventEvidenceKind.UserStatement }
            val claimedFeedback = experience?.optString("feedbackEvidenceId").orEmpty()
            val counters = experience?.optJSONArray("counterIds")
            val userIds = users.mapTo(hashSetOf()) { it.id }
            if ((claimedFeedback.isBlank() || claimedFeedback in userIds) &&
                (0 until (counters?.length() ?: 0)).all { counters?.optString(it).orEmpty() in userIds })
                recordExperience(characterId, experience)
            feedback?.let { proposal ->
                val id = proposal.optString("feedbackEvidenceId").trim()
                val quote = proposal.optString("quote").trim()
                // Do not turn one model assessment into several independent votes.
                users.filter { (id.isBlank() || it.id == id) && (quote.isBlank() || it.content.contains(quote)) }
                    .singleOrNull()?.let { recordFeedback(characterId, proposal, it.id) }
            }
            users.forEach { user -> recordChallenge(characterId, challenge, user.id) }
        }.onFailure { android.util.Log.w("CharacterLearning", "Interaction learning was not saved", it) }
    }

    /** Only an actual completed reading and committed timeline source may create insight. */
    @Synchronized fun recordReading(
        characterId: String, evidenceId: String, proposal: JSONObject?,
        now: Instant = Instant.now(),
    ): Boolean {
        if (prefs == null || proposal == null) return false
        val event = source(characterId, evidenceId)
            ?.takeIf { materialSource(characterId, it) } ?: return false
        return saveReading(characterId, event, proposal, now)
    }

    /** The scene must supply the same actual receipt and attachment it sent to the model. */
    @Synchronized internal fun recordVirtualScreenReading(
        characterId: String, evidenceId: String, proposal: JSONObject?,
        imageInRequest: Boolean, now: Instant = Instant.now(),
    ): Boolean {
        if (prefs == null || proposal == null) return false
        val event = source(characterId, evidenceId) ?: return false
        if (event.occurredAt.isAfter(now)) return false
        val result = virtualScreenResult(event) ?: return false
        val excerpt = proposal.optString("sourceExcerpt").trim()
        val kind = when {
            excerpt.isNotBlank() && excerpt.length <= 240 && matchesVirtualText(result, excerpt) -> "text"
            excerpt.isBlank() && imageInRequest && hasVirtualImage(result) -> "image"
            else -> return false
        }
        return saveReading(characterId, event, proposal, now, kind, excerpt)
    }

    private fun saveReading(
        characterId: String, event: SharedTimelineEvent, proposal: JSONObject, now: Instant,
        virtualReading: String = "", virtualExcerpt: String = "",
    ): Boolean {
        val evidenceId = event.id
        val topic = proposal.optString("topic").trim().take(90)
        val understanding = proposal.optString("understanding").trim().take(400)
        if (topic.length < 2 || understanding.length < 5) return false
        val items = records(characterId)
        if (items.any { it.optString("sourceEvidenceId") == evidenceId }) return false
        val previousId = proposal.optString("revisesEvidenceId").trim()
        if (previousId.isNotBlank()) {
            val previous = items.find {
                it.optString("sourceEvidenceId") == previousId &&
                    it.optString("topic").equals(topic, true) && valid(characterId, it, items)
            } ?: return false
            if (!source(characterId, previousId)!!.occurredAt.isBefore(event.occurredAt)) return false
            if (previous.optString("sourceEvidenceId") == evidenceId) return false
        }
        items.add(JSONObject()
            .put("sourceEvidenceId", event.id).put("sourceRevision", event.revision)
            .put("virtualReading", virtualReading).put("virtualExcerpt", virtualExcerpt)
            .put("originId", if (event.source.startsWith("learning-material:"))
                runCatching { JSONObject(event.content).optString("originId") }.getOrDefault("") else "")
            .put("topic", topic).put("understanding", understanding)
            .put("uncertainty", proposal.optString("uncertainty").trim().take(220))
            .put("question", proposal.optString("question").trim().take(220))
            .put("applicableWhen", proposal.optString("applicableWhen").trim().take(180))
            .put("revisesEvidenceId", previousId)
            .put("revisionReason", if (previousId.isEmpty()) "" else proposal.optString("revisionReason").trim().take(220))
            .put("at", now.toString()).put("applications", JSONArray())
            .put("challenges", JSONArray()))
        save(characterId, items)
        return true
    }

    /** Private drafts are exercises, never delivered actions or user endorsements. */
    @Synchronized fun recordExercise(role: String, materialId: String, receiptId: String, kind: String): Boolean {
        if (prefs == null || kind !in setOf("practice", "review")) return false
        val event = source(role, receiptId)?.takeIf {
            it.source.startsWith("learning-$kind:") && it.evidenceKind == EventEvidenceKind.CharacterStatement
        } ?: return false
        val payload = runCatching { JSONObject(event.content) }.getOrNull() ?: return false
        if (payload.optString("sourceEvidenceId") != materialId || payload.optString("artifact").length < 5) return false
        val items = records(role)
        val idea = items.firstOrNull { it.optString("sourceEvidenceId") == materialId && valid(role, it, items) }
            ?: return false
        val exercises = idea.optJSONArray("exercises") ?: JSONArray()
        if ((0 until exercises.length()).any { exercises.optJSONObject(it)?.optString("evidenceId") == receiptId }) return false
        exercises.put(JSONObject().put("evidenceId", receiptId).put("revision", event.revision).put("kind", kind))
        val stored = (0 until exercises.length()).mapNotNull(exercises::optJSONObject)
        val oldReviews = stored.filter { it.optString("kind") == "review" }.dropLast(6).toSet()
        idea.put("exercises", JSONArray(stored.filterNot(oldReviews::contains)))
        save(role, items)
        return true
    }

    /** A verified application attempt can fail during execution. Its effect remains unknown. */
    @Synchronized fun recordApplication(
        characterId: String, proposal: JSONObject?, actionEvidenceId: String,
        action: String, success: Boolean, receipt: String,
    ): Boolean {
        if (proposal == null || prefs == null || actionEvidenceId.isBlank()) return false
        val actual = source(characterId, actionEvidenceId) ?: return false
        val actualReceipt = CharacterExperienceLearning.receipt(actual)
        fun supports(label: String) = if (success) CharacterActionEvidence.supports(actual, label)
            else actualReceipt?.status == "failed" && actualReceipt.tool == label
        if (!supports(action)) return false
        val intendedAction = proposal.optString("action").trim()
        if (intendedAction.isNotBlank() && !supports(intendedAction)) return false
        val learnedFrom = proposal.optString("sourceEvidenceId").trim()
        val how = proposal.optString("howApplied").trim().take(180)
        if (learnedFrom == actual.id || how.length < 5) return false
        val items = records(characterId)
        val learned = items.find { it.optString("sourceEvidenceId") == learnedFrom && valid(characterId, it, items) }
            ?: return false
        if (actual.occurredAt.isBefore(source(characterId, learnedFrom)!!.occurredAt)) return false
        val uses = learned.optJSONArray("applications") ?: JSONArray()
        if ((0 until uses.length()).any { uses.optJSONObject(it)?.optString("evidenceId") == actual.id })
            return false
        val dependencies = JSONObject()
        if (actualReceipt != null) {
            for (id in listOf(actualReceipt.causeId, actualReceipt.requestEvidenceId).filter(String::isNotBlank)) {
                val dependency = source(characterId, id) ?: return false
                if (id == actualReceipt.causeId && actualReceipt.causeRevision > 0 &&
                    dependency.revision != actualReceipt.causeRevision) return false
                dependencies.put(dependency.id, dependency.revision)
            }
            val backing = actualReceipt.backingEvidenceId
            if (backing.isNotBlank()) {
                if (SharedExperienceTimeline.isDeletedEvent(backing) ||
                    SharedExperienceTimeline.foreignEvidenceIds(characterId, listOf(backing)).isNotEmpty()) return false
                source(characterId, backing)?.let { dependencies.put(it.id, it.revision) }
            }
        }
        uses.put(JSONObject().put("evidenceId", actual.id).put("revision", actual.revision)
            .put("how", how).put("action", action.take(40))
            .put("requestEvidenceId", actualReceipt?.requestEvidenceId.orEmpty())
            .put("evidenceRevisions", dependencies)
            .put("executionStatus", if (success) "completed" else "failed")
            .put("receipt", receipt.take(180)).put("feedback", JSONArray()))
        learned.put("applications", uses)
        save(characterId, items)
        return true
    }

    private fun validApplication(characterId: String, attempt: JSONObject, excluded: Set<String> = emptySet()): Boolean {
        val id = attempt.optString("evidenceId")
        if (id in excluded || attempt.optString("requestEvidenceId") in excluded) return false
        val actual = source(characterId, id) ?: return false
        if (actual.revision != attempt.optLong("revision", -1L)) return false
        val refs = attempt.optJSONObject("evidenceRevisions")
        if (refs != null && refs.keys().asSequence().any {
                it in excluded || source(characterId, it)?.revision != refs.optLong(it, -1L)
            }) return false
        val action = attempt.optString("action")
        return if (attempt.optString("executionStatus") == "failed")
            CharacterExperienceLearning.receipt(actual)?.let { it.status == "failed" && it.tool == action } == true
        else CharacterActionEvidence.supports(actual, action)
    }


    /**
     * A user statement is feedback only when the same turn's model identifies
     * an actual preceding application. The quote stays attributable to the
     * user; positive/negative is an interpretation and never a mastery score.
     */
    @Synchronized fun recordFeedback(
        characterId: String, proposal: JSONObject?, userEvidenceId: String,
    ): Boolean {
        if (prefs == null || proposal == null || userEvidenceId.isBlank()) return false
        val feedback = source(characterId, userEvidenceId)
            ?.takeIf {
                it.evidenceKind == EventEvidenceKind.UserStatement &&
                    (it.channel == "私聊" || it.channel.contains("电话") || it.channel.contains("见面"))
            } ?: return false
        if (proposal.optString("feedbackEvidenceId").trim().let { it.isNotBlank() && it != feedback.id }) return false
        val evaluation = proposal.optString("evaluation").trim().lowercase()
        if (evaluation !in setOf("helped", "unhelpful", "mixed")) return false
        val negative = Regex("不喜欢|没用|没有用|无效|不行|不好|不舒服|别|不要|讨厌|反感|更烦|不对|别扭|尴尬|不希望|不合适")
            .containsMatchIn(feedback.content)
        val positive = Regex("喜欢|有用|有效|不错|挺好|很好|更好|好多了|舒服|开心|满意|合适|可以|很棒|这次对了")
            .containsMatchIn(feedback.content)
        // Reject a model's unsupported claim of endorsement or objection.
        val quote = proposal.optString("quote").trim()
        if (quote.isNotBlank() && !feedback.content.contains(quote)) return false
        // New producers give a verbatim quote plus their contextual interpretation.
        // Retain compatibility with the older keyword-validated wire format.
        if (quote.isBlank() && (evaluation == "helped" && (!positive || negative) ||
            evaluation == "unhelpful" && !negative ||
            evaluation == "mixed" && !(positive && negative))) return false
        val from = proposal.optString("sourceEvidenceId").trim()
        val applied = proposal.optString("actionEvidenceId").trim()
        val items = records(characterId)
        val idea = items.firstOrNull { it.optString("sourceEvidenceId") == from && valid(characterId, it, items) }
            ?: return false
        val applications = idea.optJSONArray("applications") ?: return false
        val attempt = (0 until applications.length()).mapNotNull(applications::optJSONObject)
            .firstOrNull { it.optString("evidenceId") == applied } ?: return false
        val realAction = source(characterId, applied) ?: return false
        if (attempt.optString("executionStatus") == "failed" || !validApplication(characterId, attempt) ||
            !realAction.occurredAt.isBefore(feedback.occurredAt)) return false
        val before = attempt.optJSONArray("feedback") ?: JSONArray()
        if ((0 until before.length()).any {
            before.optJSONObject(it)?.optString("evidenceId") == userEvidenceId
        }) return false
        val after = JSONArray()
        for (i in maxOf(0, before.length() - 5) until before.length()) after.put(before.opt(i))
        after.put(JSONObject().put("evidenceId", feedback.id)
            .put("revision", feedback.revision).put("evaluation", evaluation)
            .put("userQuote", quote.ifBlank { feedback.content }.take(240))
            .put("interpretation", proposal.optString("why").trim().take(180)))
        attempt.put("feedback", after)
        idea.put("applications", applications)
        save(characterId, items)
        return true
    }


    /**
     * A user can contest a character's provisional understanding without
     * magically changing the factual source or proving either speaker correct.
     * The read note is annotated until later evidence supports revision.
     */
    @Synchronized fun recordChallenge(
        characterId: String, proposal: JSONObject?, userEvidenceId: String,
    ): Boolean {
        if (prefs == null || proposal == null || userEvidenceId.isBlank()) return false
        val userEvent = source(characterId, userEvidenceId)
            ?.takeIf {
                it.evidenceKind == EventEvidenceKind.UserStatement &&
                    (it.channel == "私聊" || it.channel.contains("电话") || it.channel.contains("见面"))
            } ?: return false
        // A model-invented contradiction without any correction in the user's
        // own current utterance cannot create a durable disagreement.
        if (!Regex("不是|不对|不准确|弄错|错了|其实|纠正|不同意|反例|误解|应该|但不是|并非")
                .containsMatchIn(userEvent.content)) return false
        val readingId = proposal.optString("sourceEvidenceId").trim()
        val issue = proposal.optString("issue").trim().take(220)
        if (issue.length < 5) return false
        val items = records(characterId)
        val record = items.firstOrNull {
            it.optString("sourceEvidenceId") == readingId && valid(characterId, it, items)
        } ?: return false
        if (!source(characterId, readingId)!!.occurredAt.isBefore(userEvent.occurredAt))
            return false
        val challenges = record.optJSONArray("challenges") ?: JSONArray()
        if ((0 until challenges.length()).any {
            challenges.optJSONObject(it)?.optString("evidenceId") == userEvidenceId
        }) return false
        val next = JSONArray()
        for (i in maxOf(0, challenges.length() - 5) until challenges.length()) next.put(challenges.opt(i))
        next.put(JSONObject().put("evidenceId", userEvent.id)
            .put("revision", userEvent.revision).put("userQuote", userEvent.content.take(240))
            .put("issue", issue))
        record.put("challenges", next)
        save(characterId, items)
        return true
    }

    /** Read-only audit projection. Never award mastery for an unverified idea. */
    @Synchronized fun growthTrace(characterId: String, now: Instant = Instant.now(),
        sourceEvidenceId: String? = null): List<CharacterGrowthTrace> {
        val items = records(characterId)
        val byId = items.associateBy { it.optString("sourceEvidenceId") }
        val history = if (sourceEvidenceId == null) items.takeLast(28) else
            generateSequence(byId[sourceEvidenceId]) { byId[it.optString("revisesEvidenceId")] }
                .take(items.size).toList().asReversed()
        return buildList {
            history.filter { valid(characterId, it, items) }.forEach { record ->
                val read = source(characterId, record.optString("sourceEvidenceId")) ?: return@forEach
                if (read.occurredAt.isAfter(now)) return@forEach
                val experience = record.optString("kind") == "experience"
                val priorId = record.optString("revisesEvidenceId")
                if (priorId.isNotBlank()) {
                    val detail = "旧认识：" + byId[priorId]?.optString("understanding").orEmpty().take(180) +
                        "；修订为：" + record.optString("understanding").take(180) +
                        record.optString("revisionReason").takeIf(String::isNotBlank)?.let { "；本人说明：$it" }.orEmpty()
                    add(CharacterGrowthTrace(read.occurredAt, "修订已有认识", detail, read.id, "学习"))
                }
                val priorVersions = record.optJSONArray("revisions") ?: JSONArray()
                for (i in 0 until priorVersions.length()) {
                    val version = priorVersions.optJSONObject(i) ?: continue
                    if (!valid(characterId, version, items)) continue
                    val at = runCatching { Instant.parse(version.optString("at")) }.getOrDefault(read.occurredAt)
                    if (!at.isAfter(now)) add(CharacterGrowthTrace(at, "先前的理解",
                        version.optString("understanding").take(220), read.id, "学习"))
                }
                add(CharacterGrowthTrace(read.occurredAt, if (record.optString("experienceType") == "interaction") "从真实相处反馈整理经验" else if (experience) "从日常尝试整理经验" else "读后形成暂定理解",
                    "主题：" + record.optString("topic") + "；当时理解：" +
                        record.optString("understanding").take(180) +
                        if (record.optString("experienceType") == "interaction") "。用户原话是反思依据，新方法尚待实际验证。" else if (experience) "。执行回执与效果分开；一次经验仍有条件。" else
                        "。尚未证明方法有效，也不是本人亲历小说情节。",
                    read.id, "学习"))
                val exercises = record.optJSONArray("exercises") ?: JSONArray()
                for (i in 0 until exercises.length()) {
                    val exercise = exercises.optJSONObject(i) ?: continue
                    val event = source(characterId, exercise.optString("evidenceId")) ?: continue
                    if (event.revision != exercise.optLong("revision", -1) || event.occurredAt.isAfter(now)) continue
                    val payload = runCatching { JSONObject(event.content) }.getOrNull() ?: continue
                    add(CharacterGrowthTrace(event.occurredAt,
                        if (exercise.optString("kind") == "review") "实际回看与复习" else "私人练习",
                        payload.optString("artifact").take(240) + "；本人自评：" +
                            payload.optString("selfAssessment").take(180) + "。没有用户评价，不算已验证。", event.id, "学习"))
                }
                val challenges = record.optJSONArray("challenges") ?: JSONArray()
                for (i in 0 until challenges.length()) {
                    val item = challenges.optJSONObject(i) ?: continue
                    val event = source(characterId, item.optString("evidenceId")) ?: continue
                    if (event.revision != item.optLong("revision", -1L) ||
                        event.occurredAt.isAfter(now)) continue
                    add(CharacterGrowthTrace(event.occurredAt, "理解受到新的质疑",
                        "用户原话：" + item.optString("userQuote").take(170) +
                            "；争议：" + item.optString("issue").take(160) +
                            "。尚未判定哪种理解正确。",
                        event.id, "学习"))
                }
                val applications = record.optJSONArray("applications") ?: JSONArray()
                for (i in 0 until applications.length()) {
                    val application = applications.optJSONObject(i) ?: continue
                    val action = source(characterId, application.optString("evidenceId")) ?: continue
                    if (!validApplication(characterId, application) ||
                        action.occurredAt.isAfter(now)) continue
                    val failed = application.optString("executionStatus") == "failed"
                    add(CharacterGrowthTrace(action.occurredAt, if (failed) "尝试运用时执行失败" else "实际尝试运用所学",
                        application.optString("how").take(180) +
                            "；执行回执：" + application.optString("receipt").take(150) +
                            "。是否有效仍待检验。", action.id, "学习"))
                    val feedback = application.optJSONArray("feedback") ?: JSONArray()
                    for (j in 0 until feedback.length()) {
                        val f = feedback.optJSONObject(j) ?: continue
                        val user = source(characterId, f.optString("evidenceId")) ?: continue
                        if (user.revision != f.optLong("revision", -1L) || user.occurredAt.isAfter(now)) continue
                        val evaluation = when (f.optString("evaluation")) {
                            "helped" -> "角色理解为认可"
                            "unhelpful" -> "角色理解为不适合"
                            else -> "角色理解为好坏并存"
                        }
                        add(CharacterGrowthTrace(user.occurredAt, "收到真实应用反馈",
                            evaluation + "；用户原话：" + f.optString("userQuote").take(210) +
                                f.optString("interpretation").takeIf(String::isNotBlank)?.let { "；对应做法：$it" }.orEmpty() +
                                "。这是对一次做法的反馈，并非稳定习惯已经形成。",
                            user.id, "学习"))
                    }
                }
            }
        }.sortedBy { it.at }
    }

    /** Retract a deleted source and all dependent revisions; remove deleted application receipts. */
    fun invalidateEvidence(eventId: String) {
        val retractedMaterials = mutableSetOf<String>()
        synchronized(this) {
            if (prefs == null || eventId.isBlank()) return
            prefs!!.all.keys.forEach { characterId ->
                val original = records(characterId)
                val removed = mutableSetOf(eventId)
                var current = original.toList()
                var changed: Boolean
                do {
                    val next = current.filterNot {
                        val id = it.optString("sourceEvidenceId")
                        val invalid = id in removed || it.optString("revisesEvidenceId") in removed ||
                            it.optString("originId") in removed ||
                            it.optJSONObject("evidenceRevisions")?.keys()?.asSequence()?.any { ref -> ref in removed } == true
                        if (invalid) removed.add(id)
                        invalid
                    }
                    changed = next.size != current.size
                    current = next
                } while (changed)
                // A withdrawn origin also withdraws opportunities derived from its
                // learning material; raw external text remaining on disk is not a
                // license to keep sharing a retracted learning projection.
                retractedMaterials += removed - eventId
                val remaining = current.map { item ->
                    val old = item.optJSONArray("applications") ?: JSONArray()
                    val next = JSONArray()
                    for (i in 0 until old.length()) {
                        val application = old.optJSONObject(i) ?: continue
                        if (application.optString("evidenceId") != eventId &&
                            application.optString("requestEvidenceId") != eventId) {
                            val feedback = application.optJSONArray("feedback") ?: JSONArray()
                            val kept = JSONArray()
                            for (index in 0 until feedback.length()) {
                                val item = feedback.optJSONObject(index) ?: continue
                                if (item.optString("evidenceId") != eventId) kept.put(item)
                            }
                            next.put(JSONObject(application.toString()).put("feedback", kept))
                        }
                    }
                    val challenges = item.optJSONArray("challenges") ?: JSONArray()
                    val keptChallenges = JSONArray()
                    for (j in 0 until challenges.length()) {
                        val issue = challenges.optJSONObject(j) ?: continue
                        if (issue.optString("evidenceId") != eventId) keptChallenges.put(issue)
                    }
                    val exercises = item.optJSONArray("exercises") ?: JSONArray()
                    val keptExercises = JSONArray().apply {
                        for (i in 0 until exercises.length()) {
                            val exercise = exercises.optJSONObject(i) ?: continue
                            if (exercise.optString("evidenceId") != eventId) put(exercise)
                        }
                    }
                    JSONObject(item.toString()).put("applications", next).put("exercises", keptExercises)
                        .put("challenges", keptChallenges)
                }
                if (remaining.map(JSONObject::toString) != original.map(JSONObject::toString))
                    save(characterId, remaining)
            }
        }
        // Do not hold the learning-store monitor while entering another Store.
        retractedMaterials.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
    }

    private val goalStrategyFields = listOf("targetGoal", "effectiveMethod", "ineffectiveMethod", "goalOutcome")

    private fun topicScore(item: JSONObject, text: String): Int {
        val topic = item.optString("topic").lowercase()
        val chunks = listOf("topic", "targetGoal", "question", "applicableWhen", "avoidWhen", "tool", "operation",
            "methodImpression", "methodWhen", "methodAvoid")
            .flatMap { item.optString(it).lowercase().windowed(2) }.distinct()
        return (if (topic.length > 2 && text.contains(topic)) 30 else 0) + chunks.count(text::contains).coerceAtMost(12)
    }

    private fun goalStrategyContext(characterId: String, rows: List<JSONObject>, excluded: Set<String>, limit: Int): String =
        renderGoalStrategies(rows.filter { item ->
            available(item, excluded) && item.optString("goalOutcome") in setOf("helped", "unhelpful") &&
                openChallenges(characterId, item, excluded).isEmpty() &&
                (item.optString("goalOutcome") != "helped" ||
                    !adverseFeedback(applicationReviews(characterId, item, excluded)))
        }, limit)

    /** Evidence for a particular research goal; no inference of mastery or task completion. */
    @Synchronized fun applicationProgress(characterId: String, sources: Set<String>, excluded: Set<String>): Map<String, String> {
        if (sources.isEmpty()) return emptyMap()
        val items = records(characterId)
        return items.asReversed().asSequence().filter {
            it.optString("sourceEvidenceId") in sources && available(it, excluded) && valid(characterId, it, items)
        }.mapNotNull { item ->
            val review = applicationReviews(characterId, item, excluded).lastOrNull() ?: return@mapNotNull null
            val feedback = review.feedback.lastOrNull()
            val disputed = openChallenges(characterId, item, excluded).isNotEmpty()
            val assessment = when {
                disputed -> "已有反证，需重新核对"
                review.attempt.optString("executionStatus") == "failed" -> "执行失败，效果未知"
                feedback?.optString("evaluation") == "helped" -> "本次获认可，仍需核对条件"
                feedback?.optString("evaluation") == "unhelpful" -> "本次不适用，可调整、换法或继续查证"
                feedback?.optString("evaluation") == "mixed" -> "反馈有好有坏，可区别条件"
                else -> "真实试过，效果待对方反馈"
            }
            item.optString("sourceEvidenceId") to ("应用证据=" + review.attempt.optString("evidenceId") +
                "；办法=" + review.attempt.optString("how").take(100) + "；" + assessment +
                (feedback?.let { "；反馈ID=" + it.optString("evidenceId") + "；原话=" + it.optString("userQuote").take(100) }.orEmpty()))
        }.distinctBy { it.first }.toMap()
    }

    /** Rows have already passed the live evidence/revision checks used by learning recall. */
    internal fun renderGoalStrategies(rows: List<JSONObject>, limit: Int = 3): String {
        fun key(value: String) = value.lowercase().filter(Char::isLetterOrDigit)
        val byGoal = rows.filter { key(it.optString("targetGoal")).isNotEmpty() &&
            it.optString("feedbackEvidenceId").isNotBlank() && it.optString("feedbackQuote").isNotBlank() }
            .groupBy { key(it.optString("targetGoal")) }
        val cards = byGoal.values.mapNotNull { group ->
            val adverse = group.filter { it.optString("goalOutcome") == "unhelpful" }
                .filter { key(it.optString("ineffectiveMethod")).isNotEmpty() }
                .groupBy { key(it.optString("ineffectiveMethod")) }
            val effective = group.filter { it.optString("goalOutcome") == "helped" }
                .filter { key(it.optString("effectiveMethod")).isNotEmpty() }
                .distinctBy { key(it.optString("effectiveMethod")) to key(it.optString("applicableWhen")) }.take(2)
            val repeated = adverse.values.map { attempts ->
                attempts.distinctBy { it.optString("feedbackEvidenceId") }
                    .distinctBy { it.optString("sourceEvidenceId") }
            }.take(2)
            if (effective.isEmpty() && repeated.isEmpty()) return@mapNotNull null
            "- ${group.first().optString("targetGoal")}：" + (effective.map {
                val whenToUse = it.optString("applicableWhen").take(55)
                "有效 ${it.optString("effectiveMethod")}（$whenToUse；经验ID=${it.optString("sourceEvidenceId")}；" +
                    "反馈ID=${it.optString("feedbackEvidenceId")}；原话=${it.optString("feedbackQuote").take(96)}）"
            } + repeated.map {
                val attempt = it.first()
                val summary = if (it.size >= 2) "避坑 ${attempt.optString("ineffectiveMethod")}（${it.size} 次独立反馈；"
                    else "本次低效 ${attempt.optString("ineffectiveMethod")}（"
                summary + "曾用于" + attempt.optString("applicableWhen").take(45) + "；经验ID=" +
                    it.take(2).joinToString("、") { row -> row.optString("sourceEvidenceId") } +
                    "；反馈ID=${attempt.optString("feedbackEvidenceId")}；原话=${attempt.optString("feedbackQuote").take(96)}）"
            }).joinToString("；")
        }.take(limit)
        return if (cards.isEmpty()) "" else cards.joinToString("\n",
            prefix = "【已验证的目标策略经验（有效优先、低效避坑）】\n")
    }

    /** All Full-context routes use this bounded topical recall; old relevant evidence can win. */
    @Synchronized fun context(characterId: String, query: String, compact: Boolean = true,
        excludedEvidence: Set<String> = emptySet(), semanticIds: Set<String> = emptySet()): String {
        val active = activeRecords(characterId).filter { available(it, excludedEvidence) }
        if (active.isEmpty()) return ""
        val text = query.lowercase().take(2500)
        fun score(item: JSONObject): Int = topicScore(item, text) +
            if (MemoryAuxiliaryIndex.learningId(characterId, item.optString("sourceEvidenceId")) in semanticIds) 24 else 0
        // Score once per record rather than re-scanning all fields on each
        // comparison. This protects CPU as lifelong experience grows.
        val sorted = active.withIndex().map { it to score(it.value) }.sortedWith(
            compareByDescending<Pair<IndexedValue<JSONObject>, Int>> { it.second }
                .thenByDescending { it.first.index })
        val selected = sorted.filterIndexed { i, item -> i == 0 || item.second > 0 }
            .take(if (compact) 2 else 4).map { it.first }
        // Keep one compact reminder of a personally appraised method even after the
        // triggering chat has left the recent window. No automatic tool selection.
        fun methodKey(item: JSONObject) = CharacterExperienceLearning.methodKey(item.optString("tool"), item.optString("operation"))
        val selectedTools = selected.map { methodKey(it.value) }.toSet()
        val reminders = sorted.asSequence().map { it.first }.filter { indexed ->
            val item = indexed.value
            item.optString("methodImpression").isNotBlank() &&
                CapabilityRegistry.canChoose(item.optString("tool")) &&
                methodKey(item) !in selectedTools
        }.distinctBy { methodKey(it.value) }.filter { indexed ->
            val item = indexed.value
            openChallenges(characterId, item, excludedEvidence).isEmpty() &&
                !adverseFeedback(applicationReviews(characterId, item, excludedEvidence))
        }.toList()
        // Keep the same reminder budget; prioritize a matching method, while
        // rotating unrelated older capabilities rather than always showing the newest.
        val reminderLimit = if (compact) 2 else 3
        val relatedReminders = reminders.filter { score(it.value) > 0 }.take(1)
        val otherReminders = reminders.filterNot { it in relatedReminders }.sortedBy { it.index }
        val rotatedReminders = relatedReminders + CharacterAttentionWorkingSet.select(
            otherReminders, reminderLimit - relatedReminders.size, Instant.now(),
            ProactivePerceptionPolicyStore.get(characterId).onlinePulseSeconds.toLong(),
            identity = { it.value.optString("sourceEvidenceId") }, theme = { methodKey(it.value) },
        )
        val strategyCards = goalStrategyContext(characterId, sorted.filter { it.second > 0 }.map { it.first.value },
            excludedEvidence, if (compact) 2 else 3)
        return buildString {
            if (strategyCards.isNotBlank()) appendLine(strategyCards)
            if (rotatedReminders.isNotEmpty()) appendLine("【本人曾试过的不同办法｜按当前目标选择，不是命令】")
            rotatedReminders.forEach { reminder ->
                val item = reminder.value
                appendLine("经验ID=${item.optString("sourceEvidenceId")}；" +
                    "${item.optString("tool")} ${item.optString("operation").take(80)}：${item.optString("methodImpression").take(140)}；" +
                    "适用：${item.optString("methodWhen", item.optString("applicableWhen")).take(100)}；不适用：${item.optString("methodAvoid", item.optString("avoidWhen")).take(100)}")
            }
            appendLine("【本人学习与相处经验｜仅供参考与修订，工具成功不等同于用户满意】")
            selected.forEach { indexed ->
                val item = indexed.value
                val experience = item.optString("kind") == "experience"
                appendLine("- [${item.optString("sourceEvidenceId")}] ${item.optString("topic")}：${item.optString("understanding")}")
                if (item.optString("experienceType") == "interaction") {
                    appendLine("  相处反馈（${item.optString("feedbackEvidenceId")}）：${item.optString("feedbackQuote")}")
                } else if (experience) {
                    val op = item.optString("operation").takeIf(String::isNotBlank)?.let { "($it)" }.orEmpty()
                    appendLine("  做法=${item.optString("tool")}$op（${item.optString("executionStatus")}）")
                    item.optString("feedbackQuote").takeIf(String::isNotBlank)?.let {
                        appendLine("  对方反馈（${item.optString("feedbackEvidenceId")}）：$it")
                    }
                }
                item.optString("methodImpression").takeIf(String::isNotBlank)?.let {
                    appendLine("  体会：$it")
                    if (item.has("methodWhen")) appendLine("  适用：${item.optString("methodWhen")}；局限：${item.optString("methodAvoid")}")
                }
                virtualReadingLabel(item).takeIf(String::isNotBlank)?.let {
                    appendLine("  来源=$it")
                }
                val material = source(characterId, item.optString("sourceEvidenceId"))
                if (material?.source?.startsWith("learning-material:") == true) {
                    val payload = runCatching { JSONObject(material.content) }.getOrNull()
                    val url = payload?.optString("url").orEmpty()
                    val kind = payload?.optString("kind").orEmpty()
                    val provenance = listOf(url, kind).filter(String::isNotBlank).joinToString(" · ")
                    if (provenance.isNotBlank()) appendLine("  来源=$provenance（按已读内容）")
                }
                val exercises = item.optJSONArray("exercises") ?: JSONArray()
                val exercise = (0 until exercises.length()).mapNotNull(exercises::optJSONObject).lastOrNull {
                    source(characterId, it.optString("evidenceId"))?.revision == it.optLong("revision", -1)
                }
                exercise?.let {
                    val event = source(characterId, it.optString("evidenceId"))
                    val payload = event?.let { e -> runCatching { JSONObject(e.content) }.getOrNull() }
                    val label = if (it.optString("kind") == "review") "复习摘要" else "历史私人练习稿"
                    appendLine("  $label（证据=${event?.id}）=${payload?.optString("artifact")?.take(260)}；" +
                        "本人复盘=${payload?.optString("selfAssessment")?.take(160)}；尚无用户评价。")
                }
                val openChallenges = openChallenges(characterId, item, excludedEvidence).takeLast(2)
                openChallenges.forEach { issue ->
                    appendLine("  用户提出的反证ID=" + issue.optString("evidenceId") +
                        "；原话=" + issue.optString("userQuote") +
                        "；待核对的争议=" + issue.optString("issue") +
                        "。并非一方的说法已经被证明。")
                }
                for (field in listOf("uncertainty" to "仍不确定", "question" to "仍想弄清",
                    "applicableWhen" to "适用条件", "avoidWhen" to "不适用/停止条件")) {
                    item.optString(field.first).takeIf(String::isNotBlank)?.let {
                        appendLine("  " + field.second + "：" + it)
                    }
                }
                val reviews = applicationReviews(characterId, item, excludedEvidence)
                val evaluated = reviews.flatMap { it.feedback }.distinctBy { it.optString("evidenceId") }
                val helped = evaluated.count { it.optString("evaluation") == "helped" }
                val unhelpful = evaluated.count { it.optString("evaluation") == "unhelpful" }
                val mixed = evaluated.count { it.optString("evaluation") == "mixed" }
                if (evaluated.isNotEmpty()) appendLine("  真实不同反馈：认可=$helped，不适合=$unhelpful，混合=$mixed；" +
                    "负面和混合反馈需结合情境重新判断")
                if (experience || reviews.isNotEmpty() || openChallenges.isNotEmpty()) {
                    appendLine("  方法评估=" + methodOutcome(item, reviews, openChallenges.isNotEmpty()))
                }
                val completed = reviews.filter { it.attempt.optString("executionStatus") != "failed" }
                fun matchingActionFeedback(review: ApplicationReview, label: String) =
                    review.feedback.any { it.optString("evaluation") == label }
                val practiceCount = (0 until exercises.length()).mapNotNull(exercises::optJSONObject)
                    .count { it.optString("kind") == "practice" &&
                        source(characterId, it.optString("evidenceId"))?.revision == it.optLong("revision", -1L) }
                val learningStage = LearningCompetencyPolicy.stage(
                    practiceCount, completed.size,
                    completed.count { matchingActionFeedback(it, "helped") },
                    completed.count { matchingActionFeedback(it, "unhelpful") ||
                        matchingActionFeedback(it, "mixed") })
                appendLine("  能力证据阶段=" + when (learningStage) {
                    LearningEvidenceStage.READING_ONLY -> if (experience) "从真实尝试整理的暂定经验，尚无迁移验证" else "仅形成理解"
                    LearningEvidenceStage.PRACTICED -> "已私人练习，未验证"
                    LearningEvidenceStage.APPLIED_UNVERIFIED -> "已尝试实际应用，效果未知"
                    LearningEvidenceStage.POSITIVE_FEEDBACK -> "有真实正面反馈，仍需看情境"
                    LearningEvidenceStage.REPEATEDLY_SUPPORTED -> "多个独立行动获正面反馈，非永久掌握"
                })
                val lastReview = reviews.lastOrNull()
                if (lastReview != null) {
                    val last = lastReview.attempt
                    appendLine("  应用证据ID=" + last.optString("evidenceId") +
                        "；已尝试实践=" + last.optString("how") +
                        "；实际执行回执=" + last.optString("receipt"))
                    val confirmed = lastReview.feedback.takeLast(2)
                    confirmed.forEach { feedback ->
                        val meaning = when (feedback.optString("evaluation")) {
                            "helped" -> "角色理解为认可（不能单凭一次反馈认定习惯已成熟）"
                            "unhelpful" -> "角色理解为不适合/不喜欢（下次需调整或放下）"
                            else -> "好坏并存，仍需重新理解"
                        }
                        appendLine("  用户真实反馈ID=" + feedback.optString("evidenceId") +
                            "；原话=" + feedback.optString("userQuote") + "；评价=" + meaning)
                    }
                    if (confirmed.isEmpty()) appendLine("  是否有效仍未知；执行成功不是对方满意")
                }
            }
            append("只在相关话题自然使用；小说人物经历不是自己的过去，已读不等于掌握，想做不等于做成。")
        }.trim()
    }
}
