package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.core.*
import com.jiacimu.lulu.data.*
import com.jiacimu.lulu.design.LuluColors
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal fun recordTime(at: Instant): String = at.atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

/** Cancel stale tab/role/search reads and never run database projections on the UI thread. */
@Composable
private fun <T> memoryRead(vararg keys: Any?, read: suspend () -> T): T? {
    val result = remember(*keys) { mutableStateOf<T?>(null) }
    LaunchedEffect(*keys) {
        result.value = withContext(Dispatchers.IO) { read() }
    }
    return result.value
}

private data class RememberedRequest(
    val memories: List<MemoryEntry>?,
    val life: List<LexiconEntry>?,
    val concerns: List<LexiconEntry>?,
    val knowledgeRevision: Any?,
    val timelineRevision: Any?,
    val validityRevision: Any?,
    val count: Int,
    val retry: Int,
)

// Filter before source verification; read only enough valid rows for the requested page.
// The source projection still performs the existing ownership/revision/recall checks.
private fun memoryOnlyPage(characterId: String, candidates: List<MemoryEntry>, count: Int): List<CharacterRememberedItem> {
    val ordered = candidates.sortedWith(compareByDescending<MemoryEntry> { it.isCoreMemory() }
        .thenByDescending { it.occurredAt ?: it.createdAt })
    val seen = hashSetOf<String>()
    val page = mutableListOf<CharacterRememberedItem>()
    for (batch in ordered.chunked(64)) {
        for (row in CharacterRecordProjection.remembered(characterId, batch, emptyList(), emptyList())) {
            val identity = if (row.sourceIds.isEmpty()) row.id
                else row.sourceIds.sorted().joinToString("|") + ":" + row.content.filterNot(Char::isWhitespace)
            if (seen.add(identity)) page.add(row)
            if (page.size > count) return page
        }
    }
    return page
}

private fun projectRemembered(characterId: String, area: Int, perspectiveFilter: String,
    search: String, pagedMemory: Boolean, input: RememberedRequest): List<CharacterRememberedItem> {
    val query = search.trim()
    val sourceRows = when {
        area == 0 && perspectiveFilter == "all" -> {
            val memoryCandidates = input.memories.orEmpty().filter { memory ->
                query.isEmpty() || ("记住的事" + memory.content).contains(query, true)
            }
            val pagedMemories = memoryOnlyPage(characterId, memoryCandidates, input.count)
            val extras = CharacterRecordProjection.remembered(
                characterId,
                emptyList(),
                CharacterLearningLedger.listInsights(characterId),
                input.life.orEmpty() + input.concerns.orEmpty(),
            ).let { rows ->
                if (query.isEmpty()) rows
                else rows.filter { (it.title + it.content).contains(query, true) }
            }
            (pagedMemories + extras).distinctBy { item ->
                if (item.sourceIds.isEmpty()) item.id
                else item.sourceIds.sorted().joinToString("|") + ":" + item.content.filterNot(Char::isWhitespace)
            }.sortedWith(
                compareByDescending<CharacterRememberedItem> { it.memory?.isCoreMemory() == true }
                    .thenByDescending { it.at }
            )
        }
        pagedMemory -> {
            val candidates = input.memories.orEmpty().filter { memory ->
                (if (area == 1) memory.isCoreMemory() else
                    memory.perspective == if (perspectiveFilter == "record")
                        MemoryPerspective.Record else MemoryPerspective.Subjective) &&
                    (query.isEmpty() || ("记住的事" + memory.content).contains(query, true))
            }
            memoryOnlyPage(characterId, candidates, input.count)
        }
        area == 4 -> CharacterRecordProjection.remembered(characterId, emptyList(),
            CharacterLearningLedger.listInsights(characterId), emptyList())
        perspectiveFilter == "life" -> lexiconsWithLiveSources(
            input.life.orEmpty().filter {
                it.characterId == characterId &&
                    (query.isEmpty() || (it.title + it.content).contains(query, true))
            },
            characterId,
        ).map { note -> CharacterRememberedItem("note:${note.id}", note.title,
                note.content, note.updatedAt, note.sourceEventIds, note = note) }
            .sortedByDescending { it.at }
        else -> CharacterRecordProjection.remembered(characterId, input.memories.orEmpty(),
            CharacterLearningLedger.listInsights(characterId), input.life.orEmpty() + input.concerns.orEmpty())
    }
    return if (pagedMemory || query.isEmpty()) sourceRows else sourceRows.filter { row ->
        (row.title + row.content).contains(query, true)
    }
}

internal enum class MemoryDeletionKind { Memory, Note, Insight, Growth, Timeline }
internal data class MemoryDeletionTarget(val kind: MemoryDeletionKind, val id: String)
internal data class MemoryBatchResult(val removed: Int, val failed: Int)

