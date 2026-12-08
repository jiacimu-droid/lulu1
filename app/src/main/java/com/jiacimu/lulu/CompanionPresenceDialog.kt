package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jiacimu.lulu.data.CompanionPresenceState
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ProactivePerceptionScheduler
import java.time.Instant
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import com.jiacimu.lulu.data.*
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun CompanionPresenceDialog(
    characterName: String,
    state: CompanionPresenceState?,
    history: List<CompanionPresenceState>,
    onDismiss: () -> Unit,
    characterIdOverride: String? = null,
    messageAnchor: com.jiacimu.lulu.data.CompanionPresenceMessageAnchor? = null,
) {
    val context = LocalContext.current
    val characterId = characterIdOverride ?: state?.characterId ?: MigratedDomainStores.characters.settings.value.values
        .firstOrNull { it.displayName == characterName }?.characterId ?: "lulu"
    val displayState = if (messageAnchor != null) messageAnchor.state else state
    val displayHistory = remember(history, messageAnchor) {
        if (messageAnchor == null) history else PresenceHistoryPresentation.anchoredHistory(
            history, messageAnchor.messageAt, messageAnchor.state,
        )
    }
    var selectedTab by remember(characterId) { mutableIntStateOf(0) }
    LaunchedEffect(messageAnchor?.messageAt) { selectedTab = 0 }
    var manualCheckRequested by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember(characterId) { mutableStateOf(false) }
    var deleteCurrentConfirm by remember(characterId) { mutableStateOf(false) }
    var deletionTarget by remember(characterId) { mutableStateOf<Instant?>(null) }
    val plans by PerceptionWakePlanStore.plans.collectAsState()
    val policies by ProactivePerceptionPolicyStore.policies.collectAsState()
    val onlineStates by CompanionOnlineStore.states.collectAsState()
    val policy = policies[characterId] ?: ProactivePerceptionPolicyStore.get(characterId)
    var now by remember { mutableStateOf(Instant.now()) }
    val maxDialogHeight = LocalConfiguration.current.screenHeightDp.dp * 0.88f
    LaunchedEffect(characterId, policy, state?.lastPerceptionAt, state?.updatedAt) {
        withContext(Dispatchers.IO) { ProactivePerceptionRuntime.wakePlanFor(context, characterId) }
    }
    LaunchedEffect(characterId) {
        while (true) { delay(15_000L); now = Instant.now() }
    }
    // The normal history tab is a short recent preview. The original records
    // and message-anchored historical view retain their existing storage.
    val mindRevision by CharacterInnerLifeStore.revisions.collectAsState()
    val sourceRevision by SharedExperienceTimeline.revisions.collectAsState()
    // Build the potentially multi-year causal/history projection only when the
    // history tab is requested, off the UI thread. Avatar taps must open "此刻"
    // immediately even for a character with years of experiences.
    var past by remember(characterId, messageAnchor?.messageAt) { mutableStateOf<List<CharacterStateHistoryRow>>(emptyList()) }
    var historyLoaded by remember(characterId, messageAnchor?.messageAt) { mutableStateOf(false) }
    val latestDisplayHistory by rememberUpdatedState(displayHistory)
    val latestAnchor by rememberUpdatedState(messageAnchor)
    LaunchedEffect(characterId, selectedTab, messageAnchor?.messageAt) {
        if (selectedTab != 1) return@LaunchedEffect
        // Process one read to completion, then the newest invalidation. A busy
        // character must not repeatedly cancel the first load and starve the UI.
        snapshotFlow { Triple(latestDisplayHistory, mindRevision, sourceRevision) }
            .conflate().collect { (historyToBuild, _, _) ->
                if (historyLoaded) delay(250L)
                val anchor = latestAnchor
                val cutoff = anchor?.let {
                    maxOf(it.messageAt, it.state?.updatedAt ?: it.messageAt)
                } ?: Instant.now()
                val built = withContext(Dispatchers.IO) {
                    if (anchor == null) CharacterStateHistory.recentEntries(characterId, historyToBuild, cutoff)
                    else CharacterStateHistory.entries(characterId, historyToBuild, cutoff, maxEntries = 50)
                }
                past = built
                historyLoaded = true
            }
    }
    val liveFeeling = remember(characterId, mindRevision, now, messageAnchor) {
        if (messageAnchor != null) null else {
            val emotion = CharacterInnerLifeStore.snapshot(characterId).optJSONObject("emotion")
            emotion?.takeIf { CharacterInnerLifeStore.emotionInfluence(it, now) != null }
        }
    }
    val latestReportedMood = remember(characterId, messageAnchor, state, history) {
        if (messageAnchor == null) CompanionPresenceStore.latestReportedMood(characterId) else null
    }
    val latestHeartMoment = PresenceHistoryPresentation.latestVoice(
        displayState, displayHistory, messageAnchored = messageAnchor != null,
    )
    val latestReflectionMoment = PresenceHistoryPresentation.latestReflection(
        displayState, displayHistory, messageAnchored = messageAnchor != null,
    )
    val dismiss = {
        CompanionPresenceStore.clearMessageAnchor()
        onDismiss()
    }

    if (deleteCurrentConfirm || deletionTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteCurrentConfirm = false; deletionTarget = null },
            title = { Text("删除这条状态记录？") },
            text = { Text("将删除选中的此刻状态、相关心声快照及派生状态记录，不删除原始聊天消息。") },
            confirmButton = {
                TextButton(onClick = {
                    val at = deletionTarget ?: displayState?.updatedAt
                    if (at != null) CompanionPresenceStore.deleteMoment(characterId, at)
                    deleteCurrentConfirm = false
                    deletionTarget = null
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteCurrentConfirm = false; deletionTarget = null }) {
                    Text("取消")
                }
            },
        )
    }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 22.dp, vertical = 24.dp)
                .fillMaxWidth()
                .heightIn(max = maxDialogHeight),
            color = Color.White,
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, Color(0xFFE7E7E7)),
            shadowElevation = 2.dp,
        ) {
            Box(Modifier.fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "header") {
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .padding(start = 4.dp, end = 36.dp, top = 3.dp, bottom = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                if (messageAnchor == null) "这一刻" else "消息发出时",
                                fontSize = 11.sp, color = Color(0xFF989398),
                            )
                            Text(
                                characterName, fontSize = 25.sp, fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF222124),
                            )
                        }
                    }
                    item(key = "tabs") {
                        PresenceMomentTabs(
                            listOf("此刻", "心声历史"),
                            selectedTab,
                        ) { selectedTab = it }
                    }

                    if (selectedTab == 0) {
                        item(key = "current") {
                            if (displayState == null) {
                                val mood = liveFeeling?.optString("feeling").orEmpty()
                                if (mood.isNotBlank()) {
                                    PresenceMoodCard("心情", mood, liveFeeling?.optString("cause").orEmpty())
                                } else if (latestReportedMood != null) {
                                    PresenceMoodCard("上次心情", latestReportedMood.mood, "")
                                } else {
                                    Text(
                                        if (messageAnchor == null) "还没有留下心声"
                                        else "这条消息没有留下独立心声",
                                        color = Color(0xFF8C888C), fontSize = 13.sp,
                                        modifier = Modifier.padding(vertical = 10.dp),
                                    )
                                }
                            } else {
                                // One editorial surface, not a bordered card around
                                // a second shaded heart-voice card.
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    val older = messageAnchor == null &&
                                        displayState.updatedAt.isBefore(now.minus(Duration.ofMinutes(15)))
                                    if (older) {
                                        val recordedAt = displayState.updatedAt.atZone(ZoneId.systemDefault())
                                            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                                        Text("上次记录 · $recordedAt", color = Color(0xFF8C888C), fontSize = 11.sp)
                                    }
                                    PresenceStateContent(
                                        displayState, latestHeartMoment, latestReflectionMoment,
                                        older = older,
                                        currentMood = liveFeeling?.optString("feeling").orEmpty(),
                                        moodCause = liveFeeling?.optString("cause").orEmpty(),
                                        previousMood = latestReportedMood?.mood.orEmpty(),
                                    )
                                    if (messageAnchor == null) {
                                        TextButton(
                                            onClick = { deleteCurrentConfirm = true },
                                            modifier = Modifier.align(Alignment.End),
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        ) { Text("删除记录", color = Color(0xFF9C9297), fontSize = 11.sp) }
                                    }
                                }
                            }
                        }
                        if (messageAnchor == null) item(key = "current-thoughts") {
                            PresenceLifeThreads(characterId, now)
                        }
                        if (messageAnchor == null) item(key = "vitals") {
                            CharacterVitalsPanel(characterId, now, mindRevision)
                        }
                        if (messageAnchor == null) item(key = "learning-plans") {
                            CharacterLearningPlans(characterId)
                        }
                        if (messageAnchor == null) item(key = "character-perception") {
                            val perceptionError = PerceptionStatusPresentation.errorFor(state)
                            val photoStatus = QqChatImageModelInput.lastReadStatus(context, characterId)
                            val photoFailed = photoStatus.contains("读取失败")
                            val lastAt = state?.lastPerceptionAt
                                ?.atZone(ZoneId.systemDefault())
                                ?.format(DateTimeFormatter.ofPattern("MM-dd HH:mm")).orEmpty()
                            val latestNote = state?.lastPerceptionNote.orEmpty()
                            val lastFailure = CompanionPresenceStore.lastPerceptionFailure(characterId)
                            val failed = perceptionError != null
                            val shortStatus = PerceptionStatusPresentation.status(
                                latestNote, lastAt.isNotBlank(), lastFailure != null,
                            )
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HorizontalDivider(color = Color(0xFFEEECEE), thickness = 1.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("最近感知", fontSize = 12.sp, color = Color(0xFF8C888C))
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        listOf(lastAt, shortStatus).filter(String::isNotBlank).joinToString("  ·  "),
                                        fontSize = 11.sp,
                                        color = if (failed) Color(0xFFB15B5B) else Color(0xFF969196),
                                    )
                                    TextButton(
                                        onClick = { diagnosticsExpanded = !diagnosticsExpanded },
                                        contentPadding = PaddingValues(start = 9.dp, end = 2.dp),
                                    ) {
                                        Text(
                                            if (diagnosticsExpanded) "收起" else "详情",
                                            color = Color(0xFF757077), fontSize = 11.sp,
                                        )
                                    }
                                }
                                if (diagnosticsExpanded) {
                                    val issue = perceptionError ?: if (photoFailed) photoStatus else ""
                                    if (issue.isNotBlank()) {
                                        Text(if (photoFailed && perceptionError == null)
                                            "图片读取 · $issue" else issue,
                                            color = Color(0xFFB15B5B),
                                            fontSize = 12.sp, lineHeight = 18.sp)
                                    }
                                    lastFailure?.let { (failedAt, failedReason) ->
                                        val failureTime = failedAt.atZone(ZoneId.systemDefault())
                                            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
                                        Text("最近一次实际失败 · $failureTime",
                                            color = Color(0xFFB15B5B), fontSize = 11.sp)
                                        Text(failedReason, color = Color(0xFF8B5555),
                                            fontSize = 12.sp, lineHeight = 18.sp)
                                        if (latestNote.startsWith("感知启动")) {
                                            Text("当前处于再次尝试中；开始运行不等于回复已发送。",
                                                color = Color(0xFF858086), fontSize = 11.sp)
                                        }
                                    }
                                    PerceptionStatusPresentation.lines(
                                        state, policy, plans[characterId],
                                        onlineStates[characterId]?.isOnline(now) == true,
                                        CompanionPresenceStore.isInCall(characterId), now,
                                    ).forEach { line ->
                                        Text(line, color = Color(0xFF858086),
                                            fontSize = 11.sp, lineHeight = 17.sp)
                                    }
                                    // Character-owned decisions and goals, not guessed from
                                    // chat text or an extra diagnostic model request.
                                    CharacterLifeDiagnostics.lines(
                                        CharacterInnerLifeStore.snapshot(characterId), now,
                                    ).forEach { line ->
                                        Text(line, color = Color(0xFF858086),
                                            fontSize = 11.sp, lineHeight = 17.sp)
                                    }
                                    state?.lastPerceptionNote?.takeIf(String::isNotBlank)?.let {
                                        Text("运行记录 · " + it.take(180),
                                            color = Color(0xFF858086), fontSize = 11.sp)
                                    }
                                    Text("图片读取 · " + photoStatus,
                                        color = Color(0xFF858086), fontSize = 11.sp)
                                    TextButton(
                                        onClick = {
                                            ProactivePerceptionScheduler.scheduleManual(context, characterId)
                                            manualCheckRequested = true
                                        },
                                        enabled = !manualCheckRequested,
                                        contentPadding = PaddingValues(horizontal = 2.dp),
                                    ) {
                                        Text(if (manualCheckRequested) "已请求唤醒" else "唤醒一下",
                                            fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    } else {
                        if (messageAnchor == null) item(key = "history-window") {
                            Text("最近 7 天 · 最多 30 条", color = Color(0xFF7A7A7E), fontSize = 12.sp)
                        }
                        if (!historyLoaded) item(key = "history-loading") {
                            Text("正在读取心声历史…", color = Color(0xFF7A7A7E))
                        } else {
                            if (past.isEmpty()) item(key = "empty-history") {
                                Text(if (messageAnchor == null) "最近 7 天没有心声记录。" else "还没有留下可查看的历史状态。", color = Color(0xFF7A7A7E))
                            }
                            items(past, key = { it.key }) { entry -> CharacterMomentHistoryCard(characterId, entry) }
                        }
                    }

                }

                IconButton(
                    onClick = dismiss,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp),
                ) {
                    Icon(Icons.Outlined.Close, "关闭此刻", tint = Color(0xFF1D1D1F))
                }
            }
        }
    }
}

