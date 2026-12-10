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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.animation.core.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private val CallInk = Color(0xFF111318)
private val CallMuted = Color(0xFF71717A)
private val CallDanger = Color(0xFFD04444)
private val CallBlue = CallInk
private val CallLine = Color(0xFFE5E7EB)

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

    val callName = state.characterName.ifBlank { characterName }
    val captionRows = remember(visibleCallMessages, state.playingTranscript, state.partialTranscript, callName) {
        buildCallCaptionRows(visibleCallMessages, state.playingTranscript, state.partialTranscript, callName)
    }
    val latestCaptionRows by rememberUpdatedState(captionRows)
    LaunchedEffect(listState, state.callExperienceId, state.callStartedAt, activeConversationId, videoEnabled) {
        if (videoEnabled) return@LaunchedEffect
        snapshotFlow { latestCaptionRows }.conflate().collect { rows ->
            if (rows.isNotEmpty() && !listState.isScrollInProgress) {
                withFrameNanos { it }
                val last = listState.layoutInfo.totalItemsCount - 1
                if (last >= 0) {
                    if (last - listState.firstVisibleItemIndex <= 5) listState.animateScrollToItem(last)
                    else listState.scrollToItem(last)
                }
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
                .background(Color.White),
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
                CallEditorialStatusBar()
                BoxWithConstraints(
                    Modifier.fillMaxSize().background(Color.White).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
                ) {
                    // Cap the photo on tall screens, and give captions the spare height on short ones.
                    val statusHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                    val toolbarHeight = statusHeight + 64.dp
                    val heroHeight = minOf(maxHeight * .28f, 220.dp)
                    val lowerMist = 22.dp
                    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
                    val animated = lifecycle.isAtLeast(Lifecycle.State.RESUMED) &&
                        state.connected && (state.speaking || state.userSpeaking || state.replyActivity != null)
                    CallEditorialPortrait(character.avatarUri, callName, animated,
                        Modifier.fillMaxWidth(), topExtension = toolbarHeight,
                        heroHeight = heroHeight, bottomExtension = lowerMist,
                        onClick = {
                            com.jiacimu.lulu.data.CompanionPresenceStore.clearMessageAnchor()
                            showPresence = true
                        })
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .padding(top = toolbarHeight + heroHeight + lowerMist + 4.dp)
                            .padding(start = 20.dp, end = 20.dp, bottom = 64.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(callName, color = CallInk, fontSize = 23.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        val liveStatus = when {
                            state.speaking -> state.replyActivity?.takeIf { it.isNotBlank() } ?: "${callName}正在说话…"
                            state.userSpeaking -> "正在听你说话…"
                            state.replyActivity != null -> state.replyActivity.orEmpty()
                            state.microphoneMuted -> "麦克风已关闭"
                            state.errorMessage.isNotBlank() -> "语音处理出错"
                            state.statusMessage.contains("识别") -> "正在识别你刚才说的话…"
                            state.partialTranscript.isNotBlank() -> "已听到，等待语音结束…"
                            state.listening -> "等待你说话"
                            else -> "正在陪伴"
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(when (state.phase) {
                                CallPhase.Ready -> if (activeArchive == null) "请选择电话模型" else "准备拨打"
                                CallPhase.Dialing -> "正在呼叫…"
                                CallPhase.Connected -> formatCallDuration(state.elapsedSeconds)
                                CallPhase.Ended -> "通话已结束"
                                CallPhase.Idle -> ""
                            }, style = TextStyle(fontFeatureSettings = "tnum"),
                                color = CallMuted, fontSize = 12.sp, maxLines = 1)
                            if (state.connected) {
                                Text("·", color = CallMuted, fontSize = 12.sp)
                                CallMicrophoneMeter(state, animated)
                                Text("·", color = CallMuted, fontSize = 12.sp)
                                Text(liveStatus, color = CallMuted, fontSize = 12.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Spacer(Modifier.height(5.dp))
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
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (captionRows.isEmpty()) {
                        Text("等待对话开始…", color = Color(0xFFB4B4BB), fontSize = 13.sp,
                            textAlign = TextAlign.Center)
                    } else {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            itemsIndexed(captionRows, key = { _, row -> row.id }) { index, row ->
                                CallCaptionLine(row, captionRows.lastIndex - index)
                            }
                        }
                        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(12.dp)
                            .background(Brush.verticalGradient(listOf(Color.White, Color.White.copy(alpha = 0f)))))
                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(12.dp)
                            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0f), Color.White))))
                    }
                }
                Spacer(Modifier.height(8.dp))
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
                                disabledContainerColor = Color(0xFFF3F4F6),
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
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            CallControl(
                                icon = when {
                                    state.speakerEnabled -> Icons.Outlined.VolumeUp
                                    state.audioRouteLabel.contains("耳机") -> Icons.Outlined.Headphones
                                    else -> Icons.Outlined.PhoneInTalk
                                },
                                label = state.audioRouteLabel,
                                active = state.speakerEnabled,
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
                        Spacer(Modifier.height(8.dp))
                    }
                    CallTopBar(
                        onMinimize = onDismiss, connected = state.connected, sleepMode = state.sleepMode,
                        onToggleSleep = LuluVoiceCallSession::toggleSleepMode, onOpenSettings = onOpenSettings,
                        onVideo = { LuluCallWindowController.setVideoMode(true) },
                        modifier = Modifier.align(Alignment.TopCenter)
                            .padding(top = statusHeight + 8.dp, start = 12.dp, end = 12.dp, bottom = 8.dp),
                    )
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

private data class EditorialCaption(val id: String, val prefix: String?, val text: String)

/** Display grouping only: consecutive utterances from the same speaker share a label. */
private fun buildCallCaptionRows(
    messages: List<LuluChatMessage>, playing: String, partial: String, characterName: String,
): List<EditorialCaption> = buildList {
    var previousMine: Boolean? = null
    fun appendCaption(id: String, content: String, mine: Boolean) {
        PhoneSubtitleLayout.lines(content).forEachIndexed { index, line ->
            val prefix = if (previousMine != mine) {
                if (mine) "我：" else "$characterName："
            } else null
            add(EditorialCaption("$id-$index", prefix, line))
            previousMine = mine
        }
    }
    messages.forEach { message ->
        appendCaption("message-${message.id}", message.content, message.sender == LuluChatMessage.Sender.User)
    }
    if (playing.isNotBlank()) appendCaption("playing", playing, false)
    if (partial.isNotBlank()) appendCaption("partial", partial, true)
}

@Composable
private fun CallCaptionLine(row: EditorialCaption, age: Int) {
    val size = when (age) { 0 -> 17; 1 -> 14; else -> 12 }
    Text(row.prefix.orEmpty() + row.text, modifier = Modifier.fillMaxWidth(),
        color = when (age) { 0 -> CallInk; 1 -> CallMuted; else -> Color(0xFF747C88) },
        fontSize = size.sp, fontWeight = if (age == 0) FontWeight.Medium else FontWeight.Normal,
        lineHeight = (size + 8).sp, textAlign = TextAlign.Center)
}

/** Scope status bar styling to the voice dialog; restore it when switching to video. */
@Composable
private fun CallEditorialStatusBar() {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    DisposableEffect(window, view) {
        val controller = WindowCompat.getInsetsController(window, view)
        val oldLight = controller.isAppearanceLightStatusBars
        val oldColor = window.statusBarColor
        val oldContrast = if (android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null
        window.statusBarColor = android.graphics.Color.WHITE
        controller.isAppearanceLightStatusBars = true
        if (android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        onDispose {
            window.statusBarColor = oldColor
            controller.isAppearanceLightStatusBars = oldLight
            if (android.os.Build.VERSION.SDK_INT >= 29 && oldContrast != null) {
                window.isStatusBarContrastEnforced = oldContrast
            }
        }
    }
}

@Composable
private fun CallEditorialPortrait(
    avatarUri: String?, name: String, animated: Boolean, modifier: Modifier,
    topExtension: androidx.compose.ui.unit.Dp, heroHeight: androidx.compose.ui.unit.Dp,
    bottomExtension: androidx.compose.ui.unit.Dp, onClick: () -> Unit,
) {
    val context = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, avatarUri) {
        value = null
        value = withContext(Dispatchers.IO) {
            avatarUri?.takeIf { it.isNotBlank() }?.let { loadLuluAvatarBitmap(context, it, preferPreview = false) }
        }
    }
    val scale = if (animated && bitmap != null) {
        val transition = rememberInfiniteTransition(label = "call portrait")
        transition.animateFloat(1f, 1.012f,
            infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breath")
    } else null
    // One overlapping composition: never butt a sharp photograph against a
    // separate gradient rectangle. Fade actual image pixels into the mist.
    val upperFeather = minOf(40.dp, heroHeight * .24f)
    val lowerFeather = minOf(38.dp, heroHeight * .23f)
    BoxWithConstraints(modifier.height(topExtension + heroHeight + bottomExtension).background(Color.White)) {
        val portrait = bitmap
        val edges = remember(portrait, maxWidth, heroHeight) {
            if (portrait == null || maxWidth.value <= 0f || heroHeight.value <= 0f) null
            else {
                val ratio = maxWidth.value / heroHeight.value
                val cropW = minOf(portrait.width.toFloat(), portrait.height * ratio)
                val cropH = minOf(portrait.height.toFloat(), portrait.width / ratio)
                val left = (portrait.width - cropW) * .5f
                val top = (portrait.height - cropH) * .625f
                // Average a small patch rather than stretching individual
                // black hairs or bright pixels into vertical streaks.
                fun edge(fraction: Float): List<Color> = (0..8).map { i ->
                    var red = 0; var green = 0; var blue = 0
                    for (dy in -2..2) for (dx in -2..2) {
                        val x = (left + cropW * i / 8f + cropW * dx / 80f)
                            .toInt().coerceIn(0, portrait.width - 1)
                        val y = (top + cropH * fraction + cropH * dy / 80f)
                            .toInt().coerceIn(0, portrait.height - 1)
                        val pixel = portrait.getPixel(x, y)
                        red += android.graphics.Color.red(pixel)
                        green += android.graphics.Color.green(pixel)
                        blue += android.graphics.Color.blue(pixel)
                    }
                    Color(red / 25, green / 25, blue / 25)
                }
                runCatching { edge(.08f) to edge(.92f) }.getOrNull()
            }
        }
        if (portrait != null && edges != null) {
            Box(Modifier.fillMaxWidth().height(topExtension + upperFeather)) {
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(edges.first)))
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.White,
                    .30f to Color.White.copy(alpha = .93f),
                    .62f to Color.White.copy(alpha = .72f),
                    1f to Color.White.copy(alpha = .28f))))
            }
            Box(Modifier.offset(y = topExtension + heroHeight - lowerFeather)
                .fillMaxWidth().height(lowerFeather + bottomExtension)) {
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(edges.second)))
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.White.copy(alpha = .12f),
                    .40f to Color.White.copy(alpha = .55f),
                    .78f to Color.White.copy(alpha = .94f),
                    1f to Color.White)))
            }
        }
        Box(Modifier.offset(y = topExtension).fillMaxWidth().height(heroHeight)
            .clipToBounds().clickable(onClick = onClick), contentAlignment = Alignment.Center) {
            if (portrait != null) {
                Image(bitmap = portrait.asImageBitmap(), contentDescription = name + " 的头像",
                    modifier = Modifier.matchParentSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val upper = (upperFeather.toPx() / size.height).coerceIn(.01f, .45f)
                            val lower = (lowerFeather.toPx() / size.height).coerceIn(.01f, .45f)
                            drawRect(brush = Brush.verticalGradient(
                                0f to Color.Transparent,
                                upper * .35f to Color.Black.copy(alpha = .20f),
                                upper * .70f to Color.Black.copy(alpha = .80f),
                                upper to Color.Black,
                                1f - lower to Color.Black,
                                1f - lower * .70f to Color.Black.copy(alpha = .80f),
                                1f - lower * .35f to Color.Black.copy(alpha = .20f),
                                1f to Color.Transparent),
                                blendMode = BlendMode.DstIn)
                        }
                        .graphicsLayer {
                            scaleX = scale?.value ?: 1f
                            scaleY = scale?.value ?: 1f
                        }, alignment = BiasAlignment(0f, .25f), contentScale = ContentScale.Crop)
            } else Text(name.take(1), color = CallMuted.copy(alpha = .25f), fontSize = 64.sp)
        }
    }
}

