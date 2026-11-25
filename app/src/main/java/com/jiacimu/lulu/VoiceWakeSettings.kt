package com.jiacimu.lulu

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.data.MigratedDomainStores

@Composable
internal fun VoiceWakeSettings() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("lulu_voice_wake", 0) }
    val conversations by MigratedDomainStores.chat.conversations.collectAsState()
    val roles by MigratedDomainStores.characters.settings.collectAsState()
    val candidates = conversations.filter { it.groupChat == null && roles.containsKey(it.characterId) }
    var selected by remember { mutableStateOf(prefs.getString("conversation", "").orEmpty()) }
    var phrase by remember { mutableStateOf(prefs.getString("phrase", "").orEmpty()) }
    var expanded by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val running by VoiceWakeService.running.collectAsState()
    val status by VoiceWakeService.status.collectAsState()
    val target = candidates.firstOrNull { it.id == selected }
    fun start() {
        prefs.edit().putString("conversation", selected).putString("phrase", phrase).apply()
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, VoiceWakeService::class.java)
                .setAction(VoiceWakeService.START).putExtra("conversation", selected).putExtra("phrase", phrase))
        }.onFailure { notice = "启动失败：${it.message.orEmpty()}" }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notify = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (mic && notify) start() else notice = "需要麦克风及可见通知权限"
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("角色语音唤醒", style = MaterialTheme.typography.titleMedium)
        Text("手动开启后在设备本地识别唤醒词，不上传待机语音。喊出名字后打开原角色语音窗口；通话时暂停唤醒监听。请仅在现场人员知情同意时开启。", style = MaterialTheme.typography.bodySmall)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = !running) {
                Text(target?.let { roles[it.characterId]?.displayName ?: it.title } ?: "选择唤醒角色")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                candidates.forEach { conversation ->
                    DropdownMenuItem(text = { Text(roles[conversation.characterId]?.displayName ?: conversation.title) },
                        onClick = {
                            selected = conversation.id
                            phrase = roles[conversation.characterId]?.displayName.orEmpty()
                            expanded = false
                        })
                }
            }
        }
        OutlinedTextField(phrase, { phrase = it.take(32) }, enabled = !running,
            label = { Text("自定义唤醒词") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text(status, style = MaterialTheme.typography.bodySmall)
        if (notice.isNotBlank()) Text(notice, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = running || (target != null && VoiceWakePolicy.normalize(phrase).length in 2..16), onClick = {
                notice = ""
                if (running) context.stopService(Intent(context, VoiceWakeService::class.java))
                else {
                    val model = LocalWhisperModels.selected(context)
                    if (LocalWhisperModels.installedFile(context, model) == null) {
                        notice = "请在下方语音转文字选择本地 Whisper 并下载模型"
                    } else {
                        val required = buildList {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                                add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        if (required.isEmpty()) start() else permissions.launch(required.toTypedArray())
                    }
                }
            }) { Text(if (running) "停止监听" else "开启监听") }
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }
                    .onFailure { notice = "系统不支持直接打开悬浮窗授权页" }
            }) { Text("悬浮窗授权") }
        }
        Text("其他 App 前台时，允许悬浮窗后尝试自动出现；系统拦截或锁屏时通过通知进入。不会在开机时自动录音。", style = MaterialTheme.typography.bodySmall)
    }
}
