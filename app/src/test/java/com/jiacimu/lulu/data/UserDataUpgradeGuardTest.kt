package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.jiacimu.lulu.ai.ModelConnectionStore
import com.jiacimu.lulu.ai.ModelUsage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class UserDataUpgradeGuardTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val library = "lulu_model_connection"
    private val key = "model_library_v2"
    private val prefs get() = app.getSharedPreferences(library, Context.MODE_PRIVATE)
    private val directory get() = File(app.filesDir, "user_data_backups")
    private val latest get() = File(directory, "model_library_latest.json")
    private val previous = """{"configurations":[{"id":"site","name":"旧站","baseUrl":"https://old.example.invalid","apiKey":"fixture"}],"archives":[{"id":"saved","configurationId":"site","model":"fixture-model"}],"activeArchiveId":"saved"}"""
    private val empty = """{"configurations":[],"archives":[],"activeArchiveId":null}"""

    private fun saveSnapshot() {
        assertTrue(prefs.edit().putString(key, previous).commit())
        UserDataUpgradeGuard.refreshBackup(app)
        assertEquals(previous, latest.readText())
    }

    private fun addMusic() = app.getSharedPreferences("lulu_music_sensory_v1", 0).also {
        assertTrue(it.edit().putString("base_url", "https://music.example.invalid")
            .putString("api_key", "music-fixture").putString("model", "audio-only").commit())
    }

    private fun assertEmpty(context: Context) {
        val reopened = ModelConnectionStore.create(context)
        assertTrue(reopened.library.value.configurations.isEmpty())
        assertTrue(reopened.library.value.archives.isEmpty())
        assertNull(reopened.library.value.activeArchiveId)
        for (usage in ModelUsage.values()) assertNull(reopened.selectedArchiveId(usage))
    }

    /** SDK 28 test only: reopen the XML rather than testing Android's in-memory singleton twice. */
    private fun coldContext(): Context {
        assertTrue(prefs.edit().putBoolean("fixture-flush", true).commit())
        val xml = File(app.applicationInfo.dataDir, "shared_prefs/$library.xml")
        assertTrue(xml.isFile)
        val disk = Class.forName("android.app.SharedPreferencesImpl")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(xml, 0) as SharedPreferences
        assertNotSame(prefs, disk)
        return object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == library) disk else super.getSharedPreferences(name, mode)
        }
    }

    @Test fun actualLastDeletionSurvivesBackgroundGuardAndFreshDiskRead() {
        val store = ModelConnectionStore.create(app)
        val site = store.saveConfiguration(null, "候选", "https://one.example.invalid", "fixture")
        val archive = store.addArchive(site.id, "fixture-model")
        store.selectArchive(archive.id, ModelUsage.Chat)
        UserDataUpgradeGuard.refreshBackup(app)
        assertTrue(latest.readText().contains(archive.id))
        store.deleteConfiguration(site.id)
        val cleared = checkNotNull(prefs.getString(key, null))
        assertEquals(0, JSONObject(cleared).getJSONArray("configurations").length())
        runBlocking { withContext(Dispatchers.IO) { UserDataUpgradeGuard.protectBeforeStoresInitialize(app) } }
        assertEquals(cleared, prefs.getString(key, null))
        val cold = coldContext()
        UserDataUpgradeGuard.protectBeforeStoresInitialize(cold)
        assertEmpty(cold)
        assertEquals(cleared, latest.readText())
    }

    @Test fun emptyIsANewSnapshotEvenWhenLegacyKeysRemain() {
        saveSnapshot()
        val music = addMusic()
        val originalMusic = music.all
        assertTrue(prefs.edit().putString("base_url", "https://legacy.example.invalid")
            .putString("api_key", "legacy-fixture").putString(key, empty).commit())
        UserDataUpgradeGuard.refreshBackup(app)
        assertEquals(empty, latest.readText())
        assertTrue(prefs.edit().remove(key).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEquals(empty, prefs.getString(key, null))
        assertEmpty(app)
        assertEquals(originalMusic, music.all)
        assertEquals("legacy-fixture", prefs.getString("api_key", null))
    }

    @Test fun missingOrDamagedLibraryStillRestoresValidDedicatedSnapshot() {
        saveSnapshot()
        for (raw in listOf(null, "{", "{}", """{"configurations":[]}""",
            """{"configurations":[],"archives":[{}]}""",
            """{"configurations":[],"archives":[],"chatArchiveId":"dangling"}""")) {
            assertTrue(prefs.edit().putString(key, raw).commit())
            UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
            assertEquals(previous, prefs.getString(key, null))
            assertEquals("saved", ModelConnectionStore.create(app).library.value.activeArchiveId)
        }
        assertTrue(prefs.edit().putInt(key, 42).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEquals(previous, prefs.getString(key, null))
    }

    @Test fun genuineHistoricalKeysMigrateWithinTheModelDomainOnce() {
        assertTrue(prefs.edit().putString("base_url", "https://legacy.example.invalid/")
            .putString("api_key", "fixture").putString("model", "legacy-model").commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        val first = ModelConnectionStore.create(app).library.value
        assertEquals("https://legacy.example.invalid", first.configurations.single().baseUrl)
        assertEquals("legacy-model", first.archives.single().model)
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEquals(first, ModelConnectionStore.create(app).library.value)
    }

    @Test fun modelSpecificAliasesMayMigrateSitesWithoutAnArchive() {
        assertTrue(prefs.edit().putString("apiBaseUrl", "https://alias.example.invalid/")
            .putString("access_token", "fixture").putString("site_name", "别名").commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        val state = ModelConnectionStore.create(app).library.value
        assertEquals("别名", state.configurations.single().name)
        assertTrue(state.archives.isEmpty())
        assertNull(state.activeArchiveId)
    }

    @Test fun musicOnlyConfigurationIsNotAChatModelOrAuthorization() {
        val music = addMusic()
        val original = music.all
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertFalse(prefs.contains(key))
        assertEmpty(app)
        assertEquals(original, music.all)
        assertFalse(latest.exists())
    }

    @Test fun unknownPreferencesAndUnrelatedBackupFilesNeverBecomeSites() {
        val unknown = app.getSharedPreferences("other-tool", 0)
        assertTrue(unknown.edit().putString("payload", previous).putString(key, previous).commit())
        directory.mkdirs()
        val unrelated = File(directory, "unrelated.json").apply { writeText(previous) }
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertFalse(prefs.contains(key))
        assertEquals(previous, unrelated.readText())
        assertEquals(previous, unknown.getString(key, null))
        assertEmpty(app)
    }

    @Test fun oldBackupWillNotReplaceNewSitesOrUnknownFieldsAndBrokenLatestFallsBack() {
        saveSnapshot()
        val newer = previous.replace("旧站", "新站").dropLast(1) + ""","extension":"preserve"}"""
        assertTrue(prefs.edit().putString(key, newer).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEquals(newer, prefs.getString(key, null))
        assertEquals(newer, latest.readText())
        latest.writeText("{")
        assertTrue(prefs.edit().remove(key).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEquals(newer, prefs.getString(key, null))
    }

    @Test fun unreadableWithoutRecoveryKeepsRawEvidenceWhereasAnExplicitEmptyIsBackedUp() {
        assertTrue(prefs.edit().putInt(key, 42).putString("unknown", "unchanged").commit())
        val before = prefs.all
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        UserDataUpgradeGuard.refreshBackup(app)
        assertEmpty(app)
        assertEquals(before, prefs.all)
        assertFalse(latest.exists())
        assertTrue(prefs.edit().putString(key, empty).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        assertEmpty(app)
        assertEquals(empty, latest.readText())
        assertEquals("unchanged", prefs.getString("unknown", null))
    }

    @Test fun wrongLegacyTypesAreNotConvertedToUsableCredentials() {
        for (field in listOf("base_url", "api_key", "model")) {
            val editor = prefs.edit().putInt(field, 42)
            if (field == "base_url") editor.putString("api_key", "fixture")
            if (field == "api_key") editor.putString("base_url", "https://fixture.example.invalid")
            assertTrue(editor.commit())
            val before = prefs.all
            UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
            assertEmpty(app)
            assertEquals(before, prefs.all)
            assertFalse(latest.exists())
            assertTrue(prefs.edit().remove(field).remove("base_url").remove("api_key").commit())
        }
    }

    @Test fun genuineModelKeysTakePrecedenceOverForeignModelShapedData() {
        val other = app.getSharedPreferences("other-tool", 0)
        assertTrue(other.edit().putString(key, previous).commit())
        assertTrue(prefs.edit().putString("base_url", "https://legacy.example.invalid")
            .putString("api_key", "fixture").commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(app)
        val retained = ModelConnectionStore.create(app).library.value
        assertEquals("https://legacy.example.invalid", retained.configurations.single().baseUrl)
        assertTrue(retained.archives.isEmpty())
        assertEquals(previous, other.getString(key, null))
    }

    @Test fun coldStartRespectsAnUnbackedDeletionAndKeepsItsNewestRollingSnapshot() {
        saveSnapshot()
        ModelConnectionStore.create(app).deleteConfiguration("site")
        val deleted = checkNotNull(prefs.getString(key, null))
        assertEquals(previous, latest.readText())
        val cold = coldContext()
        UserDataUpgradeGuard.protectBeforeStoresInitialize(cold)
        assertEmpty(cold)
        assertEquals(deleted, latest.readText())
        latest.writeText("{")
        val disk = cold.getSharedPreferences(library, 0)
        assertTrue(disk.edit().remove(key).commit())
        UserDataUpgradeGuard.protectBeforeStoresInitialize(cold)
        assertEquals(deleted, disk.getString(key, null))
        assertEmpty(cold)
    }
}
