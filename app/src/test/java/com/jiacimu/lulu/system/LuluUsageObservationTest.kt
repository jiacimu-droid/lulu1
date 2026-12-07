package com.jiacimu.lulu.system

import org.junit.Assert.*
import org.junit.Test

class LuluUsageObservationTest {
    private fun clock(offsetSeconds: Long) =
        LuluUsageObservation.Clock(1_000_000L + offsetSeconds * 1000L, 100_000L + offsetSeconds * 1000L)

    @Test fun unpersistedSamplesDoNotShortenNeutralGraceOrCountTimeInOtherApps() {
        val base = LuluUsageObservation("session", "app", clock(0), 1150_000L)
        val actual = requireNotNull(base.continueInApp(clock(25)))
        assertFalse(actual.checkpointDue(base.at, false))
        val pause = requireNotNull(actual.pause(clock(26)))
        assertNotNull(pause.pause(clock(91))) // only 65 seconds in the launcher
        assertNotNull(pause.pause(clock(116)))
        assertNull(pause.pause(clock(117)))
        val resumed = requireNotNull(pause.continueInApp(clock(91)))
        assertEquals("session", resumed.sessionId)
        assertEquals(1175_000L, resumed.accumulatedMillis)
        val after25s = requireNotNull(resumed.continueInApp(clock(116)))
        assertEquals(1200_000L, after25s.accumulatedMillis)
        assertTrue(after25s.checkpointDue(resumed.at, true))
    }

    @Test fun wallClockJumpDoesNotBecomeUsageAndFrequentSamplesStillBatch() {
        val base = LuluUsageObservation("session", "app", clock(0), 30_000)
        val early = requireNotNull(base.continueInApp(clock(10)))
        assertFalse(early.checkpointDue(base.at, false))
        val later = requireNotNull(early.continueInApp(clock(30)))
        assertTrue(later.checkpointDue(base.at, false))
        val backwards = LuluUsageObservation.Clock(later.at.wall - 1, later.at.elapsed + 1)
        assertNull(later.continueInApp(backwards))
        val drift = LuluUsageObservation.Clock(later.at.wall + 20_000, later.at.elapsed + 1_000)
        assertEquals(later.accumulatedMillis, later.continueInApp(drift)?.accumulatedMillis)
    }
}
