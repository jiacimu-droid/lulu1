package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL

/** Streamable HTTP transport for explicitly configured custom MCP servers. */
internal object LuluExternalMcp {
    private const val PREFS = "lulu_external_mcp_v1"
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * A same-device Termux MCP connection must not inherit a device HTTP
     * proxy that can send 127.0.0.1 away from Android's own loopback.
     * NO_PROXY applies ONLY to literal local HTTP loopback. Remote HTTPS
     * retains the normal network/proxy configuration.
     */
    private fun localLoopback(url: URL): Boolean =
        url.protocol.equals("http", ignoreCase = true) &&
            url.host.lowercase() in setOf("localhost", "127.0.0.1")

    private fun mcpConnection(url: URL): HttpURLConnection =
        (if (localLoopback(url)) url.openConnection(Proxy.NO_PROXY)
         else url.openConnection()) as HttpURLConnection

    private const val CUSTOM_SERVERS_KEY = "custom_mcp_servers_v2"
    private val retiredServices = setOf("xiaohongshu", "health")

    /** Retired legacy XHS/Health MCP remain disabled; custom developer/automation MCP servers are supported. */
    fun configured(context: Context, service: String): Boolean {
        if (service in retiredServices) return false
        return listCustomServers(context).any { it.optString("id") == service && it.optString("url").isNotBlank() }
    }

    fun hasCustomServers(context: Context): Boolean = listCustomServers(context).isNotEmpty()

    fun listCustomServers(context: Context): List<JSONObject> {
        val raw = prefs(context).getString(CUSTOM_SERVERS_KEY, "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .filter { it.optString("id").isNotBlank() && it.optString("id") !in retiredServices }
    }

    fun saveCustomServer(context: Context, id: String, url: String, token: String = "", allowWrite: Boolean = false): Boolean {
        val cleanId = id.trim().lowercase()
        require(cleanId.isNotBlank() && cleanId !in retiredServices) { "非法或已停用的 MCP 服务名：$cleanId" }
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("https://") || cleanUrl.startsWith("http://127.0.0.1") || cleanUrl.startsWith("http://localhost")) {
            "MCP 地址仅支持 HTTPS 或本机回环 http://127.0.0.1 / http://localhost"
        }
        val next = JSONArray()
        listCustomServers(context).filterNot { it.optString("id") == cleanId }.forEach(next::put)
        next.put(JSONObject().put("id", cleanId).put("url", cleanUrl).put("token", token.trim()).put("allowWrite", allowWrite))
        return prefs(context).edit().putString(CUSTOM_SERVERS_KEY, next.toString()).commit()
    }

    fun removeCustomServer(context: Context, id: String): Boolean {
        val cleanId = id.trim().lowercase()
        val next = JSONArray()
        listCustomServers(context).filterNot { it.optString("id") == cleanId }.forEach(next::put)
        return prefs(context).edit().putString(CUSTOM_SERVERS_KEY, next.toString()).commit()
    }

