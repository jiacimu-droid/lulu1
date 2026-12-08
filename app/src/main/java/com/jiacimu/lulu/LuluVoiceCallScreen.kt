package com.jiacimu.lulu

import android.Manifest
import android.graphics.BitmapFactory
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs

private val CallInk: Color @Composable get() = MaterialTheme.colorScheme.onSurface
private val CallMuted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val CallDanger: Color @Composable get() = MaterialTheme.colorScheme.error
private val CallBlue: Color @Composable get() = MaterialTheme.colorScheme.primary
private val CallGlass: Color @Composable get() = MaterialTheme.colorScheme.surface.copy(alpha = .96f)
private val CallLine: Color @Composable get() = MaterialTheme.colorScheme.outline

@Composable
fun LuluVoiceCallScreen(
    conversationId: String,
    characterId: String,
    characterName: String,
    onDismiss: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val state by LuluVoiceCallSession.state.collectAsState()
    var showPresence by remember { mutableStateOf(false) }
    val presenceStates by com.jiacimu.lulu.data.CompanionPresenceStore.states.collectAsState()
    val presenceHistories by com.jiacimu.lulu.data.CompanionPresenceStore.histories.collectAsState()
    val currentCharacterId = state.characterId.ifBlank { characterId }
    val scope = rememberCoroutineScope()
    // One source of truth for presentation, shared with the call-session
    // model context and the floating-window controller. A minimized or
    // externally re-opened call must not show a stale voice/video mode.
    val videoEnabled by LuluCallWindowController.videoRequested.collectAsState()
    var importingModel by remember { mutableStateOf(false) }
    var showCoreLicense by remember { mutableStateOf(false) }
    val coreLicensePrefs = remember(context) {
        context.getSharedPreferences("lulu_live2d_core_license_v1", android.content.Context.MODE_PRIVATE)
    }
    var coreLicenseChecked by remember { mutableStateOf(false) }
    var modelNotice by remember { mutableStateOf("") }
    var showModelSelection by remember(currentCharacterId) { mutableStateOf(false) }
    // Voice calls do not touch renderer files or observe the model library.
    val modelRevision = if (videoEnabled) Live2DAssets.revisions.collectAsState().value else 0L
    val visualModelUrl = remember(context, currentCharacterId, modelRevision, videoEnabled) {
        if (videoEnabled) Live2DAssets.modelUrl(context, currentCharacterId) else null
    }
    val coreReady = remember(context, modelRevision, videoEnabled) { videoEnabled && Live2DAssets.hasCore(context) }
    val creatorPreviewFile = remember(context, currentCharacterId, modelRevision, videoEnabled) {
        if (videoEnabled) Live2DAssets.previewFile(context, currentCharacterId) else null
    }
    val availableAnimations = remember(context, currentCharacterId, modelRevision, videoEnabled) {
        if (videoEnabled) Live2DAssets.controls(context, currentCharacterId) else Live2DModelControls()
    }
    var showAnimationPreview by remember(currentCharacterId) { mutableStateOf(false) }
    var previewExpression by remember(currentCharacterId) { mutableStateOf<String?>(null) }
    var previewMotion by remember(currentCharacterId) { mutableStateOf<Pair<String, Int>?>(null) }
    var previewHead by remember(currentCharacterId) {
        mutableStateOf<Live2DVisualActionBus.Head?>(null)
    }
    var previewRevision by remember(currentCharacterId) { mutableIntStateOf(0) }
    fun installCoreIfNeeded() {
        if (Live2DAssets.hasCore(context) || importingModel) return
        if (!coreLicensePrefs.getBoolean("license_accepted", false)) {
            coreLicenseChecked = false
            showCoreLicense = true
            return
        }
        importingModel = true
        modelNotice = "正在自动准备 Live2D 渲染组件，请稍候…"
        scope.launch {
            modelNotice = try {
                Live2DOfficialCoreInstaller.install(context)
            } catch (error: Exception) {
                "官方 Core 安装失败：" + (error.message ?: "请检查网络后重试")
            } finally {
                importingModel = false
            }
        }
    }
    val corePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            importingModel = true
            modelNotice = try { Live2DAssets.importOfficialCore(context, uri) }
                catch (error: Exception) { "Cubism Core 导入失败：" + (error.message ?: "未知错误") }
            importingModel = false
        }
    }
    LaunchedEffect(videoEnabled, currentCharacterId, visualModelUrl, coreReady) {
        if (videoEnabled && visualModelUrl != null && !coreReady && !importingModel) {
            installCoreIfNeeded()
        }
    }
    // Video calls select a previously imported archive; only the Live2D
    // playground installs or removes files. The chosen path also owns touch
    // calibration, so switching never silently copies an uncalibrated duplicate.
    if (showModelSelection) {
        val archives = Live2DAssets.listAvailableModels(context)
        val current = Live2DAssets.currentModelSettings(context, currentCharacterId)
        AlertDialog(
            onDismissRequest = { showModelSelection = false },
            title = { Text("选择已上传的 Live2D 模型") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (archives.isEmpty()) {
                        Text("模型库还是空的，请先在桌面的 Live2D 模型库里导入模型，再回来选用。")
                    } else {
                        LazyColumn(Modifier.heightIn(max = 350.dp)) {
                            items(archives.size) { index ->
                                val entry = archives[index]
                                val active = entry.settings == current
                                val fingerprint = entry.settings.split('/').getOrNull(2)
                                    ?.take(7).orEmpty()
                                val health = remember(entry.settings) {
                                    Live2DAssets.libraryModelHealth(context,
                                        File(Live2DAssets.base(context), entry.settings))
                                }
                                val portraitBitmap = remember(health.portrait?.absolutePath,
                                    health.portrait?.lastModified()) {
                                    health.portrait?.let { file ->
                                        runCatching {
                                            BitmapFactory.decodeFile(file.absolutePath)
                                        }.getOrNull()
                                    }
                                }
                                Row(Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    if (portraitBitmap != null) {
                                        Image(
                                            portraitBitmap.asImageBitmap(),
                                            contentDescription = null,
                                            modifier = Modifier.size(44.dp)
                                                .clip(RoundedCornerShape(8.dp)),
                                            contentScale = ContentScale.Crop,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(entry.label, fontSize = 14.sp)
                                        Text(if (active) "当前使用 · $fingerprint" else "存档 · $fingerprint",
                                            fontSize = 11.sp, color = CallMuted)
                                        Text(
                                            buildList {
                                                add("表情 ${health.expressions} 个")
                                                add("动作 ${health.motions} 个")
                                                if (health.hasRigProfile) add("含皮套调校配置")
                                                if (health.touchCalibrated) add("触摸已校准")
                                            }.joinToString(" · "),
                                            fontSize = 11.sp, color = CallMuted)
                                    }
                                    TextButton(enabled = !active, onClick = {
                                        if (Live2DAssets.useExistingModel(context, currentCharacterId,
                                                entry.settings)) {
                                            // This call continues, but the old renderer's
                                            // capabilities and pending cues must not leak to
                                            // the newly selected calibrated model.
                                            Live2DVisualActionBus.stageClosed(
                                                currentCharacterId, state.callExperienceId)
                                            previewExpression = null
                                            previewMotion = null
                                            previewHead = null
                                            previewRevision++
                                            modelNotice = "已切换到 " + entry.label
                                            showModelSelection = false
                                        } else modelNotice = "切换失败，请在 Live2D 管理页检查模型"
                                    }) { Text(if (active) "使用中" else "选用") }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelSelection = false }) { Text("关闭") }
            },
        )
    }
    if (showPresence) CompanionPresenceDialog(
        characterName = state.characterName.ifBlank { characterName },
        state = presenceStates[currentCharacterId],
        history = presenceHistories[currentCharacterId].orEmpty(),
        onDismiss = { showPresence = false },
    )
    val library by LuluAiServices.connectionStore.library.collectAsState()
    val activeConversationId = state.conversationId.ifBlank { conversationId }
    val messagesFlow = remember(activeConversationId) { MigratedDomainStores.chat.messages(activeConversationId) }
    val messages by messagesFlow.collectAsState()
    val character = MigratedDomainStores.characters.get(state.characterId.ifBlank { characterId })
    val listState = rememberLazyListState()

    LaunchedEffect(conversationId, characterId, characterName) {
        LuluVoiceCallSession.prepare(context, conversationId, characterId, characterName)
    }

    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            LuluVoiceCallSession.dial() else LuluVoiceCallSession.reportPermissionDenied()
    }

    val voiceArchiveId = com.jiacimu.lulu.ai.ScopedModelSelections
        .selectedPhoneArchiveId(currentCharacterId, state.sleepMode, library)
    val activeArchive = library.archives.firstOrNull { it.id == voiceArchiveId }
    // Only messages belonging to this *connected* call may appear as call
    // captions. List position alone leaked old chat after a cold screen restore.
    val visibleCallMessages by key(state.callExperienceId, state.callStartedAt, activeConversationId) {
        produceState<List<LuluChatMessage>>(emptyList(), messages, videoEnabled) {
            value = if (videoEnabled) emptyList() else withContext(Dispatchers.Default) {
                recentPhoneCaptions(messages, state.callStartedAt, 12)
            }
        }
    }

    // Coalesce rapid subtitle updates, rather than restarting an animation on
    // every partial ASR token. Full text and permanent transcripts are unchanged.
    LaunchedEffect(listState, state.callExperienceId, state.callStartedAt, activeConversationId, videoEnabled) {
        if (videoEnabled) return@LaunchedEffect
        snapshotFlow { Triple(visibleCallMessages, state.partialTranscript, state.playingTranscript) }
            .conflate().collect { (captions, partial, playing) ->
                val rows = captions.size + (if (partial.isNotBlank()) 1 else 0) + (if (playing.isNotBlank()) 1 else 0)
                if (rows > 0) {
                    withFrameNanos { it }
                    val last = listState.layoutInfo.totalItemsCount - 1
                    if (last >= 0) listState.scrollToItem(minOf(rows, last))
                }
                delay(120L)
            }
    }
    LaunchedEffect(state.phase) {
        if (state.phase == CallPhase.Ended) {
            delay(420)
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(MaterialTheme.colorScheme.background, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.background),
                    ),
                ),
        ) {
            if (videoEnabled) {
                val avatar by AvatarController.states.collectAsState()
                val mouthLevel = avatar[currentCharacterId]?.mouthOpen ?: 0f
                Live2DFullscreenVideoCall(
                    characterId = currentCharacterId,
                    characterName = state.characterName.ifBlank { characterName },
                    state = state,
                    modelUrl = visualModelUrl,
                    creatorPreview = creatorPreviewFile,
                    coreReady = coreReady,
                    avatarUri = character.avatarUri,
                    mouthLevel = mouthLevel,
                    previewExpression = previewExpression,
                    previewMotion = previewMotion,
                    previewRevision = previewRevision,
                    manualHead = previewHead,
                    availableAnimations = availableAnimations,
                    onPreviewExpression = { expression ->
                        previewExpression = expression
                        previewMotion = null
                        previewHead = null
                        previewRevision++
                    },
                    onPreviewMotion = { motion ->
                        previewMotion = motion
                        previewExpression = null
                        previewHead = null
                        previewRevision++
                    },
                    onPreviewHead = { head ->
                        previewHead = head
                        previewExpression = null
                        previewMotion = null
                        previewRevision++
                    },
                    setupMessage = modelNotice,
                    onSwitchToVoice = {
                        LuluCallWindowController.setVideoMode(false)
                    },
                    onMinimize = onDismiss,
                    onChangeModel = {
                        showModelSelection = true
                    },
                    onRetryCore = { installCoreIfNeeded() },
                    onStartCall = {
                        val permissions = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (android.os.Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                        }.filter {
                            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                        }
                        if (permissions.isEmpty()) LuluVoiceCallSession.dial()
                        else microphonePermission.launch(permissions.toTypedArray())
                    },
                )
            } else {
                Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CallTopBar(
                    onMinimize = onDismiss,
                    connected = state.connected,
                    sleepMode = state.sleepMode,
                    onToggleSleep = LuluVoiceCallSession::toggleSleepMode,
                    onOpenSettings = onOpenSettings,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = {
                        val nextMode = !videoEnabled
                        LuluCallWindowController.setVideoMode(nextMode)
                    }) {
                        Icon(if (videoEnabled) Icons.Outlined.VideocamOff else Icons.Outlined.Videocam,
                            contentDescription = null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(if (videoEnabled) "返回语音画面" else "打开 Live2D 视频", fontSize = 13.sp)
                    }
                }
                    Spacer(Modifier.height(14.dp))
                    Box(contentAlignment = Alignment.Center) {
                        Surface(modifier = Modifier.size(132.dp), shape = CircleShape,
                            color = Color.White.copy(alpha = .45f),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = .86f)),
                            shadowElevation = 18.dp) {}
                        Surface(modifier = Modifier.size(120.dp).clickable {
                            com.jiacimu.lulu.data.CompanionPresenceStore.clearMessageAnchor()
                            showPresence = true
                        }, shape = RoundedCornerShape(34.dp), color = Color.White,
                            border = BorderStroke(4.dp, Color.White), shadowElevation = 10.dp) {
                            LuluProfileAvatar(imageUri = character.avatarUri,
                                fallback = state.characterName.ifBlank { characterName }.take(1).ifBlank { "露" },
                                size = 120)
                        }
                    }

                Spacer(Modifier.height(14.dp))
                Text(
                    state.characterName.ifBlank { characterName },
                    color = CallInk,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black,
                )
                Spacer(Modifier.height(5.dp))
                Text(
                    when (state.phase) {
                        CallPhase.Ready -> if (activeArchive == null) "请选择电话模型" else "准备拨打"
                        CallPhase.Dialing -> "正在呼叫…"
                        CallPhase.Connected -> formatCallDuration(state.elapsedSeconds)
                        CallPhase.Ended -> "通话已结束"
                        CallPhase.Idle -> ""
                    },
                    color = CallMuted,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                if (state.connected) {
                    val liveStatus = when {
                        state.speaking -> state.replyActivity.orEmpty()
                        state.userSpeaking -> "正在听你说话…"
                        state.replyActivity != null -> state.replyActivity.orEmpty()
                        state.microphoneMuted -> "麦克风已关闭"
                        state.errorMessage.isNotBlank() -> "语音处理出错，可以重新收音"
                        state.statusMessage.contains("识别") -> "正在识别你刚才说的话…"
                        state.partialTranscript.isNotBlank() -> "已听到，等待语音结束…"
                        state.listening -> "等待你说话"
                        else -> "正在陪伴"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(liveStatus, color = CallInk, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1)
                    }
                }
                Spacer(Modifier.height(7.dp))
                if (state.connected && state.inputMeterAvailable) {
                    CallMicrophoneMeter(state)
                }

                if (state.errorMessage.isNotBlank()) Text(state.errorMessage, color = CallDanger, fontSize = 12.sp)
                if (state.connected && state.errorMessage.isNotBlank()) {
                    TextButton(onClick = LuluVoiceCallSession::retryListening) {
                        Text("重新收音", fontSize = 12.sp)
                    }
                }
                if (state.connected && state.sleepMode) {
                    Text("哄睡内容 · 只选一种，通话中可随时切换",
                        fontSize = 11.sp, color = CallMuted)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SleepGuidanceGuide.choices.forEach { focus ->
                            FilterChip(
                                selected = state.sleepFocus == focus,
                                onClick = { LuluVoiceCallSession.selectSleepFocus(focus) },
                                label = { Text(focus.label, fontSize = 11.sp) },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))

                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(28.dp),
                        color = CallGlass,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = .9f)),
                        shadowElevation = 8.dp,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Outlined.Subtitles, null, tint = CallBlue, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("实时字幕", color = CallInk, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Spacer(Modifier.weight(1f))
                            }
                            HorizontalDivider(color = CallLine.copy(alpha = .7f))
                            if (visibleCallMessages.isEmpty() && state.partialTranscript.isBlank() && state.playingTranscript.isBlank()) {
                                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        when (state.phase) {
                                            CallPhase.Ready -> "接通后麦克风会自动打开\n像普通电话一样，直接说话就好"
                                            CallPhase.Dialing -> "正在连接语音服务"
                                            CallPhase.Connected -> if (state.sleepMode) "正在陪伴" else ""
                                            else -> "通话字幕会显示在这里"
                                        },
                                        color = CallMuted,
                                        fontSize = 14.sp,
                                        lineHeight = 21.sp,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    items(visibleCallMessages, key = { it.id }) { message ->
                                        val mine = message.sender == LuluChatMessage.Sender.User
                                        CallCaptionLines(
                                            speaker = if (mine) "你" else state.characterName.ifBlank { characterName },
                                            content = message.content, mine = mine,
                                        )
                                    }
                                    if (state.playingTranscript.isNotBlank()) {
                                        item(key = "playing-line") {
                                            CallCaptionLines(
                                                speaker = state.characterName.ifBlank { characterName },
                                                content = state.playingTranscript,
                                                mine = false, live = true,
                                            )
                                        }
                                    }
                                    if (state.partialTranscript.isNotBlank()) {
                                        item(key = "partial-line") {
                                            CallCaptionLines(speaker = "你", content = state.partialTranscript, mine = true, live = true)
                                        }
                                    }
                                    item(key = "subtitle-bottom") { Spacer(Modifier.height(1.dp)) }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                when (state.phase) {
                    CallPhase.Ready -> {
                        FilledIconButton(
                            onClick = {
                                val permissions = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (android.os.Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                                }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                                if (permissions.isEmpty()) {
                                    LuluVoiceCallSession.dial()
                                } else {
                                    microphonePermission.launch(permissions.toTypedArray())
                                }
                            },
                            enabled = activeArchive != null,
                            modifier = Modifier.size(72.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = CallBlue,
                                contentColor = Color.White,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            ),
                        ) {
                            Icon(Icons.Outlined.Call, "拨打电话", modifier = Modifier.size(30.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("拨打电话", color = CallMuted, fontSize = 12.sp)
                    }
                    CallPhase.Dialing -> CallPrimaryHangup(label = "取消呼叫", onClick = LuluVoiceCallSession::cancelDial)
                    CallPhase.Connected -> {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CallControl(
                                icon = when {
                                    state.speakerEnabled -> Icons.Outlined.VolumeUp
                                    state.audioRouteLabel.contains("耳机") -> Icons.Outlined.Headphones
                                    else -> Icons.Outlined.PhoneInTalk
                                },
                                label = state.audioRouteLabel,
                                active = true,
                                onClick = LuluVoiceCallSession::toggleSpeaker,
                            )
                            CallMicrophoneControl(state)
                                                        CallControl(Icons.Outlined.CallEnd, "挂断", true, danger = true, onClick = LuluVoiceCallSession::endCall)
                        }
                    }
                    CallPhase.Ended -> {
                        Icon(Icons.Outlined.CallEnd, contentDescription = null,
                            tint = CallMuted, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.height(8.dp))
                        Text(state.statusMessage.ifBlank { "通话已结束" }, color = CallInk, fontSize = 13.sp)
                    }
                    CallPhase.Idle -> Spacer(Modifier.height(24.dp))
                }
                // Lift the three call controls clear of the navigation bar by giving
                // them extra breathing room below (the caption panel yields this space).
                Spacer(Modifier.height(if (state.phase == CallPhase.Connected) 42.dp else 16.dp))
                }
            }
        }
    }
    if (showCoreLicense) {
        AlertDialog(
            onDismissRequest = { if (!importingModel) showCoreLicense = false },
            title = { Text("安装 Live2D 官方渲染核心") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("仅在首次使用时，从 Live2D 官方站点取得所需的轻量渲染核心，不下载整个 SDK，也不会上传模型。确认一次后，后续自动复用。", fontSize = 13.sp)
                    Text("Cubism Core 使用 Live2D 专有许可，首次获取前请先阅读并确认。", fontSize = 13.sp)
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW,
                                Uri.parse(Live2DOfficialCoreInstaller.LICENSE_URL)))
                        }.onFailure { modelNotice = "浏览器未能打开许可说明，请检查默认浏览器" }
                    }) { Text("阅读官方中文授权协议") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = coreLicenseChecked, onCheckedChange = { coreLicenseChecked = it })
                        Text("我已阅读并同意 Live2D 官方许可", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = coreLicenseChecked && !importingModel,
                    onClick = {
                        if (coreLicensePrefs.edit().putBoolean("license_accepted", true).commit()) {
                            showCoreLicense = false
                            installCoreIfNeeded()
                        } else {
                            modelNotice = "无法保存许可确认状态，请稍后重试"
                        }
                    },
                ) { Text("确认许可并继续") }
            },
            dismissButton = { TextButton(onClick = { showCoreLicense = false }) { Text("取消") } },
        )
    }

}

