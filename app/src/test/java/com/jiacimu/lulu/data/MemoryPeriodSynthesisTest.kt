package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryPerspective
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
    @Test fun dailySynthesisReusesMoreThanOldRawSampleAndRejectsStaleOrSubjectiveHints() {
        val zone = ZoneId.of("UTC")
        val period = MemoryPeriodSynthesis.Period("day", LocalDate.parse("2026-11-25"), LocalDate.parse("2026-11-26"))
        val start = period.range(zone).first
        val events = (0 until 40).map { i ->
            SharedTimelineEvent("e-$i", "role", "私聊", "用户", "经历 $i",
                start.plusSeconds(i * 1200L), evidenceKind = EventEvidenceKind.UserStatement)
        }
        val records = events.map { event -> record(event) }
        val invalid = listOf(
            records.first().copy(id = "stale", sourceRevisions = mapOf(events.first().id to events.first().revision + 1)),
            records.first().copy(id = "subjective", perspective = MemoryPerspective.Subjective),
            records.first().copy(id = "old-summary", slot = "周期归纳:day:2026-11-25"),
            records.first().copy(id = "missing", source = "timeline-events:missing"),
        )
        val (selected, eligible) = MemoryPeriodSynthesis.selectLayeredRecords(records + invalid, events, period, zone)
        assertEquals(40, eligible)
        assertEquals(records.map { it.id }.toSet(), selected.map { it.id }.toSet())
    }

    @Test fun weeklySynthesisPrioritizesDailySummariesWithinSourceBudget() {
        val zone = ZoneId.of("UTC")
        val period = MemoryPeriodSynthesis.Period("week", LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-23"))
        val start = period.range(zone).first
        val events = (0 until 200).map { i ->
            SharedTimelineEvent("week-$i", "role", "私聊", "用户", "经历 $i",
                start.plusSeconds(i * 2900L), evidenceKind = EventEvidenceKind.UserStatement)
        }
        val daily = (0 until 7).map { i ->
            val event = events[i * 27]
            record(event).copy(id = "daily-$i", strength = 1, slot = "周期归纳:day:${period.start.plusDays(i.toLong())}")
        }
        val ordinary = events.map { record(it).copy(strength = 10) }
        val excluded = daily.first().copy(id = "weekly", slot = "周期归纳:week:2026-11-16")
        val (selected, eligible) = MemoryPeriodSynthesis.selectLayeredRecords(ordinary + daily + excluded, events, period, zone)
        assertEquals(207, eligible)
        assertTrue(selected.map { it.id }.containsAll(daily.map { it.id }))
        assertFalse(selected.any { it.id == excluded.id })
        assertTrue(selected.size <= 108)
        assertTrue(selected.flatMap { it.sourceIds() }.distinct().size <= 144)
    }

    @Test fun embeddingRetryAndBatchValidationAreBounded() {
        assertEquals(60_000L, MemoryModelRuntime.embeddingRetryDelayMs(1))
        assertEquals(120_000L, MemoryModelRuntime.embeddingRetryDelayMs(2))
        assertEquals(900_000L, MemoryModelRuntime.embeddingRetryDelayMs(50))
        assertTrue(MemoryModelRuntime.validEmbeddingBatch(listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 2))
        assertFalse(MemoryModelRuntime.validEmbeddingBatch(listOf(floatArrayOf(1f), floatArrayOf(1f, 2f)), 2))
        assertFalse(MemoryModelRuntime.validEmbeddingBatch(listOf(floatArrayOf(Float.NaN)), 1))
        assertFalse(MemoryModelRuntime.validEmbeddingBatch(listOf(floatArrayOf(0f)), 1))
        assertFalse(MemoryModelRuntime.validEmbeddingBatch(emptyList(), 1))
    }

    private fun record(event: SharedTimelineEvent) = MemoryEntry(
        id = "memory-${event.id}", characterId = event.characterId, content = event.evidenceContent,
        kind = MemoryKind.Timeline, source = "timeline-events:${event.id}",
        occurredAt = event.occurredAt, createdAt = event.occurredAt,
        strength = 5, pinned = false, canRecallProactively = true,
        sourceRevisions = mapOf(event.id to event.revision),
    )
}
