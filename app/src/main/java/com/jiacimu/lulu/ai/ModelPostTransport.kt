package com.jiacimu.lulu.ai

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** One chargeable POST through the system's configured network route.
 * Never open a separate "health probe" socket or reject VPN/system proxies before OkHttp.
 * One-shot body and disabled redirects prevent paid replays after upload begins.
 * OkHttp may fail over among DNS/proxy routes before writing the body; one fresh
 * outer attempt is allowed only when no request-body write has started. */
internal object ModelPostTransport {
    internal enum class Phase { CONNECT, WRITE_BODY, READ_RESPONSE }
    // OkHttp defaults writeTimeout to 10s even if model reasoning takes many minutes.
    // Large UTF-8/JSON posts can time out in the request-body flush itself;
    // allow a bounded slower upload without replaying an uncertain paid POST.
    internal const val REQUEST_CONNECT_TIMEOUT_SECONDS = 120L
    internal const val REQUEST_WRITE_TIMEOUT_SECONDS = 180L
    internal const val MIN_READ_TIMEOUT_MILLIS = 120_000
    internal const val MAX_READ_TIMEOUT_MILLIS = 900_000
    internal const val PRE_BODY_CONNECT_RETRIES = 1
    /** Respect long model-thinking waits while keeping socket-idle reads bounded. */
    internal fun normalizedReadTimeoutMillis(requested: Int): Int =
        requested.coerceIn(MIN_READ_TIMEOUT_MILLIS, MAX_READ_TIMEOUT_MILLIS)
    /** In-process timing of the SAME charged HTTP call, never a second network probe. */
    internal data class Timing(
        val connectMillis: Long?,
        val dnsMillis: Long?,
        val tlsMillis: Long?,
        val uploadMillis: Long?,
        val responseWaitMillis: Long?,
        val responseReadMillis: Long?,
        val statusCode: Int?,
        private val bridgeStages: List<Pair<String, Long>> = emptyList(),
    ) {
        fun stages(): List<Pair<String, Long>> = listOfNotNull(
            connectMillis?.let { "连接与建链（DNS/代理/TLS）" to it },
            dnsMillis?.let { "DNS解析" to it },
            tlsMillis?.let { "TLS握手" to it },
            uploadMillis?.let { "上传请求正文" to it },
            responseWaitMillis?.let { "等待响应头（中转站+模型）" to it },
            responseReadMillis?.let { "读取响应/流式输出" to it },
        ) + bridgeStages
    }

    private val bridgeTimingLabels = mapOf(
        "queue" to "中转·排队",
        "init" to "中转·CLI 启动初始化",
        "session" to "中转·会话创建",
        "configure" to "中转·模型会话配置",
        "preparation_ms" to "中转·长上下文预载（额外模型调用）",
        "first_text" to "中转·生成开始到首段正文",
        "generate" to "中转·生成请求至结束",
    )

    private val bridgePhaseLabels = mapOf(
        "prep_first_text_ms" to "中转·预载至首段正文",
        "prep_write_ms" to "中转·预载写入 CLI",
        "prep_effort_restore_ms" to "中转·恢复正式推理模式",
        "reply_write_ms" to "中转·正式请求写入 CLI",
        "reply_wait_after_write_ms" to "中转·写入后到首段正文",
    )

    internal fun bridgeTimings(legacy: String?, phases: String?): List<Pair<String, Long>> {
        fun parse(header: String?, labels: Map<String, String>): List<Pair<String, Long>> {
            if (header == null || header.length > 1_024) return emptyList()
            val millisByName = header.split(',').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            return labels.mapNotNull { (key, label) ->
                millisByName[key]?.toLongOrNull()?.takeIf { it >= 0L }?.let { label to it }
            }
        }
        return parse(legacy, bridgeTimingLabels) + parse(phases, bridgePhaseLabels)
    }

