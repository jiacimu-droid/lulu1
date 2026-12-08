package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class CallRecognitionResilienceTest {
    @Test fun failureClosesOnlyItsOwnCaptureAndCannotReopenIt() {
        var recording = false
        var releases = 0
        val capture = RealtimeCaptureOwner<Any> { recording = false; releases++ }
        val old = Any()
        val fresh = Any()
        capture.claim(old)
        capture.whileOwned(old) { recording = true }
        assertTrue(recording)
        assertTrue(capture.release(old)) // Explicit mute stops AudioRecord without losing the socket drain.
        capture.claim(fresh)
        capture.whileOwned(fresh) { recording = true }
        assertFalse(capture.release(old)) // Terminal callback of the retired socket.
        assertTrue(recording)
        assertEquals(1, releases)
        assertTrue(capture.release(fresh))
        assertFalse(recording)
        capture.whileOwned(fresh) { recording = true } // Failure racing with input startup.
        assertFalse(recording)
        assertFalse(capture.release(fresh))
        assertEquals(2, releases)
    }

    @Test fun repeatedNetworkErrorsBackOffButNormalDelayAndExplicitRecoveryStayFast() {
        val retry = SystemSpeechNetworkRetry()
        var now = 1_000L
        retry.networkError(now)
        assertEquals(420L, retry.scheduledDelay(420, now))
        now += 420
        retry.networkError(now)
        assertEquals(840L, retry.scheduledDelay(420, now))
        // A routine scheduler wake does not bypass the remote error cooldown.
        assertEquals(740L, retry.scheduledDelay(240, now + 100))
        listOf(1_680L, 3_360L, 6_720L, 13_440L, 15_000L, 15_000L).forEach { expected ->
            now += retry.scheduledDelay(420, now)
            retry.networkError(now)
            assertEquals(expected, retry.scheduledDelay(420, now))
        }
        retry.reset()
        assertEquals(240L, retry.scheduledDelay(240, now))
        retry.networkError(now)
        assertEquals(420L, retry.scheduledDelay(420, now))
    }
}
