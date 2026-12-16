package com.jiacimu.lulu

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.ai.LuluForegroundInputCapture
import com.jiacimu.lulu.ai.OneShotPromptCapture
import com.jiacimu.lulu.ai.PromptWireTextProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOCAL_FOLDER = "Lulu"

@Composable
internal fun ForegroundInputCaptureDialog(
    target: OneShotPromptCapture.Target,
    onDismiss: () -> Unit,
) {
    val capture = LuluForegroundInputCapture.capture
    val state by capture.status.collectAsState()
    val progress by capture.progress.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(target) { mutableStateOf(false) }
    var confirmSave by remember(target) { mutableStateOf(false) }
    var saving by remember(target) { mutableStateOf(false) }
    var notice by remember(target) { mutableStateOf("") }
    val snapshot = if (state == OneShotPromptCapture.Status.Ready) capture.localSnapshot(target) else null

    fun dismiss() {
        if (saving) return
        if (preview) capture.clearFor(target)
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (preview) "仅本机 · 输入原文" else "下一次私聊输入诊断") },
        text = {
            Column {
                Text(
                    when (val status = state) {
                        OneShotPromptCapture.Status.Off ->
                            "默认关闭。开启后留在这里发一条新消息，只取第一笔实际写出的主模型文本。不会复制、上传或写入日志。"
                        OneShotPromptCapture.Status.Armed -> when (progress) {
                            OneShotPromptCapture.Progress.WaitingForOwnerSend ->
                                "已开启一次，还没收到从这段私聊发送的新消息。切走、退到后台或三分钟后自动失效。"
                            OneShotPromptCapture.Progress.OwnerSendStored ->
                                "已收到你在这段私聊发送的新消息，正在等这轮主模型请求。"
                            OneShotPromptCapture.Progress.MixedBatch ->
                                "这次与其他会话的未读消息被合到同一轮，按隐私要求没有采集原文。不会额外请求，仍等这段私聊单独生成。"
                            OneShotPromptCapture.Progress.MainRequestPrepared ->
                                "已找到与这条消息对应的主模型请求，正在整理发送内容。"
                            OneShotPromptCapture.Progress.WaitingForWrite ->
                                "主请求已到发送线路，还没完成本机写出。"
                            OneShotPromptCapture.Progress.NotWritten ->
                                "这次主请求未完成本机写出，没有可预览的原文。不会因抓取而重发。"
                        }
                        OneShotPromptCapture.Status.Ready ->
                            "原文可能含聊天、人设和记忆，也可能含你手动写入的私密内容。请自行检查。这里只是露露机写出的请求文本，不是供应商收到了什么的证明。"
                        is OneShotPromptCapture.Status.NotCaptured -> when (status.cause) {
                            PromptWireTextProjection.Reject.TOO_LARGE ->
                                "这笔文本超过 512 KiB，未保留任何正文；不会假装截取的是全量原文。"
                            PromptWireTextProjection.Reject.SENSITIVE_INLINE ->
                                "正文内检测到疑似认证信息或媒体数据，整笔未保留。"
                            PromptWireTextProjection.Reject.UNKNOWN_STRUCTURE ->
                                "这笔请求有不支持的结构，未保留不完整的正文。"
                            PromptWireTextProjection.Reject.NO_TEXT -> "这笔请求没有可保存的文字。"
                        }
                    },
                )
                if (preview && snapshot != null) {
                    Text(
                        (if (snapshot.attempt == PromptWireTextProjection.Attempt.REDUCED_RETRY_UPLOAD)
                            "这笔实际写出的是精简重试。" else "这是第一笔实际写出的主请求。") +
                            (if (snapshot.omittedMedia) " 图片等媒体未保存。" else ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val pages = remember(snapshot) { previewPages(snapshot) }
                    LazyColumn(Modifier.heightIn(max = 290.dp)) {
                        items(pages) { page -> Text(page, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (notice.isNotEmpty()) Text(notice, style = MaterialTheme.typography.bodySmall)
                if (Build.VERSION.SDK_INT < 29)
                    Text("此 Android 版本只支持本机临时预览，不支持安全保存到下载目录。",
                        style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            when (state) {
                OneShotPromptCapture.Status.Off, is OneShotPromptCapture.Status.NotCaptured ->
                    TextButton(onClick = {
                        if (LuluForegroundInputCapture.arm(target)) {
                            preview = false
                            notice = ""
                            onDismiss()
                        } else notice = "这段私聊已经关闭或换了角色，未开启。"
                    }) { Text("开启一次") }
                OneShotPromptCapture.Status.Armed -> TextButton(onClick = ::dismiss) { Text("回到私聊") }
                OneShotPromptCapture.Status.Ready -> {
                    if (!preview) TextButton(enabled = snapshot != null,
                        onClick = { preview = true }) { Text("预览原文") }
                    else if (Build.VERSION.SDK_INT >= 29)
                        TextButton(enabled = !saving && snapshot != null,
                            onClick = { confirmSave = true }) { Text("保存到本机") }
                }
            }
        },
        dismissButton = {
            if (state != OneShotPromptCapture.Status.Off)
                TextButton(enabled = !saving, onClick = { capture.clearFor(target); onDismiss() }) {
                    Text("清除暂存")
                }
            else TextButton(onClick = ::dismiss) { Text("关闭") }
        },
    )

    if (confirmSave && snapshot != null) {
        AlertDialog(
            onDismissRequest = { confirmSave = false },
            title = { Text("保存带有私密内容的原文？") },
            text = { Text("只保存到这台手机的「下载 › Lulu」。文件不会随暂存过期而消失，也不会自动发给任何人。之后如要分享，请先确认文件内容。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSave = false
                    saving = true
                    scope.launch {
                        try {
                            val ok = withContext(Dispatchers.IO) { saveLocalInputAudit(context, target, snapshot) }
                            notice = if (ok) "已保存到本机的「下载 › Lulu」。"
                                else "未保存；暂存可能已失效或本机不可写。"
                        } finally { saving = false }
                    }
                }) { Text("确认只存本机") }
            },
            dismissButton = { TextButton(onClick = { confirmSave = false }) { Text("取消") } },
        )
    }
}

/** Bound layout work; preserve every character and never split a surrogate pair. */
private fun previewPages(snapshot: PromptWireTextProjection.Snapshot): List<String> = buildList {
    for (part in snapshot.parts) {
        add("【" + part.role + "】")
        var start = 0
        while (start < part.plainText.length) {
            var end = minOf(start + 900, part.plainText.length)
            if (end < part.plainText.length && part.plainText[end - 1].isHighSurrogate()) end--
            add(part.plainText.substring(start, end))
            start = end
        }
    }
}

/** No ACTION_SEND/clipboard/document provider selection: the owner explicitly saves to local Downloads. */
internal fun saveLocalInputAudit(
    context: Context,
    target: OneShotPromptCapture.Target,
    snapshot: PromptWireTextProjection.Snapshot,
): Boolean {
    if (Build.VERSION.SDK_INT < 29) return false
    val capture = LuluForegroundInputCapture.capture
    if (!capture.stillHolds(target, snapshot)) return false
    val resolver = context.contentResolver
    val fileLabel = "露露机输入原文-" + java.util.UUID.randomUUID().toString().take(8) + ".txt"
    val newUri = runCatching {
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileLabel)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + LOCAL_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })
    }.getOrNull() ?: return false
    var committed = false
    try {
        val stream = resolver.openOutputStream(newUri, "w") ?: return false
        stream.bufferedWriter(Charsets.UTF_8).use { output ->
            output.appendLine("露露机：本机写出的单笔文本，不代表供应商已读取。")
            output.appendLine(if (snapshot.attempt == PromptWireTextProjection.Attempt.REDUCED_RETRY_UPLOAD)
                "记录范围：精简重试。" else "记录范围：第一笔实际写出的主请求。")
            if (snapshot.omittedMedia) output.appendLine("图片等媒体未保存。")
            for (part in snapshot.parts) {
                output.append("【").append(part.role).appendLine("】")
                output.append(part.plainText)
                output.appendLine()
            }
        }
        if (!capture.stillHolds(target, snapshot)) return false
        committed = resolver.update(newUri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1
        return committed
    } catch (_: Exception) {
        return false
    } finally {
        if (!committed) runCatching { resolver.delete(newUri, null, null) }
    }
}
