package com.jiacimu.lulu.data

import android.content.Context
import android.media.session.PlaybackState
import com.jiacimu.lulu.LuluVoiceCallSession
import java.util.UUID

/** Authority for deferred phone effects, not an opt-in for a device-wide player.
 * Only the opaque epoch is serialized alongside the existing waiting record. */
internal data class PhoneMediaGrant(val role: String, val epoch: String) {
    fun valid(context: Context): Boolean = epoch.isNotBlank() && current(context, role, mint = false) == this

    companion object {
        private fun policy(context: Context) =
            context.applicationContext.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)

        private fun eligible(context: Context, role: String): Boolean {
            if (role.isBlank() || role.startsWith("resident:")) return false
            // A cold worker must consult durable retirement before any external
            // effects; the call screen and the chat store may not exist yet.
            val roles = MigratedDomainStores.characters
            roles.initialize(context.applicationContext)
            return !roles.isDeleted(role)
        }

        @Synchronized fun set(context: Context, role: String, enabled: Boolean): Boolean {
            if (role.isBlank() || (enabled && !eligible(context, role))) return false
            val prefs = policy(context)
            val key = "$role:media"
            val version = "$role:media_epoch_v1"
            if (prefs.getBoolean(key, false) == enabled && !prefs.getString(version, null).isNullOrBlank())
                return true
            val next = UUID.randomUUID().toString()
            // A grant and its version move together. No grant lock is held over
            // WorkManager, player discovery, playback or model operations.
            val saved = prefs.edit().putBoolean(key, enabled).putString(version, next).commit()
            if (!saved) {
                // A failed commit may already be reflected in the in-memory map.
                // Never leave a failed grant active in this process.
                prefs.edit().putBoolean(key, false).putString(version, next).apply()
            }
            return saved
        }

        /** An old, still-enabled switch can authorize a NEW plan. It must not
         * retroactively authorize an old row that carries no version. */
        @Synchronized fun current(context: Context, role: String, mint: Boolean = true): PhoneMediaGrant? =
            runCatching {
                if (!eligible(context, role) || !CapabilityRegistry.allows(context, role,
                        requireNotNull(CapabilityRegistry.find("control_music")), false)) return null
                val prefs = policy(context)
                val key = "$role:media_epoch_v1"
                val stamp = prefs.getString(key, null)?.takeIf(String::isNotBlank)
                    ?: if (mint) UUID.randomUUID().toString().also {
                        if (!prefs.edit().putString(key, it).commit()) return null
                    } else return null
                PhoneMediaGrant(role, stamp)
            }.getOrNull()
    }
}

/** One control attempt. Android's MediaSession.Token is opaque; never put it
 * into prefs, model context, UI receipts or logs. No durable account data. */
internal class PhoneMediaDispatch(
    val grant: PhoneMediaGrant,
    val liveCall: String? = null,
    private val expectedSession: Any? = null,
    val resume: Boolean = false,
) {
    var dispatchedSession: Any? = null
        private set

    fun current(context: Context): Boolean {
        if (!grant.valid(context)) return false
        if (liveCall == null) return true
        val call = LuluVoiceCallSession.state.value
        return call.connected && call.characterId == grant.role && call.callExperienceId == liveCall
    }

    fun approve(context: Context, session: Any, state: Int, anotherPlaying: Boolean): Boolean {
        if (dispatchedSession != null || (expectedSession != null && expectedSession != session)) return false
        if (resume && (expectedSession == null || state != PlaybackState.STATE_PAUSED || anotherPlaying)) return false
        if (!resume && expectedSession != null && state != PlaybackState.STATE_PLAYING) return false
        if (!current(context)) return false
        dispatchedSession = session
        return true
    }
}
