package com.jiacimu.lulu.system

import com.jiacimu.lulu.system.LuluAppLockAttempt.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class LuluAppLockAttemptTest {
    private val attempt = LuluAppLockAttempt()

    @Test fun `lockdown sends home immediately and retries without back`() {
        assertEquals(Action.HOME, attempt.observe("video.app", 4, 1000, homeFirst = true))
        assertEquals(Action.NONE, attempt.observe("video.app", 4, 1200, homeFirst = true))
        assertEquals(Action.HOME, attempt.observe("video.app", 4, 1400, homeFirst = true))
        assertEquals(Action.NONE, attempt.observe(null, 9, 1410, homeFirst = true))
        assertEquals(Action.HOME, attempt.observe("video.app", 4, 1420, homeFirst = true))
    }

    @Test fun `a fresh event can identify a rootless active application but not another window`() {
        val hint = LuluLockWindowHint("com.tencent.mobileqq", 7, 1000)
        assertEquals("com.tencent.mobileqq", hint.resolve(7, true, 1100))
        assertEquals(null, hint.resolve(8, true, 1100))
        assertEquals(null, hint.resolve(7, false, 1100))
        assertEquals(null, hint.resolve(7, true, 1501))
    }

    @Test fun `a fast reopen gets its own immediate back`() {
        assertEquals(Action.BACK, attempt.observe("video.app", 4, 1000))
        assertEquals(Action.NONE, attempt.observe(null, 9, 1010))
        assertEquals(Action.BACK, attempt.observe("video.app", 4, 1020))
    }

    @Test fun `the local probe sends home when back leaves the app foregrounded`() {
        assertEquals(Action.BACK, attempt.observe("video.app", 4, 1000))
        assertEquals(Action.NONE, attempt.observe("video.app", 4, 1149))
        assertEquals(Action.HOME, attempt.observe("video.app", 4, 1180))
        assertEquals(Action.NONE, attempt.observe("video.app", 4, 1190))
    }

    @Test fun `one accepted dispatch can be verified before a rootless window hint expires`() {
        for (homeFirst in listOf(false, true)) {
            val state = LuluAppLockAttempt()
            val hint = LuluLockWindowHint("video.app", 4, 1000)
            val action = state.observe("video.app", 4, 1000, homeFirst)
            val shortDelay = checkNotNull(LuluAppLockAttempt.initialVerificationDelay(
                action, accepted = true, firstDispatch = true))
            assertEquals(null, hint.resolve(4, true, 2000)) // 1-second fallback watchdog
            assertEquals(null, hint.resolve(5, true, 1000 + shortDelay))
            val stillThere = hint.resolve(4, true, 1000 + shortDelay)
            assertEquals("video.app", stillThere)
            assertEquals(Action.HOME, state.observe(stillThere, 4, 1000 + shortDelay, homeFirst))
            assertEquals(null, LuluAppLockAttempt.initialVerificationDelay(
                Action.HOME, accepted = true, firstDispatch = false))
        }
        assertEquals(null, LuluAppLockAttempt.initialVerificationDelay(
            Action.BACK, accepted = false, firstDispatch = true))
    }

    @Test fun `a changed activity in the same locked package exits immediately`() {
        assertEquals(Action.BACK, attempt.observe("video.app", 4, 1000))
        assertEquals(Action.HOME, attempt.observe("video.app", 5, 1020))
    }

    @Test fun `a rejected back lets the next probe try home without a delay`() {
        assertEquals(Action.BACK, attempt.observe("video.app", 4, 1000))
        attempt.backRejected(1000)
        assertEquals(Action.HOME, attempt.observe("video.app", 4, 1000))
        assertEquals(Action.NONE, attempt.observe(null, 8, 1020))
    }
}
