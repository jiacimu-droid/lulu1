package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.archiveIdFor
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.HomeLocationAwareness
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.health.GadgetbridgeHealthStore
import com.jiacimu.lulu.system.LuluAccessibilityService
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluStrictMode
import com.jiacimu.lulu.system.LuluLocationProvider
import com.jiacimu.lulu.system.LuluAmapLocation
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.jiacimu.lulu.system.LuluMediaPlayback
import com.jiacimu.lulu.system.LuluNotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val CapabilityPaper = Color.White
private val CapabilityCard = Color(0xFFFCFCFC)
private val CapabilityBorder = Color(0xFFE7E7E7)
private val CapabilityInk = Color(0xFF1D1D1F)
private val CapabilityMuted = Color(0xFF7A7A7E)
private val CapabilityOn = Color(0xFFF4F4F4)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuluCapabilitiesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshKey by remember { mutableIntStateOf(0) }
    val amapRevision by LuluAmapLocation.revisions.collectAsState()
    val amapStatus by LuluAmapLocation.status.collectAsState()
    var freshLocationLabel by remember(amapRevision) { mutableStateOf<String?>(null) }
    var locating by remember { mutableStateOf(false) }
    var musicTestReport by remember { mutableStateOf("") }
    var messageBannerTestReport by remember { mutableStateOf("") }
    var wakeQueueStatus by remember { mutableStateOf("正在读取 Android 后台任务队列…") }
    val accessibility by LuluAccessibilityService.state.collectAsState()
    val notificationConnected by LuluNotificationListenerService.isConnected.collectAsState()
    val presenceStates by CompanionPresenceStore.states.collectAsState()
    val companionStatus by com.jiacimu.lulu.data.BackgroundCompanionControl.status.collectAsState()
    var companionEnabled by remember(refreshKey) {
        mutableStateOf(com.jiacimu.lulu.data.BackgroundCompanionControl.enabled(context))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    remember(context) {
        GadgetbridgeHealthStore.initialize(context.applicationContext)
        Unit
    }
    val gadgetbridgeState by GadgetbridgeHealthStore.state.collectAsState()

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshKey++ }
    val gadgetbridgePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch { GadgetbridgeHealthStore.connect(context, uri) }
        }
    }

    fun open(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        refreshKey++
    }

    val snapshot = remember(refreshKey, accessibility.connected, notificationConnected) {
        CapabilitySnapshot.read(context, accessibility.connected, notificationConnected)
    }
    val musicDiagnostic = remember(refreshKey, notificationConnected) {
        LuluMediaPlayback.observation(context)
    }
    val library by com.jiacimu.lulu.ai.LuluAiServices.connectionStore.library.collectAsState()
    val chatArchiveId = library.archiveIdFor(ModelUsage.Chat)
    val activeArchive = library.archives.firstOrNull { it.id == chatArchiveId }
    val backgroundModelLabel = activeArchive?.let(com.jiacimu.lulu.ai.LuluAiServices.connectionStore::archiveLabel)
        ?: "尚未选择聊天模型"
    val latestImageTransport = remember(refreshKey) {
        QqChatImageModelInput.lastReadStatus(context)
    }
    val latestPerception = presenceStates.values
        .filter { it.lastPerceptionAt != null }
        .maxByOrNull { it.lastPerceptionAt ?: Instant.EPOCH }
    val latestPerceptionLabel = latestPerception?.let { state ->
        val time = state.lastPerceptionAt
            ?.atZone(ZoneId.systemDefault())
            ?.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            .orEmpty()
        val actor = com.jiacimu.lulu.data.MigratedDomainStores.characters.settings.value
            .get(state.characterId)?.displayName?.takeIf(String::isNotBlank)
            ?: state.characterId.take(20)
        "$actor · $time · ${state.lastPerceptionNote.ifBlank { "已运行" }}"
    } ?: "安装新版后尚未留下感知运行记录"

    LaunchedEffect(refreshKey, latestPerceptionLabel) {
        wakeQueueStatus = withContext(Dispatchers.IO) {
            com.jiacimu.lulu.data.ProactivePerceptionScheduler.backgroundWakeStatus(context)
        }
    }

    fun refreshLocation() {
        if (!snapshot.preciseLocation || locating) return
        locating = true
        scope.launch {
            try {
                val revisionAtStart = amapRevision
                val result = LuluLocationProvider.freshLocation(context)
                if (revisionAtStart == LuluAmapLocation.revisions.value)
                    freshLocationLabel = result?.let(LuluLocationProvider::label)
                        ?: "暂时没有获取到新位置，请确认系统定位已开启"
            } finally { locating = false }
        }
    }

    LaunchedEffect(refreshKey, snapshot.preciseLocation) {
        if (snapshot.preciseLocation) refreshLocation()
    }

    LuluCssScaffold(
        cssPage = "Capabilities",
        containerColor = CapabilityPaper,
        topBar = {
            LuluCssTopAppBar(
                title = { Text("权限与能力", fontWeight = FontWeight.SemiBold) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回") } },
                actions = { IconButton(onClick = { refreshKey++ }) { Icon(Icons.Outlined.Refresh, "刷新") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = CapabilityPaper),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { CapabilitySummaryCard(snapshot, backgroundModelLabel) }
            item {
                CapabilityInfoCard(
                    title = "后台任务与权限 · 全局",
                    body = "全局聊天模型：$backgroundModelLabel\n跨角色最近一次感知：$latestPerceptionLabel\n跨角色最近一次图片准备：$latestImageTransport\n$wakeQueueStatus\n这里是全局任务状态，并不能证明某个角色成功。该角色的感知与识图结果请点其头像查看「此刻」。",
                )
            }

            item { CapabilitySectionTitle("授权信息") }
            item {
                CapabilityRow(
                    Icons.Outlined.LocationOn,
                    "精确位置",
                    if (LuluAmapLocation.enabled(context)) "高德定位 · $amapStatus"
                    else if (locating) "正在主动获取高精度位置…" else freshLocationLabel ?: snapshot.locationLabel,
                    snapshot.preciseLocation,
                ) {
                    runtimeLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                }
            }
            item { AmapLocationSettingsCard() }
            item { HomeLocationAwarenessCard(refreshKey) }
            item {
                CapabilityRow(
                    Icons.Outlined.Apps,
                    "当前使用的应用",
                    snapshot.foregroundAppLabel,
                    snapshot.usageAccess,
                ) { open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.NotificationsActive,
                    "通知读取",
                    "",
                    snapshot.notificationAccess,
                ) { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.MusicNote,
                    "音乐播放识别 / 控制",
                    musicDiagnostic,
                    snapshot.notificationAccess,
                ) { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val report = org.json.JSONObject(LuluMediaPlayback.control(context, "play"))
                            musicTestReport = if (report.optBoolean("accepted"))
                                "播放请求已发送到${report.optString("packageName")}。 ${report.optString("verification")}"
                                else "播放失败：${report.optString("error")}"
                            refreshKey++
                        }) { Text("测试播放") }
                        OutlinedButton(onClick = {
                            val report = org.json.JSONObject(LuluMediaPlayback.control(context, "pause"))
                            musicTestReport = if (report.optBoolean("accepted"))
                                "暂停请求已发送到${report.optString("packageName")}。 ${report.optString("verification")}"
                                else "暂停失败：${report.optString("error")}"
                            refreshKey++
                        }) { Text("测试暂停") }
                    }
                    if (musicTestReport.isNotBlank()) {
                        Text(musicTestReport, color = CapabilityMuted, fontSize = 12.sp)
                    }
                }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.Storage,
                    "Gadgetbridge 健康数据",
                    when {
                        gadgetbridgeState.importing -> "正在解析 ${gadgetbridgeState.sourceName.ifBlank { "Gadgetbridge.db" }}…"
                        gadgetbridgeState.connected -> "已授权：${gadgetbridgeState.sourceName.ifBlank { "Gadgetbridge.db" }}；每小时自动刷新"
                        else -> "选择 /Download/手环/Gadgetbridge.db，只读取该文件"
                    },
                    gadgetbridgeState.connected,
                ) {
                    gadgetbridgePicker.launch(
                        arrayOf(
                            "application/vnd.sqlite3",
                            "application/x-sqlite3",
                            "application/octet-stream",
                            "*/*",
                        ),
                    )
                }
            }

            item { AndroidEnvironmentSettings(refreshKey) {
                runtimeLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR))
            } }
            item { CapabilitySectionTitle("授权工具") }
            item {
                CapabilityRow(
                    Icons.Outlined.Alarm,
                    "系统闹钟",
                    "角色可以创建、查看和取消由露露设置的真实系统闹钟",
                    true,
                ) { open(Intent(AlarmClock.ACTION_SHOW_ALARMS)) }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.TouchApp,
                    "屏幕感知与控制",
                    snapshot.accessibilityLabel,
                    snapshot.accessibility,
                ) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            item { LuluScreenAwarenessSettings() }
            item {
                CapabilityRow(
                    Icons.Outlined.PictureInPictureAlt,
                    "悬浮窗",
                    "",
                    snapshot.overlay,
                ) { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.Notifications,
                    "发送通知",
                    "",
                    snapshot.notifications,
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !snapshot.notifications) {
                        runtimeLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                    } else open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            }
            item {
                val channel = com.jiacimu.lulu.data.CharacterMessageNotifications.channelId(context)
                val settings = context.getSystemService(android.app.NotificationManager::class.java)
                    .getNotificationChannel(channel)
                val importance = settings?.importance ?: 0
                val headsUp = snapshot.notifications &&
                    importance >= android.app.NotificationManager.IMPORTANCE_HIGH
                val hint = when {
                    !snapshot.notifications -> "通知权限未开启 · 点击允许角色消息提醒"
                    importance < android.app.NotificationManager.IMPORTANCE_HIGH ->
                        "当前仅通知栏提醒 · 点击打开系统设置，开启横幅"
                    settings?.sound == null -> "横幅等级已开启 · 提示音未开启，点此调整"
                    else -> "已设高优先级 · 若未弹出，请检查系统浮动通知开关"
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CapabilityRow(Icons.Outlined.ChatBubbleOutline, "角色消息横幅", hint, headsUp) {
                        open(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, channel))
                    }
                    OutlinedButton(onClick = {
                        val posted = com.jiacimu.lulu.data.CharacterMessageNotifications.sendHeadsUpTest(context)
                        messageBannerTestReport = if (posted)
                            "测试通知已交给 Android。如果只出现在通知栏，请点上方进入系统设置，开启浮动通知；这不等于关闭提示音。"
                        else "系统未接受测试提醒。请先打开通知权限，并检查角色消息渠道是否允许高优先级提醒。"
                        refreshKey++
                    }) { Text("测试顶部消息横幅") }
                    if (messageBannerTestReport.isNotBlank()) {
                        Text(messageBannerTestReport, fontSize = 12.sp, color = CapabilityMuted)
                    }
                }
            }
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = CapabilityCard,
                    border = BorderStroke(1.dp, CapabilityBorder)) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("后台陪伴常驻", color = CapabilityInk, fontWeight = FontWeight.Bold)
                            Text(if (companionEnabled) companionStatus.note else "已关闭，保留系统后台任务",
                                color = CapabilityMuted, fontSize = 12.sp)
                        }
                        Switch(checked = companionEnabled, onCheckedChange = {
                            com.jiacimu.lulu.data.BackgroundCompanionControl.setEnabled(context, it)
                            companionEnabled = it
                        })
                    }
                }
            }
            item {
                CapabilityRow(
                    Icons.Outlined.BatteryChargingFull,
                    "后台运行",
                    snapshot.batteryOptimizationLabel,
                    snapshot.ignoreBatteryOptimizations,
                ) {
                    open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                }
            }
        }
    }
}

