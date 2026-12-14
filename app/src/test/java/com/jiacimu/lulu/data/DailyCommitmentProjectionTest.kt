package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.PromptCacheSectionOrder
import com.jiacimu.lulu.ai.WorldBookWireBoundary
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DailyCommitmentProjectionTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }

    @Test fun onlyTheRecordedSourceCanQualifyTheResultEvenAtTheSameCacheKey() {
        val ordinary = SharedTimelineEvent("commitment:daily-history:habit:1", "r", "每日约定历史", "系统事实",
            "原时间=1970-01-01T00:00:00.001Z；状态=Completed；结果=已完成", Instant.ofEpochMilli(2),
            source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        val snapshot = ordinary.copy(source = "commitment-occurrence")
        val cache = BoundedMemorySearchTermCache()
        for (event in listOf(ordinary, snapshot, ordinary)) {
            val label = if (event == snapshot) "历史归档时判定，不代表现时有效" else "工具实际返回结果；成功或失败以结果字段为准"
            val expected = "[$label] ${event.content}"
            assertEquals(expected, event.evidenceContent)
            assertEquals(memorySearchTerms("${event.channel} ${event.speaker} $expected"), cache.eventEvidenceTerms(event))
            assertTrue(MemoryEvidenceSelection.compactContent(event).contains(expected))
        }
        assertEquals(ordinary.copy(evidenceKind = EventEvidenceKind.UserStatement).evidenceLabel,
            snapshot.copy(evidenceKind = EventEvidenceKind.UserStatement).evidenceLabel)
    }

    @Test fun withdrawnProofLeavesTheOriginalVerdictHistoricalInBothPromptOrders() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        LuluAiServices.initialize(context)
        MemoryModelRuntime.initialize(context)
        CommitmentTaskStore.initialize(context)
        val tick = Instant.ofEpochMilli(System.currentTimeMillis()).minusSeconds(180)
        // The previous round's live context has a 16-hour window; the audit can outlive it.
        for (hours in listOf(10L, 24L)) {
            val role = "daily-${UUID.randomUUID()}"
            val proof = "proof-$role"
            val due = tick.minusSeconds(hours * 3600)
            val task = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "每日复盘",
                repeat = "daily", dueAt = due, dailyNextAlarmId = "next-$role", dailyNextDueAt = tick,
                createdAt = due.minusSeconds(60), sourceEventIds = listOf("accepted-$role"),
                verificationMode = "subjective_report", status = CommitmentTaskStatus.WaitingForFeedback))
            SharedExperienceTimeline.record(proof, role, "电话", "本人", "本轮复盘真的做完了", due,
                triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
            val settled = CommitmentOutcomeVerification.settle(task, listOf(proof), "本人已确认本轮复盘做完了", null)
            assertTrue(settled.reason, settled.accepted)
            val live = requireNotNull(CommitmentTaskStore.claimAlarmExecution("next-$role", tick, tick))
            try {
                val past = live.dailyAttempts.single()
                assertEquals("Completed", past.status)
                val id = "commitment:daily-history:${task.id}:${past.dueAt.toEpochMilli()}"
                val raw = "原时间=${past.dueAt}；状态=${past.status}；结果=${past.result}"
                SharedExperienceTimeline.record(id, role, "每日约定历史", "系统事实", raw, tick.plusSeconds(1),
                    source = "commitment-occurrence", evidenceKind = EventEvidenceKind.ToolResult, triggerExtraction = false)
                CommitmentTaskStore.update(live.id) { it.copy(status = CommitmentTaskStatus.WaitingForFeedback) }
                SharedExperienceTimeline.deleteEvent(proof)
                val corrected = CommitmentTaskStore.snapshot(role).single().dailyAttempts.single()
                assertEquals("WaitingForFeedback", corrected.status)
                val memory = UnifiedMemoryOrchestrator.assemble(role, UnifiedMemoryRequest.legacy("复盘", ""), paidRanking = false)
                val audit = memory.recentEvents.single { it.id == id }
                assertEquals(raw, audit.content)
                assertEquals(tick.plusSeconds(1), audit.occurredAt)
                val labeled = "[历史归档时判定，不代表现时有效] $raw"
                val recalled = MemoryEvidenceSelection.render(listOf(audit), 700, zone = ZoneId.of("Asia/Shanghai")).text
                assertTrue(recalled, labeled in recalled)
                for (autonomous in listOf(false, true)) {
                    val working = MemoryWorkingSet.assemble(memory, emptyList(), emptyList(),
                        PromptContextBudget(96, 9000, 9000, 7000, true, true, 3000, false), "",
                        chronologicalOutput = autonomous)
                    val sections = PromptCacheSectionOrder.arrange(emptyList(), emptyList(), emptyList(),
                        listOf("未完成责任" to memory.activeTaskContext) + working.sections.toList(),
                        emptyList(), emptyList(), emptyList(), autonomousCacheOrder = autonomous)
                    val wire = WorldBookWireBoundary.project(sections).first.map { it.second }
                        .filter(String::isNotBlank).joinToString("\n\n")
                    assertTrue("mode=$autonomous lag=$hours", labeled in wire)
                    assertFalse("工具实际返回结果" in wire)
                    assertTrue("status=WaitingForFeedback" in wire)
                    assertEquals(hours == 10L, "上一轮原定时刻=$due；上一轮状态=WaitingForFeedback" in wire)
                    assertEquals(autonomous, wire.indexOf(labeled) < wire.indexOf("status=WaitingForFeedback"))
                }
            } finally {
                CommitmentTaskStore.finishAlarmExecution(live.id, live.executionToken)
                CommitmentTaskStore.remove(live.id)
            }
        }
    }
}
