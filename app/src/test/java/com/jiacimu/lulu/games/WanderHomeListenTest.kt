package com.jiacimu.lulu.games

import org.junit.Assert.*
import org.junit.Test

class WanderHomeListenTest {
    @Test fun onlyCurrentPairAndTracksAreAccepted() {
        assertTrue(WanderHomeListen.validOptions(listOf("homeListen", "wait")))
        for (bad in listOf(listOf("wait", "roam0"), listOf("wait", "wait"), listOf("wait", "homeListen", "follow"))) {
            assertFalse(WanderHomeListen.validOptions(bad))
        }
        assertEquals("河面微光", WanderHomeListen.track("glow"))
        assertEquals("末班之前", WanderHomeListen.track("train"))
        assertNull(WanderHomeListen.track("custom"))
    }

    @Test fun invitationRequiresActualDeskAndSameStudyFloor() {
        assertTrue(WanderHomeListen.inStudy(-41.44, .05, 11.49))
        assertTrue(WanderHomeListen.inStudy(-40.44, .05, 10.39))
        assertFalse(WanderHomeListen.inStudy(-38.95, .05, 10.39))
        assertFalse(WanderHomeListen.inStudy(-40.44, 1.05, 10.39))
        assertFalse(WanderHomeListen.inStudy(-40.44, Double.NaN, 10.39))
        assertTrue(WanderHomeListen.atDesk(-41.44, 11.49, -40.44, 10.39))
        assertFalse(WanderHomeListen.atDesk(-41.44, 10.9, -40.44, 10.39))
        assertFalse(WanderHomeListen.atDesk(-41.44, 11.49, -42.9, 7.10))
    }
}