@Composable
private fun CapabilitySectionTitle(title: String) {
    Column(Modifier.padding(top = 10.dp, start = 2.dp, end = 2.dp, bottom = 2.dp)) {
        Text(title, color = CapabilityInk, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun CapabilityInfoCard(title: String, body: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder),
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, color = CapabilityInk, fontWeight = FontWeight.Bold)
            Text(body, color = CapabilityMuted, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun CapabilitySummaryCard(snapshot: CapabilitySnapshot, backgroundModelLabel: String) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("手机状态", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = CapabilityInk)
            Text("电量 ${snapshot.batteryPercent}%${if (snapshot.charging) " · 正在充电" else ""}", color = CapabilityInk)
            if (snapshot.preciseLocation) Text(snapshot.locationLabel, color = CapabilityMuted, fontSize = 12.sp)
            if (snapshot.usageAccess) Text(snapshot.foregroundAppLabel, color = CapabilityMuted, fontSize = 12.sp)
            Text("后台感知模型：$backgroundModelLabel", color = CapabilityMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun CapabilityRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder),
    ) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(12.dp), color = CapabilityOn) {
                Icon(icon, null, tint = CapabilityInk, modifier = Modifier.padding(9.dp).size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = CapabilityInk, fontWeight = FontWeight.Bold)
                if (subtitle.isNotBlank()) Text(subtitle, color = CapabilityMuted, fontSize = 12.sp, lineHeight = 16.sp)
            }
            Text(if (enabled) "已开启" else "去开启", color = if (enabled) CapabilityInk else CapabilityMuted, fontSize = 12.sp)
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Outlined.ChevronRight, null, tint = CapabilityMuted)
        }
    }
}

