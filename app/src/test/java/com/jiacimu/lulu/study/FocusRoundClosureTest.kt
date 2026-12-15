package com.jiacimu.lulu.study

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Looper
import androidx.work.WorkManager
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.CommitmentOutcomeVerification
import com.jiacimu.lulu.data.CommitmentProofView
import com.jiacimu.lulu.data.CommitmentTask
import com.jiacimu.lulu.data.CommitmentTaskStatus
import com.jiacimu.lulu.data.CommitmentTaskStore
import com.jiacimu.lulu.data.MemoryTestEnvironment
import com.jiacimu.lulu.data.RoleDayScheduleStore
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.system.LuluStudyWatch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [28])
class FocusRoundClosureTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val sessions = PomodoroCompanionSessions
    private val prefs get() = app.getSharedPreferences("lulu_screen_awareness_v1", Context.MODE_PRIVATE)
    private val notices get() = app.getSystemService(NotificationManager::class.java)
    private val role = "timer-owner"
    private val watch = "accepted-focus"
    private val active = "study_watch_active"
    private lateinit var linked: String
    private lateinit var independent: String
    private lateinit var duty: CommitmentTask
    private fun drain() = shadowOf(Looper.getMainLooper()).idle()
    private fun notice(id: Int) = notices.activeNotifications.any { it.id == id }
    private fun endEvent() = SharedExperienceTimeline.eventsByIds(role, listOf("study-watch-ended-$watch"))

    @Before fun setUp() {
        MemoryTestEnvironment.release()
        if (runCatching { WorkManager.getInstance(app) }.isFailure)
            WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CommitmentTaskStore.initialize(app)
        // Robolectric reuses Kotlin singletons across Application instances.
        sessions.javaClass.getDeclaredField("internal").apply { isAccessible = true }.set(sessions, null)
        sessions.initialize(app)
        sessions.clearSession()
        drain()
    }

    @After fun clean() {
        prefs.edit().clear().commit()
        sessions.clearSession()
        drain()
        sessions.javaClass.getDeclaredField("internal").apply { isAccessible = true }.set(sessions, null)
        MemoryTestEnvironment.release()
    }

    private fun start(elapsedMs: Long = 65_000L): PomodoroCompanionPreferences {
        val at = System.currentTimeMillis() - elapsedMs
        val timer = checkNotNull(LuluStudyWatch.startAcceptedSession(app, JSONObject().put("minutes", 15), at))
        // Start with the actual post-acceptance shape, not a real screenshot permission.
        val approved = JSONObject().put("id", watch).put("characterId", role).put("startedAt", at)
            .put("endsAt", timer.countdownEndAtEpochMillis).put("focusSessionId", timer.activeSessionId)
        prefs.edit().putString(active, approved.toString()).commit()
        val during = Instant.ofEpochMilli(at + 60_000L)
        val later = Instant.ofEpochMilli(timer.countdownEndAtEpochMillis + 600_000L)
        assertTrue(LuluStudyWatch.chooseNextCheck(app, role, later, during))
        linked = JSONObject(prefs.getString(active, "{}")!!).getString("followUpPlanId")
        independent = RoleDayScheduleStore.arrange(app, role, "自主阅读", "晚点继续阅读故事", later.plusSeconds(600), during).id
        duty = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "陪伴长期学习",
            promiseKind = "long_term_supervision", status = CommitmentTaskStatus.WaitingForFeedback))
        notices.createNotificationChannel(NotificationChannel("focus-test", "test", NotificationManager.IMPORTANCE_LOW))
        for (id in listOf(42062, 42999)) notices.notify(id, Notification.Builder(app, "focus-test")
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("test").build())
        drain() // the start callback must not accidentally do the work of the finish callback
        assertTrue(notice(42062))
        assertTrue(endEvent().isEmpty())
        return timer
    }

    private fun verifyEnded(early: Boolean) {
        drain()
        assertTrue(sessions.store.state.value.completionHandled)
        assertNull(LuluStudyWatch.active(app, role))
        assertFalse(LuluStudyWatch.canObserve(app, role, watch))
        assertFalse(prefs.contains(active))
        assertFalse(notice(42062))
        assertTrue(notice(42999))
        val event = endEvent().single()
        assertEquals("study-watch-consent", event.source)
        LuluStudyWatch.expireOrRestore(app, watch)
        LuluStudyWatch.restoreNotification(app)
        assertEquals(event, endEvent().single())
        val plans = RoleDayScheduleStore.storedPlans(app, role).associateBy { it.id }
        assertEquals(if (early) "cancelled" else "planned", plans.getValue(linked).status)
        assertEquals("planned", plans.getValue(independent).status)
        assertEquals(duty, CommitmentTaskStore.snapshot(role).single { it.id == duty.id })
    }

    @Test fun pauseThenFinishInOverlayEndsOnlyThatStudySession() {
        start()
        sessions.toggleCountdown()
        drain()
        assertNotNull(LuluStudyWatch.active(app, role))
        assertFalse(LuluStudyWatch.canObserve(app, role, watch))
        assertTrue(notice(42062))
        sessions.finishActiveSession()
        verifyEnded(early = true)
    }

    @Test fun directFinishStillCancelsOnlyTheLinkedReview() {
        start()
        sessions.finishActiveSession()
        verifyEnded(early = true)
    }

    @Test fun resumeThenFinishStillCancelsOnlyTheLinkedReview() {
        start()
        sessions.toggleCountdown()
        sessions.toggleCountdown()
        assertTrue(sessions.store.state.value.countdownRunning)
        sessions.finishActiveSession()
        verifyEnded(early = true)
    }

    @Test fun pauseAfterDeadlineWinsTheNaturalClaimOnceAndKeepsTheFollowUp() {
        val timer = start(elapsedMs = 900_010L)
        // Muted Robolectric output records a declined cue, never playback on a device.
        app.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        fun declinedCues() = ShadowLog.getLogsForTag("PomodoroChime")
            .count { it.msg == "Countdown completion cue could not be played" }
        val before = declinedCues()
        sessions.toggleCountdown()
        assertTrue(sessions.store.state.value.completionHandled)
        assertFalse(sessions.syncCountdownClock())
        assertFalse(sessions.claimCountdownCompletion(timer.activeSessionId, timer.countdownEndAtEpochMillis))
        sessions.toggleCountdown()
        verifyEnded(early = false)
        assertEquals(before + 1, declinedCues())
        val restored = PomodoroCompanionStore.create(app)
        assertTrue(restored.state.value.completionHandled)
        assertFalse(restored.syncCountdownClock())
        val replacement = checkNotNull(sessions.store.beginStudyCountdown("下一轮", 15, System.currentTimeMillis()))
        assertFalse(sessions.claimCountdownCompletion(timer.activeSessionId, timer.countdownEndAtEpochMillis))
        assertEquals(replacement, sessions.store.state.value)
    }


    @Test fun finishedFocusDoesNotVerifyOrCancelTheOriginalStandingResponsibility() {
        val timer = start(elapsedMs = 900_010L)
        val now = Instant.now()
        val dutyPlan = RoleDayScheduleStore.arrange(app, role, "稍后核对学习进展", "继续原长期学习责任",
            now.plusSeconds(1500L), now, commitmentTaskId = duty.id)
        assertTrue(sessions.claimCountdownCompletion(timer.activeSessionId, timer.countdownEndAtEpochMillis))
        verifyEnded(early = false)
        val ended = endEvent().single()
        val view = CommitmentProofView(listOf(duty), listOf(ended))
        assertFalse(CommitmentOutcomeVerification.sharedCandidateContext(listOf(duty), view).contains(ended.id))
        val verification = CommitmentOutcomeVerification.settle(duty, listOf(ended.id),
            "本次计时虽然自然结束，仍需核实原约定的实际学习目标", view)
        assertFalse(verification.accepted)
        val pending = CommitmentTaskStore.snapshot(role).single { it.id == duty.id }
        assertEquals(CommitmentTaskStatus.WaitingForFeedback, pending.status)
        assertEquals(duty.nextCheckAt, pending.nextCheckAt)
        assertTrue(pending.completionEvidenceIds.isEmpty())
        assertEquals("planned", RoleDayScheduleStore.storedPlans(app, role)
            .single { it.id == dutyPlan.id }.status)
        assertEquals(ended, endEvent().single())
    }

    @Test fun staleAlarmAndOldWatchCannotSettleAReplacement() {
        val old = start()
        sessions.finishActiveSession()
        verifyEnded(early = true)
        val now = System.currentTimeMillis()
        val next = checkNotNull(sessions.store.beginStudyCountdown("新一轮", 15, now))
        prefs.edit().putString(active, JSONObject().put("id", "new-watch").put("characterId", "other")
            .put("startedAt", now).put("endsAt", next.countdownEndAtEpochMillis)
            .put("focusSessionId", next.activeSessionId).toString()).commit()
        drain()
        LuluStudyWatch.expireOrRestore(app, watch)
        assertFalse(LuluStudyWatch.stop(app, watch))
        assertNotNull(LuluStudyWatch.active(app, "other"))
        assertFalse(sessions.claimCountdownCompletion(old.activeSessionId, next.countdownEndAtEpochMillis))
        assertFalse(sessions.claimCountdownCompletion(next.activeSessionId, old.countdownEndAtEpochMillis))
        assertEquals(next, sessions.store.state.value)
    }

    @Test fun onlyTheMatchingAlarmCanWinBeforePauseAndPayOnceAcrossRestart() {
        val wallet = com.jiacimu.lulu.games.SkyfallLedger(app)
        val before = wallet.wallet("user", "你")
        val timer = checkNotNull(sessions.store.beginStudyCountdown("新一轮", 30,
            System.currentTimeMillis() - 1_800_010L))
        val id = timer.activeSessionId
        val end = timer.countdownEndAtEpochMillis
        assertFalse(sessions.claimCountdownCompletion("different", end))
        assertFalse(sessions.claimCountdownCompletion(id, end - 1))
        assertEquals(timer, sessions.store.state.value)
        assertTrue(sessions.claimCountdownCompletion(id, end))
        sessions.toggleCountdown()
        assertFalse(sessions.syncCountdownClock())
        assertFalse(sessions.claimCountdownCompletion(id, end))
        val restored = PomodoroCompanionStore.create(app)
        assertTrue(restored.state.value.completionHandled)
        assertFalse(restored.syncCountdownClock())
        assertEquals(before + 200L, wallet.wallet("user", "你"))
    }

    @Test fun oldPausedZeroWithoutADeadlineDoesNotEarnAColdCompletion() {
        val disk = app.getSharedPreferences("lulu_study_focus", Context.MODE_PRIVATE)
        for (saved in listOf(0, -1)) {
            disk.edit().putString("active_session_id", "legacy").putInt("countdown_remaining", saved)
                .putBoolean("countdown_running", false).putBoolean("completion_handled", false)
                .putLong("countdown_end", 0L).commit()
            val cold = PomodoroCompanionStore.create(app)
            assertFalse(cold.syncCountdownClock())
            assertFalse(cold.state.value.completionHandled)
            assertEquals(saved, disk.getInt("countdown_remaining", 1))
        }
    }
}
