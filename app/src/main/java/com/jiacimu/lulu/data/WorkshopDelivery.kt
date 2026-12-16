package com.jiacimu.lulu.data

import com.jiacimu.lulu.recalledMessageIds
import org.json.JSONObject
import java.util.UUID

/**
 * Optional only on disk: null means a promise from before typed workshop targets.
 * "unspecified" is a new ordinary delivery: other tools keep their normal gate,
 * but a workshop receipt has no attribution. An invalid declaration is pending.
 * revision is specific to the accepted target, NOT the bookkeeping row revision.
 */
data class WorkshopDeliveryTarget internal constructor(
    internal val kind: String,
    internal val workId: String = "",
    internal val version: Int = 0,
    internal val room: String = "",
    internal val revision: String = "",
) {
    internal val declared get() = kind != "unspecified"
    internal val bound get() = kind in setOf("exact", "new", "any") && room.isNotBlank() && revision.isNotBlank()

    internal fun json() = JSONObject().put("kind", kind).apply {
        if (workId.isNotBlank()) put("id", workId)
        if (version > 0) put("version", version)
        if (room.isNotBlank()) put("room", room)
        if (revision.isNotBlank()) put("revision", revision)
    }

    internal fun hint() = when {
        !declared -> ""
        !bound -> "工坊交付范围未核实，不能用其他回执替代"
        else -> "工坊目标=$kind" + (if (workId.isBlank()) "" else " id=$workId") +
            (if (version == 0) "" else " version=$version") + "；workshopRevision=$revision"
    }

    internal fun sameIntent(other: WorkshopDeliveryTarget?) = kind == other?.kind &&
        (kind != "exact" || (workId == other.workId && version == other.version))
}

internal object WorkshopDelivery {
    private val pending = WorkshopDeliveryTarget("unknown")
    private val ordinary = WorkshopDeliveryTarget("unspecified")
    private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

    /** A declaration never supplies its own trusted room, generation or newly minted ID. */
    fun read(row: JSONObject, persisted: Boolean = false): WorkshopDeliveryTarget? {
        if (!row.has("workshopTarget")) return null
        val target = row.optJSONObject("workshopTarget") ?: return pending
        val kind = target.opt("kind") as? String ?: return pending
        if (persisted && kind == ordinary.kind && target.length() == 1) return ordinary
        if (persisted && kind == pending.kind) return pending.copy(room = target.opt("room") as? String ?: "")
        if (kind !in setOf("new", "any", "exact")) return pending
        val exact = kind == "exact"
        val hasId = exact || (persisted && kind == "new" && target.has("id"))
        val count = 1 + (if (hasId) 1 else 0) + (if (exact) 1 else 0) + (if (persisted) 2 else 0)
        if (target.length() != count) return pending
        val id = if (!hasId) "" else (target.opt("id") as? String)?.takeIf(uuid::matches) ?: return pending
        val version = if (!exact) 0 else (target.opt("version") as? Int)?.takeIf { it in 1..999_999_999 }
            ?: return pending
        if (!persisted) return WorkshopDeliveryTarget(kind, id, version)
        val room = (target.opt("room") as? String)?.takeIf(String::isNotBlank) ?: return pending
        val revision = (target.opt("revision") as? String)?.takeIf(uuid::matches) ?: return pending
        return WorkshopDeliveryTarget(kind, id, version, room, revision)
    }

    private fun rooms(role: String) = MigratedDomainStores.chat.conversations.value.filter {
        it.characterId == role && it.groupChat == null && it.parentConversationId == null && !it.id.endsWith("-study-focus")
    }

    fun accept(role: String, source: List<String>, intent: WorkshopDeliveryTarget?): WorkshopDeliveryTarget {
        if (intent == null) return ordinary
        val available = rooms(role)
        val origin = SharedExperienceTimeline.eventsByIds(role, source)
            .filter { it.channel == "私聊" && it.sessionId.isNotBlank() }.map { it.sessionId }.distinct()
        val room = if (origin.isEmpty()) available.singleOrNull()?.id ?: return pending
            else origin.singleOrNull()?.takeIf { id -> available.any { it.id == id } } ?: return pending
        if (intent.kind == "unknown" || (intent.kind == "exact" &&
                !WorkshopHtmlWorks.ownsWork(CharacterLifeStore.state(role), intent.workId))) return pending.copy(room = room)
        return intent.copy(room = room, revision = UUID.randomUUID().toString())
    }