@Composable
private fun AndroidEnvironmentSettings(refreshKey: Int, requestCalendar: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val source = com.jiacimu.lulu.data.AndroidEnvironmentPerception
    var sensors by remember(refreshKey) { mutableStateOf(source.enabled(context, source.SENSORS)) }
    var schedule by remember(refreshKey) { mutableStateOf(source.enabled(context, source.SCHEDULE)) }
    var calendar by remember(refreshKey) { mutableStateOf(source.enabled(context, source.CALENDAR)) }
    var preview by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val granted = remember(refreshKey) { context.granted(Manifest.permission.READ_CALENDAR) }
    Surface(shape = RoundedCornerShape(18.dp), color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("现实环境感知", color = CapabilityInk, fontWeight = FontWeight.Bold)
            Text("仅供已开启本角色设备读取授权的非居民角色；在原有感知轮次读取，不后台持续录制。", color = CapabilityMuted, fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("姿态、运动、光线、距离", Modifier.weight(1f), color = CapabilityInk)
                Switch(sensors, { sensors = it; source.setEnabled(context, source.SENSORS, it); preview = "" })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("勿扰、铃声及下一系统闹钟", Modifier.weight(1f), color = CapabilityInk)
                Switch(schedule, { schedule = it; source.setEnabled(context, source.SCHEDULE, it); preview = "" })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("系统日历近期日程", Modifier.weight(1f), color = CapabilityInk)
                Switch(calendar, { calendar = it; source.setEnabled(context, source.CALENDAR, it); preview = ""; if (it && !granted) requestCalendar() })
            }
            Text(if (granted) "日历系统权限已授予；私密日程仅显示时间，不读取备注及参与者。"
                else "尚无系统日历权限；关闭任一开关立即停止新读取。", color = CapabilityMuted, fontSize = 12.sp)
            if (calendar && !granted) OutlinedButton(onClick = requestCalendar) { Text("授予日历读取权限") }
            OutlinedButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        preview = withContext(Dispatchers.IO) { source.ownerPreview(context) }
                    } finally { busy = false }
                }
            }) { Text(if (busy) "正在读取" else "查看本机实际感知") }
            if (preview.isNotBlank()) Text(preview, color = CapabilityInk, fontSize = 12.sp)
        }
    }
}

