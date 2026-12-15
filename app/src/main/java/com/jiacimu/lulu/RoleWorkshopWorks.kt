package com.jiacimu.lulu

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.CharacterLifeStore
import com.jiacimu.lulu.data.WorkshopHtmlWorks
import com.jiacimu.lulu.data.parentConversationId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** Preview inline interactions with network, local resources and navigation disabled. */
@Composable
internal fun WorkshopHtmlPreview(html: String, modifier: Modifier = Modifier) {
    val document = remember(html) { runCatching { WorkshopHtmlWorks.document(html) }.getOrNull() }
    if (document == null) {
        Text("作品格式无效，未加载。", modifier = modifier.padding(16.dp))
        return
    }
    key(document) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    layoutParams = android.view.ViewGroup.LayoutParams(-1, -1)
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = true
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.blockNetworkImage = true
                    settings.setSupportMultipleWindows(false)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                            WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    loadDataWithBaseURL(null, document, "text/html", "UTF-8", null)
                }
            },
            onRelease = { view -> view.stopLoading(); view.destroy() },
            update = {},
        )
    }
}

/** Dedicated edge-to-edge full-screen viewer for interactive HTML works and gifts. */
@Composable
internal fun FullScreenWorkshopViewer(
    html: String,
    onDismiss: () -> Unit,
    onExport: (() -> Unit)? = null,
    onArchive: (() -> Unit)? = null,
    archiveLabel: String = "归档作品",
    title: String = "工坊作品",
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val paperBg = Color(0xFFFAF7F2)
    val inkColor = Color(0xFF2B2623)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(Modifier.fillMaxSize().background(paperBg).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.ArrowBack, contentDescription = "返回", tint = inkColor)
                }
                Text(
                    title,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    color = inkColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (onExport != null || onArchive != null) {
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Outlined.MoreHoriz, contentDescription = "更多", tint = inkColor)
                        }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            if (onExport != null) {
                                DropdownMenuItem(
                                    text = { Text("保存 HTML") },
                                    onClick = { menuExpanded = false; onExport() },
                                )
                            }
                            if (onArchive != null) {
                                DropdownMenuItem(
                                    text = { Text(archiveLabel) },
                                    onClick = { menuExpanded = false; onArchive() },
                                )
                            }
                        }
                    }
                } else {
                    Spacer(Modifier.size(48.dp))
                }
            }
            HorizontalDivider(color = inkColor.copy(alpha = .10f))
            // The work's CSS viewport starts below the controls. Author taps at
            // the top edge and content at the bottom are not behind system bars.
            WorkshopHtmlPreview(html, Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
internal fun RoleWorkshopWorks(roleId: String, publishedOnly: Boolean, modifier: Modifier = Modifier) {
    val states by CharacterLifeStore.states.collectAsState()
    val works = remember(roleId, states, publishedOnly) {
        WorkshopHtmlWorks.visible(CharacterLifeStore.state(roleId), publishedOnly)
    }
    val conversations by MigratedDomainStores.chat.conversations.collectAsState()
    val delivered = mutableSetOf<WorkshopHtmlWorks.GiftRef>()
    conversations.filter { it.characterId == roleId && it.groupChat == null &&
        it.parentConversationId == null && !it.id.endsWith("-study-focus") }.forEach { room ->
        key(room.id) {
            val messages by MigratedDomainStores.chat.messages(room.id).collectAsState()
            delivered += WorkshopHtmlWorks.deliveredCards(roleId, messages)
        }
    }
    var openId by rememberSaveable(roleId, publishedOnly) { mutableStateOf("") }
    var reviewOpen by rememberSaveable(roleId, publishedOnly) { mutableStateOf(false) }
    // Never restore a destructive confirmation from an ID after leaving this viewer.
    var pendingRemoval by remember(roleId, publishedOnly) { mutableStateOf<WorkshopHtmlWorks.Removal?>(null) }
    var error by remember(roleId) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var pendingExport by rememberSaveable(roleId, publishedOnly) { mutableStateOf("") }
    var exportDone by remember(roleId) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val document = pendingExport
        pendingExport = ""
        if (uri != null && document.isNotBlank()) scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                requireNotNull(context.contentResolver.openOutputStream(uri, "w")) { "无法写入选定文件" }
                    .use { it.write(document.toByteArray(Charsets.UTF_8)) }
            } }
            if (result.isSuccess) exportDone = true else error = result.exceptionOrNull()?.message ?: "保存失败"
        }
    }
    val focused = works.firstOrNull { it.optString("id") == openId }
    BackHandler(enabled = focused != null) { openId = "" }
    if (reviewOpen && !publishedOnly) {
        RoleWorkshopReview(roleId, onBack = { reviewOpen = false }, modifier = modifier)
        return
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            RolePhoneHeading(if (publishedOnly) "送给我的作品" else "创造工坊",
                "${works.size} 件${if (publishedOnly) "已发布作品" else "角色创作"} · 点击全屏打开")
            if (!publishedOnly) TextButton(onClick = { reviewOpen = true }) { Text("工具与经验 · 来源核查") }
        }
        if (works.isEmpty()) item {
            RolePhoneEmpty(Icons.Outlined.Description, "还没有作品",
                if (publishedOnly) "角色赠送的作品会留在这里。" else "角色在创造工坊打磨的草稿与送出的作品都会留在这里。")
        }
        items(works, key = { it.optString("id") }) { work ->
            Surface(onClick = { openId = work.optString("id") }, modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("互动作品  ·  v${work.optInt("version")}", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(work.optString("title"), fontSize = 20.sp, fontWeight = FontWeight.Medium)
                    if (!publishedOnly) {
                        val modified = WorkshopHtmlWorks.formatDraftModificationTime(work.optString("updatedAt"))
                        Text("最后修改：${modified ?: "未记录"}", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val publishedVersion = work.optInt("published")
                    val sent = WorkshopHtmlWorks.GiftRef(work.optString("id"), publishedVersion) in delivered
                    Text(when {
                        publishedVersion <= 0 -> "草稿 · 未发送"
                        publishedVersion < work.optInt("version") ->
                            "当前版本是草稿 · ${if (sent) "已送出旧版 v$publishedVersion" else "旧版 v$publishedVersion 已发布但未送达"}"
                        sent -> "已送出 v$publishedVersion · 点开全屏体验"
                        else -> "已发布 v$publishedVersion · 私聊尚未送达"
                    },
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (focused != null) {
        FullScreenWorkshopViewer(
            html = focused.optString("html"),
            title = focused.optString("title"),
            onDismiss = { openId = "" },
            onExport = {
                runCatching { WorkshopHtmlWorks.exportDocument(focused.optString("html")) }
                    .onSuccess { document -> pendingExport = document; export.launch("作品-${focused.optString("id").take(8)}.html") }
                    .onFailure { error = it.message ?: "作品不可导出" }
            },
            onArchive = { pendingRemoval = WorkshopHtmlWorks.Removal(roleId, publishedOnly, focused) },
            archiveLabel = if (publishedOnly) "撤下赠送版本" else "归档作品",
        )
    }
    val removing = pendingRemoval
    if (removing != null) AlertDialog(
        onDismissRequest = { pendingRemoval = null },
        title = { Text(if (removing.publishedOnly) "撤下作品 v${removing.version}？" else "归档作品 v${removing.version}？") },
        text = { Text("不会重写过去的送达记录；归档会同时撤下赠送版本。") },
        confirmButton = { TextButton(onClick = {
            if (pendingRemoval !== removing) return@TextButton
            pendingRemoval = null
            scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching {
                    CharacterLifeStore.confirmWorkshopRemoval(roleId, removing)
                } }
                if (result.isFailure) error = result.exceptionOrNull()?.message ?: "操作失败"
                else if (openId == removing.id) openId = ""
            }
        }) { Text("确认") } },
        dismissButton = { TextButton(onClick = { pendingRemoval = null }) { Text("取消") } },
    )
    if (exportDone) AlertDialog(onDismissRequest = { exportDone = false },
        title = { Text("HTML 已保存") }, text = { Text("已写入你刚才选定的文件。") },
        confirmButton = { TextButton(onClick = { exportDone = false }) { Text("完成") } })
    if (error.isNotBlank()) AlertDialog(onDismissRequest = { error = "" },
        title = { Text("未完成") }, text = { Text(error) },
        confirmButton = { TextButton(onClick = { error = "" }) { Text("关闭") } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WorkshopGiftCard(roleId: String, ref: WorkshopHtmlWorks.GiftRef, modifier: Modifier = Modifier,
    onLongClick: () -> Unit = {}) {
    androidx.compose.runtime.DisposableEffect(roleId) {
        CharacterLifeStore.subscribeGiftView(roleId)
        onDispose { CharacterLifeStore.unsubscribeGiftView(roleId) }
    }
    val publications by CharacterLifeStore.giftViews.collectAsState()
    val view = publications[roleId]
    val token = view?.instances?.get(ref)
    val work = remember(roleId, ref, view?.raw, token) {
        view?.takeIf { token != null }?.let { runCatching { WorkshopHtmlWorks.published(org.json.JSONObject(it.raw), ref) }.getOrNull() }
    }
    var opened by remember(roleId, ref) { mutableStateOf<Any?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingExport by remember(roleId, ref) { mutableStateOf("") }
    var exportNotice by remember(roleId, ref) { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val document = pendingExport
        pendingExport = ""
        if (uri != null && document.isNotBlank()) scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                requireNotNull(context.contentResolver.openOutputStream(uri, "w")) { "无法写入选定文件" }
                    .use { it.write(document.toByteArray(Charsets.UTF_8)) }
            } }
            exportNotice = if (result.isSuccess) "HTML 已保存到你选定的文件。" else (result.exceptionOrNull()?.message ?: "保存失败")
        }
    }
    val paper = Color(0xFFF9F3E9)
    val ink = Color(0xFF44382F)
    val accent = Color(0xFF85715A)
    Surface(
        modifier = modifier.widthIn(max = 272.dp).combinedClickable(
            onClick = { if (token != null && CharacterLifeStore.giftViews.value[roleId]?.instances?.get(ref) === token) opened = token }, onLongClick = onLongClick),
        shape = RoundedCornerShape(18.dp), color = paper,
        border = BorderStroke(1.dp, Color(0xFFE5D9C8)),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(34.dp).background(Color(0xFFEDE1D0), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Description, contentDescription = null,
                        tint = accent, modifier = Modifier.size(18.dp))
                }
                Text("亲手做给你", fontSize = 12.sp, color = accent, fontWeight = FontWeight.Medium)
            }
            Text(work?.optString("title") ?: "这件作品暂不可打开",
                fontSize = 19.sp, lineHeight = 27.sp, color = ink, fontWeight = FontWeight.SemiBold)
            HorizontalDivider(color = Color(0xFFE5D9C8))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (work != null) "拆开礼物" else "作品已更新或撤下",
                    fontSize = 12.sp, color = accent, modifier = Modifier.weight(1f))
                if (work != null) Text("↗", fontSize = 16.sp, color = accent)
            }
        }
    }
    if (work != null && token != null && opened === token) {
        FullScreenWorkshopViewer(
            html = work.optString("html"),
            title = work.optString("title"),
            onDismiss = { opened = null },
            onExport = {
                runCatching { WorkshopHtmlWorks.exportDocument(work.optString("html")) }
                    .onSuccess { document -> pendingExport = document; export.launch("作品-${ref.id.take(8)}.html") }
                    .onFailure { exportNotice = it.message ?: "作品不可导出" }
            },
        )
    }
    if (exportNotice.isNotBlank()) AlertDialog(
        onDismissRequest = { exportNotice = "" },
        title = { Text("保存作品") },
        text = { Text(exportNotice) },
        confirmButton = { TextButton(onClick = { exportNotice = "" }) { Text("好的") } },
    )
}

@Composable
internal fun PublishedWorkshopScreen(roleId: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        MigratedChatTopBar(title = "创造工坊", onBack = onBack)
        RoleWorkshopWorks(roleId, publishedOnly = false, modifier = Modifier.weight(1f))
    }
}
