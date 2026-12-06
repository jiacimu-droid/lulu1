package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import android.webkit.WebResourceError
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import android.webkit.WebResourceRequest
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebSettingsCompat
import androidx.webkit.UserAgentMetadata
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.jiacimu.lulu.data.XhsImage
import com.jiacimu.lulu.data.XhsImageLoader
import com.jiacimu.lulu.ai.VisionModelService
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.XhsArticle
import com.jiacimu.lulu.data.XhsCard
import com.jiacimu.lulu.data.XhsReadingEngine
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** A SPA note can have no WebView history even though its detail screen is visible. */
internal fun xhsBrowserIsNoteUrl(raw: String): Boolean {
    val url = runCatching { android.net.Uri.parse(raw) }.getOrNull() ?: return false
    if (url.scheme != "https" || url.host !in setOf("www.xiaohongshu.com", "xiaohongshu.com")) return false
    return Regex("""^/(?:explore|discovery/item|search_result)/[a-zA-Z0-9]{12,40}/?$""")
        .matches(url.path.orEmpty())
}

/** Manual browsing and character tools use the same session, extraction and failure handling. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LuluXhsNativeReaderScreen(
    onBack: () -> Unit, initialKeyword: String = "", initialCard: XhsCard? = null,
    initialCards: List<XhsCard> = emptyList(),
    onSearchInBrowser: ((String) -> Unit)? = null,
    initialShowWebsite: Boolean = false,
    initialLoadError: String = "",
) {
    val context = LocalContext.current
    // The WebView is owned by MigrationActivity, not by this Composable.
    val appBrowser = remember(context) {
        // Compose may wrap the Activity in a theme ContextWrapper. Unwrap it
        // so the reader never silently falls back to a page-owned WebView.
        var candidate: android.content.Context? = context
        var session: XhsAppBrowserSession? = null
        while (candidate != null) {
            if (candidate is MigrationActivity) {
                session = candidate.browserSession()
                break
            }
            candidate = (candidate as? android.content.ContextWrapper)?.baseContext
        }
        session
    }
    val scope = rememberCoroutineScope()
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    // A real, attached WebView is embedded BELOW the native reader toolbar.
    // It shares the site's login state, but never opens Chrome or a separate
    // browser screen. This also avoids the invisible WebView timeout.
    val useEmbeddedBrowser = onSearchInBrowser == null
    val smokeRequested = remember { XhsReadingEngine.consumeVisibleReadTest(context) }
    var webReady by remember { mutableStateOf(false) }
    var webProblem by remember { mutableStateOf("") }
    var embeddedView by remember { mutableStateOf<WebView?>(null) }
    // Keep the site's actual viewport usable. A 2dp/180dp WebView cannot
    // reliably hydrate virtualized result grids or interactive search.
    var showWebPreview by remember { mutableStateOf(initialShowWebsite || useEmbeddedBrowser) }
    var readerMenuExpanded by remember { mutableStateOf(false) }
    var shareVisible by remember { mutableStateOf(false) }
    var shareSending by remember { mutableStateOf(false) }
    var showTechnicalDiagnostic by remember { mutableStateOf(false) }
    var smokeStarted by remember { mutableStateOf(false) }
    var smokeResult by remember { mutableStateOf("") }
    var smokeRunning by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf(initialKeyword) }
    var cards by remember { mutableStateOf<List<XhsCard>>(emptyList()) }
    var selected by remember { mutableStateOf<XhsCard?>(null) }
    var article by remember { mutableStateOf<XhsArticle?>(null) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf(initialLoadError) }
    var task by remember { mutableStateOf<Job?>(null) }
    var visionTask by remember { mutableStateOf<Job?>(null) }
    var visionText by remember { mutableStateOf("") }
    var visionLoading by remember { mutableStateOf(false) }
    var diagnosticVisible by remember { mutableStateOf(false) }
    var sequence by remember { mutableIntStateOf(0) }

    fun failure(error: Exception): String = if (error is TimeoutCancellationException)
        "等待网页数据超时，请在登录网页检查会话或稍后重试。"
        else error.message.orEmpty().take(180).ifBlank { "读取失败，未新增阅读记录。" }

    fun loadList(query: String) {
        focus.clearFocus(force = true)
        keyboard?.hide()
        task?.cancel()
        // A visible login WebView is already available on this route.
        // Let that real page perform the search instead of spawning a
        // second, obscured WebView behind the reading screen.
        if (onSearchInBrowser != null) {
            sequence++
            loading = false
            message = "正在切回小红书网页搜索…"
            onSearchInBrowser(query.trim().take(64))
            return
        }
        visionTask?.cancel(); visionText = ""; visionLoading = false
        val current = ++sequence
        selected = null
        article = null
        cards = emptyList()
        loading = true
        message = "正在读取真实笔记列表…"
        task = scope.launch {
            try {
                val result = XhsReadingEngine.list(context, query,
                    onProgress = { if (sequence == current) message = it },
                    forceRefresh = true)
                if (sequence == current) {
                    cards = result
                    message = if (result.isEmpty()) "没有找到相关笔记。" else "已获取 ${result.size} 篇笔记"
                    listState.scrollToItem(0)
                }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (sequence == current) message = failure(error)
            } finally { if (sequence == current) loading = false }
        }
    }

    fun readNote(card: XhsCard) {
        focus.clearFocus(force = true)
        keyboard?.hide()
        // Reset all source-bound state BEFORE validating a newly selected note.
        // Otherwise a tokenless card can accidentally inherit the previous
        // article and image interpretation, and be shared as the wrong post.
        task?.cancel()
        visionTask?.cancel()
        val current = ++sequence
        selected = card
        article = null
        visionText = ""
        visionLoading = false
        loading = false
        if (card.provider != "webview" && card.token.isBlank()) {
            message = "这篇笔记没有详情令牌，无法读取正文。"
            return
        }
        loading = true
        message = "正在读取笔记正文…"
        task = scope.launch {
            try {
                val result = XhsReadingEngine.read(context, card, onProgress = { if (sequence == current) message = it })
                if (sequence == current) { article = result; message = "" }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (sequence == current) message = failure(error)
            } finally { if (sequence == current) loading = false }
        }
    }

    fun browserNavigation(view: WebView, payload: String, origin: android.net.Uri, mainFrame: Boolean) {
        if (!mainFrame || embeddedView !== view || XhsReadingEngine.controls(view) ||
            origin.scheme != "https" || origin.host !in setOf("www.xiaohongshu.com", "xiaohongshu.com")) return
        val value = runCatching { JSONObject(payload) }.getOrNull() ?: return
        when (value.optString("kind")) {
            "note" -> {
                val id = value.optString("id")
                if (!Regex("[a-zA-Z0-9]{12,40}").matches(id)) return
                showWebPreview = false
                readNote(XhsCard(id, value.optString("token").take(512),
                    value.optString("title").take(200).ifBlank { "小红书笔记" },
                    value.optString("author").take(120),
                    value.optString("source").takeIf {
                        it in setOf("pc_feed", "pc_search", "pc_user", "pc_share", "pc_board")
                    } ?: "pc_feed"))
            }
            "search-start" -> {
                keyword = value.optString("keyword").take(64)
                message = "网页正在搜索…"
            }
            "search-ready" -> message = "搜索结果已就绪，可点开笔记阅读"
            "search-stalled" -> message = when (value.optString("reason")) {
                "login" -> "搜索需要登录，请在当前网页完成登录"
                "restricted" -> "搜索需要网站验证，请查看当前网页"
                else -> "搜索尚未完成，可从菜单查看读取诊断"
            }
        }
    }

    DisposableEffect(appBrowser, useEmbeddedBrowser) {
        // The Activity installs the JS bridge once; this actual settings route
        // must attach its handler too, not only the retired browser probe page.
        if (useEmbeddedBrowser) appBrowser?.setNavigationHandler(::browserNavigation)
        onDispose { if (useEmbeddedBrowser) appBrowser?.setNavigationHandler(null) }
    }

    fun nativeBrowserClient(): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return true
            if (request.isForMainFrame && !XhsReadingEngine.controls(view) && xhsBrowserIsNoteUrl(uri.toString())) {
                val id = uri.path.orEmpty().trimEnd('/').substringAfterLast('/')
                showWebPreview = false
                readNote(XhsCard(id, uri.getQueryParameter("xsec_token").orEmpty(), "小红书笔记", "",
                    uri.getQueryParameter("xsec_source").orEmpty().ifBlank { "pc_feed" }))
                return true
            }
            return uri.scheme != "https" ||
                uri.host !in setOf("www.xiaohongshu.com", "xiaohongshu.com")
        }
        override fun onReceivedError(
            view: WebView?, request: WebResourceRequest?, error: WebResourceError?,
        ) {
            if (request?.isForMainFrame == true) {
                webProblem = "内置网页加载失败：${error?.description?.toString().orEmpty()}"
                if (!webReady) webReady = true
            }
        }
        override fun onPageFinished(view: WebView?, url: String?) {
            if (!webReady) webReady = true
            if (view != null && android.net.Uri.parse(url.orEmpty()).host in
                setOf("www.xiaohongshu.com", "xiaohongshu.com")) {
                val script = listOf("xhs-reader.js", "xhs-browser-route.js").joinToString("\n") {
                    context.assets.open(it).bufferedReader().use { reader -> reader.readText() }
                }
                view.evaluateJavascript(script, null)
            }
        }
    }

    fun startNativeReadTest() {
        if (smokeRunning) return
        task?.cancel()
        val current = ++sequence
        selected = null
        article = null
        cards = emptyList()
        loading = true
        smokeRunning = true
        showWebPreview = true
        message = "第 1 / 2 步：在当前内置网页搜索真实笔记…"
        task = scope.launch {
            // Check home and search independently. A blocked search is NOT
            // evidence that the character cannot read real home-feed posts.
            val result = try {
                withTimeout(150_000L) {
                    val homeReport = try {
                        message = "第 1 / 2 步：验证首页推荐与真实笔记正文…"
                        val home = XhsReadingEngine.list(context, "",
                            onProgress = { if (current == sequence) message = "首页 · $it" },
                            localOnly = true, forceRefresh = true)
                        if (current != sequence) return@withTimeout ""
                        cards = home
                        val chosen = home.firstOrNull { it.provider == "webview" }
                            ?: error("首页没有可打开的笔记")
                        val article = XhsReadingEngine.read(context, chosen,
                            onProgress = { if (current == sequence) message = "首页正文 · $it" },
                            localOnly = true)
                        require(article.body.isNotBlank() || article.images.isNotEmpty()) {
                            "首页笔记没有可验证的图文"
                        }
                        "首页列表：${home.size}篇候选；实际读取1篇，正文${article.body.length}字、图片链接${article.images.size}张。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        "首页未通过：${error.message.orEmpty().take(130)}"
                    }
                    if (current != sequence) return@withTimeout ""
                    message = "$homeReport\n第 2 / 2 步：验证关键词搜索…"
                    val searchReport = try {
                        val result = XhsReadingEngine.list(context, keyword.trim().ifBlank { "猫咪" },
                            onProgress = { if (current == sequence) message = "$homeReport\n搜索 · $it" },
                            localOnly = true, forceRefresh = true)
                        require(result.isNotEmpty()) { "网页没有返回可确认的搜索笔记" }
                        if (current == sequence) cards = result
                        val opened = XhsReadingEngine.read(context, result.first(),
                            onProgress = { if (current == sequence) message = "搜索正文 · $it" },
                            localOnly = true, forceRefresh = true)
                        val pixels = opened.images.firstOrNull()?.let {
                            XhsImageLoader.bitmap(it.url).also { bitmap -> bitmap.recycle() }
                            true
                        } ?: false
                        "搜索通过：${result.size} 篇候选；实际打开《${opened.title.take(30)}》，" +
                            "正文${opened.body.length}字、图片链接${opened.images.size}张" +
                            if (pixels) "，首张图片下载成功" else ""
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        "搜索未通过：${error.message.orEmpty().take(180)}"
                    }
                    "$homeReport\n$searchReport"
                }
            } catch (error: TimeoutCancellationException) {
                "检测总时间超过 150 秒。\n${message.take(240)}\n可从菜单查看读取诊断。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                "检测中断：${error.message.orEmpty().take(180)}，未切换 MCP。"
            }
            if (current == sequence) {
                smokeResult = result
                smokeRunning = false
                loading = false
                message = result
            }
        }
    }

    fun back() {
        task?.cancel(); visionTask?.cancel()
        sequence++
        if (selected != null) {
            if (initialCard != null && cards.isEmpty()) { onBack(); return }
            selected = null
            article = null
            loading = false
            message = if (cards.isEmpty()) "暂无列表" else "已获取 ${cards.size} 篇笔记"
        } else onBack()
    }

    BackHandler { back() }
    LaunchedEffect(webReady) {
        // When launched from Settings we wait for the embedded page to start
        // loading before asking it for search data. When nested over the
        // existing browser, reuse the supplied cards instead.
        if (useEmbeddedBrowser && !webReady) return@LaunchedEffect
        if (initialCard != null) readNote(initialCard)
        else if (initialCards.isNotEmpty()) {
            cards = initialCards
            loading = false
            message = "网页已经找到 ${initialCards.size} 篇真实笔记（无需重新搜索）"
        } else if (smokeRequested && !smokeStarted) {
            smokeStarted = true
            startNativeReadTest()
        } else if (onSearchInBrowser != null) {
            if (initialLoadError.isBlank())
                message = "可以搜索笔记，实际结果会显示在这里"
        } else if (!smokeStarted) {
            if (!useEmbeddedBrowser || !showWebPreview || initialKeyword.isNotBlank()) {
                loadList(initialKeyword)
            } else {
                // Browsing is the default. Do not hijack the page with an
                // unsolicited parser navigation merely to fill a duplicate
                // native list that the user has not opened.
                message = "网页已就绪；需要提取内容时可从菜单打开简洁图文阅读"
            }
        }
    }
    LaunchedEffect(useEmbeddedBrowser, webReady, smokeRequested) {
        if (useEmbeddedBrowser && !webReady && smokeRequested) {
            delay(18_000)
            if (!webReady && !smokeStarted) {
                smokeStarted = true
                smokeResult = "内置小红书网页没有在 18 秒内完成主文档加载。" +
                    "请检查网页预览中的网络、登录或验证提示；未调用 MCP。"
                message = smokeResult
            }
        }
    }
    DisposableEffect(Unit) { onDispose { task?.cancel(); visionTask?.cancel() } }

    if (shareVisible && article != null) {
        XhsShareToRoleDialog(
            preview = article?.title.orEmpty(),
            isXhs = true,
            onDismiss = { shareVisible = false },
            onSelect = share@{ chat ->
                val openedArticle = article ?: return@share
                val openedCard = selected ?: return@share
                if (shareSending) return@share
                shareVisible = false
                shareSending = true
                message = "正在整理真实图文，准备发给${chat.title}…"
                scope.launch {
                    try {
                        val imageReading = if (openedArticle.images.isEmpty()) "" else {
                            val reading = visionText.takeIf { it.isNotBlank() } ?: run {
                                val result = withTimeoutOrNull(30_000L) {
                                    VisionModelService.describeXhsImages(
                                        context, openedArticle.images.map { it.url }, openedArticle.body)
                                }
                                result?.getOrNull().orEmpty()
                            }
                            if (reading.isBlank()) "本帖有${openedArticle.images.size}张图片，但图片内容尚未识别成功，请勿当作已看见。"
                            else "图片理解（模型识别，未必准确，最多前6张）：\n" + reading.take(6000)
                        }
                        val payload = encodeQqXhsSharedNote(QqXhsSharedNote(
                            title = openedArticle.title.ifBlank { openedCard.title },
                            url = openedCard.url(),
                            author = openedArticle.author.ifBlank { openedCard.author },
                            coverUrl = openedArticle.images.firstOrNull()?.url ?: openedCard.coverUrl,
                            body = openedArticle.body,
                            visualReading = imageReading.takeIf { it.startsWith("图片理解（") }
                                ?.substringAfter("：\n").orEmpty(),
                            comments = openedArticle.comments,
                            verified = true,
                        ))
                        MigratedDomainStores.chat.sendUserMessage(chat.id, payload)
                        message = "已发给${chat.title}，到私聊中查看。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        message = "分享没有发送成功：${error.message.orEmpty().take(150)}"
                    } finally {
                        shareSending = false
                    }
                }
            },
        )
    }

    if (smokeResult.isNotBlank()) AlertDialog(onDismissRequest = { smokeResult = "" },
        title = { Text("内置阅读测试结果") },
        text = { Text(smokeResult) },
        confirmButton = { TextButton(onClick = { smokeResult = "" }) { Text("知道了") } })

    if (diagnosticVisible) AlertDialog(onDismissRequest = { diagnosticVisible = false },
        title = { Text(if (showTechnicalDiagnostic) "技术诊断" else "网页读取状态") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(if (showTechnicalDiagnostic)
                    XhsReadingEngine.lastDiagnostic(context).take(3500)
                    else XhsReadingEngine.lastDiagnosticSummary(context),
                    style = if (showTechnicalDiagnostic)
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            lineHeight = 18.sp)
                        else MaterialTheme.typography.bodyMedium,
                )
                if (!showTechnicalDiagnostic) {
                    Text("首页阅读成功与关键词搜索成功是两回事；如果搜索停在首页，这里不会拿首页笔记冒充搜索结果。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { showTechnicalDiagnostic = !showTechnicalDiagnostic }) {
                    Text(if (showTechnicalDiagnostic) "返回简要诊断" else "展开完整技术信息")
                }
            }
        },
        confirmButton = { TextButton(onClick = {
            diagnosticVisible = false
            showTechnicalDiagnostic = false
        }) { Text("关闭") } })

    LuluCssScaffold(cssPage = if (initialShowWebsite) "Browser" else "NoteReader", modifier = Modifier.imePadding(), topBar = {
        LuluCssTopAppBar(
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(if (selected == null) "小红书 · 探索" else "小红书 · 笔记",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(if (showWebPreview) "已登录网页 · 同一阅读会话" else "简洁阅读 · 仅展示实际提取内容",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            navigationIcon = {
                IconButton(onClick = { back() }) {
                    Icon(Icons.Outlined.ArrowBack, contentDescription = "返回列表")
                }
            },
            actions = {
                if (selected != null && article != null) {
                    TextButton(onClick = { shareVisible = true }, enabled = !shareSending) {
                        Text(if (shareSending) "发送中…" else "发给角色")
                    }
                }
                Box {
                    IconButton(onClick = { readerMenuExpanded = true }) {
                        Icon(Icons.Outlined.MoreVert, contentDescription = "阅读工具")
                    }
                    DropdownMenu(expanded = readerMenuExpanded,
                        onDismissRequest = { readerMenuExpanded = false }) {
                        if (useEmbeddedBrowser) {
                            DropdownMenuItem(text = { Text("网页浏览") }, onClick = {
                                readerMenuExpanded = false; showWebPreview = true
                            })
                            DropdownMenuItem(text = { Text("简洁图文阅读") }, onClick = {
                                readerMenuExpanded = false; showWebPreview = false
                                if (selected == null && cards.isEmpty() && !loading) loadList(keyword)
                            })
                            DropdownMenuItem(text = { Text("刷新首页") }, onClick = {
                                readerMenuExpanded = false; keyword = ""; loadList("")
                                showWebPreview = true
                            })
                            DropdownMenuItem(text = { Text("真实读帖测试") }, onClick = {
                                readerMenuExpanded = false; startNativeReadTest()
                            })
                        }
                        if (selected != null && !loading) {
                            DropdownMenuItem(text = { Text("重试读取正文") }, onClick = {
                                readerMenuExpanded = false; selected?.let { readNote(it) }
                            })
                        }
                        DropdownMenuItem(text = { Text("读取诊断") }, onClick = {
                            readerMenuExpanded = false; diagnosticVisible = true
                        })
                    }
                }
            },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .then(if (useEmbeddedBrowser && showWebPreview) Modifier else Modifier.padding(horizontal = 12.dp)),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val target = selected
            if (!useEmbeddedBrowser || !showWebPreview) {
            if (target == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(keyword, { keyword = it.take(64) },
                        modifier = Modifier.weight(1f), singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                        placeholder = { Text("搜索你感兴趣的笔记") })
                    Button(onClick = { loadList(keyword) }, enabled = !loading,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.height(56.dp)) { Text("搜索") }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (keyword.isBlank()) "为你推荐" else "搜索与发现",
                        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = { keyword = ""; loadList("") }, enabled = !loading) {
                        Text("刷新首页")
                    }
                }
            } else {
                Surface(color = Color(0xFFFFF7F5), shape = RoundedCornerShape(19.dp),
                    border = BorderStroke(1.dp, Color(0xFFF4E9E7))) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("● RED NOTE  /  小红书", color = Color(0xFFE7535B),
                            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        Text(article?.title ?: target.title,
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        val author = article?.author ?: target.author
                        Text(buildString {
                            append(if (author.isNotBlank()) "@$author" else "小红书原帖")
                            if (article?.body?.isNotBlank() == true) append("   ·   已提取正文")
                            else if (article?.images?.isNotEmpty() == true) append("   ·   已获取图片链接")
                            else append("   ·   等待阅读")
                        }, style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (useEmbeddedBrowser) {
                    TextButton(onClick = {
                        showWebPreview = true
                        embeddedView?.loadUrl(target.url())
                        message = "已在本页内置网页区域打开原文，可随时返回简洁阅读"
                    }) { Text("在本页查看原网页") }
                }
                val content = article
                if (content?.images?.isNotEmpty() == true) {
                    TextButton(enabled = !visionLoading, onClick = {
                        val current = sequence
                        visionLoading = true
                        visionTask = scope.launch {
                            val result = VisionModelService.describeXhsImages(context, content.images.map { it.url }, content.body)
                            if (sequence == current) {
                                visionText = result.getOrNull().orEmpty()
                                message = result.exceptionOrNull()?.message.orEmpty()
                                visionLoading = false
                            }
                        }
                    }) { Text(if (visionLoading) "正在识图…" else "识别图片（前${minOf(6, content.images.size)}张）") }
                }
                if (!loading && article == null) TextButton(onClick = { readNote(target) }) { Text("重试读取") }
            }
            }
            // In simplified reading, park the Activity-owned browser instead
            // of displaying the SAME site as a distracting second mini-page.
            // It remains attached for truthful extraction/navigation.
            if (useEmbeddedBrowser && (showWebPreview || appBrowser == null)) {
                AndroidView(
                    modifier = if (showWebPreview) Modifier.fillMaxWidth().weight(1f)
                        else Modifier.fillMaxWidth().height(180.dp),
                    factory = { ctx ->
                        val existing = appBrowser?.reuse()
                        if (existing != null) {
                            // A route change does not create another browser or
                            // wipe a real logged-in SPA document. Replace only
                            // screen callbacks, which held old Compose state.
                            existing.webViewClient = nativeBrowserClient()
                            embeddedView = existing
                            XhsReadingEngine.attachBrowser(existing)
                            webReady = true
                            existing
                        } else WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            val chromeVersion = Regex("Chrome/([0-9.]+)").find(
                                WebSettings.getDefaultUserAgent(ctx))?.groupValues?.get(1) ?: "120.0.0.0"
                            settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) " +
                                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVersion Safari/537.36"
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                                runCatching {
                                    val brands = listOf("Chromium", "Google Chrome").map { brand ->
                                        UserAgentMetadata.BrandVersion.Builder().setBrand(brand)
                                            .setMajorVersion(chromeVersion.substringBefore('.'))
                                            .setFullVersion(chromeVersion).build()
                                    }
                                    WebSettingsCompat.setUserAgentMetadata(settings,
                                        UserAgentMetadata.Builder().setPlatform("Linux").setMobile(false)
                                            .setBrandVersionList(brands).build())
                                }
                            }
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                val script = listOf("xhs-reader.js", "xhs-browser-route.js").joinToString("\n") {
                                    ctx.assets.open(it).bufferedReader().use { reader -> reader.readText() }
                                }
                                WebViewCompat.addDocumentStartJavaScript(this, script,
                                    setOf("https://www.xiaohongshu.com", "https://xiaohongshu.com"))
                            }
                            if (appBrowser == null && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                WebViewCompat.addWebMessageListener(this, "luluXhsNavigation",
                                    setOf("https://www.xiaohongshu.com", "https://xiaohongshu.com")) {
                                        view, value, origin, mainFrame, _ ->
                                    browserNavigation(view, value.data.orEmpty(), origin, mainFrame)
                                }
                            }
                            webViewClient = nativeBrowserClient()
                            embeddedView = this
                            XhsReadingEngine.attachBrowser(this)
                            loadUrl("https://www.xiaohongshu.com/explore")
                        }.also { appBrowser?.adopt(it) }
                    },
                    onRelease = { view ->
                        if (embeddedView === view) embeddedView = null
                        // The current screen may leave while the Activity and
                        // its browser session keep living. Release old Compose
                        // callbacks, but don't destroy cookies or the SPA.
                        view.webViewClient = WebViewClient()
                        if (appBrowser != null) appBrowser.park(view)
                        else {
                            XhsReadingEngine.detachBrowser(view)
                            view.stopLoading()
                            view.destroy()
                        }
                    },
                )
                if (webProblem.isNotBlank()) Text(webProblem,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2)

            }
            if (message.isNotBlank() && (!showWebPreview || !useEmbeddedBrowser ||
                message.contains("失败") || message.contains("超时") || smokeRunning)) {
                Text(message.take(165), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
            }
            // Always expose the real state. Not every failure contains the
            // literal "超时": a login prompt, unrendered search page or
            // unknown parser can otherwise hide the only useful diagnostics.

            if (loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = {
                    task?.cancel(); sequence++; loading = false; message = "已停止读取"
                }) { Text("停止") }
            }
            if (!useEmbeddedBrowser || !showWebPreview) {
            if (target != null) {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 22.dp)) {
                    if (article?.body?.isNotBlank() == true) item {
                        Surface(shape = RoundedCornerShape(17.dp), color = Color.White,
                            border = BorderStroke(1.dp, Color(0xFFF2ECEB))) {
                            Column(Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("笔记正文", color = Color(0xFFE7535B),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold)
                                Text(article?.body.orEmpty(), style = MaterialTheme.typography.bodyLarge,
                                    lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified)
                            }
                        }
                    }
                    items(article?.images.orEmpty(), key = { it.url }) { photo -> XhsNoteImage(photo) }
                    val loadedComments = article?.comments.orEmpty()
                    if (loadedComments.isNotEmpty()) {
                        item {
                            HorizontalDivider()
                            Text("已加载的评论 · ${loadedComments.size} 条",
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text("只展示这次打开笔记时网页实际加载的部分评论，不代表完整评论区。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(loadedComments) { comment ->
                            Surface(shape = RoundedCornerShape(15.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                Text(comment, modifier = Modifier.fillMaxWidth().padding(13.dp),
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (visionText.isNotBlank()) item {
                        HorizontalDivider()
                        Text("图片理解 · 模型识别内容", style = MaterialTheme.typography.titleSmall)
                        Text(visionText, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            } else {
                LazyColumn(Modifier.weight(1f), state = listState,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 20.dp)) {
                    if (cards.isNotEmpty()) item {
                        Text("已找到 ${cards.size} 篇笔记",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(cards.chunked(2), key = { it.first().id }) { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()) {
                            pair.forEach { card ->
                                XhsNoteTile(card, Modifier.weight(1f), onClick = { readNote(card) })
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            }
        }
    }
}


@Composable
private fun XhsNoteTile(card: XhsCard, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ElevatedCard(modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = Color.White),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            XhsNoteCover(card.coverUrl)
            Column(Modifier.fillMaxWidth().padding(start = 11.dp, end = 11.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(card.title, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
                HorizontalDivider(color = Color(0xFFF4EEEE))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(card.author.ifBlank { "小红书笔记" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f))
                    Text(if (card.provider != "webview" && card.token.isBlank()) "预览" else "阅读 ›",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFE7535B), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun XhsNoteCover(url: String) {
    val bitmap by produceState<Bitmap?>(null, url) {
        value = if (url.isBlank()) null
                else runCatching { XhsImageLoader.bitmap(url) }
                    .getOrNull()
    }
    val image = bitmap
    if (image != null && image.height > 0 && image.width > 0) {
        Image(image.asImageBitmap(), contentDescription = "笔记封面",
            modifier = Modifier.fillMaxWidth().height(130.dp),
            contentScale = ContentScale.Crop)
    } else {
        Box(Modifier.fillMaxWidth().height(145.dp)
            .background(Brush.linearGradient(listOf(Color(0xFFFFDDE0), Color(0xFFFFF4E8)))),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text("小", style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Black, color = Color(0xFFE7535B))
                Text("RED NOTE", style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFB66D75))
            }
        }
    }
}
@Composable
private fun XhsNoteImage(photo: XhsImage) {
    var failure by remember(photo.url) { mutableStateOf("") }
    var retry by remember(photo.url) { mutableIntStateOf(0) }
    val bitmap by produceState<Bitmap?>(null, photo.url, retry) {
        value = null
        failure = ""
        runCatching { XhsImageLoader.bitmap(photo.url) }
            .onFailure { if (it is CancellationException) throw it }.fold({ value = it }, { failure = it.message.orEmpty() })
    }
    val image = bitmap
    if (image != null) {
        Image(image.asImageBitmap(), contentDescription = "笔记图片",
            modifier = Modifier.fillMaxWidth().aspectRatio(image.width.toFloat() / image.height), contentScale = ContentScale.Fit)
    } else if (failure.isNotBlank()) {
        TextButton(onClick = { retry++ }) { Text("图片加载失败 · 重试") }
    } else {
        Box(Modifier.fillMaxWidth().height(180.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    }
}
