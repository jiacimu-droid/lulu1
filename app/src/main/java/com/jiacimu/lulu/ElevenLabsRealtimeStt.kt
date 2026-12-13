package com.jiacimu.lulu

import android.util.Base64
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val SCRIBE_MUTE_TEXT_MS = 3_500L

/**
 * Phone-specific Scribe v2 Realtime / v3 Live transport. It is NOT an ElevenLabs Agent,
 * a TTS engine, or a delayed /speech-to-text upload disguised as realtime.
 *
 * Continuous 16 kHz PCM reaches Scribe, including quiet syllables and silence.
 * Server VAD owns segmentation; the phone's amplitude gate never drops speech.
 * Only committed text enters the character model, after a continuation window.
 */
internal class ElevenLabsRealtimeStt(
    private val scope: CoroutineScope,
    private val apiKey: String,
    private val active: () -> Boolean,
    private val onSpeech: () -> Unit,
    private val onCaptureFinished: () -> Unit,
    private val endSilenceMs: Int = 2_500,
    private val onPartial: (String) -> Unit,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onProvisionalMuteResult: () -> Unit = {},
    private val modelId: String = CallVoiceConfiguration.SCRIBE_V2_REALTIME,
    private val endpoint: String = "wss://api.elevenlabs.io/v1/speech-to-text/realtime",
    private val socketFactory: WebSocket.Factory? = null,
    private val onTerminalFailure: (String) -> Unit = onError,
    private val vadThreshold: Double = 0.5,
    private val onNoSpeech: () -> Unit = {},
) {
    private data class Packet(val pcm: ByteArray, val keepalive: Boolean = false, val commit: Boolean = false)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val outgoing = Channel<Packet>(256)
    private val ready = CompletableDeferred<WebSocket>()
    private val closed = AtomicBoolean(false)
    private val reported = AtomicBoolean(false)
    private val lock = Any()
    private val transcript = ScribeRealtimeTranscriptState()
    private val fillerEvidence = RealtimeFillerEvidence()
    private var worker: Job? = null
    private var turnDelay: Job? = null
    private var stalledCommit: Job? = null
    private var socket: WebSocket? = null
    private val lastWireSendAt = AtomicLong(SystemClock.elapsedRealtime())
    private val sentPcmBytes = AtomicLong(0L)
    private val sentKeepaliveBytes = AtomicLong(0L)
    private val capturedPcmBytes = AtomicLong(0L)
    private val muteFinishing = AtomicBoolean(false)
    private var muteFinishJob: Job? = null
    private var onMuteDrained: (() -> Unit)? = null
    private var muteHadSpeechEvidence = false

    /** Audio sent before an explicit mute may not yet have produced any partial. */
    val hasCapturedAudio: Boolean get() = capturedPcmBytes.get() > 0L

    fun sentAudioMillis(): Long = sentPcmBytes.get() / 32L
    fun sentKeepaliveMillis(): Long = sentKeepaliveBytes.get() / 32L

    /** A committed server fragment remains a real, unfinished human turn until
     * the continuation window expires. Call opening and STT hot-swap must not
     * treat this quiet interval as a free microphone. */
    val hasPendingUtterance: Boolean
        get() = synchronized(lock) { transcript.hasPendingText() }

    fun start() {
        check(apiKey.isNotBlank()) { "请先配置 ElevenLabs API Key" }
        require(CallVoiceConfiguration.isElevenRealtime(modelId)) { "不支持的实时识别模型：$modelId" }
        val request = Request.Builder()
            .url(endpoint +
                "?model_id=$modelId&audio_format=pcm_16000" +
                "&language_code=zh&commit_strategy=${CallVoiceConfiguration.realtimeCommitStrategy(modelId)}&keepalive_interval_ms=3000" +
                "&vad_threshold=${vadThreshold.coerceIn(0.1, 0.9)}&vad_silence_threshold_secs=${endSilenceMs.coerceIn(1450, 3000) / 1000.0}" +
                "&min_speech_duration_ms=200&min_silence_duration_ms=150")
            .header("xi-api-key", apiKey)
            .build()
        socket = (socketFactory ?: client).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) webSocket.close(1000, "ended")
                else ready.complete(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed.get() || !active()) return
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (event.optString("message_type")) {
                    "partial_transcript" -> {
                        val partial = event.optString("text").trim()
                        // Empty/repeated keepalives are not new speech. A real
                        // changed partial cancels a pending conversational commit.
                        dispatch {
                            if (fillerEvidence.isUnsupportedFiller(partial, SystemClock.elapsedRealtime())) return@dispatch
                            if (!synchronized(lock) { transcript.acceptPartial(partial) }) return@dispatch
                            turnDelay?.cancel()
                            if (!muteFinishing.get()) {
                                onSpeech()
                                scheduleStalledCommit()
                            }
                            onPartial(synchronized(lock) { transcript.preview(partial) })
                            // Mute can arrive before the final server commit; allow
                            // the server to settle first, then preserve visible text.
                            if (muteFinishing.get()) scheduleMuteFinish(SCRIBE_MUTE_TEXT_MS)
                        }
                    }
                    "committed_transcript" -> {
                        val committed = event.optString("text").trim()
                        if (committed.isNotBlank()) dispatch {
                            stalledCommit?.cancel()
                            val unsupported = fillerEvidence.isUnsupportedFiller(committed, SystemClock.elapsedRealtime())
                            fillerEvidence.resetTurn()
                            if (unsupported) {
                                val hadPartial = synchronized(lock) { transcript.hasUncommittedPartial() }
                                val stable = synchronized(lock) { transcript.discardPartial() }
                                if (hadPartial) {
                                    onPartial(stable)
                                    onCaptureFinished()
                                }
                                if (stable.isNotBlank()) {
                                    if (muteFinishing.get()) scheduleMuteFinish(650L) else completeAfterBreath()
                                } else if (hadPartial) onNoSpeech()
                                return@dispatch
                            }
                            val rendered = synchronized(lock) { transcript.commit(committed) }
                            // Short speech can be committed without a preceding partial.
                            if (!muteFinishing.get()) onSpeech()
                            onPartial(rendered)
                            onCaptureFinished()
                            if (muteFinishing.get()) scheduleMuteFinish(650L)
                            else completeAfterBreath()
                        }
                    }
                    "auth_error", "scribe_auth_error", "quota_exceeded", "scribe_quota_exceeded_error",
                    "rate_limited", "throttled", "error", "scribe_error", "queue_overflow",
                    "invalid_request", "transcriber_error", "input_error", "commit_throttled",
                    "unaccepted_terms", "resource_exhausted", "session_time_limit_exceeded",
                    "chunk_size_exceeded", "insufficient_audio_activity" -> {
                        fail(ScribeRealtimeFailurePolicy.serverEvent(event.optString("message_type")))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!ready.isCompleted) ready.completeExceptionally(IOException("实时识别连接失败"))
                fail(ScribeRealtimeFailurePolicy.connectionFailure(response?.code, t.javaClass.simpleName))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed.get()) fail(ScribeRealtimeFailurePolicy.remoteClose(code))
            }
        })
        worker = scope.launch(Dispatchers.IO) {
            try {
                val webSocket = withTimeout(18_000) { ready.await() }
                // ElevenLabs closes a Scribe socket after 15 seconds WITHOUT
                // any client messages. Voice-only VAD used to stop sending
                // all PCM when the companion spoke or both sides were silent.
                // Keep the same session alive with a small real silent PCM
                // chunk, without fabricating user speech or a commit.
                val keepalive = launch {
                    while (!closed.get() && !muteFinishing.get() && active()) {
                        delay(4_000L)
                        if (!muteFinishing.get() &&
                            SystemClock.elapsedRealtime() - lastWireSendAt.get() >= 3_500L) {
                            outgoing.trySend(Packet(ByteArray(3_200), keepalive = true))
                        }
                    }
                }
                try {
                    for (packet in outgoing) {
                        if (closed.get() || !active()) break
                        val body = JSONObject()
                            .put("message_type", "input_audio_chunk")
                            .put("audio_base_64", Base64.encodeToString(packet.pcm, Base64.NO_WRAP))
                            .put("sample_rate", 16_000)
                        if (packet.commit) body.put("commit", true)
                        check(webSocket.send(body.toString())) { "识别连接无法发送音频" }
                        sentPcmBytes.addAndGet(packet.pcm.size.toLong())
                        if (packet.keepalive) sentKeepaliveBytes.addAndGet(packet.pcm.size.toLong())
                        lastWireSendAt.set(SystemClock.elapsedRealtime())
                    }
                } finally {
                    keepalive.cancel()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                fail(ScribeRealtimeFailurePolicy.sendFailure(error.javaClass.simpleName))
            }
        }
    }

    /** Every real capture frame, including low-volume speech and silence. */
    fun audioFrame(pcm: ByteArray) {
        if (closed.get() || muteFinishing.get() || !active()) return
        fillerEvidence.observe(pcm, SystemClock.elapsedRealtime())
        capturedPcmBytes.addAndGet(pcm.size.toLong())
        enqueue(Packet(pcm))
    }

    /**
     * Explicit mute is the end of capture, not a request to erase the speech
     * currently on the wire. Commit the last queued PCM in order, wait for a
     * stable server transcript, and release the socket within a bounded window.
     * Never send keepalives or listen to new microphone frames while muted.
     */
    fun finishCaptureOnMute(onDrained: () -> Unit) {
        if (closed.get()) { onDrained(); return }
        if (!muteFinishing.compareAndSet(false, true)) return
        onMuteDrained = onDrained
        muteHadSpeechEvidence = hasPendingUtterance
        turnDelay?.cancel()
        stalledCommit?.cancel()
        if (!hasCapturedAudio && !muteHadSpeechEvidence) {
            finishMuteDrain()
            return
        }
        // ElevenLabs documents commit=true on input_audio_chunk; a short silent
        // tail is sent AFTER the already queued speech, not as a keepalive.
        enqueue(Packet(ByteArray(3_200), commit = true))
        scheduleMuteFinish(if (muteHadSpeechEvidence) SCRIBE_MUTE_TEXT_MS else 7_000L)
    }

    private fun scheduleMuteFinish(waitMs: Long) {
        muteFinishJob?.cancel()
        muteFinishJob = scope.launch(Dispatchers.Main) {
            delay(waitMs)
            finishMuteDrain()
        }
    }

    private fun finishMuteDrain(failure: String? = null) {
        if (!muteFinishing.compareAndSet(true, false)) return
        muteFinishJob?.cancel()
        turnDelay?.cancel()
        val hadPending = synchronized(lock) { transcript.hasPendingText() } || muteHadSpeechEvidence
        val (bestText, usedProvisional) = synchronized(lock) { transcript.takeBestOnExplicitMute() }
        if (bestText.isNotBlank()) {
            // Mute is the user's explicit end-of-turn. Losing the already
            // visible words because the remote commit is late is worse than a
            // clearly marked provisional recovery. Never do this on live partials.
            if (usedProvisional) onProvisionalMuteResult()
            onText(bestText)
        } else if (hadPending || failure != null) {
            onError(failure ?: "Scribe 实时识别未返回文字，已停止收音，请重试")
        }
        val finished = onMuteDrained
        onMuteDrained = null
        finished?.invoke()
    }

    /** VAD and turn prediction normally commit at the server. If either fails to commit
     * despite an unchanged transcript beyond its configured VAD silence,
     * explicitly flush the segment through the documented manual commit path.
     * Repeated keepalive partials do not restart this watchdog. Never submit
     * provisional words to the character during normal open-mic listening. */
    private fun scheduleStalledCommit() {
        stalledCommit?.cancel()
        stalledCommit = scope.launch(Dispatchers.Main) {
            delay(endSilenceMs.coerceIn(1_450, 3_000).toLong() + 1_400L)
            if (!closed.get() && active() && !muteFinishing.get() &&
                synchronized(lock) { transcript.hasUncommittedPartial() }) {
                enqueue(Packet(ByteArray(3_200), commit = true))
                onCaptureFinished()
                // A manual commit may itself receive no final event. Release
                // the stale hypothesis rather than keep the call stuck in
                // speaking state. Previously committed words still survive.
                delay(3_500L)
                if (!closed.get() && active() && !muteFinishing.get() &&
                    synchronized(lock) { transcript.hasUncommittedPartial() }) {
                    val stable = synchronized(lock) { transcript.discardPartial() }
                    onPartial(stable)
                    if (stable.isNotBlank()) completeAfterBreath()
                    else onNoSpeech()
                }
            }
        }
    }

    private fun enqueue(packet: Packet) {
        if (closed.get()) return
        if (outgoing.trySend(packet).isFailure) fail("实时识别发送队列已满，请检查网络；本段语音不会被假装成功")
    }

    private fun completeAfterBreath() {
        turnDelay?.cancel()
        // A server VAD commit can represent a breath, not the end of the
        // caller's whole thought. Hold the committed words across nearby
        // commits instead of sending two near-identical full-context LLM turns.
        // New partial/committed events cancel and restart this same window.
        val continuationMillis = if (modelId == CallVoiceConfiguration.SCRIBE_V3_LIVE) {
            // v3 turn prediction already detects a completed turn, unlike v2
            // VAD's intermediate breath segments. Avoid another 0.9–3.2s wait.
            400L
        } else synchronized(lock) {
            SystemSpeechTurnPolicy.continuationMillis(transcript.pendingCommittedText())
        }
        turnDelay = scope.launch(Dispatchers.Main) {
            delay(continuationMillis)
            if (closed.get() || !active()) return@launch
            val finalText = synchronized(lock) { transcript.takeFinal() }
            if (finalText.isNotBlank()) onText(finalText)
            else onNoSpeech()
        }
    }

    private fun dispatch(block: () -> Unit) {
        scope.launch(Dispatchers.Main) {
            if (!closed.get() && active()) block()
        }
    }

    private fun fail(message: String) {
        if (closed.get() || !active() || !reported.compareAndSet(false, true)) return
        // An explicit mute may still own committed words. Deliver what is
        // stable and release the socket even when the remote connection fails.
        if (muteFinishing.get()) {
            // A connection error must not revoke the earlier mute's capture
            // authorization before its already visible transcript is drained.
            scope.launch(Dispatchers.Main) { finishMuteDrain(message) }
        } else {
            scope.launch(Dispatchers.Main) { if (active()) onTerminalFailure(message) }
            stop()
        }
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        turnDelay?.cancel()
        stalledCommit?.cancel()
        muteFinishJob?.cancel()
        outgoing.close()
        worker?.cancel()
        socket?.close(1000, "call finished")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

/** Only committed server events are stable; never send partial words to the LLM. */
internal class ScribeRealtimeTranscriptState {
    private var stable = ""
    private var partial = ""

    fun acceptPartial(text: String): Boolean {
        if (text.isBlank() || text == partial) return false
        partial = text
        return true
    }

    fun preview(partial: String): String = PhoneTranscriptAssembler.combine(stable, partial)

    fun commit(committed: String): String {
        partial = ""
        stable = PhoneTranscriptAssembler.combine(stable, committed)
        return stable
    }

    fun pendingCommittedText(): String = stable.trim()

    fun hasUncommittedPartial(): Boolean = partial.isNotBlank()

    fun discardPartial(): String { partial = ""; return stable.trim() }

    /** Only on an explicit microphone mute: recover visible words when the
     * remote endpoint never sends a final event. Return whether any words are
     * still provisional so the call can disclose that distinction. */
    fun takeBestOnExplicitMute(): Pair<String, Boolean> {
        val usedProvisional = partial.isNotBlank()
        val text = if (usedProvisional) PhoneTranscriptAssembler.combine(stable, partial) else stable
        stable = ""
        partial = ""
        return text.trim() to usedProvisional
    }

    fun hasPendingText(): Boolean = stable.isNotBlank() || partial.isNotBlank()

    fun takeFinal(): String = stable.trim().also { stable = ""; partial = "" }
}


// Continuous PCM still goes to Scribe unchanged. Local evidence only checks
// isolated acknowledgement-like hypotheses, which silence/noise can invent.
// Real short replies with an acoustic onset remain valid.
internal class RealtimeFillerEvidence {
    private var noiseFloor = 8.0
    private var voiceFrames = 0
    private var lastVoiceAt: Long? = null

    @Synchronized
    fun observe(pcm: ByteArray, now: Long) {
        if (pcm.size < 2) return
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sum += sample * sample
            i += 2
        }
        val rms = kotlin.math.sqrt(sum / (i / 2))
        val gate = maxOf(30.0, noiseFloor * 1.6 + 12.0)
        if (rms >= gate) {
            voiceFrames++
            if (voiceFrames >= 2 || rms >= gate * 2.0) lastVoiceAt = now
            // Slowly adapt to persistent background rather than treat it as
            // a new utterance indefinitely.
            noiseFloor = noiseFloor * .96 + rms * .04
        } else {
            voiceFrames = 0
            noiseFloor = noiseFloor * .8 + rms * .2
        }
    }

    @Synchronized
    fun isUnsupportedFiller(text: String, now: Long): Boolean {
        val normalized = text.trim { it.isWhitespace() || it in "，,。.!！?？、…~～" }
        if (normalized !in setOf("嗯", "啊", "呃", "哦", "唔", "嗯嗯")) return false
        return lastVoiceAt?.let { now - it !in 0L..8_000L } ?: true
    }

    @Synchronized
    fun resetTurn() { lastVoiceAt = null; voiceFrames = 0 }
}
