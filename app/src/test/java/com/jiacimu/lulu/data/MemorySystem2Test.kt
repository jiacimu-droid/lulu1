package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemorySystem2Test {

    @Test fun dateParserDistinguishesThreeDaysAgoRecentThreeDaysAndPreciseBudget() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-12-01T04:00:00Z") // 2026-12-01 12:00 +08
        val today = LocalDate.of(2026, 12, 1)

        val d3 = memoryTimeRange("大前天我们去哪儿了", now, zone)
        assertNotNull(d3)
        assertEquals(today.minusDays(3).atStartOfDay(zone).toInstant(), d3!!.first)
        assertEquals(today.minusDays(2).atStartOfDay(zone).toInstant(), d3.second)

        val d2 = memoryTimeRange("前天聊了什么", now, zone)
        assertNotNull(d2)
        assertEquals(today.minusDays(2).atStartOfDay(zone).toInstant(), d2!!.first)

        val recent3 = memoryTimeRange("近三天有没有什么没完成的事情", now, zone)
        assertNotNull(recent3)
        assertEquals(today.minusDays(3).atStartOfDay(zone).toInstant(), recent3!!.first)
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant(), recent3.second)

        assertTrue(isMemoryPeriodOverview("你还记得我们昨天有没有什么没有完成的事情吗？"))
        val budgetYesterday = PromptContextPolicy.forRequest(
            "后台主动感知",
            UnifiedMemoryRequest(currentInput = "你还记得我们昨天有没有什么没有完成的事情吗？"),
            fullCharacterDecision = true,
        )
        assertTrue(budgetYesterday.precise)
        // Deep-memory attention still deepens automatic retrieval, not a second tool round.
        val scores = com.jiacimu.lulu.ai.ToolDecision.materialQuestions.keys.associate { "material_$it" to 0.10 } + mapOf(
            "cognition_deliberation" to 0.30,
            "cognition_deep_memory" to 0.72,
            "cognition_affect_salience" to 0.25,
            "cognition_spontaneous_chat" to 0.20,
            "cognition_temporal_horizon" to 0.20,
            "cognition_model_update" to 0.20,
            "recall_memory" to 0.10,
            "web_search" to 0.10,
        )
        val routed = com.jiacimu.lulu.ai.ToolDecision.routeFromScores(
            scores, setOf("recall_memory", "web_search"), emptyList(),
        )
        assertFalse("recall_memory" in routed.tools)
        assertTrue(routed.wantsDeepMemory)
    }

    @Test fun rawTimelineRecallFindsConcreteObjectsAndCoversFullYesterday() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-12-01T04:00:00Z")
        val yesterdayStart = LocalDate.of(2026, 11, 30).atStartOfDay(zone).toInstant()
        val events = (0 until 24).map { hour ->
            SharedTimelineEvent(
                id = "ev-y-$hour",
                characterId = "role-mem",
                channel = "私聊",
                speaker = "用户",
                content = if (hour == 19) "晚上那顿火锅太辣了，顺便说好明天修卧室电风扇还没修"
                else "昨天第${hour}小时的普通闲聊内容",
                occurredAt = yesterdayStart.plusSeconds(hour * 3600L + 600L),
                evidenceKind = EventEvidenceKind.UserStatement,
            )
        }

        // Concrete object query ("之前那个电风扇") hits even with filler words around it.
        val fanHits = RawTimelineMemoryRecall.find("你还记得之前那个电风扇吗？", events, limit = 8, now = now, zone = zone)
        assertTrue(fanHits.any { it.id == "ev-y-19" })

        // Concrete 2-char object ("之前那顿饭" / "火锅") hits without failing minOf(2, terms.size).
        val mealHits = RawTimelineMemoryRecall.find("你还记得之前那顿火锅吗？", events, limit = 8, now = now, zone = zone)
        assertTrue(mealHits.any { it.id == "ev-y-19" })

        // Yesterday overview spans up to 12 chronological slices across the full day.
        val yesterdayHits = RawTimelineMemoryRecall.find(
            "你还记得我们昨天有没有什么没有完成的事情吗？", events, limit = 16, now = now, zone = zone,
        )
        assertTrue(yesterdayHits.size >= 12)
        val distinctHours = yesterdayHits.map { it.occurredAt.atZone(zone).hour }.toSet()
        assertTrue("Expected broad multi-slice coverage across yesterday, got $distinctHours", distinctHours.size >= 10)
    }

    @Test fun recallMemoryToolSearchesDateObjectsGraphAndRespectsIsolationAndDeletion() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val roleA = "recall-tool-role-a"
        val roleB = "recall-tool-role-b"
        val now = Instant.parse("2026-12-01T04:00:00Z")
        val zone = ZoneId.of("Asia/Shanghai")
        val yesterday = LocalDate.of(2026, 11, 30).atTime(20, 0).atZone(zone).toInstant()
        LuluRepositories.initialize(context)
        CharacterLifeStore.initialize(context)
        SharedExperienceTimeline.initialize(context)

        SharedExperienceTimeline.record(
            eventId = "rm-ev-1", characterId = roleA, channel = "私聊", speaker = "用户",
            content = "昨天晚上吃完那顿潮汕牛肉火锅，说好这周去买新电风扇还没买",
            occurredAt = yesterday, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement,
        )
        SharedExperienceTimeline.record(
            eventId = "rm-ev-2", characterId = roleA, channel = "私聊", speaker = "用户",
            content = "电风扇坏掉那天屋里特别闷，决定周末一起逛家电",
            occurredAt = yesterday.minusSeconds(3600), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement,
        )
        val mem1 = MemoryEntry(
            id = "rm-mem-1", characterId = roleA,
            content = "昨晚一起吃了潮汕牛肉火锅，约定买新电风扇（尚未完成）",
            kind = MemoryKind.Timeline, source = "timeline-events:rm-ev-1",
            occurredAt = yesterday, createdAt = yesterday, strength = 8,
            pinned = false, canRecallProactively = true,
            subject = "电风扇", slot = "未完成计划",
        )
        val mem2 = MemoryEntry(
            id = "rm-mem-2", characterId = roleA,
            content = "卧室电风扇坏了导致闷热，打算周末逛家电",
            kind = MemoryKind.Fact, source = "timeline-events:rm-ev-2",
            occurredAt = yesterday.minusSeconds(3600), createdAt = yesterday.minusSeconds(3600), strength = 7,
            pinned = false, canRecallProactively = true,
            subject = "电风扇", slot = "故障状态",
        )
        val previousMemories = LuluRepositories.memory.snapshot(roleA)
        try {
            LuluRepositories.memory.replaceAll(listOf(mem1, mem2))

            val cap = CapabilityRegistry.find("recall_memory")
            assertNotNull(cap)
            assertTrue(cap!!.retired)
            assertFalse(CapabilityRegistry.canChoose("recall_memory"))
            assertFalse(CapabilityRegistry.allows(context, roleA, cap, false))
            assertFalse("recall_memory" in SearchReceiptFeedback.resultTools)
            assertFalse(CompanionActionRuntime.capabilityContext(context, roleA).contains("recall_memory"))

            val rootA = JSONObject()
            // 1. Date browse ("yesterday") returns both memory summary & raw timeline event.
            val (byDate, _) = PersonalMemoryRecall.recallActive(
                roleA, rootA, JSONObject().put("dateRange", "yesterday"), now = now, zone = zone,
            )
            assertTrue(byDate.optBoolean("success"))
            assertTrue(byDate.toString().contains("潮汕牛肉火锅"))
            assertTrue(byDate.optJSONArray("rawEvents")!!.length() >= 1)

            // 2. Concrete object search ("电风扇") + deep read with graph neighbor expansion.
            val (byId, changed) = PersonalMemoryRecall.recallActive(
                roleA, rootA, JSONObject().put("memoryId", "rm-mem-1"), now = now, zone = zone,
            )
            assertTrue(changed)
            assertTrue(byId.optBoolean("success"))
            assertTrue(byId.optJSONArray("linkedMemories").toString().contains("rm-mem-2"))

            // 3. Role B isolation.
            val (otherRole, _) = PersonalMemoryRecall.recallActive(
                roleB, JSONObject(), JSONObject().put("query", "电风扇"), now = now, zone = zone,
            )
            assertEquals(0, otherRole.optJSONArray("memories")!!.length())
            assertEquals(0, otherRole.optJSONArray("rawEvents")!!.length())

            // 4. Versioned feedback respects source deletion.
            val (memRefs, evRefs) = PersonalMemoryRecall.recallReceiptRefs(roleA, byDate)
            val receipt = JSONObject().put("memoryRefs", memRefs).put("eventRefs", evRefs)
            assertTrue(PersonalMemoryRecall.recallFeedback(roleA, receipt).contains("潮汕牛肉火锅"))
            SharedExperienceTimeline.deleteEvent("rm-ev-1")
            assertFalse(PersonalMemoryRecall.recallFeedback(roleA, receipt).contains("昨天晚上吃完那顿潮汕牛肉火锅"))
        } finally {
            SharedExperienceTimeline.deleteEvent("rm-ev-1")
            SharedExperienceTimeline.deleteEvent("rm-ev-2")
            LuluRepositories.memory.replaceAll(previousMemories)
        }
    }
}
