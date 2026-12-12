package com.jiacimu.lulu.data

import com.jiacimu.lulu.data.CareLessonShadow.Care
import com.jiacimu.lulu.data.CareLessonShadow.Ref
import com.jiacimu.lulu.data.CareLessonShadow.Scope
import com.jiacimu.lulu.data.CareLessonShadow.Witness
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * One private, explicitly requested diagnostic window, never a new event store.
 * Slot numbers are just O(1) locators in existing immutable lists. Every identity,
 * role, source, version and scene is verified again; a moved slot fails closed.
 * Subject/situation bindings must come from the caller's structured evidence, NOT
 * from generated prose, inferred location, a room name or a similar conversation.
 */
internal object CrossSceneTurnShadow {
    data class Pin(val ref: Ref, val messageSlot: Int?, val context: Scope? = null)
    data class Request(
        val roleId: String, val audienceRoleId: String, val roomId: String, val roomSlot: Int,
        val current: Pin, val related: List<Pin>, val unavailable: Set<String>,
        val care: Care? = null, val taskSlots: List<Int> = emptyList(),
    )
    enum class Output { CHAT_SENT, CALL_PLAYED }
    data class Delivery(val decisionId: String, val kind: Output, val message: Ref, val repliedBy: Ref?)
    data class Review(
        val turn: PersonTurnShadow.Frame,
        val direct: List<Delivery>, // Not a claim that the recipient heard, agreed or benefited.
        val terminalAudioFailure: Boolean, // False means no failure witnessed here, NOT success.
        val lesson: CareLessonShadow.View?, // Null means missing context, not a negative preference.
    )

    // Only the registration crosses the app's existing IO / call dispatchers. No queues,
    // polling, global result, observer code under a store lock, or work when not attached.
    private val attached = AtomicReference<Window?>(null)
    private class Window(val request: Request) {
        val ids = request.related.mapTo(hashSetOf()) { it.ref.id }
        val audioFailure = java.util.concurrent.atomic.AtomicBoolean(false)
        val selection = AtomicReference<Selection?>(null)
        @Volatile var ambiguous = false
    }

    /** Tap the already validated Decision working set ONCE. No second ledger traversal. */
    internal class Selection(private val ids: Set<String>, val generation: Long) {
        private val timeline = SharedExperienceTimeline.revisions.value
        private val selected = mutableListOf<JSONObject>()
        @Volatile private var complete = false
        fun accept(item: JSONObject) {
            if (selected.size <= ids.size && item.optString("sourceEvidenceId") in ids) selected += item
        }
        fun finish() { complete = true }
        fun rows(): List<JSONObject>? =
            if (complete && selected.size <= ids.size && generation == CharacterLearningLedger.revisions.value &&
                timeline == SharedExperienceTimeline.revisions.value)
                selected else null
    }

    fun selection(role: String, revision: Long): Selection? {
        val window = attached.get() ?: return null
        if (window.request.roleId != role || window.request.care == null) return null
        val selected = Selection(window.ids, revision)
        if (window.selection.compareAndSet(null, selected)) return selected
        window.ambiguous = true // Overlapping reads: never choose one by timing.
        return null
    }

    /** The audio queue doesn't persist failures. Only its same-generation, drained
     * terminal failure is evidence. No success is inferred from a missing callback. */
    fun watchAudio(role: String, room: String, call: String, generation: Long, inputs: List<String>): (() -> Unit)? {
        val window = attached.get() ?: return null
        val query = window.request
        if (role != query.roleId || room != query.roomId || call.isBlank() ||
            inputs.singleOrNull() != query.current.ref.id || query.current.ref != Ref("voice-$call-user-$generation", 1L))
            return null
        val signal = window.audioFailure
        return { signal.set(true) } // Retain neither the caller nor any private records on the audio queue.
    }

    /**
     * Caller surrounds the real turn or a replay of its existing Decision read.
     * Never dispatches, repeats or swallows the supplied operation. The observer
     * cannot change the Decision cues or become a second source of truth.
     */
    suspend fun <T> inspect(input: Request, operation: suspend () -> T): Pair<T, Review?> {
        if (input.roleId.isBlank() || input.roleId != input.audienceRoleId || input.roomId.isBlank() ||
            input.current.messageSlot == null || input.related.size > 32 || input.taskSlots.size > 12)
            return operation() to null
        val query = input.copy(related = input.related.toList(), unavailable = input.unavailable.toSet(),
            taskSlots = input.taskSlots.distinct())
        val pins = query.related + query.current
        if (pins.map { it.ref.id }.distinct().size != pins.size ||
            pins.any { it.ref.revision < 1L || it.ref.id.isBlank() || it.ref.id != it.ref.id.trim() ||
                it.context?.roleId?.let { id -> id != query.roleId } == true } ||
            query.current.ref.id in query.unavailable) return operation() to null
        val window = Window(query)
        if (!attached.compareAndSet(null, window)) return operation() to null
        val value = try { operation() } finally { attached.compareAndSet(window, null) }
        val review = try {
            project(window, pins)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null // A broken legacy observation must never turn the real action into a failure.
        }
        return value to review
    }

