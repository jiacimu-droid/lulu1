package com.jiacimu.lulu

import androidx.compose.ui.text.font.FontWeight

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.CharacterDevelopmentStore
import com.jiacimu.lulu.data.CharacterLearningLedger
import com.jiacimu.lulu.data.CharacterLearningAgenda
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.RoleDeviceGrants
import java.time.ZoneId
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter

@Composable
internal fun CharacterExecutionSettings(characterId: String) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    var gigRefresh by remember(characterId) { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("操作授权", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        val permissionGroups = listOf(
            "后台虚拟屏幕" to listOf(
                "screen" to "允许自主操作虚拟屏幕",
            ),
            "设备能力" to listOf(
                "device_read" to "读取设备状态",
                "camera_look" to "允许主动查看前置与后置摄像头",
                "location" to "位置感知",
                "strict_mode" to "强制模式",
                "alarm" to "设置闹钟",
                "media" to "控制手机音乐与媒体音量",
            ),
            "自主接单" to listOf(
                "gig_work" to "自主接单",
            ),
            "日程与所行" to listOf(
                SelfTodoRoleRead.WATCH_KEY to "持续关注自序·所行与每日时间表",
            ),
            "其他能力" to listOf(
                RoleDeviceGrants.HEALTH to "读取健康数据",
                "cloud" to "提交云端任务",
            ),
        )
        permissionGroups.forEachIndexed { groupIndex, (groupTitle, permissions) ->
            if (groupIndex > 0) HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            Text(groupTitle, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 5.dp, bottom = 2.dp))
            permissions.forEach { (key, title) ->
                var allowed by remember(characterId, key) {
                    mutableStateOf(when (key) {
                        "location", "strict_mode", RoleDeviceGrants.HEALTH -> RoleDeviceGrants.allowed(context, characterId, key)
                        SelfTodoRoleRead.WATCH_KEY -> SelfTodoRoleRead.isContinuousWatchEnabled(context, characterId)
                        else -> prefs.getBoolean("$characterId:$key", false)
                    })
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(title, modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = allowed, onCheckedChange = { next ->
                        val saved = if (key in setOf("location", "strict_mode", RoleDeviceGrants.HEALTH))
                            RoleDeviceGrants.set(context, characterId, key, next)
                            else if (key == "screen")
                                com.jiacimu.lulu.system.ScreenDisclosureHistory.commit(prefs, "$characterId:$key", next)
                            else if (key == "media")
                                com.jiacimu.lulu.data.PhoneMediaGrant.set(context, characterId, next)
                            else prefs.edit().putBoolean("$characterId:$key", next).commit()
                        if (saved) {
                            allowed = next
                            if (key == "camera_look") {
                                if (!next) LuluCameraLook.revoke(context, characterId)
                                else if (!LuluCameraLook.systemGranted(context))
                                    cameraPermission.launch(android.Manifest.permission.CAMERA)
                            }
                            if (key == "gig_work") gigRefresh++
                        }
                    })
                }
                if (key == "camera_look") Text("仅授权当前角色。允许角色主动查看单帧，或拍摄照片发送到与你的私聊；仍需 Android 相机权限。露露机前台自动取景，使用其他 App 时需点击相机邀请。关闭即撤回。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (key == SelfTodoRoleRead.WATCH_KEY) Text("开启后，角色每轮都会自动看到你今天的每日时间表与自序·所行进度，持续督促和关心；关闭后不再每轮注入，只在需要时按需查看或写入。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        val gigEnabled = remember(characterId, gigRefresh) {
            prefs.getBoolean(characterId + ":gig_work", false)
        }
        if (gigEnabled) {
            Text("接单项目簿", style = MaterialTheme.typography.titleSmall)
            val projects = remember(characterId, gigRefresh) {
                com.jiacimu.lulu.data.GigWorkLedger.listProjects(context, characterId)
            }
            if (projects.isEmpty()) Text("还没有真实记录的接单机会", style = MaterialTheme.typography.bodySmall)
            projects.forEach { project ->
                val id = project.optString("id")
                val estimate = project.optJSONObject("costEstimate")
                var received by remember(characterId, id) { mutableStateOf("") }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(project.optString("title"), style = MaterialTheme.typography.titleSmall)
                    Text("状态：" + project.optString("state") +
                        " · 预估模型费：" + (estimate?.optLong("estimatedModelCents", 0) ?: 0) + "分" +
                        " · 预估余额：" + (estimate?.optLong("estimatedBalanceCents", 0) ?: 0) + "分",
                        style = MaterialTheme.typography.bodySmall)
                    Text(if (project.optBoolean("sourceEvidenceLinked"))
                        "来源线索关联了角色实际工具回执（仍需核对需求是否有效）"
                        else "来源未关联工具回执，请先打开原网站核对",
                        style = MaterialTheme.typography.bodySmall)
                    if (estimate?.optBoolean("overModelBudget") == true)
                        Text("注意：预计模型费用超过此项目的估算预算，批准前请重新核算。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(project.optString("sourceUrl"))))
                        }
                    }) { Text("查看原始需求") }
                    if (!project.optBoolean("paymentConfirmedByOwner")) {
                        Row {
                            TextButton(onClick = {
                                if (com.jiacimu.lulu.data.GigWorkLedger.ownerDecision(context, characterId, id, true))
                                    gigRefresh++
                            }) { Text(if (project.optBoolean("ownerApproved")) "已批准准备工作" else "批准准备工作") }
                            TextButton(onClick = {
                                if (com.jiacimu.lulu.data.GigWorkLedger.ownerDecision(context, characterId, id, false))
                                    gigRefresh++
                            }) { Text("暂停") }
                        }
                        if (project.optBoolean("ownerApproved")) {
                            OutlinedTextField(value = received, onValueChange = { received = it },
                                label = { Text("实际到账金额（元）") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true)
                            val cents = received.trim().toBigDecimalOrNull()
                                ?.takeIf { it > java.math.BigDecimal.ZERO && it.scale() <= 2 }
                                ?.multiply(java.math.BigDecimal(100))
                                ?.takeIf { it <= java.math.BigDecimal(100000000) }
                                ?.toLong()
                            TextButton(enabled = cents != null, onClick = {
                                if (cents != null &&
                                    com.jiacimu.lulu.data.GigWorkLedger.ownerConfirmReceipt(
                                        context, characterId, id, cents)) {
                                    received = ""
                                    gigRefresh++
                                }
                            }) { Text("我确认这笔钱已实际到账") }
                        }
                    } else {
                        Text("主人确认到账：" + project.optLong("receivedCents") + "分",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        val exactAlarmGranted = remember { mutableStateOf(com.jiacimu.lulu.system.LuluAlarmSystem.canScheduleExact()) }
        val fullScreenGranted = remember { mutableStateOf(android.os.Build.VERSION.SDK_INT < 34 ||
            context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()) }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    exactAlarmGranted.value = com.jiacimu.lulu.system.LuluAlarmSystem.canScheduleExact()
                    fullScreenGranted.value = android.os.Build.VERSION.SDK_INT < 34 ||
                        context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(if (exactAlarmGranted.value) "精确闹钟权限已开启" else "精确闹钟权限未开启：仅能尝试非精确提醒",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            android.net.Uri.parse("package:" + context.packageName),
                        ))
                    }
                    exactAlarmGranted.value = com.jiacimu.lulu.system.LuluAlarmSystem.canScheduleExact()
                }) { Text("授权") }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(if (fullScreenGranted.value) "锁屏来电全屏已开启" else "锁屏来电仅显示通知",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    runCatching { context.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        android.net.Uri.parse("package:" + context.packageName))) }
                }) { Text("设置") }
            }
        }
        var wakeMusic by remember(characterId) { mutableStateOf(prefs.getBoolean("$characterId:wake_music_enabled", false)) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("允许角色自主选择音乐叫醒", modifier = Modifier.weight(1f))
            Switch(checked = wakeMusic, onCheckedChange = { next ->
                if (prefs.edit().putBoolean("$characterId:wake_music_enabled", next).commit()) {
                    wakeMusic = next
                }
            })
        }
        CharacterVoiceWakeSettings(characterId)
        CharacterMusicSensingSettings(characterId)
        var packages by remember(characterId) { mutableStateOf(prefs.getString("$characterId:notification_packages", "").orEmpty()) }
        // Non-critical notification filters: avoid synchronous disk writes on each IME keystroke.
        OutlinedTextField(packages, { next ->
            packages = next
            prefs.edit().putString("$characterId:notification_packages", next).apply()
        }, label = { Text("重要通知的 App 包名，逗号分隔") },
            modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible())



    }
}