@Composable
private fun CallMicrophoneMeter(state: LuluVoiceCallState, animated: Boolean) {
    val wave = if (animated && (state.speaking || state.replyActivity != null)) {
        val transition = rememberInfiniteTransition(label = "call wave")
        transition.animateFloat(0f, 1f,
            infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse), label = "wave")
    } else null
    Row(Modifier.height(13.dp), horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { index ->
            val level = if (animated && state.userSpeaking && !state.microphoneMuted)
                state.inputLevel.coerceIn(0f, 1f) else 0f
            Box(Modifier.width(2.dp).height(12.dp).graphicsLayer {
                val activity = wave?.value ?: level
                scaleY = .23f + .77f * activity * (if (index == 1) 1f else .65f)
            }.clip(CircleShape).background(CallMuted))
        }
    }
}

@Composable
private fun CallTopBar(
    onMinimize: () -> Unit, connected: Boolean, sleepMode: Boolean,
    onToggleSleep: () -> Unit, onOpenSettings: (() -> Unit)?, onVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CallFrostButton(Icons.Outlined.KeyboardArrowDown, "缩小通话", null, onMinimize)
        Spacer(Modifier.weight(1f))
        CallFrostButton(Icons.Outlined.Videocam, "Live2D", "Live2D", onVideo)
        if (connected) CallFrostButton(Icons.Outlined.NightsStay,
            if (sleepMode) "结束哄睡" else "哄睡", if (sleepMode) "结束哄睡" else "哄睡", onToggleSleep)
        if (onOpenSettings != null) CallFrostButton(Icons.Outlined.Settings, "设置", null, onOpenSettings)
    }
}

