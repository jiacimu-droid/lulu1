package com.jiacimu.lulu.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryRecallLifecycleTest {
    @Test fun successfulPromptInjectionsArePersistedButCandidatesAndCoreAreNot() {
        val context = RuntimeEnvironment.getApplication() as Context
        MemoryRecallUsageStore.initialize(context)
        val role = "usage-" + UUID.randomUUID()
        val now = Instant.parse("2026-11-21T10:00:00Z")
        MemoryRecallUsageStore.recordSuccessfulInjection(role,
            listOf("memory:a", "memory:a", "event:foo", "core:b", "owner:c"), now)
        MemoryRecallUsageStore.recordSuccessfulInjection(role, listOf("memory:a", "memory:c"), now.plusSeconds(15))
        assertEquals(2, MemoryRecallUsageStore.stats(role, "a").successfulInjections)
        assertEquals(now.plusSeconds(15), MemoryRecallUsageStore.stats(role, "a").lastInjectedAt)
        assertEquals(1, MemoryRecallUsageStore.stats(role, "c").successfulInjections)
        assertEquals(0, MemoryRecallUsageStore.stats(role, "b").successfulInjections)
        assertEquals(0, MemoryRecallUsageStore.stats("another-role", "a").successfulInjections)
        assertTrue(MemoryRecallUsageStore.snapshot(role).containsKey("a"))
        val disk = context.getSharedPreferences("lulu_memory_recall_usage_v1", Context.MODE_PRIVATE)
            .getString("usage:$role", null)
        val restored = JSONObject(requireNotNull(disk) { "Successful recall usage must be persisted" })
        assertEquals(2, restored.getJSONObject("a").getInt("injections"))
        assertEquals(now.plusSeconds(15).toString(), restored.getJSONObject("a").getString("lastAt"))
        assertEquals(1, restored.getJSONObject("c").getInt("injections"))
        assertFalse(restored.has("b"))
        MemoryRecallUsageStore.removeMemory(role, "a")
        assertFalse(MemoryRecallUsageStore.snapshot(role).containsKey("a"))
        assertEquals(1, MemoryRecallUsageStore.stats(role, "c").successfulInjections)
    }

    @Test fun indexedDayLookupIncludesBothBoundariesAndIsolatesCharacters() {
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        val role = "day-index-" + UUID.randomUUID()
        val other = "other-index-" + UUID.randomUUID()
        val start = Instant.parse("2026-11-20T00:00:00Z")
        fun record(id: String, owner: String, at: Instant) {
            SharedExperienceTimeline.record(id, owner, "私聊", "用户", "真实时间索引测试$id",
                at, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        }
        record("$role:at-start", role, start)
        record("$role:midday", role, start.plus(12, ChronoUnit.HOURS))
        record("$role:next-day", role, start.plus(1, ChronoUnit.DAYS))
        record("$other:private", other, start.plus(5, ChronoUnit.HOURS))
        assertEquals(listOf("$role:at-start", "$role:midday"),
            SharedExperienceTimeline.eventsInRange(role, start, start.plus(1, ChronoUnit.DAYS))
                .map(SharedTimelineEvent::id))
    }

    @Test fun periodSummarySelectionDoesNotDropTheFirstHalfOfTheDay() {
        val start = Instant.parse("2026-11-19T16:00:00Z")
        val end = start.plus(1, ChronoUnit.DAYS)
        val entries = (0 until 24).toList().reversed().map { hour ->
            "memory:$hour" to start.plus(hour.toLong(), ChronoUnit.HOURS)
        }
        val selected = memoryTemporalCoverage(entries, start to end, 6,
            { it.second }, { it.first })
        assertEquals(6, selected.size)
        assertTrue(selected.any { it.second.isBefore(start.plus(8, ChronoUnit.HOURS)) })
        assertTrue(selected.any { it.second.isAfter(start.plus(16, ChronoUnit.HOURS)) })
        assertEquals(selected.sortedBy { it.second }, selected)
    }

    @Test fun yesterdayOverviewIncludesMorningAndEveningInsteadOfOnlyLatestMessages() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-11-21T14:00:00Z")
        val start = Instant.parse("2026-11-19T16:00:00Z") // Nov 20 local midnight.
        val yesterday = (0 until 24).map { hour ->
            SharedTimelineEvent("y-$hour", "role", "私聊", "用户",
                "昨天第 ${hour} 个小时的真实生活内容", start.plus(hour.toLong(), ChronoUnit.HOURS),
                evidenceKind = EventEvidenceKind.UserStatement)
        }
        val today = SharedTimelineEvent("today", "role", "私聊", "用户",
            "今天的内容不应进入昨天", now.minusSeconds(1800),
            evidenceKind = EventEvidenceKind.UserStatement)
        val found = RawTimelineMemoryRecall.find("昨天我们做了什么",
            yesterday + today, limit = 6, now = now, zone = zone)
        assertEquals(6, found.size)
        assertFalse(found.any { it.id == "today" })
        val hours = found.map { it.occurredAt.atZone(zone).hour }
        assertTrue("should include early day: $hours", hours.any { it < 8 })
        assertTrue("should include late day: $hours", hours.any { it >= 16 })
        assertEquals(found.sortedBy(SharedTimelineEvent::occurredAt), found)
    }

    @Test fun timelineBrowserPreservesSameTimestampOrderAndSearchesBeyondFirstPage() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        val role = "browser-" + UUID.randomUUID()
        val at = Instant.parse("2026-11-20T00:00:00Z")
        repeat(165) { index ->
            val id = "$role:" + index.toString().padStart(3, '0')
            SharedExperienceTimeline.record(id, role, "私聊", "角色",
                if (index == 0) "较早的独特内容" else "普通记录 $index",
                at, triggerExtraction = false, evidenceKind = EventEvidenceKind.CharacterStatement)
        }
        SharedExperienceTimeline.record("$role:other", "$role-other", "私聊", "角色",
            "较早的独特内容", at, triggerExtraction = false)
        val first = SharedExperienceTimeline.browseEvents(role, "", 41)
        assertEquals(41, first.size)
        assertEquals("$role:164", first.first().id)
        assertEquals("$role:124", first.last().id)
        assertEquals(listOf("$role:000"), SharedExperienceTimeline.browseEvents(role, "较早的独特", 41).map { it.id })
        assertEquals(165, SharedExperienceTimeline.all(role).size)
    }

    @Test fun routineCleanupRequiresOldAgeAndProtectsImportantAndUnobservedEntries() {
        val now = Instant.parse("2026-11-25T00:00:00Z")
        val cutoff = now.minus(90, ChronoUnit.DAYS)
        val old = now.minus(120, ChronoUnit.DAYS)
        val memory = com.jiacimu.lulu.core.MemoryEntry("routine", "role", "普通日常",
            com.jiacimu.lulu.core.MemoryKind.Timeline, "timeline-events:source", old, old,
            2, false, true, sourceRevisions = mapOf("source" to 1L))
        assertTrue(memory.isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.isStaleRoutineSummary(cutoff, now, null))
        assertFalse(memory.isStaleRoutineSummary(cutoff, old, MemoryRecallUsage(1, now)))
        assertFalse(memory.copy(pinned = true).isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(strength = 8).isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(slot = "relationship").isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(sourceRevisions = emptyMap()).isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(perspective = com.jiacimu.lulu.core.MemoryPerspective.Subjective)
            .isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(kind = com.jiacimu.lulu.core.MemoryKind.Fact)
            .isStaleRoutineSummary(cutoff, old, null))
        assertFalse(memory.copy(canRecallProactively = false).isStaleRoutineSummary(cutoff, old, null))
    }

}