private data class CapabilitySnapshot(
    val preciseLocation: Boolean,
    val locationLabel: String,
    val usageAccess: Boolean,
    val foregroundAppLabel: String,
    val notificationAccess: Boolean,
    val accessibility: Boolean,
    val accessibilityLabel: String,
    val overlay: Boolean,
    val notifications: Boolean,
    val ignoreBatteryOptimizations: Boolean,
    val batteryOptimizationLabel: String,
    val batteryPercent: Int,
    val charging: Boolean,
) {
    companion object {
        fun read(context: Context, accessibilityConnected: Boolean, notificationConnected: Boolean): CapabilitySnapshot {
            val fine = context.granted(Manifest.permission.ACCESS_FINE_LOCATION)
            val usage = context.hasUsageAccess()
            val foreground = if (usage) context.recentForegroundPackage() else null
            val notification = notificationConnected || context.hasNotificationListenerAccess()
            val accessibility = accessibilityConnected || context.hasAccessibilityAccess()
            val overlay = Settings.canDrawOverlays(context)
            val notifications = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || context.granted(Manifest.permission.POST_NOTIFICATIONS))
            val power = context.getSystemService(PowerManager::class.java)
            val ignored = power.isIgnoringBatteryOptimizations(context.packageName)
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
            val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            return CapabilitySnapshot(
                preciseLocation = fine,
                locationLabel = if (fine) context.lastLocationLabel() else "允许后可主动读取当前位置、定位精度和更新时间",
                usageAccess = usage,
                foregroundAppLabel = foreground?.let { "最近前台应用：$it" } ?: "允许后只判断当前或最近使用的 App，不统计使用时长",
                notificationAccess = notification,
                accessibility = accessibility,
                accessibilityLabel = if (accessibility) "已连接；可读取当前界面，并执行返回、主页、通知栏和文字点击" else "读取当前界面，并执行返回、主页、通知栏和文字点击",
                overlay = overlay,
                notifications = notifications,
                ignoreBatteryOptimizations = ignored,
                batteryOptimizationLabel = if (ignored) "已解除电池优化限制" else "允许后台耗电，减少锁屏后的感知延迟",
                batteryPercent = percent,
                charging = charging,
            )
        }
    }
}