@Composable
private fun CallFrostButton(icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String, label: String?, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = Color.White.copy(alpha = .78f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = .9f)), shadowElevation = 1.dp) {
        Row(Modifier.height(48.dp).widthIn(min = 48.dp).padding(horizontal = if (label == null) 0.dp else 10.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, description, tint = CallInk, modifier = Modifier.size(18.dp))
            if (label != null) Text(label, color = CallInk, fontSize = 12.sp, maxLines = 1)
        }
    }
}

/** Tap toggles continuous input; holding a muted mic speaks temporarily.
 * A short release grace lets STT receive the trailing syllable before capture shuts down. */
@Composable
private fun CallMicrophoneControl(state: LuluVoiceCallState) {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) .95f else 1f, label = "mic press")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier.size(68.dp)
                .clip(CircleShape)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .background(if (pressed) Color(0xFF30323A) else CallInk)
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        pressed = true
                        try {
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
                        } finally { pressed = false }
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
                modifier = Modifier.size(28.dp), tint = Color.White,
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
        Surface(onClick = onClick, modifier = Modifier.size(56.dp), shape = CircleShape,
            color = if (danger) CallDanger else if (active) Color(0xFFF3F4F6) else Color.White,
            border = if (danger) null else BorderStroke(1.dp, if (active) Color(0xFFD1D5DB) else CallLine)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, label, modifier = Modifier.size(25.dp), tint = if (danger) Color.White else CallInk)
            }
        }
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
