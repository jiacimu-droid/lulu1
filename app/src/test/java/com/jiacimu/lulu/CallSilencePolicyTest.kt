package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class CallSilencePolicyTest {
    private fun due(connected: Boolean = true, sleep: Boolean = false,
        busy: Boolean = false, userSpeaking: Boolean = false, silence: Long = 60_000L,
        audio: Long = 60_000L, reflection: Long = 300_000L, failures: Int = 0, pulse: Int = 300) =
        CallSilencePolicy.shouldReflect(connected, sleep, busy, userSpeaking,
            silence, audio, reflection, failures, pulse)

    @Test fun quietConnectedCallsKeepReflectingWithoutAnyNewUserUtterance() {
        assertTrue(due())
        assertTrue(due(silence = 30 * 60_000L, reflection = 5 * 60_000L))
        assertFalse(due(silence = 59_999L))
        assertFalse(due(reflection = 299_999L))
        assertTrue(due(silence = 30 * 60_000L, reflection = 300_000L))
    }

    @Test fun reflectionNeverRacesSpeechOpeningOrAnEndedCall() {
        assertFalse(due(connected = false))
        assertFalse(due(sleep = true))
        assertFalse(due(busy = true))
        assertFalse(due(userSpeaking = true))
        assertFalse(due(audio = 44_999L))
        assertTrue(due(audio = 45_000L))
        assertTrue("Ten minutes of silence is still eligible after five minutes",
            due(silence = 10 * 60_000L, reflection = 5 * 60_000L))
        assertFalse("No early second model turn after a silence pulse",
            due(silence = 10 * 60_000L, reflection = 299_999L))
    }

    @Test fun oldPulseSettingCannotOverrideFiveMinuteFallback() {
        assertFalse(due(reflection = 60_000L, pulse = 60))
        assertFalse(due(reflection = 299_999L, pulse = 60))
        assertTrue(due(reflection = 300_000L, pulse = 60))
        assertFalse(due(reflection = 120_000L, pulse = 300))
        assertTrue(due(reflection = 300_000L, pulse = 300))
    }

    @Test fun repeatedFailuresBackOffRatherThanCallingEveryTimerTick() {
        assertFalse(due(reflection = 5 * 60_000L, failures = 3))
        assertTrue(due(reflection = 10 * 60_000L, failures = 3))
    }

    @Test fun externalObservationDoesNotDelayQuietReflectionOrClearItsBackoff() {
        var failures = 2
        failures = CallSilencePolicy.failureCountAfterTurn(failures, hasExternalObservation = true, succeeded = false)
        assertEquals(2, failures)
        assertTrue(due(failures = failures))

        failures = CallSilencePolicy.failureCountAfterTurn(failures, hasExternalObservation = false, succeeded = false)
        assertEquals(3, failures)
        assertFalse(due(failures = failures))
        failures = CallSilencePolicy.failureCountAfterTurn(failures, hasExternalObservation = true, succeeded = true)
        assertEquals(3, failures)
        assertFalse(due(failures = failures))
        assertTrue(due(reflection = 10 * 60_000L, failures = failures))

        failures = CallSilencePolicy.failureCountAfterTurn(failures, hasExternalObservation = false, succeeded = true)
        assertEquals(0, failures)
        assertTrue(due(failures = failures))
    }

    @Test fun continuousSilenceUsesStableMilestonesUntilSomethingChanges() {
        assertEquals("one-minute", CallSilencePolicy.observationMilestone(60_000))
        assertEquals("one-minute", CallSilencePolicy.observationMilestone(4 * 60_000))
        assertEquals("five-minutes", CallSilencePolicy.observationMilestone(5 * 60_000))
        assertEquals("fifteen-minutes", CallSilencePolicy.observationMilestone(15 * 60_000))
        assertEquals("half-hour", CallSilencePolicy.observationMilestone(30 * 60_000))
        assertEquals("hour-1", CallSilencePolicy.observationMilestone(60 * 60_000))
    }

    @Test fun stalledProviderCaptureCanFlushWithoutTreatingUnconfirmedAudioAsSpeech() {
        assertFalse(CallSilencePolicy.shouldRecoverStuckCapture(false, true, 120_000L))
        assertFalse(CallSilencePolicy.shouldRecoverStuckCapture(true, false, 120_000L))
        assertFalse(CallSilencePolicy.shouldRecoverStuckCapture(true, true, 89_999L))
        assertTrue(CallSilencePolicy.shouldRecoverStuckCapture(true, true, 90_000L))
    }

    @Test fun silentCallObservationsAreNotInstructionsToPesterAboutMicrophone() {
        val muted = CallSilencePolicy.context(60_000L, true)
        val unmuted = CallSilencePolicy.context(60_000L, false)
        assertTrue(muted.contains("麦克风已静音"))
        assertTrue(unmuted.contains("麦克风未静音"))
        for (scene in listOf(muted, unmuted)) {
            assertTrue(scene.contains("不要把这些内部状态当作对话主题"))
            assertTrue(scene.contains("她主动询问或有已证实的通话故障"))
            assertTrue(scene.contains("不证明用户已睡"))
        }
    }

    @Test fun mutedCallProvidesFactsWithoutInventingPsychologicalGuidance() {
        val scene = CallSilencePolicy.context(15 * 60_000L, true)
        assertTrue(scene.contains("用户没有新增发言"))
        assertTrue(scene.contains("已静音"))
        assertTrue(scene.contains("未完成目标"))
        assertTrue(scene.contains("reply 或 silent"))
        assertFalse(scene.contains("担心打扰"))
        assertFalse(scene.contains("安静陪伴时刻"))
        assertTrue(scene.contains("允许挂断"))
    }
}
