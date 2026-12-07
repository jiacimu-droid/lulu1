package com.jiacimu.lulu.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class LuluUsageLockPolicyTest {
    @Test fun idleSupervisionHasNoPollingAndActiveStrictKeepsItsCadence() {
        assertEquals(null, LuluUsageReviewPolicy.pulseInterval(false, false))
        assertEquals(30_000L, LuluUsageReviewPolicy.pulseInterval(false, true))
        assertEquals(10_000L, LuluUsageReviewPolicy.pulseInterval(true, false))
        assertEquals(10_000L, LuluUsageReviewPolicy.pulseInterval(true, true))
    }

    @Test fun checkpointsAreOnlyObservationSignals() {
        assertEquals(0, LuluUsageReviewPolicy.stage(19 * 60_000L))
        assertEquals(1, LuluUsageReviewPolicy.stage(20 * 60_000L))
        assertEquals(1, LuluUsageReviewPolicy.stage(39 * 60_000L))
        assertEquals(2, LuluUsageReviewPolicy.stage(40 * 60_000L))
    }
    @Test fun oneReviewPerStageAndNoDuplicatePaidWake() {
        assertTrue(LuluUsageReviewPolicy.shouldRequest(1, 0, false))
        assertFalse(LuluUsageReviewPolicy.shouldRequest(1, 1, false))
        assertFalse(LuluUsageReviewPolicy.shouldRequest(2, 1, true))
        assertTrue(LuluUsageReviewPolicy.shouldRequest(2, 1, false))
        assertFalse(LuluUsageReviewPolicy.shouldRequest(0, 0, false))
    }
}
