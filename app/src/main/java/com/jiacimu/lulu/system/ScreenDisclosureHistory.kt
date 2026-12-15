package com.jiacimu.lulu.system

import android.content.Context
import android.content.SharedPreferences
import java.util.WeakHashMap

/** Negative evidence only. These witnesses live no longer than a pending frame.
 * A new grant never repairs a broken link. The existing switches and checks,
 * not this object, decide whether capture and delivery are otherwise allowed. */
internal object ScreenDisclosureHistory {
    private class Link(val owner: SharedPreferences, val key: String) {
        var lost = false
        fun present(): Boolean = !lost && owner.getBoolean(key, initial(key))
    }

    private val live = WeakHashMap<Link, Unit>()
    private val writes = Any()
    private fun initial(key: String) =
        key == LuluScreenAwareness.ON_DEMAND || key == LuluScreenAwareness.AUTONOMOUS

    // Called at the existing pre-execution boundary, not at model selection
    // or after the asynchronous screenshot callback.
    fun observe(context: Context, role: String, requested: Boolean, roleOnly: Boolean): () -> Boolean =
        synchronized(live) {
            fun entry(prefs: SharedPreferences, key: String) =
                if (!prefs.getBoolean(key, initial(key))) null
                else Link(prefs, key).also { live[it] = Unit }
            val screen = LuluScreenAwareness.preferences(context)
            val individual = if (LuluRolePhoneAuthorization.isGranted(context, role))
                entry(LuluRolePhoneAuthorization.policy(context), "$role:screen") else null
            val global = if (roleOnly) null else entry(screen, LuluScreenAwareness.CONSENT)
            val demand = entry(screen, LuluScreenAwareness.ON_DEMAND)
            val auto = if (requested) null else entry(screen, LuluScreenAwareness.AUTONOMOUS)
            val current = {
                synchronized(live) {
                    demand?.present() == true && (requested || auto?.present() == true) &&
                        (individual?.present() == true || global?.present() == true)
                }
            }
            current
        }

    // Links are only issued for true values. Seeing that exact source false is
    // thus enough evidence of an actual revoke, even if disk persistence failed.
    private fun cutIfOff(prefs: SharedPreferences, key: String) = synchronized(live) {
        if (!prefs.getBoolean(key, initial(key))) {
            for (link in live.keys)
                if (link.owner === prefs && link.key == key) link.lost = true
        }
    }

    // Serialize writers, not frame work or network IO. SharedPreferences may
    // notify a listener synchronously before the outer commit returns. Observe
    // the switch while it is false even when a nested listener re-enables it.
    fun commit(prefs: SharedPreferences, key: String, enabled: Boolean,
        edit: SharedPreferences.Editor = prefs.edit()): Boolean = synchronized(writes) {
        if (enabled) cutIfOff(prefs, key)
        try {
            edit.putBoolean(key, enabled).commit()
        } finally {
            if (!enabled) cutIfOff(prefs, key)
        }
    }
}
