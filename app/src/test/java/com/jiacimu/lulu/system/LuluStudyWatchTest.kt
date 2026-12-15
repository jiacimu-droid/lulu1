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

    @Test fun ownerTimerStateIsVisibleWithoutSupervisionAndDoesNotResetTimer() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val now = System.currentTimeMillis()
            val timer = timers.store.beginStudyCountdown("主人自己的专注", 45, now - 12 * 60_000L)!!
            val decision = LuluStudyWatch.decisionStatus(context, "role-focus", now)
            assertTrue(decision.contains("总时长45分钟"))
            assertTrue(decision.contains("已计时12分0秒"))
            assertTrue(decision.contains("剩余33分0秒"))
            assertTrue(LuluStudyWatch.context(context, "role-focus", Instant.ofEpochMilli(now))
                .contains("倒计时进行中"))
            val receipt = JSONObject(LuluStudyWatch.request(context, "role-focus", 25))
            assertFalse(receipt.optBoolean("success"))
            assertTrue(receipt.optString("focusTimerStatus").contains("总时长45分钟"))
            assertTrue(receipt.optString("error").contains("主人当前专注计时"))
            assertEquals(timer.activeSessionId, timers.store.state.value.activeSessionId)
            assertEquals(timer.countdownEndAtEpochMillis, timers.store.state.value.countdownEndAtEpochMillis)
            assertEquals("not_granted", receipt.optString("screenStatus"))
            assertFalse(prefs.contains("study_watch_pending"))
            assertFalse(prefs.contains("study_watch_active"))
            assertTrue(decision.contains("无需重新邀请"))
            assertTrue(LuluStudyWatch.proactiveOpportunity(context, "role-focus", now).contains("不会再发送新开钟邀请"))
            timers.store.toggleCountdown(now)
            val paused = LuluStudyWatch.decisionStatus(context, "role-focus", now + 60_000L)
            assertTrue(paused.contains("倒计时已暂停"))
            assertTrue(paused.contains("剩余33分0秒"))
            assertFalse(paused.contains("预计结束="))
            assertTrue(LuluStudyWatch.focusTimerStatus(timer, timer.countdownEndAtEpochMillis)
                .contains("倒计时已到结束时间"))
            assertFalse(LuluStudyWatch.decisionStatus(context, "resident:local", now)
                .contains("主人当前专注计时"))
        } finally {
            timers.clearSession()
        }
    }

    @Test fun countUpStatusUsesAnchorAndDoesNotInventAnEndTime() {
        val now = 1_000_000L
        val timer = com.jiacimu.lulu.study.PomodoroCompanionPreferences(
            activeSessionId = "count-up",
            timerMode = com.jiacimu.lulu.study.PomodoroTimerMode.CountUp,
            countUpRunning = true,
            countUpElapsedSeconds = 60,
            countUpAnchorEpochMillis = now - 120_000L
        )
        val running = LuluStudyWatch.focusTimerStatus(timer, now)
        assertTrue(running.contains("正计时进行中；已计时3分0秒"))
        assertTrue(running.contains("无预设结束时间"))
        assertTrue(LuluStudyWatch.focusTimerStatus(timer.copy(countUpRunning = false), now)
            .contains("正计时已暂停；已计时1分0秒"))
        assertTrue(LuluStudyWatch.focusTimerStatus(timer.copy(completionHandled = true), now)
            .contains("当前没有进行中的专注计时"))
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

    @Test fun ownerDenialNeverStartsAFocusTimer() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val now = System.currentTimeMillis()
            prefs.edit().putString("study_watch_pending", JSONObject()
                .put("id", "invite-denied").put("characterId", "role-d")
                .put("minutes", 45).put("at", now).toString()).commit()
            LuluStudyWatch.resolve(context, "invite-denied", false)
            assertNull(LuluStudyWatch.active(context, "role-d"))
            assertFalse(prefs.contains("study_watch_pending"))
            assertFalse(timers.store.state.value.countdownRunning)
            assertTrue(timers.store.state.value.activeSessionId.isBlank())
            assertNull(LuluStudyWatch.requestSlotBlocker(context))
        } finally {
            timers.clearSession()
        }
    }

    @Test fun acceptanceIsTheOnlyPointThatStartsTheTimer() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val entry = JSONObject().put("id", "invite-ok").put("characterId", "role-e")
                .put("minutes", 70).put("at", System.currentTimeMillis())
            assertTrue(timers.store.state.value.activeSessionId.isBlank())
            val started = LuluStudyWatch.startAcceptedSession(context, entry, System.currentTimeMillis())
            assertNotNull(started)
            assertEquals(70, started!!.selectedMinutes)
            assertEquals(70 * 60, timers.store.state.value.countdownRemainingSeconds)
            assertTrue(timers.store.state.value.countdownRunning)
        } finally {
            timers.clearSession()
        }
    }

    @Test fun denialReclaimsTheTimerAnUpgradedInvitationHadAlreadyStarted() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val now = System.currentTimeMillis()
            val timer = timers.store.beginStudyCountdown("专注学习", 30, now)
            assertNotNull(timer)
            prefs.edit().putString("study_watch_pending", JSONObject()
                .put("id", "legacy-invite").put("characterId", "role-f")
                .put("minutes", 30).put("at", now)
                .put("focusSessionId", timer!!.activeSessionId)
                .put("endsAt", timer.countdownEndAtEpochMillis).toString()).commit()
            LuluStudyWatch.resolve(context, "legacy-invite", false)
            assertTrue(timers.store.state.value.activeSessionId.isBlank())
            assertFalse(timers.store.state.value.countdownRunning)
        } finally {
            timers.clearSession()
        }
    }

    @Test fun denialNeverClearsTheOwnersOwnRunningTimer() {
        val timers = com.jiacimu.lulu.study.PomodoroCompanionSessions
        timers.initialize(context)
        timers.clearSession()
        try {
            val now = System.currentTimeMillis()
            val own = timers.store.beginStudyCountdown("主人自己的专注", 25, now)
            assertNotNull(own)
            prefs.edit().putString("study_watch_pending", JSONObject()
                .put("id", "other-invite").put("characterId", "role-g")
                .put("minutes", 25).put("at", now)
                .put("focusSessionId", "some-other-session").toString()).commit()
            LuluStudyWatch.resolve(context, "other-invite", false)
            assertEquals(own!!.activeSessionId, timers.store.state.value.activeSessionId)
            assertTrue(timers.store.state.value.countdownRunning)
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

    @Test fun noImplicitFirstFrameOrFiveMinuteWake() {
        val start = 1_800_000_000_000L
        val session = JSONObject().put("startedAt", start).put("endsAt", start + 45 * 60_000L)
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 60_000L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 299_999L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 300_000L))
        assertNull(LuluStudyWatch.nextCheckMillis(session))
    }

    @Test fun chosenWakeCanBeEarlierThanTheDefaultAndDoesNotDriftAfterAnotherPerception() {
        val start = 1_800_000_000_000L
        val choice = start + 137_000L
        val session = JSONObject().put("startedAt", start).put("endsAt", start + 45 * 60_000L)
            .put("nextCheckAt", choice)
        assertEquals(choice, LuluStudyWatch.nextCheckMillis(session, start + 60_000L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, choice - 1L))
        assertTrue(LuluStudyWatch.mayCheckAt(session, choice))

        session.remove("nextCheckAt")
        session.put("lastCheckStartedAt", choice)
        assertNull(LuluStudyWatch.nextCheckMillis(session))
        assertNull(LuluStudyWatch.nextCheckMillis(session, choice + 120_000L))
        assertNull(LuluStudyWatch.nextCheckMillis(session, start + 44 * 60_000L))
    }

    @Test fun aChosenLaterTimeSuppressesEarlierOpportunisticFrames() {
        val start = 1_800_000_000_000L
        val session = JSONObject().put("startedAt", start).put("endsAt", start + 45 * 60_000L)
            .put("lastCheckStartedAt", start + 5 * 60_000L)
            .put("nextCheckAt", start + 30 * 60_000L)
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 10 * 60_000L))
        assertTrue(LuluStudyWatch.mayCheckAt(session, start + 30 * 60_000L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 45 * 60_000L))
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

    @Test fun aPreviousFrameDoesNotCreateAnotherWake() {
        val start = 1_800_000_000_000L
        val session = JSONObject().put("startedAt", start).put("endsAt", start + 45 * 60_000L)
            .put("lastCheckStartedAt", start + 7 * 60_000L)
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 11 * 60_000L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, start + 12 * 60_000L))
    }

    @Test fun queuedPerceptionConsumesOnlyTheChosenTime() {
        val start = 1_800_000_000_000L
        val queuedAt = start + 5 * 60_000L
        val claimedAt = queuedAt + 4 * 60_000L
        val session = JSONObject().put("startedAt", start).put("endsAt", start + 45 * 60_000L)
            .put("nextCheckAt", queuedAt).put("ordinal", 2)
        assertTrue(LuluStudyWatch.mayCheckAt(session, claimedAt))

        LuluStudyWatch.markCheckClaimed(session, claimedAt)

        assertEquals(3, session.optInt("ordinal"))
        assertFalse(session.has("nextCheckAt"))
        assertFalse(LuluStudyWatch.mayCheckAt(session, queuedAt + 5 * 60_000L))
        assertFalse(LuluStudyWatch.mayCheckAt(session, claimedAt + 299_999L))
        assertNull(LuluStudyWatch.nextCheckMillis(session))
        assertFalse(LuluStudyWatch.mayCheckAt(session, claimedAt + 300_000L))
    }

    @Test fun chosenReviewAtOrAfterFocusEndIsNotAnExtendedScreenshotGrant() {
        val start = Instant.parse("2026-12-08T04:00:00Z")
        val end = start.plusSeconds(50 * 60L)
        val later = start.plusSeconds(60 * 60L)
        val session = JSONObject().put("startedAt", start.toEpochMilli()).put("endsAt", end.toEpochMilli())
        assertTrue(LuluStudyWatch.validReviewTime(later, start))
        assertFalse(LuluStudyWatch.validReviewTime(start, start))
        assertFalse(LuluStudyWatch.isFollowUp(session, end.minusSeconds(1)))
        assertTrue(LuluStudyWatch.isFollowUp(session, end))
        assertTrue(LuluStudyWatch.isFollowUp(session, later))
        session.put("nextCheckAt", later.toEpochMilli())
        assertNull(LuluStudyWatch.nextCheckMillis(session))
        assertFalse(LuluStudyWatch.mayCheckAt(session, later.toEpochMilli()))
    }

    @Test fun pendingInvitationRetainsRoleChosenTimeWithoutStartingTimer() {
        val now = Instant.now()
        val later = now.plusSeconds(3600)
        prefs.edit().putString("study_watch_pending", JSONObject()
            .put("id", "pending-choice").put("characterId", "role-a")
            .put("at", now.toEpochMilli()).toString()).commit()
        assertFalse(LuluStudyWatch.chooseNextCheck(context, "role-b", later, now))
        assertTrue(LuluStudyWatch.chooseNextCheck(context, "role-a", later, now))
        assertEquals(later.toEpochMilli(), JSONObject(prefs.getString("study_watch_pending", "{}"))
            .getLong("nextCheckAt"))
        assertFalse(prefs.contains("study_watch_active"))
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

    @Test fun frameReceiptUpdatesOnlyTheMatchingSessionAndKeepsItsChosenTime() {
        val now = Instant.now()
        val entry = JSONObject().put("id", "adaptive").put("characterId", "role-a")
            .put("startedAt", now.minusSeconds(60).toEpochMilli())
            .put("endsAt", now.plusSeconds(1800).toEpochMilli())
            .put("ordinal", 2).put("nextCheckAt", now.plusSeconds(420).toEpochMilli())
        prefs.edit().putString("study_watch_active", entry.toString()).commit()
        LuluStudyWatch.recordCheck(context, "wrong-id",
            JSONObject().put("success", true).put("summary", "取到画面"), now)
        assertFalse(prefs.contains("study_watch_latest"))
        LuluStudyWatch.recordCheck(context, "adaptive",
            JSONObject().put("success", true).put("summary", "取到画面")
                .put("studyFocus", "distracted"), now)
        val result = JSONObject(prefs.getString("study_watch_latest", "{}"))
        assertEquals("adaptive", result.getString("sessionId"))
        assertEquals("取到画面", result.getString("summary"))
        assertTrue(result.getBoolean("success"))
        assertFalse(result.has("studyFocus"))
        LuluStudyWatch.recordCheck(context, "adaptive",
            JSONObject().put("success", false).put("error", "页面不可访问"), now)
        val failure = JSONObject(prefs.getString("study_watch_latest", "{}"))
        assertFalse(failure.getBoolean("success"))
        assertEquals("页面不可访问", failure.getString("summary"))
        val session = JSONObject(prefs.getString("study_watch_active", "{}"))
        assertEquals(entry.getLong("nextCheckAt"), session.getLong("nextCheckAt"))
        assertEquals(entry.getLong("endsAt"), session.getLong("endsAt"))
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
        assertTrue(actual.contains("专注期间的屏幕查看已中断"))
        assertFalse(actual.contains("真的读到了学习资料"))
        assertTrue(LuluStudyWatch.context(context, "role-b", now).isBlank())
        assertFalse(LuluStudyWatch.context(context, "role-a", now.plusSeconds(2_000))
            .contains("真的读到了学习资料"))
        // Expired consent is not a permanent monitoring switch.
        assertTrue(LuluStudyWatch.context(context, "role-a", now.plusSeconds(2_000)).isBlank())
    }
}
