package com.jiacimu.lulu.games

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A living island home is durable; each visit to that home has a distinct locked roster. */
internal data class ArcadeIslandVisit(val id: String, val companions: List<String>) {
    fun json(): String = JSONObject().put("id", id).put("companions", JSONArray(companions)).toString()

    companion object {
        fun read(raw: String?): ArcadeIslandVisit? = runCatching {
            val obj = JSONObject(raw ?: return null)
            val ids = obj.optJSONArray("companions") ?: JSONArray()
            ArcadeIslandVisit(obj.getString("id"),
                (0 until ids.length()).map { ids.getString(it) }.filter(String::isNotBlank).distinct().take(2))
        }.getOrNull()
    }
}

/**
 * This is a visit ledger, not a second copy of the actual island world.
 * A legacy saved world without a visit record is resumed with its SAVED roster
 * once; after explicit interruption it can never silently resurrect that visit.
 */
internal class ArcadeIslandVisitLedger(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(arcadeIslandSave, Context.MODE_PRIVATE)

    @Synchronized
    fun active(): ArcadeIslandVisit? {
        ArcadeIslandVisit.read(prefs.getString("active_visit", null))?.let { return it }
        if (prefs.getBoolean("visit_protocol_initialized", false)) return null
        val existing = prefs.getString("world", null)?.let { raw: String ->
            BlockIslandState.fromJson(raw)
        }
        val legacy = existing?.let {
            ArcadeIslandVisit(UUID.randomUUID().toString(), it.world.friends.map { actor -> actor.id }.distinct().take(2))
        }
        check(prefs.edit()
            .putBoolean("visit_protocol_initialized", true)
            .apply { if (legacy != null) putString("active_visit", legacy.json()) }
            .commit()) { "岛屿旧进度迁移失败，未允许改变队伍" }
        return legacy
    }

    @Synchronized
    fun begin(world: BlockIslandState, companions: List<String>): ArcadeIslandVisit {
        active()?.let { return it }
        val next = ArcadeIslandVisit(UUID.randomUUID().toString(),
            companions.filter(String::isNotBlank).distinct().take(2))
        check(prefs.edit()
            .putString("active_visit", next.json())
            .putString("world", world.toJson())
            .putBoolean("visit_protocol_initialized", true)
            .commit()) { "开局未能保存，原岛屿进度未改变" }
        return next
    }

    @Synchronized
    fun interrupt(): ArcadeIslandVisit? {
        val existing = active() ?: return null
        val history = JSONArray(prefs.getString("interrupted_visits", "[]") ?: "[]")
        history.put(JSONObject(existing.json()))
        check(prefs.edit().putString("interrupted_visits", history.toString())
            .remove("active_visit")
            .putBoolean("visit_protocol_initialized", true)
            .commit()) { "本次探索未成功结束，仍可恢复原队伍" }
        // World, buildings, inventory, and story remain untouched.
        return existing
    }
}
