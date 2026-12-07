package com.jiacimu.lulu.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LuluPhoneDisplayIdlePolicyTest {
    @Test fun anotherRolesRejectedWorkCannotRearmOrBlockTheOwnersDeadline() {
        assertTrue(LuluPhoneDisplayIdlePolicy.canArm("owner", "owner", emptyMap()))
        assertFalse(LuluPhoneDisplayIdlePolicy.canArm("other", "owner", emptyMap()))
        assertTrue(LuluPhoneDisplayIdlePolicy.canClose(
            "owner", "owner", mapOf("other" to 1), "", 7L, 7L))
    }

    @Test fun realOwnerWorkAndExplicitPreviewKeepTheDisplayAndOldTimersCannotCloseReplacements() {
        val activeOwner = mapOf("owner" to 1)
        assertFalse(LuluPhoneDisplayIdlePolicy.canArm("owner", "owner", activeOwner))
        assertFalse(LuluPhoneDisplayIdlePolicy.canClose("owner", "owner", activeOwner, "", 7L, 7L))
        assertFalse(LuluPhoneDisplayIdlePolicy.canClose("owner", "owner", emptyMap(), "owner", 7L, 7L))
        assertFalse(LuluPhoneDisplayIdlePolicy.canClose("owner", "owner", emptyMap(), "", 7L, 8L))
        assertFalse(LuluPhoneDisplayIdlePolicy.canClose("owner", "other", emptyMap(), "", 7L, 7L))
        assertFalse(LuluPhoneDisplayIdlePolicy.canArm("", "", emptyMap()))
    }
}
