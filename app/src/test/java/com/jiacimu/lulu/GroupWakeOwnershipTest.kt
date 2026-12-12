package com.jiacimu.lulu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class GroupWakeOwnershipTest {
    private fun lease() = GroupVoiceWakeClaim()

    @Test fun noMemberRoomStillOwnsTheMicAndOnlyItsFinalExitReleasesIt() {
        val first = lease()
        val other = lease()
        val initial = VoiceWakePolicy.window
        assertTrue(VoiceWakePolicy.canListen(CallPhase.Idle, initial))
        try {
            first.acquire()
            assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Idle))
            first.acquire() // same claim twice is still one call
            assertFalse(VoiceWakePolicy.canListen(CallPhase.Ended, VoiceWakePolicy.window))
            other.acquire()
            first.releaseAfterCapture { assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Idle)) }
            first.releaseAfterCapture()
            assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Ended))
            other.releaseAfterCapture { assertTrue(VoiceWakePolicy.isCallBusy(CallPhase.Idle)) }
            assertFalse(VoiceWakePolicy.isCallBusy(CallPhase.Ended))
            assertFalse(VoiceWakePolicy.canListen(CallPhase.Idle, initial))
            assertTrue(VoiceWakePolicy.canListen(CallPhase.Ended, VoiceWakePolicy.window))
            for (phase in listOf(CallPhase.Ready, CallPhase.Dialing, CallPhase.Connected))
                assertFalse(VoiceWakePolicy.canListen(phase, VoiceWakePolicy.window))
        } finally {
            first.releaseAfterCapture()
            other.releaseAfterCapture()
        }
    }

    @Test fun rapidDialCancelAndCleanupFailureInvalidateAnOldInferenceEvenWithNoCollector() {
        val call = lease()
        val old = VoiceWakePolicy.window
        call.acquire()
        call.releaseAfterCapture()
        assertFalse(VoiceWakePolicy.canListen(CallPhase.Idle, old))
        val active = VoiceWakePolicy.window
        assertTrue(VoiceWakePolicy.canListen(CallPhase.Idle, active))
        call.acquire()
        val thrown = runCatching { call.releaseAfterCapture { error("synthetic cleanup failure") } }
        assertTrue(thrown.isFailure)
        assertFalse(VoiceWakePolicy.canListen(CallPhase.Idle, active))
        assertTrue(VoiceWakePolicy.canListen(CallPhase.Idle, VoiceWakePolicy.window))
    }

    @Test fun aNewGroupCancelsPendingResumeAndAPrivateCallKeepsItPaused() = runBlocking {
        val states = MutableStateFlow(CallPhase.Idle)
        val updates = Channel<String>(Channel.UNLIMITED)
        val timers = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        val group = lease()
        val other = lease()
        val observer = launch {
            VoiceWakePolicy.observeCalls(states, pause = { updates.trySend("pause") },
                resume = { updates.trySend("arm") }, cooldown = {
                    val timer = CompletableDeferred<Unit>()
                    timers.send(timer)
                    timer.await()
                })
        }
        try {
            withTimeout(5_000) {
                assertEquals("arm", updates.receive())
                group.acquire()
                assertEquals("pause", updates.receive())
                group.releaseAfterCapture()
                assertEquals("pause", updates.receive()) // invalidate any old handoff
                val stale = timers.receive()
                other.acquire()
                assertEquals("pause", updates.receive())
                stale.complete(Unit)
                states.value = CallPhase.Connected
                assertEquals("pause", updates.receive())
                other.releaseAfterCapture()
                assertEquals("pause", updates.receive())
                assertTrue(timers.tryReceive().isFailure)
                states.value = CallPhase.Ended
                val last = timers.receive()
                assertTrue(updates.tryReceive().isFailure)
                last.complete(Unit)
                assertEquals("arm", updates.receive())
            }
        } finally {
            observer.cancelAndJoin()
            group.releaseAfterCapture()
            other.releaseAfterCapture()
        }
    }
}
