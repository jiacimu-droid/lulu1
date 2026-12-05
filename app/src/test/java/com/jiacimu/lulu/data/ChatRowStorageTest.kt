package com.jiacimu.lulu.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ChatRowStorageTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
    private fun db(action: (SQLiteDatabase) -> Unit) {
        SQLiteDatabase.openDatabase(app.getDatabasePath(ChatRowStorage.FILE_NAME).path, null,
            SQLiteDatabase.OPEN_READWRITE).use(action)
    }
    private fun seed(count: Int) {
        app.deleteDatabase(ChatRowStorage.FILE_NAME)
        fun conversation(id: String) = JSONObject().put("id", id).put("characterId", "role-$id")
            .put("title", id).put("updatedAt", "2026-01-01T00:00:00Z")
        fun history(id: String) = JSONArray().apply {
            repeat(count) { n -> put(JSONObject().put("id", "$id-$n").put("conversationId", id)
                .put("sender", "User").put("content", "original $n")
                .put("status", "Sent").put("createdAt", "2026-01-01T00:00:00Z")) }
        }
        assertTrue(prefs.edit().clear().putString("state_v1", JSONObject()
            .put("conversations", JSONArray().put(conversation("one")).put(conversation("two")))
            .put("messages", JSONObject().put("one", history("one")).put("two", history("two")))
            .toString()).commit())
    }

    @Test fun migratesAndAppendsWithoutRewritingOldMessages() {
        seed(1000)
        val store = InMemoryLuluChatStore(incrementalStorage = true)
        store.initialize(app)
        assertTrue(ChatRowStorage.enabled(app))
        assertFalse(prefs.contains("state_v1"))
        assertEquals(1000, store.messages("one").value.size)
        assertEquals(1000, store.messages("two").value.size)
        db { database ->
            database.execSQL("CREATE TRIGGER preserve_old BEFORE INSERT ON messages WHEN NEW.position < 1000 BEGIN SELECT RAISE(ABORT, 'rewrote old history'); END")
            database.execSQL("CREATE TRIGGER preserve_other BEFORE INSERT ON messages WHEN NEW.chat_id = 'two' BEGIN SELECT RAISE(ABORT, 'rewrote unrelated history'); END")
        }
        val sent = store.sendUserMessage("one", "one new message")
        val reopened = InMemoryLuluChatStore(incrementalStorage = true)
        reopened.initialize(app)
        assertEquals(1001, reopened.messages("one").value.size)
        assertEquals(sent, reopened.messages("one").value.last())
        assertEquals(1000, reopened.messages("two").value.size)
        assertEquals("original 0", reopened.messages("two").value.first().content)
        assertFalse(prefs.contains("state_v1"))
    }

    @Test fun rejectedRowTransactionKeepsOldMessageAndMetadata() {
        seed(2)
        val store = InMemoryLuluChatStore(incrementalStorage = true)
        store.initialize(app)
        val before = store.messages("one").value
        val metadata = store.conversations.value
        db { it.execSQL("CREATE TRIGGER reject_send BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT, 'disk failure'); END") }
        assertTrue(runCatching { store.sendUserMessage("one", "rejected") }.isFailure)
        assertEquals(before, store.messages("one").value)
        assertEquals(metadata, store.conversations.value)
        val reopened = InMemoryLuluChatStore(incrementalStorage = true)
        reopened.initialize(app)
        assertEquals(before, reopened.messages("one").value)
    }

    @Test fun malformedLegacySourceNeverSwitchesAuthority() {
        app.deleteDatabase(ChatRowStorage.FILE_NAME)
        val raw = "{broken"
        assertTrue(prefs.edit().clear().putString("state_v1", raw).commit())
        val store = InMemoryLuluChatStore(incrementalStorage = true)
        store.initialize(app)
        assertFalse(ChatRowStorage.enabled(app))
        assertTrue(runCatching { store.ensureConversation("new-role", "new") }.isFailure)
        assertEquals(raw, prefs.getString("state_v1", null))
    }
}
