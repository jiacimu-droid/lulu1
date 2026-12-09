package com.jiacimu.lulu.ai

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.net.ssl.SSLHandshakeException
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class ModelPostTransportTest {
    @Test fun bridgeHeadersKeepLegacyPreloadAndNeverLabelBytesOrTokensAsMillis() {
        val legacy = "queue=0,preparation_ms=2120,first_text=49000," + "unrecognized_legacy_field=34567,".repeat(11)
        val timings = ModelPostTransport.bridgeTimings(legacy,
            "prep_first_text_ms=2000,reply_write_ms=1,reply_wait_after_write_ms=48999,reply_cached_tokens=123,body_bytes=225300")
        assertEquals(setOf(0L, 2120L, 49000L, 2000L, 1L, 48999L), timings.map { it.second }.toSet())
        assertTrue(ModelPostTransport.bridgeTimings("first_text=-1", "reply_write_ms=oops").isEmpty())
        assertTrue(ModelPostTransport.bridgeTimings("x".repeat(1025), null).isEmpty())
    }

    @Test fun shortRequestBudgetIncludesEntireResponseWaitWithoutReplayingBody() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        try {
            val started = System.nanoTime()
            val failure = runCatching {
                ModelPostTransport.execute(server.url("/chat").toString(), emptyMap(), "{}", 1_000) {
                    it.body?.string()
                }
            }.exceptionOrNull()
            assertTrue(failure is com.jiacimu.lulu.ai.ModelPostTransportException)
            assertEquals(1, server.requestCount)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000L)
        } finally { server.shutdown() }
    }

    @Test fun extractingMemoryHasTotalDeadlineEvenIfSseKeepsSendingData() {
        assertEquals(120_000, com.jiacimu.lulu.data.MEMORY_EXTRACTION_HTTP_DEADLINE_MILLIS)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("data: reasoning only\n".repeat(30))
                .throttleBody(20, 100, TimeUnit.MILLISECONDS))
            server.start()
            val failure = runCatching {
                ModelPostTransport.execute(server.url("/memory").toString(), emptyMap(), "{}", 600) {
                    it.body!!.string()
                }
            }.exceptionOrNull()
            assertTrue(failure is ModelPostTransportException)
            assertEquals(ModelPostTransport.Phase.READ_RESPONSE, (failure as ModelPostTransportException).phase)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun longThinkingModelsGetExtendedConnectUploadAndIdleBudgets() {
        // None of the three socket phases should inherit OkHttp's short defaults.
        assertEquals(120L, ModelPostTransport.REQUEST_CONNECT_TIMEOUT_SECONDS)
        assertEquals(180L, ModelPostTransport.REQUEST_WRITE_TIMEOUT_SECONDS)
        assertEquals(600_000, DEFAULT_MODEL_READ_TIMEOUT_MILLIS)
        // Do not clip a ten-minute private-chat SSE request back to five minutes.
        assertEquals(600_000, ModelPostTransport.normalizedReadTimeoutMillis(600_000))
        assertEquals(540_000, ModelPostTransport.normalizedReadTimeoutMillis(540_000))
        // Explicit shorter requests still have enough time to tolerate slow relays.
        assertEquals(120_000, ModelPostTransport.normalizedReadTimeoutMillis(30_000))
        // Still finite: a dead socket must eventually fail without replaying a paid POST.
        assertEquals(900_000, ModelPostTransport.normalizedReadTimeoutMillis(1_200_000))
    }

    @Test fun onePaidPostReportsActualConnectionUploadWaitAndReadWithoutAnotherRequest() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok").setBodyDelay(180, TimeUnit.MILLISECONDS))
            server.start()
            val measurements = mutableListOf<ModelPostTransport.Timing>()
            val text = ModelPostTransport.execute(
                server.url("/chat/completions").toString(), emptyMap(),
                "{\"model\":\"test\"}", 30_000, onTiming = { measurements += it },
            ) { it.body!!.string() }
            assertEquals("ok", text)
            assertEquals(1, server.requestCount)
            assertEquals(1, measurements.size)
            val t = measurements.single()
            assertEquals(200, t.statusCode)
            assertNotNull(t.connectMillis)
            assertNotNull(t.uploadMillis)
            assertNotNull(t.responseWaitMillis)
            assertNotNull(t.responseReadMillis)
            assertTrue(t.responseReadMillis!! >= 80L)
            assertTrue(t.stages().size >= 4)
        }
    }

    @Test fun explicit400StillReportsMeasuredRequestWithoutBlindRetry() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("wrong-model"))
            server.start()
            val measurements = mutableListOf<ModelPostTransport.Timing>()
            ModelPostTransport.execute(
                server.url("/chat/completions").toString(), emptyMap(), "{}", 30_000,
                onTiming = { measurements += it },
            ) { assertEquals(400, it.code); assertEquals("wrong-model", it.body!!.string()) }
            assertEquals(1, server.requestCount)
            assertEquals(400, measurements.single().statusCode)
        }
    }

    @Test fun utf8BodyUsesExactLengthAndOnePost() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
        try {
            val body = "{\"内容\":\"记忆\"}"
            assertEquals("ok", ModelPostTransport.execute(server.url("/").toString(),
                emptyMap(), body, 30_000) { it.body!!.string() })
            val request = server.takeRequest()
            assertEquals(body, request.body.readUtf8())
            assertEquals(body.toByteArray(Charsets.UTF_8).size.toString(), request.getHeader("Content-Length"))
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun cancelledDecoderReleasesItsSocketWithoutReposting(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            val job = launch(Dispatchers.IO) {
                ModelPostTransport.executeCancellable(server.url("/").toString(),
                    emptyMap(), "{}", 30_000) { it.body!!.string() }
            }
            try {
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                withTimeout(3_000L) { job.cancelAndJoin() }
                assertEquals(1, server.requestCount)
            } finally {
                job.cancel()
            }
        }
    }

    @Test fun authenticationRejectionRetainsProviderBodyWithoutReplaying() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401)
            .setBody("{\"error\":{\"message\":\"repair-auth-denied\"}}"))
        server.enqueue(MockResponse().setBody("must not retry"))
        server.start()
        try {
            ModelPostTransport.execute(server.url("/").toString(), emptyMap(), "{}", 30_000) {
                assertEquals(401, it.code)
                assertTrue(it.body!!.string().contains("repair-auth-denied"))
            }
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun ambiguous503DoesNotRetryOrCountAsSuccessfulGeneration() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503)
            .setBody("{\"error\":\"relay temporarily unavailable\"}"))
        server.enqueue(MockResponse().setBody("must not replay"))
        server.start()
        try {
            val body = "{\"model\":\"test\",\"messages\":[]}"
            val statusAndBody = ModelPostTransport.execute(
                server.url("/chat/completions").toString(),
                emptyMap(), body, 30_000,
            ) { response -> response.code to response.body!!.string() }
            assertEquals(503, statusAndBody.first)
            assertTrue(statusAndBody.second.contains("relay temporarily unavailable"))
            assertEquals(1, server.requestCount)
            assertEquals(body, server.takeRequest().body.readUtf8())
        } finally { server.shutdown() }
    }

    @Test fun redirectDoesNotReplayThePaidBodyAtAnotherEndpoint() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")))
        server.enqueue(MockResponse().setBody("must not redirect"))
        try {
            assertEquals(307, ModelPostTransport.execute(server.url("/").toString(),
                emptyMap(), "{}", 30_000) { it.code })
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun disconnectAfterAcceptedBodyDoesNotReplayChargeablePost() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("must not replay"))
        server.start()
        try {
            try {
                ModelPostTransport.execute(server.url("/chat/completions").toString(),
                    emptyMap(), "{\"model\":\"test\"}", 30_000) { it.body!!.string() }
                fail("Expected broken response")
            } catch (error: ModelPostTransportException) {
                assertEquals(ModelPostTransport.Phase.READ_RESPONSE, error.phase)
            }
            assertEquals(1, server.requestCount)
            assertEquals("{\"model\":\"test\"}", server.takeRequest().body.readUtf8())
        } finally { server.shutdown() }
    }

    @Test fun connectFailureIsNotReportedAsResponseReadTimeout() {
        val port = ServerSocket(0).use { it.localPort }
        try {
            ModelPostTransport.execute("http://127.0.0.1:$port/", emptyMap(), "{}", 30_000) { it.body!!.string() }
            fail("Expected connection failure")
        } catch (error: ModelPostTransportException) {
            assertEquals(ModelPostTransport.Phase.CONNECT, error.phase)
            assertTrue(error.diagnostic.contains("正文尚未发送"))
            assertTrue(error.diagnostic.contains("网络异常类型="))
        }
    }

    @Test fun transientConnectFailureRetriesOnlyBeforeBodyAndPreservesTheOriginalPost() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("recovered"))
        server.start()
        try {
            // First route is a closed HTTP proxy; the retry uses a valid direct
            // route. The provider receives exactly ONE body, not two paid POSTs.
            val unreachablePort = ServerSocket(0).use { it.localPort }
            val routes = AtomicInteger()
            val selector = object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> =
                    if (routes.incrementAndGet() == 1) listOf(
                        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", unreachablePort)),
                    ) else listOf(Proxy.NO_PROXY)

                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            }
            val testClient = OkHttpClient.Builder()
                .proxySelector(selector)
                .retryOnConnectionFailure(false)
                .build()
            val body = "{\"message\":\"连接恢复后还要收到这句\"}"
            val result = ModelPostTransport.execute(server.url("/chat").toString(),
                emptyMap(), body, 30_000, transportClient = testClient) { it.body!!.string() }
            assertEquals("recovered", result)
            assertEquals(2, routes.get())
            assertEquals(1, server.requestCount)
            assertEquals(body, server.takeRequest().body.readUtf8())
        } finally { server.shutdown() }
    }

    @Test fun unreachableFirstDnsAddressFallsBackWithoutASecondPaidPost() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("recovered through second IP"))
        // Bind to one address only: a connection to 127.0.0.2 cannot reach it.
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val attempts = AtomicInteger()
            val testClient = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        assertEquals("model-relay.test", hostname)
                        return listOf(
                            InetAddress.getByName("127.0.0.2"),
                            InetAddress.getByName("127.0.0.1"),
                        )
                    }
                })
                .eventListener(object : EventListener() {
                    override fun connectStart(
                        call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy,
                    ) { attempts.incrementAndGet() }
                })
                // The transport must opt into safe route failover even if the
                // caller's original client opted out.
                .retryOnConnectionFailure(false)
                .build()
            val url = server.url("/chat/completions").newBuilder()
                .host("model-relay.test").build().toString()
            val body = """{"message":"only one paid post"}"""
            val result = ModelPostTransport.execute(url, emptyMap(), body, 30_000,
                transportClient = testClient) { it.body!!.string() }
            assertEquals("recovered through second IP", result)
            assertTrue("Expected the unreachable route and its working fallback", attempts.get() >= 2)
            assertEquals(1, server.requestCount)
            assertEquals(body, server.takeRequest().body.readUtf8())
        } finally { server.shutdown() }
    }

    @Test fun onlyTransientPreBodyFailuresAreEligibleForRetry() {
        assertEquals(1, ModelPostTransport.PRE_BODY_CONNECT_RETRIES)
        assertTrue(ModelPostTransport.isRetryablePreBodyFailure(IOException("connection closed")))
        assertTrue(ModelPostTransport.isRetryablePreBodyFailure(SocketException("Connection reset")))
        assertTrue(ModelPostTransport.isRetryablePreBodyFailure(EOFException("EOF")))
        assertFalse(ModelPostTransport.isRetryablePreBodyFailure(UnknownHostException("bad host")))
        assertFalse(ModelPostTransport.isRetryablePreBodyFailure(
            SSLHandshakeException("untrusted certificate")))
        assertFalse(ModelPostTransport.isRetryablePreBodyFailure(ProtocolException("bad protocol")))
        assertFalse(ModelPostTransport.isRetryablePreBodyFailure(IOException("Canceled")))
        assertTrue(ModelPostTransportException(ModelPostTransport.Phase.CONNECT,
            IOException("connection closed"), 1).diagnostic.contains("已安全重连1次"))
    }

    @Test fun providerRequestIsNotBlockedByAnIndependentLocalPreflight() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("accepted"))
        server.start()
        try {
            // A loopback URL is a valid configured model gateway, not a VPN
            // policy violation. Only the real OkHttp request should connect.
            val result = ModelPostTransport.execute(server.url("/v1/chat").toString(),
                emptyMap(), "{\"text\":\"hello\"}", 30_000) { it.body!!.string() }
            assertEquals("accepted", result)
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }
}
