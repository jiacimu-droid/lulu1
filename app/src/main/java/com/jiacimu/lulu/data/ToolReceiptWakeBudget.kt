package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences

/** One persisted immediate-wake window per role, shared by the tool callback,
 * the current conversation and WorkManager. Booking never acknowledges input. */
internal object ToolReceiptWakeBudget {
    private const val WINDOW_MILLIS = 5 * 60_000L
    private const val LIMIT = 3

    private fun store(context: Context) = context.applicationContext.getSharedPreferences(
        "lulu_search_result_reperception_v1", Context.MODE_PRIVATE)

    private fun SharedPreferences.activeWindow(role: String, now: Long): Long? =
        getLong("window:$role", 0L).takeIf { it > 0 && now >= it && now - it < WINDOW_MILLIS }

    private fun SharedPreferences.receipts(role: String) =
        getStringSet("receipts:$role", emptySet()).orEmpty()

    private val SharedTimelineEvent.key get() = "$id:$revision"

    @Synchronized fun isBooked(context: Context, receipt: SharedTimelineEvent): Boolean {
        val prefs = store(context)
        val role = receipt.characterId
        return prefs.activeWindow(role, System.currentTimeMillis()) != null &&
            receipt.key in prefs.receipts(role)
    }

    /** Return the earliest permitted time, or null on a failed durable write.
     * Repeated callbacks and a worker for the same revision share one slot. */
    @Synchronized fun reserve(context: Context, receipt: SharedTimelineEvent, now: Long): Long? {
        val prefs = store(context)
        val role = receipt.characterId
        val from = prefs.activeWindow(role, now)
        val booked = if (from != null) prefs.receipts(role) else emptySet()
        if (receipt.key in booked) return now
        val count = if (from != null) prefs.getInt("count:$role", 0) else 0
        if (from != null && count >= LIMIT) return from + WINDOW_MILLIS
        if (!prefs.edit().putLong("window:$role", from ?: now)
                .putInt("count:$role", count + 1)
                .putStringSet("receipts:$role", booked + receipt.key).commit()) return null
        return now
    }
}
