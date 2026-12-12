package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A private evidence projection, never an executor. Each replay builds a new frame from
 * authoritative stores. No text, prompts, queued work, independently persisted person
 * or mutable "last success". A missing choice isn't silence. A summary isn't a receipt.
 * Current legacy duty/message links have no pinned revision: require originals only.
 */
internal object PersonTurnShadow {
    data class Evidence(val id: String, val revision: Long)
    data class Frame(
        val roleId: String, val audienceRoleId: String, val cause: Evidence, val mindRevision: Long,
        val hasLinkedThought: Boolean, val turns: List<Turn>, val duties: List<Duty>,
    )
    enum class Choice { SILENCE, ACTION, STEPS }
    enum class Summary { UNFINISHED, POSITIVE, NEGATIVE, UNKNOWN, NOT_APPLICABLE }
    enum class Result { UNCONFIRMED, REJECTED, IN_PROGRESS, FAILED, EXECUTED, SENT }
    data class Effect(
        val requestId: String, val result: Result = Result.UNCONFIRMED,
        val receipt: Evidence? = null, val messages: List<Evidence> = emptyList(),
    )
    data class Turn(val id: String, val choice: Choice, val summary: Summary, val effects: List<Effect>)
    data class Occurrence(val taskId: String, val dueAt: Instant?, val revision: Long)
    enum class Progress { PROPOSED, PROMISED, ATTEMPTED, VERIFIED_DELIVERY, VERIFIED_OUTCOME, UNVERIFIED, CANCELLED }
    data class Duty(val occurrence: Occurrence, val progress: Progress, val proof: List<Evidence> = emptyList())

