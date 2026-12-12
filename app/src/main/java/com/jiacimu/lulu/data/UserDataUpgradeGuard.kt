package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Protects user-owned API/model configuration when Lulu's storage format changes.
 *
 * Rules:
 * - Respect an explicitly empty current library, including after the last site was deleted.
 * - Restore the latest valid internal snapshot only when the current value is missing/corrupt.
 * - Import legacy single-site keys only from the model store, never a feature's private credentials.
 * - Refresh a small rolling set of snapshots after a valid library is available.
 */
object UserDataUpgradeGuard {
    private const val TARGET_PREFS = "lulu_model_connection"
    private const val TARGET_KEY = "model_library_v2"
    private const val BACKUP_DIR = "user_data_backups"
    private const val LATEST_BACKUP = "model_library_latest.json"
    private const val MAX_ROLLING_BACKUPS = 5

    private val archiveSlots = listOf("activeArchiveId", "chatArchiveId", "voiceCallArchiveId",
        "gameArchiveId", "sleepArchiveId")
    private val rollingName = Regex("""model_library_\d+\.json""")

    @Synchronized
    fun protectBeforeStoresInitialize(context: Context) {
        val appContext = context.applicationContext
        val target = appContext.getSharedPreferences(TARGET_PREFS, Context.MODE_PRIVATE)
        val snapshot = target.all
        val current = snapshot[TARGET_KEY]

        if (current is String && isValidLibrary(current)) {
            writeBackup(appContext, current)
            return
        }

        val restored = readLatestValidBackup(appContext)
            ?: buildLibraryFromLegacyKeys(snapshot) ?: return

        // Background initialization can run after settings have already opened.
        // Do not overwrite a newly changed selection while reading the backups.
        if (isValidLibrary(restored) && target.all[TARGET_KEY] == current &&
            target.edit().putString(TARGET_KEY, restored).commit()) {
            writeBackup(appContext, restored)
        }
    }

    @Synchronized
    fun refreshBackup(context: Context) {
        val value = context.applicationContext
            .getSharedPreferences(TARGET_PREFS, Context.MODE_PRIVATE)
            .all[TARGET_KEY] as? String ?: return
        writeBackup(context.applicationContext, value)
    }

    private fun isValidLibrary(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return runCatching {
            val root = JSONObject(raw)
            val configurations = root.optJSONArray("configurations") ?: return@runCatching false
            if (configurations.length() == 0) {
                // ModelConnectionStore emits both arrays on delete. Old versions
                // can omit nullable selection slots, not retain a dangling choice.
                root.optJSONArray("archives")?.length() == 0 && archiveSlots.all { slot ->
                    root.isNull(slot) || (root.opt(slot) as? String)?.isBlank() == true
                }
            } else (0 until configurations.length()).any { index ->
                val item = configurations.optJSONObject(index) ?: return@any false
                (item.opt("baseUrl") as? String)?.trim()?.trimEnd('/')?.isNotBlank() == true &&
                    (item.opt("apiKey") as? String)?.isNotBlank() == true
            }
        }.getOrDefault(false)
    }

    private fun backupDirectory(context: Context): File =
        File(context.filesDir, BACKUP_DIR).apply { mkdirs() }

    private fun rollingBackups(directory: File): List<File> = directory.listFiles().orEmpty()
        .filter { it.isFile && rollingName.matches(it.name) }
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })

    private fun writeBackup(context: Context, raw: String) {
        if (!isValidLibrary(raw)) return
        val directory = backupDirectory(context)
        runCatching {
            File(directory, LATEST_BACKUP).writeText(raw)
            val rolling = File(directory, "model_library_${System.currentTimeMillis()}.json")
            rolling.writeText(raw)
            rollingBackups(directory).drop(MAX_ROLLING_BACKUPS)
                .forEach { file -> file.delete() }
        }
    }

    private fun readLatestValidBackup(context: Context): String? {
        val directory = backupDirectory(context)
        val candidates = listOf(File(directory, LATEST_BACKUP)) + rollingBackups(directory)
        return candidates.firstNotNullOfOrNull { file ->
            runCatching { file.takeIf { candidate -> candidate.isFile }?.readText() }
                .getOrNull()
                ?.takeIf(::isValidLibrary)
        }
    }

    private fun buildLibraryFromLegacyKeys(all: Map<String, *>): String? {
        val urlKeys = setOf("base_url", "baseUrl", "api_url", "apiUrl", "api_base", "apiBaseUrl", "endpoint")
        val keyKeys = setOf("api_key", "apiKey", "key", "token", "access_token")
        val nameKeys = setOf("config_name", "configuration_name", "site_name", "name")
        val modelKeys = setOf("model", "model_name", "selected_model", "active_model")

        fun firstString(keys: Set<String>): String = keys.asSequence()
            .mapNotNull { all[it] as? String }
            .map(String::trim)
            .firstOrNull(String::isNotBlank)
            .orEmpty()

        val baseUrl = firstString(urlKeys).trimEnd('/')
        val apiKey = firstString(keyKeys)
        if (baseUrl.isBlank() || apiKey.isBlank()) return null

        val configurationId = UUID.randomUUID().toString()
        val model = firstString(modelKeys)
        val configuration = JSONObject()
            .put("id", configurationId)
            .put("name", firstString(nameKeys).ifBlank { "迁移的站点配置" })
            .put("baseUrl", baseUrl)
            .put("apiKey", apiKey)
        val archives = JSONArray()
        var activeArchiveId: String? = null
        if (model.isNotBlank()) {
            activeArchiveId = UUID.randomUUID().toString()
            archives.put(
                JSONObject()
                    .put("id", activeArchiveId)
                    .put("configurationId", configurationId)
                    .put("model", model),
            )
        }
        return JSONObject()
            .put("configurations", JSONArray().put(configuration))
            .put("archives", archives)
            .put("activeArchiveId", activeArchiveId ?: JSONObject.NULL)
            .toString()
    }
}
