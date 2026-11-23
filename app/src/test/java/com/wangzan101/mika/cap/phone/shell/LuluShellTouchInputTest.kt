package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class LuluShellTouchInputTest {
    @Test fun liveTopTaskMustBeOnTheOwnedDisplayAndMatchTheApp() {
        assertTrue(LuluShellInputTarget.matches(9, 9, "test.app", "test.app", 999))
        assertFalse(LuluShellInputTarget.matches(9, 0, "test.app", "test.app", 0))
        assertFalse(LuluShellInputTarget.matches(0, 0, "test.app", "test.app", 0))
        assertFalse(LuluShellInputTarget.matches(9, 9, "test.app", "test.other", 0))
        assertFalse(LuluShellInputTarget.matches(9, 9, "test.app", "test.app", -1))
    }

    @Test fun permissionAndUidRejectionAreDifferentFromAnUnconfirmedDispatch() {
        val rejected = LuluShellTextInput::injectionFailure
        assertEquals(LuluShellTextInput.Delivery.PERMISSION_DENIED,
            rejected(InvocationTargetException(SecurityException("INJECT_EVENTS"))))
        assertEquals(LuluShellTextInput.Delivery.TARGET_MISMATCH, rejected(
            InvocationTargetException(IllegalArgumentException(
                "Targeted input event injection from pid 8 was not directed at a window owned by uid 10."))))
        assertEquals(LuluShellTextInput.Delivery.API_UNAVAILABLE, rejected(NoSuchMethodException()))
        assertEquals(LuluShellTextInput.Delivery.UNCONFIRMED, rejected(IllegalStateException()))
    }

    @Test fun cannotTargetOwnerDisplayAnotherAppOrUnboundedHold() {
        assertTrue(LuluShellTouchInput.allowed(3, "test.app", "test.app", 500, 900, 600))
        assertFalse(LuluShellTouchInput.allowed(0, "test.app", "test.app", 500, 900, 600))
        assertFalse(LuluShellTouchInput.allowed(3, "test.other", "test.app", 500, 900, 600))
        assertFalse(LuluShellTouchInput.allowed(3, "test.app", "test.app", -1, 900, 600))
        assertFalse(LuluShellTouchInput.allowed(3, "test.app", "test.app", 500, 900, 5001))
    }

    @Test fun androidBackRequiresAnIndependentDisplayAndTheLaunchedPackage() {
        assertTrue(LuluShellTextInput.canBack(3, "test.app", "test.app"))
        assertFalse(LuluShellTextInput.canBack(0, "test.app", "test.app"))
        assertFalse(LuluShellTextInput.canBack(3, "", ""))
        assertFalse(LuluShellTextInput.canBack(3, "test.other", "test.app"))
    }

    @Test fun partialTouchCancelsWithoutSendingAnotherClick() {
        val events = mutableListOf<String>()
        val result = LuluShellTouchInput.dispatch(
            { events += "down"; true }, { events += "up"; false }, { events += "cancel" })
        assertTrue(result.attempted)
        assertFalse(result.up)
        assertEquals(listOf("down", "up", "cancel"), events)
    }

    @Test fun rejectedOrThrowingDownDoesNotFallBackToAnotherTransport() {
        for (throwing in listOf(false, true)) {
            val events = mutableListOf<String>()
            val result = LuluShellTouchInput.dispatch(
                { events += "down"; if (throwing) error("Android result unknown"); false },
                { events += "up"; true }, { events += "cancel" })
            assertTrue(result.attempted)
            assertFalse(result.up)
            assertEquals(listOf("down", "cancel"), events)
        }
    }

    @Test fun successfulTouchHasExactlyOneDownAndOneUp() {
        val events = mutableListOf<String>()
        val result = LuluShellTouchInput.dispatch(
            { events += "down"; true }, { events += "up"; true }, { events += "cancel" })
        assertTrue(result.up)
        assertEquals(listOf("down", "up"), events)
    }
}
