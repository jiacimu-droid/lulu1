package com.jiacimu.lulu.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.SQLException
import com.jiacimu.lulu.core.MemoryEntry
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

/**
 * Disposable local L0 postings and graph adjacency over L1 memory summaries.
 * Raw experiences, summary text and validity never come from this database.
 */
internal class MemoryRecallProjection(context: Context) : SQLiteOpenHelper(
    context, File(context.cacheDir, "memory-recall.db").absolutePath, null, 1,
), Closeable { // Explicit contract for Android API 28, where SQLiteOpenHelper is not AutoCloseable.
    private var archive: List<MemoryEntry>? = null
    private var owner = ""
    private var indexed = emptyMap<String, MemoryEntry>()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE summaries (
                owner TEXT NOT NULL, id TEXT NOT NULL, fingerprint BLOB NOT NULL,
                PRIMARY KEY (owner, id)
            ) WITHOUT ROWID
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE postings (
                owner TEXT NOT NULL, lookup TEXT NOT NULL, memory_id TEXT NOT NULL,
                PRIMARY KEY (owner, lookup, memory_id)
            ) WITHOUT ROWID
        """.trimIndent())
        db.execSQL("CREATE INDEX postings_by_memory ON postings(owner, memory_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE postings")
        db.execSQL("DROP TABLE summaries")
        onCreate(db)
    }

    internal class Reader(private val db: SQLiteDatabase, private val owner: String) {
        fun lexical(terms: Set<String>): Map<String, Set<String>> {
            val rows = mutableMapOf<String, MutableSet<String>>()
            for (batch in terms.chunked(120)) {
                val params = batch.joinToString(",") { "?" }
                val keys = batch.map { "term:$it" }
                db.rawQuery(
                    "SELECT lookup, memory_id FROM postings WHERE owner = ? AND lookup IN ($params)",
                    arrayOf(owner, *keys.toTypedArray()),
                ).use { cursor ->
                    while (cursor.moveToNext()) rows.getOrPut(cursor.getString(0).removePrefix("term:")) {
                        hashSetOf()
                    }.add(cursor.getString(1))
                }
            }
            return rows
        }

        fun related(key: String): Set<String> = lookup("edge:$key")

        private fun lookup(key: String): Set<String> =
            db.rawQuery("SELECT memory_id FROM postings WHERE owner = ? AND lookup = ?", arrayOf(owner, key))
                .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    /**
     * Read the canonical snapshot after taking the projection lock. This prevents
     * delayed callers from repopulating the cache with a previously deleted version.
     * Only use the projection when every caller-supplied entry is the current version.
     */
    @Synchronized
    fun <T> read(
        characterId: String,
        eligible: List<MemoryEntry>,
        currentArchive: () -> List<MemoryEntry>,
        block: (Reader) -> T,
    ): T? {
        if (eligible.isEmpty() || eligible.any { it.characterId != characterId }) return null
        return try {
            val current = currentArchive()
            val db = writableDatabase
            if (archive !== current || owner != characterId) {
                val entries = current.asSequence().filter { it.characterId == characterId && it.canRecallProactively }
                    .associateBy(MemoryEntry::id)
                val previous = indexed.takeIf { owner == characterId && archive != null }
                reconcile(db, characterId, entries, previous)
                archive = current
                owner = characterId
                indexed = entries
            }
            if (eligible.any { indexed[it.id] != it }) null else block(Reader(db, characterId))
        } catch (error: SQLException) {
            archive = null
            android.util.Log.w("MemoryRecallProjection", "Local memory projection unavailable", error)
            null
        }
    }

    @Synchronized
    fun forget(characterId: String, deletedIds: Set<String>? = null) {
        if (owner == characterId) {
            archive = null
            indexed = emptyMap()
        }
        if (!File(checkNotNull(databaseName)).isFile) return
        try {
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (deletedIds == null) {
                    db.delete("postings", "owner = ?", arrayOf(characterId))
                    db.delete("summaries", "owner = ?", arrayOf(characterId))
                } else deletedIds.forEach { delete(db, characterId, it) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (error: SQLException) {
            android.util.Log.w("MemoryRecallProjection", "Local memory projection cleanup failed", error)
        }
    }

    private fun reconcile(
        db: SQLiteDatabase, characterId: String, entries: Map<String, MemoryEntry>,
        previous: Map<String, MemoryEntry>?,
    ) {
        val before = if (previous != null) emptyMap() else
            db.rawQuery("SELECT id, fingerprint FROM summaries WHERE owner = ?", arrayOf(characterId))
                .use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getBlob(1)) } }
        val removed = (previous?.keys ?: before.keys) - entries.keys
        val changed = if (previous == null) entries else entries.filter { (id, memory) -> previous[id] != memory }
        if (removed.isEmpty() && changed.isEmpty()) return
        val digest = MessageDigest.getInstance("SHA-256")
        db.beginTransaction()
        try {
            removed.forEach { delete(db, characterId, it) }
            db.compileStatement("INSERT INTO postings(owner, lookup, memory_id) VALUES (?, ?, ?)").use { insert ->
                for ((id, entry) in changed) {
                    val keys = MemoryAssociationPolicy.keys(entry)
                    val fingerprint = fingerprint(digest, entry, keys)
                    if (before[id]?.contentEquals(fingerprint) == true) continue
                    delete(db, characterId, id)
                    db.insertOrThrow("summaries", null, ContentValues().apply {
                        put("owner", characterId)
                        put("id", id)
                        put("fingerprint", fingerprint)
                    })
                    insert.bindString(1, characterId)
                    insert.bindString(3, id)
                    MemorySearchTermCache.memoryTextAndTerms(entry).second.forEach { term ->
                        insert.bindString(2, "term:$term")
                        insert.executeInsert()
                    }
                    keys.forEach { key ->
                        insert.bindString(2, "edge:$key")
                        insert.executeInsert()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun delete(db: SQLiteDatabase, characterId: String, id: String) {
        db.delete("postings", "owner = ? AND memory_id = ?", arrayOf(characterId, id))
        db.delete("summaries", "owner = ? AND id = ?", arrayOf(characterId, id))
    }

    private fun fingerprint(digest: MessageDigest, memory: MemoryEntry, keys: Set<String>): ByteArray {
        fun field(value: String) {
            digest.update(value.length.toString().toByteArray())
            digest.update(':'.code.toByte())
            digest.update(value.toByteArray(Charsets.UTF_8))
        }
        field(memory.subject)
        field(memory.slot)
        field(memory.sceneKey)
        field(memory.content)
        keys.forEach(::field)
        return digest.digest()
    }
}
