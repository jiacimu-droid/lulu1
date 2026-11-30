package com.jiacimu.lulu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.CharacterLifeStore
import com.jiacimu.lulu.data.CharacterLearningLedger
import com.jiacimu.lulu.data.SharedExperienceTimeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Owner inspection of the real workshop and its existing learning references.
 * No model request, no simulated execution and no independent rule store. */
@Composable
internal fun RoleWorkshopReview(roleId: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val states by CharacterLifeStore.states.collectAsState()
    val learningRevision by CharacterLearningLedger.revisions.collectAsState()
    val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
    var report by remember(roleId) { mutableStateOf<JSONObject?>(null) }
    var catalogue by remember(roleId) { mutableStateOf<JSONObject?>(null) }
    var insights by remember(roleId) { mutableStateOf<Map<String,String>>(emptyMap()) }
    var error by remember(roleId) { mutableStateOf("") }
    var pending by remember(roleId) { mutableStateOf<Pair<String,String>?>(null) }
    var busy by remember(roleId) { mutableStateOf(false) }
    var refresh by remember(roleId) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)
    LaunchedEffect(roleId, states[roleId], learningRevision, timelineRevision, refresh) {
        busy = true
        val result = withContext(Dispatchers.IO) { runCatching {
            val list = CharacterLifeStore.executeWorkshop(roleId, JSONObject().put("op","list"))
            val audit = CharacterLifeStore.executeWorkshop(roleId, JSONObject().put("op","audit"))
            val rules = list.optJSONArray("rules")
            val text = (0 until (rules?.length() ?: 0)).mapNotNull { index ->
                val rule = rules?.optJSONObject(index) ?: return@mapNotNull null
                val id = rule.optString("learningEvidenceId")
                val value = if (id.isNotBlank()) CharacterLearningLedger.experienceApplicationReview(roleId, id)?.let {
                    if (it.withheldReason.isBlank()) it.insight else "已暂停提醒 · ${it.withheldReason}\n${it.insight}"
                }
                    else rule.optString("advice").takeIf(String::isNotBlank)
                value?.let { rule.optString("id") to it }
            }.toMap()
            Triple(list,audit,text)
        } }
        result.onSuccess { (list,audit,text) -> catalogue = list; report = audit; insights = text; error = "" }
            .onFailure { catalogue = null; report = null; error = it.message ?: "检查失败" }
        busy = false
    }
    fun rows(key: String): List<JSONObject> {
        val array = catalogue?.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }
    val tools = rows("tools")
    val rules = rows("rules")
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            TextButton(onClick = onBack) { Text("返回作品") }
            RolePhoneHeading("工具与经验", "本人研发的工具、证据规则与来源完整性")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { refresh++ }, enabled = !busy) { Text("重新核查") }
                if (busy) CircularProgressIndicator(Modifier.size(22.dp))
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            report?.let { audit ->
                Text("来源核查：${audit.optInt("issueCount")} 项待处理；仅检查，不自动删原文。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                val issues = audit.optJSONArray("issues")
                for (i in 0 until (issues?.length() ?: 0)) {
                    val issue = issues?.optJSONObject(i) ?: continue
                    val label = when (issue.optString("kind")) {
                        "stale_memory_cue" -> "召回来源已变更"
                        "stale_rule" -> "经验条件已失效"
                        "stale_learning_reference" -> "成长认识已失效"
                        "learning_feedback_needs_review" -> "经验受到反馈或反证"
                        "legacy_rule_needs_review" -> "旧规则需复核"
                        "stale_link" -> "联想来源已变更"
                        else -> "待复核"
                    }
                    Text("$label · ${issue.optString("id").ifBlank { issue.optString("from") }.take(24)}",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item { Text("自研工具 · ${tools.size}", fontWeight = FontWeight.SemiBold) }
        items(tools, key = { "tool:"+it.optString("id") }) { tool ->
            Surface(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tool.optString("title"),fontWeight = FontWeight.Medium,fontSize = 18.sp)
                    Text(tool.optString("purpose"),fontSize = 14.sp)
                    Text("v${tool.optInt("version")} · ${if (tool.optBoolean("retired")) "已停用" else "可由本人选择使用"}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,fontSize = 12.sp)
                    if (!tool.optBoolean("retired")) TextButton(onClick = { pending = "retire" to tool.optString("id") },
                        enabled = !busy) { Text("停用工具") }
                }
            }
        }
        item { Text("经验规则 · ${rules.size}",fontWeight = FontWeight.SemiBold) }
        items(rules, key = { "rule:"+it.optString("id") }) { rule ->
            val id = rule.optString("id")
            Surface(shape = RoundedCornerShape(16.dp),border = BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(rule.optString("tool")+" · "+rule.optString("status"),fontWeight = FontWeight.Medium)
                    Text(insights[id] ?: "当前没有可用的有效认识；不作为新的经验提醒。",fontSize = 14.sp)
                    Text("来源：${rule.optString("source")}",fontSize = 12.sp,color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("条件：${rule.optString("mode","all")} · ${rule.optInt("windowHours")} 小时（0=本帧）",
                        fontSize = 12.sp,color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (rule.optBoolean("retired")) Text("已停用",fontSize = 12.sp)
                    else TextButton(onClick = { pending = "rule_retire" to id },enabled = !busy) { Text("停用规则") }
                }
            }
        }
        if (!busy && catalogue != null && tools.isEmpty() && rules.isEmpty()) item {
            Text("尚无自研工具或经验规则。",color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    pending?.let { (op,id) -> AlertDialog(
        onDismissRequest = { pending = null },
        title = { Text("停用这一项？") },
        text = { Text("保留历史、原始证据和原有成长认识；不再提供该工具或规则作为可用项。") },
        confirmButton = { TextButton(onClick = {
            pending = null
            busy = true
            scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching {
                    CharacterLifeStore.executeWorkshop(roleId,JSONObject().put("op",op).put("id",id))
                } }
                busy = false
                result.onSuccess { refresh++ }.onFailure { error = it.message ?: "停用失败" }
            }
        }) { Text("确认停用") } },
        dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } }
    ) }
}
