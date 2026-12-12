package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CallContractsTest {
    @Test fun characterOpensFirstExceptForAnAlreadyRecognizedVoiceInvocation() {
        assertTrue(CallOpeningTurn.characterOpensFirst(""))
        assertTrue(CallOpeningTurn.characterOpensFirst("  "))
        assertFalse(CallOpeningTurn.characterOpensFirst("陪我聊会儿"))
    }

    @Test fun speechRecognitionOnlyUsesExplicitChoiceAndLegacyAutoMeansPhoneSystem() {
        assertEquals("elevenlabs", CallVoiceConfiguration.resolveSttEngine("elevenlabs"))
        assertEquals("local", CallVoiceConfiguration.resolveSttEngine("system"))
        assertEquals("groq", CallVoiceConfiguration.resolveSttEngine("groq"))
        assertEquals("minimax", CallVoiceConfiguration.resolveSttEngine("minimax"))
        assertEquals("local", CallVoiceConfiguration.normalizeSttMode("auto"))
        assertEquals("local", CallVoiceConfiguration.normalizeSttMode(null))
        assertEquals("local", CallVoiceConfiguration.resolveSttEngine("auto"))
        assertEquals("ElevenLabs Scribe", CallVoiceConfiguration.sttLabel("elevenlabs"))
        assertEquals("本地 Whisper（完全离线）", CallVoiceConfiguration.sttLabel("local"))
        assertEquals("local", CallVoiceConfiguration.normalizeSttMode("local"))
        assertEquals(LocalWhisperModels.Model.TINY, LocalWhisperModels.Model.from(null))
        assertEquals(LocalWhisperModels.Model.BASE, LocalWhisperModels.Model.from("base"))
        assertEquals(LocalWhisperModels.Model.TINY, LocalWhisperModels.Model.from("bad"))
        assertEquals("scribe_v2", CallVoiceConfiguration.elevenSttModel(null))
        assertEquals("scribe_v2", CallVoiceConfiguration.elevenSttModel("unknown"))
        assertEquals("scribe_v2", CallVoiceConfiguration.elevenSttModel("scribe_v2"))
        assertEquals("scribe_v2_realtime", CallVoiceConfiguration.elevenSttModel("scribe_v2_realtime"))
        assertEquals("scribe_v3", CallVoiceConfiguration.elevenSttModel("scribe_v3"))
        assertEquals("scribe_v3_live", CallVoiceConfiguration.elevenSttModel("scribe_v3_live"))
        assertEquals(4, CallVoiceConfiguration.elevenSttOptions.size)
        assertEquals("turn_prediction", CallVoiceConfiguration.realtimeCommitStrategy("scribe_v3_live"))
        assertEquals("vad", CallVoiceConfiguration.realtimeCommitStrategy("scribe_v2_realtime"))
    }
    @Test fun hotSwitchWaitsForRealUtteranceBoundaryWithoutRedial() {
        val now = 100_000L
        // Still recording or holding audio chunks means the old model owns the turn.
        assertFalse(CallVoiceConfiguration.canSwitchSttNow(true, false, false, 0L, now))
        assertFalse(CallVoiceConfiguration.canSwitchSttNow(false, true, false, 0L, now))
        assertFalse(CallVoiceConfiguration.canSwitchSttNow(false, false, true, 0L, now))
        assertFalse(CallVoiceConfiguration.canSwitchSttNow(false, false, false, now + 1L, now))
        assertTrue(CallVoiceConfiguration.canSwitchSttNow(false, false, false, now, now))
        assertTrue(CallVoiceConfiguration.canSwitchSttNow(false, false, false, 0L, now))
    }
    @Test fun elevenLabsUploadAndRealtimeUseDistinctPathsFromSettings() {
        assertEquals(CallVoiceConfiguration.ElevenInputPath.SEGMENTED_UPLOAD,
            CallVoiceConfiguration.elevenInputPath("elevenlabs", "scribe_v2"))
        assertEquals(CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME,
            CallVoiceConfiguration.elevenInputPath("elevenlabs", "scribe_v2_realtime"))
        assertEquals(CallVoiceConfiguration.ElevenInputPath.SEGMENTED_UPLOAD,
            CallVoiceConfiguration.elevenInputPath("elevenlabs", "scribe_v3"))
        assertEquals(CallVoiceConfiguration.ElevenInputPath.CONTINUOUS_REALTIME,
            CallVoiceConfiguration.elevenInputPath("elevenlabs", "scribe_v3_live"))
        assertEquals(CallVoiceConfiguration.ElevenInputPath.SEGMENTED_UPLOAD,
            CallVoiceConfiguration.elevenInputPath("elevenlabs", null))
        assertEquals(CallVoiceConfiguration.ElevenInputPath.OTHER,
            CallVoiceConfiguration.elevenInputPath("groq", "scribe_v2"))
    }
    @Test fun miniAsrKeepsRegionButDoesNotCarryTtsQueryOrPath() {
        assertEquals("https://api.minimaxi.com/v1/speech_to_text", CallVoiceConfiguration.miniAsrEndpoint("https://api.minimaxi.com/v1/t2a_v2?GroupId=123"))
        assertEquals("https://api.minimax.io/v1/speech_to_text", CallVoiceConfiguration.miniAsrEndpoint("https://api.minimax.io/v1/t2a_v2"))
    }
    @Test fun wavContainsActualPcmWithValidHeader() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = pcmWav(pcm)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4)))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12)))
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(40, b.getInt(4)); assertEquals(16000, b.getInt(24))
        assertEquals(4, b.getInt(40)); assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }
    @Test fun repeatingSameErrorHasNewIdAndOldDismissCannotHideIt() {
        val task = ChatReplyTaskManager.TaskContext("notice-test")
        task.reportError("余额不足")
        val old = ChatReplyTaskManager.state("notice-test").errorId
        task.reportError("余额不足")
        assertTrue(ChatReplyTaskManager.state("notice-test").errorId > old)
        ChatReplyTaskManager.clearError("notice-test", old)
        assertEquals("余额不足", ChatReplyTaskManager.state("notice-test").lastError)
    }
    @Test fun noticesExplainFailureAndHideCredentials() {
        assertTrue(chatErrorNotice("HTTP 402 insufficient balance").startsWith("账户余额或额度不足"))
        assertTrue(chatErrorNotice("no available channel").startsWith("没有可用模型渠道"))
        assertTrue(chatErrorNotice("HTTP 401 invalid api key").startsWith("账号密钥或访问权限不可用"))
        assertFalse(chatErrorNotice("Bearer secret-token sk-123456789abcdef").contains("secret-token"))
        assertFalse(chatErrorNotice("Bearer secret-token sk-123456789abcdef").contains("sk-123456789abcdef"))
    }
    @Test fun outputSelectionPrefersHeadsetsOverBuiltInSpeaker() {
        assertTrue(CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_USB_HEADSET) < CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertTrue(CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) < CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
    }
    @Test fun mediaPlaybackAlwaysKeepsHandsetMic() {
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC,
            CallAudioRoute.preferredMicrophoneType(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test fun mediaOutputNeverPrefersSco() {
        assertTrue(CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) < 100)
        assertEquals(100, CallAudioRoute.headsetPriority(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
    }

    @Test fun isolatedFillerRequiresAcousticEvidenceWithoutBlockingRealShortSpeech() {
        val evidence = RealtimeFillerEvidence()
        evidence.observe(ByteArray(3200), 100L)
        assertTrue(evidence.isUnsupportedFiller("嗯。", 100L))
        assertFalse(evidence.isUnsupportedFiller("我吃完了", 100L))
        val voiced = ByteArray(3200) { if (it % 2 == 0) 100 else 0 }
        evidence.observe(voiced, 200L)
        assertFalse(evidence.isUnsupportedFiller("嗯。", 200L))
        evidence.resetTurn()
        assertTrue(evidence.isUnsupportedFiller("嗯。", 201L))
    }

    @Test fun stalledRealtimePartialDoesNotEraseCommittedSpeech() {
        val state = ScribeRealtimeTranscriptState()
        state.commit("已经说完的话")
        state.acceptPartial("嗯。")
        assertEquals("已经说完的话", state.discardPartial())
        assertFalse(state.hasUncommittedPartial())
        assertEquals("已经说完的话", state.takeFinal())
    }

    @Test fun newMessagePreservesLongContactGapAndFutureDatesAreIgnored() {
        val now = java.time.Instant.parse("2026-10-07T12:00:00Z")
        val old = now.minus(java.time.Duration.ofDays(30))
        val text = com.jiacimu.lulu.data.CompanionContactClock.describe(listOf(old, now, now.plusSeconds(100)), now)
        assertTrue(text.contains("未联系30天"))
        assertTrue(text.contains("当前新消息不会抹掉"))
        assertTrue(com.jiacimu.lulu.data.CompanionContactClock.describe(listOf(now.plusSeconds(10)), now).contains("没有可核实"))
        assertFalse(com.jiacimu.lulu.data.CompanionContactClock.describe(listOf(now), now).contains("两轮之间未联系"))
    }

    @Test fun streamingSpeechNeverReadsToolArgsOrPrivateThoughtsAndDoesNotRepeat() {
        val stream = CallReplyStream()
        assertTrue(stream.update("{\"action\":\"tool\",\"tool\":\"create_alarm\",\"args\":{\"text\":\"已设置。\"}}").isEmpty())
        assertEquals(listOf("第一句已经来了。"), stream.update("{\"action\":\"reply\",\"text\":\"第一句已经来了。第二"))
        assertTrue(stream.update("{\"action\":\"reply\",\"text\":\"第一句已经来了。第二").isEmpty())
        assertEquals(listOf("第二句也来了。"), stream.update("{\"action\":\"reply\",\"text\":\"第一句已经来了。第二句也来了。\",\"innerThought\":\"不能读出来\"}"))
        assertTrue(stream.finish("第一句已经来了。第二句也来了。").isEmpty())
        assertTrue(stream.update("{\"action\":\"reply\",\"text\":\"迟到内容。\"}").isEmpty())
        assertNull(CallReplyStream.replyTextPrefix("{\"innerThought\":\"secret\",\"text\":\"不要念\"}"))
    }
    @Test fun streamingDecoderHandlesIncompleteEscapesAndFinalMismatch() {
        try { CallReplyStream().finish("{\"action\":\"tool\",\"args\":{}}"); fail("must not read raw envelope") } catch (_: IllegalStateException) {}
        val cancelled = CallReplyStream()
        cancelled.cancel()
        assertTrue(cancelled.isFinished)
        assertTrue(cancelled.update("{\"action\":\"reply\",\"text\":\"迟到的一句。\"}").isEmpty())
        val whitespace = CallReplyStream()
        whitespace.update("{\"action\":\"reply\",\"text\":\"  完整一句话。")
        assertTrue(whitespace.finish("  完整一句话。").isEmpty())
        assertEquals("你好", CallReplyStream.replyTextPrefix("{\"action\":\"reply\",\"text\":\"你好\\u4"))
        val stream = CallReplyStream()
        stream.update("{\"action\":\"reply\",\"text\":\"已经播放的话。")
        try { stream.finish("完全不同"); fail("must reject changed delivered prefix") } catch (_: IllegalStateException) {}
    }

    @Test fun closedReplyTextSurvivesDamagedOptionalMetadataWithoutReadingPrivateFields() {
        val raw = "{\"action\":\"reply\",\"text\":\"你刚才那声‘爸爸’喊得字正腔圆的，我总得留两秒。\",\"innerThought\":\"还没写完"
        val text = CallReplyStream.completeReplyText(raw)
        assertEquals("你刚才那声‘爸爸’喊得字正腔圆的，我总得留两秒。", text)
        val stream = CallReplyStream()
        val chunks = stream.update(raw) + stream.finish(requireNotNull(text))
        assertEquals(text, chunks.joinToString(""))
        assertFalse(chunks.joinToString("").contains("innerThought"))
        assertEquals(text, CallReplyStream.completeReplyText("```json\n$raw"))
        assertNull(CallReplyStream.completeReplyText("{\"action\":\"reply\",\"text\":\"正文也没写完"))
        assertNull(CallReplyStream.completeReplyText("{\"action\":\"tool\",\"text\":\"不得念工具参数\"}"))
        assertNull(CallReplyStream.completeReplyText("{\"innerThought\":\"秘密\",\"text\":\"不得念心声\"}"))
    }

    @Test fun expressivePhoneWaitsForWholeEmotionalTurnInsteadOfIndependentSentenceSynthesis() {
        val stream = CallReplyStream()
        val first = "[softly] 是我不对。"
        val complete = first + "[hesitant] 我当时应该先听你说完。"
        val envelope = "{\"action\":\"reply\",\"text\":\"" + first + "\"}"
        assertTrue(stream.updateForSpeech(envelope, wholeTurn = true).isEmpty())
        assertEquals(listOf(complete), stream.finishForSpeech(complete, wholeTurn = true))
        assertEquals("是我不对。 我当时应该先听你说完。", VoicePerformance.plain(complete))
        val incremental = CallReplyStream()
        assertEquals(listOf(first), incremental.updateForSpeech(envelope, wholeTurn = false))
        assertEquals(listOf("[hesitant] 我当时应该先听你说完。"),
            incremental.finishForSpeech(complete, wholeTurn = false))
    }

    @Test fun characterHangupNeedsValidatedDecisionAndFinishedAudio() {
        val gate = CallAutonomousHangupGate()
        assertFalse(gate.consumeWhenReady("call-a", 4L, true, false, false))
        gate.request("call-a", 4L)
        gate.markDelivered("call-a", 4L)
        assertFalse(gate.consumeWhenReady("call-a", 4L, true, true, false)) // model still generating
        assertFalse(gate.consumeWhenReady("call-a", 4L, true, false, true)) // goodbye still playing
        assertFalse(gate.consumeWhenReady("call-b", 4L, true, false, false)) // stale session
        assertFalse(gate.consumeWhenReady("call-a", 5L, true, false, false)) // interrupted turn
        assertTrue(gate.consumeWhenReady("call-a", 4L, true, false, false))
        assertFalse(gate.consumeWhenReady("call-a", 4L, true, false, false)) // consumed once
    }

    @Test fun autoHangupRequiresEverySpeechSegmentAndNeverSucceedsAfterMissingFinalLine() {
        val gate = CallAutonomousHangupGate()
        gate.request("call-a", 3L)
        gate.expectSpoken("call-a", 3L, "我听你说完了。那我挂了。")
        gate.markDelivered("call-a", 3L, "我听你说完了。")
        assertFalse(gate.consumeWhenReady("call-a", 3L, true, false, true))
        // First bubble was delivered but the intended farewell never played.
        assertFalse(gate.consumeWhenReady("call-a", 3L, true, false, false))

        val complete = CallAutonomousHangupGate()
        complete.request("call-b", 8L)
        complete.expectSpoken("call-b", 8L, "我听你说完了。那我挂了。")
        complete.markDelivered("call-b", 8L, "我听你说完了。")
        complete.markDelivered("call-b", 8L, "那我挂了。")
        assertTrue(complete.consumeWhenReady("call-b", 8L, true, false, false))
        assertFalse(complete.consumeWhenReady("call-b", 8L, true, false, false))
    }

    @Test fun interruptedOrEndedCallCannotCarryPendingHangupIntoNextCall() {
        val gate = CallAutonomousHangupGate()
        gate.request("first", 1L)
        gate.cancel()
        assertFalse(gate.consumeWhenReady("first", 1L, true, false, false))
        gate.request("first", 2L)
        assertFalse(gate.consumeWhenReady("first", 2L, false, false, false))
        assertFalse(gate.consumeWhenReady("first", 2L, true, false, false))
        gate.request("second", 3L)
        assertFalse(gate.consumeWhenReady("second", 3L, true, false, false)) // speech never played
        gate.request("second", 4L)
        gate.markDelivered("second", 4L)
        assertTrue(gate.consumeWhenReady("second", 4L, true, false, false))
    }

    @Test fun incomingAnswerDoesNotAckBeforeActualMatchingConnection() {
        val now = java.time.Instant.now()
        val invitation = com.jiacimu.lulu.data.ProactiveIncomingCall(
            "role", "conversation", "09:45 叫醒", now, now.plusSeconds(90), "task-1")
        val base = LuluVoiceCallState(conversationId = "conversation", characterId = "role",
            callExperienceId = "call-1", callStartedAt = now, incomingReason = invitation.reason,
            incomingCommitmentTaskId = invitation.commitmentTaskId,
            incomingAnswer = IncomingAnswer(invitation, "call-1", 0L))
        for (phase in listOf(CallPhase.Ready, CallPhase.Dialing, CallPhase.Ended, CallPhase.Idle)) {
            assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(
                invitation, invitation, base.copy(phase = phase)))
        }
        val connected = base.copy(phase = CallPhase.Connected)
        assertTrue(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation, connected))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(incomingAnswer = null)))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(incomingCommitmentTaskId = null)))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(incomingCommitmentTaskId = "another")))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(callExperienceId = "call-2")))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, null, connected))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(conversationId = "wrong")))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(callStartedAt = null)))
        assertFalse(IncomingCallAnswerPolicy.genuinelyConnected(invitation, invitation,
            connected.copy(callExperienceId = "")))
    }

    @Test fun wakeCallOpeningUsesNaturalSpeechButKeepsCallOpen() {
        assertTrue(CallOpeningTurn.isWakeCallReason("约定的叫醒时间到了"))
        assertTrue(CallOpeningTurn.isWakeCallReason("8点半叫我起床"))
        assertFalse(CallOpeningTurn.isWakeCallReason("我想跟你聊天"))
    }

    @Test fun everyNewCallOpensWithPersonalMotiveInsteadOfMicSetupInstructions() {
        val opening = CallOpeningTurn.prompt("想跟她分享今天发生的事")
        assertTrue(opening.contains("本通电话已经接通"))
        assertTrue(opening.contains("想跟她分享今天发生的事"))
        assertTrue(opening.contains("按本人性格、关系、来电动机"))
        assertTrue(opening.contains("无论谁拨打"))
        assertTrue(opening.contains("当前第一轮默认由你先开口"))
        assertTrue(opening.contains("这不是沉默事件"))
        assertFalse(opening.contains("她还没有开口"))
        assertTrue(CallOpeningTurn.incomingLineContract.contains("轮到你先开口"))
        assertTrue(CallOpeningTurn.incomingLineContract.contains("不要催她说话"))
        assertTrue(opening.contains("设备设置、接通与收音状态由电话界面提示"))
        assertFalse(opening.contains("顺带提一句"))
        assertFalse(opening.contains("麦克风"))
        // The line authored before calling is also an after-answer greeting,
        // not an instruction to diagnose a muted mic every time.
        assertTrue(CallOpeningTurn.incomingLineContract.contains("不把例行设备操作说明当成第一句话"))
        assertTrue(CallOpeningTurn.incomingLineContract.contains("主动问起"))
    }

    @Test fun callOpeningRunsOnceForBothCallDirectionsAndReconnectDoesNotRepeat() {
        val opening = CallOpeningTurn()
        assertFalse(opening.claim(""))
        assertTrue(opening.claim("outgoing"))
        assertFalse(opening.claim("outgoing"))
        assertTrue(opening.claim("incoming"))
        assertFalse(opening.claim("incoming"))
        assertTrue(CallOpeningTurn.prompt().contains("本通电话已经接通"))
        assertTrue(CallOpeningTurn.prompt("想聊昨天那本书").contains("想聊昨天那本书"))
        // A pre-dial call choice must describe the first audible, post-answer turn.
        assertTrue(CallOpeningTurn.incomingLineContract.contains("双方电话已接通"))
        assertTrue(CallOpeningTurn.incomingLineContract.contains("不是拨号前"))
        assertTrue(CallOpeningTurn.incomingLineContract.contains("以前真实发生的拒接"))
        assertTrue(CallOpeningTurn.prompt().contains("不要把此刻当作拨号"))
    }

}
