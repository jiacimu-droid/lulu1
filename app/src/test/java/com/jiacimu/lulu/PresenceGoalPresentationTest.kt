package com.jiacimu.lulu

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PresenceGoalPresentationTest {
    private val now = Instant.parse("2026-11-26T01:00:00Z")
    @Test fun responsibilityIsVisibleEvenWithoutAnAutonomousMotive() {
        val task = com.jiacimu.lulu.data.CommitmentTask(id = "duty", characterId = "r",
            goal = "监督实际休息", completionCondition = "有真实效果反馈",
            status = com.jiacimu.lulu.data.CommitmentTaskStatus.WaitingForFeedback,
            dueAt = now.minusSeconds(7200), lastActionResult = "已经提醒")
        val view = PresenceGoalPresentation.read(JSONObject(), null, now, tasks = listOf(task))
        assertEquals(0, view.activeCount)
        assertEquals("duty", view.responsibilities.single().id)
        assertEquals("已尝试 · 效果待核实", view.responsibilities.single().status)
        assertTrue(view.responsibilities.single().lines.any { it.contains("已经提醒") })
        assertTrue(view.responsibilities.single().lines.any { it.contains("暂无独立安排") })
    }

    @Test fun oldUnverifiedResponsibilitiesStayCurrentAndOnlyResolvedTasksEnterHistory() {
        val template = com.jiacimu.lulu.data.CommitmentTask(id = "old", characterId = "r",
            goal = "叫醒", status = com.jiacimu.lulu.data.CommitmentTaskStatus.WaitingForFeedback,
            dueAt = now.minusSeconds(86400), nextCheckAt = now.plusSeconds(60))
        val tasks = listOf(template, template.copy(id = "done",
            status = com.jiacimu.lulu.data.CommitmentTaskStatus.Completed),
            template.copy(id = "recent", dueAt = now.minusSeconds(25 * 60)),
            template.copy(id = "unverified-wake", dueAt = now.minusSeconds(30 * 60)),
            template.copy(id = "cancelled", status = com.jiacimu.lulu.data.CommitmentTaskStatus.Cancelled),
            template.copy(id = "ongoing", dueAt = null),
            template.copy(id = "future", dueAt = now.plusSeconds(3600)))
        val view = PresenceGoalPresentation.read(JSONObject(), null, now, tasks = tasks)
        assertEquals(setOf("old", "unverified-wake", "recent", "ongoing", "future"),
            view.responsibilities.map { it.id }.toSet())
        listOf("old", "unverified-wake").forEach { id ->
            val row = view.responsibilities.single { it.id == id }
            assertEquals("已尝试 · 效果待核实", row.status)
            assertTrue(row.lines.any { it.startsWith("结果复查：") && !it.contains("暂无独立安排") })
        }
        assertEquals(mapOf("done" to "已确认完成", "cancelled" to "已取消"),
            view.responsibilityHistory.associate { it.id to it.status })
    }

    @Test fun concernsNeverMasqueradeAsGoalsAndEmptyStateIsExplicit() {
        val mind = JSONObject().put("openConcerns", JSONArray().put(JSONObject().put("focus", "想确认效果")))
        val view = PresenceGoalPresentation.read(mind, null, now)
        assertEquals(0, view.activeCount)
        assertEquals(0, view.pausedCount)
        assertTrue(view.history.isEmpty())
    }
    @Test fun sameTitleGoalsStayDistinctAndOnlyEvidenceStatusIsShownAsAchieved() {
        fun goal(id: String, status: String) = JSONObject().put("id", id)
            .put("aim", "取得实际结果").put("status", status)
        val active = goal("a", "waiting_feedback").put("successCondition", "实际效果已确认")
            .put("reviewEverySeconds", 60).put("reviewUntil", now.plusSeconds(600).toString())
            .put("attentionReviewAt", now.plusSeconds(60).toString())
            .put("outcomes", JSONArray().put(JSONObject().put("success", true).put("summary", "发送成功")))
        val mind = JSONObject().put("motives", JSONArray().put(active).put(goal("b", "active"))
            .put(goal("c", "paused")).put(goal("d", "achieved")).put(goal("e", "released")))
        val original = mind.toString()
        val view = PresenceGoalPresentation.read(mind, null, now, ZoneId.of("UTC"))
        assertEquals(2, view.activeCount)
        assertEquals(1, view.pausedCount)
        assertEquals(setOf("a", "b", "c"), view.current.map { it.id }.toSet())
        val row = view.current.single { it.id == "a" }
        assertEquals("等待实际效果", row.status)
        assertTrue(row.lines.any { it.contains("每60秒") })
        assertTrue(row.lines.any { it.contains("01:01:00") })
        assertTrue(row.lines.any { it.contains("发送成功") })
        assertEquals(setOf("已确认达成", "本人已放下"), view.history.map { it.status }.toSet())
        assertEquals(original, mind.toString())
    }
}
