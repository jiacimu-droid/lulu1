package com.jiacimu.lulu

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real PCM + segmented cloud ASR, independent of ElevenLabs/MiniMax speech synthesis. */
internal class ProviderCallInput(private val context: Context, private val scope: CoroutineScope,
    private val sttEngine: String,
    private val elevenPath: CallVoiceConfiguration.ElevenInputPath,
    private val elevenModel: String,
    private val accept: () -> Boolean, private val onReady: () -> Unit,
    private val onLevel: (Float) -> Unit, private val onSpeech: () -> Unit,
    private val onCaptureFinished: () -> Unit = {},
    private val onPartial: (String) -> Unit, private val onText: (String, String?) -> Unit,
    private val onStatus: (String) -> Unit, private val onError: (String) -> Unit,
    private val scribeTurns: ScribeTurnDelivery? = null,
    private val onNoSpeech: () -> Unit = { onError("没有识别出文字，请再说一次") }) {
    private val microphone = CallAudioInput(scope)
    private val realtimeCapture = RealtimeCaptureOwner<ElevenLabsRealtimeStt>(microphone::stop)
    // Snapshot once per input instance; hot-switch creates a new instance after the utterance finishes.
    private val localModel = LocalWhisperModels.selected(context)
    private val acousticEnabled = context.getSharedPreferences("lulu_advanced_settings", 0)
        .getBoolean("call_acoustic_cues_enabled", true)
    private val realtimeAcoustics = VoiceAcousticAnalyzer()
    private val realtimeSources = mutableMapOf<ElevenLabsRealtimeStt, ScribeTurnDelivery.Source>()
    private var transcription: Job? = null
    @Volatile private var realtime: ElevenLabsRealtimeStt? = null
    // The old realtime socket can finish an already spoken sentence while a
    // fresh microphone session opens after unmute. Audit/close by socket, never
    // accidentally close the newly opened recognizer.
    private val realtimeStartedAtElapsed = mutableMapOf<ElevenLabsRealtimeStt, Long>()

    private fun closeRealtimeSession(running: ElevenLabsRealtimeStt? = realtime) {
        val target = running ?: return
        val started = realtimeStartedAtElapsed.remove(target) ?: return
        realtimeCapture.release(target)
        if (realtime === target) realtime = null
        target.stop()
        realtimeSources.remove(target)?.close()
        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
        VoiceUsageAudit.record(context, "ElevenLabs", "stt_realtime_session", 0,
            elevenModel, audioMs = target.sentAudioMillis(), durationMs = elapsed)
    }
    private val activeConnections = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())
    @Volatile private var generation = 0L
    @Volatile private var capturingVoice = false
    private data class AudioChunk(val pcm: ByteArray, val isFinal: Boolean)
    private var segments: Channel<AudioChunk>? = null
    @Volatile private var capturePaused = false
    private val queuedChunks = AtomicInteger()
    private val presentingChunk = AtomicLong(-1L)
    @Volatile private var currentPhrase = ""
    private var pauseReleaseJob: Job? = null
    // A final PCM segment can still be queued, transcribing, or awaiting
    // delivery after Android's voice activity flag has gone idle.
    @Volatile private var finalTranscriptPending = false
    val hasPendingUtterance: Boolean get() =
        capturingVoice || queuedChunks.get() > 0 || finalTranscriptPending ||
            currentPhrase.isNotBlank() || scribeTurns?.hasWaitingText == true || realtimeStartedAtElapsed.keys.any { it.hasPendingUtterance }

    /** Realtime streams live PCM; batch Scribe automatically uploads
     * finished PCM segments through the existing ordered cloud-ASR queue. */
    val usesServerVad: Boolean get() =
        elevenPath == CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME
    /** Audio may have reached Scribe before its first partial callback arrives. */
    val hasBufferedRealtimeAudio: Boolean get() = realtime?.hasCapturedAudio == true

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun start(startMuted: Boolean = false) {
        stop()
        val epoch = generation
        queuedChunks.set(0)
        presentingChunk.set(-1)
        currentPhrase = ""
        realtimeAcoustics.clear()
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        when (elevenPath) {
            CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME -> {
                // Switching while muted must not briefly open a billable socket,
                // but muted gates CAPTURE, not connection: dial() starts muted,
                // and onReady is the only signal that moves Dialing to Connected.
                // Without it the incoming-call overlay waits forever. Signal ready
                // now; resumeCapture() opens the fresh socket on explicit unmute.
                capturePaused = startMuted
                if (!startMuted) startRealtime(epoch, prefs) else onReady()
                return
            }
            CallVoiceConfiguration.ElevenInputPath.SEGMENTED_UPLOAD -> {
                // No per-turn buttons: local speech activity captures PCM and
                // the upload endpoint receives it only AFTER a bounded chunk or
                // natural end of phrase. Keep one ordered transcript per turn.
                onStatus("${CallVoiceConfiguration.elevenSttLabel(elevenModel)} 已选择 · 停顿后上传识别")
            }
            CallVoiceConfiguration.ElevenInputPath.OTHER -> Unit
        }
        if (sttEngine == "local") {
            onStatus("本地 Whisper ${localModel.id} · 离线识别，无云端转写费用")
        }
        // A running user monologue can outlast cloud upload latency; never
        // silently drop earlier chunks because an arbitrary six-item queue filled.
        val queue = Channel<AudioChunk>(Channel.UNLIMITED)
        segments = queue
        // A second utterance must not cancel or discard the first utterance
        // while cloud ASR is still working. Serialize responses in mic order.
        transcription = scope.launch {
            // Run local inference or cloud recognition in capture order. Preserve
            // the original PCM order when assembling the final transcript.
            val completed = Channel<Triple<Long, AudioChunk, Deferred<Result<String>>>>(Channel.UNLIMITED)
            val permits = kotlinx.coroutines.sync.Semaphore(2)
            val producer = launch {
                var nextId = 0L
                try {
                    for (chunk in queue) {
                        permits.acquire()
                        val id = nextId++
                        val task = async(Dispatchers.IO) {
                            try {
                                Result.success(if (chunk.pcm.isEmpty()) "" else transcribe(chunk.pcm) { partial ->
                                    if (epoch == generation && id == presentingChunk.get()) {
                                        onPartial(PhoneTranscriptAssembler.combine(currentPhrase, partial))
                                    }
                                })
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (failure: Exception) {
                                Result.failure(failure)
                            } finally {
                                permits.release()
                            }
                        }
                        completed.send(Triple(id, chunk, task))
                    }
                } finally {
                    completed.close()
                }
            }
            val phrase = StringBuilder()
            val phraseAcoustics = if (acousticEnabled) VoiceAcousticAnalyzer() else null
            var failed = false
            try {
                for ((id, chunk, task) in completed) {
                    presentingChunk.set(id)
                    currentPhrase = phrase.toString()
                    val result = task.await()
                    if (epoch != generation) break
                    if (phraseAcoustics != null && chunk.pcm.isNotEmpty()) {
                        // A separate local computation; never a second cloud STT or LLM call.
                        withContext(Dispatchers.Default) { phraseAcoustics.consume(chunk.pcm) }
                    }
                    result.onSuccess { spoken ->
                        if (spoken.isNotBlank() && !failed) {
                            phrase.clear()
                            phrase.append(PhoneTranscriptAssembler.combine(currentPhrase, spoken))
                            currentPhrase = phrase.toString()
                            onPartial(currentPhrase)
                        }
                    }.onFailure { failure ->
                        failed = true
                        onError("这一段语音转写失败，不能当作完整句子发送：${failure.message}")
                    }
                    queuedChunks.decrementAndGet()
                    if (!chunk.isFinal) continue
                    // ElevenLabs batch Scribe already waited for the configured
                    // microphone VAD silence BEFORE uploading this final chunk.
                    // Adding a second 0.9–3.2s breath timer after network ASR
                    // made even healthy requests feel stuck. Other providers
                    // retain their original continuation policy.
                    val extraWait = CallVoiceConfiguration.postAsrContinuationMillis(
                        sttEngine, capturePaused, phrase.toString())
                    if (extraWait > 0L) delay(extraWait)
                    if (epoch != generation || capturingVoice || queuedChunks.get() > 0) continue
                    val acousticNote = phraseAcoustics?.finish()
                    try {
                        if (!failed && phrase.isNotBlank()) onText(phrase.toString().trim(), acousticNote)
                        else if (!failed) onNoSpeech()
                    } finally {
                        phrase.clear()
                        currentPhrase = ""
                        finalTranscriptPending = false
                        failed = false
                    }
                }
            } finally {
                producer.cancel()
            }
        }
        // Same rule as the realtime branch: a muted start must not open the
        // microphone, but must still report ready so the call can connect.
        // resumeCapture() starts the microphone on explicit unmute.
        capturePaused = startMuted
        if (!startMuted) startMicrophone(epoch, queue, prefs) else onReady()
    }

    private fun startRealtime(
        epoch: Long,
        prefs: android.content.SharedPreferences,
    ) {
        val key = prefs.getString("eleven_api_key", "").orEmpty().trim()
        if (key.isBlank()) {
            onError("请先配置 ElevenLabs API Key")
            return
        }
        val source = scribeTurns?.open()
        lateinit var recognizer: ElevenLabsRealtimeStt
        recognizer = ElevenLabsRealtimeStt(
            scope = scope,
            apiKey = key,
            modelId = elevenModel,
            vadThreshold = PhoneMicSegmentPolicy.realtimeVadThreshold(prefs.getFloat("voice_vad_threshold", 195f)),
            active = { epoch == generation },
            onSpeech = {
                // Delayed server events for an already muted utterance must
                // not revoke its original capture authorization.
                if (epoch == generation && !capturePaused && realtime === recognizer) {
                    capturingVoice = true
                    onSpeech()
                }
            },
            onCaptureFinished = {
                if (epoch == generation && !capturePaused && realtime === recognizer) {
                    capturingVoice = false
                    onCaptureFinished()
                }
            },
            endSilenceMs = prefs.getInt("voice_end_silence_ms", 2_500),
            onPartial = { if (epoch == generation) {
                source?.preview(it)
                if (realtime === recognizer) onPartial(it)
            } },
            onText = { if (epoch == generation) {
                val note = if (acousticEnabled && (source == null || (realtime === recognizer && !capturePaused)))
                    realtimeAcoustics.finish() else null
                if (source != null) source.submit(it, note) else onText(it, note)
            } },
            onError = { if (epoch == generation && realtime === recognizer) onError(it) },
            onNoSpeech = {
                if (epoch == generation && realtime === recognizer) {
                    capturingVoice = false
                    realtimeAcoustics.finish()
                    onNoSpeech()
                }
            },
            onTerminalFailure = { message ->
                if (epoch == generation) {
                    // The transport can die after the call is already connected.
                    // Stop its own mic before notifying the call state. An old
                    // muted socket must not stop a newer capture after unmute.
                    val ownedCapture = realtimeCapture.release(recognizer)
                    closeRealtimeSession(recognizer)
                    if (ownedCapture) {
                        capturingVoice = false
                        onError(message)
                    }
                }
            },
            onProvisionalMuteResult = {
                if (epoch == generation && realtime === recognizer)
                    onStatus("麦克风已关闭：最终字幕未返回，已保留屏幕上识别的文字")
            },
        )
        realtime = recognizer
        realtimeStartedAtElapsed[recognizer] = SystemClock.elapsedRealtime()
        if (source != null) realtimeSources[recognizer] = source
        realtimeCapture.claim(recognizer)
        onStatus("${CallVoiceConfiguration.elevenSttLabel(elevenModel)} 已选择，正在连接实时识别…")
        try {
            recognizer.start()
        } catch (failure: Exception) {
            closeRealtimeSession(recognizer)
            if (failure is CancellationException) throw failure
            onError("无法启动 Scribe 实时识别，请重试")
            return
        }
        realtimeCapture.whileOwned(recognizer) {
            startRealtimeMicrophone(epoch, prefs, recognizer)
        }
    }

    private fun startRealtimeMicrophone(
        epoch: Long,
        prefs: android.content.SharedPreferences,
        recognizer: ElevenLabsRealtimeStt,
    ) {
        microphone.start(
            accept = { epoch == generation && !capturePaused && realtime === recognizer && accept() },
            onReady = { if (epoch == generation && realtime === recognizer) onReady() },
            onLevel = { if (epoch == generation && realtime === recognizer) onLevel(it) },
            onSpeech = {}, // Scribe transcript events own speech onset/end.
            onFrame = { if (epoch == generation && !capturePaused && realtime === recognizer) {
                if (acousticEnabled) synchronized(realtimeAcoustics) {
                    // A last IO frame may race the main-thread mute snapshot.
                    if (!capturePaused && realtime === recognizer) realtimeAcoustics.consume(it)
                }
                recognizer.audioFrame(it)
            } },
            onSegment = { _, _ -> },
            continuousFrames = true,
            onError = { message ->
                if (epoch == generation && realtimeCapture.release(recognizer)) {
                    closeRealtimeSession(recognizer)
                    capturingVoice = false
                    onError(message)
                }
            },
            threshold = prefs.getFloat("voice_vad_threshold", 195f),
            endSilenceMs = prefs.getInt("voice_end_silence_ms", 2_500),
        )
    }

    private fun startMicrophone(
        epoch: Long,
        queue: Channel<AudioChunk>,
        prefs: android.content.SharedPreferences,
    ) {
        microphone.start(
            accept = { epoch == generation && !capturePaused && accept() },
            onReady = { if (epoch == generation) onReady() },
            onLevel = { value -> if (epoch == generation) onLevel(value) },
            onSpeech = {
                if (epoch == generation) {
                    capturingVoice = true
                    onSpeech()
                }
            },
            onSegment = { bytes, completed ->
                capturingVoice = !completed
                // Muting flips capturePaused before the AudioRecord loop sees
                // accept=false. The final PCM (or empty end marker after prior
                // 12s chunks) is still the user's *already recorded* speech.
                // Never gate that last delivery on the new mute state.
                if (epoch == generation &&
                    PhoneMicSegmentPolicy.shouldQueueCapturedSegment(
                        isFinal = completed, muted = capturePaused,
                        acceptsNewAudio = !capturePaused && accept(),
                    )) {
                    // An ended PCM segment means capture has stopped, even if
                    // cloud recognition still takes time or returns no text.
                    // Releasing the speaking flag must not wait for valid ASR.
                    if (completed) {
                        finalTranscriptPending = true
                        onCaptureFinished()
                    }
                    onStatus(if (completed) "识别完整语句中…" else "持续收音并分段识别中…")
                    queuedChunks.incrementAndGet()
                    if (!queue.trySend(AudioChunk(bytes, completed)).isSuccess) {
                        queuedChunks.decrementAndGet()
                        finalTranscriptPending = false
                        onError("录音队列已关闭，本段语音未提交识别")
                    }
                }
            },
            onError = { message ->
                if (epoch == generation) {
                    capturingVoice = false
                    onError(message)
                }
            },
            threshold = prefs.getFloat("voice_vad_threshold", 195f),
            endSilenceMs = prefs.getInt("voice_end_silence_ms", 2_500),
        )
    }

    fun pauseCapture(allowRealtimeTail: Boolean = false) {
        if (capturePaused) return
        capturePaused = true
        pauseReleaseJob?.cancel()
        // Scribe Realtime previously kept the socket alive by transmitting
        // 100 ms of SILENT PCM every few seconds, even during explicit mute.
        // Close the cloud ASR session as well as releasing AudioRecord.
        if (elevenPath == CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME) {
            capturingVoice = false
            val spokenSession = realtime
            spokenSession?.let(realtimeCapture::release)
            if (spokenSession != null) realtimeSources[spokenSession]?.freeze(
                allowed = allowRealtimeTail && (spokenSession.hasPendingUtterance || spokenSession.hasCapturedAudio),
                pendingText = spokenSession.hasPendingUtterance,
                note = if (acousticEnabled && allowRealtimeTail) realtimeAcoustics.finish() else null,
            )
            spokenSession?.finishCaptureOnMute {
                closeRealtimeSession(spokenSession)
            }
        } else {
            pauseReleaseJob = scope.launch {
                delay(650)
                if (capturePaused) {
                    microphone.stop()
                    capturingVoice = false
                }
            }
        }
        onLevel(0f)
    }

    fun resumeCapture() {
        if (!capturePaused) return
        val queue = segments
        pauseReleaseJob?.cancel()
        pauseReleaseJob = null
        microphone.stop()
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        // Fresh realtime socket ONLY when the user explicitly unmutes.
        // Never leave a Scribe billable keepalive session running through mute.
        if (elevenPath == CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME) {
            realtimeAcoustics.clear()
            capturePaused = false
            startRealtime(generation, prefs)
            return
        }
        if (queue == null) return
        capturePaused = false
        startMicrophone(generation, queue, prefs)
    }

    /** User hold-to-talk notes reuse the SAME selected STT provider on one recorded PCM clip.
     * No second microphone or Android system recognizer activity is opened. */
    internal suspend fun transcribeRecordedPcm(pcm: ByteArray): String {
        require(pcm.size >= 6_400) { "语音太短，请按住再说一次" }
        return transcribe(pcm) {}.trim()
    }

    private suspend fun transcribe(pcm: ByteArray, onIncremental: (String) -> Unit): String =
        when (sttEngine) {
            "local" -> LocalWhisperTranscriber.transcribe(context, localModel, pcm)
            "groq" -> transcribeGroq(pcm)
            "minimax" -> transcribeMiniMax(pcm, onIncremental)
            "elevenlabs" -> transcribeElevenLabs(pcm)
            else -> error("未配置语音转文字线路")
        }

    /**
     * ElevenLabs Scribe batch STT (not ElevenLabs TTS nor its Agent).
     * Real 16 kHz PCM is encapsulated in a WAV and submitted after the
     * existing mic endpoint detector finishes an utterance/chunk.
     */
    private suspend fun transcribeElevenLabs(pcm: ByteArray): String = withContext(Dispatchers.IO) {
        val key = context.getSharedPreferences("lulu_advanced_settings", 0)
            .getString("eleven_api_key", "").orEmpty().trim()
        require(key.isNotBlank()) { "请先在语音识别设置填写 ElevenLabs API Key" }
        val boundary = "lulu-${UUID.randomUUID()}"
        val connection = (URL("https://api.elevenlabs.io/v1/speech-to-text")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("xi-api-key", key)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        activeConnections.add(connection)
        try {
            connection.outputStream.use { output ->
                fun field(name: String, value: String) {
                    output.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                field("model_id", elevenModel)
                field("language_code", "zh")
                field("diarize", "false")
                output.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                output.write(pcmWav(pcm))
                output.write("\r\n--$boundary--\r\n".toByteArray())
            }
            VoiceUsageAudit.record(context, "ElevenLabs", "stt_segment_sent", 0,
                elevenModel, audioMs = pcm.size.toLong() / 32L)
            val status = connection.responseCode
            check(status in 200..299) {
                when (status) {
                    401, 403 -> "ElevenLabs API Key 无效或没有 Scribe 识别权限（HTTP $status）"
                    402, 429 -> "ElevenLabs Scribe 积分不足或超过调用限额（HTTP $status）"
                    else -> "ElevenLabs Scribe 识别请求失败（HTTP $status）"
                }
            }
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                .optString("text").trim()
        } finally {
            connection.disconnect()
            activeConnections.remove(connection)
        }
    }

    private suspend fun transcribeGroq(pcm: ByteArray): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        val key = prefs.getString("groq_asr_key", "").orEmpty().trim()
        require(key.isNotBlank()) { "请在语音设置填写 Groq API Key" }
        val model = prefs.getString("groq_asr_model", "whisper-large-v3-turbo")
            .orEmpty().takeIf { it in setOf("whisper-large-v3", "whisper-large-v3-turbo") }
            ?: "whisper-large-v3-turbo"
        val boundary = "lulu-${UUID.randomUUID()}"
        val connection = (URL("https://api.groq.com/openai/v1/audio/transcriptions")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        activeConnections.add(connection)
        try {
            connection.outputStream.use { out ->
                fun field(name: String, value: String) {
                    out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                field("model", model)
                field("language", "zh")
                field("response_format", "json")
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                out.write(pcmWav(pcm))
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = connection.responseCode
            check(code in 200..299) {
                when (code) {
                    401, 403 -> "Groq API Key 无效或权限不足（HTTP $code）"
                    429 -> "Groq 免费层调用次数/额度已达上限（HTTP 429）"
                    else -> "Groq 语音识别 HTTP $code"
                }
            }
            // Never surface provider response bodies: they may echo user audio text or credentials.
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).optString("text").trim()
        } finally {
            connection.disconnect()
            activeConnections.remove(connection)
        }
    }

    private suspend fun transcribeMiniMax(pcm: ByteArray, onIncremental: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val p = context.getSharedPreferences("lulu_advanced_settings", 0)
        val configured = p.getString("minimax_asr_endpoint", "").orEmpty().trim()
        val endpoint = configured.ifBlank { CallVoiceConfiguration.miniAsrEndpoint(p.getString("minimax_endpoint", LuluSpeechEngine.DEFAULT_MINIMAX_ENDPOINT).orEmpty()) }
        require(URL(endpoint).protocol == "https") { "语音识别接口必须使用 HTTPS" }
        val boundary = "lulu-${UUID.randomUUID()}"
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 30000
            setRequestProperty("Authorization", "Bearer ${p.getString("minimax_api_key", "")}")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            // No fixed language header: MiniMax can then recognize mixed
            // Mandarin/English/Japanese utterances within one conversation.
        }
        activeConnections.add(connection)
        try {
            connection.outputStream.use { out ->
                fun field(name: String, value: String) { out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()) }
                field("model", p.getString("minimax_asr_model", "asr-1.0").orEmpty())
                field("response_format", "json")
                field("stream", "true")
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                out.write(pcmWav(pcm)); out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                // Never display vendor bodies that may reflect credentials or uploaded private speech.
                throw IllegalStateException("HTTP $code（请检查语音识别权限、余额及接口区域）")
            }
            if (connection.contentType.orEmpty().lowercase().contains("text/event-stream")) {
                val transcript = MiniMaxAsrStreamAccumulator()
                var finished = false
                connection.inputStream.bufferedReader().use { reader ->
                    while (!finished) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val raw = line.removePrefix("data:").trim()
                        if (raw == "[DONE]") { finished = true; break }
                        if (raw.isBlank()) continue
                        val event = JSONObject(raw)
                        val status = event.optJSONObject("base_resp")?.optInt("status_code", 0) ?: 0
                        check(status == 0) { "MiniMax 识别服务返回错误码 $status" }
                        val latestText = transcript.accept(event)
                        if (latestText.isNotBlank()) withContext(Dispatchers.Main) {
                            onIncremental(latestText)
                        }
                        finished = event.optBoolean("finish") || event.optBoolean("is_final")
                    }
                }
                check(finished) { "识别流中断，请重新说一次" }
                transcript.value.trim()
            } else {
                val result = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val status = result.optJSONObject("base_resp")?.optInt("status_code", 0) ?: 0
                check(status == 0) { "MiniMax 识别服务返回错误码 $status" }
                result.optString("text").ifBlank {
                    result.optJSONObject("data")?.optString("text").orEmpty()
                }.trim()
            }
        } finally { connection.disconnect(); activeConnections.remove(connection) }
    }

    fun stop() {
        pauseReleaseJob?.cancel()
        pauseReleaseJob = null
        generation++
        capturingVoice = false
        capturePaused = false
        scribeTurns?.stop()
        if (!usesServerVad) microphone.stop()
        closeRealtimeSession()
        realtimeStartedAtElapsed.keys.toList().forEach { closeRealtimeSession(it) }
        realtimeAcoustics.clear()
        segments?.close()
        segments = null
        transcription?.cancel()
        transcription = null
        synchronized(activeConnections) {
            activeConnections.forEach { it.disconnect() }
            activeConnections.clear()
        }
        queuedChunks.set(0)
        presentingChunk.set(-1)
        currentPhrase = ""
        finalTranscriptPending = false
    }
}

