package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.time.Instant

/** Successful model-input use, not candidate hits or claims that a character remembered. */
internal data class MemoryRecallUsage(
    val successfulInjections: Int = 0,
    val lastInjectedAt: Instant? = null,
)

/**
 * Per-character, source-safe usage metadata. The original memories and timeline
 * remain authoritative; usage can only bias future priority, never erase facts.
 */
internal object MemoryRecallUsageStore {
    private const val PREFS = "lulu_memory_recall_usage_v1"
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun initialize(context: Context) {
        // A restored Android application or an isolated Robolectric test may
        // have a different backing preferences directory. Always rebind to the
        // current application context instead of retaining a stale handle.
        // In the normal app process this points at the same persistent file.
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    @Synchronized
    fun observedSince(characterId: String): Instant? =
        prefs?.getString("observed:$characterId", null)?.let { runCatching { Instant.parse(it) }.getOrNull() }

    /** Absence of legacy counters is not evidence of non-use. Start a fresh observation window. */
    @Synchronized
    fun observationStartedAt(characterId: String, now: Instant): Instant? {
        val storage = prefs ?: return null
        if (characterId.isBlank()) return null
        val key = "observed:$characterId"
        val existing = storage.getString(key, null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (existing != null && !existing.isAfter(now)) return existing
        return if (storage.edit().putString(key, now.toString()).commit()) now else null
    }

    /** Read once for ranking/UI; never parse the full JSON per candidate memory. */
    @Synchronized
    fun snapshot(characterId: String): Map<String, MemoryRecallUsage> =
        maintenanceSnapshot(characterId).orEmpty()

    /** Fail closed for destructive housekeeping if a usage record is unreadable. */
    @Synchronized
    fun maintenanceSnapshot(characterId: String): Map<String, MemoryRecallUsage>? {
        val storage = prefs ?: return null
        if (characterId.isBlank()) return null
        return runCatching {
            val records = JSONObject(storage.getString("usage:$characterId", "{}") ?: "{}")
            buildMap {
                val keys = records.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val item = records.getJSONObject(id)
                    val count = item.getInt("injections")
                    require(count >= 0)
                    val lastAt = item.optString("lastAt").takeIf(String::isNotBlank)?.let(Instant::parse)
                    require(count == 0 || lastAt != null)
                    put(id, MemoryRecallUsage(count, lastAt))
                }
            }
        }.getOrNull()
    }

    @Synchronized
    fun stats(characterId: String, memoryId: String): MemoryRecallUsage {
        if (characterId.isBlank() || memoryId.isBlank()) return MemoryRecallUsage()
        val records = runCatching { JSONObject(prefs?.getString("usage:$characterId", "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        val record = records.optJSONObject(memoryId) ?: return MemoryRecallUsage()
        return MemoryRecallUsage(
            successfulInjections = record.optInt("injections", 0).coerceAtLeast(0),
            lastInjectedAt = record.optString("lastAt").takeIf(String::isNotBlank)
                ?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }

    /**
     * Call only after a real provider reply and final transport projection.
     * A candidate, truncated summary, failed API call or all-time core fact is NOT counted.
     */
    @Synchronized
    fun recordSuccessfulInjection(
        characterId: String, injectedIds: Collection<String>, at: Instant = Instant.now(),
    ) {
        val storage = prefs ?: return
        if (characterId.isBlank()) return
        val ids = injectedIds.asSequence().filter { it.startsWith("memory:") }
            .map { it.removePrefix("memory:") }.filter(String::isNotBlank).distinct().toList()
        if (ids.isEmpty()) return
        val key = "usage:$characterId"
        val records = runCatching { JSONObject(storage.getString(key, "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        ids.forEach { memoryId ->
            val prior = records.optJSONObject(memoryId)
            val count = prior?.optInt("injections", 0)?.coerceAtLeast(0) ?: 0
            records.put(memoryId, JSONObject()
                .put("injections", if (count == Int.MAX_VALUE) count else count + 1)
                .put("lastAt", at.toString()))
        }
        check(storage.edit().putString(key, records.toString()).commit()) {
            "记忆召回统计写入失败"
        }
    }

    /** A reset/new life must not inherit private recall history from the old one. */
    @Synchronized
    fun clearCharacter(characterId: String) {
        if (characterId.isNotBlank()) prefs?.edit()?.remove("usage:$characterId")?.remove("observed:$characterId")?.commit()
    }

    /** Remove private usage metadata with a user-deleted memory. */
    @Synchronized
    fun removeMemory(characterId: String, memoryId: String) {
        val storage = prefs ?: return
        val key = "usage:$characterId"
        val records = runCatching { JSONObject(storage.getString(key, "{}") ?: "{}") }.getOrNull() ?: return
        if (!records.has(memoryId)) return
        records.remove(memoryId)
        storage.edit().putString(key, records.toString()).commit()
    }
}
