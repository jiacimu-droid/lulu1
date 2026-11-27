package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.SharedTimelineEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A small read-only projection of the original ToolRouter receipts into
 * 查手机. No speculative web/app content, no model, no new shadow activity
 * store. The role can independently choose whether to tell the owner more.
 */
internal data class InspectedPhoneAction(
    val label: String,
    val purpose: String,
    val outcome: String,
    val occurredAt: Instant,
    val isUnverified: Boolean,
    val diagnostic: String = "",
)

private fun inputReceiptDetails(result: JSONObject): String = buildList<String> {
    fun field(data: JSONObject, key: String, label: String) {
        if (!data.isNull(key)) data.optString(key).takeIf { it.isNotBlank() }?.let {
            add("$label · $it")
        }
    }
    field(result, "errorCode", "停止原因")
    field(result, "displayId", "屏幕编号")
    field(result, "inputFocusTapMethod", "点击方式")
    field(result, "inputFocusTapDownStatus", "按下回执")
    field(result, "inputFocusTapUpStatus", "抬起回执")
    if (result.has("inputPointXPermille") && result.has("inputPointYPermille"))
        add("点击位置（千分比） · ${result.optInt("inputPointXPermille")}, ${result.optInt("inputPointYPermille")}")
    if (result.has("inputPointHadEditor")) add(if (result.optBoolean("inputPointHadEditor"))
        "点击前，该位置有可识别的编辑框" else "点击前，该位置未识别到编辑框")
    field(result, "inputFocusRoute", "点击后选定的输入方式")
    (result.optJSONObject("inputFocusDiagnostics") ?: result.optJSONObject("chatInputDiagnostics"))?.let { diagnostic ->
        field(diagnostic, "reason", "控件检查")
        field(diagnostic, "chatEditorCount", "可写聊天框数")
        field(diagnostic, "imeWindowCount", "观测到的键盘窗口数")
    }
    if (result.optString("errorCode") in setOf("visual_input_focus_unverified",
            "virtual_wechat_input_route_unavailable")) {
        add("露露在写字前停止，微信是否会接受文字仍未知")
    } else {
        field(result, "inputStage", "文字输入阶段")
    }
    if (result.optBoolean("messageInputReadbackVerified") ||
        result.optBoolean("inputTextReadbackVerified")) add("已从输入框读回完整草稿")
    if (result.has("messageSendAttempted")) add(
        if (result.optBoolean("messageSendAttempted")) "已尝试点发送" else "未尝试点发送")
}.joinToString("\n")

private fun inspectedSupervisionEvent(event: SharedTimelineEvent): InspectedPhoneAction? {
    val body = event.content
    val kind = event.evidenceKind
    val json = runCatching { JSONObject(body) }.getOrNull()
    fun row(label: String, outcome: String, uncertain: Boolean = false, purpose: String = "") =
        InspectedPhoneAction(label, purpose, outcome.replace("\n", " ").take(260), event.occurredAt, uncertain)
    return when (event.source) {
        "strict-mode" -> when {
            event.id.startsWith("strict-ended-") && kind == EventEvidenceKind.Observation ->
                row("监督结束", body)
            event.id.startsWith("strict-mode-") && kind == EventEvidenceKind.ToolResult ->
                row(if (body.contains("监督方式=home")) "应用锁 · 已生效" else "强制监督 · 已生效", body)
            else -> null // Periodic internal review is not another action.
        }
        "app-lock-attempt" -> if (kind == EventEvidenceKind.ToolResult && json != null) {
            row("应用锁 · 尝试打开", json.optString("app") + " · 已尝试拦截，退出待核实", true)
        } else null
        "app-lock-interception" -> if (kind == EventEvidenceKind.ToolResult && json != null) {
            val confirmed = json.optBoolean("confirmed")
            row("应用锁 · 拦截", json.optString("app") +
                if (confirmed) " · 已核实离开被锁应用" else " · 已尝试拦截，尚未核实退出",
                !confirmed)
        } else null
        "study-watch-consent" -> when {
            event.id.startsWith("study-watch-approved-") && kind == EventEvidenceKind.UserStatement ->
                row("学习监督 · 已开启", body)
            event.id.startsWith("study-watch-denied-") && kind == EventEvidenceKind.ToolResult ->
                row("学习监督 · 未开启", body, true)
            event.id.startsWith("study-watch-ended-") && kind == EventEvidenceKind.Observation ->
                row("学习监督 · 已结束", body)
            else -> null
        }
        "study-watch", "screen-consent" -> if (kind in setOf(EventEvidenceKind.Observation, EventEvidenceKind.ToolResult) && json != null) {
            val success = json.optBoolean("success")
            row(if (event.source == "study-watch") "学习监督 · 查看屏幕" else "查看屏幕 · 授权后执行",
                if (success) json.optString("summary").ifBlank { "已取得真实屏幕观察" }
                else json.optString("error").ifBlank { json.optString("summary").ifBlank { "未取得屏幕观察" } },
                !success)
        } else null
        "online-awareness", "background-awareness" -> if (kind == EventEvidenceKind.Observation)
            row(if (event.source == "background-awareness") "后台感知 · 已执行" else "在线感知 · 已执行", body)
            else null
        else -> null
    }
}

