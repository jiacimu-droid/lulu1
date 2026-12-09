package com.jiacimu.lulu.system

import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MemoryWorkingSet
import com.jiacimu.lulu.data.PromptContextBudget
import com.jiacimu.lulu.data.RecentSemanticTimeline
import com.jiacimu.lulu.data.UnifiedMemoryContext
import com.jiacimu.lulu.data.SharedTimelineEvent
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePromptProjectionTest {
    @Test fun compactCopyIsLimitedToOrdinaryPhoneTurns() {
        assertTrue(PhonePromptProjection.useChannelInstruction(true, true, false))
        assertFalse(PhonePromptProjection.useChannelInstruction(false, true, false))
        assertFalse(PhonePromptProjection.useChannelInstruction(true, false, false))
        assertFalse(PhonePromptProjection.useChannelInstruction(true, true, true))
    }

    @Test fun verifiedMusicStateAppearsOnceAndMediaFieldsRemain() {
        val prompt = PhonePromptProjection.media("REC-unique-media-state")
        assertEquals(1, Regex("REC-unique-media-state").findAll(prompt).count())
        listOf("mediaUnderstanding", "afterCallMedia", "musicAfterSpeech", "in_call", "call_end").forEach {
            assertTrue(it, prompt.contains(it))
        }
    }

    @Test fun onlyExactVisiblePrivateOriginalsCanBeRepresentedByTranscript() {
        val now = Instant.parse("2026-12-09T05:10:00Z")
        val message = LuluChatMessage(id = "event-1", conversationId = "role-chat",
            sender = LuluChatMessage.Sender.User, content = "真正说过的话", createdAt = now)
        val raw = SharedTimelineEvent(id = message.id, characterId = "role", channel = "私聊",
            speaker = "用户", content = message.content, occurredAt = now, sessionId = message.conversationId,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        fun copies(event: SharedTimelineEvent = raw, chat: LuluChatMessage = message, hidden: Set<String> = emptySet()) =
            PhonePromptProjection.originalCopies(listOf(chat), listOf(event), hidden)
        assertEquals(setOf(message.id), copies())
        assertTrue(copies(hidden = setOf(message.id)).isEmpty())
        assertTrue(copies(raw.copy(revision = 2)).isEmpty())
        assertTrue(copies(raw.copy(content = "更正后")).isEmpty())
        assertTrue(copies(raw.copy(sessionId = "different-conversation")).isEmpty())
        assertTrue(copies(raw.copy(channel = "群聊")).isEmpty())
        assertTrue(copies(raw.copy(occurredAt = now.plusSeconds(1))).isEmpty())
        assertTrue(copies(chat = message.copy(onBehalfByOwner = true)).isEmpty())
        assertTrue(copies(chat = message.copy(status = LuluChatMessage.Status.Sending)).isEmpty())
        val spoken = message.copy(id = "voice-call-1-user-1")
        val phone = raw.copy(id = spoken.id, channel = "电话")
        assertEquals(setOf(spoken.id), copies(event = phone, chat = spoken))
        assertTrue(copies(event = phone.copy(channel = "私聊"), chat = spoken).isEmpty())
        assertTrue(PhonePromptProjection.originalCopies(
            listOf(message), listOf(raw, raw.copy(revision = 2)), emptySet(),
        ).isEmpty())
    }
    @Test fun transcriptReuseRemovesOnlyTheSameEventNotARepeatedUtteranceOrReceipt() {
        val at = Instant.parse("2026-12-09T05:10:00Z")
        val copied = SharedTimelineEvent("voice-call-user-1", "role", "电话", "用户",
            "这是我实际说过的话", at, "role-chat", "message", EventEvidenceKind.UserStatement)
        val sameWordsAgain = copied.copy(id = "voice-call-user-2", occurredAt = at.plusSeconds(3))
        val receipt = copied.copy(id = "tool-1", source = "tool-router", channel = "网页检索",
            speaker = "工具回执", content = "真实搜索回执", evidenceKind = EventEvidenceKind.ToolResult)
        val events = listOf(copied, sameWordsAgain, receipt)
        val memory = UnifiedMemoryContext(characterId = "role", recentEvents = events,
            sourceEvents = events, recentTurns = RecentSemanticTimeline.select(events, 15))
        val budget = PromptContextBudget(10, 11_000, 6_500, 0, false, true, 2_500, precise = true)
        fun render(ids: Set<String>) = MemoryWorkingSet.assemble(
            memory, emptyList(), emptyList(), budget, "核心人物事实",
            alreadyPresentedOriginalIds = ids,
        ).sections.values.joinToString("\n")
        assertTrue(copied.id in render(emptySet()))
        val deduped = render(setOf(copied.id))
        assertFalse(copied.id in deduped)
        assertTrue(sameWordsAgain.id in deduped)
        assertTrue(receipt.content in deduped)
    }

}