    /** An old row never opts in by editing. An out-of-band rewritten goal
     * never inherits a grant, even on an ABA edit or save without a row bump. */
    fun transition(old: CommitmentTask, next: CommitmentTask): WorkshopDeliveryTarget? {
        val prior = old.workshopTarget ?: return null
        // Even an invalid edit must not erase the original recipient: a later
        // correction in a replacement room cannot claim a deleted room's duty.
        val target = next.workshopTarget
        if (target == null || old.characterId != next.characterId ||
            (prior.room.isNotBlank() && target.room != prior.room)) return pending.copy(room = prior.room)
        if (!target.bound || target.revision != prior.revision) return target
        if (old.goal != next.goal || old.completionCondition != next.completionCondition ||
            old.verificationMode != next.verificationMode || old.deliveryAction != next.deliveryAction)
            return pending.copy(room = prior.room)
        return if (old.dueAt != next.dueAt || old.repeat != next.repeat || old.immediateRetryAt != next.immediateRetryAt)
            target.copy(revision = UUID.randomUUID().toString(), workId = if (target.kind == "new") "" else target.workId)
        else target
    }

    private fun current(role: String, id: String) = CommitmentTaskStore.snapshot(role).singleOrNull {
        it.id == id && it.status.isActive() && it.verificationMode == "delivery" && it.deliveryAction == "send_private_message"
    }

    /** Before any effect, bind only an explicitly selected current role-owned responsibility. */
    fun select(role: String, args: JSONObject, view: CommitmentProofView?): CommitmentTask? {
        val id = (args.opt("commitmentTaskId") as? String)?.takeIf(String::isNotBlank) ?: return null
        val task = current(role, id) ?: return null
        val target = task.workshopTarget?.takeIf { it.bound } ?: return null
        if (view != null && view.tasks.none { it.id == id && it.characterId == role &&
                it.workshopTarget?.revision == target.revision && it.dueAt == task.dueAt }) return null
        if ((view == null || args.has("workshopRevision")) && args.opt("workshopRevision") != target.revision) return null
        return task.takeIf { rooms(role).any { it.id == target.room } }
    }

    /** Only work_create internally generates an ID. Pin the first creation even
     * for an unpublished draft; a second creation can't replace that selection. */
    fun created(selected: CommitmentTask?, work: JSONObject): CommitmentTask? {
        val target = selected?.workshopTarget ?: return null
        if (target.kind != "new") return selected
        val id = (work.opt("id") as? String)?.takeIf(uuid::matches) ?: return null
        if (target.workId.isNotEmpty() || work.opt("version") != 1 || !work.optBoolean("success")) return null
        return CommitmentTaskStore.updateIfUnchanged(selected) {
            it.copy(workshopTarget = target.copy(workId = id))
        }
    }

    private fun WorkshopDeliveryTarget.matches(ref: WorkshopHtmlWorks.GiftRef) = when (kind) {
        "exact" -> workId == ref.id && version == ref.version
        "new" -> workId == ref.id
        "any" -> true
        else -> false
    }

    private fun originalCard(
        role: String, room: String, id: String, ref: WorkshopHtmlWorks.GiftRef, receipt: SharedTimelineEvent? = null,
    ): SharedTimelineEvent? {
        if (id.isBlank() || rooms(role).none { it.id == room }) return null
        val chat = MigratedDomainStores.chat.recordedMessages(room)
        val pos = chat.indexOfLast { it.id == id }
        if (pos < 0) return null
        val msg = chat[pos]
        if (msg.conversationId != room || msg.sender != LuluChatMessage.Sender.Character ||
            msg.status != LuluChatMessage.Status.Sent || msg.onBehalfByOwner ||
            (msg.authorCharacterId ?: role) != role || WorkshopHtmlWorks.giftRef(msg.content) != ref) return null
        if (id in recalledMessageIds(chat)) return null
        if (WorkshopHtmlWorks.published(CharacterLifeStore.state(role), ref) == null) return null
        val live = SharedExperienceTimeline.eventsByIds(role, listOfNotNull(id, receipt?.id))
        if (receipt != null && receipt !in live) return null
        return live.singleOrNull { it.id == id }?.takeIf {
            it.sessionId == room && it.revision == 1L && it.source == "message" &&
                it.evidenceKind == EventEvidenceKind.CharacterStatement && WorkshopHtmlWorks.giftRef(it.content) == ref
        }
    }

