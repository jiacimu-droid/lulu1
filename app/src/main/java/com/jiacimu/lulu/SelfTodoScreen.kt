package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

/** Migration input from the former undated "所行" notes. */
internal data class LegacySelfTodo(
    val id: String,
    val title: String,
    val note: String,
    val done: Boolean,
    val updatedAt: Long,
)

internal const val DAILY_TIMETABLE_TITLE = "每日时间表"

internal enum class TodoRepeat { ONCE, DAILY, WEEKLY }
internal data class TodoCompletion(val date: LocalDate, val completedAt: Long)

/** An omitted end day is a single-day plan; an explicit bad range is not. */
internal fun todoSpanError(first: LocalDate, last: LocalDate?, repeat: TodoRepeat): String? = when {
    last == null -> null
    repeat != TodoRepeat.ONCE -> "跨日结束日期仅适用于单次事项"
    !last.isAfter(first) -> "跨日结束日期须晚于开始日期，单日事项请清除结束日期"
    else -> null
}

/** Daily clock pairs can wrap. A multi-day one-off already has an explicit end day. */
internal fun todoClockError(start: Int?, end: Int?, repeat: TodoRepeat, dateSpan: Boolean): String? =
    when {
        end == null -> null
        start == null -> "设置结束时间前请先指定开始时间"
        dateSpan && repeat == TodoRepeat.ONCE -> null
        start == end -> "结束时间需与开始时间不同"
        end < start && repeat != TodoRepeat.DAILY ->
            if (repeat == TodoRepeat.ONCE) "跨日时段请指定结束日期" else "每周事项的结束时间需晚于开始时间"
        else -> null
    }

internal data class TodoTask(
    val id: String,
    val title: String,
    val note: String,
    val firstDate: LocalDate,
    val minutes: Int?,
    val repeat: TodoRepeat,
    val createdAt: Long,
    val completions: List<TodoCompletion> = emptyList(),
    val reopened: Set<LocalDate> = emptySet(),
    // Old saved scheduled items remain scheduled; legacy undated imports opt out.
    val dateSpecified: Boolean = true,
    val endMinutes: Int? = null,
    val endDate: LocalDate? = null,
) {
    val isDailyRoutine: Boolean get() = repeat == TodoRepeat.DAILY && minutes != null
    val endsNextDay: Boolean get() = repeat == TodoRepeat.DAILY && minutes != null &&
        endMinutes != null && endMinutes < minutes
    val isDateSpan: Boolean get() = repeat == TodoRepeat.ONCE && dateSpecified &&
        endDate != null && endDate.isAfter(firstDate)

    // A valid time interval is independent of the page on which it appears.
    // Malformed legacy values remain stored; they are not invented deadlines.
    val timedEnd: Int? get() = endMinutes?.takeIf {
        todoClockError(minutes, it, repeat, isDateSpan) == null
    }

    fun timeLabel(): String? {
        val start = minutes ?: return null
        val end = timedEnd ?: return todoClockTime(start)
        if (isDateSpan) return "首日 ${todoClockTime(start)}–结束日 ${todoClockTime(end)}"
        val endLabel = if (endsNextDay) "次日 " else ""
        return todoClockTime(start) + "–" + endLabel + todoClockTime(end)
    }

    fun dateSpanLabel(today: LocalDate? = null): String? {
        val end = endDate?.takeIf { isDateSpan } ?: return null
        val totalDays = ChronoUnit.DAYS.between(firstDate, end).toInt() + 1
        val fmt = java.time.format.DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
        val base = "${firstDate.format(fmt)}–${end.format(fmt)}（共${totalDays}天）"
        if (today != null && !today.isBefore(firstDate) && !today.isAfter(end)) {
            val dayIndex = ChronoUnit.DAYS.between(firstDate, today).toInt() + 1
            return "$base · 第${dayIndex}/${totalDays}天"
        }
        return base
    }
}

internal fun todoClockTime(minutes: Int): String =
    String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)

/** date is the checkmark day. For an overnight routine it stays the start day;
 * for a multi-day one-off it can be any day in the span. */
