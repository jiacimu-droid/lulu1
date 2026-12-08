package com.jiacimu.lulu

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.study.PomodoroCompanionPreferences
import com.jiacimu.lulu.study.PomodoroCompanionSessions
import com.jiacimu.lulu.study.PomodoroMicroRestChime
import com.jiacimu.lulu.study.PomodoroTimerMode
import com.jiacimu.lulu.study.formatPomodoroClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

internal const val COMPANION_MINI_WINDOW_DP = 120

internal fun shouldShowSystemFocus(timer: PomodoroCompanionPreferences): Boolean =
    timer.activeSessionId.isNotBlank() && !timer.completionHandled

/** Window presentation only: never starts another call, focus session or model request. */
internal object CompanionSystemMiniWindows {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableBackground = MutableStateFlow(false)
    val background = mutableBackground.asStateFlow()
    private var observation: Job? = null
    private var callWindow: MiniWindow? = null
    private var focusWindow: MiniWindow? = null

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(context)

    fun present(context: Context) {
        if (!hasPermission(context)) return
        val app = context.applicationContext
        dismiss()
        mutableBackground.value = true
        if (shouldShowFloatingCall(LuluVoiceCallSession.state.value.phase, false,
                LuluVoiceCallSession.state.value.characterId)) {
            LuluCallWindowController.minimize()
        }
        observation = scope.launch {
            // The full-screen and in-app stages are disposed before attaching the system stage.
            delay(100)
            launch {
                PomodoroCompanionSessions.store.state
                    .map { it.countdownRunning to it.countUpRunning }
                    .distinctUntilChanged().collectLatest { (countdown, countUp) ->
                        if (countdown) {
                            while (PomodoroCompanionSessions.store.state.value.countdownRunning) {
                                delay(500)
                                if (PomodoroCompanionSessions.syncCountdownClock()) break
                                PomodoroCompanionSessions.syncMicroRestClockEvent()?.let { cue ->
                                    PomodoroMicroRestChime.play(app, cue)
                                }
                            }
                        } else if (countUp) {
                            while (PomodoroCompanionSessions.store.state.value.countUpRunning) {
                                delay(1_000)
                                PomodoroCompanionSessions.syncCountUpClock()
                            }
                        }
                    }
            }
            combine(LuluVoiceCallSession.state, PomodoroCompanionSessions.store.state) { call, focus ->
                shouldShowFloatingCall(call.phase, false, call.characterId) to
                    shouldShowSystemFocus(focus)
            }.distinctUntilChanged().collect { (call, focus) ->
                if (!hasPermission(app)) {
                    dismiss()
                    return@collect
                }
                if (call && callWindow == null) {
                    callWindow = MiniWindow.open(app, 144) {
                        val state by LuluVoiceCallSession.state.collectAsState()
                        val video by LuluCallWindowController.videoRequested.collectAsState()
                        if (shouldShowFloatingCall(state.phase, false, state.characterId)) {
                            CompanionCallMiniCard(state, video) {
                                LuluCallWindowController.show()
                                reopen(app)
                            }
                        }
                    }
                } else if (!call) {
                    callWindow?.close()
                    callWindow = null
                }
                if (focus && focusWindow == null) {
                    focusWindow = MiniWindow.open(app, 16) {
                        val timer by PomodoroCompanionSessions.store.state.collectAsState()
                        if (shouldShowSystemFocus(timer)) {
                            SystemFocusMiniCard(timer) { reopen(app, focus = true) }
                        }
                    }
                } else if (!focus) {
                    focusWindow?.close()
                    focusWindow = null
                }
            }
        }
    }

    fun dismiss() {
        observation?.cancel()
        observation = null
        callWindow?.close()
        callWindow = null
        focusWindow?.close()
        focusWindow = null
        mutableBackground.value = false
    }

    private fun reopen(context: Context, focus: Boolean = false) {
        val intent = Intent(context, MigrationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (focus) intent.putExtra("open_route", "SelfPreface")
        runCatching { context.startActivity(intent) }
            .onFailure { android.util.Log.w("CompanionMiniWindow", "Unable to reopen", it) }
    }

    private class WindowOwner : SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        override val viewModelStore = ViewModelStore()

        init {
            saved.performAttach()
            saved.performRestore(null)
            registry.currentState = Lifecycle.State.CREATED
        }

        fun start() { registry.currentState = Lifecycle.State.RESUMED }
        fun close() {
            registry.currentState = Lifecycle.State.DESTROYED
            viewModelStore.clear()
        }
    }

