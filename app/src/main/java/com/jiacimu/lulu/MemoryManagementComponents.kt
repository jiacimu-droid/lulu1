package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.core.LexiconEntry
import com.jiacimu.lulu.core.LexiconSection
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryPolicy
import com.jiacimu.lulu.core.PromiseKind
import com.jiacimu.lulu.data.InMemoryLexiconRepository
import com.jiacimu.lulu.data.InMemoryWorldBookRepository
import com.jiacimu.lulu.data.CoreMemoryDelivery
import com.jiacimu.lulu.data.CoreMemoryInjectionAudit
import com.jiacimu.lulu.data.LocalMemoryRepository
import com.jiacimu.lulu.data.MemorySemanticConsolidation
import com.jiacimu.lulu.data.MemoryPeriodSynthesis
import com.jiacimu.lulu.data.MemoryEmbeddingLifecycle
import com.jiacimu.lulu.data.MemoryExtractionJobStore
import com.jiacimu.lulu.data.MemoryRecallUsageStore
import com.jiacimu.lulu.data.CharacterDevelopmentRuntime
import com.jiacimu.lulu.data.MemoryReviewPhase
import com.jiacimu.lulu.data.MemoryValidityStore
import com.jiacimu.lulu.data.LocalPerformanceRepository
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import com.jiacimu.lulu.data.MemoryReviewStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

private val FeaturePaper = com.jiacimu.lulu.design.LuluColors.Paper
private val FeatureCard = Color.White
private val FeatureBlueGray = com.jiacimu.lulu.design.LuluColors.Muted
private val FeatureBorder = com.jiacimu.lulu.design.LuluColors.Border

