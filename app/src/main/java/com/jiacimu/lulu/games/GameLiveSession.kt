package com.jiacimu.lulu.games

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.MutableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import android.content.Context
import com.jiacimu.lulu.data.MigratedDomainStores

/** Tracks a focused game text editor so fullscreen can yield to Android's resize-for-IME behavior. */
internal val LocalGameTextInputFocused = compositionLocalOf<(Boolean) -> Unit> { {} }

internal class GameChromeAudio(
    val micOn: () -> Boolean, val speakerOn: () -> Boolean,
    val toggleMic: () -> Unit, val toggleSpeaker: () -> Unit,
    val openText: () -> Unit,
)
internal val LocalGameChromeAudio = compositionLocalOf<MutableState<GameChromeAudio?>?> { null }

@Composable
internal fun RegisterGameChromeAudio(controls: GameChromeAudio) {
    val slot = LocalGameChromeAudio.current
    DisposableEffect(slot, controls) {
        slot?.value = controls
        onDispose { slot?.let { if (it.value === controls) it.value = null } }
    }
}

@Composable
internal fun GameChromeAudioButtons(controls: GameChromeAudio?, tint: Color) {
    if (controls == null) return
    val mic = controls.micOn()
    val voice = controls.speakerOn()
    IconButton(onClick = controls.toggleMic, modifier = Modifier.size(36.dp)) {
        Icon(if (mic) Icons.Outlined.Mic else Icons.Outlined.MicOff,
            if (mic) "关闭麦克风" else "开启麦克风", tint = tint, modifier = Modifier.size(20.dp))
    }
    IconButton(onClick = controls.toggleSpeaker, modifier = Modifier.size(36.dp)) {
        Icon(if (voice) Icons.Outlined.VolumeUp else Icons.Outlined.VolumeOff,
            if (voice) "关闭角色语音" else "开启角色语音", tint = tint, modifier = Modifier.size(20.dp))
    }
    IconButton(onClick = controls.openText, modifier = Modifier.size(36.dp)) {
        Icon(Icons.Outlined.Keyboard, "文字聊天", tint = tint, modifier = Modifier.size(20.dp))
    }
}

/**
 * One scene-scoped talk transport shared by the small games. The phone's real
 * microphone/STT and character voice settings are reused; text mode makes no
 * capture or synthesis calls. Game rules and moves remain with the game engine.
 */
internal class GameLiveSession(
    private val context: Context,
    private val gameId: String,
    private val runId: String,
    val participantIds: List<String>,
    val allowSoloHost: Boolean,
    val mic: IslandGameOpenMic,
    private val voice: IslandCompanionVoice,
    private val toggleMic: () -> Unit,
) {
    var companionAudioEnabled by mutableStateOf(false)
        private set
    // Compatibility with game pacing: audio mode means either side opted into
    // speech. It does not turn on the other side's microphone or TTS.
    val voiceMode: Boolean get() = mic.active || companionAudioEnabled
    var draft by mutableStateOf("")
    var composerVisible by mutableStateOf(false)
    var ownerSpokeLast by mutableStateOf(false)
        private set
    var lastOwnerLine by mutableStateOf("")
        private set
    var lastCompanionLine by mutableStateOf("")
        private set
    var lastSpeakerId by mutableStateOf<String?>(null)
        private set
    var conversationStatus by mutableStateOf("")
    var companionSpeaking by mutableStateOf(false)
        private set
    var playbackError by mutableStateOf("")
    var onOwnerMessage: (String, Boolean) -> Unit = { _, _ -> }
    private var closed = false

    fun setMicrophoneEnabled(enabled: Boolean) {
        if (participantIds.isEmpty() && !allowSoloHost) return
        if (enabled) {
            if (!mic.active) toggleMic()
        } else {
            // Do not discard the provider's final recognized words on mute.
            mic.mute()
        }
    }

    fun changeCompanionAudioEnabled(enabled: Boolean) {
        if (participantIds.isEmpty() && !allowSoloHost) return
        companionAudioEnabled = enabled
        playbackError = ""
        // Disabling cancels current speech and queued TTS immediately while
        // preserving actual character decisions and visible captions.
        voice.setEnabled(enabled)
    }

    fun receiveOwner(raw: String, fromSpeech: Boolean) {
        val text = raw.trim()
        // A final STT callback may arrive after the owner tapped mute.
        // IslandGameOpenMic already validates the actual capture generation.
        if (closed || text.isEmpty()) return
        lastOwnerLine = text
        ownerSpokeLast = true
        onOwnerMessage(text, fromSpeech)
    }

    /** Call only for speech the character really produced, not for an intended move. */
    fun companionSaid(actorId: String, raw: String, utteranceId: String, speechText: String = "") {
        val line = raw.trim()
        if (closed || actorId !in participantIds || line.isBlank()) return
        lastCompanionLine = line
        ownerSpokeLast = false
        lastSpeakerId = actorId
        GameTeamConversationTimeline.recordCompanion(
            context, gameId, runId, participantIds, actorId, line, utteranceId,
        )
        if (companionAudioEnabled) {
            val audio = com.jiacimu.lulu.VoicePerformance.meetingSegment(
                com.jiacimu.lulu.data.MeetingSegmentType.DIALOGUE, line, speechText).speechText
            voice.enqueue(actorId, audio)
        }
    }

    /** A sealed puzzle's fixed AI host is not a companion participant. */
    fun fixedHostSaid(raw: String) {
        val line = raw.trim()
        if (line.isBlank()) return
        lastSpeakerId = null
        lastCompanionLine = "主持：$line"
        ownerSpokeLast = false
        if (companionAudioEnabled) voice.enqueue("lulu", line)
    }

    fun close() {
        closed = true
        companionAudioEnabled = false
        voice.setEnabled(false)
        mic.stop()
    }

    fun connectAudio() {
        voice.setSpeakingListener { speaking ->
            companionSpeaking = speaking
            mic.setCompanionSpeaking(speaking)
        }
    }
}

