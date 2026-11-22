package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.SharedExperienceTimeline
import org.json.JSONArray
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
class GameSessionInterruptionTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Test fun enteringDifferentRosterNeverReplacesStartedMemoryBoard() {
        app.getSharedPreferences("lulu_games", Context.MODE_PRIVATE).edit().clear().commit()
        val store = LuluGameStore(app)
        store.startMemoryMatch(null)
        val solo = store.state.value.memoryMatch
        assertFalse(GameSessionExitPolicy.memoryInProgress(solo))
        store.openMemoryCard(0)
        assertTrue(GameSessionExitPolicy.memoryInProgress(store.state.value.memoryMatch))
        store.startMemoryMatch("new-companion")
        assertEquals(solo.id, store.state.value.memoryMatch.id)
        assertNull(store.state.value.memoryMatch.opponentId)
        assertTrue(GameSessionExitPolicy.memoryInProgress(store.state.value.memoryMatch))
        store.startMemoryMatch(null) // Returning to the same game must not reset the open cards.
        assertEquals(solo.id, store.state.value.memoryMatch.id)
    }

    @Test fun explicitMemoryEndBypassesRosterProtectionAndCreatesFreshBoard() {
        app.getSharedPreferences("lulu_games", Context.MODE_PRIVATE).edit().clear().commit()
        val store = LuluGameStore(app)
        store.startMemoryMatch("opponent-a")
        val old = store.state.value.memoryMatch
        store.openMemoryCard(0)
        assertEquals(old.id, store.state.value.memoryMatch.id)
        val retired = store.interruptMemoryMatch()
        assertEquals(old.id, retired?.id)
        assertNotEquals(old.id, store.state.value.memoryMatch.id)
        store.startMemoryMatch("opponent-b")
        assertEquals("opponent-b", store.state.value.memoryMatch.opponentId)
    }

    @Test fun explicitYachtEndArchivesRunAndNextRoomStartsFresh() {
        app.getSharedPreferences("lulu_games", Context.MODE_PRIVATE).edit().clear().commit()
        val store = LuluGameStore(app)
        store.selectCharacters(listOf("role-a"))
        val started = store.openYachtMatch()
        store.saveYachtMatch(started.copy(rolls = 2, dice = listOf(1,2,3,4,5)))
        val ended = store.interruptYachtMatch()
        assertEquals(started.id, ended?.id)
        assertNull(store.yachtMatch())
        val archived = JSONArray(app.getSharedPreferences("lulu_games", Context.MODE_PRIVATE)
            .getString("yacht_interrupted_matches_v1", "[]"))
        assertEquals(started.id, archived.getJSONObject(0).getString("id"))
        assertEquals(2, archived.getJSONObject(0).getInt("rolls"))
        assertNull(store.interruptYachtMatch()) // Cannot duplicate archived data.
        assertNotEquals(started.id, LuluGameStore(app).openYachtMatch().id)
    }

    @Test fun soupAbandonmentPreservesUnrevealedConversationWithoutContinuingIt() {
        app.getSharedPreferences("lulu_turtle_soup_room_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val archive = TurtleSoupRoomArchive(app)
        val active = SoupRoom(
            companions = listOf("role-a"), started = true,
            lines = listOf(SoupLine("你", SoupKind.QUESTION, "是不是有第二个人？")),
        )
        archive.save(active)
        val ended = archive.interrupt()
        assertEquals(active.id, ended?.id)
        assertNull(TurtleSoupRoomArchive(app).read())
        assertNull(archive.interrupt())
        val history = JSONArray(app.getSharedPreferences("lulu_turtle_soup_room_v1",
            Context.MODE_PRIVATE).getString("interrupted_rooms", "[]"))
        assertEquals(active.id, history.getJSONObject(0).getString("id"))
        assertFalse(history.getJSONObject(0).getBoolean("revealed"))
        assertEquals(1, history.getJSONObject(0).getJSONArray("lines").length())
    }

    @Test fun skyfallEndForfeitsOnlyOwnerStakeAndRefundsUnwillingTeammate() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book = SkyfallLedger(app)
        val at = Instant.parse("2026-11-22T07:00:00Z")
        book.claim("user", "你", daily = true, now = at)
        book.claim("role:role-a", "同伴", daily = true, now = at)
        val walletsBefore = book.snapshot().wallets.associate { it.id to it.coins }
        val round = book.begin(listOf(
            SkyfallBet("user", "你", 500L),
            SkyfallBet("role:role-a", "同伴", 300L, 1.3),
        ), now = at.toEpochMilli())
        assertEquals(round.id, book.snapshot().round?.id)
        val ended = book.interruptActiveSession(at.toEpochMilli() + 100L)
        assertEquals(round.id, ended?.round?.id)
        val after = SkyfallLedger(app).snapshot()
        assertNull(after.round)
        assertTrue(after.history.isEmpty())
        assertEquals(walletsBefore.getValue("user") - 500L,
            after.wallets.first { it.id == "user" }.coins)
        assertEquals(walletsBefore.getValue("role:role-a"),
            after.wallets.first { it.id == "role:role-a" }.coins)
        assertNull(book.interruptActiveSession())
    }

    @Test fun realInterruptionNoticeIsPrivateIdempotentAndNeverCallsItAVictory() {
        val role = "interrupt-role-" + UUID.randomUUID()
        val observer = "observer-" + UUID.randomUUID()
        val receipt = GameInterruptionReceipt("memory_match", UUID.randomUUID().toString(),
            listOf(role, role))
        assertTrue(GameSessionInterruption.record(app, receipt))
        assertTrue(GameSessionInterruption.record(app, receipt))
        val id = "game-interrupted-memory_match-${receipt.runId}-$role"
        val events = SharedExperienceTimeline.eventsByIds(role, listOf(id))
        assertEquals(1, events.size)
        assertEquals("game-session-interrupted", events.single().source)
        assertTrue(events.single().content.contains("主动结束"))
        assertTrue(events.single().content.contains("不代表通关、胜负"))
        assertTrue(SharedExperienceTimeline.eventsByIds(observer, listOf(id)).isEmpty())
    }
}
