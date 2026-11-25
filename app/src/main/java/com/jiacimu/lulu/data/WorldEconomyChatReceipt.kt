package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.games.SkyfallLedger

/** Only a durable ledger entry can render a financial card. */
internal object WorldEconomyChatReceipt {
    fun marker(key: String) = "[世界币凭证|$key]"
    fun resolve(context: Context, text: String, from: String, to: String): SkyfallLedger.WorldTransaction? {
        val key = Regex("\\[世界币凭证\\|([^\\]\\r\\n]+)\\]").find(text)?.groupValues?.get(1) ?: return null
        return SkyfallLedger(context).receiptCard(key, from, to)
    }
    @Synchronized
    fun deliverRoleToUser(context: Context, characterId: String, key: String) {
        val row = SkyfallLedger(context).receiptCard(key, "role:$characterId", "user") ?: return
        val chat = MigratedDomainStores.chat
        val room = chat.conversations.value.filter {
            it.characterId == characterId && it.groupChat == null && it.parentConversationId == null && !it.id.endsWith("-study-focus")
        }.maxByOrNull { it.updatedAt } ?: chat.ensureConversation(characterId, MigratedDomainStores.characters.get(characterId).displayName)
        if (chat.messages(room.id).value.any { it.content.contains(marker(key)) }) return
        val summary = if (row.kind == "transfer") "已到账转账 ${-row.amount} 世界币" else "送给你的礼物：${row.label}，已放入你的家"
        chat.appendCharacterMessage(room.id, "$summary ${marker(key)}", characterId)
    }
}
