package com.jiacimu.lulu.games

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GameColdStartIsolationTest {
    @Test fun chatMetadataInitializationDoesNotDeleteGameSavesAndHallCleanupIsScoped() {
        val app = RuntimeEnvironment.getApplication()
        fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val retired = "lulu_block_island_game_v1"
        val solo = prefs("character_solo_world_v1")
        val game = prefs("lulu_games")
        val current = """{"coins":0,"selectedCharacterId":"lulu","records":[]}"""
        assertTrue(game.edit().clear().putString("state", current).commit())
        assertTrue(prefs(retired).edit().putString("run", "old island").commit())
        assertTrue(solo.edit().putString("island:old", "retired")
            .putString("relic:live", "keep").commit())
        val other = prefs("lulu_test_unrelated_chat")
        assertTrue(other.edit().putString("history", "keep").commit())
        val store = LuluGameStore(app)
        assertEquals("old island", prefs(retired).getString("run", null))
        assertEquals("retired", solo.getString("island:old", null))
        store.cleanRetiredGames()
        assertFalse(prefs(retired).contains("run"))
        assertFalse(solo.contains("island:old"))
        assertEquals("keep", solo.getString("relic:live", null))
        assertEquals("keep", other.getString("history", null))
        assertEquals(current, game.getString("state", null))
        assertTrue(game.getBoolean("retired-island-cleanup-v1", false))
        store.cleanRetiredGames()
        assertEquals("keep", solo.getString("relic:live", null))
    }
}