private fun Context.granted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

private fun Context.hasUsageAccess(): Boolean {
    val appOps = getSystemService(AppOpsManager::class.java)
    val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
    return mode == AppOpsManager.MODE_ALLOWED
}

private fun Context.hasNotificationListenerAccess(): Boolean {
    val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
    return flat.split(':').mapNotNull(ComponentName::unflattenFromString).any { it.packageName == packageName }
}

private fun Context.hasAccessibilityAccess(): Boolean {
    val flat = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    return flat.split(':').mapNotNull(ComponentName::unflattenFromString).any {
        it.packageName == packageName && it.className.endsWith("LuluAccessibilityService")
    }
}

private fun Context.lastLocationLabel(): String {
    if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return "未授权"
    val location = LuluLocationProvider.bestSystemLocation(this)
    return location?.let(LuluLocationProvider::label) ?: "已授权，等待设备产生新的可靠定位"
}

private fun Context.recentForegroundPackage(): String? {
    val manager = getSystemService(UsageStatsManager::class.java)
    val end = System.currentTimeMillis()
    val events = manager.queryEvents(end - 10 * 60_000L, end)
    val event = UsageEvents.Event()
    var latestPackage: String? = null
    var latestTime = 0L
    while (events.hasNextEvent()) {
        events.getNextEvent(event)
        if ((event.eventType == UsageEvents.Event.ACTIVITY_RESUMED || event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) && event.timeStamp >= latestTime) {
            latestTime = event.timeStamp
            latestPackage = event.packageName
        }
    }
    return latestPackage
}


