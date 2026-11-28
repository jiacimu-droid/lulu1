package com.jiacimu.lulu.games

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.Locale

internal data class GameRoleResponse(
    val loading: Boolean = false,
    val text: String = "",
    val error: String = "",
    val speechText: String = "",
)

internal fun requestGameRoleResponse(
    scope: CoroutineScope,
    store: LuluGameStore,
    recordId: String?,
    facts: String,
    instruction: String,
    title: String,
    onState: (GameRoleResponse) -> Unit,
    maxTokens: Int = 500,
    characterIdOverride: String? = null,
    liveRoomId: String? = null,
    isLiveRoomCurrent: () -> Boolean = { true },
) {
    val snapshot = store.state.value
    // A joined game room has explicit participant identity even when the lobby's
    // old playWithCharacter flag is stale (e.g. a resumed invite).
    if (!snapshot.playWithCharacter && characterIdOverride.isNullOrBlank()) return
    onState(GameRoleResponse(loading = true))
    scope.launch {
        val connection = runCatching {
            LuluAiServices.connectionStore.resolveConnection(
                LuluAiServices.connectionStore.selectedArchiveId(ModelUsage.Game),
            )
        }.getOrElse { error ->
            onState(GameRoleResponse(error = error.message ?: "请先选择游戏模型"))
            return@launch
        }
        val role = characterIdOverride ?: snapshot.selectedCharacterId
        val capturesMoment = recordId != null || liveRoomId != null
        val turnId = java.util.UUID.randomUUID().toString()
        val result = LuluAiServices.gateway.generate(
            characterId = role,
            facts = facts,
            instruction = if (capturesMoment) instruction +
                "\n用JSON对象返回，text是你真正愿意说的话，选择安静时留空。" + (if (liveRoomId != null) "\n另填speechText，保留text原话并加入开放式音频标签。\n" + com.jiacimu.lulu.VoicePerformance.direction else "") else instruction,
            capturePrivateMoment = capturesMoment,
            source = "游戏",
            title = title,
            maxTokens = maxTokens,
            connectionOverride = connection,
        )
        result.onSuccess { reply ->
            // Round-by-round banter can exist inside a match without becoming a persistent game
            // record. Only callers that pass the final match record attach the reply to history.
            val structured = com.jiacimu.lulu.data.ModelStructuredOutput.objectOrNull(reply.text)
            val speech = if (capturesMoment && structured != null) structured.optString("text") else reply.text
            if (recordId != null) {
                com.jiacimu.lulu.data.CharacterObservedMoment.record(
                    role, reply, evidenceId = "game-raw-$recordId", scene = "游戏结算", outward = speech,
                )
                store.attachCharacterReply(recordId, speech)
            } else if (liveRoomId != null && isLiveRoomCurrent()) {
                com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                    role, reply, "游戏连麦", liveRoomId, turnId, facts, outward = speech,
                )
            }
            onState(GameRoleResponse(text = speech, speechText = if (liveRoomId != null) structured?.optString("speechText").orEmpty() else ""))
        }.onFailure { error ->
            onState(GameRoleResponse(error = error.message ?: "角色回应生成失败，请重试。"))
        }
    }
}

internal fun saveGameAsSharedMemory(
    scope: CoroutineScope,
    store: LuluGameStore,
    recordId: String,
) {
    val record = store.state.value.records.firstOrNull { it.id == recordId } ?: return
    if (!record.playedWithCharacter) return
    val evidence = com.jiacimu.lulu.data.SharedExperienceTimeline.eventsByIds(record.characterId, listOf("game-raw-${record.id}"))
    if (evidence.isEmpty()) return
    scope.launch {
        LuluRepositories.memory.upsert(
            MemoryEntry(
                id = "game-${record.id}",
                characterId = record.characterId,
                content = "共同游戏《${record.title}》：${record.summary}",
                kind = MemoryKind.Timeline,
                source = "timeline-events:game-raw-${record.id}",
                sourceRevisions = evidence.associate { it.id to it.revision },
                occurredAt = record.createdAt,
                createdAt = Instant.now(),
                strength = 3,
                pinned = false,
                canRecallProactively = true,
            ),
        )
    }
}

@Composable
internal fun rememberGameSpeaker(): GameSpeaker {
    val context = LocalContext.current
    var ready by remember { mutableStateOf(false) }
    val speaker = remember { GameSpeaker { ready } }
    DisposableEffect(context) {
        val tts = TextToSpeech(context) { status -> ready = status == TextToSpeech.SUCCESS }
        tts.language = Locale.SIMPLIFIED_CHINESE
        speaker.attach(tts)
        onDispose {
            tts.stop()
            tts.shutdown()
            speaker.attach(null)
        }
    }
    return speaker
}

internal class GameSpeaker(private val isReady: () -> Boolean) {
    private var tts: TextToSpeech? = null
    var enabled: Boolean = true

    fun attach(value: TextToSpeech?) { tts = value }

    fun speak(text: String, append: Boolean = false) {
        if (!enabled || !isReady() || text.isBlank()) return
        val queue = if (append) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        tts?.speak(text, queue, null, "lulu-game-${System.currentTimeMillis()}")
    }

    fun stop() { tts?.stop() }
}

@Composable
internal fun rememberGameSpeechInput(onText: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val latestOnText by rememberUpdatedState(onText)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (text.isNotBlank()) latestOnText(text)
    }
    return remember(context, launcher) {
        {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.SIMPLIFIED_CHINESE.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话")
            }
            runCatching { launcher.launch(intent) }
        }
    }
}
