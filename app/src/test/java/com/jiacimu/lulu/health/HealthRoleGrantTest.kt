package com.jiacimu.lulu.health

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.data.*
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
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class HealthRoleGrantTest {
    private lateinit var app: Context
    private lateinit var a: String
    private lateinit var b: String
    private val now = Instant.now()

    private fun resetStore() {
        GadgetbridgeHealthStore.javaClass.getDeclaredField("initialized").apply { isAccessible = true }
            .setBoolean(GadgetbridgeHealthStore, false)
    }

    @Before fun setup() {
        MemoryTestEnvironment.release()
        resetStore()
        app = RuntimeEnvironment.getApplication()
        try {
            androidx.work.WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        a = MigratedDomainStores.characters.create("合成甲").characterId
        b = MigratedDomainStores.characters.create("合成乙").characterId
        val day = JSONObject().put("date", LocalDate.now().toString())
            .put("sleepMinutes", 413).put("sleepScore", 89).put("steps", 3817)
            .put("sleepEndEpochSeconds", now.minusSeconds(600).epochSecond)
        val sample = JSONObject().put("at", now.minusSeconds(60).epochSecond).put("hr", 72)
        val state = JSONObject().put("sourceUri", "content://fixture/a")
            .put("tableName", "activity").put("lastImportedAt", now.toString())
            .put("days", JSONArray().put(day)).put("activitySamples", JSONArray().put(sample))
        app.getSharedPreferences("lulu_gadgetbridge_health", Context.MODE_PRIVATE)
            .edit().putString("state_v1", state.toString()).commit()
        HealthRolePerception.initialize(app)
        // Existing per-role switch, no new grant or migration required.
        app.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE).edit()
            .putBoolean("$a:health_read", true).putBoolean("$b:device_read", true)
            .putBoolean("resident:fixture:health_read", true).commit()
    }

    @After fun release() {
        resetStore()
        MemoryTestEnvironment.release()
    }

    @Test fun deviceConnectionAndGeneralReadNeverGrantASecondRole() {
        val full = HealthRolePerception.context(app, a, now)
        val review = HealthRolePerception.reviewContext(app, a, now)
        for (view in listOf(full, review)) {
            assertTrue(view, view.contains("睡眠评分=89"))
            assertTrue(view, view.contains("72次/分"))
        }
        assertTrue(full.contains("3817"))
        val observation = checkNotNull(HealthRolePerception.recordLatestSleep(app, a))
        for (denied in listOf(b, "", "resident:fixture")) {
            assertEquals("角色未获健康读取授权", HealthRolePerception.context(app, denied, now))
            assertEquals("角色未获健康读取授权", HealthRolePerception.reviewContext(app, denied, now))
            assertEquals("角色未获健康读取授权", HealthRolePerception.sleepJudgmentContext(app, denied, observation))
            assertNull(HealthRolePerception.recordLatestSleep(app, denied))
        }
        assertFalse(SharedExperienceTimeline.eventIdSnapshot(b).any { it.startsWith("health-sleep-") })
        assertEquals(1, SharedExperienceTimeline.eventIdSnapshot(a).count { it.startsWith("health-sleep-") })
    }

    @Test fun revokeHidesOldRowsAndLinkedRecallWithoutDeletingAnyLedger() = runBlocking {
        checkNotNull(HealthRolePerception.recordLatestSleep(app, a))
        val event = SharedExperienceTimeline.all(a).single { it.id.startsWith("health-sleep-") }
        val entry = MemoryEntry("synthetic-summary", a, "合成手环摘录", MemoryKind.Timeline,
            "timeline-events:" + event.id, now, now, 7, false, true,
            sourceRevisions = mapOf(event.id to event.revision))
        LuluRepositories.memory.upsert(entry)
        assertTrue(LuluRepositories.memory.snapshot(a).any { it.id == entry.id })
        SharedExperienceTimeline.record("owner-note", a, "私聊", "用户", "今天的健康感知不错", now, false)
        val raw = GadgetbridgeHealthStore.state.value
        val birth = SharedExperienceTimeline.earliestRecordedAt(a)
        assertTrue(RoleDeviceGrants.set(app, a, RoleDeviceGrants.HEALTH, false))
        assertFalse(HealthRolePerception.context(app, a, now).contains("3817"))
        assertNull(HealthRolePerception.recordLatestSleep(app, a))
        assertTrue(SharedExperienceTimeline.eventsByIds(a, listOf(event.id)).isEmpty())
        assertFalse(RawTimelineMemoryRecall.liveEvents(a).any { it.id == event.id })
        assertFalse(RawTimelineMemoryRecall.matchesLiveSnapshot(a, listOf(event), emptySet()))
        assertFalse(SharedExperienceTimeline.recentContext(a).contains("睡眠评分=89"))
        assertTrue(SharedExperienceTimeline.recentContext(a).contains("今天的健康感知不错"))
        assertTrue(liveMemoryIds(listOf(entry), a).isEmpty())
        assertTrue(LuluRepositories.memory.reconcileLegacyDerivedSources())
        assertTrue(LuluRepositories.memory.snapshot(a).any { it.id == entry.id })
        assertTrue(SharedExperienceTimeline.browseEvents(a, "睡眠评分", 5).any { it.id == event.id })
        assertTrue(SharedExperienceTimeline.exportBackup().toString().contains(event.id))
        assertSame(raw, GadgetbridgeHealthStore.state.value)
        assertEquals(birth, SharedExperienceTimeline.earliestRecordedAt(a))
        assertTrue(RoleDeviceGrants.set(app, a, RoleDeviceGrants.HEALTH, true))
        assertEquals(event, SharedExperienceTimeline.eventsByIds(a, listOf(event.id)).single())
        assertEquals(setOf(entry.id), liveMemoryIds(listOf(entry), a))
    }

    @Test fun recheckDuringRenderingAndBeforeEachWrite() {
        // First check sees the grant. The next one races a revoke; no timer or real device input.
        fun racingContext(): Context = object : ContextWrapper(app) {
            private var reads = 0
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name == "lulu_execution_policy" && ++reads == 2)
                    check(RoleDeviceGrants.set(app, a, RoleDeviceGrants.HEALTH, false))
                return super.getSharedPreferences(name, mode)
            }
        }
        assertEquals("角色未获健康读取授权", HealthRolePerception.context(racingContext(), a, now))
        assertTrue(RoleDeviceGrants.set(app, a, RoleDeviceGrants.HEALTH, true))
        assertEquals("角色未获健康读取授权", HealthRolePerception.reviewContext(racingContext(), a, now))
        assertTrue(RoleDeviceGrants.set(app, a, RoleDeviceGrants.HEALTH, true))
        assertNull(HealthRolePerception.recordLatestSleep(racingContext(), a))
        assertFalse(RoleDeviceGrants.publishHealth(app, a) { error("stale dispatch") })
        SharedExperienceTimeline.record("health-sleep-fixture", a, "健康感知", "健康 App", "回调已过期", now, false)
        assertFalse(SharedExperienceTimeline.eventIdSnapshot(a).any { it.startsWith("health-sleep-") })
    }
}
