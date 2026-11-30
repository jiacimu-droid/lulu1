package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.CompanionOnlineReason
import com.jiacimu.lulu.data.CompanionOnlineStore
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.ProactivePerceptionScheduler
import com.jiacimu.lulu.data.ResidentDailyDecision
import kotlinx.coroutines.CancellationException

/** Transport only. Each member gets one independent perception of the actual
 * latest inbox, after the preceding member's decision and delivery finish. */
internal object GroupChatRoundCoordinator {
    const val OWNER_TRIGGER = "主人群聊新消息"
    fun schedule(conversationId: String) {
        ProactivePerceptionScheduler.scheduleOwnerGroup(
            com.jiacimu.lulu.ai.LuluAiServices.connectionStore.appContext, conversationId)
    }

    internal fun orderedMembers(ids: List<String>): List<String> =
        ids.filter(String::isNotBlank).distinct()

    suspend fun perceive(context: Context, conversationId: String) {
        val room = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == conversationId
        } ?: return
        val members = orderedMembers(room.groupChat?.members?.map { it.characterId }.orEmpty())
        val ownerIds = MigratedDomainStores.chat.messages(conversationId).value.filter {
            it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent &&
                !it.id.startsWith("voice-")
        }.map { it.id }.toSet()
        if (ownerIds.isEmpty()) return
        for (id in members) {
            if (CompanionPresenceStore.isInCall(id)) continue
            val live = MigratedDomainStores.chat.conversations.value.firstOrNull { it.id == conversationId }
            if (live?.groupChat?.members?.none { it.characterId == id } != false) continue
            val unread = CompanionOnlineStore.unreadChatSnapshot(id)
            val pending = MigratedDomainStores.chat.messages(conversationId).value.lastOrNull {
                it.id in ownerIds && it.id in unread.messageIds &&
                    it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent
            } ?: continue
            try {
                if (id.startsWith("resident:")) {
                    CompanionOnlineStore.openResidentWindow(context, id, java.time.Instant.now())
                    if (ResidentDailyDecision.runSocialWake(context, id, "${pending.id}:group:$id")) {
                        CompanionOnlineStore.markSeen(id, unread)
                    }
                } else {
                    CompanionOnlineStore.wakeCharacter(id, CompanionOnlineReason.NewActivity,
                        OWNER_TRIGGER, perceiveNow = false)
                    ProactivePerceptionRuntime.runDueCycle(context, OWNER_TRIGGER,
                        targetCharacterId = id, force = true, requiresUnread = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Never replay an ambiguous paid attempt here. Unread evidence
                // remains for a future natural perception or new owner message.
                android.util.Log.w("GroupPerception", "Member perception failed", error)
            }
        }
    }
}