@Composable
internal fun rememberGameLiveSession(
    gameId: String,
    runId: String,
    participantIds: List<String>,
    allowSoloHost: Boolean = false,
): GameLiveSession {
    val context = LocalContext.current.applicationContext
    // The current session is assigned after composing the microphone; callbacks
    // from a prior screen are invalidated by IslandGameOpenMic's generation gate.
    val holder = remember { arrayOfNulls<GameLiveSession>(1) }
    val (mic, toggleMic) = rememberIslandGameOpenMic { utterance ->
        holder[0]?.receiveOwner(utterance, fromSpeech = true)
    }
    val voice = rememberIslandCompanionVoice { holder[0]?.playbackError = it }
    val session = remember(gameId, runId, participantIds, allowSoloHost, mic, voice) {
        GameLiveSession(context, gameId, runId, participantIds, allowSoloHost, mic, voice, toggleMic)
    }
    SideEffect {
        holder[0] = session
        session.connectAudio()
    }
    DisposableEffect(session) {
        onDispose {
            if (holder[0] === session) holder[0] = null
            session.close()
        }
    }
    val controls = remember(session) { GameChromeAudio(
        { session.mic.active }, { session.companionAudioEnabled },
        { session.setMicrophoneEnabled(!session.mic.active) },
        { session.changeCompanionAudioEnabled(!session.companionAudioEnabled) },
        { session.composerVisible = !session.composerVisible },
    ) }
    if (participantIds.isNotEmpty() || allowSoloHost) RegisterGameChromeAudio(controls)
    return session
}

@Composable
internal fun GameTalkBar(
    session: GameLiveSession,
    modifier: Modifier = Modifier,
    showComposer: Boolean = true,
    darkScene: Boolean = false,
) {
    if (session.participantIds.isEmpty() && !session.allowSoloHost) return
    val roster by MigratedDomainStores.characters.settings.collectAsState()
    val companion = session.lastCompanionLine.takeIf(String::isNotBlank)?.let { line ->
        session.lastSpeakerId?.let { "${roster[it]?.displayName ?: "角色"}：$line" } ?: line
    }.orEmpty()
    val owner = session.mic.partial.ifBlank { session.lastOwnerLine }
    val caption = when {
        session.mic.partial.isNotBlank() -> "你：$owner"
        session.ownerSpokeLast && owner.isNotBlank() -> "你：$owner"
        companion.isNotBlank() -> companion
        owner.isNotBlank() -> "你：$owner"
        else -> ""
    }
    // Only speech, no permanent heading, card, status copy or controls.
    if (caption.isNotBlank()) Text(caption, modifier.fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 4.dp),
        color = if (darkScene) Color(0xFFE5F1F5) else GameDesign.ink, fontSize = 12.sp, lineHeight = 17.sp,
        maxLines = 2, overflow = TextOverflow.Ellipsis,
        style = androidx.compose.ui.text.TextStyle(shadow = androidx.compose.ui.graphics.Shadow(
            color = if (darkScene) Color.Black else Color.Transparent, offset = androidx.compose.ui.geometry.Offset(0f, 1f), blurRadius = 3f)))
    if (session.mic.recoverablePartial) TextButton(onClick = session.mic::sendRecoveredPartial) {
        Text("发送已识别文字", fontSize = 12.sp)
    }
    if (showComposer && session.composerVisible) {
        val focusChanged = LocalGameTextInputFocused.current
        val keyboard = LocalSoftwareKeyboardController.current
        AlertDialog(
            onDismissRequest = { session.composerVisible = false; focusChanged(false) },
            title = { Text("文字聊天") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (caption.isNotBlank()) Text(caption, fontSize = 13.sp)
                    OutlinedTextField(value = session.draft, onValueChange = { session.draft = it },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { focusChanged(it.isFocused) },
                        placeholder = { Text("说点什么…") }, maxLines = 3)
                    if (session.playbackError.isNotBlank()) Text(session.playbackError, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(enabled = session.draft.isNotBlank(), onClick = {
                    val message = session.draft.trim()
                    if (message.isNotEmpty()) {
                        session.receiveOwner(message, fromSpeech = false)
                        session.draft = ""
                        keyboard?.hide()
                        session.composerVisible = false
                        focusChanged(false)
                    }
                }) { Text("发送") }
            },
            dismissButton = { TextButton(onClick = { session.composerVisible = false; focusChanged(false) }) { Text("返回游戏") } },
        )
    }
}
