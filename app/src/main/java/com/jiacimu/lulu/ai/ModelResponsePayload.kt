package com.jiacimu.lulu.ai

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener


/** Diagnose a billed-but-unreadable reply from transport metadata only.
 * Never include private reasoning, prompt text, refusal details or provider raw bodies. */
internal fun modelEmptyOutputDiagnostic(
    source: String,
    finishReason: String?,
    outputTokens: Int?,
    reasoningTokens: Int?,
    reasoningFieldSeen: Boolean,
    refusalFieldSeen: Boolean = false,
    transportState: String = "",
): String {
    // Relay-provided stop reasons are untrusted: keep only short protocol identifiers.
    val reason = finishReason?.trim()?.takeIf {
        it.matches(Regex("[A-Za-z0-9_.-]{1,64}"))
    }
    val category = when (reason?.lowercase()) {
        "content_filter", "content_blocked", "prohibited_content", "safety", "blocked" ->
            "上游标记内容过滤，正文可能被拦截"
        "length", "max_tokens", "max_output_tokens" ->
            "输出达到长度上限，尚无可显示正文"
        else -> when {
            refusalFieldSeen -> "上游返回拒绝标记，但没有可显示正文"
            reasoningFieldSeen || (reasoningTokens ?: 0) > 0 ->
                "有思考输出记录，但没有可显示正文"
            else -> "上游未提供可显示正文，或响应格式未被识别"
        }
    }
    val metadata = listOf(
        "来源=" + source,
        "原因=" + category,
        "finish_reason=" + (reason ?: "未提供"),
        "正文字符=0",
        "输出Token=" + (outputTokens?.toString() ?: "未提供"),
        "思考Token=" + (reasoningTokens?.toString() ?: "未提供"),
        "收到思考字段=" + if (reasoningFieldSeen) "是" else "否",
    ) + listOfNotNull(transportState.takeIf(String::isNotBlank))
    return "模型没有返回可显示的正文（" + metadata.joinToString("；") +
        "）。输出Token不等于正文Token；本次可能已计费，未自动重新请求"
}

/** Text-bearing content blocks only. Thinking/reasoning blocks may also have
 * a `text` property; their transport shape does not make them public speech. */
internal fun visibleModelText(value: Any?): String = when (value) {
    is String -> value
    is JSONArray -> (0 until value.length()).joinToString("") { visibleModelText(value.opt(it)) }
    is JSONObject -> if (value.optString("type").let { it.isNotBlank() &&
            it !in setOf("text", "output_text", "message") }) ""
        else sequenceOf("text", "content", "output_text")
            .map { visibleModelText(value.opt(it)) }.firstOrNull(String::isNotBlank).orEmpty()
    else -> ""
}

/** Keep absence distinct from an explicit provider-reported 0 while decoding. */
internal data class ResponseTokenCounts(
    val input: Int?, val output: Int?, val cached: Int?, val reasoning: Int?,
) {
    companion object {
        fun read(body: JSONObject): ResponseTokenCounts {
            val usage = body.optJSONObject("usage")
            fun count(node: JSONObject?, key: String): Int? = when (val raw = node?.opt(key)) {
                is Number -> raw.toLong().takeIf {
                    it in 0..Int.MAX_VALUE.toLong() && raw.toDouble() == it.toDouble()
                }?.toInt()
                is String -> raw.toIntOrNull()?.takeIf { it >= 0 }
                else -> null
            }
            // Preserve the native field family of each protocol, including a genuine zero.
            val chat = body.has("choices") && body.optString("object") != "response"
            fun either(native: Int?, legacy: Int?) = if (chat) legacy ?: native else native ?: legacy
            return ResponseTokenCounts(
                either(count(usage, "input_tokens"), count(usage, "prompt_tokens")),
                either(count(usage, "output_tokens"), count(usage, "completion_tokens")),
                GeminiUsageRequestPolicy.cachedInput(body),
                either(count(usage?.optJSONObject("output_tokens_details"), "reasoning_tokens"),
                    count(usage?.optJSONObject("completion_tokens_details"), "reasoning_tokens")),
            )
        }
    }
}

