package com.jiacimu.lulu

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHubStartupNavigationTest {
    @Test fun localListsDoNotWaitForAutonomousRuntime() {
        assertFalse(chatHubTabNeedsRuntime(0))
        assertFalse(chatHubTabNeedsRuntime(1))
        assertTrue(chatHubTabNeedsRuntime(2))
        assertTrue(chatHubTabNeedsRuntime(3))
    }
}
