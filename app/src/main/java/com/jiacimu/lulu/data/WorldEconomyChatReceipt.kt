package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.games.SkyfallLedger

/** Only a durable ledger entry can render a financial card. */
internal object WorldEconomyChatReceipt {
    fun marker(key: String) = "[数字币凭证|$key]"
    fun resolve(context: Context, text: String, from: String, to: String): SkyfallLedger.WorldTransaction? {
        val key = Regex("\\[(?:数字币|世界币)凭证\\|([^\\]\\r\\n]+)\\]").find(text)?.groupValues?.get(1) ?: return null
        return SkyfallLedger(context).receiptCard(key, from, to)
    }
    @Synchronized
    fun deliverRoleToUser(context: Context, characterId: String, key: String) {
        val row = SkyfallLedger(context).receiptCard(key, "role:$characterId", "user") ?: return
        val chat = MigratedDomainStores.chat
        val room = chat.conversations.value.filter {
            it.characterId == characterId && it.groupChat == null && it.parentConversationId == null && !it.id.endsWith("-study-focus")
        }.maxByOrNull { it.updatedAt } ?: chat.ensureConversation(characterId, MigratedDomainStores.characters.get(characterId).displayName)
        if (chat.messages(room.id).value.any { it.content.contains(marker(key)) || it.content.contains("[世界币凭证|$key]") }) return
        val summary = if (row.kind == "transfer") "已到账转账 ${-row.amount} 数字币" else "送给你的礼物：${row.label}，${if(key.startsWith("furniture-")) "已送到你的家" else "已放入你的物品栏"}"
        chat.appendCharacterMessage(room.id, "$summary ${marker(key)}", characterId)
    }
}
