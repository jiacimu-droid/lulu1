package com.jiacimu.lulu

import com.jiacimu.lulu.design.LocalLuluCssFooterAtTop
import com.jiacimu.lulu.design.luluCssElement
import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioManager
import android.media.MediaRecorder
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.design.LocalLuluAppearance
import com.jiacimu.lulu.design.isJournal
import com.jiacimu.lulu.design.journalLinen
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.archiveIdFor
import com.jiacimu.lulu.data.*
import com.jiacimu.lulu.system.LuluDeviceToolBridge
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** System microphone activity is only a hint about an active keyboard dictation, never
 * an STT transcript or a reason to invoke a second model. Android may redact other apps. */
internal fun isImeSpeechCaptureSource(source: Int): Boolean = source == MediaRecorder.AudioSource.DEFAULT ||
    source == MediaRecorder.AudioSource.MIC ||
    source == MediaRecorder.AudioSource.VOICE_RECOGNITION ||
    source == MediaRecorder.AudioSource.UNPROCESSED

private val ownerChatWriteDispatcher = Dispatchers.IO.limitedParallelism(1)

// Only edit the owner's ordinary text, never rewrite the role's own words,
// original audio, or structured receipts/cards as though they were plain text.
internal fun qqCanEditOwnerMessage(message: LuluChatMessage): Boolean =
    message.sender == LuluChatMessage.Sender.User &&
        message.status == LuluChatMessage.Status.Sent &&
        !message.voiceNote && !message.id.startsWith("voice-") &&
        !message.content.contains("[数字币凭证|") &&
        !message.content.contains("[世界币凭证|") &&
        decodeQqChatImage(message.content) == null &&
        decodeQqForwardedChat(message.content) == null &&
        decodeQqXhsSharedNote(message.content) == null &&
        decodeQqShoppingProductLink(message.content) == null

