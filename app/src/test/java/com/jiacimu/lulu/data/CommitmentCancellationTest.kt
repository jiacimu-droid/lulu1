package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.PresenceGoalPresentation
import com.jiacimu.lulu.system.LuluAlarmSystem
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentCancellationTest {
    private lateinit var app: Context
    private lateinit var role: String
    private val store = CommitmentTaskStore
    private val chat get() = MigratedDomainStores.chat
    private val due get() = Instant.now().plusSeconds(3600)

    private fun reload() {
        store.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(store, null)
        store.initialize(app)
    }

    @Before fun before() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        role = MigratedDomainStores.characters.create("本地取消回归", "合成数据").characterId
        LuluAlarmSystem.initialize(app)
        reload()
    }

    @After fun after() {
        store.clearCharacter(role)
        MemoryTestEnvironment.release()
    }

    private fun duty() = store.save(CommitmentTask(characterId = role, goal = "监督今晚复习",
        dueAt = due, status = CommitmentTaskStatus.WaitingForFeedback,
        sourceEventIds = listOf("creation"), lastActionResult = "已尝试提醒，尚未核实"))

    @Test fun userQuoteMustMatchThisUnchangedTurnAndCannotDropANegation() = runBlocking {
        val task = duty()
        val room = chat.ensureConversation(role, "本地测试")
        val old = chat.sendUserMessage(room.id, "取消复习")
        val message = chat.sendUserMessage(room.id, "不要取消复习")
        val ids = listOf(message.id)
        val evidence = SharedExperienceTimeline.eventsByIds(role, ids)
        val view = CommitmentProofView(listOf(task), evidence)
        val draft = CommitmentTaskDraft("cancel", task.goal, targetTaskId = task.id,
            cancelBy = "user", evidenceQuote = old.content)
        suspend fun rejected(d: CommitmentTaskDraft, snapshot: CommitmentProofView = view) {
            val result = applyCommitmentCancellation(role, "turn", ids, d, snapshot)
            assertNull(result.appliedTaskId)
            assertEquals(task, store.active(role).single())
        }
        rejected(draft)
        rejected(draft.copy(cancelBy = null, verificationReason = "缺少来源"))
        rejected(draft.copy(cancelBy = "unknown"))
        rejected(draft.copy(cancelBy = "character", verificationReason = " "))
        assertTrue(chat.editMessage(message.id, old.content))
        rejected(draft) // text now matches, but this was not the model's input
        val edited = SharedExperienceTimeline.eventsByIds(role, ids)
        rejected(draft, CommitmentProofView(listOf(task), edited, ids.toSet()))
        assertTrue(chat.deleteMessage(message.id))
        rejected(draft, CommitmentProofView(listOf(task), edited))
    }

    @Test fun staleRoleOrUiDecisionCannotOverwriteAReplacementWithTheSameRevision() = runBlocking {
        val initial = duty()
        val view = CommitmentProofView(listOf(initial), emptyList())
        val current = store.save(initial.copy(goal = "已更正的独立责任"))
        assertEquals(initial.revision, current.revision)
        val draft = CommitmentTaskDraft("cancel", initial.goal, targetTaskId = initial.id,
            cancelBy = "character", verificationReason = "原安排已改变")
        assertNull(applyCommitmentCancellation(role, "turn", emptyList(), draft, view).appliedTaskId)
        assertNull(store.cancelByUser(initial, "日程"))
        assertNull(applyCommitmentCancellation(role, "turn", emptyList(),
            draft.copy(dueAt = current.dueAt!!.plusSeconds(1)), null).appliedTaskId)
        val stopped = store.cancelByUser(current, "从日程取消约定")!!
        assertNull(store.cancelByUser(stopped, "第二次操作"))
        reload()
        val saved = store.snapshot(role).single()
        assertEquals(stopped, saved)
        assertEquals(CommitmentCancellation.Origin.UserControl, saved.cancellation?.origin)
        assertEquals(current.lastActionResult, saved.cancellation?.previousResult)
        assertEquals(current.sourceEventIds, saved.sourceEventIds)
        assertTrue(saved.completionEvidenceIds.isEmpty())
        assertEquals(CommitmentTaskStatus.Cancelled, saved.status)
    }

    @Test fun genericAlarmCancellationOnlyStopsOwnedStandaloneAlarms() {
        val at = due
        val task = duty()
        fun alarm(id: String, parent: String? = null) = LuluAlarmSystem.create(role, "合成", at,
            "合成闹钟", id = id, commitmentTaskId = parent).getOrThrow()
        val independent = alarm("independent")
        val bound = alarm("owned", task.id)
        val next = alarm("daily", task.id)
        val review = alarm("prior", task.id)
        val linked = store.save(task.copy(repeat = "daily", linkedAlarmId = bound.id,
            dailyNextDueAt = at, dailyNextAlarmId = next.id, dailyAttempts = listOf(
                DailyCommitmentAttempt(at.minusSeconds(86400), "WaitingForFeedback", "待核实", 1, review.id, at))))
        for (id in listOf(bound.id, next.id, review.id)) {
            assertFalse(store.cancelStandaloneAlarm(app, role, id))
            assertNotNull(LuluAlarmSystem.find(app, id))
        }
        assertEquals(linked, store.snapshot(role).single())
        assertFalse(store.cancelStandaloneAlarm(app, "other", independent.id))
        assertNotNull(store.cancelByUser(linked, "日程"))
        for (id in listOf(bound.id, next.id, review.id)) assertNull(LuluAlarmSystem.find(app, id))
        assertNotNull(LuluAlarmSystem.find(app, independent.id))
        assertTrue(store.cancelStandaloneAlarm(app, role, independent.id))
        assertFalse(store.cancelStandaloneAlarm(app, role, independent.id))
        val id = "tool-$role-test"
        val device = alarm(id, "tool-task-$id")
        val row = store.save(CommitmentTask(id = "tool-task-$id", characterId = role, goal = "独立闹钟",
            status = CommitmentTaskStatus.Scheduled, dueAt = device.triggerAt,
            deliveryAction = "alarm_only", linkedAlarmId = device.id))
        assertTrue(store.cancelStandaloneAlarm(app, role, id))
        assertNull(LuluAlarmSystem.find(app, id))
        assertEquals(CommitmentTaskStatus.Cancelled, store.snapshot(role).single { it.id == row.id }.status)
    }

    @Test fun oldAutomaticWordingIsPreservedOnDiskButNeverBlamesTheUserInHistory() {
        val oldSkip = "旧回执；主人取消本次；停止当次未执行的提醒和复查，不代表已履行；每日约定保留"
        val old = duty().copy(status = CommitmentTaskStatus.Cancelled, lastActionResult = "用户取消了约定",
            dailyAttempts = listOf(DailyCommitmentAttempt(due, DAILY_SKIP_STATUS, oldSkip, 1)))
        val encoded = encodeCommitmentTasks(listOf(old))
        val parsed = decodeCommitmentTasks(encoded).single()
        assertEquals(old, parsed)
        assertEquals(oldSkip, parsed.dailyAttempts.single().result)
        val rows = PresenceGoalPresentation.read(JSONObject(), null, Instant.now(), tasks = listOf(parsed))
            .responsibilityHistory
        assertEquals(setOf("已跳过本次", "已取消"), rows.map { it.status }.toSet())
        val text = rows.flatMap { it.lines }.joinToString()
        assertTrue(text.contains("旧回执"))
        assertTrue(text.contains("取消来源未记录"))
        assertFalse(text.contains("主人取消本次"))
        assertFalse(text.contains("用户取消了约定"))
        val malformed = JSONArray(encoded).getJSONObject(0).put("cancellation", JSONObject()
            .put("recordedAt", "invalid").put("origin", "Character"))
        assertEquals(old, decodeCommitmentTasks(JSONArray().put(malformed).toString()).single())
    }
}
