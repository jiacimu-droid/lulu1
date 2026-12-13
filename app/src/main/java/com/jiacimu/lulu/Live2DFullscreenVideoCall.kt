package com.jiacimu.lulu

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidPixelColor
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext

import androidx.compose.foundation.background
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import com.jiacimu.lulu.ai.VisionModelService
import java.io.File
import org.json.JSONObject

/**
 * Sample the ACTUAL Android window composition after the JPEG overlay is
 * removed. Offscreen WebGL pixels alone cannot prove the image is visible on
 * devices where the WebView compositor draws black. Unknown is a failure:
 * the proven JPEG bridge remains available.
 */
private suspend fun probePresentedWebGL(context: Context, webView: WebView?): Int? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        webView == null || !webView.isAttachedToWindow ||
        webView.width < 64 || webView.height < 64) return null
    var current: Context? = context
    for (attempt in 0 until 12) {
        if (current is Activity) break
        current = (current as? ContextWrapper)?.baseContext
    }
    val window = (current as? Activity)?.window ?: return null
    val location = IntArray(2)
    webView.getLocationInWindow(location)
    val right = (location[0] + webView.width).coerceAtMost(window.decorView.width)
    val bottom = (location[1] + webView.height).coerceAtMost(window.decorView.height)
    if (location[0] < 0 || location[1] < 0 ||
        right - location[0] < 64 || bottom - location[1] < 64) return null
    val rect = Rect(location[0], location[1], right, bottom)
    val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
    return suspendCancellableCoroutine { continuation ->
        try {
            PixelCopy.request(window, rect, image, { result ->
                var colored: Int? = null
                if (result == PixelCopy.SUCCESS) {
                    var nonBackground = 0
                    // Middle of the character, avoiding the video toolbar.
                    for (y in 25 until 66) for (x in 21 until 75) {
                        val pixel = image.getPixel(x, y)
                        val red = AndroidPixelColor.red(pixel)
                        val green = AndroidPixelColor.green(pixel)
                        val blue = AndroidPixelColor.blue(pixel)
                        if (!Live2DGpuSurfaceFrameCheck.isBackdropPixel(pixel) &&
                            (maxOf(red, green, blue) > 90 ||
                                maxOf(red, green, blue) - minOf(red, green, blue) > 28))
                            nonBackground++
                    }
                    colored = nonBackground
                }
                image.recycle()
                if (continuation.isActive) continuation.resume(colored)
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
            image.recycle()
            if (continuation.isActive) continuation.resume(null)
        }
    }
}

/** Audio progress and provisional speech are independent facts. A short
 * phrase can arrive after VAD has already cleared userSpeaking. */
internal fun videoCallCaption(state: LuluVoiceCallState, savedCaption: String): String {
    if (!state.connected) return ""
    val words = when {
        state.speaking && state.playingTranscript.isNotBlank() -> state.playingTranscript
        state.partialTranscript.isNotBlank() -> state.partialTranscript
        savedCaption.isNotBlank() -> savedCaption
        state.replyActivity != null -> ""
        else -> state.statusMessage
    }
    // Keep the existing small overlay; never preview unaudible generated text.
    return words.lineSequence().filter { it.isNotBlank() }.toList()
        .takeLast(2).joinToString("\n").takeLast(96)
}

/**
 * True portrait full-screen virtual video call; existing audio-only UI remains untouched.
 * A creator portrait stays visible while WebGL is loading or unavailable.
 */
@Composable
internal fun Live2DFullscreenVideoCall(
    characterId: String,
    characterName: String,
    state: LuluVoiceCallState,
    savedCaption: String,
    modelUrl: String?,
    creatorPreview: File?,
    coreReady: Boolean,
    avatarUri: String?,
    mouthLevel: Float,
    previewExpression: String?,
    previewMotion: Pair<String, Int>?,
    previewRevision: Int,
    manualHead: Live2DVisualActionBus.Head?,
    availableAnimations: Live2DModelControls,
    onPreviewExpression: (String) -> Unit,
    onPreviewMotion: (Pair<String, Int>) -> Unit,
    onPreviewHead: (Live2DVisualActionBus.Head) -> Unit,
    setupMessage: String,
    onSwitchToVoice: () -> Unit,
    onMinimize: () -> Unit,
    onChangeModel: () -> Unit,
    onRetryCore: () -> Unit,
    onStartCall: () -> Unit,
) {
    val cues by Live2DVisualActionBus.cues.collectAsState()
    // A queued TTS HTTP request is NOT audible speech. Motion must follow the
    // real onStarted event, never the queue-wide busy flag.
    val actualSpeech by Live2DSpeechTimeline.events.collectAsState()
    val avatarPresentations by AvatarController.states.collectAsState()
    val avatarPresentation = avatarPresentations[characterId]
    // The intimate kiss clip is a character-chosen video action, not a manual
    // command from the in-call motion audition. The playground can test it.
    val manualMotionOptions = availableAnimations.motions.filterNot {
        it == availableAnimations.catalog.kiss
    }
    val cue = cues[characterId]?.takeIf { it.callId == state.callExperienceId }
    DisposableEffect(characterId, state.callExperienceId) {
        onDispose {
            val current = LuluVoiceCallSession.state.value
            if (current.connected && current.characterId == characterId &&
                current.callExperienceId == state.callExperienceId &&
                LuluCallWindowController.videoRequested.value) {
                // This is only a minimized video panel; audio and the model's
                // authored cue belong to the existing phone session.
                Live2DVisualActionBus.stageDetached(characterId, state.callExperienceId)
            } else {
                Live2DVisualActionBus.stageClosed(characterId, state.callExperienceId)
            }
        }
    }
    // Familiar face-first framing for calls; the user can pull back to a full
    // body without reloading the model or interrupting the call audio.
    var framingMode by remember(modelUrl) { mutableStateOf("portrait") }
    var videoMenuExpanded by remember(modelUrl) { mutableStateOf(false) }
    var expressionPickerExpanded by remember(modelUrl) { mutableStateOf(false) }
    var motionPickerExpanded by remember(modelUrl) { mutableStateOf(false) }
    // Compatibility-only resolution budget; it is never a user-facing
    // renderer selector. Direct WebGL and GPU Surface keep full model quality.
    val qualityMode = "smooth"
    var interactionMode by remember(modelUrl) { mutableStateOf("hand") }
    var interactionMenuOpen by remember(modelUrl) { mutableStateOf(false) }
    var interactionForce by remember(modelUrl) { mutableFloatStateOf(.25f) }
    var forceMenuOpen by remember(modelUrl) { mutableStateOf(false) }
    var touchCalibrationMode by remember(modelUrl) { mutableStateOf(false) }
    var touchRegionMenuOpen by remember(modelUrl) { mutableStateOf(false) }
    var touchRegion by remember(modelUrl) { mutableStateOf("cheek-left") }
    val touchCalibrationContext = LocalContext.current
    val touchCalibrationPrefs = remember(touchCalibrationContext) {
        touchCalibrationContext.getSharedPreferences("lulu_live2d_touch_zones_v1",
            android.content.Context.MODE_PRIVATE)
    }
    var touchRadius by remember(modelUrl, touchRegion) {
        val savedRadius = runCatching {
            JSONObject(touchCalibrationPrefs.getString(modelUrl, "{}") ?: "{}")
                .optJSONObject(touchRegion)?.optDouble("rx")?.toFloat()
        }.getOrNull()?.takeIf { it.isFinite() && it >= Live2DTouchZones.minimumRadius }
        mutableFloatStateOf(savedRadius ?: Live2DTouchZones.defaultRadius(touchRegion))
    }
    var touchSizeRevision by remember(modelUrl) { mutableIntStateOf(0) }
    var touchCalibrationReset by remember(modelUrl) { mutableIntStateOf(0) }
    val cameraContext = LocalContext.current
    val cameraSession by LuluCallCameraSession.state.collectAsState()
    val selfCameraEnabled = cameraSession.enabled &&
        cameraSession.characterId == characterId &&
        cameraSession.callId == state.callExperienceId
    val cameraShared = selfCameraEnabled && cameraSession.sharing
    var cameraPermissionFailure by remember(characterId) { mutableStateOf("") }
    var cameraStatusMessage by remember(characterId, state.callExperienceId) {
        mutableStateOf("")
    }
    val cameraFailure = cameraPermissionFailure.ifBlank { cameraSession.error }
    val cameraShareStatus = cameraStatusMessage.ifBlank { cameraSession.status }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            cameraPermissionFailure = ""
            LuluCallCameraSession.requestOpen(cameraContext,
                characterId, state.callExperienceId)
        } else cameraPermissionFailure = "未授予相机权限，前置摄像头保持关闭"
    }
    fun toggleSelfCamera() {
        if (selfCameraEnabled) {
            LuluCallCameraSession.requestClose(cameraContext)
            cameraStatusMessage = ""
        } else if (!state.connected || state.callExperienceId.isBlank()) {
            cameraPermissionFailure = "请在通话接通后开启摄像头"
        } else if (ContextCompat.checkSelfPermission(cameraContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) {
            cameraPermissionFailure = ""
            LuluCallCameraSession.requestOpen(cameraContext, characterId, state.callExperienceId)
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }
    var touchFeedback by remember(characterId, modelUrl) { mutableStateOf("") }
    LaunchedEffect(touchFeedback) {
        if (touchFeedback.isNotBlank()) {
            delay(1_250L)
            touchFeedback = ""
        }
    }
    var renderRetry by remember(modelUrl) { mutableIntStateOf(0) }
    var expressionStage by remember(modelUrl, renderRetry) {
        mutableStateOf<android.webkit.WebView?>(null)
    }
    var nativeFrameReady by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    // Record only a genuinely visible Android frame during the connected call.
    // Rendering may finish BEFORE dialing; the connected-state key handles it.
    LaunchedEffect(nativeFrameReady, state.connected, state.callExperienceId, characterId) {
        if (nativeFrameReady && state.connected && state.callExperienceId.isNotBlank()) {
            com.jiacimu.lulu.data.InteractionSignalBridge.recordVideoSelected(
                characterId, state.callExperienceId)
            com.jiacimu.lulu.data.InteractionSignalBridge.recordVideoRendered(
                characterId, state.callExperienceId)
        }
    }
    var stageStatus by remember(modelUrl) { mutableStateOf("loading") }
    var stageDetail by remember(modelUrl) { mutableStateOf("正在加载模型…") }
    var motionFailureNotice by remember(state.callExperienceId) { mutableStateOf("") }
    LaunchedEffect(state.callExperienceId, cue?.sequence) {
        // A failure belongs to one exact visual decision; a later chosen
        // score must not inherit its warning before its own renderer receipt.
        motionFailureNotice = ""
    }
    var videoPerformance by remember(modelUrl) { mutableStateOf("") }
    var rendererPerformance by remember(modelUrl) { mutableStateOf("") }
    // One public video experience, three internal recovery stages:
    // WebGL direct (least overhead), GPU Surface (verified on this device),
    // then only a hidden JPEG safety fallback if neither is visible.
    // The existing JPEG first frame is retained until native display startup
    // can be independently verified; never show a black avatar to simplify UI.
    val displayPrefs = remember(cameraContext) {
        cameraContext.getSharedPreferences("lulu_live2d_display_v1", Context.MODE_PRIVATE)
    }
    var directWebGL by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    var directVerified by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    var gpuSurfaceRequested by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    var gpuSurfaceVerified by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    val displayChannelLabel = when {
        gpuSurfaceVerified -> "显示 · GPU Surface 已验证 · 屏幕 FPS 未测"
        gpuSurfaceRequested -> "显示 · GPU Surface 验证中（JPEG 兜底）"
        directVerified -> "显示 · WebGL 直显已验证 · 屏幕 FPS 未测"
        directWebGL -> "显示 · WebGL 直显验证中"
        else -> "显示 · JPEG 原生镜像"
    }
    val displayChannelDetail = when {
        gpuSurfaceVerified ->
            videoPerformance.substringAfter(" · 无 JPEG 中转 · ", "")
                .takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        gpuSurfaceRequested || directWebGL -> ""
        else -> videoPerformance.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    }
    var autoDisplayAttempted by remember(modelUrl, renderRetry) { mutableStateOf(false) }
    // Start from a verified JPEG frame, then select ONE high-quality display
    // automatically. Remember the last successful transport for this model so
    // a known-black WebGL path isn't retried on every new video call.
    LaunchedEffect(modelUrl, nativeFrameReady, renderRetry) {
        if (modelUrl != null && nativeFrameReady && !autoDisplayAttempted) {
            autoDisplayAttempted = true
            videoPerformance = ""
            if (displayPrefs.getString("preferred:$modelUrl", "") == "gpu") {
                gpuSurfaceRequested = true
            } else {
                directWebGL = true
            }
        }
    }
    LaunchedEffect(directWebGL, nativeFrameReady, expressionStage, renderRetry) {
        if (!directWebGL || !nativeFrameReady || expressionStage == null) return@LaunchedEffect
        directVerified = false
        // Prove actual Android composition, not merely an offscreen GL frame.
        // The native JPEG overlay is temporarily removed ONLY for this probe.
        delay(700)
        val first = withTimeoutOrNull(2_000L) {
            probePresentedWebGL(cameraContext, expressionStage)
        }
        if (!directWebGL) return@LaunchedEffect
        if (first != null && first >= 100) {
            directVerified = true
            videoPerformance = "直显已验证"
            if (modelUrl != null) displayPrefs.edit()
                .putString("preferred:$modelUrl", "direct").apply()
        } else {
            // Same WebView/session; Android restores its JPEG visible layer
            // before a GPU Surface trial. Only the failing path is discarded.
            directWebGL = false
            directVerified = false
            gpuSurfaceRequested = true
            videoPerformance = "WebGL 直显未通过，正在尝试 GPU 画面"
        }
    }
    var reportedAngles by remember(modelUrl) { mutableStateOf("") }
    // Video can load before the call is dialed. Once Android creates the real
    // call ID, attach the already-ready renderer to that session, not the empty ID.
    LaunchedEffect(stageStatus, state.callExperienceId, reportedAngles) {
        if (stageStatus == "ready" && state.callExperienceId.isNotBlank()) {
            Live2DVisualActionBus.stageReady(characterId, state.callExperienceId)
            Live2DVisualActionBus.stageParameters(characterId, state.callExperienceId, reportedAngles)
        }
    }
    // An oversized texture or broken JS bundle must not leave a silent gray canvas forever.
    // Late successful render may still recover and replace this static preview.
    LaunchedEffect(modelUrl, coreReady, renderRetry) {
        if (modelUrl != null && coreReady) {
            delay(25_000)
            if (stageStatus != "ready" && stageStatus != "error" &&
                stageStatus != "fatal") {
                stageStatus = "error"
                stageDetail = "动态模型加载超过25秒，请检查贴图大小或 Cubism 兼容性"
                Live2DVisualActionBus.stageClosed(characterId, state.callExperienceId)
            }
        }
    }
    val rendered = stageStatus == "ready"
    // Keep the SAME video chrome through WebGL startup. Wait for the
    // real Android frame, then dissolve the portrait into it.
    val previewOpacity by animateFloatAsState(
        targetValue = if (rendered && nativeFrameReady) 0f else 1f,
        label = "video-first-frame-dissolve",
    )
    val hasCreatorPreview = creatorPreview?.isFile == true
    Box(Modifier.fillMaxSize().background(Color(0xFFE9EDF4))) {
        // The stage can switch between waist-up and full-body framing without
        // destroying its native WebView or touching the existing audio session.
        // A terminated GPU renderer must be removed from the hierarchy before
        // creating another WebView. Never keep a dead native view on screen.
        if (modelUrl != null && coreReady && stageStatus != "fatal") {
            key(modelUrl, renderRetry) {
            Live2DCallStage(
                characterId = characterId,
                modelUrl = modelUrl,
                callId = state.callExperienceId,
                speaking = state.connected && actualSpeech.callId == state.callExperienceId &&
                    actualSpeech.characterId == characterId &&
                    actualSpeech.phase == Live2DSpeechTimeline.Phase.Playing,
                listening = state.connected && state.listening,
                thinking = state.connected && state.thinking,
                mouthLevel = mouthLevel,
                hasPcmSamples = avatarPresentation?.hasPcmSamples == true,
                previewExpression = cue?.expression ?: previewExpression,
                previewMotion = cue?.motion ?: previewMotion,
                previewHead = cue?.head ?: manualHead,
                previewBody = cue?.body,
                previewFace = cue?.face,
                previewBeats = cue?.beats.orEmpty(),
                previewRevision = if (cue != null) cue.sequence.toInt() else previewRevision,
                previewImmediate = cue?.immediate ?: true,
                // Both imported models and Hiyori were verified on the actual
                // device only through the native Compose presentation path.
                nativeMirrorEnabled = !directWebGL && !gpuSurfaceVerified,
                gpuSurfaceRequested = gpuSurfaceRequested,
                onGpuSurfaceResult = { ok, reason ->
                    // A real surface pixel probe, not GPU ticker FPS, owns
                    // transport success. Only proven surfaces stop the JPEG
                    // bridge; errors keep the working fallback.
                    gpuSurfaceVerified = ok
                    videoPerformance = reason
                    if (ok) {
                        if (modelUrl != null) displayPrefs.edit()
                            .putString("preferred:$modelUrl", "gpu").apply()
                    } else {
                        gpuSurfaceRequested = false
                        if (modelUrl != null) displayPrefs.edit()
                            .remove("preferred:$modelUrl").apply()
                    }
                },
                framingMode = framingMode,
                qualityMode = qualityMode,
                interactionMode = interactionMode,
                interactionForce = interactionForce,
                calibrationMode = touchCalibrationMode,
                calibrationRegion = touchRegion,
                calibrationRadius = touchRadius,
                calibrationSizeRevision = touchSizeRevision,
                calibrationResetRevision = touchCalibrationReset,
                onWebViewReady = { expressionStage = it },
                onModelTouch = { region, gesture, force, durationMillis ->
                    // The JS renderer only reports real, model-hit touches.
                    // Do not record a digital-body interaction before Android
                    // has presented an actual frame in this connected call.
                    if (nativeFrameReady && state.connected &&
                        state.callExperienceId.isNotBlank()) {
                        com.jiacimu.lulu.data.InteractionSignalBridge.recordVideoRendered(
                            characterId, state.callExperienceId)
                        if (LuluVoiceCallSession.onLive2DTouch(characterId,
                                state.callExperienceId, region, gesture, force, durationMillis)) {
                            val label = Live2DTouchZones.label(region) ?: "身体"
                            touchFeedback = when (gesture) {
                                "kiss" -> "亲亲 · $label"
                                "slap" -> "扇了一下 · $label"
                                "slap-left" -> "向左扇了一下 · $label"
                                "slap-right" -> "向右扇了一下 · $label"
                                "stroke-left" -> "轻轻向左抚摸 · $label"
                                "stroke-right" -> "轻轻向右抚摸 · $label"
                                "stroke-up" -> "向上抚摸 · $label"
                                "stroke-down" -> "向下抚摸 · $label"
                                "stroke" -> "摸到了 · $label"
                                "hold" -> "碰到了 · $label"
                                else -> "戳到了 · $label"
                            }
                        }
                    }
                },
                onStatus = { phase, detail ->
                    // A dead WebView can still emit queued console messages after
                    // onRenderProcessGone. Never recreate it without user retry.
                    if (stageStatus == "fatal" && phase != "fatal") return@Live2DCallStage
                    if (phase == "motion-started" || phase == "motion-failed") {
                        // Only the currently owned character cue may update
                        // user-visible playback status. Manual auditions and
                        // stale WebViews are not evidence of role action.
                        val accepted = Live2DVisualActionBus.recordMotionOutcome(
                            characterId, state.callExperienceId, phase, detail)
                        if (accepted) motionFailureNotice = if (phase == "motion-failed")
                            "本句 Motion3 未启动，语音仍正常" else ""
                    } else if (phase == "performance") {
                        // GPU render cadence and Android delivered cadence are
                        // separate measurements, not one misleading FPS.
                        if (detail.startsWith("WebGL")) rendererPerformance = detail
                        else videoPerformance = detail
                    } else if (phase == "parameters") {
                        reportedAngles = detail
                        Live2DVisualActionBus.stageParameters(characterId,
                            state.callExperienceId, detail)
                    } else if (phase == "diagnostic" &&
                        detail.startsWith("原生 Compose 画面桥接已取得首帧")) {
                        // A JS 'ready' event validates offscreen pixels only.
                        // The actual Native Compose image exists at this point.
                        nativeFrameReady = true
                        stageStatus = "ready"
                        stageDetail = detail
                        Live2DVisualActionBus.stageReady(characterId, state.callExperienceId)
                    } else if (phase == "diagnostic" || phase == "step" || phase == "resource") {
                        // Diagnostics are not model readiness. In particular, a
                        // successful GPU capability probe must never hide the fallback.
                        stageDetail = detail
                    } else if (phase == "ready") {
                        // Do not remove the creator portrait while this device
                        // is still waiting for its FIRST native-frame callback.
                        if (!nativeFrameReady) {
                            stageStatus = "loading"
                            stageDetail = "模型已绘制，正在转为 Android 原生画面…"
                        }
                    } else if (nativeFrameReady && phase == "loading") {
                        // A delayed WebView log must not conceal a live native image.
                        stageDetail = detail
                    } else {
                        stageStatus = phase
                        stageDetail = detail
                        if (phase == "error" || phase == "fatal") {
                            nativeFrameReady = false
                            Live2DVisualActionBus.stageClosed(characterId, state.callExperienceId)
                        }
                    }
                },
            )
            }
        }
        // Static full-body preview is a model asset, never the separated texture atlas.
        // Hide it as soon as Live2D actually reports a successful model render.
        if (previewOpacity > .005f || modelUrl == null || !coreReady) {
            Box(Modifier.fillMaxSize().graphicsLayer(alpha = previewOpacity),
                contentAlignment = Alignment.Center) {
                Live2DCreatorPreview(
                    file = creatorPreview,
                    portraitFraming = framingMode != "full",
                    modifier = Modifier.fillMaxSize(),
                    fallback = {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LuluProfileAvatar(imageUri = avatarUri, fallback = characterName.take(1),
                                size = 220)
                        }
                    },
                )
            }
        }
        // The service owns capture; leaving this page only detaches the preview.
        if (selfCameraEnabled) {
            Column(
                modifier = Modifier.align(Alignment.TopEnd)
                    .statusBarsPadding().padding(top = 82.dp, end = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(width = 112.dp, height = 154.dp)
                    .clip(RoundedCornerShape(17.dp)).background(Color(0xFF33363B))) {
                    Live2DSelfCameraPreview()
                }
                Spacer(Modifier.height(5.dp))
                Text(if (cameraShared) "正在共享 · 每45秒取帧"
                    else "本机预览 · 未分享给AI",
                    color = Color.White, fontSize = 10.sp,
                    modifier = Modifier.background(Color.Black.copy(alpha = .5f))
                        .padding(horizontal = 5.dp, vertical = 3.dp))
                TextButton(
                    onClick = {
                        if (cameraShared) {
                            LuluCallCameraSession.setSharing(false)
                            cameraStatusMessage = ""
                        } else if (!state.connected || state.callExperienceId.isBlank()) {
                            cameraStatusMessage = "通话接通后才能分享"
                        } else if (!VisionModelService.canDescribeCamera(cameraContext, characterId)) {
                            cameraStatusMessage = "请先为当前角色选择支持图片的聊天模型"
                        } else {
                            cameraStatusMessage = ""
                            LuluCallCameraSession.setSharing(true)
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(if (cameraShared) "停止共享" else "共享给${characterName}",
                        color = if (cameraShared) Color(0xFFFFC5C5) else Color.White,
                        fontSize = 11.sp)
                }
                if (cameraShared) {
                    TextButton(
                        onClick = LuluCallCameraSession::captureNow,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) { Text("现在看一眼", color = Color.White, fontSize = 10.sp) }
                }
                if (cameraShareStatus.isNotBlank()) {
                    Text(cameraShareStatus, color = Color.White,
                        fontSize = 10.sp, maxLines = 3,
                        modifier = Modifier.background(Color.Black.copy(alpha = .5f))
                            .padding(horizontal = 5.dp, vertical = 3.dp))
                }
            }
        }
        if (touchFeedback.isNotBlank()) {
            Text(touchFeedback,
                modifier = Modifier.align(Alignment.Center)
                    .offset(y = 98.dp)
                    .background(Color.Black.copy(alpha = .53f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 13.dp, vertical = 7.dp),
                color = Color.White, fontSize = 13.sp)
        }
        if (motionPickerExpanded) {
            AlertDialog(
                onDismissRequest = { motionPickerExpanded = false },
                title = { Text("模型动作 · ${manualMotionOptions.size}") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())) {
                        manualMotionOptions.forEach { selected ->
                            val label = availableAnimations.catalog.entries[selected]?.name
                                ?: "${selected.first} · ${selected.second + 1}"
                            TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                                motionPickerExpanded = false
                                val stage = expressionStage
                                if (nativeFrameReady && stage != null) {
                                    stage.evaluateJavascript(
                                        "window.LuluLive2D && window.LuluLive2D.motion(" +
                                            JSONObject.quote(selected.first) + "," +
                                            selected.second + ",true,'manual')", null)
                                } else onPreviewMotion(selected)
                            }) { Text(label, modifier = Modifier.fillMaxWidth()) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { motionPickerExpanded = false }) { Text("关闭") }
                },
            )
        }
        if (expressionPickerExpanded) {
            AlertDialog(
                onDismissRequest = { expressionPickerExpanded = false },
                title = { Text("模型表情 · ${availableAnimations.expressions.size}") },
                text = {
                    Column(
                        Modifier.heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        availableAnimations.expressions.forEach { name ->
                            TextButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    expressionPickerExpanded = false
                                    // An audition is an explicit immediate visual
                                    // action, not a new character-model decision.
                                    // It must not be hidden behind an older live2d
                                    // cue's previewRevision on this connected call.
                                    val stage = expressionStage
                                    if (nativeFrameReady && stage != null) {
                                        stage.evaluateJavascript(
                                            "window.LuluLive2D && window.LuluLive2D.expression(" +
                                                org.json.JSONObject.quote(name) + ", true)",
                                            null,
                                        )
                                    } else {
                                        onPreviewExpression(name)
                                    }
                                },
                            ) {
                                Text(name, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { expressionPickerExpanded = false }) {
                        Text("关闭")
                    }
                },
            )
        }
        // A compact gradient over the avatar preserves the video-call feel.
        Box(Modifier.fillMaxWidth().height(162.dp).align(Alignment.TopCenter)
            .background(Brush.verticalGradient(listOf(Color(0xFF4E708B).copy(alpha = .20f), Color.Transparent))))
        Box(Modifier.fillMaxWidth().height(295.dp).align(Alignment.BottomCenter)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xFF385B74).copy(alpha = .39f)))))
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(Color(0xFF304C62).copy(alpha = .58f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onMinimize) {
                    Icon(Icons.Outlined.KeyboardArrowDown, "缩小通话", tint = Color.White)
                }
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(characterName, fontSize = 21.sp, color = Color.White,
                        fontWeight = FontWeight.SemiBold)
                    Text(when (state.phase) {
                        CallPhase.Connected -> "%02d:%02d".format(state.elapsedSeconds / 60,
                            state.elapsedSeconds % 60)
                        CallPhase.Dialing -> "正在呼叫…"
                        CallPhase.Ready -> "准备拨打"
                        CallPhase.Ended -> "通话已结束"
                        else -> "视频通话"
                    }, fontSize = 12.sp, color = Color.White.copy(alpha = .7f))
                    // Incoming calls and user-initiated turns share this exact
                    // model -> TTS -> audible lifecycle; no silent waiting.
                    state.replyActivity?.let { activity ->
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center) {
                            if (!state.speaking) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(10.dp),
                                    color = Color.White,
                                    strokeWidth = 1.5.dp,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(activity, fontSize = 11.sp,
                                color = Color.White.copy(alpha = .94f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { videoMenuExpanded = true }) {
                        Icon(Icons.Outlined.MoreVert, "视频通话设置", tint = Color.White)
                    }
                    DropdownMenu(
                        expanded = videoMenuExpanded,
                        onDismissRequest = { videoMenuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (framingMode == "head") "✓ 头部特写" else "头部特写") },
                            onClick = { framingMode = "head"; videoMenuExpanded = false },
                            leadingIcon = { Icon(Icons.Outlined.Face, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (framingMode == "portrait") "✓ 半身近景" else "半身近景") },
                            onClick = {
                                framingMode = "portrait"
                                videoMenuExpanded = false
                            },
                            leadingIcon = { Icon(Icons.Outlined.Face, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (framingMode == "full") "✓ 全身镜头" else "全身镜头") },
                            onClick = {
                                framingMode = "full"
                                videoMenuExpanded = false
                            },
                            leadingIcon = { Icon(Icons.Outlined.Portrait, null) },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(if (selfCameraEnabled) "关闭我的摄像头" else "打开我的摄像头") },
                            onClick = {
                                videoMenuExpanded = false
                                toggleSelfCamera()
                            },
                            leadingIcon = { Icon(Icons.Outlined.CameraFront, null) },
                        )
                        if (availableAnimations.expressions.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { Text("模型表情 · ${availableAnimations.expressions.size}") },
                                onClick = {
                                    videoMenuExpanded = false
                                    expressionPickerExpanded = true
                                },
                                leadingIcon = { Icon(Icons.Outlined.Face, null) },
                            )
                        }
                        if (manualMotionOptions.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { Text("模型动作 · ${manualMotionOptions.size}") },
                                onClick = {
                                    videoMenuExpanded = false
                                    motionPickerExpanded = true
                                },
                                leadingIcon = { Icon(Icons.Outlined.Portrait, null) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("更换 Live2D 模型") },
                            onClick = {
                                videoMenuExpanded = false
                                onChangeModel()
                            },
                            leadingIcon = { Icon(Icons.Outlined.Portrait, null) },
                        )
                        if (rendererPerformance.isNotBlank() || nativeFrameReady) {
                            HorizontalDivider()
                            if (rendererPerformance.isNotBlank()) {
                                Text("模型绘制 · " + rendererPerformance, fontSize = 11.sp,
                                    color = Color.DarkGray,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp))
                            }
                            Text(displayChannelLabel + displayChannelDetail, fontSize = 11.sp,
                                color = Color.DarkGray,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            // Same clean call chrome before and after the first native frame.
            // Renderer progress belongs in the diagnostics screen, not over the
            // author's portrait on every call resume/re-entry.
            if (!rendered && (modelUrl == null || stageStatus == "error" ||
                    stageStatus == "fatal" || (!coreReady && setupMessage.contains("失败")))) {
                val message = when {
                    modelUrl == null -> "尚未导入 Live2D 模型，右上角可更换"
                    !coreReady -> "Live2D 渲染核心暂不可用"
                    else -> stageDetail.ifBlank { "动态画面加载失败" }
                }
                Text(message, color = Color.White, fontSize = 12.sp, lineHeight = 18.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = .5f))
                        .padding(horizontal = 12.dp, vertical = 9.dp))
            }
            if (!rendered) {
                if ((stageStatus == "error" || stageStatus == "fatal") &&
                    modelUrl != null && coreReady) {
                    TextButton(onClick = {
                        Live2DVisualActionBus.stageClosed(characterId, state.callExperienceId)
                        stageStatus = "loading"
                        stageDetail = "正在重新创建 Live2D 图形画面…"
                        reportedAngles = ""
                        nativeFrameReady = false
                        renderRetry++
                    }) {
                        Text("重新载入动态人物", color = Color.White, fontSize = 12.sp)
                    }
                }
                if ((stageStatus == "error" || stageStatus == "fatal") && hasCreatorPreview) {
                    Text("静态形象仍可用，电话不中断。",
                        color = Color.White.copy(alpha = .75f), fontSize = 11.sp)
                }
                if (!coreReady && modelUrl != null && setupMessage.contains("失败")) {
                    TextButton(onClick = onRetryCore) {
                        Text("重试安装官方渲染核心", color = Color.White, fontSize = 12.sp)
                    }
                }
            }
            if (cameraFailure.isNotBlank()) {
                Text(cameraFailure, fontSize = 12.sp, color = Color.White,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(bottom = 8.dp))
            }
            val motionNotice = state.errorMessage.takeIf {
                it.startsWith("视频动作")
            } ?: motionFailureNotice
            if (state.connected && motionNotice.isNotBlank()) {
                Text(motionNotice, fontSize = 11.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = Color.White, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF304C62).copy(alpha = .80f))
                        .padding(horizontal = 12.dp, vertical = 6.dp))
            }
            val caption = videoCallCaption(state, savedCaption)
            if (caption.isNotBlank() && state.connected) {
                Text(caption, fontSize = 14.sp, maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 21.sp, color = Color(0xFF22374A),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White.copy(alpha = .88f))
                        .padding(horizontal = 14.dp, vertical = 8.dp))
            } else Spacer(Modifier.height(18.dp))
            if (modelUrl != null && state.connected) {
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xFF304C62).copy(alpha = .65f))
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        TextButton(onClick = { interactionMenuOpen = true }) {
                            Text(
                                when (interactionMode) {
                                    "pat" -> "手掌 · 扇"
                                    "kiss" -> "嘴唇 · 亲吻"
                                    else -> "手掌 · 抚摸"
                                },
                                color = Color.White,
                                fontSize = 12.sp,
                            )
                        }
                        DropdownMenu(
                            expanded = interactionMenuOpen,
                            onDismissRequest = { interactionMenuOpen = false },
                        ) {
                            listOf(
                                "hand" to "手掌 · 抚摸",
                                "pat" to "手掌 · 扇",
                                "kiss" to "嘴唇 · 亲吻",
                            ).forEach { (id, label) ->
                                DropdownMenuItem(
                                    text = { Text(if (interactionMode == id) "✓ $label" else label) },
                                    onClick = {
                                        interactionMode = id
                                        interactionMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    Box {
                        TextButton(modifier = Modifier.width(48.dp),
                            onClick = { forceMenuOpen = true }) {
                            Text(if (interactionForce < .6f) "轻" else "重",
                                color = Color.White, fontSize = 12.sp)
                        }
                        DropdownMenu(expanded = forceMenuOpen,
                            onDismissRequest = { forceMenuOpen = false }) {
                            listOf(.25f to "轻", .9f to "重").forEach { (force, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = {
                                    interactionForce = force
                                    forceMenuOpen = false
                                })
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { touchCalibrationMode = !touchCalibrationMode }) {
                        Text(if (touchCalibrationMode) "完成校准" else "触摸校准",
                            color = Color.White, fontSize = 12.sp)
                    }
                }
                if (touchCalibrationMode) {
                    Text("选部位 · 点人物 · 自动保存", color = Color.White, fontSize = 12.sp)
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(top = 5.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(Color(0xFF304C62).copy(alpha = .74f))
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { touchRegion = Live2DTouchZones.adjacentRegion(touchRegion, -1) }) { Text("上一个", color = Color.White, fontSize = 12.sp) }
                        Box {
                            TextButton(onClick = { touchRegionMenuOpen = true }) {
                                Text(Live2DTouchZones.label(touchRegion) ?: "脸颊",
                                    color = Color.White, fontSize = 12.sp)
                            }
                            DropdownMenu(
                                expanded = touchRegionMenuOpen,
                                onDismissRequest = { touchRegionMenuOpen = false },
                            ) {
                                Live2DTouchZones.labels.filterKeys {
                                    it !in setOf("head", "arm")
                                }.forEach { (id, label) ->
                                    DropdownMenuItem(text = {
                                        Text(if (touchRegion == id) "✓ $label" else label)
                                    }, onClick = {
                                        touchRegion = id
                                        touchRegionMenuOpen = false
                                    })
                                }
                            }
                        }
                        TextButton(onClick = { touchRegion = Live2DTouchZones.adjacentRegion(touchRegion, 1) }) { Text("下一个", color = Color.White, fontSize = 12.sp) }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { touchRadius = Live2DTouchZones.adjustRadius(touchRadius, -1); touchSizeRevision++ }) { Text("−", color = Color.White) }
                        Slider(
                            value = touchRadius,
                            onValueChange = { touchRadius = it; touchSizeRevision++ },
                            valueRange = Live2DTouchZones.minimumRadius.. .30f,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                        TextButton(onClick = { touchRadius = Live2DTouchZones.adjustRadius(touchRadius, 1); touchSizeRevision++ }) { Text("+", color = Color.White) }
                        TextButton(onClick = {
                            touchCalibrationReset++
                            touchRadius = Live2DTouchZones.defaultRadius(touchRegion)
                        }) {
                            Text("重置此处", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                VideoCallButton(Icons.Outlined.VideocamOff, "切为语音", onSwitchToVoice)
                if (state.connected) {
                    VideoCallButton(if (state.speakerEnabled) Icons.Outlined.VolumeUp
                        else Icons.Outlined.PhoneInTalk,
                        "声音输出", LuluVoiceCallSession::toggleSpeaker)
                    VideoCallButton(if (state.microphoneMuted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                        if (state.microphoneMuted) "打开麦克风" else "关闭麦克风",
                        LuluVoiceCallSession::toggleMicrophone)
                    VideoCallButton(Icons.Outlined.CallEnd, "挂断", LuluVoiceCallSession::endCall, danger = true)
                } else if (state.phase == CallPhase.Ready) {
                    VideoCallButton(Icons.Outlined.Call, "拨打", onStartCall)
                } else {
                    VideoCallButton(Icons.Outlined.CallEnd, "取消", LuluVoiceCallSession::cancelDial,
                        danger = true)
                }
            }
            // Raise phone controls above the Android gesture bar so the
            // character remains visible and buttons are easier to reach.
            Spacer(Modifier.height(52.dp))
        }
    }
}

@Composable
private fun VideoCallButton(icon: ImageVector, label: String, onClick: () -> Unit,
    danger: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).clip(CircleShape)
            .background(if (danger) Color(0xFFD94352) else Color(0xFF385971).copy(alpha = .89f))
            .border(1.dp, Color.White.copy(alpha = if (danger) .12f else .24f), CircleShape)
            .clickable(onClick = onClick), contentAlignment = Alignment.Center) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(25.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = Color.White.copy(alpha = .88f), fontSize = 11.sp)
    }
}