@Composable
private fun PresenceMomentTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        labels.forEachIndexed { index, label ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(
                    onClick = { onSelect(index) },
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 7.dp),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (index == selected) Color(0xFF242225)
                        else Color(0xFF969196),
                    ),
                ) {
                    Text(
                        label, fontSize = 14.sp,
                        fontWeight = if (index == selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
                Box(
                    Modifier.width(22.dp).height(2.dp)
                        .background(if (index == selected) Color(0xFF333033) else Color.Transparent)
                )
            }
        }
    }
}

@Composable
private fun PresenceMomentLine(label: String, value: String) {
    if (value.isBlank()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, modifier = Modifier.width(52.dp), fontSize = 11.sp,
            color = Color(0xFFA09AA0), lineHeight = 21.sp)
        Text(value, modifier = Modifier.weight(1f), fontSize = 14.sp,
            lineHeight = 22.sp, color = Color(0xFF5B575B))
    }
}

@Composable
private fun PresenceStateContent(
    state: CompanionPresenceState,
    heartMoment: CompanionPresenceState?,
    reflectionMoment: CompanionPresenceState?,
    older: Boolean = false,
    currentMood: String = "",
    moodCause: String = "",
    previousMood: String = "",
) {
    // The same source of truth as the other projections: deduplicate mood,
    // ongoing state and gestures without changing the character's saved data.
    val fields = PresencePresentation.stateFields(state).toMap()
    val recordedMood = fields["心情"].orEmpty()
    val useLiveMood = currentMood.isNotBlank() && (older || recordedMood.isBlank())
    val usesPreviousMood = !useLiveMood && recordedMood.isBlank() && previousMood.isNotBlank()
    val mood = when {
        useLiveMood -> currentMood
        usesPreviousMood -> previousMood
        else -> recordedMood
    }
    val status = fields["状态"].orEmpty()
    val gesture = fields["动作"].orEmpty()
    val voice = heartMoment?.innerThought.orEmpty()
    // "想逗"/"想哄" are the concise alternatives; the heart voice may
    // naturally tell the same A/B story in full without making them redundant.
    val reflection = CharacterMomentSnapshot.visibleReflection(reflectionMoment?.momentReflection.orEmpty())

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 7.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (mood.isNotBlank()) {
            PresenceMoodCard(
                if (usesPreviousMood || (older && !useLiveMood)) "上次心情" else "心情",
                mood,
                moodCause.takeIf { useLiveMood || currentMood == mood }.orEmpty()
                    .takeUnless { it == mood || (it.isNotBlank() && voice.contains(it)) }.orEmpty(),
            )
        }
        if (!older && (status.isNotBlank() || gesture.isNotBlank())) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PresenceMomentLine("状态", status)
                PresenceMomentLine(PresencePresentation.gestureLabel(state), gesture)
            }
        }
        if (voice.isNotBlank()) {
            val time = heartMoment!!.updatedAt.atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            val label = if (!older && heartMoment.updatedAt == state.updatedAt) "心声" else "心声 · " + time
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                HorizontalDivider(color = Color(0xFFEAE6E5), thickness = 1.dp)
                Text(label, fontSize = 11.sp, color = Color(0xFF8D858B),
                    fontWeight = FontWeight.Medium)
                voice.lines().filter(String::isNotBlank).forEach { line ->
                    heartVoiceParagraphs(line).forEach { paragraph ->
                        Text(
                            paragraph, fontSize = 15.sp, lineHeight = 27.sp,
                            color = Color(0xFF292629),
                            style = androidx.compose.ui.text.TextStyle(
                                textIndent = androidx.compose.ui.text.style.TextIndent(firstLine = 30.sp),
                            ),
                        )
                    }
                }
            }
        }
        if (voice.isBlank() && reflection.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(if (older) "上次的想法" else "想法", color = Color(0xFF928D92), fontSize = 11.sp)
                reflection.lines().filter(String::isNotBlank).forEach { thought ->
                    Text(thought, fontSize = 13.sp, lineHeight = 22.sp,
                        color = Color(0xFF514E52))
                }
            }
        }
        if (mood.isBlank() && (older || (status.isBlank() && gesture.isBlank())) &&
            voice.isBlank() && reflection.isBlank()) {
            Text("这一刻还没有留下状态或心声。",
                color = Color(0xFF8C888C), fontSize = 14.sp)
        }
    }
}