/**
 * Main-thread ownership of a phone's Scribe turns. A muted socket can finish in
 * parallel with any number of newer sockets, but never borrows their permission,
 * clears their preview, or consumes their acoustic samples. PCM alone (including
 * playback silence) must not keep later words behind the 7 s first-text timeout.
 */
internal class ScribeTurnDelivery(
    private val scope: CoroutineScope,
    private val sameCallAndInput: () -> Boolean,
    private val liveAllowed: () -> Boolean,
    private val isEcho: (String) -> Boolean,
    private val consumeLive: (accepted: Boolean) -> Unit,
    private val deliver: (text: String, note: String?, preserveInput: Boolean, followedByReadyTurn: Boolean) -> Unit,
) {
    private data class Ready(val source: Long, val send: (late: Boolean, followed: Boolean) -> Unit)
    private var latest = 0L
    private var lastDelivered = 0L
    private val barriers = mutableMapOf<Long, Job>()
    private val ready = mutableListOf<Ready>()
    val hasWaitingText get() = ready.isNotEmpty()

    fun open() = Source(++latest)

    inner class Source(private val id: Long) {
        private var preview = ""
        private var revision = 0L
        private var muteAllowed: Boolean? = null
        private var mutedAt: java.time.Instant? = null
        private var mutedNote: String? = null
        private var ended = false

        fun preview(text: String) {
            if (muteAllowed == null) {
                revision++
                preview = text
            } else if (text.isBlank()) unblock()
        }

        fun freeze(allowed: Boolean, pendingText: Boolean, note: String?) {
            muteAllowed = allowed
            mutedAt = java.time.Instant.now()
            mutedNote = note
            // Only words already present at mute may hold a newer final. Cap
            // ordering at the original drain window even if the server repeats
            // partials. The sockets drain concurrently, not one timeout per turn.
            if (allowed && pendingText && PhoneTranscriptEvidence.isConfirmedSpeech(preview) && !isEcho(preview)) {
                barriers[id] = scope.launch {
                    delay(SCRIBE_MUTE_TEXT_MS)
                    // The transport's normal drain shares this exact deadline.
                    // Let its posted final run first; only delayed retries need the cap.
                    yield()
                    unblock()
                }
            }
            preview = ""
        }

        fun submit(text: String, liveNote: String?) {
            if (ended || !sameCallAndInput()) return
            val frozen = muteAllowed
            if (frozen != null) ended = true
            val accepted = (frozen ?: (id == latest && liveAllowed())) &&
                PhoneTranscriptEvidence.isConfirmedSpeech(text) && !isEcho(text)
            if (id == latest) consumeLive(accepted)
            preview = ""
            if (accepted) {
                val note = if (frozen != null) mutedNote else liveNote
                val atFinal = revision
                ready += Ready(id) { late, followed ->
                    if (sameCallAndInput()) {
                        val sourceNote = if (!late) note else listOfNotNull(note,
                            "【转写时序，非用户原话】本句来自 $mutedAt 关闭的前段麦克风，比已经收到的后段语音更早说出。"
                        ).joinToString("\n")
                        deliver(text, sourceNote, id != latest || atFinal != revision, followed)
                    }
                }
            }
            unblock()
        }

        fun close() {
            ended = true
            unblock()
        }

        private fun unblock() {
            barriers.remove(id)?.cancel()
            if (ready.isEmpty()) return
            val firstBlocked = barriers.keys.minOrNull() ?: Long.MAX_VALUE
            val batch = ready.filter { it.source <= firstBlocked }.sortedBy { it.source }
            ready.removeAll { it.source <= firstBlocked }
            batch.forEachIndexed { i, turn ->
                val late = turn.source < lastDelivered
                lastDelivered = maxOf(lastDelivered, turn.source)
                turn.send(late, i < batch.lastIndex)
            }
        }
    }

    fun stop() {
        barriers.values.forEach { it.cancel() }
        barriers.clear()
        ready.clear()
    }
}