/** Read-only diagnostics must never run during Compose's main-thread composition. */
@Composable
private fun <T> managementRead(vararg keys: Any?, read: suspend () -> T): Result<T>? {
    val result by produceState<Result<T>?>(null, *keys) {
        try {
            value = Result.success(withContext(Dispatchers.IO) { read() })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    return result
}

@Composable
internal fun CoreMemoryInjectionCard(characterId: String, memories: List<MemoryEntry>) {
    var auditRevision by remember(characterId) { mutableIntStateOf(0) }
    val validityRevision by MemoryValidityStore.revisions.collectAsState()
    val result = managementRead(characterId, memories, validityRevision, auditRevision) {
        CoreMemoryDelivery.active(characterId) to CoreMemoryInjectionAudit.recent(characterId)
    }
    val snapshot = result?.getOrNull()
    if (snapshot == null) {
        Text(if (result == null) "正在读取核心记忆下发记录…" else "下发记录读取失败", color = FeatureBlueGray)
        if (result?.isFailure == true) TextButton(onClick = { auditRevision++ }) { Text("重新读取") }
        return
    }
    val (active, recentAudit) = snapshot
    val latest = recentAudit.firstOrNull()
    val injected = latest?.coreIds.orEmpty().toSet()
    FeatureCardBox {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("核心记忆 · 常驻上下文", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("${active.size} 条有效核心记忆，不占普通召回名额",
                    color = FeatureBlueGray, fontSize = 12.sp)
            }
            Icon(Icons.Outlined.PushPin, contentDescription = null, tint = FeatureBlueGray)
        }
        Text("可点击下方记忆的「取消核心」调整；也可以点右上角 + 创建并打开核心记忆开关。已删除、已更正或来源失效的旧条目不会继续注入。",
            color = FeatureBlueGray, fontSize = 12.sp, lineHeight = 18.sp)
        HorizontalDivider(color = FeatureBorder)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("最近一次核心记忆下发凭据", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { auditRevision++ }) { Text("刷新", fontSize = 12.sp) }
        }
        if (latest == null) {
            Text("尚无可核对的成功请求。更新后先让角色聊天一次再回来查看；这里不会把检索候选或失败请求冒充已注入。",
                color = FeatureBlueGray, fontSize = 12.sp)
        } else {
            Text(latest.at.atZone(ZoneId.systemDefault()).format(MemoryDateTimeFormatter),
                color = FeatureBlueGray, fontSize = 12.sp)
            Text("${latest.source} · ${latest.contextMode} · 当次 ${latest.coreIds.size} 条",
                fontSize = 12.sp)
            val currentIds = active.mapTo(mutableSetOf()) { it.id }
            val newIds = currentIds - injected
            if (newIds.isNotEmpty()) Text("${newIds.size} 条当前有效核心记忆尚未在最近这次请求中出现；新建后可再发起一次角色交互验证。",
                color = FeatureBlueGray, fontSize = 12.sp)
            if (injected.isNotEmpty()) {
                Text("当次已注入：", color = FeatureBlueGray, fontSize = 12.sp)
                latest.coreIds.forEach { id ->
                    val item = active.firstOrNull { it.id == id }
                    Text("• " + (item?.content?.take(95) ?: "历史记忆已删除／已更正／来源失效"),
                        fontSize = 12.sp, color = FeatureBlueGray)
                }
            } else Text("这次请求没有有效核心记忆可注入。", color = FeatureBlueGray, fontSize = 12.sp)
            Text("普通模型调用返回成功后记录；Agent 记录只证明上下文同步成功，不代表已经完成一次角色回答或理解全部内容。",
                fontSize = 11.sp, color = FeatureBlueGray)
        }
        val history = recentAudit.drop(1).take(4)
        if (history.isNotEmpty()) {
            Text("更早的成功请求", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            history.forEach { record ->
                Text("${record.at.atZone(ZoneId.systemDefault()).format(MemoryDateTimeFormatter)} · ${record.source} · ${record.coreIds.size} 条",
                    fontSize = 11.sp, color = FeatureBlueGray)
            }
        }
    }
}

@Composable
internal fun MemoryEditorDialog(
    memory: MemoryEntry,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (MemoryEntry) -> Unit,
    onDelete: () -> Unit,
) {
    var content by remember(memory.id) { mutableStateOf(memory.content) }
    var source by remember(memory.id) { mutableStateOf(memory.source) }
    var kind by remember(memory.id) { mutableStateOf(memory.kind) }
    var strength by remember(memory.id) { mutableFloatStateOf(memory.strength.toFloat()) }
    var pinned by remember(memory.id) { mutableStateOf(memory.pinned || memory.tier == com.jiacimu.lulu.core.MemoryTier.Core) }
    var recall by remember(memory.id) { mutableStateOf(memory.canRecallProactively) }
    val memoryUsage = if (!isNew) managementRead(memory.characterId, memory.id) {
        MemoryRecallUsageStore.stats(memory.characterId, memory.id)
    }?.getOrNull() else null
    var occurredAtText by remember(memory.id) {
        mutableStateOf(memory.occurredAt?.atZone(ZoneId.systemDefault())?.format(MemoryInputFormatter).orEmpty())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "添加记忆" else "编辑记忆") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("记忆内容") },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryKind.entries.forEach { item ->
                        FilterChip(
                            selected = kind == item,
                            onClick = { kind = item },
                            label = { Text(item.memoryKindLabel()) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("来源") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = occurredAtText,
                    onValueChange = { occurredAtText = it },
                    label = { Text("发生时间（可空）") },
                    supportingText = { Text("格式：yyyy-MM-dd HH:mm；无法解析时保留为空") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!isNew && memory.tier != com.jiacimu.lulu.core.MemoryTier.Core && memoryUsage != null) {
                    val lastUsed = memoryUsage.lastInjectedAt?.atZone(ZoneId.systemDefault())
                        ?.format(MemoryDateTimeFormatter) ?: "尚无成功下发记录"
                    Text("成功进入角色模型输入 ${memoryUsage.successfulInjections} 次 · 上次：$lastUsed",
                        fontSize = 12.sp, color = FeatureBlueGray, lineHeight = 18.sp)
                }
                Text("记忆强度：${strength.toInt()}/10", fontWeight = FontWeight.SemiBold)
                Slider(value = strength, onValueChange = { strength = it }, valueRange = 1f..10f, steps = 8)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("核心记忆 · 每轮角色上下文常驻")
                    Switch(checked = pinned, onCheckedChange = { pinned = it })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("允许角色主动回忆")
                    Switch(checked = recall, onCheckedChange = { recall = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = content.isNotBlank(),
                onClick = {
                    val occurredAt = occurredAtText.trim().takeIf(String::isNotBlank)?.let { text ->
                        runCatching {
                            java.time.LocalDateTime.parse(text, MemoryInputFormatter)
                                .atZone(ZoneId.systemDefault())
                                .toInstant()
                        }.getOrNull()
                    }
                    onSave(
                        memory.copy(
                            content = content.trim(),
                            kind = kind,
                            source = source.trim().ifBlank { "手动" },
                            occurredAt = occurredAt,
                            strength = strength.toInt().coerceIn(1, 10),
                            pinned = pinned,
                            tier = if (pinned) com.jiacimu.lulu.core.MemoryTier.Core else if (kind == MemoryKind.Fact) com.jiacimu.lulu.core.MemoryTier.Stable else com.jiacimu.lulu.core.MemoryTier.Episode,
                            canRecallProactively = recall,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = {
            Row {
                if (!isNew) {
                    TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
private fun MemoryMetricLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
        Text(label, color = FeatureBlueGray, fontSize = 12.sp)
        Spacer(Modifier.width(12.dp))
        Text(value, modifier = Modifier.weight(1f), fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

private fun MemoryKind.memoryKindLabel(): String = when (this) {
    MemoryKind.Fact -> "长期事实"
    MemoryKind.Emotion -> "情绪印象"
    MemoryKind.Timeline -> "重要经历"
}

private val MemoryDateTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private val MemoryInputFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private data class ManagementDiagnostics(
    val report: MemoryReviewStatus,
    val total: Int,
    val eligible: Int,
    val backlog: Int,
    val lastExtractedAt: Instant?,
    val usedMemories: Int,
    val aliases: List<Pair<String, String>>,
    val queueText: String?,
    val queueError: String?,
    val recordCount: Int,
    val subjectiveCount: Int,
    val factCount: Int,
    val emotionCount: Int,
    val timelineCount: Int,
    val periodCount: Int,
    val dailySynthesis: String,
    val weeklySynthesis: String,
    val dailyCheckedAt: Instant?,
    val latestHabits: String,
    val retryTurns: Int,
)

/** Configuration and diagnostics stay out of the everyday memory list. */
@Composable
internal fun MemoryManagementSheet(characterId: String, personal: Boolean, memories: List<MemoryEntry>,
    onDismiss: () -> Unit, onNotice: (String) -> Unit) {
    val repository = LuluRepositories.memory
    val policy by repository.observePolicy(characterId).collectAsState(initial = MemoryPolicy())
    var excluded by remember(policy) { mutableStateOf(policy.excludedRecentMessages.toString()) }
    var threshold by remember(policy) { mutableStateOf(policy.readableThreshold.toString()) }
    var automatic by remember(policy) { mutableStateOf(policy.autoSummarize) }
    var audit by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val debug by repository.debugState.collectAsState()
    val appContext = LocalContext.current.applicationContext
    val allReports by MemorySemanticConsolidation.reports.collectAsState()
    val validityRevision by MemoryValidityStore.revisions.collectAsState()
    val periodRevision by MemoryPeriodSynthesis.revisions.collectAsState()
    val habitRevision by CharacterDevelopmentRuntime.revisions.collectAsState()
    var retry by remember(characterId) { mutableIntStateOf(0) }
    // The sheet can open and dismiss immediately, even with a large history.
    // Conflate updates and avoid keying on transient debug/report ticks so an
    // in-flight background read is never repeatedly cancelled before finishing.
    val diagMemories by rememberUpdatedState(memories)
    val diagTrigger by rememberUpdatedState(
        listOf<Any?>(characterId, memories, validityRevision, periodRevision, habitRevision, retry)
    )
    val diagnostics by produceState<Result<ManagementDiagnostics>?>(null, characterId) {
        snapshotFlow { diagTrigger }.conflate().collect {
            val currentMemories = diagMemories
            value = try {
                Result.success(withContext(Dispatchers.IO) {
                    MemorySemanticConsolidation.initialize(appContext)
                    val usage = MemoryRecallUsageStore.snapshot(characterId)
                    val byId = currentMemories.associateBy(MemoryEntry::id)
                    val job = MemoryExtractionJobStore.pending().firstOrNull { it.characterId == characterId }
                    val (backlogTurns, deferredTurns) = repository.extractionQueueCounts(characterId)
                    ManagementDiagnostics(
                        report = MemorySemanticConsolidation.report(characterId),
                        total = currentMemories.size,
                        eligible = MemorySemanticConsolidation.eligibleCount(characterId),
                        backlog = backlogTurns,
                        lastExtractedAt = repository.lastSuccessfulExtraction(characterId),
                        usedMemories = currentMemories.count { (usage[it.id]?.successfulInjections ?: 0) > 0 },
                        aliases = MemoryValidityStore.equivalenceSnapshot().mapNotNull { (oldId, keptId) ->
                            val old = byId[oldId] ?: return@mapNotNull null
                            val kept = byId[keptId] ?: return@mapNotNull null
                            old.content to kept.content
                        },
                        queueText = job?.let {
                            when {
                                it.deferredUntil != null -> "已延期至 ${it.deferredUntil}"
                                it.attempts > 0 -> "失败 ${it.attempts} 次，保留原文并按退避策略重试"
                                else -> "提取队列已建立，后台将继续检查"
                            }
                        },
                        queueError = job?.lastError?.takeIf { it.isNotBlank() }?.take(240),
                        recordCount = currentMemories.count { it.perspective == com.jiacimu.lulu.core.MemoryPerspective.Record },
                        subjectiveCount = currentMemories.count { it.perspective == com.jiacimu.lulu.core.MemoryPerspective.Subjective },
                        factCount = currentMemories.count { it.kind == MemoryKind.Fact },
                        emotionCount = currentMemories.count { it.kind == MemoryKind.Emotion },
                        timelineCount = currentMemories.count { it.kind == MemoryKind.Timeline },
                        periodCount = currentMemories.count { it.slot.startsWith("周期归纳:") && MemoryValidityStore.isActive(it.id) },
                        dailySynthesis = MemoryPeriodSynthesis.status(appContext, characterId, "day"),
                        weeklySynthesis = MemoryPeriodSynthesis.status(appContext, characterId, "week"),
                        dailyCheckedAt = MemorySemanticConsolidation.lastDailyMaintenanceAt(characterId),
                        latestHabits = CharacterDevelopmentRuntime.lastStatus(characterId),
                        retryTurns = deferredTurns,
                    )
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
    }
    var showAliases by remember(characterId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color.White) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("记忆管理", fontWeight = FontWeight.SemiBold, fontSize = 21.sp)
            val data = diagnostics?.getOrNull()
            if (data == null) {
                if (diagnostics == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在后台读取记忆管理信息…", color = FeatureBlueGray)
                } else {
                    Text("管理信息读取失败，原始记忆未受影响。", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { retry++ }) { Text("重新读取") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
                return@Column
            }
            val report = allReports[characterId] ?: data.report
            val reviewing = report.phase == MemoryReviewPhase.Waiting || report.phase == MemoryReviewPhase.Running
            val eligible = data.eligible
            val aliases = data.aliases
            val backlog = data.backlog
            val usedMemories = data.usedMemories
            val lastExtractedAt = data.lastExtractedAt
            Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFFF4F6F8),
                border = BorderStroke(1.dp, FeatureBorder)) {
                Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("记忆整理 · 审核记录", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text("现有 ${data.total} 条 · 有来源可审核 ${eligible} 条 · 其余 ${(data.total - eligible).coerceAtLeast(0)} 条",
                        fontSize = 12.sp, color = FeatureBlueGray)
                    Text("经历、情绪仅核对同一事件的重复；手动记忆与无效来源不会自动归档。",
                        fontSize = 12.sp, color = FeatureBlueGray)
                    val statusText = when (report.phase) {
                        MemoryReviewPhase.Idle -> "尚无可追溯的整理报告（旧版点击结果无法确认）"
                        MemoryReviewPhase.Waiting -> "排队中"
                        MemoryReviewPhase.Running -> "正在整理 · ${report.reviewedBatches}/${report.totalBatches} 批"
                        MemoryReviewPhase.Partial -> "本轮完成一部分 · ${report.reviewedBatches}/${report.totalBatches} 批"
                        MemoryReviewPhase.Completed -> "本轮已完成 · ${report.reviewedBatches}/${report.totalBatches} 批"
                        MemoryReviewPhase.Skipped -> "本轮未调用 API"
                        MemoryReviewPhase.Failed -> "整理失败"
                        MemoryReviewPhase.Interrupted -> "上次整理中断"
                    }
                    Text(statusText, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                        color = if (report.phase == MemoryReviewPhase.Failed) MaterialTheme.colorScheme.error else FeatureBlueGray)
                    if (reviewing) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    if (report.phase != MemoryReviewPhase.Idle) {
                        Text(report.detail, fontSize = 12.sp, lineHeight = 18.sp,
                            color = if (report.phase == MemoryReviewPhase.Failed) MaterialTheme.colorScheme.error else FeatureBlueGray)
                        Text("本轮确认归档 ${report.archived} 条 · 最近状态 ${if (report.updatedAt == Instant.EPOCH) "未知" else report.updatedAt.atZone(ZoneId.systemDefault()).format(MemoryDateTimeFormatter)}",
                            fontSize = 12.sp, color = FeatureBlueGray)
                    }
                    OutlinedButton(enabled = !busy && !reviewing, onClick = {
                        busy = true
                        scope.launch {
                            try {
                                if (!withContext(Dispatchers.IO) { MemorySemanticConsolidation.startManual(characterId) })
                                    onNotice("这个角色已有整理任务正在进行")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                onNotice(error.message ?: "启动审核失败")
                            } finally {
                                busy = false
                            }
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(when {
                            reviewing -> "后台正在审核…"
                            report.phase == MemoryReviewPhase.Partial -> "继续审核剩余批次"
                            else -> "审核重复记忆"
                        })
                    }
                    if (aliases.isNotEmpty()) {
                        TextButton(onClick = { showAliases = !showAliases }) {
                            Text(if (showAliases) "收起同义归档记录（${aliases.size}条）"
                                else "查看同义归档记录（${aliases.size}条）")
                        }
                        if (showAliases) aliases.takeLast(8).forEach { (old, kept) ->
                            Text("已归档：${old.take(90)}\n保留：${kept.take(90)}",
                                fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
                        }
                    }
                    Text("审核使用后台记忆模型，可能产生费用。", fontSize = 11.sp, color = FeatureBlueGray)
                }
            }
            Text("提取与召回状态", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            val vectorCoverage by MemoryEmbeddingLifecycle.coverageState.collectAsState()
            Text(vectorCoverage[characterId] ?: "向量索引 · 等待后台扫描", fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            val vectorManual by MemoryEmbeddingLifecycle.manualState.collectAsState()
            if (!characterId.startsWith("resident:")) {
                val rebuilding = characterId in vectorManual
                OutlinedButton(onClick = {
                    if (rebuilding) {
                        MemoryEmbeddingLifecycle.stopManual(characterId)
                        onNotice("本批次结束后停止主动补建，已建索引保留")
                    } else if (!MemoryEmbeddingLifecycle.startManual(characterId)) {
                        onNotice("已有向量维护任务正在运行")
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (rebuilding) "停止主动补建" else "测试连接并补建缺失向量")
                }
                Text("仅补缺失索引；主动补建可能产生多次 Embedding 费用，可随时停止。线路失败时使用本地召回。",
                    fontSize = 11.sp, color = FeatureBlueGray, lineHeight = 16.sp)
            }
            Text("待提取 $backlog 轮 · 已成功下发过的普通记忆 $usedMemories 条（候选命中和失败请求不计）",
                fontSize = 12.sp, color = FeatureBlueGray, lineHeight = 18.sp)
            Text("上次成功提取：${lastExtractedAt?.atZone(ZoneId.systemDefault())?.format(MemoryDateTimeFormatter) ?: "暂无可追溯记录"}",
                fontSize = 12.sp, color = FeatureBlueGray)
            data.queueText?.let { Text(it, fontSize = 12.sp, color = FeatureBlueGray) }
            data.queueError?.let {
                Text("最近错误：$it", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error, lineHeight = 18.sp)
            }
            Text("每日小整理 · 每周大整理", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text("开启后自动提取长期事实、情绪和真实日常经历；每日复用有原始来源的提取记忆，每周优先综合日小结，再补充真实经历；归纳有限覆盖，并按需核对语义重复。日小结与周大结同时到期时合并为一次后台请求。偏好与习惯由已有成长系统学习，不需要手动按整理。应用停止运行时不会准点调用，下次启动会补查；无变化的批次不重复付费。",
                fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            Text("两种视角：客观记录 ${data.recordCount} · 角色主观 ${data.subjectiveCount}（分别整理，不互相合并）",
                fontSize = 12.sp, color = FeatureBlueGray)
            Text("原有分类：长期事实 ${data.factCount} · 情绪印象 ${data.emotionCount} · 重要经历 ${data.timelineCount}",
                fontSize = 12.sp, color = FeatureBlueGray)
            val dailySynthesis = data.dailySynthesis
            val weeklySynthesis = data.weeklySynthesis
            Text("日小结：$dailySynthesis", fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            Text("周大结：$weeklySynthesis", fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            Text("有效周期归纳 ${data.periodCount} 条 · 可在经历记忆中查看；使用后台模型可能计费。",
                fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            val dailyCheckedAt = data.dailyCheckedAt
            Text("上次每日本地维护：${dailyCheckedAt?.atZone(ZoneId.systemDefault())?.format(MemoryDateTimeFormatter) ?: "暂无成功记录"}",
                fontSize = 12.sp, color = FeatureBlueGray)
            val latestHabits = data.latestHabits
            Text(latestHabits.ifBlank { "习惯学习 · 暂无记录" },
                fontSize = 12.sp, color = FeatureBlueGray)
            Text("自动记忆规则 · 按完整交流／经历计轮", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            OutlinedTextField(excluded, { excluded = it.filter(Char::isDigit) }, singleLine = true,
                label = { Text("最近 N 轮暂不总结（推荐 5）") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(threshold, { threshold = it.filter(Char::isDigit) }, singleLine = true,
                label = { Text("每 N 轮提取一次（推荐 15）") }, modifier = Modifier.fillMaxWidth())
            val plannedProtection = excluded.toIntOrNull()?.coerceAtLeast(0) ?: policy.excludedRecentMessages
            val plannedBatch = threshold.toIntOrNull()?.coerceAtLeast(1) ?: policy.readableThreshold
            Text("近期共享原始时间线约 ${plannedProtection.toLong() + plannedBatch.toLong()} 轮；一局游戏的动作算一次经历，局内实际对话各算一轮。原始事件不会因总结被删除。",
                fontSize = 12.sp, lineHeight = 18.sp, color = FeatureBlueGray)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自动提取 + 每日／每周维护", Modifier.weight(1f))
                Switch(checked = automatic, onCheckedChange = { enabled ->
                    automatic = enabled
                    // One tap saves the policy. The button below remains for changing
                    // the numeric thresholds without touching the automation switch.
                    scope.launch {
                        try {
                            val saved = MemoryPolicy(
                                excluded.toIntOrNull()?.coerceAtLeast(0) ?: policy.excludedRecentMessages,
                                threshold.toIntOrNull()?.coerceAtLeast(1) ?: policy.readableThreshold,
                                enabled,
                            )
                            if (personal) repository.updatePersonalPolicy(characterId, saved)
                            else repository.updatePolicy(characterId, saved)
                            onNotice(if (enabled) "自动记忆已开启；下次应用调度将检查待提取消息和每日／每周维护"
                                else "自动记忆已暂停；已保存的记忆和原始记录不会删除")
                        } catch (error: Exception) {
                            automatic = policy.autoSummarize
                            onNotice(error.message ?: "自动记忆设置保存失败")
                        }
                    }
                })
            }
            Button(onClick = { scope.launch {
                val saved = MemoryPolicy(excluded.toIntOrNull()?.coerceAtLeast(0) ?: policy.excludedRecentMessages,
                    threshold.toIntOrNull()?.coerceAtLeast(1) ?: policy.readableThreshold, automatic)
                if (personal) repository.updatePersonalPolicy(characterId, saved) else repository.updatePolicy(characterId, saved)
                onNotice("记忆规则已保存")
            } }, modifier = Modifier.fillMaxWidth()) { Text("保存规则") }
            if (personal) TextButton(onClick = { scope.launch { repository.followGlobalPolicy(characterId) } }) {
                Text("跟随统一设置")
            }
            OutlinedButton(enabled = !busy, onClick = { busy = true; scope.launch {
                try {
                    val removed = withContext(Dispatchers.IO) {
                        val count = repository.maintain(characterId)
                        repository.flushNow(characterId)
                        count
                    }
                    retry++
                    onNotice(if (removed > 0) "已整理并合并 $removed 条重复记忆" else "已检查当前角色的整理队列")
                } catch (error: Exception) { onNotice(error.message ?: "整理失败") }
                finally { busy = false }
            } }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "正在整理…" else "整理当前角色记忆") }
            val pendingTurns = data.backlog
            val retryTurns = data.retryTurns
            Text("待提取：$pendingTurns 轮", fontSize = 12.sp, color = FeatureBlueGray)
            if (retryTurns > 0) Text("其中有 $retryTurns 轮已安排补提取，原始记录可继续回忆。",
                fontSize = 12.sp, color = FeatureBlueGray)
            if (debug.characterId == characterId) {
                if (debug.extracting) Text(debug.message.substringBefore("\n"), fontSize = 12.sp, color = FeatureBlueGray)
                debug.lastError?.let {
                    Text("后台整理暂缓，原始记录已保留。", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
            TextButton(onClick = { audit = !audit }) { Text(if (audit) "收起下发记录" else "查看置顶记忆下发记录") }
            if (audit) CoreMemoryInjectionCard(characterId, memories)
        }
    }
}

