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
    if (historyOpen) {
        FocusHistoryScreen(onBack = { historyOpen = false })
        return
    }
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
        if (!enteredWithCompletedSession) onBack()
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

    LuluCssScaffold(
        cssPage = "FocusTimer",
        containerColor = Color.White,
        topBar = {
            LuluCssTopAppBar(
                title = { Text("番茄钟", fontWeight = FontWeight.Bold, color = StudyDesign.ink) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回", tint = StudyDesign.ink) } },
                actions = {
                    TextButton(
                        onClick = { historyOpen = true },
                        colors = ButtonDefaults.textButtonColors(contentColor = SelfPrefacePalette.sageDeep),
                    ) { Text("学习记录") }
                    TextButton(
                        onClick = {
                            PomodoroCompanionSessions.store.updateSkin(
                                if (companion.skin == PomodoroSkin.Light) PomodoroSkin.Dark else PomodoroSkin.Light,
                            )
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = StudyDesign.ink),
                    ) { Text(if (companion.skin == PomodoroSkin.Light) "浅色" else "深色") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, StudyDesign.border),
                ) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedTextField(
                            value = task,
                            onValueChange = { task = it.take(200) },
                            placeholder = { Text("学习任务") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            colors = studyPomodoroFieldColors(),
                        )
                        Text("计时方式", fontWeight = FontWeight.SemiBold, color = StudyDesign.ink)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PomodoroModeChip(
                                selected = mode == PomodoroTimerMode.Countdown,
                                label = "倒计时",
                                onClick = { PomodoroCompanionSessions.store.updateTimerMode(PomodoroTimerMode.Countdown) },
                            )
                            PomodoroModeChip(
                                selected = mode == PomodoroTimerMode.CountUp,
                                label = "正计时",
                                onClick = { PomodoroCompanionSessions.store.updateTimerMode(PomodoroTimerMode.CountUp) },
                            )
                        }
                        if (mode == PomodoroTimerMode.Countdown) {
                            Text("倒计时时长", fontWeight = FontWeight.SemiBold, color = StudyDesign.ink)
                            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                listOf(20, 25, 40, 50).forEach { value ->
                                    FilterChip(
                                        selected = minutesText == value.toString(),
                                        onClick = { minutesText = value.toString() },
                                        label = { Text("$value") },
                                        colors = studyFilterChipColors(),
                                        border = studyFilterChipBorder(minutesText == value.toString()),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = minutesText,
                                onValueChange = { minutesText = it.filter(Char::isDigit).take(3) },
                                label = { Text("自定义分钟") },
                                suffix = { Text("分钟") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                colors = studyPomodoroFieldColors(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("10 秒微休息", fontWeight = FontWeight.SemiBold, color = StudyDesign.ink)
                                    Text("随机每 5～7 分钟响一次，10 秒结束再响一次",
                                        color = StudyDesign.muted, fontSize = 12.sp)
                                }
                                Switch(
                                    checked = companion.microRestEnabled,
                                    onCheckedChange = { enabled -> PomodoroCompanionSessions.store.updateMicroRestEnabled(enabled) },
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { previewSound(MicroRestCue.Start) }) {
                                    Text("微休息开始", fontSize = 12.sp)
                                }
                                TextButton(onClick = { previewSound(MicroRestCue.End) }) {
                                    Text("微休息结束", fontSize = 12.sp)
                                }
                                TextButton(onClick = { previewSound(MicroRestCue.SessionFinished) }) {
                                    Text("计时结束", fontSize = 12.sp)
                                }
                            }
                            if (audioPreviewFailed) Text(
                                "提示音播放失败，请重试",
                                color = StudyDesign.error, fontSize = 12.sp,
                            )
                        }
                    }
                }
            }

            item {
                Button(
                    onClick = ::startPomodoro,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = StudyDesign.wheat, contentColor = StudyDesign.ink),
                ) {
                    Text(if (mode == PomodoroTimerMode.Countdown) "开始倒计时" else "开始正计时", fontWeight = FontWeight.Bold)
                }
            }
            if (notice.isNotBlank()) item {
                Text(notice, color = if (noticeError) StudyDesign.error else StudyDesign.success, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PomodoroModeChip(selected: Boolean, label: String, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium) },
        colors = studyFilterChipColors(),
        border = studyFilterChipBorder(selected),
    )
}

@Composable
private fun studyFilterChipColors() = FilterChipDefaults.filterChipColors(
    containerColor = Color.White,
    labelColor = StudyDesign.muted,
    selectedContainerColor = StudyDesign.wheatSoft,
    selectedLabelColor = StudyDesign.ink,
)

@Composable
private fun studyFilterChipBorder(selected: Boolean) = FilterChipDefaults.filterChipBorder(
    enabled = true,
    selected = selected,
    borderColor = StudyDesign.border,
    selectedBorderColor = StudyDesign.wheat,
    selectedBorderWidth = 1.5.dp,
)

@Composable
private fun studyPomodoroFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = StudyDesign.wheat,
    unfocusedBorderColor = StudyDesign.border,
    focusedContainerColor = Color.White,
    unfocusedContainerColor = Color.White,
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
    Box(
        modifier = Modifier.fillMaxSize().background(Brush.verticalGradient(palette.background)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter).statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onBack, colors = ButtonDefaults.textButtonColors(contentColor = palette.primaryText)) {
                Icon(Icons.Outlined.ArrowBack, null)
                Spacer(Modifier.width(4.dp))
                Text("返回")
            }
            TextButton(onClick = onHistory, colors = ButtonDefaults.textButtonColors(contentColor = palette.primaryText)) {
                Text("学习记录")
            }
            TextButton(onClick = onToggleSkin, colors = ButtonDefaults.textButtonColors(contentColor = palette.primaryText)) {
                Icon(if (skin == PomodoroSkin.Light) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, null, Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(if (skin == PomodoroSkin.Light) "浅色" else "深色")
            }
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp).navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(0.8f))
            Text(
                if (mode == PomodoroTimerMode.Countdown) "倒计时" else "正计时",
                color = palette.secondaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(14.dp))
            Box(
                modifier = Modifier.size(274.dp).clip(CircleShape).background(palette.timerSurface),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.size(246.dp),
                    strokeWidth = 6.dp,
                    color = palette.ring,
                    trackColor = palette.track,
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.padding(horizontal = 32.dp),
                ) {
                    Text(
                        formatPomodoroClock(displaySeconds),
                        color = palette.primaryText,
                        fontSize = if (displaySeconds >= 3600) 41.sp else 51.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        task.ifBlank { "专注这一轮" },
                        color = palette.secondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "已经过去 ${formatPomodoroElapsed(elapsedSeconds)}",
                color = palette.secondaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = onToggleMicroRest, enabled = mode == PomodoroTimerMode.Countdown) {
                Text(
                    if (microRestEnabled) "10 秒微休息 · 开启" else "10 秒微休息 · 关闭",
                    color = palette.secondaryText,
                    fontSize = 12.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { onPreviewMicroRestChime(MicroRestCue.Start) },
                    enabled = mode == PomodoroTimerMode.Countdown) {
                    Text("微休息开始", color = palette.secondaryText, fontSize = 12.sp)
                }
                TextButton(onClick = { onPreviewMicroRestChime(MicroRestCue.End) },
                    enabled = mode == PomodoroTimerMode.Countdown) {
                    Text("微休息结束", color = palette.secondaryText, fontSize = 12.sp)
                }
                TextButton(onClick = { onPreviewMicroRestChime(MicroRestCue.SessionFinished) },
                    enabled = mode == PomodoroTimerMode.Countdown) {
                    Text("计时结束", color = palette.secondaryText, fontSize = 12.sp)
                }
            }
            if (audioPreviewFailed) {
                Text("提示音播放失败，请重试",
                    color = palette.secondaryText, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onPauseResume,
                    modifier = Modifier.weight(1f).height(50.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.primaryText),
                    border = BorderStroke(1.dp, palette.controlBorder),
                    shape = RoundedCornerShape(18.dp),
                ) {
                    Icon(if (running) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null)
                    Spacer(Modifier.width(5.dp))
                    Text(if (running) "暂停" else "继续")
                }
                Button(
                    onClick = onFinish,
                    modifier = Modifier.weight(1f).height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.action, contentColor = palette.actionText),
                    shape = RoundedCornerShape(18.dp),
                ) {
                    Icon(Icons.Outlined.StopCircle, null)
                    Spacer(Modifier.width(5.dp))
                    Text("结束")
                }
            }
            Spacer(Modifier.weight(1f))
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
        background = listOf(Color(0xFFF7F8F9), Color(0xFFEEF2F4), Color(0xFFF5F6F7)),
        primaryText = Color(0xFF2B3238),
        secondaryText = Color(0xFF71808A),
        ring = Color(0xFF7E98A8),
        track = Color(0xFFDDE5E9),
        timerSurface = Color.White.copy(alpha = 0.68f),
        action = Color(0xFF394650),
        actionText = Color.White,
        controlBorder = Color(0xFFAAB7BF),
    )
    PomodoroSkin.Dark -> PomodoroPalette(
        background = listOf(Color(0xFF10151D), Color(0xFF17202B), Color(0xFF0D131B)),
        primaryText = Color(0xFFF0F4F7),
        secondaryText = Color(0xFFA9B7C3),
        ring = Color(0xFF8EAABD),
        track = Color(0xFF2D3A46),
        timerSurface = Color(0xFF1D2834).copy(alpha = 0.82f),
        action = Color(0xFFD6E0E7),
        actionText = Color(0xFF26313A),
        controlBorder = Color(0xFF566675),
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
                    TextButton(onClick = { day = today }, colors = ButtonDefaults.textButtonColors(contentColor = colors.sageDeep)) {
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
                Surface(color = colors.paper, shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, colors.outline)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { day = day.minusDays(1) }) {
                                Icon(Icons.Outlined.ChevronLeft, "前一天", tint = colors.sageDeep)
                            }
                            Text(day.format(dateFormat), color = colors.ink, fontWeight = FontWeight.Medium)
                            IconButton(onClick = { day = day.plusDays(1) }, enabled = day < today) {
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
