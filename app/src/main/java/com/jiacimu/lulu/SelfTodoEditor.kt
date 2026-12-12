package com.jiacimu.lulu

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowForward
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate

@Composable
private fun TodoRepeatButton(text: String, active: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier.height(45.dp),
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(1.dp, if (active) TodoInk.violet else TodoInk.line),
        color = if (active) TodoInk.violet else Color.White) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, color = if (active) Color.White else TodoInk.secondary,
                fontWeight = FontWeight.Medium, fontSize = 13.sp)
        }
    }
}

@Composable
private fun TodoDateTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(onClick = onClick, modifier = modifier.heightIn(min = 88.dp),
        shape = RoundedCornerShape(15.dp), color = Color.White,
        border = BorderStroke(1.dp, TodoInk.line)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(icon, null, Modifier.size(16.dp), tint = TodoInk.violet)
                Text(label, color = TodoInk.secondary, fontSize = 11.sp)
            }
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                color = TodoInk.title, maxLines = 2)
        }
    }
}

/** The same projection drives validation and save, including title-only edits. */
internal data class TodoEditorSchedule(
    val dateSpecified: Boolean, val endDate: LocalDate?, val start: Int?, val end: Int?, val error: String?,
)

internal fun todoEditorSchedule(
    date: LocalDate, endDate: LocalDate?, minutes: Int?, endMinutes: Int?,
    repeat: TodoRepeat, dateSpecified: Boolean,
): TodoEditorSchedule {
    val scheduled = repeat != TodoRepeat.ONCE || dateSpecified
    val spanEnd = endDate?.takeIf { repeat == TodoRepeat.ONCE && scheduled }
    val start = minutes.takeIf { scheduled }
    val end = endMinutes.takeIf { scheduled }
    val error = todoSpanError(date, spanEnd, repeat)
        ?: todoClockError(start, end, repeat, spanEnd != null)
    return TodoEditorSchedule(scheduled, spanEnd, start, end, error)
}

