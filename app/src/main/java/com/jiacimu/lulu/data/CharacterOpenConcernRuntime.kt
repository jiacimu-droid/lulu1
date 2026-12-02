package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * The enduring part of a character's fictional deliberation. Unlike the full
 * thought timeline, this is a small set of revisable, unresolved *own* concerns.
 * None of these claims are objective statements about the user's intentions.
 *
 * The LLM may optionally open, revise or settle a concern based on a grounded
 * event. This store never manufactures anxiety, turns silence into a user fact,
 * or treats a proposed action as an executed action.
 */
internal object CharacterOpenConcernRuntime {
    private val activeWindow = Duration.ofHours(48)
    private val acceptedStatuses = setOf("open", "revise", "pause", "resume", "settled", "dismissed")
    private const val MAX_CHANGES_PER_EVENT = 4

    /**
     * New protocol: appraisal.pendingConcerns is an array of INDEPENDENT,
     * role-authored concerns. The old pendingConcern object remains readable.
     * Neither absence of a proposal nor a plain apology is silently turned into
     * a fabricated desire to reconcile.
     */
    fun proposals(appraisal: JSONObject?): List<JSONObject> {
        if (appraisal == null) return emptyList()
        val array = appraisal.optJSONArray("pendingConcerns")
        val proposed = buildList {
            if (array != null) for (i in 0 until minOf(array.length(), MAX_CHANGES_PER_EVENT)) {
                array.optJSONObject(i)?.let(::add)
            }
            appraisal.optJSONObject("pendingConcern")?.let(::add)
        }
        return proposed.take(MAX_CHANGES_PER_EVENT)
    }

    fun hasProposals(appraisal: JSONObject?): Boolean = proposals(appraisal).isNotEmpty()

    fun update(
        previous: JSONArray?, appraisal: JSONObject?, evidenceId: String,
        now: Instant = Instant.now(),
        activeMotiveIds: Set<String> = emptySet(),
        observationId: String = "",
    ): JSONArray {
        // Keep historical concern identity even when the role explicitly pauses it.
        // Never silently clear a newly authored active concern just because time passes.
        var current = previous
        for (proposal in proposals(appraisal)) {
            current = updateOne(current, proposal, evidenceId, now, activeMotiveIds, observationId)
        }
        return JSONArray().apply { retained(current).forEach(::put) }
    }

