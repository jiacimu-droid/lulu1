package com.jiacimu.lulu.data

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

/** Synthetic app prefs only: never initialize WorkManager, alarms or a role runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class NativePlanTransferTest {
    private val at = Instant.parse("2026-12-12T15:59:00Z") // 23:59 in Shanghai
    private val tomorrow = at.plusSeconds(86_400)
    private val plans = RoleDayScheduleStore
    private val tasks = CommitmentTaskStore
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val promise = CommitmentTask(
        id = "promise", characterId = "role", goal = "给你打电话提醒复习",
        deliveryAction = "start_call", dueAt = at, timezone = "Asia/Shanghai",
        status = CommitmentTaskStatus.Scheduled, linkedAlarmId = "registered",
        createdAt = at.minusSeconds(3600), lastActionResult = "preserved",
    )
    private val daily = RoleDayPlan(
        id = "slot", characterId = "role", title = "提醒你复习", intent = "今天留意复习情况",
        activityAction = "send_private_message", repeat = "daily", dueAt = tomorrow,
        createdAt = at.minusSeconds(7200),
    )

    private fun reload() {
        tasks.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        tasks.initialize(context)
    }

    @After fun release() {
        reset()
        listOf("prefs", "appContext").forEach { name ->
            tasks.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, null)
        }
    }

    @Before fun reset() {
        listOf("lulu_commitment_tasks", "lulu_role_day_plans_v1").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        reload()
    }

    private fun put(vararg values: RoleDayPlan) {
        plans.javaClass.getDeclaredMethod("persist", Context::class.java, List::class.java)
            .apply { isAccessible = true }.invoke(plans, context, values.toList())
    }

    private fun saved() = tasks.snapshot("role").single()
    private fun slots() = plans.storedPlans(context, "role")
    private fun inFlight() = listOf(
        promise.copy(status = CommitmentTaskStatus.Running, linkedAlarmId = null, executionToken = "token"),
        promise.copy(status = CommitmentTaskStatus.WaitingForFeedback, linkedAlarmId = null,
            lastAlarmReceivedAt = at),
    )

    @Test fun armedOnceAdoptsDailyExactlyOnceAndSurvivesReload() {
        val old = tasks.save(promise)
        val unrelated = daily.copy(id = "other", title = "读书", dueAt = tomorrow.plusSeconds(1800))
        put(daily, unrelated)
        assertTrue(plans.transferCurrentPlan(context, daily, old, null))
        assertFalse(plans.transferCurrentPlan(context, daily, old, null))
        reload()
        val accepted = saved()
        assertEquals(old.copy(repeat = "daily", revision = old.revision + 1L,
            updatedAt = accepted.updatedAt), accepted)
        assertEquals(listOf(unrelated), slots())
    }

    @Test fun runningAndWaitingOnceKeepTomorrowsPlanAndTheirExactLiveIdentity() {
        inFlight().forEach {
            val owner = tasks.save(it)
            put(daily)
            val retired = mutableListOf<RoleDayPlan>()
            plans.collectCoveredPlans(context, retired)
            assertTrue(retired.isEmpty())
            assertFalse(plans.transferCurrentPlan(context, daily, owner, tomorrow))
            reload()
            assertEquals(owner, saved())
            assertEquals(listOf(daily), slots())
        }
    }

    @Test fun onlyDueWorkerCanPassTodaysSlotWithoutInventingAnActionReceipt() {
        val slot = daily.copy(dueAt = at, status = "due", lastMutationRequestId = "decision")
        inFlight().forEach {
            val owner = tasks.save(it)
            put(slot)
            assertFalse(plans.transferCurrentPlan(context, slot, owner, null))
            assertFalse(plans.transferCurrentPlan(context, slot, owner, at.minusMillis(1)))
            assertTrue(plans.transferCurrentPlan(context, slot, owner, at.plusSeconds(100)))
            assertFalse(plans.transferCurrentPlan(context, slot, owner, at.plusSeconds(120)))
            reload()
            assertEquals(owner, saved())
            assertEquals(slot.copy(dueAt = tomorrow, status = "planned"), slots().single())
        }
    }

    @Test fun realExistingDailyOwnerDoesNotNeedARevisionBump() {
        (inFlight() + promise).forEach {
            val owner = tasks.save(it.copy(repeat = "daily"))
            put(daily)
            assertTrue(plans.transferCurrentPlan(context, daily, owner, null))
            reload()
            assertEquals(owner, saved())
            assertTrue(slots().isEmpty())
        }
    }

    @Test fun versionChangeIsNotAWriteEvenWhenTheNewRowWouldAlsoMatch() {
        val old = tasks.save(promise)
        put(daily)
        val changed = tasks.update(old.id) { it.copy(lastActionResult = "intervening") }!!
        assertFalse(plans.transferCurrentPlan(context, daily, old, null))
        reload()
        assertEquals(changed, saved())
        assertEquals(listOf(daily), slots())
    }

    @Test fun saveCanReplaceAnEntireTaskWithoutBumpingRevision() {
        val old = tasks.save(promise)
        put(daily)
        val replacement = tasks.save(old.copy(linkedAlarmId = "another-real-slot"))
        assertEquals(old.revision, replacement.revision)
        assertFalse(plans.transferCurrentPlan(context, daily, old, null))
        reload()
        assertEquals(replacement, saved())
        assertEquals(listOf(daily), slots())
    }

    @Test fun cancellationOrLossOfTheAlarmWinsOverAnAlreadyReadCandidate() {
        val old = tasks.save(promise)
        put(daily)
        val unarmed = tasks.save(old.copy(linkedAlarmId = null))
        assertFalse(plans.transferCurrentPlan(context, daily, old, null))
        assertFalse(plans.transferCurrentPlan(context, daily, unarmed, null))
        val cancelled = tasks.save(unarmed.copy(status = CommitmentTaskStatus.Cancelled))
        assertFalse(plans.transferCurrentPlan(context, daily, old, null))
        reload()
        assertEquals(cancelled, saved())
        assertEquals(listOf(daily), slots())
    }

    @Test fun laterPlanEditsCannotBeReplacedFromStaleSnapshot() {
        val owner = tasks.save(promise)
        listOf(daily.copy(lastMutationRequestId = "new"), daily.copy(originEvidenceRevision = 2),
            daily.copy(dueAt = at), daily.copy(status = "cancelled"), daily.copy(intent = "new"),
            daily.copy(lastWakeHandoffAt = at), daily.copy(activityArgs = "{\"changed\":true}"))
            .forEach { newer ->
                put(newer)
                assertFalse(plans.transferCurrentPlan(context, daily, owner, null))
                assertEquals(newer, slots().single())
                assertEquals(owner, saved())
            }
        put()
        assertFalse(plans.transferCurrentPlan(context, daily, owner, null))
        assertTrue(slots().isEmpty())
        assertEquals(owner, saved())
    }

    @Test fun linksToOtherActorsGoalsAndRealEvidenceBlockRemoval() {
        val owner = tasks.save(promise)
        listOf(daily.copy(targetCharacterId = "elsewhere"), daily.copy(locationCode = "park"),
            daily.copy(motiveId = "m"), daily.copy(commitmentTaskId = "another"),
            daily.copy(concernId = "concern"), daily.copy(resultEvidenceId = "actual"),
            daily.copy(resolvedAt = at), daily.copy(lastWakeHandoffAt = at),
            daily.copy(dueAt = tomorrow.plusSeconds(86_400)), daily.copy(dueAt = tomorrow.plusSeconds(30)),
            daily.copy(dueAt = at.minusSeconds(86_400))).forEach { independent ->
            put(independent)
            assertFalse(plans.transferCurrentPlan(context, independent, owner, null))
            assertEquals(independent, slots().single())
            assertEquals(owner, saved())
        }
    }

    @Test fun anOlderSlotCannotDisappearIntoARecurringTaskStartingLater() {
        val owner = tasks.save(promise.copy(repeat = "daily", dueAt = tomorrow, dailyBaseDueAt = at))
        for (repeat in listOf("daily", "once")) {
            val earlier = daily.copy(repeat = repeat, dueAt = at)
            put(earlier)
            assertFalse(plans.transferCurrentPlan(context, earlier, owner, null))
            assertEquals(listOf(earlier), slots())
        }
        assertEquals(owner, saved())
    }
}
