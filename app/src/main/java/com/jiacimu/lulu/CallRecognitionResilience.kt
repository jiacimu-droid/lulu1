package com.jiacimu.lulu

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
