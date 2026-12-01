package com.jiacimu.lulu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import com.jiacimu.lulu.data.PureExpressionChannel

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
    PureExpressionChannelSettings()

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
    var enabled by remember(context) { mutableStateOf(ToolDecision.enabled(context)) }
    var choosing by remember { mutableStateOf(false) }
    var enableAfterPick by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("工具 Decision", style = MaterialTheme.typography.titleMedium)
                Text("Gemini Decision 1", style = MaterialTheme.typography.bodySmall)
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
        Text("开启后，角色核心人设、关系、近期对话、上次记录的情绪心声、未完成责任、想法及简短经验/习惯线索会发送给 Google，用于判断本轮候选工具（≥35%，最多10项）、值得关注的私人事项及可选背景资料。实际工具经验继续记录并按需召回；另提供近期工具名称、执行状态及时间和独玩记录，不发送原始工具结果。不发送完整记忆库、世界书、图片或原始设备日志；关闭、未配置或请求失败时恢复原工具及背景材料。控制台可查看入选概率和用量。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }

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

@Composable
private fun PureExpressionChannelSettings() {
    val context = LocalContext.current
    val enabled by PureExpressionChannel.enabledState.collectAsState()
    val traces by PureExpressionChannel.recentTraces.collectAsState()
    var showInspector by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf("") }
    LaunchedEffect(context) {
        PureExpressionChannel.isEnabled(context)
        PureExpressionChannel.traces(context)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("纯人话独立表达通道（A+B 架构）", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (enabled) "当前：路线 A+B（前额叶决策 + 零协议纯人话开口）"
                    else "当前：路线 A（去官僚单次直出，零额外耗时与费用）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = { PureExpressionChannel.setEnabled(context, it) },
            )
        }
        Text(
            "关闭时使用已清理防御提示词的路线 A 单次直出；开启后，私聊文本回复会再经一次不含工具协议/JSON审计词的「纯人话表达层」脱掉伪人腔和端着的感觉（保留全部事实、数字与承诺，失败自动回退初稿）。可随时切换做 A/B 实感对比。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showInspector = true; copiedNotice = "" }) {
                Text("查看 A/B 验收对照（${traces.size}）")
            }
            if (traces.isNotEmpty()) {
                TextButton(onClick = {
                    val report = PureExpressionChannel.exportReport(traces)
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Lulu A/B 验收对照", report))
                    copiedNotice = "已复制最近 ${traces.size} 条对照日志"
                }) { Text("复制对照") }
            }
        }
        if (copiedNotice.isNotBlank()) {
            Text(copiedNotice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }

    if (showInspector) AlertDialog(
        onDismissRequest = { showInspector = false },
        title = { Text("认知与表达 A/B 实况验收") },
        text = {
            Column(
                Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (traces.isEmpty()) {
                    Text(
                        "还没有记录。保持开关关闭聊几句，再打开开关聊几句，这里会逐条显示「前额叶初稿 vs 纯人话最终发出」、耗时、自然度评分变化，以及本轮实际命中的认知架构信号。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    traces.asReversed().forEach { item ->
                        Surface(
                            tonalElevation = 1.dp,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "${item.characterName} · ${item.mode} · ${item.at}",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Text(
                                    "${item.note}｜人机分 ${item.naturalnessBefore}→${item.naturalnessAfter}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (item.activeSignals.isNotEmpty()) {
                                    Text(
                                        "命中信号：${item.activeSignals.joinToString(" · ")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (item.userExcerpt.isNotBlank()) {
                                    Text("你：${item.userExcerpt}", style = MaterialTheme.typography.bodySmall)
                                }
                                Text(
                                    "初稿：${item.draftBubbles.joinToString(" / ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (item.appliedBroca) {
                                    Text(
                                        "纯人话：${item.finalBubbles.joinToString(" / ")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (traces.isNotEmpty()) {
                TextButton(onClick = { PureExpressionChannel.clearTraces(context) }) { Text("清空") }
            }
        },
        confirmButton = {
            TextButton(onClick = { showInspector = false }) { Text("关闭") }
        },
    )
}
