package com.jiacimu.lulu.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.runBlocking
import androidx.work.Configuration
import androidx.work.WorkManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class RoleScheduleOccurrenceTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val schedule = RoleDayScheduleStore
    private var role = "fixture-${UUID.randomUUID()}"
    private val due = Instant.now()
    private val tool = "get_battery"
    private val jobs get() = WorkManager.getInstance(app)

    @Before fun prepare() {
        if (runCatching { jobs }.isFailure) WorkManager.initialize(app, Configuration.Builder().build())
    }

    @org.junit.After fun finish() {
        schedule.clearCharacter(app, role)
        MemoryTestEnvironment.release()
    }

    private fun plan(repeat: String = "once", action: String = tool) = schedule.arrange(
        app, role, "查看状态", "想核实当时的设备状态", due, due.minusSeconds(300),
        activityAction = action, repeat = repeat)

    private fun pending(plan: RoleDayPlan) = jobs.getWorkInfosForUniqueWork("role-own-plan-${plan.id}")
        .get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }.map { it.id }

    private fun atStart(plan: RoleDayPlan, at: Instant = plan.dueAt.plusSeconds(1)): JSONObject {
        val args = JSONObject().put("planId", plan.id).put("rescheduleCount", 999)
        val selected = requireNotNull(schedule.planForExecution(app, role, plan.id, plan.activityAction, args, at))
        return JSONObject().put("characterId", role).put("planId", plan.id)
            .put("startedAt", at.toString()).also { schedule.stampOccurrence(it, selected) }
    }

    private fun deliver(plan: RoleDayPlan, execution: JSONObject, at: Instant = plan.dueAt.plusSeconds(120)) =
        schedule.completeFromReceipt(app, role, plan.id, plan.activityAction, "fixture-evidence", "合成回执",
            at, null, JSONObject(execution.toString()))

    @Test fun sameDueAfterTwoEditsCannotBorrowAnOlderActionOrItsRetry() {
        val old = plan()
        val sent = atStart(old)
        assertEquals(0, sent.getJSONObject("planOccurrence").getInt("rescheduleCount"))
        // A device clock correction puts the original wall-clock slot back in the future.
        val back = due.minusSeconds(600)
        schedule.reschedule(app, role, old.id, due.plusSeconds(600), "改约", back)
        val changed = schedule.reschedule(app, role, old.id, due, "改回原时刻", back.plusSeconds(5))
        assertEquals(2, changed.rescheduleCount)
        val wake = pending(old).single()
        assertFalse(deliver(old, sent))
        assertNull(schedule.planForExecution(app, role, old.id, tool, JSONObject(), due.plusSeconds(1),
            previousExecution = sent))
        assertFalse(deliver(old, JSONObject().put("planId", old.id)))
        assertFalse(deliver(old, JSONObject().put("planId", old.id)
            .put("characterId", role).put("expectedPlanDueAt", due.toString())))
        assertEquals(listOf(wake), pending(old))
        assertEquals(changed, schedule.storedPlans(app, role).single())
        val actual = atStart(changed)
        assertTrue(deliver(changed, actual))
        assertEquals("completed", schedule.storedPlans(app, role).single().status)
        assertFalse(deliver(changed, actual))
    }

    @Test fun dailyRollRetainsOnlyItsOwnReceiptAndWake() {
        val current = plan("daily")
        val old = atStart(current)
        val tomorrow = due.plusSeconds(86400)
        assertTrue(deliver(current, old))
        val next = schedule.storedPlans(app, role).single()
        assertEquals(tomorrow, next.dueAt)
        val wakes = pending(next)
        assertTrue(wakes.isNotEmpty())
        val delivered = tomorrow.plusSeconds(5)
        assertFalse(deliver(current, old, delivered))
        assertFalse(deliver(current, JSONObject().put("planId", current.id), delivered))
        assertEquals(next, schedule.storedPlans(app, role).single())
        assertEquals(wakes, pending(next))
        assertTrue(deliver(next, atStart(next), delivered))
        assertEquals(tomorrow.plusSeconds(86400), schedule.storedPlans(app, role).single().dueAt)
    }

    @Test fun historicalDailyReceiptNeedsItsExactUnmodifiedOriginalSlot() {
        val current = plan("daily")
        val legacy = JSONObject().put("characterId", role).put("planId", current.id)
            .put("startedAt", due.plusSeconds(1).toString())
        assertFalse(deliver(current, legacy))
        legacy.put("expectedPlanDueAt", due.toString())
        assertTrue(deliver(current, legacy))
        val next = schedule.storedPlans(app, role).single()
        assertFalse(deliver(next, legacy, next.dueAt.plusSeconds(120)))
        assertEquals(next, schedule.storedPlans(app, role).single())
    }

    @Test fun deferredObservationCannotSettleRevisedOrCancelledPlan() {
        val current = plan(action = "capture_screen")
        val old = atStart(current)
        val changed = schedule.reschedule(app, role, current.id, due.plusSeconds(90), "换个时间",
            due.plusSeconds(5))
        val wake = pending(current).single()
        assertFalse(deliver(current, old))
        assertEquals(changed, schedule.storedPlans(app, role).single())
        assertEquals(listOf(wake), pending(current))
        val inFlight = atStart(changed)
        assertTrue(schedule.cancel(app, role, current.id, "本人取消", due.plusSeconds(94)))
        assertFalse(deliver(changed, inFlight))
        assertEquals("cancelled", schedule.storedPlans(app, role).single().status)
        assertTrue(pending(current).isEmpty())
    }

    @Test fun oldUnchangedOneShotRemainsReadableButBrokenOrForeignStampCannotDowngrade() {
        val current = plan()
        val legacy = JSONObject().put("planId", current.id)
        assertFalse(deliver(current, atStart(current).put("characterId", "someone-else")))
        assertFalse(deliver(current, atStart(current).put("planId", "another")))
        assertFalse(deliver(current, atStart(current).put("planOccurrence", JSONObject())))
        assertFalse(deliver(current, atStart(current).put("planOccurrence", JSONObject.NULL)))
        assertFalse(deliver(current, atStart(current).put("expectedPlanDueAt", due.minusSeconds(10).toString())))
        assertFalse(deliver(current, JSONObject(legacy.toString()).put("startedAt", due.minusSeconds(1).toString())))
        assertEquals(current, schedule.storedPlans(app, role).single())
        assertTrue(deliver(current, legacy))
    }

    /** A synthetic sticky battery reply exercises the real router, its durable
     * request ledger and projection. No device or model is contacted. */
    private suspend fun routedRead(change: String) {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CharacterLifeStore.initialize(app)
        role = MigratedDomainStores.characters.create("日程回执测试").characterId
        val at = Instant.now().minusSeconds(180)
        val initial = schedule.arrange(app, role, "核实电量", "看看设备的电量", at,
            at.minusSeconds(3600), activityAction = tool)
        val requests = app.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE)
        var calls = 0
        val request = "read-$role"
        val args = JSONObject().put("planId", initial.id)
            .put("planOccurrence", JSONObject().put("rescheduleCount", 2).put("dueAt", at.toString()))
        val receiptAtEntry = "tool-$role-$request"
        val delegate = object : ContextWrapper(app) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
                if (receiver != null || !filter.hasAction(Intent.ACTION_BATTERY_CHANGED))
                    return super.registerReceiver(receiver, filter)
                calls++
                // The call has passed preflight. Use a controlled calendar backstep
                // to place the revised time before the result without a real delay.
                if (change == "cancel") {
                    check(schedule.cancel(app, role, initial.id, "本人停止", at.plusSeconds(5)))
                } else if (change == "later" || change == "back") {
                    schedule.reschedule(app, role, initial.id, at.plusSeconds(90), "改约",
                        at.plusSeconds(5), expectedDueAt = at)
                    if (change == "back")
                        schedule.reschedule(app, role, initial.id, at, "恢复原时间",
                            at.minusSeconds(3600), expectedDueAt = at.plusSeconds(90))
                }
                return Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, 57)
                    .putExtra(BatteryManager.EXTRA_SCALE, 100)
            }
        }
        suspend fun invoke() = JSONObject(ToolRouter.execute(delegate, role, tool, args,
            requestId = request, userRequested = true))
        val result = invoke()
        assertTrue(result.toString(), result.optBoolean("success"))
        val saved = requireNotNull(requests.getString("$role:$request", null))
        val record = JSONObject(saved)
        val expected = when (change) {
            "cancel" -> "cancelled"
            "none" -> "completed"
            else -> "planned"
        }
        val current = schedule.storedPlans(app, role).single()
        assertEquals(expected, current.status)
        assertEquals(if (change == "later") at.plusSeconds(90) else at, current.dueAt)
        val wake = pending(current)
        assertEquals(if (expected == "planned") 1 else 0, wake.size)
        assertEquals(if (expected == "completed") receiptAtEntry else "", current.resultEvidenceId)
        assertEquals("", record.getString("expectedPlanDueAt"))
        val stamp = record.getJSONObject("planOccurrence")
        assertEquals(0, stamp.getInt("rescheduleCount"))
        assertEquals(at.toString(), stamp.getString("dueAt"))
        assertTrue(invoke().optBoolean("replayedHistoricalReceipt"))
        assertEquals(1, calls)
        assertEquals(saved, requests.getString("$role:$request", null))
        assertEquals(current, schedule.storedPlans(app, role).single())
        assertEquals(wake, pending(current))
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf(receiptAtEntry)).size)
        if (change == "back") {
            // Same preflight, but the process died before the actual read.
            val retry = "interrupted-$request"
            val unfinished = JSONObject(saved).put("status", "running").put("requestId", retry).apply {
                remove("result")
                remove("finishedAt")
            }.toString()
            check(requests.edit().putString("$role:$retry", unfinished).commit())
            assertFalse(JSONObject(ToolRouter.execute(delegate, role, tool, args,
                requestId = retry, userRequested = true)).optBoolean("success"))
            assertEquals(1, calls)
            assertEquals(unfinished, requests.getString("$role:$retry", null))
            assertEquals(current, schedule.storedPlans(app, role).single())
            assertEquals(wake, pending(current))
        }
    }

    @Test fun verifiedActionAndReplaySettleTheSameSingleSlotOnly() = runBlocking { routedRead("none") }
    @Test fun lateSuccessRemainsHistoryWithoutCancellingALaterWake() = runBlocking { routedRead("later") }
    @Test fun forgedModelCountersCannotMakeAnOldResultSettleAnEditedBackSlot() = runBlocking { routedRead("back") }
    @Test fun userCancellationWinsAgainstLaterSuccessAndReplay() = runBlocking { routedRead("cancel") }

    @Test fun lowerLevelEffectCannotCloseACalendarRevisionEditedDuringCommit() = runBlocking {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CharacterLifeStore.initialize(app)
        MomentsStore.initialize(app)
        role = MigratedDomainStores.characters.create("日程独立动作测试").characterId
        val plan = plan(action = "publish_moment")
        val oldExecution = atStart(plan)
        var edited = false
        val host = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != "lulu_role_day_plans_v1") return delegate
                return object : SharedPreferences by delegate {
                    override fun getString(key: String?, defValue: String?): String? {
                        // Force a time correction and an A -> B -> A edit between
                        // the local effect and the first subsequent schedule read.
                        if (key == "plans" && !edited &&
                            MomentsStore.posts.value.any { it.authorCharacterId == role }) {
                            edited = true
                            schedule.reschedule(app, role, plan.id, due.plusSeconds(60), "改约",
                                due.minusSeconds(600))
                            schedule.reschedule(app, role, plan.id, due, "恢复原时间",
                                due.minusSeconds(300))
                        }
                        return delegate.getString(key, defValue)
                    }
                }
            }
        }
        val result = CompanionActionRuntime.execute(host, role, "publish_moment",
            JSONObject().put("planId", plan.id).put("text", "合成日程回执"),
            now = due.plusSeconds(1), requestPeerReview = false)
        assertTrue(result.summary, result.success)
        assertTrue(edited)
        val after = schedule.storedPlans(app, role).single()
        assertEquals(2, after.rescheduleCount)
        assertEquals("planned", after.status)
        assertTrue(after.resultEvidenceId.isBlank())
        assertEquals(1, pending(after).size)
        assertEquals(1, MomentsStore.posts.value.count { it.authorCharacterId == role })

        // Also reject a stale handoff between router preflight and this local executor.
        val args = JSONObject().put("planId", plan.id).put("text", "合成新一轮回执")
        val stale = CompanionActionRuntime.executeBound(app, role, "publish_moment", args,
            now = due.plusSeconds(2), selfInitiatedLifeTurn = false, requestPeerReview = false,
            unavailableEventIds = emptySet(), planExecution = oldExecution)
        assertFalse(stale.success)
        assertEquals(1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        assertEquals(after, schedule.storedPlans(app, role).single())
        val actual = CompanionActionRuntime.execute(app, role, "publish_moment", args,
            now = due.plusSeconds(3), requestPeerReview = false)
        assertTrue(actual.summary, actual.success)
        val finished = schedule.storedPlans(app, role).single()
        assertEquals("completed", finished.status)
        assertEquals(actual.evidenceId, finished.resultEvidenceId)
        assertEquals(2, MomentsStore.posts.value.count { it.authorCharacterId == role })
    }
}