/**
 * The trace is a projection of real timeline evidence, personal revisions and
 * the existing growth store. It never fabricates a diary or assumes that a
 * feedback message means the character has already learned.
 */
@Composable
private fun PresenceDialogSection(title: String, content: String, onDelete: (() -> Unit)? = null) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFF4F4F4),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFFE7E7E7)),
    ) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Color(0xFF7A7A7E), fontSize = 11.sp,
                    modifier = Modifier.weight(1f))
                if (onDelete != null) TextButton(onClick = onDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
            Text(content, color = Color(0xFF1D1D1F), fontSize = 15.sp, lineHeight = 21.sp)
        }
    }
}


/**
 * Read-only view of the actual durable stores. No extra AI call and no invented
 * "currently thinking" state. Plans, attempts and verified results are separate.
 */

private data class LifeThoughtEntry(
    val section: String, val title: String, val status: String,
    val detail: String = "", val factual: Boolean = false,
    val onDelete: (() -> Unit)? = null,
)

private fun loadPresenceLifeEntries(
    context: android.content.Context, characterId: String, now: Instant,
): List<LifeThoughtEntry> {
    val mind = CharacterInnerLifeStore.snapshot(characterId)
    val pending = CharacterSelfActivityRuntime.latestConsideration(context, characterId)
    val performed = CharacterSelfActivityRuntime.latest(context, characterId)
    val curiosity = CharacterCuriosityRuntime.snapshot(characterId)
    val questions = curiosity.optJSONArray("questions")
    val threads = curiosity.optJSONArray("threads")
    val evidence = CharacterLifeFollowThroughStore.auditSnapshot(characterId)
        .filter { it.optString("shareStatus") == "held" }.takeLast(2).asReversed()
    val ideas = mutableListOf<LifeThoughtEntry>()
    CharacterLifeVisibility.current(characterId, now).forEach { entry ->
        if (entry.title == "还在挂心") {
            val concern = (0 until (mind.optJSONArray("openConcerns")?.length() ?: 0))
                .mapNotNull { mind.optJSONArray("openConcerns")?.optJSONObject(it) }
                .lastOrNull { it.optString("focus").isNotBlank() && entry.detail.contains(it.optString("focus")) }
            ideas += LifeThoughtEntry("持续牵挂", entry.detail.take(240), "仍在意",
                onDelete = concern?.optString("id")?.takeIf(String::isNotBlank)?.let { id ->
                    { CharacterInnerLifeStore.deletePrivateConcern(characterId, id); Unit }
                })
        }
    }

    pending?.optString("action")?.takeIf(String::isNotBlank)?.let { name ->
        ideas += LifeThoughtEntry("一闪而过的小打算", name, "尚未执行",
            pending.optString("whyNow").takeIf(String::isNotBlank)
                ?.let { "当时为什么想到：$it" }.orEmpty())
    }
    performed?.takeIf { it.optString("status") in setOf("pending", "running") }?.let { item ->
        val status = when (item.optString("status")) {
            "pending" -> "排队中"
            "running" -> "正在进行"
            "completed" -> "有完成回执"
            "failed" -> "未完成"
            else -> "未确认"
        }
        val title = item.optString("label").ifBlank { item.optString("tool") }
        if (title.isNotBlank()) ideas += LifeThoughtEntry("最近的行动", title,
            status, listOfNotNull(
                item.optString("whyNow").takeIf(String::isNotBlank)
                    ?.let { "原本想做：$it" },
                item.optString("result").takeIf(String::isNotBlank)
                    ?.let { "实际结果：$it" },
            ).joinToString("\n"), factual = status == "有完成回执")
    }
    CharacterCuriosityRuntime.visibleQuestions(characterId)
        .takeLast(3).asReversed().forEach { q ->
            val question = q.optString("question").ifBlank { q.optString("topic") }
            if (question.isNotBlank()) ideas += LifeThoughtEntry(
                "还没弄清楚", question, "好奇中",
                listOfNotNull(q.optString("why").takeIf(String::isNotBlank)
                    ?.let { "为什么好奇：$it" },
                    q.optString("parentTopic").takeIf(String::isNotBlank)
                        ?.let { "从「$it」想到" },
                    q.optString("hypothesis").takeIf(String::isNotBlank)
                        ?.let { "待验证：$it" },
                    q.optString("nextStep").takeIf(String::isNotBlank)
                        ?.let { "想尝试：$it" }).joinToString("\n"))
        }
    CharacterCuriosityRuntime.activeThreads(characterId).takeLast(2).asReversed()
        .forEach { t ->
            val steps = t.optJSONArray("steps")
            val last = steps?.optJSONObject((steps.length() - 1).coerceAtLeast(0))
            if (last != null && SharedExperienceTimeline.eventsByIds(
                characterId, listOf(last.optString("evidenceId"))).isNotEmpty()) {
                val receiptId = last.optString("evidenceId")
                val transitions = mind.optJSONArray("causalTransitions")
                val newUnderstanding = (0 until (transitions?.length() ?: 0))
                    .mapNotNull { transitions?.optJSONObject(it) }
                    .lastOrNull { transition ->
                        val source = transition.optString("evidenceId")
                        source == receiptId ||
                            (source.startsWith("perception-sources:") &&
                                source.removePrefix("perception-sources:").split(":").contains(receiptId))
                    }
                val opinion = newUnderstanding?.optString("innerThought").orEmpty()
                    .ifBlank { newUnderstanding?.optJSONObject("appraisal")
                        ?.optString("meaning").orEmpty() }
                ideas += LifeThoughtEntry("正在探索", t.optString("topic"),
                    if (opinion.isNotBlank()) "已经有新想法" else "已取得实际结果",
                    listOfNotNull(
                        last.optString("receipt").takeIf(String::isNotBlank)
                            ?.let { "真实结果：${it.take(640)}" },
                        opinion.takeIf(String::isNotBlank)
                            ?.let { "自己的理解：${it.take(300)}" },
                        t.optString("question").takeIf(String::isNotBlank)
                            ?.let { "还没弄清：${it.take(180)}" },
                        t.optString("nextStep").takeIf(String::isNotBlank)
                            ?.let { "可能的下一步：${it.take(180)}" },
                    ).joinToString("\n"), factual = true)
            }
        }
    evidence.forEach { record ->
        val what = record.optString("shareWhat").trim()
        val why = record.optString("shareWhy").trim()
        ideas += LifeThoughtEntry("还想分享", what.ifBlank { "有一段经历还想分享" },
            "放在心里，还没说",
            listOfNotNull(why.takeIf(String::isNotBlank)?.let { "为什么想说：$it" },
                if (what.isBlank()) "当时没有留下具体想说的话" else null).joinToString("\n"))
    }
    val unique = ideas.filter { it.title.isNotBlank() }
        .distinctBy { item -> if (item.section == "还想分享") item.section + ":" + item.title + ":" + item.detail else item.title.replace(Regex("\\s+"), "").take(80) }
    return unique
}