/** Explicit owner consent is separate from Android's accessibility grant. */
@Composable
private fun LuluScreenAwarenessSettings() {
    val context = LocalContext.current
    val prefs = remember(context) { LuluScreenAwareness.preferences(context) }
    var consent by remember { mutableStateOf(LuluScreenAwareness.consented(context)) }
    var tracking by remember { mutableStateOf(LuluScreenAwareness.appTracking(context)) }
    var onDemand by remember { mutableStateOf(prefs.getBoolean(LuluScreenAwareness.ON_DEMAND, true)) }
    var autonomy by remember { mutableStateOf(prefs.getBoolean(LuluScreenAwareness.AUTONOMOUS, true)) }
    var summon by remember { mutableStateOf(prefs.getBoolean(LuluScreenAwareness.SUMMON, true)) }
    var directReturn by remember { mutableStateOf(prefs.getBoolean(LuluScreenAwareness.DIRECT_RETURN, false)) }
    var strictGrant by remember { mutableStateOf(prefs.getBoolean(LuluStrictMode.GRANT, false)) }
    var excluded by remember { mutableStateOf(prefs.getString(LuluScreenAwareness.EXCLUDED, "").orEmpty()) }
    var showConsent by remember { mutableStateOf(false) }
    var diagnostic by remember { mutableStateOf(LuluScreenAwareness.diagnostics(context)) }
    Surface(shape = RoundedCornerShape(18.dp), color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("角色屏幕视觉", fontWeight = FontWeight.Bold, color = CapabilityInk)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("应用使用感知", Modifier.weight(1f), color = CapabilityInk)
                Switch(tracking, { tracking = it; prefs.edit().putBoolean(LuluScreenAwareness.TRACK_APPS, it).commit() })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("按需屏幕识图", Modifier.weight(1f), color = CapabilityInk)
                Switch(onDemand, { onDemand = it; prefs.edit().putBoolean(LuluScreenAwareness.ON_DEMAND, it).commit() })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自主观察 · 单帧识图", Modifier.weight(1f), color = CapabilityInk)
                Switch(autonomy, { autonomy = it; prefs.edit().putBoolean(LuluScreenAwareness.AUTONOMOUS, it).commit() })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("允许邀请返回露露机", Modifier.weight(1f), color = CapabilityInk)
                Switch(summon, { summon = it; prefs.edit().putBoolean(LuluScreenAwareness.SUMMON, it).commit() })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("允许角色直接切回露露机", color = CapabilityInk)
                }
                Switch(
                    checked = consent && directReturn,
                    onCheckedChange = {
                        directReturn = it
                        prefs.edit().putBoolean(LuluScreenAwareness.DIRECT_RETURN, it).commit()
                    },
                    enabled = consent,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("允许角色临时开启强制模式", color = CapabilityInk)
                }
                Switch(checked = consent && strictGrant, onCheckedChange = {
                    if (!it) LuluStrictMode.ownerStop(context, reason = "主人关闭强制模式授权")
                    strictGrant = it
                    prefs.edit().putBoolean(LuluStrictMode.GRANT, it).commit()
                }, enabled = consent)
            }
            if (LuluStrictMode.active(context) != null) {
                OutlinedButton(onClick = {
                    LuluStrictMode.ownerStop(context, reason = "主人手动结束临时监督")
                    strictGrant = false
                    prefs.edit().putBoolean(LuluStrictMode.GRANT, false).commit()
                }) { Text("立即结束强制监督") }
            }
            OutlinedTextField(value = excluded, onValueChange = {
                excluded = it
                prefs.edit().putString(LuluScreenAwareness.EXCLUDED, it).commit()
            }, label = { Text("禁止查看的 App 包名") },
                supportingText = { Text("这里默认是空的：只有你亲自填写的包名才禁止主屏截图。Android 自带的受保护画面可能拒绝截图；密码、验证码和付款操作仍有独立安全校验。") },
                modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (consent) "屏幕视觉已授权" else "尚未授权屏幕视觉",
                    color = CapabilityInk, modifier = Modifier.weight(1f), fontSize = 13.sp)
                OutlinedButton(onClick = {
                    if (consent) {
                        LuluStrictMode.ownerStop(context, reason = "主人撤销屏幕授权")
                        prefs.edit()
                            .putBoolean(LuluStrictMode.GRANT, false)
                            .putBoolean(LuluScreenAwareness.CONSENT, false)
                            .putBoolean(LuluScreenAwareness.DIRECT_RETURN, false).commit()
                        consent = false
                        directReturn = false
                        strictGrant = false
                    } else showConsent = true
                }) { Text(if (consent) "立即撤销" else "阅读并授权") }
            }
            Text("诊断：" + diagnostic, fontSize = 11.sp, color = CapabilityMuted)
            TextButton(onClick = { diagnostic = LuluScreenAwareness.diagnostics(context) }) { Text("刷新诊断") }
        }
    }
    if (showConsent) {
        AlertDialog(onDismissRequest = { showConsent = false }, title = { Text("允许角色看见手机屏幕？") },
            text = { Text("同意后，若启用自主观察，角色可以自行获取当前单帧屏幕，无需逐次确认，也不会持续录像。画面可能包含个人信息，获准后会发送给你选择的识图模型，并非全程只在本机处理；锁屏、Android 自身保护的画面和你亲自排除的 App 可能无法截图。每次查看时会显示通知或状态提示，关闭自主观察或撤销授权后不再读取。返回邀请默认只等你点击；只有再单独开启「允许角色直接切回露露机」，角色才能主动把露露机带到前台，可随时关闭。") },
            confirmButton = { TextButton(onClick = {
                prefs.edit().putBoolean(LuluScreenAwareness.CONSENT, true).commit()
                consent = true
                showConsent = false
            }) { Text("同意开启") } },
            dismissButton = { TextButton(onClick = { showConsent = false }) { Text("取消") } })
    }
}


