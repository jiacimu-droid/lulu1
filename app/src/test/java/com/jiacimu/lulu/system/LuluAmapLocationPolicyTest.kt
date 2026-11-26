package com.jiacimu.lulu.system

import org.junit.Assert.*
import org.junit.Test

class LuluAmapLocationPolicyTest {
    @Test fun addressPrecisionDoesNotInventAnExactBuilding() {
        assertEquals("某市某区某街道", LuluAmapLocation.roleAddress("某市某区", "某街道", "某市某区某街道", 54f))
        assertEquals("某市某区", LuluAmapLocation.roleAddress("某市某区", "某街道", "某市某区某街道", 160f))
        assertEquals("某市，某街道", LuluAmapLocation.roleAddress("某市", "某街道", "", 54f))
        assertEquals("", LuluAmapLocation.roleAddress("", "", "", 54f))
    }

    @Test fun onlyFreshAndCompatibleCoordinateSourcesAreEligible() {
        for (type in listOf(1, 5, 6, 12)) assertTrue(LuluAmapLocation.acceptsResult(type, "WGS84"))
        for (type in listOf(0, 2, 4, 8, 9, 11)) assertFalse(LuluAmapLocation.acceptsResult(type, "WGS84"))
        assertFalse(LuluAmapLocation.acceptsResult(5, "GCJ02"))
        assertFalse(LuluAmapLocation.acceptsResult(5, ""))
    }
}
