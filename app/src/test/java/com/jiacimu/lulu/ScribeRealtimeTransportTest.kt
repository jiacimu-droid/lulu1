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