@Composable
private fun HomeLocationAwarenessCard(refreshKey: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by HomeLocationAwareness.revisions.collectAsState()
    val roles by MigratedDomainStores.characters.settings.collectAsState()
    val settings = remember(refreshKey, revision) { HomeLocationAwareness.settings(context) }
    var permissionRevision by remember { mutableIntStateOf(0) }
    val background = remember(refreshKey, revision, permissionRevision) { LuluLocationProvider.backgroundAllowed(context) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var confirmHome by remember { mutableStateOf(false) }
    var choosingSentinel by remember { mutableStateOf(false) }
    val models by com.jiacimu.lulu.ai.LuluAiServices.connectionStore.library.collectAsState()
    val sentinelId = remember(revision) { HomeLocationAwareness.sentinelArchive(context) }
    val sentinelLabel = models.archives.firstOrNull { it.id == sentinelId }?.let(com.jiacimu.lulu.ai.LuluAiServices.connectionStore::archiveLabel)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionRevision++
        notice = if (it) "已授权后台定位" else "尚未允许后台定位，可在系统应用权限中设置"
    }
    Surface(shape = RoundedCornerShape(16.dp), color = CapabilityCard,
        border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("离家 / 回家感知", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = CapabilityInk)
            Text("本地500米范围 · 两次可靠定位确认 · 只向所选角色提供出入事件，参考坐标仅保存在本机。",
                fontSize = 12.sp, color = CapabilityMuted)
            Text("接收角色", fontSize = 13.sp, color = CapabilityInk)
            roles.filterKeys { !it.startsWith("resident:") }.forEach { (id, role) ->
                Row(Modifier.fillMaxWidth().clickable { HomeLocationAwareness.setRole(context, id) },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = settings.role == id, onClick = { HomeLocationAwareness.setRole(context, id) })
                    Text(role.displayName.ifBlank { "未命名角色" }, color = CapabilityInk)
                }
            }
            Text(settings.home?.let { "已保存参考地点（误差约 ${it.accuracy.toInt()} 米）" } ?: "尚未设置参考地点",
                color = CapabilityMuted, fontSize = 12.sp)
            OutlinedButton(enabled = !busy, onClick = { confirmHome = true }, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "获取高精度定位…" else "将当前位置设为家 / 宿舍")
            }
            if (settings.home != null) TextButton(onClick = { HomeLocationAwareness.clearHome(context) }) { Text("删除参考位置并暂停") }
            if (!background) OutlinedButton(onClick = {
                if (!LuluLocationProvider.preciseAllowed(context)) {
                    notice = "请先在上方授权精确位置"
                } else if (Build.VERSION.SDK_INT == 29) launcher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                else runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
            }, modifier = Modifier.fillMaxWidth()) { Text("系统定位权限 · 始终允许") }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("开启出入感知", Modifier.weight(1f), color = CapabilityInk)
                Switch(checked = settings.enabled, onCheckedChange = { enabled ->
                    val saved = HomeLocationAwareness.setEnabled(context, enabled)
                    notice = if (saved) "" else "请先设参考地点、始终允许精确定位，并为所选角色开启设备读取与主动感知。"
                    if (saved && enabled) {
                        com.jiacimu.lulu.data.BackgroundCompanionControl.refresh(context)
                        scope.launch { withContext(Dispatchers.IO) { HomeLocationAwareness.sampleWhenDue(context) } }
                    }
                })
            }
            Text("最近状态：${settings.status}", fontSize = 12.sp, color = CapabilityMuted)
            HorizontalDivider(color = CapabilityBorder)
            Text("省钱哨兵（可选）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(sentinelLabel ?: if (sentinelId == null) "未选：确认出入后直接交角色" else "所选模型已不可用：交角色",
                fontSize = 12.sp, color = CapabilityMuted)
            Text("所选模型只读取少量近期私聊/电话原话和出入事件，确认已说明行程时省去额外唤醒；可能产生API费用，不读取参考坐标。",
                fontSize = 12.sp, color = CapabilityMuted)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { choosingSentinel = true }) { Text("选择哨兵模型") }
                if (sentinelId != null) TextButton(onClick = { HomeLocationAwareness.selectSentinel(context, null) }) { Text("不用哨兵") }
            }
            Text(HomeLocationAwareness.sentinelNote(context), fontSize = 12.sp, color = CapabilityMuted)
            if (notice.isNotBlank()) Text(notice, color = CapabilityMuted, fontSize = 12.sp)
        }
    }
    if (choosingSentinel) ModelArchivePickerSheet(
        title = "出入感知 · 哨兵模型", subtitle = "选择便宜的文字模型；它只作事件筛选，不扮演角色。",
        selectedArchiveId = sentinelId,
        onSelect = { id ->
            if (models.archives.any { it.id == id && !it.model.startsWith("jev-") }) {
                HomeLocationAwareness.selectSentinel(context, id)
                choosingSentinel = false
            } else notice = "请选择能生成文字的模型"
        },
        onDismiss = { choosingSentinel = false })
    if (confirmHome) AlertDialog(onDismissRequest = { confirmHome = false },
        title = { Text("保存当前地点？") },
        text = { Text("请在家或宿舍内操作，坐标仅用于本机判断500米出入范围，不发送参考坐标给模型。") },
        confirmButton = { TextButton(onClick = {
            confirmHome = false
            busy = true
            scope.launch {
                try {
                    val fix = LuluLocationProvider.freshLocation(context)
                    notice = if (fix != null && HomeLocationAwareness.setHome(context, fix))
                        "参考位置已保存，请开启出入感知" else "当前定位不够新或误差超过50米，请在信号较好的地方重试。"
                } finally { busy = false }
            }
        }) { Text("确定") } },
        dismissButton = { TextButton(onClick = { confirmHome = false }) { Text("取消") } })
}