    private fun updateOne(
        previous: JSONArray?, proposal: JSONObject, evidenceId: String, now: Instant,
        activeMotiveIds: Set<String>,
        observationId: String,
    ): JSONArray {
        val existing = retained(previous).toMutableList()
        fun result() = JSONArray().apply { existing.forEach(::put) }
        val status = proposal.optString("status", "open").trim().lowercase()
        if (status !in acceptedStatuses || evidenceId.isBlank()) return result()
        val requestedId = proposal.optString("threadId").trim()
        val topic = proposal.optString("topicKey").trim().lowercase()
            .replace(Regex("[^a-z0-9_-]"), "").take(70)
        val focusKey = proposal.optString("focus").trim()
            .replace(Regex("[\\s，。！？!?、；;：:“”‘’…~～—_]+"), "")
            .lowercase()
        val match = existing.indexOfFirst { item ->
            (requestedId.isNotBlank() && item.optString("id") == requestedId) ||
                (requestedId.isBlank() && status == "open" && topic.isNotBlank() &&
                    item.optString("topicKey") == topic) ||
                (requestedId.isBlank() && status == "open" && focusKey.isNotBlank() &&
                    item.optString("focus").trim()
                        .replace(Regex("[\\s，。！？!?、；;：:“”‘’…~～—_]+"), "")
                        .lowercase() == focusKey)
        }
        if (status in setOf("settled", "dismissed")) {
            if (match >= 0) existing.removeAt(match)
            return result()
        }
        // Revisions must identify a real prior thread. Otherwise a malformed
        // revision could create duplicate "worries" from an imagined history.
        if (match < 0 && status != "open") return result()
        val prior = existing.getOrNull(match)
        // Paused concerns are retained for evidence/auditing, but do not appear
        // as present concerns or autonomous action candidates. Legacy records
        // with no lifecycle field keep the old 48h freshness rule until the
        // character next explicitly revisits them; new records are persistent.
        val lifecycleState = when (status) {
            "pause" -> "paused"
            "resume" -> "active"
            "revise" -> if (prior?.optString("lifecycleState") == "paused") "paused" else "active"
            else -> "active"
        }
        // These are canonical authored meanings, not display previews. Cutting
        // the tail can erase a negation, condition or the intended next step.
        val focus = proposal.optString("focus").trim()
            .ifBlank { prior?.optString("focus").orEmpty() }
        val why = proposal.optString("whyItMatters").trim()
            .ifBlank { prior?.optString("whyItMatters").orEmpty() }
        if (focus.isBlank() || why.isBlank()) return result()
        val hesitation = if (proposal.has("hesitation")) proposal.optString("hesitation").trim()
            else prior?.optString("hesitation").orEmpty()
        val nextStep = if (proposal.has("possibleNextStep")) proposal.optString("possibleNextStep").trim()
            else prior?.optString("possibleNextStep").orEmpty()
        val chainProgress = if (proposal.has("chainProgress")) proposal.optString("chainProgress").trim().take(280)
            else prior?.optString("chainProgress").orEmpty()
        val reviewAfter = if (proposal.has("reviewAfter")) proposal.optString("reviewAfter").trim().take(40)
            else prior?.optString("reviewAfter").orEmpty()
        val priority = if (proposal.has("priority")) proposal.optInt("priority", 2).coerceIn(1, 3)
            else prior?.optInt("priority", 2) ?: 2
        val topicKey = topic.ifBlank { prior?.optString("topicKey").orEmpty() }
        // A concern is a subjective tension, not a second long-term goal.
        // A link is only accepted when that exact motive exists and is open.
        val requestedMotive = proposal.optString("motiveId").trim()
        val motiveId = if (requestedMotive.isNotBlank() && requestedMotive in activeMotiveIds)
            requestedMotive else prior?.optString("motiveId").orEmpty()
                .takeIf { it in activeMotiveIds }.orEmpty()
        if (prior != null) {
            val unchanged = focus == prior.optString("focus") && why == prior.optString("whyItMatters") &&
                hesitation == prior.optString("hesitation") && nextStep == prior.optString("possibleNextStep") &&
                chainProgress == prior.optString("chainProgress") && reviewAfter == prior.optString("reviewAfter") &&
                priority == prior.optInt("priority", 2) && topicKey == prior.optString("topicKey") &&
                motiveId == prior.optString("motiveId") &&
                lifecycleState == prior.optString("lifecycleState")
            val journey = prior.optJSONArray("journey")
            val replayed = if (observationId.isNotBlank()) {
                (0 until (journey?.length() ?: 0)).any { i ->
                    journey?.optJSONObject(i)?.optString("observationId") == observationId
                }
            } else prior.optString("evidenceId") == evidenceId ||
                (0 until (journey?.length() ?: 0)).any { i ->
                    journey?.optJSONObject(i)?.optString("evidenceId") == evidenceId
                }
            if (unchanged || replayed) return result()
        }
        // More than one concern may begin from exactly the same event. Never
        // derive every new thread ID from only its event ID.
        val id = prior?.optString("id") ?: "concern-${(evidenceId + ":" + (topic.ifBlank { focusKey })).hashCode().toUInt().toString(16)}"
        val journey = prior?.optJSONArray("journey") ?: JSONArray()
        val step = JSONObject().put("evidenceId", evidenceId)
            .put("at", now.toString()).put("phase", when (status) {
                "pause" -> "暂缓"
                "resume" -> "再次挂心"
                else -> if (prior == null) "产生" else "转变"
            })
            .put("focus", focus).put("whyItMatters", why)
            .put("hesitation", hesitation).put("possibleNextStep", nextStep)
        if (observationId.isNotBlank()) step.put("observationId", observationId)
        val revised = JSONObject()
            .put("id", id).put("focus", focus).put("whyItMatters", why)
            .put("hesitation", hesitation).put("possibleNextStep", nextStep)
            .put("chainProgress", chainProgress).put("reviewAfter", reviewAfter)
            .put("priority", priority).put("topicKey", topicKey)
            .put("lifecycleState", lifecycleState)
            .put("motiveId", motiveId).put("evidenceId", evidenceId)
            .put("createdAt", prior?.optString("createdAt").orEmpty().ifBlank { now.toString() })
            .put("updatedAt", now.toString())
            .put("journey", JSONArray().apply {
                for (i in maxOf(0, journey.length() - 4) until journey.length()) put(journey.opt(i))
                put(step)
            })
        prior?.optJSONObject("lastOutcome")?.let { revised.put("lastOutcome", it) }
        if (match >= 0) existing.removeAt(match)
        existing.add(revised)
        return result()
    }

