package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Direct read-only projection of the authoritative goal ledger, not inferred from chat/concern prose. */
internal object PresenceGoalPresentation {
    data class Goal(val id: String, val title: String, val status: String,
                    val active: Boolean, val paused: Boolean, val legacy: Boolean = false,
                    val lines: List<String> = emptyList())
    data class Responsibility(val id: String, val title: String, val status: String, val lines: List<String>)
    data class View(val current: List<Goal>, val history: List<Goal>,
                    val responsibilities: List<Responsibility> = emptyList(),
                    val responsibilityHistory: List<Responsibility> = emptyList()) {
        val activeCount get() = current.count { it.active }
        val pausedCount get() = current.count { it.paused }
    }

    fun read(mind: JSONObject, legacy: JSONObject?, now: Instant,
             zone: ZoneId = ZoneId.systemDefault(),
             tasks: List<CommitmentTask> = emptyList()): View {
        fun clock(raw: String): String? = runCatching {
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(zone).format(Instant.parse(raw))
        }.getOrNull()
        val array = mind.optJSONArray("motives")
        val entries = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
            .filter { it.optString("id").isNotBlank() && it.optString("aim").isNotBlank() }
        val rows = entries.map { m ->
            val active = CharacterMotiveState.isActive(m)
            val paused = m.optString("status") == "paused"
            val status = when (m.optString("status")) {
                "waiting_feedback" -> "等待实际效果"
                "paused" -> "暂缓"
                "achieved" -> "已确认达成"
                "released" -> "本人已放下"
                else -> if (active) "进行中" else "状态未确认"
            }
            val last = m.optJSONArray("outcomes")?.let { it.optJSONObject(it.length() - 1) }
            val review = CharacterMotiveReview.from(m)
            val interval = CharacterMotiveProgress.attentionInterval(m)
            val until = CharacterMotiveProgress.attentionUntil(m)
            val attention = interval != null && until != null && until.isAfter(now)
            val lines = buildList {
                clock(m.optString("createdAt"))?.let { add("建立时间：$it") }
                m.optString("why").takeIf(String::isNotBlank)?.let { add("原因：$it") }
                clock(m.optString("targetAt"))?.let { add("希望达成：$it") }
                m.optString("successCondition").takeIf(String::isNotBlank)?.let { add("完成条件：$it") }
                m.optString("nextStep").takeIf(String::isNotBlank)?.let { add("下一步：$it") }
                last?.let { add("最近实际尝试：" + (if (it.optBoolean("success")) "执行成功" else "未成功") +
                    " · " + it.optString("summary")) }
                m.optString("waitingFor").takeIf(String::isNotBlank)?.let { add("等待：$it") }
                if (active) {
                    add(if (attention) "目标感知：约每${interval}秒（计划，非实际调用保证）" else "目标感知：普通节律")
                    if (attention) clock(until.toString())?.let { add("本段关注至：$it") }
                    if (review != null) clock(review.dueAt.toString())?.let {
                        val kind = when {
                            review.sleepRecovery -> "休眠交接保底"
                            review.attention -> "高频感知"
                            review.fallback -> "普通感知机会"
                            else -> "角色选定复查"
                        }
                        add("下一次复查：$it · $kind" + if (review.dueAt.isBefore(now)) "（已到点，尚待处理）" else "")
                    } else add("下一次复查：暂无独立安排")
                }
                m.optString("stopCondition").takeIf(String::isNotBlank)?.let { add("停止条件：$it") }
                m.optString("closedBecause").takeIf(String::isNotBlank)?.let { add("结束原因：$it") }
                m.optString("closureEvidenceId").takeIf(String::isNotBlank)?.let { add("结束依据ID：$it") }
            }
            Goal(m.optString("id"), m.optString("aim"), status, active, paused, lines = lines)
        }.asReversed()
        val old = legacy?.takeIf { it.optString("aim").isNotBlank() &&
            entries.none { m -> sameCharacterMotive(m.optString("aim"), it.optString("aim")) } }?.let { m ->
            val paused = m.optString("stage") == "paused" || m.optBoolean("userRequestedSpace")
            Goal("legacy:" + m.optString("createdAt"), m.optString("aim"),
                if (paused) "暂缓 · 旧版" else "未完成 · 旧版", !paused, paused, true,
                listOfNotNull(m.optString("motive").takeIf(String::isNotBlank)?.let { "原因：$it" },
                    m.optString("nextStep").takeIf(String::isNotBlank)?.let { "下一步：$it" },
                    clock(m.optString("nextReviewAt"))?.let { "下一次复查：$it" }))
        }
        val duties = tasks.filter { it.isCurrentResponsibility(now) }.sortedWith(
            compareByDescending<CommitmentTask> { it.status == CommitmentTaskStatus.WaitingForFeedback ||
                it.status == CommitmentTaskStatus.Blocked || it.recentDailyOutcomeContext(now) != null }
                .thenBy { it.dueAt ?: Instant.MAX }).map { task ->
            val previous = task.recentDailyOutcomeContext(now)
            val status = when {
                task.dueAt?.isAfter(now) == true -> "等待原定时刻"
                previous != null && previous.status != "Completed" -> "上一轮效果待核实"
                previous != null && task.verificationMode == "delivery" -> "上一轮动作已送达 · 非效果证明"
                task.status == CommitmentTaskStatus.WaitingForFeedback -> "已尝试 · 效果待核实"
                task.status == CommitmentTaskStatus.Blocked -> "执行受阻"
                task.status == CommitmentTaskStatus.Running -> "正在执行"
                task.status == CommitmentTaskStatus.NeedsClarification -> "待确定下一步"
                task.dueAt?.isAfter(now) == true -> "等待原定时刻"
                else -> "尚待履行"
            }
            Responsibility(task.id, task.goal, status, buildList {
                clock(task.dueAt?.toString().orEmpty())?.let { add("原定行动：$it") }
                task.completionCondition.takeIf(String::isNotBlank)?.let { add("完成条件：$it") }
                add(if (task.verificationMode == "delivery") "核验方式：指定动作送达" else "核验方式：${task.verificationMode}")
                task.readableLastResult().takeIf(String::isNotBlank)?.let { add("实际回执：$it") }
                previous?.let {
                    add("上一轮：${clock(it.dueAt.toString())} · ${it.readableResult()}")
                    clock(it.reviewAt?.toString().orEmpty())?.let { at -> add("上一轮复查：$at") }
                }
                val next = task.nextCheckAt
                add(if (next != null) "结果复查：${clock(next.toString())}" else "结果复查：暂无独立安排")
            })
        }
        val dutyHistory = tasks.filterNot { it.isCurrentResponsibility(now) }.map { task ->
            Responsibility(task.id, task.goal, when (task.status) {
                CommitmentTaskStatus.Completed -> "已确认完成"
                CommitmentTaskStatus.Cancelled -> "已取消"
                else -> "已过期 · 未确认完成"
            }, listOfNotNull(clock(task.dueAt?.toString().orEmpty()), task.readableLastResult().takeIf(String::isNotBlank),
                task.cancellation?.previousResult?.takeIf(String::isNotBlank)?.let { "取消前的回执：$it" }))
        } + tasks.flatMap { task -> task.dailyAttempts.map { attempt ->
            Responsibility(task.id + ":" + attempt.dueAt, task.goal, when (attempt.status) {
                "Completed" -> "已确认完成"
                "Cancelled" -> "已取消"
                DAILY_SKIP_STATUS -> "已跳过本次"
                else -> "历史轮次 · 未确认完成"
            }, listOfNotNull(clock(attempt.dueAt.toString()), attempt.readableResult().takeIf(String::isNotBlank)))
        } }
        return View((rows.filter { it.active } + rows.filter { it.paused } + listOfNotNull(old)),
            rows.filter { !it.active && !it.paused }, duties, dutyHistory.sortedByDescending { it.lines.firstOrNull().orEmpty() })
    }
}

