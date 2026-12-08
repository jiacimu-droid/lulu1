package com.jiacimu.lulu

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Live2DFrameVisibilityTest {
    @Test
    fun hiddenStageCancelsPollingAndResumesInANewFrameEpoch() = runBlocking {
        withTimeout(5_000) {
            val visibility = Live2DFrameVisibility(initiallyVisible = false)
            val started = Channel<Long>(Channel.UNLIMITED)
            val stopped = Channel<Long>(Channel.UNLIMITED)
            val runner = launch {
                visibility.whileVisible { epoch ->
                    started.trySend(epoch)
                    try { awaitCancellation() } finally { stopped.trySend(epoch) }
                }
            }
            yield()
            assertNull(visibility.currentEpoch())
            assertTrue(started.tryReceive().isFailure)
            assertTrue(visibility.setVisible(true))
            val first = started.receive()
            assertEquals(first, visibility.currentEpoch())
            assertFalse(visibility.setVisible(true))
            assertTrue(visibility.setVisible(false))
            assertEquals(first, stopped.receive())
            assertNull(visibility.currentEpoch())
            assertTrue(started.tryReceive().isFailure)
            assertTrue(visibility.setVisible(true))
            val second = started.receive()
            assertNotEquals(first, second)
            assertEquals(second, visibility.currentEpoch())
            runner.cancelAndJoin()
        }
    }
}