internal data class TodoOccurrence @JvmOverloads constructor(
    val task: TodoTask, val date: LocalDate, val carriedOver: Boolean = false,
) {
    fun startAt(zone: ZoneId): Instant? = task.minutes?.let {
        val startDay = if (task.isDateSpan && task.timedEnd != null) task.firstDate else date
        startDay.atStartOfDay().plusMinutes(it.toLong()).atZone(zone).toInstant()
    }

    fun endAt(zone: ZoneId): Instant? = task.timedEnd?.let {
        val endDay = task.endDate?.takeIf { task.isDateSpan }
            ?: date.plusDays(if (task.endsNextDay) 1 else 0)
        endDay.atStartOfDay().plusMinutes(it.toLong()).atZone(zone).toInstant()
    }

    fun isLateToday(now: ZonedDateTime): Boolean {
        if (SelfTodoCalendar.section(this, now.toLocalDate()) != TodoSection.TODAY_SPECIAL) return false
        val start = task.minutes ?: return false
        // The same half-open interval as the role's live projection; point
        // reminders keep the old whole-minute grace at the start.
        val end = endAt(now.zone)
        return if (end != null) !now.toInstant().isBefore(end)
            else now.toLocalTime().toSecondOfDay() / 60 > start
    }

    fun plannerTitle(): String = when {
        carriedOver -> "昨天开始 · ${task.title}"
        task.endsNextDay -> "今天开始 · ${task.title}"
        else -> task.title
    }
}
internal enum class TodoSection { TODAY_SPECIAL, DAILY, REGULAR, UPCOMING, OVERDUE }

/**
 * A recurring task is one definition with dated completion records, not a task
 * deleted and recreated at midnight. A deliberately restored old occurrence
 * is kept as an overdue item until completed again.
 */
internal object SelfTodoCalendar {
    // Only the previously scheduled, still-open interval may bridge midnight.
    // This projects a plan, never a proof of sleep, completion or a new duty.
    fun activePrevious(task: TodoTask, now: ZonedDateTime): LocalDate? {
        if (!task.endsNextDay || !task.firstDate.isBefore(now.toLocalDate())) return null
        val previous = now.toLocalDate().minusDays(1)
        val row = TodoOccurrence(task, previous)
        val start = row.startAt(now.zone) ?: return null
        val end = row.endAt(now.zone) ?: return null
        if (now.toInstant().isBefore(start) || !now.toInstant().isBefore(end)) return null
        return previous.takeUnless { date -> task.completions.any { it.date == date } }
    }

    private fun occurrences(
        task: TodoTask, dates: Set<LocalDate>, today: LocalDate, now: ZonedDateTime?,
    ): List<TodoOccurrence> {
        val prior = now?.takeIf { it.toLocalDate() == today }?.let { activePrevious(task, it) }
        // A user may have explicitly undone yesterday's check before this projection.
        return (if (prior == null) dates else dates + prior).map { TodoOccurrence(task, it, it == prior) }
    }

    @JvmOverloads
    fun pending(task: TodoTask, today: LocalDate, now: ZonedDateTime? = null): List<TodoOccurrence> {
        // A one-off item remains completed even when its date is edited later.
        if (task.repeat == TodoRepeat.ONCE && task.completions.isNotEmpty()) return emptyList()
        val completed = task.completions.map { it.date }.toSet()
        val due = dueDate(task, today)
        val extra = if (task.repeat == TodoRepeat.ONCE) emptySet() else task.reopened
        return occurrences(task, (extra + due) - completed, today, now)
    }

