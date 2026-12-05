package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContentValues
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** Row-based authoritative chat storage. No whole-history JSON on normal writes.
 * The preference marker switches authority only after the migration transaction commits.
 * All DB accesses are serialized with backup copy; rollback-journal mode keeps a
 * closed database self-contained for the existing ZIP backup format. */
internal object ChatRowStorage {
    const val FILE_NAME = "lulu_chat_rows_v2.db"
    const val MARKER = "chat_rows_v2"
    const val REVISION = "chat_revision_v2"
    const val LEGACY_KEY = "state_v1"
    private const val PREFS = "lulu_chat_store"
    private val gate = Any()

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(MARKER, false)

    private fun <T> access(context: Context, create: Boolean = false, action: (SQLiteDatabase) -> T): T = synchronized(gate) {
        val file = context.getDatabasePath(FILE_NAME)
        if (create) file.parentFile?.mkdirs()
        else check(file.isFile) { "聊天数据库缺失，禁止覆盖原存档" }
        val flags = SQLiteDatabase.OPEN_READWRITE or (if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0)
        SQLiteDatabase.openDatabase(file.path, null, flags).use { db ->
            // Disable Android's optional compatibility WAL as well: backup
            // copies the closed main file, never an uncheckpointed journal.
            db.disableWriteAheadLogging()
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
                check(cursor.moveToFirst() && cursor.getString(0).equals("delete", ignoreCase = true)) {
                    "聊天数据库未能启用安全备份日志模式"
                }
            }
            if (create) {
                db.execSQL("CREATE TABLE IF NOT EXISTS conversations (id TEXT PRIMARY KEY, body TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS messages (chat_id TEXT NOT NULL, position INTEGER NOT NULL, body TEXT NOT NULL, created INTEGER NOT NULL, widget_visible INTEGER NOT NULL, author TEXT, PRIMARY KEY(chat_id, position))")
                db.execSQL("CREATE INDEX IF NOT EXISTS chat_widget_recent ON messages(chat_id, widget_visible, created DESC)")
            }
            action(db)
        }
    }

    private inline fun transaction(db: SQLiteDatabase, action: () -> Unit) {
        db.beginTransaction()
        try { action(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    private fun putConversation(db: SQLiteDatabase, row: JSONObject) {
        val values = ContentValues().apply { put("id", row.getString("id")); put("body", row.toString()) }
        check(db.insertWithOnConflict("conversations", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }
    private fun putMessage(db: SQLiteDatabase, chat: String, position: Int, row: JSONObject) {
        val visible = row.optString("sender") == "Character" && row.optString("status") == "Sent" &&
            !row.optBoolean("onBehalfByOwner") && row.optString("content").isNotBlank()
        val values = ContentValues().apply {
            put("chat_id", chat); put("position", position); put("body", row.toString())
            put("created", Instant.parse(row.getString("createdAt")).toEpochMilli())
            put("widget_visible", if (visible) 1 else 0)
            if (row.isNull("authorCharacterId")) putNull("author") else put("author", row.optString("authorCharacterId"))
        }
        check(db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    /** A failed migration leaves the original preference untouched. A process
     * killed before the marker commits can safely rebuild from the original. */
    fun migrate(context: Context, prefs: SharedPreferences, conversations: List<LuluConversation>,
                messages: Map<String, List<LuluChatMessage>>, encodeConversation: (LuluConversation) -> JSONObject,
                encodeMessage: (LuluChatMessage) -> JSONObject) {
        access(context, create = true) { db ->
            transaction(db) {
                db.delete("messages", null, null); db.delete("conversations", null, null)
                conversations.forEach { putConversation(db, encodeConversation(it)) }
                messages.forEach { (id, list) -> list.forEachIndexed { index, message ->
                    putMessage(db, id, index, encodeMessage(message))
                } }
            }
            // Marker and removal are one preference commit. No live row writes
            // are admitted before this transition succeeds.
            check(prefs.edit().putBoolean(MARKER, true).remove(LEGACY_KEY).commit()) { "聊天数据库迁移标记保存失败" }
        }
    }

    fun read(context: Context, decodeConversation: (JSONObject) -> LuluConversation,
             decodeMessage: (JSONObject) -> LuluChatMessage): Pair<List<LuluConversation>, Map<String, List<LuluChatMessage>>> =
        access(context) { db ->
            val conversations = db.rawQuery("SELECT id, body FROM conversations", null).use { c ->
                buildList { while (c.moveToNext()) {
                    val row = JSONObject(c.getString(1))
                    check(row.getString("id") == c.getString(0))
                    add(decodeConversation(row))
                } }
            }
            val messages = linkedMapOf<String, MutableList<LuluChatMessage>>()
            db.rawQuery("SELECT chat_id, position, body FROM messages ORDER BY chat_id, position", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val list = messages.getOrPut(id) { mutableListOf() }
                    check(c.getInt(1) == list.size) { "聊天数据库消息顺序损坏" }
                    val row = JSONObject(c.getString(2))
                    check(row.getString("conversationId") == id && row.getString("id").isNotBlank())
                    list.add(decodeMessage(row))
                }
            }
            // Include empty conversations so opening a chat never needs a write lock.
            conversations.forEach { messages.getOrPut(it.id) { mutableListOf() } }
            conversations to messages
        }

    fun update(context: Context, prefs: SharedPreferences,
               oldConversations: List<LuluConversation>, oldMessages: Map<String, List<LuluChatMessage>>,
               conversations: List<LuluConversation>, messages: Map<String, List<LuluChatMessage>>,
               encodeConversation: (LuluConversation) -> JSONObject, encodeMessage: (LuluChatMessage) -> JSONObject) {
        access(context) { db ->
            transaction(db) {
                val oldById = oldConversations.associateBy { it.id }
                val newIds = conversations.mapTo(hashSetOf()) { it.id }
                for (id in oldById.keys - newIds) db.delete("conversations", "id=?", arrayOf(id))
                conversations.forEach { if (oldById[it.id] != it) putConversation(db, encodeConversation(it)) }
                for (id in oldMessages.keys - messages.keys) db.delete("messages", "chat_id=?", arrayOf(id))
                for ((id, list) in messages) {
                    val old = oldMessages[id].orEmpty()
                    if (old === list) continue
                    // Same immutable records are reused by append/map. Only
                    // changed/new rows are encoded; unchanged chats are skipped.
                    for (index in list.indices) {
                        val previous = old.getOrNull(index)
                        val message = list[index]
                        if (previous !== message && previous != message) putMessage(db, id, index, encodeMessage(message))
                    }
                    if (old.size > list.size) db.delete("messages", "chat_id=? AND position>=?",
                        arrayOf(id, list.size.toString()))
                }
            }
        }
        // Small notification only; the SQLite transaction above owns durability.
        prefs.edit().putLong(REVISION, System.nanoTime()).apply()
    }

    /** Widget-only startup must not load full chat history. */
    fun widgetRoot(context: Context): JSONObject = access(context) { db ->
        val conversations = JSONArray()
        val messages = JSONObject()
        db.rawQuery("SELECT body FROM conversations", null).use { c ->
            while (c.moveToNext()) {
                val row = JSONObject(c.getString(0))
                conversations.put(row)
                val id = row.getString("id")
                val role = row.optString("characterId")
                if (!row.isNull("groupChat")) continue
                db.rawQuery("SELECT body FROM messages WHERE chat_id=? AND widget_visible=1 AND (author IS NULL OR author=?) ORDER BY created DESC, position DESC LIMIT 1",
                    arrayOf(id, role)).use { m ->
                    if (m.moveToFirst()) messages.put(id, JSONArray().put(JSONObject(m.getString(0))))
                }
            }
        }
        JSONObject().put("conversations", conversations).put("messages", messages)
    }

    /** Explicit legacy import only: enumerate IDs, not old message bodies. */
    fun importIndex(context: Context): JSONObject = access(context) { db ->
        val conversations = JSONArray()
        val messages = JSONObject()
        db.rawQuery("SELECT body FROM conversations", null).use { c ->
            while (c.moveToNext()) conversations.put(JSONObject(c.getString(0)))
        }
        db.rawQuery("SELECT DISTINCT chat_id FROM messages", null).use { c ->
            while (c.moveToNext()) messages.put(c.getString(0), JSONArray())
        }
        JSONObject().put("conversations", conversations).put("messages", messages)
    }

    fun appendImported(context: Context, conversations: JSONArray, firstNew: Int, messages: JSONObject) {
        access(context) { db ->
            transaction(db) {
                for (index in firstNew until conversations.length()) {
                    val row = conversations.getJSONObject(index)
                    val id = row.getString("id")
                    putConversation(db, row)
                    val list = messages.getJSONArray(id)
                    for (n in 0 until list.length()) putMessage(db, id, n, list.getJSONObject(n))
                }
            }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(REVISION, System.nanoTime()).apply()
    }

    fun <T> copyForBackup(action: () -> T): T = synchronized(gate) { action() }
}
