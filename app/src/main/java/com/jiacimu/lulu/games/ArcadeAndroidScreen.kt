package com.jiacimu.lulu.games

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val assetHost = WebViewAssetLoader.DEFAULT_DOMAIN
private const val arcadeOrigin = "https://$assetHost"
private const val arcadePage = "/assets/arcade/index.html"
private const val bridge = "LuluArcade"

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ArcadeAndroidScreen(
    store: LuluGameStore,
    kind: String,
    initialParty: List<String>,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val game = remember(context, store, kind) { ArcadeNativeGame(context, store, kind, initialParty) }
    val scope = rememberCoroutineScope()
    val exit by rememberUpdatedState(onExit)
    var web by remember { mutableStateOf<WebView?>(null) }
    var fallback by remember { mutableStateOf<String?>(null) }
    var teamOpen by remember { mutableStateOf(false) }
    var island by remember { mutableStateOf<BlockIslandState?>(null) }
    var relic by remember { mutableStateOf<RelicRun?>(null) }
    var autonomous by remember { mutableStateOf(game.islandAutonomous) }
    var confirmInterrupt by remember { mutableStateOf(false) }
    var matchVisible by remember { mutableStateOf(false) }
    var traveling by remember { mutableStateOf(false) }
    var teamRequest by remember { mutableIntStateOf(0) }
    var companionCue by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var interruptError by remember { mutableStateOf("") }

    fun refresh() {
        web?.evaluateJavascript("window.dispatchEvent(new Event('lulu:world'))", null)
    }

    fun back() {
        if (teamOpen) teamOpen = false
        else if (web == null || fallback != null) exit()
        else web?.evaluateJavascript("window.luluArcadeBack && window.luluArcadeBack()") { result ->
            if (result == null || result == "null") exit()
        }
    }

    BackHandler { back() }
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
        AlertDialog(onDismissRequest = onExit, title = { Text("需要更新 Android System WebView") },
            text = { Text("更新系统网页组件后即可打开游戏。") },
            confirmButton = { TextButton(onClick = onExit) { Text("返回游戏馆") } })
        return
    }

    if (confirmInterrupt) {
        AlertDialog(
            onDismissRequest = { confirmInterrupt = false; interruptError = "" },
            title = { Text("结束本次${if (kind == "island") "岛屿探索" else "摸金行动"}？") },
            text = {
                Column {
                    Text(if (kind == "island")
                        "将结束本次队伍与探索，之前的房屋、资源和岛屿存档会完整保留。新一局才能更换队友。"
                    else "将中断本次摸金，不结算成胜负或撤离成功；本局尚未带出的战利品不能入库。")
                    Text(if(kind=="relic") "确认后回到《迷雾摸金》营地。" else "只是返回游戏馆不会结束本局；在场角色会收到实际中断通知。")
                    if (interruptError.isNotBlank()) Text(interruptError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    runCatching {
                        val receipt = game.interrupt()
                        if (receipt != null) check(GameSessionInterruption.record(context, receipt)) {
                            "本局已结束，角色中断通知还未写入"
                        }
                    }.onSuccess {
                        confirmInterrupt = false
                        if(kind=="relic") {
                            matchVisible=false
                            web?.evaluateJavascript("window.luluArcadeReturnToCamp && window.luluArcadeReturnToCamp()", null)
                        } else exit()
                    }.onFailure { interruptError = it.message ?: "保存中断失败，请重试" }
                }) { Text("确定结束本局") }
            },
            dismissButton = {
                TextButton(onClick = { confirmInterrupt = false; interruptError = "" }) { Text("继续游戏") }
            },
        )
    }

    if (fallback == null) Box(Modifier.fillMaxSize()) {
        AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { viewContext ->
            val loader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(viewContext))
                .build()
            WebView(viewContext).also { view ->
                web = view
                view.setBackgroundColor(0xFF0B111B.toInt())
                view.settings.apply {
                    javaScriptEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    domStorageEnabled = false
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    mediaPlaybackRequiresUserGesture = true
                }
                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        val uri = request.url
                        if (request.method == "GET" && uri.scheme == "https" && uri.host == assetHost &&
                            (uri.path?.startsWith("/assets/arcade/") == true || uri.path == "/assets/world-joystick.js")) {
                            loader.shouldInterceptRequest(uri)?.let { return it }
                        }
                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest,
                        error: android.webkit.WebResourceError) {
                        if (request.isForMainFrame) fallback = "游戏画面加载失败，请重试。"
                    }

                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        // Remove the dead WebView on the next composition. Android must not close Lulu.
                        fallback = "游戏画面暂时中断，进度已保存在本机。"
                        return true
                    }
                }
                WebViewCompat.addWebMessageListener(view, bridge, setOf(arcadeOrigin)) { sender, message, origin, main, reply ->
                    if (!main || origin != Uri.parse(arcadeOrigin) || sender !== web) return@addWebMessageListener
                    val raw = message.data?.takeIf { it.length <= 8_192 } ?: return@addWebMessageListener
                    val input = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
                    val id = input.optInt("requestId")
                    scope.launch {
                        val response = try {
                            when (input.optString("verb")) {
                                "exit" -> { exit(); return@launch }
                                "interrupt_match" -> {
                                    if(kind=="relic" && matchVisible && game.relic()?.let {
                                        !it.playerEscaped && it.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)
                                    }==true) confirmInterrupt=true
                                    JSONObject()
                                }
                                "match_visible" -> {
                                    matchVisible=input.optBoolean("visible")
                                    if(!matchVisible){
                                        relic=null
                                        traveling=false
                                        teamRequest=0
                                    }
                                    JSONObject()
                                }
                                "traveling" -> {
                                    traveling=input.optBoolean("active")
                                    JSONObject()
                                }
                                "chest_haptic" -> {
                                    val effect=when(input.optString("effect")) {
                                        "upgrade" -> android.view.HapticFeedbackConstants.LONG_PRESS
                                        "open" -> android.view.HapticFeedbackConstants.LONG_PRESS
                                        else -> android.view.HapticFeedbackConstants.CLOCK_TICK
                                    }
                                    sender.performHapticFeedback(effect)
                                    if(input.optString("effect")=="upgrade") sender.postDelayed({
                                        if(sender===web && matchVisible)
                                            sender.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                    },54L)
                                    JSONObject()
                                }
                                "team" -> {
                                    island = if (kind == "island") game.island() else null
                                    if(kind=="relic" && relic?.allies?.isNotEmpty()==true)teamRequest++
                                    if(kind=="island")teamOpen=island?.world?.friends?.isNotEmpty()==true
                                    JSONObject()
                                }
                                "quick_signal", "chest_celebration" -> {
                                    val msg = input.optString("text").trim()
                                    if (kind == "relic" && msg.isNotBlank() && relic?.allies?.isNotEmpty() == true) {
                                        companionCue = ((companionCue?.first ?: 0) + 1) to msg
                                    }
                                    JSONObject().put("ok", true)
                                }
                                "invite" -> game.invite(input.optString("actor"))
                                else -> withContext(Dispatchers.IO) { game.request(input) }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            JSONObject().put("error", error.message ?: "游戏操作未完成，请重试。")
                        }
                        if (sender === web) {
                            if(kind=="relic" && response.optString("kind")=="relic") {
                                val shown=relic
                                if(shown==null || shown.id!=response.optString("session") ||
                                    shown.turns!=response.optInt("turns") || shown.teamSteps!=response.optInt("teamSteps") ||
                                    shown.phase.name!=response.optString("phase") || input.optString("action")=="partner") {
                                    relic=withContext(Dispatchers.IO) { game.relic() }
                                }
                            }
                            runCatching { reply.postMessage(response.put("requestId", id).toString()) }
                        }
                    }
                }
                view.loadUrl("$arcadeOrigin$arcadePage?scene=$kind")
            }
        },
        onReset = null,
        onRelease = { view ->
            if (web === view) web = null
            view.stopLoading()
            WebViewCompat.removeWebMessageListener(view, bridge)
            view.destroy()
        },
        )
        relic?.takeIf { current ->
            kind=="relic" && matchVisible && current.allies.isNotEmpty() &&
                current.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)
        }?.let { current ->
            RelicCompanionPanel(current,continuousTravel=traveling,readRun={game.relic() ?: current},
                openRequest=teamRequest, inlineControls=true,
                externalCue=companionCue,
                onCompanionSpoke={ actorId, speech ->
                    val payload = JSONObject().put("actor", actorId).put("text", speech).toString()
                    web?.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('lulu:companion_speech',{detail:$payload}))",
                        null
                    )
                },
                onTeamPulse={runId -> game.pulseRelic(runId)?.also { relic=it; refresh() }},
                onChoice={id,choice ->
                    game.relicCompanion(current.id,id,choice).also { saved ->
                        if(saved){ relic=game.relic(); refresh() }
                    }
                })
        }
        // Fullscreen native engine has no Android top app bar; keep explicit
        // termination available without confusing it with navigation/back.
        if(kind!="relic") TextButton(
            onClick = { confirmInterrupt = true },
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 5.dp, end = if (kind == "relic") 68.dp else 7.dp)
                .background(Color(0xB9152426), RoundedCornerShape(12.dp)),
        ) { Text("结束本局", color = Color.White) }
    }

    DisposableEffect(lifecycle, web) {
        val view = web
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    view?.onResume()
                    view?.evaluateJavascript("window.dispatchEvent(new Event('lulu:resume'))", null)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    view?.evaluateJavascript("window.dispatchEvent(new Event('lulu:pause'))", null)
                    view?.onPause()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fallback?.let { message ->
        AlertDialog(onDismissRequest = onExit, title = { Text("游戏画面暂时不可用") }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { fallback = null }) { Text("重试") } },
            dismissButton = { TextButton(onClick = onExit) { Text("返回游戏馆") } })
    }

    if (teamOpen) {
        Dialog(onDismissRequest = { teamOpen = false }) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text("语音与队友", style = MaterialTheme.typography.titleMedium)
                    island?.let { current ->
                        IslandCompanionPanel(current, navigating = false, autonomous = autonomous,
                            onAutonomousChange = { enabled ->
                                autonomous = enabled
                                game.islandAutonomous = enabled
                                game.island()?.let { saved ->
                                    if (!enabled) game.saveIsland(IslandTravel.stopAll(saved))
                                    island = game.island()
                                    refresh()
                                }
                            },
                            onSave = { next -> game.saveIsland(next); island = next; refresh() },
                            onPing = { point ->
                                web?.evaluateJavascript("window.luluArcadePing?.(${point.first},${point.second})", null)
                            },
                            readIsland = { game.island() ?: current })
                    }
                    TextButton(onClick = { teamOpen = false; refresh() }) { Text("返回战场") }
                }
            }
        }
    }
}
