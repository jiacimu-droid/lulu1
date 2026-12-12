package com.jiacimu.lulu

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Captures real PCM. Meter is measured input, never a simulated listening animation. */
internal class CallAudioInput(private val scope: CoroutineScope) {
    private var job: Job? = null
    private val recorderLock = Any()
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var generation = 0L
    @SuppressLint("MissingPermission")
    fun start(accept: () -> Boolean, onReady: () -> Unit, onLevel: (Float) -> Unit,
        onSpeech: () -> Unit, onFrame: (ByteArray) -> Unit = {},
        onSpeechFrame: (ByteArray) -> Unit = {}, onSegment: (ByteArray, Boolean) -> Unit,
        onError: (String) -> Unit, threshold: Float = 195f, endSilenceMs: Int = 2_500,
        continuousFrames: Boolean = false, wakePhraseMode: Boolean = false) {
        stop()
        val epoch = generation
        job = scope.launch(Dispatchers.IO) {
            var audio: AudioRecord? = null
            var registered = false
            var echo: AcousticEchoCanceler? = null
            var noise: NoiseSuppressor? = null
            try {
                if (wakePhraseMode && !accept()) return@launch
                val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimum > 0) { "手机不支持 16kHz 单声道录音" }
                // VOICE_RECOGNITION is intended for speech capture. On many Android
                // devices VOICE_COMMUNICATION aggressively gates quiet syllables.
                // Character playback already pauses microphone recognition.
                audio = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 6400))
                check(audio.state == AudioRecord.STATE_INITIALIZED) { "麦克风初始化失败，可能被其他应用占用" }
                synchronized(recorderLock) {
                    if (epoch != generation || !isActive) throw CancellationException("Capture replaced")
                    recorder = audio
                    registered = true
                }
                val activeAudio = checkNotNull(audio)
                // The call output may switch from speaker to headset mid-call.
                // Route microphone capture independently; choosing an earpiece
                // must never strand capture on an unavailable Bluetooth input.
                var boundInputId: Int? = null
                fun bindInput() {
                    val preferred = CallAudioRoute.preferredInput
                    if (preferred?.id != boundInputId) {
                        val selected = activeAudio.setPreferredDevice(preferred)
                        if (selected) boundInputId = preferred?.id
                    }
                }
                bindInput()
                if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(audio.audioSessionId)?.apply { enabled = true }
                if (!continuousFrames && NoiseSuppressor.isAvailable()) noise = NoiseSuppressor.create(audio.audioSessionId)?.apply { enabled = true }
                if (wakePhraseMode && !accept()) return@launch
                audio.startRecording()
                check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "系统未允许录音" }
                withContext(Dispatchers.Main) { if (epoch == generation) onReady() }
                val samples = ShortArray(1600)
                var buffer = ByteArrayOutputStream()
                val preRoll = ArrayDeque<ByteArray>()
                var previousRms = 0.0
                var changingFrames = 0
                var idleSteadyFrames = 0
                var quietVoice = false
                var active = false
                var silentFrames = 0
                var loudFrames = 0
                var utteranceFrames = 0
                // The mic's real noise floor can be higher than the user-configured
                // threshold (headset hiss, fan, Android VOICE_COMMUNICATION AGC).
                // Do not treat that steady level as somebody speaking forever.
                var ambientRms = threshold.toDouble() * 0.20
                var peakRms = 0.0
                var rollingRms = 0.0
                var rollingVariation = 0.0
                var steadyFrames = 0
                var lastMeterAt = -200L
                var lastMeterAllowed: Boolean? = null
                // Split uploads into continuous PCM chunks; a chunk boundary is NOT
                // a silence or a conversational turn boundary.
                while (isActive && epoch == generation) {
                    if (wakePhraseMode && !accept()) return@launch
                    bindInput()
                    val count = audio.read(samples, 0, samples.size)
                    check(count > 0) { "麦克风读取失败（$count）" }
                    val rms = sqrt((0 until count).sumOf { samples[it].toDouble() * samples[it] } / count)
                    val allowed = accept()
                    // Throttle only the UI meter, never the PCM, VAD or ASR frames.
                    val meterAt = android.os.SystemClock.elapsedRealtime()
                    if (meterAt - lastMeterAt >= 200L || lastMeterAllowed != allowed) {
                        lastMeterAt = meterAt
                        lastMeterAllowed = allowed
                        withContext(Dispatchers.Main) {
                            if (epoch == generation) onLevel(if (allowed) PhoneMicSegmentPolicy.displayLevel(rms) else 0f)
                        }
                    }
                    val frame = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                        for (i in 0 until count) putShort(if (allowed) samples[i] else 0)
                    }.array()
                    onFrame(frame)
                    // Scribe owns VAD. Do not apply a second amplitude detector
                    // or retain/upload duplicate PCM when continuously streaming.
                    if (continuousFrames) continue
                    if (!allowed) {
                        // Caller is temporarily playing audio. Do not lose an
                        // already captured user's phrase without signalling its end.
                        if (PhoneMicSegmentPolicy.finalizeOnMute(active, buffer.size())) {
                            // An upload may have emptied the local PCM buffer
                            // just before mute. Send an EMPTY final marker in
                            // that case: earlier real chunks still need to be
                            // committed as one transcript, not lost.
                            val completed = buffer.toByteArray()
                            withContext(Dispatchers.Main) {
                                if (epoch == generation) onSegment(completed, true)
                            }
                        }
                        active = false; silentFrames = 0; loudFrames = 0; utteranceFrames = 0
                        peakRms = 0.0; rollingRms = 0.0; rollingVariation = 0.0; steadyFrames = 0
                        buffer.reset(); preRoll.clear()
                        continue
                    }
                    if (!active) {
                        preRoll.addLast(frame)
                        if (preRoll.size > 7) preRoll.removeFirst()
                        // While idle, learn the room's quiet background without
                        // letting an abrupt real voice raise the start threshold.
                        val startGate = PhoneMicSegmentPolicy.startThreshold(threshold, ambientRms)
                        // Freeze the ambient baseline when speech first rises.
                        // Otherwise a whispered syllable is immediately learned
                        // as "background" and no utterance is ever sent to V2.
                        val variation = abs(rms - previousRms)
                        changingFrames = if (variation >= maxOf(12.0, ambientRms * 0.12))
                            (changingFrames + 2).coerceAtMost(6)
                        else (changingFrames - 1).coerceAtLeast(0)
                        idleSteadyFrames = if (variation < maxOf(12.0, rms * 0.10)) idleSteadyFrames + 1 else 0
                        ambientRms = PhoneMicSegmentPolicy.learnIdleNoise(rms, ambientRms, threshold,
                            changingFrames, idleSteadyFrames)
                        val softOnset = PhoneMicSegmentPolicy.softSpeechOnset(
                            rms, ambientRms, threshold, changingFrames)
                        previousRms = rms
                        loudFrames = if (PhoneMicSegmentPolicy.canStartSpeech(rms, startGate,
                            softOnset, changingFrames)) loudFrames + 1 else 0
                        if (loudFrames < PhoneMicSegmentPolicy.onsetFrames(rms, startGate)) continue
                        active = true
                        idleSteadyFrames = 0
                        quietVoice = rms < startGate
                        utteranceFrames = 0
                        peakRms = rms
                        rollingRms = rms
                        rollingVariation = 0.0
                        steadyFrames = 0
                        preRoll.forEach {
                            buffer.write(it)
                            onSpeechFrame(it)
                        }
                        preRoll.clear()
                        withContext(Dispatchers.Main) { if (epoch == generation) onSpeech() }
                    } else {
                        buffer.write(frame)
                        onSpeechFrame(frame)
                    }
                    utteranceFrames++
                    peakRms = maxOf(rms, peakRms * 0.997)
                    // Comparing only against the static settings threshold makes
                    // elevated background noise look like unending speech.
                    val quietGate = if (quietVoice)
                        PhoneMicSegmentPolicy.softVoiceQuietThreshold(ambientRms, peakRms)
                    else PhoneMicSegmentPolicy.quietThreshold(threshold, ambientRms, peakRms)
                    silentFrames = if (rms < quietGate) silentFrames + 1 else 0
                    // A constant noise plateau (including gain-controlled mic
                    // noise) is also silence, even if its RMS sits above the
                    // fixed threshold. Natural voiced speech is variable.
                    // The 100 ms RMS reading of real ambient noise fluctuates.
                    // Smooth variation over time rather than demanding 23
                    // improbably identical frames in a row.
                    val variation = abs(rms - rollingRms)
                    rollingVariation = rollingVariation * 0.85 + variation * 0.15
                    val nearlyConstant = PhoneMicSegmentPolicy.stableBackgroundNoise(rollingVariation, rollingRms)
                    steadyFrames = if (nearlyConstant) steadyFrames + 1 else 0
                    rollingRms = rollingRms * 0.72 + rms * 0.28
                    val endedByStableNoise = PhoneMicSegmentPolicy.stationaryNoiseEnded(steadyFrames, utteranceFrames)
                    val finishedBySilence = (if (wakePhraseMode)
                        silentFrames >= (endSilenceMs.coerceIn(500, 1500) + 99) / 100
                    else PhoneMicSegmentPolicy.finishedBySilence(
                        silentFrames, utteranceFrames, endSilenceMs
                    )) || endedByStableNoise
                    val chunkFull = PhoneMicSegmentPolicy.uploadChunkFull(buffer.size())
                    if (finishedBySilence || chunkFull) {
                        val segment = buffer.toByteArray()
                        buffer = ByteArrayOutputStream()
                        if (finishedBySilence) {
                            // The room's persistent RMS must become the next
                            // idle baseline, or the same fan noise will produce
                            // another false speech turn every few seconds.
                            if (endedByStableNoise) ambientRms = maxOf(ambientRms, rollingRms)
                            active = false
                            loudFrames = 0
                            silentFrames = 0
                            utteranceFrames = 0
                            peakRms = 0.0
                            rollingRms = 0.0
                            rollingVariation = 0.0
                            steadyFrames = 0
                            quietVoice = false
                            changingFrames = 0
                            idleSteadyFrames = 0
                            previousRms = rms
                        }
                        // At max duration preserve VAD state; the next frame
                        // belongs to the same utterance, without a lost pre-roll.
                        withContext(Dispatchers.Main) {
                            if (epoch == generation) onSegment(segment, finishedBySilence)
                        }
                    }
                }
            } catch (error: Exception) {
                if (error !is CancellationException) withContext(Dispatchers.Main) {
                    if (epoch == generation) onError(error.message.orEmpty())
                }
            } finally {
                runCatching { echo?.release() }
                runCatching { noise?.release() }
                // stop() may already have released this exact recorder. Only
                // its current owner releases it; a cancelled old capture must
                // never release a replacement recorder or release twice.
                synchronized(recorderLock) {
                    if (!registered || recorder === audio) {
                        if (recorder === audio) recorder = null
                        runCatching { audio?.stop() }
                        runCatching { audio?.release() }
                    }
                }
            }
        }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        // Relinquish the privacy-sensitive AudioRecord immediately on mute.
        synchronized(recorderLock) {
            val old = recorder
            recorder = null
            runCatching { old?.stop() }
            runCatching { old?.release() }
        }
    }
}

internal fun pcmWav(pcm: ByteArray): ByteArray {
    val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(pcm.size).put(pcm)
    return b.array()
}
