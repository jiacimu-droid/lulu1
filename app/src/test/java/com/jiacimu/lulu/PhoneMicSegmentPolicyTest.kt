package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class PhoneMicSegmentPolicyTest {
    @Test fun reachingUploadSizeDoesNotRequireSilenceOrEndTheConversation() {
        assertFalse(PhoneMicSegmentPolicy.uploadChunkFull(PhoneMicSegmentPolicy.MAX_UPLOAD_BYTES - 2))
        assertTrue(PhoneMicSegmentPolicy.uploadChunkFull(PhoneMicSegmentPolicy.MAX_UPLOAD_BYTES))
        assertFalse(PhoneMicSegmentPolicy.finishedBySilence(0, 120, 650))
        assertFalse(PhoneMicSegmentPolicy.finishedBySilence(17, 140, 650))
        assertTrue(PhoneMicSegmentPolicy.finishedBySilence(22, 140, 650))
    }

    @Test fun elevatedRoomNoiseCanStillEndAnUtterance() {
        assertTrue(PhoneMicSegmentPolicy.startThreshold(350f, 350.0) > 350)
        assertTrue(PhoneMicSegmentPolicy.quietThreshold(350f, 440.0, 1800.0) > 440)
        assertTrue(PhoneMicSegmentPolicy.stableBackgroundNoise(65.0, 700.0))
        assertFalse(PhoneMicSegmentPolicy.stableBackgroundNoise(250.0, 700.0))
        assertFalse(PhoneMicSegmentPolicy.stationaryNoiseEnded(22, 90))
        assertFalse(PhoneMicSegmentPolicy.stationaryNoiseEnded(23, 18))
        assertFalse(PhoneMicSegmentPolicy.stationaryNoiseEnded(23, 90))
        assertTrue(PhoneMicSegmentPolicy.stationaryNoiseEnded(36, 90))
        assertEquals(1, PhoneMicSegmentPolicy.onsetFrames(330.0, 190.0))
        assertEquals(2, PhoneMicSegmentPolicy.onsetFrames(198.0, 190.0))
    }

    @Test fun lowGainSpeechHasAnAdaptiveSecondaryGateAndMeterIsReal() {
        val soft = PhoneMicSegmentPolicy.softSpeechThreshold(195f, 30.0)
        assertTrue(soft < 195.0)
        assertTrue(PhoneMicSegmentPolicy.softSpeechOnset(115.0, 30.0, 195f, 3))
        assertFalse(PhoneMicSegmentPolicy.softSpeechOnset(60.0, 45.0, 195f, 3))
        assertFalse(PhoneMicSegmentPolicy.softSpeechOnset(115.0, 30.0, 195f, 0))
        assertEquals(0f, PhoneMicSegmentPolicy.displayLevel(0.0))
        assertTrue(PhoneMicSegmentPolicy.displayLevel(650.0) > PhoneMicSegmentPolicy.displayLevel(120.0))
        assertTrue(PhoneMicSegmentPolicy.softVoiceQuietThreshold(30.0, 115.0) < 80.0)
    }

    @Test fun mutingFinishesAlreadyCapturedBatchPcmButCannotAddNewAudio() {
        // Reproduces explicit mute after an ElevenLabs batch upload chunk.
        // The final marker can contain zero PCM bytes when 12s chunks were sent.
        assertTrue(PhoneMicSegmentPolicy.shouldQueueCapturedSegment(
            isFinal = true, muted = true, acceptsNewAudio = false))
        assertFalse(PhoneMicSegmentPolicy.shouldQueueCapturedSegment(
            isFinal = false, muted = true, acceptsNewAudio = false))
        assertTrue(PhoneMicSegmentPolicy.shouldQueueCapturedSegment(
            isFinal = false, muted = false, acceptsNewAudio = true))
        assertFalse(PhoneMicSegmentPolicy.shouldQueueCapturedSegment(
            isFinal = true, muted = false, acceptsNewAudio = false))
    }

    @Test fun stationaryLoudNoiseDoesNotKeepReopeningTheMicrophoneTurn() {
        assertFalse(PhoneMicSegmentPolicy.canStartSpeech(700.0, 195.0, false, 0))
        assertTrue(PhoneMicSegmentPolicy.canStartSpeech(700.0, 195.0, false, 2))
        assertTrue(PhoneMicSegmentPolicy.canStartSpeech(115.0, 195.0, true, 1))
        var floor = 40.0
        repeat(20) { floor = PhoneMicSegmentPolicy.learnIdleNoise(700.0, floor, 195f, 0, 5) }
        assertTrue(floor > 680.0)
        assertTrue(PhoneMicSegmentPolicy.startThreshold(195f, floor) > 700.0)
    }

    @Test fun sensitivityAppliesToBothLocalAndRealtimeRecognition() {
        assertEquals(0.5, PhoneMicSegmentPolicy.realtimeVadThreshold(195f), 0.0001)
        assertTrue(PhoneMicSegmentPolicy.realtimeVadThreshold(80f) < 0.5)
        assertTrue(PhoneMicSegmentPolicy.realtimeVadThreshold(1200f) > 0.5)
        assertFalse(PhoneMicSegmentPolicy.softSpeechOnset(115.0, 30.0, 1200f, 3))
        assertFalse(PhoneMicSegmentPolicy.softSpeechOnset(115.0, 30.0, 195f, 1))
        assertFalse(PhoneMicSegmentPolicy.softSpeechOnset(780.0, 700.0, 195f, 3))
        assertTrue(PhoneMicSegmentPolicy.startThreshold(195f, 700.0) > 780.0)
        assertTrue(PhoneMicSegmentPolicy.softSpeechOnset(115.0, 30.0, 195f, 3))
    }

    @Test fun aLongNaturalExplanationAllowsBreathingPauses() {
        assertEquals(1450, PhoneMicSegmentPolicy.silenceMs(10, 500))
        assertEquals(1900, PhoneMicSegmentPolicy.silenceMs(22, 500))
        assertEquals(2200, PhoneMicSegmentPolicy.silenceMs(80, 500))
        assertEquals(2800, PhoneMicSegmentPolicy.silenceMs(120, 2800))
        assertEquals(3500, PhoneMicSegmentPolicy.silenceMs(120, 3500))
    }
}