    private fun dueDate(task: TodoTask, today: LocalDate): LocalDate =
        when (task.repeat) {
            TodoRepeat.ONCE -> when {
                !task.dateSpecified -> today
                task.isDateSpan -> {
                    val end = task.endDate!!
                    when {
                        today.isBefore(task.firstDate) -> task.firstDate
                        today.isAfter(end) -> end
                        else -> today
                    }
                }
                else -> task.firstDate
            }
            TodoRepeat.DAILY -> if (today.isBefore(task.firstDate)) task.firstDate else today
            TodoRepeat.WEEKLY -> {
                if (today.isBefore(task.firstDate)) task.firstDate
                else task.firstDate.plusDays((ChronoUnit.DAYS.between(task.firstDate, today) / 7) * 7)
            }
        }
    /** Shared owner/character display priority, without changing durable dates. */
    fun section(occurrence: TodoOccurrence, today: LocalDate): TodoSection = when {
        occurrence.task.repeat == TodoRepeat.ONCE && !occurrence.task.dateSpecified ->
            TodoSection.REGULAR
        occurrence.carriedOver -> TodoSection.DAILY
        occurrence.date.isBefore(today) -> TodoSection.OVERDUE
        occurrence.date.isAfter(today) -> TodoSection.UPCOMING
        occurrence.task.repeat == TodoRepeat.DAILY -> TodoSection.DAILY
        else -> TodoSection.TODAY_SPECIAL
    }

    fun order(occurrences: List<TodoOccurrence>, today: LocalDate): List<TodoOccurrence> =
        occurrences.sortedWith(compareBy<TodoOccurrence> { section(it, today).ordinal }
            .thenBy { if (section(it, today) == TodoSection.OVERDUE)
                -it.date.toEpochDay() else it.date.toEpochDay() }
            .thenBy { it.task.minutes ?: Int.MAX_VALUE }
            .thenBy { it.task.createdAt }
            .thenBy { it.task.id })

    @JvmOverloads
    fun allPending(tasks: List<TodoTask>, today: LocalDate, now: ZonedDateTime? = null): List<TodoOccurrence> =
        order(tasks.flatMap { pending(it, today, now) }, today)

    fun plannerEntries(tasks: List<TodoTask>, now: ZonedDateTime): List<TodoOccurrence> =
        allPending(tasks, now.toLocalDate(), now).filter { it.carriedOver || it.date == now.toLocalDate() }

    /** Keep checked blocks on today's timetable while the next day gets its own checkmarks. */
    @JvmOverloads
    fun dailyRoutine(tasks: List<TodoTask>, today: LocalDate, now: ZonedDateTime? = null): List<TodoOccurrence> =
        order(tasks.filter { it.isDailyRoutine }.flatMap { task ->
            val due = dueDate(task, today)
            val restored = task.reopened.filter { date -> task.completions.none { it.date == date } }
            occurrences(task, restored.toSet() + due, today, now)
        }, today)

    fun complete(task: TodoTask, date: LocalDate, at: Long): TodoTask =
        if (task.completions.any { it.date == date }) task
        else task.copy(
            completions = task.completions + TodoCompletion(date, at),
            reopened = task.reopened - date,
        )

    fun undo(task: TodoTask, date: LocalDate, today: LocalDate): TodoTask {
        val remaining = task.completions.filterNot { it.date == date }
        // Restoring yesterday's recurring completion must also show up in the
        // pending list, not vanish behind today's independently completed item.
        val needsExplicitOccurrence = task.repeat != TodoRepeat.ONCE &&
            date != dueDate(task, today)
        return task.copy(
            completions = remaining,
            reopened = if (needsExplicitOccurrence) task.reopened + date else task.reopened - date,
        )
    }
}

internal object SelfTodoStore {
    private const val PREF = "lulu_self_todo_v2"
    private const val TASKS = "tasks"
    private const val MIGRATED = "legacy_imported"
    private val mutationLock = Any()
    private val revisions = MutableStateFlow(0L)
    /** Both the full 自序 list and dashboard widgets observe the same persisted version. */
    val revision = revisions.asStateFlow()

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun read(context: Context): List<TodoTask> = readStrict(context).orEmpty()

