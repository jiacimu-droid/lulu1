package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.ModelConversationMessage
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class CharacterContinuityRuntimeTest {
    private fun event(
        id: String,
        content: String,
        kind: EventEvidenceKind,
        at: String,
    ) = SharedTimelineEvent(
        id = id,
        characterId = "role",
        channel = "私聊",
        speaker = if (kind == EventEvidenceKind.UserStatement) "用户" else "角色",
        content = content,
        occurredAt = Instant.parse(at),
        evidenceKind = kind,
    )

    @Test fun longGapStableAddressAndOwnLastWordsRemainVisibleTogether() {
        val state = CharacterContinuityRuntime.Snapshot(
            previousInteractionAt = Instant.parse("2026-10-01T12:00:00Z"),
            minutesSinceInteraction = 9L * 24 * 60,
            lastUserStatement = event("u1", "我这几天会很忙", EventEvidenceKind.UserStatement, "2026-10-01T11:59:00Z"),
            lastCharacterStatement = event("c1", "好，我记着。", EventEvidenceKind.CharacterStatement, "2026-10-01T12:00:00Z"),
            preferredAddress = "宝宝",
            addressIsManual = true,
            activeMotiveAims = listOf("把答应她的事记住"),
        )
        val text = CharacterContinuityRuntime.render(state)
        assertTrue(text.contains("长期空档"))
        assertTrue(text.contains("宝宝"))
        assertTrue(text.contains("角色自己上一次真实说过"))
        assertTrue(text.contains("不能下一轮当成用户说的"))
        assertTrue(text.contains("把答应她的事记住"))
        assertTrue(text.contains("不能擅自断言用户故意冷落"))
    }

    @Test fun recentContactDoesNotPretendToBeAReunion() {
        val state = CharacterContinuityRuntime.Snapshot(
            previousInteractionAt = Instant.parse("2026-10-10T12:00:00Z"),
            minutesSinceInteraction = 18,
            lastUserStatement = null,
            lastCharacterStatement = null,
            preferredAddress = "",
            addressIsManual = false,
            activeMotiveAims = emptyList(),
        )
        val text = CharacterContinuityRuntime.render(state)
        assertTrue(text.contains("同一段近期关系流"))
        assertTrue(text.contains("不要把它当久别重逢"))
    }

    @Test fun lastWordsRetainConditionsAndNegationsBeyondPreviewLength() {
        val user = "请记住这些背景。".repeat(35) + "但不要把这当成永久许可。"
        val own = "我会考虑这些细节。".repeat(35) + "如果条件改变，我会重新问你。"
        val state = CharacterContinuityRuntime.Snapshot(
            previousInteractionAt = Instant.parse("2026-10-10T12:00:00Z"),
            minutesSinceInteraction = 18,
            lastUserStatement = event("long-u", user, EventEvidenceKind.UserStatement, "2026-10-10T11:59:00Z"),
            lastCharacterStatement = event("long-c", own, EventEvidenceKind.CharacterStatement, "2026-10-10T12:00:00Z"),
            preferredAddress = "", addressIsManual = false, activeMotiveAims = emptyList(),
        )
        val text = CharacterContinuityRuntime.render(state)
        assertTrue(text.contains(user))
        assertTrue(text.contains(own))
    }
    @Test fun referenceUsesActualPrivateSpeechAndReverseOffsetRatherThanSameWords() {
        val text = "合成旧原话，必须照旧保留尾部的否定。".repeat(30)
        val e = event("stable-event", text, EventEvidenceKind.UserStatement, "2026-10-10T12:00:00Z")
            .copy(source = "message", sessionId = "the-private-room")
        val hit = ModelConversationMessage(ModelConversationMessage.Role.USER, text, setOf(e.id))
        val duplicateWords = hit.copy(sourceMessageIds = setOf("different-conversation-event"))
        val otherSpeaker = hit.copy(role = ModelConversationMessage.Role.ASSISTANT)
        val r = CharacterContinuityRuntime.priorPrivateReference(e, "role", "the-private-room",
            listOf(hit, otherSpeaker, duplicateWords))
        assertTrue(r.orEmpty().contains("倒数第2条用户发言"))
        assertTrue(r.orEmpty().contains("证据ID=stable-event"))
        assertNull(CharacterContinuityRuntime.priorPrivateReference(e, "role", "the-private-room", listOf(duplicateWords)))
    }

    @Test fun unsafeOrNotSmallerReferencesKeepCompleteInlineOriginal() {
        val text = "合成角色曾说，只有在下一轮有证据时才能做。".repeat(32)
        val e = event("private-original", text, EventEvidenceKind.CharacterStatement, "2026-10-10T12:00:00Z")
            .copy(source = "message", sessionId = "the-private-room")
        val hit = ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT, text, setOf(e.id))
        fun ref(event: SharedTimelineEvent = e, prior: List<ModelConversationMessage> = listOf(hit)) =
            CharacterContinuityRuntime.priorPrivateReference(event, "role", "the-private-room", prior)
        assertNotNull(ref())
        listOf(e.copy(revision = 2), e.copy(characterId = "other-role"), e.copy(sessionId = "other-room"),
            e.copy(sessionId = ""), e.copy(channel = "电话"), e.copy(channel = "群聊"), e.copy(source = "owner-on-behalf"),
            e.copy(evidenceKind = EventEvidenceKind.Observation)).forEach { assertNull(ref(it)) }
        assertNull(ref(prior = emptyList()))
        assertNull(ref(prior = listOf(hit, hit)))
        assertNull(ref(prior = listOf(hit.copy(sourceMessageIds = setOf(e.id, "second-bubble")))))
        assertNull(ref(prior = listOf(hit.copy(content = "别的引用\n" + text))))
        assertNull(ref(prior = listOf(hit.copy(content = text + " "))))
        assertNull(ref(prior = listOf(hit.copy(role = ModelConversationMessage.Role.USER))))
        assertNull(ref(e.copy(content = "嗯"), listOf(hit.copy(content = "嗯"))))
        val state = CharacterContinuityRuntime.Snapshot(e.occurredAt, 1, null, e, "", false, emptyList())
        val fallback = CharacterContinuityRuntime.render(state, referenceInPrivateHistory = { ref(it, emptyList()) })
        assertTrue(text in fallback)
    }

}