internal fun inspectedPhoneActions(events: List<SharedTimelineEvent>, limit: Int = 48): List<InspectedPhoneAction> {
    val names = mapOf(
        "background_phone" to "后台手机",
        "phone_ui" to "手机操作",
        "read_xiaohongshu" to "小红书阅读",
        "web_search" to "网页搜索",
        "image_search" to "图片搜索",
        "capture_screen" to "查看屏幕",
        "read_screen" to "查看屏幕",
        "strict_supervision" to "强制监督",
        "start_study_watch" to "学习监督 · 申请",
        "stop_study_watch" to "学习监督 · 停止请求",
        "go_offline" to "结束在线感知",
    )
    val completedVisits = events.asSequence().filter {
        it.source == "app-lock-interception" && it.evidenceKind == EventEvidenceKind.ToolResult
    }.map { it.id.removePrefix("app-lock-visit-") }.toSet()
    return events.asSequence()
        .filterNot { it.source == "app-lock-attempt" &&
            it.id.removePrefix("app-lock-attempt-") in completedVisits }
        .sortedByDescending(SharedTimelineEvent::occurredAt)
        .mapNotNull { event ->
            if (event.source != "tool-router") return@mapNotNull inspectedSupervisionEvent(event)
            if (event.evidenceKind != EventEvidenceKind.ToolResult) return@mapNotNull null
            val attempt = runCatching { JSONObject(event.content) }.getOrNull()
                ?: return@mapNotNull null
            val tool = attempt.optString("tool")
            val category = names[tool] ?: return@mapNotNull null
            val args = runCatching {
                JSONObject(attempt.optString("fingerprint").substringAfter(':'))
            }.getOrDefault(JSONObject())
            val operation = when (args.optString("action").ifBlank { args.optString("op") }) {
                "start" -> "启动"
                "launch" -> "打开应用"
                "observe", "inspect" -> "查看屏幕"
                "tap_element" -> "点按控件"
                "tap" -> "点按"
                "long_press" -> "长按"
                "swipe", "scroll" -> "滑动"
                "back" -> "返回"
                "type" -> "输入"
                "focus_search" -> "定位搜索框"
                "submit" -> "提交搜索"
                "search" -> "搜索"
                "navigate" -> "导航"
                "send_chat_message" -> "发送消息"
                "open_wechat_moments_composer" -> "打开朋友圈编辑"
                "publish_wechat_moment" -> "发表朋友圈"
                "stop" -> "停止"
                else -> ""
            }
            val label = if (operation.isNotBlank() && tool in setOf("background_phone", "phone_ui"))
                "$category · $operation" else category
            val result = attempt.optString("result").takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            val status = result?.optString("status").orEmpty()
                .ifBlank { attempt.optString("status") }
            val action = args.optString("action").ifBlank { args.optString("op") }
            // Native session events are the authoritative successful start/end;
            // keep failed requests, but don't display a second success row.
            if (tool == "strict_supervision" && (status == "active" || status == "stopped"))
                return@mapNotNull null
            if (tool == "stop_study_watch" && result?.optBoolean("success") == true)
                return@mapNotNull null
            val supervisionTool = tool in setOf("strict_supervision", "start_study_watch", "stop_study_watch", "capture_screen", "read_screen", "go_offline")
            val specialOutcome = if (supervisionTool) when {
                status in setOf("pending", "waiting_user", "requested") ->
                    "等待授权或执行 · " + result?.optString("summary").orEmpty()
                status in setOf("denied", "failed", "invalid", "unavailable", "busy", "inactive", "unverified") ->
                    "未执行成功 · " + result?.optString("error").orEmpty().ifBlank { result?.optString("summary").orEmpty() }
                status in setOf("observed", "captured") ->
                    "已取得真实画面 · " + result?.optString("summary").orEmpty()
                else -> null
            } else null
            val outcome = specialOutcome ?: when (status) {
                "denied", "failed" -> "失败 · " +
                    (result?.optString("error").orEmpty().ifBlank {
                        result?.optString("verification").orEmpty().ifBlank { "未执行成功" }
                    }).take(76).replace("\n", " ")
                "unverified", "pending", "waiting_user" ->
                    when {
                        tool == "background_phone" && operation == "输入" &&
                            result?.optBoolean("inputTextReadbackVerified") == true ->
                            "已核实输入框内的完整草稿，但新画面不可用；未发送或提交"
                        tool == "background_phone" && operation == "输入" &&
                            result?.optString("inputStage") == "input_dispatched_unverified" ->
                            "文字已派发，但未从目标输入框读回全文；未发送或提交"
                        else -> "尚未确认成功 · " + result?.optString("verification")
                            .orEmpty().take(80).replace("\n", " ")
                    }
                "observed", "captured" ->
                    if (tool == "background_phone" && operation == "输入" &&
                        result?.optBoolean("inputTextReadbackVerified") == true)
                        "已从当前目标App的输入框读回完整草稿；未发送或提交"
                    else if (tool == "background_phone" && operation in setOf("点按", "长按"))
                        result?.optString("verification").orEmpty().take(96)
                            .ifBlank { "已取得画面，仍需核对触摸效果" }
                    else "已取得画面，任务结果仍需核实"
                "client_message_visible" -> "已看到本次新发出的消息气泡"
                "send_clicked_delivery_unverified" -> "已点发送，尚未看到新消息气泡"
                "succeeded", "completed" -> result?.optString("summary").orEmpty()
                    .take(110).replace("\n", " ").ifBlank { "本步工具已返回成功回执" }
                else -> "已留下工具执行回执 · ${status.ifBlank { "状态未知" }}"
            }
            val authored = attempt.optString("reason").replace("\n", " ").take(84)
            val displayLabel = if (tool == "strict_supervision" && args.optString("mode") == "home")
                "应用锁 · " + if (action == "adjust") "调整请求" else "启动请求" else label
            InspectedPhoneAction(displayLabel, authored, outcome, event.occurredAt,
                status !in setOf("succeeded", "completed", "observed", "captured", "client_message_visible"),
                diagnostic = if (tool == "background_phone" && action in setOf("type", "send_chat_message")
                    && result != null && status in setOf("failed", "denied", "unverified", "send_clicked_delivery_unverified"))
                    inputReceiptDetails(result) else "")
        }.take(limit.coerceAtLeast(0)).toList()
}

