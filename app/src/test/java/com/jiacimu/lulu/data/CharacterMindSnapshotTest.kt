package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterMindSnapshotTest {

    private fun start() {
        val context = RuntimeEnvironment.getApplication() as Context
        CharacterInnerLifeStore.initialize(context)
        CommitmentTaskStore.initialize(context)
        CharacterMindSnapshot.clear()
    }

    @Test
    fun snapshotKeepsAuthoredVoiceAndRealDutyWithoutClaimingCompletion() {
        start()
        val role = "mind-snapshot-role-a"
        val now = Instant.parse("2026-12-02T13:00:00Z")
        CharacterInnerLifeStore.recordInnerVoice(role, "voice-1", "有点担心她今天没好好吃饭。", now.minusSeconds(600))
        CommitmentTaskStore.save(
            CommitmentTask(
                characterId = role, goal = "提醒主人按时吃饭",
                status = CommitmentTaskStatus.WaitingForFeedback, dueAt = now.minusSeconds(1800),
                lastActionResult = "已发出提醒消息，用户未回执",
            ),
        )
        val text = CharacterMindSnapshot.promptSection(role, now)
        assertTrue(text.contains("统一心智快照"))
        assertTrue(text.contains("有点担心她今天没好好吃饭。"))
        assertTrue(text.contains("提醒主人按时吃饭"))
        assertTrue(text.contains("结果仍待核实"))
        assertTrue(text.contains("已发出提醒消息，用户未回执"))
    }

    @Test
    fun snapshotRecomputesWhenInnerLifeChangesInsteadOfServingStaleFeelings() {
        start()
        val role = "mind-snapshot-role-b"
        val now = Instant.parse("2026-12-02T13:00:00Z")
        CharacterMindSnapshot.promptSection(role, now)
        CharacterInnerLifeStore.recordInnerVoice(role, "voice-2", "新产生的一句心声", now.plusSeconds(1))
        val second = CharacterMindSnapshot.promptSection(role, now.plusSeconds(2))
        assertTrue(second.contains("新产生的一句心声"))
    }

    @Test
    fun budgetCapSaysWithheldIsNotAbsent() {
        start()
        val role = "mind-snapshot-role-c"
        val now = Instant.parse("2026-12-02T13:00:00Z")
        repeat(3) { index ->
            CharacterInnerLifeStore.recordInnerVoice(role, "voice-c-$index", "第${index}句比较长的真实心声内容用来撑开预算", now.minusSeconds(index.toLong()))
        }
        val text = CharacterMindSnapshot.promptSection(role, now, budget = 260)
        assertTrue(text.contains("不是不存在"))
    }

    @Test
    fun preciseAttentionTurnsBypassTheSnapshotCopy() {
        start()
        val role = "mind-snapshot-role-d"
        val now = Instant.parse("2026-12-02T13:00:00Z")
        val text = CharacterMindSnapshot.promptSection(role, now, attention = setOf("私人念头:thought:none"))
        assertTrue(text.contains("统一心智快照"))
    }

    @Test
    fun otherRoleUpdatesDoNotChangeThisRolesRevision() {
        start()
        val a = "mind-snapshot-isolation-a"
        val b = "mind-snapshot-isolation-b"
        val now = Instant.parse("2026-12-03T13:00:00Z")
        CharacterInnerLifeStore.clear(a)
        CharacterInnerLifeStore.clear(b)
        val before = CharacterInnerLifeStore.revisionFor(a)
        CharacterInnerLifeStore.recordInnerVoice(b, "revision-b", "另一个角色的新心声", now)
        assertEquals(before, CharacterInnerLifeStore.revisionFor(a))
        assertFalse(CharacterMindSnapshot.promptSection(a, now).contains("另一个角色的新心声"))
        CharacterInnerLifeStore.recordInnerVoice(a, "revision-a", "自己的新心声", now)
        assertTrue(CharacterInnerLifeStore.revisionFor(a) > before)
        assertTrue(CharacterMindSnapshot.promptSection(a, now).contains("自己的新心声"))
    }

    @Test
    fun deadlineInvalidatesCachedDutyWithinSameMinute() {
        start()
        val role = "mind-snapshot-deadline"
        val now = Instant.parse("2026-12-03T13:00:05Z")
        CommitmentTaskStore.save(CommitmentTask(
            characterId = role, goal = "确认约定的实际结果",
            status = CommitmentTaskStatus.Scheduled, dueAt = now.plusSeconds(10)))
        val before = CharacterMindSnapshot.promptSection(role, now)
        assertFalse(before.contains("结果仍待核实，不能当成已完成"))
        val after = CharacterMindSnapshot.promptSection(role, now.plusSeconds(15))
        assertTrue(after.contains("结果仍待核实，不能当成已完成"))
    }


    @Test fun cachedMindRecallsAnOtherwiseUnfocusedWishFromTheCurrentTopic() {
        val now = Instant.parse("2026-10-26T12:00:00Z")
        val motives = JSONArray()
        repeat(20) { index -> motives.put(JSONObject().put("id", "wish-$index")
            .put("aim", "独立计划编号${index}").put("status", "active")) }
        val ordinary = CharacterMotiveState.workingSet(motives, now)
        val hidden = CharacterMotiveState.active(motives).first { it !in ordinary }
        hidden.put("waitingFor", "再次聊到海边灯塔时")
            .put("nextStep", "考虑分享那张尚未发出的灯塔速写")
        val root = JSONObject().put("motives", motives)
        val before = root.toString()
        val cue = CharacterMindSnapshot.relevantMotiveDetails(root, now, "当前输入：海边灯塔的灯又亮了")
        assertTrue(cue.contains(hidden.optString("id")))
        assertTrue(cue.contains("联想不是条件已达成"))
        assertTrue(CharacterMindSnapshot.relevantMotiveDetails(root, now, "火星陨石").isBlank())
        assertEquals(before, root.toString())
        hidden.put("status", "released")
        assertFalse(CharacterMindSnapshot.relevantMotiveDetails(root, now, "海边灯塔")
            .contains(hidden.optString("id")))
    }
}
