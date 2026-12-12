package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContentValues
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import com.jiacimu.lulu.recalledMessageIdFromReceipt
import java.util.concurrent.atomic.AtomicLong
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
    // Advances only after SQL commit, even if a subsequent observer fails. The observer
    // only queues work; it must never acquire a chat/store lock or touch the launcher here.
    private val widgetVersion = AtomicLong()
    val widgetGeneration: Long get() = widgetVersion.get()
    @Volatile var onWidgetCommit: (() -> Unit)? = null

    // SQLite maintains this sparse partial index on inserts, replacements, deletes
    // and imports in the message transaction. The predicate is only a prefilter;
    // also include escaped JSON and verify the real system receipt in Kotlin.
    private const val RECEIPTS = "widget_visible=0 AND (instr(body,'[撤回|')>0 OR instr(body,'\\u')>0)"
    private const val RECEIPT_INDEX = "chat_widget_receipt_v1"

    private fun installReceiptIndex(db: SQLiteDatabase) {
        // One-time upgrade on normal store open, never a table build in a cold widget.
        // Old or read-only DBs still get the exact same scoped lookup without this index.
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS $RECEIPT_INDEX ON messages(chat_id, position) WHERE $RECEIPTS")
        } catch (failure: android.database.SQLException) {
            android.util.Log.w("ChatRowStorage", "Widget index unavailable; retaining scoped reads", failure)
        }
    }

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(MARKER, false)

    private fun <T> access(context: Context, create: Boolean = false, action: (SQLiteDatabase) -> T): T {
        var committed = false
        try {
            return synchronized(gate) {
                val before = widgetGeneration
                try {
                    openLocked(context, create, action)
                } finally {
                    committed = before != widgetGeneration
                }
            }
        } finally {
            // After all mandatory row publication under the backup gate, before optional
            // preference revisions. A failed observer cannot turn a commit into a failure.
            if (committed) runCatching { onWidgetCommit?.invoke() }
        }
    }

    private fun <T> openLocked(context: Context, create: Boolean, action: (SQLiteDatabase) -> T): T {
        val file = context.getDatabasePath(FILE_NAME)
        if (create) file.parentFile?.mkdirs()
        else check(file.isFile) { "聊天数据库缺失，禁止覆盖原存档" }
        val flags = SQLiteDatabase.OPEN_READWRITE or (if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0)
        return SQLiteDatabase.openDatabase(file.path, null, flags).use { db ->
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
                installReceiptIndex(db)
            }
            action(db)
        }
    }

    private inline fun transaction(db: SQLiteDatabase, action: () -> Unit) {
        db.beginTransaction()
        try { action(); db.setTransactionSuccessful() } finally { db.endTransaction() }
        widgetVersion.incrementAndGet()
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
            installReceiptIndex(db)
            val conversations = db.rawQuery("SELECT id, body FROM conversations", null).use { c ->
                buildList { while (c.moveToNext()) {
                    val row = JSONObject(c.getString(1))
                    check(row.getString("id") == c.getString(0))
                    add(decodeConversation(row))
                } }
            }
            val messages = linkedMapOf<String, MutableList<LuluChatMessage>>()
            val recovering = QqPhotoPublication.needsRecovery(context.filesDir)
            db.rawQuery("SELECT chat_id, position, body FROM messages ORDER BY chat_id, position", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val list = messages.getOrPut(id) { mutableListOf() }
                    check(c.getInt(1) == list.size) { "聊天数据库消息顺序损坏" }
                    val row = JSONObject(c.getString(2))
                    check(row.getString("conversationId") == id && row.getString("id").isNotBlank())
                    val message = decodeMessage(row)
                    list.add(message)
                    if (recovering && QqPhotoPublication.isCandidate(message)) {
                        QqPhotoPublication.confirm(context.filesDir, message, justCommitted = false)
                    }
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
            val ownerPhotos = mutableListOf<LuluChatMessage>()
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
                        if (previous !== message && previous != message) {
                            putMessage(db, id, index, encodeMessage(message))
                            if (id == message.conversationId && QqPhotoPublication.isCandidate(message)) ownerPhotos += message
                        }
                    }
                    if (old.size > list.size) db.delete("messages", "chat_id=? AND position>=?",
                        arrayOf(id, list.size.toString()))
                }
            }
            // The row is durable now. Publish before optional observers, under the same gate as DB backups.
            ownerPhotos.forEach { QqPhotoPublication.confirm(context.filesDir, it, justCommitted = true) }
        }
        // Small notification only; the SQLite transaction above owns durability.
        prefs.edit().putLong(REVISION, System.nanoTime()).apply()
    }

    /** Only bound private conversations. No body, previous message or group
     * membership is copied into the launcher projection except a visible reply. */
    fun widgetRoot(context: Context): JSONObject = widgetRoot(context, null)

    fun widgetRoot(context: Context, boundRoles: Set<String>?,
                   previews: Set<String>? = boundRoles): JSONObject = access(context) { db ->
        val conversations = JSONArray()
        val messages = JSONObject()
        val indexed = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name=?",
            arrayOf(RECEIPT_INDEX)).use { it.moveToFirst() }
        val hint = if (indexed) " INDEXED BY $RECEIPT_INDEX" else ""
        db.rawQuery("SELECT id, body FROM conversations", null).use { c ->
            while (c.moveToNext()) {
                val row = JSONObject(c.getString(1))
                val id = row.getString("id")
                val role = row.optString("characterId")
                if (id != c.getString(0) || !row.isNull("groupChat") || role.isBlank() ||
                    boundRoles != null && role !in boundRoles) continue
                conversations.put(JSONObject().put("id", id).put("characterId", role)
                    .put("updatedAt", row.optString("updatedAt")))
                if (previews != null && role !in previews) continue
                val hidden = hashSetOf<String>()
                db.rawQuery("SELECT body FROM messages$hint WHERE chat_id=? AND $RECEIPTS", arrayOf(id)).use { cursor ->
                    while (cursor.moveToNext()) {
                        val receipt = JSONObject(cursor.getString(0))
                        if (receipt.optString("conversationId") == id && receipt.optString("sender") == "System") {
                            recalledMessageIdFromReceipt(receipt.optString("content"))?.let(hidden::add)
                        }
                    }
                }
                // A receipt can refer to a non-tail message. Do not LIMIT 1 before filtering.
                // At most one candidate can be hidden per distinct ID in a valid chat.
                // Bound the cursor, too: Android otherwise counts the entire result set.
                val limit = " LIMIT " + (hidden.size.toLong() + 1)
                db.rawQuery("SELECT body FROM messages WHERE chat_id=? AND widget_visible=1 AND " +
                    "(author IS NULL OR author=?) ORDER BY created DESC, position DESC$limit", arrayOf(id, role)).use { m ->
                    while (m.moveToNext()) {
                        val message = JSONObject(m.getString(0))
                        if (message.optString("conversationId") != id || message.optString("id") in hidden) continue
                        messages.put(id, JSONArray().put(message))
                        break
                    }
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