    /** Store a real executor receipt, not the model's promise or hoped-for result.
     * A successful action doesn't automatically settle an emotional concern:
     * the character can still need time, or later realize the action was wrong.
     */
    fun recordOutcome(
        previous: JSONArray?, threadId: String, receiptId: String,
        action: String, success: Boolean, summary: String,
        now: Instant = Instant.now(),
        receiptOccurredAt: (String) -> Instant? = { null },
    ): JSONArray {
        val items = retained(previous)
        return JSONArray().apply {
            items.forEach { original ->
                if (original.optString("id") != threadId || receiptId.isBlank()) {
                    put(original)
                } else {
                    val previousReceipt = original.optJSONObject("lastOutcome")
                    val previousId = previousReceipt?.optString("id").orEmpty()
                    if (previousId == receiptId) {
                        put(original)
                        return@forEach
                    }
                    val occurredAt = receiptOccurredAt(receiptId) ?: now
                    val previousAt = previousReceipt?.let {
                        receiptOccurredAt(previousId)
                            ?: runCatching { Instant.parse(it.optString("at")) }.getOrNull()
                    }
                    // A request replay may restore a receipt after a newer action.
                    // Keep the latest actual attempt in the person's working context.
                    if (previousAt != null && occurredAt.isBefore(previousAt)) put(original)
                    else put(JSONObject(original.toString()).put("lastOutcome", JSONObject()
                        .put("id", receiptId).put("action", action)
                        .put("success", success).put("summary", summary)
                        .put("at", occurredAt.toString())))
                }
            }
        }
    }

    /** Persistent ownership is independent of this turn's attention budget.
     * Only the character's explicit lifecycle choices remove/settle a concern;
     * context() and the shared working set bound the outgoing model view.
     */
    private fun retained(previous: JSONArray?): List<JSONObject> =
        if (previous == null) emptyList() else (0 until previous.length())
            .mapNotNull(previous::optJSONObject)
            .filter { it.optString("id").isNotBlank() && it.optString("focus").isNotBlank() }

    private fun isActive(entry: JSONObject, now: Instant): Boolean = when (entry.optString("lifecycleState")) {
        "active" -> true
        "paused" -> false
        else -> { // Backward compatibility: old, long-unreviewed rows are not current concerns.
            val updated = runCatching { Instant.parse(entry.optString("updatedAt")) }.getOrNull()
            updated != null && !updated.isAfter(now) &&
                Duration.between(updated, now) <= activeWindow
        }
    }

    /** Current continuing concerns are an authored state, NOT a 48h TTL.
     * Historic records without that state preserve their old freshness behavior
     * until the person next re-evaluates them using real evidence.
     */
    fun active(previous: JSONArray?, now: Instant = Instant.now()): List<JSONObject> =
        retained(previous).filter { isActive(it, now) }

    fun recent(previous: JSONArray?, now: Instant = Instant.now()): List<JSONObject> =
        active(previous, now).filter { item ->
            val updated = runCatching { Instant.parse(item.optString("updatedAt")) }.getOrNull()
            updated != null && !updated.isAfter(now) &&
                Duration.between(updated, now) <= activeWindow
        }

    /** Includes paused records ONLY for recollection/revision, never active task selection. */
    fun unresolved(previous: JSONArray?): List<JSONObject> = retained(previous)

    /** A newly changed concern can warrant a single optional re-evaluation.
     * An idle/dormant concern cannot keep prompting autonomous check-ins.
     */
    fun meritsOneFollowThrough(previous: JSONArray?, now: Instant = Instant.now()): Boolean =
        recent(previous, now).any { item ->
            val updated = runCatching { Instant.parse(item.optString("updatedAt")) }.getOrNull()
            updated != null && Duration.between(updated, now).toMinutes() in 0..60
        }

