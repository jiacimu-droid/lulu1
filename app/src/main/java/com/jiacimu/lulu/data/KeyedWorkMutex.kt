package com.jiacimu.lulu.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One owner per key. Only queued work is prioritized; accepted actions are
 * never cancelled or overlapped by this lock. Other keys remain independent.
 */
internal class KeyedWorkMutex {
    private class Waiter(val priority: Boolean, val coalesceKey: String?) {
        val ready = CompletableDeferred<Unit>()
    }
    private class Entry {
        var owner: Waiter? = null
        val queue = mutableListOf<Waiter>()
    }
    private val entries = mutableMapOf<String, Entry>()

    // Retain the existing call contract for tool execution and other owners.
    suspend fun <T> withLock(key: String, block: suspend () -> T): T =
        withLock(key, priority = false, block = block)

    suspend fun <T> withLock(key: String, priority: Boolean, block: suspend () -> T): T =
        withLock(key, priority, coalesceKey = null, onCoalesced = { error("unexpected coalescing") }, block = block)

    /**
     * Only interchangeable, unstarted pulse tickets may coalesce. An active
     * perception always has an owner; explicit user events, obligations and
     * receipt-specific wakes use null and keep their individual tickets.
     */
    suspend fun <T> withLock(
        key: String, priority: Boolean, coalesceKey: String?,
        onCoalesced: () -> T, block: suspend () -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val waiter = Waiter(priority, coalesceKey)
        val entry = synchronized(entries) {
            val e = entries.getOrPut(key) { Entry() }
            if (coalesceKey != null && e.queue.any { it.coalesceKey == coalesceKey }) {
                null
            } else {
                if (e.owner == null) {
                    e.owner = waiter
                } else {
                    val index = if (priority) e.queue.indexOfFirst { !it.priority } else -1
                    if (index < 0) e.queue.add(waiter) else e.queue.add(index, waiter)
                }
                e
            }
        } ?: return onCoalesced()
        // Complete outside the monitor; an undispatched continuation may run
        // arbitrary caller code immediately. Ownership is assigned atomically.
        val owns = synchronized(entries) { entry.owner === waiter }
        if (owns) waiter.ready.complete(Unit)
        try {
            waiter.ready.await()
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            val next = synchronized(entries) {
                if (entry.owner === waiter) {
                    val successor = if (entry.queue.isEmpty()) null else entry.queue.removeAt(0)
                    entry.owner = successor
                    if (successor == null) entries.remove(key)
                    successor
                } else {
                    // Cancelled while queued: do not release someone else's lease.
                    entry.queue.remove(waiter)
                    null
                }
            }
            next?.ready?.complete(Unit)
        }
    }
}
