package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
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
        var done = false
        run.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) {
                result.getOrThrow()
                done = true
            }
        })
        check(done)
        return seen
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
}
