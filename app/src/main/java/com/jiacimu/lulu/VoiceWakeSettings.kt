package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun VoiceWakeSettings() {
    val context = LocalContext.current
    val running by VoiceWakeService.running.collectAsState()
    val status by VoiceWakeService.status.collectAsState()
    val level by VoiceWakeService.level.collectAsState()
    val check by VoiceWakeService.check.collectAsState()
    val revisions by VoiceWakeConfig.changes.collectAsState()
    val targets = remember(revisions, running) { VoiceWakeConfig.targets(context) }
    val scope = rememberCoroutineScope()
    var wakeModel by remember { mutableStateOf(LocalWhisperModels.selectedForWake(context)) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var notice by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    fun start() {
        if (VoiceWakeConfig.targets(context).isEmpty()) { notice = "请先在角色个人页开启语音唤醒"; return }
        runCatching { ContextCompat.startForegroundService(context, Intent(context, VoiceWakeService::class.java)
            .setAction(VoiceWakeService.START)) }.onFailure { notice = "监听启动失败" }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notify = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (mic && notify) start() else notice = "麦克风或通知未授权"
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("语音唤醒", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(checked = running, enabled = !downloading, onCheckedChange = { next ->
                notice = ""
                if (!next) context.stopService(Intent(context, VoiceWakeService::class.java))
                else consent = true
            })
        }
        Text(status, style = MaterialTheme.typography.bodySmall)
        Text("监听模型", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LocalWhisperModels.Model.entries.forEach { model ->
                FilterChip(selected = wakeModel == model, enabled = !running && !downloading,
                    onClick = {
                        LocalWhisperModels.selectForWake(context, model)
                        wakeModel = model
                        notice = ""
                    }, label = { Text(if (model == LocalWhisperModels.Model.TINY) "Tiny · 快" else "Base · 准") })
            }
        }
        val installed = LocalWhisperModels.installedFile(context, wakeModel) != null
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${wakeModel.sizeLabel} · ${if (installed) "已下载" else "未下载"}",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (!installed) TextButton(enabled = !downloading && !running, onClick = {
                val model = wakeModel
                downloading = true
                progress = 0f
                notice = ""
                scope.launch {
                    try {
                        LocalWhisperModels.download(context, model) { done, total ->
                            withContext(Dispatchers.Main) {
                                progress = if (total > 0L) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                            }
                        }
                        notice = "模型已下载"
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { notice = "下载失败：${error.message.orEmpty()}" }
                    finally { downloading = false }
                }
            }) { Text(if (downloading) "下载中" else "下载模型") }
        }
        if (downloading) {
            if (progress > 0f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (targets.isEmpty()) Text("尚未授权角色", style = MaterialTheme.typography.bodySmall)
        else targets.forEach { target ->
            Text("${target.name} · ${target.phrase}", style = MaterialTheme.typography.bodySmall)
        }
        if (running) {
            Text("麦克风", style = MaterialTheme.typography.labelMedium)
            LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
            Text(check, style = MaterialTheme.typography.bodySmall)
        }
        if (notice.isNotBlank()) Text(notice, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }
        }) { Text(if (Settings.canDrawOverlays(context)) "悬浮窗已授权" else "悬浮窗授权") }
    }
    if (consent) AlertDialog(onDismissRequest = { consent = false },
        title = { Text("开启本地语音监听？") },
        text = { Text("待机时在本机处理麦克风声音，不上传非唤醒语音。仅在现场人员知情同意时开启，可随时停止。") },
        confirmButton = { TextButton(onClick = {
            consent = false
            val model = LocalWhisperModels.selectedForWake(context)
            if (LocalWhisperModels.installedFile(context, model) == null) notice = "未安装本地 Whisper 模型"
            else {
                val required = buildList {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (required.isEmpty()) start() else permissions.launch(required.toTypedArray())
            }
        }) { Text("开启") } }, dismissButton = { TextButton(onClick = { consent = false }) { Text("取消") } })
}

@Composable
internal fun CharacterVoiceWakeSettings(characterId: String) {
    val context = LocalContext.current
    var enabled by remember(characterId) { mutableStateOf(VoiceWakeConfig.allowed(context, characterId)) }
    var word by remember(characterId) { mutableStateOf(VoiceWakeConfig.phrase(context, characterId)) }
    var error by remember(characterId) { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("语音唤醒", Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = { next ->
            if (VoiceWakeConfig.save(context, characterId, word, next)) { enabled = next; error = "" }
            else error = "唤醒词需2–16字且不能重复"
        })
    }
    if (enabled || error.isNotBlank()) {
        OutlinedTextField(word, { word = it.take(32) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("唤醒词") })
        TextButton(onClick = {
            error = if (VoiceWakeConfig.save(context, characterId, word, enabled)) "" else "唤醒词无效或重复"
        }) { Text("保存") }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}
