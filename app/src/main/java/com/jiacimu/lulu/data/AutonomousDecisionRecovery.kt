package com.jiacimu.lulu.data

import org.json.JSONObject

/**
 * Very narrow recovery of a model's default 'nothing to do' response.
 * Never overrides genuine silence, and never synthesizes external actions.
 * The model must itself supply a specific alternative plus an explicit reason.
 */
internal object AutonomousDecisionRecovery {
    private val noIncomingMessage = Regex(
        "没有(新消息|用户新消息|人找|人来找|用户消息|人说话|人联系)|没人(找|说话|联系)|等(她|他|用户|消息)|没(有)?事(情)?(可|要|能)做"
    )
    private val ownLifeActions = setOf("solo_game", "reading", "digital_world")
    /** A second *choice*, never a forced action: only recover when silence is
     * repeatedly justified by the absence of other people, not personal solitude. */
    fun needsIndependentLifeReview(
        silent: Boolean,
        reason: String,
        recentActions: List<String>,
        hasPendingUserMessage: Boolean,
    ): Boolean {
        if (!silent || hasPendingUserMessage) return false
        val silentCount = recentActions.takeLast(4).takeLastWhile {
            it.equals("silent", true)
        }.size
        if (silentCount < 2) return false
        val explanation = reason.trim()
        // One genuine choice to rest is not a bug. On several consecutive
        // awake windows, reconsider even a habitual "I'll just rest" answer:
        // the fresh model decision may STILL be silent.
        if (silentCount >= 3) return true
        if (Regex("想独处|需要独处|享受安静|专心|想休息|困了|真的不想")
                .containsMatchIn(explanation)) return false
        return explanation.isBlank() || noIncomingMessage.containsMatchIn(explanation) ||
            Regex("没什么可做|没啥可做|就这样待着|先不做什么|暂时没想法").containsMatchIn(explanation)
    }


    /** Recover completed top-level speech and private expression, never partial
     * actions, responsibilities, or schedules. No additional paid model call. */
    fun completedPrivateMessage(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        val root = completedTopLevelPrefix(raw, start) ?: return null
        val action = root.opt("action") as? String ?: return null
        if (action !in setOf("message", "kaomoji", "reply", "private_message")) return null
        val bubbles = root.optJSONArray("bubbles")
        val spoken = if (bubbles != null) {
            // Preserve the original bubble boundaries and delivery choices.
            if ((0 until bubbles.length()).any {
                    val v = bubbles.opt(it)
                    v !is String && (v !is JSONObject || v.opt("text") !is String)
                }) return null
            ModelStructuredOutput.chatMessageBubbles(root)
                .joinToString(com.jiacimu.lulu.SemanticBubbleSeparator)
        } else (root.opt("text") as? String).orEmpty().trim()
        if (spoken.isBlank()) return null
        val recovered = JSONObject().put("action", action).put("text", spoken)
            .put("reason", (root.opt("reason") as? String).orEmpty().ifBlank {
                "保留已完整生成的回复，未完成的额外字段不执行"
            })
        if (bubbles != null) recovered.put("bubbles", bubbles)
        // Private fields are data, not authorization to act. Even a completed
        // appraisal may contain pendingConcerns/ownActivity: do not replay them
        // from a malformed envelope. Preserve only authored psychological text.
        val appraisal = root.optJSONObject("appraisal")
        appraisal?.optJSONArray("privateIdeas")?.let { ideas ->
            val safe = org.json.JSONArray()
            for (i in 0 until ideas.length()) {
                (ideas.opt(i) as? String)?.takeIf(String::isNotBlank)?.let { safe.put(it) }
            }
            if (safe.length() > 0) recovered.put("appraisal", JSONObject().put("privateIdeas", safe))
        }
        val thought = (root.opt("innerThought") as? String).orEmpty()
            .ifBlank { (root.opt("inner_voice") as? String).orEmpty() }
        val basis = root.optJSONObject("innerThoughtBasis")
        if (thought.isNotBlank() && CharacterHeartVoicePolicy.hasCausalBasis(basis)) {
            val safeBasis = JSONObject()
            listOf("focus", "change", "conflict", "unsaidWhy", "spontaneousTurn").forEach { field ->
                (basis?.opt(field) as? String)?.let { safeBasis.put(field, it) }
            }
            recovered.put("innerThought", thought).put("innerThoughtBasis", safeBasis)
        }
        (root.opt("mood") as? String)?.takeIf(String::isNotBlank)?.let { recovered.put("mood", it) }
        return recovered
    }

    /** Only scan complete members of the first top-level object. Quotes in a
     * thought or a nested action cannot masquerade as a top-level decision. */
    private fun completedTopLevelPrefix(raw: String, start: Int): JSONObject? {
        val result = JSONObject()
        var pos = start + 1
        fun whitespace() { while (pos < raw.length && raw[pos].isWhitespace()) pos++ }
        fun stringEnd(from: Int): Int {
            var escaped = false
            for (i in from + 1 until raw.length) {
                val ch = raw[i]
                if (escaped) { escaped = false; continue }
                if (ch == '\\') escaped = true
                else if (ch == '"') return i + 1
                else if (ch.code < 32) return -1
            }
            return -1
        }
        while (pos < raw.length) {
            whitespace()
            if (pos >= raw.length || raw[pos] == '}') break
            if (raw[pos] != '"') break
            val keyEnd = stringEnd(pos)
            if (keyEnd < 0) break
            val key = runCatching {
                JSONObject("{\"key\":" + raw.substring(pos, keyEnd) + "}").getString("key")
            }.getOrNull() ?: break
            if (result.has(key)) return null
            pos = keyEnd
            whitespace()
            if (pos >= raw.length || raw[pos] != ':') break
            pos++
            whitespace()
            if (pos >= raw.length) break
            val valueStart = pos
            val end = when (raw[pos]) {
                '"' -> stringEnd(pos)
                '{', '[' -> {
                    val stack = mutableListOf<Char>()
                    var cursor = pos
                    var complete = -1
                    while (cursor < raw.length) {
                        when (raw[cursor]) {
                            '"' -> {
                                val next = stringEnd(cursor)
                                if (next < 0) break
                                cursor = next
                                continue
                            }
                            '{' -> stack.add('}')
                            '[' -> stack.add(']')
                            '}', ']' -> {
                                if (stack.lastOrNull() != raw[cursor]) break
                                stack.removeAt(stack.lastIndex)
                                if (stack.isEmpty()) { complete = cursor + 1; break }
                            }
                        }
                        cursor++
                    }
                    complete
                }
                else -> {
                    var cursor = pos
                    while (cursor < raw.length && raw[cursor] != ',' && raw[cursor] != '}') cursor++
                    if (cursor == raw.length) -1 else cursor
                }
            }
            if (end < 0) break
            val value = runCatching {
                JSONObject("{\"v\":" + raw.substring(valueStart, end) + "}").get("v")
            }.getOrNull() ?: break
            pos = end
            whitespace()
            if (pos < raw.length && raw[pos] != ',' && raw[pos] != '}') break
            result.put(key, value)
            if (pos >= raw.length || raw[pos] == '}') break
            pos++
        }
        return result
    }
}
