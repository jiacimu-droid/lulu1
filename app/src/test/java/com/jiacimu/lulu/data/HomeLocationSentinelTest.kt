package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class HomeLocationSentinelTest {
    @Test fun onlyRealOfferedUserEvidenceCanDeferWake() {
        val ids = setOf("owner-message")
        assertEquals(false, HomeLocationSentinel.parseDecision("""{"wake":false,"userEvidenceId":"owner-message"}""", ids))
        assertNull(HomeLocationSentinel.parseDecision("""{"wake":false,"userEvidenceId":"made-up"}""", ids))
        assertNull(HomeLocationSentinel.parseDecision("""{"wake":false,"userEvidenceId":""}""", ids))
        assertNull(HomeLocationSentinel.parseDecision("""{"wake":"false","userEvidenceId":"owner-message"}""", ids))
        assertEquals(true, HomeLocationSentinel.parseDecision("""{"wake":true,"userEvidenceId":""}""", ids))
        assertNull(HomeLocationSentinel.parseDecision("error", ids))
    }
}
