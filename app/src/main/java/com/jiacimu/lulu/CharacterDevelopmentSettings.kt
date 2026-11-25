package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.*
import com.jiacimu.lulu.design.LuluColors

/** Shows the exact effective adaptations read by CharacterRuntime, grouped with personality. */
@Composable
internal fun CharacterDevelopmentSettings(characterId: String) {
    val revision by CharacterDevelopmentStore.revisions.collectAsState()
    val reflectionRevision by CharacterDevelopmentRuntime.revisions.collectAsState()
    val evidenceRevision by SharedExperienceTimeline.revisions.collectAsState()
    val settings by MigratedDomainStores.characters.settings.collectAsState()
    val profiles by CharacterLifeStore.states.collectAsState()
    val current = remember(characterId, revision, evidenceRevision, settings, profiles) {
        CharacterDevelopmentStore.active(characterId)
    }
    val history = remember(characterId, revision) { CharacterDevelopmentStore.history(characterId) }
    var historyOpen by remember(characterId) { mutableStateOf(false) }
    var permissionsOpen by remember(characterId) { mutableStateOf(false) }
    val evolved = current.filter { it.selfRevisionReason.isNotBlank() }
    val evolutionHistory = history.filter { it.selfRevisionReason.isNotBlank() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("人格进化", fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
        Text("现行自主修订 ${evolved.size} 项 · 历史修订 ${evolutionHistory.size} 次",
            color = LuluColors.Muted, fontSize = 13.sp)
        Text("这些修订直接参与统一人格输入；初始身份与用户设定保持原样。",
            color = LuluColors.Muted, fontSize = 12.sp)
        val lastReflection = remember(characterId, reflectionRevision) {
            CharacterDevelopmentRuntime.lastStatus(characterId)
        }
        if (lastReflection.isNotBlank())
            Text("最近复盘：$lastReflection", color = LuluColors.Muted, fontSize = 12.sp)
        var feedbackOpen by remember(characterId) { mutableStateOf(false) }
        TextButton(onClick = { feedbackOpen = !feedbackOpen }) {
            Text(if (feedbackOpen) "收起互动评价" else "查看互动评价")
        }
        if (feedbackOpen) {
            val feedback = remember(characterId, evidenceRevision) {
                SharedExperienceTimeline.eventsByIdPrefix(characterId, "persona-feedback:")
                    .sortedByDescending { it.occurredAt }.take(12)
            }
            if (feedback.isEmpty()) Text("暂无评价；长按私聊中的角色回复即可点赞或点踩。", fontSize = 12.sp, color = LuluColors.Muted)
            feedback.forEach { event ->
                Text(recordTime(event.occurredAt), color = LuluColors.Muted, fontSize = 11.sp)
                Text(event.content, fontSize = 13.sp)
                HorizontalDivider(color = LuluColors.Border)
            }
        }
        TextButton(onClick = { permissionsOpen = !permissionsOpen }) {
            Text(if (permissionsOpen) "收起自主修订权限" else "管理自主修订权限")
        }
        if (permissionsOpen) {
            Text("关闭某领域只冻结后续自主修改，已生效的变化可在详情撤回。", fontSize = 12.sp, color = LuluColors.Muted)
            CharacterDevelopmentStore.evolutionKinds.forEach { kind ->
                val allowed = remember(characterId, revision, kind) { CharacterDevelopmentStore.evolutionAllowed(characterId, kind) }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(kind.label, modifier = Modifier.weight(1f), fontSize = 14.sp)
                    Switch(checked = allowed, onCheckedChange = { CharacterDevelopmentStore.setEvolutionAllowed(characterId, kind, it) })
                }
            }
            Text("核心身份、用户明确设定及权限始终受保护。", fontSize = 12.sp, color = LuluColors.Muted)
        }
        if (evolved.isEmpty()) Text("尚无人格自主修订生效；有真实经历支持时才会改变。", color = LuluColors.Muted, fontSize = 13.sp)
        evolved.sortedByDescending { it.createdAt }.forEach { record ->
            var details by remember(record.id) { mutableStateOf(false) }
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${record.kind.label} · v${record.version} · 已进入人格", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                    Text(record.content, fontSize = 14.sp, lineHeight = 22.sp)
                    Text(recordTime(record.createdAt), fontSize = 11.sp, color = LuluColors.Muted)
                    TextButton(onClick = { details = !details }) { Text(if (details) "收起修订详情" else "查看修改前后、原因与证据") }
                    if (details) {
                        val previous = history.filter { it.slot == record.slot && it.version < record.version }.maxByOrNull { it.version }
                        Text("修改前：${previous?.content ?: "此主题没有独立成长设定"}", fontSize = 13.sp)
                        Text("修改后：${record.content}", fontSize = 13.sp)
                        Text("角色自述原因：${record.selfRevisionReason}", fontSize = 13.sp)
                        CharacterEvidenceDetails(characterId, record.evidence.keys, showInfluences = false)
                        Text("已写入人格不代表后续实际行为已经验证。", fontSize = 11.sp, color = LuluColors.Muted)
                        TextButton(onClick = { CharacterDevelopmentStore.retire(characterId, record.id) }) {
                            Text("撤回这次人格变化", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = LuluColors.Border)
        Text("经历形成的倾向", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        if (current.isEmpty()) Text("还没有形成持续的变化", color = LuluColors.Muted, fontSize = 13.sp)
        current.filter { it.selfRevisionReason.isBlank() }.groupBy { it.kind }.forEach { (kind, records) ->
            Text(kind.label, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            records.forEach { record ->
                var expanded by remember(record.id) { mutableStateOf(false) }
                Text(record.content, fontSize = 14.sp, lineHeight = 23.sp)
                Text(if (record.maturity == DevelopmentMaturity.Established) "较稳定" else "逐渐形成中",
                    color = LuluColors.Muted, fontSize = 11.sp)
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起变化依据" else "查看变化依据") }
                if (expanded) {
                    CharacterEvidenceDetails(characterId, record.evidence.keys, showInfluences = false)
                    history.filter { it.kind == record.kind && it.slot == record.slot && it.id != record.id }
                        .sortedByDescending { it.version }.forEach { previous ->
                            Text("${recordTime(previous.createdAt)} · 过去的理解：${previous.content}",
                                fontSize = 12.sp, color = LuluColors.Muted)
                        }
                    TextButton(onClick = { CharacterDevelopmentStore.retire(characterId, record.id) }) {
                        Text("撤回这项变化", color = MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider(color = LuluColors.Border)
            }
        }
        val inactive = history.filter { row -> current.none { it.id == row.id } }
        if (inactive.isNotEmpty()) {
            TextButton(onClick = { historyOpen = !historyOpen }) { Text(if (historyOpen) "收起历史变化" else "历史变化") }
            if (historyOpen) inactive.sortedByDescending { it.createdAt }.forEach { record ->
                Text("${record.kind.label} · v${record.version} · ${recordTime(record.createdAt)} · 未生效", fontSize = 11.sp, color = LuluColors.Muted)
                Text(record.content, fontSize = 13.sp)
                if (record.selfRevisionReason.isNotBlank()) Text("自主修订原因：${record.selfRevisionReason}", fontSize = 12.sp, color = LuluColors.Muted)
            }
        }
    }
}
