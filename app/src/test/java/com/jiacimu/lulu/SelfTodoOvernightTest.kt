package com.jiacimu.lulu

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SelfTodoOvernightTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("lulu_self_todo_v2", Context.MODE_PRIVATE)
    private val oldZone = TimeZone.getDefault()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val startDay = LocalDate.of(2026, 12, 11)
    private val today = startDay.plusDays(1)
    private val at = today.atTime(6, 50).atZone(zone)
    private val night = TodoTask("x", "休息", "private-note", startDay, 1410, TodoRepeat.DAILY,
        1, endMinutes = 420)

    @Before fun before() {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        prefs.edit().clear().putBoolean("legacy_imported", true).commit()
    }

    @After fun after() {
        prefs.edit().clear().commit()
        app.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .edit().remove("overnight-role:self_todo_watch").commit()
        TimeZone.setDefault(oldZone)
    }

    @Test fun midnightUntilButNotIncludingEndAndNextEveningHasItsOwnDate() {
        val data = listOf(night)
        val midnight = today.atStartOfDay(zone)
        for (now in listOf(midnight.minusMinutes(1), midnight, at, at.plusMinutes(10).minusNanos(1),
            at.plusMinutes(10), today.atTime(23, 31).atZone(zone))) {
            val day = now.toLocalDate()
            val active = day == today && now.hour < 7
            val expected = if (active) listOf(startDay, today) else listOf(day)
            val ui = SelfTodoCalendar.dailyRoutine(data, day, now)
            val widget = SelfTodoCalendar.plannerEntries(data, now)
            assertEquals(expected, ui.map { it.date })
            assertEquals(ui, widget)
            assertEquals(expected.size, widget.map { it.plannerTitle() }.distinct().size)
            assertEquals(if (active) 1 else 0, widget.count { it.carriedOver })
            assertTrue(ui.none { SelfTodoCalendar.section(it, day) == TodoSection.OVERDUE })
            val result = SelfTodoRoleRead.snapshot(data, day, now.toInstant())
            assertEquals(1, result.getInt("scheduledTodayCount"))
            assertEquals(1, result.getInt("pendingTodayCount"))
            assertEquals(0, result.getInt("overdueCount"))
            assertEquals(expected.size, result.getInt("pendingTotalInScope"))
            val rows = result.getJSONArray("pending")
            assertEquals(expected.map { it.toString() }, (0 until rows.length()).map {
                rows.getJSONObject(it).getString("dueDate")
            })
            if (active) assertEquals("ongoing_from_yesterday", rows.getJSONObject(0).getString("state"))
            val msg = SelfTodoRoleRead.briefContext(data, now.toInstant())
            assertFalse(msg.contains(night.note))
            assertEquals(expected.size, msg.lines().count { it.startsWith("taskId=x；") })
            if (active) {
                assertTrue(msg.contains("日期=$startDay"))
                assertTrue(msg.contains("时段进行中"))
                assertTrue(msg.contains("尚未开始"))
            }
        }
    }

    @Test fun morningCheckRecordsYesterdayOnlyAndRepeatTapDoesNotConsumeTonight() {
        assertTrue(SelfTodoStore.save(app, listOf(night)))
        val stamp = at.toInstant().toEpochMilli()
        assertTrue(SelfTodoStore.completeFromWidget(app, "x", startDay, stamp))
        assertFalse(SelfTodoStore.completeFromWidget(app, "x", startDay, stamp + 10))
        val saved = SelfTodoStore.readForRole(app)!!
        assertEquals(listOf(TodoCompletion(startDay, stamp)), saved.single().completions)
        val result = SelfTodoRoleRead.snapshot(saved, today, at.toInstant())
        assertEquals(0, result.getInt("scheduledTodayCompletedCount"))
        assertEquals(startDay.toString(), result.getJSONArray("completedToday")
            .getJSONObject(0).getString("scheduledDate"))
        assertEquals(1, result.getInt("checkedTodayCount"))
        assertTrue(SelfTodoRoleRead.briefContext(saved, at.toInstant()).contains("$startDay 开始的安排"))
        val evening = at.withHour(23)
        assertEquals(today, SelfTodoCalendar.plannerEntries(saved, evening).single().date)
        assertTrue(SelfTodoStore.completeFromWidget(app, "x", today, evening.toInstant().toEpochMilli()))
        assertEquals(listOf(startDay, today), SelfTodoStore.read(app).single().completions.map { it.date })
    }

    @Test fun explicitlyCheckingTonightDoesNotConsumeYesterdayAndChangedEndRejectsStaleTap() {
        assertTrue(SelfTodoStore.save(app, listOf(night)))
        val stamp = at.toInstant().toEpochMilli()
        assertTrue(SelfTodoStore.completeFromWidget(app, "x", today, stamp))
        val once = SelfTodoStore.read(app)
        assertEquals(startDay, SelfTodoCalendar.plannerEntries(once, at).single().date)
        assertEquals(today, once.single().completions.single().date)
        val result = SelfTodoRoleRead.snapshot(once, today, at.toInstant())
        assertEquals(1, result.getInt("scheduledTodayCompletedCount"))
        assertEquals(0, result.getInt("pendingTodayCount"))
        assertEquals("ongoing_from_yesterday", result.getJSONArray("pending").getJSONObject(0).getString("state"))
        assertNotNull(SelfTodoStore.update(app) { tasks -> tasks.map { it.copy(endMinutes = 390) } })
        assertFalse(SelfTodoStore.completeFromWidget(app, "x", startDay, stamp))
        assertEquals(once.single().completions, SelfTodoStore.read(app).single().completions)
    }

    @Test fun undoDoesNotDuplicateYesterdayOrCountItAsOverdueUntilTheIntervalEnds() {
        val bothDone = night.copy(completions = listOf(TodoCompletion(startDay, 1), TodoCompletion(today, 2)))
        val reopened = SelfTodoCalendar.undo(bothDone, startDay, today)
        val pending = SelfTodoCalendar.plannerEntries(listOf(reopened), at)
        assertEquals(startDay, pending.single().date)
        assertTrue(pending.single().carriedOver)
        val result = SelfTodoRoleRead.snapshot(listOf(reopened), today, at.toInstant())
        assertEquals(0, result.getInt("overdueCount"))
        assertEquals(0, result.getInt("pendingTodayCount"))
        assertEquals(1, result.getInt("scheduledTodayCompletedCount"))
        assertEquals(1, result.getInt("pendingTotalInScope"))
        val afterEnd = at.plusMinutes(10)
        assertTrue(SelfTodoCalendar.plannerEntries(listOf(reopened), afterEnd).isEmpty())
        val overdue = SelfTodoRoleRead.snapshot(listOf(reopened), today, afterEnd.toInstant(),
            JSONObject().put("scope", "all"))
        assertEquals("overdue", overdue.getJSONArray("pending").getJSONObject(0).getString("state"))
        assertTrue(SelfTodoStore.save(app, listOf(reopened)))
        assertFalse(SelfTodoStore.completeFromWidget(app, "x", startDay, afterEnd.toInstant().toEpochMilli()))
    }

    @Test fun noSyntheticPriorBeforeFirstAfterCompleteAfterEditOrForOtherRepeatModes() {
        for (task in listOf(night.copy(firstDate = today), night.copy(endMinutes = null),
            night.copy(minutes = null), night.copy(minutes = 360), night.copy(endMinutes = 0),
            night.copy(repeat = TodoRepeat.ONCE, endDate = today.plusDays(3)),
            night.copy(repeat = TodoRepeat.WEEKLY), night.copy(completions = listOf(TodoCompletion(startDay, 1))))) {
            assertNull(SelfTodoCalendar.activePrevious(task, at))
            assertTrue(SelfTodoStore.save(app, listOf(task)))
            assertFalse(SelfTodoStore.completeFromWidget(app, "x", startDay, at.toInstant().toEpochMilli()))
        }
    }

    @Test fun oldFileWithoutEndIsReadOnlyAndWatchOffOrDeletedDoesNotCreateAPrompt() {
        val row = JSONObject().put("id", night.id).put("title", night.title).put("note", night.note)
            .put("firstDate", startDay.toString()).put("minutes", 1410).put("repeat", "DAILY")
        val original = JSONArray().put(row).toString()
        assertTrue(prefs.edit().putString("tasks", original).commit())
        assertNull(SelfTodoCalendar.activePrevious(SelfTodoStore.readForRole(app)!!.single(), at))
        assertEquals(original, prefs.getString("tasks", ""))
        assertTrue(SelfTodoStore.save(app, listOf(night)))
        assertTrue(SelfTodoRoleRead.setContinuousWatchEnabled(app, "overnight-role", false))
        val quiet = SelfTodoRoleRead.opportunityForCharacter(app, "overnight-role", at.toInstant())
        assertFalse(quiet.contains(night.title))
        assertFalse(quiet.contains("taskId=x"))
        assertTrue(SelfTodoRoleManage.execute(app, JSONObject().put("op", "delete").put("taskId", "x"),
            at.toInstant()).getBoolean("success"))
        assertFalse(SelfTodoStore.completeFromWidget(app, night.id, startDay, at.toInstant().toEpochMilli()))
        assertTrue(SelfTodoStore.read(app).isEmpty())
        assertFalse(SelfTodoRoleRead.opportunity(app, at.toInstant()).contains("taskId=x"))
    }

    @Test fun sameInstantUsesDeviceZoneAndDstUsesWallClockNotTwentyFourHours() {
        assertEquals(startDay, SelfTodoCalendar.activePrevious(night, at.withZoneSameInstant(ZoneId.of("Asia/Kathmandu"))))
        assertNull(SelfTodoCalendar.activePrevious(night, at.withZoneSameInstant(ZoneId.of("Asia/Tokyo"))))
        assertNull(SelfTodoCalendar.activePrevious(night, at.withZoneSameInstant(ZoneId.of("America/Los_Angeles"))))
        val ny = ZoneId.of("America/New_York")
        for (day in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            val task = night.copy(firstDate = day.minusDays(1))
            val instant = day.atTime(6, 50).atZone(ny)
            assertEquals(day.minusDays(1), SelfTodoCalendar.activePrevious(task, instant))
            assertNull(SelfTodoCalendar.activePrevious(task, instant.plusMinutes(10)))
            val ongoing = SelfTodoCalendar.plannerEntries(listOf(task), instant).first()
            assertEquals(instant.plusMinutes(10).toInstant(), ongoing.endAt(ny))
        }
    }

    @Test fun allScopePagingPreservesDistinctTaskDatePairsAndUnrelatedOverdue() {
        val rows = (0 until 34).map { night.copy(id = "id-$it") } + night.copy(
            id = "late", repeat = TodoRepeat.ONCE,
        )
        val now = at.toInstant()
        val todayView = SelfTodoRoleRead.snapshot(rows, today, now)
        assertEquals(34, todayView.getInt("scheduledTodayCount"))
        assertEquals(34, todayView.getInt("ongoingFromYesterdayCount"))
        assertEquals(1, todayView.getInt("overdueCount"))
        assertEquals(68, todayView.getJSONArray("pending").length())
        val seen = mutableSetOf<Pair<String, String>>()
        var offset = 0
        do {
            val page = SelfTodoRoleRead.snapshot(rows, today, now,
                JSONObject().put("scope", "all").put("offset", offset))
            val list = page.getJSONArray("pending")
            assertTrue(list.length() in 1..30)
            for (i in 0 until list.length()) {
                val row = list.getJSONObject(i)
                assertTrue(seen.add(row.getString("taskId") to row.getString("dueDate")))
            }
            offset = page.optInt("nextOffset", -1)
        } while (offset >= 0)
        assertEquals(69, seen.size)
    }
}