    private class MiniWindow(
        private val wm: WindowManager,
        private val view: ComposeView,
        private val owner: WindowOwner,
    ) {
        fun close() {
            runCatching { wm.removeViewImmediate(view) }
            view.disposeComposition()
            owner.close()
        }

        companion object {
            fun open(context: Context, topDp: Int, content: @Composable () -> Unit): MiniWindow? {
                val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                        ?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return null
                    context.createDisplayContext(display)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                } else context
                val wm = windowContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = windowContext.resources.displayMetrics.density
                val metrics = context.resources.displayMetrics
                val size = (COMPANION_MINI_WINDOW_DP * density).roundToInt()
                    .coerceAtMost(minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1))
                val params = WindowManager.LayoutParams(
                    size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = (metrics.widthPixels - size - (8 * density).roundToInt()).coerceAtLeast(0)
                    y = (topDp * density).roundToInt()
                        .coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
                }
                val owner = WindowOwner()
                val view = ComposeView(windowContext)
                view.setViewTreeLifecycleOwner(owner)
                view.setViewTreeSavedStateRegistryOwner(owner)
                view.setViewTreeViewModelStoreOwner(owner)
                view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                view.setContent {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize().pointerInput(Unit) {
                            detectDragGestures(
                                onDragEnd = {
                                    val width = context.resources.displayMetrics.widthPixels
                                    val maxX = (width - size).coerceAtLeast(0)
                                    params.x = if (params.x < maxX / 2) 0 else maxX
                                    runCatching { wm.updateViewLayout(view, params) }
                                },
                                onDrag = { change, delta ->
                                    change.consume()
                                    val screen = context.resources.displayMetrics
                                    params.x = (params.x + delta.x.roundToInt())
                                        .coerceIn(0, (screen.widthPixels - size).coerceAtLeast(0))
                                    params.y = (params.y + delta.y.roundToInt())
                                        .coerceIn(0, (screen.heightPixels - size).coerceAtLeast(0))
                                    runCatching { wm.updateViewLayout(view, params) }
                                },
                            )
                        }) { content() }
                    }
                }
                return try {
                    wm.addView(view, params)
                    owner.start()
                    MiniWindow(wm, view, owner)
                } catch (error: Exception) {
                    runCatching { wm.removeViewImmediate(view) }
                    view.disposeComposition()
                    owner.close()
                    android.util.Log.w("CompanionMiniWindow", "System overlay unavailable", error)
                    null
                }
            }
        }
    }
}

