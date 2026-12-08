package com.jiacimu.lulu

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.BitmapFactory
import android.util.Base64
import android.os.Build
import android.webkit.RenderProcessGoneDetail
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.FrameLayout
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebMessageCompat
import androidx.webkit.JavaScriptReplyProxy
import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

// A frame is acknowledged only after Android has decoded it, preventing
// WebView and Compose from accumulating latency or multiple large JPEG buffers.
private data class Live2DBinaryFrame(
    val jpeg: ByteArray, val reply: JavaScriptReplyProxy, val foregroundEpoch: Long,
)

/** Stage-local lifecycle state. No global WebView or call lifecycle is changed. */
internal class Live2DFrameVisibility(initiallyVisible: Boolean) {
    private data class State(val visible: Boolean, val epoch: Long)
    private val states = MutableStateFlow(State(initiallyVisible, 0))
    fun currentEpoch(): Long? = states.value.let { state -> state.epoch.takeIf { state.visible } }
    fun setVisible(visible: Boolean): Boolean {
        val previous = states.value
        if (previous.visible == visible) return false
        states.value = State(visible, previous.epoch + 1)
        return true
    }
    suspend fun whileVisible(block: suspend (Long) -> Unit) =
        states.collectLatest { if (it.visible) block(it.epoch) }
}

