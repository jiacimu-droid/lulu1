package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import com.jiacimu.lulu.system.LuluAmapLocation
import com.jiacimu.lulu.system.LuluLocationProvider
import org.json.JSONObject

/** A read belongs to the original role, switch generations and provider. No credentials or fixes in the stamp. */
internal class LocationReadPermit private constructor(
    private val context: Context,
    private val role: String,
    private val tool: String,
    val version: String,
) {
    fun current(forRole: String = role, forTool: String = tool): Boolean {
        if (forRole != role || forTool != tool) return false
        val characters = MigratedDomainStores.characters
        if (role !in characters.settings.value || characters.isDeleted(role)) return false
        val cap = CapabilityRegistry.find(tool) ?: return false
        return CapabilityRegistry.allows(context, role, cap, userRequested = false) &&
            LuluLocationProvider.systemEnabled(context) && version == stamp(context, role)
    }

    fun accepts(previous: JSONObject, requestId: String): Boolean =
        previous.optString("characterId") == role && previous.optString("tool") == tool &&
            previous.optString("requestId") == requestId && previous.optString(VERSION) == version && current()

    fun revoked(receiptId: String = ""): JSONObject =
        JSONObject().put("success", false).put("status", "denied").put("errorCode", "location_grant_changed")
            .put("error", REASON).apply { if (receiptId.isNotBlank()) put("evidenceId", receiptId) }

    fun deliver(body: String, receiptId: String = "") =
        if (current()) body else revoked(receiptId).toString()

    /** Linearize the final receipt against policy changes, never hold this gate across a fix or network call. */
    fun publish(candidate: JSONObject, receiptId: String, store: (JSONObject) -> Unit): JSONObject =
        synchronized(gate) { (if (current()) candidate else revoked(receiptId)).also(store) }

    companion object {
        const val VERSION = "locationConsentVersion"
        const val REASON = "定位授权、角色或来源已变化，未交付位置。如仍需要，请重新发起查询"
        private val gate = Any()

        fun capture(context: Context, role: String, tool: String): LocationReadPermit? {
            if (tool != "get_location" && tool != "search_nearby" && tool != "walking_route") return null
            val app = context.applicationContext
            RoleDeviceGrants.migrate(app)
            return synchronized(gate) { LocationReadPermit(app, role, tool, stamp(app, role)) }
        }

        private fun stamp(context: Context, role: String): String =
            RoleDeviceGrants.locationVersion(context, role) + ":" + LuluAmapLocation.sourceVersion(context)

        fun change(prefs: SharedPreferences, key: String, enabled: Boolean, default: Boolean): Boolean =
            synchronized(gate) {
                val changed = prefs.getBoolean(key, default) != enabled
                val edit = prefs.edit().putBoolean(key, enabled)
                if (changed)
                    edit.putLong("${key}_epoch_v1", prefs.getLong("${key}_epoch_v1", 0L) + 1L)
                edit.commit()
            }

        fun changeSource(prefs: SharedPreferences, editor: SharedPreferences.Editor): Boolean =
            synchronized(gate) { editor.putLong("location_source_epoch_v1", prefs.getLong("location_source_epoch_v1", 0L) + 1L).commit() }
    }
}
