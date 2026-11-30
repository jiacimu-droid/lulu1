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

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        "lulu_owner_group_perception_v1", Context.MODE_PRIVATE)

    @Synchronized fun recordPending(context: Context, groupId: String): Boolean {
        val latest = MigratedDomainStores.chat.messages(groupId).value.lastOrNull {
            it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent &&
                !it.id.startsWith("voice-")
        } ?: return false
        return prefs(context).edit().putString("pending:$groupId", latest.id).commit()
    }

    fun pendingFor(context: Context, characterId: String): Boolean =
        MigratedDomainStores.chat.conversations.value.any { room ->
            room.groupChat?.members?.any { it.characterId == characterId } == true &&
                prefs(context).contains("pending:${room.id}")
        }

    fun pendingGroup(context: Context, groupId: String): Boolean =
        prefs(context).contains("pending:$groupId")

    @Synchronized private fun finishPending(context: Context, groupId: String, token: String) {
        val p = prefs(context)
        if (p.getString("pending:$groupId", null) == token)
            p.edit().remove("pending:$groupId").commit()
    }

    @Synchronized private fun claimAttempt(context: Context, groupId: String,
        characterId: String, ownerMessageId: String): Boolean {
        val p = prefs(context)
        val key = "attempt:$groupId:$characterId"
        if (p.getString(key, null) == ownerMessageId) return false
        return p.edit().putString(key, ownerMessageId).commit()
    }

    internal fun orderedMembers(ids: List<String>): List<String> =
        ids.filter(String::isNotBlank).distinct()

    suspend fun perceive(
        context: Context, conversationId: String,
        perceiveMember: suspend (String, LuluChatMessage) -> Unit = { id, ownerMessage ->
                if (id.startsWith("resident:")) {
                    CompanionOnlineStore.openResidentWindow(context, id, java.time.Instant.now())
                    ResidentDailyDecision.runSocialWake(context, id, "${ownerMessage.id}:group:$id")
                } else {
                    CompanionOnlineStore.wakeCharacter(id, CompanionOnlineReason.NewActivity,
                        OWNER_TRIGGER, perceiveNow = false)
                    ProactivePerceptionRuntime.runDueCycle(context, OWNER_TRIGGER,
                        targetCharacterId = id, force = true, requiresUnread = true)
                }
        },
    ) {
        val token = prefs(context).getString("pending:$conversationId", null) ?: return
        val room = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == conversationId
        } ?: run { finishPending(context, conversationId, token); return }
        val members = orderedMembers(room.groupChat?.members?.map { it.characterId }.orEmpty())
        val ownerIds = MigratedDomainStores.chat.messages(conversationId).value.filter {
            it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent &&
                !it.id.startsWith("voice-")
        }.map { it.id }.toSet()
        if (ownerIds.isEmpty()) { finishPending(context, conversationId, token); return }
        for (id in members) {
            if (CompanionPresenceStore.isInCall(id)) continue
            val live = MigratedDomainStores.chat.conversations.value.firstOrNull { it.id == conversationId }
            if (live?.groupChat?.members?.none { it.characterId == id } != false) continue
            val unread = CompanionOnlineStore.unreadChatSnapshot(id)
            val pending = MigratedDomainStores.chat.messages(conversationId).value.lastOrNull {
                it.id in ownerIds && it.id in unread.messageIds &&
                    it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent
            } ?: continue
            if (!com.jiacimu.lulu.data.GroupSocialOpportunity.ownerWitnessed(id, "${pending.id}:group:$id") ||
                !claimAttempt(context, conversationId, id, pending.id)) continue
            try {
                perceiveMember(id, pending)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Never replay an ambiguous paid attempt here. Unread evidence
                // remains for a future natural perception or new owner message.
                android.util.Log.w("GroupPerception", "Member perception failed", error)
            }
        }
        finishPending(context, conversationId, token)
    }
}
