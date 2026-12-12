package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant

/**
 * Explicit, private replay of ONE existing concern. Inputs are already scoped snapshots,
 * never a request from a model. The caller must supply the original subject/situation
 * bindings, the current open concern, active ledger rows and visible canonical witnesses
 * from one revision-consistent read. No inference from prose, location, time or channel.
 * No storage, tasks, prompt, authorization or choice of a next action.
 */
internal object CareLessonShadow {
    data class Scope(val roleId: String, val subjectId: String, val situationId: String)
    data class Ref(val id: String, val revision: Long)
    data class Care(val scope: Scope, val threadId: String, val basis: Ref)
    data class Witness(
        val scope: Scope, val event: SharedTimelineEvent,
        val room: LuluConversation? = null, val message: LuluChatMessage? = null,
    )
    enum class Medium { VOICE_NOTE, PLAIN_MESSAGE }
    enum class Assessment { HELPED, UNHELPFUL }
    data class Episode(
        val cause: Ref, val receipt: Ref, val bubble: Ref, val feedback: Ref,
        val medium: Medium, val assessment: Assessment,
    )
    data class View(val care: Care, val current: Ref, val episodes: List<Episode>) {
        // Evidence that this helped on a specific occasion, never a universal preference.
        val supported get() = episodes.filter { it.assessment == Assessment.HELPED }
        val counterexamples get() = episodes.filter { it.assessment == Assessment.UNHELPFUL }
    }

    private fun JSONObject.revision(key: String): Long? = when (val n = opt(key)) {
        is Long -> n
        is Int -> n.toLong()
        else -> null
    }
    private fun JSONObject.text(key: String) = (opt(key) as? String)?.takeIf(String::isNotBlank)
    private fun SharedTimelineEvent.ref() = Ref(id, revision)

    /** Role is the witness, not necessarily the author. Only actual private dialogue here. */
    private fun Witness.authentic(sender: LuluChatMessage.Sender): Boolean =
        room != null && message != null && authentic(scope.roleId, event, room, message, sender)

    internal fun authentic(role: String, event: SharedTimelineEvent, conversation: LuluConversation,
        saved: LuluChatMessage, sender: LuluChatMessage.Sender): Boolean {
        if (conversation.groupChat != null || conversation.id.isBlank() || conversation.characterId != role ||
            event.source != "message" || event.sessionId != conversation.id || saved.conversationId != conversation.id ||
            saved.id != event.id || saved.createdAt.toEpochMilli() != event.occurredAt.toEpochMilli() ||
            saved.sender != sender || saved.status != LuluChatMessage.Status.Sent || saved.onBehalfByOwner ||
            saved.content.trim() != event.content || event.content.isBlank() || event.content.startsWith("[") ||
            (event.channel != "私聊" && !event.channel.contains("电话"))) return false
        return when (sender) {
            LuluChatMessage.Sender.User -> event.evidenceKind == EventEvidenceKind.UserStatement
            LuluChatMessage.Sender.Character -> event.evidenceKind == EventEvidenceKind.CharacterStatement &&
                (saved.authorCharacterId ?: conversation.characterId) == role
            else -> false
        }
    }

