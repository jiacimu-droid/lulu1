package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class OnlineChatBatchStoreTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val role = "chat-burst-revision-test"

    @After fun reset() {
        OnlineChatBatchStore.cancel(app, role)
    }

    @Test fun foregroundRecoveryReadsExistingChatTicketsWithoutResettingTheDeadline() {
        val manualRole = "$role-manual"
        val passiveRole = "$role-passive"
        val parkedRole = "$role-parked"
        val roles = setOf(role, manualRole, passiveRole, parkedRole)
        try {
            val message = OnlineChatBatchStore.onUserBubble(app, role, 10_000L)
            val manual = OnlineChatBatchStore.manualWake(app, manualRole, 10_000L)
            OnlineChatBatchStore.next(app, passiveRole, collectMessages = false, now = 10_000L)
            val parked = OnlineChatBatchStore.onUserBubble(app, parkedRole, 10_000L)
            assertTrue(OnlineChatBatchStore.parkFailedBatch(app, parkedRole, parked.revision))
            assertTrue(OnlineChatBatchStore.markEnqueued(app, role, message.revision))

            assertEquals(setOf(
                OnlineChatBatchStore.PendingChat(role, message.revision, manual = false),
                OnlineChatBatchStore.PendingChat(manualRole, manual.revision, manual = true),
            ), OnlineChatBatchStore.pendingChats(app).filter { it.characterId in roles }.toSet())
            assertEquals(message.dueAtMillis, OnlineChatBatchStore.pendingDueAt(app, role))
            assertTrue(OnlineChatBatchStore.claim(app, role, message.revision, message.dueAtMillis))
            assertFalse(OnlineChatBatchStore.claim(app, role, message.revision, message.dueAtMillis))
            OnlineChatBatchStore.finish(app, role, message.revision)
            assertFalse(OnlineChatBatchStore.pendingChats(app).any { it.characterId == role })
        } finally {
            roles.forEach { OnlineChatBatchStore.cancel(app, it) }
        }
    }

    @Test fun manualWakeBypassesQuietWindowAndDoesNotDuplicatePendingWake() {
        val ordinary = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        val version = OnlineChatBatchStore.userBubbleVersion(role)
        val manual = OnlineChatBatchStore.manualWake(app, role, 100_001L)
        assertTrue(manual.revision > ordinary.revision)
        assertEquals(100_001L, manual.dueAtMillis)
        assertEquals(version + 1L, OnlineChatBatchStore.userBubbleVersion(role))
        assertFalse(OnlineChatBatchStore.isCurrent(app, role, ordinary.revision))
        assertEquals(manual, OnlineChatBatchStore.manualWake(app, role, 100_002L))
        assertTrue(OnlineChatBatchStore.claim(app, role, manual.revision, 100_001L))
        OnlineChatBatchStore.finish(app, role, manual.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun explicitWakeOrStopInvalidatesOnlyThisRolesPendingModel(): Unit = runBlocking {
        val version = OnlineChatBatchStore.userBubbleVersion(role)
        val waiting = CompletableDeferred<Unit>()
        val request = async {
            OnlineChatBatchStore.untilNextUserBubble(role, version) {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(2_000L) {
            waiting.await()
            OnlineChatBatchStore.interruptOwnerTurn("$role-other")
            yield()
            assertFalse(request.isCompleted)
            OnlineChatBatchStore.manualWake(app, role, 100_000L)
            assertNull(request.await())
        }
    }

    @Test fun aNewBubbleInterruptsOnlyTheOwningRolesUnsentModelRequest(): Unit = runBlocking {
        val original = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        val version = OnlineChatBatchStore.userBubbleVersion(role)
        val waiting = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val outcome = async {
            OnlineChatBatchStore.untilNextUserBubble(role, version) {
                waiting.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        withTimeout(2_000L) {
            waiting.await()
            val otherRole = "$role-other"
            try {
                OnlineChatBatchStore.onUserBubble(app, otherRole, 101_000L)
                yield()
                assertFalse(outcome.isCompleted)
                val next = OnlineChatBatchStore.onUserBubble(app, role, 102_000L)
                assertEquals(original.revision, next.revision)
                assertNull(outcome.await())
                assertTrue(stopped.isCompleted)
                assertEquals(next.dueAtMillis, OnlineChatBatchStore.pendingDueAt(app, role))
            } finally {
                OnlineChatBatchStore.cancel(app, otherRole)
            }
        }
    }

    @Test fun uncertainTransportFailureParksOnlyQueueAndNewBubbleStartsFreshRevision() {
        OnlineChatBatchStore.cancel(app, role)
        val original = OnlineChatBatchStore.onUserBubble(app, role, 1_000_000L)
        assertTrue(OnlineChatBatchStore.markEnqueued(app, role, original.revision))
        assertTrue(OnlineChatBatchStore.claim(app, role, original.revision, original.dueAtMillis))
        // Cannot steal a still-running request's lease.
        assertFalse(OnlineChatBatchStore.parkFailedBatch(app, role, original.revision))
        OnlineChatBatchStore.finish(app, role, original.revision, completed = false)
        assertTrue(OnlineChatBatchStore.parkFailedBatch(app, role, original.revision))
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.parkFailedBatch(app, role, original.revision))
        val next = OnlineChatBatchStore.onUserBubble(app, role, 1_030_000L)
        assertTrue(next.revision > original.revision)
        assertEquals(1_030_000L + OnlineChatBatchStore.QUIET_MILLIS, next.dueAtMillis)
        assertTrue(OnlineChatBatchStore.markEnqueued(app, role, next.revision))
        assertFalse(OnlineChatBatchStore.parkFailedBatch(app, role, original.revision))
        assertEquals(next.dueAtMillis, OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun threeBubblesBeforeReadingHaveOneRevisionAndAnExtendedDeadline() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertEquals(108_000L, first.dueAtMillis)
        val second = OnlineChatBatchStore.onUserBubble(app, role, 102_000L)
        val third = OnlineChatBatchStore.onUserBubble(app, role, 103_000L)
        assertEquals(first.revision, second.revision)
        assertEquals(first.revision, third.revision)
        assertEquals(110_000L, second.dueAtMillis)
        assertEquals(111_000L, third.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 110_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, third.dueAtMillis))
        OnlineChatBatchStore.finish(app, role, first.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun noNetworkClaimBeforeEightSecondsEvenIfWorkerWakesAtOldSixSecondDeadline() {
        OnlineChatBatchStore.cancel(app, role)
        val batch = OnlineChatBatchStore.onUserBubble(app, role, 300_000L)
        assertEquals(308_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, batch.revision, 306_000L))
        assertFalse(OnlineChatBatchStore.claim(app, role, batch.revision, 307_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, batch.revision, 308_000L))
        OnlineChatBatchStore.finish(app, role, batch.revision)
    }

    @Test fun bubbleDuringModelGenerationSupersedesOldReplyWithoutLosingOriginals() {
        OnlineChatBatchStore.cancel(app, role)
        val old = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertTrue(OnlineChatBatchStore.claim(app, role, old.revision, old.dueAtMillis))
        val newcomer = OnlineChatBatchStore.onUserBubble(app, role, old.dueAtMillis + 1_000L)
        assertNotEquals(old.revision, newcomer.revision)
        assertFalse(OnlineChatBatchStore.isCurrent(app, role, old.revision))
        assertTrue(OnlineChatBatchStore.isCurrent(app, role, newcomer.revision))
        assertEquals(old.dueAtMillis + 1_000L + OnlineChatBatchStore.QUIET_MILLIS,
            newcomer.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(app, role, newcomer.revision, newcomer.dueAtMillis - 1))
        // Finishing the stale generation must not acknowledge or clear the
        // queued, combined unread turn which is now owned by the newer revision.
        OnlineChatBatchStore.finish(app, role, old.revision)
        assertEquals(newcomer.dueAtMillis,
            OnlineChatBatchStore.pendingDueAt(app, role))
        assertTrue(OnlineChatBatchStore.claim(app, role, newcomer.revision, newcomer.dueAtMillis))
        OnlineChatBatchStore.finish(app, role, newcomer.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun secondBubbleAtFiveSecondsRestartsSameEightSecondQuietWindowWithoutCallingFirstApi() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 105_000L))
        val second = OnlineChatBatchStore.onUserBubble(app, role, 105_000L)
        assertEquals(first.revision, second.revision)
        assertEquals(113_000L, second.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 108_000L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 113_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
    }

    @Test fun threeBubblesAtFiveAndSixSecondsDoNotAddExtraWaitAfterThird() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        val second = OnlineChatBatchStore.onUserBubble(app, role, 105_000L)
        val third = OnlineChatBatchStore.onUserBubble(app, role, 106_000L)
        assertEquals(first.revision, third.revision)
        assertEquals(113_000L, second.dueAtMillis)
        assertEquals(114_000L, third.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(app, role, third.revision, 109_000L))
        assertTrue(OnlineChatBatchStore.claim(app, role, third.revision, 114_000L))
        OnlineChatBatchStore.finish(app, role, third.revision)
    }

    @Test fun localTypingHoldsPaidTurnAndIdleDraftReleasesItAfterEightSeconds() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertEquals(108_000L, first.dueAtMillis)
        // Owner writes the next bubble slowly. The SYSTEM extends the same
        // pending deadline; no new role decision or revision is purchased.
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 105_000L))
        assertEquals(165_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        // Continuous keyboard activity reads locally; it needn't write the
        // shared preferences every 350ms while >30s of hold is left.
        assertFalse(OnlineChatBatchStore.onComposerEdit(app, role, 110_000L))
        assertEquals(165_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 120_000L))
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 140_000L))
        assertEquals(200_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        val secondBubble = OnlineChatBatchStore.onUserBubble(app, role, 142_000L)
        assertEquals(first.revision, secondBubble.revision)
        assertEquals(200_000L, secondBubble.dueAtMillis)
        // Sending empties the composer. Eight seconds of local observation
        // replaces the draft's long idle fallback.
        assertTrue(OnlineChatBatchStore.onComposerIdle(app, role, 142_000L))
        assertEquals(150_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 149_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 150_000L))
        assertFalse(OnlineChatBatchStore.onComposerEdit(app, role, 151_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun emptyComposerAfterSendCannotCutQuietWindowAndSlowFollowupSharesRevision() {
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertFalse(OnlineChatBatchStore.onComposerIdle(app, role, 100_001L))
        assertEquals(108_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 104_000L))
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 106_000L))
        val second = OnlineChatBatchStore.onUserBubble(app, role, 110_000L)
        assertEquals(first.revision, second.revision)
        assertTrue(OnlineChatBatchStore.onComposerIdle(app, role, 110_000L))
        assertEquals(118_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 117_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 118_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
    }

    @Test fun emptyCaretWithActiveImeMicrophoneMustNotReleaseThePendingTurn() {
        OnlineChatBatchStore.cancel(app, role)
        val sent = OnlineChatBatchStore.onUserBubble(app, role, 700_000L)
        // A voice keyboard is recording, but it hasn't committed any letters.
        // The UI observes this as local composer activity, not another chat bubble.
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 703_000L))
        assertEquals(763_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, sent.revision, 708_000L))
        // When recording actually stops, release the same revision after grace.
        assertTrue(OnlineChatBatchStore.onComposerIdle(app, role, 714_000L))
        assertEquals(722_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertTrue(OnlineChatBatchStore.claim(app, role, sent.revision, 722_000L))
        OnlineChatBatchStore.finish(app, role, sent.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun abandonedDraftCannotHoldOnePendingReplyForever() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 300_000L)
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 305_000L))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 364_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 365_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
    }

    @Test fun keyboardDismissalCanReleaseDraftWithoutCreatingNewModelWork() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 500_000L)
        assertTrue(OnlineChatBatchStore.onComposerEdit(app, role, 502_000L))
        assertTrue(OnlineChatBatchStore.onComposerIdle(app, role, 507_000L))
        assertEquals(515_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 514_999L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 515_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
    }

    @Test fun composerOnlyEditingDoesNotInventModelWork() {
        OnlineChatBatchStore.cancel(app, role)
        assertFalse(OnlineChatBatchStore.onComposerEdit(app, role, 1_000_000L))
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
        // The first unsent draft still shields against a competing passive
        // online perception. This is an in-memory local observation only.
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 1_030_000L))
        assertFalse(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 1_060_001L))
        assertFalse(OnlineChatBatchStore.onComposerIdle(app, role, 1_060_002L))
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun clearingFirstUnsentDraftImmediatelyReleasesPassiveWake() {
        OnlineChatBatchStore.cancel(app, role)
        assertFalse(OnlineChatBatchStore.onComposerEdit(app, role, 400_000L))
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 400_001L))
        assertFalse(OnlineChatBatchStore.onComposerIdle(app, role, 401_000L))
        assertFalse(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 401_001L))
        assertNull(OnlineChatBatchStore.pendingDueAt(app, role))
    }

    @Test fun backgroundWakesYieldToPendingChatButAbandonedWindowsDoNotBlockForever() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 200_000L)
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 202_000L))
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 208_000L))
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 298_000L))
        assertFalse(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 298_001L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, 300_000L))
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 700_000L))
        OnlineChatBatchStore.finish(app, role, first.revision)
        assertFalse(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role, 700_000L))
    }

    @Test fun unrelatedWakeDuringPaidReadCannotSupersedeTheUserBatch() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 100_000L)
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, first.dueAtMillis))
        val passive = OnlineChatBatchStore.next(app, role, collectMessages = true, now = 109_000L)
        assertEquals(first, passive)
        assertTrue(OnlineChatBatchStore.isCurrent(app, role, first.revision))
        val realMessage = OnlineChatBatchStore.onUserBubble(app, role, 110_000L)
        assertNotEquals(first.revision, realMessage.revision)
        assertEquals(118_000L, realMessage.dueAtMillis)
        OnlineChatBatchStore.finish(app, role, first.revision)
        assertEquals(118_000L, OnlineChatBatchStore.pendingDueAt(app, role))
        assertTrue(OnlineChatBatchStore.claim(app, role, realMessage.revision, 118_000L))
        OnlineChatBatchStore.finish(app, role, realMessage.revision)
    }

    @Test fun postDeliveryExtractorsCanWaitForPaidPrimaryTurnWithoutCallingAnyApi() {
        OnlineChatBatchStore.cancel(app, role)
        assertFalse(OnlineChatBatchStore.isReadingRole(role))
        val turn = OnlineChatBatchStore.onUserBubble(app, role, 1_000_000L)
        assertFalse(OnlineChatBatchStore.isReadingRole(role))
        assertTrue(OnlineChatBatchStore.claim(app, role, turn.revision, turn.dueAtMillis))
        // The first sent bubble can appear here; ancillary scanners must not
        // charge before the primary's commitments and life are persisted.
        assertTrue(OnlineChatBatchStore.isReadingRole(role))
        OnlineChatBatchStore.finish(app, role, turn.revision)
        assertFalse(OnlineChatBatchStore.isReadingRole(role))
    }

    @Test fun independentNonMessageWakeCannotAdvanceAnUnfinishedBubbleWindow() {
        OnlineChatBatchStore.cancel(app, role)
        val first = OnlineChatBatchStore.onUserBubble(app, role, 200_000L)
        val other = OnlineChatBatchStore.next(app, role, collectMessages = false, now = 201_000L)
        assertEquals(first, other)
        assertFalse(OnlineChatBatchStore.claim(app, role, first.revision, 202_000L))
        assertTrue(OnlineChatBatchStore.claim(app, role, first.revision, first.dueAtMillis))
        OnlineChatBatchStore.finish(app, role, first.revision)
    }
}
