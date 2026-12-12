package com.jiacimu.lulu.data
import android.content.Context
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluStrictMode

internal object RoleDeviceGrants {
    const val LOCATION = "location"
    const val STRICT = "strict_mode"
    const val HEALTH = "health_read"
    // Linearize only the final SQLite insert with the per-role switch. Never hold
    // this lock over acquisition, formatting, timeline notifications or model IO.
    private val healthCommit = Any()

    fun publishHealth(context: Context, role: String, write: () -> Boolean): Boolean =
        synchronized(healthCommit) {
            if (!allowed(context, role, HEALTH)) return@synchronized false
            write()
        }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
    @Synchronized fun migrate(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("device_grants_v2_migrated", false)) return
        val home = context.getSharedPreferences("lulu_home_location_awareness_v1", Context.MODE_PRIVATE)
        val guard = context.getSharedPreferences("lulu_usage_lock_v1", Context.MODE_PRIVATE)
        val editor = p.edit()
        val locationRole = home.getString("role", "").orEmpty()
        val strictRole = guard.getString("supervisor_character_id", "").orEmpty()
        if (home.getBoolean("enabled", false) && locationRole.isNotBlank() && !locationRole.startsWith("resident:") &&
            !p.contains("$locationRole:$LOCATION")) editor.putBoolean("$locationRole:$LOCATION", true)
        if (guard.getBoolean("enabled", false) && strictRole.isNotBlank() && !strictRole.startsWith("resident:")) {
            if (!p.contains("$strictRole:$STRICT")) editor.putBoolean("$strictRole:$STRICT", true)
            LuluScreenAwareness.preferences(context).edit().putBoolean(LuluStrictMode.GRANT, true).commit()
        }
        check(editor.putBoolean("device_grants_v2_migrated", true).commit())
    }
    fun locationGlobal(context: Context): Boolean = prefs(context).getBoolean("global_location", true)
    fun locationVersion(context: Context, role: String): String = prefs(context).let {
        it.getLong("global_location_epoch_v1", 0L).toString() + ":" + it.getLong("$role:${LOCATION}_epoch_v1", 0L)
    }
    fun setLocationGlobal(context: Context, enabled: Boolean) {
        check(LocationReadPermit.change(prefs(context), "global_location", enabled, default = true))
        if (!enabled) HomeLocationAwareness.setEnabled(context, false)
    }
    fun allowed(context: Context, role: String, capability: String): Boolean {
        if (role.isBlank() || role.startsWith("resident:")) return false
        // Device import is independent of disclosure. This switch has always
        // defaulted to false and has no legacy global grant to migrate.
        if (capability == HEALTH)
            return runCatching { prefs(context).getBoolean("$role:$HEALTH", false) }.getOrDefault(false)
        migrate(context)
        return prefs(context).getBoolean("$role:$capability", false)
    }
    fun set(context: Context, role: String, capability: String, allowed: Boolean): Boolean {
        if (role.isBlank() || role.startsWith("resident:")) return false
        if (capability == HEALTH) return synchronized(healthCommit) {
            prefs(context).edit().putBoolean("$role:$HEALTH", allowed).commit()
        }
        migrate(context)
        val active = if (capability == STRICT && !allowed) LuluStrictMode.active(context)?.takeIf { it.optString("characterId") == role } else null
        val saved = if (capability == LOCATION)
            LocationReadPermit.change(prefs(context), "$role:$capability", allowed, default = false)
        else prefs(context).edit().putBoolean("$role:$capability", allowed).commit()
        if (saved && !allowed) {
            if (capability == LOCATION) HomeLocationAwareness.clearRoleState(context, role)
            if (active != null) LuluStrictMode.stop(context, active.optString("id"), "角色授权已撤销")
        }
        return saved
    }
}