    /**
     * Active rows are the existing CharacterExperienceLearning.prepare shape, selected by
     * the caller from the SAME role. This slice deliberately does not flatten challenge,
     * revision chains, deferred tools or multi-message deliveries into a single sample.
     */
    private fun episode(
        care: Care, row: JSONObject, facts: Map<String, Witness>, asOf: Instant, began: Instant,
    ): Episode? {
        if (row.text("kind") != "experience" || row.text("tool") != "send_private_message" ||
            row.text("executionStatus") != "succeeded" || row.opt("revisesEvidenceId") != "" ||
            listOf("applications", "challenges", "counterIds").any { row.optJSONArray(it)?.length() != 0 }) return null
        val assessment = when (row.text("goalOutcome")) {
            "helped" -> Assessment.HELPED
            "unhelpful" -> Assessment.UNHELPFUL
            else -> return null
        }
        val witness = facts[row.text("sourceEvidenceId")] ?: return null
        val action = witness.event
        if (action.source != "tool-router" || action.evidenceKind != EventEvidenceKind.ToolResult ||
            action.id != "tool-${care.scope.roleId}-${action.taskId}" || action.taskId.isBlank() ||
            action.revision != row.revision("sourceRevision")) return null
        // Only the tool-router branch is pure; screen/cloud receipt paths can query stores.
        val receipt = CharacterExperienceLearning.receipt(action) ?: return null
        if (!receipt.success || receipt.tool != row.text("tool") || receipt.status != "succeeded" ||
            receipt.requestEvidenceId.isNotBlank() || receipt.causeId != row.text("originId")) return null
        val body = runCatching { JSONObject(action.content) }.getOrNull() ?: return null
        if (body.text("characterId") != care.scope.roleId || body.text("concernId") != care.threadId ||
            body.text("requestId") != action.taskId || body.has("stage") ||
            body.revision("causeEvidenceRevision") != receipt.causeRevision) return null
        val result = body.optJSONObject("result") ?: body.text("result")
            ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val delivered = result.optJSONArray("deliveredMessageIds") ?: return null
        if (result.opt("success") != true || delivered.length() != 1 ||
            delivered.opt(0) != receipt.backingEvidenceId || receipt.backingEvidenceId.isBlank()) return null
        val cause = facts[receipt.causeId] ?: return null
        val sent = facts[receipt.backingEvidenceId] ?: return null
        val feedback = facts[row.text("feedbackEvidenceId")] ?: return null
        val refs = row.optJSONObject("evidenceRevisions") ?: return null
        val chain = listOf(cause.event, action, sent.event, feedback.event)
        if (refs.length() != chain.size || chain.distinctBy { it.id }.size != chain.size ||
            chain.any { refs.revision(it.id) != it.revision } ||
            cause.event.revision != receipt.causeRevision ||
            !cause.authentic(LuluChatMessage.Sender.User) || !feedback.authentic(LuluChatMessage.Sender.User) ||
            !sent.authentic(LuluChatMessage.Sender.Character) || sent.event.channel != "私聊" ||
            sent.event.sessionId != result.text("conversationId")) return null
        val quote = row.text("feedbackQuote") ?: return null
        val recorded = runCatching { Instant.parse(row.text("at") ?: return null) }.getOrNull() ?: return null
        if (!feedback.event.content.contains(quote) || cause.event.occurredAt < began ||
            cause.event.occurredAt > sent.event.occurredAt || sent.event.occurredAt > action.occurredAt ||
            action.occurredAt >= feedback.event.occurredAt || feedback.event.occurredAt > recorded ||
            recorded > asOf) return null
        val medium = if (sent.message?.voiceNote == true) Medium.VOICE_NOTE else Medium.PLAIN_MESSAGE
        return Episode(cause.event.ref(), action.ref(), sent.event.ref(), feedback.event.ref(), medium, assessment)
    }

    /** No visibility or context fallback. An unavailable witness changes this view only. */
    fun project(
        scope: Scope, audienceRoleId: String, current: Ref, care: Care, openConcern: JSONObject,
        activeRows: List<JSONObject>, visible: List<Witness>, unavailableEventIds: Set<String>,
    ): View? {
        if (scope.roleId.isBlank() || scope.roleId != audienceRoleId || scope.subjectId.isBlank() ||
            scope.situationId.isBlank() || scope != care.scope || care.threadId.isBlank() ||
            openConcern.text("id") != care.threadId || openConcern.text("lifecycleState") != "active" ||
            openConcern.text("evidenceId") != care.basis.id) return null
        // A caller-supplied stale duplicate must not win by list order.
        val facts = visible.filter { it.scope == scope && it.event.characterId == scope.roleId }
            .groupBy { it.event.id }.mapNotNull { (id, rows) ->
                val item = rows.singleOrNull() ?: return@mapNotNull null
                if (id.isBlank() || item.event.revision <= 0L || id in unavailableEventIds ||
                    id.endsWith(":group:${scope.roleId}")) null else id to item
            }.toMap()
        val here = facts[current.id]?.takeIf { it.event.ref() == current } ?: return null
        val basis = facts[care.basis.id]?.takeIf { it.event.ref() == care.basis } ?: return null
        // Current concern rows have no persisted basis version; do not guess after edits.
        if (care.basis.revision != 1L || !basis.authentic(LuluChatMessage.Sender.User) ||
            !here.authentic(LuluChatMessage.Sender.User) || basis.event.occurredAt > here.event.occurredAt) return null
        val revised = runCatching { Instant.parse(openConcern.text("updatedAt") ?: return null) }.getOrNull()
            ?: return null
        if (revised < basis.event.occurredAt || revised > here.event.occurredAt) return null
        val journey = openConcern.optJSONArray("journey") ?: return null
        if (journey.length() == 0 || journey.optJSONObject(journey.length() - 1)?.text("evidenceId") != care.basis.id)
            return null
        for (i in 0 until journey.length()) {
            val step = facts[journey.optJSONObject(i)?.text("evidenceId")]?.event ?: return null
            if (step.revision != 1L || step.occurredAt > revised) return null
        }
        val episodes = activeRows.mapNotNull { episode(care, it, facts, here.event.occurredAt, basis.event.occurredAt) }
            .distinct()
        // A single delivery/feedback must not become multiple attributed evaluations.
        val receipts = episodes.groupingBy { it.receipt }.eachCount()
        val bubbles = episodes.groupingBy { it.bubble }.eachCount()
        val responses = episodes.groupingBy { it.feedback }.eachCount()
        val distinct = episodes.filter {
            receipts[it.receipt] == 1 && bubbles[it.bubble] == 1 && responses[it.feedback] == 1
        }.sortedWith(compareBy({ facts.getValue(it.feedback.id).event.occurredAt }, { it.receipt.id }))
        return View(care, current, distinct)
    }
}