private val ActivityTime = DateTimeFormatter.ofPattern("HH:mm")

@Composable
internal fun RolePhoneActivitySection(roleId: String) {
    // This is an independent activity app. Do not hide the receipts in chat.
    var expanded by remember(roleId) { mutableStateOf(true) }
    val version by SharedExperienceTimeline.revisions.collectAsState()
    var visibleLimit by remember(roleId) { mutableIntStateOf(48) }
    val history by produceState<List<InspectedPhoneAction>>(emptyList(), roleId, version, visibleLimit) {
        value = if (roleId.isNotBlank()) withContext(Dispatchers.IO) {
            inspectedPhoneActions(SharedExperienceTimeline.recentPhoneActionEvidence(roleId, visibleLimit + 1), visibleLimit + 1)
        } else emptyList()
    }
    if (history.isEmpty()) {
        Box(Modifier.fillMaxWidth().padding(vertical = 45.dp),
            contentAlignment = Alignment.Center) {
            Text("还没有真实的手机操作记录",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("真实操作记录", fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold, color = Color(0xFF1D1D1F),
                modifier = Modifier.weight(1f))
            // Technical receipts remain available below the actions, not in the chat feed.
        }
        Surface(
            shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, Color(0xFFE7E8EB)),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                (if (expanded) history.take(visibleLimit) else history.take(2)).forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(color = Color(0xFFEEEEF0))
                    Row(verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.History, null, tint = Color(0xFF73767C),
                            modifier = Modifier.size(19.dp))
                        Column(Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(item.label, fontWeight = FontWeight.Medium, fontSize = 14.sp,
                                color = Color(0xFF1D1D1F))
                            if (item.purpose.isNotBlank()) {
                                Text("当时想做 · ${item.purpose}", fontSize = 12.sp,
                                    color = Color(0xFF73767C), maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Text(item.outcome, fontSize = 12.sp,
                                color = if (item.isUnverified) Color(0xFF946341)
                                    else Color(0xFF58615D),
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                            if (item.diagnostic.isNotBlank()) {
                                var showDetails by remember(item) { mutableStateOf(false) }
                                TextButton(onClick = { showDetails = !showDetails }) {
                                    Text(if (showDetails) "收起回执" else "查看设备回执")
                                }
                                if (showDetails) Text(item.diagnostic, fontSize = 12.sp)
                            }
                        }
                        Text(ActivityTime.format(item.occurredAt.atZone(ZoneId.systemDefault())),
                            fontSize = 12.sp, color = Color(0xFF73767C))
                    }
                }
                if (expanded && history.size > visibleLimit) {
                    TextButton(onClick = { visibleLimit += 48 }, modifier = Modifier.fillMaxWidth()) {
                        Text("加载更早的行动记录")
                    }
                }
                if (history.size > 2) {
                    TextButton(onClick = { expanded = !expanded },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (expanded) "收起动态" else "查看另 ${history.size - 2} 条操作记录")
                        Icon(if (expanded) Icons.Outlined.ExpandLess
                            else Icons.Outlined.ExpandMore, null)
                    }
                }
            }
        }
    }
}
