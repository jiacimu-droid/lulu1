package com.jiacimu.lulu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class CallMicrophoneGestureTest {
    private class Mic(muted: Boolean = true) {
        val call = MutableStateFlow(LuluVoiceCallState(
            phase = CallPhase.Connected, callExperienceId = "A", microphoneMuted = muted))
        val changes = mutableListOf<Boolean>()
        val control = CallMicrophoneGesture(call) { next ->
            if (call.value.microphoneMuted != next) {
                changes += next
                call.value = call.value.copy(microphoneMuted = next)
            }
        }
    }

    /** The real long-press threshold is used. Observe entry to the second
     * tryAwaitRelease rather than guessing how long a busy test worker took. */
    private class Press(scope: CoroutineScope, mic: Mic) {
        val release = CompletableDeferred<Boolean>()
        private val held = CompletableDeferred<Unit>()
        private var waits = 0
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mic.control.press(mic.call.value.callExperienceId) {
                if (++waits == 2) held.complete(Unit)
                release.await()
            }
        }
        suspend fun awaitHold() = withTimeout(5_000L) { held.await() }
    }

    @Test fun detachDuringHoldOrReleaseGraceStopsOnlyTemporaryCapture() = runBlocking {
        for (released in listOf(false, true)) {
            val mic = Mic()
            val press = Press(this, mic)
            press.awaitHold()
            if (released) {
                press.release.complete(true)
                yield() // Enter the 450ms trailing-syllable grace.
                assertTrue(press.job.isActive)
            }
            assertEquals(listOf(false), mic.changes)
            press.job.cancelAndJoin()
            assertEquals(listOf(false, true), mic.changes)
            assertTrue(mic.call.value.microphoneMuted)
        }
    }

    @Test fun genuineReleaseKeepsTheTailButGestureCancellationDoesNot() = runBlocking {
        for (released in listOf(true, false)) {
            val mic = Mic()
            val press = Press(this, mic)
            press.awaitHold()
            press.release.complete(released)
            yield()
            assertEquals(!released, mic.call.value.microphoneMuted)
            press.job.join()
            assertEquals(listOf(false, true), mic.changes)
        }
    }

    @Test fun tapStillTogglesButCancellationNeverBecomesATap() = runBlocking {
        val mic = Mic()
        mic.control.press("A") { false }
        Press(this, mic).job.cancelAndJoin()
        assertTrue(mic.changes.isEmpty())
        mic.control.press("A") { true }
        mic.control.press("A") { true }
        assertEquals(listOf(false, true), mic.changes)
    }

    @Test fun continuousMicAndExplicitUnmuteRemainOpenAfterDetach() = runBlocking {
        for (muted in listOf(false, true)) {
            val mic = Mic(muted)
            val press = Press(this, mic)
            press.awaitHold()
            if (muted) mic.control.setMuted(false) // Same value, now explicitly continuous.
            press.job.cancelAndJoin()
            assertFalse(mic.call.value.microphoneMuted)
            assertEquals(if (muted) listOf(false) else emptyList<Boolean>(), mic.changes)
        }
    }

    @Test fun staleReleaseCannotAffectANewCallOrAnEndedCall() = runBlocking {
        val mic = Mic()
        val old = Press(this, mic)
        old.awaitHold()
        mic.call.value = mic.call.value.copy(callExperienceId = "B")
        old.job.cancelAndJoin()
        mic.control.press("A") { true }
        assertEquals(listOf(false), mic.changes)
        val pending = Press(this, mic)
        mic.control.invalidate()
        mic.call.value = mic.call.value.copy(phase = CallPhase.Ended)
        pending.release.complete(true)
        pending.job.join()
        assertEquals(listOf(false), mic.changes)
    }

    @Test fun anOlderGestureCannotMuteANewerHold() = runBlocking {
        val mic = Mic()
        val first = Press(this, mic)
        first.awaitHold()
        val second = Press(this, mic)
        second.awaitHold()
        first.job.cancelAndJoin()
        assertEquals(listOf(false), mic.changes)
        second.job.cancelAndJoin()
        assertEquals(listOf(false, true), mic.changes)
    }

    @Test fun tapOnAnOpenMicCannotReopenItIfAnEarlierTailClosesDuringTheTap() = runBlocking {
        val mic = Mic()
        val first = Press(this, mic)
        first.awaitHold()
        first.release.complete(true)
        yield()
        val tap = Press(this, mic)
        first.job.cancelAndJoin()
        tap.release.complete(true)
        tap.job.join()
        assertEquals(listOf(false, true), mic.changes)
    }
}
