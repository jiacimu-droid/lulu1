package com.jiacimu.lulu

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tencent.rtmp.ui.TXCloudVideoView
import com.tencent.trtc.TRTCCloud
import com.tencent.trtc.TRTCCloudDef
import com.tencent.trtc.TRTCCloudListener
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

// Independent implementation of the public Vidu component protocol.
// A live instance is owned by exactly one existing phone call; no second LLM.
internal object ViduCallBridge {
    @Volatile var active: ViduLive? = null
        private set
    @Synchronized fun attach(live: ViduLive): Boolean {
        if (active != null) return false
        active = live
        return true
    }
    @Synchronized fun detach(live: ViduLive) { if (active === live) active = null }
    fun end(role: String, call: String) { active?.takeIf { it.matches(role, call) }?.finish("通话已结束") }
    fun context(role: String, call: String): String? = active?.takeIf { it.matches(role, call) }?.turnContext()
    fun userText(role: String, call: String, text: String) {
        active?.takeIf { it.matches(role, call) }?.let { it.interrupt(); it.text(9, text) }
    }
    private fun forSpeaker(role: String?): ViduLive? {
        val call = LuluVoiceCallSession.state.value
        return active?.takeIf { role != null && call.connected && it.matches(role, call.callExperienceId) }
    }
    fun outputText(role: String?, text: String) { forSpeaker(role)?.text(10, text) }
    fun pcm(role: String?, bytes: ByteArray, offset: Int, length: Int) { forSpeaker(role)?.pcm(bytes, offset, length) }
    fun interrupt(role: String?) { forSpeaker(role)?.interrupt() }
}

internal data class ViduVideoState(
    val status: String = "准备开启",
    val running: Boolean = false,
    val visible: Boolean = false,
    val secondsLeft: Int = 60,
    val ended: Boolean = false,
)

