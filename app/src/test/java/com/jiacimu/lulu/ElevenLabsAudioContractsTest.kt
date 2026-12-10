package com.jiacimu.lulu

import android.content.Context
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ElevenLabsAudioContractsTest {
    @Test fun catalogOnlyOffersSpeechModelsAndDeduplicates() {
        val models = ElevenLabsModels.parseChoices("""[
          {"model_id":"eleven_flash_v2_5","can_do_text_to_speech":true},
          {"model_id":"scribe_v2","can_do_text_to_speech":false},
          {"model_id":"eleven_flash_v2_5","can_do_text_to_speech":true},
          {"model_id":"future_tts","name":"Future voice","can_do_text_to_speech":true}
        ]""")
        assertEquals(listOf("eleven_flash_v2_5", "future_tts"), models.map { it.second })
    }

    @Test fun voiceResolutionUsesExplicitRoleOrGlobalDefaultAndDiagnosticsRetainReason() {
        assertEquals("role", ElevenLabsSpeechDiagnostics.resolveVoice(" role ", "default"))
        assertEquals("default", ElevenLabsSpeechDiagnostics.resolveVoice(null, " default "))
        assertEquals("default", ElevenLabsSpeechDiagnostics.resolveVoice(" ", "default"))
        val error = ElevenLabsSpeechDiagnostics.failure(404,
            """{"detail":{"status":"voice_not_found","message":"missing abcdef123456 secret-key"}}""",
            "eleven_v3", "abcdef123456", "pcm_24000", "/v1/text-to-dialogue/stream",
            "phone_direct", "secret-key", "private speech")
        assertTrue(error.contains("404"))
        assertTrue(error.contains("voice_not_found"))
        assertTrue(error.contains("pcm_24000"))
        assertFalse(error.contains("secret-key"))
        assertFalse(error.contains("abcdef123456"))
    }

    @Test fun finalFrameWithoutAudioDoesNotProduceGarbagePcm() {
        assertNull(ElevenLabsDialogueStream.decodeAudio(org.json.JSONObject("""{"audio":null,"is_final":true}""")))
        assertNull(ElevenLabsDialogueStream.decodeAudio(org.json.JSONObject("""{"is_final":true}""")))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), ElevenLabsDialogueStream.decodeAudio(org.json.JSONObject("""{"audio":"AQIDBA=="}""")))
    }
    @Test fun longBedtimeAudioSplitsWithoutLosingWordsOrPerformanceTags() {
        val longBedtime = ("[slowly] 晚风轻轻吹过窗前，你可以安心闭上眼睛。夜晚很安静，我们慢慢讲下去。").repeat(50)
        val segments = ElevenLabsSpeechSegments.split(longBedtime)
        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.length <= 480 })
        assertTrue(segments.all { it.count { char -> char == '[' } == it.count { char -> char == ']' } })
        assertEquals(longBedtime.replace(Regex("\\s+"), ""),
            segments.joinToString("").replace(Regex("\\s+"), ""))
        assertEquals(listOf("你好。"), ElevenLabsSpeechSegments.split(" 你好。 "))
        assertTrue(ElevenLabsSpeechSegments.split("   ").isEmpty())
    }

    @Test fun audioSegmentationWorksEvenWithoutSentencePunctuation() {
        val source = "睡".repeat(1600)
        val segments = ElevenLabsSpeechSegments.split(source)
        assertEquals(source, segments.joinToString(""))
        assertTrue(segments.all { it.length <= 480 })
    }

    @Test fun currentModelsUseTheirSupportedTransportAndBody() {
        assertTrue(ElevenLabsModels.choices.any { it.second == "eleven_v4" })
        assertTrue(ElevenLabsModels.websocket("eleven_v4_turbo"))
        assertTrue(ElevenLabsModels.websocket("eleven_v3_conversational"))
        assertFalse(ElevenLabsModels.websocket("eleven_v4"))
        val dialogue = ElevenLabsModels.body("eleven_v4", "你好", "my-voice", .37f, .8f)
        assertEquals("/v1/text-to-dialogue/stream", ElevenLabsModels.httpPath("eleven_v4", "my-voice"))
        assertEquals("eleven_v4", dialogue.getString("model_id"))
        assertEquals("my-voice", dialogue.getJSONArray("inputs").getJSONObject(0).getString("voice_id"))
        assertFalse(dialogue.has("voice_settings"))
        val legacy = ElevenLabsModels.body("eleven_flash_v2_5", "你好", "my-voice", .37f, .8f)
        assertEquals("/v1/text-to-speech/my-voice/stream", ElevenLabsModels.httpPath("eleven_flash_v2_5", "my-voice"))
        assertEquals("你好", legacy.getString("text"))
        assertTrue(legacy.has("voice_settings"))
        assertFalse(legacy.has("inputs"))
    }
    @Test fun newCallOpensMicrophoneAndOutputSwitchNeverMutesIt() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.AUDIO_SERVICE) as AudioManager
        manager.isMicrophoneMute = true
        val route = CallAudioRoute(manager, { _, _ -> }, {})
        try {
            route.start()
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            // A phone call may not globally unmute another app or overwrite the
            // operating system's microphone privacy state. Muting belongs to the
            // recorder / WebRTC session, not AudioManager.isMicrophoneMute.
            assertTrue(manager.isMicrophoneMute)
            route.speaker(false)
            assertTrue(manager.isMicrophoneMute)
            route.speaker(true)
            assertTrue(manager.isMicrophoneMute)
            route.microphone(true)
            assertTrue(manager.isMicrophoneMute)
            route.microphone(false)
            assertTrue(manager.isMicrophoneMute)
        } finally { route.stop() }
        assertTrue(manager.isMicrophoneMute)
        assertNull(CallAudioRoute.preferredOutput)
    }
}
