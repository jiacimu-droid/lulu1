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

private fun inputFailureSummary(result: JSONObject): String? {
    val code = result.optString("errorCode")
    val focus = result.optString("inputFocusBlocker")
    val composer = result.optString("inputComposerCheck")
    val dispatchError = result.optString("inputDispatchErrorCode").ifBlank { code }
    val treeRecovery = result.optJSONObject("postTapTreeRecovery")
        ?: result.optJSONObject("preInputTreeRecovery")
    return when {
        result.optBoolean("messageSendAttempted") ->
            "已尝试发送，尚未确认新消息。先查看会话结果。"
        result.optBoolean("messageInputReadbackVerified") ->
            "已核实草稿全文，停在发送前。请查收件人和发送键的核验结果。"
        result.optBoolean("inputTextReadbackVerified") ->
            "已核实完整草稿，但新画面不可用或窗口核验未完成；未发送或提交。"
        result.optBoolean("inputDispatched") || result.optString("inputStage") == "input_dispatched_unverified" ->
            "文字已派发，但未从目标输入框读回全文；未发送或提交。请查看目标草稿是否变化。"
        dispatchError == "visual_input_permission_denied" ->
            "Android 拒绝模拟按键。请检查输入注入权限。"
        dispatchError == "visual_input_target_focus_rejected" ->
            "系统未接受发往目标窗口的选中文字按键。请查独立屏的窗口焦点。"
        code in setOf("virtual_input_set_text_rejected", "chat_input_rejected") ->
            "已找到编辑框，但该控件拒绝写字。请查控件的写入回执。"
        dispatchError.startsWith("visual_input_clipboard_") ->
            "停在剪贴板操作。请查剪贴板读取、写入或恢复的回执。"
        code == "visual_target_changed" ->
            "点击前画面已变化。请用当前后台画面重新定位输入框。"
        code == "chat_recipient_unverified" ->
            "当前会话标题未核实。请先确认后台微信打开的是目标会话。"
        code == "visual_input_focus_tap_unverified" ->
            "点按没有获得完成回执。请查按下和抬起的结果。"
        code == "virtual_wechat_input_route_unavailable" ->
            if (treeRecovery?.optString("status") == "still_empty")
                "刷新后微信仍返回空控件树，独立屏也未观测到键盘。正文未派发。"
            else "微信控件树为空，独立屏焦点隔离限制系统键盘。正文未派发。"
        code == "visual_input_focus_unverified" -> when {
            focus == "focused_editor_mismatch" ->
                "已读到焦点，但它和选中的编辑框对不上。请查输入框位置或键盘顶起后的变化。"
            focus == "known_editor_not_focused" ->
                "点击前识别到了编辑框，点击后未观测到它获焦。请查点按位置和焦点结果。"
            composer == "no_verified_post_tap_frame" ->
                "点击已完成，缺少可核验的点击后画面。请查后台截图链路。"
            composer in setOf("before_tap_ocr_failed", "after_tap_ocr_failed", "composer_check_timed_out") ->
                "点击后的文字栏检查未完成。请查本地图像识别回执。"
            composer == "after_tap_composer_unverified" ->
                "已取得点击后画面，但未核实选中位置的文字栏。请查语音、表情和文字栏状态。"
            else -> "停在编辑框或可用输入方式的核验，正文未派发。请展开回执查看卡点。"
        }
        code in setOf("chat_text_mode_unverified", "chat_voice_mode_requires_text_switch") ->
            "未能核实微信已切到文字模式。请查切换后的画面和编辑框。"
        else -> null
    }
}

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
    field(result, "inputFocusTapError", "触摸错误")
    field(result, "diagnosticStage", "执行阶段")
    if (result.has("inputPointXPermille") && result.has("inputPointYPermille"))
        add("点击位置（千分比） · ${result.optInt("inputPointXPermille")}, ${result.optInt("inputPointYPermille")}")
    if (result.has("inputPointHadEditor")) add(if (result.optBoolean("inputPointHadEditor"))
        "点击前，该位置有可识别的编辑框" else "点击前，该位置未识别到编辑框")
    field(result, "inputFocusRoute", "点击后判定的输入方式")
    field(result, "inputFocusBlocker", "焦点检查结果")
    field(result, "composerLocationCheck", "点击前找框结果")
    field(result, "inputComposerCheck", "点击后画面检查")
    field(result, "inputEditorWriteBlocker", "写字前检查")
    field(result, "inputDispatchErrorCode", "按键派发错误")
    field(result, "inputMethod", "文字输入方式")
    field(result, "clipboardRestored", "剪贴板已恢复")
    (result.optJSONObject("inputFocusDiagnostics") ?: result.optJSONObject("chatInputDiagnostics"))?.let { diagnostic ->
        field(diagnostic, "reason", "控件检查")
        field(diagnostic, "serviceFlagsReady", "无障碍服务已启用窗口与控件读取")
        field(diagnostic, "windowCount", "观测到的窗口数")
        field(diagnostic, "chatEditorCount", "可写聊天框数")
        field(diagnostic, "imeWindowCount", "观测到的键盘窗口数")
    }
    val treeChecks = mapOf("preInputTreeRecovery" to "输入前重新读取控件树",
        "postTapTreeRecovery" to "点按后重新读取控件树")
    for ((key, label) in treeChecks) {
        val recovery = result.optJSONObject(key) ?: continue
        field(recovery, "status", label)
        field(recovery, "rootChildCountBefore", "刷新前根节点子控件数")
        field(recovery, "rootChildCountAfter", "刷新后根节点子控件数")
    }
    when {
        result.optBoolean("inputDispatched") -> add("文字派发 · 设备已报告派发")
        result.optBoolean("inputAttempted") -> add("文字派发 · 已尝试，派发未确认")
        result.has("inputAttempted") -> add("文字派发 · 未尝试写入正文")
        else -> field(result, "inputStage", "文字输入阶段")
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
            val failedInput = result?.takeIf {
                tool == "background_phone" && action in setOf("type", "send_chat_message") &&
                    status in setOf("failed", "denied", "unverified", "send_clicked_delivery_unverified")
            }
            InspectedPhoneAction(displayLabel, authored,
                failedInput?.let(::inputFailureSummary) ?: outcome, event.occurredAt,
                status !in setOf("succeeded", "completed", "observed", "captured", "client_message_visible"),
                diagnostic = failedInput?.let(::inputReceiptDetails).orEmpty())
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
        RolePhoneEmpty(Icons.Outlined.History, "还没有行动记录", "实际操作与设备回执会在这里留下记录。")
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        RolePhoneHeading("行动时间线", "实际操作 · 动机与结果分开记录", Modifier.padding(vertical = 8.dp))
        Surface(
            shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                (if (expanded) history.take(visibleLimit) else history.take(2)).forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .65f)) {
                            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.History, null, Modifier.size(19.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Column(Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(ActivityTime.format(item.occurredAt.atZone(ZoneId.systemDefault())),
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(item.label, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                                lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurface)
                            if (item.purpose.isNotBlank()) {
                                Text("当时想做 · ${item.purpose}", fontSize = 14.sp, lineHeight = 21.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Text(item.outcome, fontSize = 14.sp, lineHeight = 21.sp,
                                color = if (item.isUnverified) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                            if (item.diagnostic.isNotBlank()) {
                                var showDetails by remember(item) { mutableStateOf(false) }
                                TextButton(onClick = { showDetails = !showDetails }) {
                                    Text(if (showDetails) "收起回执" else "查看设备回执")
                                }
                                if (showDetails) Text(item.diagnostic, fontSize = 12.sp)
                            }
                        }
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
