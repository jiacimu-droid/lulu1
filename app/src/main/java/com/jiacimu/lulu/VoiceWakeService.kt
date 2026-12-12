package com.jiacimu.lulu

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

/** User-started microphone FGS. Pre-wake speech is processed on-device and never persisted/uploaded. */
class VoiceWakeService : Service() {
    companion object {
        internal const val START = "lulu.voicewake.START"
        internal const val STOP = "lulu.voicewake.STOP"
        internal const val WAKE_NOTIFICATION = 47182
        private const val LISTEN_NOTIFICATION = 47181
        private const val CHANNEL = "lulu_voice_wake"
        private val mutableStatus = MutableStateFlow("未开启")
        internal val status = mutableStatus.asStateFlow()
        private val mutableRunning = MutableStateFlow(false)
        internal val running = mutableRunning.asStateFlow()
        private val mutableLevel = MutableStateFlow(0f)
        internal val level = mutableLevel.asStateFlow()
        private val mutableCheck = MutableStateFlow("尚未收到语音")
        internal val check = mutableCheck.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val input = CallAudioInput(scope)
    private var inference: Job? = null
    private var pendingPcm: ByteArray? = null
    private var target = ""
    private var roleName = ""
    @Volatile private var stopping = false
    @Volatile private var armed = false
    @Volatile private var waiting = false
    private var overlay: Button? = null
    private var tone: ToneGenerator? = null
    private var callWatch: Job? = null
    private var grantWatch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) {
            stopping = true
            VoiceWakeHandoff.clear(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (mutableRunning.value) return START_NOT_STICKY
        val candidates = VoiceWakeConfig.targets(this)
        val model = LocalWhisperModels.selectedForWake(this)
        val error = when {
            candidates.isEmpty() -> "未授权角色语音唤醒"
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> "没有麦克风权限"
            LocalWhisperModels.installedFile(this, model) == null -> "先下载所选本地 Whisper 模型"
            VoiceWakePolicy.isCallBusy(LuluVoiceCallSession.state.value.phase) -> "先结束当前通话"
            else -> LocalWhisperTranscriber.runtimeError()
        }
        if (error != null) {
            mutableStatus.value = error
            stopSelf()
            return START_NOT_STICKY
        }
        roleName = "角色语音唤醒"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "角色语音唤醒", NotificationManager.IMPORTANCE_HIGH))
        // Require a visible stop control, not a hidden recording service.
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            mutableStatus.value = "请先允许语音唤醒通知"
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(LISTEN_NOTIFICATION, notification("本地唤醒词待机", "正在准备麦克风；非唤醒语音不会上传"))
        } catch (e: Exception) {
            mutableStatus.value = "无法开启麦克风前台服务：${e.message.orEmpty()}"
            stopSelf()
            return START_NOT_STICKY
        }
        mutableRunning.value = true
        mutableCheck.value = "尚未收到语音"
        mutableLevel.value = 0f
        grantWatch = scope.launch {
            VoiceWakeConfig.changes.collect {
                if (VoiceWakeConfig.targets(this@VoiceWakeService).isEmpty()) { stopSelf() }
                else if (waiting && VoiceWakeConfig.targets(this@VoiceWakeService).none { it.conversationId == target }) VoiceWakeHandoff.clear(this@VoiceWakeService)
            }
        }
        VoiceWakeHandoff.onCleared = { removeOverlay(); waiting = false }
        callWatch = scope.launch {
            VoiceWakePolicy.observeCalls(
                LuluVoiceCallSession.state.map { it.phase }.distinctUntilChanged(),
                pause = ::pauseForCall, resume = ::arm,
            )
        }
        return START_NOT_STICKY
    }

    private fun pauseForCall() {
        armed = false
        input.stop()
        inference?.cancel()
        inference = null
        pendingPcm = null
        mutableLevel.value = 0f
        VoiceWakeHandoff.clear(this)
        tone?.release()
        tone = null
        mutableStatus.value = "语音交流中，唤醒监听暂停"
        updateNotice()
    }

    private fun available(capture: VoiceWakePolicy.Window) =
        !stopping && VoiceWakePolicy.canListen(LuluVoiceCallSession.state.value.phase, capture)

    private fun arm() {
        val capture = VoiceWakePolicy.window
        if (armed || waiting || !mutableRunning.value || !available(capture)) return
        if (VoiceWakeConfig.targets(this).isEmpty()) { stopSelf(); return }
        val model = LocalWhisperModels.selectedForWake(this)
        if (LocalWhisperModels.installedFile(this, model) == null ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mutableStatus.value = "模型或麦克风权限不可用，监听已停止"
            stopSelf()
            return
        }
        armed = true
        mutableStatus.value = "正在打开本地监听"
        updateNotice()
        fun accepting() = armed && !waiting && available(capture)
        input.start(
            accept = ::accepting,
            onReady = { if (accepting()) { mutableStatus.value = "正在本地监听"; updateNotice() } },
            onLevel = { if (accepting()) mutableLevel.value = it },
            onSpeech = { if (accepting() && inference?.isActive != true) mutableCheck.value = "收到声音，等待停顿" },
            onSegment = { pcm, complete ->
                if (accepting() && complete && pcm.size >= 16_000) {
                    // Keep at most the latest pending phrase, entirely in memory.
                    // Repeated calls during inference no longer disappear silently.
                    pendingPcm = pcm
                    if (inference?.isActive != true) inference = scope.launch {
                        while (isActive && accepting()) {
                            val next = pendingPcm ?: break
                            pendingPcm = null
                            mutableCheck.value = "正在识别唤醒词"
                            try {
                                val spoken = LocalWhisperTranscriber.transcribe(this@VoiceWakeService, model, next)
                                if (!isActive || !accepting()) break
                                val matched = VoiceWakeConfig.match(VoiceWakeConfig.targets(this@VoiceWakeService), spoken)
                                if (matched != null) {
                                    mutableCheck.value = "已匹配：${matched.name}"
                                    target = matched.conversationId
                                    roleName = matched.name
                                    wake(spoken, capture)
                                } else {
                                    mutableCheck.value = if (spoken.isBlank()) "收到声音，但未识别出文字"
                                        else "已识别语音，但未匹配唤醒词"
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                if (!isActive || !accepting()) break
                                mutableStatus.value = "本地识别失败：${e.message.orEmpty()}"
                                stopSelf()
                                break
                            }
                        }
                    }
                }
            },
            onError = { if (accepting()) { mutableStatus.value = "麦克风监听失败：$it"; stopSelf() } },
            threshold = 120f,
            endSilenceMs = 750,
            wakePhraseMode = true,
        )
    }

    private fun wake(spoken: String, capture: VoiceWakePolicy.Window) {
        if (!armed || waiting || !available(capture) || VoiceWakeConfig.targets(this).none { it.conversationId == target }) return
        armed = false
        waiting = true
        pendingPcm = null
        mutableLevel.value = 0f
        input.stop()
        mutableStatus.value = "已识别唤醒词，正在打开$roleName"
        updateNotice()
        runCatching {
            tone?.release()
            tone = ToneGenerator(AudioManager.STREAM_MUSIC, 35).also { it.startTone(ToneGenerator.TONE_PROP_ACK, 140) }
        }
        VoiceWakeHandoff.offer(this, target, spoken, capture)
        if (!VoiceWakeHandoff.hasPending()) {
            scope.launch {
                delay(1200)
                if (!waiting && !armed && available(capture)) arm()
            }
            return
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(WAKE_NOTIFICATION, notification("已唤醒$roleName", "点击进入角色语音交流", ongoing = false))
        // Never launch across a locked screen. A visible owner-authorized overlay is the
        // Android background-start route; the notification always remains the fallback.
        val unlocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
        if (unlocked && interactive && Settings.canDrawOverlays(this)) showOverlay()
        scope.launch {
            delay(60_500L)
            if (!waiting && !armed && available(capture)) arm()
        }
    }

    private fun activityIntent() = Intent(this, MigrationActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun showOverlay() {
        removeOverlay()
        val wm = getSystemService(WindowManager::class.java)
        val button = Button(this).apply {
            text = "$roleName 来了 · 点击对话"
            contentDescription = text
            setOnClickListener { if (VoiceWakeHandoff.hasPending()) runCatching { startActivity(activityIntent()) } }
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 96
        }
        runCatching {
            wm.addView(button, params)
            overlay = button
            button.postDelayed({
                if (overlay === button && button.isShown && VoiceWakeHandoff.hasPending()) {
                    runCatching { startActivity(activityIntent()) }
                }
            }, 200L)
        }
    }

    private fun removeOverlay() {
        overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        overlay = null
    }

    private fun notification(title: String, message: String, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(this, 47181, activityIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 47182, Intent(this, VoiceWakeService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title).setContentText(message)
            .setContentIntent(open).setOngoing(ongoing).setOnlyAlertOnce(true).setSilent(ongoing)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止监听", stop).build()
    }

    private fun updateNotice() {
        if (mutableRunning.value) runCatching {
            getSystemService(NotificationManager::class.java).notify(LISTEN_NOTIFICATION,
                notification("角色语音唤醒 · $roleName", mutableStatus.value))
        }
    }

    override fun onDestroy() {
        stopping = true
        armed = false
        waiting = false
        input.stop()
        inference?.cancel()
        pendingPcm = null
        mutableLevel.value = 0f
        scope.cancel()
        removeOverlay()
        tone?.release()
        VoiceWakeHandoff.clear(this)
        VoiceWakeHandoff.onCleared = null
        mutableRunning.value = false
        if (!mutableStatus.value.contains("失败") && !mutableStatus.value.contains("无法") &&
            !mutableStatus.value.contains("先") && !mutableStatus.value.contains("权限"))
            mutableStatus.value = "已停止"
        super.onDestroy()
    }
}
