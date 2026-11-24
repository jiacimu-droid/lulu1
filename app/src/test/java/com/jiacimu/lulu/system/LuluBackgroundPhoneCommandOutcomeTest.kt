package com.jiacimu.lulu.system

import org.junit.Assert.assertEquals
import org.junit.Test

class LuluBackgroundPhoneCommandOutcomeTest {
    @Test
    fun rejectedNavigationStillReturnsOwnedPageRatherThanAbandoningGoal() {
        for (action in listOf("tap", "long_press", "tap_element", "back", "swipe", "type")) {
            org.junit.Assert.assertTrue(action, LuluBackgroundPhoneSession.shouldObserveAfterRejectedAction(action))
        }
        for (action in listOf("launch", "stop", "observe", "send_chat_message", "publish_comment")) {
            org.junit.Assert.assertFalse(action, LuluBackgroundPhoneSession.shouldObserveAfterRejectedAction(action))
        }
    }

    @Test
    fun missingHelperReplyIsUnknownRatherThanSafeToRetry() {
        val lostReply = LuluBackgroundPhoneSession.UnverifiedHelperCommandException(
            "helper reply missing after a possible device click"
        )
        assertEquals("unverified", LuluBackgroundPhoneSession.commandFailureStatus(lostReply))
    }

    @Test
    fun rejectedBeforeDispatchRemainsFailure() {
        val rejected = IllegalStateException("owner stopped before helper dispatch")
        assertEquals("failed", LuluBackgroundPhoneSession.commandFailureStatus(rejected))
    }
}