@Composable
internal fun PresenceGoalsPanel(characterId: String, now: Instant) {
    val revision by CharacterInnerLifeStore.revisions.collectAsState()
    val lives by CharacterLifeStore.states.collectAsState()
    val tasks by CommitmentTaskStore.tasks.collectAsState()
    val ownTasks = remember(tasks, characterId) { tasks.filter { it.characterId == characterId } }
    val view by produceState<PresenceGoalPresentation.View?>(null,
        characterId, revision, lives[characterId], ownTasks, now.epochSecond / 15L) {
        value = withContext(Dispatchers.Default) {
            PresenceGoalPresentation.read(CharacterInnerLifeStore.snapshot(characterId),
                CharacterLifeStore.state(characterId).optJSONObject("intention"), now, tasks = ownTasks)
        }
    }
    var all by remember(characterId) { mutableStateOf(false) }
    var allDuties by remember(characterId) { mutableStateOf(false) }
    var history by remember(characterId) { mutableStateOf(false) }
    var dutyHistory by remember(characterId) { mutableStateOf(false) }
    var expanded by remember(characterId) { mutableStateOf("") }
    var deletion by remember(characterId) { mutableStateOf<PresenceGoalPresentation.Goal?>(null) }
    deletion?.let { goal ->
        AlertDialog(onDismissRequest = { deletion = null },
            title = { Text("删除这个目标？") },
            text = { Text("将移除该目标及其后续复查，不删除原始聊天记录。") },
            confirmButton = { TextButton(onClick = {
                if (goal.legacy) CharacterLifeStore.deleteCurrentIntention(characterId)
                else CharacterInnerLifeStore.deletePrivateMotive(characterId, goal.id)
                deletion = null
            }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deletion = null }) { Text("取消") } })
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 5.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        HorizontalDivider(color = Color(0xFFEAE6E5))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("当前目标", fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                color = Color(0xFF28282A), modifier = Modifier.weight(1f))
            view?.let { Text("${it.activeCount} 进行中 · ${it.pausedCount} 暂缓",
                fontSize = 11.sp, color = Color(0xFF777277)) }
        }
        val snapshot = view
        if (snapshot == null) {
            Text("正在读取目标…", fontSize = 12.sp, color = Color(0xFF898489))
        } else {
            if (snapshot.activeCount == 0) {
                Text(if (snapshot.pausedCount == 0) "尚未建立自主目标" else "目前没有进行中的自主目标",
                    fontSize = 14.sp, color = Color(0xFF777277))
                
            }
            val shown = if (all) snapshot.current else snapshot.current.take(3)
            shown.forEach { goal ->
                Surface(modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFFF8F7F6), shape = RoundedCornerShape(15.dp),
                    onClick = { expanded = if (expanded == goal.id) "" else goal.id }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(goal.status, color = Color(0xFF777277), fontSize = 11.sp)
                        Text(goal.title, fontSize = 15.sp, color = Color(0xFF242326), lineHeight = 22.sp)
                        goal.lines.filter { it.startsWith("目标感知：") || it.startsWith("下一次复查：") }
                            .forEach { Text(it, fontSize = 11.sp, lineHeight = 17.sp, color = Color(0xFF777277)) }
                        if (expanded == goal.id) {
                            HorizontalDivider(color = Color(0xFFE5E2E2))
                            goal.lines.filterNot { it.startsWith("目标感知：") || it.startsWith("下一次复查：") }
                                .forEach { Text(it, fontSize = 12.sp, lineHeight = 19.sp, color = Color(0xFF514E52)) }
                            TextButton(onClick = { deletion = goal }) { Text("删除目标", fontSize = 12.sp) }
                        } else Text("点击查看完成条件与行动反馈", color = Color(0xFF969197), fontSize = 10.sp)
                    }
                }
            }
            if (snapshot.current.size > 3) TextButton(onClick = { all = !all }) {
                Text(if (all) "收起" else "查看全部 ${snapshot.current.size} 个目标")
            }
            HorizontalDivider(color = Color(0xFFEAE6E5))
            Text("当前责任（${snapshot.responsibilities.size}）", fontSize = 14.sp,
                fontWeight = FontWeight.Medium, color = Color(0xFF28282A))
            if (snapshot.responsibilities.isEmpty()) Text("暂无未完成责任", fontSize = 12.sp, color = Color(0xFF898489))
            val duties = if (allDuties) snapshot.responsibilities else snapshot.responsibilities.take(3)
            duties.forEach { duty ->
                val key = "responsibility:" + duty.id
                Surface(modifier = Modifier.fillMaxWidth(), color = Color(0xFFF8F7F6),
                    shape = RoundedCornerShape(15.dp), onClick = { expanded = if (expanded == key) "" else key }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(duty.status, fontSize = 11.sp, color = Color(0xFF777277))
                        Text(duty.title, fontSize = 15.sp, lineHeight = 22.sp, color = Color(0xFF242326))
                        duty.lines.filter { it.startsWith("原定行动：") || (it.startsWith("结果复查：") && duty.status != "等待原定时刻") || expanded == key }.forEach {
                            Text(it, fontSize = 12.sp, lineHeight = 19.sp, color = Color(0xFF514E52))
                        }
                        if (expanded != key) Text("点击查看原定时间、完成条件与回执", fontSize = 10.sp, color = Color(0xFF969197))
                    }
                }
            }
            if (snapshot.responsibilities.size > 3) TextButton(onClick = { allDuties = !allDuties }) {
                Text(if (allDuties) "收起责任" else "查看全部责任")
            }
            TextButton(onClick = { dutyHistory = !dutyHistory }) {
                Text(if (dutyHistory) "收起责任历史" else "责任历史（${snapshot.responsibilityHistory.size}）", fontSize = 12.sp)
            }
            if (dutyHistory) {
                snapshot.responsibilityHistory.take(20).forEach { duty ->
                    Text((if (duty.status == "已确认完成") "✓ " else "") + duty.status + " · " + duty.title,
                        fontSize = 13.sp, color = Color(0xFF514E52))
                    duty.lines.forEach { Text(it, fontSize = 11.sp, color = Color(0xFF898489)) }
                }
                if (snapshot.responsibilityHistory.size > 20) Text("仅显示最近20个轮次", fontSize = 11.sp, color = Color(0xFF898489))
            }
            TextButton(onClick = { history = !history }) {
                Text(if (history) "收起目标历史" else "目标历史（${snapshot.history.size}）", fontSize = 12.sp)
            }
            if (history) {
                if (snapshot.history.isEmpty()) Text("暂无已结束的目标", fontSize = 12.sp, color = Color(0xFF898489))
                snapshot.history.take(10).forEach { goal ->
                    Text("${goal.status} · ${goal.title}", fontSize = 13.sp, color = Color(0xFF514E52))
                    goal.lines.filter { it.startsWith("结束原因：") }.forEach {
                        Text(it, fontSize = 11.sp, color = Color(0xFF898489))
                    }
                }
                if (snapshot.history.size > 10) Text("仅显示最近10项已结束目标",
                    fontSize = 11.sp, color = Color(0xFF898489))
            }
        }
    }
}
