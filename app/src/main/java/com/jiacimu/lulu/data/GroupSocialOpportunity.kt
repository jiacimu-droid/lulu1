package com.jiacimu.lulu.data

/**
 * Delivery-backed, one-hop group social stimulus. This class never chooses
 * anyone's words or decides they must speak; it only verifies which existing
 * group members really witnessed a newly delivered role-authored bubble.
 */
internal object GroupSocialOpportunity {
    const val WAKE_TRIGGER = "数字人物群聊新消息"

    fun recipients(
        group: LuluGroupChat, senderId: String, knownRoles: Set<String>,
        deliveredMessageId: String,
    ): List<String> {
        if (deliveredMessageId.isBlank()) return emptyList()
        return group.members.map(LuluGroupMember::characterId).distinct()
            .filter { it != senderId && it in knownRoles }
    }

    fun ownerWitnessed(characterId: String, evidenceId: String): Boolean {
        val suffix = ":group:$characterId"
        if (!evidenceId.endsWith(suffix)) return false
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .singleOrNull { it.revision >= 1L && it.source == "message" &&
                it.evidenceKind == EventEvidenceKind.UserStatement } ?: return false
        val room = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == event.sessionId && it.groupChat?.members?.any { m -> m.characterId == characterId } == true
        } ?: return false
        return MigratedDomainStores.chat.messages(room.id).value.any {
            it.id == evidenceId.removeSuffix(suffix) && it.sender == LuluChatMessage.Sender.User &&
                it.status == LuluChatMessage.Status.Sent && !it.id.startsWith("voice-")
        }
    }

    fun witnessed(characterId: String, evidenceId: String): Boolean {
        val suffix = ":group:$characterId"
        if (!evidenceId.endsWith(suffix)) return false
        val messageId = evidenceId.removeSuffix(suffix)
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .singleOrNull { it.revision == 1L && it.source == "message" &&
                it.evidenceKind == EventEvidenceKind.CharacterStatement } ?: return false
        val group = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == event.sessionId && it.groupChat?.members
                ?.any { member -> member.characterId == characterId } == true
        } ?: return false
        val delivered = MigratedDomainStores.chat.messages(group.id).value.firstOrNull {
            it.id == messageId && it.sender == LuluChatMessage.Sender.Character &&
                it.status == LuluChatMessage.Status.Sent && it.authorCharacterId != characterId &&
                !it.onBehalfByOwner
        } ?: return false
        return group.groupChat!!.members.any { it.characterId == delivered.authorCharacterId }
    }
}
