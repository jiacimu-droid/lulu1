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

    @Test fun whiteOnlyIncreasesAwayFromThePhotoEdge() {
        val samples = PhoneEditorialLayout.edgeWhiteAlpha
        assertEquals(0f, samples.first(), 0f)
        assertEquals(.5f, samples[samples.size / 2], .000001f)
        assertEquals(1f, samples.last(), 0f)
        assertTrue(samples[1] < .01f)
        assertTrue(samples[samples.lastIndex - 1] > .99f)
        assertTrue(samples.asList().zipWithNext().all { (a, b) -> a < b })
    }

    @Test fun croppedBandsSampleVisibleRowsRatherThanTheOriginalImageEnds() {
        val crop = PhoneEditorialLayout.portraitCrop(360, 500, 360, 240, 1f)
        assertEquals(0f, crop.left, 0f)
        assertEquals(162.5f, crop.sourceY(.5f), .0001f)
        assertEquals(401.5f, crop.sourceY(239.5f), .0001f)

        val breathing = PhoneEditorialLayout.portraitCrop(360, 500, 360, 240, 1.012f)
        assertTrue(breathing.left < 0f)
        assertTrue(breathing.sourceY(.5f) > crop.sourceY(.5f))
        assertTrue(breathing.sourceY(239.5f) < crop.sourceY(239.5f))

        val wide = PhoneEditorialLayout.portraitCrop(720, 240, 360, 240, 1f)
        assertEquals(-180f, wide.left, 0f)
        assertEquals(.5f, wide.sourceY(.5f), 0f)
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
