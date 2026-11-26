package com.jiacimu.lulu

import com.jiacimu.lulu.data.DigitalWorldStore
import org.junit.Assert.*
import org.junit.Test

class DigitalWorldAtlasTest {
    @Test fun includesEveryHomeAndPlaceExactlyOnce() {
        val public = listOf("shared:cafe" to "咖啡角", "shared:new" to "新地点")
        val roles = (1..8).map { "home:$it" to "角色${it}的家" }
        val residents = (1..12).map { "resident-home:$it" to "居民${it}的家" }
        val map = atlasDestinations(public + public.first(), roles, residents, false)
        assertEquals(24, map.size)
        assertEquals(map.size, map.map { it.code }.distinct().size)
        assertTrue(map.map { it.code }.containsAll((public + roles + residents).map { it.first }))
        assertEquals(DigitalWorldStore.OWNER_HOME_CODE, map.first().code)
        assertFalse(map.any { it.code == DigitalWorldStore.ARRIVAL })
    }
    @Test fun arrivalOnlyAppearsWhenObserved() {
        assertTrue(atlasDestinations(emptyList(), emptyList(), emptyList(), true).any { it.code == DigitalWorldStore.ARRIVAL })
    }
}
