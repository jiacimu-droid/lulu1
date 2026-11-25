package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryPeriodSynthesisTest {
    @Test fun closedCalendarPeriodsExcludeTodayAndTheCurrentWeek() {
        val zone = ZoneId.of("Asia/Shanghai")
        val periods = MemoryPeriodSynthesis.closedPeriods(Instant.parse("2026-11-26T03:00:00Z"), zone)
        assertEquals(LocalDate.parse("2026-11-25"), periods[0].start)
        assertEquals(LocalDate.parse("2026-11-26"), periods[0].end)
        assertEquals(LocalDate.parse("2026-11-16"), periods[1].start)
        assertEquals(LocalDate.parse("2026-11-23"), periods[1].end)
    }

    @Test fun emptyIsValidButMissingOrUnknownPeriodIsNot() {
        val zone = ZoneId.of("UTC")
        val offered = mapOf("day:2026-11-25" to emptyList<SharedTimelineEvent>())
        assertEquals(emptyList<MemoryPeriodSynthesis.Summary>(),
            MemoryPeriodSynthesis.parse("""{"periods":[{"period":"day:2026-11-25","items":[]}]}""", offered, zone)["day:2026-11-25"])
        assertTrue(runCatching {
            MemoryPeriodSynthesis.parse("""{"periods":[]}""", offered, zone)
        }.isFailure)
        assertTrue(runCatching {
            MemoryPeriodSynthesis.parse("""{"periods":[{"period":"day:2026-11-24","items":[]}]}""", offered, zone)
        }.isFailure)
    }

    @Test fun madeUpSourceNeverBecomesAMemory() {
        assertTrue(runCatching {
            MemoryPeriodSynthesis.parse("""{"periods":[{"period":"day:2026-11-25","items":[{"topic":"某事","content":"某人做了某事","sourceEventIds":["fake1","fake2"]}]}]}""",
                mapOf("day:2026-11-25" to emptyList()), ZoneId.of("UTC"))
        }.isFailure)
    }
}
