package com.jiacimu.lulu

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.AtomicFile
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import java.io.ByteArrayOutputStream
import java.io.File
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
// Legacy call hooks remain inert while the experiment is isolated from calls.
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
    private val reference: ViduReference,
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
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    val body = JSONObject().put("model", "vidu-s2").put("image_uri", reference.dataUri())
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
                if ((!state.value.visible || !ready) && !closed) finish("未收到视频首帧或服务初始化回执，已停止连接")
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
        // Experiment supplies optional microphone PCM over WS only; no RTC publishing.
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
                        if (left == 0) { finish("一分钟已到，已断开视频"); break }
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
    fun resetPose(): Boolean = canSend() && signal(15)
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


private const val VIDU_REFERENCE_LIMIT = 12 * 1024 * 1024

internal data class ViduReference(val mime: String, val bytes: ByteArray, val preview: Bitmap) {
    fun dataUri(): String = "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
}

private fun decodeViduReference(bytes: ByteArray): ViduReference {
    require(bytes.isNotEmpty() && bytes.size <= VIDU_REFERENCE_LIMIT) { "图片需小于 12 MB" }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val mime = bounds.outMimeType
    require(mime != null && mime in setOf("image/png", "image/jpeg", "image/webp") &&
        bounds.outWidth > 0 && bounds.outHeight > 0) { "请选择有效的 PNG、JPEG 或 WebP 单人图片" }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
    val preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("无法读取图片")
    return ViduReference(mime, bytes, preview)
}

private fun readViduReference(context: Context, uri: android.net.Uri): ViduReference {
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(out.size() + n <= VIDU_REFERENCE_LIMIT) { "图片需小于 12 MB" }
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    } ?: error("无法读取所选图片")
    return decodeViduReference(bytes)
}

@android.annotation.SuppressLint("MissingPermission")
private suspend fun driveViduMicrophone(context: Context, live: ViduLive) = withContext(Dispatchers.IO) {
    check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED) { "没有麦克风权限" }
    val rate = 24_000
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val min = AudioRecord.getMinBufferSize(rate, channel, format)
    check(min > 0) { "此设备不支持 24kHz 麦克风" }
    val record = AudioRecord(MediaRecorder.AudioSource.MIC, rate, channel, format, maxOf(min, 9600))
    try {
        check(record.state == AudioRecord.STATE_INITIALIZED) { "麦克风初始化失败" }
        record.startRecording()
        val buffer = ByteArray(4800)
        while (isActive && live.state.value.running && !live.state.value.ended) {
            val count = record.read(buffer, 0, buffer.size)
            check(count > 0) { "麦克风读取失败" }
            live.pcm(buffer, 0, count - count % 2)
        }
    } finally {
        runCatching { record.stop() }
        record.release()
    }
}