internal val QqPage: Color @Composable get() = MaterialTheme.colorScheme.background
internal val QqHeader: Color @Composable get() = MaterialTheme.colorScheme.surface
internal val QqMine: Color @Composable get() = MaterialTheme.colorScheme.primary
internal val QqMineInk: Color @Composable get() = MaterialTheme.colorScheme.onPrimary
internal val QqOther: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant
internal val QqMuted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
internal val QqInk: Color @Composable get() = MaterialTheme.colorScheme.onSurface
internal val QqBorder: Color @Composable get() = MaterialTheme.colorScheme.outline
internal val QqIconSurface: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class, kotlinx.coroutines.FlowPreview::class)
@Composable
fun QqStyleChatDetailScreen(
    conversationId: String,
    routeVisible: Boolean = true,
    onBack: () -> Unit,
    onSchedule: () -> Unit,
    onCharacterSettings: () -> Unit,
    onWorldBook: () -> Unit,
    onLexicon: () -> Unit,
    onMemory: () -> Unit,
    onOpenGame: (String?) -> Unit,
) {
    val context = LocalContext.current
    var showPhoneInspection by rememberSaveable(conversationId) { mutableStateOf(false) }
    var showPersonalTheater by rememberSaveable(conversationId) { mutableStateOf(false) }
    var showWorks by rememberSaveable(conversationId) { mutableStateOf(false) }
    var showInputCapture by remember(conversationId) { mutableStateOf(false) }
    DisposableEffect(conversationId, routeVisible, showPhoneInspection, showPersonalTheater, showWorks) {
        if (routeVisible && !showPhoneInspection && !showPersonalTheater && !showWorks) {
            ChatAutoVoicePlayback.setVisibleConversation(conversationId)
            UserInteractionPresenceStore.setConversation(conversationId)
        } else {
            ChatAutoVoicePlayback.clearVisibleConversation(conversationId)
            UserInteractionPresenceStore.setConversation(null)
        }
        onDispose {
            ChatAutoVoicePlayback.clearVisibleConversation(conversationId)
            if (UserInteractionPresenceStore.state.value.conversationId == conversationId)
                UserInteractionPresenceStore.setConversation(null)
        }
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val userProfilePrefs = remember { context.getSharedPreferences("lulu_user_profile", android.content.Context.MODE_PRIVATE) }
    val userAvatar = remember { userProfilePrefs.getString("avatar_text", "我").orEmpty().ifBlank { "我" }.take(2) }
    val userAvatarUri = remember { userProfilePrefs.getString("avatar_uri", null) }
    val messages by MigratedDomainStores.chat.messages(conversationId).collectAsState()
    // Display paging is independent of the model's complete persisted history.
    val recalledIds = remember(messages) { recalledMessageIds(messages) }
    var runWindow by rememberSaveable(conversationId) { mutableIntStateOf(CHAT_BUBBLE_PAGE_SIZE) }
    val visiblePage = remember(messages, recalledIds, runWindow) {
        recentChatBubblePage(messages, recalledIds, runWindow)
    }
    val visibleMessages = remember(visiblePage, runWindow) {
        visiblePage.take(runWindow).asReversed()
    }
    val windowedRuns = remember(visibleMessages) { groupChatReceiptRuns(visibleMessages) }
    val loadMoreVisible = visiblePage.size > runWindow
    // Only resolve quote IDs needed by the current page; don't allocate an
    // ID map for years of unrelated chat each time a bubble arrives.
    val messageById = remember(messages, visibleMessages) {
        val wanted = visibleMessages.mapNotNull { it.replyToMessageId }.toHashSet()
        if (wanted.isEmpty()) emptyMap() else messages.asSequence()
            .filter { it.id in wanted }.associateBy { it.id }
    }
    val conversations by MigratedDomainStores.chat.conversations.collectAsState()
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val preferences by LuluAppPreferencesStore.state.collectAsState()
    val lifeStates by CharacterLifeStore.states.collectAsState()
    val onlineStates by CompanionOnlineStore.states.collectAsState()
    val expiryReviews by CompanionOnlineStore.expiryReviews.collectAsState()
    val library by LuluAiServices.connectionStore.library.collectAsState()
    val replyTaskStates by ChatReplyTaskManager.states.collectAsState()
    val replyTaskState = replyTaskStates[conversationId] ?: ChatReplyTaskManager.TaskState()
    val actualActivities by ChatGenerationActivity.activities.collectAsState()
    val activeRoleWork = actualActivities.values.filter { conversationId in it.conversationIds }
    val activeTypists = activeRoleWork.filter { it.awaitingModel }.map { it.characterId }.distinct()
    val activeFollowThrough = activeRoleWork.any { !it.awaitingModel }
    // A long or unclosed SSE response is an interface wait, not proof that the
    // character is still typing. Display only: no timeout or extra paid call.
    val waitingSince = listOfNotNull(
        activeRoleWork.filter { it.awaitingModel }.minOfOrNull { it.startedAtMillis },
        replyTaskState.startedAt?.toEpochMilli()?.takeIf {
            replyTaskState.running && replyTaskState.typingCharacterId != null
        },
    ).minOrNull()
    var waitingForInterfaceResult by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(conversationId, waitingSince) {
        waitingForInterfaceResult = false
        waitingSince?.let { since ->
            delay((since + CHAT_RESPONSE_WAIT_NOTICE_MILLIS - System.currentTimeMillis()).coerceAtLeast(0L))
            waitingForInterfaceResult = true
        }
    }
    val receiving = replyTaskState.running || activeRoleWork.isNotEmpty()
    val conversation = conversations.firstOrNull { it.id == conversationId }
    val groupChat = conversation?.groupChat
    val characterId = conversation?.characterId ?: "lulu"
    val captureTarget = conversation?.takeIf { it.groupChat == null }?.let {
        com.jiacimu.lulu.ai.OneShotPromptCapture.Target(it.characterId, it.id)
    }
    val captureLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val captureRouteVisible = routeVisible && !showPhoneInspection && !showPersonalTheater && !showWorks
    DisposableEffect(captureTarget, captureRouteVisible, captureLifecycle) {
        val binding = captureTarget?.takeIf { captureRouteVisible }?.let {
            com.jiacimu.lulu.ai.LuluForegroundInputCapture.bindPrivateScreen(it, captureLifecycle)
        }
        onDispose { binding?.close() }
    }
    val backgroundPhoneWork by com.jiacimu.lulu.system.LuluBackgroundPhoneSession.runningWork.collectAsState()
    val checkingPhone = groupChat == null && characterId in backgroundPhoneWork
    // Do not show "typing" while the user is sending more bubbles this turn.
    // Keyboard-lag follow-up: these two scans are pure functions of messages,
    // so cache them until messages change instead of re-scanning the full
    // history on every recomposition (typing, keyboard animation, etc.).
    val lastCharacterTurn = remember(messages) {
        messages.indexOfLast { it.sender == LuluChatMessage.Sender.Character }
    }
    val lastPendingUserBubble = remember(messages, lastCharacterTurn) {
        messages.drop(lastCharacterTurn + 1)
            .lastOrNull { it.sender == LuluChatMessage.Sender.User }
    }
    val lastBubbleDeadline = lastPendingUserBubble?.let { bubble ->
        // Match the true durable, adaptive chat-batch deadline rather than
        // showing "typing" while the character is still collecting bubbles.
        val fallback = bubble.createdAt.toEpochMilli() + OnlineChatBatchStore.QUIET_MILLIS
        OnlineChatBatchStore.pendingDueAt(context, characterId)
            ?.takeIf { it >= bubble.createdAt.toEpochMilli() } ?: fallback
    }
    var messageWindowElapsed by remember(conversationId, lastPendingUserBubble?.id) {
        mutableStateOf(lastBubbleDeadline == null || System.currentTimeMillis() >= lastBubbleDeadline)
    }
    LaunchedEffect(conversationId, lastPendingUserBubble?.id) {
        if (lastBubbleDeadline != null) {
            while (true) {
                // The composer may extend AND shorten this deadline after the
                // bubble was rendered. Read the real local batch deadline,
                // never rely on a stale UI timer or trigger a model to check.
                val deadline = OnlineChatBatchStore.pendingDueAt(context, characterId)
                    ?: lastBubbleDeadline
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                kotlinx.coroutines.delay(remaining.coerceAtMost(500L))
            }
        }
        messageWindowElapsed = true
    }
    val showTypingIndicator = messageWindowElapsed &&
        (replyTaskState.typingCharacterId != null || activeTypists.isNotEmpty())
    val recordedResponsibilities by CommitmentTaskStore.tasks.collectAsState()
    val visibleResponsibility = remember(recordedResponsibilities, characterId) {
        recordedResponsibilities.asSequence()
            .filter { it.characterId == characterId && it.status.isActive() }
            .sortedBy { it.dueAt ?: java.time.Instant.MAX }.firstOrNull()
    }
    val character = MigratedDomainStores.characters.get(characterId)
    var showWorldTransfer by remember(conversationId) { mutableStateOf(false) }
    var showWorldGift by remember(conversationId) { mutableStateOf(false) }
    if (showWorldGift) WorldGiftDialog(characterId, character.displayName, conversationId, onDismiss = { showWorldGift = false })
    if (showWorldTransfer) WorldTransferDialog(characterId, character.displayName, conversationId,
        onDismiss = { showWorldTransfer = false })
    val chatNickname = remember(characterId, lifeStates) {
        CharacterLifeStore.state(characterId).optJSONObject("socialNames")
            ?.optString("selfNickname").orEmpty().ifBlank { character.displayName }
    }
    val modelSelectionRevision by com.jiacimu.lulu.ai.ScopedModelSelections.changes.collectAsState()
    val chatArchiveId = if (groupChat == null)
        com.jiacimu.lulu.ai.ScopedModelSelections.selectedCharacterChatArchiveId(characterId, library)
    else library.archiveIdFor(ModelUsage.Chat)
    val activeArchive = library.archives.firstOrNull { it.id == chatArchiveId }
    val activeLabel = activeArchive?.let(LuluAiServices.connectionStore::archiveLabel) ?: "未连接模型"
    val onlineMemberCount = groupChat?.members.orEmpty().count { member -> onlineStates[member.characterId]?.isOnline() == true }
    val privateOnline = onlineStates[characterId]?.isOnline() == true
    val privateRoleWorking = actualActivities.values.any { it.characterId == characterId }
    val privateExpiryReview = characterId in expiryReviews
    val listState = rememberLazyListState()
    // Chat-window history window (keyboard-lag follow-up): the raw record
    // stays in the timeline and the stores; only this window is capped.
    // The newest runs render; older runs load on demand. Display-only:
    // model context and stored history are untouched.
    // Both the group announcement and the history button are real LazyColumn
    // items. They must participate in scroll indexes rather than float above text.
    val chatListHeaderCount = (if (groupChat?.announcement.isNullOrBlank()) 0 else 1) +
        (if (loadMoreVisible) 1 else 0)
    var pendingWindowRestore by remember(conversationId) { mutableStateOf<Pair<String, Int>?>(null) }
    // Anchor by the stable run key, not its old absolute index: incoming
    // messages, grouping changes or a recalled message can shift indices
    // between the tap and the next layout.
    LaunchedEffect(windowedRuns, chatListHeaderCount) {
        val restore = pendingWindowRestore ?: return@LaunchedEffect
        pendingWindowRestore = null
        val runIndex = windowedRuns.indexOfFirst { it.key == restore.first }
        if (runIndex >= 0) {
            listState.scrollToItem(runIndex + chatListHeaderCount, restore.second)
        }
    }
    val showJumpToLatest by remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            layout.totalItemsCount > 0 &&
                (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) < layout.totalItemsCount - 3
        }
    }
    // Keep the position and the draft when navigating to another page;
    // the chat screen itself is now removed from composition while hidden.
    var hasPositionedChat by rememberSaveable(conversationId) { mutableStateOf(false) }
    var previousVisibleCount by rememberSaveable(conversationId) { mutableIntStateOf(0) }
    // Keyboard-rise lag fix: do not read the raw IME bottom in the top-level
    // composition. During the keyboard animation that value changes every
    // frame and would recompose the whole screen each frame. Collapse it to
    // a visibility boolean, which only changes on show/hide.
    // WindowInsets.ime itself is a @Composable getter: it must be read here,
    // in composition, not inside derivedStateOf (which is not a @Composable
    // context). The lambda below only reads the captured insets' height,
    // so the boolean still only flips on keyboard show/hide.
    val imeInsets = WindowInsets.ime
    val keyboardVisible by remember(imeInsets, density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    // Let the IME finish resizing before pinning the newest row. Previously
    // two effects scrolled on the first IME frame, while a third job was
    // cancelled/recreated on every intermediate viewport height. That forced
    // extra LazyColumn measures during the keyboard animation. One settled
    // pin preserves the newest-message behavior without fighting resize.
    LaunchedEffect(conversationId, keyboardVisible) {
        if (!keyboardVisible) return@LaunchedEffect
        val initialLayout = listState.layoutInfo
        val nearEnd = initialLayout.visibleItemsInfo.lastOrNull()?.index
            ?.let { it >= initialLayout.totalItemsCount - 3 } ?: false
        if (!nearEnd) return@LaunchedEffect
        // A viewport-size emission is held until the animation stops changing
        // size. IME dismissal cancels this effect, so it cannot scroll after
        // the user has closed the keyboard.
        snapshotFlow { listState.layoutInfo.viewportSize }
            .debounce(160L)
            .first()
        val lastIndex = listState.layoutInfo.totalItemsCount - 1
        if (lastIndex >= 0) listState.scrollToItem(lastIndex)
    }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    // Keep draft writes in the composer snapshot: editing must not invalidate the entire chat screen.
    val inputState = rememberSaveable(conversationId) { mutableStateOf("") }
    var composerFocused by remember(conversationId) { mutableStateOf(false) }
    // The keyboard may be *listening* without having inserted a single character:
    // a stationary caret / empty draft is NOT proof that voice dictation ended.
    // Observe Android's active input recording only while this private IME has focus.
    // No microphone capture, speech recognition, polling AI or new model request here.
    val latestKeyboardVisible = rememberUpdatedState(keyboardVisible)
    val appVisibility = remember {
        UserInteractionPresenceStore.state.map { it.appVisible != false }.distinctUntilChanged()
    }
    val appVisibleForComposer by appVisibility.collectAsState(
        initial = UserInteractionPresenceStore.state.value.appVisible != false,
    )
    LaunchedEffect(conversationId, characterId, groupChat == null, routeVisible, appVisibleForComposer) {
        if (groupChat == null && routeVisible && appVisibleForComposer) {
            try {
                val audioManager = context.getSystemService(AudioManager::class.java)
                var lastEditSignal = 0L
                snapshotFlow { Triple(inputState.value, composerFocused, latestKeyboardVisible.value) }
                    .collectLatest { (draft, focused, imeVisible) ->
                        if (!focused || !imeVisible) {
                            withContext(Dispatchers.IO) { OnlineChatBatchStore.onComposerIdle(context, characterId) }
                            return@collectLatest
                        }
                        val editedAt = android.os.SystemClock.elapsedRealtime()
                        if (draft.isNotBlank() && (lastEditSignal == 0L || editedAt - lastEditSignal >= 350L)) {
                            withContext(Dispatchers.IO) { OnlineChatBatchStore.onComposerEdit(context, characterId) }
                            lastEditSignal = editedAt
                        }
                        var wasDictating = false
                        var lastDictationSignal: Long? = null
                        while (currentCoroutineContext().isActive) {
                            // Some keyboards commit partial text while the mic
                            // is still open. Keep watching until the IME closes.
                            val dictating = withContext(Dispatchers.IO) {
                                runCatching {
                                    audioManager?.activeRecordingConfigurations?.any {
                                        (android.os.Build.VERSION.SDK_INT < 29 || !it.isClientSilenced) &&
                                            isImeSpeechCaptureSource(it.clientAudioSource)
                                    } == true
                                }.getOrDefault(false)
                            }
                            val now = android.os.SystemClock.elapsedRealtime()
                            val last = lastDictationSignal
                            if (dictating && (!wasDictating || last == null || now - last >= 15_000L)) {
                                withContext(Dispatchers.IO) { OnlineChatBatchStore.onComposerEdit(context, characterId) }
                                lastDictationSignal = now
                            } else if (!dictating && draft.isBlank() && (wasDictating || last == null)) {
                                withContext(Dispatchers.IO) { OnlineChatBatchStore.onComposerIdle(context, characterId) }
                                lastDictationSignal = now
                                lastEditSignal = 0L
                            }
                            wasDictating = dictating
                            delay(350L)
                        }
                    }
            } finally {
                // Do not keep a stale local input hold after leaving the chat.
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { OnlineChatBatchStore.onComposerIdle(context, characterId) }
            }
        } else if (groupChat == null) {
            withContext(Dispatchers.IO) { OnlineChatBatchStore.onComposerIdle(context, characterId) }
        }
    }
    var selectedMessage by remember { mutableStateOf<LuluChatMessage?>(null) }
    var editingMessage by remember(conversationId) { mutableStateOf<LuluChatMessage?>(null) }
    var editedText by remember(conversationId) { mutableStateOf("") }
    var editSaving by remember(conversationId) { mutableStateOf(false) }
    var editError by remember(conversationId) { mutableStateOf("") }
    var replyingToId by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    val replyingTo = remember(replyingToId, messages) { replyingToId?.let { id -> messages.lastOrNull { it.id == id } } }
    var multiSelectMode by remember { mutableStateOf(false) }
    var selectedMessageIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var forwardingMessages by remember { mutableStateOf<List<LuluChatMessage>?>(null) }
    var moreExpanded by remember { mutableStateOf(false) }
    var callVisible by remember { mutableStateOf(false) }
    var watchTogetherVisible by remember(conversationId) { mutableStateOf(false) }
    var presenceCharacterId by remember { mutableStateOf<String?>(null) }
    var presenceMessageAnchor by remember { mutableStateOf<com.jiacimu.lulu.data.CompanionPresenceMessageAnchor?>(null) }
    var groupSettingsVisible by remember { mutableStateOf(false) }
    var mentionExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(groupSettingsVisible) {
        if (groupSettingsVisible) {
            // Group settings replaces the chat screen within the same route.
            // The root navigator does not see this sub-page transition.
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    fun messageLabel(message: LuluChatMessage): String = when (message.sender) {
        LuluChatMessage.Sender.User -> "我"
        LuluChatMessage.Sender.System -> "系统"
        LuluChatMessage.Sender.Character -> message.authorCharacterId
            ?.let { id ->
                val role = characters[id] ?: MigratedDomainStores.characters.get(id)
                groupChat?.members?.firstOrNull { it.characterId == id }?.groupNickname?.ifBlank { role.displayName }
                    ?: role.displayName
            }
            ?: character.displayName
    }

    fun repliedPreview(message: LuluChatMessage): String? {
        val replyId = message.replyToMessageId ?: characterReplyQuoteId(message.content)
        return replyId?.let(messageById::get)
            ?.let { original -> "${messageLabel(original)}：${qqForwardContextText(original.content).take(180)}" }
    }

    fun beginReply(message: LuluChatMessage) {
        replyingToId = message.id
        selectedMessage = null
        focusManager.clearFocus(force = false)
        keyboardController?.show()
    }

    fun toggleSelected(messageId: String) {
        selectedMessageIds = if (messageId in selectedMessageIds) selectedMessageIds - messageId else selectedMessageIds + messageId
    }

    fun buildForwardPayload(values: List<LuluChatMessage>): String {
        val ordered = messages.filter { source -> values.any { it.id == source.id } }
        // A single XHS note is forwarded AS THE SAME NOTE. Do not flatten its
        // cover, source evidence and card metadata into a generic chat bundle.
        if (ordered.size == 1 && decodeQqXhsSharedNote(ordered.first().content) != null) {
            return ordered.first().content
        }
        val title = if (groupChat != null) "${groupChat.name}的聊天记录" else "${character.displayName}的聊天记录"
        val formatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
        return encodeQqForwardedChat(
            QqForwardedChatBundle(
                title = title,
                entries = ordered.map { item ->
                    QqForwardedChatEntry(
                        sender = messageLabel(item),
                        content = qqForwardContextText(item.content),
                        timeLabel = item.createdAt.atZone(ZoneId.systemDefault()).format(formatter),
                    )
                },
            ),
        )
    }

    fun queueOwnerText(content: String, quoteId: String?, restoreText: String = "",
                       photo: QqPhotoDraft.Send? = null, description: String = "") {
        // Start before returning to the composer. The accepted local write
        // survives navigation; all ordinary text writes retain their order.
        val ownerPostStore = com.jiacimu.lulu.ai.LuluForegroundInputCapture.ownerComposer(
            captureTarget, MigratedDomainStores.chat,
        )
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val failure = withContext(kotlinx.coroutines.NonCancellable + ownerChatWriteDispatcher) {
                try {
                    if (photo == null) {
                        ownerPostStore.sendUserMessage(conversationId, content, quoteId)
                    } else if (photo.deliver(ownerPostStore, content, description, quoteId)) {
                        runCatching { LuluRepositories.performance.recordChatReplyError("图片已保存，后续通知未完成") }
                    }
                    null
                } catch (error: Exception) {
                    val detail = if (photo != null) "图片保存失败" else error.message.orEmpty().ifBlank { error.javaClass.simpleName }
                    LuluRepositories.performance.recordChatReplyError("消息保存失败：$detail")
                    detail
                }
            }
            if (failure == null) ChatReplyTaskManager.clearError(conversationId)
            else {
                if (photo?.isCurrent != false && inputState.value.isBlank() && restoreText.isNotBlank()) inputState.value = restoreText
                snackbar.showSnackbar("消息保存失败，请查看报错日志")
            }
        }
    }

    fun appendDraft(payload: QqComposerPayload): Boolean {
        val image = payload.imageUri?.takeIf(String::isNotBlank)
        val text = payload.text.trim()
        if (image == null && text.isBlank()) return false
        val photo = if (image == null) null else payload.photoDraft?.claim(conversationId, image) ?: return false
        val quoteId = replyingTo?.id
        inputState.value = ""
        replyingToId = null
        queueOwnerText(text, quoteId, text, photo, payload.imageDescription)
        return true
    }

    fun stopReceiving() {
        ChatReplyTaskManager.stop(conversationId)
        (groupChat?.members?.map { it.characterId } ?: listOf(characterId)).forEach {
            OnlineChatBatchStore.interruptOwnerTurn(it)
            ProactivePerceptionScheduler.cancelOnline(context, it)
        }
        ChatGenerationActivity.clearConversation(conversationId)
    }

    fun wakeOnline(payload: QqComposerPayload? = null, manualWake: Boolean = false): Boolean {
        // While on a call, typing is the phone input channel. Do not also wake
        // the independent online text agent, even if the user taps Reply.
        if (groupChat == null && LuluVoiceCallSession.isActiveForChat(conversationId)) {
            payload?.let { appendDraft(it) }
            return true
        }
        val currentConversation = conversation ?: return false
        if (activeArchive == null) {
            scope.launch { snackbar.showSnackbar("请先选择聊天模型") }
            return false
        }
        val sentNewMessage = payload?.let { appendDraft(it) } == true
        if (groupChat == null) {
            // appendDraft already fires the unique unread online worker.
            // Only an explicit wake without a fresh message requests a new look.
            if (!sentNewMessage) {
                CompanionOnlineStore.wakeCharacter(
                    characterId = characterId,
                    reason = CompanionOnlineReason.PrivateWake,
                    trigger = "用户在私聊呼唤上线",
                    perceiveNow = !manualWake,
                )
                if (manualWake) ProactivePerceptionScheduler.scheduleOnline(
                    context, characterId, "用户手动唤醒 · 私聊催回复：立即感知，由本人决定是否发言",
                    manualWake = true,
                )
            }
        } else if (!sentNewMessage) {
            // A new group message already schedules one coordinated turn at
            // persistence time. Waking all peers again would launch duplicate
            // model calls, including during the owner's unfinished sentence.
            val current = MigratedDomainStores.chat.messages(conversationId).value
            val pending = current.takeLastWhile { it.sender != LuluChatMessage.Sender.Character }
                .any { it.sender == LuluChatMessage.Sender.User }
            if (pending) GroupChatRoundCoordinator.schedule(conversationId)
            else CompanionOnlineStore.wakeGroup(currentConversation)
        }
        return true
    }

    fun sendAndReceive(includeDraft: Boolean = true) {
        // In private chat the authoritative online perception worker already owns
        // every newly persisted user bubble. Never start a second model reply from
        // the foreground screen: that races the background worker and forks the
        // very same character's language/decision pipeline.
        if (groupChat == null && LuluVoiceCallSession.isActiveForChat(conversationId)) {
            if (includeDraft && inputState.value.isNotBlank()) appendDraft(QqComposerPayload(inputState.value))
            return
        }
        if (activeArchive == null) {
            scope.launch { snackbar.showSnackbar("请先选择聊天模型") }
            return
        }
        if (groupChat == null) {
            if (includeDraft && inputState.value.isNotBlank()) {
                // sendUserMessage -> onConversationMessage already schedules the
                // debounced online decision. No extra model call or wake required.
                appendDraft(QqComposerPayload(inputState.value))
                return
            }
            val latestMessages = MigratedDomainStores.chat.messages(conversationId).value
            val lastCharacterIndex = latestMessages.indexOfLast {
                it.sender == LuluChatMessage.Sender.Character
            }
            val hasPendingUserMessage = latestMessages.drop(lastCharacterIndex + 1).any {
                it.sender == LuluChatMessage.Sender.User
            }
            if (hasPendingUserMessage) {
                CompanionOnlineStore.wakeCharacter(
                    characterId = characterId,
                    reason = CompanionOnlineReason.PrivateWake,
                    trigger = "用户在私聊点击回复",
                    perceiveNow = false,
                )
                ProactivePerceptionScheduler.scheduleOnline(
                    context, characterId, "用户在私聊点击回复",
                    collectMessages = true, requiresUnread = true,
                )
            }
            return
        }
        // All ordinary group text uses the durable serial actor perception path.
        // Persisting a new owner message already enqueues it.
        if (includeDraft && inputState.value.isNotBlank()) {
            appendDraft(QqComposerPayload(inputState.value))
            return
        }
        GroupChatRoundCoordinator.schedule(conversationId)
    }

    fun regenerateLatestReply(message: LuluChatMessage) {
        if (ChatReplyTaskManager.state(conversationId).running || ChatGenerationActivity.isRunning(conversationId)) {
            selectedMessage = null
            scope.launch { snackbar.showSnackbar("这一轮还在回复中，先等它说完") }
            return
        }
        if (activeArchive == null) {
            selectedMessage = null
            scope.launch { snackbar.showSnackbar("请先选择聊天模型") }
            return
        }
        val snapshot = MigratedDomainStores.chat.messages(conversationId).value
        val turn = regeneratableLatestTurn(snapshot, message.id)
        if (turn == null) {
            selectedMessage = null
            scope.launch { snackbar.showSnackbar("只能重新生成最近一轮角色回复，避免改写已经继续发展的聊天历史") }
            return
        }
        val ids = turn.generatedMessageIds.toSet()
        val roleId = message.authorCharacterId ?: characterId
        val targetRole = MigratedDomainStores.characters.get(roleId)
        val window = freshReplyWindow(snapshot, turn.generatedMessageIds)
        val history = buildBoundedHistory(window.earlierHistory, targetRole.displayName,
            characters.mapValues { it.value.displayName })
        val originalUserText = window.incomingMessages
            .filter { it.sender == LuluChatMessage.Sender.User }
            .joinToString("\n") { it.content }
        val observationId = "interaction-reanswer-${java.util.UUID.randomUUID()}"
        selectedMessage = null
        ChatReplyTaskManager.launch(conversationId) {
            setTypingCharacter(roleId)
            var draft: LuluDeviceToolBridge.ReconsideredChatReply? = null
            LuluDeviceToolBridge.respond(
                characterId = roleId,
                history = history,
                userText = originalUserText,
                title = library.archives.firstOrNull {
                    it.id == com.jiacimu.lulu.ai.ScopedModelSelections
                        .selectedCharacterChatArchiveId(roleId, library)
                }?.let(LuluAiServices.connectionStore::archiveLabel) ?: activeLabel,
                archiveId = com.jiacimu.lulu.ai.ScopedModelSelections
                    .selectedCharacterChatArchiveId(roleId, library),
                reconsiderationEvidenceId = observationId,
                onReconsiderationDraft = { draft = it },
                // The model sees only the original user turn, never the
                // earlier reply or the fact that this button was pressed.
                sceneContext = if (groupChat == null) "正在和用户进行文字聊天。"
                    else "正在群聊《${groupChat.name}》里参与文字聊天。",
                regenerationExcludedEventIds = excludedReplyTimelineIds(ids, roleId),
                // Evidence of the ORIGINAL user message, not the discarded
                // character reply and not a synthetic correction event.
                userEvidenceIds = turn.anchorMessageId?.let { anchor ->
                    listOf(anchor, "$anchor:group:$roleId")
                }.orEmpty(),
            ).onSuccess { reply ->
                val bubbles = reanswerDeliveryPlan(reply, draft)
                if (bubbles.isNullOrEmpty()) {
                    reportError("这次没有可确认的替代消息，原消息已保留")
                    return@onSuccess
                }
                val replacement = MigratedDomainStores.chat.replaceCharacterReplyBubbles(
                    conversationId, turn.generatedMessageIds, bubbles,
                )
                if (replacement == null) reportError("原消息不能替换或聊天已变更，原记录已保留")
                // Replacing history never enqueues audio. A new voice bubble can be played by tapping it.
            }.onFailure { reportError(it.message ?: "重新回复失败，原消息已保留") }
        }
    }

    if (groupSettingsVisible && groupChat != null) {
        QqGroupChatSettingsScreen(
            conversationId = conversationId,
            group = groupChat,
            characters = characters.values.sortedBy { it.displayName },
            messages = messages,
            onBack = { groupSettingsVisible = false },
            onSave = { MigratedDomainStores.chat.updateGroupConversation(conversationId, it) },
            onDelete = {
                MigratedDomainStores.chat.deleteConversation(conversationId)
                groupSettingsVisible = false
                onBack()
            },
        )
        return
    }

    // Read receipts are owned by ChatUnreadVisibilityEffect.
    LaunchedEffect(conversationId, windowedRuns.lastOrNull()?.messages?.lastOrNull()?.id, preferences.autoScrollChat) {
        val count = messages.size
        if (windowedRuns.isEmpty()) {
            previousVisibleCount = 0
            return@LaunchedEffect
        }
        val initial = !hasPositionedChat
        val appended = count > previousVisibleCount
        // First opening begins at LazyColumn index 0, not the newest item:
        // initial positioning must bypass nearEnd. Later auto-follow should
        // respect deliberate history browsing and keyboard resizing.
        val layout = listState.layoutInfo
        val nearEnd = layout.visibleItemsInfo.lastOrNull()?.index
            ?.let { it >= layout.totalItemsCount - 3 } ?: initial
        if (ChatScrollFollowPolicy.shouldFollow(initial, appended,
                preferences.autoScrollChat, nearEnd)) {
            listState.scrollToItem(windowedRuns.lastIndex + chatListHeaderCount)
        }
        hasPositionedChat = true
        previousVisibleCount = count
    }

    if (showPersonalTheater && groupChat == null) {
        com.jiacimu.lulu.study.PersonalMiniTheaterScreen(characterId = characterId,
            onBack = { showPersonalTheater = false })
        return
    }

    if (showInputCapture && captureRouteVisible && captureTarget != null) {
        ForegroundInputCaptureDialog(
            captureTarget,
            onDismiss = { showInputCapture = false },
        )
    }
    if (showWorks && groupChat == null) {
        PublishedWorkshopScreen(characterId, onBack = { showWorks = false })
        return
    }

    if (showPhoneInspection) {
        PhoneInspectionScreen(initialRoleId = characterId, onBack = { showPhoneInspection = false })
        return
    }

    // Keep the app bar and page scaffold stable while IME height animates.
    // Only the composer region follows the keyboard; the LazyColumn receives
    // the remaining viewport through Scaffold's bottom-bar padding.
    val cssPage = if (groupChat == null) "ChatDetail" else "GroupChat"
    val dockComposerOnTop = com.jiacimu.lulu.design.LocalLuluCssSheet.current
        .element(cssPage, "footer")["dock"] == "top"
    LuluCssScaffold(
        cssPage = cssPage,
        modifier = Modifier.fillMaxSize().then(if (dockComposerOnTop) Modifier.imePadding() else Modifier),
        containerColor = QqPage,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            LuluCssTopAppBar(
                centered = true,
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = QqHeader),
                navigationIcon = {
                    IconButton(onClick = {
                        if (multiSelectMode) {
                            multiSelectMode = false
                            selectedMessageIds = emptySet()
                        } else onBack()
                    }) { Icon(Icons.Outlined.ArrowBack, "返回", tint = QqInk) }
                },
                title = {
                    if (multiSelectMode) {
                        Text("已选择 ${selectedMessageIds.size} 条", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = QqInk)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (groupChat == null) {
                                LuluProfileAvatar(
                                    imageUri = character.avatarUri,
                                    fallback = character.displayName.take(1).ifBlank { "露" },
                                    size = 42,
                                    modifier = Modifier.clickable {
                                        presenceMessageAnchor = null
                                        presenceCharacterId = characterId
                                    },
                                )
                            }
                            else QqGroupAvatar(groupChat, 42)
                            Spacer(Modifier.width(9.dp))
                            Column(Modifier.weight(1f)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(groupChat?.let { "${it.name}（${it.members.size + 1}）" } ?: chatNickname,
                                        modifier = Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                                        color = QqInk, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    (activeRoleWork.firstOrNull { it.awaitingModel }?.phaseLabel
                                        ?.takeIf { waitingForInterfaceResult && it.isNotBlank() }
                                        ?: chatWorkHeaderLabel(showTypingIndicator, activeFollowThrough,
                                            checkingPhone, waitingForInterfaceResult))
                                        ?.let { label ->
                                            Text(label, modifier = Modifier.padding(start = 5.dp),
                                                color = if (showTypingIndicator && !checkingPhone && !waitingForInterfaceResult) Color.Black else QqMuted,
                                                fontSize = if (showTypingIndicator && !checkingPhone && !waitingForInterfaceResult) 14.sp else 12.sp,
                                                maxLines = 1)
                                        }
                                }
                                Text(
                                    if (groupChat == null) {
                                        val onlineUntil = onlineStates[characterId]?.onlineUntil
                                        val untilText = onlineUntil?.let {
                                            java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                                                .withZone(java.time.ZoneId.systemDefault()).format(it)
                                        }.orEmpty()
                                        chatPresenceLine(
                                            online = privateOnline,
                                            onlineUntilText = untilText,
                                            expiryReview = privateExpiryReview,
                                            activeRoleWork = privateRoleWorking || checkingPhone,
                                            modelLabel = activeLabel,
                                        )
                                    }
                                    else "$onlineMemberCount 人在线",
                                    fontSize = 10.sp,
                                    color = if ((groupChat == null && privateOnline) ||
                                        (groupChat != null && onlineMemberCount > 0)) Color(0xFF2A9D63) else QqMuted,
                                    maxLines = 1,
                                )
                                if (groupChat == null && visibleResponsibility != null) {
                                    val task = visibleResponsibility
                                    val whenText = task.dueAt?.let {
                                        java.time.format.DateTimeFormatter.ofPattern("M/d HH:mm")
                                            .withZone(java.time.ZoneId.systemDefault()).format(it)
                                    }.orEmpty()
                                    val confirmed = task.status == CommitmentTaskStatus.Scheduled &&
                                        task.linkedAlarmId != null
                                    Text(
                                        if (confirmed) "⏰ $whenText 已登记真实提醒"
                                        else "⚠ 约定${if (whenText.isNotBlank()) " $whenText" else ""} 尚未成功安排",
                                        fontSize = 10.sp,
                                        color = if (confirmed) Color(0xFF566977) else Color(0xFFC05E4A),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                },
                actions = {
                    if (!multiSelectMode) {
                        if (groupChat == null) {
                            Box {
                                IconButton(onClick = { moreExpanded = true }) { Icon(Icons.Outlined.MoreHoriz, "更多", tint = QqInk) }
                                DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                                    DropdownMenuItem(text = { Text("记忆") }, onClick = { moreExpanded = false; onMemory() })
                                    DropdownMenuItem(text = { Text("心事") }, onClick = { moreExpanded = false; onLexicon() })
                                    DropdownMenuItem(text = { Text("日程") }, onClick = { moreExpanded = false; onSchedule() })
                                    DropdownMenuItem(text = { Text("角色设置") }, onClick = { moreExpanded = false; onCharacterSettings() })
                                    if (captureTarget != null && captureRouteVisible) DropdownMenuItem(
                                        text = { Text("下一次输入原文（仅本机）") },
                                        onClick = { moreExpanded = false; showInputCapture = true },
                                    )
                                    if (groupChat == null) DropdownMenuItem(
                                        text = { Text("番外") },
                                        onClick = {
                                            moreExpanded = false
                                            keyboardController?.hide()
                                            focusManager.clearFocus()
                                            showPersonalTheater = true
                                        })
                                    DropdownMenuItem(
                                        text = { Text("查手机") },
                                        onClick = { moreExpanded = false; showPhoneInspection = true },
                                    )
                                }
                            }
                        } else {
                            IconButton(onClick = { groupSettingsVisible = true }) { Icon(Icons.Outlined.MoreHoriz, "群聊设置", tint = QqInk) }
                        }
                    }
                },
            )
        },
        bottomBar = {
            Box(if (LocalLuluCssFooterAtTop.current) Modifier else Modifier.imePadding()) {
            if (multiSelectMode) {
                Surface(color = QqHeader, shadowElevation = 4.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceAround,
                    ) {
                        TextButton(onClick = { multiSelectMode = false; selectedMessageIds = emptySet() }) { Text("取消", color = QqInk) }
                        TextButton(
                            enabled = selectedMessageIds.isNotEmpty(),
                            onClick = { forwardingMessages = messages.filter { it.id in selectedMessageIds && it.id !in recalledIds } },
                        ) { Icon(Icons.Outlined.Share, null); Spacer(Modifier.width(4.dp)); Text("转发") }
                        TextButton(
                            enabled = selectedMessageIds.isNotEmpty(),
                            onClick = {
                                val selected = messages.filter { it.id in selectedMessageIds && it.id !in recalledIds && !it.favorite }
                                val failed = selected.count { !MigratedDomainStores.chat.toggleFavorite(it.id) }
                                scope.launch { snackbar.showSnackbar(if (failed == 0) "已加入我的收藏" else "有 $failed 条消息未能保存收藏，请重试") }
                                multiSelectMode = false
                                selectedMessageIds = emptySet()
                            },
                        ) { Icon(Icons.Outlined.StarOutline, null); Spacer(Modifier.width(4.dp)); Text("收藏") }
                        TextButton(
                            enabled = selectedMessageIds.isNotEmpty(),
                            onClick = {
                                selectedMessageIds.forEach { id -> MigratedDomainStores.chat.deleteMessage(id) }
                                multiSelectMode = false
                                selectedMessageIds = emptySet()
                            },
                        ) { Icon(Icons.Outlined.DeleteOutline, null); Spacer(Modifier.width(4.dp)); Text("删除") }
                    }
                }
            } else {
                Surface(color = QqHeader, shadowElevation = 4.dp) {
                    Column(Modifier.fillMaxWidth()) {
                        // Persist the model/relay error until dismissed or the
                        // owner sends a new message. A 3-second snackbar erased
                        // the only visible evidence of an empty billed response.
                        ChatReplyTaskManager.noticeText(replyTaskState, characterId,
                            OnlineChatBatchStore.userBubbleVersion(characterId), groupChat == null)
                            ?.takeIf { !receiving }?.let { error ->
                            Surface(color = MaterialTheme.colorScheme.errorContainer) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "回复未完成：$error",
                                        modifier = Modifier.weight(1f), fontSize = 12.sp, maxLines = 3,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    TextButton(onClick = {
                                        ChatReplyTaskManager.clearError(conversationId, replyTaskState.errorId)
                                    }) { Text("关闭") }
                                }
                            }
                        }
                        replyingTo?.let { quoted ->
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(Modifier.weight(1f), color = QqIconSurface, shape = RoundedCornerShape(10.dp)) {
                                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                        Text("回复 ${messageLabel(quoted)}", color = QqInk, fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                                        Text(qqForwardContextText(quoted.content), color = QqMuted, fontSize = 11.sp, maxLines = 1)
                                    }
                                }
                                IconButton(onClick = { replyingToId = null }) { Icon(Icons.Outlined.Close, "取消引用", Modifier.size(18.dp)) }
                            }
                        }
                        QqChatComposer(
                            inputState = inputState,
                            conversationId = conversationId,
                            groupMode = groupChat != null,
                            characterId = characterId,
                            receiving = receiving || checkingPhone,
                            onInputFocusChanged = { composerFocused = it },
                            onMention = { mentionExpanded = true },
                            onCall = {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                if (groupChat == null) {
                                    LuluVoiceCallSession.prepare(context, conversationId,
                                        characterId, character.displayName)
                                    LuluCallWindowController.start(video = false)
                                } else callVisible = true
                            },
                            onVideoCall = if (groupChat == null) ({
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                LuluVoiceCallSession.prepare(context, conversationId,
                                    characterId, character.displayName)
                                LuluCallWindowController.start(video = true)
                            }) else null,
                            onWatchTogether = if (groupChat == null) ({
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                watchTogetherVisible = true
                            }) else null,
                            onListenTogether = if (groupChat == null) ({
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                SharedMusicWindowController.open(SharedMusicRoom(
                                    conversationId = conversationId,
                                    characterId = characterId,
                                    characterName = character.displayName,
                                    characterAvatarUri = character.avatarUri,
                                ))
                            }) else null,
                            onTransfer = if (groupChat == null) ({ showWorldTransfer = true }) else null,
                            onGift = if (groupChat == null && com.jiacimu.lulu.data.DigitalLifeProfileStore.isEnabled(characterId)) ({ showWorldGift = true }) else null,
                            onSendOnly = { payload -> appendDraft(payload) },
                            onSendVoice = { transcript, pcm ->
                                runCatching {
                                    com.jiacimu.lulu.ai.LuluForegroundInputCapture.ownerComposer(
                                        captureTarget, MigratedDomainStores.chat,
                                    ).sendUserVoiceNote(conversationId, transcript, pcm, replyingTo?.id)
                                }.isSuccess.also { sent ->
                                    if (sent) {
                                        ChatReplyTaskManager.clearError(conversationId)
                                        replyingToId = null
                                    }
                                }
                            },
                            onWakeOrReply = { payload -> wakeOnline(payload, manualWake = true) },
                            onSendSticker = { sticker ->
                                val installed = StickerLibraryStore.byId(context, sticker.id)
                                if (installed == null) false else {
                                    queueOwnerText(
                                        encodeQqChatImage(
                                            installed.uri,
                                            imageDescription = StickerLibraryStore.imageDescription(installed),
                                            sticker = true,
                                        ), null,
                                    )
                                    true
                                }
                            },
                            onStop = ::stopReceiving,
                        )
                    }
                }
            }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.luluCssElement("messages").fillMaxSize()
                    .then(if (LocalLuluAppearance.current.isJournal())
                        Modifier.journalLinen(LocalLuluAppearance.current) else Modifier),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
            if (groupChat != null && groupChat.announcement.isNotBlank()) {
                item(key = "group-announcement") {
                    Surface(Modifier.fillMaxWidth(), color = QqIconSurface, shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, QqBorder)) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.Top) {
                            Icon(Icons.Outlined.Campaign, null, tint = QqMuted, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(7.dp))
                            Column {
                                Text("群公告", color = QqInk, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                Text(groupChat.announcement, color = QqMuted, fontSize = 12.sp, maxLines = 3)
                            }
                        }
                    }
                }
            }
            if (loadMoreVisible) {
                item(key = "older-chat-history", contentType = "history-paging") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        FilledTonalButton(
                            onClick = {
                                val firstRun = listState.layoutInfo.visibleItemsInfo
                                    .firstOrNull { it.index >= chatListHeaderCount }
                                pendingWindowRestore = firstRun?.let { item ->
                                    windowedRuns.getOrNull(item.index - chatListHeaderCount)
                                        ?.let { run -> run.key to item.offset }
                                }
                                runWindow += CHAT_BUBBLE_PAGE_SIZE
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("加载更早的消息", fontSize = 12.sp)
                        }
                    }
                }
            }
            itemsIndexed(windowedRuns,
                key = { _, item -> item.key },
                contentType = { _, run ->
                    if (run.messages.size > 1) "receipt-group"
                    else if (run.messages.first().sender == LuluChatMessage.Sender.System) "system-receipt"
                    else "chat-message"
                },
            ) { index, run ->
                val first = run.messages.first()
                val previousDateAnchor = windowedRuns.getOrNull(index - 1)?.messages?.lastOrNull()
                if (previousDateAnchor == null || !sameChatDate(previousDateAnchor.createdAt, first.createdAt)) {
                    QqChatDateDivider(first.createdAt)
                }
                if (run.messages.size > 1) {
                    QqSystemReceiptGroup(run)
                    return@itemsIndexed
                }
                val message = run.messages.first()
                val previous = windowedRuns.getOrNull(index - 1)?.messages?.lastOrNull()
                val next = windowedRuns.getOrNull(index + 1)?.messages?.firstOrNull()
                val groupStart = previous == null || !sameQqMessageGroup(previous, message)
                val groupEnd = next == null || !sameQqMessageGroup(message, next)
                val author = message.authorCharacterId?.let { characters[it] ?: MigratedDomainStores.characters.get(it) } ?: character
                val imageMessage = remember(message.id, message.content) {
                    decodeQqChatImage(message.content)
                }

                if (imageMessage != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (multiSelectMode) Checkbox(message.id in selectedMessageIds, { toggleSelected(message.id) })
                        Box(Modifier.weight(1f)) {
                            QqChatImageRow(
                                image = imageMessage,
                                mine = message.sender == LuluChatMessage.Sender.User,
                                characterName = author.displayName,
                                characterAvatarUri = author.avatarUri,
                                userAvatar = userAvatar,
                                userAvatarUri = userAvatarUri,
                                showAvatar = groupStart,
                                timeText = if (preferences.showMessageTimestamps && groupEnd)
                                    message.createdAt.atZone(java.time.ZoneId.systemDefault())
                                        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) else null,
                                repliedMessageContent = repliedPreview(message),
                                onCharacterAvatarClick = {
                                        presenceMessageAnchor = CompanionPresenceStore.messageAnchorFor(
                                            author.characterId, message.createdAt, message.id,
                                        )
                                        presenceCharacterId = author.characterId
                                    },
                                onLongClick = { if (multiSelectMode) toggleSelected(message.id) else selectedMessage = message },
                            )
                        }
                    }
                } else {
                    val row: @Composable () -> Unit = {
                        QqMessageRow(
                            message = message,
                            walletPeerId = if (groupChat == null) characterId else null,
                            characterName = author.displayName,
                            characterAvatarUri = author.avatarUri,
                            characterLabel = groupChat?.members?.firstOrNull { it.characterId == author.characterId }?.groupNickname?.ifBlank { author.displayName } ?: author.displayName,
                            showCharacterName = groupChat?.showMemberNames == true,
                            repliedMessageContent = repliedPreview(message),
                            showAvatar = groupStart,
                            showTime = preferences.showMessageTimestamps && groupEnd,
                            userAvatar = userAvatar,
                            userAvatarUri = userAvatarUri,
                            onCharacterAvatarClick = {
                                // The same message-ID anchor as image bubbles:
                                // this avatar opens THIS reply's recorded heart voice.
                                presenceMessageAnchor = CompanionPresenceStore.messageAnchorFor(
                                    author.characterId, message.createdAt, message.id,
                                )
                                presenceCharacterId = author.characterId
                            },
                            onLongClick = { if (multiSelectMode) toggleSelected(message.id) else selectedMessage = message },
                            onSwipeReply = { if (multiSelectMode) toggleSelected(message.id) else beginReply(message) },
                            onAcceptGame = { gameId ->
                                val inviterId = message.authorCharacterId ?: author.characterId
                                if (gameId == "memory_match") {
                                    val gameStore = com.jiacimu.lulu.games.LuluGames.store
                                    val ready = runCatching {
                                        com.jiacimu.lulu.games.GameInvitationContinuity.acceptMemoryMatch(
                                            context, inviterId, message.id, gameStore,
                                        )
                                    }.getOrDefault(false)
                                    if (ready) onOpenGame(gameId)
                                    else {
                                        val active = gameStore.state.value.memoryMatch
                                        val blocked = active.opponentId != inviterId.trim() &&
                                            com.jiacimu.lulu.games.GameSessionExitPolicy.memoryInProgress(active)
                                        scope.launch {
                                            snackbar.showSnackbar(
                                                if (blocked) "上一局记忆配对还没结束。请回游戏大厅继续或主动结束，再接受这条邀请。"
                                                else "未能进入这条记忆配对邀请",
                                            )
                                        }
                                    }
                                } else if (com.jiacimu.lulu.games.GameInvitationContinuity.recordAccepted(
                                        context, inviterId, message.id, gameId,
                                    )) {
                                    val gameStore = com.jiacimu.lulu.games.LuluGames.store
                                    gameStore.selectCharacters(listOf(inviterId))
                                    if (gameId == "yacht_dice") {
                                        // New invitations cannot relabel an unfinished match with another inviter.
                                        gameStore.enterInvitedYachtMatch(inviterId)
                                    }
                                    onOpenGame(gameId)
                                }
                            },
                        )
                    }
                    if (multiSelectMode && message.sender != LuluChatMessage.Sender.System) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(message.id in selectedMessageIds, { toggleSelected(message.id) })
                            Box(Modifier.weight(1f)) { row() }
                        }
                    } else row()
                }
            }
            } // LazyColumn content ends before the overlay composable.
            if (hasPositionedChat && showJumpToLatest && windowedRuns.isNotEmpty()) {
                FilledTonalIconButton(
                    onClick = {
                        scope.launch {
                            // Snap directly even with years of chat history;
                            // animating thousands of lazy rows is expensive.
                            listState.scrollToItem(windowedRuns.lastIndex + chatListHeaderCount)
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 16.dp)
                        .size(46.dp),
                ) {
                    Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = "跳到最新消息")
                }
            }
        }
    }

    selectedMessage?.let { message ->
        ModalBottomSheet(onDismissRequest = { selectedMessage = null }, containerColor = QqPage) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = QqIconSurface) {
                    Text(qqForwardContextText(message.content), Modifier.padding(12.dp), maxLines = 3, color = QqInk, fontSize = 13.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                    QqMessageAction(Icons.Outlined.Reply, "引用") { beginReply(message) }
                    QqMessageAction(Icons.Outlined.ContentCopy, "复制") {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("聊天消息", qqForwardContextText(message.content)))
                        selectedMessage = null
                    }
                    QqMessageAction(Icons.Outlined.Share, "转发") { forwardingMessages = listOf(message); selectedMessage = null }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                    QqMessageAction(Icons.Outlined.StarOutline, if (message.favorite) "取消收藏" else "收藏") {
                        val saved = MigratedDomainStores.chat.toggleFavorite(message.id)
                        selectedMessage = null
                        scope.launch { snackbar.showSnackbar(if (!saved) "收藏保存失败，请重试" else if (message.favorite) "已取消收藏" else "已加入我的收藏") }
                    }
                    QqMessageAction(Icons.Outlined.CheckBox, "多选") {
                        multiSelectMode = true; selectedMessageIds = setOf(message.id); selectedMessage = null
                    }
                    QqMessageAction(Icons.Outlined.DeleteOutline, "删除", danger = true) {
                        MigratedDomainStores.chat.deleteMessage(message.id); selectedMessage = null
                    }
                }
                if (qqCanEditOwnerMessage(message)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        QqMessageAction(Icons.Outlined.Edit, "编辑") {
                            editedText = message.content
                            editError = ""
                            editingMessage = message
                            selectedMessage = null
                        }
                    }
                }
                if (message.sender == LuluChatMessage.Sender.Character && decodeQqChatImage(message.content) == null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        if (isReanswerableRoleBubble(message))
                            QqMessageAction(Icons.Outlined.Refresh, "重新回复") { regenerateLatestReply(message) }
                        if (RoleSongChatCard.messageFileName(message) != null) {
                            val target = RoleSongChatPlayback.target(message, characterId.takeIf { groupChat == null })
                            val available = rememberRoleSongAudio(target).value
                            QqMessageAction(Icons.Outlined.VolumeUp, when (available) {
                                true -> "重听原创歌曲"
                                false -> RoleSongChatPlayback.Unavailable
                                null -> "检查本机音频…"
                            }, enabled = available == true) {
                                selectedMessage = null
                                if (target != null) scope.launch {
                                    if (!RoleSongChatPlayback.play(context, target))
                                        snackbar.showSnackbar(RoleSongChatPlayback.Unavailable)
                                }
                            }
                        } else {
                            QqMessageAction(
                                Icons.Outlined.VolumeUp,
                                if (message.id.startsWith("voice-") && ChatAutoVoicePlayback.hasCached(message.id))
                                    "重听通话原声" else "朗读"
                            ) {
                                val replayed = ChatAutoVoicePlayback.replayCached(message.id)
                                selectedMessage = null
                                if (!replayed) scope.launch {
                                    snackbar.showSnackbar(
                                        if (message.id.startsWith("voice-"))
                                            "这段旧通话没有保存原声音频，无法还原当时的语气；之后的新直连通话会自动保留原声"
                                        else "这条消息暂时无法朗读，请检查角色语音设置"
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }

    editingMessage?.let { original ->
        AlertDialog(
            onDismissRequest = { if (!editSaving) editingMessage = null },
            title = { Text("编辑消息") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editedText,
                        onValueChange = { editedText = it; editError = "" },
                        enabled = !editSaving,
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 8,
                    )
                    if (editError.isNotBlank()) Text(editError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !editSaving && editedText.isNotBlank() && editedText.trim() != original.content,
                    onClick = {
                        if (!editSaving) {
                            editSaving = true
                            editError = ""
                            val replacement = editedText.trim()
                            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                val result = withContext(kotlinx.coroutines.NonCancellable + ownerChatWriteDispatcher) {
                                    runCatching {
                                        val snapshot = MigratedDomainStores.chat.messages(conversationId).value
                                        val current = snapshot.firstOrNull { it.id == original.id }
                                        current != null && current.content == original.content &&
                                            qqCanEditOwnerMessage(current) &&
                                            current.id !in recalledMessageIds(snapshot) &&
                                            qqCanEditOwnerMessage(current.copy(content = replacement)) &&
                                            MigratedDomainStores.chat.editMessage(current.id, replacement)
                                    }.getOrDefault(false)
                                }
                                editSaving = false
                                if (result) {
                                    editingMessage = null
                                    snackbar.showSnackbar("消息已编辑")
                                } else {
                                    editError = "保存失败，消息可能已变更或不支持此内容。请保留修改并重试。"
                                }
                            }
                        }
                    },
                ) { Text(if (editSaving) "保存中…" else "保存") }
            },
            dismissButton = {
                TextButton(enabled = !editSaving, onClick = { editingMessage = null }) { Text("取消") }
            },
        )
    }

    forwardingMessages?.let { values ->
        ModalBottomSheet(onDismissRequest = { forwardingMessages = null }, containerColor = QqPage) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("转发到", color = QqInk, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text(if (values.size == 1) "转发这条消息" else "转发 ${values.size} 条聊天记录", color = QqMuted, fontSize = 12.sp)
                Column(Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                conversations.filter { it.id != conversationId }.forEach { target ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable {
                            MigratedDomainStores.chat.sendUserMessage(target.id, buildForwardPayload(values))
                            forwardingMessages = null
                            multiSelectMode = false
                            selectedMessageIds = emptySet()
                            scope.launch { snackbar.showSnackbar("已转发到 ${target.title}") }
                        },
                        color = QqIconSurface,
                        shape = RoundedCornerShape(15.dp),
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            val targetAvatar = if (target.groupChat == null) characters[target.characterId]?.avatarUri else null
                            QqAvatar(target.title.take(1).ifBlank { "聊" }, 44, targetAvatar)
                            Spacer(Modifier.width(12.dp))
                            Text(target.groupChat?.name ?: target.title, Modifier.weight(1f), color = QqInk, fontWeight = FontWeight.Medium, maxLines = 2)
                            Icon(Icons.Outlined.ChevronRight, null, tint = QqMuted)
                        }
                    }
                }
                if (conversations.none { it.id != conversationId }) Text("还没有其他可以转发到的聊天", color = QqMuted, modifier = Modifier.padding(vertical = 20.dp))
                }
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }

    if (callVisible && groupChat != null) {
        LuluGroupVoiceCallScreen(conversationId, groupChat) {
            callVisible = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    presenceCharacterId?.let { selectedCharacterId ->
        val selectedCharacter = characters[selectedCharacterId] ?: MigratedDomainStores.characters.get(selectedCharacterId)
        QqAvatarPresenceDialog(selectedCharacterId, selectedCharacter.displayName, presenceMessageAnchor) {
            presenceCharacterId = null
            presenceMessageAnchor = null
        }
    }

    if (mentionExpanded && groupChat != null) {
        ModalBottomSheet(onDismissRequest = { mentionExpanded = false }, containerColor = QqPage) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("@群成员", color = QqInk, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text("选择要提醒的人", color = QqMuted, fontSize = 12.sp)
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { inputState.value += "@全体成员 "; mentionExpanded = false },
                    color = QqIconSurface,
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(Modifier.size(42.dp), shape = RoundedCornerShape(12.dp), color = QqMine) {
                            Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Groups, null, tint = Color.White) }
                        }
                        Spacer(Modifier.width(12.dp)); Text("@全体成员", color = QqInk, fontWeight = FontWeight.SemiBold)
                    }
                }
                Column(Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                groupChat.members.forEach { member ->
                    val memberCharacter = characters[member.characterId] ?: MigratedDomainStores.characters.get(member.characterId)
                    val displayName = member.groupNickname.ifBlank { memberCharacter.displayName }
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable { inputState.value += "@$displayName "; mentionExpanded = false },
                        color = QqPage,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, QqBorder),
                    ) {
                        Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                            QqAvatar(memberCharacter.displayName.take(1).ifBlank { "角" }, 42, memberCharacter.avatarUri)
                            Spacer(Modifier.width(12.dp)); Text("@$displayName", color = QqInk, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                }
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }
    if (watchTogetherVisible && groupChat == null) {
        WatchTogetherRoom(
            conversationId = conversationId,
            characterId = characterId,
            characterName = character.displayName,
            onClose = { watchTogetherVisible = false },
        )
    }
}

@Composable
private fun QqMessageAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val tint = if (!enabled) QqMuted else if (danger) MaterialTheme.colorScheme.error else QqInk
            Icon(icon, null, tint = tint)
            Text(label, color = tint, fontSize = 12.sp)
        }
    }
}