internal fun CharacterRememberedItem.deletionTarget(): MemoryDeletionTarget? = when {
    memory != null -> MemoryDeletionTarget(MemoryDeletionKind.Memory, memory.id)
    note != null -> MemoryDeletionTarget(MemoryDeletionKind.Note, note.id)
    insight != null -> MemoryDeletionTarget(MemoryDeletionKind.Insight, insight.sourceEvidenceId)
    else -> null
}

internal suspend fun deleteMemorySelection(
    targets: Collection<MemoryDeletionTarget>,
    delete: suspend (MemoryDeletionTarget) -> Boolean,
): MemoryBatchResult {
    var removed = 0
    var failed = 0
    for (target in targets.distinct()) {
        try {
            if (delete(target)) removed++ else failed++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed++
        }
    }
    return MemoryBatchResult(removed, failed)
}

internal fun deleteMemoryTarget(owner: String, target: MemoryDeletionTarget): Boolean = when (target.kind) {
    MemoryDeletionKind.Memory -> LuluRepositories.memory.deleteOwnedMemory(target.id, owner)
    MemoryDeletionKind.Note -> LuluRepositories.lexicon.deleteLifeMemory(owner, target.id)
    MemoryDeletionKind.Insight -> CharacterLearningLedger.deleteInsight(owner, target.id)
    MemoryDeletionKind.Growth -> CharacterDevelopmentStore.retire(owner, target.id)
    MemoryDeletionKind.Timeline -> {
        if (SharedExperienceTimeline.eventsByIds(owner, listOf(target.id)).isEmpty()) false
        else {
            SharedExperienceTimeline.deleteEvent(target.id)
            true
        }
    }
}

