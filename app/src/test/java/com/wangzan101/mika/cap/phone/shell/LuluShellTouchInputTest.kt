package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.*
import org.junit.Test

class LuluShellTouchInputTest {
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

    @Test fun systemImeTargetMustMatchTheOwnedDisplayAndTheExactPackage() {
        val expected = " imeInputTarget in display# 9 Window{3adce u0 com.tencent.mm/.ui.LauncherUI}"
        val ownerDisplay = expected.replace("display# 9", "display# 0")
        val control = expected.replace("imeInputTarget", "imeControlTarget")
        val otherPackage = expected.replace("com.tencent.mm/", "com.tencent.mm.other/")
        fun target(vararg lines: String) =
            LuluShellTextInput.ownsImeInputTarget(lines.asSequence(), 9, "com.tencent.mm")

        assertTrue(target(ownerDisplay, control, expected))
        assertFalse(target(ownerDisplay, control))
        assertFalse(target(otherPackage))
        assertFalse(target(expected, otherPackage))
        assertFalse(LuluShellTextInput.ownsImeInputTarget(sequenceOf(ownerDisplay), 0, "com.tencent.mm"))
    }
}