/** An isolated visual stage; no JavaScriptInterface, cookies, external resources or model API calls. */
@Composable
internal fun Live2DCallStage(characterId: String, modelUrl: String, speaking: Boolean,
    callId: String = "",
    listening: Boolean, mouthLevel: Float, modifier: Modifier = Modifier,
    thinking: Boolean = false,
    hasPcmSamples: Boolean = false,
    previewExpression: String? = null, previewMotion: Pair<String, Int>? = null,
    previewRevision: Int = 0,
    previewImmediate: Boolean = false,
    previewHead: Live2DVisualActionBus.Head? = null,
    previewBody: Live2DVisualActionBus.Body? = null,
    previewFace: Live2DVisualActionBus.Face? = null,
    previewBeats: List<Live2DVisualActionBus.Beat> = emptyList(),
    // Render frames in Compose, outside the WebView surface, when Android's
    // GPU compositor displays an empty WebView in spite of positive readback.
    nativeMirrorEnabled: Boolean = false,
    // Optional uncompressed GPU surface: Chromium draws into a private
    // VirtualDisplay/Presentation and SurfaceView consumes its output.
    gpuSurfaceRequested: Boolean = false,
    onGpuSurfaceResult: (Boolean, String) -> Unit = { _, _ -> },
    framingMode: String = "full",
    qualityMode: String = "quality",
    interactionMode: String = "hand",
    interactionForce: Float = .25f,
    calibrationMode: Boolean = false,
    calibrationRegion: String = "cheek-left",
    calibrationRadius: Float = .042f,
    calibrationSizeRevision: Int = 0,
    calibrationResetRevision: Int = 0,
    onWebViewReady: ((WebView) -> Unit)? = null,
    onModelTouch: ((region: String, gesture: String, force: Float, durationMillis: Long) -> Unit)? = null,
    onStatus: (phase: String, detail: String) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val frameVisibility = remember(context, characterId, modelUrl) {
        Live2DFrameVisibility(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    val mirrorRequested = rememberUpdatedState(nativeMirrorEnabled)
    val calibrationPrefs = remember(context) {
        context.getSharedPreferences("lulu_live2d_touch_zones_v1", Context.MODE_PRIVATE)
    }
    val playbackEvent by Live2DSpeechTimeline.events.collectAsState()
    val playbackPosition by Live2DSpeechTimeline.position.collectAsState()
    val qualityReceiver = rememberUpdatedState(qualityMode)
    val statusReceiver = rememberUpdatedState(onStatus)
    val webViewReceiver = rememberUpdatedState(onWebViewReady)
    val touchReceiver = rememberUpdatedState(onModelTouch)
    val currentCallId = rememberUpdatedState(callId)
    val gpuSurfaceReceiver = rememberUpdatedState(onGpuSurfaceResult)
    val latestCalibrationReset = rememberUpdatedState(calibrationResetRevision)
    val latestCalibrationSize = rememberUpdatedState(calibrationSizeRevision)
    val binaryFrames = remember(context, characterId, modelUrl) {
        Channel<Live2DBinaryFrame>(Channel.CONFLATED)
    }
    val binarySupported = remember(context, characterId, modelUrl) {
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
    }
    val rendererReady = remember(context, characterId, modelUrl) { mutableStateOf(false) }
    val restoreRequest = remember(context, characterId, modelUrl) { mutableIntStateOf(0) }
    val stage = remember(context, characterId, modelUrl) {
        createLive2DWebView(
            context, characterId, modelUrl, framingMode, nativeMirrorEnabled,
            stageVisible = { frameVisibility.currentEpoch() != null },
            onFrame = { jpeg, reply ->
                val epoch = frameVisibility.currentEpoch()
                if (epoch == null || !mirrorRequested.value ||
                    binaryFrames.trySend(Live2DBinaryFrame(jpeg, reply, epoch)).isFailure) {
                    runCatching { reply.postMessage("next:900") }
                }
            },
        ) { phase, detail ->
            if (phase == "restore-call-playback") {
                if (currentCallId.value.isNotBlank()) restoreRequest.intValue++
            } else {
                if (phase == "ready") rendererReady.value = true
                else if (phase == "fatal") rendererReady.value = false
                statusReceiver.value(phase, detail)
            }
        }
    }
    var appliedCueRevision by remember(stage, callId) { mutableIntStateOf(0) }
    var handledRestoreRequest by remember(stage, callId) { mutableIntStateOf(0) }
    var syncedCallPlayback by remember(stage, callId) { mutableStateOf(false) }
    val stageAlive = remember(stage) { java.util.concurrent.atomic.AtomicBoolean(true) }
    LaunchedEffect(stage) { webViewReceiver.value?.invoke(stage) }
    // Keep one stable AndroidView parent. VirtualDisplay presentation temporarily
    // reparents the SAME WebView; no second Live2D instance or audio session.
    val stageHost = remember(stage) { FrameLayout(context) }
    DisposableEffect(stage, lifecycle) {
        fun updateVisibility() {
            val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (frameVisibility.setVisible(visible)) runCatching {
                stage.evaluateJavascript(
                    "window.__luluNativeStageVisible=$visible;" +
                        "window.LuluLive2D && window.LuluLive2D.setNativeStageVisible($visible)",
                    null,
                )
            }
        }
        val observer = LifecycleEventObserver { _, _ -> updateVisibility() }
        lifecycle.addObserver(observer)
        updateVisibility()
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(stage) {
        onDispose {
            stageAlive.set(false)
            runCatching { stage.stopLoading() }
            runCatching { stage.loadUrl("about:blank") }
            runCatching { stage.destroy() }
        }
    }
    // AndroidView can be composed before Android has measured or attached this
    // WebView. Start loading only once it enters the actual view hierarchy,
    // then report the real pixel dimensions after onLayout.
    Box(modifier.fillMaxSize()) {
        AndroidView(
            factory = {
                if (stage.parent == null) {
                    stageHost.addView(stage, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                }
                stage.loadUrl("https://appassets.androidplatform.net/assets/live2d/stage.html")
                stageHost
            },
            modifier = Modifier.fillMaxSize(),
            update = { _ -> reportNativeLive2DViewport(stage) },
        )
        // Existing JPEG display stays in front until PixelCopy verifies an
        // actual native GPU frame. Failed trials restore the same WebView.
        DisposableEffect(stage, stageHost, gpuSurfaceRequested, rendererReady.value) {
            val presentation = if (gpuSurfaceRequested && rendererReady.value) {
                Live2DGpuSurfacePresentation(stage, stageHost) { ok, reason ->
                    gpuSurfaceReceiver.value(ok, reason)
                }.also { it.start() }
            } else null
            onDispose { presentation?.stop() }
        }
        if (nativeMirrorEnabled) {
            Live2DNativeFrameOverlay(
                stage, frameVisibility, binaryFrames, binarySupported, rendererReady.value,
                qualityReceiver.value,
            ) { phase, detail ->
                statusReceiver.value(phase, detail)
            }
        }
        // The native ImageView is the actual visible touch surface on HyperOS.
        // Finger DOWN and MOVE immediately actuate a local reflex. Only the
        // final action is batched into the real call timeline.
        if (onModelTouch != null) {
            Box(Modifier.fillMaxSize().pointerInput(
                stage, rendererReady.value, callId, interactionMode, interactionForce, calibrationMode,
                calibrationRegion, calibrationRadius,
            ) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!rendererReady.value || size.width < 20 || size.height < 20)
                        return@awaitEachGesture
                    val beganCallId = currentCallId.value
                    val began = android.os.SystemClock.uptimeMillis()
                    var last = down.position
                    var travel = 0f
                    var lastSent = began
                    var lastSentPosition = down.position
                    var unsentTravel = 0f
                    var lastOutside = false
                    var lastStrokeGesture: String? = null
                    fun send(x: Float, y: Float, kind: String, completed: Boolean = false) {
                        // A real DOWN hit may finish outside the viewport. Only
                        // release is clamped; the renderer validates its cached
                        // contact. An out-of-bounds MOVE is an ordinary miss:
                        // send its invalid coordinate to end this contact, NOT
                        // an OS cancel that would forbid re-entry by this finger.
                        val anchoredRelease = completed && !calibrationMode
                        if (calibrationMode &&
                            (x < 0 || y < 0 || x >= size.width || y >= size.height))
                            return
                        val nx = (if (anchoredRelease)
                            x.coerceIn(0f, (size.width - 1).toFloat()) else x) / size.width
                        val ny = (if (anchoredRelease)
                            y.coerceIn(0f, (size.height - 1).toFloat()) else y) / size.height
                        val elapsed = (android.os.SystemClock.uptimeMillis() - began).coerceAtLeast(0L)
                        val js = if (calibrationMode) {
                            "window.LuluLive2D.calibrateTouch(" +
                                "$nx,$ny,${JSONObject.quote(calibrationRegion)},$calibrationRadius)"
                        } else {
                            val options = JSONObject()
                                .put("phase", if (completed) "complete" else "move")
                                .put("mode", interactionMode)
                                .put("force", interactionForce.toDouble())
                            "window.LuluLive2D.touch(" +
                                "$nx,$ny,${JSONObject.quote(kind)},$options)"
                        }
                        stage.evaluateJavascript(
                            "JSON.stringify(window.LuluLive2D && ($js))",
                        ) { response ->
                            if (!completed) return@evaluateJavascript
                            // A delayed JS result belongs to the original gesture/call.
                            // A new call or a destroyed WebView must not inherit it.
                            if (!Live2DTouchGesture.acceptsCompletion(
                                    beganCallId, currentCallId.value,
                                    rendererReady.value, stageAlive.get()
                                )) return@evaluateJavascript
                            val hit = runCatching {
                                val payload = JSONTokener(response).nextValue() as? String
                                payload?.let(::JSONObject)
                            }.getOrNull() ?: return@evaluateJavascript
                            if (calibrationMode) {
                                if (latestCalibrationReset.value != calibrationResetRevision)
                                    return@evaluateJavascript
                                val zones = hit.optJSONObject("calibration") ?: return@evaluateJavascript
                                calibrationPrefs.edit().putString(modelUrl, zones.toString()).apply()
                            } else {
                                val region = hit.takeIf { it.optBoolean("hit") }
                                    ?.optString("region").orEmpty()
                                val acceptedGesture = hit.optString("gesture")
                                val acceptedForce = hit.optDouble("force",
                                    interactionForce.toDouble()).toFloat()
                                if (Live2DTouchZones.label(region) != null)
                                    touchReceiver.value?.invoke(region, acceptedGesture, acceptedForce,
                                        elapsed)
                            }
                        }
                    }
                    var released = false
                    try {
                        if (!calibrationMode) send(last.x, last.y, "down")
                        while (true) {
                            val pointer = awaitPointerEvent().changes
                                .firstOrNull { it.id == down.id } ?: break
                            val moved = pointer.position - last
                            travel += moved.getDistance()
                            unsentTravel += moved.getDistance()
                            last = pointer.position
                            if (!pointer.pressed) {
                                released = true
                                break
                            }
                            val now = android.os.SystemClock.uptimeMillis()
                            val outside = last.x < 0f || last.y < 0f ||
                                last.x >= size.width || last.y >= size.height
                            // Individual 120Hz MOVE deltas can be below one
                            // pixel even during a real slow caress. Sample the
                            // accumulated path, not the latest tiny fragment.
                            // Crossing the viewport boundary must immediately
                            // release/reacquire contact, independent of cadence.
                            if (!calibrationMode && interactionMode == "hand" &&
                                Live2DTouchGesture.shouldDispatchMove(
                                    unsentTravel, now - lastSent,
                                    viewConfiguration.touchSlop, outside != lastOutside,
                                )) {
                                val sentDelta = last - lastSentPosition
                                if (sentDelta.getDistance() > 1f) {
                                    lastStrokeGesture = if (kotlin.math.abs(sentDelta.x) >=
                                        kotlin.math.abs(sentDelta.y)) {
                                        if (sentDelta.x >= 0) "stroke-right" else "stroke-left"
                                    } else if (sentDelta.y >= 0) "stroke-down" else "stroke-up"
                                }
                                send(last.x, last.y, lastStrokeGesture ?: "hold")
                                lastSent = now
                                lastSentPosition = last
                                unsentTravel = 0f
                            }
                            lastOutside = outside
                        }
                        if (!released) {
                            if (!calibrationMode) send(last.x, last.y, "cancel")
                            return@awaitEachGesture
                        }
                        val dx = last.x - down.position.x
                        val dy = last.y - down.position.y
                        val stroke = travel > viewConfiguration.touchSlop * 3
                        val kind = Live2DTouchGesture.releasedGesture(
                            dx, dy, travel, viewConfiguration.touchSlop,
                            android.os.SystemClock.uptimeMillis() - began, lastStrokeGesture,
                        )
                        val pos = if (calibrationMode || stroke) last else down.position
                        val performed = if (calibrationMode) "calibrate"
                            else Live2DTouchGesture.performed(interactionMode, kind)
                        send(pos.x, pos.y, performed, completed = true)
                    } finally {
                        if (!released && !calibrationMode) stage.evaluateJavascript(
                            "window.LuluLive2D && window.LuluLive2D.touch(0,0,'cancel')", null)
                    }
                }
            })
        }
    }
    // The imported model, rather than the character, owns calibration.
    // Keep positions normalized to its bounds across portrait/full-body views.
    LaunchedEffect(stage, rendererReady.value, modelUrl) {
        if (rendererReady.value) {
            val saved = runCatching {
                JSONObject(calibrationPrefs.getString(modelUrl, "{}") ?: "{}")
            }.getOrDefault(JSONObject())
            stage.evaluateJavascript(
                "window.LuluLive2D && window.LuluLive2D.setTouchCalibration($saved)",
                null,
            )
        }
    }
    LaunchedEffect(stage, rendererReady.value, calibrationMode, calibrationRegion) {
        if (rendererReady.value) stage.evaluateJavascript(
            "window.LuluLive2D && (" +
                "window.LuluLive2D.setCalibrationMode($calibrationMode)," +
                "window.LuluLive2D.setCalibrationSelection(${JSONObject.quote(calibrationRegion)}))",
            null,
        )
    }
    // Resizing updates both the visible ellipse and its saved hit boundary,
    // without requiring another tap to apply the slider value.
    val handledCalibrationSize = remember(stage) {
        androidx.compose.runtime.mutableIntStateOf(calibrationSizeRevision)
    }
    LaunchedEffect(stage, rendererReady.value, calibrationSizeRevision) {
        if (rendererReady.value && calibrationMode &&
            calibrationSizeRevision > handledCalibrationSize.intValue) {
            handledCalibrationSize.intValue = calibrationSizeRevision
            stage.evaluateJavascript(
                "JSON.stringify(window.LuluLive2D && " +
                    "window.LuluLive2D.resizeCalibrationZone(" +
                    "${JSONObject.quote(calibrationRegion)},$calibrationRadius))",
            ) { response ->
                if (latestCalibrationReset.value != calibrationResetRevision ||
                    latestCalibrationSize.value != calibrationSizeRevision)
                    return@evaluateJavascript
                val payload = runCatching {
                    JSONTokener(response).nextValue() as? String
                }.getOrNull()
                val zones = payload?.let { runCatching { JSONObject(it)
                    .optJSONObject("calibration") }.getOrNull() }
                if (zones != null) calibrationPrefs.edit()
                    .putString(modelUrl, zones.toString()).apply()
            }
        }
    }
    // A renderer restart must not replay an old reset and erase subsequent edits.
    val handledCalibrationReset = remember(stage) { androidx.compose.runtime.mutableIntStateOf(calibrationResetRevision) }
    LaunchedEffect(stage, calibrationResetRevision) {
        if (calibrationResetRevision > handledCalibrationReset.intValue) {
            handledCalibrationReset.intValue = calibrationResetRevision
            val saved = runCatching {
                JSONObject(calibrationPrefs.getString(modelUrl, "{}") ?: "{}")
            }.getOrDefault(JSONObject())
            saved.remove(calibrationRegion)
            if (calibrationRegion == "neck") saved.remove("throat")
            calibrationPrefs.edit().putString(modelUrl, saved.toString()).apply()
            stage.evaluateJavascript(
                "window.LuluLive2D && window.LuluLive2D.clearTouchCalibration(" +
                    JSONObject.quote(calibrationRegion) + ")",
                null,
            )
        }
    }
    LaunchedEffect(stage, nativeMirrorEnabled) {
        stage.evaluateJavascript(
            "window.__luluNativeStreamEnabled=$nativeMirrorEnabled;" +
                "window.LuluLive2D && window.LuluLive2D.setNativeStreaming($nativeMirrorEnabled)",
            null,
        )
    }

    LaunchedEffect(stage, framingMode) {
        val mode = framingMode.takeIf { it in setOf("full", "portrait", "head") } ?: "full"
        stage.evaluateJavascript(
            "window.__luluFramingMode=${JSONObject.quote(mode)};" +
                "window.LuluLive2D && window.LuluLive2D.setFramingMode(window.__luluFramingMode)",
            null,
        )
    }
    LaunchedEffect(stage, callId, playbackPosition, rendererReady.value) {
        if (rendererReady.value && playbackPosition.callId == callId &&
            playbackPosition.characterId == characterId && playbackPosition.elapsedMs > 0) {
            stage.evaluateJavascript("window.LuluLive2D && window.LuluLive2D.audioPosition(" +
                "${playbackPosition.visualSequence},${playbackPosition.segmentIndex}," +
                JSONObject.quote(playbackPosition.segmentId) + ",${playbackPosition.elapsedMs})", null)
        }
    }
    LaunchedEffect(stage, callId, playbackEvent.revision, previewRevision, rendererReady.value,
        restoreRequest.intValue) {
        if (!rendererReady.value) return@LaunchedEffect
        val event = Live2DSpeechTimeline.events.value.takeIf {
            callId.isNotBlank() && it.callId == callId && it.characterId == characterId
        }
        val elapsedMs = Live2DSpeechTimeline.position.value.takeIf {
            event != null && event.phase == Live2DSpeechTimeline.Phase.Playing &&
                it.callId == callId && it.characterId == characterId && it.utteranceId == event.utteranceId
        }?.elapsedMs ?: 0L
        val restoring = callId.isNotBlank() && (handledRestoreRequest != restoreRequest.intValue ||
            (!syncedCallPlayback && event != null))
        val cueChanged = appliedCueRevision != previewRevision
        val cue = if (previewRevision > 0 && (cueChanged || restoring) &&
            (!restoring || !previewImmediate)) {
            val cue = JSONObject().put("visualSequence", previewRevision)
            fun angles(yaw: Float?, pitch: Float?, roll: Float?) = JSONObject().also { values ->
                yaw?.let { values.put("yaw", it.toDouble()) }
                pitch?.let { values.put("pitch", it.toDouble()) }
                roll?.let { values.put("roll", it.toDouble()) }
            }
            fun faceValues(face: Live2DVisualActionBus.Face) = JSONObject().also { values ->
                face.values.forEach { (key, value) -> values.put(key, value.toDouble()) }
            }
            previewExpression?.let { cue.put("expression", it) }
            previewMotion?.let { selected ->
                cue.put("motion", JSONObject().put("group", selected.first)
                    .put("index", selected.second))
                // Top-level/manual playback takes the same real Motion3
                // transition metadata as speech beats. Otherwise only
                // the later beats blend and the first clip can snap.
                Live2DAssets.motionMetadata(context, characterId,
                    selected.first, selected.second)?.let { metadata ->
                    metadata.fadeInMs?.let { cue.put("motionFadeInMs", it) }
                    metadata.durationMs?.let { cue.put("motionDurationMs", it) }
                    cue.put("motionParameterIds", JSONArray(metadata.parameterIds))
                }
            }
            previewHead?.let { cue.put("head", angles(it.yaw, it.pitch, it.roll)) }
            previewBody?.let { cue.put("body", angles(it.yaw, it.pitch, it.roll)) }
            previewFace?.let { cue.put("face", faceValues(it)) }
            if (previewBeats.isNotEmpty()) {
                val beats = JSONArray()
                previewBeats.forEach { beat ->
                    val item = JSONObject().put("atMs", beat.atMs)
                        .put("segmentIndex", beat.segmentIndex)
                        .put("transition", beat.transition)
                    beat.segmentId?.let { item.put("segmentId", it) }
                    beat.motionMetadata?.let { metadata ->
                        metadata.fadeInMs?.let { item.put("motionFadeInMs", it) }
                        metadata.durationMs?.let { item.put("motionDurationMs", it) }
                        item.put("motionParameterIds", JSONArray(metadata.parameterIds))
                    }
                    if (beat.followUps.isNotEmpty()) item.put("followUps", JSONArray().also { sequence ->
                        beat.followUps.forEach { extra ->
                            sequence.put(JSONObject()
                                .put("motion", JSONObject().put("group", extra.motion.first)
                                    .put("index", extra.motion.second))
                                .put("transition", extra.transition)
                                .also { cue ->
                                    extra.metadata?.fadeInMs?.let { cue.put("motionFadeInMs", it) }
                                    extra.metadata?.durationMs?.let { cue.put("motionDurationMs", it) }
                                    extra.metadata?.let { cue.put("motionParameterIds", JSONArray(it.parameterIds)) }
                                })
                        }
                    })
                    beat.durationMs?.let { item.put("durationMs", it) }
                    beat.expression?.let { item.put("expression", it) }
                    beat.motion?.let { item.put("motion", JSONObject()
                        .put("group", it.first).put("index", it.second)) }
                    beat.head?.let { item.put("head", angles(it.yaw, it.pitch, it.roll)) }
                    beat.body?.let { item.put("body", angles(it.yaw, it.pitch, it.roll)) }
                    beat.face?.let { item.put("face", faceValues(it)) }
                    beats.put(item)
                }
                cue.put("beats", beats)
            }
            cue
        } else null
        // Register the score and the real audio position in the same JS task.
        // A hidden or re-created WebView can no longer lose one half of the pair.
        val phase = event?.phase?.name?.lowercase(java.util.Locale.ROOT) ?: "idle"
        val playback = JSONObject.quote(phase) + ",${event?.segmentIndex ?: 0}," +
            "${event?.visualSequence ?: 0}," + JSONObject.quote(event?.segmentId.orEmpty()) +
            ",$elapsedMs"
        val script = buildString {
            append("if (window.LuluLive2D) {")
            if (restoring) {
                append("window.LuluLive2D.restoreCallPlayback($cue,$playback);")
                append("if (window.__luluStageState) window.LuluLive2D.update(window.__luluStageState);")
            } else {
                if (cue != null) append("window.LuluLive2D.perform($cue,$previewImmediate);")
                if (event != null) append("window.LuluLive2D.onPlaybackEvent($playback);")
            }
            append("}")
        }
        stage.evaluateJavascript(script, null)
        appliedCueRevision = previewRevision
        handledRestoreRequest = restoreRequest.intValue
        syncedCallPlayback = callId.isNotBlank()
    }
    // Do not saturate WebView's main thread with high-frequency audio
    // amplitude callbacks while it is rendering and encoding video frames.
    val mouthStep = if (speaking && hasPcmSamples) (mouthLevel.coerceIn(0f, 1f) * 20f).toInt() else 0
    LaunchedEffect(stage, speaking, listening, thinking, mouthStep, hasPcmSamples) {
        val payload = JSONObject().put("speaking", speaking).put("listening", listening)
            .put("thinking", thinking).put("mouth", mouthStep / 20.0).put("hasPcmSamples", hasPcmSamples)
        stage.evaluateJavascript(
            "window.__luluStageState = ${payload}; window.LuluLive2D && window.LuluLive2D.update(window.__luluStageState)",
            null,
        )
    }
}

/**
 * Bypasses the WebView's compositor altogether. Android receives compressed
 * frames from the *local* Pixi drawing buffer over evaluateJavascript and
 * draws them as a native Compose image on top of the WebView. This is a
 * compatibility path: adaptive 520-940px at roughly 8-12fps, never sent over the network.
 */
@Composable
private fun Live2DNativeFrameOverlay(
    webView: WebView,
    frameVisibility: Live2DFrameVisibility,
    binaryFrames: Channel<Live2DBinaryFrame>,
    binarySupported: Boolean,
    rendererReady: Boolean,
    qualityMode: String,
    onStatus: (String, String) -> Unit,
) {
    // The old Compose Image(bitmap = picture) performed snapshot writes and
    // recomposition for *every* decoded video frame. Keep the existing visible
    // Android overlay but update its pixels directly, avoiding video-rate
    // Compose tree recomposition and associated GPU upload scheduling jitter.
    val nativeImage = remember(webView) {
        ImageView(webView.context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setBackgroundColor(AndroidColor.rgb(233, 237, 244))
            contentDescription = "Live2D Android 原生帧显示"
        }
    }
    var receivedFirstFrame by remember(webView) { mutableStateOf(false) }
    DisposableEffect(nativeImage, binaryFrames) {
        onDispose {
            nativeImage.setImageDrawable(null)
            // A queued frame has not been claimed by the decode loop.
            binaryFrames.tryReceive().getOrNull()?.let { frame ->
                runCatching { frame.reply.postMessage("next:900") }
            }
        }
    }
    // Frame timestamps must not invalidate Compose's whole stage every
    // frame: only native ImageView pixels change on the rendering fast path.
    val gotBinaryFrame = remember(webView) {
        java.util.concurrent.atomic.AtomicBoolean(false)
    }
    val lastBinaryFrameAt = remember(webView) {
        java.util.concurrent.atomic.AtomicLong(0L)
    }
    var legacyFallback by remember(webView) { mutableStateOf(!binarySupported) }
    val receiver = rememberUpdatedState(onStatus)
    val currentQuality = rememberUpdatedState(qualityMode)

    // Fast path: a message is one JPEG byte[]; there is no Base64, JSON
    // round-trip, continuous evaluateJavascript polling or extra TTS request.
    // ACK only after off-main-thread BitmapFactory decoding has completed.
    LaunchedEffect(webView, binarySupported, frameVisibility) {
        if (!binarySupported) return@LaunchedEffect
        var firstFrame = true
        // Shorter feedback window lowers the resolution sooner on a phone
        // whose WebGL readback + JPEG path cannot sustain smooth motion.
        var stats = Live2DFrameStats(reportIntervalMs = 2_000L)
        var statsEpoch: Long? = null
        var lastQuality = currentQuality.value
        var resolution = if (lastQuality == "smooth") 980 else 1320
        for (frame in binaryFrames) {
            if (frameVisibility.currentEpoch() != frame.foregroundEpoch) {
                // Drain without decoding. The JavaScript sender may be
                // waiting for this exact frame's ACK when it becomes visible.
                runCatching { frame.reply.postMessage("next:$resolution") }
                continue
            }
            try {
                if (statsEpoch != frame.foregroundEpoch) {
                    statsEpoch = frame.foregroundEpoch
                    stats = Live2DFrameStats(reportIntervalMs = 2_000L)
                }
                if (currentQuality.value != lastQuality) {
                    lastQuality = currentQuality.value
                    resolution = if (lastQuality == "smooth") 980 else 1320
                }
                val decodeStart = android.os.SystemClock.elapsedRealtime()
                val decoded = withContext(Dispatchers.Default) {
                    runCatching {
                        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)
                    }.getOrNull()
                }
                if (decoded != null && frameVisibility.currentEpoch() != frame.foregroundEpoch) {
                    decoded.recycle()
                } else if (decoded != null) {
                    nativeImage.setImageBitmap(decoded)
                    if (!receivedFirstFrame) receivedFirstFrame = true
                    gotBinaryFrame.set(true)
                    lastBinaryFrameAt.set(android.os.SystemClock.elapsedRealtime())
                    if (firstFrame) {
                        firstFrame = false
                        receiver.value("diagnostic",
                            "原生 Compose 画面桥接已取得首帧：${decoded.width}×${decoded.height} · 二进制通道")
                    }
                    stats.frame(
                        lastBinaryFrameAt.get(), frame.jpeg.size,
                        lastBinaryFrameAt.get() - decodeStart,
                        decoded.width, decoded.height, "高速",
                    )?.let { sample ->
                        // p95 gaps expose visible stutter that mean FPS hides.
                        // Lower the transport size gradually, preserve face
                        // sharpness whenever the actual delivered cadence allows.
                        // The old 650px smooth floor blurred the face, while
                        // 1950px bursts could overwhelm the JPEG readback path.
                        // Prefer bounded changes and use actual received FPS/jitter.
                        val floor = if (lastQuality == "smooth") 800 else 1000
                        val ceiling = if (lastQuality == "smooth") 1350 else 1600
                        resolution = when {
                            sample.fps < 13f || sample.p95GapMs > 115L ->
                                (resolution - 130).coerceAtLeast(floor)
                            sample.fps < 19f || sample.p95GapMs > 75L ->
                                (resolution - 75).coerceAtLeast(floor)
                            sample.fps > 26f && sample.p95GapMs < 48L ->
                                (resolution + 90).coerceAtMost(ceiling)
                            sample.fps > 23f && sample.p95GapMs < 60L ->
                                (resolution + 65).coerceAtMost(ceiling)
                            else -> resolution
                        }
                        receiver.value("performance", sample.label())
                    }
                }
            } finally {
                // Always release an already-claimed frame's lease, even if
                // replacing the overlay cancelled the decoder coroutine.
                runCatching { frame.reply.postMessage("next:$resolution") }
            }
        }
    }

    // Some WebView implementations lack binary ArrayBuffer support or break
    // its IPC. Preserve the exactly-proven Base64 route when no real native
    // frames arrive, or if a previously working binary feed stalls.
    LaunchedEffect(webView, binarySupported, rendererReady, frameVisibility) {
        if (!binarySupported || !rendererReady) {
            if (!binarySupported) legacyFallback = true
            return@LaunchedEffect
        }
        frameVisibility.whileVisible { epoch ->
            if (legacyFallback) return@whileVisible
            val visibleSince = android.os.SystemClock.elapsedRealtime()
            delay(3_500)
            while (isActive && !legacyFallback && frameVisibility.currentEpoch() == epoch) {
                val lastFrame = lastBinaryFrameAt.get()
                val silence = android.os.SystemClock.elapsedRealtime() - maxOf(lastFrame, visibleSince)
                if ((!gotBinaryFrame.get()) || (lastFrame != 0L && silence > 4_000)) {
                    webView.evaluateJavascript(
                        "window.LuluLive2D && window.LuluLive2D.setNativeStreaming(false)",
                        null,
                    )
                    receiver.value("diagnostic",
                        "二进制画面桥接未持续送达，回退至已验证的 JPEG 兼容通道")
                    legacyFallback = true
                    break
                }
                delay(1_500)
            }
        }
    }

    LaunchedEffect(webView, legacyFallback, frameVisibility) {
        if (!legacyFallback) return@LaunchedEffect
        var reportedFirstFrame = false
        frameVisibility.whileVisible { epoch ->
            var consecutiveErrors = 0
            var slowFrames = 0
            var fastFrames = 0
            var maxEdge = if (currentQuality.value == "smooth") 1150 else 1350
            var lastQuality = currentQuality.value
            val stats = Live2DFrameStats()
            while (isActive && frameVisibility.currentEpoch() == epoch) {
                if (currentQuality.value != lastQuality) {
                    lastQuality = currentQuality.value
                    maxEdge = if (lastQuality == "smooth") 1150 else 1350
                }
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val rawResult = try {
                    withTimeoutOrNull(1_000L) {
                        suspendCancellableCoroutine<String?> { continuation ->
                            webView.evaluateJavascript(
                                "window.LuluLive2D && window.LuluLive2D.captureNativeFrame" +
                                    " ? window.LuluLive2D.captureNativeFrame($maxEdge) : null",
                            ) { result ->
                                if (continuation.isActive) continuation.resume(result)
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (frameVisibility.currentEpoch() != epoch) break
                val decodeStart = android.os.SystemClock.elapsedRealtime()
                val decoded = withContext(Dispatchers.Default) {
                    runCatching {
                        val encoded = rawResult?.let {
                            org.json.JSONTokener(it).nextValue() as? String
                        }
                        if (encoded == null || !encoded.startsWith("data:image/jpeg;base64,") ||
                            encoded.length > 3_500_000) null
                        else {
                            val bytes = Base64.decode(encoded.substringAfter(','), Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }
                    }.getOrNull()
                }
                if (frameVisibility.currentEpoch() != epoch) {
                    decoded?.recycle()
                    break
                }
                if (decoded != null) {
                    nativeImage.setImageBitmap(decoded)
                    if (!receivedFirstFrame) receivedFirstFrame = true
                    consecutiveErrors = 0
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    stats.frame(
                        nowMs, rawResult?.length?.div(2) ?: 0,
                        nowMs - decodeStart,
                        decoded.width, decoded.height, "兼容",
                    )?.let { receiver.value("performance", it.label()) }
                    if (!reportedFirstFrame) {
                        reportedFirstFrame = true
                        receiver.value("diagnostic",
                            "原生 Compose 画面桥接已取得首帧：${decoded.width}×${decoded.height} · 兼容通道")
                    }
                } else {
                    consecutiveErrors++
                    if (consecutiveErrors == 3) {
                        receiver.value("diagnostic", "兼容画面连续未送达，保留最后有效帧并继续恢复")
                    }
                }
                val costMs = android.os.SystemClock.elapsedRealtime() - startedAt
                if (decoded != null) {
                    if (costMs > 115) {
                        slowFrames++
                        fastFrames = 0
                    } else if (costMs < 28) {
                        fastFrames++
                        slowFrames = 0
                    } else {
                        fastFrames = 0
                        slowFrames = 0
                    }
                    if (slowFrames >= 3) {
                        maxEdge = (maxEdge - 130).coerceAtLeast(
                            if (lastQuality == "smooth") 700 else 850)
                        slowFrames = 0
                    } else if (fastFrames >= 18) {
                        maxEdge = (maxEdge + 100).coerceAtMost(
                            if (lastQuality == "smooth") 1450 else 1600)
                        fastFrames = 0
                    }
                }
                // Capture and decode already serialize frames; remove the
                // additional idle wait after slow frames in the fallback route.
                delay((33L - costMs).coerceAtLeast(4L))
            }
        }
    }

    AndroidView(
        factory = { nativeImage },
        modifier = Modifier.fillMaxSize(),
    )
    if (!receivedFirstFrame) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xFFE9EDF4)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "Android 原生画面通道已启动\n正在读取 Live2D 图像帧…",
                color = Color(0xFF27384B),
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

// Frequent Compose audio-level updates must not re-run canvas layout JS.
// Keep only weak references so disposed video WebViews are not retained.
private val reportedLive2DSizes = java.util.WeakHashMap<WebView, Pair<Int, Int>>()

private fun reportNativeLive2DViewport(view: WebView) {
    if (view.width < 20 || view.height < 20) return
    val size = view.width to view.height
    if (reportedLive2DSizes[view] == size) return
    reportedLive2DSizes[view] = size
    runCatching {
        view.evaluateJavascript(
            "window.__luluNativeViewport={width:${size.first},height:${size.second}};" +
                "if(window.LuluLive2D)window.LuluLive2D.setViewport(${size.first},${size.second})",
            null)
    }
}

private fun createLive2DWebView(context: Context, characterId: String, modelUrl: String,
    initialFramingMode: String,
    initialNativeMirrorEnabled: Boolean,
    stageVisible: () -> Boolean,
    onFrame: (ByteArray, JavaScriptReplyProxy) -> Unit,
    onStatus: (String, String) -> Unit): WebView {
    val loader = WebViewAssetLoader.Builder()
        .setDomain("appassets.androidplatform.net")
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
        .addPathHandler("/private/", WebViewAssetLoader.InternalStoragePathHandler(context, Live2DAssets.base(context)))
        .build()
    return WebView(context).apply {
        // A fully opaque video window prevents chat content bleeding through a
        // transparent hardware WebView surface when Android redraws its layer.
        setBackgroundColor(AndroidColor.rgb(233, 237, 244))
        // Strictly same-origin and main-frame only. Unlike JavaScriptInterface,
        // AndroidX WebMessage supports binary ArrayBuffer without Base64.
        // Must register BEFORE loading the HTML page.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
            runCatching {
                WebViewCompat.addWebMessageListener(
                    this, "LuluNativeFrames", setOf("https://appassets.androidplatform.net"),
                ) { _, message, sourceOrigin, isMainFrame, reply ->
                    if (isMainFrame && sourceOrigin.scheme == "https" &&
                        sourceOrigin.host == "appassets.androidplatform.net" &&
                        message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                        val jpeg = message.arrayBuffer
                        if (jpeg.size in 256..3_500_000 &&
                            (jpeg[0].toInt() and 0xff) == 0xff &&
                            (jpeg[1].toInt() and 0xff) == 0xd8) {
                            onFrame(jpeg, reply)
                        } else {
                            runCatching { reply.postMessage("next:900") }
                        }
                    }
                }
                onStatus("diagnostic", "Android WebMessage 二进制图像桥接已注册")
            }.onFailure {
                onStatus("diagnostic", "二进制图像桥接不可用，将自动使用兼容通道")
            }
        }
        addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = right - left
            val height = bottom - top
            if (width >= 20 && height >= 20 &&
                (width != oldRight - oldLeft || height != oldBottom - oldTop)) {
                // Dispatch only after WebView has actually committed its layout.
                view.post {
                    reportNativeLive2DViewport(view as WebView)
                    onStatus("step", "Android WebView 布局：${width}×${height}")
                }
            }
        }
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadsImagesAutomatically = true
            // Requests with the virtual HTTPS origin must reach WebViewAssetLoader.
            // All non-local requests are denied in shouldInterceptRequest below.
            blockNetworkLoads = false
            setSupportMultipleWindows(false)
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                val source = message?.message().orEmpty()
                val marker = "__LULU_LIVE2D__"
                if (source.startsWith(marker)) {
                    runCatching {
                        val event = JSONObject(source.substring(marker.length))
                        val phase = event.optString("type", "loading")
                        onStatus(phase,
                            event.optString("detail").take(if (phase == "parameters") 850 else 220))
                    }
                    return true
                }
                if (message?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    // Keep the actual JS error category, but not the full local
                    // resource URL or model data.
                    onStatus("error", "Live2D JS: " +
                        source.lineSequence().firstOrNull().orEmpty().take(170))
                    return true
                }
                return super.onConsoleMessage(message)
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Very large atlas textures can kill Android's WebView GPU process.
                // Contain the crash and let Compose retain the static preview/call.
                onStatus("fatal", if (detail?.didCrash() == true)
                    "Live2D 图形进程崩溃，可能与8192贴图或手机显存有关；已退回静态画面"
                    else "Live2D 图形进程被系统回收；已退回静态画面")
                return true
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                val uri = request.url
                return uri.scheme != "https" || uri.host != "appassets.androidplatform.net"
            }
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse {
                val uri = request.url
                if (uri.scheme == "https" && uri.host == "appassets.androidplatform.net") {
                    // Chromium may request its own favicon independently of the
                    // stage/model. This is not a missing texture or Cubism Core.
                    if (uri.path == "/favicon.ico") {
                        return WebResourceResponse("image/x-icon", null,
                            ByteArrayInputStream(ByteArray(0)))
                    }
                    // AIRI discovers model expressions missing from FileReferences. Expose
                    // the amended manifest at exactly the current model URL, never on disk.
                    if (android.net.Uri.decode(uri.toString()) ==
                        android.net.Uri.decode(modelUrl)) {
                        Live2DAssets.rendererManifest(context, characterId)?.let { json ->
                            return WebResourceResponse("application/json", "utf-8",
                                ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
                        }
                    }
                    val served = loader.shouldInterceptRequest(uri)
                    if (served == null) {
                        view?.post {
                            onStatus("resource", "未找到本地资源：" +
                                uri.lastPathSegment.orEmpty().take(80))
                        }
                        return WebResourceResponse("text/plain", "utf-8", 404,
                            "Not Found", emptyMap(),
                            ByteArrayInputStream(ByteArray(0)))
                    }
                    return served
                }
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            override fun onReceivedHttpError(view: WebView?,
                request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.url.host == "appassets.androidplatform.net" &&
                    errorResponse.statusCode >= 400) {
                    onStatus("resource", "HTTP ${errorResponse.statusCode}：" +
                        request.url.lastPathSegment.orEmpty().take(80))
                }
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?,
                error: android.webkit.WebResourceError?) {
                if (request?.url?.host == "appassets.androidplatform.net" && request.isForMainFrame) {
                    onStatus("error", "无法加载 Live2D 本地舞台")
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                if (url == "https://appassets.androidplatform.net/assets/live2d/stage.html") {
                    onStatus("step", "Live2D 页面 HTML 加载完成；WebView " +
                        "${view?.width ?: 0}×${view?.height ?: 0}；引擎 " +
                        (WebView.getCurrentWebViewPackage()?.versionName ?: "未知"))
                    view?.let { current ->
                        val visible = stageVisible()
                        val width = current.width
                        val height = current.height
                        current.evaluateJavascript(
                            "window.__luluStageModelUrl = ${JSONObject.quote(modelUrl)};" +
                                "window.__luluFramingMode=${JSONObject.quote(initialFramingMode)};" +
                                "window.__luluNativeStreamEnabled=$initialNativeMirrorEnabled;" +
                                "window.__luluNativeViewport={width:$width,height:$height};" +
                                "window.__luluNativeStageVisible=$visible;" +
                                "if(window.LuluLive2D){" +
                                "window.LuluLive2D.setNativeStageVisible($visible);" +
                                "window.LuluLive2D.setViewport($width,$height);" +
                                "window.LuluLive2D.setFramingMode(window.__luluFramingMode);" +
                                "window.LuluLive2D.setNativeStreaming(window.__luluNativeStreamEnabled);" +
                                "window.LuluLive2D.load(window.__luluStageModelUrl)}", null)
                    }
                }
            }
        }
    }
}
