package com.jiacimu.lulu

import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ScribeRealtimeTransportTest {
    @Test fun stalledPartialWithoutFinalReturnsToIdleWithoutError() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val partials = mutableListOf<String>()
        val turns = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var noSpeech = 0
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = { partials += it }, onText = { turns += it }, onError = { errors += it },
            onNoSpeech = { noSpeech++ }, socketFactory = wire)
        try {
            recognizer.start()
            wire.receive("partial_transcript", "暂时的字幕")
            pumpUntil { partials.isNotEmpty() }
            shadowOf(Looper.getMainLooper()).idleFor(9, TimeUnit.SECONDS)
            assertEquals(1, noSpeech)
            assertEquals("", partials.last())
            assertTrue(errors.isEmpty())
            assertTrue(turns.isEmpty())
            assertFalse(recognizer.hasPendingUtterance)
            wire.receive("committed_transcript", "下一句话")
            pumpUntil { turns.isNotEmpty() }
            assertEquals(listOf("下一句话"), turns)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun silentPcmDoesNotInventAnAcknowledgement() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        var starts = 0
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, { starts++ }, {},
            onPartial = { partials += it }, onText = { finals += it }, onError = { fail(it) }, socketFactory = wire)
        try {
            recognizer.start()
            recognizer.audioFrame(ByteArray(3200))
            wire.receive("partial_transcript", "嗯。")
            wire.receive("committed_transcript", "嗯。")
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            assertEquals(0, starts)
            assertTrue(partials.isEmpty())
            assertTrue(finals.isEmpty())
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun quietPcmReachesScribeAndOnlyCommittedSpeechCreatesATurn() {
        // Isolate the external socket, not the transport, PCM or transcript logic.
        // No native server reader can mask a failing protocol assertion during teardown.
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var starts = 0
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, { starts++ }, {},
            onPartial = { partials += it }, onText = { finals += it }, onError = { errors += it },
            socketFactory = wire)
        try {
            recognizer.start()
            // RMS=19, far below the old phone-side 195 gate.
            val quiet = ByteArray(3200) { if (it % 2 == 0) 19 else 0 }
            recognizer.audioFrame(quiet)
            assertEquals("scribe_v2_realtime", wire.request.url.queryParameter("model_id"))
            assertEquals("vad", wire.request.url.queryParameter("commit_strategy"))
            assertEquals("0.5", wire.request.url.queryParameter("vad_threshold"))
            assertEquals("200", wire.request.url.queryParameter("min_speech_duration_ms"))
            val packet = JSONObject(wire.packets.poll(5, TimeUnit.SECONDS)!!)
            assertArrayEquals(quiet, Base64.decode(packet.getString("audio_base_64"), Base64.NO_WRAP))
            assertFalse(packet.has("commit"))
            wire.receive("partial_transcript", "我还有句话")
            pumpUntil { partials.isNotEmpty() }
            assertEquals(1, starts)
            assertTrue(finals.isEmpty())
            wire.receive("partial_transcript", "")
            wire.receive("partial_transcript", "我还有句话")
            wire.receive("committed_transcript", "我还有句话")
            pumpUntil { finals.isNotEmpty() }
            assertEquals(listOf("我还有句话"), finals)
            assertEquals(2, starts) // No onset from repeated/empty keepalives.
            assertTrue(errors.isEmpty())
            recognizer.stop()
            assertTrue(wire.closed)
            wire.receive("committed_transcript", "已经结束通话后的旧事件")
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(listOf("我还有句话"), finals)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }
    @Test fun v3LiveRequestsTurnPredictionAndKeepsPartialsOutOfCharacterTurns() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            modelId = CallVoiceConfiguration.SCRIBE_V3_LIVE,
            onPartial = { partials += it }, onText = { finals += it }, onError = { fail(it) },
            socketFactory = wire)
        try {
            recognizer.start()
            assertEquals("scribe_v3_live", wire.request.url.queryParameter("model_id"))
            assertEquals("turn_prediction", wire.request.url.queryParameter("commit_strategy"))
            wire.receive("partial_transcript", "我说到一半")
            pumpUntil { partials.isNotEmpty() }
            assertTrue("Partial text is not a finished user turn", finals.isEmpty())
            wire.receive("committed_transcript", "我说到一半啦")
            pumpUntil { partials.any { it.contains("我说到一半啦") } }
            shadowOf(Looper.getMainLooper()).idleFor(900, TimeUnit.MILLISECONDS)
            assertEquals("v3 turn prediction should not wait for the older multi-second breath timer",
                listOf("我说到一半啦"), finals)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun breathingPauseBetweenCommittedPhrasesDoesNotStartTwoModelTurns() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val partials = mutableListOf<String>()
        val turns = mutableListOf<String>()
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = { partials += it }, onText = { turns += it }, onError = { fail(it) },
            socketFactory = wire)
        try {
            recognizer.start()
            wire.receive("committed_transcript", "我刚刚想起来还有一件事情")
            pumpUntil { partials.any { it.contains("还有一件事情") } }
            assertTrue("Waiting for continuation still belongs to the human turn",
                recognizer.hasPendingUtterance)
            // The old fixed 500ms delay would already have billed one LLM
            // request here; the speaker is only taking a short breath.
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertTrue("A breath is not a second user turn", turns.isEmpty())
            wire.receive("partial_transcript", "然后")
            pumpUntil { partials.any { it.endsWith("然后") } }
            wire.receive("committed_transcript", "然后我想再说两句")
            pumpUntil { turns.isNotEmpty() }
            assertEquals(listOf("我刚刚想起来还有一件事情然后我想再说两句"), turns)
            assertFalse("Submitted turn no longer blocks a new opening", recognizer.hasPendingUtterance)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun distinctRepeatedWordsAfterACompletedTurnRemainDistinct() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = {}, onText = { turns += it }, onError = { fail(it) },
            socketFactory = wire)
        try {
            recognizer.start()
            wire.receive("committed_transcript", "你好")
            pumpUntil { turns.size == 1 }
            wire.receive("committed_transcript", "你好")
            pumpUntil { turns.size == 2 }
            assertEquals(listOf("你好", "你好"), turns)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun muteCommitsTheLastAudioAndDoesNotDiscardLateServerSpeech() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var drained = false
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = {}, onText = { turns += it }, onError = { errors += it },
            socketFactory = wire)
        try {
            recognizer.start()
            recognizer.audioFrame(ByteArray(3_200) { if (it % 2 == 0) 11 else 0 })
            assertNotNull(wire.packets.poll(5, TimeUnit.SECONDS))
            // The user mutes BEFORE any partial arrived from Scribe.
            recognizer.finishCaptureOnMute { drained = true; recognizer.stop() }
            val finalPacket = JSONObject(wire.packets.poll(5, TimeUnit.SECONDS)!!)
            assertTrue(finalPacket.getBoolean("commit"))
            assertEquals(3_200, Base64.decode(
                finalPacket.getString("audio_base_64"), Base64.NO_WRAP).size)
            wire.receive("partial_transcript", "刚刚我说")
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
            assertTrue("Partial speech must not be sent to the character", turns.isEmpty())
            wire.receive("committed_transcript", "刚刚我说的这句话")
            pumpUntil { drained }
            assertEquals(listOf("刚刚我说的这句话"), turns)
            assertTrue(errors.isEmpty())
            assertTrue(wire.closed)
            wire.receive("committed_transcript", "不应重复提交")
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(1, turns.size)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun explicitMuteRecoversVisibleProvisionalWhenServerNeverCommits() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var recovered = 0
        var drained = false
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = {}, onText = { turns += it }, onError = { errors += it },
            onProvisionalMuteResult = { recovered++ },
            socketFactory = wire)
        try {
            recognizer.start()
            recognizer.audioFrame(ByteArray(3_200))
            assertNotNull(wire.packets.poll(5, TimeUnit.SECONDS))
            wire.receive("partial_transcript", "尚未确认")
            pumpUntil { recognizer.hasPendingUtterance }
            recognizer.finishCaptureOnMute { drained = true; recognizer.stop() }
            assertTrue(JSONObject(wire.packets.poll(5, TimeUnit.SECONDS)!!).getBoolean("commit"))
            // The server never returned committed_transcript. An explicit mute
            // may use already shown words; ordinary partials still cannot do so.
            pumpUntil { drained }
            assertEquals(listOf("尚未确认"), turns)
            assertEquals(1, recovered)
            assertTrue(errors.isEmpty())
            assertTrue(wire.closed)
            wire.receive("committed_transcript", "尚未确认")
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(1, turns.size)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun mutingAfterOneCommitKeepsTheStillProvisionalEnding() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val partials = mutableListOf<String>()
        var recovered = 0
        var drained = false
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = { partials += it }, onText = { turns += it }, onError = { fail(it) },
            onProvisionalMuteResult = { recovered++ }, socketFactory = wire)
        try {
            recognizer.start()
            recognizer.audioFrame(ByteArray(3_200))
            assertNotNull(wire.packets.poll(5, TimeUnit.SECONDS))
            wire.receive("committed_transcript", "先说这句")
            pumpUntil { recognizer.hasPendingUtterance }
            wire.receive("partial_transcript", "再说这句")
            pumpUntil { partials.any { it.contains("再说这句") } }
            recognizer.finishCaptureOnMute { drained = true; recognizer.stop() }
            assertTrue(JSONObject(wire.packets.poll(5, TimeUnit.SECONDS)!!).getBoolean("commit"))
            pumpUntil { drained }
            assertEquals(listOf("先说这句再说这句"), turns)
            assertEquals(1, recovered)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun serverFailureWhileMutedStillDeliversVisibleWords() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var drained = false
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = {}, onText = { turns += it }, onError = { errors += it },
            socketFactory = wire)
        try {
            recognizer.start()
            recognizer.audioFrame(ByteArray(3_200))
            assertNotNull(wire.packets.poll(5, TimeUnit.SECONDS))
            wire.receive("partial_transcript", "断网前已经显示的内容")
            pumpUntil { recognizer.hasPendingUtterance }
            recognizer.finishCaptureOnMute { drained = true; recognizer.stop() }
            wire.listener.onFailure(wire, java.io.IOException("offline"), null)
            pumpUntil { drained }
            assertEquals(listOf("断网前已经显示的内容"), turns)
            assertTrue(errors.isEmpty())
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun stalledV3PartialRequestsManualServerCommitWithoutPrematureModelTurn() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            modelId = CallVoiceConfiguration.SCRIBE_V3_LIVE,
            onPartial = {}, onText = { turns += it }, onError = { fail(it) },
            socketFactory = wire)
        try {
            recognizer.start()
            wire.receive("partial_transcript", "字幕先到了")
            pumpUntil { recognizer.hasPendingUtterance }
            wire.receive("partial_transcript", "字幕先到了") // Keepalive is not new speech.
            shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
            var flush: JSONObject? = null
            repeat(4) {
                val packet = wire.packets.poll(1, TimeUnit.SECONDS) ?: return@repeat
                val candidate = JSONObject(packet)
                if (candidate.optBoolean("commit")) flush = candidate
            }
            assertNotNull("Stalled v3 partial should request a server commit", flush)
            assertTrue("Client may not send partial words to character", turns.isEmpty())
            wire.receive("committed_transcript", "字幕先到了")
            pumpUntil { turns.isNotEmpty() }
            assertEquals(listOf("字幕先到了"), turns)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun stalledV2PartialRequestsManualServerCommitWithoutPrematureModelTurn() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val turns = mutableListOf<String>()
        val recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            modelId = CallVoiceConfiguration.SCRIBE_V2_REALTIME,
            onPartial = {}, onText = { turns += it }, onError = { fail(it) },
            socketFactory = wire)
        try {
            recognizer.start()
            wire.receive("partial_transcript", "字幕先到了")
            pumpUntil { recognizer.hasPendingUtterance }
            wire.receive("partial_transcript", "字幕先到了") // Keepalive is not new speech.
            shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
            var flush: JSONObject? = null
            repeat(4) {
                val packet = wire.packets.poll(1, TimeUnit.SECONDS) ?: return@repeat
                val candidate = JSONObject(packet)
                if (candidate.optBoolean("commit")) flush = candidate
            }
            assertNotNull("Stalled v2 partial should request a server commit", flush)
            assertTrue("Client may not send partial words to character", turns.isEmpty())
            wire.receive("committed_transcript", "字幕先到了")
            pumpUntil { turns.isNotEmpty() }
            assertEquals(listOf("字幕先到了"), turns)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    @Test fun remoteCloseDeliversTerminalCaptureReleaseExactlyOnce() {
        val wire = FakeWire()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var releases = 0
        var terminalErrors = 0
        val capture = RealtimeCaptureOwner<ElevenLabsRealtimeStt> { releases++ }
        lateinit var recognizer: ElevenLabsRealtimeStt
        recognizer = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {},
            onPartial = {}, onText = {}, onError = { fail("not a recoverable speech error: $it") },
            onTerminalFailure = {
                assertTrue(capture.release(recognizer))
                terminalErrors++
            }, socketFactory = wire)
        try {
            capture.claim(recognizer)
            recognizer.start()
            wire.listener.onClosed(wire, 1011, "gone")
            // A late duplicate transport failure cannot double-release.
            wire.listener.onFailure(wire, java.io.IOException("gone"), null)
            pumpUntil { terminalErrors == 1 }
            assertEquals(1, releases)
            assertTrue(wire.closed)
        } finally {
            recognizer.stop()
            scope.cancel()
        }
    }

    private data class Heard(val text: String, val note: String?, val preserve: Boolean, val followed: Boolean)

    /** Real transport timers and fake sockets; no microphone, service, or network. */
    private class PairCall(val model: String = CallVoiceConfiguration.SCRIBE_V3_LIVE) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val heard = mutableListOf<Heard>()
        val sockets = mutableListOf<ElevenLabsRealtimeStt>()
        var callId = 1
        var generation = 1
        var liveAllowed = true
        val turns = ScribeTurnDelivery(scope, { callId == 1 && generation == 1 }, { liveAllowed },
            { it == "回声" }, { liveAllowed = false },
            { text, note, preserve, followed -> heard += Heard(text, note, preserve, followed) })

        fun advance(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

        inner class Mic(val note: String) {
            val wire = FakeWire()
            val source = turns.open()
            val stt = ElevenLabsRealtimeStt(scope, "test-key", { true }, {}, {}, modelId = model,
                onPartial = source::preview, onText = { source.submit(it, note) },
                onError = {}, socketFactory = wire)
            init {
                liveAllowed = true
                sockets += stt
                stt.start()
                stt.audioFrame(ByteArray(3_200) { 11 })
                advance()
            }
            fun partial(text: String) { wire.receive("partial_transcript", text); advance() }
            fun commit(text: String) { wire.receive("committed_transcript", text); advance() }
            fun mute(allowed: Boolean = true) {
                source.freeze(allowed, stt.hasPendingUtterance, "已关闭$note")
                stt.finishCaptureOnMute { stt.stop(); source.close() }
            }
        }

        override fun close() { turns.stop(); sockets.forEach { it.stop() }; scope.cancel() }
    }

    @Test fun immediateReopenAdmitsBothSocketsInOrderWithoutStealingLiveStateOrAcoustics() {
        for (model in listOf(CallVoiceConfiguration.SCRIBE_V3_LIVE, CallVoiceConfiguration.SCRIBE_V2_REALTIME)) {
            for (gap in listOf(40L, 500L, 850L)) PairCall(model).use { c ->
                val a = c.Mic("A")
                a.partial("去公园散步")
                a.mute()
                val b = c.Mic("B")
                a.commit("去公园散步")
                c.advance(gap)
                b.commit("再去吃晚饭")
                val v3 = model == CallVoiceConfiguration.SCRIBE_V3_LIVE
                val bReady = if (v3) 400L else 1_600L
                c.advance(maxOf(650L - gap, bReady))
                assertEquals(listOf(Heard("去公园散步", "已关闭A", true, gap + bReady < 650L),
                    Heard("再去吃晚饭", "B", false, false)), c.heard)
                assertFalse(c.turns.hasWaitingText)
            }
        }
    }

    @Test fun oldDisconnectCannotConsumeLiveAuthorizationAndSameWordsAreNotDuplicates() {
        PairCall().use { c ->
            val a = c.Mic("A")
            a.partial("就这样")
            a.mute()
            val b = c.Mic("B")
            b.commit("就这样")
            c.advance(25)
            a.wire.listener.onClosed(a.wire, 1006, "fake")
            c.advance(1)
            assertEquals(listOf(Heard("就这样", "已关闭A", true, false)), c.heard)
            assertTrue(c.liveAllowed)
            c.advance(374)
            assertEquals(listOf("就这样", "就这样"), c.heard.map { it.text })
        }
    }

    @Test fun oldPcmAloneNeverDelaysLiveTextAndLateWordsCarrySeparateChronology() {
        for (late in listOf(false, true)) PairCall().use { c ->
            val a = c.Mic("A")
            a.mute()
            val b = c.Mic("B")
            b.commit("再去吃晚饭")
            c.advance(400)
            assertEquals(listOf(Heard("再去吃晚饭", "B", false, false)), c.heard)
            c.advance(2_000)
            if (late) a.commit("去公园散步")
            c.advance(5_000)
            assertEquals(if (late) 2 else 1, c.heard.size)
            if (late) {
                assertEquals("去公园散步", c.heard.last().text)
                assertTrue(c.heard.last().note.orEmpty().startsWith("已关闭A\n【转写时序"))
                assertTrue(c.heard.last().preserve)
            }
        }
    }

    @Test fun unauthorizedOrEchoingPartialCannotBlockOrBorrowTheNewMicrophone() {
        for (old in listOf("未授权语音", "回声", "（音乐）")) PairCall().use { c ->
            val a = c.Mic("A")
            a.partial(old)
            a.mute(allowed = old != "未授权语音")
            val b = c.Mic("B")
            b.commit("再去吃晚饭")
            c.advance(400)
            assertEquals(listOf("再去吃晚饭"), c.heard.map { it.text })
            c.advance(4_000)
            assertEquals(1, c.heard.size)
        }
    }

    @Test fun partialWindowsOverlapAndQueuedFinalCannotEraseAnEvenNewerPreview() {
        PairCall().use { c ->
            repeat(3) {
                c.Mic("旧$it").apply { partial("第${it}段话"); mute() }
                c.advance(20)
            }
            val b = c.Mic("B")
            b.commit("另一段话")
            c.advance(400)
            assertTrue(c.turns.hasWaitingText)
            b.partial("仍然在说")
            c.advance(3_080)
            assertEquals(listOf("第0段话", "第1段话", "第2段话", "另一段话"), c.heard.map { it.text })
            assertTrue(c.heard.last().preserve)
        }
    }

    @Test fun staleCallOrEngineCannotDeliverAnOldTailOrQueuedNewFinal() {
        for (replace in 0..2) PairCall().use { c ->
            val a = c.Mic("A")
            a.partial("去公园散步")
            a.mute()
            c.Mic("B").commit("再去吃晚饭")
            c.advance(400)
            assertTrue(c.turns.hasWaitingText)
            when (replace) {
                0 -> c.callId++
                1 -> c.generation++
                else -> c.close()
            }
            c.advance(7_100)
            assertTrue(c.heard.isEmpty())
            assertFalse(c.turns.hasWaitingText)
        }
    }

    @Test fun serverExtendingPartialCannotExtendTheOriginalOrderingDeadline() {
        PairCall().use { c ->
            val a = c.Mic("A")
            a.partial("去公园")
            a.mute()
            c.Mic("B").commit("再去吃晚饭")
            c.advance(3_000)
            assertTrue(c.heard.isEmpty())
            a.partial("去公园散步")
            c.advance(500)
            assertEquals(listOf("再去吃晚饭"), c.heard.map { it.text })
            a.commit("去公园散步")
            c.advance(650)
            assertEquals(listOf("再去吃晚饭", "去公园散步"), c.heard.map { it.text })
            assertTrue(c.heard.last().note.orEmpty().contains("转写时序"))
        }
    }

    @Test fun oldFailureUnblocksAnAlreadyValidatedFinalAndDoesNotRescueDeniedLiveSpeech() {
        for (allowB in listOf(false, true)) PairCall().use { c ->
            val a = c.Mic("A")
            a.partial("去公园散步")
            a.mute()
            val b = c.Mic("B")
            c.liveAllowed = allowB
            b.commit("再去吃晚饭")
            c.advance(450)
            assertTrue(c.heard.isEmpty())
            a.wire.listener.onClosed(a.wire, 1006, "fake")
            c.advance()
            val expected = if (allowB) listOf("去公园散步", "再去吃晚饭") else listOf("去公园散步")
            assertEquals(expected, c.heard.map { it.text })
            assertFalse(c.turns.hasWaitingText)
        }
    }

    private class FakeWire : WebSocket.Factory, WebSocket {
        lateinit var request: Request
        lateinit var listener: WebSocketListener
        val packets = LinkedBlockingQueue<String>()
        var closed = false
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.request = request
            this.listener = listener
            listener.onOpen(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            return this
        }
        fun receive(kind: String, text: String) = listener.onMessage(this,
            JSONObject().put("message_type", kind).put("text", text).toString())
        override fun request(): Request = request
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = !closed && packets.offer(text)
        override fun send(bytes: ByteString): Boolean = false
        override fun close(code: Int, reason: String?): Boolean { closed = true; return true }
        override fun cancel() { closed = true }
    }
    private fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Expected realtime callback did not arrive", condition())
    }
}
