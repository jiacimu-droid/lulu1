package com.jiacimu.lulu

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceAcousticAnalyzerTest {
    private fun tone(frequency: Double, seconds: Double = 1.5, amplitude: Int = 9000): ByteArray {
        val samples = (16000 * seconds).toInt()
        return ByteArray(samples * 2).also { pcm ->
            for (i in 0 until samples) {
                val s = (sin(2.0 * PI * frequency * i / 16000.0) * amplitude).toInt()
                pcm[i * 2] = s.toByte()
                pcm[i * 2 + 1] = (s shr 8).toByte()
            }
        }
    }

    @Test fun unvoicedSilenceCannotInventMoodOrTurn() {
        val analyzer = VoiceAcousticAnalyzer()
        analyzer.consume(ByteArray(16000 * 2))
        assertNull(analyzer.finish())
        assertNull(analyzer.finish())
    }

    @Test fun pitchAndRecordingLevelCanBeObservedWithoutEmotionLabel() {
        val analyzer = VoiceAcousticAnalyzer()
        val pcm = tone(220.0)
        // STT uploads can split a user sentence; acoustic analysis must span chunks.
        analyzer.consume(pcm.copyOfRange(0, 12000))
        analyzer.consume(pcm.copyOfRange(12000, pcm.size))
        val hint = analyzer.finish()
        assertNotNull(hint)
        assertTrue(hint!!.contains("基频"))
        assertTrue(hint.contains("dBFS"))
        assertTrue(hint.contains("不是用户说的话"))
        assertFalse(hint.contains("情绪："))
        assertNull(analyzer.finish()) // no leaking into the next call turn
    }

    @Test fun veryShortSpeechHasNoFalseCertainty() {
        val analyzer = VoiceAcousticAnalyzer()
        analyzer.consume(tone(200.0, 0.2))
        assertNull(analyzer.finish())
    }

    @Test fun rollingBaselineDetectsRelativeQuietnessAndPitchShiftWithoutEmotionLabels() {
        val analyzer = VoiceAcousticAnalyzer()
        // Establish baseline with two normal turns.
        repeat(2) {
            analyzer.consume(tone(200.0, 1.2, amplitude = 12000))
            val turn = requireNotNull(analyzer.finish())
            assertFalse(turn.contains("较本次通话前几句"))
        }
        // Third turn: notably quieter and higher pitch.
        analyzer.consume(tone(270.0, 1.2, amplitude = 3000))
        val third = requireNotNull(analyzer.finish())
        assertTrue(third.contains("明显偏轻"))
        assertTrue(third.contains("基频较前几句偏高"))
        assertFalse(third.contains("情绪："))

        analyzer.resetBaseline()
        analyzer.consume(tone(270.0, 1.2, amplitude = 3000))
        val afterReset = requireNotNull(analyzer.finish())
        assertFalse(afterReset.contains("较本次通话前几句"))
    }
}