@Composable
private fun CallCaptionLines(speaker: String, content: String, mine: Boolean, live: Boolean = false) {
    // Each *balanced subtitle bubble* gets its own speaker label.
    // The layout groups short comma clauses before creating the next bubble;
    // one model reply may naturally contain several labeled bubbles.
    val bubbles = remember(content) { PhoneSubtitleLayout.lines(content) }
    if (bubbles.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        bubbles.forEach { bubble ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Text(
                    "$speaker：",
                    color = if (mine) CallBlue else MaterialTheme.colorScheme.tertiary,
                    fontWeight = FontWeight.Bold,
                    fontSize = if (live) 13.sp else 14.sp,
                )
                Text(
                    bubble,
                    modifier = Modifier.weight(1f),
                    color = if (live) CallMuted else CallInk,
                    fontSize = if (live) 14.sp else 15.sp,
                    lineHeight = 23.sp,
                )
            }
        }
    }
}

/** The bars represent measured input PCM, NOT a decorative listening animation. */
@Composable
private fun CallMicrophoneMeter(state: LuluVoiceCallState) {
    val level = if (state.microphoneMuted) 0f else state.inputLevel.coerceIn(0f, 1f)
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.height(39.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(23) { index ->
                val contour = (1f - abs(index - 11) / 15f).coerceIn(0.25f, 1f)
                val measuredHeight = 4f + 34f * level * contour
                Box(Modifier.width(5.dp).height(measuredHeight.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (state.microphoneMuted) CallMuted.copy(alpha = .2f)
                        else if (level > .18f) CallBlue else CallMuted.copy(alpha = .48f)))
            }
        }
    }
}

