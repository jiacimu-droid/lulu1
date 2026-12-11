package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class PhoneEditorialLayoutTest {
    @Test fun portraitIncreasesGentlyAndStopsGrowingOnTallDevices() {
        for (h in listOf(280f, 560f, 710f, 890f, 1200f)) {
            val previous = minOf(h * .28f, 220f)
            val now = PhoneEditorialLayout.portraitHeightDp(h)
            assertTrue(now > previous)
            assertTrue(now <= h * .32f && now <= 246f)
        }
    }

    @Test fun veilIsContinuousWithFlatEdgesAndAClearCenter() {
        val stops = PhoneEditorialLayout.portraitVeil()
        assertEquals(0f, stops.first().first, 0f)
        assertEquals(1f, stops.last().first, .000001f)
        assertEquals(1f, stops.first().second, 0f)
        assertEquals(1f, stops.last().second, 0f)
        assertTrue(stops.any { it.first == .40f && it.second == 0f })
        assertTrue(stops.any { it.first == .62f && it.second == 0f })
        assertTrue(stops.zipWithNext().all { (a, b) -> a.first < b.first })
        assertTrue(stops[1].second > .999f && stops[stops.lastIndex - 1].second > .999f)
        assertTrue(stops.all { it.second in 0f..1f })
    }

    @Test fun newestCaptionStaysAtTheActualCenterAtDifferentLineHeights() {
        for (height in listOf(80, 179, 310, 557)) {
            for (textHeight in listOf(18, 24, 39, 61).filter { it <= height }) {
                val top = PhoneEditorialLayout.currentTop(height, textHeight)
                assertTrue(kotlin.math.abs(2 * top + textHeight - height) <= 1)
            }
        }
        assertEquals(0, PhoneEditorialLayout.currentTop(0, 0))
    }
}