@Composable
internal fun ViduLabScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val referenceFile = remember(context) { AtomicFile(File(context.noBackupFilesDir, "vidu_lab_reference")) }
    var reference by remember { mutableStateOf<ViduReference?>(null) }
    var loading by remember { mutableStateOf(true) }
    var apiKey by remember { mutableStateOf("") }
    var wish by remember { mutableStateOf("") }
    var action by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    var live by remember { mutableStateOf<ViduLive?>(null) }
    var microphone by remember { mutableStateOf(false) }
    val current = rememberUpdatedState(live)
    val videoView = remember { TXCloudVideoView(context) }
    LaunchedEffect(referenceFile) {
        try {
            reference = withContext(Dispatchers.IO) {
                if (referenceFile.baseFile.exists()) decodeViduReference(referenceFile.readFully()) else null
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { info = "固定图片无法读取，请重新选择" }
        finally { loading = false }
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && live == null && !loading) {
            loading = true
            scope.launch {
                try {
                    reference = withContext(Dispatchers.IO) {
                        val selected = readViduReference(context, uri)
                        val output = referenceFile.startWrite()
                        try {
                            output.write(selected.bytes)
                            referenceFile.finishWrite(output)
                        } catch (e: Exception) {
                            referenceFile.failWrite(output)
                            throw e
                        }
                        selected
                    }
                    info = "固定参考图已保存，本地预览不产生费用"
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { info = "图片保存失败，请选 12 MB 内的 PNG、JPEG 或 WebP" }
                finally { loading = false }
            }
        }
    }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && live?.state?.value?.running == true) microphone = true
        else info = if (granted) "视频已停止，未开启麦克风" else "未授权麦克风"
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                microphone = false
                current.value?.finish("应用进入后台，已停止付费实验")
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            current.value?.finish("实验页面已关闭")
            videoView.onDestroy()
        }
    }
    fun close() {
        microphone = false
        live?.finish("已退出实验")
        onBack()
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("数字人实验室", style = MaterialTheme.typography.titleLarge)
                Text("Vidu S2 · 独立实验", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { close() }) { Text("返回") }
        }
        val session = live
        if (session == null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant) {
                    Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) {
                        val selected = reference
                        if (selected != null) Image(selected.preview.asImageBitmap(), "固定参考图",
                            Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        else Text(if (loading) "正在读取图片…" else "选择一张单人照片或角色立绘")
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (reference == null) "尚未选择形象" else "已固定参考图", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall)
                    OutlinedButton(enabled = !loading, onClick = { pickImage.launch("image/*") }) {
                        Text(if (reference == null) "选图" else "更换")
                    }
                    if (reference != null) TextButton(enabled = !loading, onClick = {
                        loading = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { referenceFile.delete() }
                                reference = null
                                info = "本地参考图已清除"
                            } finally { loading = false }
                        }
                    }) { Text("清除") }
                }
                OutlinedTextField(apiKey, { apiKey = it }, label = { Text("Vidu API Key") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(wish, { wish = it }, label = { Text("开场动作（可选）") },
                    placeholder = { Text("例如：微笑着靠近镜头，轻轻挥手") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                Text("同一参考图会保留到下次打开，无需填写角色 ID。视频生成可能出现脸部细节变化。")
                Text("预计 ¥1.88 / 60 秒，以平台账单为准。确认后才上传参考图和动作文字；仅主动启用麦克风才上传语音。不会启动角色电话、访问角色记忆或打开摄像头。",
                    style = MaterialTheme.typography.bodySmall)
                if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodySmall)
            }
            Button(enabled = !loading && reference != null && apiKey.isNotBlank(), onClick = {
                val selected = reference ?: return@Button
                info = ""
                live = ViduLive(context, "vidu-lab", UUID.randomUUID().toString(), apiKey.trim(), selected, wish.trim(), videoView)
                    .also { it.start() }
                apiKey = ""
            }, modifier = Modifier.fillMaxWidth()) { Text("确认费用 · 开始 60 秒实验") }
        } else {
            val video by session.state.collectAsState()
            LaunchedEffect(microphone, video.running, video.ended, session) {
                if (microphone && video.running && !video.ended) {
                    try { driveViduMicrophone(context, session) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { info = "麦克风驱动失败，未继续采集"; microphone = false }
                }
            }
            Text(video.status, style = MaterialTheme.typography.bodyMedium)
            Text("剩余 ${video.secondsLeft} 秒 · 不自动续费", style = MaterialTheme.typography.titleMedium)
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                AndroidView(factory = { videoView }, modifier = Modifier.fillMaxSize())
                if (!video.visible) Text(if (video.ended) "实验已结束" else "等待真实视频首帧", color = Color.White)
            }
            if (!video.ended) {
                OutlinedTextField(action, { action = it }, enabled = video.running,
                    label = { Text("动作指令") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = video.running && action.isNotBlank(), onClick = {
                        info = if (session.text(9, action)) "指令已提交，观察实际画面" else "指令未发送"
                        action = ""
                    }, modifier = Modifier.weight(1f)) { Text("发送动作") }
                    OutlinedButton(enabled = video.running, onClick = {
                        info = if (session.resetPose()) "已请求回到初始姿态" else "请求未发送"
                    }, modifier = Modifier.weight(1f)) { Text("恢复姿态") }
                }
                OutlinedButton(enabled = video.running, onClick = {
                    if (microphone) microphone = false
                    else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED) microphone = true
                    else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                }, modifier = Modifier.fillMaxWidth()) { Text(if (microphone) "停止麦克风驱动" else "用我的声音测试口型") }
            }
            if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodySmall)
            Button(onClick = {
                microphone = false
                if (!video.ended) session.finish("已手动结束实验")
                else { live = null; info = ""; action = "" }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (video.ended) "返回实验配置" else "立即结束实验") }
        }
    }
}
