package com.jiacimu.lulu.study

import com.jiacimu.lulu.SelfPrefacePalette
import androidx.activity.compose.BackHandler
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import java.time.YearMonth
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudyPomodoroScreen(
    onBack: () -> Unit,
) {
    val companion by PomodoroCompanionSessions.store.state.collectAsState()
    var historyOpen by remember { mutableStateOf(false) }
    BackHandler(enabled = historyOpen) { historyOpen = false }
    var task by remember(companion.task) { mutableStateOf(companion.task) }
    var minutesText by remember(companion.selectedMinutes) { mutableStateOf(companion.selectedMinutes.toString()) }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }
    val previewScope = rememberCoroutineScope()
    val soundContext = LocalContext.current
    var audioPreviewFailed by remember { mutableStateOf(false) }
    fun previewSound(cue: MicroRestCue) {
        previewScope.launch {
            audioPreviewFailed = !PomodoroMicroRestChime.play(soundContext, cue)
        }
    }

    val active = companion.activeSessionId.isNotBlank() && !companion.completionHandled
    val completed = companion.activeSessionId.isNotBlank() && companion.completionHandled
    val enteredWithCompletedSession = remember { completed }
    val mode = companion.timerMode
    val palette = remember(companion.skin) { pomodoroPalette(companion.skin) }
    val countdownTotal = (companion.selectedMinutes * 60).coerceAtLeast(1)
    val countdownRemaining = companion.countdownRemainingSeconds.coerceAtLeast(0)
    val countUpElapsed = companion.countUpElapsedSeconds.coerceAtLeast(0)
    val elapsedSeconds = if (mode == PomodoroTimerMode.CountUp) countUpElapsed else (countdownTotal - countdownRemaining).coerceAtLeast(0)
    val displaySeconds = if (mode == PomodoroTimerMode.CountUp) countUpElapsed else countdownRemaining
    val running = if (mode == PomodoroTimerMode.CountUp) companion.countUpRunning else companion.countdownRunning
    val progress = if (mode == PomodoroTimerMode.Countdown) {
        elapsedSeconds.toFloat() / countdownTotal.toFloat()
    } else {
        (countUpElapsed % 3600).toFloat() / 3600f
    }

    LaunchedEffect(completed) {
        if (!completed) return@LaunchedEffect
        PomodoroCompanionSessions.clearSession()
        if (!enteredWithCompletedSession && !historyOpen) onBack()
    }

    fun startPomodoro() {
        val cleanTask = task.trim().ifBlank { "专注学习" }
        val minutes = minutesText.toIntOrNull()?.coerceIn(1, 180)
        if (mode == PomodoroTimerMode.Countdown && minutes == null) {
            notice = "倒计时请输入1—180分钟"
            noticeError = true
            return
        }

        PomodoroCompanionSessions.store.updateTask(cleanTask)
        if (mode == PomodoroTimerMode.Countdown) PomodoroCompanionSessions.store.setDuration(minutes ?: 25)
        PomodoroCompanionSessions.beginSession(cleanTask, mode)
        notice = ""
        noticeError = false
    }

    fun finishPomodoro() {
        PomodoroCompanionSessions.finishActiveSession()
        PomodoroCompanionSessions.clearSession()
        onBack()
    }

    if (historyOpen) {
        FocusHistoryScreen(onBack = { historyOpen = false })
        return
    }

    if (active) {
        PomodoroFocusScreen(
            task = companion.activeTask.ifBlank { task },
            mode = mode,
            running = running,
            displaySeconds = displaySeconds,
            elapsedSeconds = elapsedSeconds,
            progress = progress,
            skin = companion.skin,
            palette = palette,
            microRestEnabled = companion.microRestEnabled,
            onToggleMicroRest = {
                PomodoroCompanionSessions.store.updateMicroRestEnabled(!companion.microRestEnabled)
            },
            onPreviewMicroRestChime = ::previewSound,
            audioPreviewFailed = audioPreviewFailed,
            onBack = onBack,
            onHistory = { historyOpen = true },
            onToggleSkin = {
                PomodoroCompanionSessions.store.updateSkin(
                    if (companion.skin == PomodoroSkin.Light) PomodoroSkin.Dark else PomodoroSkin.Light,
                )
            },
            onPauseResume = {
                if (mode == PomodoroTimerMode.CountUp) PomodoroCompanionSessions.toggleCountUp() else PomodoroCompanionSessions.toggleCountdown()
            },
            onFinish = ::finishPomodoro,
        )
        return
    }

    val colors = SelfPrefacePalette
    LuluCssScaffold(
        cssPage = "FocusTimer",
        containerColor = colors.background,
        topBar = {
            LuluCssTopAppBar(
                title = { Text("番茄钟", fontWeight = FontWeight.Bold, color = colors.ink) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回", tint = colors.ink) } },
                actions = {
                    IconButton(onClick = {
                        PomodoroCompanionSessions.store.updateSkin(
                            if (companion.skin == PomodoroSkin.Light) PomodoroSkin.Dark else PomodoroSkin.Light,
                        )
                    }) {
                        Icon(if (companion.skin == PomodoroSkin.Light) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                            if (companion.skin == PomodoroSkin.Light) "切换夜间计时主题" else "切换日间计时主题",
                            tint = colors.sageDeep)
                    }
                    TextButton(
                        onClick = { historyOpen = true },
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.sageDeep),
                    ) { Text("学习记录", fontWeight = FontWeight.SemiBold) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Surface(shape = RoundedCornerShape(26.dp), color = colors.paper,
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().background(Brush.linearGradient(
                        listOf(colors.paper, colors.sageLight))).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("自序 · 专注时光", color = colors.sageDeep, fontSize = 12.sp,
                            fontWeight = FontWeight.Medium)
                        val previewMinutes = minutesText.toIntOrNull()?.coerceIn(1, 180) ?: companion.selectedMinutes
                        Text(formatPomodoroClock(if (mode == PomodoroTimerMode.Countdown) previewMinutes * 60 else 0),
                            color = colors.sageDeep, fontSize = 43.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (mode == PomodoroTimerMode.Countdown) "为接下来的时光留一点专注" else "按自己的节奏，记录专注时光",
                            color = colors.muted, fontSize = 12.sp)
                    }
                }
            }
            item {
                Surface(color = colors.paperBright, shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                        Text("这一轮的学习任务", fontWeight = FontWeight.SemiBold, color = colors.ink)
                        OutlinedTextField(
                            value = task,
                            onValueChange = { task = it.take(200) },
                            placeholder = { Text("例如：刑法、英语单词") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            shape = RoundedCornerShape(14.dp), colors = studyPomodoroFieldColors(),
                        )
                        Text("计时方式", fontWeight = FontWeight.SemiBold, color = colors.ink)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PomodoroModeChip(selected = mode == PomodoroTimerMode.Countdown, label = "倒计时",
                                modifier = Modifier.weight(1f),
                                onClick = { PomodoroCompanionSessions.store.updateTimerMode(PomodoroTimerMode.Countdown) })
                            PomodoroModeChip(selected = mode == PomodoroTimerMode.CountUp, label = "正计时",
                                modifier = Modifier.weight(1f),
                                onClick = { PomodoroCompanionSessions.store.updateTimerMode(PomodoroTimerMode.CountUp) })
                        }
                        if (mode == PomodoroTimerMode.Countdown) {
                            Text("专注时长", fontWeight = FontWeight.SemiBold, color = colors.ink)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(20, 25, 40, 50).forEach { value ->
                                    FilterChip(
                                        selected = minutesText == value.toString(),
                                        onClick = { minutesText = value.toString() },
                                        modifier = Modifier.weight(1f),
                                        label = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("$value") } },
                                        colors = studyFilterChipColors(),
                                        border = studyFilterChipBorder(minutesText == value.toString()),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = minutesText,
                                onValueChange = { minutesText = it.filter(Char::isDigit).take(3) },
                                label = { Text("自定义时长") }, suffix = { Text("分钟") },
                                modifier = Modifier.fillMaxWidth(), singleLine = true,
                                shape = RoundedCornerShape(14.dp), colors = studyPomodoroFieldColors(),
                            )
                        }
                    }
                }
            }
            if (mode == PomodoroTimerMode.Countdown) item {
                Surface(color = colors.paperBright, shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("10 秒微休息", fontWeight = FontWeight.SemiBold, color = colors.ink)
                                Text("每 5～7 分钟随机提醒，休息结束再响一次",
                                    color = colors.muted, fontSize = 12.sp)
                            }
                            Switch(checked = companion.microRestEnabled,
                                onCheckedChange = { PomodoroCompanionSessions.store.updateMicroRestEnabled(it) },
                                colors = SwitchDefaults.colors(checkedTrackColor = colors.sageDeep,
                                    checkedThumbColor = colors.paperBright, uncheckedTrackColor = colors.sageLight,
                                    uncheckedBorderColor = colors.outline, uncheckedThumbColor = colors.sage))
                        }
                        HorizontalDivider(color = colors.outline)
                        Text("提示音试听", color = colors.muted, fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(MicroRestCue.Start to "休息开始", MicroRestCue.End to "休息结束",
                                MicroRestCue.SessionFinished to "计时结束").forEach { (cue, label) ->
                                TextButton(onClick = { previewSound(cue) }, modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.sageDeep)) {
                                    Text(label, fontSize = 12.sp, maxLines = 1)
                                }
                            }
                        }
                        if (audioPreviewFailed) Text("提示音播放失败，请重试", color = colors.overdue, fontSize = 12.sp)
                    }
                }
            }
            item {
                Button(onClick = ::startPomodoro, modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.sageDeep, contentColor = colors.paperBright)) {
                    Icon(Icons.Outlined.PlayArrow, null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (mode == PomodoroTimerMode.Countdown) "开始倒计时" else "开始正计时",
                        fontWeight = FontWeight.Bold)
                }
            }
            if (notice.isNotBlank()) item {
                Text(notice, color = if (noticeError) colors.overdue else colors.sageDeep, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PomodoroModeChip(selected: Boolean, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        label = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
        } },
        colors = studyFilterChipColors(),
        border = studyFilterChipBorder(selected),
    )
}

