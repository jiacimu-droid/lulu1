package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import kotlin.math.exp
import kotlin.math.abs

/** Applicability of the actor's existing learned methods to verified current outcomes.
 * The ledger owns all new experience text; the legacy rule storage is only a bounded
 * applicability index, and a match never executes an action.
 */
internal object ExperienceApplicationPolicy {
    private fun ok(summary: String) = JSONObject().put("success", true)
        .put("status", "succeeded").put("summary", summary)

    private fun arr(root: JSONObject, key: String): JSONArray =
        root.optJSONArray(key) ?: JSONArray()

    private fun rows(array: JSONArray): List<JSONObject> =
        (0 until array.length()).mapNotNull(array::optJSONObject)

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
                source.id.takeIf { CharacterLearningLedger.hasStoredExperienceInsight(role,it) }.orEmpty()
            }
            val insight = if (linked.isNotBlank()) CharacterLearningLedger.applicableExperienceInsight(role,linked)
                ?: return@mapNotNull null else rule.optString("advice").take(240)
            val application = if (linked.isNotBlank())
                "；若实际采用，请用已有 learningApplication 标注 sourceEvidenceId=$linked 和 howApplied，结果及反馈由成长台账核验"
                else ""
            event.id to "经验=${rule.optString("id")}；当前回执=${matched.joinToString(",") { it.first.id }}；原回执=${source.id}；$insight$application"
        }.distinctBy { it.first }.take(3).map { it.second }.toList()
        return if (cues.isEmpty()) "" else "【本人过去写下的经验｜供这次判断参考】\n" + cues.joinToString("\n")
    }

    internal fun audit(role: String, root: JSONObject, issues: JSONArray) {
        val rules = arr(root, "workshopRules")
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
                            val review = CharacterLearningLedger.experienceApplicationReview(role, linked)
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
    }

    internal fun execute(role: String, root: JSONObject, args: JSONObject): Pair<JSONObject, Boolean> {
        val op = args.getString("op")
        val id = args.optString("id").trim()
        val rules = arr(root, "workshopRules")
        when (op) {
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
                    source.id.takeIf { CharacterLearningLedger.hasStoredExperienceInsight(role,it) }.orEmpty()
                }
                if (linked.isNotBlank()) require(CharacterLearningLedger.applicableExperienceInsight(role,linked) != null) {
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
                        ?.let { CharacterLearningLedger.experienceRevisionTopic(role,it) }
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
                        CharacterLearningLedger.applicableExperienceInsight(role,canonicalId) != null) {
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
            else -> error("未知经验适用维护操作")
        }
    }
}
