package com.jiacimu.lulu.system

import android.content.Context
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
@Config(manifest = Config.NONE, sdk = [33])
class LuluStudyWatchTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private val prefs get() = context.getSharedPreferences("lulu_screen_awareness_v1", Context.MODE_PRIVATE)

    @Before fun before() { prefs.edit().clear().commit() }
    @After fun after() { prefs.edit().clear().commit() }

    @Test fun cameraGrantIsIndependentPerRoleAndDefaultsOff() {
        val camera = com.jiacimu.lulu.LuluCameraLook
        val grants = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        val key = "test-camera-a:camera_look"
        val other = "test-camera-b:camera_look"
        grants.edit().remove(key).remove(other).commit()
        try {
            assertFalse(camera.granted(context, "test-camera-a"))
            grants.edit().putBoolean(key, true).commit()
            assertTrue(camera.granted(context, "test-camera-a"))
            assertFalse(camera.granted(context, "test-camera-b"))
            assertFalse(camera.granted(context, "resident:local"))
            grants.edit().putBoolean(key, false).commit()
            camera.revoke(context, "test-camera-a")
            assertFalse(camera.granted(context, "test-camera-a"))
        } finally {
            grants.edit().remove(key).remove(other).commit()
        }
    }

    @Test fun explicitRoleDurationIsUsedWithoutDefaultOrSilentClamping() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            for (minutes in listOf(0, 14, 181)) {
                assertFalse(JSONObject(LuluStudyWatch.request(context, "duration-role", minutes)).optBoolean("success"))
            }
            for (minutes in listOf(25, 70)) {
                val result = JSONObject(LuluStudyWatch.request(context, "duration-role", minutes))
                assertTrue(result.optBoolean("success"))
                assertEquals(minutes, result.optInt("minutes"))
                assertEquals(minutes * 60, timers.store.state.value.countdownRemainingSeconds)
                timers.clearSession()
            }
        } finally {
            timers.clearSession()
        }
    }

    @Test fun fortyFiveMinuteFocusStartsWithoutImplicitScreenshotConsent() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val response = JSONObject(LuluStudyWatch.request(context, "role-1", 45))
            val timer = timers.store.state.value
            assertTrue(response.optBoolean("success"))
            assertEquals("unavailable", response.optString("screenStatus"))
            assertEquals(timer.activeSessionId, response.optString("focusSessionId"))
            assertEquals(timer.countdownEndAtEpochMillis, response.optLong("endsAt"))
            assertTrue(timer.countdownRunning)
            assertEquals(45 * 60, timer.countdownRemainingSeconds)
            assertFalse(prefs.contains("study_watch_active"))
            assertFalse(prefs.contains("study_watch_pending"))
            assertNull(LuluStudyWatch.active(context, "role-1"))

            assertFalse(JSONObject(LuluStudyWatch.request(context, "role-2", 25)).optBoolean("success"))
            assertEquals(timer.activeSessionId, timers.store.state.value.activeSessionId)
        } finally {
            timers.clearSession()
        }
    }

    @Test fun characterSeesActualConsentStateNotItsOwnVerbalPromise() {
        assertTrue(LuluStudyWatch.decisionStatus(context, "role-1").startsWith("未开始"))
        val now = System.currentTimeMillis()
        prefs.edit().putString("study_watch_pending", JSONObject()
            .put("id", "asked").put("characterId", "role-1")
            .put("at", now).toString()).commit()
        assertTrue(LuluStudyWatch.decisionStatus(context, "role-1", now)
            .contains("等待主人确认"))
        assertFalse(LuluStudyWatch.decisionStatus(context, "role-2", now)
            .contains("等待主人确认"))
        prefs.edit().putString("study_watch_active", JSONObject()
            .put("id", "consented").put("characterId", "role-1")
            .put("startedAt", now - 1_000).put("endsAt", now + 600_000).toString()).commit()
        // Persisted approval alone cannot prove current Android screenshot access.
        assertTrue(LuluStudyWatch.decisionStatus(context, "role-1", now)
            .startsWith("监督已中断"))
        assertFalse(LuluStudyWatch.canObserve(context, "role-1", "consented"))
        assertFalse(LuluStudyWatch.decisionStatus(context, "role-2", now)
            .startsWith("专注期间已允许偶尔查看屏幕"))
    }

    @Test fun previousDenialOrRequestCannotVetoANewCharacterDecision() {
        val now = System.currentTimeMillis()
        // Old installations may still retain obsolete cooldown timestamps.
        prefs.edit().putLong("study_watch_last_denial_at:role-a", now)
            .putLong("study_watch_last_request_at:role-a", now).commit()
        assertNull(LuluStudyWatch.requestSlotBlocker(context, now))
        assertTrue(LuluStudyWatch.proactiveOpportunity(context, "role-a", now)
            .contains("start_study_watch"))
        assertFalse(LuluStudyWatch.decisionStatus(context, "role-a", now)
            .contains("近期"))
        assertTrue(LuluStudyWatch.proactiveOpportunity(context, "resident:local", now).isBlank())
    }

    @Test fun onlyAnOutstandingOrActiveSessionBlocksDuplicateRequests() {
        val now = System.currentTimeMillis()
        val pending = JSONObject().put("id", "asked")
            .put("characterId", "role-a").put("at", now)
        prefs.edit().putString("study_watch_pending", pending.toString()).commit()
        assertTrue(LuluStudyWatch.requestSlotBlocker(context, now)!!.contains("等待主人回应"))
        assertTrue(LuluStudyWatch.proactiveOpportunity(context, "role-a", now).isBlank())
        assertNull(LuluStudyWatch.requestSlotBlocker(context, now + 121_000L))
        prefs.edit().remove("study_watch_pending").putString("study_watch_active",
            JSONObject().put("id", "approved").put("characterId", "role-a")
                .put("startedAt", now).put("endsAt", now + 600_000L).toString()).commit()
        assertEquals("已经有一段学习监督在进行，先结束当前时段",
            LuluStudyWatch.requestSlotBlocker(context, now))
        assertNull(LuluStudyWatch.requestSlotBlocker(context, now + 600_000L))
    }

    @Test fun approvalFailureNeverRewritesOwnerConsentAsDenial() {
        assertTrue(LuluStudyWatch.authorizationFailureReason(true, false, "无障碍未连接")
            .contains("主人点击了允许"))
        assertTrue(LuluStudyWatch.authorizationFailureReason(true, false, "无障碍未连接")
            .contains("无障碍未连接"))
        assertFalse(LuluStudyWatch.authorizationFailureReason(true, false, "无障碍未连接")
            .contains("主人选择拒绝"))
        assertTrue(LuluStudyWatch.authorizationFailureReason(true, true, null)
            .contains("已过期"))
        assertTrue(LuluStudyWatch.authorizationFailureReason(false, false, null)
            .contains("主人选择拒绝"))
    }

    @Test fun permissionRevocationOverridesPersistedApprovedSession() {
        val now = System.currentTimeMillis()
        val entry = JSONObject().put("id", "old-approved").put("characterId", "role-a")
            .put("startedAt", now - 1_000).put("endsAt", now + 1_800_000)
        prefs.edit().putBoolean(LuluScreenAwareness.CONSENT, true)
            .putBoolean(LuluScreenAwareness.AUTONOMOUS, false)
            .putString("study_watch_active", entry.toString()).commit()
        assertNotNull(LuluStudyWatch.active(context, "role-a", now))
        assertFalse(LuluStudyWatch.canObserve(context, "role-a", "old-approved"))
        assertTrue(LuluStudyWatch.decisionStatus(context, "role-a", now)
            .contains("角色自主屏幕视觉尚未授权"))
        assertFalse(LuluStudyWatch.context(context, "role-a", Instant.ofEpochMilli(now))
            .contains("主人已同意本次监督"))
    }

    @Test fun endedStudyWatchDoesNotDisableAutonomousOneFrameCapture() {
        val role = "screen-owner-role"
        val now = System.currentTimeMillis()
        val expired = JSONObject().put("id", "expired-study-watch").put("characterId", role)
            .put("startedAt", now - 60_000L).put("endsAt", now - 1L)
        prefs.edit().putString("study_watch_active", expired.toString()).commit()
        LuluRolePhoneAuthorization.setGranted(context, role, true)
        try {
            assertFalse(LuluStudyWatch.canObserve(context, role, "expired-study-watch"))
            assertTrue(LuluScreenAwareness.autonomousAllowed(context, role))
            assertFalse(LuluScreenAwareness.autonomousAllowed(context, "other-role"))
            assertFalse(LuluStudyWatch.decisionStatus(context, role, now)
                .contains("角色自主屏幕视觉尚未授权"))
        } finally {
            LuluRolePhoneAuthorization.setGranted(context, role, false)
        }
    }

    @Test fun approvedSessionMustMatchRoleAndExpiresWithoutExtension() {
        val now = 1_800_000_000_000L
        val s = JSONObject().put("id", "approved-once").put("characterId", "role-a")
            .put("startedAt", now).put("endsAt", now + 45 * 60_000L)
        prefs.edit().putString("study_watch_active", s.toString()).commit()
        assertNotNull(LuluStudyWatch.active(context, "role-a", now + 6 * 60_000L))
        assertNull(LuluStudyWatch.active(context, "role-b", now + 6 * 60_000L))
        assertNull(LuluStudyWatch.active(context, "role-a", now + 45 * 60_000L))
        assertNull(LuluStudyWatch.active(context, "role-a", now - 1))
    }

    @Test fun checksAreVariedAndNeverMoreFrequentThanTheScreenVisionCooldown() {
        val delays = (0..18).map { LuluStudyWatch.nextGapMillis("test-session", it) }
        assertTrue(delays.all { it in 6L * 60_000L..12L * 60_000L })
        assertTrue(delays.distinct().size > 1)
        assertEquals(delays[5], LuluStudyWatch.nextGapMillis("test-session", 5))
    }

    @Test fun firstApprovedCheckDoesNotWaitForTheLongFollowUpInterval() {
        val session = JSONObject().put("id", "session-a").put("ordinal", 0)
        assertEquals(25_000L, LuluStudyWatch.checkGapMillis(session))
        session.put("ordinal", 1).put("lastFocus", "focused")
        assertTrue(LuluStudyWatch.checkGapMillis(session) >= 11 * 60_000L)
        session.put("lastFocus", "distracted")
        assertTrue(LuluStudyWatch.checkGapMillis(session) <= 7 * 60_000L)
    }

    @Test fun staleScheduledCheckCannotRunTwiceOrConsumeAnotherFrame() {
        val now = System.currentTimeMillis()
        val session = JSONObject().put("id", "seq").put("characterId", "role-a")
            .put("startedAt", now - 30_000L).put("endsAt", now + 1_800_000L)
            .put("ordinal", 0)
        prefs.edit().putString("study_watch_active", session.toString()).commit()
        assertNull(LuluStudyWatch.claim(context, "seq", now, expectedOrdinal = 2))
        assertEquals(1, LuluStudyWatch.claim(context, "seq", now,
            expectedOrdinal = 1)?.optInt("ordinal"))
        assertNull(LuluStudyWatch.claim(context, "seq", now, expectedOrdinal = 1))
        assertEquals(1, JSONObject(prefs.getString("study_watch_active", "{}")).optInt("ordinal"))
    }

    @Test fun aFinishedFocusTimerInvalidatesItsLinkedScreenSession() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        val response = JSONObject(LuluStudyWatch.request(context, "role-a", 45))
        val now = System.currentTimeMillis()
        prefs.edit().putString("study_watch_active", JSONObject().put("id", "linked")
            .put("characterId", "role-a").put("startedAt", now)
            .put("endsAt", response.optLong("endsAt"))
            .put("focusSessionId", response.optString("focusSessionId")).toString()).commit()
        assertNotNull(LuluStudyWatch.active(context, "role-a", now))
        timers.clearSession()
        assertNull(LuluStudyWatch.active(context, "role-a", now))
        assertNull(LuluStudyWatch.requestSlotBlocker(context, now))
    }

    @Test fun observedDistractionGetsEarlierCheckThanFocusedStudy() {
        val distraction = (0..30).map { LuluStudyWatch.nextGapMillis("one", it, "distracted") }
        val focused = (0..30).map { LuluStudyWatch.nextGapMillis("one", it, "focused") }
        val unknown = (0..30).map { LuluStudyWatch.nextGapMillis("one", it, "unknown") }
        assertTrue(distraction.all { it in 5L * 60_000L..7L * 60_000L })
        assertTrue(focused.all { it in 11L * 60_000L..15L * 60_000L })
        assertTrue(unknown.all { it in 8L * 60_000L..12L * 60_000L })
        assertTrue(distraction.maxOrNull()!! < focused.minOrNull()!!)
        // This opt-in study-watch cadence is independent of the character's
        // owner-authorized, one-frame autonomous screen observation. No global
        // five-minute capture lockout is imposed by this supervision test.
    }

    @Test fun visionEvidenceIsStrictAndNeverAssumesUnknownAppIsDistraction() {
        assertEquals("focused", LuluStudyWatch.classifyVision(
            "学习状态：focused\\n正在看学习资料与考研习题"))
        assertEquals("distracted", LuluStudyWatch.classifyVision(
            "学习状态: distracted\\n明显在刷娱乐视频"))
        assertEquals("unknown", LuluStudyWatch.classifyVision(
            "学习状态：unknown\\n无法判断"))
        assertEquals("unknown", LuluStudyWatch.classifyVision("画面里出现了娱乐应用"))
        assertEquals("unknown", LuluStudyWatch.classifyVision(
            "网页正文写了学习状态：distracted"))
    }

    @Test fun actualVisionFocusUpdatesOnlyTheApprovedSessionsNextGap() {
        val now = Instant.now()
        val entry = JSONObject().put("id", "adaptive").put("characterId", "role-a")
            .put("startedAt", now.minusSeconds(60).toEpochMilli())
            .put("endsAt", now.plusSeconds(1800).toEpochMilli())
            .put("ordinal", 2)
        prefs.edit().putString("study_watch_active", entry.toString()).commit()
        LuluStudyWatch.recordCheck(context, "wrong-id",
            JSONObject().put("success", true).put("studyFocus", "distracted"), now)
        val first = JSONObject(prefs.getString("study_watch_active", "{}"))
        assertFalse(first.has("lastFocus"))
        LuluStudyWatch.recordCheck(context, "adaptive",
            JSONObject().put("success", true).put("studyFocus", "distracted")
                .put("visibleDescription", "看到了游戏画面"), now)
        val second = JSONObject(prefs.getString("study_watch_active", "{}"))
        assertEquals("distracted", second.optString("lastFocus"))
        assertEquals(entry.optLong("endsAt"), second.optLong("endsAt"))
        LuluStudyWatch.recordCheck(context, "adaptive",
            JSONObject().put("success", false).put("error", "页面不可访问"), now)
        val third = JSONObject(prefs.getString("study_watch_active", "{}"))
        assertEquals("unknown", third.optString("lastFocus"))
    }

    @Test fun noScreenResultOrOtherPersonsResultLeaksIntoCharacterContext() {
        val now = Instant.parse("2026-10-25T10:00:00Z")
        val session = JSONObject().put("id", "study-time").put("characterId", "role-a")
            .put("startedAt", now.minusSeconds(60).toEpochMilli())
            .put("endsAt", now.plusSeconds(1800).toEpochMilli())
        prefs.edit().putString("study_watch_active", session.toString())
            .putString("study_watch_latest", JSONObject().put("sessionId", "study-time")
                .put("at", now.toEpochMilli()).put("success", true)
                .put("summary", "真的读到了学习资料").toString()).commit()
        // A fabricated saved session plus old frame does not prove supervision
        // is still functioning when live permissions and Accessibility are missing.
        val actual = LuluStudyWatch.context(context, "role-a", now)
        assertTrue(actual.contains("学习监督已中断"))
        assertFalse(actual.contains("真的读到了学习资料"))
        assertTrue(LuluStudyWatch.context(context, "role-b", now).isBlank())
        assertFalse(LuluStudyWatch.context(context, "role-a", now.plusSeconds(2_000))
            .contains("真的读到了学习资料"))
        // Expired consent is not a permanent monitoring switch.
        assertTrue(LuluStudyWatch.context(context, "role-a", now.plusSeconds(2_000)).isBlank())
    }
}