    /** Standards-compliant MCP JSON-RPC tools/list discovery for custom servers (e.g. Git/Filesystem/GitHub). */
    suspend fun discoverTools(context: Context, serverId: String): JSONObject = withContext(Dispatchers.IO) {
        val server = listCustomServers(context).firstOrNull { it.optString("id") == serverId.trim().lowercase() }
            ?: return@withContext JSONObject().put("success", false).put("status", "not_found").put("summary", "未配置 MCP 服务：$serverId")
        val url = server.optString("url")
        val token = server.optString("token")
        val init = send(url, token, null, JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "lulu-android").put("version", "2.0"))),
            timeoutMillis = 15_000)
        val session = init.second
        send(url, token, session, JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"),
            expectResponse = false, timeoutMillis = 8_000)
        val reply = send(url, token, session, JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"),
            timeoutMillis = 20_000).first
        val tools = reply.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
        JSONObject().put("success", true).put("status", "succeeded")
            .put("serverId", serverId).put("tools", tools).put("count", tools.length())
            .put("summary", "已发现 $serverId 的 ${tools.length()} 个 MCP 工具")
    }

    /** Execute a custom MCP tool with explicit write-permission gate. */
    suspend fun executeCustom(context: Context, args: JSONObject, userRequested: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val op = args.optString("op", "call").trim().lowercase()
        if (op == "list_servers") {
            val servers = JSONArray()
            listCustomServers(context).forEach { s ->
                servers.put(JSONObject().put("id", s.optString("id")).put("url", s.optString("url")).put("allowWrite", s.optBoolean("allowWrite")))
            }
            return@withContext JSONObject().put("success", true).put("status", "succeeded")
                .put("servers", servers).put("summary", "当前已配置 ${servers.length()} 个通用 MCP 服务")
        }
        val serverId = args.optString("serverId").trim().lowercase()
        if (op == "list_tools") return@withContext discoverTools(context, serverId)
        val server = listCustomServers(context).firstOrNull { it.optString("id") == serverId }
            ?: return@withContext JSONObject().put("success", false).put("status", "not_found").put("summary", "未配置 MCP 服务：$serverId")
        val toolName = args.optString("toolName").trim()
        if (toolName.isBlank()) return@withContext JSONObject().put("success", false).put("status", "invalid").put("summary", "缺少 toolName")
        val isWriteTool = Regex("write|edit|delete|remove|commit|push|create|update|apply|exec|run|shell", RegexOption.IGNORE_CASE).containsMatchIn(toolName)
        if (isWriteTool && (!server.optBoolean("allowWrite") || !userRequested)) {
            return@withContext JSONObject().put("success", false).put("status", "waiting_user")
                .put("summary", "写操作 MCP 工具 $serverId::$toolName 需要开启写入授权并由主人明确确认")
        }
        val url = server.optString("url")
        val token = server.optString("token")
        val toolArgs = args.optJSONObject("arguments") ?: JSONObject()
        val init = send(url, token, null, JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "lulu-android").put("version", "2.0"))),
            timeoutMillis = 15_000)
        val session = init.second
        send(url, token, session, JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"),
            expectResponse = false, timeoutMillis = 8_000)
        val reply = send(url, token, session, JSONObject()
            .put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", toolArgs)),
            timeoutMillis = 60_000).first
        val rpcErr = reply.optJSONObject("error")
        if (rpcErr != null) {
            return@withContext JSONObject().put("success", false).put("status", "failed")
                .put("summary", "MCP 调用失败：${rpcErr.optString("message")}")
        }
        val result = reply.optJSONObject("result") ?: JSONObject()
        val contentArr = result.optJSONArray("content") ?: JSONArray()
        val text = (0 until contentArr.length()).mapNotNull { contentArr.optJSONObject(it)?.optString("text") }.joinToString("\n").take(12_000)
        JSONObject().put("success", !result.optBoolean("isError")).put("status", if (result.optBoolean("isError")) "failed" else "succeeded")
            .put("serverId", serverId).put("toolName", toolName).put("content", text)
            .put("summary", text.take(240).ifBlank { "MCP 工具 $serverId::$toolName 执行完成" })
    }

    fun save(context: Context, service: String, url: String, token: String): Boolean =
        error("旧版 MCP 连接已停用；请使用 background_phone 打开真实已安装 App")

    /** Cancel old scheduled sync on every startup; never re-enqueue it. */
    fun scheduleHealth(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork("lulu-health-mcp-sync")
    }

    /** Historical API name only; all new health reads use real App observation. */
    suspend fun healthRead(context: Context, args: JSONObject): CompanionActionResult =
        error("旧版华为健康 MCP 已停用；请用 background_phone 打开华为运动健康 App")

    fun healthContext(context: Context): String = ""

    /** Return RPC result and optional MCP session ID, including SSE responses. */
    private fun send(url: String, token: String, session: String?, payload: JSONObject,
        expectResponse: Boolean = true, timeoutMillis: Int = 120_000): Pair<JSONObject, String?> {
        val endpointUrl = URL(url)
        val connection = mcpConnection(endpointUrl)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = minOf(10_000, timeoutMillis)
            connection.readTimeout = timeoutMillis
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json, text/event-stream")
            connection.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
            if (token.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer $token")
            if (!session.isNullOrBlank()) connection.setRequestProperty("Mcp-Session-Id", session)
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val message = runCatching { connection.errorStream?.bufferedReader()?.use { it.readText().take(200) } }.getOrNull()
                error("MCP HTTP $code ${if (code == 401 || code == 403) "（授权失败）" else (message ?: "").take(120)}")
            }
            val responseSession = connection.getHeaderField("Mcp-Session-Id") ?: session
            if (!expectResponse) return JSONObject() to responseSession
            val reader = connection.inputStream.bufferedReader(Charsets.UTF_8)
            val body = StringBuilder()
            val sse = connection.contentType.orEmpty().contains("text/event-stream", true)
            var rpc: JSONObject? = null
            reader.use { input ->
                while (true) {
                    val line = input.readLine() ?: break
                    if (sse) {
                        if (line.startsWith("data:")) {
                            val json = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull()
                            if (json?.has("id") == true) { rpc = json; break }
                        }
                    } else {
                        body.append(line)
                        if (body.length > 600_000) error("MCP 响应过大")
                    }
                }
            }
            (rpc ?: runCatching { JSONObject(body.toString()) }.getOrElse { error("MCP 返回无法解析") }) to responseSession
        } catch (error: SocketTimeoutException) {
            if (localLoopback(endpointUrl)) {
                throw IllegalStateException(
                    "本机 MCP 连接或响应超时。请用手机浏览器测试 127.0.0.1:${endpointUrl.port}/mcp，并排查 VPN/代理对本地回环的干扰",
                    error,
                )
            }
            throw error
        } finally { connection.disconnect() }
    }
}

/** Keep the old WorkManager class name to safely retire persisted jobs from prior APKs. */
internal class LuluHealthMcpSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = Result.success() // Never contact MCP.
}
