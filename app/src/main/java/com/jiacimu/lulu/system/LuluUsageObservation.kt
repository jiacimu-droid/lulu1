package com.jiacimu.lulu.system

import kotlin.math.abs

/** Actual samples are distinct from the less frequent durable checkpoint. */
internal data class LuluUsageObservation(
    val sessionId: String,
    val app: String,
    val at: Clock,
    val accumulatedMillis: Long,
    val neutralSince: Clock? = null,
) {
    data class Clock(val wall: Long, val elapsed: Long)

    private fun age(from: Clock, to: Clock, cap: Long) =
        to.wall - from.wall in 0L..cap && to.elapsed - from.elapsed in 0L..cap

    fun pause(now: Clock): LuluUsageObservation? {
        val neutral = neutralSince
        if (!age(neutral ?: at, now, NEUTRAL_GRACE_MS)) return null
        return if (neutral != null) this else copy(neutralSince = now)
    }

    fun continueInApp(now: Clock): LuluUsageObservation? {
        if (neutralSince != null) {
            if (!age(neutralSince, now, NEUTRAL_GRACE_MS)) return null
            // Time in the launcher, Lulu, or an excluded app is not usage.
            return copy(at = now, neutralSince = null)
        }
        val activeWindow = age(at, now, CONTINUOUS_GRACE_MS) &&
            abs((now.wall - at.wall) - (now.elapsed - at.elapsed)) <= 15_000L
        if (!activeWindow && !age(at, now, NEUTRAL_GRACE_MS)) return null
        val delta = if (activeWindow) now.wall - at.wall else 0L
        return copy(at = now, accumulatedMillis = accumulatedMillis + delta)
    }

    fun checkpointDue(persisted: Clock, newlyReachedStage: Boolean): Boolean =
        newlyReachedStage || at.wall - persisted.wall !in 0L until CHECKPOINT_GAP_MS ||
            at.elapsed - persisted.elapsed !in 0L until CHECKPOINT_GAP_MS

    companion object {
        private const val NEUTRAL_GRACE_MS = 90_000L
        private const val CONTINUOUS_GRACE_MS = 120_000L
        private const val CHECKPOINT_GAP_MS = 30_000L
    }
}