internal class ViduLive(
    context: Context,
    private val role: String,
    private val call: String,
    private val apiKey: String,
    private val avatarId: String,
    private val wish: String,
    private val view: TXCloudVideoView,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
    private val mutable = MutableStateFlow(ViduVideoState(status = "正在创建云端会话"))
    val state = mutable.asStateFlow()
    private val connId = UUID.randomUUID().toString()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    private val budget = ViduCallBudget()
    private val deadline: Long get() = budget.deadline
    private var seq = 0
    private var liveId = ""
    private var cloud: TRTCCloud? = null
    private var publisher: String? = null
    private var createCall: Call? = null

    fun matches(role: String, call: String) = this.role == role && this.call == call && !closed
    fun turnContext(): String = if (state.value.visible)
        "【当前通话媒介】本次 Vidu AI 数字人视频首帧已实际显示。动作由云端匹配生成，不能把动作请求当成已完成。你仍是原来的角色。用户没有共享摄像头，不能声称看见用户。"
    else "【当前通话媒介】用户已尝试开启 Vidu AI 数字人视频，尚未确认画面显示。用户未共享摄像头。"

    fun start() {
        if (!ViduCallBridge.attach(this)) { finish("已有数字人会话，请先结束"); return }
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    val body = JSONObject().put("model", "vidu-s2").put("avatar_id", avatarId)
                        .put("managed_rtc", JSONObject().put("provider", "trtc").put("enable_recording", false))
                        .put("action", JSONObject().put("enabled", true).put("library_id", "0"))
                    val request = Request.Builder().url("https://api.vidu.cn/live/s_avatar/component")
                        .header("Authorization", "Token " + apiKey.removePrefix("Token ").trim())
                        .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                    val pending = http.newCall(request)
                    createCall = pending
                    pending.execute().use {
                        if (!it.isSuccessful) error("Vidu 创建失败 HTTP " + it.code)
                        JSONObject(it.body?.string() ?: error("Vidu 返回为空"))
                    }
                }
                if (closed) return@launch
                liveId = response.getJSONObject("live").getString("id")
                val rtc = response.getJSONObject("managed_rtc")
                require(rtc.getString("provider") == "trtc") { "RTC 服务类型不符" }
                val secret = response.getString("client_secret")
                mutable.value = mutable.value.copy(status = "正在连接视频")
                join(rtc, secret)
                delay(25_000)
                if (!state.value.visible && !closed) finish("未收到视频首帧，已停止连接")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { finish("连接失败，请检查 Vidu 配置及余额") }
        }
    }

    private fun join(rtc: JSONObject, secret: String) {
        val sdk = TRTCCloud.sharedInstance(appContext)
        cloud = sdk
        sdk.setListener(object : TRTCCloudListener() {
            override fun onEnterRoom(result: Long) {
                scope.launch {
                    if (closed) return@launch
                    if (result < 0) finish("RTC 入房失败：" + result) else openSocket(secret)
                }
            }
            override fun onError(errCode: Int, errMsg: String?, extraInfo: Bundle?) {
                scope.launch { if (!closed) finish("RTC 错误：" + errCode) }
            }
            override fun onConnectionLost() {
                scope.launch { if (!closed) finish("视频网络中断，已停止连接") }
            }
            override fun onUserVideoAvailable(userId: String, available: Boolean) {
                scope.launch {
                    if (closed) return@launch
                    if (available && publisher == null) {
                        publisher = userId
                        sdk.startRemoteView(userId, TRTCCloudDef.TRTC_VIDEO_STREAM_TYPE_BIG, view)
                    } else if (!available && publisher == userId) {
                        finish("远端画面已停止")
                    }
                }
            }
            override fun onFirstVideoFrame(userId: String?, streamType: Int, width: Int, height: Int) {
                scope.launch {
                    if (!closed && userId != null && publisher == userId && width > 0 && height > 0) {
                        mutable.value = mutable.value.copy(visible = true, status = if (ready) "视频已接通" else "等待生成服务")
                    }
                }
            }
        })
        // The existing call owns microphone and local speech playback. Do not
        // publish audio/video to RTC or play the returned audio a second time.
        sdk.setDefaultStreamRecvMode(false, false)
        val params = TRTCCloudDef.TRTCParams().apply {
            sdkAppId = rtc.getString("app_id").toInt()
            userId = rtc.getString("user_id")
            userSig = rtc.getString("token")
            strRoomId = rtc.getString("channel_id")
            role = TRTCCloudDef.TRTCRoleAudience
        }
        sdk.enterRoom(params, TRTCCloudDef.TRTC_APP_SCENE_LIVE)
    }

    private fun openSocket(secret: String) {
        if (socket != null || closed) return
        val url = "https://api.vidu.cn".toHttpUrl().newBuilder()
            .addPathSegments("live/v1/external-lives").addPathSegment(liveId).addPathSegment("stream")
            .addQueryParameter("conn_id", connId).addQueryParameter("client_secret", secret).build()
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (closed) { webSocket.cancel(); return@launch }
                    // Start conservatively before the first init. No retry or
                    // late acknowledgment can extend the 60-second deadline.
                    budget.start(SystemClock.elapsedRealtime())
                    signal(1, JSONObject().put("conn_init", JSONObject().put("version", 1)))
                    while (!closed) {
                        val left = budget.remainingSeconds(SystemClock.elapsedRealtime())
                        mutable.value = mutable.value.copy(secondsLeft = left)
                        if (left == 0) { finish("一分钟已到，已断开视频"); LuluVoiceCallSession.endCall(); break }
                        delay(200)
                    }
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (closed) return@launch
                    try {
                        val json = JSONObject(text)
                        when (json.optInt("type")) {
                            2 -> {
                                val ack = json.getJSONObject("payload").getJSONObject("conn_init_ack")
                                if (ack.optBoolean("success")) {
                                    if (!ready) {
                                        ready = true
                                        mutable.value = mutable.value.copy(running = true, status = if (state.value.visible) "视频已接通" else "等待首帧")
                                        if (wish.isNotBlank()) this@ViduLive.text(9, wish)
                                    }
                                } else if (ack.optString("error_code") == "NOT_READY" && !ready && deadline - SystemClock.elapsedRealtime() > 1000) {
                                    delay(1000)
                                    if (!closed && !ready) signal(1, JSONObject().put("conn_init", JSONObject().put("version", 1)))
                                } else finish("Vidu 初始化失败：" + ack.optString("error_code").take(50))
                            }
                            6 -> finish("Vidu 已结束会话")
                            103 -> mutable.value = mutable.value.copy(status = "动作服务返回错误，未确认动作执行")
                        }
                    } catch (_: Exception) { finish("Vidu 信令格式异常，已断开") }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch { finish("视频连接失败" + (response?.code?.let { " HTTP " + it } ?: "") + "，已停止本地连接") }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                scope.launch { finish("视频服务已断开") }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch { finish("视频服务已断开") }
            }
        })
    }

    @Synchronized private fun signal(type: Int, payload: JSONObject = JSONObject()): Boolean {
        val ws = socket ?: return false
        return ws.send(JSONObject().put("type", type).put("live_id", liveId).put("conn_id", connId)
            .put("seq_id", ++seq).put("payload", payload).toString())
    }
    private fun canSend() = ready && !closed && SystemClock.elapsedRealtime() < deadline
    fun text(type: Int, text: String): Boolean {
        if (!canSend() || text.isBlank()) return false
        return signal(type, JSONObject().put("text_msg", JSONObject()
            .put("msg_id", UUID.randomUUID().toString()).put("content", text.take(2000))
            .put("timestamp", System.currentTimeMillis())))
    }
    fun interrupt() { if (canSend()) signal(7) }
    fun pcm(bytes: ByteArray, offset: Int, length: Int) {
        if (!canSend() || offset < 0 || length <= 0 || offset > bytes.size - length) return
        val ws = socket ?: return
        var i = offset
        val end = offset + length
        while (i < end && canSend()) {
            val n = minOf(4800, end - i)
            // A stalled socket must not accumulate seconds of stale speech.
            if (ws.queueSize() > 96_000 || !ws.send(bytes.toByteString(i, n))) {
                scope.launch { finish("音频上行拥堵，已断开视频") }
                return
            }
            i += n
        }
    }
    @Synchronized fun finish(reason: String) {
        if (closed) return
        closed = true
        ready = false
        createCall?.cancel()
        val ws = socket
        if (ws != null) {
            signal(5, JSONObject().put("hangup", JSONObject().put("hangup_reason", "client_hangup")))
            ws.close(1000, "client_hangup")
            // Force transport closure if the remote never completes handshake.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ ws.cancel() }, 1000)
        }
        socket = null
        ViduCallBridge.detach(this)
        mutable.value = mutable.value.copy(running = false, visible = false, ended = true, status = reason + "；实际扣费以平台账单为准")
        val sdk = cloud
        cloud = null
        sdk?.let {
            runCatching { it.stopAllRemoteView() }
            runCatching { it.exitRoom() }
            runCatching { it.setListener(null) }
        }
        scope.cancel()
    }
}

