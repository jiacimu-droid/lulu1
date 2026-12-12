package com.jiacimu.lulu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupWakeHandoffTest {
    @Test fun inactiveMicExitsBeforeOpeningAnyRecorderAndPendingPhrasesDoNotSurviveAGroup() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val initial = VoiceWakePolicy.window
        val owner = Any()
        val job = SupervisorJob()
        val input = CallAudioInput(CoroutineScope(Dispatchers.Unconfined + job))
        val rejected = CompletableDeferred<Unit>()
        val wasVisible = VoiceWakeHandoff.activityVisible
        var clears = 0
        try {
            VoiceWakeHandoff.activityVisible = false
            VoiceWakeHandoff.onCleared = { clears++ }
            VoiceWakeHandoff.offer(app, "fictional", "合成热词", initial)
            assertTrue(VoiceWakeHandoff.hasPending())
            VoiceWakePolicy.claimGroup(owner)
            assertFalse(VoiceWakeHandoff.hasPending())
            VoiceWakeHandoff.consumeIfVisible(app)
            assertEquals(1, clears)
            VoiceWakeHandoff.offer(app, "fictional", "组内声音", VoiceWakePolicy.window)
            assertFalse(VoiceWakeHandoff.hasPending())
            input.start(accept = {
                rejected.complete(Unit)
                VoiceWakePolicy.canListen(CallPhase.Idle, initial)
            }, onReady = { fail("must not open") }, onLevel = { fail("meter") },
                onSpeech = { fail("speech") }, onSegment = { _, _ -> fail("phrase") },
                onError = { fail("audio API: $it") }, wakePhraseMode = true)
            withTimeout(5_000) {
                rejected.await()
                job.children.toList().joinAll()
            }
            VoiceWakePolicy.releaseGroup(owner)
            VoiceWakeHandoff.offer(app, "fictional", "迟到的识别结果", initial)
            assertFalse(VoiceWakeHandoff.hasPending())
            VoiceWakeHandoff.offer(app, "fictional", "新的短语", VoiceWakePolicy.window)
            assertTrue(VoiceWakeHandoff.hasPending())
        } finally {
            input.stop()
            job.cancel()
            VoiceWakePolicy.releaseGroup(owner)
            VoiceWakeHandoff.clear(app)
            VoiceWakeHandoff.activityVisible = wasVisible
            VoiceWakeHandoff.onCleared = null
        }
    }
}
