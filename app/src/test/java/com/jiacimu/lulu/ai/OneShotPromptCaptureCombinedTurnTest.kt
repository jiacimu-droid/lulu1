package com.jiacimu.lulu.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class OneShotPromptCaptureCombinedTurnTest {
    private val room = OneShotPromptCapture.Target("fixture-character", "fixture-private-room")

    @Test fun sameRoomBatchedWordsRetainExplicitOwnerAuthorizationAndOneAttempt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val slot = OneShotPromptCapture(scope, { it == room }, { 1L })
            assertTrue(slot.arm(room, 5L, setOf("old")))
            assertEquals(OneShotPromptCapture.Progress.WaitingForOwnerSend, slot.progress.value)
            val origin = checkNotNull(slot.composerOrigin(room))
            slot.recordComposerOwnerMessage(origin, "posted-from-this-room")
            assertEquals(OneShotPromptCapture.Progress.OwnerSendStored, slot.progress.value)
            assertNull(slot.ticket(room, 6L, setOf("not-from-this-composer"), initialOwnerChat = true))
            val ticket = checkNotNull(slot.ticket(room, 6L,
                linkedSetOf("posted-from-this-room", "not-from-this-composer"), initialOwnerChat = true))
            assertEquals(OneShotPromptCapture.Progress.MainRequestPrepared, slot.progress.value)
            slot.notePreparingWrite(ticket)
            assertEquals(OneShotPromptCapture.Progress.WaitingForWrite, slot.progress.value)
            slot.noteNotWritten(ticket)
            assertEquals(OneShotPromptCapture.Progress.NotWritten, slot.progress.value)
            assertNull(slot.localSnapshot(room))
        } finally { scope.cancel() }
    }

    @Test fun mixedSourceReportsTheReasonButCannotEnterProjection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val slot = OneShotPromptCapture(scope, { it == room }, { 1L })
            assertTrue(slot.arm(room, 5L, emptySet()))
            slot.recordComposerOwnerMessage(checkNotNull(slot.composerOrigin(room)), "posted-from-this-room")
            slot.noteMixedBatch(room.copy(sessionId = "fixture-elsewhere"), 6L, setOf("posted-from-this-room"))
            assertEquals(OneShotPromptCapture.Progress.OwnerSendStored, slot.progress.value)
            slot.noteMixedBatch(room, 6L, setOf("posted-from-this-room"))
            assertEquals(OneShotPromptCapture.Progress.MixedBatch, slot.progress.value)
            assertNull(slot.ticket(room, 6L, setOf("posted-from-this-room"), initialOwnerChat = false))
            assertEquals(OneShotPromptCapture.Status.Armed, slot.status.value)
            assertNull(slot.localSnapshot(room))
        } finally { scope.cancel() }
    }
}
