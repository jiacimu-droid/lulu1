package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class VoicePerformanceTest {
    @Test fun geographicalPronunciationOnlyChangesAudioText() {
        val raw = "乐清市的天气，[softly] 回乐清听音乐清唱。"
        val spoken = VoicePerformance.geographicalPronunciation(raw)
        org.junit.Assert.assertEquals("月清市的天气，[softly] 回月清听音乐清唱。", spoken)
        org.junit.Assert.assertTrue(raw.startsWith("乐清市"))
    }

    @Test fun chatVoiceAudioTrackIsSeparateAndCannotRewriteTheTranscript() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        val words = "我在呢。"
        val annotated = "[softly] 我在呢。"
        prefs.edit().putString("tts_provider", "elevenlabs")
            .putString("eleven_tts_model", "eleven_v4").commit()
        assertEquals(annotated, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, annotated))
        assertEquals(words, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, "[angry] 你走吧。"))
        prefs.edit().putString("eleven_tts_model", "eleven_flash_v2_5").commit()
        assertEquals(words, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, annotated))
        prefs.edit().putString("tts_provider", "system").commit()
        assertEquals(words, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, annotated))
    }

    @Test fun openEndedCombinedPerformanceSurvivesChatPhoneAndMeeting() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        val words = "别笑我。我是真的想你。"
        val audio = "[trying not to laugh, breathy]别笑我。[voice trembling, trying to stay composed]我是真的想你。"
        prefs.edit().putString("tts_provider", "elevenlabs")
            .putString("eleven_tts_model", "eleven_v4_turbo").commit()
        assertEquals(audio, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, audio))
        assertEquals(audio, VoicePerformance.forPlayback(context, audio))
        assertEquals(audio, VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE, words, audio).speechText)
        assertEquals(words, VoicePerformance.plain(audio))
        assertTrue(VoicePerformance.phoneInstruction(context).contains("不是白名单"))
        assertTrue(VoicePerformance.direction.contains("不设固定数量"))
        assertFalse(VoicePerformance.phoneInstruction(context).contains("通常开头一个"))
        prefs.edit().putString("eleven_tts_model", "eleven_flash_v2_5").commit()
        assertEquals(words, VoicePerformance.forPlayback(context, audio))
        assertEquals(words, ChatAutoVoicePlayback.voiceNoteAudioText(context, words, audio))
        prefs.edit().putString("tts_provider", "system").commit()
    }

    @Test fun tagsReachExpressiveModelsButNeverLegacyVoicesOrSubtitles() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        val audio = "[inhales] [hesitant] 我……[sighs] 没事。[sneezes]"
        assertEquals("我…… 没事。", VoicePerformance.plain(audio))
        assertEquals("我没事。", VoicePerformance.plain("我没事。[whisp"))
        prefs.edit().putString("tts_provider", "elevenlabs").putString("eleven_tts_model", "eleven_v4").commit()
        assertEquals(audio, VoicePerformance.forPlayback(context, audio))
        assertTrue(VoicePerformance.phoneNeedsWholeTurn(context))
        assertTrue(VoicePerformance.phoneInstruction(context).contains("后悔"))
        val longBedtime = ("今晚就安心休息。慢慢放松下颌，肩膀也轻轻落下来。" +
            "不着急回答，听着我的声音就好。每件事情都可以等到明天。").repeat(15)
        val economicalAudio = VoicePerformance.sleepAudio(context, longBedtime, true)
        assertEquals(longBedtime, VoicePerformance.plain(economicalAudio).filterNot(Char::isWhitespace))
        assertTrue("每句耳语也应避免逐字插标签", economicalAudio.length < longBedtime.length * 2.9)
        assertTrue(economicalAudio.contains("[drawn out]"))
        assertEquals("整段每个完整句子都应该保持气声",
            longBedtime.count { it == '。' }, Regex("\\[whispers\\]").findAll(economicalAudio).count())
        assertTrue(economicalAudio.contains("[long pause]"))
        prefs.edit().putString("eleven_tts_model", "eleven_flash_v2_5").commit()
        assertFalse(VoicePerformance.phoneNeedsWholeTurn(context))
        assertEquals(VoicePerformance.plain(audio), VoicePerformance.forPlayback(context, audio))
        assertEquals("", VoicePerformance.forPlayback(context, "[slap sound]"))
        prefs.edit().putString("tts_provider", "system").commit()
        assertEquals(VoicePerformance.plain(audio), VoicePerformance.forPlayback(context, audio))
    }

    @Test fun bedtimeCallKeepsBreathyDirectionsAcrossClausesWithoutChangingSpokenWords() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        prefs.edit().putString("tts_provider", "elevenlabs")
            .putString("eleven_tts_model", "eleven_v4").commit()
        val words = "今天你已经很努力了。好好休息，明天再说别的。我慢慢给你讲个故事。"
        val performance = VoicePerformance.sleepAudio(context, words, sleepMode = true)
        assertEquals(words.filterNot(Char::isWhitespace),
            VoicePerformance.plain(performance).filterNot(Char::isWhitespace))
        assertTrue(performance.startsWith("[slowly]"))
        assertTrue(performance.startsWith("[slowly] [whispers]"))
        assertTrue(performance.contains("[slowly]"))
        assertFalse(performance.contains("[softly]"))
        assertTrue(VoicePerformance.phoneInstruction(context, sleepMode = true).contains("[slowly]"))
        assertTrue(VoicePerformance.phoneInstruction(context, sleepMode = true).contains("特别缓慢"))
        assertTrue(VoicePerformance.phoneInstruction(context, sleepMode = true).contains("[whispers]"))
        assertEquals(words, VoicePerformance.sleepAudio(context, words, sleepMode = false))
        val loud = VoicePerformance.sleepAudio(context, "[shouting] 我今晚陪你。[angry] 慢慢说。", true)
        assertFalse(loud.contains("[shouting]"))
        assertFalse(loud.contains("[angry]"))
        assertEquals("我今晚陪你。慢慢说。",
            VoicePerformance.plain(loud).filterNot(Char::isWhitespace))
        val erratic = "[excited] 好呀！[laughs] 现在你可以休息了，[shouting] 我们慢慢睡。"
        val gentle = VoicePerformance.sleepAudio(context, erratic, true)
        assertEquals(VoicePerformance.plain(erratic).filterNot(Char::isWhitespace),
            VoicePerformance.plain(gentle).filterNot(Char::isWhitespace))
        assertFalse(gentle.contains("[excited]"))
        assertFalse(gentle.contains("[laughs]"))
        assertFalse(gentle.contains("[shouting]"))
        assertTrue(gentle.startsWith("[slowly]"))
        val longStory = ("夜色渐渐安静了。你可以轻轻闭上眼睛。这里很安全。" +
            "把肩膀放松下来。剩下的事情留给明天。此刻只需要安心休息。")
        val sleepyAudio = VoicePerformance.sleepAudio(context, longStory, true)
        assertTrue(VoicePerformance.sleepAudio(context, longStory + longStory, true).contains("[long pause]"))
        assertTrue(VoicePerformance.sleepAudio(context, longStory + longStory, true).contains("[pause]"))
        assertTrue(sleepyAudio.contains("[slowly]"))
        assertTrue("短句较多的哄睡段落也要延续耳语", Regex("\\[whispers\\]").findAll(sleepyAudio).count() >= 2)
        assertFalse(sleepyAudio.contains("[inhales]"))
        assertTrue(sleepyAudio.contains("[slowly]"))
        assertEquals(longStory, VoicePerformance.plain(sleepyAudio).filterNot(Char::isWhitespace))
        prefs.edit().putString("eleven_tts_model", "eleven_flash_v2_5").commit()
        assertEquals(words, VoicePerformance.sleepAudio(context, words, true))
        assertEquals(VoicePerformance.plain(erratic), VoicePerformance.sleepAudio(context, erratic, true))
        assertFalse(VoicePerformance.sleepAudio(context, longStory, true).contains("[whispers]"))
        prefs.edit().putString("tts_provider", "system").commit()
    }

    @Test fun sleepWhispersAfterEachFullSentenceButNotCommasOrRepeatedPunctuation() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", 0)
        prefs.edit().putString("tts_provider", "elevenlabs")
            .putString("eleven_tts_model", "eleven_v4_turbo").commit()
        val words = "宝宝，别着急。今天慢慢来！轻轻呼吸，慢慢放松。再听一会儿，就好。"
        val output = VoicePerformance.sleepAudio(context, words, true)
        assertEquals(words, VoicePerformance.plain(output).filterNot(Char::isWhitespace))
        assertEquals(4, Regex("\\[whispers\\]").findAll(output).count())
        assertTrue(output.contains("别着急。 [whispers]"))
        assertTrue(output.contains("慢慢来！ [whispers]"))
        assertFalse(output.contains("宝宝， [whispers]"))
        assertFalse(output.contains("[whispers] [whispers]"))
        val emphatic = VoicePerformance.sleepAudio(context, "嘘？！没关系。慢慢放松。", true)
        assertEquals(3, Regex("\\[whispers\\]").findAll(emphatic).count())
        assertFalse(emphatic.contains("嘘？ [whispers]"))
        assertEquals("嘘？！没关系。慢慢放松。",
            VoicePerformance.plain(emphatic).filterNot(Char::isWhitespace))
        prefs.edit().putString("eleven_tts_model", "eleven_flash_v2_5").commit()
        assertEquals(words, VoicePerformance.sleepAudio(context, words, true))
        prefs.edit().putString("tts_provider", "system").commit()
    }

    @Test fun streamingNeverSplitsPunctuationInsideAnAudioDirection() {
        val stream = CallReplyStream()
        val first = "[hesitant, quietly! "
        assertTrue(stream.update(JSONObject().put("action", "reply").put("text", first).toString()).isEmpty())
        val text = "[hesitant, quietly! sighs] 我先想一想。[sneezes]"
        val chunks = stream.update(JSONObject().put("action", "reply").put("text", text).toString()) + stream.finish(text)
        assertEquals(text, chunks.joinToString(""))
        assertEquals("[hesitant, quietly! sighs] 我先想一想。", chunks.first())
        assertEquals("[sneezes]", chunks.last())
    }

    @Test fun pageTracksKeepEventsInOrderWithoutRepeatingThem() {
        val track = VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE, "你好。慢点。",
            "[inhales] [warmly] 你好。[sneezes] 慢点。[exhales]").speechText
        val first = VoicePerformance.slice(track, 0, 3)
        val second = VoicePerformance.slice(track, 3, 6)
        assertEquals("你好。", VoicePerformance.plain(first))
        assertEquals("慢点。", VoicePerformance.plain(second))
        assertTrue(first.contains("[inhales]"))
        assertFalse(first.contains("[sneezes]"))
        assertFalse(second.contains("[inhales]"))
        assertTrue(second.contains("[sneezes]"))
        assertTrue(second.contains("[exhales]"))
    }

    @Test fun meetingAudioCannotChangeDialogueOrSpeakActionProse() {
        val dialogue = VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE, "先等等。", "[gasps] 先等等。")
        assertEquals("先等等。", dialogue.text)
        assertEquals("[gasps] 先等等。", dialogue.speechText)
        assertEquals("先等等。", VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE,
            "先等等。", "[angry] 立刻滚开。").speechText)
        val action = VoicePerformance.meetingSegment(MeetingSegmentType.ACTION, "他打了个喷嚏。", "[sneezes] [inhales]")
        assertEquals("[sneezes] [inhales]", action.speechText)
        assertEquals("", VoicePerformance.meetingSegment(MeetingSegmentType.ACTION,
            "他打了个喷嚏。", "[sneezes] 他打了个喷嚏。").speechText)
        assertEquals("", VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE,
            "等等。", "[shouting] 等等。", user = true).speechText)
        assertFalse(listOf(action, dialogue).meetingTranscript().contains("["))
    }

    @Test fun meetingAudioTrackSurvivesSerializationAndOldRecordsStillLoad() {
        val now = Instant.parse("2026-10-08T04:00:00Z")
        val segment = MeetingSegment(MeetingSegmentType.ACTION, "他落下手掌。", "[slap sound]")
        val session = MeetingSession("audio-scene", listOf("role"), MeetingReality.DIGITAL_WORLD,
            "屋内", now, turns = listOf(MeetingTurn("turn", "role", "角色", segment.text, "", now, listOf(segment))))
        val restored = session.toJson().toMeeting()!!
        assertEquals(segment, restored.turns.single().segments.single())
        val legacy = session.toJson()
        legacy.getJSONArray("turns").getJSONObject(0).getJSONArray("segments").getJSONObject(0).remove("speechText")
        assertEquals("", legacy.toMeeting()!!.turns.single().segments.single().speechText)
    }

    @Test fun affectDeliveryHintProjectsLiveEmotionIntoVoiceWithoutFabricatingWhenEmpty() {
        val context = RuntimeEnvironment.getApplication()
        com.jiacimu.lulu.data.CharacterInnerLifeStore.initialize(context)
        val role = "voice-affect-sync-role"
        com.jiacimu.lulu.data.CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-11-30T14:00:00Z")
        assertEquals("", VoicePerformance.affectDeliveryHint(role, now))
        com.jiacimu.lulu.data.CharacterInnerLifeStore.observe(
            role, "voice-ev-1", "很雀跃",
            org.json.JSONObject().put("emotion", org.json.JSONObject()
                .put("feeling", "雀跃").put("cause", "收到好消息").put("strength", 3)
                .put("valence", 0.8).put("arousal", 0.7).put("restraint", "忍着没笑出声")),
            setOf("user"), now.minusSeconds(120),
        )
        val hint = VoicePerformance.affectDeliveryHint(role, now)
        assertTrue(hint.contains("【声音与当下心境一致】"))
        assertTrue(hint.contains("雀跃"))
        assertTrue(hint.contains("忍着没笑出声"))
        assertTrue(hint.contains("不朗读情绪名称"))
        com.jiacimu.lulu.data.CharacterInnerLifeStore.clear(role)
    }
}