@Composable
private fun studyFilterChipColors() = FilterChipDefaults.filterChipColors(
    containerColor = SelfPrefacePalette.paperBright,
    labelColor = SelfPrefacePalette.muted,
    selectedContainerColor = SelfPrefacePalette.sageLight,
    selectedLabelColor = SelfPrefacePalette.sageDeep,
)

@Composable
private fun studyFilterChipBorder(selected: Boolean) = FilterChipDefaults.filterChipBorder(
    enabled = true,
    selected = selected,
    borderColor = SelfPrefacePalette.outline,
    selectedBorderColor = SelfPrefacePalette.sage,
    selectedBorderWidth = 1.5.dp,
)

@Composable
private fun studyPomodoroFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = SelfPrefacePalette.sage,
    unfocusedBorderColor = SelfPrefacePalette.outline,
    focusedContainerColor = SelfPrefacePalette.paper,
    unfocusedContainerColor = SelfPrefacePalette.paper,
    focusedTextColor = SelfPrefacePalette.ink,
    unfocusedTextColor = SelfPrefacePalette.ink,
    cursorColor = SelfPrefacePalette.sageDeep,
    focusedLabelColor = SelfPrefacePalette.sageDeep,
    unfocusedLabelColor = SelfPrefacePalette.muted,
    focusedPlaceholderColor = SelfPrefacePalette.muted,
    unfocusedPlaceholderColor = SelfPrefacePalette.muted,
)

