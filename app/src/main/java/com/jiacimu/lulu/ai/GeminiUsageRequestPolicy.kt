package com.jiacimu.lulu.ai

import org.json.JSONObject
import java.net.URL

/**
 * Ask for end-of-stream usage only on Google's official OpenAI-compatible host.
 * Generic relays may reject stream_options; don't change their request.
 * Reporting only: no extra model call, no explicit cache allocation.
 */
internal object GeminiUsageRequestPolicy {
    fun cacheTokens(usage: JSONObject?): Int? {
        if (usage == null) return null
        fun read(objectValue: JSONObject?, name: String): Int? = objectValue
            ?.takeIf { it.has(name) && !it.isNull(name) }
            ?.optInt(name, -1)?.takeIf { it >= 0 }
        return read(usage.optJSONObject("prompt_tokens_details"), "cached_tokens")
            ?: read(usage.optJSONObject("input_tokens_details"), "cached_tokens")
            ?: read(usage, "cache_read_input_tokens")
    }

    fun expectsFinalUsage(body: JSONObject): Boolean =
        body.optJSONObject("stream_options")?.optBoolean("include_usage") == true

    fun isFinalUsage(usage: JSONObject): Boolean =
        usage.optInt("prompt_tokens", -1) >= 0 && usage.optInt("completion_tokens", -1) >= 0

    fun shouldFinishChoiceStream(terminal: Boolean, expectsUsage: Boolean, finalUsage: Boolean): Boolean =
        terminal && (!expectsUsage || finalUsage)

    fun addStreamingUsageWhenSupported(baseUrl: String, body: JSONObject) {
        val official = runCatching {
            URL(baseUrl).host.equals("generativelanguage.googleapis.com", ignoreCase = true)
        }.getOrDefault(false)
        if (official && body.optBoolean("stream")) {
            body.put("stream_options", JSONObject().put("include_usage", true))
        }
    }
}