    /** Unlike the UI fallback, the tool must never report corrupt storage as empty. */
    internal fun readStrict(context: Context): List<TodoTask>? = runCatching {
        val array = JSONArray(preferences(context).getString(TASKS, "[]"))
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val firstDate = runCatching { LocalDate.parse(item.getString("firstDate")) }
                .getOrElse { LocalDate.now() }
            val repeat = runCatching { TodoRepeat.valueOf(item.optString("repeat")) }
                .getOrDefault(TodoRepeat.ONCE)
            val log = item.optJSONArray("completions") ?: JSONArray()
            val completed = (0 until log.length()).mapNotNull { i ->
                val obj = log.optJSONObject(i) ?: return@mapNotNull null
                val date = runCatching { LocalDate.parse(obj.getString("date")) }.getOrNull()
                    ?: return@mapNotNull null
                TodoCompletion(date, obj.optLong("at"))
            }
            val reopened = item.optJSONArray("reopened") ?: JSONArray()
            TodoTask(
                id = id,
                title = item.optString("title"),
                note = item.optString("note"),
                firstDate = firstDate,
                minutes = if (item.isNull("minutes")) null else item.optInt("minutes").coerceIn(0, 1439),
                repeat = repeat,
                createdAt = item.optLong("createdAt"),
                completions = completed,
                reopened = (0 until reopened.length()).mapNotNull { i ->
                    runCatching { LocalDate.parse(reopened.getString(i)) }.getOrNull()
                }.toSet(),
                dateSpecified = item.optBoolean("dateSpecified", true),
                endMinutes = item.optInt("endMinutes", -1).takeIf { it in 0..1439 },
                endDate = item.optString("endDate").takeIf(String::isNotBlank)
                    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    ?.takeIf { it.isAfter(firstDate) },
            )
        }
    }.getOrNull()

    private fun encode(tasks: List<TodoTask>): String {
        val array = JSONArray()
        tasks.forEach { item ->
            val logs = JSONArray()
            item.completions.forEach { log ->
                logs.put(JSONObject().put("date", log.date.toString()).put("at", log.completedAt))
            }
            val reopened = JSONArray()
            item.reopened.forEach { reopened.put(it.toString()) }
            array.put(
                JSONObject().put("id", item.id).put("title", item.title)
                    .put("note", item.note).put("firstDate", item.firstDate.toString())
                    .put("minutes", item.minutes ?: JSONObject.NULL)
                    .put("endMinutes", item.endMinutes ?: JSONObject.NULL)
                    .put("repeat", item.repeat.name).put("createdAt", item.createdAt)
                    .put("dateSpecified", item.dateSpecified)
                    .put("endDate", item.endDate?.toString() ?: JSONObject.NULL)
                    .put("completions", logs).put("reopened", reopened),
            )
        }
        return array.toString()
    }

    private fun persist(context: Context, tasks: List<TodoTask>, markMigrated: Boolean): Boolean {
        val editor = preferences(context).edit().putString(TASKS, encode(tasks))
        if (markMigrated) editor.putBoolean(MIGRATED, true)
        val committed = editor.commit()
        if (committed) revisions.value += 1L
        return committed
    }

    fun save(context: Context, tasks: List<TodoTask>): Boolean = synchronized(mutationLock) {
        persist(context, tasks, markMigrated = false)
    }

    fun update(
        context: Context,
        transform: (List<TodoTask>) -> List<TodoTask>?,
    ): List<TodoTask>? = synchronized(mutationLock) {
        val current = readForRole(context) ?: return@synchronized null
        val updated = transform(current) ?: return@synchronized null
        if (persist(context, updated, markMigrated = true)) updated else null
    }

    /** A widget checkbox and both pages share the same dated checkmark. */
    fun completeFromWidget(
        context: Context, taskId: String, date: LocalDate, nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (taskId.isBlank()) return false
        val now = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault())
        val today = now.toLocalDate()
        return update(context) { tasks ->
            val task = tasks.find { it.id == taskId } ?: return@update null
            if (SelfTodoCalendar.pending(task, today, now).none {
                    it.date == date && (date == today || it.carriedOver)
                }) return@update null
            tasks.map { if (it.id == taskId) SelfTodoCalendar.complete(it, date, nowMillis) else it }
        } != null
    }

    private fun legacyAdditions(legacy: List<LegacySelfTodo>, stored: List<TodoTask>): List<TodoTask> {
        val today = LocalDate.now()
        return legacy.filterNot { old -> stored.any { it.id == old.id } }.map { old ->
            val oldDate = Instant.ofEpochMilli(old.updatedAt.coerceAtLeast(0L))
                .atZone(ZoneId.systemDefault()).toLocalDate()
            TodoTask(
                id = old.id, title = old.title.ifBlank { old.note },
                note = if (old.title.isBlank()) "" else old.note,
                firstDate = if (old.done) oldDate else today,
                minutes = null, repeat = TodoRepeat.ONCE, createdAt = old.updatedAt,
                completions = if (old.done) listOf(TodoCompletion(oldDate, old.updatedAt))
                    else emptyList(),
                dateSpecified = false,
            )
        }
    }

    /** Role access refuses any incomplete current task record, rather than
     * silently dropping it and telling the character the owner's plan is clear.
     * The historical UI parser retains its existing compatibility behavior. */
    private fun roleSnapshotIsComplete(context: Context): Boolean = runCatching {
        val raw = preferences(context).getString(TASKS, "[]") ?: "[]"
        val rows = JSONArray(raw)
        val ids = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return@runCatching false
            val id = row.optString("id")
            if (id.isBlank() || !ids.add(id)) return@runCatching false
            if (runCatching { LocalDate.parse(row.getString("firstDate")) }.isFailure)
                return@runCatching false
            if (runCatching { TodoRepeat.valueOf(row.getString("repeat")) }.isFailure)
                return@runCatching false
            for (key in listOf("completions", "reopened")) {
                if (row.has(key) && row.optJSONArray(key) == null) return@runCatching false
            }
            val logs = row.optJSONArray("completions") ?: JSONArray()
            for (j in 0 until logs.length()) {
                val log = logs.optJSONObject(j) ?: return@runCatching false
                if (runCatching { LocalDate.parse(log.getString("date")) }.isFailure)
                    return@runCatching false
            }
            val reopened = row.optJSONArray("reopened") ?: JSONArray()
            for (j in 0 until reopened.length())
                if (runCatching { LocalDate.parse(reopened.getString(j)) }.isFailure)
                    return@runCatching false
        }
        true
    }.getOrDefault(false)

    /** Read the same not-yet-imported source as the 所行 UI, without writing
     * the user's original pages or marking migration complete. */
    internal fun readForRole(context: Context): List<TodoTask>? = synchronized(mutationLock) {
        if (!roleSnapshotIsComplete(context)) return@synchronized null
        val stored = readStrict(context) ?: return@synchronized null
        if (preferences(context).getBoolean(MIGRATED, false)) return@synchronized stored
        val legacy = legacySelfTodoRecords(context) ?: return@synchronized null
        stored + legacyAdditions(legacy, stored)
    }

    fun loadWithLegacy(context: Context): List<TodoTask>? = synchronized(mutationLock) {
        val tasks = readForRole(context) ?: return@synchronized null
        if (!preferences(context).getBoolean(MIGRATED, false)) {
            persist(context, tasks, markMigrated = true)
        }
        tasks
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelfTodoScreen(
    onBack: () -> Unit,
    onOpenCountdown: () -> Unit,
    startInRoutine: Boolean = false,
) {
    val context = LocalContext.current
    var tasks by remember { mutableStateOf(SelfTodoStore.loadWithLegacy(context)) }
    val externalRevision by SelfTodoStore.revision.collectAsState()
    LaunchedEffect(externalRevision) {
        tasks = SelfTodoStore.readForRole(context)
    }
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    val today = now.toLocalDate()
    var showingRoutine by rememberSaveable { mutableStateOf(startInRoutine) }
    var showingHistory by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TodoTask?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<TodoTask?>(null) }
    var error by remember { mutableStateOf("") }
    val todoScroll = rememberLazyListState()
    val routineScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()

    fun goBack() {
        when {
            showingHistory -> showingHistory = false
            showingRoutine != startInRoutine -> showingRoutine = startInRoutine
            else -> onBack()
        }
    }

    BackHandler { goBack() }

    LaunchedEffect(Unit) {
        while (true) {
            now = ZonedDateTime.now()
            delay(60_000L - System.currentTimeMillis() % 60_000L)
        }
    }

    fun save(transform: (List<TodoTask>) -> List<TodoTask>?): Boolean {
        val updated = SelfTodoStore.update(context, transform)
        if (updated == null) {
            error = "保存失败，请重试"
            return false
        }
        tasks = updated
        error = ""
        return true
    }

    fun addItem() {
        editing = null
        showEditor = true
    }

    fun editItem(task: TodoTask) {
        editing = task
        showEditor = true
    }

    fun setChecked(occurrence: TodoOccurrence, checked: Boolean) {
        save { current ->
            val task = current.find { it.id == occurrence.task.id } ?: return@save null
            val date = occurrence.date
            val nowMillis = System.currentTimeMillis()
            val checkedAt = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault())
            val localDay = checkedAt.toLocalDate()
            val updated = if (checked) {
                if (task.isDailyRoutine && date.isAfter(localDay)) return@save null
                if (SelfTodoCalendar.pending(task, localDay, checkedAt).none {
                        it.date == date && (!occurrence.carriedOver || it.carriedOver)
                    }) return@save null
                SelfTodoCalendar.complete(task, date, nowMillis)
            } else {
                if (task.completions.none { it.date == date }) return@save null
                SelfTodoCalendar.undo(task, date, localDay)
            }
            current.map { if (it.id == task.id) updated else it }
        }
    }

    val entries = tasks.orEmpty()
    val ordinaryPending = remember(entries, today) {
        SelfTodoCalendar.allPending(entries.filterNot { it.isDailyRoutine }, today)
    }
    val routineEntries = remember(entries, now) { SelfTodoCalendar.dailyRoutine(entries, today, now) }
    val routineToday = remember(routineEntries, today) { routineEntries.filter { it.date == today } }
    val visibleEntries = if (showingRoutine) routineEntries else ordinaryPending
    val groups = remember(visibleEntries, today) {
        visibleEntries.groupBy { SelfTodoCalendar.section(it, today) }
    }
    val completed = remember(entries, showingRoutine, showingHistory) {
        if (showingHistory) entries.filter { it.isDailyRoutine == showingRoutine }
            .flatMap { task -> task.completions.map { task to it } }
            .sortedByDescending { it.second.completedAt }
        else emptyList()
    }

    LuluCssScaffold(
        cssPage = "SelfTodo",
        containerColor = TodoInk.background,
        topBar = {
            Surface(color = TodoInk.background) {
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 64.dp).padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { goBack() }) {
                        Icon(Icons.Outlined.ArrowBack, "返回", tint = TodoInk.title)
                    }
                    Text(
                        when {
                            showingHistory -> "已完成"
                            showingRoutine -> DAILY_TIMETABLE_TITLE
                            else -> "所行"
                        },
                        fontWeight = FontWeight.Bold, fontSize = 20.sp,
                        color = TodoInk.title, modifier = Modifier.weight(1f),
                    )
                    if (!showingHistory) {
                        if (!showingRoutine) TextButton(
                            onClick = onOpenCountdown,
                            colors = ButtonDefaults.textButtonColors(contentColor = TodoInk.violet),
                        ) {
                            Icon(Icons.Outlined.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("倒计时", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                        IconButton(onClick = { showingHistory = true }) {
                            Icon(Icons.Outlined.History, "查看已完成历史", tint = TodoInk.violet)
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (!showingHistory && tasks != null) TodoAddButton(
                label = if (showingRoutine) "添加安排" else "写一件事",
                onClick = { addItem() },
            )
        },
    ) { padding ->
        LazyColumn(
            state = when {
                showingHistory -> historyScroll
                showingRoutine -> routineScroll
                else -> todoScroll
            },
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp,
                bottom = if (showingHistory) 35.dp else 112.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (error.isNotBlank() || tasks == null) {
                item(key = "todo_error", contentType = { "error" }) {
                    Text(
                        if (tasks == null) "读取自序安排失败，请重新打开此页。" else error,
                        color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp),
                    )
                }
            }
            if (tasks != null && !showingHistory) {
                item(key = "todo_summary", contentType = { "summary" }) {
                    val summary = if (showingRoutine) {
                        val checked = routineToday.count { row ->
                            row.task.completions.any { it.date == today }
                        }
                        val ongoing = routineEntries.count { it.carriedOver }
                        if (ongoing > 0) "今天 $checked/${routineToday.size} 已完成 · 另有 $ongoing 项跨夜时段"
                        else "$checked/${routineToday.size} 已完成"
                    } else {
                        "${ordinaryPending.size} 件未完成"
                    }
                    TodoListSummary(summary)
                }
                if (visibleEntries.isEmpty()) {
                    item(key = "todo_empty", contentType = { "empty" }) {
                        TodoEmptyState(history = false, routine = showingRoutine, onAdd = { addItem() })
                    }
                } else {
                    groups.forEach { (section, occurrences) ->
                         items(occurrences, key = { it.task.id + "@" + it.date },
                            contentType = { "pending" }) { occurrence ->
                            val checked = occurrence.task.completions.any { it.date == occurrence.date }
                            Column(Modifier.animateItem()) {
                                TodoTaskCard(
                                    occurrence = occurrence, now = now,
                                    checked = checked,
                                    onCheck = { setChecked(occurrence, !checked) },
                                    onEdit = { editItem(occurrence.task) },
                                )
                                if (section == TodoSection.OVERDUE) {
                                    Row(Modifier.fillMaxWidth().padding(start = 56.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { editItem(occurrence.task) }) {
                                            Text("重新安排", color = TodoInk.violet, fontSize = 12.sp)
                                        }
                                        TextButton(onClick = { toDelete = occurrence.task }) {
                                            Text("删除", color = TodoInk.overdue, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (tasks != null) {
                item(key = "history_heading", contentType = { "heading" }) {
                    TodoListSummary("${completed.size} 件完成记录")
                }
                if (completed.isEmpty()) {
                    item(key = "history_empty", contentType = { "empty" }) { TodoEmptyState(history = true) }
                } else {
                    items(completed, key = { (task, log) -> task.id + "@" + log.date },
                        contentType = { "history" }) { (task, log) ->
                        TodoHistoryCard(
                            task = task, completion = log,
                            onRestore = { setChecked(TodoOccurrence(task, log.date), false) },
                        )
                    }
                }
            }
        }
    }

    if (showEditor) {
        val original = editing
        TodoEditorDialog(
            original = original,
            routinePage = showingRoutine,
            onDismiss = { showEditor = false },
            onDelete = { target ->
                showEditor = false
                toDelete = target
            },
            onSave = { title, note, firstDate, endDate, minute, endMinute, repeat, dateSpecified ->
                val id = original?.id ?: UUID.randomUUID().toString()
                val saved = save { current ->
                    val existing = current.find { it.id == id }
                    if (original != null && existing == null) return@save null
                    if (todoSpanError(firstDate, endDate, repeat) != null ||
                        todoClockError(minute, endMinute, repeat, endDate != null) != null) return@save null
                    val updated = TodoTask(
                        id = id, title = title, note = note, firstDate = firstDate,
                        minutes = minute, repeat = repeat,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                        completions = existing?.completions.orEmpty(),
                        reopened = existing?.reopened.orEmpty(),
                        dateSpecified = dateSpecified, endMinutes = endMinute,
                        endDate = endDate,
                    )
                    if (existing == null) current + updated else current.map { if (it.id == id) updated else it }
                }
                if (saved) showingRoutine = repeat == TodoRepeat.DAILY && minute != null
                saved
            },
        )
    }

    toDelete?.let { task ->
        TodoDeleteDialog(
            task = task,
            onDismiss = { toDelete = null },
            onConfirm = {
                if (save { items -> items.filterNot { it.id == task.id } }) toDelete = null
            },
        )
    }
}

@Composable
private fun TodoListSummary(caption: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(caption, fontSize = 12.sp, color = TodoInk.secondary)
    }
}
