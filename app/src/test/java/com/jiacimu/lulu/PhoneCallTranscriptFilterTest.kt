package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PhoneCallTranscriptFilterTest {
    private val start = Instant.parse("2026-10-10T08:00:00Z")
    private fun item(seconds: Long, sender: LuluChatMessage.Sender) = LuluChatMessage(
        conversationId = "private", sender = sender, content = "some content",
        createdAt = start.plusSeconds(seconds),
    )

    @Test fun nothingBeforeConnectedIsIncludedInLiveCaptions() {
        val all = listOf(item(-120, LuluChatMessage.Sender.User),
            item(-40, LuluChatMessage.Sender.Character),
            item(1, LuluChatMessage.Sender.Character),
            item(5, LuluChatMessage.Sender.User))
        assertEquals(all.drop(2), actualPhoneCaptions(all, start))
        assertTrue(actualPhoneCaptions(all, null).isEmpty())
    }

    @Test fun nonSpeechAsrCaptionsCannotBecomeFakeUserTurns() {
        for (caption in listOf("（不停）", "（笑）（一切）", "（膜气）（不幸）",
            "(laughing)", "【环境音】", "[applause]")) {
            assertFalse(caption, PhoneTranscriptEvidence.isConfirmedSpeech(caption))
        }
        assertTrue(PhoneTranscriptEvidence.isConfirmedSpeech("宝宝，我现在有点累了"))
        assertTrue(PhoneTranscriptEvidence.isConfirmedSpeech("（笑）宝宝，我没生气"))
        assertTrue(PhoneTranscriptEvidence.isConfirmedSpeech("笑"))
        assertFalse(PhoneTranscriptEvidence.isConfirmedSpeech("  "))
    }

    @Test fun boundedCaptionsMatchFullFilterEvenWithInterleavedHistory() {
        val all = (0L..40L).map { index ->
            item(if (index % 5L == 0L) -1L else index,
                if (index % 3L == 0L) LuluChatMessage.Sender.System else LuluChatMessage.Sender.Character)
        }
        for (limit in listOf(0, 1, 12, 100)) {
            assertEquals(actualPhoneCaptions(all, start).takeLast(limit), recentPhoneCaptions(all, start, limit))
        }
        assertTrue(recentPhoneCaptions(all, null, 12).isEmpty())
        assertTrue(recentPhoneCaptions(emptyList(), start, 12).isEmpty())
    }

    @Test fun savedCurrentVoiceReceiptsSurviveClockChangesWithoutLeakingAnotherCall() {
        val active = "6b78f449-643e-493e-a2c3-34dd77cb71ce"
        val other = "924f92f2-44ae-4d80-8b28-c2eb43147ed5"
        val user = item(-900, LuluChatMessage.Sender.User).copy(id = "voice-$active-user-2")
        val role = item(-899, LuluChatMessage.Sender.Character).copy(id = "voice-sleep-$active-agent-abc")
        val accidental = item(1, LuluChatMessage.Sender.Character).copy(id = "voice-$other-agent-def")
        val wrongConversation = role.copy(conversationId = "other")
        val typed = item(2, LuluChatMessage.Sender.User)
        val messages = listOf(wrongConversation, user, role, accidental, typed)
        assertEquals(listOf(user, role, typed), recentPhoneCaptions(messages, start, 12, active, "private"))
        assertEquals(listOf(role, typed), recentPhoneCaptions(messages, start, 2, active, "private"))
        assertEquals(listOf(user, role), recentPhoneCaptions(messages, null, 12, active, "private"))
        // A deleted message stays deleted; no caption cache can revive it.
        assertEquals(listOf(typed), recentPhoneCaptions(listOf(accidental, typed), start, 12, active, "private"))
    }

    @Test fun systemNoticesNeverAppearAsPhoneSpeech() {
        val all = listOf(item(0, LuluChatMessage.Sender.System),
            item(2, LuluChatMessage.Sender.Character))
        assertEquals(all.drop(1), actualPhoneCaptions(all, start))
    }
}