@Composable
internal fun TodoEditorDialog(
    original: TodoTask?,
    routinePage: Boolean,
    onDismiss: () -> Unit,
    onDelete: (TodoTask) -> Unit,
    onSave: (String, String, LocalDate, LocalDate?, Int?, Int?, TodoRepeat, Boolean) -> Boolean,
) {
    val context = LocalContext.current
    var title by remember(original?.id) { mutableStateOf(original?.title.orEmpty()) }
    var note by remember(original?.id) { mutableStateOf(original?.note.orEmpty()) }
    var date by remember(original?.id) { mutableStateOf(original?.firstDate ?: LocalDate.now()) }
    var endDate by remember(original?.id) { mutableStateOf(original?.endDate) }
    var minutes by remember(original?.id) { mutableStateOf(original?.minutes) }
    var endMinutes by remember(original?.id) { mutableStateOf(original?.endMinutes) }
    val newRoutine = routinePage && original == null
    var repeat by remember(original?.id, routinePage) {
        mutableStateOf(original?.repeat ?: if (newRoutine) TodoRepeat.DAILY else TodoRepeat.ONCE)
    }
    var saveFailed by remember(original?.id) { mutableStateOf(false) }
    var dateSpecified by remember(original?.id) {
        mutableStateOf(original?.dateSpecified ?: false)
    }

    val showClockFields = minutes != null || endMinutes != null || (routinePage && repeat == TodoRepeat.DAILY)
    val schedule = todoEditorSchedule(date, endDate, minutes, endMinutes, repeat, dateSpecified)

    fun selectTime(current: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(context, { _, hour, minute -> onPicked(hour * 60 + minute) },
            current / 60, current % 60, true).show()
    }

    @Composable
    fun DateTile(modifier: Modifier) {
        TodoDateTile(Icons.Outlined.CalendarMonth,
            when (repeat) {
                TodoRepeat.ONCE -> if (endDate != null) "开始日期" else "日期（可选）"
                TodoRepeat.DAILY -> "开始日期"
                TodoRepeat.WEEKLY -> "每周执行日"
            },
            if (repeat == TodoRepeat.ONCE && !dateSpecified) "未指定 · 普通待办"
            else date.format(todoVisualDate), modifier) {
            DatePickerDialog(context, { _, year, month, day ->
                val picked = LocalDate.of(year, month + 1, day)
                date = picked
                dateSpecified = true
            }, date.year, date.monthValue - 1, date.dayOfMonth).show()
        }
    }

    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // Constrain the actual dialog by the IME-safe viewport, not by a static
        // 640dp surface with padding added INSIDE it. The form remains scrollable.
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().imePadding()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
        Surface(
            Modifier.fillMaxWidth().heightIn(max = minOf(maxHeight, 640.dp)),
            shape = RoundedCornerShape(28.dp),
            color = TodoInk.background,
            shadowElevation = 16.dp,
        ) {
            Column {
                Box(
                    Modifier.fillMaxWidth().height(if (keyboardVisible) 63.dp else 100.dp)
                        .background(Brush.horizontalGradient(
                            listOf(SelfPrefacePalette.creamLight, SelfPrefacePalette.sageLight, SelfPrefacePalette.paper))),
                ) {
                    TodoBotanical(Modifier.align(Alignment.CenterEnd).size(102.dp, 104.dp),
                        ink = TodoInk.violet.copy(alpha = .26f))
                    Column(Modifier.align(Alignment.CenterStart).padding(start = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            when {
                                newRoutine -> "添加安排"
                                routinePage -> "编辑安排"
                                original == null -> "新建待办"
                                else -> "编辑待办"
                            },
                            color = TodoInk.title, fontSize = if (keyboardVisible) 20.sp else 25.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    IconButton(onClick = onDismiss,
                        modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)) {
                        Icon(Icons.Outlined.Close, "取消并关闭",
                            tint = TodoInk.secondary, modifier = Modifier.size(21.dp))
                    }
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 17.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TextField(value = title, onValueChange = { title = it },
                        placeholder = {
                            Text(if (routinePage) "例如：起床、吃早餐" else "要完成什么？", color = TodoInk.secondary)
                        },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                            .selfPrefaceKeepFieldVisible(),
                        shape = RoundedCornerShape(15.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.White, unfocusedContainerColor = Color.White,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = TodoInk.title, unfocusedTextColor = TodoInk.title,
                        ))
                    TextField(value = note, onValueChange = { note = it },
                        placeholder = { Text("备注（选填）", color = TodoInk.secondary) },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp),
                        minLines = 2, maxLines = 3, modifier = Modifier.fillMaxWidth()
                            .selfPrefaceKeepFieldVisible(),
                        shape = RoundedCornerShape(15.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.White, unfocusedContainerColor = Color.White,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = TodoInk.title, unfocusedTextColor = TodoInk.title,
                        ))
                    if (!newRoutine) {
                        Text("重复频率", color = TodoInk.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            TodoRepeatButton("仅一次", repeat == TodoRepeat.ONCE, Modifier.weight(1f)) {
                                repeat = TodoRepeat.ONCE
                            }
                            TodoRepeatButton("每天", repeat == TodoRepeat.DAILY, Modifier.weight(1f)) {
                                repeat = TodoRepeat.DAILY
                            }
                            TodoRepeatButton("每周", repeat == TodoRepeat.WEEKLY, Modifier.weight(1f)) {
                                repeat = TodoRepeat.WEEKLY
                            }
                        }
                    }
                    if (showClockFields) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            TodoDateTile(Icons.Outlined.Schedule, "开始时间",
                                minutes?.let(::todoClockTime) ?: "选择时间", Modifier.weight(1f)) {
                                selectTime(minutes ?: 9 * 60) { minutes = it; dateSpecified = true }
                            }
                            TodoDateTile(Icons.Outlined.Schedule, "结束时间（选填）",
                                endMinutes?.let { end ->
                                    val day = when {
                                        schedule.endDate != null -> "结束日 "
                                        repeat == TodoRepeat.DAILY && minutes?.let { end < it } == true -> "次日 "
                                        else -> ""
                                    }
                                    day + todoClockTime(end)
                                } ?: "不设结束时间", Modifier.weight(1f)) {
                                selectTime(endMinutes ?: ((minutes ?: 9 * 60) + 60) % 1440) {
                                    endMinutes = it
                                }
                            }
                        }
                        DateTile(Modifier.fillMaxWidth())
                        if (endMinutes != null) {
                            TextButton(onClick = { endMinutes = null }) {
                                Text("清除结束时间", fontSize = 12.sp, color = TodoInk.secondary)
                            }
                        }
                        if (!routinePage && repeat == TodoRepeat.DAILY) {
                            Text("每天固定时间的安排会保存到「$DAILY_TIMETABLE_TITLE」", color = TodoInk.violet, fontSize = 13.sp)
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            DateTile(Modifier.weight(1.14f))
                            TodoDateTile(Icons.Outlined.Schedule, "具体时间",
                                minutes?.let(::todoClockTime) ?: "不设时间", Modifier.weight(.86f)) {
                                selectTime(minutes ?: 9 * 60) {
                                    minutes = it
                                    dateSpecified = true
                                }
                            }
                        }
                    }
                    if (routinePage && repeat != TodoRepeat.DAILY) {
                        Text("修改后会移到「所行」待办清单", color = TodoInk.violet, fontSize = 13.sp)
                    }
                    if (repeat == TodoRepeat.ONCE) {
                        if (dateSpecified) {
                            val spanEnd = endDate
                            TodoDateTile(Icons.Outlined.CalendarMonth, "跨日结束日期（选填）",
                                if (spanEnd != null) {
                                    val days = java.time.temporal.ChronoUnit.DAYS.between(date, spanEnd).toInt() + 1
                                    if (days > 1) "${spanEnd.format(todoVisualDate)}（共${days}天）"
                                    else spanEnd.format(todoVisualDate)
                                } else "不设跨日 · 单日待办",
                                Modifier.fillMaxWidth()) {
                                val base = spanEnd ?: date.plusDays(4)
                                DatePickerDialog(context, { _, year, month, day ->
                                    // Keep a bad selection visible for correction rather than
                                    // silently turning an existing multi-day plan into one day.
                                    endDate = LocalDate.of(year, month + 1, day)
                                }, base.year, base.monthValue - 1, base.dayOfMonth).show()
                            }
                        }
                        Text(when {
                            !dateSpecified -> "不指定日期：普通待办，不会自动过期"
                            endDate != null -> "跨日任务：起止日期内每天自动出现在今日待办，完成后整项结清"
                            else -> "指定日期当天优先显示，错过后可在已过期中重新安排"
                        }, color = TodoInk.secondary, fontSize = 11.sp)
                        if (dateSpecified) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (endDate != null) {
                                    TextButton(onClick = { endDate = null },
                                        contentPadding = PaddingValues(horizontal = 4.dp)) {
                                        Text("清除跨日结束日", fontSize = 11.sp, color = TodoInk.secondary)
                                    }
                                }
                                TextButton(onClick = { dateSpecified = false; endDate = null; minutes = null; endMinutes = null },
                                    contentPadding = PaddingValues(horizontal = 4.dp)) {
                                    Text("改为不设截止日", fontSize = 11.sp, color = TodoInk.violet)
                                }
                            }
                        }
                    }
                    if (!newRoutine && minutes != null && (!routinePage || repeat != TodoRepeat.DAILY)) {
                        TextButton(onClick = { minutes = null; endMinutes = null },
                            contentPadding = PaddingValues(horizontal = 4.dp)) {
                            Text("清除具体时间", fontSize = 11.sp, color = TodoInk.secondary)
                        }
                    }
                    if (schedule.error != null) {
                        Text(schedule.error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    }
                    if (saveFailed) Text("保存失败，请重试", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                HorizontalDivider(color = TodoInk.line)
                Row(Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (original == null) {
                        TextButton(onClick = onDismiss) {
                            Text("取消", color = TodoInk.secondary, fontSize = 13.sp)
                        }
                    } else {
                        IconButton(onClick = { onDelete(original) }) {
                            Icon(Icons.Outlined.DeleteOutline, if (routinePage) "删除安排" else "删除待办",
                                tint = TodoInk.overdue)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = {
                            if (onSave(title.trim(), note.trim(), date, schedule.endDate, schedule.start,
                                    schedule.end, repeat, schedule.dateSpecified)) {
                                onDismiss()
                            } else saveFailed = true
                        },
                        enabled = title.isNotBlank() && (!newRoutine || minutes != null) && schedule.error == null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TodoInk.violet,
                            disabledContainerColor = TodoInk.lavender,
                            disabledContentColor = TodoInk.secondary,
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
                    ) {
                        Text(if (original == null) "添加" else "保存修改",
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.Outlined.ArrowForward, null, Modifier.size(17.dp))
                    }
                }
            }
        }
        }
    }
}

@Composable
internal fun TodoDeleteDialog(task: TodoTask, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(25.dp), containerColor = TodoInk.paper,
        icon = {
            Icon(Icons.Outlined.DeleteOutline, null,
                tint = TodoInk.overdue, modifier = Modifier.size(30.dp))
        },
        title = { Text(if (task.isDailyRoutine) "删除这项安排？" else "删除这件待办？",
            color = TodoInk.title, fontWeight = FontWeight.SemiBold) },
        text = { Text("这项安排及其完成记录都会被删除，无法恢复。",
            color = TodoInk.secondary) },
        confirmButton = {
            Button(onClick = onConfirm,
                shape = RoundedCornerShape(13.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TodoInk.overdue)) {
                Text("确认删除")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("保留", color = TodoInk.violet) }
        },
    )
}
