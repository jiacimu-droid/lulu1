package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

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

private val CapabilityPaper: Color @Composable get() = MaterialTheme.colorScheme.background
private val CapabilityCard: Color @Composable get() = MaterialTheme.colorScheme.surface
private val CapabilityBorder: Color @Composable get() = MaterialTheme.colorScheme.outlineVariant
private val CapabilityInk: Color @Composable get() = MaterialTheme.colorScheme.onSurface
private val CapabilityMuted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val CapabilityOn: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant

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
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                var showDiagnostics by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().clickable { showDiagnostics = !showDiagnostics }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("设备状态", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = CapabilityInk)
                    Text("${snapshot.batteryPercent}%", color = CapabilityMuted, fontSize = 12.sp)
                    Icon(if (showDiagnostics) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = CapabilityMuted)
                }
                if (showDiagnostics) CapabilityInfoCard(
                    title = "运行诊断",
                    body = "全局聊天模型：$backgroundModelLabel\n跨角色最近一次感知：$latestPerceptionLabel\n跨角色最近一次图片准备：$latestImageTransport\n$wakeQueueStatus",
                )
            }

            item { CapabilitySectionTitle("位置与设备") }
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
            item {
                val context = LocalContext.current
                var allowed by remember(refreshKey) { mutableStateOf(com.jiacimu.lulu.data.RoleDeviceGrants.locationGlobal(context)) }
                Surface(shape = RoundedCornerShape(18.dp), color = CapabilityCard, border = BorderStroke(1.dp, CapabilityBorder)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("按需定位授权", Modifier.weight(1f), color = CapabilityInk)
                        Switch(allowed, { next -> com.jiacimu.lulu.data.RoleDeviceGrants.setLocationGlobal(context, next); allowed = next })
                    }
                }
            }
            item { AmapLocationSettingsCard() }
            item { BackgroundLocationPermissionCard(refreshKey) }
            item { LuluPersonalPlacesCard() }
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
                        gadgetbridgeState.importing -> "正在校验健康数据…"
                        gadgetbridgeState.error.isNotBlank() -> if (gadgetbridgeState.connected)
                            "当前：${gadgetbridgeState.sourceName}；${gadgetbridgeState.error}"
                        else "未连接；${gadgetbridgeState.error}"
                        gadgetbridgeState.connected -> "已授权：${gadgetbridgeState.sourceName.ifBlank { "Gadgetbridge.db" }}；每小时自动刷新"
                        else -> "未连接"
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
            item { CapabilitySectionTitle("系统与控制") }
            item {
                CapabilityRow(
                    Icons.Outlined.Alarm,
                    "系统闹钟",
                    "",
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
                    !snapshot.notifications -> "未授权"
                    importance < android.app.NotificationManager.IMPORTANCE_HIGH ->
                        "仅通知栏"
                    settings?.sound == null -> "横幅已开启 · 静音"
                    else -> "已开启横幅"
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
                            "测试通知已提交"
                        else "测试失败 · 检查通知权限"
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
                            Text(if (companionEnabled) companionStatus.note else "已关闭",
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
            Text(title, color = CapabilityInk, fontWeight = FontWeight.Medium)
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
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(11.dp), color = CapabilityOn) {
                Icon(icon, null, tint = CapabilityInk, modifier = Modifier.padding(7.dp).size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = CapabilityInk, fontWeight = FontWeight.Medium)
                if (subtitle.isNotBlank()) Text(subtitle, color = CapabilityMuted, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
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
            Text(if (granted) "日历已授权" else "日历未授权", color = CapabilityMuted, fontSize = 12.sp)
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
                Switch(onDemand, { onDemand = it; com.jiacimu.lulu.system.ScreenDisclosureHistory.commit(prefs, LuluScreenAwareness.ON_DEMAND, it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自主观察 · 单帧识图", Modifier.weight(1f), color = CapabilityInk)
                Switch(autonomy, { autonomy = it; com.jiacimu.lulu.system.ScreenDisclosureHistory.commit(prefs, LuluScreenAwareness.AUTONOMOUS, it) })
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
                    Text("强制模式", color = CapabilityInk)
                }
                Switch(checked = consent && strictGrant, onCheckedChange = {
                    if (!it) LuluStrictMode.ownerStop(context, reason = "主人关闭强制模式授权")
                    strictGrant = it
                    if (it) com.jiacimu.lulu.system.LuluUsageLock.setEnabled(context, true)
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
                modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (consent) "屏幕视觉已授权" else "尚未授权屏幕视觉",
                    color = CapabilityInk, modifier = Modifier.weight(1f), fontSize = 13.sp)
                OutlinedButton(onClick = {
                    if (consent) {
                        LuluStrictMode.ownerStop(context, reason = "主人撤销屏幕授权")
                        com.jiacimu.lulu.system.ScreenDisclosureHistory.commit(
                            prefs, LuluScreenAwareness.CONSENT, false, prefs.edit()
                                .putBoolean(LuluStrictMode.GRANT, false)
                                .putBoolean(LuluScreenAwareness.DIRECT_RETURN, false))
                        consent = false
                        directReturn = false
                        strictGrant = false
                    } else showConsent = true
                }) { Text(if (consent) "立即撤销" else "阅读并授权") }
            }
            var showDiagnostic by remember { mutableStateOf(false) }
            TextButton(onClick = { showDiagnostic = !showDiagnostic; if (showDiagnostic) diagnostic = LuluScreenAwareness.diagnostics(context) }) { Text(if (showDiagnostic) "收起诊断" else "运行诊断") }
            if (showDiagnostic) Text(diagnostic, fontSize = 11.sp, color = CapabilityMuted)
        }
    }
    if (showConsent) {
        AlertDialog(onDismissRequest = { showConsent = false }, title = { Text("允许角色看见手机屏幕？") },
            text = { Text("同意后，若启用自主观察，角色可以自行获取当前单帧屏幕，无需逐次确认，也不会持续录像。画面可能包含个人信息，获准后会发送给你选择的识图模型，并非全程只在本机处理；锁屏、Android 自身保护的画面和你亲自排除的 App 可能无法截图。每次查看时会显示通知或状态提示，关闭自主观察或撤销授权后不再读取。返回邀请默认只等你点击；只有再单独开启「允许角色直接切回露露机」，角色才能主动把露露机带到前台，可随时关闭。") },
            confirmButton = { TextButton(onClick = {
                com.jiacimu.lulu.system.ScreenDisclosureHistory.commit(prefs, LuluScreenAwareness.CONSENT, true)
                consent = true
                showConsent = false
            }) { Text("同意开启") } },
            dismissButton = { TextButton(onClick = { showConsent = false }) { Text("取消") } })
    }
}


@Composable
private fun BackgroundLocationPermissionCard(refreshKey: Int) {
    val context = LocalContext.current
    val revision by HomeLocationAwareness.revisions.collectAsState()
    var permissionRevision by remember { mutableIntStateOf(0) }
    val background = remember(refreshKey, permissionRevision) { LuluLocationProvider.backgroundAllowed(context) }
    val legacy = remember(refreshKey, revision) { HomeLocationAwareness.settings(context).enabled }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionRevision++ }
    Surface(shape = RoundedCornerShape(18.dp), color = CapabilityCard, border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable {
                if (!LuluLocationProvider.preciseAllowed(context)) {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
                } else if (Build.VERSION.SDK_INT == 29) launcher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                else runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
            }, verticalAlignment = Alignment.CenterVertically) {
                Text("后台定位", Modifier.weight(1f), color = CapabilityInk)
                Text(if (background) "已授权" else "去授权", color = CapabilityMuted, fontSize = 12.sp)
                Icon(Icons.Outlined.ChevronRight, null, tint = CapabilityMuted)
            }
            // Preserve previously saved reference data and allow old users to stop the optional monitor.
            if (legacy) TextButton(onClick = { HomeLocationAwareness.setEnabled(context, false) }) { Text("关闭旧版出入感知") }
        }
    }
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
    var webMode by remember(revision) { mutableStateOf(!enabled || LuluAmapLocation.webMode(context)) }
    var consent by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(!enabled) }
    var notice by remember { mutableStateOf("") }
    var inspectionExpanded by remember { mutableStateOf(false) }
    var inspectionClock by remember { mutableIntStateOf(0) }
    val roles by MigratedDomainStores.characters.settings.collectAsState()
    val reads by com.jiacimu.lulu.data.UserDevicePerception.locationReadChecks.collectAsState()
    LaunchedEffect(inspectionExpanded) {
        while (inspectionExpanded) { kotlinx.coroutines.delay(5_000); inspectionClock++ }
    }
    val sample = remember(status, revision, inspectionClock, testing) { LuluAmapLocation.inspection(context) }
    Surface(shape = RoundedCornerShape(16.dp), color = CapabilityCard, border = BorderStroke(1.dp, CapabilityBorder)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("高德地图定位", fontWeight = FontWeight.SemiBold, color = CapabilityInk)
                    Text(if (enabled) (if (LuluAmapLocation.webMode(context)) "已启用 · Web 服务" else "已启用 · Android SDK") else "未配置", color = CapabilityMuted, fontSize = 12.sp)
                }
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = CapabilityMuted)
            }
            if (expanded) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f), enabled = !testing, onClick = { webMode = true }) {
                    Text(if (webMode) "✓ Web 服务" else "Web 服务")
                }
                OutlinedButton(modifier = Modifier.weight(1f), enabled = !testing, onClick = { webMode = false }) {
                    Text(if (!webMode) "✓ Android SDK" else "Android SDK")
                }
            }
            if (!webMode) SelectionContainer {
                Column {
                    Text("包名：${context.packageName}", fontSize = 12.sp)
                    Text("SHA-1：${sha1.ifBlank { "读取失败" }}", fontSize = 12.sp)
                }
            }
            TextButton(onClick = { runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.amap.com/dev/key/app")))
            } }) { Text("申请 Key") }
            OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                label = { Text(if (webMode) "Web 服务 Key" else "Android SDK Key") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = draft.isNotBlank() && !testing, onClick = { consent = true }) { Text("保存并启用") }
                if (enabled) TextButton(onClick = {
                    HomeLocationAwareness.setEnabled(context, false)
                    LuluAmapLocation.disable(context)
                    draft = ""
                    notice = "已关闭高德定位"
                }) { Text("关闭并删除 Key") }
            }
            OutlinedButton(enabled = enabled && !testing, modifier = Modifier.fillMaxWidth(), onClick = {
                testing = true
                scope.launch {
                    try {
                        val fix = LuluLocationProvider.freshLocation(context)
                        notice = if (fix == null) "本次定位失败" else if (LuluAmapLocation.readableAddress(fix).isBlank()) "已获取坐标，地址未解析" else "已获取角色可读地址"
                        inspectionExpanded = true
                        inspectionClock++
                    } finally { testing = false }
                }
            }) { Text(if (testing) "测试定位中…" else "测试高德定位") }
            }
            Text(status, color = CapabilityMuted, fontSize = 12.sp)
            if (enabled && LuluAmapLocation.webMode(context)) {
                val navigation = remember(revision) { LuluAmapLocation.navigationEnabled(context) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("周边搜索与步行路线", fontWeight = FontWeight.Medium)
                        Text("允许获位置授权的角色按需向高德提交当前位置或保存地点坐标、搜索词与路线目的地。", fontSize = 12.sp, color = CapabilityMuted)
                    }
                    androidx.compose.material3.Switch(checked = navigation, onCheckedChange = {
                        runCatching { LuluAmapLocation.setNavigationEnabled(context, it) }
                            .onFailure { notice = "地图查询授权保存失败" }
                    })
                }
            }
            if (enabled) {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { inspectionExpanded = !inspectionExpanded },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("定位检验", Modifier.weight(1f), fontWeight = FontWeight.Medium, color = CapabilityInk)
                    Text(if (sample?.fresh == true) "查看结果" else "待检验", fontSize = 12.sp, color = CapabilityMuted)
                    Icon(if (inspectionExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = CapabilityMuted)
                }
                if (inspectionExpanded) {
                    OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
                        testing = true
                        scope.launch {
                            try {
                                val fix = LuluLocationProvider.freshLocation(context)
                                notice = if (fix == null) "本次定位失败" else if (LuluAmapLocation.readableAddress(fix).isBlank()) "已获取坐标，地址未解析" else "已获取角色可读地址"
                                inspectionClock++
                            } finally { testing = false }
                        }
                    }) { Text(if (testing) "正在检验…" else "重新定位") }
                    val global = com.jiacimu.lulu.data.RoleDeviceGrants.locationGlobal(context)
                    val current = LuluAmapLocation.inspection(context)
                    if (current == null) Text("没有可查看的有效定位结果", fontSize = 12.sp, color = CapabilityMuted)
                    else SelectionContainer {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(if (current.fresh) "本次地址" else "上次地址（已过期）", fontSize = 12.sp, color = CapabilityMuted)
                            Text(current.address.ifBlank { listOf(current.area, current.street).filter(String::isNotBlank).joinToString("，") }
                                .ifBlank { "高德未返回地址，仅有坐标" }, color = CapabilityInk, fontWeight = FontWeight.Medium)
                            Text("经纬度（WGS84）：%.6f, %.6f".format(java.util.Locale.US, current.location.latitude, current.location.longitude), fontSize = 12.sp)
                            Text("精度约 ${current.location.accuracy.toInt()} 米 · " +
                                Instant.ofEpochMilli(current.location.time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")), fontSize = 12.sp, color = CapabilityMuted)
                            Text("角色可读地址：" + if (!current.fresh) "定位已过期" else LuluAmapLocation.readableAddress(current.location).ifBlank { "无高德地址" }, fontSize = 12.sp, color = CapabilityMuted)
                        }
                    }
                    HorizontalDivider(color = CapabilityBorder)
                    Text("角色定位工具授权检验", fontWeight = FontWeight.SemiBold, color = CapabilityInk)
                    Text("全局按需定位：${if (global) "已开启" else "已关闭"}", fontSize = 12.sp, color = CapabilityMuted)
                    roles.values.filterNot { it.characterId.startsWith("resident:") }.forEach { role ->
                        val allowed = com.jiacimu.lulu.data.UserDevicePerception.locationObservationAllowed(context, role.characterId)
                        val read = reads[role.characterId]
                        Text(role.displayName + " · " + if (!allowed) "未授权" else if (read == null) "已授权，尚无本次运行的感知记录"
                            else "${read.outcome} · " + read.assembledAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss")) +
                                (read.sampleAt?.let { "（定位 " + Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "）" } ?: ""),
                            fontSize = 12.sp, color = CapabilityMuted)
                    }
                }
            }
            if (notice.isNotBlank()) Text(notice, color = CapabilityMuted, fontSize = 12.sp)
        }
    }
    if (consent) AlertDialog(onDismissRequest = { consent = false },
        title = { Text(if (webMode) "授权高德 Web 地址服务" else "授权高德定位 SDK") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (webMode) "使用手机定位获取坐标，并通过 HTTPS 将坐标和 Web 服务 Key 发送给高德开放平台进行坐标转换及地址解析。不启动高德定位 SDK。可随时关闭并删除 Key 或撤回系统定位权限。" else "高德开放平台定位 SDK（北京高德图强科技有限公司）用于定位与地址识别；可能处理精确/粗略位置、GNSS、Wi-Fi、基站、IP、传感器、设备及应用信息和设备标识。数据可能由高德服务处理，并非仅本地。可在此关闭并删除 Key 或撤回系统定位权限。")
                TextButton(onClick = { runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://lbs.amap.com/pages/privacy/")))
                } }) { Text("阅读高德开放平台隐私权政策") }
            }
        }, confirmButton = { TextButton(onClick = {
            runCatching {
                LuluAmapLocation.configure(context, draft, webMode)
                HomeLocationAwareness.setEnabled(context, false)
            }.onSuccess { draft = ""; notice = "已启用高德" }
                .onFailure { notice = "Key 保存失败，请检查格式" }
            consent = false
        }) { Text("同意并启用") } },
        dismissButton = { TextButton(onClick = { consent = false }) { Text("取消") } })
}
