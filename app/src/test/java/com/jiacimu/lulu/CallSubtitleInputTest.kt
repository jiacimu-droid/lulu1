package com.jiacimu.lulu

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A muted real provider installs its callbacks but starts neither AudioRecord
 * nor a paid socket. Drive only the callbacks with synthetic recognition text. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CallSubtitleInputTest {
    @Suppress("UNCHECKED_CAST")
    @Test fun onlyTheCurrentInputMayReleaseItsPreviewOnErrorOrRetry() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_advanced_settings", 0)
        val session = LuluVoiceCallSession
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val state = field("mutableState").get(session) as MutableStateFlow<LuluVoiceCallState>
        val context = field("appContext")
        val provider = field("providerInput")
        val originalContext = context.get(session)
        val originalState = state.value
        assertNull(provider.get(session))
        fun callback(input: ProviderCallInput, name: String) =
            input.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(input)
        fun syntheticInput(): ProviderCallInput {
            // Never call resumeCapture: the store's mute bit is changed only to
            // model the eligibility check at the existing callback boundary.
            state.value = state.value.copy(microphoneMuted = true)
            session.retryListening()
            val input = provider.get(session) as ProviderCallInput
            assertTrue(input.usesServerVad)
            assertNull(input.javaClass.getDeclaredField("realtime").apply { isAccessible = true }.get(input))
            state.value = state.value.copy(microphoneMuted = false)
            return input
        }
        fun preview(input: ProviderCallInput, text: String) {
            (callback(input, "onSpeech") as () -> Unit)()
            (callback(input, "onPartial") as (String) -> Unit)(text)
            assertEquals(text, state.value.partialTranscript)
        }
        try {
            context.set(session, app)
            prefs.edit().putString("call_stt_mode", "elevenlabs")
                .putString("eleven_asr_model", CallVoiceConfiguration.SCRIBE_V3_LIVE).commit()
            state.value = LuluVoiceCallState(phase = CallPhase.Connected, conversationId = "private",
                characterName = "甲", callExperienceId = "test-caption")
            val first = syntheticInput()
            preview(first, "旧的半句")
            val failed = callback(first, "onError") as (String) -> Unit
            failed("模拟断线")
            assertEquals("", state.value.partialTranscript)
            assertEquals("已入库", videoCallCaption(state.value, "已入库"))
            val second = syntheticInput()
            assertEquals("", state.value.partialTranscript)
            preview(second, "现在这一句")
            (callback(second, "onReady") as () -> Unit)()
            failed("上条连接晚到的错误")
            assertEquals("现在这一句", state.value.partialTranscript)
            assertEquals("", state.value.errorMessage)
            (callback(second, "onCaptureFinished") as () -> Unit)()
            assertEquals("现在这一句", videoCallCaption(state.value, "已入库"))
            syntheticInput()
            assertEquals("", state.value.partialTranscript)
            assertEquals("新的正常播放", videoCallCaption(state.value.copy(
                speaking = true, playingTranscript = "新的正常播放"), "已入库"))
        } finally {
            (provider.get(session) as? ProviderCallInput)?.stop()
            provider.set(session, null)
            context.set(session, originalContext)
            state.value = originalState
        }
    }
}
