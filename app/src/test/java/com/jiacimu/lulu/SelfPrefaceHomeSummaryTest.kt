package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.study.PomodoroCompanionStore
import com.jiacimu.lulu.study.PomodoroTimerMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SelfPrefaceHomeSummaryTest {
    @Test fun nextArrangementSkipsCompletedAndPastBlocks() {
        val today = LocalDate.of(2026, 11, 29)
        fun block(id: String, minute: Int, done: Boolean = false) = TodoTask(
            id = id, title = id, note = "", firstDate = today,
            minutes = minute, repeat = TodoRepeat.DAILY, createdAt = 0L,
            completions = if (done) listOf(TodoCompletion(today, 1L)) else emptyList(),
        )
        val tasks = listOf(block("早餐", 480), block("午餐", 720, true), block("散步", 1080))
        assertEquals("18:00 · 散步", selfPrefaceNextArrangement(tasks, today.atTime(11, 0)))
        assertEquals("明日 08:00 · 早餐", selfPrefaceNextArrangement(tasks, today.atTime(19, 0)))
        assertEquals("暂无固定安排", selfPrefaceNextArrangement(emptyList(), today.atTime(11, 0)))
        assertEquals("安排暂不可读", selfPrefaceNextArrangement(null, today.atTime(11, 0)))
    }

    @Test fun dailyFocusExcludesPausesAndSurvivesMidnightAndReload() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.getSharedPreferences("lulu_study_focus", Context.MODE_PRIVATE).edit().clear().commit()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.of(2026, 11, 29)
        val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val minute = 60_000L
        val timer = PomodoroCompanionStore.create(context)
        timer.beginSession("学习", PomodoroTimerMode.CountUp, midnight - 10 * minute)
        assertEquals(300L, timer.todayFocusSeconds(midnight + 5 * minute, zone))
        timer.toggleCountUp(midnight + 5 * minute)
        assertEquals(300L, timer.todayFocusSeconds(midnight + 9 * minute, zone))
        assertEquals(600L, timer.todayFocusSeconds(midnight - 1L, zone))
        val restored = PomodoroCompanionStore.create(context)
        restored.toggleCountUp(midnight + 10 * minute)
        restored.stopCountUp(midnight + 20 * minute)
        assertEquals(900L, restored.todayFocusSeconds(midnight + 21 * minute, zone))
        restored.clearSession()
        assertEquals(900L, PomodoroCompanionStore.create(context).todayFocusSeconds(midnight + 22 * minute, zone))
    }

    @Test fun focusHistoryKeepsRealIntervalsAcrossPauseMidnightAndReload() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_study_focus", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val zone = ZoneId.systemDefault()
        val day = LocalDate.of(2026, 11, 29)
        val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val minute = 60_000L
        val timer = PomodoroCompanionStore.create(context)
        timer.beginSession("刑法", PomodoroTimerMode.CountUp, midnight - 10 * minute)
        assertEquals(5 * minute, timer.focusHistory(day, midnight + 5 * minute, zone).totalMillis)
        timer.toggleCountUp(midnight + 5 * minute)
        val restored = PomodoroCompanionStore.create(context)
        restored.toggleCountUp(midnight + 10 * minute)
        restored.stopCountUp(midnight + 20 * minute)
        restored.clearSession()
        val reader = PomodoroCompanionStore.create(context)
        val previous = reader.focusHistory(day.minusDays(1), midnight + 30 * minute, zone)
        assertEquals(10 * minute, previous.totalMillis)
        assertEquals(midnight, previous.intervals.single().endMillis)
        val history = reader.focusHistory(day, midnight + 30 * minute, zone)
        assertEquals(15 * minute, history.totalMillis)
        assertEquals(0L, history.unitemizedMillis)
        assertEquals(listOf(midnight + 10 * minute, midnight), history.intervals.map { it.startMillis })
        assertEquals(listOf(midnight + 20 * minute, midnight + 5 * minute), history.intervals.map { it.endMillis })
        assertEquals(listOf("刑法", "刑法"), history.intervals.map { it.task })
        prefs.edit().putLong("focus_day_ms_$day", 20 * minute).commit()
        assertEquals(5 * minute, reader.focusHistory(day, midnight + 30 * minute, zone).unitemizedMillis)
    }

    @Test fun focusDailyTotalsAndPeriodMeansIncludeZeroDaysButExcludeFuture() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_study_focus", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.of(2026, 12, 5)
        val start = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val hour = 3_600_000L
        prefs.edit().putLong("focus_day_ms_${today.minusDays(2)}", 3 * hour)
            .putLong("focus_day_ms_${today.minusDays(1)}", 2 * hour).commit()
        val timer = PomodoroCompanionStore.create(context)
        timer.beginSession("学习", PomodoroTimerMode.CountUp, start)
        val totals = timer.focusDailyTotals(today.minusDays(6), today.plusDays(3), start + 2 * hour, zone)
        assertEquals(7, totals.size)
        assertEquals(0L, totals.getValue(today.minusDays(6)))
        assertEquals(2 * hour, totals.getValue(today))
        assertEquals(hour, com.jiacimu.lulu.study.focusPeriodAverage(totals, today.minusDays(6), today))
        assertEquals(7 * hour / 5, com.jiacimu.lulu.study.focusPeriodAverage(totals, today.withDayOfMonth(1), today))
        timer.toggleCountUp(start + 2 * hour)
        assertEquals(totals, PomodoroCompanionStore.create(context).focusDailyTotals(
            today.minusDays(6), today, start + 3 * hour, zone))
    }

    @Test fun lateCountdownCompletionDoesNotCountTimeAfterDeadline() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.getSharedPreferences("lulu_study_focus", Context.MODE_PRIVATE).edit().clear().commit()
        val zone = ZoneId.systemDefault()
        val start = LocalDate.of(2026, 11, 29).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val timer = PomodoroCompanionStore.create(context)
        timer.setDuration(2)
        timer.beginSession("学习", PomodoroTimerMode.Countdown, start)
        assertEquals(120L, timer.todayFocusSeconds(start + 600_000L, zone))
        timer.syncCountdownClock(start + 600_000L)
        assertEquals(120L, timer.todayFocusSeconds(start + 600_001L, zone))
        timer.clearSession()
        val restored = PomodoroCompanionStore.create(context)
        assertEquals(120L, restored.todayFocusSeconds(start + 600_002L, zone))
        val history = restored.focusHistory(LocalDate.of(2026, 11, 29), start + 600_002L, zone)
        assertEquals(120_000L, history.totalMillis)
        assertEquals(start + 120_000L, history.intervals.single().endMillis)
    }
}