/** A paid, unfinished result is neither a command nor an HTTP rejection. No provider text in diagnostics. */
internal class ResponsesTerminalFailure(
    val state: String,
    val finishReason: String?,
    val tokens: ResponseTokenCounts,
) : IllegalStateException(
    "Responses 未完成（状态=$state；原因=${finishReason ?: "未提供"}；" +
        "上游输入Token=${tokens.input ?: "未提供"}；输出Token=${tokens.output ?: "未提供"}；" +
        "缓存Token=${tokens.cached ?: "未提供"}；思考Token=${tokens.reasoning ?: "未提供"}）。" +
        "未采用正文或执行动作；本次可能已计费，未自动重新请求"
)

internal fun responsesText(body: JSONObject): String =
    visibleModelText(body.opt("output_text")).ifBlank { visibleModelText(body.opt("output")) }

/** Both SSE readers and direct JSON use this gate before a public reply can be constructed.
 * Event type is authoritative even when a compatibility relay omits the nested status. */
internal fun responsesBody(frame: JSONObject, event: String? = null, inResponsesStream: Boolean = false): JSONObject? {
    val type = event ?: frame.optString("type")
    val body = if (type.startsWith("response.")) frame.optJSONObject("response") ?: frame else frame
    if ((inResponsesStream || (type == "error" && frame.has("code"))) &&
        (type == "error" || (!type.startsWith("response.") && !frame.isNull("error"))))
        throw ResponsesTerminalFailure("failed", null, ResponseTokenCounts.read(body))
    val terminal = type == "response.completed" || type == "response.done" || type == "response.failed" ||
        type == "response.cancelled" || type == "response.canceled" || type == "response.incomplete" ||
        type == "response.partial"
    if (event != null && type.startsWith("response.") && !terminal) return null
    if (!terminal && body.optString("object") != "response" &&
        (body.has("choices") || (!body.has("output") && !body.has("output_text")))) return null
    val status = (body.opt("status") as? String)?.trim()?.lowercase()
    val state = when {
        type == "response.failed" || status == "failed" -> "failed"
        type == "response.cancelled" || type == "response.canceled" ||
            status == "cancelled" || status == "canceled" -> "cancelled"
        type == "response.incomplete" || type == "response.partial" ||
            status == "incomplete" || status == "partial" -> "incomplete"
        !frame.isNull("error") || !body.isNull("error") -> "failed"
        (terminal || event == null) && (status == "in_progress" || status == "queued") -> "unfinished"
        else -> null
    }
    if (state != null) {
        val reason = when (body.optJSONObject("incomplete_details")?.optString("reason")) {
            "max_output_tokens", "max_tokens", "length" -> "length"
            "content_filter" -> "content_filter"
            else -> null
        }
        throw ResponsesTerminalFailure(state, reason, ResponseTokenCounts.read(body))
    }
    // A text-only compatibility frame is not a terminal marker and may be followed by a failure.
    return body.takeIf { event == null || terminal || status == "completed" }
}

internal fun JSONObject.choiceFinishReason(): String? =
    (optJSONArray("choices")?.optJSONObject(0)?.opt("finish_reason") as? String)
        ?.trim()?.takeIf(String::isNotBlank)

