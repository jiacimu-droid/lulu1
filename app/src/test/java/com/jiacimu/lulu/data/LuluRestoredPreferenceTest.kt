package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/** Synthetic Android first reads only. Neither target preference is loaded before restore. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class LuluRestoredPreferenceTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val chat = "lulu_chat_store"
    private val profile = "lulu_user_profile"
    private val database = ChatRowStorage.FILE_NAME

    private fun xml(context: Context, name: String): File =
        File(context.applicationInfo.dataDir, "shared_prefs/$name.xml")

    private fun separate(root: File, prefix: String) = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo =
            ApplicationInfo(app.applicationInfo).apply { dataDir = root.path }
        override fun getDatabasePath(name: String) = File(root, "databases/$name")
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            app.getSharedPreferences(prefix + name, mode)
    }

    private fun seed(context: Context, id: String, count: Int) {
        val at = "2026-01-01T00:00:00Z"
        val row = JSONObject().put("id", id).put("characterId", "role-$id")
            .put("title", id).put("updatedAt", at)
        val history = JSONArray().apply {
            repeat(count) { n -> put(JSONObject().put("id", "$id-$n").put("conversationId", id)
                .put("sender", "User").put("content", "original $n").put("status", "Sent")
                .put("createdAt", at)) }
        }
        val data = JSONObject().put("conversations", JSONArray().put(row))
            .put("messages", JSONObject().put(id, history))
        check(context.getSharedPreferences(chat, 0).edit().putString("state_v1", data.toString()).commit())
        check(context.getSharedPreferences(profile, 0).edit().putString("display_name", id).commit())
    }

    private fun archive(): ByteArray {
        val root = File(app.cacheDir, "source")
        val source = separate(root, "source_")
        seed(source, "zip", 3)
        InMemoryLuluChatStore(true).initialize(source)
        assertTrue(ChatRowStorage.enabled(source))
        for (name in listOf(chat, profile)) xml(app, "source_$name").copyTo(xml(source, name))
        File(root, "z-last").writeText("last")
        return ByteArrayOutputStream().also { LuluDataBackup.exportZip(root, it) }.toByteArray()
    }

    private fun rows(file: File, table: String) = SQLiteDatabase.openDatabase(
        file.path, null, SQLiteDatabase.OPEN_READWRITE
    ).use { db -> db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
        check(it.moveToFirst())
        it.getInt(0)
    } }

    private fun inspect(context: Context, bytes: ByteArray): List<Any?> {
        val control = context !== app
        seed(separate(File(app.cacheDir, "seed"), "before_"), "before", 1)
        for (name in listOf(chat, profile)) {
            val old = xml(app, "before_$name")
            old.copyTo(xml(context, name), overwrite = true)
            if (!control) old.copyTo(File(xml(context, name).path + ".bak"))
        }
        val untouched = File(xml(context, "unrelated").path + ".bak")
        untouched.writeText("keep")
        assertEquals(LuluDataBackup.validateZip(bytes.inputStream()),
            LuluDataBackup.stageForRestore(context, bytes.inputStream()))
        val zip = File(LuluDataBackup.stagingDir(context), LuluDataBackup.STAGING_ZIP_NAME)
        assertArrayEquals(bytes, zip.readBytes())
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(context) is LuluDataBackup.RestoreOutcome.Applied)
        assertTrue(LuluDataBackup.readRestoreResult(context)!!.startsWith("成功"))
        assertEquals("keep", untouched.readText())
        assertEquals(3, rows(context.getDatabasePath(database), "messages"))
        // The control has its own DB and preference namespace in this one Application.
        if (control) for (name in listOf(chat, profile)) xml(context, name).copyTo(xml(app, "clean_$name"))
        val prepared = LegacyConversationMigration.migrateSavedState(context)
        InMemoryLuluChatStore(true).initialize(context, prepared)
        val reopened = InMemoryLuluChatStore(true).also { it.initialize(context) }
        return listOf(reopened.messages("zip").value.size, reopened.messages("before").value.size,
            rows(context.getDatabasePath(database), "messages"),
            context.getSharedPreferences(profile, 0).getString("display_name", null))
    }

    @Test fun theSameZipSurvivesFirstReadAndRealMigrationWithOrWithoutLocalBackups() {
        val bytes = archive()
        val original = bytes.clone()
        val clean = inspect(separate(File(app.cacheDir, "control"), "clean_"), bytes)
        assertEquals(listOf(3, 0, 3, "zip"), clean)
        assertEquals(clean, inspect(app, bytes))
        assertArrayEquals(original, bytes)
    }

    /** A cold copy taken while WAL is open models a killed process, not a live handle at restore. */
    private fun oldWal(): Map<String, ByteArray> {
        val root = File(app.cacheDir, "old.db")
        val snapshot = SQLiteDatabase.openOrCreateDatabase(root, null).use { db ->
            assertTrue(db.enableWriteAheadLogging())
            db.execSQL("CREATE TABLE old_rows(id INTEGER PRIMARY KEY)")
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { check(it.moveToFirst()) }
            db.execSQL("INSERT INTO old_rows(id) VALUES(1)")
            listOf("", "-wal", "-shm").associateWith { File(root.path + it).readBytes() }
        }
        val probe = File(app.cacheDir, "probe.db")
        probe.writeBytes(snapshot.getValue(""))
        assertEquals(0, rows(probe, "old_rows"))
        snapshot.forEach { (suffix, bytes) -> File(probe.path + suffix).writeBytes(bytes) }
        assertEquals(1, rows(probe, "old_rows"))
        return snapshot
    }

    @Test fun oldUncheckpointedChatGenerationCannotOverlayTheRestoredDatabase() {
        val bytes = archive()
        val file = app.getDatabasePath(database)
        file.parentFile!!.mkdirs()
        oldWal().forEach { (suffix, data) -> File(file.path + suffix).writeBytes(data) }
        LuluDataBackup.stageForRestore(app, bytes.inputStream())
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Applied)
        for (suffix in listOf("-wal", "-shm", "-journal")) assertFalse(File(file.path + suffix).exists())
        assertEquals(3, rows(file, "messages"))
        val chat = InMemoryLuluChatStore(true)
        chat.initialize(app, LegacyConversationMigration.migrateSavedState(app))
        assertEquals(3, chat.messages("zip").value.size)
    }

    @Test fun aKilledSwapRestoresThePreviousWalBeforeRetryingTheSameZip() {
        val bytes = archive()
        val original = bytes.clone()
        LuluDataBackup.stageForRestore(app, bytes.inputStream())
        val dir = File(LuluDataBackup.stagingDir(app), "sidecars-v1")
        val root = LuluDataBackup.dataDir(app)
        val snapshot = oldWal()
        val prior = snapshot.mapKeys { (suffix, _) -> "databases/$database$suffix" } +
            mapOf("shared_prefs/$chat.xml.bak" to "previous preference".toByteArray())
        val newOnly = "shared_prefs/$chat.xml"
        // Process death after parking the live files and promoting only part of the ZIP.
        for ((name, data) in prior) File(dir, "old/$name").apply { parentFile!!.mkdirs(); writeBytes(data) }
        java.io.DataOutputStream(File(dir, "installing").outputStream()).use { out ->
            out.writeInt(prior.size + 1)
            for (name in prior.keys) { out.writeUTF(name); out.writeBoolean(true) }
            out.writeUTF(newOnly); out.writeBoolean(false)
        }
        for (name in listOf(newOnly, "databases/$database")) File(root, name).apply {
            parentFile!!.mkdirs(); writeText("partial generation")
        }
        // Block the final, unrelated archive entry on the first restart only.
        val blocker = File(root, "z-last").apply { mkdirs() }
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Failed)
        assertTrue(LuluDataBackup.readRestoreResult(app)!!.startsWith("失败"))
        for ((name, data) in prior) assertArrayEquals(data, File(root, name).readBytes())
        assertFalse(File(root, newOnly).exists())
        val checkDb = File(app.cacheDir, "rolled-back.db")
        for (suffix in snapshot.keys) File(root, "databases/$database$suffix").copyTo(File(checkDb.path + suffix))
        assertEquals(1, rows(checkDb, "old_rows"))
        assertTrue(blocker.renameTo(File(root, "not-in-archive")))
        LuluDataBackup.stageForRestore(app, bytes.inputStream())
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Applied)
        assertFalse(LuluDataBackup.hasPendingRestore(app))
        assertTrue(File(root, "not-in-archive").isDirectory)
        val recovered = InMemoryLuluChatStore(true)
        recovered.initialize(app, LegacyConversationMigration.migrateSavedState(app))
        assertEquals(3, recovered.messages("zip").value.size)
        assertArrayEquals(original, bytes)
    }

    @Test fun interruptedSwapIsRolledBackEvenWhenTheStagedZipWentMissing() {
        val staging = LuluDataBackup.stagingDir(app)
        val scratch = File(staging, "sidecars-v1")
        val name = "shared_prefs/$profile.xml"
        val old = File(scratch, "old/$name").apply { parentFile!!.mkdirs(); writeText("old profile") }
        val partial = xml(app, profile).apply { parentFile!!.mkdirs(); writeText("partial") }
        java.io.DataOutputStream(File(scratch, "installing").outputStream()).use { out ->
            out.writeInt(1)
            out.writeUTF(name)
            out.writeBoolean(true)
        }
        assertTrue(File(staging, LuluDataBackup.PENDING_FLAG_NAME).createNewFile())
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Failed)
        assertEquals("old profile", partial.readText())
        assertFalse(old.exists())
    }
}
