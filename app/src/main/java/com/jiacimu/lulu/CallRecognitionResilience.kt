package com.jiacimu.lulu

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Confined to the call's main dispatcher. A press can outlive its button,
 * overlap the next press during release grace, or lose to an explicit choice. */
internal class CallMicrophoneGesture(
    private val state: StateFlow<LuluVoiceCallState>,
    private val applyMuted: (Boolean) -> Unit,
) {
    private class Press(val callId: String)
    private var latest: Press? = null
    private var temporary: Press? = null

    fun invalidate() {
        latest = null
        temporary = null
    }

    fun setMuted(muted: Boolean) {
        // Even an explicit "on" during temporary capture takes ownership.
        invalidate()
        applyMuted(muted)
    }

    suspend fun press(callId: String, awaitRelease: suspend () -> Boolean) {
        fun live() = state.value.let { it.connected && it.callExperienceId == callId }
        if (callId.isBlank() || !live()) return
        val press = Press(callId)
        val wasMuted = state.value.microphoneMuted
        latest = press
        try {
            val tap = withTimeoutOrNull(350L) { awaitRelease() }
            currentCoroutineContext().ensureActive()
            if (latest !== press || !live()) return
            if (tap != null) {
                // A previous tail may have closed since down. A tap on an open
                // mic must not accidentally reopen it.
                if (tap) setMuted(!wasMuted)
                return
            }
            if (state.value.microphoneMuted || temporary?.callId == callId) {
                temporary = press
                if (state.value.microphoneMuted) applyMuted(false)
            }
            if (awaitRelease() && temporary === press) delay(450L)
        } finally {
            if (latest === press) latest = null
            if (temporary === press) {
                temporary = null
                // Non-suspending: detach/cancel still shuts down actual capture.
                if (live()) applyMuted(true)
            }
        }
    }
}

/** A retired socket may finish draining after the shared input belongs to its replacement. */
internal class RealtimeCaptureOwner<T : Any>(private val stopCapture: () -> Unit) {
    private var current: T? = null

    @Synchronized
    fun claim(owner: T) {
        if (current === owner) return
        if (current != null) stopCapture()
        current = owner
    }

    @Synchronized
    fun whileOwned(owner: T, action: () -> Unit) {
        if (current === owner) action()
    }

    @Synchronized
    fun release(owner: T): Boolean {
        if (current !== owner) return false
        current = null
        stopCapture()
        return true
    }
}

/** Back off only repeated network failures, not a healthy utterance's normal mic restart. */
internal class SystemSpeechNetworkRetry {
    private var failures = 0
    private var retryAt = 0L

    fun networkError(now: Long) {
        // Android may report readiness before the remote recognition request fails.
        // The first network failure keeps the caller's existing reopen interval.
        if (failures >= 1) {
            val backoff = (840L shl (failures - 1).coerceAtMost(5)).coerceAtMost(15_000L)
            retryAt = now + backoff
        }
        failures = (failures + 1).coerceAtMost(7)
    }

    fun scheduledDelay(baseMillis: Long, now: Long): Long = maxOf(baseMillis, retryAt - now)

    fun reset() {
        failures = 0
        retryAt = 0L
    }
}
