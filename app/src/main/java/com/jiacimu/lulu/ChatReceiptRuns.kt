package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.LuluChatMessage

internal data class ChatReceiptRun(val messages: List<LuluChatMessage>) {
    val key: String get() = messages.first().id
}

internal const val CHAT_BUBBLE_PAGE_SIZE = 40

/** Newest visible bubbles, plus one sentinel for the older-history button.
 * Keep the full recall set so an old withdrawn message never reappears. */
internal fun recentChatBubblePage(
    messages: List<LuluChatMessage>,
    recalledIds: Set<String>,
    limit: Int,
): List<LuluChatMessage> = messages.asReversed().asSequence()
    .filterNot { it.id in recalledIds || isPrivateWorldObservationNotice(it) }
    .take(limit + 1).toList()

/** Display projection only: keeps every original receipt, link and timestamp. */
internal fun groupChatReceiptRuns(messages: List<LuluChatMessage>): List<ChatReceiptRun> {
    // Repeated prior.messages + message copies an ever-growing list for every
    // adjacent receipt. A long tool-activity streak used to become O(n²) before
    // a LazyColumn could even begin measuring its visible items.
    val grouped = mutableListOf<MutableList<LuluChatMessage>>()
    val seen = HashSet<String>()
    for (message in messages) {
        if (!seen.add(message.id)) continue
        val previous = grouped.lastOrNull()
        if (message.sender == LuluChatMessage.Sender.System &&
            previous != null && previous.last().sender == LuluChatMessage.Sender.System &&
            sameChatDate(previous.last().createdAt, message.createdAt)) {
            previous.add(message)
        } else grouped.add(mutableListOf(message))
    }
    return grouped.map { ChatReceiptRun(it.toList()) }
}

/** Display-only summary: the full original receipt remains available on tap.
 * Never turn a pending or failed operation into a successful one. */
internal fun compactSystemReceiptText(content: String): String {
    val normalized = content.replace(Regex("\\s+"), " ").trim()
    val summary = when {
        normalized.startsWith("角色来电已登记") ->
            "角色来电已登记" + if (normalized.contains("可能延迟")) " · 可能延迟" else ""
        normalized.startsWith("本机响铃已登记") ->
            "本机响铃已登记" + if (normalized.contains("可能延迟")) " · 可能延迟" else ""
        normalized.startsWith("叫醒尚未真正登记") -> "叫醒尚未登记"
        normalized.startsWith("叫醒还未登记") -> "叫醒尚未登记"
        normalized.startsWith("叫醒到点执行异常") -> "叫醒执行异常"
        normalized.startsWith("叫醒登记失败") -> "叫醒登记失败"
        normalized.startsWith("此前叫醒登记异常已恢复") -> "叫醒登记已恢复"
        normalized.startsWith("系统工具回执（不是角色发言）：后台手机操作尚未确认完成") ->
            "手机操作尚未确认完成"
        normalized.startsWith("主屏查看及工具回执") -> "主屏查看回执"
        normalized.startsWith("自序所行读取回执") -> "自序读取回执"
        normalized.startsWith("联网搜索回执") -> "联网搜索回执"
        normalized.contains("来电") && normalized.contains("未接通") -> "来电未接通"
        normalized.contains("来电") && normalized.contains("已拒接") -> "来电已拒接"
        else -> normalized
    }
    return if (summary.length > 34) summary.take(34) + "…" else summary
}

@Composable
internal fun QqChatDateDivider(at: java.time.Instant) {
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(chatDateLabel(at), color = QqMuted, fontSize = 12.sp)
    }
}

@Composable
internal fun QqSystemReceiptGroup(run: ChatReceiptRun) {
    var expanded by rememberSaveable(run.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(.86f)) {
                Text("活动记录 · ${run.messages.size} 条", color = QqMuted, fontSize = 12.sp,
                    modifier = Modifier.weight(1f))
                Text(if (expanded) "收起" else "展开", fontSize = 12.sp, color = QqMuted)
            }
        }
        if (expanded) run.messages.forEach { QqSystemReceiptRow(it) }
    }
}
