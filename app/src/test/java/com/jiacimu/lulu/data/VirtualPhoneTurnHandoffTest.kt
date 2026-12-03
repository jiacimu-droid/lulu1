package com.jiacimu.lulu.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualPhoneTurnHandoffTest {
    @Test fun supersededStandalonePhoneTurnKeepsReceiptWithoutSettlingTheOldTurn() {
        assertTrue(VirtualPhoneTurnHandoff.receiptOnly(true, "background_phone", false, true))
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(true, "background_phone", false, false))
    }

    @Test fun dedicatedTaskOrderedStepsAndOtherToolsAreNotMovedOffTheExistingPath() {
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(false, "background_phone", false, true))
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(true, "background_phone", true, true))
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(true, "send_private_message", false, true))
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(true, "capture_screen", false, true))
        assertFalse(VirtualPhoneTurnHandoff.receiptOnly(true, "web_search", false, true))
    }
}
