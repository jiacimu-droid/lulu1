package com.jiacimu.lulu.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class KeyedWorkMutexTest {
    @Test fun oomAndThrowableReleaseLeaseForQueuedForeground() = runBlocking {
        val mutex = KeyedWorkMutex()
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            val result = runCatching {
                mutex.withLock("full-actor-generation") {
                    entered.complete(Unit)
                    release.await()
                    throw OutOfMemoryError("synthetic regression")
                }
            }
            assertTrue(result.exceptionOrNull() is OutOfMemoryError)
        }
        entered.await()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock("full-actor-generation", true) { "foreground" }
        }
        assertFalse(next.isCompleted)
        release.complete(Unit)
        withTimeout(1_000) { active.join(); assertEquals("foreground", next.await()) }
        assertTrue(runCatching {
            mutex.withLock("full-actor-generation") { throw AssertionError("synthetic error") }
        }.exceptionOrNull() is AssertionError)
        assertEquals(1, withTimeout(1_000) { mutex.withLock("full-actor-generation") { 1 } })
    }

    @Test fun slowPersonCannotBlockAnotherPersonAndSameOwnerRemainsSerial() = runBlocking {
        val locks = KeyedWorkMutex()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { entered.complete(Unit); release.await() }
        }
        entered.await()
        var sameOwnerEntered = false
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { sameOwnerEntered = true }
        }
        assertFalse(sameOwnerEntered)
        assertEquals("b-result", withTimeout(1_000) {
            async { locks.withLock("b") { "b-result" } }.await()
        })
        // Cancelling a waiter must not retire the still-held owner's lock.
        waiter.cancel(); waiter.join()
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { sameOwnerEntered = true }
        }
        assertFalse(sameOwnerEntered)
        release.complete(Unit)
        first.join(); next.join()
        assertTrue(sameOwnerEntered)
        assertEquals(3, locks.withLock("a") { 3 })
    }

    @Test fun dueChatOvertakesQueuedBackgroundButNotAcceptedAction() = runBlocking {
        val locks = KeyedWorkMutex()
        val trace = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") {
                trace += "active"
                release.await()
                trace += "receipt"
            }
        }
        val background = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { trace += "background" }
        }
        val chat = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a", priority = true) { trace += "chat" }
        }
        val nextChat = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a", priority = true) { trace += "next chat" }
        }
        assertEquals(listOf("active"), trace)
        release.complete(Unit)
        withTimeout(1_000) {
            active.join(); background.join(); chat.join(); nextChat.join()
        }
        assertEquals(listOf("active", "receipt", "chat", "next chat", "background"), trace)
    }

    @Test fun ordinaryPulsesCoalesceWithoutDroppingExactEventsOrOverlappingPerception() = runBlocking {
        val locks = KeyedWorkMutex()
        val trace = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") {
                trace += "active"
                release.await()
                trace += "active-complete"
            }
        }
        val pulse = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a", false, "pulse", { trace += "unexpected" }) { trace += "pulse" }
        }
        repeat(20) {
            assertEquals(0, locks.withLock("a", false, "pulse", { 0 }) {
                fail("duplicate pulse entered")
                1
            })
        }
        val exact = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { trace += "exact-event" }
        }
        val chat = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a", true) { trace += "chat" }
        }
        assertEquals(listOf("active"), trace)
        release.complete(Unit)
        withTimeout(1_000) { active.join(); pulse.join(); exact.join(); chat.join() }
        assertEquals(listOf("active", "active-complete", "chat", "pulse", "exact-event"), trace)
    }

    @Test fun aSlowRoleDoesNotBlockAnIndependentRoleInTheSameSweep() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondFinished = CompletableDeferred<Unit>()
        val sweep = async {
            runRolePerceptionSweep(listOf("a", "b", "b"), parallelism = 2) { role ->
                if (role == "a") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                } else secondFinished.complete(Unit)
                1
            }
        }
        try {
            withTimeout(1_000) { firstStarted.await(); secondFinished.await() }
            assertFalse(sweep.isCompleted)
        } finally {
            releaseFirst.complete(Unit)
        }
        assertEquals(2, withTimeout(1_000) { sweep.await() })
    }

    @Test fun cancelledPriorityWaiterDoesNotStrandQueuedWork() = runBlocking {
        val locks = KeyedWorkMutex()
        val release = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { release.await() }
        }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a", priority = true) { fail("cancelled turn entered") }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("a") { "finished" }
        }
        cancelled.cancel(); cancelled.join()
        release.complete(Unit)
        withTimeout(1_000) {
            active.join()
            assertEquals("finished", next.await())
        }
    }

}
