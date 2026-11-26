package com.jiacimu.lulu.system

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class LuluAmapLocationPolicyTest {
    @Test fun webAddressHandlesMissingCityAndStreetArraysWithoutInventingText() {
        val parsed = LuluAmapLocation.parseWebAddress(org.json.JSONObject("""
            {"status":"1","regeocode":{"formatted_address":"某直辖市某区某路",
             "addressComponent":{"country":"中国","province":"某直辖市","city":[],
             "district":"某区","streetNumber":{"street":"某路","number":[]}}}}
        """.trimIndent()))
        assertEquals("中国，某直辖市，某区", parsed.area)
        assertEquals("某路", parsed.street)
        assertEquals("某直辖市某区某路", parsed.address)
        assertEquals(parsed.area, LuluAmapLocation.roleAddress(parsed.area, parsed.street, parsed.address, 160f))
    }

    @Test fun webAddressWithoutResultStaysEmpty() {
        val parsed = LuluAmapLocation.parseWebAddress(org.json.JSONObject("""{"status":"1","regeocode":[]}"""))
        assertEquals("", parsed.area)
        assertEquals("", parsed.street)
        assertEquals("", parsed.address)
    }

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