/** Some compatible relays send SSE even when a normal JSON response was requested. */
internal fun modelResponseObject(raw: String): JSONObject {
    val clean = raw.trim().removePrefix("\uFEFF")
    if (Regex("(?m)^data:").containsMatchIn(clean)) {
        val text = StringBuilder()
        val usage = JSONObject()
        var finalObject: JSONObject? = null
        val pending = StringBuilder()
        var eventType = ""
        var inResponsesStream = false
        var finishReason: String? = null
        var ended = false
        fun mergeUsage(incoming: JSONObject?) {
            incoming?.keys()?.forEach { key -> usage.put(key, incoming.opt(key)) }
        }
        fun consume(payload: String): Boolean {
            if (ended || payload.trim() == "[DONE]") {
                ended = true
                return true
            }
            val chunk = runCatching { JSONTokener(payload).nextValue() as? JSONObject }.getOrNull() ?: return false
            val type = (chunk.opt("type") as? String)?.takeIf(String::isNotBlank) ?: eventType
            eventType = ""
            if (finishReason != null) {
                // Ignore late relay errors/text after an actual choice; keep a separate usage trailer.
                if (type != "error" && !type.startsWith("response.") &&
                    chunk.optString("object") != "response" && chunk.isNull("error"))
                    mergeUsage(chunk.optJSONObject("usage"))
                return true
            }
            if (type.startsWith("response.")) inResponsesStream = true
            val response = responsesBody(chunk, type, inResponsesStream)
            if (response != null) {
                val complete = responsesText(response)
                if (complete.isNotBlank()) text.clear().append(complete)
                mergeUsage(response.optJSONObject("usage"))
                ended = true
                return true
            }
            if (!chunk.isNull("error") || type == "error") error(chunk.optJSONObject("error")?.optString("message")
                .orEmpty().ifBlank { "模型接口返回流式错误" })
            mergeUsage(chunk.optJSONObject("usage"))
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
            val delta = choice?.optJSONObject("delta")
            when {
                type == "response.output_text.delta" -> text.append(visibleModelText(chunk.opt("delta")))
                delta != null -> text.append(visibleModelText(delta.opt("content")))
                type == "content_block_delta" -> {
                    val block = chunk.optJSONObject("delta")
                    if (block?.optString("type") == "text_delta") text.append(block.optString("text"))
                }
                type == "message_start" -> mergeUsage(chunk.optJSONObject("message")?.optJSONObject("usage"))
            }
            if (text.isEmpty() && (choice?.optJSONObject("message") != null || choice?.has("text") == true ||
                    chunk.has("output_text") || chunk.has("content"))) finalObject = chunk
            finishReason = chunk.choiceFinishReason()
            return true
        }
        clean.lineSequence().forEach { line ->
            if (line.startsWith("event:")) eventType = line.removePrefix("event:").trim()
            else if (line.startsWith("data:")) {
                val part = line.removePrefix("data:").trimStart()
                if (pending.isNotEmpty()) pending.append('\n')
                pending.append(part)
                if (consume(pending.toString())) pending.clear()
            } else if (line.isBlank()) {
                check(pending.isEmpty() || consume(pending.toString())) { "接口返回的流式片段不完整，请重试" }
                pending.clear()
                eventType = ""
            }
        }
        check(pending.isEmpty() || consume(pending.toString())) { "接口返回的流式片段不完整，请重试" }
        // Provider reasoning is private transport metadata, never a substitute
        // for authored speech or a structured action decision.
        if (text.isEmpty()) return finalObject?.apply {
            put("usage", usage)
            finishReason?.let { optJSONArray("choices")?.optJSONObject(0)?.put("finish_reason", it) }
        } ?: error("模型流式响应没有返回正文")
        val spoken = text.toString()
        val message = JSONObject().put("content", spoken)
        val choice = JSONObject().put("message", message).put("finish_reason", finishReason)
        return JSONObject().put("choices", JSONArray().put(choice))
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", spoken))).put("usage", usage)
    }
    var value: Any? = runCatching { JSONTokener(clean).nextValue() }.getOrNull()
    repeat(3) {
        if (value is String) value = runCatching { JSONTokener(value as String).nextValue() }.getOrNull()
    }
    return when (value) {
        is JSONObject -> (value as JSONObject).let { responsesBody(it) ?: it }
        is JSONArray -> JSONObject().put("data", value)
        else -> error("接口返回的内容不是可读取的 JSON 或流式响应，请检查模型接口配置")
    }
}