/** Identical square call chrome in voice/video. Video is the existing call's live stage, not a screenshot. */
@Composable
internal fun CompanionCallMiniCard(call: LuluVoiceCallState, video: Boolean, onOpen: () -> Unit) {
    val character = remember(call.characterId) { MigratedDomainStores.characters.get(call.characterId) }
    val title = call.characterName.ifBlank { character.displayName }
    val context = androidx.compose.ui.platform.LocalContext.current
    val modelRevision by Live2DAssets.revisions.collectAsState()
    val model = remember(context, call.characterId, modelRevision, video) {
        if (video) Live2DAssets.modelUrl(context, call.characterId) else null
    }
    val coreReady = remember(context, modelRevision, video) { video && Live2DAssets.hasCore(context) }
    val speech by Live2DSpeechTimeline.events.collectAsState()
    val avatar by AvatarController.states.collectAsState()
    val cues by Live2DVisualActionBus.cues.collectAsState()
    val cue = cues[call.characterId]?.takeIf { it.callId == call.callExperienceId }
    val presentation = avatar[call.characterId]
    var ready by remember(model, call.callExperienceId) { mutableStateOf(false) }
    var failed by remember(model, call.callExperienceId) { mutableStateOf(false) }
    val shape = RoundedCornerShape(19.dp)
    Surface(Modifier.fillMaxSize(), shape = shape, color = Color(0xFFF9FFFFFF),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE4E7ED))) {
        Column(Modifier.fillMaxSize().padding(5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center) {
                if (video && model != null && coreReady && !failed) {
                    Live2DCallStage(
                        characterId = call.characterId, modelUrl = model, callId = call.callExperienceId,
                        speaking = call.connected && speech.callId == call.callExperienceId &&
                            speech.characterId == call.characterId && speech.phase == Live2DSpeechTimeline.Phase.Playing,
                        listening = call.connected && call.listening,
                        thinking = call.connected && call.thinking,
                        mouthLevel = presentation?.mouthOpen ?: 0f,
                        hasPcmSamples = presentation?.hasPcmSamples == true,
                        previewExpression = cue?.expression, previewMotion = cue?.motion,
                        previewHead = cue?.head, previewBody = cue?.body, previewFace = cue?.face,
                        previewBeats = cue?.beats.orEmpty(), previewRevision = cue?.sequence?.toInt() ?: 0,
                        previewImmediate = cue?.immediate ?: true,
                        nativeMirrorEnabled = true, framingMode = "portrait", qualityMode = "smooth",
                        onStatus = { phase, detail ->
                            if (phase == "diagnostic" && detail.startsWith("原生 Compose 画面桥接已取得首帧")) {
                                ready = true
                                Live2DVisualActionBus.stageReady(call.characterId, call.callExperienceId)
                            } else if (phase == "fatal" || phase == "error") {
                                ready = false
                                failed = true
                                Live2DVisualActionBus.stageDetached(call.characterId, call.callExperienceId)
                            } else if (phase == "motion-started" || phase == "motion-failed") {
                                Live2DVisualActionBus.recordMotionOutcome(call.characterId, call.callExperienceId, phase, detail)
                            }
                        },
                    )
                }
                if (!video || !ready || failed || model == null || !coreReady) {
                    Box(Modifier.fillMaxSize().background(Color(0xFFF1F2F5)),
                        contentAlignment = Alignment.Center) {
                        LuluProfileAvatar(character.avatarUri, title.take(1), 76)
                    }
                }
                if (video && (!ready || failed || model == null || !coreReady)) {
                    Text(if (failed || model == null || !coreReady) "视频未显示" else "视频加载中",
                        Modifier.align(Alignment.BottomCenter).background(Color(0xCCFFFFFF)),
                        fontSize = 10.sp, color = Color(0xFF525F72))
                }
                Box(Modifier.matchParentSize().clickable(onClickLabel = "返回通话", onClick = onOpen))
            }
            Spacer(Modifier.height(4.dp))
            Text(if (call.phase == CallPhase.Dialing) "呼叫中"
                else "%02d:%02d".format(call.elapsedSeconds / 60, call.elapsedSeconds % 60),
                Modifier.clickable(onClick = onOpen), color = Color(0xFF525F72), fontSize = 12.sp)
        }
    }
    if (video) DisposableEffect(call.characterId, call.callExperienceId) {
        onDispose {
            val current = LuluVoiceCallSession.state.value
            if (current.connected && current.callExperienceId == call.callExperienceId &&
                LuluCallWindowController.videoRequested.value) {
                Live2DVisualActionBus.stageDetached(call.characterId, call.callExperienceId)
            } else {
                Live2DVisualActionBus.stageClosed(call.characterId, call.callExperienceId)
            }
        }
    }
}

@Composable
private fun SystemFocusMiniCard(timer: PomodoroCompanionPreferences, onOpen: () -> Unit) {
    val countUp = timer.timerMode == PomodoroTimerMode.CountUp
    val running = if (countUp) timer.countUpRunning else timer.countdownRunning
    val seconds = if (countUp) timer.countUpElapsedSeconds else timer.countdownRemainingSeconds
    Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(19.dp),
        color = Color(0xFFF1F5EF), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFD5DFD3))) {
        Column(Modifier.fillMaxSize().padding(5.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(if (!running) "已暂停" else if (timer.microRestRemainingSeconds > 0) "微休息" else "专注中",
                Modifier.clickable(onClick = onOpen), fontSize = 11.sp, color = Color(0xFF586D5E))
            Text(formatPomodoroClock(seconds), Modifier.clickable(onClickLabel = "返回专注计时", onClick = onOpen),
                fontSize = if (seconds >= 3600) 17.sp else 24.sp, color = Color(0xFF34483A))
            Row(horizontalArrangement = Arrangement.Center) {
                TextButton(onClick = {
                    if (countUp) PomodoroCompanionSessions.toggleCountUp()
                    else PomodoroCompanionSessions.toggleCountdown()
                }, modifier = Modifier.size(44.dp), contentPadding = PaddingValues(0.dp)) {
                    Text(if (running) "Ⅱ" else "▶", color = Color(0xFF586D5E))
                }
                TextButton(onClick = { PomodoroCompanionSessions.finishActiveSession() },
                    modifier = Modifier.size(44.dp), contentPadding = PaddingValues(0.dp)) {
                    Text("结束", fontSize = 12.sp, color = Color(0xFFA25E65))
                }
            }
        }
    }
}
