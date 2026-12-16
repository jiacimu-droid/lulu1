package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.ToolDecision
import com.jiacimu.lulu.ai.archiveIdFor

@Composable
internal fun OptionalModelRolesSettings() {
    val store = LuluAiServices.connectionStore
    val library by store.library.collectAsState()
    var choosing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val fallbackId = library.archiveIdFor(ModelUsage.Sleep)
    val fallback = library.archives.firstOrNull { it.id == fallbackId }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("默认兜底模型", style = MaterialTheme.typography.titleMedium)
                Text(fallback?.let(store::archiveLabel) ?: "尚未选择",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { choosing = true; error = "" }) { Text("更换") }
        }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }

    ToolDecisionSettings()

    if (choosing) {
        ModelArchivePickerSheet(
            title = "默认兜底模型",
            selectedArchiveId = fallbackId,
            onSelect = { id ->
                runCatching { store.selectArchive(id) }
                    .onSuccess { error = ""; choosing = false }
                    .onFailure { error = it.message ?: "模型选择失败"; choosing = false }
            },
            onDismiss = { choosing = false },
            accent = Color(0xFF292929),
            background = Color.White,
            ink = Color(0xFF1D1D1F),
            muted = Color(0xFF7A7A7E),
            border = Color(0xFFE7E7E7),
        )
    }
}

@Composable
private fun ToolDecisionSettings() {
    val context = LocalContext.current
    val library by LuluAiServices.connectionStore.library.collectAsState()
    val configurations = remember(library.configurations) { ToolDecision.availableConfigurations(library) }
    var selectedId by remember(context) { mutableStateOf(ToolDecision.configurationId(context)) }
    val selected = configurations.firstOrNull { it.id == selectedId }
    var selectedModel by remember(context, selectedId) { mutableStateOf(ToolDecision.selectedModel(context, selectedId)) }
    var choosingModelFor by remember { mutableStateOf<String?>(null) }
    var enabled by remember(context) { mutableStateOf(ToolDecision.enabled(context)) }
    var choosing by remember { mutableStateOf(false) }
    var enableAfterPick by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("工具 Decision", style = MaterialTheme.typography.titleMedium)
                Text(selectedModel.label, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled && selected != null, onCheckedChange = {
                if (it && selected == null) {
                    enableAfterPick = true
                    choosing = true
                } else {
                    ToolDecision.setEnabled(context, it)
                    enabled = it
                }
            })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(selected?.name ?: "尚未选择 Google API 配置",
                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { enableAfterPick = false; choosing = true; error = "" }) { Text("选择配置") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("筛选工具与关注事项", modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(enabled = selected != null, onClick = { choosingModelFor = selected?.id }) { Text("更换模型") }
            TextButton(onClick = { showDetails = true }) { Text("说明") }
        }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }

    choosingModelFor?.let { configId ->
        AlertDialog(
            onDismissRequest = { choosingModelFor = null },
            title = { Text("选择工具 Decision 模型") },
            text = {
                Column {
                    Text("沿用这个 Google API 配置，不会更改主回复模型。Decision 2 能否使用取决于该配置的权限和配额；失败时仍由主模型处理。")
                    ToolDecision.DecisionModel.entries.forEach { model ->
                        TextButton(onClick = {
                            runCatching { ToolDecision.setSelectedModel(context, configId, model) }
                                .onSuccess { selectedModel = model; error = "" }
                                .onFailure { error = it.message ?: "模型选择未保存" }
                            choosingModelFor = null
                        }) { Text(if (model == selectedModel) "${model.label}（当前）" else model.label) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosingModelFor = null }) { Text("关闭") } },
        )
    }

    if (showDetails) AlertDialog(
        onDismissRequest = { showDetails = false },
        title = { Text("工具 Decision 说明") },
        text = { Text("开启后，角色核心人设、关系、近期对话、上次记录的情绪心声、未完成责任、想法及简短经验/习惯线索会发送给 Google，用于判断本轮候选工具（≥35%，最多10项）、值得关注的私人事项及可选背景资料。实际工具经验继续记录并按需召回；另提供近期工具名称、执行状态及时间和独玩记录，不发送原始工具结果。不发送完整记忆库、世界书、图片或原始设备日志；关闭、未配置或请求失败时恢复原工具及背景材料。控制台可查看入选概率和用量。", modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall) },
        confirmButton = { TextButton(onClick = { showDetails = false }) { Text("关闭") } },
    )

    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("选择 Google API 配置") },
        text = {
            if (configurations.isEmpty()) Text("请先在本页保存带有 Google AI Studio 密钥的 Google 配置。")
            else Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                configurations.forEach { configuration ->
                    TextButton(onClick = {
                        runCatching { ToolDecision.setConfigurationId(context, configuration.id) }
                            .onSuccess {
                                selectedId = configuration.id
                                if (enableAfterPick) {
                                    ToolDecision.setEnabled(context, true)
                                    enabled = true
                                }
                            }
                            .onFailure { error = it.message ?: "配置选择失败" }
                        choosing = false
                    }) { Text(configuration.name) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choosing = false }) { Text("关闭") } },
    )
}