    internal fun acpReplyDiagnostics(phases: String?, input: String?, timing: String?):
        com.jiacimu.lulu.data.AcpReplyDiagnostics? {
        if (phases.isNullOrBlank() || phases.length > 1_024) return null
        fun fields(header: String?) = header.orEmpty().takeIf { it.length <= 1_024 }.orEmpty()
            .split(',').mapNotNull {
                val name = it.substringBefore('=')
                val number = it.substringAfter('=', "").toLongOrNull()?.takeIf { n -> n >= 0L }
                number?.let { n -> name to n }
            }.toMap()
        val actual = fields(phases)
        return com.jiacimu.lulu.data.AcpReplyDiagnostics(
            input = actual["reply_prompt_tokens"], output = actual["reply_completion_tokens"],
            cached = actual["reply_cached_tokens"], reasoning = actual["reply_reasoning_tokens"],
            total = actual["reply_total_tokens"], submittedBytes = fields(input)["selected_text_bytes"],
            reused = when (fields(timing)["session_reused"]) { 0L -> false; 1L -> true; else -> null },
            sessionReplies = actual["actor_session_replies"], sessionBytes = actual["actor_session_bytes"],
        )
    }

    internal fun acpReplyDiagnostics(response: Response): com.jiacimu.lulu.data.AcpReplyDiagnostics? {
        if (LocalModelRequestScheduler.laneKey(response.request.url.toString()) != "loopback:8765") return null
        return acpReplyDiagnostics(
            response.header("X-Lulu-Bridge-Phases"), response.header("X-Lulu-Bridge-Input"),
            response.header("X-Lulu-Bridge-Timing"),
        )
    }

    private fun readBridgeStages(response: Response): List<Pair<String, Long>> {
        if (LocalModelRequestScheduler.laneKey(response.request.url.toString()) == null) return emptyList()
        // Input bytes and provider token counters are not duration measurements.
        return bridgeTimings(response.header("X-Lulu-Bridge-Timing"), response.header("X-Lulu-Bridge-Phases"))
    }

