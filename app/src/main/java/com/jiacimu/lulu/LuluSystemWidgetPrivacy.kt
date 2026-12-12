package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.ChatRowStorage
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.DigitalWorldExpansionStore
import com.jiacimu.lulu.data.MomentFriendAccess
import com.jiacimu.lulu.data.ResidentCharacterBridge

/**
 * Cold launcher reads the owner's persisted audience, not an uninitialized in-memory ACL.
 * Parsing uses the same resident registry, life profile and friendship rules as the feed.
 * Never initialize those stores here: startup migrations / model work are not a widget read.
 */
@ConsistentCopyVisibility
internal data class SystemWidgetAudience private constructor(
    private val characters: String?,
    private val deleted: Set<String>,
    private val links: Set<String>,
    private val removed: Set<String>,
    private val residents: String?,
    private val profiles: String?,
    private val legacyProfile: Boolean,
) {
    val roles by lazy(LazyThreadSafetyMode.NONE) {
        val roster = SystemWidgetProjection.roles(characters).filterNot {
            it.id == MomentFriendAccess.OWNER || it.id in deleted
        }
        val ids = roster.mapTo(hashSetOf()) { it.id }
        val registered by lazy(LazyThreadSafetyMode.NONE) {
            DigitalWorldExpansionStore.decodeResidents(residents).mapTo(hashSetOf()) {
                ResidentCharacterBridge.characterId(it.id)
            }
        }
        val lives by lazy(LazyThreadSafetyMode.NONE) { DigitalLifeProfileStore.decode(profiles, legacyProfile) }
        roster.filter { !it.id.startsWith("resident:") ||
            (MomentFriendAccess.activeEndpoint(it.id, ids, registered) && lives[it.id]?.enabled == true)
        }.associateBy { it.id }
    }
    private val companions by lazy(LazyThreadSafetyMode.NONE) {
        roles.keys.filterNotTo(hashSetOf()) { it.startsWith("resident:") }
    }

    fun canViewMoment(id: String): Boolean = id in roles &&
        MomentFriendAccess.allowed(MomentFriendAccess.OWNER, id, links, removed, companions)

    companion object {
        const val CHARACTERS = "lulu_character_store"
        const val DELETED = "deleted_user_character_ids_v1"

        fun read(context: Context): SystemWidgetAudience {
            fun prefs(file: String) = context.getSharedPreferences(file, Context.MODE_PRIVATE)
            val characters = prefs(CHARACTERS)
            val friends = prefs(MomentFriendAccess.PREFS)
            val world = prefs(DigitalWorldExpansionStore.PREFS_NAME)
            val life = prefs(DigitalLifeProfileStore.PREFS_NAME)
            val profiles = life.getString(DigitalLifeProfileStore.KEY_STATE, null)
            return SystemWidgetAudience(
                characters.getString("state_v1", null),
                characters.getStringSet(DELETED, emptySet()).orEmpty().toSet(),
                friends.getStringSet(MomentFriendAccess.LINKS, emptySet()).orEmpty().toSet(),
                friends.getStringSet(MomentFriendAccess.OWNER_REMOVED, emptySet()).orEmpty().toSet(),
                world.getString(DigitalWorldExpansionStore.KEY_RESIDENTS, null),
                profiles ?: life.getString(DigitalLifeProfileStore.LEGACY_KEY_STATE, null),
                profiles == null,
            )
        }
    }
}

/** Commit identity, not just a dirty bit. Never sample a pre-commit StateFlow for a persisted DB. */
@ConsistentCopyVisibility
internal data class SystemWidgetChatStamp private constructor(
    val rows: Boolean, val legacy: String?, private val revision: Long, private val generation: Long,
) {
    companion object {
        const val PREFS = "lulu_chat_store"
        fun read(context: Context): SystemWidgetChatStamp {
            val storage = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val rows = storage.getBoolean(ChatRowStorage.MARKER, false)
            return SystemWidgetChatStamp(rows,
                if (rows) null else storage.getString(ChatRowStorage.LEGACY_KEY, null),
                storage.getLong(ChatRowStorage.REVISION, 0L), ChatRowStorage.widgetGeneration)
        }
    }
}

/** A launcher host retains its last RemoteViews. Dropping a stale render without
 * replacing it is not enough. Check both before and after the Binder handoff. */
internal inline fun publishWidgetIfCurrent(
    current: () -> Boolean, publish: () -> Unit, clear: () -> Unit,
): Boolean {
    if (current()) {
        publish()
        if (current()) return true
    }
    clear()
    return false
}
