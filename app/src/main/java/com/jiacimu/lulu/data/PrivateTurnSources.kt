package com.jiacimu.lulu.data

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A read-only lease for the private bubbles actually shown to ONE actor turn.
 * The batch version tracks new input, not edits of an existing ID. Keep the
 * original chat rows + timeline revisions across tool hops; never accept IDs
 * or a lease supplied by the model. No new durable state or scheduling.
 */
internal class PrivateTurnSources(
    private val role: String,
    inputs: Collection<LuluChatMessage>,
    private val store: LuluChatStore = MigratedDomainStores.chat,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PrivateTurnSources> {
        fun collectShown(
            history: List<LuluChatMessage>, ids: Set<String>, into: MutableList<LuluChatMessage>, includeQuotes: Boolean,
        ) {
            if (ids.isEmpty()) return
            val remaining = ids.toMutableSet()
            val recalled by lazy(LazyThreadSafetyMode.NONE) { com.jiacimu.lulu.recalledMessageIds(history) }
            for (row in history.asReversed()) {
                if (!remaining.remove(row.id)) continue
                into += row
                if (includeQuotes && row.id in ids && !row.replyToMessageId.isNullOrBlank() &&
                    ConversationHistoryWindow.quoteNote(row, history, recalled).isNotBlank()) {
                    remaining += requireNotNull(row.replyToMessageId)
                }
                if (remaining.isEmpty()) break
            }
        }
    }

    private val originals = inputs.distinctBy { it.id }
    private val atCapture = SharedExperienceTimeline.revisions.value
    private val events = SharedExperienceTimeline.eventsByIds(role, originals.map { it.id })
    private val indexed = events.associateBy { it.id }
    private val rooms = originals.groupBy { it.conversationId }
    private val validAudience = originals.none { row ->
        // Older imported rows may not yet have a timeline session. The live
        // chat room still establishes ownership; never use them as new proof.
        indexed[row.id]?.let { event ->
            event.revision < 1L || (event.sessionId.isNotBlank() && event.sessionId != row.conversationId)
        } == true
    }

    // Identical immutable chat lists + unchanged timeline permit repeated
    // checks during planning/pacing without rescanning history or querying SQL.
    private class Checked(val version: Long, val histories: Map<String, List<LuluChatMessage>>)
    @Volatile private var checked = Checked(atCapture, emptyMap())

    /** Only a real owner row included in this turn may authorize an addressed delivery. */
    fun ownsOwnerEvidence(event: SharedTimelineEvent): Boolean =
        event.characterId == role && indexed[event.id] == event &&
            originals.any { row ->
                row.id == event.id && row.conversationId == event.sessionId &&
                    row.sender == LuluChatMessage.Sender.User && row.status == LuluChatMessage.Status.Sent
            }

    fun isCurrent(): Boolean {
        if (rooms.isEmpty()) return true
        if (!validAudience) return false
        val version = SharedExperienceTimeline.revisions.value
        val last = checked
        val conversations = store.conversations.value
        val histories = rooms.keys.associateWith { room -> store.messages(room).value }
        for ((room, expected) in rooms) {
            if (conversations.none { it.id == room && it.groupChat == null && it.characterId == role }) return false
            val history = histories.getValue(room)
            if (last.histories[room] === history) continue
            val pending = expected.associateByTo(mutableMapOf()) { it.id }
            for (row in history.asReversed()) {
                val original = pending.remove(row.id) ?: continue
                // Favouriting is not an edit. Legacy rows awaiting backfill
                // have no revision yet: don't bless a replaced row as original.
                if (row !== original && (row != original.copy(favorite = row.favorite) ||
                        (row.id !in indexed && original.favorite == row.favorite))) return false
                if (pending.isEmpty()) break
            }
            if (pending.isNotEmpty()) return false
        }
        if (last.version != version && events.isNotEmpty()) {
            val live = SharedExperienceTimeline.eventsByIds(role, indexed.keys).associateBy { it.id }
            if (live != indexed) return false
        }
        checked = Checked(version, histories)
        return true
    }

    /** Learning reads the current source again. Serialize its local receipt
     * with timeline edits so an old judgement cannot acquire a newer revision. */
    fun commitLearning(commit: () -> Unit): Boolean {
        if (!isCurrent()) return false
        if (events.isEmpty()) {
            commit()
            return true
        }
        return SharedExperienceTimeline.commitIfEvidenceUnchanged(role, events, commit)
    }
}
