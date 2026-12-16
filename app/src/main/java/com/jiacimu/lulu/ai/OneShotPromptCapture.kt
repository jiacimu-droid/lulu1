package com.jiacimu.lulu.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One foreground owner-chat capture for diagnostics; default off. Only a generation
 * ticket crosses the worker, never plaintext in coroutine context or UI status.
 */
internal class OneShotPromptCapture(
    private val timerScope: CoroutineScope,
    private val visible: (Target) -> Boolean,
    private val monotonicMillis: () -> Long,
    private val ttlMillis: Long = 180_000L,
    private val visibilityEpoch: () -> Long = { 0L },
) {
    data class Target(val roleId: String, val sessionId: String)
    class Ticket internal constructor(internal val serial: Long, internal val target: Target)
    class ComposerOrigin internal constructor(internal val serial: Long, internal val target: Target)
    sealed interface Status {
        data object Off : Status
        data object Armed : Status
        data object Ready : Status
        data class NotCaptured(val cause: PromptWireTextProjection.Reject) : Status
    }

    private var serial = 0L
    private var target: Target? = null
    private var armedAtOwnerVersion = 0L
    private var armedVisibilityEpoch = 0L
    private var knownOwnerMessageIds = emptySet<String>()
    private val exactComposerMessageIds = linkedSetOf<String>()
    private var deadline = 0L
    private var expire: Job? = null
    private var projecting = false
    private var material: PromptWireTextProjection.Snapshot? = null
    private val mutableStatus = MutableStateFlow<Status>(Status.Off)
    val status = mutableStatus.asStateFlow()

    @Synchronized
    fun arm(forTarget: Target, currentOwnerVersion: Long, previousOwnerMessageIds: Set<String>): Boolean {
        // The owner already tapped the private-chat menu. Visibility is required
        // only when claiming/retaining/saving the scheduled capture, not to arm.
        if (forTarget.roleId.isBlank() || forTarget.sessionId.isBlank()) return false
        val visibleEpoch = visibilityEpoch()
        clear()
        serial++
        target = forTarget
        armedAtOwnerVersion = currentOwnerVersion
        armedVisibilityEpoch = visibleEpoch
        knownOwnerMessageIds = previousOwnerMessageIds.toSet()
        mutableStatus.value = Status.Armed
        renewDeadline(serial)
        return true
    }

    @Synchronized
    fun composerOrigin(forTarget: Target): ComposerOrigin? =
        if (target == forTarget && mutableStatus.value == Status.Armed && current()) ComposerOrigin(serial, forTarget)
        else null

    @Synchronized
    fun recordComposerOwnerMessage(origin: ComposerOrigin, messageId: String) {
        if (origin.serial != serial || origin.target != target || mutableStatus.value != Status.Armed ||
            messageId.isBlank() || messageId in knownOwnerMessageIds || !current()) return
        exactComposerMessageIds.add(messageId)
        if (exactComposerMessageIds.size > 64) exactComposerMessageIds.remove(exactComposerMessageIds.first())
    }

    /** Caller separately verifies that the recent input is the owner's unread, single private chat. */
    @Synchronized
    fun ticket(
        forTarget: Target,
        actualOwnerVersion: Long,
        latestActualOwnerMessageId: String?,
        initialOwnerChat: Boolean,
    ): Ticket? {
        if (!initialOwnerChat || actualOwnerVersion <= armedAtOwnerVersion ||
            latestActualOwnerMessageId == null || latestActualOwnerMessageId !in exactComposerMessageIds ||
            forTarget != target || mutableStatus.value != Status.Armed || !current()) return null
        return Ticket(serial, forTarget)
    }

    @Synchronized
    fun isEligible(ticket: Ticket): Boolean = current() && serial == ticket.serial &&
        target == ticket.target && mutableStatus.value == Status.Armed && !projecting

    // Invoked only by a one-shot body-upload callback. Drop the snapshot promptly
    // if the user leaves while a bounded projection is being computed.
    fun onFlushed(ticket: Ticket, makeProjection: () -> PromptWireTextProjection.Result) {
        synchronized(this) {
            if (!isEligible(ticket)) return
            projecting = true
        }
        val ready = runCatching(makeProjection).getOrElse {
            PromptWireTextProjection.Result.Refused(PromptWireTextProjection.Reject.UNKNOWN_STRUCTURE)
        }
        synchronized(this) {
            if (!current() || serial != ticket.serial || target != ticket.target || !projecting) return
            projecting = false
            when (ready) {
                is PromptWireTextProjection.Result.Ready -> {
                    material = ready.snapshot
                    mutableStatus.value = Status.Ready
                }
                is PromptWireTextProjection.Result.Refused ->
                    mutableStatus.value = Status.NotCaptured(ready.cause)
            }
            renewDeadline(serial)
        }
    }

    /** Accessed only by the visible same-chat local preview/export; never a Flow of raw text. */
    @Synchronized
    fun localSnapshot(forTarget: Target): PromptWireTextProjection.Snapshot? =
        if (current() && forTarget == target && mutableStatus.value == Status.Ready) material else null

    @Synchronized
    fun clearFor(forTarget: Target) { if (target == forTarget) clear() }

    @Synchronized
    fun stillHolds(forTarget: Target, snapshot: PromptWireTextProjection.Snapshot): Boolean =
        current() && target == forTarget && material === snapshot

    @Synchronized
    fun onVisibilityChanged() { current() }

    @Synchronized
    fun clear() {
        expire?.cancel()
        expire = null
        target = null
        projecting = false
        knownOwnerMessageIds = emptySet()
        exactComposerMessageIds.clear()
        material = null
        deadline = 0L
        mutableStatus.value = Status.Off
    }

    private fun current(): Boolean {
        val here = target ?: return false
        if (monotonicMillis() >= deadline || visibilityEpoch() != armedVisibilityEpoch || !visible(here)) {
            clear()
            return false
        }
        return true
    }

    private fun renewDeadline(currentSerial: Long) {
        expire?.cancel()
        deadline = monotonicMillis() + ttlMillis
        val scheduledDeadline = deadline
        expire = timerScope.launch {
            delay(ttlMillis)
            synchronized(this@OneShotPromptCapture) {
                // Do not clear a newly armed target from the older expiry job.
                if (serial == currentSerial && deadline == scheduledDeadline) current()
            }
        }
    }

    class RouteLease(val ticket: Ticket) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<RouteLease>
    }
}