    private fun project(window: Window, pins: List<Pin>): Review? {
        val query = window.request
        val role = query.roleId
        val timeline = SharedExperienceTimeline.revisions.value
        val mindVersion = CharacterInnerLifeStore.revisionFor(role)
        val ledger = CharacterLearningLedger.revisions.value
        val tasks = CommitmentTaskStore.tasks.value
        val chat = MigratedDomainStores.chat
        val rooms = chat.conversations.value
        val room = rooms.getOrNull(query.roomSlot)?.takeIf {
            it.id == query.roomId && it.characterId == role && it.groupChat == null
        } ?: return null
        val messages = chat.recordedMessages(room.id)
        val mind = CharacterInnerLifeStore.committedForShadow(role) ?: return null
        fun read(ids: Collection<String>): List<SharedTimelineEvent> {
            val wanted = ids.filter { it !in query.unavailable && !it.endsWith(":group:$role") }
            if (wanted.isEmpty()) return emptyList()
            return SharedExperienceTimeline.withoutRecalledGroupSpeech(
                SharedExperienceTimeline.eventsByIds(role, wanted)
            ).filter { it.characterId == role && it.revision > 0 && it.id in wanted }
        }
        val byId = pins.associateBy { it.ref.id }
        val facts = read(byId.keys).filter { event ->
            val pin = byId[event.id] ?: return@filter false
            if (event.revision != pin.ref.revision) return@filter false
            val slot = pin.messageSlot
            if (slot == null) return@filter event.source == "tool-router" &&
                event.evidenceKind == EventEvidenceKind.ToolResult && event.revision == 1L
            val saved = messages.getOrNull(slot) ?: return@filter false
            event.channel in setOf("私聊", "电话") &&
                CareLessonShadow.authentic(role, event, room, saved, saved.sender)
        }.associateBy { it.id }
        val here = facts[query.current.ref.id]?.takeIf {
            it.evidenceKind == EventEvidenceKind.UserStatement
        } ?: return null

        // Only the already resident mind and requested task slots. Never page through
        // autobiographical archives to turn an absent decision into an explanation.
        fun hot(name: String): List<JSONObject> {
            val rows = mind.optJSONArray(name) ?: return emptyList()
            return (maxOf(0, rows.length() - 64) until rows.length()).mapNotNull(rows::optJSONObject)
        }
        val choices = hot("decisions").filter { it.optString("causalEvidenceId") == here.id }
        val turn = PersonTurnShadow.replay(here, mindVersion, choices, hot("thoughts"),
            query.taskSlots.mapNotNull(tasks::getOrNull)) { ids ->
            // Check BOTH successful and rejected receipt IDs to avoid cherry-picking.
            // Unpinned outputs, revisions, and messages from other rooms cannot count as sent.
            val keys = ids.distinct()
            if (keys.size > 120) return@replay emptyMap()
            val receipts = read(keys.filter {
                it.startsWith("tool-$role-") || it.startsWith("tool-rejected-$role-")
            }).filter { it.source == "tool-router" && it.evidenceKind == EventEvidenceKind.ToolResult }
            facts.filterKeys { it in keys } + receipts.associateBy { it.id }
        }
        val direct = choices.mapNotNull { decision ->
            val id = decision.optString("id")
            val plan = turn.turns.singleOrNull { it.id == id } ?: return@mapNotNull null
            if (!id.startsWith("conversation-choice-") || here.revision != 1L ||
                plan.choice != PersonTurnShadow.Choice.ACTION || plan.summary != PersonTurnShadow.Summary.POSITIVE ||
                plan.effects.isNotEmpty()) return@mapNotNull null
            val sent = facts[decision.optString("signature")] ?: return@mapNotNull null
            if (sent.revision != 1L || sent.evidenceKind != EventEvidenceKind.CharacterStatement ||
                sent.occurredAt < here.occurredAt ||
                sent.occurredAt > Instant.parse(decision.getString("at"))) return@mapNotNull null
            val kind = when (decision.optString("selected")) {
                "phone_reply" -> if (sent.channel == "电话" && sent.id.startsWith("voice-"))
                    Output.CALL_PLAYED else return@mapNotNull null
                "message" -> if (sent.channel == "私聊") Output.CHAT_SENT else return@mapNotNull null
                else -> return@mapNotNull null
            }
            // A later human utterance alone is NOT acknowledgement. Require an actual reply link.
            val answer = facts.values.singleOrNull { event ->
                event.evidenceKind == EventEvidenceKind.UserStatement && event.revision == 1L &&
                    event.occurredAt > sent.occurredAt &&
                    byId[event.id]?.messageSlot?.let { messages.getOrNull(it) }?.replyToMessageId == sent.id
            }
            Delivery(id, kind, Ref(sent.id, sent.revision), answer?.let { Ref(it.id, it.revision) })
        }.groupBy { it.message }.values.mapNotNull { it.singleOrNull() }

        val lesson = query.care?.let { care ->
            val context = query.current.context?.takeIf { it == care.scope } ?: return@let null
            if (window.ambiguous) return@let null
            val active = window.selection.get()?.rows() ?: return@let null
            val concern = CharacterOpenConcernRuntime.active(mind.optJSONArray("openConcerns"), here.occurredAt)
                .singleOrNull { it.optString("id") == care.threadId } ?: return@let null
            val visible = facts.values.mapNotNull { event ->
                val pin = byId.getValue(event.id)
                if (pin.context != context) return@mapNotNull null
                Witness(context, event, room, pin.messageSlot?.let { messages.getOrNull(it) })
            }
            CareLessonShadow.project(context, query.audienceRoleId, query.current.ref, care, concern,
                active, visible, query.unavailable)
        }
        // No retry and no cross-store monitor. Throw away a torn snapshot.
        if (rooms !== chat.conversations.value || messages !== chat.recordedMessages(room.id) ||
            tasks !== CommitmentTaskStore.tasks.value || ledger != CharacterLearningLedger.revisions.value ||
            mindVersion != CharacterInnerLifeStore.revisionFor(role) || timeline != SharedExperienceTimeline.revisions.value)
            return null
        return Review(turn, direct, here.channel == "电话" && window.audioFailure.get(), lesson)
    }
}
