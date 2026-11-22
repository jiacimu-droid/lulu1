package com.jiacimu.lulu.games

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * Self-contained procedural game SFX: moving air, canopy release and ground impact.
 * No external samples, extra permission, network or API request.  Respects the
 * arcade audio toggle and releases native audio tracks on scene disposal.
 */
internal class SkyfallSoundEngine {
    private val sampleRate = 22_050
    private var wind: AudioTrack? = null
    private var canopy: AudioTrack? = null
    private var impact: AudioTrack? = null
    private var heartbeat: AudioTrack? = null
    private var heartbeatRunning = false
    private var windRunning = false
    private var wasLive = false
    private var canopyPlayed = false
    private var impactPlayed = false

    private fun track(samples: ShortArray, loop: Boolean): AudioTrack? = runCatching {
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED ||
            t.write(samples, 0, samples.size) != samples.size) {
            t.release()
            null
        } else {
            if (loop) t.setLoopPoints(0, samples.size, -1)
            t
        }
    }.getOrNull()

    private fun synthesize(kind: Int): ShortArray {
        val n = if (kind == 0 || kind == 3) sampleRate * 2 else sampleRate
        val rng = java.util.Random(2031L + kind)
        val output = ShortArray(n)
        var filtered = 0.0
        for (i in 0 until n) {
            val s = i.toDouble() / sampleRate
            if (kind == 3) {
                // Two closely spaced deep taps followed by a held breath.
                val beat = listOf(.10, .39, 1.10, 1.39).sumOf { start ->
                    val dt = s - start
                    if (dt in 0.0..0.24) sin(2.0 * PI * 64.0 * dt) *
                        exp(-dt * 23.0) else 0.0
                }
                output[i] = (beat * 10_600).toInt().coerceIn(-32_000, 32_000).toShort()
                continue
            }
            val white = rng.nextDouble() * 2.0 - 1.0
            val smoothing = when (kind) { 0 -> .86; 1 -> .72; else -> .62 }
            filtered = filtered * smoothing + white * (1 - smoothing)
            val wave = sin(2.0 * PI * (if (kind == 2) 57.0 else 83.0) * s)
            val envelope = when (kind) {
                0 -> 1.0
                1 -> exp(-s * 4.8)
                else -> exp(-s * 7.2)
            }
            val sample = (filtered * (if (kind == 0) .92 else 1.1) +
                wave * (if (kind == 2) .48 else .11)) * envelope
            output[i] = (sample * 13_000).toInt().coerceIn(-32_000, 32_000).toShort()
        }
        if (kind == 0) {
            // Crossfade the final 1024 samples to the start: continuous wind loop.
            val fade = 1_024
            for (i in 0 until fade) {
                val f = i.toDouble() / fade
                val old = output[n - fade + i].toDouble()
                val first = output[i].toDouble()
                output[n - fade + i] = (old * (1 - f) + first * f).toInt().toShort()
            }
        }
        return output
    }

    private fun ensureAudio() {
        if (wind == null) wind = track(synthesize(0), loop = true)
        if (canopy == null) canopy = track(synthesize(1), loop = false)
        if (impact == null) impact = track(synthesize(2), loop = false)
        if (heartbeat == null) heartbeat = track(synthesize(3), loop = true)
    }

    fun update(enabled: Boolean, live: Boolean, opened: Boolean,
        crashed: Boolean, multiplier: Double, waiting: Boolean = false) {
        if (!enabled) {
            // Global mute must silence even an impact/canopy cue already playing.
            runCatching { wind?.pause() }
            runCatching { canopy?.pause() }
            runCatching { impact?.pause() }
            runCatching { heartbeat?.pause() }
            heartbeatRunning = false
            windRunning = false
            return
        }
        if (live && !wasLive) {
            canopyPlayed = false
            impactPlayed = false
        }
        wasLive = live
        if (!live && !opened && !crashed) {
            runCatching { wind?.pause() }
            runCatching { heartbeat?.pause() }
            heartbeatRunning = false
            windRunning = false
            return
        }
        ensureAudio()
        if (waiting && !crashed && !heartbeatRunning) {
            heartbeatRunning = true
            runCatching { heartbeat?.setVolume(.24f); heartbeat?.play() }
        } else if ((!waiting || crashed) && heartbeatRunning) {
            heartbeatRunning = false
            runCatching { heartbeat?.pause() }
        }
        if (crashed) {
            runCatching { wind?.pause() }
            windRunning = false
            if (!impactPlayed) {
                impactPlayed = true
                runCatching {
                    impact?.stop()
                    impact?.setPlaybackHeadPosition(0)
                    impact?.setVolume(.85f)
                    impact?.play()
                }
            }
            return
        }
        if (opened && !canopyPlayed) {
            canopyPlayed = true
            runCatching {
                canopy?.stop()
                canopy?.setPlaybackHeadPosition(0)
                canopy?.setVolume(.55f)
                canopy?.play()
            }
        }
        if (live && !windRunning) {
            windRunning = true
            runCatching { wind?.play() }
        } else if (!live && windRunning) {
            windRunning = false
            runCatching { wind?.pause() }
        }
        runCatching {
            wind?.setVolume(if (opened) .07f else
                (.16f + ln(multiplier.coerceAtLeast(1.0)).toFloat() * .075f)
                    .coerceAtMost(.65f))
        }
    }

    fun release() {
        listOf(wind, canopy, impact, heartbeat).forEach { track ->
            runCatching { track?.stop() }
            runCatching { track?.release() }
        }
        wind = null
        canopy = null
        impact = null
        heartbeat = null
        heartbeatRunning = false
        windRunning = false
    }
}
