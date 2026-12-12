package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class WatchWindowBoundaryTest {
    private fun WatchPlaybackEvidence.play(start: Long, end: Long) {
        begin(start)
        var t = start
        while (t < end) {
            t = minOf(t + 1_000L, end)
            advance(t, true)
        }
        pause()
    }

    @Test fun oldClipExpiresBeforeRangeValidation() {
        val e = WatchPlaybackEvidence.restore("0,5000")
        assertEquals(listOf(4_999L), e.frameTimes(124_999L))
        assertTrue(e.frameTimes(125_000L).isEmpty())
        assertTrue(e.frameTimes(125_001L).isEmpty())
        assertTrue(e.frameTimes(180_000L).isEmpty())
        assertEquals("0,5000", e.encode())
    }

    @Test fun tenSecondSkipThenTwoMoreMinutesStillSamplesTheNewClip() {
        val e = WatchPlaybackEvidence.empty()
        e.play(0L, 30_000L)
        e.play(40_000L, 180_000L)
        assertEquals(170_000L, e.observedMs(180_000L))
        assertEquals(listOf(60_000L, 89_999L, 119_999L, 149_999L, 179_999L), e.frameTimes(180_000L))
    }

    @Test fun manualThenAutomaticAndRestartKeepTheSameRecentProof() {
        val e = WatchPlaybackEvidence.empty()
        e.play(0L, 5_000L)
        e.begin(180_000L)
        assertTrue(e.frameTimes(180_000L).isEmpty())
        e.play(180_000L, 225_000L)
        val times = e.frameTimes(225_000L)
        assertEquals(5, times.size)
        assertTrue(times.all { it in 180_000L until 225_000L })
        assertEquals(times, WatchPlaybackEvidence.restore(e.encode()).frameTimes(225_000L))
    }

    @Test fun everyPositiveGapIsUnseenEvenBelowPollGranularity() {
        for (gap in listOf(1L, 500L, 999L, 1_000L, 1_001L)) {
            val resume = 2_500L + gap
            val e = WatchPlaybackEvidence.empty()
            e.play(0L, 2_500L)
            e.play(resume, 6_000L)
            val restored = WatchPlaybackEvidence.restore(e.encode())
            assertEquals(6_000L - gap, restored.observedMs(6_000L))
            assertTrue(restored.frameTimes(6_000L).none { it in 2_500L until resume })
            val text = watchedSubtitles(listOf(
                WatchSubtitleCue(0L, 2_500L, "before"),
                WatchSubtitleCue(2_500L, resume, "skipped"),
                WatchSubtitleCue(2_450L, 4_000L, "crossing"),
                WatchSubtitleCue(resume, 6_000L, "after"),
            ), restored, 6_000L)
            assertEquals("[0s] before\n[${resume / 1_000L}s] after", text)
        }
    }

    @Test fun touchingEpisodesStillJoinAndNeverMakeAFutureFrame() {
        val e = WatchPlaybackEvidence.empty()
        e.play(0L, 2_500L)
        e.play(2_500L, 6_000L)
        assertEquals("0,6000", e.encode())
        assertTrue(e.frameTimes(2_000L).all { it in 0L until 2_000L })
    }

    @Test fun rewindSamplesAreChronologicalWithoutRewritingTheArchive() {
        val e = WatchPlaybackEvidence.restore("90000,100000;0,10000;6000,12000;broken;99,5")
        val f = e.frameTimes(105_000L)
        assertTrue(f.isNotEmpty())
        assertEquals(f.distinct().sorted(), f)
        assertTrue(f.none { it in 12_000L until 90_000L })
        assertEquals("90000,100000;0,10000;6000,12000", e.encode())
    }
}
