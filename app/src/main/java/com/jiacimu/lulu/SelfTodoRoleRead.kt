package com.jiacimu.lulu

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Read-only projection of the owner's real 自序 → 所行, not an alternate task store. */
internal object SelfTodoRoleRead {
    // Historical/all-scope requests can grow without bound; keep them paged.
    private const val ALL_SCOPE_PAGE_SIZE = 30
    private const val POLICY_PREFS = "lulu_execution_policy"
    internal const val WATCH_KEY = "self_todo_watch"

    fun isContinuousWatchEnabled(context: Context, characterId: String): Boolean {
        if (characterId.isBlank() || characterId.startsWith("resident:")) return false
        return context.applicationContext
            .getSharedPreferences(POLICY_PREFS, Context.MODE_PRIVATE)
            .getBoolean("$characterId:$WATCH_KEY", true)
    }

    fun setContinuousWatchEnabled(context: Context, characterId: String, enabled: Boolean): Boolean {
        if (characterId.isBlank() || characterId.startsWith("resident:")) return false
        return context.applicationContext
            .getSharedPreferences(POLICY_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("$characterId:$WATCH_KEY", enabled).commit()
    }

    fun opportunityForCharacter(context: Context, characterId: String, now: Instant = Instant.now()): String {
        if (!isContinuousWatchEnabled(context, characterId)) {
            return "【主人自序·所行】主人已关闭本角色的每轮自动跟进开关；如需查看或写入待办/每日时间表，可在主人提起或需要时按需调用 read_self_todo（含今日专注计时）或 manage_self_todo。"
        }
        return opportunity(context, now)
    }

    const val followThroughGuidance = """【从持续关心到看进度】若备考、督学或陪她做完计划是你仍想坚持的意愿或已接受的责任，主动用本轮新读的所行看今日完成比例、今日专注累计与实际时段、已经做的事和还没做的具体一项；没有新消息也能跟进。依据任务时刻与最近谈话，选择认可进展、提醒下一项、帮她拆小一步，或留到合适的时刻。已看过同一进度就承接之前的行动。未勾选只代表所行尚未勾选。
    想持续回看且没有现成日程，就在同轮调用 plan_personal_activity，填真实未来 dueAt、原 motiveId 或未定时责任的 commitmentTaskId、activityAction=read_self_todo、activityArgs={scope:today,reportToUser:false}；想每天查看可选 repeat=daily。沿已有 planId 维护、改期或取消。到期看设备当天的新清单，用 steps 实际读 read_self_todo(scope=today,planId=原ID,reportToUser=false)；同时可按本轮真实进度选择实际私聊或安静。一次读取的回执只完成本次回看，督学意愿可继续。"""

    /** Current plan facts supply clocks, not decisions or permissions. */
    internal fun timedPlanContext(entries: List<TodoOccurrence>, now: Instant,
                                  zone: ZoneId = ZoneId.systemDefault()): String {
        // Only trim the passive clock projection. The full owner checklist,
        // explicit reads and durable commitment/goal state are independent.
        val timed = entries.mapNotNull { occurrence ->
            occurrence.startAt(zone)?.let { start -> Triple(occurrence, start, occurrence.endAt(zone)) }
        }.sortedBy { it.second }
        // Point reminders share the owner's calendar's whole-minute grace.
        // A task scheduled at 12:00 is still current at 12:00:40.
        fun isCurrent(start: Instant, end: Instant?): Boolean =
            !now.isBefore(start) && now.isBefore(end ?: start.plusSeconds(60))
        val next = timed.firstOrNull { (_, start, _) ->
            start.isAfter(now) && !start.isAfter(now.plusSeconds(6 * 60 * 60L))
        }
        // Keep simultaneous current plans, and ties at the next start, so
        // presentation order never silently chooses which obligation matters.
        val today = now.atZone(zone).toLocalDate()
        // Two occurrences of a daily overnight plan can coexist. Always
        // identify tonight's own slot, even when the carried slot is over.
        val visible = timed.filter { (occurrence, start, end) ->
            isCurrent(start, end) || start == next?.second ||
                (occurrence.task.endsNextDay && occurrence.date == today && start.isAfter(now))
        }
        val past = timed.filter { (_, start, end) ->
            !start.isAfter(now) && !isCurrent(start, end)
        }
        val omittedFuture = timed.size - visible.size - past.size
        val lines = visible.map { (occurrence, start, end) ->
            val task = occurrence.task
            val phase = when {
                now.isBefore(start) -> "尚未开始；距开始约${java.time.Duration.between(now, start).toMinutes()}分钟"
                end != null && now.isBefore(end) -> "时段进行中；距结束约${java.time.Duration.between(now, end).toMinutes()}分钟"
                end != null -> "原时段已结束；实际结果仍未知"
                else -> "已到原定时刻；实际结果仍未知"
            }
            // One row serves both the human-readable schedule and the actual
            // occurrence clock. Preserve local labels, cross-day identity and
            // precise instants without repeating the whole title elsewhere.
            val kind = if (task.isDailyRoutine) "固定安排" else "待办"
            val localLabel = listOfNotNull(task.dateSpanLabel(occurrence.date), task.timeLabel())
                .filter(String::isNotBlank).joinToString("，")
            "taskId=${task.id}；日期=${occurrence.date}；$kind；${task.title}" +
                (if (localLabel.isBlank()) "" else "（$localLabel）") +
                (if (occurrence.carriedOver) "；昨天开始，仍在进行的独立轮次" else "") +
                "；startAt=$start" + (end?.let { "；endAt=$it" } ?: "") + "；$phase"
        }
        val folded = buildList {
            if (past.isNotEmpty()) {
                // Preserve the latest end boundary without re-sending every
                // past title or turning the end of a time slot into an outcome.
                val lastEnd = past.mapNotNull { it.third }.maxOrNull()
                add("${past.size}项原时段已结束；实际结果仍未知" +
                    (lastEnd?.let { "（最近结束 endAt=$it）" } ?: ""))
            }
            if (omittedFuture > 0) add("${omittedFuture}项其他未来时段未展开")
        }
        if (lines.isEmpty() && folded.isEmpty()) return ""
        val summary = if (folded.isEmpty()) "" else
            "\n" + folded.joinToString("；") + "。完整清单可读 read_self_todo(scope=today)，不改变任务或责任状态。"
        val facts = "【计划时效事实】\n" + lines.joinToString("\n") + summary
        if (lines.isEmpty()) return facts
        return facts +
            "\n结合本人关系、意愿、既有责任及真实阻碍，若本次确实想促成一个跨轮结果，就在本轮 innerLife.motives 中 start 或沿原ID revise；" +
            "不要只在私聊/心声里表达愿望。按实际想达成的结果使用 startAt/endAt 或自己提前推定的 targetAt，" +
            "用 targetTimeBasis 记录 taskId、日期、计划时刻与是否本人推定；有相关责任则关联 commitmentTaskId。" +
            "从目标倒推 nextStep、blocker、successCondition、reviewAfter，必要时自主选短时 reviewEverySeconds。" +
            "例如午休结束时刻对应希望那时已经醒来，而不是到结束才劝睡；是否仍有值得争取的休息时间要重新判断。" +
            "计划调整、明确放弃或时段结束时重新判断原目标，不复活旧轮次；计划不是用户已完成的证据，也不自动授权干预。"
    }

    private data class TodayScheduleProgress(val total: Int, val completed: Int) {
        val remaining: Int get() = total - completed
        fun summary(): String = "今天明确安排的事项已完成${completed}/${total}项，剩余${remaining}项。"
    }

    private fun todayScheduleProgress(tasks: List<TodoTask>, today: LocalDate): TodayScheduleProgress {
        var total = 0
        var completed = 0
        for (task in tasks) {
            // Use the same occurrence calendar as 所行, before removing completed
            // occurrences. Undated work can appear today but has no due date.
            if (task.repeat == TodoRepeat.ONCE && !task.dateSpecified) continue
            if (SelfTodoCalendar.pending(task.copy(completions = emptyList()), today).none { it.date == today })
                continue
            total++
            if (task.repeat == TodoRepeat.ONCE && task.completions.isNotEmpty() ||
                task.completions.any { it.date == today }) completed++
        }
        return TodayScheduleProgress(total, completed)
    }

    fun execute(context: Context, args: JSONObject, now: Instant = Instant.now()): JSONObject {
        val tasks = SelfTodoStore.readForRole(context)
            ?: return JSONObject().put("success", false).put("status", "failed")
                .put("summary", "无法可靠读取自序·所行；原始笔记或待办数据不完整，不能假定清单为空")
        val zone = ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        val result = snapshot(tasks, today, now, args)
        val focus = runCatching {
            com.jiacimu.lulu.study.PomodoroCompanionSessions.initialize(context)
            val history = com.jiacimu.lulu.study.PomodoroCompanionSessions.store
                .focusHistory(today, now.toEpochMilli(), zone)
            focusProjection(history, zone)
        }.getOrElse {
            JSONObject().put("status", "unavailable")
                .put("summary", "今日专注计时读取失败，不能当作零分钟。")
        }
        return result.put("focusToday", focus)
            .put("summary", result.optString("summary") + "\n" + focus.optString("summary"))
    }

    /** Project the same daily history used by the focus-record screen, without another AI call. */
    internal fun focusProjection(history: com.jiacimu.lulu.study.FocusDayHistory, zone: ZoneId): JSONObject {
        val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
        fun localTime(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(clock)
        fun duration(ms: Long): String {
            val seconds = ms.coerceAtLeast(0L) / 1000L
            return "${seconds / 3600}小时${seconds % 3600 / 60}分${seconds % 60}秒"
        }
        val entries = JSONArray()
        val summary = buildString {
            appendLine("【今日专注计时｜本机计时记录】累计${duration(history.totalMillis)}。")
            history.intervals.sortedBy { it.startMillis }.forEach { interval ->
                val start = localTime(interval.startMillis)
                val end = localTime(interval.endMillis)
                val task = interval.task.ifBlank { "专注学习" }
                entries.put(JSONObject().put("task", task)
                    .put("startAt", Instant.ofEpochMilli(interval.startMillis).toString())
                    .put("endAt", Instant.ofEpochMilli(interval.endMillis).toString())
                    .put("startTime", start).put("endTime", end)
                    .put("durationMillis", interval.durationMillis))
                appendLine("- $start 至 $end：$task（${duration(interval.durationMillis)}）")
            }
            if (history.intervals.isEmpty()) appendLine("没有可展开的今日计时时段。")
            if (history.unitemizedMillis > 0L)
                appendLine("另有${duration(history.unitemizedMillis)}累计记录没有具体时段，不推测起止时间。")
            append("这是专注计时实际累计（可能包含当前计时截至读取时刻的部分），不证明全程在学习，也不代表未计时就没学习。")
        }
        return JSONObject().put("status", "available").put("source", "pomodoro_focus_history")
            .put("totalMillis", history.totalMillis).put("unitemizedMillis", history.unitemizedMillis)
            .put("intervals", entries).put("summary", summary)
    }

    internal fun snapshot(
        tasks: List<TodoTask>, today: LocalDate, now: Instant,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val scope = args.optString("scope", "today").ifBlank { "today" }
        require(scope == "today" || scope == "all") { "scope 只能是 today 或 all" }
        val offset = args.optInt("offset", 0)
        require(offset in 0..100_000) { "offset 必须在 0 到 100000 之间" }
        val zone = ZoneId.systemDefault()
        val scheduleProgress = todayScheduleProgress(tasks, today)
        val pending = SelfTodoCalendar.allPending(tasks, today, now.atZone(zone))
        val overnight = pending.filter { it.carriedOver }
        val overdue = pending.filter { it.date.isBefore(today) && !it.carriedOver }
        val dueToday = pending.filter { it.date == today }
        val future = pending.filter { it.date.isAfter(today) }
        val unscheduled = pending.count {
            it.task.repeat == TodoRepeat.ONCE && !it.task.dateSpecified
        }
        val checkedToday = tasks.flatMap { task ->
            task.completions.filter { log -> log.completedAt > 0 &&
                Instant.ofEpochMilli(log.completedAt).atZone(zone).toLocalDate() == today
            }.map { task to it }
        }.sortedByDescending { it.second.completedAt }
        val selected = if (scope == "all") pending else overnight + dueToday
        // Today's plans are small and must be returned in full. Historical and
        // future backlogs can grow indefinitely, so explicit all-scope reads page.
        val shown = if (scope == "today") selected.drop(offset)
            else selected.drop(offset).take(ALL_SCOPE_PAGE_SIZE)
        val entries = JSONArray()
        shown.forEach { occurrence ->
            val task = occurrence.task
            entries.put(JSONObject().put("taskId", task.id)
                .put("title", task.title).put("note", task.note.take(240))
                .put("dueDate", if (task.repeat == TodoRepeat.ONCE && !task.dateSpecified)
                    JSONObject.NULL else occurrence.date.toString())
                .put("startDate", if (task.isDateSpan) task.firstDate.toString() else JSONObject.NULL)
                .put("endDate", task.endDate?.takeIf { task.isDateSpan }?.toString() ?: JSONObject.NULL)
                .put("dateSpan", task.dateSpanLabel(today) ?: JSONObject.NULL)
                .put("time", task.minutes?.let(::todoClockTime) ?: JSONObject.NULL)
                .put("kind", if (task.isDailyRoutine) "daily_routine" else "todo")
                .put("endTime", task.timedEnd?.let(::todoClockTime)
                    ?: JSONObject.NULL)
                .put("endsNextDay", task.endsNextDay)
                .put("repeat", task.repeat.name.lowercase())
                .put("dateSpecified", task.dateSpecified)
                .put("state", when {
                    task.repeat == TodoRepeat.ONCE && !task.dateSpecified -> "unscheduled"
                    occurrence.carriedOver -> "ongoing_from_yesterday"
                    occurrence.date.isBefore(today) -> "overdue"
                    occurrence.date == today -> "pending_today"
                    else -> "upcoming"
                }))
        }
        val checked = JSONArray()
        checkedToday.forEach { (task, log) ->
            checked.put(JSONObject().put("taskId", task.id).put("title", task.title)
                .put("kind", if (task.isDailyRoutine) "daily_routine" else "todo")
                .put("scheduledDate", log.date.toString())
                .put("checkedAt", Instant.ofEpochMilli(log.completedAt).toString())
                .put("state", "checked_by_owner"))
        }
        val summary = buildString {
            append("自序·所行（设备本地日期${today}）：今天未完成${dueToday.size}项，")
            append("逾期未完成${overdue.size}项，今天勾选完成${checkedToday.size}次，")
            append("未来待办${future.size}项，未指定日期${unscheduled}项。")
            append(scheduleProgress.summary())
            if (scope == "today") {
                appendLine()
                appendOvernightItems(overnight)
                appendTodayItems(dueToday)
                if (checkedToday.isNotEmpty()) {
                    append("\n今天勾选完成：")
                    checkedToday.forEach { (task, mark) -> append("\n- ${checkedTitle(task, mark, today)}") }
                }
            } else {
                append("\n当前为全部待办分页查询，结构化 pending 包含本页实际条目；")
                append("如有 nextOffset，按该值继续读取，不将历史累计清单自动塞进日常对话。")
            }
            append("\n重要：所行是主人自行填写的计划与勾选，不等于已证实的学习时长、专注状态或睡眠；核实要依真实计时记录和主人同意的监督观察。")
        }
        return JSONObject().put("success", true).put("status", "succeeded")
            .put("source", "self_todo_store").put("localDate", today.toString())
            .put("observedAt", now.toString())
            .put("scope", scope).put("offset", offset)
            .put("nextOffset", if (offset + shown.size < selected.size) offset + shown.size else JSONObject.NULL)
            .put("pendingTotalInScope", selected.size)
            .put("ongoingFromYesterdayCount", overnight.size)
            .put("pendingTodayCount", dueToday.size).put("overdueCount", overdue.size)
            .put("upcomingCount", future.size).put("unscheduledCount", unscheduled)
            .put("checkedTodayCount", checkedToday.size)
            .put("scheduledTodayCount", scheduleProgress.total)
            .put("scheduledTodayCompletedCount", scheduleProgress.completed)
            .put("scheduledTodayRemainingCount", scheduleProgress.remaining)
            .put("pending", entries).put("completedToday", checked)
            .put("summary", summary)
    }

    private fun checkedTitle(task: TodoTask, mark: TodoCompletion, today: LocalDate): String =
        if (task.endsNextDay && mark.date != today) "${task.title}（${mark.date} 开始的安排）"
        else task.title

    private fun StringBuilder.appendOvernightItems(rows: List<TodoOccurrence>) {
        if (rows.isEmpty()) return
        appendLine("昨天开始、时段仍在进行的安排（独立于今天的新一轮，非完成证据）：")
        rows.forEach { (task, date) -> appendLine("- ${task.title}（$date，${task.timeLabel()}）") }
    }

    private fun StringBuilder.appendTodayItems(entries: List<TodoOccurrence>) {
        val (routine, todos) = entries.partition { it.task.isDailyRoutine }
        if (routine.isNotEmpty()) {
            appendLine("今天的固定时间安排：")
            routine.forEach { (task) -> appendLine("- ${task.title}（${task.timeLabel()}）") }
        }
        if (todos.isNotEmpty()) {
            appendLine("今天的待办：")
            todos.forEach { occurrence ->
                val task = occurrence.task
                val meta = listOfNotNull(task.dateSpanLabel(occurrence.date), task.timeLabel()).joinToString("，")
                appendLine(if (meta.isBlank()) "- ${task.title}" else "- ${task.title}（$meta）")
            }
        }
    }

    /** Fresh, complete task titles and checkmarks from the SAME owner store.
     * Included in existing role decisions without another paid tool turn.
     * Private notes stay behind the explicit read_self_todo tool. */
    internal fun briefContext(tasks: List<TodoTask>, now: Instant): String {
        val local = now.atZone(ZoneId.systemDefault())
        val date = local.toLocalDate()
        val pending = SelfTodoCalendar.allPending(tasks, date, local)
        val overnight = pending.filter { it.carriedOver }
        val dueToday = pending.filter { it.date == date }
        val overdue = pending.filter { it.date.isBefore(date) && !it.carriedOver }
        val futureCount = pending.count { it.date.isAfter(date) }
        val completedToday = tasks.flatMap { task ->
            task.completions.filter { log -> log.completedAt > 0 &&
                Instant.ofEpochMilli(log.completedAt)
                    .atZone(local.zone).toLocalDate() == date
            }.map { checkedTitle(task, it, date) to it.completedAt }
        }.sortedByDescending { it.second }
        return buildString {
            appendLine("【主人自序·所行｜本机当前已保存清单，读取日期${date}】今天未完成${dueToday.size}项，逾期${overdue.size}项，今天勾选${completedToday.size}次，未来待办${futureCount}项。")
            appendLine(todayScheduleProgress(tasks, date).summary())
            // Timed occurrences already carry the full title and local time in
            // the authoritative time-facts block. Only list untimed ones here.
            appendOvernightItems(overnight.filter { it.startAt(local.zone) == null })
            appendTodayItems(dueToday.filter { it.startAt(local.zone) == null })
            // The six-hour window can cross midnight, including the next
            // occurrence of a recurring plan. Use the existing calendar and
            // keep occurrence identities; do not create new persistent tasks.
            val tomorrow = date.plusDays(1)
            val nearTomorrow = if (now.plusSeconds(6 * 60 * 60L).atZone(local.zone).toLocalDate().isAfter(date))
                SelfTodoCalendar.allPending(tasks, tomorrow).filter {
                    it.date == tomorrow && it.startAt(local.zone)?.let { start ->
                        start.isAfter(now) && !start.isAfter(now.plusSeconds(6 * 60 * 60L))
                    } == true
                } else emptyList()
            timedPlanContext((overnight + dueToday + nearTomorrow).distinctBy { it.task.id to it.date },
                now, local.zone).takeIf(String::isNotBlank)?.let { appendLine(it) }
            if (completedToday.isNotEmpty()) {
                appendLine("今天在自序中勾选的事项：")
                completedToday.forEach { (title, _) -> appendLine("- ${title}") }
            }
            append("这是本次从本机权威待办存储即时读取的今日清单统计、无时段事项、当前、最近下一时段、跨夜轮次与勾选记录；其他时段按数量折叠，不改变未完成状态；")
            append("如需备注或详细记录可调用 read_self_todo(scope=today)；要查历史逾期和未来安排时再使用 scope=all，按 nextOffset 翻页，无需主人截图。")
            append("清单未勾选不能证明主人没学习，须结合真实学习计时或获许可的监督证据。")
        }.trim()
    }

    /** If current storage is unreadable, never represent old memories as live data. */
    fun opportunity(context: Context, now: Instant = Instant.now()): String {
        val tasks = SelfTodoStore.readForRole(context)
            ?: return "【主人自序·所行】本机当前保存的待办读取失败；不能凭旧聊天推测今天清单或声称数据停在昨天。read_self_todo 也须以真实回执为准。"
        return briefContext(tasks, now)
    }
}

/** Controlled writer allowing a trusted butler role to create/update/chain plans in 自序·所行. */
internal object SelfTodoRoleManage {
    private fun parseMinutes(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return null
        val match = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$").matchEntire(text) ?: return null
        return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
    }

    private class InvalidItem(val field: String, reason: String) : IllegalArgumentException(reason)

    /** Empty strings occur in the advertised template. Do not coerce non-text
     * values or discard invalid aliases just because another field is valid. */
    private fun JSONObject.textOrBlank(key: String): String? {
        if (!has(key)) return null
        val value = opt(key) as? String ?: throw InvalidItem(key, "需填写文本")
        return value.trim().ifEmpty { null }
    }

    private fun parseItem(item: JSONObject, today: LocalDate, createdAt: Long): TodoTask {
        fun day(field: String): LocalDate? = item.textOrBlank(field)?.let { text ->
            val parsed = try { LocalDate.parse(text) }
                catch (_: java.time.format.DateTimeParseException) { null }
            parsed?.takeIf { text.length == 10 && it.year > 0 }
                ?: throw InvalidItem(field, "需填写有效日期 YYYY-MM-DD")
        }
        fun clock(field: String): Int? = item.textOrBlank(field)?.let { text ->
            parseMinutes(text) ?: throw InvalidItem(field, "需填写有效时间 HH:mm")
        }

        val title = item.textOrBlank("title") ?: throw InvalidItem("title", "标题不能为空")
        val repeat = when (item.textOrBlank("repeat")?.lowercase()) {
            null, "once" -> TodoRepeat.ONCE
            "daily" -> TodoRepeat.DAILY
            "weekly" -> TodoRepeat.WEEKLY
            else -> throw InvalidItem("repeat", "仅支持 once、daily、weekly")
        }
        val date = day("date")
        val startDate = day("startDate")
        if (date != null && startDate != null && date != startDate)
            throw InvalidItem("startDate", "与 date 不一致")
        val first = date ?: startDate ?: today
        val last = day("endDate")
        todoSpanError(first, last, repeat)?.let { throw InvalidItem("endDate", it) }
        val startTime = clock("startTime")
        val time = clock("time")
        if (time != null && startTime != null && time != startTime)
            throw InvalidItem("time", "与 startTime 不一致")
        val start = startTime ?: time
        val end = clock("endTime")
        todoClockError(start, end, repeat, last != null)?.let { throw InvalidItem("endTime", it) }
        return TodoTask(
            id = java.util.UUID.randomUUID().toString(), title = title.take(80),
            note = item.textOrBlank("note").orEmpty().take(240), firstDate = first,
            minutes = start, repeat = repeat, createdAt = createdAt,
            dateSpecified = true, endMinutes = end, endDate = last,
        )
    }

    fun execute(context: Context, args: JSONObject, now: Instant = Instant.now()): JSONObject {
        val op = args.optString("op", "create").trim().lowercase()
        val today = now.atZone(ZoneId.systemDefault()).toLocalDate()
        return when (op) {
            "create", "plan_chain" -> {
                val rawItems = if (op == "plan_chain") {
                    args.optJSONArray("items") ?: return JSONObject()
                        .put("success", false).put("status", "invalid")
                        .put("summary", "plan_chain 必须提供 items 数组（按时间顺序排列的计划块，如写作业→洗漱→睡觉）")
                } else {
                    JSONArray().put(args)
                }
                if (rawItems.length() == 0 || rawItems.length() > 12) {
                    return JSONObject().put("success", false).put("status", "invalid")
                        .put("summary", "单次规划事项数量须在 1 到 12 项之间")
                }
                // Validate every entry before touching preferences (including migration).
                val created = mutableListOf<TodoTask>()
                val nowMs = now.toEpochMilli()
                for (i in 0 until rawItems.length()) {
                    try {
                        val item = rawItems.optJSONObject(i) ?: throw InvalidItem("items", "事项必须是对象")
                        created += parseItem(item, today, nowMs + i)
                    } catch (error: InvalidItem) {
                        return JSONObject().put("success", false).put("status", "invalid")
                            .put("invalidItemIndex", i).put("field", error.field)
                            .put("summary", "第${i + 1}项 ${error.field}：${error.message}；本次未写入任何事项")
                    }
                }
                val saved = SelfTodoStore.update(context) { existing -> existing + created }
                    ?: return JSONObject().put("success", false).put("status", "failed")
                        .put("summary", "写入自序·所行失败")
                val ids = JSONArray()
                val summaryLines = created.joinToString(" → ") { t ->
                    val meta = listOfNotNull(t.dateSpanLabel(), t.timeLabel()).joinToString(" ")
                    if (meta.isNotBlank()) "${t.title}($meta)" else t.title
                }
                created.forEach { ids.put(it.id) }
                JSONObject().put("success", true).put("status", "succeeded")
                    .put("op", op).put("createdCount", created.size)
                    .put("taskIds", ids).put("totalTasks", saved.size)
                    .put("summary", "已为主人写入自序·所行计划：$summaryLines")
            }
            "delete" -> {
                val taskId = args.optString("taskId").trim()
                if (taskId.isBlank()) {
                    return JSONObject().put("success", false).put("status", "invalid")
                        .put("summary", "delete 需要提供 taskId")
                }
                var removed = false
                val saved = SelfTodoStore.update(context) { existing ->
                    val next = existing.filterNot { it.id == taskId }
                    removed = next.size < existing.size
                    next
                }
                if (saved == null || !removed) {
                    return JSONObject().put("success", false).put("status", "not_found")
                        .put("summary", "未找到对应待办 taskId=$taskId")
                }
                JSONObject().put("success", true).put("status", "succeeded")
                    .put("op", "delete").put("taskId", taskId)
                    .put("summary", "已从自序·所行移除该待办")
            }
            else -> JSONObject().put("success", false).put("status", "invalid")
                .put("summary", "manage_self_todo 仅支持 op=create|plan_chain|delete")
        }
    }
}
