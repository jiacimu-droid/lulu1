package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.MemoryTestEnvironment
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.ToolRouter
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SelfTodoScheduleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("lulu_self_todo_v2", Context.MODE_PRIVATE)
    private val date = LocalDate.of(2026, 12, 12)
    private val zone = ZoneId.systemDefault()
    private val now = date.atTime(10, 30).atZone(zone)
    private val nowInstant = now.toInstant()

    @Before fun setup() {
        assertTrue(prefs.edit().clear().putBoolean("legacy_imported", true).commit())
    }

    @After fun tearDown() {
        prefs.edit().clear().commit()
    }

    private fun write(args: JSONObject) = SelfTodoRoleManage.execute(app, args, nowInstant)
    private fun item(title: String = "复习") = JSONObject().put("title", title)
    private fun block() = item().put("startTime", "10:00").put("endTime", "11:00")
    private fun chain(vararg items: Any): JSONObject {
        val array = JSONArray()
        items.forEach { array.put(it) }
        return JSONObject().put("op", "plan_chain").put("items", array)
    }

    @Test fun sameIntervalInReceiptCardSnapshotAndLiveContextForSingleWeeklyAndChain() {
        for (args in listOf(block(), block().put("repeat", "weekly"), chain(block()))) {
            assertTrue(SelfTodoStore.save(app, emptyList()))
            val result = write(args)
            assertTrue(result.toString(), result.getBoolean("success"))
            assertTrue(result.getString("summary").contains("10:00–11:00"))
            val saved = SelfTodoStore.readForRole(app)!!
            val task = saved.single()
            assertEquals(task.id, result.getJSONArray("taskIds").getString(0))
            assertEquals(660, task.endMinutes)
            assertFalse(task.isDailyRoutine)
            assertTrue(SelfTodoCalendar.dailyRoutine(saved, date, now).isEmpty())
            val row = SelfTodoRoleRead.snapshot(saved, date, nowInstant)
                .getJSONArray("pending").getJSONObject(0)
            assertEquals("todo", row.getString("kind"))
            assertEquals("10:00", row.getString("time"))
            assertEquals("11:00", row.getString("endTime"))
            val entry = SelfTodoCalendar.plannerEntries(saved, now).single()
            assertEquals("10:00–11:00", entry.task.timeLabel())
            val start = now.minusMinutes(30)
            val end = now.plusMinutes(30)
            assertEquals(start.toInstant(), entry.startAt(zone))
            assertEquals(end.toInstant(), entry.endAt(zone))
            for (at in listOf(start.minusNanos(1), start, now, end.minusNanos(1), end)) {
                assertEquals(!at.isBefore(end), entry.isLateToday(at))
                val brief = SelfTodoRoleRead.briefContext(saved, at.toInstant())
                assertTrue(brief.contains("endAt=" + end.toInstant()))
                assertEquals(!at.isBefore(start) && at.isBefore(end), brief.contains("时段进行中"))
                assertEquals(!at.isBefore(end), brief.contains("原时段已结束；实际结果仍未知"))
            }
            assertEquals(saved, SelfTodoStore.readForRole(app))
        }
    }

    @Test fun weeklyTimeBelongsToOccurrenceNotFirstWeekAndSurvivesTitleEdit() {
        val first = date.minusWeeks(2)
        val logged = listOf(TodoCompletion(first, 123L))
        val t = TodoTask("old", "旧标题", "保留", first, 600, TodoRepeat.WEEKLY, 42L,
            completions = logged, reopened = setOf(first.plusWeeks(1)), endMinutes = 660)
        assertTrue(SelfTodoStore.save(app, listOf(t)))
        val original = SelfTodoStore.readForRole(app)!!.single()
        val edit = todoEditorSchedule(original.firstDate, original.endDate, original.minutes,
            original.endMinutes, original.repeat, original.dateSpecified)
        assertNull(edit.error)
        assertNotNull(SelfTodoStore.update(app) { listOf(original.copy(title = "新标题",
            minutes = edit.start, endMinutes = edit.end, endDate = edit.endDate,
            dateSpecified = edit.dateSpecified)) })
        val saved = SelfTodoStore.readForRole(app)!!
        assertEquals(t.copy(title = "新标题"), saved.single())
        val occurrence = SelfTodoCalendar.plannerEntries(saved, now).single()
        assertEquals(now.plusMinutes(30).toInstant(), occurrence.endAt(zone))
        assertFalse(occurrence.isLateToday(now))
    }

    @Test fun dailyWrapIsExplicitlyDistinctFromMultiDayAndEqualLocalClockTimes() {
        val tomorrow = date.plusDays(1)
        val overnight = item().put("startTime", "23:30").put("endTime", "07:00")
        val once = JSONObject(overnight.toString()).put("endDate", tomorrow.toString())
        val fullDay = block().put("endTime", "10:00").put("endDate", tomorrow.toString())
        assertTrue(write(chain(overnight.put("repeat", "daily"), once, fullDay)).getBoolean("success"))
        val (daily, span, dayLong) = SelfTodoStore.readForRole(app)!!
        val morning = tomorrow.atTime(6, 50).atZone(zone)
        val stop = morning.plusMinutes(10)
        assertEquals(date, SelfTodoCalendar.activePrevious(daily, morning))
        assertNull(SelfTodoCalendar.activePrevious(daily, stop))
        assertNull(SelfTodoCalendar.activePrevious(span, morning))
        assertEquals("23:30–次日 07:00", daily.timeLabel())
        assertEquals("首日 23:30–结束日 07:00", span.timeLabel())
        val event = SelfTodoCalendar.plannerEntries(listOf(span), morning).single()
        assertEquals(date.atTime(23, 30).atZone(zone).toInstant(), event.startAt(zone))
        assertEquals(stop.toInstant(), event.endAt(zone))
        assertFalse(event.isLateToday(morning))
        assertTrue(event.isLateToday(stop))
        val longEvent = TodoOccurrence(dayLong, tomorrow)
        assertTrue(longEvent.startAt(zone)!!.isBefore(longEvent.endAt(zone)))
        assertTrue(SelfTodoRoleRead.briefContext(listOf(span), morning.toInstant()).contains("时段进行中"))
        assertTrue(SelfTodoCalendar.complete(span, tomorrow, 100L).completions.isNotEmpty())
        assertTrue(SelfTodoStore.read(app).all { it.completions.isEmpty() })
    }

    @Test fun absentDateBlankTemplateFieldsAndLegacyAliasesRetainExistingDefaults() {
        val blank = item().put("date", " ").put("startTime", "").put("endTime", "")
            .put("repeat", "").put("endDate", "")
        val alias = item("B").put("startDate", "2028-02-29").put("time", "9:05")
            .put("startTime", "09:05").put("endTime", "10:00").put("repeat", " WEEKLY ")
        val chain = chain(blank, item("A"), alias)
        val revision = SelfTodoStore.revision.value
        val result = write(chain)
        assertEquals(3, result.getInt("createdCount"))
        assertEquals(revision + 1, SelfTodoStore.revision.value)
        val rows = SelfTodoStore.read(app)
        assertEquals(listOf(date, date, LocalDate.of(2028, 2, 29)), rows.map { it.firstDate })
        assertTrue(rows.take(2).all { it.repeat == TodoRepeat.ONCE && it.minutes == null })
        assertEquals("09:05–10:00", rows.last().timeLabel())
        assertEquals(TodoRepeat.WEEKLY, rows.last().repeat)
        assertEquals(rows.map { it.id }, (0..2).map { result.getJSONArray("taskIds").getString(it) })
    }

    @Test fun pointReminderUndatedAndLegacyRecordsStayIntact() {
        assertTrue(write(item().put("time", "10:00")).getBoolean("success"))
        val old = SelfTodoStore.read(app).single()
        val point = TodoOccurrence(old, date)
        assertEquals("10:00", old.timeLabel())
        assertFalse(point.isLateToday(now.minusMinutes(30).plusSeconds(59)))
        assertTrue(point.isLateToday(now.minusMinutes(29)))
        assertNull(point.endAt(zone))
        val malformed = old.copy(endMinutes = 600)
        val undated = old.copy(id = "undated", dateSpecified = false, minutes = null)
        assertTrue(SelfTodoStore.save(app, listOf(malformed, undated)))
        val raw = prefs.getString("tasks", null)
        val rows = SelfTodoStore.readForRole(app)!!
        assertEquals(listOf(malformed, undated), rows)
        assertNull(rows.first().timedEnd)
        assertFalse(SelfTodoRoleRead.briefContext(rows, nowInstant).contains("；endAt="))
        assertEquals(raw, prefs.getString("tasks", null))
        val cleared = todoEditorSchedule(date, date.plusDays(1), 600, 660, TodoRepeat.ONCE, false)
        assertNull(cleared.start)
        assertNull(cleared.end)
        assertNull(cleared.endDate)
        assertFalse(cleared.dateSpecified)
    }

    @Test fun invalidItemsNeverFallBackToTodayOrLoseAField() {
        val invalid = listOf(
            item().put("date", "2027-02-29") to "date",
            item().put("date", JSONObject.NULL) to "date",
            item().put("startDate", "2026-13-01") to "startDate",
            item().put("date", date.toString()).put("startDate", "2026-12-15") to "startDate",
            item().put("date", date.toString()).put("startDate", "not-a-date") to "startDate",
            item().put("endDate", "2027-02-29") to "endDate",
            item().put("endDate", date.toString()) to "endDate",
            item().put("endDate", date.minusDays(1).toString()) to "endDate",
            item().put("endDate", "2026-12-20").put("repeat", "weekly") to "endDate",
            item().put("repeat", "weeky") to "repeat",
            item().put("endTime", "11:00") to "endTime",
            block().put("startTime", "25:05") to "startTime",
            block().put("time", "9:30") to "time",
            block().put("time", 600) to "time",
            block().put("endTime", "24:61") to "endTime",
            block().put("endTime", "09:59") to "endTime",
            block().put("endTime", "09:59").put("repeat", "weekly") to "endTime",
            item().put("title", JSONArray()) to "title",
        )
        val before = prefs.all.toMap()
        val revision = SelfTodoStore.revision.value
        for ((args, field) in invalid) {
            val reply = write(args)
            assertFalse(args.toString(), reply.getBoolean("success"))
            assertEquals("invalid", reply.getString("status"))
            assertEquals(0, reply.getInt("invalidItemIndex"))
            assertEquals(field, reply.getString("field"))
            assertFalse(reply.has("taskIds"))
            assertEquals(before, prefs.all)
            assertEquals(revision, SelfTodoStore.revision.value)
        }
    }

    @Test fun equalSameDayClocksRejectedByWriterAndEditorAcrossAllRepeatModes() {
        for (repeat in TodoRepeat.values()) {
            val reply = write(block().put("repeat", repeat.name).put("endTime", "10:00"))
            assertEquals("invalid", reply.getString("status"))
            assertEquals("endTime", reply.getString("field"))
            assertNotNull(todoEditorSchedule(date, null, 600, 600, repeat, true).error)
            assertNull(todoEditorSchedule(date, null, 600, 660, repeat, true).error)
            assertEquals(660, todoEditorSchedule(date, null, 600, 660, repeat, true).end)
        }
        assertNull(todoEditorSchedule(date, null, 1410, 420, TodoRepeat.DAILY, true).error)
        assertNull(todoEditorSchedule(date, date.plusDays(1), 1410, 420, TodoRepeat.ONCE, true).error)
        assertNotNull(todoEditorSchedule(date, null, 1410, 420, TodoRepeat.ONCE, true).error)
        assertTrue(SelfTodoStore.read(app).isEmpty())
    }

    @Test fun editorKeepsBadEndDayVisibleUntilCorrectedOrClearedEvenWithoutClocks() {
        for (last in listOf(date, date.minusDays(1))) {
            val invalid = todoEditorSchedule(date, last, null, null, TodoRepeat.ONCE, true)
            assertEquals(last, invalid.endDate)
            assertNotNull(invalid.error)
            val moved = todoEditorSchedule(date.plusDays(1), last, 600, 660, TodoRepeat.ONCE, true)
            assertEquals(last, moved.endDate)
            assertNotNull(moved.error)
        }
        val fixed = todoEditorSchedule(date, date.plusDays(1), null, null, TodoRepeat.ONCE, true)
        assertEquals(date.plusDays(1), fixed.endDate)
        assertNull(fixed.error)
        val cleared = todoEditorSchedule(date, null, null, null, TodoRepeat.ONCE, true)
        assertNull(cleared.endDate)
        assertNull(cleared.error)
    }

    @Test fun noPartialChainWritesNoMigrationAndFailureIdentifiesTheBadMember() {
        val old = TodoTask("old", "原计划", "不改", date, null, TodoRepeat.ONCE, 99L)
        assertTrue(SelfTodoStore.save(app, listOf(old)))
        assertTrue(prefs.edit().remove("legacy_imported").commit())
        val before = prefs.all.toMap()
        val revision = SelfTodoStore.revision.value
        for ((bad, field) in listOf(JSONObject.NULL to "items", 42 to "items", item(" ") to "title",
            item().put("date", "2027-02-29") to "date", block().put("endTime", "10:00") to "endTime")) {
            for (index in 0..2) {
                val members = arrayOf<Any>(block(), item("B"), item("C"))
                members[index] = bad
                val reply = write(chain(*members))
                assertEquals("invalid", reply.getString("status"))
                assertEquals(index, reply.getInt("invalidItemIndex"))
                assertEquals(field, reply.getString("field"))
                assertFalse(reply.has("createdCount"))
                assertEquals(before, prefs.all)
                assertEquals(revision, SelfTodoStore.revision.value)
            }
        }
        for (bad in listOf(chain(), chain(*Array(13) { item() }), JSONObject().put("op", "plan_chain"))) {
            assertFalse(write(bad).getBoolean("success"))
            assertEquals(before, prefs.all)
        }
    }

    @Test fun routerPersistsInvalidReceiptAndOnlyCorrectedNewRequestWritesOnce() = runBlocking {
        MemoryTestEnvironment.release()
        try {
            LuluRepositories.initialize(app)
            SharedExperienceTimeline.initialize(app)
            val role = MigratedDomainStores.characters.create("日程验证").characterId
            val request = "schedule-" + UUID.randomUUID()
            val invalid = chain(block(), item("B").put("date", "2027-02-29"))
            suspend fun route(id: String, args: JSONObject) = JSONObject(ToolRouter.execute(
                app, role, "manage_self_todo", args, requestId = id))
            val first = route(request, invalid)
            assertEquals(first.toString(), "invalid", first.getString("status"))
            assertFalse(first.getBoolean("success"))
            val stored = app.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE)
                .getString("$role:$request", null)
            assertEquals("invalid", JSONObject(requireNotNull(stored)).getString("status"))
            val replay = route(request, invalid)
            assertTrue(replay.getBoolean("replayedHistoricalReceipt"))
            assertFalse(replay.getBoolean("success"))
            assertTrue(SelfTodoStore.read(app).isEmpty())
            val valid = chain(block(), item("B").put("date", "2028-02-29"))
            val fixed = route("$request-new", valid)
            assertTrue(fixed.toString(), fixed.getBoolean("success"))
            assertEquals(2, fixed.getInt("createdCount"))
            assertTrue(route("$request-new", valid).getBoolean("replayedHistoricalReceipt"))
            assertEquals(2, SelfTodoStore.read(app).size)
        } finally {
            MemoryTestEnvironment.release()
        }
    }
}
