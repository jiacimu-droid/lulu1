package com.jiacimu.lulu

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class LuluVoiceCallReplyActivityTest {
    private fun generated() = MutableStateFlow(LuluVoiceCallState(
        phase = CallPhase.Connected, generatedTranscript = "合成中", characterName = "甲",
    ))

    @Test fun failedOpeningRetiresOnlyTheUnplayedPreview() {
        val state = generated()
        val audio = CallReplyAudioTail(state, { true }, { false })
        audio.allSubmitted()
        val errorState = state.value.copy(errorMessage = "发声失败", statusMessage = "声音播放失败",
            partialTranscript = "用户还在说", captionSourceRevision = 4L)
        state.value = errorState
        audio.settled(false)
        assertNull(state.value.replyActivity)
        assertEquals(errorState.copy(generatedTranscript = ""), state.value)
    }

    @Test fun inlineFailureWaitsForTheWholeSubmissionAndLaterSuccessStillDrainsIt() {
        val state = generated()
        var pending = false
        val audio = CallReplyAudioTail(state, { true }, { pending })
        audio.settled(false)
        assertEquals("合成中", state.value.generatedTranscript)
        pending = true
        audio.allSubmitted()
        assertEquals("合成中", state.value.generatedTranscript)
        pending = false
        audio.settled(true)
        assertNull(state.value.replyActivity)
    }

    @Test fun lastInlineFailureRetiresAtTheEndOfSubmission() {
        val state = generated()
        val audio = CallReplyAudioTail(state, { true }, { false })
        audio.settled(false)
        assertNotNull(state.value.replyActivity)
        audio.allSubmitted()
        assertNull(state.value.replyActivity)
    }

    @Test fun anotherTurnOrCallNeverLosesItsGeneratedText() {
        val state = generated()
        var current = true
        val previous = CallReplyAudioTail(state, { current }, { false })
        previous.allSubmitted()
        current = false
        state.value = state.value.copy(generatedTranscript = "下一轮")
        previous.settled(false)
        assertEquals("下一轮", state.value.generatedTranscript)
        val disconnected = CallReplyAudioTail(state, { true }, { false })
        disconnected.allSubmitted()
        state.value = state.value.copy(phase = CallPhase.Ended)
        disconnected.settled(false)
        assertEquals("下一轮", state.value.generatedTranscript)
    }

    @Test fun aSuccessOrWaitDoesNotImpersonateTheExistingDeliveryCallback() {
        val state = generated()
        val audio = CallReplyAudioTail(state, { true }, { false })
        val before = state.value
        audio.allSubmitted()
        assertSame(before, state.value)
        audio.settled(true)
        assertSame(before, state.value)
    }

    @Test fun incomingCallShowsActualReplyLifecycleAcrossVoiceAndVideo() {
        val incoming = LuluVoiceCallState(
            characterName = "角色甲", phase = CallPhase.Connected,
            opening = true, thinking = true,
        )
        assertEquals("角色甲正在回复…", incoming.replyActivity)
        assertEquals("回复已生成，正在准备语音…",
            incoming.copy(thinking = false, generatedTranscript = "已经生成").replyActivity)
        assertEquals("角色甲正在说话",
            incoming.copy(thinking = false, generatedTranscript = "已经生成",
                speaking = true).replyActivity)
        assertEquals("角色甲正在准备开场…",
            incoming.copy(thinking = false).replyActivity)
        assertNull(incoming.copy(phase = CallPhase.Ended).replyActivity)
    }

    @Test fun idleConnectedCallDoesNotPretendToBeTyping() {
        val idle = LuluVoiceCallState(characterName = "角色乙", phase = CallPhase.Connected)
        assertNull(idle.replyActivity)
        assertEquals("对方正在回复…", idle.copy(characterName = "", thinking = true).replyActivity)
    }
}