@Composable
private fun PomodoroFocusScreen(
    task: String,
    mode: PomodoroTimerMode,
    running: Boolean,
    displaySeconds: Int,
    elapsedSeconds: Int,
    progress: Float,
    skin: PomodoroSkin,
    palette: PomodoroPalette,
    microRestEnabled: Boolean,
    onToggleMicroRest: () -> Unit,
    onPreviewMicroRestChime: (MicroRestCue) -> Unit,
    audioPreviewFailed: Boolean,
    onBack: () -> Unit,
    onHistory: () -> Unit,
    onToggleSkin: () -> Unit,
    onPauseResume: () -> Unit,
    onFinish: () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(palette.background))
        .statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回", tint = palette.primaryText) }
            Text("专注计时", fontWeight = FontWeight.SemiBold, color = palette.primaryText)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onToggleSkin) {
                Icon(if (skin == PomodoroSkin.Light) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                    "切换计时主题", tint = palette.primaryText, modifier = Modifier.size(20.dp))
            }
            TextButton(onClick = onHistory, colors = ButtonDefaults.textButtonColors(contentColor = palette.primaryText)) {
                Text("学习记录", fontWeight = FontWeight.SemiBold)
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(color = palette.timerSurface, shape = RoundedCornerShape(50)) {
                Text((if (mode == PomodoroTimerMode.Countdown) "倒计时" else "正计时") +
                    if (running) " · 专注中" else " · 已暂停",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = palette.secondaryText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            Text(task.ifBlank { "专注这一轮" }, color = palette.primaryText, fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                val diameter = minOf(maxWidth, 278.dp)
                Box(Modifier.size(diameter).clip(CircleShape).background(palette.timerSurface),
                    contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier.size(diameter - 24.dp), strokeWidth = 6.dp,
                        color = palette.ring, trackColor = palette.track)
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(formatPomodoroClock(displaySeconds), color = palette.primaryText,
                            fontSize = if (displaySeconds >= 3600 || diameter < 240.dp) 39.sp else 51.sp,
                            fontWeight = FontWeight.SemiBold)
                        Text("已专注 ${formatPomodoroElapsed(elapsedSeconds)}", color = palette.secondaryText, fontSize = 12.sp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onPauseResume, modifier = Modifier.weight(1f).height(52.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.primaryText),
                    border = BorderStroke(1.dp, palette.controlBorder), shape = RoundedCornerShape(18.dp)) {
                    Icon(if (running) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null)
                    Spacer(Modifier.width(5.dp))
                    Text(if (running) "暂停" else "继续")
                }
                Button(onClick = onFinish, modifier = Modifier.weight(1f).height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.action, contentColor = palette.actionText),
                    shape = RoundedCornerShape(18.dp)) {
                    Icon(Icons.Outlined.StopCircle, null)
                    Spacer(Modifier.width(5.dp))
                    Text("结束")
                }
            }
            if (mode == PomodoroTimerMode.Countdown) {
                Surface(color = palette.timerSurface, shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, palette.controlBorder.copy(alpha = 0.45f))) {
                    Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("10 秒微休息", color = palette.primaryText, fontWeight = FontWeight.Medium)
                                Text("每 5～7 分钟随机提醒", color = palette.secondaryText, fontSize = 12.sp)
                            }
                            Switch(checked = microRestEnabled, onCheckedChange = { onToggleMicroRest() },
                                colors = SwitchDefaults.colors(checkedTrackColor = palette.ring,
                                    checkedThumbColor = palette.actionText, uncheckedTrackColor = palette.track,
                                    uncheckedThumbColor = palette.secondaryText, uncheckedBorderColor = palette.controlBorder))
                        }
                        HorizontalDivider(color = palette.controlBorder.copy(alpha = 0.45f))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(MicroRestCue.Start to "休息开始", MicroRestCue.End to "休息结束",
                                MicroRestCue.SessionFinished to "计时结束").forEach { (cue, label) ->
                                TextButton(onClick = { onPreviewMicroRestChime(cue) }, modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = palette.secondaryText)) {
                                    Text(label, fontSize = 12.sp, maxLines = 1)
                                }
                            }
                        }
                        if (audioPreviewFailed) Text("提示音播放失败，请重试", color = palette.secondaryText, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

private data class PomodoroPalette(
    val background: List<Color>,
    val primaryText: Color,
    val secondaryText: Color,
    val ring: Color,
    val track: Color,
    val timerSurface: Color,
    val action: Color,
    val actionText: Color,
    val controlBorder: Color,
)

private fun pomodoroPalette(skin: PomodoroSkin): PomodoroPalette = when (skin) {
    PomodoroSkin.Light -> PomodoroPalette(
        background = listOf(SelfPrefacePalette.background, SelfPrefacePalette.sageLight, SelfPrefacePalette.paper),
        primaryText = SelfPrefacePalette.ink,
        secondaryText = SelfPrefacePalette.sageDeep,
        ring = SelfPrefacePalette.sage,
        track = SelfPrefacePalette.outline,
        timerSurface = SelfPrefacePalette.paperBright,
        action = SelfPrefacePalette.sageDeep,
        actionText = SelfPrefacePalette.paperBright,
        controlBorder = SelfPrefacePalette.sage,
    )
    PomodoroSkin.Dark -> PomodoroPalette(
        background = listOf(Color(0xFF182B28), Color(0xFF223832), Color(0xFF182925)),
        primaryText = Color(0xFFF2F5EC),
        secondaryText = Color(0xFFB5C9BD),
        ring = Color(0xFF98B8A5),
        track = Color(0xFF3B544B),
        timerSurface = Color(0xFF293D36),
        action = Color(0xFFB8D0BE),
        actionText = Color(0xFF243C34),
        controlBorder = Color(0xFF6C8B7C),
    )
}

/** Self-preface study journal: actual timer intervals, not scheduled study plans. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FocusHistoryScreen(onBack: () -> Unit) {
    val colors = SelfPrefacePalette
    val store = PomodoroCompanionSessions.store
    val timer by store.state.collectAsState()
    val zone = ZoneId.systemDefault()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    var day by remember { mutableStateOf(today) }
    val history = remember(day, timer, now / 1000L, zone) {
        store.focusHistory(day, now, zone)
    }
    val currentMonth = YearMonth.from(today)
    var viewedMonth by remember { mutableStateOf(currentMonth) }
    val weekStart = today.minusDays((today.dayOfWeek.value - 1).toLong())
    val summaryStart = minOf(currentMonth.minusMonths(1).atDay(1), weekStart.minusDays(7))
    val totals = remember(today, timer, now / 60_000L, zone) {
        store.focusDailyTotals(summaryStart, today, now, zone)
    }
    val calendarTotals = remember(viewedMonth, today, timer, now / 60_000L, zone) {
        store.focusDailyTotals(viewedMonth.atDay(1), viewedMonth.atEndOfMonth(), now, zone)
    }
    fun selectDay(value: LocalDate) {
        day = value
        viewedMonth = YearMonth.from(value)
    }
    val dateFormat = remember { DateTimeFormatter.ofPattern("yyyy年M月d日") }
    val clockFormat = remember { DateTimeFormatter.ofPattern("HH:mm:ss") }
    LuluCssScaffold(
        cssPage = "SelfPreface",
        containerColor = colors.background,
        topBar = {
            LuluCssTopAppBar(
                title = { Text("学习记录", color = colors.ink, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回", tint = colors.ink) }
                },
                actions = {
                    TextButton(onClick = { selectDay(today) }, colors = ButtonDefaults.textButtonColors(contentColor = colors.sageDeep)) {
                        Text("今天")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                FocusRecentWeek(today, day, totals, ::selectDay)
            }
            item {
                Surface(color = colors.paperBright, shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("日均学习", color = colors.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FocusAverageTile("本周", focusPeriodAverage(totals, weekStart, today),
                                Modifier.weight(1f))
                            FocusAverageTile("上周", focusPeriodAverage(totals, weekStart.minusDays(7), weekStart.minusDays(1)),
                                Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FocusAverageTile("本月", focusPeriodAverage(totals, currentMonth.atDay(1), today),
                                Modifier.weight(1f))
                            FocusAverageTile("上月", focusPeriodAverage(totals, currentMonth.minusMonths(1).atDay(1),
                                currentMonth.minusMonths(1).atEndOfMonth()), Modifier.weight(1f))
                        }
                        Text("按自然日平均，含未记录日（0）；本周、本月仅统计至今天。",
                            color = colors.muted, fontSize = 11.sp)
                    }
                }
            }
            item {
                FocusMonthCalendar(viewedMonth, today, day, calendarTotals,
                    onMonthChange = { month ->
                        viewedMonth = month
                        day = minOf(month.atDay(1).withDayOfMonth(day.dayOfMonth.coerceAtMost(month.lengthOfMonth())), today)
                    }, onSelectDay = ::selectDay)
            }
            item {
                Surface(color = colors.paper, shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { selectDay(day.minusDays(1)) }) {
                                Icon(Icons.Outlined.ChevronLeft, "前一天", tint = colors.sageDeep)
                            }
                            Text(day.format(dateFormat), color = colors.ink, fontWeight = FontWeight.Medium)
                            IconButton(onClick = { selectDay(day.plusDays(1)) }, enabled = day < today) {
                                Icon(Icons.Outlined.ChevronRight, "后一天",
                                    tint = if (day < today) colors.sageDeep else colors.outline)
                            }
                        }
                        Text(if (day == today) "今日累计专注" else "当日累计专注", color = colors.muted, fontSize = 13.sp)
                        Text(focusHistoryDuration(history.totalMillis), color = colors.sageDeep,
                            fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text("已记录 ${history.intervals.size} 段专注 · 暂停不计入时长",
                            color = colors.muted, fontSize = 12.sp)
                    }
                }
            }
            item { Text("专注时间线", color = colors.ink, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) }
            if (history.intervals.isEmpty()) item {
                Text("这一天暂无学习时段明细", color = colors.muted, fontSize = 14.sp,
                    modifier = Modifier.padding(12.dp))
            }
            items(history.intervals.size) { index ->
                val interval = history.intervals[index]
                val start = Instant.ofEpochMilli(interval.startMillis).atZone(zone).format(clockFormat)
                val end = Instant.ofEpochMilli(interval.endMillis).atZone(zone).format(clockFormat)
                Surface(color = colors.paperBright, shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.width(4.dp).height(42.dp).clip(RoundedCornerShape(4.dp)).background(colors.sage))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(interval.task.ifBlank { "专注学习" }, color = colors.ink,
                                fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("$start – $end", color = colors.muted, fontSize = 12.sp)
                        }
                        Text(focusHistoryDuration(interval.durationMillis), color = colors.sageDeep,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (history.unitemizedMillis > 0L) item {
                Text("旧版累计 ${focusHistoryDuration(history.unitemizedMillis)}（无可恢复的起止时间明细）",
                    color = colors.muted, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
        }
    }
}

/** Mean over calendar days, including zero-record days; callers cap at today. */
internal fun focusPeriodAverage(totals: Map<LocalDate, Long>, from: LocalDate, through: LocalDate): Long {
    if (through.isBefore(from)) return 0L
    val days = java.time.temporal.ChronoUnit.DAYS.between(from, through) + 1L
    return totals.entries.asSequence().filter { !it.key.isBefore(from) && !it.key.isAfter(through) }
        .sumOf { it.value } / days
}

private fun focusCompactDuration(millis: Long): String {
    val minutes = millis.coerceAtLeast(0L) / 60_000L
    return when {
        millis > 0L && minutes == 0L -> "<1分"
        minutes >= 60L -> "${minutes / 60}时${(minutes % 60).toString().padStart(2, '0')}分"
        else -> "${minutes}分"
    }
}

@Composable
private fun FocusAverageTile(label: String, millis: Long, modifier: Modifier = Modifier) {
    val colors = SelfPrefacePalette
    Surface(modifier = modifier, color = colors.sageMist, shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(label, fontSize = 12.sp, color = colors.muted)
            Text(focusCompactDuration(millis), fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                color = colors.sageDeep, maxLines = 1)
        }
    }
}

