package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class RolePlanArgumentIdentityTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val schedule = RoleDayScheduleStore

    @Before fun prepareWorker() {
        if (runCatching { WorkManager.getInstance(app) }.isFailure)
            WorkManager.initialize(app, Configuration.Builder().build())
    }

    private fun pending(id: String) = WorkManager.getInstance(app)
        .getWorkInfosForUniqueWork("role-own-plan-$id").get(10, TimeUnit.SECONDS)
        .filterNot { it.state.isFinished }.map { it.id }

    private val original = """{"text":"片段","items":[{"page":1,"chapter":2},null,"2"],"flag":true}"""
    private val reordered = """{"flag":true,"items":[{"chapter":2,"page":1},null,"2"],"text":"片段"}"""

    @Test fun reorderedNestedObjectsKeepOnePersonalCardAndTheOriginalWake() {
        val actor = "fixture-${UUID.randomUUID()}"
        val now = Instant.now()
        fun schedulePost(args: String, offset: Long = 3600) = schedule.arrange(app, actor,
            "记录片段", "保留阅读时的想法", now.plusSeconds(offset), now,
            activityAction = "publish_moment", activityArgs = JSONObject(args))
        try {
            val first = schedulePost(original)
            val wake = pending(first.id).single()
            val replay = schedulePost(reordered)
            val stored = schedule.storedPlans(app, actor)
            assertEquals(listOf(wake), stored.flatMap { pending(it.id) })
            assertEquals(first, replay)
            assertEquals(first, stored.single())
            assertEquals(JSONObject(original).toString(), replay.activityArgs)
            assertNotEquals(first.id, schedulePost(reordered, 7200).id)
            assertNotEquals(first.id, schedulePost(reordered.replace("片段", "另一段")).id)
        } finally {
            schedule.clearCharacter(app, actor)
        }
    }

    @Test fun objectOrderAloneIsIgnoredNotArrayOrderValueTypeOrRecipient() {
        val at = Instant.now()
        val first = RoleDayPlan("slot", "a", "记录片段", "阅读笔记", at, at,
            activityAction = "publish_moment", activityArgs = original)
        val copy = first.copy(id = "replay", activityArgs = reordered)
        assertTrue(schedule.duplicateOwnPlan(first, copy))
        for (other in listOf(
            reordered.replace("null,\"2\"", "\"2\",null"),
            reordered.replace("null,\"2\"", "null,2"),
            reordered.replace("true", "\"true\""),
            reordered.replace("null,", ""),
            reordered.replace("\"flag\":true,", ""),
            reordered.replace("page", "paragraph"),
            reordered.dropLast(1),
        )) assertFalse(other, schedule.duplicateOwnPlan(first, copy.copy(activityArgs = other)))
        assertFalse(schedule.duplicateOwnPlan(first, copy.copy(characterId = "b")))
        assertFalse(schedule.duplicateOwnPlan(first, copy.copy(targetCharacterId = "b")))
        assertFalse(schedule.duplicateOwnPlan(first, copy.copy(commitmentTaskId = "another")))
        assertFalse(schedule.duplicateOwnPlan(first, copy.copy(repeat = "daily")))
    }

    @Test fun reorderedAgendaReplayCannotReopenACancelledSlot() = runBlocking {
        val at = LocalDate.now().plusDays(1).atTime(8, 0).atZone(ZoneId.systemDefault()).toInstant()
        val resident = DigitalWorldResident(name = "日程测试", identity = "喜欢记录",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD, createdAt = at.minusSeconds(300))
        val actor = ResidentCharacterBridge.characterId(resident.id)
        suspend fun save(args: String) = ResidentDailyDecision.saveAgenda(app, resident,
            JSONObject().put("agenda", JSONArray().put(JSONObject().put("at", "09:00")
                .put("title", "记录片段").put("intent", "保留阅读时的想法")
                .put("activityAction", "publish_moment").put("activityArgs", JSONObject(args)))), at).single()
        try {
            val first = save(original)
            assertTrue(schedule.cancel(app, actor, first.id, "保留取消决定", at.plusSeconds(5)))
            val replay = save(reordered)
            assertEquals(first.id, replay.id)
            assertEquals("cancelled", replay.status)
            assertEquals(first.originEvidenceId, replay.originEvidenceId)
            assertEquals(replay, schedule.storedPlans(app, actor).single())
            assertTrue(pending(first.id).isEmpty())
        } finally {
            schedule.clearCharacter(app, actor)
        }
    }
}
