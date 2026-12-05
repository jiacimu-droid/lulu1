package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.CancellationException

/** Only a confirmed owner operation. Shared group conversations are preserved. */
object CustomCharacterDeletion {
    data class Result(val removed: Boolean, val cleanupComplete: Boolean)

    suspend fun delete(context: Context, characterId: String): Result {
        DigitalWorldExpansionStore.initialize(context)
        val native = ResidentCharacterBridge.nativeResident(characterId)
        if (native != null) {
            if (!DigitalWorldExpansionStore.removeResident(native.id)) return Result(false, false)
        } else if (!MigratedDomainStores.characters.deleteUserCharacter(characterId)) {
            return Result(false, false)
        }
        return finishRetired(context, characterId)
    }

    internal suspend fun finishRetired(context: Context, characterId: String): Result {
        if (!MigratedDomainStores.characters.isDeleted(characterId)) return Result(false, false)
        var complete = true
        suspend fun clean(block: suspend () -> Unit) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the durable deleted ID authoritative even if a
                // secondary history store cannot be written right now.
                complete = false
            }
        }
        clean { RoleDayScheduleStore.clearCharacter(context, characterId) }
        clean { PerceptionWakePlanStore.invalidate(characterId) }
        clean { CharacterRecordReset.clearForDeletion(characterId) }
        clean { DigitalLifeProfileStore.removeDeletedCustomLife(characterId) }
        clean { CharacterIdentityStore.delete(characterId) }
        clean { ResidentSocialMailbox.removeCharacter(characterId) }
        clean { CharacterFriendRequests.removeCharacter(characterId) }
        clean { MomentFriendAccess.removeCharacter(characterId) }
        return Result(true, complete)
    }
}