    /** OkHttp event times are boundaries, not inferred from a model's token rate. */
    private class TimingListener(private val parent: EventListener) : EventListener() {
        private val start = System.nanoTime()
        private var bodyStart: Long? = null
        private var dnsStarted: Long? = null
        private var tlsStarted: Long? = null
        private var dnsAccumulated: Long = 0L
        private var tlsAccumulated: Long = 0L
        private var sawDns = false
        private var sawTls = false
        private var bodyEnd: Long? = null
        private var headersReady: Long? = null
        private var bridgeStages: List<Pair<String, Long>> = emptyList()
        override fun dnsStart(call: Call, domainName: String) {
            dnsStarted = System.nanoTime()
            sawDns = true
            parent.dnsStart(call, domainName)
        }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsStarted?.let { dnsAccumulated += (System.nanoTime() - it).coerceAtLeast(0L) }
            dnsStarted = null
            parent.dnsEnd(call, domainName, inetAddressList)
        }
        override fun secureConnectStart(call: Call) {
            tlsStarted = System.nanoTime()
            sawTls = true
            parent.secureConnectStart(call)
        }
        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            tlsStarted?.let { tlsAccumulated += (System.nanoTime() - it).coerceAtLeast(0L) }
            tlsStarted = null
            parent.secureConnectEnd(call, handshake)
        }
        override fun connectStart(call: Call, address: InetSocketAddress, proxy: Proxy) {
            parent.connectStart(call, address, proxy)
        }
        override fun requestBodyStart(call: Call) {
            bodyStart = System.nanoTime()
            parent.requestBodyStart(call)
        }
        override fun requestBodyEnd(call: Call, byteCount: Long) {
            bodyEnd = System.nanoTime()
            parent.requestBodyEnd(call, byteCount)
        }
        override fun responseHeadersEnd(call: Call, response: Response) {
            headersReady = System.nanoTime()
            bridgeStages = readBridgeStages(response)
            parent.responseHeadersEnd(call, response)
        }
        fun snapshot(statusCode: Int?): Timing {
            val end = System.nanoTime()
            fun between(a: Long?, b: Long?) =
                if (a != null && b != null) ((b - a).coerceAtLeast(0L) / 1_000_000L) else null
            return Timing(
                connectMillis = between(start, bodyStart ?: if (bodyEnd == null) end else null),
                dnsMillis = if (sawDns) ((dnsAccumulated +
                    (dnsStarted?.let { (end - it).coerceAtLeast(0L) } ?: 0L)) / 1_000_000L) else null,
                tlsMillis = if (sawTls) ((tlsAccumulated +
                    (tlsStarted?.let { (end - it).coerceAtLeast(0L) } ?: 0L)) / 1_000_000L) else null,
                uploadMillis = between(bodyStart, bodyEnd ?: if (bodyStart != null) end else null),
                responseWaitMillis = between(bodyEnd, headersReady ?: if (bodyEnd != null) end else null),
                responseReadMillis = between(headersReady, end),
                statusCode = statusCode,
                bridgeStages = bridgeStages,
            )
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(REQUEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(REQUEST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // Try alternate resolved IPs or proxy routes before any paid body is sent.
        // isOneShot() prevents OkHttp from replaying an upload/response wait.
        .retryOnConnectionFailure(true)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // A caller may narrow the upload on its own coroutine only. No global
    // interceptor or headers; each fallback checks before writing its own body.
    private class BodyCheck(val allowed: () -> Boolean) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<BodyCheck>
    }

    internal suspend fun <T> withBodyCheck(allowed: () -> Boolean, send: suspend () -> T): T =
        kotlinx.coroutines.withContext(BodyCheck(allowed)) { send() }

    private class BodyFlushedObserver(val observed: () -> Unit) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<BodyFlushedObserver>
    }

    /** An opt-in observer for this exact POST only, after bytes have been written and flushed.
     * This is not evidence that a server or the final model processed the request. */
    internal suspend fun <T> withBodyFlushedObserver(observed: () -> Unit, send: suspend () -> T): T =
        kotlinx.coroutines.withContext(BodyFlushedObserver(observed)) { send() }

    /** The gateway runs this on Dispatchers.IO. Cancellation closes the
     * socket immediately, including while a response body is still streaming. */
    internal suspend fun <T> executeCancellable(
        url: String,
        headers: Map<String, String>,
        body: String,
        readTimeoutMillis: Int,
        onTiming: ((Timing) -> Unit)? = null,
        onBodySize: ((Long) -> Unit)? = null,
        read: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val activeCall = java.util.concurrent.atomic.AtomicReference<Call>()
        continuation.invokeOnCancellation { activeCall.get()?.cancel() }
        val result = runCatching {
            executeObserved(url, headers, body, readTimeoutMillis, onCall = { call ->
                activeCall.set(call)
                if (!continuation.isActive) call.cancel()
            }, onTiming = onTiming, onBodySize = onBodySize,
                beforeBody = continuation.context[BodyCheck]?.allowed,
                onBodyFlushed = continuation.context[BodyFlushedObserver]?.observed, read = read)
        }
        if (continuation.isActive) continuation.resumeWith(result)
    }

    /** A fresh Call per attempt; never replay an upload or a response wait.
     * A proxy/VPN is part of the selected system route, not a reason to block it. */
    internal fun <T> execute(
        url: String,
        headers: Map<String, String>,
        body: String,
        readTimeoutMillis: Int,
        transportClient: OkHttpClient = client,
        onCall: (Call) -> Unit = {},
        onTiming: ((Timing) -> Unit)? = null,
        onBodySize: ((Long) -> Unit)? = null,
        beforeBody: (() -> Boolean)? = null,
        read: (Response) -> T,
    ): T = executeObserved(url, headers, body, readTimeoutMillis, transportClient,
        onCall, onTiming, onBodySize, beforeBody, read = read)

    private fun <T> executeObserved(
        url: String,
        headers: Map<String, String>,
        body: String,
        readTimeoutMillis: Int,
        transportClient: OkHttpClient = client,
        onCall: (Call) -> Unit = {},
        onTiming: ((Timing) -> Unit)? = null,
        onBodySize: ((Long) -> Unit)? = null,
        beforeBody: (() -> Boolean)? = null,
        onBodyFlushed: (() -> Unit)? = null,
        read: (Response) -> T,
    ): T {
        val bytes = body.toByteArray(Charsets.UTF_8)
        onBodySize?.invoke(bytes.size.toLong())
        var preBodyRetries = 0
        // Short interactive/optional routes use one absolute HTTP budget, including
        // connection, upload, response and a safe pre-body route retry. Long-form
        // generation retains its existing streaming read policy.
        val bounded = readTimeoutMillis in 1..120_000
        val deadlineNanos = if (bounded) System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis.toLong()) else Long.MAX_VALUE
        fun remainingMillis(): Long =
            if (!bounded) 0L else TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        while (true) {
            var phase = Phase.CONNECT
            // A new one-shot RequestBody for each safe attempt. Once writeTo
            // begins, the provider's billing status is uncertain: do not replay.
            val requestBody = object : RequestBody() {
                override fun contentType() = "application/json; charset=utf-8".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    if (beforeBody?.invoke() == false)
                        throw kotlinx.coroutines.CancellationException("主屏交付资格已变化")
                    phase = Phase.WRITE_BODY
                    sink.write(bytes)
                    sink.flush()
                    phase = Phase.READ_RESPONSE
                    // Diagnostics must never make an otherwise valid call fail or retry.
                    if (onBodyFlushed != null) runCatching { onBodyFlushed() }
                }
            }
            val request = Request.Builder().url(url).post(requestBody).apply {
                headers.forEach { (key, value) -> header(key, value) }
            }.build()
            var timingListener: TimingListener? = null
            var statusCode: Int? = null
            try {
                // newBuilder shares pools/dispatcher while each request has
                // its own read budget. Do not retry chargeable response failures.
                val remaining = remainingMillis()
                if (bounded && remaining <= 0L) throw SocketTimeoutException("请求总时限已到")
                val transport = transportClient.newBuilder()
                    .apply { if (bounded) callTimeout(remaining, TimeUnit.MILLISECONDS) }
                    .connectTimeout(REQUEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .writeTimeout(REQUEST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    // Keep route failover even when the caller supplies a custom client.
                    // RequestBody.isOneShot() still forbids replay after upload starts.
                    .retryOnConnectionFailure(true)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .readTimeout(normalizedReadTimeoutMillis(readTimeoutMillis).toLong(), TimeUnit.MILLISECONDS)
                    .eventListenerFactory { call ->
                        TimingListener(transportClient.eventListenerFactory.create(call)).also {
                            timingListener = it
                        }
                    }
                    .build()
                val call = transport.newCall(request)
                onCall(call)
                return call.execute().use { response ->
                    statusCode = response.code
                    phase = Phase.READ_RESPONSE
                    read(response)
                }
            } catch (error: IOException) {
                if (phase == Phase.CONNECT &&
                    preBodyRetries < PRE_BODY_CONNECT_RETRIES &&
                    (!bounded || remainingMillis() > 0L) &&
                    !Thread.currentThread().isInterrupted &&
                    isRetryablePreBodyFailure(error)) {
                    preBodyRetries++
                    continue
                }
                throw ModelPostTransportException(phase, error, preBodyRetries)
            } finally {
                // Even HTTP 4xx and ambiguous response failures keep their measured phases.
                timingListener?.let { listener ->
                    runCatching { onTiming?.invoke(listener.snapshot(statusCode)) }
                }
            }
        }
    }

    /** Certificate/configuration errors and cancellation should not be retried.
     * This is transport classification only, never an independent network probe. */
    internal fun isRetryablePreBodyFailure(error: IOException): Boolean {
        if (error.message.equals("Canceled", ignoreCase = true)) return false
        return when (error) {
            is SSLException, is UnknownHostException, is ProtocolException -> false
            is ConnectException, is SocketTimeoutException, is SocketException, is EOFException -> true
            else -> error.message?.let {
                it.contains("connection closed", ignoreCase = true) ||
                    it.contains("connection shutdown", ignoreCase = true)
            } == true
        }
    }

}

internal class ModelPostTransportException(
    val phase: ModelPostTransport.Phase,
    cause: IOException,
    val preBodyRetries: Int = 0,
) : IOException(cause.message ?: cause.javaClass.simpleName, cause) {
    val diagnostic: String get() = "；网络异常类型=${cause?.javaClass?.simpleName ?: "IOException"}" + when (phase) {
        ModelPostTransport.Phase.CONNECT ->
            if (preBodyRetries > 0)
                "；连接建立失败，请求正文尚未发送；已安全重连${preBodyRetries}次（每次均未发送正文），不再重试"
            else "；连接建立失败，请求正文尚未发送；未重试（非瞬时连接故障或重连不安全）"
        ModelPostTransport.Phase.WRITE_BODY ->
            "；发送请求正文时连接中断，服务端接收及生成结果未知；本次传输未重放"
        ModelPostTransport.Phase.READ_RESPONSE ->
            "；请求正文已发送，等待响应时连接中断或超时，服务端生成结果未知；本次传输未重放"
    }
}