@Composable
private fun PresenceLifeThreads(characterId: String, now: Instant) {
    val context = LocalContext.current
    val revisions by CharacterInnerLifeStore.revisions.collectAsState()
    val lives by CharacterLifeStore.states.collectAsState()
    val sourceRevision by SharedExperienceTimeline.revisions.collectAsState()
    val curiosityRevision by CharacterCuriosityRuntime.revisions.collectAsState()
    var expandedKey by remember(characterId) { mutableStateOf("") }
    var showOlder by remember(characterId) { mutableStateOf(false) }
    // Never scan years of causal evidence synchronously when the user taps
    // the avatar. Render the dialog first and populate these read-only cards
    // on a worker. The real stores remain the sole source of truth.
    val ideas by produceState(initialValue = emptyList<LifeThoughtEntry>(),
        characterId, now.epochSecond / 15L, revisions, lives[characterId],
        sourceRevision, curiosityRevision) {
        value = withContext(Dispatchers.Default) {
            loadPresenceLifeEntries(context, characterId, now)
        }
    }
    val visible = if (showOlder) ideas else ideas.take(4)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("心里的那些事", fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                color = Color(0xFF28282A))
        }
        if (visible.isEmpty()) {
            Text("现在没有特别想做或正在琢磨的事。",
                color = Color(0xFF858388), fontSize = 14.sp)
        }
        visible.forEachIndexed { index, item ->
            val key = "${item.section}-${item.title}-$index"
            val expanded = expandedKey == key
            Surface(
                modifier = Modifier.fillMaxWidth(),
                onClick = { expandedKey = if (expanded) "" else key },
                color = if (item.factual) Color(0xFFF3F7F4) else Color(0xFFF8F7F6),
                shape = RoundedCornerShape(19.dp),
            ) {
                Column(Modifier.padding(horizontal = 15.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(item.section, color = Color(0xFF68666A), fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        Text(item.status, color = if (item.factual) Color(0xFF3C7C65)
                            else Color(0xFF969197), fontSize = 10.5.sp)
                        item.onDelete?.let { delete ->
                            TextButton(onClick = delete) {
                                Text("删除", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    Text(item.title, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                        color = Color(0xFF242326), lineHeight = 23.sp,
                        maxLines = if (expanded) 12 else 3,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (item.detail.isNotBlank()) {
                        if (expanded) {
                            HorizontalDivider(color = Color(0xFFE5E2E2))
                            Text(item.detail, fontSize = 13.sp, lineHeight = 20.sp,
                                color = Color(0xFF67656B))
                        }
                    }
                }
            }
        }
        if (ideas.size > 4) {
            TextButton(onClick = { showOlder = !showOlder },
                modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(if (showOlder) "收起其他想法" else "再看看其他${ideas.size - 4}件事")
            }
        }
    }
}

@Composable
private fun PresenceMoodCard(label: String, mood: String, cause: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFF5F4F2),
        shape = RoundedCornerShape(19.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(label, fontSize = 11.sp, color = Color(0xFF777279))
            Text(mood, fontSize = 19.sp, lineHeight = 27.sp,
                fontWeight = FontWeight.Medium, color = Color(0xFF292529))
            if (cause.isNotBlank()) {
                Text(cause, fontSize = 14.sp, lineHeight = 22.sp, color = Color(0xFF59555A))
            }
        }
    }
}

/** UI-only projection: do not expose model-context evidence or simulated body descriptions. */
private fun DriveReading.personalDetail(): String {
    if (!evidenceKnown || kind == DriveKind.FOOD || kind == DriveKind.DRINK) return ""
    val own = basis.substringBefore("；另外的生活线索：")
    return when {
        own.startsWith("本人上次自评（") -> own.substringAfter("）：", "").trim()
        own.startsWith("本人上次自评；") -> own.substringAfter("；目标=", "")
            .substringBefore("；状态=").trim()
        else -> ""
    }
}

@Composable
private fun CharacterVitalsPanel(characterId: String, now: Instant, revision: Long) {
    var expanded by remember(characterId) { mutableStateOf(true) }
    var selectedDrive by remember(characterId) { mutableStateOf<DriveKind?>(null) }
    var drives by remember(characterId) { mutableStateOf<List<DriveReading>?>(null) }
    LaunchedEffect(characterId, revision, now, expanded) {
        if (expanded) {
            drives = withContext(Dispatchers.IO) {
                DigitalLifeDriveContext.readings(characterId,
                    MigratedDomainStores.characters.get(characterId).displayName, now)
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 5.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        HorizontalDivider(color = Color(0xFFEAE6E5), thickness = 1.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("内在欲求", Modifier.weight(1f), fontSize = 17.sp,
                fontWeight = FontWeight.Medium, color = Color(0xFF292529))
            TextButton(onClick = {
                expanded = !expanded
                if (!expanded) selectedDrive = null
            }) {
                Text(if (expanded) "收起" else "展开", fontSize = 12.sp, color = Color(0xFF777279))
            }
        }
        if (expanded) {
            val currentDrives = drives
            if (currentDrives == null) {
                Text("读取中…", fontSize = 12.sp, color = Color(0xFF777279))
            } else if (currentDrives.isEmpty()) {
                Text("暂无记录", fontSize = 12.sp, color = Color(0xFF777279))
            } else {
                currentDrives.forEach { drive ->
                    key(drive.kind) {
                        val detail = drive.personalDetail()
                        val open = selectedDrive == drive.kind && detail.isNotBlank()
                        val rowModifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                            .then(if (detail.isNotBlank()) Modifier.clickable {
                                selectedDrive = if (open) null else drive.kind
                            } else Modifier)
                        Row(rowModifier, verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(drive.kind.label, Modifier.width(76.dp), fontSize = 13.sp,
                                color = Color(0xFF514E52))
                            if (drive.evidenceKnown) {
                                LinearProgressIndicator(
                                    progress = { drive.value.toFloat().coerceIn(0f, 1f) },
                                    modifier = Modifier.weight(1f).height(5.dp),
                                    color = Color(0xFF9B91A6), trackColor = Color(0xFFEAE8E7),
                                )
                            } else Spacer(Modifier.weight(1f))
                            Text(if (drive.evidenceKnown) (drive.value * 100).toInt().toString() else "未知",
                                Modifier.width(34.dp), fontSize = 12.sp,
                                color = Color(0xFF514E52),
                                textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            Box(Modifier.width(14.dp), contentAlignment = Alignment.Center) {
                                if (detail.isNotBlank()) {
                                    Text(if (open) "−" else "+", fontSize = 14.sp, color = Color(0xFF777279))
                                }
                            }
                        }
                        if (open) {
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 5.dp),
                                color = Color(0xFFF5F4F2),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(detail, Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                                    fontSize = 13.sp, lineHeight = 21.sp, color = Color(0xFF59555A))
                            }
                        }
                    }
                }
            }
        }
    }
}
