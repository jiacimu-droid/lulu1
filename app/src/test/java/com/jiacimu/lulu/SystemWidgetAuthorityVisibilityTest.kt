package com.jiacimu.lulu

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.jiacimu.lulu.data.ChatRowStorage
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.DigitalWorldExpansionStore
import com.jiacimu.lulu.data.InMemoryLuluChatStore
import com.jiacimu.lulu.data.MomentFriendAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SystemWidgetAuthorityVisibilityTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val data = LauncherFixtures(app)
    private val roles get() = app.getSharedPreferences(SystemWidgetAudience.CHARACTERS, 0)
    private val links get() = app.getSharedPreferences(MomentFriendAccess.PREFS, 0)
    private fun roster(vararg ids: String) {
        val raw = JSONArray(ids.map { JSONObject().put("characterId", it).put("displayName", "NAME-" + it) })
        assertTrue(roles.edit().clear().putString("state_v1", raw.toString()).commit())
    }

    @Test fun persistedOwnerAudienceControlsColdReadIncludingTombstonesAndExplicitRegrant() {
        roster("a", "b")
        val feed = JSONArray().put(data.post("a", "POST")).put(data.post("b", "OTHER")).toString()
        fun visible(id: String) = SystemWidgetProjection.moment(feed, id, SystemWidgetAudience.read(app))?.text
        assertEquals("POST", visible("a"))
        assertTrue(links.edit().putStringSet(MomentFriendAccess.OWNER_REMOVED, setOf("a")).commit())
        assertNull(visible("a"))
        assertEquals("OTHER", visible("b"))
        assertTrue(links.edit().putStringSet(MomentFriendAccess.LINKS, setOf("a\u001fuser"))
            .remove(MomentFriendAccess.OWNER_REMOVED).commit())
        assertEquals("POST", visible("a"))
        assertTrue(roles.edit().putStringSet(SystemWidgetAudience.DELETED, setOf("a")).commit())
        assertNull(visible("a"))
        assertFalse(SystemWidgetAudience.read(app).roles.containsKey("a"))
        assertFalse(SystemWidgetAudience.read(app).canViewMoment("absent"))
    }

    @Test fun residentRequiresBothActiveRegistrationAndOwnerLinkAlsoForLegacyLifeData() {
        val id = "resident:r"
        roster(id)
        val world = app.getSharedPreferences(DigitalWorldExpansionStore.PREFS_NAME, 0)
        val life = app.getSharedPreferences(DigitalLifeProfileStore.PREFS_NAME, 0)
        val resident = JSONObject().put("id", "r").put("name", "Example").put("homeLocationCode", "test")
        val entry = JSONObject().put("characterId", id).put("enabled", true)
        fun allowed() = SystemWidgetAudience.read(app).canViewMoment(id)
        assertTrue(world.edit().putString(DigitalWorldExpansionStore.KEY_RESIDENTS, JSONArray().put(resident).toString()).commit())
        assertTrue(life.edit().putString(DigitalLifeProfileStore.LEGACY_KEY_STATE, JSONArray().put(entry).toString()).commit())
        assertFalse(allowed())
        assertTrue(links.edit().putStringSet(MomentFriendAccess.LINKS, setOf("$id\u001fuser")).commit())
        assertTrue(allowed())
        fun form(value: String) = life.edit().putString(DigitalLifeProfileStore.KEY_STATE,
            JSONArray().put(entry.put("lifeForm", value)).toString()).commit()
        assertTrue(form("UNRESOLVED"))
        assertFalse(allowed())
        assertTrue(form("DIGITAL"))
        assertTrue(allowed())
        assertTrue(world.edit().remove(DigitalWorldExpansionStore.KEY_RESIDENTS).commit())
        assertFalse(allowed())
    }

    @Test fun bothSidesOfLauncherHandoffClearStaleContent() {
        roster("a")
        val before = SystemWidgetAudience.read(app)
        var visible: String? = "STALE"
        val revoke = { links.edit().putStringSet(MomentFriendAccess.OWNER_REMOVED, setOf("a")).commit() }
        val current = { before == SystemWidgetAudience.read(app) }
        assertFalse(publishWidgetIfCurrent(current, { visible = "POST"; assertTrue(revoke()) }, { visible = null }))
        assertNull(visible)
        visible = "HOST_RETAINED"
        assertFalse(publishWidgetIfCurrent(current, { fail("published after revoke") }, { visible = null }))
        assertNull(visible)
        assertTrue(links.edit().remove(MomentFriendAccess.OWNER_REMOVED).commit())
        assertTrue(publishWidgetIfCurrent(current, { visible = "NEW" }, { fail("stale negative") }))
        assertEquals("NEW", visible)
    }

    private fun db(block: (SQLiteDatabase) -> Unit) {
        SQLiteDatabase.openDatabase(app.getDatabasePath(ChatRowStorage.FILE_NAME).path, null,
            SQLiteDatabase.OPEN_READWRITE).use(block)
    }

    @Test fun oldDatabaseIsSafeBeforeUpgradeAndTheNextStoreOpenAddsTheSparseIndex() = with(data) {
        seed(row("first", "LEGAL"), row("last", "RETRACTED"), receipt("last"),
            second = listOf(row("last", "UNBOUND", chat = "two")))
        InMemoryLuluChatStore(incrementalStorage = true).initialize(app)
        val index = "chat_widget_receipt_v1"
        db { sql ->
            sql.execSQL("DROP INDEX $index")
            sql.execSQL("UPDATE messages SET body = REPLACE(body, '撤回', '\\u64a4\\u56de') WHERE position = 2")
        }
        fun expect() {
            val raw = ChatRowStorage.widgetRoot(app, setOf("a")).toString()
            assertEquals("LEGAL", SystemWidgetProjection.chats(raw).getValue("a").latest?.text)
            assertFalse(raw.contains("UNBOUND"))
            assertFalse(raw.contains("RETRACTED"))
        }
        expect()
        db { sql -> sql.rawQuery("SELECT name FROM sqlite_master WHERE name=?", arrayOf(index)).use {
            assertFalse("No cold-launch migration", it.moveToFirst())
        } }
        val chat = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
        assertEquals(3, chat.messages("one").value.size)
        db { sql -> sql.rawQuery("SELECT sql FROM sqlite_master WHERE name=?", arrayOf(index)).use {
            assertTrue(it.moveToFirst())
            val predicate = it.getString(0).substringAfter(" WHERE ")
            sql.rawQuery("EXPLAIN QUERY PLAN SELECT body FROM messages INDEXED BY $index " +
                "WHERE chat_id=? AND $predicate", arrayOf("one")).use { plan ->
                assertTrue(plan.moveToFirst())
                assertTrue(plan.getString(3).contains(index))
            }
        } }
        expect()
    }

    @Test fun rollbackDoesNotPublishAndObserverFailureDoesNotResurrectACommittedRecall() = with(data) {
        seed(row("first", "REPLY"))
        val chat = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
        val before = SystemWidgetChatStamp.read(app)
        val previous = ChatRowStorage.onWidgetCommit
        var notifications = 0
        try {
            ChatRowStorage.onWidgetCommit = { notifications++; error("synthetic receiver failure") }
            db { it.execSQL("CREATE TRIGGER reject_recall BEFORE INSERT ON messages " +
                "BEGIN SELECT RAISE(ABORT, 'synthetic rollback'); END") }
            assertTrue(runCatching { chat.appendSystemMessage("one", "[撤回|first] Failed") }.isFailure)
            assertEquals(before, SystemWidgetChatStamp.read(app))
            assertEquals(0, notifications)
            assertEquals("REPLY", SystemWidgetProjection.liveChats(chat)!!.getValue("a").latest?.text)
            db { it.execSQL("DROP TRIGGER reject_recall") }
            chat.appendSystemMessage("one", "[撤回|first] OK")
            assertNotEquals(before, SystemWidgetChatStamp.read(app))
            assertEquals(1, notifications)
            val reopened = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
            assertNull(SystemWidgetProjection.liveChats(reopened)!!.getValue("a").latest)
            assertNull(SystemWidgetProjection.chats(ChatRowStorage.widgetRoot(app).toString()).getValue("a").latest)
            assertEquals(2, reopened.messages("one").value.size)
        } finally {
            ChatRowStorage.onWidgetCommit = previous
        }
    }

    @Test fun importedReceiptsHideOnlyTheirOwnIdsAndShortcutRoutingNeverNeedsBodies() = with(data) {
        seed(row("duplicated-id", "ORIGINAL"))
        InMemoryLuluChatStore(incrementalStorage = true).initialize(app)
        val raw = JSONArray().put(JSONObject().put("id", "import").put("characterId", "c")
            .put("lastMessage", "IMPORTED_SECRET").put("updatedAt", "2026-01-01T00:00:00Z"))
        val rows = JSONArray().put(row("other", "OLDER", chat = "import"))
            .put(row("duplicated-id", "IMPORTED_SECRET", chat = "import"))
            .put(row("notice", "[撤回|duplicated-id] done", "System", "import"))
        ChatRowStorage.appendImported(app, raw, 0, JSONObject().put("import", rows))
        val bound = setOf("a", "c")
        val previews = setOf("c")
        val imported = ChatRowStorage.widgetRoot(app, bound, previews).toString()
        val chats = SystemWidgetProjection.chats(imported, bound, previews)
        assertFalse(imported.contains("IMPORTED_SECRET"))
        assertFalse(imported.contains("ORIGINAL"))
        assertEquals("one", chats.getValue("a").conversationId)
        assertNull(chats.getValue("a").latest)
        assertEquals("OLDER", chats.getValue("c").latest?.text)
        assertEquals("ORIGINAL", SystemWidgetProjection.chats(ChatRowStorage.widgetRoot(app).toString())
            .getValue("a").latest?.text)
        assertEquals(3, InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
            .messages("import").value.size)
    }
}
