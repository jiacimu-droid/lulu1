package com.jiacimu.lulu

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.design.LuluAlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Do not persist or put the key into saved UI state. Track changes made on other settings pages. */
@Composable
internal fun rememberVoiceSetting(name: String, fallback: String = ""): String {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE) }
    var value by remember(prefs, name, fallback) { mutableStateOf(prefs.getString(name, fallback).orEmpty()) }
    DisposableEffect(prefs, name, fallback) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == null || key == name) value = changed.getString(name, fallback).orEmpty()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = prefs.getString(name, fallback).orEmpty()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}

@Composable
internal fun ElevenLabsVoicePicker(
    title: String,
    apiKey: String,
    selectedId: String,
    onSelected: (String) -> Unit,
    inheritedLabel: String? = null,
) {
    val key = apiKey.trim()
    var voices by remember(key) { mutableStateOf<List<ElevenLabsVoice>?>(null) }
    var failure by remember(key) { mutableStateOf<String?>(null) }
    var loading by remember(key) { mutableStateOf(key.isNotBlank()) }
    var refresh by remember(key) { mutableIntStateOf(0) }
    var expanded by remember(key) { mutableStateOf(false) }
    var manual by remember(key) { mutableStateOf(false) }
    var draft by remember(key) { mutableStateOf("") }

    LaunchedEffect(key, refresh) {
        if (key.isBlank()) return@LaunchedEffect
        loading = true
        failure = null
        try {
            if (refresh == 0) delay(500) // Don't request variations while a key is being pasted/edited.
            voices = ElevenLabsVoiceCatalog.account.load(key, refresh = refresh > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = when ((e as? VoiceCatalogHttpError)?.status) {
                401, 403 -> "无法读取声线。请检查 API Key 和 Voices（声线读取）权限。"
                429 -> "读取声线过于频繁，请稍后重试。"
                else -> "声线列表暂时加载失败，请检查网络后重试。"
            }
        } finally {
            loading = false
        }
    }

    val selected = voices?.firstOrNull { it.id == selectedId }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(
                selected?.name ?: when {
                    selectedId.isNotBlank() -> "已设声线 · 点此更换"
                    inheritedLabel != null -> inheritedLabel
                    else -> "选择声线"
                },
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (key.isBlank()) {
            Text("配置 ElevenLabs API Key 后即可同步。", style = MaterialTheme.typography.bodySmall)
        } else if (loading && voices == null) {
            Text("正在同步声线…", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (expanded) {
        var query by remember { mutableStateOf("") }
        val filtered = remember(voices, query) {
            voices.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
        }
        val duplicateNames = remember(voices) { voices.orEmpty().groupingBy { it.name }.eachCount() }
        LuluAlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (key.isBlank()) Text("请先在语音设置填写 ElevenLabs API Key。")
                    if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    failure?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (!voices.isNullOrEmpty()) {
                        OutlinedTextField(query, { query = it }, label = { Text("搜索声线") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible())
                        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 240.dp)) {
                            items(filtered, key = { it.id }) { voice ->
                                ListItem(
                                    headlineContent = { Text(voice.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                    supportingContent = {
                                        val detail = listOfNotNull(
                                            voice.groupLabel.takeIf(String::isNotBlank),
                                            voice.id.takeLast(6).takeIf { (duplicateNames[voice.name] ?: 0) > 1 },
                                        ).joinToString(" · ")
                                        if (detail.isNotBlank()) Text(detail)
                                    },
                                    trailingContent = if (voice.id == selectedId) { { Text("已选") } } else null,
                                    modifier = Modifier.clickable(onClickLabel = "选择 ${voice.name}") {
                                        onSelected(voice.id)
                                        expanded = false
                                    }.heightIn(min = 48.dp),
                                )
                            }
                        }
                        if (filtered.isEmpty()) Text("没有匹配的声线。")
                    } else if (voices?.isEmpty() == true && !loading) {
                        Text("这个账号暂时没有可选声线。")
                    }
                    if (selectedId.isNotBlank() && selected == null) {
                        Text("已保留你原来选的声线。", style = MaterialTheme.typography.bodySmall)
                    }
                    if (inheritedLabel != null && selectedId.isNotBlank()) {
                        TextButton(onClick = { onSelected(""); expanded = false }) { Text(inheritedLabel) }
                    }
                    if (key.isNotBlank()) {
                        TextButton(onClick = { refresh++ }, enabled = !loading) {
                            Text(if (failure != null) "重试" else "刷新列表")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = false }) { Text("关闭") } },
            dismissButton = {
                TextButton(onClick = { draft = selectedId; expanded = false; manual = true }) { Text("手动输入") }
            },
        )
    }
    if (manual) {
        LuluAlertDialog(
            onDismissRequest = { manual = false },
            title = { Text("手动设置声线") },
            text = { OutlinedTextField(draft, { draft = it }, label = { Text("Voice ID") }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = { onSelected(draft.trim()); manual = false },
                    enabled = draft.trim().matches(Regex("[A-Za-z0-9_-]{1,128}"))) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { manual = false }) { Text("取消") } },
        )
    }
}
