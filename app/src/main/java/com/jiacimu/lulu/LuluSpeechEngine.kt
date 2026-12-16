package com.jiacimu.lulu

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.jiacimu.lulu.data.CharacterVoicePreferenceStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

internal class LuluSpeechEngine(context: Context) {
    private data class PendingSynthesis(
        val utteranceId: String,
        val generation: Long,
        val file: File,
        val fallbackText: String,
        val onPcmLevel: ((Float) -> Unit)? = null,
        val ticket: ChatVoiceTicket? = null,
        val target: File = file,
        val allowed: () -> Boolean = { true },
    )

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
    private val enableListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "tts_enabled" && !prefs.getBoolean("tts_enabled", true)) stop()
    }
    var lastPlaybackSucceeded = false
        private set
    var lastError: String = ""
        private set
    var onPlaybackState: ((Boolean) -> Unit)? = null
    var onPlaybackPosition: ((Long) -> Unit)? = null
    private val positionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val minimaxStream = MiniMaxStreamingSpeech(appContext)
    private val elevenSpeech = ElevenLabsSpeech(appContext)
    private val mossSpeech = MossSpeech(appContext)
    private val filePlaybackLock = Any()
    @Volatile private var player: MediaPlayer? = null
    private var activePlaybackTemp: File? = null
    private var playbackWavLevel: CallSpeechWavLevel? = null
    private var synthesisJob: Job? = null
    @Volatile private var audioConnection: HttpURLConnection? = null
    @Volatile private var playbackGeneration = 0L
    @Volatile private var activeUtteranceId: String? = null
    @Volatile private var pendingSynthesis: PendingSynthesis? = null
    @Volatile private var completionCallback: (() -> Unit)? = null
    private val systemTts = TextToSpeech(appContext) {}

    init {
        prefs.registerOnSharedPreferenceChangeListener(enableListener)
        CharacterVoicePreferenceStore.initialize(appContext)
        systemTts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == activeUtteranceId && pendingSynthesis == null) onPlaybackState?.invoke(true)
            }

            override fun onDone(utteranceId: String?) {
                val synthesis = pendingSynthesis
                if (utteranceId != null && synthesis?.utteranceId == utteranceId) {
                    if (synthesis.ticket != null) {
                        completeChatSynthesis(synthesis, failed = false)
                        return
                    }
                    synchronized(filePlaybackLock) {
                        if (pendingSynthesis !== synthesis) return
                        pendingSynthesis = null
                    }
                    if (synthesis.generation == playbackGeneration && synthesis.file.exists() && synthesis.file.length() > 0L) {
                        playAudioFile(synthesis.file, synthesis.generation, deleteAfterPlayback = false,
                            onPcmLevel = synthesis.onPcmLevel)
                    } else if (synthesis.generation == playbackGeneration) {
                        finishPlayback()
                    }
                    return
                }
                if (utteranceId != null && utteranceId == activeUtteranceId) finishPlayback(true)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleTtsError(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleTtsError(utteranceId)
            }
        })
    }

    fun speak(
        text: String,
        scope: CoroutineScope,
        voiceIdOverride: String? = null,
        onFinished: (() -> Unit)? = null,
        recordingTarget: File? = null,
        source: String = "phone_direct",
        onPcmFrame: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
    ) {
        if (!prefs.getBoolean("tts_enabled", true) || text.isBlank()) {
            onFinished?.invoke()
            return
        }
        stop()
        lastPlaybackSucceeded = false
        lastError = ""
        completionCallback = onFinished
        val requestGeneration = ++playbackGeneration
        if (prefs.getString("tts_provider", "system") == "minimax") {
            scope.launch {
                runCatching { minimaxStream.speak(text, voiceIdOverride ?: resolveCharacterVoiceId(text),
                    onAudioStarted = { if (requestGeneration == playbackGeneration) onPlaybackState?.invoke(true) },
                    recordingTarget = recordingTarget, onPcmFrame = onPcmFrame,
                    onPosition = { if (requestGeneration == playbackGeneration) onPlaybackPosition?.invoke(it) }) }
                    .onSuccess { completed -> if (requestGeneration == playbackGeneration) finishPlayback(completed) }
                    .onFailure { error -> if (requestGeneration == playbackGeneration) reportVoiceFailure(error) }
            }
        } else if (prefs.getString("tts_provider", "system") == "elevenlabs") {
            scope.launch {
                runCatching { elevenSpeech.speak(text, voiceIdOverride,
                    onStarted = { if (requestGeneration == playbackGeneration) onPlaybackState?.invoke(true) },
                    recordingTarget = recordingTarget, source = source,
                    onPcmFrame = onPcmFrame,
                    onPosition = { if (requestGeneration == playbackGeneration) onPlaybackPosition?.invoke(it) }) }.onSuccess { complete -> if (requestGeneration == playbackGeneration) finishPlayback(complete) }
                    .onFailure { error ->
                        if (requestGeneration == playbackGeneration) {
                            reportVoiceFailure(error)
                            if (error.message.orEmpty().startsWith("ElevenLabs ")) {
                                runCatching {
                                    LuluRepositories.performance.recordError(
                                        source = "语音合成", title = "ElevenLabs · $source",
                                        message = error.message.orEmpty(),
                                    )
                                }
                            }
                        }
                    }
            }
        } else if (prefs.getString("tts_provider", "system") == "moss") {
            scope.launch {
                runCatching {
                    mossSpeech.speak(text, voiceIdOverride ?: resolveCharacterVoiceId(text),
                        onAudioStarted = { if (requestGeneration == playbackGeneration) onPlaybackState?.invoke(true) },
                        recordingTarget = recordingTarget, source = source, onPcmFrame = onPcmFrame,
                        onPosition = { if (requestGeneration == playbackGeneration) onPlaybackPosition?.invoke(it) })
                }.onSuccess { complete -> if (requestGeneration == playbackGeneration) finishPlayback(complete) }
                    .onFailure { error -> if (requestGeneration == playbackGeneration) reportVoiceFailure(error) }
            }
        } else {
            speakWithSystem(text, requestGeneration)
        }
    }

    /** Generates speech once, persists the audio file, then plays that exact file. */
    fun speakAndCache(
        text: String,
        cacheBaseFile: File,
        scope: CoroutineScope,
        voiceIdOverride: String? = null,
        onFinished: (() -> Unit)? = null,
        allowGeneration: () -> Boolean = { true },
        source: String = "manual_read",
        onPcmLevel: ((Float) -> Unit)? = null,
    ) = speakAndCache(text, cacheBaseFile, scope, voiceIdOverride, onFinished, allowGeneration, source, onPcmLevel, null)

    fun speakAndCache(
        text: String, cacheBaseFile: File, scope: CoroutineScope, voiceIdOverride: String?,
        onFinished: (() -> Unit)?, allowGeneration: () -> Boolean, source: String,
        onPcmLevel: ((Float) -> Unit)?, ticket: ChatVoiceTicket?,
    ) {
        if (!allowGeneration() || !prefs.getBoolean("tts_enabled", true) || text.isBlank()) {
            onFinished?.invoke()
            return
        }
        stop()
        lastPlaybackSucceeded = false
        lastError = ""
        completionCallback = onFinished
        val requestGeneration = ++playbackGeneration
        cacheBaseFile.parentFile?.mkdirs()

        val existing = cachedAudioFile(cacheBaseFile)
        if (existing != null) {
            existing.setLastModified(System.currentTimeMillis())
            playAudioFile(existing, requestGeneration, deleteAfterPlayback = false,
                onPcmLevel = onPcmLevel, ticket = ticket)
            return
        }

        if (prefs.getString("tts_provider", "system") in setOf("minimax", "elevenlabs", "moss")) {
            val target = File(cacheBaseFile.parentFile, "${cacheBaseFile.name}.mp3")
            synthesisJob = scope.launch {
                runCatching {
                    ensureActive()
                    check(allowGeneration() && requestGeneration == playbackGeneration) { "语音生成已关闭" }
                    val result = when (prefs.getString("tts_provider", "system")) {
                        "elevenlabs" -> elevenSpeech.synthesize(text, voiceIdOverride, source)
                        "moss" -> mossSpeech.synthesize(text, voiceIdOverride, source)
                        else -> requestMiniMaxAudio(text, voiceIdOverride) {
                            allowGeneration() && requestGeneration == playbackGeneration
                        }
                    }
                    check(allowGeneration() && prefs.getBoolean("tts_enabled", true) &&
                        requestGeneration == playbackGeneration) { "语音播放已关闭，丢弃未播放的合成结果" }
                    result
                }
                    .onSuccess { bytes ->
                        if (requestGeneration == playbackGeneration) {
                            if (ticket == null) target.writeBytes(bytes) else {
                                val staged = ticket.stage(appContext.cacheDir)
                                val published = try {
                                    staged.writeBytes(bytes)
                                    allowGeneration() && ticket.publish(staged, target)
                                } catch (error: Exception) {
                                    if (requestGeneration == playbackGeneration) reportVoiceFailure(error)
                                    return@launch
                                } finally { staged.delete() }
                                if (!published) {
                                    if (requestGeneration == playbackGeneration) finishPlayback()
                                    return@launch
                                }
                            }
                            playAudioFile(target, requestGeneration, deleteAfterPlayback = false,
                                onPcmLevel = onPcmLevel, ticket = ticket)
                        }
                    }
                    .onFailure { error ->
                        if (requestGeneration == playbackGeneration) {
                            if (ticket?.withdrawn == true) finishPlayback() else reportVoiceFailure(error)
                        }
                    }
            }
        } else {
            synthesizeSystemToCache(
                text = text,
                target = File(cacheBaseFile.parentFile, "${cacheBaseFile.name}.wav"),
                generation = requestGeneration,
                ticket = ticket,
                allowed = allowGeneration,
                onPcmLevel = onPcmLevel,
            )
        }
    }

    /** Generate a durable attachment, never audible until the owner taps play. */
    suspend fun synthesizeVoiceNoteToCache(text: String, base: File, voiceId: String?, ticket: ChatVoiceTicket): Boolean {
        if (ticket.withdrawn || !prefs.getBoolean("tts_enabled", true) || text.isBlank()) return false
        if (cachedAudioFile(base) != null) return true
        base.parentFile?.mkdirs()
        val provider = prefs.getString("tts_provider", "system")
        val extension = if (provider in setOf("elevenlabs", "minimax", "moss")) "mp3" else "wav"
        val target = File(base.parentFile, "${base.name}.$extension")
        val temporary = ticket.stage(appContext.cacheDir)
        return try {
            if (provider == "system") {
                val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val completed = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val voice = TextToSpeech(appContext) { status ->
                    if (!ready.isCompleted) ready.complete(status == TextToSpeech.SUCCESS)
                }
                try {
                    if (kotlinx.coroutines.withTimeoutOrNull(12_000L) { ready.await() } != true) return false
                    voice.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) { if (!completed.isCompleted) completed.complete(true) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { if (!completed.isCompleted) completed.complete(false) }
                        override fun onError(utteranceId: String?, errorCode: Int) { if (!completed.isCompleted) completed.complete(false) }
                    })
                    if (ticket.withdrawn || voice.synthesizeToFile(text, null, temporary, "note-${base.name}") != TextToSpeech.SUCCESS ||
                        kotlinx.coroutines.withTimeoutOrNull(45_000L) { completed.await() } != true) return false
                } finally { voice.shutdown() }
            } else {
                if (ticket.withdrawn) return false
                val bytes = when (provider) {
                    "elevenlabs" -> elevenSpeech.synthesize(text, voiceId, "chat_voice_note")
                    "moss" -> mossSpeech.synthesize(text, voiceId, "chat_voice_note")
                    else -> requestMiniMaxAudio(text, voiceId) { !ticket.withdrawn }
                }
                if (ticket.withdrawn || bytes.isEmpty()) return false
                withContext(Dispatchers.IO) { temporary.writeBytes(bytes) }
            }
            if (!prefs.getBoolean("tts_enabled", true) || !temporary.exists() || temporary.length() <= 0L) return false
            withContext(Dispatchers.IO) { ticket.publish(temporary, target) }
        } finally { if (temporary.exists()) temporary.delete() }
    }

    fun playCached(file: File, onFinished: (() -> Unit)? = null): Boolean = playCached(file, null, onFinished)

    fun playCached(file: File, ticket: ChatVoiceTicket?, onFinished: (() -> Unit)?): Boolean {
        if (ticket?.withdrawn == true || !file.exists() || file.length() <= 0L) return false
        stop()
        lastPlaybackSucceeded = false
        lastError = ""
        completionCallback = onFinished
        val generation = ++playbackGeneration
        file.setLastModified(System.currentTimeMillis())
        playAudioFile(file, generation, deleteAfterPlayback = false, ticket = ticket)
        return player != null
    }

    fun cachedAudioFile(cacheBaseFile: File): File? {
        val mp3 = File(cacheBaseFile.parentFile, "${cacheBaseFile.name}.mp3")
        if (mp3.exists() && mp3.length() > 0L) return mp3
        val wav = File(cacheBaseFile.parentFile, "${cacheBaseFile.name}.wav")
        if (wav.exists() && wav.length() > 0L) return wav
        return null
    }

    suspend fun previewElevenLabs(text: String, voiceId: String? = null): Result<Unit> = runCatching {
        stop()
        lastPlaybackSucceeded = false
        val generation = ++playbackGeneration
        val complete = elevenSpeech.speak(text, voiceId, onStarted = { onPlaybackState?.invoke(true) }, source = "voice_preview")
        check(generation == playbackGeneration && complete) { "试听已取消或播放未完成" }
        finishPlayback(true)
    }.onFailure { onPlaybackState?.invoke(false) }

    suspend fun previewMiniMax(text: String): Result<Unit> = runCatching {
        stop()
        val requestGeneration = ++playbackGeneration
        val audio = requestMiniMaxAudio(text.trim().ifBlank { "你好，我是露露。这个声音听起来还合适吗？" })
        check(requestGeneration == playbackGeneration) { "试听已取消" }
        val audioFile = File.createTempFile("minimax-preview-", ".mp3", appContext.cacheDir)
        audioFile.writeBytes(audio)
        playAudioFile(audioFile, requestGeneration, deleteAfterPlayback = true)
    }

    suspend fun previewMoss(text: String): Result<Unit> = runCatching {
        stop()
        lastPlaybackSucceeded = false
        val id = ++playbackGeneration
        val bytes = mossSpeech.synthesize(text, null, "voice_preview")
        check(id == playbackGeneration) { "试听已取消" }
        val file = File.createTempFile("moss-preview-", ".mp3", appContext.cacheDir)
        file.writeBytes(bytes)
        playAudioFile(file, id, deleteAfterPlayback = true)
    }

    fun stop() {
        val (stoppedPlayer, stoppedLevel, stoppedTemp) = synchronized(filePlaybackLock) {
            playbackGeneration++
            Triple(player, playbackWavLevel, activePlaybackTemp).also {
                player = null
                playbackWavLevel = null
                activePlaybackTemp = null
            }
        }
        try {
            stoppedPlayer?.release()
        } finally {
            stoppedLevel?.close()
            stoppedTemp?.delete()
        }
        positionHandler.removeCallbacksAndMessages(null)
        synthesisJob?.cancel()
        synthesisJob = null
        audioConnection?.disconnect()
        audioConnection = null
        minimaxStream.stop()
        elevenSpeech.stop()
        mossSpeech.stop()
        activeUtteranceId = null
        val stoppedSynthesis = synchronized(filePlaybackLock) {
            pendingSynthesis.also { pendingSynthesis = null }
        }
        stoppedSynthesis?.file?.delete()
        systemTts.stop()
        onPlaybackState?.invoke(false)
        val callback = completionCallback
        completionCallback = null
        callback?.invoke()
    }

    fun shutdown() {
        prefs.unregisterOnSharedPreferenceChangeListener(enableListener)
        stop()
        systemTts.shutdown()
    }

    private fun configureSystemTts() {
        systemTts.setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val locale = Locale.forLanguageTag(prefs.getString("tts_language", "zh-CN") ?: "zh-CN")
        systemTts.language = locale
        systemTts.setSpeechRate(prefs.getFloat("tts_rate", 1f))
        systemTts.setPitch(prefs.getFloat("tts_pitch", 1f))
    }

    private fun speakWithSystem(text: String, generation: Long) {
        configureSystemTts()
        val utteranceId = "lulu-$generation-${System.nanoTime()}"
        activeUtteranceId = utteranceId
        val result = systemTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) finishPlayback()
    }

    private fun synthesizeSystemToCache(
        text: String, target: File, generation: Long, onPcmLevel: ((Float) -> Unit)? = null,
        ticket: ChatVoiceTicket? = null, allowed: () -> Boolean = { true },
    ) {
        configureSystemTts()
        target.parentFile?.mkdirs()
        val staged = ticket?.stage(appContext.cacheDir) ?: target
        staged.delete()
        val utteranceId = "lulu-cache-$generation-${System.nanoTime()}"
        if (ticket != null && (!allowed() || ticket.withdrawn)) { finishPlayback(); return }
        val pending = PendingSynthesis(utteranceId, generation, staged, text, onPcmLevel, ticket, target, allowed)
        pendingSynthesis = pending
        val result = systemTts.synthesizeToFile(text, null, staged, utteranceId)
        if (result == TextToSpeech.ERROR) {
            if (ticket != null) { completeChatSynthesis(pending, failed = true); return }
            pendingSynthesis = null
            staged.delete()
            if (generation == playbackGeneration) speakWithSystem(text, generation)
        }
    }

    // A system-TTS callback may come from Binder after a delete, after stop or even after
    // another request has acquired this engine. It owns only its own temporary output.
    private fun completeChatSynthesis(pending: PendingSynthesis, failed: Boolean) {
        val ticket = pending.ticket ?: return
        positionHandler.post {
            if (pendingSynthesis !== pending || playbackGeneration != pending.generation) {
                pending.file.delete()
                return@post
            }
            pendingSynthesis = null
            val allowed = !ticket.withdrawn && pending.allowed()
            val published = allowed && !failed && ticket.publish(pending.file, pending.target)
            pending.file.delete()
            when {
                published -> playAudioFile(pending.target, pending.generation, false, pending.onPcmLevel, ticket)
                failed && allowed && !ticket.withdrawn -> speakWithSystem(pending.fallbackText, pending.generation)
                else -> finishPlayback()
            }
        }
    }

    private fun handleTtsError(utteranceId: String?) {
        val synthesis = pendingSynthesis
        if (utteranceId != null && synthesis?.utteranceId == utteranceId) {
            if (synthesis.ticket != null) {
                completeChatSynthesis(synthesis, failed = true)
                return
            }
            pendingSynthesis = null
            synthesis.file.delete()
            if (synthesis.generation == playbackGeneration) {
                speakWithSystem(synthesis.fallbackText, synthesis.generation)
            }
            return
        }
        if (utteranceId != null && utteranceId == activeUtteranceId) finishPlayback()
    }

    private suspend fun requestMiniMaxAudio(text: String, voiceIdOverride: String? = null, allowed: () -> Boolean = { true }): ByteArray = withContext(Dispatchers.IO) {
        kotlin.coroutines.coroutineContext.ensureActive()
        check(allowed()) { "语音生成已关闭" }
        val apiKey = prefs.getString("minimax_api_key", "").orEmpty().trim()
        val voiceId = voiceIdOverride
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: resolveCharacterVoiceId(text)
            ?: prefs.getString("minimax_voice_id", "").orEmpty().trim()
        require(apiKey.isNotBlank()) { "MiniMax API Key 未配置" }
        require(voiceId.isNotBlank()) { "MiniMax Voice ID 未配置：请在角色设置填写 Voice ID，或配置默认 Voice ID" }
        val endpoint = prefs.getString("minimax_endpoint", DEFAULT_MINIMAX_ENDPOINT)
            .orEmpty().trim().ifBlank { DEFAULT_MINIMAX_ENDPOINT }
        val groupId = prefs.getString("minimax_group_id", "").orEmpty().trim()
        val requestUrl = if (groupId.isBlank()) {
            endpoint
        } else {
            val separator = if (endpoint.contains('?')) '&' else '?'
            "$endpoint${separator}GroupId=${URLEncoder.encode(groupId, Charsets.UTF_8.name())}"
        }
        val connection = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
        }
        val payload = JSONObject().apply {
            put("model", prefs.getString("minimax_model", "speech-2.8-turbo"))
            put("text", text)
            put("stream", false)
            put("output_format", "hex")
            put("language_boost", prefs.getString("minimax_language_boost", "auto"))
            put("voice_setting", JSONObject().apply {
                put("voice_id", voiceId)
                put("speed", prefs.getFloat("minimax_speed", 1f).toDouble())
                put("vol", prefs.getFloat("minimax_volume", 1f).toDouble())
                put("pitch", prefs.getInt("minimax_pitch", 0))
            })
            put("audio_setting", JSONObject().apply {
                put("sample_rate", 32_000)
                put("bitrate", 128_000)
                put("format", "mp3")
                put("channel", 1)
            })
        }
        audioConnection = connection
        try {
            kotlin.coroutines.coroutineContext.ensureActive()
            check(allowed()) { "语音生成已关闭" }
            connection.outputStream.use { it.write(payload.toString().toByteArray()) }
            val body = (if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = JSONObject(body)
            val statusCode = json.optJSONObject("base_resp")?.optInt("status_code", -1) ?: -1
            if (connection.responseCode !in 200..299 || statusCode != 0) {
                val status = json.optJSONObject("base_resp")?.optString("status_msg").orEmpty()
                val hint = when {
                    endpoint.contains("minimax.io") -> "当前是国际线路；国内账号请改选国内线路并填写 Group ID。"
                    endpoint.contains("minimax.chat") && groupId.isBlank() -> "国内兼容线路需要填写 Group ID。"
                    else -> "请核对 API Key、Group ID、Voice ID 与账号所属区域。"
                }
                error("${status.ifBlank { "MiniMax 语音请求失败" }}（HTTP ${connection.responseCode} / $statusCode）\n$hint")
            }
            json.getJSONObject("data").getString("audio").hexToBytes()
        } finally {
            connection.disconnect()
            if (audioConnection === connection) audioConnection = null
        }
    }

    /**
     * Voice calls append the speaking character's bubbles immediately before asking TTS to read the
     * combined turn. Match either one bubble or the exact consecutive bubble sequence, so group calls
     * can switch MiniMax Voice ID when A finishes and B starts even though each turn is read as a block.
     */
    private fun resolveCharacterVoiceId(text: String): String? {
        val speech = text.trim()
        if (speech.isBlank()) return null
        return MigratedDomainStores.chat.conversations.value
            .asSequence()
            .mapNotNull { conversation ->
                val timeline = MigratedDomainStores.chat.messages(conversation.id).value
                var best: Triple<java.time.Instant, String, String>? = null
                for (start in timeline.indices.reversed()) {
                    val first = timeline[start]
                    if (first.sender != LuluChatMessage.Sender.Character) continue
                    val characterId = first.authorCharacterId
                        ?.takeIf(String::isNotBlank)
                        ?: conversation.characterId
                    val voiceId = CharacterVoicePreferenceStore.playbackVoiceId(characterId) ?: continue
                    val parts = mutableListOf<String>()
                    var latestAt = first.createdAt
                    var cursor = start
                    while (cursor < timeline.size) {
                        val candidate = timeline[cursor]
                        if (candidate.sender != LuluChatMessage.Sender.Character) break
                        val candidateCharacterId = candidate.authorCharacterId
                            ?.takeIf(String::isNotBlank)
                            ?: conversation.characterId
                        if (candidateCharacterId != characterId) break
                        parts += candidate.content.trim()
                        latestAt = candidate.createdAt
                        val combined = parts.joinToString("\n").trim()
                        when {
                            combined == speech -> {
                                best = Triple(latestAt, voiceId, characterId)
                                break
                            }
                            !speech.startsWith(combined) -> break
                        }
                        cursor += 1
                    }
                    if (best != null) break
                }
                best
            }
            .maxByOrNull { it.first }
            ?.second
    }

    private fun playAudioFile(file: File, generation: Long, deleteAfterPlayback: Boolean,
        onPcmLevel: ((Float) -> Unit)? = null, ticket: ChatVoiceTicket? = null) {
        if (generation != playbackGeneration || ticket?.withdrawn == true) {
            if (deleteAfterPlayback) file.delete()
            if (generation == playbackGeneration) finishPlayback()
            return
        }
        val target = MediaPlayer()
        var level: CallSpeechWavLevel? = null
        fun complete(error: Exception?) {
            val owned = synchronized(filePlaybackLock) {
                if (player !== target) false else {
                    player = null
                    playbackWavLevel = null
                    activePlaybackTemp = null
                    true
                }
            }
            if (!owned) return
            runCatching { target.release() }
            level?.close()
            if (deleteAfterPlayback) file.delete()
            if (generation == playbackGeneration) {
                if (error == null) finishPlayback(true) else reportVoiceFailure(error)
            }
        }
        var started = false
        var failure: Exception? = null
        try {
            target.apply {
                setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                if (android.os.Build.VERSION.SDK_INT >= 28) CallAudioRoute.preferredOutput?.let {
                    check(setPreferredDevice(it)) { "系统未接受电话声音输出设备" }
                }
                setDataSource(file.absolutePath)
                setOnCompletionListener { complete(null) }
                setOnErrorListener { _, what, extra ->
                    complete(IllegalStateException("音频播放失败（$what/$extra），请重试"))
                    true
                }
                prepare()
            }
            if (onPcmLevel != null) level = CallSpeechWavLevel.open(file)
            // Only the generation that still owns the engine may start a prepared player.
            // Preparing and notifying external callbacks must not hold this lock.
            val previous = synchronized(filePlaybackLock) {
                if (generation != playbackGeneration || ticket?.withdrawn == true) null
                else {
                    target.start()
                    started = true
                    Triple(player, playbackWavLevel, activePlaybackTemp).also {
                        player = target
                        playbackWavLevel = level
                        // Preview callers allocate exclusive paths with File.createTempFile.
                        activePlaybackTemp = file.takeIf { deleteAfterPlayback }
                    }
                }
            }
            try {
                previous?.first?.release()
            } finally {
                previous?.second?.close()
                previous?.third?.delete()
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            if (!started) {
                runCatching { target.release() }
                level?.close()
                if (deleteAfterPlayback) file.delete()
            }
        }
        if (!started) {
            if (generation == playbackGeneration) {
                if (failure != null) reportVoiceFailure(failure) else finishPlayback()
            }
            return
        }
        if (generation != playbackGeneration || player !== target) return
        onPlaybackState?.invoke(true)
        if (onPlaybackPosition != null || (onPcmLevel != null && playbackWavLevel != null)) {
            positionHandler.post(object : Runnable {
                override fun run() {
                    if (player !== target || generation != playbackGeneration) return
                    runCatching {
                        val position = target.currentPosition.toLong()
                        onPlaybackPosition?.invoke(position)
                        if (onPcmLevel != null) playbackWavLevel?.levelAt(position)?.let(onPcmLevel)
                    }
                    positionHandler.postDelayed(this, 100)
                }
            })
        }
    }

    private fun reportVoiceFailure(error: Throwable) {
        lastError = error.message.orEmpty().ifBlank { "声线合成失败，请重试或使用字幕" }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(appContext, lastError, android.widget.Toast.LENGTH_LONG).show()
        }
        finishPlayback()
    }

    private fun finishPlayback(success: Boolean = false) {
        positionHandler.removeCallbacksAndMessages(null)
        playbackWavLevel?.close()
        playbackWavLevel = null
        lastPlaybackSucceeded = success
        onPlaybackState?.invoke(false)
        activeUtteranceId = null
        val callback = completionCallback
        completionCallback = null
        callback?.invoke()
    }

    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0) { "MiniMax 返回了无效音频" }
        return ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    companion object {
        const val DEFAULT_MINIMAX_ENDPOINT = "https://api.minimaxi.com/v1/t2a_v2"
    }
}
