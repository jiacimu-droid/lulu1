package com.jiacimu.lulu

/** Conservative client deadline, once per session; retries and ack cannot renew it. */
internal class ViduCallBudget {
    @Volatile var deadline: Long = 0L
        private set
    @Synchronized fun start(now: Long) {
        if (deadline == 0L) deadline = now + 60_000L
    }
    fun remainingSeconds(now: Long): Int {
        val end = deadline
        if (end == 0L) return 60
        return ((end - now + 999L) / 1000L).coerceIn(0L, 60L).toInt()
    }
}
