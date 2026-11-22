package com.jiacimu.lulu.games

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ArcadeGameLifecycleTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before fun clearGameEditionSaves() {
        assertTrue(app.getSharedPreferences(arcadeIslandSave, Context.MODE_PRIVATE).edit().clear().commit())
        assertTrue(app.getSharedPreferences(arcadeRelicSave, Context.MODE_PRIVATE).edit().clear().commit())
    }

    @Test fun leavingIslandResumesExactlyTheSameVisitAndIgnoresNewParty() {
        val home = ArcadeNativeGame(app, LuluGameStore(app), "island", emptyList())
        val first = home.request(JSONObject().put("verb", "start"))
        val visit = first.getString("session")
        val progressed = home.request(JSONObject().put("verb", "act").put("session", visit)
            .put("action", "move").put("dx", 1).put("dy", 0))
        val x = progressed.getJSONObject("world").getInt("x")
        val returnToHome = ArcadeNativeGame(app, LuluGameStore(app), "island", listOf("late-teammate"))
        val resumed = returnToHome.request(JSONObject().put("verb", "start"))
        assertEquals(visit, resumed.getString("session"))
        assertEquals(x, resumed.getJSONObject("world").getInt("x"))
        assertEquals(emptyList<String>(), ArcadeIslandVisitLedger(app).active()!!.companions)
        try {
            returnToHome.request(JSONObject().put("verb", "remove").put("actor", "late-teammate"))
            fail("Existing rooms must reject roster edits")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("不能中途更换"))
        }
    }

    @Test fun explicitIslandEndPreservesWorldButInvalidatesOldRunAndLetsOwnerStartFresh() {
        val game = ArcadeNativeGame(app, LuluGameStore(app), "island", emptyList())
        val first = game.request(JSONObject().put("verb", "start"))
        val id = first.getString("session")
        game.request(JSONObject().put("verb", "act").put("session", id)
            .put("action", "move").put("dx", 1).put("dy", 0))
        val homeX = checkNotNull(game.island()).world.x
        val ended = game.interrupt()
        assertEquals(id, ended?.runId)
        assertNull(ArcadeIslandVisitLedger(app).active())
        assertEquals(homeX, checkNotNull(game.island()).world.x)
        assertNull(game.interrupt()) // Does not repeat interruption.
        try {
            game.request(JSONObject().put("verb", "act").put("session", id)
                .put("action", "move").put("dx", 1).put("dy", 0))
            fail("Old visit must not move the player's home")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("已经结束"))
        }
        val next = ArcadeNativeGame(app, LuluGameStore(app), "island", emptyList())
            .request(JSONObject().put("verb", "start"))
        assertNotEquals(id, next.getString("session"))
        assertEquals(homeX, next.getJSONObject("world").getInt("x"))
    }

    @Test fun relicInterruptionDoesNotSettleAsFailureOrAwardUnextractedLoot() {
        val store = LuluGameStore(app)
        val game = ArcadeNativeGame(app, store, "relic", emptyList())
        val first = game.request(JSONObject().put("verb", "start"))
        val id = first.getString("session")
        val before = RelicEscapeLedger(app, arcadeRelicSave).read()
        assertEquals(id, before.run?.id)
        val cancelled = game.interrupt()
        assertEquals(id, cancelled?.runId)
        val after = RelicEscapeLedger(app, arcadeRelicSave).read()
        assertNull(after.run)
        assertEquals(before.vault, after.vault)
        assertEquals(before.coins, after.coins)
        assertEquals(before.awarded, after.awarded)
        assertEquals(before.successes, after.successes)
        assertTrue(store.state.value.records.none { it.detailsJson.contains(id) })
        try {
            game.request(JSONObject().put("verb", "act").put("session", id)
                .put("action", "move").put("dx", 1).put("dy", 0))
            fail("An ended expedition must reject stale actions")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("已经结束"))
        }
        val fresh = ArcadeNativeGame(app, store, "relic", emptyList())
            .request(JSONObject().put("verb", "start"))
        assertNotEquals(id, fresh.getString("session"))
    }
}
