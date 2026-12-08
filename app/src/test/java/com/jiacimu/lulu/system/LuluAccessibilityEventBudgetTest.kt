package com.jiacimu.lulu.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LuluAccessibilityEventBudgetTest {
    @Test fun aFloodOfContentEventsCannotScanTheTreeOnEveryCallback() {
        val b = LuluAccessibilityEventBudget()
        assertTrue(b.shouldRead("com.xhs", 1_000))
        for (now in 1_010L..1_700L step 30L) {
            assertFalse(b.shouldRead("com.xhs", now))
        }
        assertTrue(b.shouldRead("com.xhs", 1_751))
    }

    @Test fun realAppSwitchStillRefreshesWithinABoundedWindow() {
        val b = LuluAccessibilityEventBudget()
        assertTrue(b.shouldRead("com.xhs", 10_000))
        assertFalse(b.shouldRead("com.browser", 10_100))
        assertTrue(b.shouldRead("com.browser", 10_225))
        assertFalse(b.shouldRead("com.browser", 10_226))
    }

    @Test fun monotonicClockResetDoesNotFreezeObservationsForever() {
        val b = LuluAccessibilityEventBudget()
        assertTrue(b.shouldRead("com.xhs", 50_000))
        assertTrue(b.shouldRead("com.xhs", 100))
        assertFalse(b.shouldRead("", 1_000))
        b.reset()
        assertTrue(b.shouldRead("com.xhs", 101))
    }

    @Test fun repeatedPassiveSignalsNeedNoWindowOrTreeReadButRealSwitchesDo() {
        val identity = LuluPassiveWindowIdentity()
        assertTrue(identity.needsVerification("feed", 10, ""))
        // Only a successfully verified owner root advances the cache.
        assertTrue(identity.needsVerification("feed", 10, ""))
        assertTrue(identity.verified("feed", 10, ""))
        repeat(500) { assertFalse(identity.needsVerification("feed", 10, "")) }
        assertFalse(identity.needsVerification("feed", -1, ""))
        assertTrue(identity.needsVerification("feed", 11, ""))
        assertTrue(identity.needsVerification("feed", 10, "详情"))
        assertTrue(identity.needsVerification("browser", 10, ""))
        assertFalse(identity.verified("feed", 11, "", rootId = 10))
        assertTrue(identity.verified("feed", 12, "", rootId = 12))
        identity.reset()
        assertTrue(identity.needsVerification("feed", 10, ""))
    }

    @Test fun anEagerReadReplacesThe150msReadButRetainsOneSettledSample() {
        val cycle = LuluLedgerReadCycle()
        assertFalse(cycle.busy())
        assertEquals(750L, cycle.schedule(isFollowup = true))
        repeat(500) { assertTrue(cycle.busy()) }
        assertEquals(true, cycle.begin())
        assertNull(cycle.begin())

        assertEquals(150L, cycle.schedule(isFollowup = false))
        assertEquals(false, cycle.begin())
        assertEquals(750L, cycle.schedule(isFollowup = true))
        assertEquals(true, cycle.begin())
        assertFalse(cycle.busy())
        cycle.schedule(isFollowup = true)
        cycle.reset()
        assertNull(cycle.begin())
    }

    @Test fun exactPaymentTextDedupsOnlyThisWindowAndNeverLosesQueueRetry() {
        val budget = LuluLedgerSampleBudget()
        val payment = LuluLedgerSampleBudget.Target("payment", 5)
        val success = "支付成功 ¥2.50"
        assertNull(budget.recentDuplicate(payment, success, 100))
        // A full consumer queue must not call acknowledge: the tail can retry.
        assertNull(budget.recentDuplicate(payment, success, 200))
        budget.acknowledge(payment, success, 200, receipt = true)
        assertEquals(true, budget.recentDuplicate(payment, success, 950))
        assertNull(budget.recentDuplicate(payment, "支付成功 ¥3.50", 950))
        assertNull(budget.recentDuplicate(payment.copy(pkg = "other"), success, 950))
        assertNull(budget.recentDuplicate(payment.copy(windowId = 7), success, 950))
        assertNull(budget.recentDuplicate(payment.copy(windowId = -1), success, 950))
        assertNull(budget.recentDuplicate(payment, success, 1_200))
        budget.acknowledge(payment, "支付中", 1_300, receipt = false)
        assertEquals(false, budget.recentDuplicate(payment, "支付中", 1_400))
        assertNull(budget.recentDuplicate(payment, success, 1_400))
        budget.reset()
        assertNull(budget.recentDuplicate(payment, "支付中", 1_400))
    }
}