@Composable
private fun FocusRecentWeek(today: LocalDate, selectedDay: LocalDate, totals: Map<LocalDate, Long>,
    onSelectDay: (LocalDate) -> Unit) {
    val colors = SelfPrefacePalette
    val dates = (6 downTo 0).map { today.minusDays(it.toLong()) }
    val average = focusPeriodAverage(totals, dates.first(), today)
    val peak = dates.maxOf { totals[it] ?: 0L }.coerceAtLeast(60_000L)
    val dayFormat = remember { DateTimeFormatter.ofPattern("M/d") }
    Surface(color = colors.paper, shape = RoundedCornerShape(24.dp), border = BorderStroke(1.dp, colors.outline)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("近 7 天 · 日均学习", color = colors.muted, fontSize = 13.sp)
                Text("${dates.first().format(dayFormat)} — ${today.format(dayFormat)}", color = colors.muted, fontSize = 11.sp)
            }
            Text(focusCompactDuration(average), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = colors.sageDeep)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom) {
                dates.forEach { date ->
                    val value = totals[date] ?: 0L
                    val selected = date == selectedDay
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                        .selectable(selected = selected, onClick = { onSelectDay(date) })
                        .semantics { contentDescription = "${date.format(dayFormat)}，${focusCompactDuration(value)}" }
                        .background(if (selected) colors.sageLight else Color.Transparent)
                        .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        val minutes = value / 60_000L
                        val barLabel = if (value == 0L) "—" else if (minutes == 0L) "<1m"
                            else if (minutes >= 60L) String.format(java.util.Locale.ROOT, "%.1fh", minutes / 60.0) else "${minutes}m"
                        Text(barLabel, color = colors.sageDeep, fontSize = 10.sp, maxLines = 1)
                        Box(Modifier.height(84.dp).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                            Box(Modifier.width(20.dp)
                                .height((if (value == 0L) 3f else (84f * value.toDouble() / peak.toDouble()).toFloat().coerceAtLeast(4f)).dp)
                                .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 3.dp, bottomEnd = 3.dp))
                                .background(if (selected) colors.sageDeep else if (value > 0L) colors.sage else colors.outline))
                        }
                        Text(if (date == today) "今天" else date.format(dayFormat),
                            color = if (selected) colors.sageDeep else colors.muted, fontSize = 10.sp, maxLines = 1)
                    }
                }
            }
            Text("点选任意一天查看学习时段", color = colors.muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun FocusMonthCalendar(month: YearMonth, today: LocalDate, selectedDay: LocalDate,
    totals: Map<LocalDate, Long>, onMonthChange: (YearMonth) -> Unit, onSelectDay: (LocalDate) -> Unit) {
    val colors = SelfPrefacePalette
    val currentMonth = YearMonth.from(today)
    val monthFormat = remember { DateTimeFormatter.ofPattern("yyyy年M月") }
    val offset = month.atDay(1).dayOfWeek.value - 1
    val rows = (offset + month.lengthOfMonth() + 6) / 7
    Surface(color = colors.paperBright, shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, colors.outline)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("学习日历", color = colors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onMonthChange(month.minusMonths(1)) }) {
                        Icon(Icons.Outlined.ChevronLeft, "上个月", tint = colors.sageDeep)
                    }
                    Text(month.format(monthFormat), color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    IconButton(onClick = { onMonthChange(month.plusMonths(1)) }, enabled = month < currentMonth) {
                        Icon(Icons.Outlined.ChevronRight, "下个月", tint = if (month < currentMonth) colors.sageDeep else colors.outline)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
                    Text(label, Modifier.weight(1f), textAlign = TextAlign.Center, color = colors.muted, fontSize = 11.sp)
                }
            }
            repeat(rows) { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    repeat(7) { column ->
                        val number = row * 7 + column - offset + 1
                        if (number !in 1..month.lengthOfMonth()) {
                            Spacer(Modifier.weight(1f).height(48.dp))
                        } else {
                            val date = month.atDay(number)
                            val value = totals[date] ?: 0L
                            val selected = date == selectedDay
                            val future = date > today
                            val fill = when {
                                selected -> colors.sageDeep
                                value >= 4 * 3_600_000L -> colors.sage.copy(alpha = 0.43f)
                                value >= 2 * 3_600_000L -> colors.sage.copy(alpha = 0.27f)
                                value > 0L -> colors.sageLight
                                else -> colors.sageMist.copy(alpha = 0.45f)
                            }
                            val ink = if (selected) Color.White else if (future) colors.outline else colors.ink
                            Column(Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(8.dp))
                                .background(fill).selectable(selected = selected, enabled = !future,
                                    onClick = { onSelectDay(date) })
                                .semantics { contentDescription = "${date}，${if (future) "未来" else focusCompactDuration(value)}" },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center) {
                                Text(number.toString(), color = ink, fontSize = 12.sp,
                                    fontWeight = if (selected || date == today) FontWeight.Bold else FontWeight.Normal)
                                val mins = value / 60_000L
                                val short = when {
                                    future || value == 0L -> "—"
                                    mins == 0L -> "<1m"
                                    mins < 60L -> "${mins}m"
                                    else -> String.format(java.util.Locale.ROOT, "%.1fh", mins / 60.0)
                                }
                                Text(short, color = if (selected) Color.White else colors.muted,
                                    fontSize = 10.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("颜色越深，学习越久", color = colors.muted, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(colors.sageMist, colors.sageLight, colors.sage.copy(alpha = 0.27f),
                        colors.sage.copy(alpha = 0.43f)).forEach { shade ->
                        Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(shade))
                    }
                }
            }
        }
    }
}

private fun focusHistoryDuration(millis: Long): String {
    val seconds = millis.coerceAtLeast(0L) / 1000L
    val hours = seconds / 3600L
    val minutes = seconds / 60L % 60L
    val remaining = seconds % 60L
    return buildString {
        if (hours > 0L) append("${hours}小时")
        if (minutes > 0L || hours > 0L) append("${minutes}分")
        if (remaining > 0L || seconds == 0L) append("${remaining}秒")
    }
}