    private fun SharedTimelineEvent.ref() = Evidence(id, revision)
    private fun JSONObject.text(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
    private fun JSONObject.number(key: String): Long? = when (val v = opt(key)) {
        is Long -> v
        is Int -> v.toLong()
        else -> null
    }
    private fun JSONObject.instant(key: String) = text(key)?.let { runCatching { Instant.parse(it) }.getOrNull() }
    private fun json(value: Any?) = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    private data class Plan(val id: String, val at: Instant, val choice: Choice, val report: Summary, val requests: List<String>)
    private fun plan(cause: SharedTimelineEvent, row: JSONObject): Plan? {
        if (row.text("causalEvidenceId") != cause.id || row.number("causalEvidenceRevision") != cause.revision) return null
        val id = row.text("id") ?: return null
        val at = row.instant("at")?.takeUnless { it.isBefore(cause.occurredAt) } ?: return null
        val choice = when (row.text("selected")) {
            null -> return null
            "silent" -> if (row.text("reason") != null) Choice.SILENCE else return null
            "steps" -> Choice.STEPS
            else -> Choice.ACTION
        }
        // Private chat records a deliberate silent choice with succeeded=false
        // because there was no outward execution to acknowledge. It isn't a failed action.
        val report = if (choice == Choice.SILENCE) Summary.NOT_APPLICABLE else when (row.text("executionState")) {
            "pending" -> Summary.UNFINISHED // Includes interrupted turns, not proof of failure.
            "reported" -> when (row.opt("succeeded")) {
                true -> Summary.POSITIVE
                false -> Summary.NEGATIVE
                else -> Summary.UNKNOWN
            }
            else -> Summary.UNKNOWN
        }
        return Plan(id, at, choice, report, if (choice == Choice.SILENCE) emptyList() else requests(row))
    }

    private fun requests(row: JSONObject): List<String> {
        val base = row.text("executionRequestId") ?: return emptyList()
        val count = row.number("executionStepCount")?.takeIf { it in 0L..24L }?.toInt() ?: return emptyList()
        val primary = row.opt("executionHasPrimary") as? Boolean ?: return emptyList()
        val steps = row.optJSONArray("executionStepRequestIds")
        if (steps == null && row.has("executionStepRequestIds")) return emptyList()
        val explicit = steps?.takeIf { it.length() > 0 }
        if (explicit != null && explicit.length() != count) return emptyList()
        return buildList {
            if (primary) add(base)
            repeat(count) { i ->
                if (explicit == null) add("$base:step:$i")
                else add((explicit.opt(i) as? String)?.takeIf { it.isNotBlank() } ?: return emptyList())
            }
        }
    }

    private data class Receipt(
        val event: SharedTimelineEvent, val result: Result, val room: String? = null, val ids: List<String> = emptyList(),
    )
    private fun receipt(cause: SharedTimelineEvent, plan: Plan, id: String, event: SharedTimelineEvent): Receipt? {
        if (event.revision != 1L || event.characterId != cause.characterId || event.taskId != id ||
            event.source != "tool-router" || event.evidenceKind != EventEvidenceKind.ToolResult ||
            event.occurredAt.isBefore(plan.at.truncatedTo(ChronoUnit.MILLIS))) return null
        val body = json(event.content) ?: return null
        if (body.text("characterId") != cause.characterId || body.text("requestId") != id ||
            body.text("causeEvidenceId") != cause.id || body.number("causeEvidenceRevision") != cause.revision) return null
        val tool = body.text("tool") ?: return null
        val rejected = body.text("stage") == "rejected"
        if (rejected != (event.id == "tool-rejected-${cause.characterId}-$id")) return null
        if (rejected) return Receipt(event, Result.REJECTED)
        val status = body.text("status") ?: return null
        val result = json(body.opt("result")) ?: return null
        val inner = result.text("status")
        if (inner != null && inner != status) return null
        if (status in setOf("running", "pending", "waiting_permission", "waiting_user"))
            return Receipt(event, Result.IN_PROGRESS)
        if (status == "failed" && result.opt("success") == false) return Receipt(event, Result.FAILED)
        if (result.opt("success") != true || !ToolExecutionStatus.completed(result) ||
            !ToolExecutionStatus.completed(JSONObject().put("success", true).put("status", status))) return null
        val executed = Receipt(event, Result.EXECUTED)
        // Only named, positively attributed private deliveries can become SENT.
        // Never claim the recipient heard a song or benefited from it.
        when (tool) {
            "sing_song", "play_saved_song" -> if (result.opt("sentToChat") != true) return null
            "send_private_message" -> if (result.has("sentToChat") && result.opt("sentToChat") != true) return null
            else -> return executed
        }
        val room = result.text("conversationId") ?: return executed
        val messages = result.optJSONArray("deliveredMessageIds") ?: return executed
        val ids = (0 until messages.length()).map {
            (messages.opt(it) as? String)?.takeIf(String::isNotBlank) ?: return executed
        }
        return executed.copy(room = room, ids = ids.distinct())
    }

    /** Never combine a request from one slot with a different slot's result or delivery. */
    private fun effect(id: String, plan: Plan, receipt: Receipt?, messages: Map<String, SharedTimelineEvent>): Effect {
        if (receipt == null) return Effect(id)
        val recorded = Effect(id, receipt.result, receipt.event.ref())
        if (receipt.ids.isEmpty()) return recorded
        val sent = receipt.ids.map { key ->
            val message = messages[key] ?: return recorded
            if (message.id != key || message.characterId != receipt.event.characterId || message.revision != 1L ||
                message.source != "message" || message.sessionId != receipt.room ||
                message.channel.contains("群聊") || message.id.endsWith(":group:${message.characterId}") ||
                message.occurredAt.isBefore(plan.at.truncatedTo(ChronoUnit.MILLIS)) ||
                message.occurredAt > receipt.event.occurredAt ||
                !TimelineStatementOwnership.isOwnCharacterStatement(message)) return recorded
            message.ref()
        }
        return recorded.copy(result = Result.SENT, messages = sent)
    }

    private fun duty(
        task: CommitmentTask, evidence: Map<String, SharedTimelineEvent>, sent: Set<Evidence>,
    ): Duty? {
        // A task may reference multiple scenes. Never expose it if a source was withdrawn.
        fun original(id: String) = evidence[id]?.takeIf {
            it.id == id && it.characterId == task.characterId && it.revision == 1L
        }
        if (task.sourceEventIds.any { original(it) == null }) return null
        val key = Occurrence(task.id, task.dueAt, task.revision)
        val status = when (task.status) {
            CommitmentTaskStatus.NeedsClarification -> Progress.PROPOSED
            CommitmentTaskStatus.Cancelled -> Progress.CANCELLED
            CommitmentTaskStatus.Expired -> Progress.UNVERIFIED
            CommitmentTaskStatus.Completed -> {
                val proof = task.completionEvidenceIds.map { id ->
                    original(id)?.takeIf { it.occurredAt <= task.updatedAt }
                        ?: return Duty(key, Progress.UNVERIFIED)
                }
                val checked = CommitmentOutcomeVerification.evaluate(
                    task, task.completionEvidenceIds, task.lastVerificationReason, proof)
                if (!checked.accepted) return Duty(key, Progress.UNVERIFIED)
                val delivery = task.verificationMode in setOf("delivery", "link_delivery")
                // An ordinary tool success alone is not a delivery. Require the SAME
                // witness to pass the existing task gate and the canonical send check.
                val supported = proof.filter { event ->
                    event.occurredAt >= task.createdAt &&
                        (!delivery || event.ref() in sent) &&
                        CommitmentOutcomeVerification.eligibleEvidence(task, event)
                }
                if (supported.isEmpty()) return Duty(key, Progress.UNVERIFIED)
                val verified = if (delivery) Progress.VERIFIED_DELIVERY else Progress.VERIFIED_OUTCOME
                return Duty(key, verified, supported.map { it.ref() }.distinct())
            }
            // Current counter resets at a daily rollover. Never use dailyAttempts from yesterday.
            else -> if (task.attemptCount > 0) Progress.ATTEMPTED else Progress.PROMISED
        }
        return Duty(key, status)
    }

    /** Recompute, do not increment: replaying a request twice cannot create two effects. */
    internal fun replay(
        cause: SharedTimelineEvent, mindRevision: Long, decisions: List<JSONObject>, thoughts: List<JSONObject>,
        tasks: List<CommitmentTask>, visible: (Collection<String>) -> Map<String, SharedTimelineEvent>,
    ): Frame {
        val role = cause.characterId
        val linked = thoughts.any { row ->
            val revisions = row.optJSONObject("stimulusRevisions")
            val revision = if (revisions?.has(cause.id) == true) revisions.number(cause.id)
                else if (row.text("evidenceId") == cause.id) row.number("evidenceRevision") else null
            revision == cause.revision && row.instant("at")?.isBefore(cause.occurredAt) == false
        }
        val plans = decisions.mapNotNull { plan(cause, it) }.sortedBy { it.at }
        val owners = plans.flatMap { p -> p.requests.map { it to p } }.groupBy({ it.first }, { it.second })
        val related = tasks.filter {
            it.id.isNotBlank() && it.characterId == role && it.revision > 0L && cause.id in it.sourceEventIds
        }
        fun keys(id: String) = listOf("tool-$role-$id", "tool-rejected-$role-$id")
        val facts = visible(owners.keys.flatMap(::keys) + related.flatMap { it.sourceEventIds + it.completionEvidenceIds })
        val receipts = owners.mapValues { (id, choices) ->
            val owner = choices.singleOrNull() ?: return@mapValues null
            val only = keys(id).mapNotNull { key -> facts[key]?.takeIf { it.id == key } }
                .singleOrNull() ?: return@mapValues null
            receipt(cause, owner, id, only)
        }
        val messages = visible(receipts.values.filterNotNull().flatMap { it.ids })
        val turns = plans.map { p ->
            Turn(p.id, p.choice, p.report, p.requests.distinct().map { id -> effect(id, p, receipts[id], messages) })
        }
        val sent = turns.flatMap { it.effects }.filter { it.result == Result.SENT }.mapNotNull { it.receipt }.toSet()
        val duties = related.mapNotNull { duty(it, facts, sent) }
        return Frame(role, role, cause.ref(), mindRevision, linked, turns, duties)
    }
}