/** Research limits belong to companionship; exploration records remain separately accessible. */
@Composable
internal fun CharacterLearningSettings(characterId: String, showControls: Boolean = true, showHistory: Boolean = true) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE) }
    var limit by remember(characterId) { mutableIntStateOf(prefs.getInt("$characterId:learning_daily_limit", 5).coerceIn(0, 30)) }
    val revision by CharacterLearningAgenda.revisions.collectAsState()
    val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
    val learnedRevision by CharacterLearningLedger.revisions.collectAsState()
    val today by produceState(java.time.LocalDate.now(), characterId) {
        while (true) {
            value = java.time.LocalDate.now()
            kotlinx.coroutines.delay(30_000L)
        }
    }
    val budget = remember(characterId, revision, limit, today) { CharacterLearningAgenda.budget(characterId) }
    val goals = remember(characterId, revision, timelineRevision) {
        CharacterLearningAgenda.goals(characterId).filter { it.optString("status") != "dropped" }
    }
    val actualSteps = remember(characterId, timelineRevision) {
        SharedExperienceTimeline.recentEvents(characterId, 200)
            .asSequence().filter { event ->
                event.source.startsWith("learning-material:") ||
                    event.source.startsWith("learning-search:") ||
                    event.source.startsWith("learning-practice:") ||
                    event.source.startsWith("learning-review:")
            }.sortedByDescending { it.occurredAt }.take(4).toList()
    }
    val insights = remember(characterId, learnedRevision, timelineRevision) {
        CharacterLearningLedger.listInsights(characterId)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showControls) {
        Text("专项学习额度", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text("仅限制专项学习的研究、理解、练习与复查；普通网页搜索和虚拟手机浏览不扣此额度。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        var quotaOpen by remember(characterId) { mutableStateOf(false) }
        TextButton(onClick = { quotaOpen = !quotaOpen }) {
            Text(if (quotaOpen) "收起额度设置" else "设置学习调用额度")
        }
        if (quotaOpen) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("每天最多 $limit 次专项学习", Modifier.weight(1f))
                TextButton(enabled = limit > 0, onClick = {
                    limit--; prefs.edit().putInt("$characterId:learning_daily_limit", limit).commit()
                }) { Text("−") }
                TextButton(enabled = limit < 30, onClick = {
                    limit++; prefs.edit().putInt("$characterId:learning_daily_limit", limit).commit()
                }) { Text("+") }
            }
            Text("今日专项学习已用 ${budget.used} 次 · 剩余 ${budget.remaining} 次",
                style = MaterialTheme.typography.bodySmall)
        }
        }
        if (showControls && showHistory) HorizontalDivider()
        if (showHistory) {
        Text("自己想改进的事 · ${goals.size}", style = MaterialTheme.typography.titleSmall)
        goals.take(4).forEach { goal ->
            val stage = when (goal.optString("status")) {
                "planned" -> "准备了解"
                "running" -> "正在学习"
                "research" -> "已读，待理解"
                "practice" -> CharacterLearningAgenda.understandingLabel(goal)
                "failed" -> "上次失败"
                "paused" -> "暂缓"
                else -> "待继续"
            }
            Text("${goal.optString("topic")} · $stage", style = MaterialTheme.typography.bodySmall)
            goal.optString("error").takeIf(String::isNotBlank)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
        }
        if (goals.isEmpty()) Text("暂无", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        Text("真实探索与尝试", style = MaterialTheme.typography.titleSmall)
        actualSteps.forEach { event ->
            val time = event.occurredAt.atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("M/d HH:mm"))
            Text("$time · ${event.channel}", style = MaterialTheme.typography.bodySmall)
        }
        if (actualSteps.isEmpty()) Text("暂无真实执行记录",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("有效理解 · ${insights.size}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
