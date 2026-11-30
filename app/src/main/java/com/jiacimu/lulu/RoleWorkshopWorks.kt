package com.jiacimu.lulu

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.jiacimu.lulu.data.CharacterLifeStore
import com.jiacimu.lulu.data.WorkshopHtmlWorks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** All markup is rebuilt by the static allowlist, with a second independent WebView barrier. */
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
                    settings.javaScriptEnabled = false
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

@Composable
internal fun RoleWorkshopWorks(roleId: String, publishedOnly: Boolean, modifier: Modifier = Modifier) {
    val states by CharacterLifeStore.states.collectAsState()
    val works = remember(roleId, states, publishedOnly) {
        WorkshopHtmlWorks.visible(CharacterLifeStore.state(roleId), publishedOnly)
    }
    var openId by rememberSaveable(roleId, publishedOnly) { mutableStateOf("") }
    var reviewOpen by rememberSaveable(roleId, publishedOnly) { mutableStateOf(false) }
    var removeId by rememberSaveable(roleId, publishedOnly) { mutableStateOf("") }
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
    val removing = works.firstOrNull { it.optString("id") == removeId }
    BackHandler(enabled = focused != null) { openId = "" }
    if (reviewOpen && !publishedOnly) {
        RoleWorkshopReview(roleId, onBack = { reviewOpen = false }, modifier = modifier)
        return
    }
    if (focused != null) {
        Column(modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp)) {
            TextButton(onClick = { openId = "" }) { Text("全部作品") }
            Text(focused.optString("title"), fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Text(if (publishedOnly) "赠送版本 v${focused.optInt("version")}" else
                "草稿 v${focused.optInt("version")} · " + if (focused.optInt("published") > 0) "已赠 v${focused.optInt("published")}" else "未赠送",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            WorkshopHtmlPreview(focused.optString("html"), Modifier.fillMaxWidth().weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    runCatching { WorkshopHtmlWorks.document(focused.optString("html")) }
                        .onSuccess { document -> pendingExport = document; export.launch("作品-${focused.optString("id").take(8)}.html") }
                        .onFailure { error = it.message ?: "作品不可导出" }
                }) { Text("保存 HTML") }
                TextButton(onClick = { removeId = focused.optString("id") }) {
                    Text(if (publishedOnly) "撤下赠送版本" else "归档作品")
                }
            }
        }
    } else {
        LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                RolePhoneHeading(if (publishedOnly) "送给我的作品" else "创造工坊",
                    "${works.size} 件${if (publishedOnly) "已赠送作品" else "角色创作"} · 离线安全预览")
                if (!publishedOnly) TextButton(onClick = { reviewOpen = true }) { Text("工具与经验 · 来源核查") }
            }
            if (works.isEmpty()) item {
                RolePhoneEmpty(Icons.Outlined.Description, "还没有作品",
                    if (publishedOnly) "角色真正赠送的作品会留在这里。" else "角色自己创作的HTML草稿会留在这里。")
            }
            items(works, key = { it.optString("id") }) { work ->
                Surface(onClick = { openId = work.optString("id") }, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("HTML 作品  ·  v${work.optInt("version")}", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(work.optString("title"), fontSize = 20.sp, fontWeight = FontWeight.Medium)
                        Text(if (publishedOnly) "点击打开" else
                            if (work.optInt("published") > 0) "已赠送 v${work.optInt("published")}" else "仅草稿",
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (removing != null) AlertDialog(
        onDismissRequest = { removeId = "" },
        title = { Text(if (publishedOnly) "撤下此作品？" else "归档此作品？") },
        text = { Text("不会重写过去的送达记录；归档会同时撤下赠送版本。") },
        confirmButton = { TextButton(onClick = {
            val id = removeId
            removeId = ""
            scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching {
                    CharacterLifeStore.executeWorkshop(roleId, JSONObject()
                        .put("op", if (publishedOnly) "work_unpublish" else "work_retire").put("id",id))
                } }
                if (result.isSuccess) openId = "" else error = result.exceptionOrNull()?.message ?: "操作失败"
            }
        }) { Text("确认") } },
        dismissButton = { TextButton(onClick = { removeId = "" }) { Text("取消") } },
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
    val states by CharacterLifeStore.states.collectAsState()
    val work = remember(roleId, ref, states) { WorkshopHtmlWorks.published(CharacterLifeStore.state(roleId), ref) }
    var opened by remember(roleId, ref) { mutableStateOf(false) }
    Surface(modifier = modifier.widthIn(max = 280.dp).combinedClickable(
        onClick = { if (work != null) opened = true }, onLongClick = onLongClick),
        shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("给你的作品", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(work?.optString("title") ?: "作品已撤下、更新或不可用", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            if (work != null) Text("点击预览 · v${ref.version}", fontSize = 12.sp)
        }
    }
    if (opened && work != null) AlertDialog(
        onDismissRequest = { opened = false },
        title = { Text(work.optString("title")) },
        text = { WorkshopHtmlPreview(work.optString("html"), Modifier.fillMaxWidth().height(420.dp)) },
        confirmButton = { TextButton(onClick = { opened = false }) { Text("关闭") } },
    )
}

@Composable
internal fun PublishedWorkshopScreen(roleId: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        MigratedChatTopBar(title = "作品集", onBack = onBack)
        RoleWorkshopWorks(roleId, publishedOnly = true, modifier = Modifier.weight(1f))
    }
}
