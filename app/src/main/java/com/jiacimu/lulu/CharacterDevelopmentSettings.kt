package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.*
import com.jiacimu.lulu.design.LuluColors

/** Controls belong to companionship; actual persona revisions are also visible from the persona tab. */
@Composable
internal fun CharacterDevelopmentSettings(characterId: String, showControls: Boolean = true, showHistory: Boolean = true,
    personaOnly: Boolean = false) {
    val revision by CharacterDevelopmentStore.revisions.collectAsState()
    val evidenceRevision by SharedExperienceTimeline.revisions.collectAsState()
    val profiles by CharacterLifeStore.states.collectAsState()
    val allowed = remember(characterId, revision) { CharacterDevelopmentStore.personaEditingAllowed(characterId) }
    val current = remember(characterId, revision, evidenceRevision, profiles) {
        CharacterDevelopmentStore.currentFieldRevisions(characterId).values.map { it.id }.toSet()
    }
    val history = remember(characterId, revision, personaOnly) { CharacterDevelopmentStore.history(characterId)
        .filter { it.personaField.isNotBlank() || (!personaOnly && it.selfRevisionReason.isNotBlank()) }
        .sortedByDescending { it.createdAt } }
    var expanded by remember(characterId) { mutableStateOf(false) }
    var scopeOpen by remember(characterId) { mutableStateOf(false) }
    var count by remember(characterId) { mutableIntStateOf(20) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showControls) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("允许角色自主修改人设", modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(checked = allowed, onCheckedChange = { CharacterDevelopmentStore.setPersonaEditingAllowed(characterId, it) })
        }
        if (allowed) {
            TextButton(onClick = { scopeOpen = !scopeOpen }) { Text(if (scopeOpen) "收起修改范围" else "修改范围") }
            if (scopeOpen) CharacterDevelopmentStore.revisableFields.values.distinct().forEach { kind ->
                val enabled = remember(characterId, revision, kind) { CharacterDevelopmentStore.evolutionAllowed(characterId, kind) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(kind.label, modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { CharacterDevelopmentStore.setEvolutionAllowed(characterId, kind, it) })
                }
            }
        }
        }
        if (showControls && showHistory) HorizontalDivider(color = LuluColors.Border)
        if (showHistory) {
        if (personaOnly) {
            Text("自主修改记录 · ${history.size} 次", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            val latest = history.firstOrNull()
            if (latest == null) {
                Text("还没有实际生效过的自主修改", color = LuluColors.Muted, fontSize = 13.sp)
            } else {
                val label = CharacterProfileSchema.fields.firstOrNull { it.key == latest.personaField }?.label ?: latest.kind.label
                Text("最近修改：$label · ${recordTime(latest.createdAt)}", fontSize = 13.sp)
                Text(if (latest.id in current) "当前生效" else "历史版本（当前不生效）", color = LuluColors.Muted, fontSize = 12.sp)
            }
        }
        if (!personaOnly || history.isNotEmpty()) TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起修改历史" else if (personaOnly) "查看全部修改记录" else "人格修改历史 · ${history.size}")
        }
        if (expanded) {
            if (history.isEmpty()) Text("暂无修改", color = LuluColors.Muted)
            history.take(count).forEach { record ->
                var detail by remember(record.id) { mutableStateOf(false) }
                val label = CharacterProfileSchema.fields.firstOrNull { it.key == record.personaField }?.label ?: record.kind.label
                Text("$label · ${recordTime(record.createdAt)}", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(if (record.id in current) "现行版本" else if (record.personaField.isBlank()) "旧版成长记录" else "历史版本", color = LuluColors.Muted, fontSize = 12.sp)
                Text(if (record.personaField.isNotBlank()) "修改后：${record.content}" else record.content, fontSize = 14.sp)
                TextButton(onClick = { detail = !detail }) { Text(if (detail) "收起详情" else "修改前后与依据") }
                if (detail) {
                    if (record.personaField.isNotBlank()) Text("修改前：${record.previousFieldValue.ifBlank { "未设定" }}", fontSize = 13.sp)
                    Text("原因：${record.selfRevisionReason}", fontSize = 13.sp)
                    CharacterEvidenceDetails(characterId, record.evidence.keys + record.counterEvidence.keys, showInfluences = false)
                    if (record.id in current) TextButton(onClick = { CharacterDevelopmentStore.retire(characterId, record.id) }) {
                        Text("撤回到用户原设定", color = MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider(color = LuluColors.Border)
            }
            if (history.size > count) TextButton(onClick = { count += 20 }) { Text("继续加载") }
        }
        }
    }
}
