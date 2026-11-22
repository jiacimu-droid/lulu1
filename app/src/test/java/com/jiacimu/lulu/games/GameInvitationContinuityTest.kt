package com.jiacimu.lulu.games

import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.CharacterPerceptionContext
import com.jiacimu.lulu.data.SharedExperienceTimeline
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GameInvitationContinuityTest {
    @Test fun acceptanceCreatesOneRoleScopedObservationWithoutClaimingGameFinished() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "invite-role-${UUID.randomUUID()}"
        val messageId = "chat-${UUID.randomUUID()}"
        val now = Instant.now()
        assertFalse(GameInvitationContinuity.recordAccepted(context, role, messageId, "invented_game", now))
        assertFalse(GameInvitationContinuity.recordAccepted(context, role, "", "memory_match", now))
        assertTrue(GameInvitationContinuity.recordAccepted(context, role, messageId, "memory_match", now))
        val evidenceId = "game-invite-accepted-$role-$messageId"
        val first = SharedExperienceTimeline.eventsByIds(role, listOf(evidenceId)).single()
        assertEquals(role, first.characterId)
        assertEquals("game-invitation-accepted", first.source)
        assertEquals(EventEvidenceKind.Observation, first.evidenceKind)
        assertTrue(first.content.contains("点击接受"))
        assertTrue(first.content.contains("不代表对局已经开始"))
        assertTrue(first.content.contains("真实游戏记录"))
        assertTrue(GameInvitationContinuity.recordAccepted(context, role, messageId, "memory_match", now.plusSeconds(30)))
        val repeated = SharedExperienceTimeline.eventsByIds(role, listOf(evidenceId)).single()
        assertEquals(first.revision, repeated.revision)
        assertEquals(first.occurredAt, repeated.occurredAt)
    }

    @Test fun alreadyAcceptedMessageCannotRelabelOwnerChoiceAsAnotherGame() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "invite-edit-" + UUID.randomUUID()
        val messageId = "chat-" + UUID.randomUUID()
        val whenAccepted = Instant.now()
        assertTrue(GameInvitationContinuity.recordAccepted(
            context, role, messageId, "memory_match", whenAccepted))
        assertFalse(GameInvitationContinuity.recordAccepted(
            context, role, messageId, "yacht_dice", whenAccepted.plusSeconds(60)))
        assertTrue(GameInvitationContinuity.recordAccepted(
            context, role, messageId, "memory_match", whenAccepted.plusSeconds(90)))
        val event = SharedExperienceTimeline.eventsByIds(
            role, listOf("game-invite-accepted-$role-$messageId")).single()
        // The durable shared timeline intentionally stores millisecond precision.
        assertEquals(whenAccepted.truncatedTo(java.time.temporal.ChronoUnit.MILLIS), event.occurredAt)
        assertTrue(event.content.contains("gameId=memory_match"))
        assertFalse(event.content.contains("gameId=yacht_dice"))
    }

    @Test fun actualInvitationAndPartyFactsReachTheCharacterPerceptionPipeline() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "game-aware-" + UUID.randomUUID()
        val invitation = "chat-" + UUID.randomUUID()
        val partyId = UUID.randomUUID().toString()
        val now = Instant.now()
        assertTrue(GameInvitationContinuity.recordAccepted(context, role, invitation, "yacht_dice", now))
        assertTrue(GameInvitationContinuity.recordPartyJoined(
            context, role, "memory_match", partyId, now.plusSeconds(1)))
        assertTrue(GameInvitationContinuity.recordPartyStarted(
            context, role, "memory_match", partyId, now.plusSeconds(2)))
        val perceived = CharacterPerceptionContext.selectRecent(
            SharedExperienceTimeline.recentEvents(role, 160), now.plusSeconds(3),
            limit = 20,
        )
        assertTrue(perceived.any { it.source == "game-invitation-accepted" })
        assertTrue(perceived.any { it.source == "game-party-joined" })
        assertTrue(perceived.any { it.source == "game-party-started" })
        assertTrue(SharedExperienceTimeline.eventsByIds("other-role", perceived.map { it.id }).isEmpty())
    }

    @Test fun acceptedInviteCanEnterCompanionModeAfterOwnerPlayedSolo() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        LuluGames.initialize(context)
        val role = "invite-party-" + UUID.randomUUID()
        val store = LuluGames.store
        store.setPlayWithCharacter(false)
        assertFalse(store.state.value.playWithCharacter)
        // Accepted invitations create a new room with a real opponent, not a reused solo board.
        assertTrue(GameInvitationContinuity.recordAccepted(
            context, role, "invite-" + UUID.randomUUID(), "memory_match"))
        store.startMemoryMatch(role)
        assertEquals(listOf(role), store.state.value.selectedCharacterIds)
        assertEquals(role, store.state.value.selectedCharacterId)
        assertEquals(role, store.state.value.memoryMatch.opponentId)
        assertTrue(store.state.value.playWithCharacter)
    }

    @Test fun inviteRosterTargetsOnlyItsNamedGameAndNeverAGenericHallEntry() {
        val invited = LuluGameState(
            selectedCharacterId = "inviter",
            selectedCharacterIds = listOf("inviter", "friend", "inviter"),
            playWithCharacter = true,
        )
        assertEquals(listOf("inviter", "friend"),
            invitedCompanionsForGame("block_island", "block_island", invited))
        assertEquals(emptyList<String>(),
            invitedCompanionsForGame("block_island", "relic_escape", invited))
        assertEquals(emptyList<String>(),
            invitedCompanionsForGame(null, "block_island", invited))
        assertEquals(emptyList<String>(),
            invitedCompanionsForGame("block_island", "block_island", invited.copy(playWithCharacter = false)))
    }

    @Test fun invitingOtherCharacterCannotClaimOwnersResponse() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "invite-scope-${UUID.randomUUID()}"
        val messageId = "shared-${UUID.randomUUID()}"
        val at = Instant.now()
        assertTrue(GameInvitationContinuity.recordAccepted(context, role, messageId, "yacht_dice", at))
        assertTrue(SharedExperienceTimeline.eventsByIds("unrelated-character", listOf(
            "game-invite-accepted-$role-$messageId")).isEmpty())
        assertNull(GameInvitationCatalog.title("unknown"))
        // The stable edition offers only the small solo games. The game
        // edition additionally exposes the two persistent worlds.
        val expectedSolo = if (LuluGameEdition.worldGamesEnabled)
            setOf("memory_match", "yacht_dice", "block_island", "relic_escape")
        else setOf("memory_match", "yacht_dice")
        assertEquals(expectedSolo, AutonomousGameCatalog.gameNames.keys)
        assertEquals(if (LuluGameEdition.worldGamesEnabled) 8 else 6,
            GameInvitationCatalog.titles.size)
        for (retired in listOf("perfect_man", "rapport_quiz", "rankings")) {
            assertFalse(LuluGameEdition.available(retired))
            assertNull("Retired game must not be invited: " + retired,
                GameInvitationCatalog.title(retired))
            assertFalse(retired in GameLocalRankings.supportedIds)
        }
        assertNull(GameInvitationCatalog.title("deep_sea_journey"))
        if (!LuluGameEdition.worldGamesEnabled) {
            assertNull(GameInvitationCatalog.title("block_island"))
            assertNull(GameInvitationCatalog.title("relic_escape"))
        }
    }
}
