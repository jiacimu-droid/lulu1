package com.jiacimu.lulu

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/** Deliberately anchored at utterance start; a casual mention does not activate the assistant. */
internal object VoiceWakePolicy {
    fun normalize(value: String): String = value.filter { it.isLetterOrDigit() }.lowercase()

    fun matches(phrase: String, transcript: String): Boolean {
        val key = normalize(phrase)
        val spoken = normalize(transcript)
        return key.length in 2..16 && spoken.startsWith(key)
    }

    // One token per actual group call, not per participant. Identity advances
    // even across a quick dial/cancel that a StateFlow collector may conflate.
    class Window internal constructor(val busy: Boolean)
    private val groups = mutableSetOf<Any>()
    private val windows = MutableStateFlow(Window(false))
    val window: Window get() = windows.value

    @Synchronized fun claimGroup(owner: Any) {
        if (groups.add(owner)) windows.value = Window(true)
    }

    @Synchronized fun releaseGroup(owner: Any) {
        if (groups.remove(owner)) windows.value = Window(groups.isNotEmpty())
    }

    fun isCallBusy(phase: CallPhase): Boolean =
        window.busy || phase == CallPhase.Dialing || phase == CallPhase.Connected || phase == CallPhase.Ready

    fun canListen(phase: CallPhase, session: Window): Boolean =
        !session.busy && session === window && (phase == CallPhase.Ended || phase == CallPhase.Idle)

    /** All service transitions run on Main. A newer call cancels the old cooldown.
     * The service also checks live phase, grants and model availability in arm(). */
    suspend fun observeCalls(
        phases: Flow<CallPhase>, pause: () -> Unit, resume: () -> Unit,
        cooldown: suspend () -> Unit = { delay(800) },
    ) {
        var last: Window? = null
        combine(phases, windows) { phase, session -> phase to session }.collectLatest { (phase, session) ->
            val previous = last
            last = session
            val available = canListen(phase, session)
            if (!available || (previous != null && previous !== session)) pause()
            if (available) {
                if (previous != null) cooldown()
                if (canListen(phase, session)) resume()
            }
        }
    }

    fun validAge(created: Long, now: Long): Boolean = now >= created && now - created <= 60_000L
}

/** One per group-call screen, including an empty room. Clean up on both
 * hang-up and disposal; neither callback can release another call's claim. */
internal class GroupVoiceWakeClaim {
    private val owner = Any()
    fun acquire() = VoiceWakePolicy.claimGroup(owner)
    fun releaseAfterCapture(stop: () -> Unit = {}) {
        try { stop() } finally { VoiceWakePolicy.releaseGroup(owner) }
    }
}
