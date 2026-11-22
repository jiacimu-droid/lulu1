package com.jiacimu.lulu.games

import com.jiacimu.lulu.data.EventEvidenceKind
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
class GameTeamConversationTimelineTest {
    @Test fun playerSpeechAndRoleReplyBecomeOneRoomInEachParticipantsOriginalTimeline() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val first = "game-role-" + UUID.randomUUID()
        val second = "game-role-" + UUID.randomUUID()
        val stranger = "game-role-" + UUID.randomUUID()
        val run = UUID.randomUUID().toString()
        val now = Instant.now()
        assertTrue(GameTeamConversationTimeline.recordOwner(context, "block_island", run,
            listOf(first, second), "先去盖房子吧", true, "speech-1", now))
        assertTrue(GameTeamConversationTimeline.recordCompanion(context, "block_island", run,
            listOf(first, second), first, "我采木，你找地方", "reply-1", now.plusMillis(2)))
        for (role in listOf(first, second)) {
            val room = SharedExperienceTimeline.sessionEvents(role, "game-session-block_island-" + run)
            assertEquals(2, room.size)
            assertEquals("先去盖房子吧", room[0].content)
            assertEquals("game-team-owner-stt", room[0].source)
            assertEquals(EventEvidenceKind.UserStatement, room[0].evidenceKind)
            assertEquals("我采木，你找地方", room[1].content)
            assertEquals(EventEvidenceKind.CharacterStatement, room[1].evidenceKind)
            assertEquals(2, GameTeamConversationTimeline.recentLines(role, "block_island", run).size)
        }
        assertTrue(SharedExperienceTimeline.sessionEvents(stranger, "game-session-block_island-" + run).isEmpty())
        assertTrue(GameTeamConversationTimeline.recentLines(first, "block_island", "other-session").isEmpty())
    }

    @Test fun replayCannotEditSpokenWordsAndNonMemberCannotSpeakAsCharacter() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "game-role-" + UUID.randomUUID()
        val run = UUID.randomUUID().toString()
        val now = Instant.now()
        assertFalse(GameTeamConversationTimeline.recordOwner(context, "unknown", run,
            listOf(role), "not a real game", false))
        assertFalse(GameTeamConversationTimeline.recordCompanion(context, "relic_escape", run,
            listOf(role), "not-in-the-party", "should not be written"))
        assertTrue(GameTeamConversationTimeline.recordOwner(context, "relic_escape", run,
            listOf(role), "这个箱子让我开", false, "same-id", now))
        val eventId = "game-conversation-relic_escape-" + run + "-same-id-" + role
        val initial = SharedExperienceTimeline.eventsByIds(role, listOf(eventId)).single()
        assertTrue(GameTeamConversationTimeline.recordOwner(context, "relic_escape", run,
            listOf(role), "迟到回调不能改台词", true, "same-id", now.plusSeconds(30)))
        val replay = SharedExperienceTimeline.eventsByIds(role, listOf(eventId)).single()
        assertEquals(initial.content, replay.content)
        assertEquals(initial.occurredAt, replay.occurredAt)
        assertEquals(initial.revision, replay.revision)
        assertEquals("game-team-owner-text", replay.source)
    }

    @Test fun onlyAcceptedEngineActionIsAFirstHandRoleReceiptAndReplayIsIdempotent() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val actor = "game-role-" + UUID.randomUUID()
        val teammate = "game-role-" + UUID.randomUUID()
        val run = UUID.randomUUID().toString()
        assertFalse(GameTeamConversationTimeline.recordEngineAcceptedAction(
            context, "block_island", run, actor, 4, "plan_harvest_wood", ""))
        assertTrue(GameTeamConversationTimeline.recordEngineAcceptedAction(
            context, "block_island", run, actor, 4, "plan_harvest_wood",
            "已排定去采集三份木材；尚未实际砍到树"))
        assertTrue(GameTeamConversationTimeline.recordEngineAcceptedAction(
            context, "block_island", run, actor, 4, "plan_harvest_wood",
            "已排定去采集三份木材；尚未实际砍到树"))
        val own = SharedExperienceTimeline.sessionEvents(actor, "game-session-block_island-" + run)
            .filter { it.source == "game-team-action" }
        assertEquals(1, own.size)
        assertEquals(EventEvidenceKind.ToolResult, own.single().evidenceKind)
        assertTrue(own.single().content.contains("尚未实际砍到树"))
        assertTrue(own.single().content.contains("不等于沿途行动或目标完成"))
        assertTrue(SharedExperienceTimeline.sessionEvents(
            teammate, "game-session-block_island-" + run).isEmpty())
        assertTrue(GameTeamConversationTimeline.recordEngineAcceptedAction(
            context, "relic_escape", run, teammate, 7, "plan_deliver",
            "已确认送宝目标，下一回合才开始走向玩家"))
        val other = SharedExperienceTimeline.sessionEvents(
            teammate, "game-session-relic_escape-" + run)
        assertEquals(1, other.size)
        assertTrue(other.single().content.contains("下一回合才开始"))
    }

    @Test fun turtleSoupCommittedDiscussionIsSharedOnlyWithinActualPartyAndIdempotent() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val first = "soup-role-" + UUID.randomUUID()
        val second = "soup-role-" + UUID.randomUUID()
        val stranger = "soup-role-" + UUID.randomUUID()
        val room = UUID.randomUUID().toString()
        assertTrue(GameTeamConversationTimeline.recordOwner(
            context, "turtle_soup", room, listOf(first, second),
            "这会不会和监控画面有关？", false, "owner-1"))
        assertTrue(GameTeamConversationTimeline.recordCompanion(
            context, "turtle_soup", room, listOf(first, second),
            first, "我先问是不是录像倒放", "companion-2"))
        assertTrue(GameTeamConversationTimeline.recordCompanion(
            context, "turtle_soup", room, listOf(first, second),
            first, "我先问是不是录像倒放", "companion-2"))
        assertFalse(GameTeamConversationTimeline.recordCompanion(
            context, "turtle_soup", room, listOf(first, second),
            stranger, "我并不在这个房间"))
        for (role in listOf(first, second)) {
            val events = SharedExperienceTimeline.sessionEvents(
                role, "game-session-turtle_soup-" + room)
            assertEquals(2, events.size)
            assertEquals(EventEvidenceKind.UserStatement, events[0].evidenceKind)
            assertEquals("game-team-companion", events[1].source)
            assertEquals(2, GameTeamConversationTimeline.recentLines(
                role, "turtle_soup", room).size)
        }
        assertTrue(SharedExperienceTimeline.sessionEvents(
            stranger, "game-session-turtle_soup-" + room).isEmpty())
    }

    @Test fun soupTruthReachesAllActualPlayersOnlyAfterRevealAndNotWhenChangingPuzzle() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val first = "soup-reveal-" + UUID.randomUUID()
        val second = "soup-reveal-" + UUID.randomUUID()
        val stranger = "soup-reveal-" + UUID.randomUUID()
        val run = UUID.randomUUID().toString()
        val locked = SoupRoom(
            id = run, started = true, companions = listOf(first, second, first),
        )
        val truth = locked.puzzle.truth
        assertFalse(GameTeamConversationTimeline.recordSoupConclusion(context, locked, skipped = false))
        assertTrue(SharedExperienceTimeline.sessionEvents(first, "game-session-turtle_soup-" + run).isEmpty())

        val revealed = locked.copy(revealed = true)
        val at = Instant.now()
        assertTrue(GameTeamConversationTimeline.recordSoupConclusion(context, revealed, skipped = false, at = at))
        val session = "game-session-turtle_soup-" + run
        for (role in listOf(first, second)) {
            val events = SharedExperienceTimeline.sessionEvents(role, session)
            assertEquals(1, events.size)
            assertEquals("game-soup-conclusion", events.single().source)
            assertEquals(EventEvidenceKind.ToolResult, events.single().evidenceKind)
            assertTrue(events.single().content.contains("主人点击了「揭晓汤底」"))
            assertTrue(events.single().content.contains(truth))
        }
        assertTrue(SharedExperienceTimeline.sessionEvents(stranger, session).isEmpty())
        val before = SharedExperienceTimeline.sessionEvents(first, session).single()
        assertTrue(GameTeamConversationTimeline.recordSoupConclusion(context, revealed, skipped = false, at = at))
        val after = SharedExperienceTimeline.sessionEvents(first, session).single()
        assertEquals(before.id, after.id)
        assertEquals(before.revision, after.revision)
        assertEquals(before.occurredAt, after.occurredAt)

        val skipRoom = locked.copy(id = UUID.randomUUID().toString(), revealed = true)
        assertTrue(GameTeamConversationTimeline.recordSoupConclusion(context, skipRoom, skipped = true))
        for (role in listOf(first, second)) {
            val result = SharedExperienceTimeline.sessionEvents(
                role, "game-session-turtle_soup-" + skipRoom.id,
            ).single().content
            assertTrue(result.contains("没有揭晓汤底"))
            assertFalse(result.contains(truth))
        }
        val solvedRoom = locked.copy(id = UUID.randomUUID().toString(), revealed = true, solved = true)
        assertTrue(GameTeamConversationTimeline.recordSoupConclusion(context, solvedRoom, skipped = false))
        assertTrue(SharedExperienceTimeline.sessionEvents(
            second, "game-session-turtle_soup-" + solvedRoom.id,
        ).single().content.contains("成功还原真相"))
    }

    @Test fun soupArchiveKeepsTheTruthButGenericGameMemoryCannotLeakAnUnrevealedAnswer() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        SharedExperienceTimeline.initialize(context.applicationContext)
        val role = "soup-archive-" + UUID.randomUUID()
        val settled = SoupRoom(id = UUID.randomUUID().toString(), started = true, revealed = true)
        val store = LuluGameStore(context)
        val recordId = store.recordExternalGame(
            type = LuluGameType.TurtleSoup,
            title = "海龟汤 · " + settled.puzzle.title,
            score = 25, reward = 0,
            summary = "玩家直接换题；并没有公开答案。",
            detailsJson = settled.toJson(),
            characterIdOverride = role,
            playedWithCharacterOverride = true,
            recordIdOverride = settled.id,
        )
        val saved = store.state.value.records.first { it.id == recordId }
        assertEquals(settled.puzzle.truth, org.json.JSONObject(saved.detailsJson).getString("locked_truth"))
        val receipt = SharedExperienceTimeline.eventsByIds(role, listOf("game-raw-" + recordId)).single()
        assertTrue(receipt.content.contains("并没有公开答案"))
        assertFalse(receipt.content.contains(settled.puzzle.truth))
    }

    @Test fun sameMillisecondSpeechPreservesActualOrderInBothDirections() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val role = "classic-tie-role-" + UUID.randomUUID()
        val at = Instant.now()

        val ownerFirstRoom = UUID.randomUUID().toString()
        assertTrue(GameTeamConversationTimeline.recordOwner(
            context, "yacht_dice", ownerFirstRoom, listOf(role),
            "玩家先发言", true, "owner-tie", at))
        assertTrue(GameTeamConversationTimeline.recordCompanion(
            context, "yacht_dice", ownerFirstRoom, listOf(role),
            role, "角色随后回复", "role-tie", at))
        val ownerFirst = "game-session-yacht_dice-" + ownerFirstRoom
        assertEquals(listOf("game-team-owner-stt", "game-team-companion"),
            SharedExperienceTimeline.sessionEvents(role, ownerFirst).map { it.source })
        assertEquals("game-team-companion",
            SharedExperienceTimeline.sessionEvents(role, ownerFirst, 1).single().source)
        assertEquals(listOf("玩家先发言", "角色随后回复"),
            SharedExperienceTimeline.sessionStatementEvents(role, ownerFirst).map { it.content })
        assertEquals("角色随后回复",
            SharedExperienceTimeline.sessionStatementEvents(role, ownerFirst, 1).single().content)

        val roleFirstRoom = UUID.randomUUID().toString()
        assertTrue(GameTeamConversationTimeline.recordCompanion(
            context, "memory_match", roleFirstRoom, listOf(role),
            role, "角色先发言", "role-first", at))
        assertTrue(GameTeamConversationTimeline.recordOwner(
            context, "memory_match", roleFirstRoom, listOf(role),
            "玩家随后回答", true, "owner-after", at))
        val roleFirst = "game-session-memory_match-" + roleFirstRoom
        assertEquals(listOf("game-team-companion", "game-team-owner-stt"),
            SharedExperienceTimeline.sessionEvents(role, roleFirst).map { it.source })
        assertEquals("game-team-owner-stt",
            SharedExperienceTimeline.sessionEvents(role, roleFirst, 1).single().source)
        assertEquals(listOf("角色先发言", "玩家随后回答"),
            SharedExperienceTimeline.sessionStatementEvents(role, roleFirst).map { it.content })
    }

    @Test fun classicGamesCommitSpokenOwnerAndCharacterLinesToTheirOwnMatch() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val actor = "classic-role-" + UUID.randomUUID()
        for (game in listOf("yacht_dice", "memory_match")) {
            val room = UUID.randomUUID().toString()
            assertTrue(GameTeamConversationTimeline.recordOwner(
                context, game, room, listOf(actor), "我再看看这局的比分", true, "owner-1",
            ))
            assertTrue(GameTeamConversationTimeline.recordCompanion(
                context, game, room, listOf(actor), actor, "我知道你在追分啦", "role-1",
            ))
            val actual = SharedExperienceTimeline.sessionEvents(actor, "game-session-" + game + "-" + room)
            assertEquals(2, actual.size)
            assertEquals("game-team-owner-stt", actual[0].source)
            assertEquals("game-team-companion", actual[1].source)
            assertEquals(EventEvidenceKind.UserStatement, actual[0].evidenceKind)
            assertEquals(EventEvidenceKind.CharacterStatement, actual[1].evidenceKind)
        }
    }
}
