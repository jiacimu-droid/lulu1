package com.jiacimu.lulu.games

import com.jiacimu.lulu.data.SharedExperienceTimeline
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryInviteConflictTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun accept(store: LuluGameStore, role: String, invite: String) =
        GameInvitationContinuity.acceptMemoryMatch(context, role, invite, store)

    private fun receipts(role: String, invite: String) =
        SharedExperienceTimeline.eventsByIds(role, listOf("game-invite-accepted-$role-$invite"))

    @Test fun differentCompanionDoesNotDisplaceBoardOrCreateConsentButSameCompanionCanContinue() {
        val store = LuluGameStore(context)
        val a = "original-" + UUID.randomUUID()
        val b = "inviter-" + UUID.randomUUID()
        val invite = UUID.randomUUID().toString()
        store.startMemoryMatch(a)
        store.openMemoryCard(0)
        val ongoing = store.state.value
        assertTrue(GameSessionExitPolicy.memoryInProgress(ongoing.memoryMatch))

        assertFalse(accept(store, b, invite))
        assertEquals(ongoing, store.state.value)
        assertTrue(receipts(b, invite).isEmpty())
        assertTrue(accept(store, a, "continue-same-$invite"))
        assertEquals(ongoing, store.state.value)
        assertEquals(1, receipts(a, "continue-same-$invite").size)
        assertTrue(receipts(a, invite).isEmpty())

        assertEquals(ongoing.memoryMatch, store.interruptMemoryMatch())
        assertTrue(accept(store, b, invite))
        val ready = store.state.value
        assertEquals(b, ready.memoryMatch.opponentId)
        assertNotEquals(ongoing.memoryMatch.id, ready.memoryMatch.id)
        assertTrue(ready.playWithCharacter)
        assertEquals(listOf(b), ready.selectedCharacterIds)
        val first = receipts(b, invite).single()
        assertTrue(accept(store, b, invite))
        assertEquals(ready, store.state.value)
        assertEquals(first, receipts(b, invite).single())
    }

    @Test fun startedSoloBoardIsProtectedButUnplayedSoloBoardCanMakeWayForInvite() {
        val store = LuluGameStore(context)
        val role = "after-solo-" + UUID.randomUUID()
        val invite = UUID.randomUUID().toString()
        store.startMemoryMatch(null)
        store.openMemoryCard(0)
        val activeSolo = store.state.value
        assertNull(activeSolo.memoryMatch.opponentId)
        assertTrue(GameSessionExitPolicy.memoryInProgress(activeSolo.memoryMatch))
        assertFalse(accept(store, role, invite))
        assertEquals(activeSolo, store.state.value)
        assertTrue(receipts(role, invite).isEmpty())

        assertEquals(activeSolo.memoryMatch, store.interruptMemoryMatch())
        store.startMemoryMatch(null)
        assertFalse(GameSessionExitPolicy.memoryInProgress(store.state.value.memoryMatch))
        assertTrue(accept(store, role, invite))
        assertEquals(role, store.state.value.memoryMatch.opponentId)
        assertEquals(1, receipts(role, invite).size)
    }

    @Test fun invitationAfterActualSoloFinishPreservesItsGameHistory() {
        val store = LuluGameStore(context)
        val role = "after-complete-" + UUID.randomUUID()
        val invite = UUID.randomUUID().toString()
        store.startMemoryMatch(null)
        store.state.value.memoryMatch.cards.indices.groupBy { store.state.value.memoryMatch.cards[it] }
            .values.forEach { pair -> pair.forEach(store::openMemoryCard) }
        val before = store.state.value
        assertTrue(before.memoryMatch.finished)
        assertEquals(LuluGameType.MemoryMatch, before.records.first().type)

        assertTrue(accept(store, role, invite))
        assertEquals(role, store.state.value.memoryMatch.opponentId)
        assertEquals(before.records, store.state.value.records)
        assertEquals(1, receipts(role, invite).size)
    }

    @Test fun previouslyAcceptedMatchingReceiptCannotAuthorizeSwitchAndIsNotRewritten() {
        val store = LuluGameStore(context)
        val a = "original-" + UUID.randomUUID()
        val b = "old-inviter-" + UUID.randomUUID()
        val invite = UUID.randomUUID().toString()
        assertTrue(accept(store, b, invite))
        val first = receipts(b, invite).single()
        store.startMemoryMatch(a)
        store.openMemoryCard(1)
        val ongoing = store.state.value

        assertFalse(accept(store, b, invite))
        assertEquals(ongoing, store.state.value)
        assertEquals(first, receipts(b, invite).single())
    }

    @Test fun invalidOrRepurposedMessageIsRejectedBeforeAnyRoomMutation() {
        val store = LuluGameStore(context)
        val role = "edited-invite-" + UUID.randomUUID()
        val invite = UUID.randomUUID().toString()
        assertTrue(GameInvitationContinuity.recordAccepted(context, role, invite, "yacht_dice"))
        val first = receipts(role, invite).single()
        val before = store.state.value

        assertFalse(accept(store, role, invite))
        assertFalse(accept(store, "", "fresh"))
        assertFalse(accept(store, role, " "))
        assertEquals(before, store.state.value)
        assertEquals(first, receipts(role, invite).single())
    }
}