@Composable
internal fun ViduVideoDialog(role: String, call: LuluVoiceCallState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("lulu_vidu_avatar", Context.MODE_PRIVATE) }
    var apiKey by remember { mutableStateOf("") }
    var avatarId by remember(role) { mutableStateOf(prefs.getString(role, "").orEmpty()) }
    var wish by remember { mutableStateOf("") }
    var action by remember { mutableStateOf("") }
    var actionStatus by remember { mutableStateOf("") }
    var live by remember { mutableStateOf<ViduLive?>(null) }
    var pendingStart by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf("") }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleCall = rememberUpdatedState(call)
    val owner = rememberUpdatedState(live)
    val starting = rememberUpdatedState(pendingStart)
    val videoView = remember { TXCloudVideoView(context) }
    val provider = CallVoiceConfiguration.provider(context)
    val supported = provider in setOf("elevenlabs", "minimax", "moss")
    fun startLive(current: LuluVoiceCallState) {
        if (!current.connected || current.characterId != role || live != null || !supported) return
        prefs.edit().putString(role, avatarId.trim()).apply()
        live = ViduLive(context, role, current.callExperienceId, apiKey.trim(), avatarId.trim(), wish.trim(), videoView).also { it.start() }
        apiKey = ""
        pendingStart = false
    }
    fun dialForVideo() {
        if (!pendingStart) return
        LuluVoiceCallSession.dial()
        val after = LuluVoiceCallSession.state.value
        if (after.phase == CallPhase.Ready) {
            pendingStart = false
            startError = after.errorMessage.ifBlank { after.statusMessage.ifBlank { "电话未能接通，请检查通话配置" } }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) dialForVideo()
        else { pendingStart = false; startError = "未授权麦克风，未启动付费视频" }
    }
    fun close() {
        if (pendingStart && LuluVoiceCallSession.state.value.phase == CallPhase.Dialing) LuluVoiceCallSession.cancelDial()
        pendingStart = false
        live?.finish("已退出数字人视频")
        onDismiss()
    }
    LaunchedEffect(call.phase, call.callExperienceId, pendingStart) {
        if (pendingStart && call.connected) startLive(call)
        else if (pendingStart && call.phase in setOf(CallPhase.Ended, CallPhase.Idle)) {
            pendingStart = false
            startError = "电话未能接通，未创建付费视频"
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                owner.value?.finish("应用进入后台，已停止付费视频")
                if (starting.value) {
                    pendingStart = false
                    if (LuluVoiceCallSession.state.value.phase == CallPhase.Dialing) LuluVoiceCallSession.cancelDial()
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); owner.value?.finish("视频页面已关闭") }
    }
    LaunchedEffect(call.connected, call.callExperienceId, call.characterId) {
        if (live != null && (!call.connected || !live!!.matches(call.characterId, call.callExperienceId))) {
            live?.finish("原通话已结束或切换")
        }
    }
    Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("AI 数字人 · 一分钟见面", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { close() }) { Text("关闭") }
                }
                if (live == null) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Vidu S2 · 预计 ¥1.88 / 60 秒", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(apiKey, { apiKey = it }, label = { Text("Vidu API Key（仅本次页面）") },
                            visualTransformation = PasswordVisualTransformation(), enabled = !pendingStart, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(avatarId, { avatarId = it }, label = { Text("角色形象 Avatar ID") },
                            enabled = !pendingStart, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(wish, { wish = it }, label = { Text("提前想好的动作或表情") },
                            placeholder = { Text("例如：靠近镜头，微笑着挥挥手") }, enabled = !pendingStart, minLines = 3, modifier = Modifier.fillMaxWidth())
                        Text("开启后会将本次动作文字、语音转写和角色语音发送给 Vidu，使用托管腾讯 RTC 接收画面；不上传摄像头或录制。动作由服务匹配，不能保证每个描述都执行。")
                        Text("计时从初始化请求发出开始，最长 60 秒；加载也可能占用时长。退出或进入后台立即停止本地连接，不自动重连。")
                        if (!supported) Text("请先选用 ElevenLabs、MiniMax 或 MOSS 语音；系统 TTS 暂不支持此模式。", color = MaterialTheme.colorScheme.error)
                        if (!call.connected) Text("先接通原角色电话，再连接付费视频。")
                        if (pendingStart) Text("正在接通原角色电话，尚未创建付费视频")
                        if (startError.isNotBlank()) Text(startError, color = MaterialTheme.colorScheme.error)
                    }
                    Button(enabled = !pendingStart && (call.connected || call.phase == CallPhase.Ready) && supported && apiKey.isNotBlank() && avatarId.isNotBlank(),
                        onClick = {
                            val current = lifecycleCall.value
                            startError = ""
                            if (current.connected) startLive(current)
                            else if (current.phase == CallPhase.Ready && current.characterId == role) {
                                pendingStart = true
                                val permissions = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (android.os.Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                                }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                                if (permissions.isEmpty()) dialForVideo() else permission.launch(permissions.toTypedArray())
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("确认费用并开启 60 秒视频") }
                } else {
                    val session = live!!
                    val video by session.state.collectAsState()
                    Text(video.status, style = MaterialTheme.typography.bodyMedium)
                    Text("剩余 " + video.secondsLeft + " 秒 · 不自动续费", style = MaterialTheme.typography.titleMedium)
                    Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                        AndroidView(factory = { videoView }, modifier = Modifier.fillMaxSize())
                        if (!video.visible) Text(if (video.ended) "视频已结束" else "等待真实视频首帧", color = Color.White)
                    }
                    if (call.playingTranscript.isNotBlank()) Text(call.playingTranscript, maxLines = 3)
                    if (call.partialTranscript.isNotBlank()) Text("你：" + call.partialTranscript, maxLines = 2)
                    OutlinedTextField(action, { action = it }, enabled = video.running && !video.ended,
                        label = { Text("动作指令") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = video.running && action.isNotBlank(), onClick = {
                            actionStatus = if (session.text(9, action)) "指令已提交，等待画面表现" else "指令未发送"
                            action = ""
                        }, modifier = Modifier.weight(1f)) { Text("发送动作") }
                        OutlinedButton(enabled = call.connected, onClick = LuluVoiceCallSession::toggleMicrophone,
                            modifier = Modifier.weight(1f)) { Text(if (call.microphoneMuted) "开启麦克风" else "关闭麦克风") }
                    }
                    if (actionStatus.isNotBlank()) Text(actionStatus)
                    Button(onClick = {
                        session.finish("已手动挂断"); LuluVoiceCallSession.endCall(); onDismiss()
                    }, modifier = Modifier.fillMaxWidth()) { Text("挂断") }
                    TextButton(onClick = { close() }, modifier = Modifier.fillMaxWidth()) { Text("结束付费视频，继续语音") }
                }
            }
        }
    }
}
