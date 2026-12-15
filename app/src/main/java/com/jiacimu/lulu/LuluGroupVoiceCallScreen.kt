package com.jiacimu.lulu

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.archiveIdFor
import com.jiacimu.lulu.data.CharacterVoicePreferenceStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.LuluGroupChat
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

private enum class GroupCallPhase { Ready, Dialing, Connected, Ended }

@Composable
internal fun LuluGroupVoiceCallScreen(
    conversationId: String,
    group: LuluGroupChat,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library by LuluAiServices.connectionStore.library.collectAsState()
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val messages by MigratedDomainStores.chat.messages(conversationId).collectAsState()
    val voiceArchiveId = library.archiveIdFor(ModelUsage.VoiceCall)
    val activeArchive = library.archives.firstOrNull { it.id == voiceArchiveId }
    val activeLabel = activeArchive?.let(LuluAiServices.connectionStore::archiveLabel) ?: "未连接模型"
    val callStartCount = remember(conversationId) { messages.size }
    val transcript = remember(messages, callStartCount) {
        messages.drop(callStartCount).filter { it.sender != LuluChatMessage.Sender.System }
    }
    val listState = rememberLazyListState()

    var phase by remember { mutableStateOf(GroupCallPhase.Ready) }
    // Match the call instance, not a member list or recomposition.
    val wakeClaim = remember { GroupVoiceWakeClaim() }
    var activeSpeakerId by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(false) }
    var partialTranscript by remember { mutableStateOf("") }
    var thinking by remember { mutableStateOf(false) }
    var speaking by remember { mutableStateOf(false) }
    var speakerEnabled by remember { mutableStateOf(true) }
    var microphoneMuted by remember { mutableStateOf(false) }
    var microphonePermissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var elapsedSeconds by remember { mutableLongStateOf(0L) }
    var startedAt by remember { mutableLongStateOf(0L) }
    var callStartedAt by remember { mutableStateOf<Instant?>(null) }
    val callId = remember { UUID.randomUUID().toString() }
    val screenLifetime = remember(callId, conversationId) { GroupScreenLifetime(conversationId) }
    DisposableEffect(screenLifetime) { onDispose { screenLifetime.end() } }
    val latestSpeakerEnabled by rememberUpdatedState(speakerEnabled)

    val speechQueue = remember(context) {
        LuluCallSpeechQueue(
            context = context,
            scope = scope,
            onSpeakerChanged = { activeSpeakerId = it },
            onBusyChanged = { speaking = it },
        )
    }

    val recognizedSpeechHandler = remember { mutableStateOf<(String) -> Unit>({}) }
    val continuousRecognizer = remember(context) {
        LuluContinuousSpeechRecognizer(
            context = context,
            scope = scope,
            onListeningChanged = { listening = it },
            onPartialText = { partialTranscript = it },
            onSpeech = { spoken -> recognizedSpeechHandler.value(spoken) },
        )
    }

    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphonePermissionGranted = granted
        if (!granted) microphoneMuted = true
    }

    DisposableEffect(Unit) {
        onDispose {
            wakeClaim.releaseAfterCapture {
                try { continuousRecognizer.destroy() } finally { speechQueue.shutdown() }
            }
        }
    }

    // Ordinary QQ auto-read is a separate speech engine. During a group call the call queue owns
    // every spoken line, otherwise the same bubble can be read twice or overlap the phone audio.
    DisposableEffect(phase) {
        if (phase == GroupCallPhase.Connected) {
            ChatAutoVoicePlayback.suppressAutoPlay()
            group.members.forEach { com.jiacimu.lulu.data.CompanionPresenceStore.beginCall(it.characterId) }
            // Active call owns this group; suspend ordinary passive wake timers.
            com.jiacimu.lulu.data.ProactivePerceptionScheduler.scheduleNextDue(context.applicationContext)
        }
        onDispose {
            if (phase == GroupCallPhase.Connected) {
                ChatAutoVoicePlayback.resumeAutoPlay()
                group.members.forEach { com.jiacimu.lulu.data.CompanionPresenceStore.finishCall(it.characterId) }
                // Rebuild suspended personal wake-ups even if no new message arrives.
                com.jiacimu.lulu.data.ProactivePerceptionScheduler.scheduleNextDue(context.applicationContext)
            }
        }
    }

    fun saveGroupCall() {
        val occurredAt = callStartedAt ?: return
        group.members.forEach { com.jiacimu.lulu.data.CompanionOnlineStore.recordActivity(it.characterId) }
        group.members.forEach { member ->
            SharedExperienceTimeline.record(
                eventId = "group-call-$callId-${member.characterId}",
                characterId = member.characterId,
                channel = "群聊电话·${group.name}",
                sessionId = conversationId,
                source = "group-call",
                speaker = "共同通话",
                content = "和用户及群成员进行了一次约 ${elapsedSeconds.coerceAtLeast(1)} 秒的群聊电话。",
                occurredAt = occurredAt,
            )
        }
    }

    fun closeCall() {
        screenLifetime.end()
        val connected = phase == GroupCallPhase.Connected
        phase = GroupCallPhase.Ended
        wakeClaim.releaseAfterCapture {
            try { continuousRecognizer.setEnabled(false) } finally { speechQueue.stop() }
        }
        if (connected) {
            saveGroupCall()
            scope.launch { delay(650); onDismiss() }
        } else {
            onDismiss()
        }
    }

    val submitRecognizedSpeech: (String) -> Unit = { spoken ->
        val clean = spoken.trim()
        if (
            clean.isNotBlank() &&
            phase == GroupCallPhase.Connected &&
            !microphoneMuted &&
            !thinking
        ) {
            val archive = activeArchive
            if (archive == null) {
                continuousRecognizer.retrySoon()
            } else {
                val voiceTurn = screenLifetime.acceptSpeech(clean)
                thinking = true
                scope.launch(voiceTurn) {
                    val currentMessages = MigratedDomainStores.chat.messages(conversationId).value
                    val names = group.members.associate { member ->
                        val character = characters[member.characterId] ?: MigratedDomainStores.characters.get(member.characterId)
                        member.characterId to member.groupNickname.ifBlank { character.displayName }
                    }
                    runGroupReplies(
                        conversationId = conversationId,
                        group = group,
                        pendingText = clean,
                        initialHistory = buildBoundedHistory(currentMessages.dropLast(1), group.name, names),
                        activeLabel = activeLabel,
                        archiveId = voiceArchiveId,
                        characterNames = names,
                        onError = {},
                        sceneContext = "你正在群聊《${group.name}》的实时多人电话中。用户和其他群成员都在通话里；你听得见刚才的发言，也知道自己的声音和字幕会被所有人听见、看见。具体关系和称呼服从你的人设，回复要口语化。",
                        // Generation can run ahead of audio. The phone queue below alone controls who
                        // is visibly speaking and guarantees that later text never cuts off earlier speech.
                        onSpeakerChange = {},
                        afterReply = { characterId, text ->
                            if (latestSpeakerEnabled) {
                                speechQueue.enqueue(
                                    text = text,
                                    speakerId = characterId,
                                    voiceId = CharacterVoicePreferenceStore.playbackVoiceId(characterId),
                                )
                            }
                        },
                    )
                    thinking = false
                }
            }
        }
    }
    SideEffect { recognizedSpeechHandler.value = submitRecognizedSpeech }

    LaunchedEffect(phase) {
        if (phase == GroupCallPhase.Dialing) {
            delay(1_800)
            if (phase == GroupCallPhase.Dialing) {
                phase = GroupCallPhase.Connected
                callStartedAt = Instant.now()
                microphoneMuted = false
            }
            return@LaunchedEffect
        }
        if (phase != GroupCallPhase.Connected) return@LaunchedEffect
        startedAt = SystemClock.elapsedRealtime()
        while (phase == GroupCallPhase.Connected) {
            elapsedSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1_000L
            if (elapsedSeconds % 60L == 0L) group.members.forEach {
                com.jiacimu.lulu.data.CompanionOnlineStore.recordActivity(it.characterId)
            }
            delay(1_000)
        }
    }

    // Ask once when the call connects. Afterwards the microphone is hands-free; the mic button is
    // only a normal mute toggle, just like a real phone call.
    LaunchedEffect(phase, microphoneMuted, microphonePermissionGranted) {
        if (
            phase == GroupCallPhase.Connected &&
            !microphoneMuted &&
            !microphonePermissionGranted
        ) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(phase, microphoneMuted, microphonePermissionGranted, thinking, speaking) {
        val shouldListen =
            phase == GroupCallPhase.Connected &&
                !microphoneMuted &&
                microphonePermissionGranted
        continuousRecognizer.setEnabled(shouldListen)
        continuousRecognizer.setBlocked(!shouldListen || thinking || speaking)
    }

    LaunchedEffect(transcript.size, partialTranscript) {
        if (transcript.isNotEmpty()) listState.animateScrollToItem(transcript.lastIndex)
    }

    val activeSpeakerName = activeSpeakerId?.let { id ->
        val member = group.members.firstOrNull { it.characterId == id }
        val character = characters[id] ?: runCatching { MigratedDomainStores.characters.get(id) }.getOrNull()
        member?.groupNickname?.ifBlank { character?.displayName.orEmpty() }
            ?.ifBlank { character?.displayName ?: "角色" }
            ?: character?.displayName
    }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(Modifier.fillMaxSize(), color = Color.White) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = ::closeCall) { Icon(Icons.Outlined.KeyboardArrowDown, "收起群聊电话") }
                }

                Text("${group.name}（${group.members.size + 1}）", fontWeight = FontWeight.Bold, fontSize = 22.sp)
                Text(
                    when {
                        activeArchive == null -> "请先在聊天页选择模型"
                        phase == GroupCallPhase.Ready -> "尚未拨打"
                        phase == GroupCallPhase.Dialing -> "正在呼叫群成员…"
                        phase == GroupCallPhase.Ended -> "通话已结束"
                        speaking -> "${activeSpeakerName ?: "群成员"} 正在说话"
                        listening -> "正在听你说话"
                        thinking -> "群成员正在回应"
                        microphoneMuted -> "麦克风已静音"
                        !microphonePermissionGranted -> "需要麦克风权限"
                        else -> "%02d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60)
                    },
                    color = Color(0xFF77777B),
                    fontSize = 13.sp,
                )

                Spacer(Modifier.height(18.dp))
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) {
                    items(group.members, key = { it.characterId }) { member ->
                        val character = characters[member.characterId] ?: MigratedDomainStores.characters.get(member.characterId)
                        val isSpeaking = activeSpeakerId == member.characterId && speaking
                        val avatarSize by animateDpAsState(if (isSpeaking) 84.dp else 64.dp, label = "group-speaker")
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                modifier = Modifier.size(avatarSize),
                                shape = RoundedCornerShape(avatarSize * 0.25f),
                                border = BorderStroke(
                                    if (isSpeaking) 3.dp else 1.dp,
                                    if (isSpeaking) Color(0xFF292929) else Color(0xFFE7E7E7),
                                ),
                            ) {
                                LuluProfileAvatar(
                                    character.avatarUri,
                                    character.displayName.take(1).ifBlank { "角" },
                                    avatarSize.value.toInt(),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(member.groupNickname.ifBlank { character.displayName }, fontSize = 11.sp, maxLines = 1)
                        }
                    }
                }

                when (phase) {
                    GroupCallPhase.Ready, GroupCallPhase.Dialing -> {
                        Spacer(Modifier.weight(1f))
                        FilledIconButton(
                            onClick = {
                                when (phase) {
                                    GroupCallPhase.Ready -> {
                                        wakeClaim.acquire()
                                        phase = GroupCallPhase.Dialing
                                    }
                                    GroupCallPhase.Dialing -> {
                                        phase = GroupCallPhase.Ready
                                        wakeClaim.releaseAfterCapture()
                                    }
                                    else -> Unit
                                }
                            },
                            enabled = activeArchive != null,
                            modifier = Modifier.size(70.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (phase == GroupCallPhase.Ready) Color(0xFF292929) else Color(0xFFE34848),
                                contentColor = Color.White,
                            ),
                        ) {
                            Icon(
                                if (phase == GroupCallPhase.Ready) Icons.Outlined.Call else Icons.Outlined.CallEnd,
                                null,
                                Modifier.size(29.dp),
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (phase == GroupCallPhase.Ready) "拨打群聊电话" else "取消",
                            color = Color(0xFF77777B),
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(46.dp))
                    }

                    GroupCallPhase.Connected -> {
                        Spacer(Modifier.height(14.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            color = Color(0xFFF7F7F7),
                            shape = RoundedCornerShape(22.dp),
                            border = BorderStroke(1.dp, Color(0xFFE7E7E7)),
                        ) {
                            if (transcript.isEmpty() && partialTranscript.isBlank()) {
                                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        if (microphoneMuted) {
                                            "麦克风已静音"
                                        } else {
                                            "麦克风已经打开\n像普通电话一样，直接说话就好"
                                        },
                                        color = Color(0xFF77777B),
                                        textAlign = TextAlign.Center,
                                        lineHeight = 21.sp,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    state = listState,
                                    contentPadding = PaddingValues(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    items(transcript, key = { it.id }) { message ->
                                        val speaker = when (message.sender) {
                                            LuluChatMessage.Sender.User -> group.userGroupNickname
                                            LuluChatMessage.Sender.System -> "系统"
                                            LuluChatMessage.Sender.Character -> {
                                                val member = group.members.firstOrNull { it.characterId == message.authorCharacterId }
                                                val character = message.authorCharacterId?.let { characters[it] }
                                                member?.groupNickname
                                                    ?.ifBlank { character?.displayName.orEmpty() }
                                                    ?.ifBlank { "角色" }
                                                    ?: "角色"
                                            }
                                        }
                                        Text(speaker, color = Color(0xFF77777B), fontSize = 11.sp)
                                        Text(message.content, fontSize = 15.sp, lineHeight = 22.sp)
                                    }
                                    if (partialTranscript.isNotBlank()) {
                                        item(key = "group-call-partial") {
                                            Text(
                                                "${group.userGroupNickname}：$partialTranscript",
                                                color = Color(0xFF77777B),
                                                fontSize = 13.sp,
                                                lineHeight = 19.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        Text(
                            when {
                                microphoneMuted -> "已静音 · 点麦克风恢复"
                                speaking || thinking -> "对方说完后会自动继续听你"
                                else -> "麦克风常开 · 直接说话"
                            },
                            color = Color(0xFF77777B),
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.height(10.dp))

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            FilledTonalIconButton(
                                onClick = {
                                    val next = !speakerEnabled
                                    speakerEnabled = next
                                    if (!next) speechQueue.stop()
                                },
                                modifier = Modifier.size(58.dp),
                            ) {
                                Icon(if (speakerEnabled) Icons.Outlined.VolumeUp else Icons.Outlined.VolumeOff, "扬声器")
                            }
                            FilledTonalIconButton(
                                onClick = { microphoneMuted = !microphoneMuted },
                                modifier = Modifier.size(58.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = if (microphoneMuted) Color(0xFFE4E4E4) else Color(0xFF292929),
                                    contentColor = if (microphoneMuted) Color(0xFF333333) else Color.White,
                                ),
                            ) {
                                Icon(
                                    if (microphoneMuted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                                    if (microphoneMuted) "取消静音" else "静音",
                                )
                            }
                            FilledIconButton(
                                onClick = ::closeCall,
                                modifier = Modifier.size(58.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFFE34848)),
                            ) {
                                Icon(Icons.Outlined.CallEnd, "挂断", tint = Color.White)
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }

                    GroupCallPhase.Ended -> {
                        Spacer(Modifier.weight(1f))
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.height(60.dp))
                    }
                }
            }
        }
    }
}
