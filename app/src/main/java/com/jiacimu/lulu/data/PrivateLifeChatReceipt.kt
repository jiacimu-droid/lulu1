package com.jiacimu.lulu.data

import android.content.Context
import android.util.Log

/** Compact owner-visible projection of already committed personal actions.
 * No model request, no role speech, no item, price or post content.
 */
internal object PrivateLifeChatReceipt {
    fun purchase(context: Context, characterId: String, receiptId: String) {
        project(context, characterId, "life-purchase:$receiptId", "购买了商品")
    }

    fun soloGame(context: Context, characterId: String, recordId: String) {
        project(context, characterId, "life-game:$recordId", "独自玩了游戏")
    }

    fun confirmedFriend(context: Context, record: CharacterFriendRequest) {
        if (record.status != "accepted" || record.resolvedAt == null) return
        listOf(record.fromId, record.toId).distinct().forEach { characterId ->
            project(context, characterId, "life-friend:${record.id}:$characterId", "添加了一位新好友")
        }
    }

    fun moment(context: Context, post: MomentPost) {
        val characterId = post.authorCharacterId ?: return
        if (!MomentFriendAccess.canView(post, MomentFriendAccess.OWNER)) return
        project(context, characterId, "life-moment:${post.id}", "发布了一条朋友圈")
    }

    private fun project(context: Context, characterId: String, eventId: String, action: String) {
        // A failed secondary projection must not turn an already committed
        // purchase or publication into a failed business action.
        runCatching {
            MigratedDomainStores.chat.initialize(context)
            MigratedDomainStores.characters.initialize(context)
            val character = MigratedDomainStores.characters.settings.value[characterId] ?: return
            val chat = MigratedDomainStores.chat
            val existing = chat.conversations.value.asSequence()
                .filter { it.characterId == characterId && it.groupChat == null &&
                    it.parentConversationId == null && !it.id.endsWith("-study-focus") }
                .maxByOrNull(LuluConversation::updatedAt)
            // Do not create chats for strangers in the world.
            if (characterId.startsWith("resident:") && existing == null) return
            val room = existing ?: chat.ensureConversation(characterId, character.displayName)
            chat.appendSystemReceipt(room.id, eventId, "[共同活动] ${character.displayName}$action")
        }.onFailure { Log.w("PrivateLifeReceipt", "Committed action; private chat projection failed", it) }
    }
}
