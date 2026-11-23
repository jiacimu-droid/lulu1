package com.jiacimu.lulu.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LuluUsageLockPolicyTest {
    private val chosen = setOf("com.example.social")

    @Test fun selectedAppGetsBlockedWhileOtherAppDoesNot() {
        assertTrue(LuluUsageLockPolicy.shouldRedirect(true, false, "com.example.social",
            "com.example.launcher", "com.jiacimu.lulu", false, chosen, false))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, false, "com.example.maps",
            "com.example.launcher", "com.jiacimu.lulu", false, chosen, false))
    }

    @Test fun allAppModePreservesHomeOwnSystemAndTemporaryUnlock() {
        val args = listOf("com.example.maps", "com.example.launcher",
            "com.jiacimu.lulu", "com.android.settings")
        assertTrue(LuluUsageLockPolicy.shouldRedirect(true, false, args[0],
            args[1], args[2], false, chosen, true))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, false, args[1],
            args[1], args[2], false, chosen, true))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, false, args[2],
            args[1], args[2], false, chosen, true))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, false, args[3],
            args[1], args[2], true, chosen, true))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, true, args[0],
            args[1], args[2], false, chosen, true))
        assertFalse(LuluUsageLockPolicy.shouldRedirect(false, false, args[0],
            args[1], args[2], false, chosen, true))
    }

    @Test fun unknownLauncherCannotCauseSoftLock() {
        assertFalse(LuluUsageLockPolicy.shouldRedirect(true, false, "com.example.social",
            null, "com.jiacimu.lulu", false, chosen, true))
    }
}