@Composable
private fun CallTopBar(
    onMinimize: () -> Unit,
    connected: Boolean,
    sleepMode: Boolean,
    onToggleSleep: () -> Unit,
    onOpenSettings: (() -> Unit)?,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(
            onClick = onMinimize,
            modifier = Modifier.size(42.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = Color.White.copy(alpha = .68f),
                contentColor = CallInk,
            ),
        ) { Icon(Icons.Outlined.KeyboardArrowDown, "缩小通话") }
        Spacer(Modifier.weight(1f))
        if (onOpenSettings != null) {
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = "通话中打开设置", tint = CallInk)
            }
        }
        if (connected) {
            TextButton(onClick = onToggleSleep) {
                Icon(Icons.Outlined.NightsStay, contentDescription = null,
                    tint = if (sleepMode) MaterialTheme.colorScheme.tertiary else CallMuted,
                    modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (sleepMode) "结束哄睡" else "哄睡",
                    color = if (sleepMode) MaterialTheme.colorScheme.tertiary else CallInk, fontSize = 13.sp)
            }
        }
    }
}

/** Tap toggles continuous input; holding a muted mic speaks temporarily.
 * A short release grace lets STT receive the trailing syllable before capture shuts down. */
@Composable
private fun CallMicrophoneControl(state: LuluVoiceCallState) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier.size(68.dp)
                .clip(CircleShape)
                .background(if (state.microphoneMuted) Color.White.copy(alpha = .55f)
                    else Color.White.copy(alpha = .92f))
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        val releasedQuickly = withTimeoutOrNull(350L) { tryAwaitRelease() }
                        if (releasedQuickly != null) {
                            if (releasedQuickly) LuluVoiceCallSession.toggleMicrophone()
                        } else {
                            val temporary = LuluVoiceCallSession.state.value.microphoneMuted
                            if (temporary) LuluVoiceCallSession.setMicrophoneMuted(false)
                            tryAwaitRelease()
                            if (temporary) {
                                delay(450L)
                                LuluVoiceCallSession.setMicrophoneMuted(true)
                            }
                        }
                    })
                }
                .semantics {
                    role = Role.Button
                    onClick {
                        LuluVoiceCallSession.toggleMicrophone()
                        true
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (state.microphoneMuted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                contentDescription = if (state.microphoneMuted) "长按临时说话，轻点持续开麦" else "轻点关闭麦克风",
                modifier = Modifier.size(28.dp), tint = CallInk,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(if (state.microphoneMuted) "按住说话" else "麦克风已开",
            color = CallMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CallControl(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledTonalIconButton(
            onClick = onClick,
            modifier = Modifier.size(68.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = when {
                    danger -> CallDanger
                    active -> Color.White.copy(alpha = .92f)
                    else -> Color.White.copy(alpha = .55f)
                },
                contentColor = if (danger) Color.White else CallInk,
            ),
        ) { Icon(icon, label, modifier = Modifier.size(28.dp)) }
        Spacer(Modifier.height(6.dp))
        Text(label, color = CallMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CallPrimaryHangup(label: String, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        modifier = Modifier.size(72.dp),
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = CallDanger, contentColor = Color.White),
    ) { Icon(Icons.Outlined.CallEnd, label, modifier = Modifier.size(30.dp)) }
    Spacer(Modifier.height(8.dp))
    Text(label, color = CallMuted, fontSize = 12.sp)
}

private fun formatCallDuration(seconds: Long): String {
    val minutes = seconds / 60
    val remain = seconds % 60
    return "%02d:%02d".format(minutes, remain)
}
