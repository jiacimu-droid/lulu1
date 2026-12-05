package com.jiacimu.lulu.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CustomCharacterDeletionTest {
    @Test fun deletionPersistsAndRejectsStaleEditorsWithoutTouchingAnotherRole() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val initial = CharacterSettingsStore().apply { initialize(context) }
        val keep = initial.create("留下", "另一人的人设")
        val remove = initial.create("待删", "不该恢复的人设")
        assertTrue(initial.canDeleteUserCharacter(remove.characterId))
        assertTrue(initial.deleteUserCharacter(remove.characterId))
        assertFalse(initial.deleteUserCharacter(remove.characterId))
        initial.update(remove.copy(displayName = "迟到的页面回写"))
        val reopened = CharacterSettingsStore().apply { initialize(context) }
        assertTrue(reopened.isDeleted(remove.characterId))
        assertFalse(reopened.settings.value.containsKey(remove.characterId))
        reopened.update(remove)
        assertFalse(reopened.settings.value.containsKey(remove.characterId))
        assertEquals(keep, reopened.get(keep.characterId))
        // The guard is scoped to the ID and therefore permits another role
        // with the same display name to be created intentionally.
        val sameName = reopened.create(remove.displayName)
        assertNotEquals(remove.characterId, sameName.characterId)
        assertEquals(sameName, reopened.get(sameName.characterId))
    }

    @Test fun deleteEntryDoesNotApplyToDefaultNativeUnknownOrUninitializedRoles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = CharacterSettingsStore().apply { initialize(context) }
        store.update(CharacterSettings("lulu", "默认"))
        store.update(CharacterSettings("resident:test", "原住民"))
        for (id in listOf("lulu", "resident:test", "unknown", "")) {
            assertFalse(store.canDeleteUserCharacter(id))
            assertFalse(store.deleteUserCharacter(id))
            assertFalse(store.isDeleted(id))
        }
        assertEquals("默认", store.get("lulu").displayName)
        assertEquals("原住民", store.get("resident:test").displayName)
        val notInitialized = CharacterSettingsStore()
        val provisional = notInitialized.create("未初始化")
        assertFalse(notInitialized.deleteUserCharacter(provisional.characterId))
        assertEquals(provisional, notInitialized.get(provisional.characterId))
    }
}
