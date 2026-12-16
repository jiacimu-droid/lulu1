package com.jiacimu.lulu.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [28])
class PromptCaptureWireTest {
    private val target = OneShotPromptCapture.Target("role-fixture", "room-fixture")
    private val wrongRole = OneShotPromptCapture.Target("other-role", "room-fixture")
    private val wrongRoom = OneShotPromptCapture.Target("role-fixture", "other-room")
    private fun validMessage(role: String, body: String) = JSONObject().put("role", role).put("content", body)
    private fun sample() = JSONObject().put("model", "SHOULD_NOT_BE_CAPTURED_MODEL").put("messages", JSONArray()
        .put(validMessage("system", "本轮真实身份和工具说明\n换行必须保留"))
        .put(validMessage("user", "上一轮用户原话🕯"))
        .put(validMessage("assistant", "昨日角色的回话"))
        .put(JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "新发来的文字：纸鹤"))
            .put(JSONObject().put("type", "image_url").put("image_url",
                JSONObject().put("url", "data:image/png;base64,SHOULD_NOT_BE_CAPTURED_IMAGE"))))))

    private fun emit(body: JSONObject, attempt: PromptWireTextProjection.Attempt =
        PromptWireTextProjection.Attempt.FIRST_MAIN_UPLOAD): PromptWireTextProjection.Result =
        PromptWireTextProjection.project(body, PromptWireTextProjection.Protocol.OPENAI_MESSAGES, attempt)

    @Test fun flushedLocalPostProjectsActualWireTextAndOnlyFirstEligibleAttempt() = runBlocking {
        val timer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val capture = OneShotPromptCapture(timer, { it == target }, { 1L })
        val server = MockWebServer()
        server.start()
        try {
            assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
            assertNull(capture.ticket(target, 1, "after-arm", initialOwnerChat = true))
            assertTrue(capture.arm(target, 3, setOf("before-arm")))
            assertNull(capture.ticket(target, 3, "after-arm", initialOwnerChat = true))
            assertNull(capture.ticket(target, 4, "before-arm", initialOwnerChat = true))
            assertNull(capture.ticket(wrongRole, 4, "after-arm", initialOwnerChat = true))
            assertNull(capture.ticket(wrongRoom, 4, "after-arm", initialOwnerChat = true))
            assertNull(capture.ticket(target, 4, "after-arm", initialOwnerChat = false))
            assertNull(capture.ticket(target, 4, "after-arm", initialOwnerChat = true))
            capture.recordComposerOwnerMessage(checkNotNull(capture.composerOrigin(target)), "after-arm")
            val ticket = checkNotNull(capture.ticket(target, 4, "after-arm", initialOwnerChat = true))

            // First really written request gets captured even though the mock reply
            // fails; a second send is not silently swapped into the initial record.
            val body = sample()
            var projectionCount = 0
            server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
            assertEquals(503, ModelPostTransport.withBodyFlushedObserver(observed = {
                capture.onFlushed(ticket) {
                    projectionCount += 1
                    emit(body)
                }
            }) {
                ModelPostTransport.executeCancellable(server.url("/chat/completions?api_key=FAKE_URL_SECRET").toString(),
                    mapOf("Authorization" to "Bearer FAKE_HEADER_SECRET"), body.toString(), 1000) { it.code }
            })
            val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            val actualMessages = JSONObject(request.body.readUtf8()).getJSONArray("messages")
            val actualText = listOf(
                actualMessages.getJSONObject(0).getString("content"),
                actualMessages.getJSONObject(1).getString("content"),
                actualMessages.getJSONObject(2).getString("content"),
                actualMessages.getJSONObject(3).getJSONArray("content").getJSONObject(0).getString("text"),
            )
            val snapshot = checkNotNull(capture.localSnapshot(target))
            assertEquals(listOf("system", "user", "assistant", "user"), snapshot.parts.map { it.role })
            assertEquals(actualText, snapshot.parts.map { it.plainText })
            assertEquals(actualText.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }, snapshot.utf8Bytes)
            assertTrue(snapshot.omittedMedia)
            assertEquals(PromptWireTextProjection.Attempt.FIRST_MAIN_UPLOAD, snapshot.attempt)
            assertFalse(snapshot.toString().contains("新发来的文字"))
            assertFalse(snapshot.parts.joinToString { it.toString() }.contains("新发来的文字"))
            assertFalse(snapshot.parts.any { it.plainText.contains("SHOULD_NOT_BE_CAPTURED") || it.plainText.contains("FAKE_") })
            assertNull(capture.localSnapshot(wrongRole))
            assertNull(capture.localSnapshot(wrongRoom))

            val second = JSONObject().put("messages", JSONArray().put(validMessage("user", "精简重试")))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            ModelPostTransport.withBodyFlushedObserver(observed = {
                capture.onFlushed(ticket) {
                    projectionCount += 1
                    emit(second, PromptWireTextProjection.Attempt.REDUCED_RETRY_UPLOAD)
                }
            }) {
                ModelPostTransport.executeCancellable(server.url("/chat/completions").toString(),
                    emptyMap(), second.toString(), 1000) { it.code }
            }
            assertEquals(2, server.requestCount)
            assertEquals(1, projectionCount)
            assertSame(snapshot, capture.localSnapshot(target))
        } finally { server.shutdown(); timer.cancel() }
    }

    @Test fun bodyGuardDenialAndAnUnrelatedCallDoNotProduceACapture() = runBlocking {
        val timer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val capture = OneShotPromptCapture(timer, { it == target }, { 1L })
        val server = MockWebServer()
        server.start()
        try {
            assertTrue(capture.arm(target, 1, setOf("before-arm")))
            capture.recordComposerOwnerMessage(checkNotNull(capture.composerOrigin(target)), "after-arm")
            val ticket = checkNotNull(capture.ticket(target, 2, "after-arm", initialOwnerChat = true))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            ModelPostTransport.executeCancellable(server.url("/v1beta/decisions").toString(),
                emptyMap(), "{}", 1000) { it.code }
            assertEquals(OneShotPromptCapture.Status.Armed, capture.status.value)
            assertNull(capture.localSnapshot(target))
            val body = sample()
            val error = runCatching {
                ModelPostTransport.withBodyCheck(allowed = { false }) {
                    ModelPostTransport.withBodyFlushedObserver(observed = {
                        capture.onFlushed(ticket) { emit(body) }
                    }) {
                        ModelPostTransport.executeCancellable(server.url("/chat/completions").toString(),
                            emptyMap(), body.toString(), 1000) { it.code }
                    }
                }
            }.exceptionOrNull()
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertEquals(OneShotPromptCapture.Status.Armed, capture.status.value)
            assertNull(capture.localSnapshot(target))
        } finally { server.shutdown(); timer.cancel() }
    }

    @Test fun conservativeLimitsAndInlineSecretsNeverYieldPartialText() {
        val large = JSONObject().put("messages", JSONArray().put(validMessage("user", "纸".repeat(180000))))
        assertEquals(PromptWireTextProjection.Reject.TOO_LARGE,
            (emit(large) as PromptWireTextProjection.Result.Refused).cause)
        val secret = JSONObject().put("messages", JSONArray().put(validMessage("user",
            "oops https://example.invalid/?api_key=FAKE_0123456789_ABCDE")))
        assertEquals(PromptWireTextProjection.Reject.SENSITIVE_INLINE,
            (emit(secret) as PromptWireTextProjection.Result.Refused).cause)
        val unsupported = sample().put("tools", JSONArray().put(JSONObject().put("name", "futureTool")))
        assertEquals(PromptWireTextProjection.Reject.UNKNOWN_STRUCTURE,
            (emit(unsupported) as PromptWireTextProjection.Result.Refused).cause)
    }

    @Test fun nativeSystemRoleAndMediaExclusionKeepOrderedTextExact() {
        val body = JSONObject().put("system", "独立系统说明\n角色信息").put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "image").put("source", JSONObject().put("data", "FAKE_B64")))
                .put(JSONObject().put("type", "text").put("text", "附图文字"))
                .put(JSONObject().put("type", "text").put("text", "下一段")))))
        val ready = PromptWireTextProjection.project(body, PromptWireTextProjection.Protocol.ANTHROPIC_MESSAGES,
            PromptWireTextProjection.Attempt.FIRST_MAIN_UPLOAD) as PromptWireTextProjection.Result.Ready
        assertEquals(listOf("独立系统说明\n角色信息", "附图文字", "下一段"), ready.snapshot.parts.map { it.plainText })
        assertTrue(ready.snapshot.omittedMedia)
    }

    @Test fun lossOfVisibilityExpiryManualClearAndRearmInvalidateOldTickets() {
        val timer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var visible = true
        var now = 1L
        var epoch = 1L
        val capture = OneShotPromptCapture(timer, { it == target && visible }, { now }, ttlMillis = 2000L, visibilityEpoch = { epoch })
        try {
            assertTrue(capture.arm(target, 1, setOf("before-arm")))
            capture.recordComposerOwnerMessage(checkNotNull(capture.composerOrigin(target)), "after-arm")
            val queued = checkNotNull(capture.ticket(target, 2, "after-arm", initialOwnerChat = true))
            // Both app lifecycle transitions can happen before a collector gets
            // scheduled. An old ticket must not revive when visibility is true again.
            visible = false
            epoch++
            visible = true
            epoch++
            capture.onVisibilityChanged()
            var called = false
            capture.onFlushed(queued) { called = true; emit(sample()) }
            assertFalse(called)
            assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
            visible = true
            assertTrue(capture.arm(target, 2, setOf("before-arm")))
            assertFalse(capture.isEligible(queued))
            capture.recordComposerOwnerMessage(checkNotNull(capture.composerOrigin(target)), "after-arm")
            val second = checkNotNull(capture.ticket(target, 3, "after-arm", initialOwnerChat = true))
            capture.onFlushed(second) { emit(sample()) }
            assertNotNull(capture.localSnapshot(target))
            now += 2010
            capture.onVisibilityChanged()
            assertNull(capture.localSnapshot(target))
            assertTrue(capture.arm(target, 3, setOf("before-arm")))
            capture.clear()
            assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
            assertNull(capture.localSnapshot(target))
        } finally { timer.cancel() }
    }
}