@Composable
private fun AmapLocationSettingsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by LuluAmapLocation.revisions.collectAsState()
    val status by LuluAmapLocation.status.collectAsState()
    val enabled = remember(revision) { LuluAmapLocation.enabled(context) }
    val sha1 = remember(context) { LuluAmapLocation.signingSha1(context) }
    var draft by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    Surface(shape = RoundedCornerShape(16.dp), color = CapabilityCard, border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("高德地图定位", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = CapabilityInk)
            Text(if (enabled) "当前使用高德 Android 定位 SDK；高德失败不会悄悄切回系统定位。" else
                "尚未开启，当前使用系统定位。填入 Android SDK Key 并同意后，高德接管定位、出入感知及角色位置读取。",
                color = CapabilityMuted, fontSize = 12.sp)
            Text("申请 Key 时填写以下实际安装包信息（长按复制）", fontSize = 12.sp, color = CapabilityMuted)
            SelectionContainer {
                Column {
                    Text("Package：${context.packageName}", fontSize = 12.sp)
                    Text("SHA-1：${sha1.ifBlank { "读取失败" }}", fontSize = 12.sp)
                }
            }
            TextButton(onClick = { runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.amap.com/dev/key/app")))
            } }) { Text("打开高德开放平台申请 Key") }
            OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                label = { Text(if (enabled) "更换 Android SDK Key" else "Android SDK Key") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = draft.isNotBlank() && !testing, onClick = { consent = true }) { Text("保存并启用") }
                if (enabled) TextButton(onClick = {
                    HomeLocationAwareness.setEnabled(context, false)
                    LuluAmapLocation.disable(context)
                    draft = ""
                    notice = "已关闭高德，出入感知已暂停；重新开启前请核对参考地点。"
                }) { Text("关闭并删除 Key") }
            }
            OutlinedButton(enabled = enabled && !testing, modifier = Modifier.fillMaxWidth(), onClick = {
                testing = true
                scope.launch {
                    try {
                        val fix = LuluLocationProvider.freshLocation(context)
                        notice = fix?.let(LuluLocationProvider::label) ?: "未取得可靠高德位置；请查看诊断、精确定位权限及Key签名绑定。"
                    } finally { testing = false }
                }
            }) { Text(if (testing) "测试定位中…" else "测试高德定位") }
            Text("诊断：$status", color = CapabilityMuted, fontSize = 12.sp)
            if (notice.isNotBlank()) Text(notice, color = CapabilityMuted, fontSize = 12.sp)
        }
    }
    if (consent) AlertDialog(onDismissRequest = { consent = false },
        title = { Text("授权高德定位 SDK") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("高德开放平台定位 SDK（北京高德图强科技有限公司）用于定位与地址识别；可能处理精确/粗略位置、GNSS、Wi-Fi、基站、IP、传感器、设备及应用信息和设备标识。数据可能由高德服务处理，并非仅本地。可在此关闭并删除 Key 或撤回系统定位权限。")
                TextButton(onClick = { runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://lbs.amap.com/pages/privacy/")))
                } }) { Text("阅读高德开放平台隐私权政策") }
            }
        }, confirmButton = { TextButton(onClick = {
            runCatching {
                LuluAmapLocation.configure(context, draft)
                HomeLocationAwareness.setEnabled(context, false)
            }.onSuccess { draft = ""; notice = "高德已启用；出入感知已暂停，请先测试高德，再重新设置参考地点并开启。" }
                .onFailure { notice = "Key 保存失败，请检查格式" }
            consent = false
        }) { Text("同意并启用") } },
        dismissButton = { TextButton(onClick = { consent = false }) { Text("取消") } })
}