/** Desktop and personal navigation share the same original sources and deletion paths. */
@Composable
fun MemoryFeatureScreen(onBack: () -> Unit, personalCharacterId: String? = null,
    startInCore: Boolean = false, initialCharacterId: String? = null,
    startInTimeline: Boolean = false) {
    val repository = LuluRepositories.memory
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    var characterId by rememberSaveable(personalCharacterId, initialCharacterId) {
        mutableStateOf(personalCharacterId ?: initialCharacterId ?: characters.keys.firstOrNull() ?: "lulu")
    }
    var area by rememberSaveable(startInTimeline, startInCore) {
        mutableIntStateOf(if (startInTimeline) 2 else if (startInCore) 1 else 0)
    }
    var search by rememberSaveable(characterId) { mutableStateOf("") }
    var perspectiveFilter by rememberSaveable(characterId) { mutableStateOf("all") }
    var characterMenu by remember { mutableStateOf(false) }
    var management by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<MemoryEntry?>(null) }
    var editingNote by remember { mutableStateOf<LexiconEntry?>(null) }
    var deletingEvent by remember { mutableStateOf<SharedTimelineEvent?>(null) }
    var selecting by remember(characterId, area, search, perspectiveFilter) { mutableStateOf(false) }
    var selected by remember(characterId, area, search, perspectiveFilter) {
        mutableStateOf<Set<MemoryDeletionTarget>>(emptySet())
    }
    var allTargets by remember(characterId, area, search, perspectiveFilter) {
        mutableStateOf<Set<MemoryDeletionTarget>>(emptySet())
    }
    var loadingAll by remember(characterId, area, search, perspectiveFilter) { mutableStateOf(false) }
    var confirmBatchDelete by remember(characterId, area, search, perspectiveFilter) { mutableStateOf(false) }
    var batchDeleting by remember { mutableStateOf(false) }
    fun exitSelection() {
        selecting = false
        selected = emptySet()
        allTargets = emptySet()
        confirmBatchDelete = false
    }
    fun toggleSelection(target: MemoryDeletionTarget) {
        if (batchDeleting || loadingAll) return
        if (!selecting) {
            selecting = true
            selected = setOf(target)
        } else {
            selected = if (target in selected) selected - target else selected + target
        }
    }
    BackHandler(enabled = selecting) { if (!batchDeleting) exitSelection() }
    var count by rememberSaveable(characterId, area, search) { mutableIntStateOf(40) }
    val memoryTab = area == 0 || area == 1 || area == 4
    val memoryRows = if (area == 0 || area == 1 || management) key(characterId) {
        val rows by remember(characterId) {
            repository.observeMemories(characterId).distinctUntilChanged().flowOn(Dispatchers.Default)
        }.collectAsState(initial = null as List<MemoryEntry>?)
        rows
    } else null
    val memories = memoryRows.orEmpty()
    val validityRevision by MemoryValidityStore.revisions.collectAsState()
    val lifeRows = if (area == 0 && perspectiveFilter in setOf("all", "life")) key(characterId) {
        val rows by remember(characterId) {
            LuluRepositories.lexicon.observeEntries(characterId, LexiconSection.Life).distinctUntilChanged().flowOn(Dispatchers.Default)
        }.collectAsState(initial = null as List<LexiconEntry>?)
        rows
    } else null
    val concernRows = if (area == 0 && perspectiveFilter == "all") key(characterId) {
        val rows by remember(characterId) {
            LuluRepositories.lexicon.observeEntries(characterId, LexiconSection.Concern).distinctUntilChanged().flowOn(Dispatchers.Default)
        }.collectAsState(initial = null as List<LexiconEntry>?)
        rows
    } else null
    val knowledgeRevision by CharacterLearningLedger.revisions.collectAsState()
    val ownerRevision by CharacterDevelopmentStore.revisions.collectAsState()
    val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
    val mindRevision by CharacterInnerLifeStore.revisions.collectAsState()
    val ownerFacts = if (area == 3) memoryRead(characterId, ownerRevision, timelineRevision) {
        CharacterDevelopmentStore.active(characterId)
            .filter { it.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                DevelopmentKind.UserFact, DevelopmentKind.UserImpression, DevelopmentKind.VerifiedMethod) }
            .sortedByDescending { it.createdAt }
    }.orEmpty() else emptyList()
    val experientialGrowth = if (area == 4) memoryRead(characterId, ownerRevision, timelineRevision, search) {
        experientialGrowthRows(characterId, search)
    }.orEmpty() else emptyList()
    val ownerMatches = remember(ownerFacts, search) { ownerFacts.filter {
        search.isBlank() || (it.kind.label + it.slot + it.content).contains(search.trim(), ignoreCase = true)
    } }
    // A readable projection of the original per-character learning records.
    // Category comes from the model's stable slot, not a second profile database.
    val ownerGroups = remember(ownerMatches) { ownerMatches.groupBy { record ->
        when {
            record.kind == DevelopmentKind.VerifiedMethod -> "相处与陪伴"
            record.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit) -> "喜好与日常习惯"
            record.kind == DevelopmentKind.UserImpression -> "尚待确认的印象"
            record.slot.startsWith("user:appearance:") -> "外貌与身体"
            record.slot.startsWith("user:personality:") -> "性格与心理"
            record.slot.startsWith("user:life:") -> "生活日常"
            record.slot.startsWith("user:experience:") -> "个人经历"
            record.slot.startsWith("user:ability:") -> "能力与特点"
            record.slot.startsWith("user:relationship:") -> "重要的人与关系"
            else -> "其他关于主人的认识"
        }
    } }
    val observedRoutines = if (area == 3) memoryRead(characterId, timelineRevision) {
        UserRoutinePatterns.recent(characterId)
    }.orEmpty() else emptyList()
    val matchingRoutines = observedRoutines.filter { pattern ->
        search.isBlank() || (pattern.label + pattern.timeLabel).contains(search.trim(), ignoreCase = true)
    }
    val scope = rememberCoroutineScope()
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(characters.keys, personalCharacterId) {
        if (personalCharacterId == null && characterId !in characters && characters.isNotEmpty())
            characterId = characters.keys.first()
    }
    // Keep one completed read visible during background refresh; conflate busy revisions
    // rather than repeatedly cancelling an expensive projection before it can finish.
    val pagedMemory = area == 1 || (area == 0 && perspectiveFilter in setOf("all", "record", "subjective"))
    var retryRead by remember(characterId, area, perspectiveFilter, search) { mutableIntStateOf(0) }
    val rememberedRequest = RememberedRequest(memoryRows, lifeRows, concernRows,
        if (area == 4 || (area == 0 && perspectiveFilter == "all")) knowledgeRevision else null,
        timelineRevision, validityRevision, if (pagedMemory) count else 0, retryRead)
    val rememberedResult = if (memoryTab) key(characterId, area, perspectiveFilter, search) {
        val request by rememberUpdatedState(rememberedRequest)
        val result by produceState<Result<List<CharacterRememberedItem>>?>(null) {
            if (search.isNotBlank()) delay(200)
            snapshotFlow { request }.conflate().collect { input ->
                val ready = when {
                    area == 4 -> true
                    area == 0 && perspectiveFilter == "life" -> input.life != null
                    area == 0 && perspectiveFilter == "all" ->
                        input.memories != null && input.life != null && input.concerns != null
                    else -> input.memories != null
                }
                if (ready) {
                    try {
                        val rows = withContext(Dispatchers.IO) {
                            projectRemembered(characterId, area, perspectiveFilter, search, pagedMemory, input)
                        }
                        value = Result.success(rows)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        value = Result.failure(failure)
                    }
                }
            }
        }
        result
    } else null
    val remembered = rememberedResult?.getOrNull().orEmpty()
    val visibleRemembered = if (area == 0) remembered else emptyList()
    val coreRemembered = if (area == 1) remembered else emptyList()
    val growthRecords = if (area == 4) remembered else emptyList()
    val activeCoreCount = if (area == 1) memoryRead(characterId, memories, timelineRevision, validityRevision) {
        CoreMemoryDelivery.active(characterId).size
    } ?: 0 else 0
    val timelinePage = if (area == 2) key(characterId, search) {
        val page by produceState<List<SharedTimelineEvent>?>(null, timelineRevision, count) {
            // Keep the current rows while loading the next page or refreshing a revision.
            // A different character or search starts with an empty, isolated result.
            if (search.isNotBlank()) delay(200)
            value = withContext(Dispatchers.IO) {
                SharedExperienceTimeline.browseEvents(characterId, search, count + 1)
            }
        }
        page
    } else null
    val timeline = timelinePage.orEmpty().take(count)
    val timelineHasMore = (timelinePage?.size ?: 0) > count
    val allSelected = allTargets.isNotEmpty() && selected.containsAll(allTargets)
    LuluCssScaffold(containerColor = LuluColors.Paper, snackbarHost = { SnackbarHost(notices) }, topBar = {
        if (selecting) {
            LuluCssTopAppBar(
                title = { Text("已选 ${selected.size} 条") },
                centered = true,
                navigationIcon = { IconButton(onClick = ::exitSelection, enabled = !batchDeleting) {
                    Icon(Icons.Outlined.Close, "退出多选")
                } },
                actions = {
                    TextButton(enabled = !batchDeleting && !loadingAll, onClick = {
                        if (allSelected) {
                            selected = emptySet()
                        } else {
                            loadingAll = true
                            scope.launch {
                                try {
                                    val targets = withContext(Dispatchers.IO) {
                                        if (area == 2) SharedExperienceTimeline.browseEvents(characterId, search, Int.MAX_VALUE)
                                            .map { MemoryDeletionTarget(MemoryDeletionKind.Timeline, it.id) }
                                        else projectRemembered(characterId, area, perspectiveFilter, search, pagedMemory,
                                            rememberedRequest.copy(count = Int.MAX_VALUE)).mapNotNull { it.deletionTarget() } +
                                            if (area == 4) experientialGrowthRows(characterId, search).map {
                                                MemoryDeletionTarget(MemoryDeletionKind.Growth, it.id)
                                            } else emptyList()
                                    }
                                    if (selecting) {
                                        allTargets = targets.toSet()
                                        selected = allTargets
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    scope.launch { notices.showSnackbar("读取全部记录失败，请重试") }
                                } finally {
                                    loadingAll = false
                                }
                            }
                        }
                    }) { Text(if (loadingAll) "读取中…" else if (allSelected) "取消全选" else "全选") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = LuluColors.Paper),
            )
        } else LuluCssTopAppBar(title = { Column {
            Text("记忆", fontWeight = FontWeight.SemiBold)
            if (personalCharacterId != null) Text(characters[characterId]?.displayName.orEmpty(),
                fontSize = 12.sp, color = LuluColors.Muted)
        } }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回") } },
            actions = {
                if (personalCharacterId == null) Box {
                    TextButton(onClick = { characterMenu = true }) {
                        Text(characters[characterId]?.displayName ?: "选择角色")
                        Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(17.dp))
                    }
                    DropdownMenu(characterMenu, onDismissRequest = { characterMenu = false }) {
                        characters.values.sortedBy { it.displayName }.forEach { character ->
                            DropdownMenuItem(text = { Text(character.displayName) }, onClick = {
                                characterId = character.characterId; characterMenu = false
                            })
                        }
                    }
                }
                IconButton(onClick = {
                    editingMemory = MemoryEntry(UUID.randomUUID().toString(), characterId, "", MemoryKind.Fact,
                        "手动", null, Instant.now(), 5, false, true)
                }) { Icon(Icons.Outlined.Add, "添加记忆") }
                IconButton(onClick = { management = true }) { Icon(Icons.Outlined.MoreHoriz, "记忆管理") }
            }, colors = TopAppBarDefaults.topAppBarColors(containerColor = LuluColors.Paper))
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            val tabs = listOf(0 to "记住的事", 4 to "成长", 1 to "核心记忆", 2 to "原始时间线", 3 to "关于主人")
            CharacterSectionTabs(tabs.map { it.second }, tabs.indexOfFirst { it.first == area },
                onSelect = { area = tabs[it].first })
            if (!selecting) OutlinedTextField(value = search, onValueChange = { search = it }, singleLine = true,
                placeholder = { Text(when (area) {
                    2 -> "搜索原始记录"
                    3 -> "搜索主人档案"
                    4 -> "搜索成长心得"
                    else -> "搜索记忆"
                }) },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                shape = RoundedCornerShape(16.dp))
            if (area == 0 && !selecting) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "全部", "life" to "生活近况",
                        "record" to "客观记录", "subjective" to "角色主观").forEach { (key, label) ->
                        FilterChip(selected = perspectiveFilter == key,
                            onClick = { perspectiveFilter = key }, label = { Text(label) })
                    }
                }
            }
            if (area == 2 && !selecting) {
                TextButton(onClick = { selecting = true }, modifier = Modifier.padding(horizontal = 18.dp)) {
                    Icon(Icons.Outlined.Checklist, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("多选删除")
                }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (area == 3) {
                    if (matchingRoutines.isNotEmpty()) {
                        item(key = "routine-heading") {
                            Text("我发现的小习惯", fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp, color = LuluColors.Ink)
                        }
                        items(matchingRoutines.take(12), key = { "routine:${it.activity}:${it.approximateMinute}" }) { pattern ->
                            var expanded by remember(pattern.sourceIds) { mutableStateOf(false) }
                            CharacterRecordCard {
                                Text(pattern.label, fontSize = 16.sp, color = LuluColors.Ink)
                                Text("近45天在${pattern.days}个不同日期出现 · 通常约${pattern.timeLabel}",
                                    color = LuluColors.Muted, fontSize = 12.sp)
                                Text("仅记录真实发生过的活动，不代表每天固定如此，也不能推断主人已入睡。",
                                    color = LuluColors.Muted, fontSize = 12.sp)
                                TextButton(onClick = { expanded = !expanded }) {
                                    Text(if (expanded) "收起依据" else "查看真实记录")
                                }
                                if (expanded) CharacterEvidenceDetails(characterId, pattern.sourceIds, showInfluences = false)
                            }
                        }
                    }
                    if (ownerMatches.isEmpty() && matchingRoutines.isEmpty()) item {
                        Text("还没有关于主人的个人认识；新的真实经历会逐渐丰富档案", color = LuluColors.Muted)
                    }
                    ownerGroups.forEach { (section, records) ->
                        item(key = "owner-heading:$section") {
                            Text(section, fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp, color = LuluColors.Ink)
                        }
                        items(records.take(count), key = { "owner:${it.id}" }) { record ->
                        var expanded by remember(record.id) { mutableStateOf(false) }
                        CharacterRecordCard {
                            Text(record.kind.label, color = LuluColors.Muted, fontSize = 12.sp)
                            Text(record.content, fontSize = 16.sp, lineHeight = 24.sp)
                            Text(when (record.kind) {
                                DevelopmentKind.UserImpression -> "尚未得到主人确认"
                                DevelopmentKind.UserFact -> "主人曾亲口告诉我"
                                DevelopmentKind.UserPreference -> "主人表达过的偏好"
                                DevelopmentKind.UserHabit -> "自述或跨日行为依据"
                                DevelopmentKind.VerifiedMethod -> "有真实相处反馈"
                                else -> if (record.maturity == DevelopmentMaturity.Established)
                                    "多次得到支持" else "初步认识"
                            }, color = LuluColors.Muted, fontSize = 11.sp)
                            TextButton(onClick = { expanded = !expanded }) {
                                Text(if (expanded) "收起依据" else "查看来源")
                            }
                            if (expanded) {
                                CharacterEvidenceDetails(characterId,
                                    record.evidence.keys + record.counterEvidence.keys, showInfluences = false)
                                TextButton(onClick = { CharacterDevelopmentStore.retire(characterId, record.id) }) {
                                    Text("撤回这项认识", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    }
                } else if (area != 2) {
                    val rows = when (area) {
                        1 -> coreRemembered
                        4 -> growthRecords
                        else -> visibleRemembered
                    }
                    if (area == 1) item(key = "core-intro") {
                        Surface(color = Color(0xFFE8F3EF),
                            shape = RoundedCornerShape(17.dp)) {
                            Column(Modifier.fillMaxWidth().padding(15.dp)) {
                                Text("核心记忆 · $activeCoreCount 条常驻",
                                    color = Color(0xFF315C57), fontWeight = FontWeight.SemiBold)
                                Text("直接进入每次角色请求的固定上下文，不依靠话题检索。" +
                                    "点一条记忆的「查看来源与影响」可编辑、取消核心或删除。",
                                    fontSize = 12.sp, lineHeight = 19.sp,
                                    color = Color(0xFF607F77))
                            }
                        }
                    }
                    if (rememberedResult == null) item {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在读取记忆…", color = LuluColors.Muted)
                    } else if (rememberedResult.isFailure) item {
                        Text("记忆读取失败，请重试", color = LuluColors.Muted)
                        TextButton(onClick = { retryRead++ }) { Text("重新读取") }
                    } else if (rows.isEmpty() && (area != 4 || experientialGrowth.isEmpty())) item {
                        Text(when {
                            area == 1 -> "还没有核心记忆，点右上角 + 创建或把已有记忆设为核心"
                            area == 4 && search.isBlank() -> "还没有保存的成长心得"
                            area == 4 -> "还没有匹配的成长心得"
                            else -> "还没有匹配的记忆"
                        }, color = LuluColors.Muted)
                    }
                    if (area == 4) items(experientialGrowth.take(count), key = { "experience:${it.id}" }) { record ->
                        var expanded by remember(record.id) { mutableStateOf(false) }
                        val target = MemoryDeletionTarget(MemoryDeletionKind.Growth, record.id)
                        SelectableMemoryCard(selecting, target in selected, { toggleSelection(target) },
                            onOpen = { expanded = !expanded }) {
                            Text(record.kind.label, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(record.content, fontSize = 14.sp)
                            Text(recordTime(record.createdAt), color = LuluColors.Muted, fontSize = 11.sp)
                            if (!selecting) TextButton(onClick = { expanded = !expanded }) {
                                Text(if (expanded) "收起依据" else "查看依据")
                            }
                            if (expanded && !selecting) {
                                CharacterEvidenceDetails(characterId, record.evidence.keys + record.counterEvidence.keys, showInfluences = false)
                                TextButton(onClick = { scope.launch(Dispatchers.IO) { CharacterDevelopmentStore.retire(characterId, record.id) } }) {
                                    Text("撤回这项认识", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    items(rows.take(count), key = { it.id }) { row ->
                        val target = row.deletionTarget()
                        RememberedItemCard(row, characterId, selecting, target != null && target in selected,
                            onSelect = { target?.let(::toggleSelection) }, onEdit = {
                            editingMemory = row.memory; editingNote = row.note
                        }, onDelete = { scope.launch {
                            row.memory?.let { repository.delete(it.id) }
                            row.note?.let { LuluRepositories.lexicon.delete(it.id) }
                            row.insight?.let { CharacterLearningLedger.deleteInsight(characterId, it.sourceEvidenceId) }
                        } }, onPin = { row.memory?.let { scope.launch { repository.togglePinned(it.id) } } },
                            onRecall = { row.memory?.let { scope.launch { repository.toggleRecall(it.id) } } })
                    }
                } else {
                    if (timelinePage == null) item { Text("正在读取原始记录…", color = LuluColors.Muted) }
                    else if (timeline.isEmpty()) item { Text("还没有匹配的原始记录", color = LuluColors.Muted) }
                    items(timeline.take(count), key = { it.id }) { event ->
                        val target = MemoryDeletionTarget(MemoryDeletionKind.Timeline, event.id)
                        CharacterOriginalEventCard(event, timelineRevision, mindRevision, selecting,
                            target in selected, onSelect = { toggleSelection(target) },
                            onDelete = { deletingEvent = event })
                    }
                }
                val total = when (area) {
                    1 -> coreRemembered.size
                    2 -> timeline.size
                    3 -> ownerMatches.size
                    4 -> maxOf(growthRecords.size, experientialGrowth.size)
                    else -> visibleRemembered.size
                }
                if (total > count || (area == 2 && timelineHasMore)) item { TextButton(onClick = { count += 40 }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (area == 2 || pagedMemory) "继续加载" else "继续加载 · 还有 ${total - count} 条")
                } }
            }
            if (selecting) {
                Surface(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(18.dp), color = Color.White,
                    border = BorderStroke(1.dp, LuluColors.Border)) {
                    Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                        if (area == 1) TextButton(enabled = selected.isNotEmpty() && !batchDeleting && !loadingAll,
                            onClick = {
                                val owner = characterId
                                val ids = selected.filter { it.kind == MemoryDeletionKind.Memory }.mapTo(hashSetOf()) { it.id }
                                batchDeleting = true
                                scope.launch {
                                    try {
                                        val changed = withContext(Dispatchers.IO) { repository.clearCoreStatus(owner, ids) }
                                        exitSelection()
                                        scope.launch { notices.showSnackbar("已取消 $changed 条核心记忆") }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        scope.launch { notices.showSnackbar("取消核心失败，请重试") }
                                    } finally {
                                        batchDeleting = false
                                    }
                                }
                            }) { Text("取消核心") }
                        TextButton(enabled = selected.isNotEmpty() && !batchDeleting && !loadingAll,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            onClick = { confirmBatchDelete = true }) { Text("删除所选") }
                    }
                }
            }
        }
    }
    if (management) MemoryManagementSheet(characterId, personalCharacterId != null, memories,
        onDismiss = { management = false }, onNotice = { scope.launch { notices.showSnackbar(it) } })
    editingMemory?.let { memory ->
        MemoryEditorDialog(memory, isNew = memory.content.isBlank(), onDismiss = { editingMemory = null },
            onSave = { scope.launch { repository.save(it) }; editingMemory = null },
            onDelete = { scope.launch { repository.delete(memory.id) }; editingMemory = null })
    }
    editingNote?.let { note ->
        LexiconEditorDialogV2(note, isNew = false, onDismiss = { editingNote = null },
            onSave = { scope.launch { LuluRepositories.lexicon.save(it) }; editingNote = null },
            onDelete = { scope.launch { LuluRepositories.lexicon.delete(note.id) }; editingNote = null })
    }
    if (confirmBatchDelete) {
        val originalTimeline = area == 2
        AlertDialog(
            onDismissRequest = { if (!batchDeleting) confirmBatchDelete = false },
            title = { Text(if (originalTimeline) "删除选中的原始记录？" else "删除选中的记忆？") },
            text = { Text(if (originalTimeline)
                "将删除所选 ${selected.size} 条原始记录，并撤回依赖这些证据的记忆、学习理解和人物变化。"
                else "将删除所选 ${selected.size} 条记忆，不影响原始聊天记录。") },
            confirmButton = {
                TextButton(enabled = !batchDeleting, onClick = {
                    val owner = characterId
                    val targets = selected.toList()
                    batchDeleting = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                deleteMemorySelection(targets) { deleteMemoryTarget(owner, it) }
                            }
                            exitSelection()
                            val label = if (originalTimeline) "原始记录" else "记忆"
                            val message = "已删除 ${result.removed} 条$label" +
                                if (result.failed > 0) "，${result.failed} 条未删除" else ""
                            scope.launch { notices.showSnackbar(message) }
                        } finally {
                            batchDeleting = false
                        }
                    }
                }) { Text(if (batchDeleting) "正在删除" else "确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !batchDeleting, onClick = { confirmBatchDelete = false }) { Text("取消") }
            },
        )
    }
    deletingEvent?.let { event ->
        AlertDialog(onDismissRequest = { deletingEvent = null }, title = { Text("删除这条原始记录？") },
            text = { Text("依赖它的记忆、学习理解和人物变化会同步撤回。") },
            confirmButton = { TextButton(onClick = {
                SharedExperienceTimeline.deleteEvent(event.id); deletingEvent = null
            }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deletingEvent = null }) { Text("取消") } })
    }
}

@Composable
internal fun CharacterRecordCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = modifier, color = Color.White, shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, LuluColors.Border)) {
        Column(Modifier.fillMaxWidth().padding(17.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

private fun experientialGrowthRows(characterId: String, search: String) =
    CharacterDevelopmentStore.active(characterId)
        .filter { it.personaField.isBlank() && !it.kind.isOwnerKnowledge && it.kind != DevelopmentKind.VerifiedMethod }
        .filter { search.isBlank() || (it.kind.label + it.slot + it.content).contains(search.trim(), true) }
        .sortedByDescending { it.createdAt }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SelectableMemoryCard(selecting: Boolean, selected: Boolean, onSelect: () -> Unit,
    onOpen: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val haptics = LocalHapticFeedback.current
    val modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .then(if (selecting) Modifier.semantics { this.selected = selected } else Modifier)
        .combinedClickable(
            onClick = if (selecting) onSelect else onOpen,
            onLongClickLabel = "选择此条",
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                if (!selecting || !selected) onSelect()
            },
        )
    CharacterRecordCard(modifier) {
        if (selecting) {
            Row(verticalAlignment = Alignment.Top) {
                Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.padding(end = 10.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        } else content()
    }
}

@Composable
private fun RememberedItemCard(row: CharacterRememberedItem, characterId: String,
    selecting: Boolean, selected: Boolean, onSelect: () -> Unit, onEdit: () -> Unit,
    onDelete: () -> Unit, onPin: () -> Unit, onRecall: () -> Unit) {
    var expanded by rememberSaveable(row.id) { mutableStateOf(false) }
    SelectableMemoryCard(selecting, selected, onSelect, onOpen = { expanded = !expanded }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (row.insight != null) "${if (row.insight.interactionReflection) "相处反思经验" else if (row.insight.fromExperience) "相处与工具经验" else "知识与理解"} · ${row.title}" else row.title,
                color = LuluColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (row.memory?.isCoreMemory() == true) Icon(Icons.Outlined.PushPin, "置顶记忆", Modifier.size(16.dp))
        }
        Text(row.content, fontSize = 16.sp, lineHeight = 25.sp, color = LuluColors.Ink)
        row.insight?.sourceLabel?.takeIf(String::isNotBlank)?.let {
            Text(it, color = LuluColors.Muted, fontSize = 12.sp)
        }
        Text(recordTime(row.at), fontSize = 11.sp, color = LuluColors.Muted)
        if (!selecting) TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
            Text(if (expanded) "收起详情" else "查看来源与影响")
        }
        if (expanded && !selecting) {
            val knowledgeRevision by CharacterLearningLedger.revisions.collectAsState()
            val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
            val trail = memoryRead(characterId, row.id, knowledgeRevision, timelineRevision) {
                row.insight?.let { CharacterLearningLedger.growthTrace(characterId,
                    sourceEvidenceId = it.sourceEvidenceId).filter { it.label != "读后形成暂定理解" } }.orEmpty()
            }.orEmpty()
            row.insight?.let { insight ->
                if (insight.sourceExcerpt.isNotBlank()) {
                    Text(if (insight.interactionReflection) "当时的用户反馈" else "当时读到的原文", color = LuluColors.Muted, fontSize = 12.sp)
                    Text(insight.sourceExcerpt, fontSize = 13.sp, lineHeight = 21.sp)
                }
                listOf("仍不确定" to insight.uncertainty, "还想弄清" to insight.question,
                    "可能适用" to insight.applicableWhen, "不适用/停止条件" to insight.avoidWhen).filter { it.second.isNotBlank() }.forEach {
                    Text("${it.first}：${it.second}", fontSize = 13.sp)
                }
                if (trail.isNotEmpty()) Text("修订、尝试与反馈", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                trail.forEach { step ->
                    Text("${step.label} · ${recordTime(step.at)}", color = LuluColors.Muted, fontSize = 11.sp)
                    Text(step.detail, fontSize = 13.sp, lineHeight = 21.sp)
                }
            }
            val validityRevision by MemoryValidityStore.revisions.collectAsState()
            val archivedSources = row.memory?.let { memory ->
                memoryRead(characterId, memory.id, timelineRevision, validityRevision) {
                    LuluRepositories.memory.equivalentSourceIds(characterId, memory.id)
                }
            }.orEmpty()
            CharacterEvidenceDetails(characterId, (row.sourceIds + archivedSources + trail.map { it.evidenceId }).distinct())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.memory != null || row.note != null) TextButton(onClick = onEdit) { Text("编辑") }
                row.memory?.let { memory ->
                    TextButton(onClick = onPin) { Text(if (memory.isCoreMemory()) "取消置顶" else "置顶") }
                    TextButton(onClick = onRecall) { Text(if (memory.canRecallProactively) "停止主动回忆" else "允许主动回忆") }
                }
            }
            TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun CharacterEvidenceDetails(characterId: String, evidenceIds: Collection<String>, showInfluences: Boolean = true) {
    val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
    val developmentRevision by CharacterDevelopmentStore.revisions.collectAsState()
    val sourceResult = memoryRead(characterId, evidenceIds, timelineRevision) {
        SharedExperienceTimeline.eventsByIds(characterId, evidenceIds)
    }
    val sources = sourceResult.orEmpty()
    val effects = if (showInfluences) memoryRead(characterId, evidenceIds, timelineRevision, developmentRevision) {
        CharacterRecordProjection.influences(characterId, evidenceIds)
    }.orEmpty() else emptyList()
    if (sourceResult == null) Text("正在读取依据…", color = LuluColors.Muted, fontSize = 12.sp)
    else if (sources.isEmpty()) Text(if (evidenceIds.isEmpty()) "手动记录" else "原始依据已撤回",
        color = LuluColors.Muted, fontSize = 12.sp)
    sources.forEach { source ->
        HorizontalDivider(color = LuluColors.Border)
        Text("${source.channel} · ${recordTime(source.occurredAt)}", fontSize = 11.sp, color = LuluColors.Muted)
        Text(CharacterRecordProjection.eventText(source), fontSize = 13.sp, lineHeight = 21.sp)
    }
    if (effects.isNotEmpty()) {
        Text("后来形成的持续影响", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        effects.forEach { Text("${it.kind.label}：${it.content}", fontSize = 13.sp, lineHeight = 21.sp) }
    }
}

@Composable
private fun CharacterOriginalEventCard(event: SharedTimelineEvent,
    timelineRevision: Long, mindRevision: Long, selecting: Boolean, selected: Boolean, onSelect: () -> Unit,
    onDelete: () -> Unit) {
    val context = LocalContext.current
    var expanded by rememberSaveable(event.id) { mutableStateOf(false) }
    val developmentRevision by CharacterDevelopmentStore.revisions.collectAsState()
    // No timeline-wide key comparison or database read for collapsed cards.
    val trace = if (expanded && !selecting) memoryRead(event.id, event.revision, timelineRevision, mindRevision) {
        // The causal trace must see receipts outside the current UI page.
        CharacterCausalTrace.inspect(context.applicationContext, event.characterId, event,
            SharedExperienceTimeline.all(event.characterId))
    }.orEmpty() else emptyList()
    val effects = if (expanded && !selecting) memoryRead(event.id, event.revision, developmentRevision, timelineRevision) {
        CharacterRecordProjection.influences(event.characterId, listOf(event.id))
    }.orEmpty() else emptyList()
    SelectableMemoryCard(selecting, selected, onSelect, onOpen = { expanded = !expanded }) {
        Text("${event.channel} · ${event.speaker}", color = LuluColors.Muted, fontSize = 12.sp)
        Text(CharacterRecordProjection.eventText(event), fontSize = 15.sp, lineHeight = 24.sp,
            maxLines = if (expanded) Int.MAX_VALUE else 4,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(recordTime(event.occurredAt), fontSize = 11.sp, color = LuluColors.Muted)
        if (!selecting) TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "查看详情") }
        if (expanded && !selecting) {
            Text(event.evidenceLabel, fontSize = 12.sp, color = LuluColors.Muted)
            if (trace.isNotEmpty()) {
                HorizontalDivider(color = LuluColors.Border)
                Text("这条记录的后续", fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp, color = LuluColors.Ink)
                trace.forEach { line ->
                    Text(line.title, fontWeight = FontWeight.Medium, fontSize = 12.sp,
                        color = LuluColors.Ink)
                    Text(line.detail, fontSize = 12.sp, lineHeight = 19.sp,
                        color = LuluColors.Muted)
                    if (line.evidenceId.isNotBlank())
                        Text("证据 ID：${line.evidenceId}", fontSize = 10.sp,
                            color = LuluColors.Muted)
                }
            }
            effects.forEach { Text("${it.kind.label}：${it.content}", fontSize = 13.sp) }
            TextButton(onClick = onDelete) { Text("删除原始记录", color = MaterialTheme.colorScheme.error) }
        }
    }
}
