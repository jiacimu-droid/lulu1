package com.jiacimu.lulu.ai

import org.json.JSONArray
import org.json.JSONObject

/** Immutable allowlist projection of the finalized provider message structure, never auth or a raw JSON dump. */
internal object PromptWireTextProjection {
    enum class Protocol { OPENAI_MESSAGES, ANTHROPIC_MESSAGES }
    enum class Reject { TOO_LARGE, UNKNOWN_STRUCTURE, SENSITIVE_INLINE, NO_TEXT }
    sealed interface Result {
        class Ready(val snapshot: Snapshot) : Result {
            override fun toString() = "Ready([local-only text])"
        }
        data class Refused(val cause: Reject) : Result
    }

    class Part(val role: String, val plainText: String) {
        override fun toString() = "Part($role, [local-only text])"
    }

    class Snapshot internal constructor(
        val parts: List<Part>,
        val utf8Bytes: Long,
        val omittedMedia: Boolean,
        val attempt: Attempt,
    ) {
        override fun toString() = "Snapshot([local-only text])"
    }

    enum class Attempt { FIRST_MAIN_UPLOAD, REDUCED_RETRY_UPLOAD }

    const val MAX_TEXT_BYTES = 512L * 1024L
    private const val MAX_PARTS = 512
    private val roles = setOf("system", "user", "assistant")
    private val omittedBlockTypes = setOf("image", "image_url", "input_image", "audio", "input_audio", "video", "input_video", "file")
    // Outside the structural allowlist the projector sees no header, query parameter,
    // account metadata or credential. Refuse URLs/data strings copied *into text* if
    // they have a recognized secret shape. This is not a claim to find all typed secrets.
    private val inlineSecret = Regex(
        """(?i)(?:(?:authorization|x-api-key|api[_ -]?key|access[_ -]?token|client[_ -]?secret|refresh[_ -]?token|password)\s*[:=]\s*["']?(?:bearer\s+)?[A-Za-z0-9_./+%\-]{12,}|\bbearer\s+[A-Za-z0-9_./+%\-]{16,}|\bsk-(?:proj-|ant-)?[A-Za-z0-9_-]{16,}|\bAIza[A-Za-z0-9_-]{30,}|-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----|\bdata:[^,\s]{0,96};base64,)""",
    )

    fun project(body: JSONObject, protocol: Protocol, attempt: Attempt): Result {
        fun refuse(cause: Reject) = Result.Refused(cause)
        // Current foreground Gateway sends the full ability protocol inside messages.
        // If a new provider introduces distinct tool structures, do not quietly omit them.
        if (body.has("tools") || body.has("functions") || body.has("tool_choice"))
            return refuse(Reject.UNKNOWN_STRUCTURE)
        val wireMessages = body.optJSONArray("messages") ?: return refuse(Reject.UNKNOWN_STRUCTURE)
        if (wireMessages.length() > MAX_PARTS) return refuse(Reject.TOO_LARGE)
        val parts = ArrayList<Part>(minOf(wireMessages.length() + 1, 32))
        var bytes = 0L
        var media = false
        fun part(role: String, value: String): Reject? {
            if (value.length.toLong() > MAX_TEXT_BYTES - bytes || parts.size >= MAX_PARTS)
                return Reject.TOO_LARGE
            val size = value.toByteArray(Charsets.UTF_8).size.toLong()
            if (size > MAX_TEXT_BYTES - bytes) return Reject.TOO_LARGE
            if (inlineSecret.containsMatchIn(value)) return Reject.SENSITIVE_INLINE
            bytes += size
            parts += Part(role, value)
            return null
        }
        if (protocol == Protocol.ANTHROPIC_MESSAGES) {
            val system = body.opt("system") as? String ?: return refuse(Reject.UNKNOWN_STRUCTURE)
            part("system", system)?.let { return refuse(it) }
        }
        for (i in 0 until wireMessages.length()) {
            val message = wireMessages.optJSONObject(i) ?: return refuse(Reject.UNKNOWN_STRUCTURE)
            val role = message.opt("role") as? String ?: return refuse(Reject.UNKNOWN_STRUCTURE)
            if (role !in roles || message.has("tool_calls") || message.has("function_call"))
                return refuse(Reject.UNKNOWN_STRUCTURE)
            when (val content = message.opt("content")) {
                is String -> part(role, content)?.let { return refuse(it) }
                is JSONArray -> {
                    if (content.length() > MAX_PARTS) return refuse(Reject.TOO_LARGE)
                    for (index in 0 until content.length()) {
                        val block = content.optJSONObject(index) ?: return refuse(Reject.UNKNOWN_STRUCTURE)
                        when (block.opt("type") as? String) {
                            "text" -> {
                                val value = block.opt("text") as? String ?: return refuse(Reject.UNKNOWN_STRUCTURE)
                                part(role, value)?.let { return refuse(it) }
                            }
                            in omittedBlockTypes -> media = true
                            else -> return refuse(Reject.UNKNOWN_STRUCTURE)
                        }
                    }
                }
                else -> return refuse(Reject.UNKNOWN_STRUCTURE)
            }
        }
        if (parts.none { it.plainText.isNotEmpty() }) return refuse(Reject.NO_TEXT)
        return Result.Ready(Snapshot(parts.toList(), bytes, media, attempt))
    }
}
