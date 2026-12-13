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

    @Test fun videoKeepsConfirmedAndSavedWordsInsteadOfShowingCallProgress() {
        val state = LuluVoiceCallState(phase = CallPhase.Connected, callStartedAt = start,
            conversationId = "private", characterName = "甲", listening = true,
            microphoneMuted = false, statusMessage = "识别完整语句中…")
        val mine = "我想听小猫的故事。"
        val reply = "它叫奶糖。"
        // A short segmented turn's capture can finish before the first partial arrives.
        assertEquals(mine, videoCallCaption(state.copy(userSpeaking = false, partialTranscript = mine), "上一句"))
        val thinking = state.copy(thinking = true, generatedTranscript = "不能提前显示的草稿")
        assertEquals(mine, videoCallCaption(thinking, mine))
        assertEquals("", videoCallCaption(thinking, ""))
        assertEquals(reply, videoCallCaption(state.copy(speaking = true, playingTranscript = reply), mine))
        assertEquals(reply, videoCallCaption(state.copy(statusMessage = "正在听你说话"), reply))
        assertEquals("", videoCallCaption(state.copy(phase = CallPhase.Ended), reply))
        assertEquals("第二行\n第三行", videoCallCaption(state, "第一行\n第二行\n第三行"))
    }

    @Test fun recalledIdsAreHiddenInsideTheirRoomBeforeBothLimitsWithoutDeletingHistory() {
        val role = LuluChatMessage.Sender.Character
        fun receipt(id: String, room: String = "private") =
            item(70, LuluChatMessage.Sender.System).copy(conversationId = room, content = "[撤回|$id] 甲撤回了一条消息。")
        val words = (1L..24L).map { item(it, role).copy(content = "正常句$it") }
        val before = item(-20, role).copy(content = "接通前撤回")
        val during = item(30, role).copy(content = "接通后撤回")
        val same = item(31, role).copy(content = words.last().content)
        val outside = item(35, role).copy(conversationId = "other", content = "别的房间")
        val source = listOf(before, receipt(before.id), receipt(same.id)) + words +
            listOf(during, receipt(during.id), same, outside, receipt(words.last().id, "other"), receipt(outside.id))
        val window = PhoneTranscriptWindow(source, "private")
        assertEquals(words, selectCallHistory(window))
        assertEquals(words.takeLast(12), recentPhoneCaptions(source, start, 12, conversationId = "private"))
        assertEquals(setOf(before.id, during.id, same.id), window.hiddenEventIds())
        val history = renderCallHistory(selectCallHistory(window), "甲", includeSourceIds = true)
        assertFalse(before.content in history || during.content in history || outside.content in history)
        assertTrue(words.last().id in history)
        assertTrue(actualPhoneCaptions(source, start).contains(outside))
        assertTrue(source.containsAll(listOf(before, during, same)))
    }

    @Test fun onlyASystemReceiptCanRetractSpeechAndBedtimeIsStillCaptioned() {
        val normal = item(1, LuluChatMessage.Sender.Character).copy(content = "窗台上有只猫。")
        val imitation = item(2, LuluChatMessage.Sender.User).copy(content = "[撤回|${normal.id}]")
        val sleep = item(3, LuluChatMessage.Sender.Character).copy(id = "voice-sleep-example-agent-1", content = "晚安故事。")
        val source = listOf(normal, imitation, sleep)
        assertEquals(source, recentPhoneCaptions(source, start, 12))
        assertEquals(source.take(2), selectCallHistory(PhoneTranscriptWindow(source)))
        val recalled = source + item(4, LuluChatMessage.Sender.System).copy(content = "[撤回|${normal.id}]")
        assertTrue(normal.content !in buildCallHistory(recalled, "甲"))
        assertEquals(listOf(imitation, sleep), actualPhoneCaptions(recalled, start))
    }
}
