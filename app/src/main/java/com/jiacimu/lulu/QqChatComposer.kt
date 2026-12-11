package com.jiacimu.lulu

import com.jiacimu.lulu.design.LocalLuluCssFooterAtTop
import com.jiacimu.lulu.design.luluCssElement
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.ai.ModelUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QqComposerPayload(
    val text: String,
    val imageUri: String? = null,
    val imageDescription: String = "",
)

/** A blank composer keeps the plus button; a ready photo is sendable without text. */
internal fun qqComposerHasDraft(text: String, imageUri: String?): Boolean =
    text.isNotBlank() || !imageUri.isNullOrBlank()

@Composable
internal fun QqChatComposer(
    inputState: MutableState<String>,
    groupMode: Boolean,
    characterId: String,
    receiving: Boolean,
    onInputFocusChanged: (Boolean) -> Unit = {},
    onMention: () -> Unit,
    onCall: () -> Unit,
    onVideoCall: (() -> Unit)? = null,
    onWatchTogether: (() -> Unit)? = null,
    onListenTogether: (() -> Unit)? = null,
    onTransfer: (() -> Unit)? = null,
    onGift: (() -> Unit)? = null,
    onSendOnly: (QqComposerPayload) -> Boolean,
    onSendVoice: (String, ByteArray) -> Boolean,
    onWakeOrReply: (QqComposerPayload) -> Boolean,
    onSendSticker: (LuluSticker) -> Boolean,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showTools by remember { mutableStateOf(false) }
    var imageUri by remember { mutableStateOf<String?>(null) }
    var importingPhoto by remember { mutableStateOf(false) }
    var photoImportError by remember { mutableStateOf("") }
    var voiceMode by remember { mutableStateOf(false) }
    var pickerRevision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var showStickerShelf by remember { mutableStateOf(false) }
    var stickerNotice by remember { mutableStateOf("") }
    val voiceRecorder = rememberQqHoldVoiceRecorder(onSendVoice)

    // Back should dismiss the accessory panel, not navigate away from chat.
    BackHandler(enabled = showTools || showStickerShelf) {
        showTools = false
        showStickerShelf = false
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pickerRevision += 1
        val current = pickerRevision
        imageUri = null
        photoImportError = ""
        importingPhoto = true
        scope.launch {
            // PhotoPicker may supply only a temporary URI grant. Import
            // outside the UI thread so both direct and delayed perception
            // can read the exact same image after a process restart.
            val imported = runCatching {
                withContext(Dispatchers.IO) { QqChatPhotoAttachmentStore.import(context, uri) }
            }
            if (pickerRevision == current) {
                importingPhoto = false
                imported.onSuccess { imageUri = it }
                    .onFailure { photoImportError = "图片未能保存：${it.message.orEmpty().take(85)}" }
            } else {
                imported.getOrNull()?.let { abandoned ->
                    withContext(Dispatchers.IO) {
                        QqChatPhotoAttachmentStore.deleteIfOwned(context, abandoned)
                    }
                }
            }
        }
    }

    fun payload(): QqComposerPayload = QqComposerPayload(
        text = inputState.value.trim(),
        imageUri = imageUri,
        imageDescription = "",
    )

    fun clearAttachment(discard: Boolean = false) {
        pickerRevision += 1
        importingPhoto = false
        photoImportError = ""
        val detached = imageUri
        imageUri = null
        if (discard && detached != null) scope.launch(Dispatchers.IO) {
            QqChatPhotoAttachmentStore.deleteIfOwned(context, detached)
        }
    }

    Column(Modifier.luluCssElement("composer").fillMaxWidth()
        .then(if (LocalLuluCssFooterAtTop.current) Modifier else Modifier.navigationBarsPadding())) {
        if (importingPhoto) {
            Text("正在准备图片，完成后才能发送…", color = QqMuted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp), fontSize = 12.sp)
        }
        if (photoImportError.isNotBlank()) {
            Text(photoImportError, color = Color(0xFFB04C4C),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp), fontSize = 12.sp)
        }
        if (imageUri != null) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                color = QqIconSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, QqBorder),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    LuluSelectedPhoto(imageUri = imageUri, modifier = Modifier.size(58.dp))
                    Column(Modifier.weight(1f)) {
                        Text("图片已就绪 · 可以直接发送", color = QqInk, fontSize = 12.sp)
                        Text("发送后由当前聊天模型看图回复", color = QqMuted,
                            fontSize = 11.sp, lineHeight = 16.sp)
                    }
                    IconButton(onClick = { clearAttachment(discard = true) }) {
                        Icon(Icons.Outlined.Close, "移除图片", tint = QqMuted)
                    }
                }
            }
        }

        // A single quiet input row at rest. The old always-visible action strip
        // competed with the conversation on every screen, even when unused.
        val hasDraft = qqComposerHasDraft(inputState.value, imageUri)
        val canSend = hasDraft && !importingPhoto
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            FilledTonalIconButton(
                onClick = {
                    if (!voiceRecorder.recording && !voiceRecorder.processing) {
                        voiceMode = !voiceMode
                        showTools = false
                        showStickerShelf = false
                        if (voiceMode) {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                    }
                },
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = QqIconSurface, contentColor = QqInk,
                ),
            ) {
                Icon(if (voiceMode) Icons.Outlined.Keyboard else Icons.Outlined.KeyboardVoice,
                    if (voiceMode) "切换到文字输入" else "切换到语音消息",
                    modifier = Modifier.size(26.dp))
            }

            if (voiceMode) {
                QqHoldToTalkButton(voiceRecorder, Modifier.weight(1f).heightIn(min = 48.dp))
            } else {
            TextField(
                value = inputState.value,
                onValueChange = {
                    inputState.value = it
                    if (it.isNotBlank()) {
                        showTools = false
                        showStickerShelf = false
                    }
                },
                modifier = Modifier.weight(1f).luluCssElement("composer-input").onFocusChanged { state ->
                    onInputFocusChanged(state.isFocused)
                    if (state.isFocused) {
                        showTools = false
                        showStickerShelf = false
                    }
                },
                minLines = 1,
                maxLines = 5,
                placeholder = { Text("发消息", color = QqMuted, maxLines = 1) },
                shape = RoundedCornerShape(14.dp),
                colors = TextFieldDefaults.colors(
                    focusedTextColor = QqInk,
                    unfocusedTextColor = QqInk,
                    focusedContainerColor = QqIconSurface,
                    unfocusedContainerColor = QqIconSurface,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = QqInk,
                ),
            )
            }

            // Frequently used emoji stay one tap away, like a familiar messenger.
            // Other actions remain behind the plus button below the conversation.
            IconButton(
                onClick = {
                    val opening = !showStickerShelf
                    focusManager.clearFocus()
                    keyboardController?.hide()
                    showTools = false
                    showStickerShelf = opening
                },
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    Icons.Outlined.EmojiEmotions,
                    if (showStickerShelf) "收起表情" else "打开表情",
                    modifier = Modifier.size(26.dp), tint = QqInk,
                )
            }

            if (hasDraft) {
                Button(
                    onClick = {
                        // This is the same durable send path as the old "只发送"
                        // button; private/group reply scheduling stays in its store.
                        // Read the live draft at tap time, not a previous composition.
                        // Rapid taps after acceptance must not resend the same payload.
                        val current = payload()
                        if (!importingPhoto && qqComposerHasDraft(current.text, current.imageUri) &&
                            onSendOnly(current)) {
                            clearAttachment()
                            showTools = false
                            showStickerShelf = false
                        }
                    },
                    enabled = canSend,
                    modifier = Modifier.widthIn(min = 64.dp).luluCssElement("composer-send").heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 13.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = QqMine, contentColor = QqMineInk,
                    ),
                ) { Text("发送", fontSize = 13.sp) }
            } else {
                IconButton(
                    onClick = {
                        val opening = !showTools
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        showStickerShelf = false
                        showTools = opening
                    },
                    modifier = Modifier.widthIn(min = 64.dp).luluCssElement("composer-tools").heightIn(min = 48.dp),
                ) {
                    Icon(
                        Icons.Outlined.AddCircleOutline,
                        if (showTools) "收起更多功能" else "展开更多功能",
                        modifier = Modifier.size(29.dp),
                        tint = QqInk,
                    )
                }
            }
        }
        if (voiceMode) QqVoiceRecordingNotice(voiceRecorder)

        if (showTools) {
            HorizontalDivider(color = QqBorder.copy(alpha = 0.35f))
            // All available actions share the same six-slot page layout.
            // Keep their original callbacks and private/group visibility.
            val actions = buildList<@Composable (Modifier) -> Unit> {
                add { cell ->
                    val stopGroup = groupMode && receiving
                    QqComposerTool(
                        if (stopGroup) "停止回复" else "催回复",
                        if (stopGroup) Icons.Outlined.StopCircle else Icons.Outlined.MarkChatRead,
                        cell,
                    ) {
                        showTools = false
                        if (stopGroup) onStop() else onWakeOrReply(QqComposerPayload(""))
                    }
                }
                // In private chat a busy role can still be explicitly awakened.
                // Stop is separate from wake; neither toggles phone authorization.
                if (!groupMode && receiving) add { cell ->
                    QqComposerTool("停止回复", Icons.Outlined.StopCircle, cell) {
                        showTools = false
                        onStop()
                    }
                }
                add { cell ->
                    QqComposerTool("电话", Icons.Outlined.Call, cell) {
                        showTools = false
                        onCall()
                    }
                }
                if (!groupMode) {
                    if (onVideoCall != null) add { cell ->
                        QqComposerTool("视频", Icons.Outlined.Videocam, cell) {
                            showTools = false
                            onVideoCall()
                        }
                    }
                }
                add { cell ->
                    QqComposerTool("表情", Icons.Outlined.EmojiEmotions, cell) {
                        showTools = false
                        showStickerShelf = true
                    }
                }
                add { cell ->
                        Column(cell, horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                modifier = Modifier.size(58.dp),
                                color = QqIconSurface, shape = RoundedCornerShape(15.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    ModelArchiveIconButton(
                                        usage = ModelUsage.Chat,
                                        characterId = characterId.takeUnless { groupMode },
                                        title = if (groupMode) "公共聊天模型" else "当前角色聊天模型",
                                        subtitle = if (groupMode) "只设置未单独选择的角色的默认模型。"
                                            else "这里只修改当前角色，其他角色原来的模型保持不变。",
                                        icon = Icons.Outlined.SwapHoriz,
                                        contentDescription = "切换聊天模型",
                                        tint = QqInk,
                                        accent = QqInk,
                                        background = QqPage,
                                        ink = QqInk,
                                        muted = QqMuted,
                                        border = QqBorder,
                                    )
                                }
                            }
                            Spacer(Modifier.height(5.dp))
                            Text("模型", fontSize = 11.sp, color = QqMuted, maxLines = 1)
                        }
                }
                add { cell ->
                    QqComposerTool("图片", Icons.Outlined.AddPhotoAlternate, cell) {
                        showTools = false
                        imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                }
                if (groupMode) {
                    add { cell ->
                        QqComposerTool("@成员", Icons.Outlined.AlternateEmail, cell) {
                            showTools = false
                            onMention()
                        }
                    }
                }
                if (!groupMode) {
                    if (onTransfer != null) add { cell ->
                        QqComposerTool("转账", Icons.Outlined.AccountBalanceWallet, cell) {
                            showTools = false
                            onTransfer()
                        }
                    }
                    if (onGift != null) add { cell ->
                        QqComposerTool("送礼", Icons.Outlined.CardGiftcard, cell) {
                            showTools = false
                            onGift()
                        }
                    }
                    if (onWatchTogether != null) add { cell ->
                        QqComposerTool("一起看", Icons.Outlined.Theaters, cell) {
                            showTools = false
                            onWatchTogether()
                        }
                    }
                    if (onListenTogether != null) add { cell ->
                        QqComposerTool("一起听", Icons.Outlined.MusicNote, cell) {
                            showTools = false
                            onListenTogether()
                        }
                    }
                }
            }
            val pages = actions.chunked(6)
            val pagerState = rememberPagerState { pages.size }
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) { page ->
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        repeat(2) { row ->
                            Row(Modifier.fillMaxWidth()) {
                                repeat(3) { column ->
                                    val action = pages.getOrNull(page)?.getOrNull(row * 3 + column)
                                    if (action != null) {
                                        action(Modifier.weight(1f))
                                    } else {
                                        Spacer(Modifier.weight(1f).height(80.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                if (pages.size > 1) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        repeat(pages.size) { page ->
                            Box(
                                Modifier.padding(horizontal = 4.dp)
                                    .size(6.dp)
                                    .background(
                                        QqMuted.copy(alpha = if (page == pagerState.currentPage) 1f else 0.28f),
                                        CircleShape,
                                    ),
                            )
                        }
                    }
                }
            }
        }
        if (showStickerShelf) {
            QqStickerShelf(
                characterId = characterId,
                onSendSticker = onSendSticker,
                onInsertText = { kaomoji -> inputState.value += kaomoji },
                onNotice = { stickerNotice = it },
            )
            if (stickerNotice.isNotBlank()) {
                Text(
                    stickerNotice,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                    fontSize = 11.sp,
                    color = QqMuted,
                    maxLines = 2,
                )
            }
        }

    }
}


/** Single-line chat action; each cell retains a 48dp accessible touch target. */
@Composable
private fun QqComposerTool(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier.size(58.dp),
            color = QqIconSurface,
            shape = RoundedCornerShape(15.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
                    Icon(icon, label, modifier = Modifier.size(25.dp), tint = QqInk)
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(label, fontSize = 11.sp, color = QqMuted, maxLines = 1)
    }
}
