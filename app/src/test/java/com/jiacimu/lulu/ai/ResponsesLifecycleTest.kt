package com.jiacimu.lulu.ai

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.CharacterObservedMoment
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ResponsesLifecycleTest {
    private val usage = """{"input_tokens":90,"output_tokens":18,"input_tokens_details":{"cached_tokens":70},"output_tokens_details":{"reasoning_tokens":3}}"""
    private val draft = """{"action":"tool","tool":"sample","reply":"ok","privateMoment":{"innerThought":"private-fixture"}}"""
    private fun packet(status: String, text: String = draft) = JSONObject()
        .put("object", "response").put("status", status).put("output_text", text)
        .put("usage", JSONObject(usage)).put("error", JSONObject.NULL)
    private fun event(type: String, body: JSONObject) =
        "data: " + JSONObject().put("type", "response.$type").put("response", body) + "\n\n"
    private fun delta(value: String) =
        "data: " + JSONObject().put("type", "response.output_text.delta").put("delta", value) + "\n\n"

    private suspend fun attempt(
        raw: String, stream: Boolean, label: String, nativeClaude: Boolean = false,
        progress: ((String) -> Unit)? = null,
    ): Result<ModelReply> {
        val app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type",
            if (raw.startsWith("{")) "application/json" else "text/event-stream").setBody(raw))
        server.enqueue(MockResponse().setResponseCode(500)) // a spurious second POST must not hang the test
        server.start()
        try {
            val connection = ModelConnection(server.url(if (nativeClaude) "/v1/messages" else "/v1").toString(),
                "fixture", "test", "responses-$label", listOf("spare-fixture"))
            return CompanionModelGateway(ModelConnectionStore.create(app)).generate(
                "responses-fixture", "", "synthetic", label, "test",
                contextMode = CompanionContextMode.Isolated, connectionOverride = connection,
                streamResponse = stream, onStreamText = progress,
            ).also { assertEquals("No stream fallback, correction or key rotation", 1, server.requestCount) }
        } finally { server.shutdown() }
    }

    @Test fun explicitTerminalFailureCannotBecomeSpeechToolOrMomentInEitherTransport() = runBlocking {
        val failed = packet("failed").put("error", JSONObject().put("message", "secret-fixture"))
        val cut = packet("incomplete").put("incomplete_details", JSONObject().put("reason", "max_output_tokens"))
        for (stream in listOf(false, true)) {
            for ((name, raw) in listOf(
                "failed" to failed.toString(),
                "incomplete" to cut.toString(),
                "failed" to (delta(draft) + event("failed", failed) + "data: [DONE]\n\n"),
                "cancelled" to (delta(draft) + "event: response.cancelled\ndata: {}\n\n"),
                "incomplete" to (delta(draft) + event("incomplete", cut)),
                "incomplete" to event("completed", cut),
            )) {
                val label = "responses-block-$stream-$name"
                val error = attempt(raw, stream, label).exceptionOrNull()
                assertTrue("Expected terminal rejection, got $error", error is ResponsesTerminalFailure)
                error as ResponsesTerminalFailure
                assertEquals(name, error.state)
                assertTrue(isNonRetryableModelFailure(error))
                assertFalse(isDefinitelyRejectedModelRequest(error))
                assertFalse(shouldRetryWithoutStreaming(error))
                if (name == "incomplete") assertEquals("length", error.finishReason)
                if (name != "cancelled") assertEquals(ResponseTokenCounts(90, 18, 70, 3), error.tokens)
                val records = LuluRepositories.performance
                assertTrue(records.consoleRecords.first().none { it.requestSource == label })
                val diagnostic = records.errorRecords.first().first { it.source == label }.message
                assertFalse(diagnostic.contains("private-fixture"))
                assertFalse(diagnostic.contains("secret-fixture"))
                assertTrue(diagnostic.contains(if (name == "cancelled") "输入Token=未提供" else "输入Token=90"))
            }
        }
    }

    @Test fun streamProtocolErrorAfterADeltaStaysPrivateAndTerminal() = runBlocking {
        val raw = delta(draft) + """data: {"type":"error","error":{"message":"secret-fixture"}}""" + "\n\n"
        for (stream in listOf(false, true)) {
            val cause = attempt(raw, stream, "response-error-$stream").exceptionOrNull()
            assertTrue(cause is ResponsesTerminalFailure)
            assertFalse(cause!!.message.orEmpty().contains("secret-fixture"))
        }
    }

    @Test fun aTerminalSnapshotDoesNotRepeatAlreadyPublishedText() = runBlocking {
        val complete = "a repeated answer must not be presented twice".repeat(3)
        for (prefix in listOf("", delta(complete))) {
            val snapshots = mutableListOf<String>()
            val result = attempt(prefix + event("completed", packet("completed", complete)),
                true, "response-snapshot", progress = { snapshots.add(it) })
            assertEquals(complete, result.getOrThrow().text)
            assertEquals(listOf(complete), snapshots)
        }
    }

    @Test fun partialMayBePreviewedButCannotReachDelivery() = runBlocking {
        val previews = mutableListOf<String>()
        val result = attempt(delta(draft) + event("failed", packet("failed")), true,
            "responses-preview", progress = { previews.add(it) })
        assertTrue(previews.contains(draft))
        assertTrue(result.isFailure)
        assertNull(result.getOrNull()?.privateMoment)
    }

    @Test fun realUsageAndOnlyFinalVisibleTextAcrossActualAndUnexpectedSse() = runBlocking {
        val complete = packet("completed", "ok")
        val arr = JSONObject("""{"object":"response","status":"completed","error":null,"usage":$usage,"output":[{"type":"reasoning","text":"hidden"},{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""")
        for (stream in listOf(false, true)) {
            for ((i, raw) in listOf(complete.toString(), arr.toString(), event("completed", complete),
                delta("o") + event("completed", arr), delta("ok") + event("completed", complete)).withIndex()) {
                val label = "responses-ok-$stream-$i"
                val reply = attempt(raw, stream, label).getOrThrow()
                assertEquals("ok", reply.text)
                assertTrue(reply.cacheReported)
                assertEquals(listOf(90, 18, 70, 3),
                    listOf(reply.inputTokens, reply.outputTokens, reply.cachedTokens, reply.reasoningTokens))
                val record = LuluRepositories.performance.consoleRecords.first().first { it.requestSource == label }
                assertEquals(listOf(90L, 18L, 70L, 3L), listOf(record.reportedInputTokens,
                    record.reportedOutputTokens, record.cachedTokens, record.reportedReasoningTokens))
            }
        }
    }

    @Test fun metadataDistinguishesExplicitZeroFromAbsentWithoutEstimating() {
        val zero = JSONObject(usage.replace("90", "0").replace("18", "0").replace("70", "0").replace("3", "0"))
        assertEquals(ResponseTokenCounts(0, 0, 0, 0), ResponseTokenCounts.read(packet("completed").put("usage", zero)))
        assertEquals(ResponseTokenCounts(null, null, null, null), ResponseTokenCounts.read(JSONObject()))
        for (status in listOf("partial", "cancelled", "failed", "incomplete", "in_progress", "queued")) {
            val problem = runCatching { modelResponseObject(packet(status).toString()) }.exceptionOrNull()
            assertTrue(problem is ResponsesTerminalFailure)
        }
        assertTrue(runCatching {
            modelResponseObject(event("incomplete", packet("incomplete")
                .put("incomplete_details", JSONObject().put("reason", "content_filter"))))
        }.exceptionOrNull() is ResponsesTerminalFailure)
    }

    @Test fun legacyChatKeepsFinishAndTrailerWithoutTreatingNullAsTerminal() = runBlocking {
        val line = "data: " + """{"choices":[{"delta":{"content":${JSONObject.quote(draft)}},"finish_reason":null}],"error":null}""" + "\n\n"
        val trailer = "data: " + """{"usage":{"prompt_tokens":12,"completion_tokens":8,"prompt_tokens_details":{"cached_tokens":0}}}""" + "\n\n"
        for (stream in listOf(false, true)) {
            for (reason in listOf("stop", "length")) {
                val end = "data: " + """{"choices":[{"delta":{},"finish_reason":"$reason"}]}""" + "\n\n"
                val reply = attempt(line + end + event("failed", packet("failed")) + trailer, stream,
                    "responses-legacy-$stream-$reason").getOrThrow()
                assertEquals(reason, reply.finishReason)
                assertEquals(12, reply.inputTokens)
                assertEquals(8, reply.outputTokens)
                assertTrue(reply.cacheReported)
                assertEquals(0, reply.cachedTokens)
                val detached = CharacterObservedMoment.detach("responses-fixture", reply)
                assertEquals(reason == "stop", detached.privateMoment != null)
            }
            assertEquals("ok", attempt(delta("ok"), stream, "legacy-eof-$stream").getOrThrow().text)
        }
    }

    @Test fun nativeClaudeKeepsItsOwnBlocksAndCounters() = runBlocking {
        val message = """{"type":"message","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":17,"output_tokens":4}}"""
        val stream = """data: {"type":"message_start","message":{"usage":{"input_tokens":17}}}

data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}

data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}

data: {"type":"message_stop"}

"""
        for ((i, raw) in listOf(message, stream).withIndex()) {
            val reply = attempt(raw, i == 1, "legacy-claude-$i", nativeClaude = true).getOrThrow()
            assertEquals("ok", reply.text)
            assertEquals("end_turn", reply.finishReason)
            assertEquals(17, reply.inputTokens)
            assertEquals(4, reply.outputTokens)
        }
    }
}
