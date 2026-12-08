package com.jiacimu.lulu

import android.content.Context

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

import android.app.TimePickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.jiacimu.lulu.data.CharacterPersonaDocument
import com.jiacimu.lulu.data.CharacterPersonaImportDraft
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.CharacterIdentityStore
import com.jiacimu.lulu.data.CharacterRecordReset
import com.jiacimu.lulu.data.CustomCharacterDeletion
import com.jiacimu.lulu.data.CharacterVoicePreferenceStore
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.DigitalWorldExpansionStore
import com.jiacimu.lulu.data.ResidentCharacterBridge
import com.jiacimu.lulu.data.ResidentDailyRoutine
import com.jiacimu.lulu.data.EmbodiedBodyRuntime
import com.jiacimu.lulu.data.ResidentDailyDecision
import com.jiacimu.lulu.data.RoleDayScheduleStore
import com.jiacimu.lulu.ai.ScopedModelSelections
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.PerceptionIntervalUnit
import com.jiacimu.lulu.data.ProactivePerceptionPolicyStore
import com.jiacimu.lulu.data.UserProfileContext
import com.jiacimu.lulu.design.LuluColors
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class CharacterSettingsDetail(val title: String) {
    Perception("主动感知"),
    Voice("语音与通话"),
    Execution("操作授权"),
    Growth("自主成长"),
    Connection("后台连接"),
    History("成长记录"),
    Resident("居民运行"),
    Records("记录管理"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterSettingsScreenV2(
    characterId: String,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
) {
    val context = LocalContext.current
    val pageFocusRequester = remember { FocusRequester() }
    val pageFocusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    remember(context) {
        ProactivePerceptionPolicyStore.initialize(context.applicationContext)
        CharacterVoicePreferenceStore.initialize(context.applicationContext)
        CharacterIdentityStore.initialize(context.applicationContext)
        DigitalLifeProfileStore.initialize(context.applicationContext)
        com.jiacimu.lulu.data.CharacterLifeStore.initialize(context.applicationContext)
        com.jiacimu.lulu.data.CharacterLifeStore.mergeLegacyProfileIntoPersona(characterId)
        UserProfileContext.initialize(context.applicationContext)
        ScopedModelSelections.initialize(context.applicationContext)
        Unit
    }
    val settings by MigratedDomainStores.characters.settings.collectAsState()
    val identities by CharacterIdentityStore.identities.collectAsState()
    val perceptionPolicies by ProactivePerceptionPolicyStore.policies.collectAsState()
    val wakePlans by com.jiacimu.lulu.data.PerceptionWakePlanStore.plans.collectAsState()
    val voicePreferences by CharacterVoicePreferenceStore.autoPlayReplies.collectAsState()
    val digitalLifeProfiles by DigitalLifeProfileStore.profiles.collectAsState()
    val original = settings[characterId] ?: MigratedDomainStores.characters.get(characterId)
    val residentRevision by DigitalWorldExpansionStore.revisions.collectAsState()
    val residentScheduleRevision by RoleDayScheduleStore.changes.collectAsState()
    val nativeResident = remember(characterId, residentRevision) {
        ResidentCharacterBridge.nativeResident(characterId)
    }
    var editNativeProfile by remember(characterId) { mutableStateOf(false) }
    val residentModelRevision by ScopedModelSelections.changes.collectAsState()
    val residentModelId = remember(residentModelRevision) {
        ScopedModelSelections.selectedArchiveId(ScopedModelSelections.RESIDENT_DAILY)
    }
    LaunchedEffect(characterId) {
        if (nativeResident != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ResidentDailyRoutine.refresh(context)
            }
        }
    }
    val digitalLife = digitalLifeProfiles[characterId] ?: DigitalLifeProfileStore.get(characterId)
    val perceptionPolicy = perceptionPolicies[characterId] ?: ProactivePerceptionPolicyStore.get(characterId)
    LaunchedEffect(characterId, perceptionPolicy) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.jiacimu.lulu.data.ProactivePerceptionRuntime.wakePlanFor(context, characterId)
        }
    }
    val autoPlayVoice = voicePreferences[characterId] == true
    val scope = rememberCoroutineScope()
    var displayName by remember(characterId) { mutableStateOf(original.displayName) }
    var avatarUri by remember(characterId) { mutableStateOf(original.avatarUri) }
    var identity by remember(characterId) { mutableStateOf(identities[characterId].orEmpty()) }
    var persona by remember(characterId) { mutableStateOf(original.persona) }
    var proactiveCalls by remember(characterId) { mutableStateOf(original.contactPolicy.proactiveCallsEnabled) }
    var section by remember(characterId) { mutableIntStateOf(0) }
    var detail by remember(characterId) { mutableStateOf<CharacterSettingsDetail?>(null) }
    val listState = rememberLazyListState()
    BackHandler(detail != null) { detail = null }
    LaunchedEffect(section, detail) { listState.scrollToItem(0) }
    LaunchedEffect(characterId, section, detail) {
        pageFocusRequester.requestFocus()
        keyboard?.hide()
    }
    var confirmClearRecords by remember { mutableStateOf(false) }
    var clearingRecords by remember(characterId) { mutableStateOf(false) }
    var deleteTarget by remember(characterId) { mutableStateOf<com.jiacimu.lulu.data.CharacterSettings?>(null) }
    var deletingCharacter by remember(characterId) { mutableStateOf(false) }
    val canDeleteCharacter = settings.containsKey(characterId) &&
        MigratedDomainStores.characters.canDeleteUserCharacter(characterId)
    BackHandler(deletingCharacter) { }
    var recordNotice by remember { mutableStateOf("") }
    var personaDocNotice by remember(characterId) { mutableStateOf("") }
    var pendingPersonaImport by remember(characterId) { mutableStateOf<CharacterPersonaImportDraft?>(null) }

    val exportPersonaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val effectiveProfile = com.jiacimu.lulu.data.CharacterDevelopmentStore.effectiveProfile(characterId)
                    val markdown = CharacterPersonaDocument.exportMarkdown(
                        displayName = displayName.ifBlank { original.displayName },
                        identity = identity,
                        persona = persona,
                        profile = effectiveProfile,
                    )
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(markdown.toByteArray(Charsets.UTF_8))
                    } ?: error("无法写入目标文件")
                }
            }
            personaDocNotice = result.fold(
                onSuccess = { "已导出完整人设文档（Markdown），可直接发给 AI 修改后再导入" },
                onFailure = { "导出失败：${it.message ?: "请重试"}" },
            )
        }
    }

    val importPersonaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选文件")
                    require(bytes.size <= 2 * 1024 * 1024) { "人设文档超过 2MB，请检查是否选错文件" }
                    CharacterPersonaDocument.parse(bytes.toString(Charsets.UTF_8)).getOrThrow()
                }
            }
            parsed.onSuccess { draft ->
                if (draft.fieldCount(allowIdentityEdit = nativeResident == null) <= 0) {
                    personaDocNotice = "文档中没有适用于当前角色的可导入字段"
                } else {
                    pendingPersonaImport = draft
                    personaDocNotice = ""
                }
            }.onFailure { err ->
                personaDocNotice = "导入失败：${err.message ?: "文件格式无法识别"}"
            }
        }
    }

    // Preset/import changes arrive through the stores too; do not later save stale editor fields.
    LaunchedEffect(original, identities[characterId]) {
        if (displayName.trim().isNotBlank() && displayName.trim() != original.displayName) displayName = original.displayName
        if (avatarUri != original.avatarUri) avatarUri = original.avatarUri
        val savedIdentity = identities[characterId].orEmpty()
        if (identity.trim() != savedIdentity) identity = savedIdentity
        if (persona.trim() != original.persona) persona = original.persona
        proactiveCalls = original.contactPolicy.proactiveCallsEnabled
    }

    fun persistDefinition() {
        val current = MigratedDomainStores.characters.get(characterId)
        CharacterIdentityStore.set(characterId, identity)
        MigratedDomainStores.characters.update(current.copy(
            displayName = displayName.trim().ifBlank { current.displayName },
            avatarUri = avatarUri,
            persona = persona.trim(),
            contactPolicy = current.contactPolicy.copy(proactiveCallsEnabled = proactiveCalls),
        ))
    }

    fun setPerceptionEnabled(enabled: Boolean) {
        ProactivePerceptionPolicyStore.update(characterId) { current ->
            if (!enabled) {
                current.copy(
                    enabled = false,
                    rememberedAdaptiveFrequency = current.adaptiveFrequency,
                    rememberedQuietHoursEnabled = current.quietHoursEnabled,
                    adaptiveFrequency = false,
                    quietHoursEnabled = false,
                )
            } else {
                current.copy(
                    enabled = true,
                    adaptiveFrequency = current.rememberedAdaptiveFrequency,
                    quietHoursEnabled = current.rememberedQuietHoursEnabled,
                )
            }
        }
    }

    LuluCssScaffold(
        modifier = Modifier.focusRequester(pageFocusRequester).focusable(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            LuluCssTopAppBar(
                title = {
                    Text(
                        detail?.title ?: when (section) {
                            2 -> "陪伴"
                            3 -> "管理"
                            else -> original.displayName + " · 设置"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (detail != null) detail = null else onBack()
                    }) { Icon(Icons.Outlined.ArrowBack, "返回") }
                },
                actions = {
                    if (section == 1) {
                        TextButton(
                            onClick = {
                                exportPersonaLauncher.launch(
                                    CharacterPersonaDocument.suggestedFilename(displayName.ifBlank { original.displayName }),
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text("导出", fontSize = 14.sp) }
                        TextButton(
                            onClick = {
                                importPersonaLauncher.launch(
                                    arrayOf("text/markdown", "text/plain", "application/json", "*/*"),
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text("导入", fontSize = 14.sp) }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (detail == null) item("character-settings-tabs") {
                CharacterSectionTabs(listOf("资料", "人格", "陪伴", "管理"),
                    selected = if (section == 4) 3 else section,
                    onSelect = { index ->
                        pageFocusManager.clearFocus(force = true)
                        keyboard?.hide()
                        section = index
                        detail = null
                    })
            }

            if (section == 1 && personaDocNotice.isNotBlank()) item("persona-doc-notice") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = if (personaDocNotice.startsWith("导出失败") || personaDocNotice.startsWith("导入失败"))
                        MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                ) {
                    Text(
                        personaDocNotice,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (personaDocNotice.startsWith("导出失败") || personaDocNotice.startsWith("导入失败"))
                            MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            if (section == 1) item("persona-main-card") {
                CharacterV2Card {
                    Text("人物核心简介", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    OutlinedTextField(
                        value = persona,
                        onValueChange = { persona = it; persistDefinition() },
                        placeholder = { Text("核心性格、长期特征及合并的旧设定") },
                        minLines = 4,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    Spacer(Modifier.height(4.dp))
                    CharacterLifeSettings(characterId, seedPersona = persona, seedIdentity = identity)
                }
            }
            if (section == 1) item("persona-self-revision-history") {
                CharacterV2Card {
                    CharacterDevelopmentSettings(characterId, showControls = false, personaOnly = true)
                }
            }
            if (section == 0) {
            item {
                CharacterV2Card {
                    Text("角色资料", fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        LuluAvatarPicker(
                            imageUri = avatarUri,
                            fallback = displayName.take(1).ifBlank { "角" },
                            onSelected = { avatarUri = it; persistDefinition() },
                        )
                        Column(Modifier.weight(1f)) { Text("角色头像", fontWeight = FontWeight.SemiBold) }
                    }
                    OutlinedTextField(value = displayName, onValueChange = { displayName = it; persistDefinition() }, label = { Text("角色名称") }, singleLine = true, enabled = nativeResident == null, modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible())
                    OutlinedTextField(
                        value = identity,
                        onValueChange = { identity = it; persistDefinition() },
                        label = { Text("身份与背景事实") },
                        enabled = nativeResident == null,
                        placeholder = { Text("身份、背景与已知事实") },
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                }
            }
            if (nativeResident != null) item {
                CharacterV2Card {
                    Text("数字世界原住民", fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    Text(nativeResident.identity, style = MaterialTheme.typography.bodyMedium)
                    Text(nativeResident.dutyActivity.ifBlank { "当前自由活动" },
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(
                        onClick = { editNativeProfile = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("编辑原住民档案") }
                }
            }
            item {
                CharacterV2Card { CharacterSocialNamesSettings(characterId) }
            }
            if (digitalLife.bornAt != null) item {
                CharacterV2Card {
                    Text("数字生命", fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    digitalLife.bornAt?.let { bornAt ->
                        val day = (Duration.between(bornAt, Instant.now()).toDays() + 1L).coerceAtLeast(1L)
                        val bornLabel = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(bornAt)
                        Text("生命记录 · 第${day}天 · 可追溯起点 ${bornLabel}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
            }
            }
            if (section == 2 && detail == null) {
                item("companion-interaction") {
                    CharacterOptionsGroup("互动偏好") {
                        CharacterOptionRow(
                            "主动感知",
                            if (perceptionPolicy.enabled) "已开启" else "已关闭",
                        ) { detail = CharacterSettingsDetail.Perception }
                        CharacterOptionDivider()
                        val calls = if (proactiveCalls) "主动来电已开" else "主动来电已关"
                        val playback = if (autoPlayVoice) "语音自动播" else "语音手动播"
                        CharacterOptionRow("语音与通话", "$calls · $playback") {
                            detail = CharacterSettingsDetail.Voice
                        }
                    }
                }
                item("companion-permissions") {
                    CharacterOptionsGroup("角色权限") {
                        CharacterOptionRow("操作授权", "相机、日程及其他操作权限") {
                            detail = CharacterSettingsDetail.Execution
                        }
                        CharacterOptionDivider()
                        CharacterOptionRow("自主成长", "人设修改权限与学习额度") {
                            detail = CharacterSettingsDetail.Growth
                        }
                    }
                }
            }
            if (detail == CharacterSettingsDetail.Perception) item("companion-perception") {
                CharacterV2Card {
                    CharacterV2Switch(title = "允许主动感知", checked = perceptionPolicy.enabled) { setPerceptionEnabled(it) }
                    CharacterV2Switch(
                        title = "夜间作息仅作参考",
                        checked = perceptionPolicy.adaptiveFrequency,
                        enabled = perceptionPolicy.enabled,
                    ) { checked ->
                        ProactivePerceptionPolicyStore.update(characterId) { it.copy(adaptiveFrequency = checked, rememberedAdaptiveFrequency = checked) }
                    }
                    CharacterV2Switch(
                        title = if (perceptionPolicy.adaptiveFrequency) "夜间作息参考" else "夜间固定作息",
                        checked = perceptionPolicy.quietHoursEnabled,
                        enabled = perceptionPolicy.enabled,
                    ) { checked ->
                        ProactivePerceptionPolicyStore.update(characterId) { it.copy(quietHoursEnabled = checked, rememberedQuietHoursEnabled = checked) }
                    }
                    if (perceptionPolicy.enabled) {
                        Text("本人自选醒来时间；未安排时 5 分钟后重新决定。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        Text("在线思考间隔", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(60 to "1 分钟", 300 to "5 分钟").forEach { (seconds, label) ->
                                FilterChip(
                                    selected = perceptionPolicy.onlinePulseSeconds == seconds,
                                    onClick = {
                                        ProactivePerceptionPolicyStore.update(characterId) { it.copy(onlinePulseSeconds = seconds) }
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                    if (perceptionPolicy.enabled) wakePlans[characterId]?.let { plan ->
                        Text("下次预计醒来 · ${plan.dueAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))} · 本轮 ${plan.intervalMinutes} 分钟",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    }
                    if (perceptionPolicy.enabled && perceptionPolicy.quietHoursEnabled) {
                        CharacterV2TimeRow(label = "参考入睡时间", minutesOfDay = perceptionPolicy.quietStartMinutesOfDay) { minutes ->
                            ProactivePerceptionPolicyStore.update(characterId) { it.copy(quietStartMinutesOfDay = minutes) }
                        }
                        CharacterV2TimeRow(label = "参考起床时间", minutesOfDay = perceptionPolicy.quietEndMinutesOfDay) { minutes ->
                            ProactivePerceptionPolicyStore.update(characterId) { it.copy(quietEndMinutesOfDay = minutes) }
                        }
                    }
                }
            }
            if (detail == CharacterSettingsDetail.Voice) item("companion-voice") {
                CharacterV2Card {
                    CharacterV2Switch(title = "允许主动来电", checked = proactiveCalls) {
                        proactiveCalls = it
                        persistDefinition()
                    }
                    CharacterOptionDivider()
                    CharacterV2Switch(title = "自动播放语音", checked = autoPlayVoice) { enabled ->
                        CharacterVoicePreferenceStore.setEnabled(characterId, enabled)
                    }
                    val voiceProvider = rememberVoiceSetting("tts_provider", "system")
                    var editableVoiceId by remember(characterId, voiceProvider) {
                        mutableStateOf(CharacterVoicePreferenceStore.playbackVoiceId(characterId).orEmpty())
                    }
                    if (voiceProvider == "elevenlabs") {
                        key(characterId) {
                            ElevenLabsVoicePicker(
                                "角色声线", rememberVoiceSetting("eleven_api_key"), editableVoiceId,
                                onSelected = {
                                    CharacterVoicePreferenceStore.setRealtimeVoiceId(characterId, it)
                                    editableVoiceId = it
                                },
                                inheritedLabel = "使用默认声线",
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = editableVoiceId,
                            onValueChange = {
                                editableVoiceId = it
                                CharacterVoicePreferenceStore.setPlaybackVoiceId(characterId, it)
                            },
                            label = { Text("音色 ID") },
                            placeholder = { Text("当前服务商：" + CallVoiceConfiguration.label(voiceProvider)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                        )
                    }

                }
            }
            if (detail == CharacterSettingsDetail.Execution) item("companion-authorization") {
                CharacterV2Card { CharacterExecutionSettings(characterId) }
            }
            if (detail == CharacterSettingsDetail.Growth) {
                item("companion-persona-permission") {
                    CharacterV2Card { CharacterDevelopmentSettings(characterId, showHistory = false) }
                }
                item("companion-learning-limit") {
                    CharacterV2Card { CharacterLearningSettings(characterId, showHistory = false) }
                }
            }
            if (section == 3 && detail == null) {
                item("manage-runtime") {
                    CharacterOptionsGroup("运行与连接") {
                        val paired = com.jiacimu.lulu.system.LuluWirelessDebugging.hasPriorPairing(context)
                        CharacterOptionRow("后台连接", if (paired) "已保存配对" else "未配对") {
                            detail = CharacterSettingsDetail.Connection
                        }
                        if (nativeResident != null) {
                            CharacterOptionDivider()
                            CharacterOptionRow("居民运行", "查看日程与当前活动") {
                                detail = CharacterSettingsDetail.Resident
                            }
                        }
                    }
                }
                item("manage-history") {
                    CharacterOptionsGroup("角色记录") {
                        CharacterOptionRow("成长记录", "查看学习与人设变动") {
                            detail = CharacterSettingsDetail.History
                        }
                        CharacterOptionDivider()
                        CharacterOptionRow("记录管理", "清空历史，保留角色") {
                            detail = CharacterSettingsDetail.Records
                        }
                    }
                }
                if (canDeleteCharacter) item("manage-delete-character") {
                    CharacterOptionsGroup("危险操作") {
                        CharacterOptionRow(
                            "彻底删除角色",
                            "删除角色本身及其私聊与个人记录",
                            destructive = true,
                            enabled = !clearingRecords && !deletingCharacter,
                        ) { deleteTarget = MigratedDomainStores.characters.settings.value[characterId] }
                    }
                }
            }
            if (nativeResident != null && detail == CharacterSettingsDetail.Resident) item("manage-resident-detail") {
                CharacterV2Card {
                    Text("工作与身体", fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    Text("固定职责 · ${nativeResident.identity}")
                    Text("当前活动 · ${nativeResident.dutyActivity.ifBlank { "自由活动" }}")
                    Text("所在地点 · ${nativeResident.currentLocationCode}")
                    var recoveryRevision by remember(nativeResident.id) { mutableIntStateOf(0) }
                    val today = remember(nativeResident.id, recoveryRevision, residentScheduleRevision) {
                        ResidentDailyDecision.planFor(context, nativeResident.id, Instant.now())
                    }
                    val todayDate = java.time.LocalDate.now()
                    val agenda = remember(characterId, residentScheduleRevision, recoveryRevision, todayDate) {
                        RoleDayScheduleStore.plans(context, characterId).filter {
                            it.dueAt.atZone(ZoneId.systemDefault()).toLocalDate() == todayDate ||
                                (it.status in setOf("planned", "due") &&
                                    it.dueAt.atZone(ZoneId.systemDefault()).toLocalDate().isBefore(todayDate)) ||
                                // A finished primary with unfinished side steps must remain
                                // visible even when the original appointment was days ago.
                                (it.status == "completed" &&
                                    ResidentDailyDecision.savedDueRecovery(context, it) != null) ||
                                ResidentDailyDecision.savedIndependentSideRecoveries(
                                    context, it).isNotEmpty()
                        }
                    }
                    Text("每日规划 · 08:00", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (today != null) {
                        if (today.optString("thought").isNotBlank())
                            Text("今天想法 · ${today.optString("thought").take(95)}")
                        Text("午休 / 晚间 · ${today.optString("lunch")} / ${today.optString("evening")}")
                    } else {
                        Text(if (residentModelId == null) "尚未选择居民规划模型"
                            else if (ResidentDailyDecision.attemptedToday(context, nativeResident.id))
                                "今日规划未成功 · 请查看性能监测"
                            else "今日尚未到规划时间",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    ResidentDecisionRecoveryControl(nativeResident.id) { recoveryRevision++ }
                    Text("个人行程", fontWeight = FontWeight.SemiBold)
                    if (agenda.isEmpty()) {
                        Text("暂无已确认的自主行程", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else agenda.forEach { item ->
                        val whenLocal = item.dueAt.atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("HH:mm"))
                        val pendingSavedSteps = item.status == "completed" &&
                            ResidentDailyDecision.savedDueRecovery(context, item) != null
                        val pendingIndependentSteps =
                            ResidentDailyDecision.savedIndependentSideRecoveries(
                                context, item).isNotEmpty()
                        val statusLabel = when (item.status) {
                            "completed" -> if (pendingSavedSteps) "主活动已完成 · 附加行动待续接" else "已完成"
                            "cancelled" -> if (pendingIndependentSteps)
                                "已取消 · 旧决定独立行动待续接" else "已取消"
                            "due" -> "待执行"
                            else -> if (pendingIndependentSteps)
                                "已改期 · 旧决定独立行动待续接" else "已安排"
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(whenLocal, fontWeight = FontWeight.Medium)
                            Column(Modifier.weight(1f)) {
                                Text(item.title, fontSize = 14.sp)
                                if (item.dueAt.atZone(ZoneId.systemDefault()).toLocalDate().isBefore(todayDate))
                                    Text(if (pendingSavedSteps || pendingIndependentSteps)
                                        "较早安排 · 仅续接原决定的未完成步骤"
                                        else "较早安排 · 待本人重新考虑",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                                ResidentPlanRecoveryControl(item) { recoveryRevision++ }
                                Text("${item.intent.take(110)} · $statusLabel",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                        }
                    }
                    val picked = LuluAiServices.connectionStore.library.value.archives
                        .firstOrNull { it.id == residentModelId }
                    Text("居民模型 · ${picked?.model ?: "请到设置 → 居民管理选择"}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    val body = EmbodiedBodyRuntime.sensorySnapshot(characterId)
                    if (body != null) {
                        Text("单调感 ${body.boredom.toInt()}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (detail == CharacterSettingsDetail.Connection) item("manage-wireless") {
                CharacterWirelessDebuggingSettings()
            }
            if (detail == CharacterSettingsDetail.History) {
                item("manage-persona") { CharacterV2Card { CharacterDevelopmentSettings(characterId, showControls = false) } }
                item("manage-growth") { CharacterV2Card { CharacterLearningSettings(characterId, showControls = false) } }
            }
            if (detail == CharacterSettingsDetail.Records) item("manage-clear") {
                CharacterOptionsGroup("清空记录") {
                    CharacterOptionRow(
                        if (clearingRecords) "正在清理…" else "清除所有记录",
                        "保留该角色的人设与设置",
                        destructive = true,
                        enabled = !clearingRecords && !deletingCharacter,
                    ) { confirmClearRecords = true }
                    if (recordNotice.isNotBlank()) {
                        Text(
                            recordNotice,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            if (detail == CharacterSettingsDetail.Records && canDeleteCharacter) item("records-delete-character") {
                CharacterOptionsGroup("永久删除") {
                    CharacterOptionRow(
                        "彻底删除角色",
                        "删除角色本身及个人记录，不再保留在角色列表",
                        destructive = true,
                        enabled = !clearingRecords && !deletingCharacter,
                    ) { deleteTarget = MigratedDomainStores.characters.settings.value[characterId] }
                }
            }
        }
    }

    if (editNativeProfile && nativeResident != null) {
        ResidentProfileEditDialog(nativeResident,
            onDismiss = { editNativeProfile = false },
            onSaved = {
                ResidentCharacterBridge.sync(context)
                editNativeProfile = false
            })
    }
    pendingPersonaImport?.let { draft ->
        val allowIdentity = nativeResident == null
        val fieldsToUpdate = remember(draft, allowIdentity) {
            CharacterPersonaDocument.summarizeFields(draft, allowIdentityEdit = allowIdentity)
        }
        AlertDialog(
            onDismissRequest = { pendingPersonaImport = null },
            title = { Text("确认导入人设文档") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("已从 ${draft.sourceFormat} 文档识别到 ${fieldsToUpdate.size} 项设定：")
                    Text(
                        fieldsToUpdate.joinToString("、"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "仅覆盖文档中填写的字段，未出现的字段、聊天记录、记忆与成长历史均会保留。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val updatedCount = CharacterPersonaDocument.applyImport(
                        characterId = characterId,
                        draft = draft,
                        allowIdentityEdit = allowIdentity,
                    )
                    if (allowIdentity && !draft.displayName.isNullOrBlank()) displayName = draft.displayName.trim()
                    if (allowIdentity && draft.identity != null) identity = draft.identity.trim()
                    if (draft.persona != null) persona = draft.persona.trim()
                    pendingPersonaImport = null
                    personaDocNotice = "已导入人设文档，更新了 $updatedCount 项设定"
                }) { Text("确认导入") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPersonaImport = null }) { Text("取消") }
            },
        )
    }
    val confirmedTarget = deleteTarget
    if (confirmedTarget != null) {
        var deleteNotice by remember(characterId) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!deletingCharacter) deleteTarget = null },
            title = { Text("删除「${confirmedTarget.displayName}」？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会永久移除这个角色、停止其主动活动，并清除该角色的私聊和个人记录。其他角色和群聊记录不受影响。此操作无法撤销。")
                    if (nativeResident != null) Text("该旧居民也会从原居民世界移除，不再自动生成。")
                    if (deleteNotice.isNotBlank()) Text(deleteNotice, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = !deletingCharacter && !clearingRecords, onClick = {
                    val current = MigratedDomainStores.characters.settings.value[confirmedTarget.characterId]
                    if (characterId != confirmedTarget.characterId || current == null || current.displayName != confirmedTarget.displayName) {
                        deleteNotice = "角色资料已变化，请取消后重新确认。"
                        return@TextButton
                    }
                    deletingCharacter = true
                    deleteNotice = ""
                    scope.launch {
                        try {
                            val result = kotlinx.coroutines.withContext(
                                kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable,
                            ) { CustomCharacterDeletion.delete(context.applicationContext, confirmedTarget.characterId) }
                            if (result.removed) {
                                if (!result.cleanupComplete) {
                                    android.widget.Toast.makeText(context, "角色已删除，部分个人记录未能清理", android.widget.Toast.LENGTH_LONG).show()
                                }
                                deleteTarget = null
                                onDeleted()
                            } else deleteNotice = "未能保存删除，角色仍保留。"
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            deleteNotice = "没能保存，请稍后再试。"
                        } finally { deletingCharacter = false }
                    }
                }) { Text(if (deletingCharacter) "正在删除…" else "确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !deletingCharacter, onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }
    if (confirmClearRecords) {
        AlertDialog(
            onDismissRequest = { if (!clearingRecords) confirmClearRecords = false },
            title = { Text("清空${original.displayName}的经历与记忆？") },
            text = {
                Text(
                    if (digitalLife.enabled) {
                        "会永久清除这个角色的原始时间线、记忆、生活记录、私聊及过往经历痕迹，并以清除当天作为新的出生与可追溯起点。资料、身份、头像、人格、人设、角色设置和设计书全部保留，其他角色的记录不变。此操作无法撤销。"
                    } else {
                        "会永久清除这个角色的私聊消息、生活记录、记忆、朋友圈内容与互动、此刻历史，以及原始时间线里的全部事件。角色头像、身份、设定、主动感知等设置会保留。此操作无法撤销。"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !clearingRecords,
                    onClick = {
                        clearingRecords = true
                        scope.launch {
                            try {
                                CharacterRecordReset.clearAll(characterId)
                                confirmClearRecords = false
                                recordNotice = if (DigitalLifeProfileStore.isEnabled(characterId))
                                    "${original.displayName}已从今天重新开始，人设与设置已保留"
                                else "${original.displayName}的历史记录已清除，人设与设置已保留"
                            } catch (error: Exception) {
                                recordNotice = "清除未完成：${error.message.orEmpty()}"
                            } finally { clearingRecords = false }
                        }
                    },
                ) { Text("确认清除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !clearingRecords, onClick = { confirmClearRecords = false }) { Text("取消") } },
        )
    }


}

@Composable
internal fun CharacterV2IntervalRow(
    value: String,
    unit: PerceptionIntervalUnit,
    onValueChange: (String) -> Unit,
    onUnitChange: (PerceptionIntervalUnit) -> Unit,
) {
    var draft by remember(value) { mutableStateOf(value) }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text("感知时间间隔", fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft,
                onValueChange = { text ->
                    val clean = text.filter(Char::isDigit).take(3)
                    draft = clean
                    if (clean.isNotBlank()) onValueChange(clean)
                },
                singleLine = true,
                modifier = Modifier.weight(1f).keepFocusedFieldVisible(),
            )
            PerceptionIntervalUnit.entries.forEach { option ->
                FilterChip(selected = unit == option, onClick = { onUnitChange(option) }, label = { Text(option.label) })
            }
        }
    }
}

@Composable
internal fun CharacterV2TimeRow(label: String, minutesOfDay: Int, onChange: (Int) -> Unit) {
    val context = LocalContext.current
    val hour = minutesOfDay / 60
    val minute = minutesOfDay % 60
    Surface(
        modifier = Modifier.fillMaxWidth().clickable {
            TimePickerDialog(context, { _, selectedHour, selectedMinute -> onChange(selectedHour * 60 + selectedMinute) }, hour, minute, true).show()
        },
        color = MaterialTheme.colorScheme.background,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(String.format(Locale.getDefault(), "%02d:%02d", hour, minute), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun CharacterV2Switch(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontWeight = FontWeight.SemiBold, color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f).padding(end = 10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
internal fun CharacterV2Card(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun CharacterOptionsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(
            title,
            modifier = Modifier.padding(start = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun CharacterOptionDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
    )
}

@Composable
private fun CharacterOptionRow(
    label: String,
    summary: String? = null,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val foreground = when {
        !enabled -> colors.onSurface.copy(alpha = 0.38f)
        destructive -> colors.error
        else -> colors.onSurface
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = foreground,
                fontWeight = FontWeight.SemiBold)
            if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall,
                color = if (enabled) colors.onSurfaceVariant else foreground)
        }
        Icon(
            if (destructive) Icons.Outlined.DeleteOutline else Icons.Outlined.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (destructive || !enabled) foreground else colors.onSurfaceVariant,
        )
    }
}