    /** Preserve the *subjective* ending of a thought process when the role lets it go.
     * Closure is not proof that the other person's intent was ever correctly guessed.
     */
    fun closures(previous: JSONArray?, appraisal: JSONObject?, evidenceId: String,
                 now: Instant = Instant.now()): List<JSONObject> =
        proposals(appraisal).mapNotNull { proposal -> closureOne(previous, proposal, evidenceId, now) }

    // Backwards compatible single-closure helper used by existing callers/tests.
    fun closure(previous: JSONArray?, appraisal: JSONObject?, evidenceId: String,
                now: Instant = Instant.now()): JSONObject? =
        closures(previous, appraisal, evidenceId, now).firstOrNull()

    private fun closureOne(previous: JSONArray?, proposal: JSONObject, evidenceId: String,
                           now: Instant): JSONObject? {
        val status = proposal.optString("status").lowercase().trim()
        if (status !in setOf("settled", "dismissed") || evidenceId.isBlank()) return null
        val id = proposal.optString("threadId").trim()
        val prior = retained(previous).firstOrNull { it.optString("id") == id } ?: return null
        return JSONObject(prior.toString())
            .put("closureEvidenceId", evidenceId)
            .put("closedAt", now.toString())
            .put("resolution", proposal.optString("resolution").trim())
            .put("closedAs", status)
    }

    /** Deleting any source in the psychological journey invalidates the dependent
     * private conclusion; a deleted message must never survive as a "lesson".
     */
    fun dependsOnEvidence(entry: JSONObject, eventId: String): Boolean {
        if (eventId.isBlank()) return false
        fun matches(id: String) = id == eventId || id.contains(":$eventId:")
        if (matches(entry.optString("evidenceId")) ||
            matches(entry.optString("closureEvidenceId"))) return true
        val journey = entry.optJSONArray("journey") ?: return false
        return (0 until journey.length()).any { i ->
            matches(journey.optJSONObject(i)?.optString("evidenceId").orEmpty())
        }
    }

    fun closureContext(closed: JSONArray?, now: Instant = Instant.now(),
                       compact: Boolean = false): String {
        if (closed == null) return ""
        val horizon = Duration.ofDays(if (compact) 3 else 30)
        val recent = (0 until closed.length()).mapNotNull(closed::optJSONObject).filter {
            val at = runCatching { Instant.parse(it.optString("closedAt")) }.getOrNull()
            at != null && !at.isAfter(now) && Duration.between(at, now) <= horizon
        }.takeLast(if (compact) 1 else 2)
        if (recent.isEmpty()) return ""
        return buildString {
            appendLine("【已走过的心路转折｜过去的私人理解，不等于客观事实】")
            recent.forEach { item ->
                appendLine("· 曾在意：${item.optString("focus").take(120)}；" +
                    "最后${if (item.optString("closedAs") == "settled") "想通了" else "决定放下"}；" +
                    "缘由：${item.optString("resolution").ifBlank { "没有留下明确解释" }.take(170)}")
            }
            appendLine("这段过程已经结束；不要把旧情绪重新当成当前状态，除非有新的真实刺激。")
        }.trim()
    }

    fun lastAttemptContext(entry: JSONObject, availableReceiptIds: Set<String>): String {
        val last = entry.optJSONObject("lastOutcome") ?: return ""
        val receiptId = last.optString("id")
        if (receiptId !in availableReceiptIds) return "上次尝试的原回执不可用"
        return "上次实际尝试=${if (last.optBoolean("success")) "执行成功" else "执行失败"}；" +
            "动作=${last.optString("action")}；回执ID=$receiptId；结果=${last.optString("summary")}"
    }

    fun contextForRole(role: String, previous: JSONArray?, now: Instant = Instant.now(),
                       compact: Boolean = true, singleLiveProjection: Boolean = false): String {
        val receiptIds = active(previous, now).mapNotNull {
            it.optJSONObject("lastOutcome")?.optString("id")?.takeIf(String::isNotBlank)
        }.distinct()
        val available = CharacterPerceptionContext.liveEvidenceIds(role, receiptIds)
        return context(previous, now, compact, available, singleLiveProjection)
    }

