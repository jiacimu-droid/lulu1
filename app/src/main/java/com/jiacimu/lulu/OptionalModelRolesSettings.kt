package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.ScopedModelSelections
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
    val store = LuluAiServices.connectionStore
    val library by store.library.collectAsState()
    val revision by ScopedModelSelections.changes.collectAsState()
    val archiveId = remember(library, revision) {
        ScopedModelSelections.selectedArchiveId(ScopedModelSelections.TOOL_DECISION, library)
    }
    val archive = library.archives.firstOrNull { it.id == archiveId }
    var enableAfterPick by remember { mutableStateOf(false) }
    var enabled by remember(context) { mutableStateOf(ToolDecision.enabled(context)) }
    var choosing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("工具 Decision", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(checked = enabled, onCheckedChange = {
                if (it && archive == null) {
                    enableAfterPick = true
                    choosing = true
                } else {
                    ToolDecision.setEnabled(context, it)
                    enabled = it
                }
            })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(archive?.let(store::archiveLabel) ?: "尚未选择 Jev 模型",
                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { enableAfterPick = false; choosing = true; error = "" }) { Text("选择模型") }
        }
        Text("开启后，私聊、普通电话和后台感知会把近期一句话及未完成责任、想继续做的事的简要信息发给所选 Jev，单独计费。角色随后决定用哪些工具。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }

    if (choosing) ModelArchivePickerSheet(
        title = "工具 Decision 模型",
        subtitle = "从 API 设置保存的 Jev 存档中选择。",
        selectedArchiveId = archiveId,
        jevOnly = true,
        onSelect = { id ->
            runCatching { ScopedModelSelections.select(ScopedModelSelections.TOOL_DECISION, id) }
                .onSuccess {
                    if (enableAfterPick) {
                        ToolDecision.setEnabled(context, true)
                        enabled = true
                    }
                    choosing = false
                }
                .onFailure { error = it.message ?: "模型选择失败"; choosing = false }
        },
        onDismiss = { choosing = false },
    )
}