    private fun singleId(result: JSONObject) = result.optJSONArray("deliveredMessageIds")
        ?.takeIf { it.length() == 1 }?.opt(0) as? String

    /** Write to the executor envelope, never trust a model-provided witness. */
    fun stamp(selected: CommitmentTask?, execution: JSONObject, result: JSONObject) {
        val target = selected?.workshopTarget ?: return
        if (!result.optBoolean("success") || result.opt("conversationId") != target.room) return
        val role = selected.characterId
        val live = current(role, selected.id) ?: return
        if (live.workshopTarget != target || live.dueAt != selected.dueAt) return
        val id = singleId(result) ?: return
        val ref = when (execution.opt("tool")) {
            "self_workshop" -> WorkshopHtmlWorks.giftRef(result.optString("chatCard"))
                ?.takeIf { result.opt("deliveryStatus") == "delivered" }
            "send_private_message" -> MigratedDomainStores.chat.recordedMessage(target.room, id)
                ?.let { WorkshopHtmlWorks.giftRef(it.content) }
            else -> null
        } ?: return
        if (!target.matches(ref)) return
        val card = originalCard(role, target.room, id, ref) ?: return
        execution.put("workshopWitness", JSONObject().put("taskId", selected.id)
            .put("targetRevision", target.revision).put("dueAt", selected.dueAt?.toString().orEmpty())
            .put("recipient", target.room).put("id", ref.id).put("version", ref.version)
            .put("card", id).put("cardRevision", card.revision))
    }

    /** Older result-mode duties have no declared work identity. Offer only an
     * actual current sent card, never a draft, publication alone, or a receipt
     * already attributed to another typed promise. The role judges relevance. */
    fun unboundOutcomeCard(task: CommitmentTask, event: SharedTimelineEvent,
        wrapper: JSONObject, result: JSONObject): SharedTimelineEvent? {
        if (task.workshopTarget != null || wrapper.has("workshopWitness") ||
            wrapper.optString("tool") != "self_workshop" ||
            wrapper.optString("characterId") != task.characterId ||
            wrapper.optString("requestId") != event.taskId ||
            event.revision != 1L || event.taskId.isBlank() ||
            event.id != "tool-${task.characterId}-${event.taskId}") return null
        val ref = WorkshopHtmlWorks.giftRef(result.optString("chatCard")) ?: return null
        val id = singleId(result) ?: return null
        return originalCard(task.characterId, result.optString("conversationId"), id, ref, event)
    }

    /** Called only after the ordinary tool success, delivery and time gates. */
    fun permitted(task: CommitmentTask, event: SharedTimelineEvent, wrapper: JSONObject, result: JSONObject): Boolean {
        val target = task.workshopTarget ?: return true
        if (!target.declared) return wrapper.opt("tool") != "self_workshop" &&
            !wrapper.has("workshopWitness") && !wrapper.optBoolean("workshopCardAttempt")
        if (!target.bound || wrapper.opt("tool") !in setOf("self_workshop", "send_private_message") ||
            event.revision != 1L || wrapper.opt("characterId") != task.characterId ||
            wrapper.opt("requestId") != event.taskId || event.id != "tool-${task.characterId}-${event.taskId}") return false
        val current = current(task.characterId, task.id) ?: return false
        if (current.workshopTarget != target || current.dueAt != task.dueAt) return false
        val witness = wrapper.optJSONObject("workshopWitness") ?: return false
        val id = singleId(result) ?: return false
        if (witness.opt("taskId") != task.id || witness.opt("targetRevision") != target.revision ||
            witness.opt("dueAt") != task.dueAt?.toString().orEmpty() ||
            result.opt("conversationId") != target.room || witness.opt("recipient") != target.room ||
            witness.opt("card") != id) return false
        val ref = WorkshopHtmlWorks.GiftRef(witness.optString("id"), witness.optInt("version"))
        if (!target.matches(ref) || (wrapper.opt("tool") == "self_workshop" &&
                WorkshopHtmlWorks.giftRef(result.optString("chatCard")) != ref)) return false
        val live = originalCard(task.characterId, target.room, id, ref, event) ?: return false
        return witness.optLong("cardRevision") == live.revision
    }
}