    fun context(previous: JSONArray?, now: Instant = Instant.now(),
                compact: Boolean = true, availableReceiptIds: Set<String> = emptySet(),
                singleLiveProjection: Boolean = false): String {
        val active = active(previous, now)
        val dormant = retained(previous).filterNot { item ->
            active.any { it.optString("id") == item.optString("id") }
        }
        if (active.isEmpty() && dormant.isEmpty()) return ""
        return buildString {
            // Full index allows revisiting an old concern without falsely
            // displaying paused/legacy historical notes as current worries.
            appendLine("【心事索引｜含暂停备查项；不代表每条都还在挂心】")
            (if (singleLiveProjection) dormant else retained(previous)).forEach { entry ->
                val live = active.any { it.optString("id") == entry.optString("id") }
                appendLine("- threadId=${entry.optString("id")}；" +
                    "${if (live) "仍在挂心" else "暂停关注/旧记录待复议"}；在意=${entry.optString("focus").take(115)}；" +
                    "原先依据=${entry.optString("whyItMatters").take(85)}")
            }
            appendLine("若真实新证据改变旧想法，沿原threadId自行修订、恢复关注或结案；" +
                "暂停项目不是当前心事，不作自主行动候选；不得因用户随口一句话硬判所有顾虑已经解决。")
            if (active.isNotEmpty()) {
                appendLine("【仍在持续关注的心事｜私人判断，不是用户事实，也不是外部待办】")
                active.sortedWith(compareByDescending<JSONObject> { it.optInt("priority", 2) }
                    .thenByDescending { it.optString("updatedAt") })
                    .forEach { entry ->
                    val at = runCatching { Instant.parse(entry.optString("updatedAt")) }.getOrNull()
                    val elapsed = at?.let { Duration.between(it, now).toMinutes().coerceAtLeast(0) }
                    appendLine("- threadId=${entry.optString("id")}；${entry.optString("motiveId").takeIf(String::isNotBlank)?.let { "关联意愿=$it；" }.orEmpty()}重要度=${entry.optInt("priority", 2)}；在意=${entry.optString("focus")}" +
                        "；为什么在意=${entry.optString("whyItMatters")}" +
                        entry.optString("chainProgress").takeIf(String::isNotBlank)?.let { "；已推进=$it" }.orEmpty() +
                        "；犹豫=${entry.optString("hesitation")}" +
                        "；下一步=${entry.optString("possibleNextStep")}" +
                        entry.optString("reviewAfter").takeIf(String::isNotBlank)?.let { "；计划复查=$it" }.orEmpty() +
                        "；距上次转变约${elapsed ?: "未知"}分钟")
                    lastAttemptContext(entry, availableReceiptIds)
                        .takeIf(String::isNotBlank)?.let { appendLine("  $it") }
                    if (!compact && !singleLiveProjection) {
                        val journey = entry.optJSONArray("journey") ?: JSONArray()
                        for (i in maxOf(0, journey.length() - 3) until journey.length()) {
                            val step = journey.optJSONObject(i) ?: continue
                            appendLine("  心路${step.optString("phase")}：${step.optString("focus").take(100)}；" +
                                "顾虑=${step.optString("hesitation").take(100)}；" +
                                "事实来源=${step.optString("evidenceId").take(110)}")
                        }
                    }
                }
                appendLine("这些心事可能已经变化：可以联系对方、自己采取行动、继续思考或放下；联系与否由真实关系和当下心意决定，不是为了清空心事列表而机械发送消息。")
                appendLine("【挂心整理】若其中某条挂心已经解决、时过境迁或与长期责任重复，请在本轮 pendingConcerns 中明确用 status=settled 或 status=dismissed（填原 threadId）主动清理归档，保持心事列表清爽，不让过时旧挂心越积越多。")
            }
            if (dormant.isNotEmpty()) {
                appendLine("【暂停关注的旧心路】共${dormant.size}件；仅供在新证据出现时回看。" +
                    "它们不属于当前心事、不自动成为行动目标。")
                dormant.takeLast(if (compact) 1 else 2).forEach { entry ->
                    appendLine("· 备查 threadId=${entry.optString("id")}：${entry.optString("focus").take(130)}。" +
                        "旧判断尚未获新确认；需要真实相关证据才恢复或结束。")
                }
            }
        }.trim()
    }

    
}
