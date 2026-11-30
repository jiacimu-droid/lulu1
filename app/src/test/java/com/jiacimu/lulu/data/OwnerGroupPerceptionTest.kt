package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.GroupChatRoundCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class OwnerGroupPerceptionTest {
    @Test fun allMembersReceiveOwnerInputOnceAndReadActualPrecedingReplies() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Context
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CompanionOnlineStore.initialize(app)
        val ids = List(3) { MigratedDomainStores.characters.create("group-test-${UUID.randomUUID()}").characterId }
        val room = MigratedDomainStores.chat.createGroupConversation("serial group", ids)
        val group = checkNotNull(room.groupChat)
        assertTrue(MigratedDomainStores.chat.updateGroupConversation(room.id,
            group.copy(maxAutoReplies = 1, allowCharacterConversation = false)))
        ids.forEach { id ->
            CompanionOnlineStore.wakeCharacter(id, CompanionOnlineReason.NewActivity,
                "test", perceiveNow = false)
            assertTrue(CharacterPhoneInbox.setNotifications(app, id, "group", room.id, true))
        }
        val owner = MigratedDomainStores.chat.sendUserMessage(room.id, "大家好")
        assertTrue(GroupChatRoundCoordinator.recordPending(app, room.id))
        val order = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        GroupChatRoundCoordinator.perceive(app, room.id) { id, source ->
            assertEquals(owner.id, source.id)
            assertTrue(GroupChatRoundCoordinator.pendingGroup(app, room.id))
            val observed = CompanionOnlineStore.unreadChatSnapshot(id)
            assertTrue(observed.messageIds.contains(owner.id))
            assertTrue(observed.messageIds.containsAll(delivered))
            order.add(id)
            CompanionOnlineStore.markSeen(id, observed)
            if (id != ids.last()) {
                val bubble = MigratedDomainStores.chat.appendCharacterMessage(room.id,
                    "response-${order.size}", id)
                delivered.add(bubble.id)
            }
        }
        assertEquals(ids, order)
        assertEquals(2, delivered.size)
        assertFalse(GroupChatRoundCoordinator.pendingGroup(app, room.id))
        assertTrue(delivered.last() in CompanionOnlineStore.unreadChatSnapshot(ids.first()).messageIds)
        assertFalse(owner.id in CompanionOnlineStore.unreadChatSnapshot(ids.last()).messageIds)
        GroupChatRoundCoordinator.perceive(app, room.id) { _, _ -> fail("No owner round is pending") }
        Unit
    }
}
