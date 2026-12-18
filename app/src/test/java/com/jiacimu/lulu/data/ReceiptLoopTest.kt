package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.*

class ReceiptLoopTest {
    private fun simulate(start: Long?, stop: Int = 99, next: (Long) -> Long?): List<Long> {
        val seen = mutableListOf<Long>()
        val run: suspend () -> Unit = {
            runReceiptLoop(start, { "receipt" to it }, { seen.size < stop }) { value, step ->
                seen.add(value)
                assertEquals(seen.size, step)
                next(value)
            }
        }
        val finished = startLoop(run)
        assertTrue(finished())
        return seen
    }

    private fun startLoop(block: suspend () -> Unit): () -> Boolean {
        var done = false
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result ->
            result.getOrThrow()
            done = true
        })
        return { done }
    }

    @Test fun followsNewRevisionsUntilNoResult() {
        assertEquals(listOf(1L, 2L, 3L), simulate(1) { if (it < 3) it + 1 else null })
        assertEquals(emptyList<Long>(), simulate(null) { error("no input") })
    }

    @Test fun refusesReplayAndYieldsToNewInput() {
        assertEquals(listOf(1L, 2L), simulate(1) { if (it == 1L) 2L else 1L })
        assertEquals(listOf(1L), simulate(1, stop = 1) { it + 1 })
        assertEquals(emptyList<Long>(), simulate(1, stop = 0) { error("interrupted") })
    }

    @Test fun differentReceiptsMayShareARevisionButOnlyTheExactPairIsConsumedOnce() {
        val first = "search" to 1L
        val second = "open" to 1L
        val corrected = "search" to 2L
        val seen = mutableListOf<Pair<String, Long>>()
        val finished = startLoop {
            runReceiptLoop(first, { it }, { true }) { receipt, step ->
                seen += receipt
                when (step) {
                    1 -> second
                    2 -> corrected
                    3 -> first
                    else -> error("replayed an earlier result")
                }
            }
        }
        assertTrue(finished())
        assertEquals(listOf(first, second, corrected), seen)
    }

    @Test fun newMessageDuringSuspensionStopsBeforeProcessingTheNextReceipt() {
        var inputVersion = 1L
        val initialVersion = inputVersion
        val seen = mutableListOf<Long>()
        lateinit var pending: Continuation<Long?>
        val finished = startLoop {
            runReceiptLoop(1L, { "receipt" to it }, { inputVersion == initialVersion }) { value, _ ->
                seen += value
                suspendCoroutine { pending = it }
            }
        }
        assertFalse(finished())
        assertEquals(listOf(1L), seen)
        inputVersion++
        pending.resume(2L)
        assertTrue(finished())
        assertEquals(listOf(1L), seen)
    }
}
