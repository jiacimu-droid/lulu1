package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/** A small projection inside the canonical inner-life state, never a second emotion engine. */
internal object CharacterActivityExpectation {
    val tools = setOf(
        "read_book", "background_phone", "play_solo_game", "digital_world_action",
        "self_workshop", "send_game_invite", "send_world_invite", "web_search", "learn_topic", "sing_song",
    )

    fun begin(previous: JSONArray?, id: String, tool: String, proposal: JSONObject?, now: Instant): JSONArray? {
        if (tool !in tools || id.isBlank() || proposal == null) return null
        val wanted = proposal.optString("wanted").trim().take(180)
        val why = proposal.optString("why").trim().take(180)
        if (wanted.isBlank() || why.isBlank()) return null
        val old = (0 until (previous?.length() ?: 0)).mapNotNull { previous?.optJSONObject(it) }
        // Retry cannot rewrite what the character hoped BEFORE the outcome.
        if (old.any { it.optString("id") == id }) return null
        return JSONArray().apply {
            old.takeLast(11).forEach(::put)
            put(JSONObject().put("id", id).put("tool", tool).put("kind", "tool_outcome")
                .put("wanted", wanted).put("why", why)
                .put("investment", proposal.optString("investment").trim().take(160))
                .put("status", "awaiting_result").put("at", now.toString()))
        }
    }

    /** Record a pre-response expectation for an actual outbound social bid (message, gift, invite, call).
     * Delivery never resolves this expectation; only a later real response does. */
    fun beginSocial(
        previous: JSONArray?,
        id: String,
        channel: String,
        proposal: JSONObject?,
        now: Instant,
    ): JSONArray? {
        if (id.isBlank() || proposal == null) return null
        val wanted = proposal.optString("wanted").trim().take(180)
        val why = proposal.optString("why").trim().take(180)
        if (wanted.isBlank() || why.isBlank()) return null
        val old = (0 until (previous?.length() ?: 0)).mapNotNull { previous?.optJSONObject(it) }
        if (old.any { it.optString("id") == id }) return null
        return JSONArray().apply {
            old.takeLast(11).forEach(::put)
            put(JSONObject().put("id", id).put("tool", channel.ifBlank { "私聊互动" }).put("kind", "social_bid")
                .put("wanted", wanted).put("why", why)
                .put("investment", proposal.optString("investment").trim().take(160))
                .put("status", "awaiting_response").put("at", now.toString()))
        }
    }

    fun resolve(records: JSONArray?, id: String, evidenceId: String, success: Boolean,
                result: String, now: Instant): Boolean {
        val entry = (0 until (records?.length() ?: 0)).mapNotNull { records?.optJSONObject(it) }
            .firstOrNull { it.optString("id") == id } ?: return false
        if (entry.optString("status") != "awaiting_result" || evidenceId.isBlank() || result.isBlank()) return false
        entry.put("status", "result_recorded").put("evidenceId", evidenceId)
            .put("success", success).put("result", result.take(450)).put("finishedAt", now.toString())
        return true
    }

    /** Pair the earliest pending social expectation (within 48h and strictly earlier) with a real user reply. */
    fun resolveSocialResponse(
        records: JSONArray?,
        responseEvidenceId: String,
        responseExcerpt: String,
        now: Instant,
    ): Boolean {
        if (records == null || responseEvidenceId.isBlank() || responseExcerpt.isBlank()) return false
        var changed = false
        for (i in 0 until records.length()) {
            val entry = records.optJSONObject(i) ?: continue
            if (entry.optString("kind") != "social_bid" || entry.optString("status") != "awaiting_response") continue
            val at = runCatching { Instant.parse(entry.optString("at")) }.getOrNull() ?: continue
            val elapsed = Duration.between(at, now)
            if (elapsed.isNegative || elapsed.isZero || elapsed > Duration.ofHours(48)) continue
            entry.put("status", "response_recorded")
                .put("evidenceId", responseEvidenceId)
                .put("success", true)
                .put("result", responseExcerpt.trim().take(300))
                .put("waitMinutes", elapsed.toMinutes().coerceAtLeast(0L))
                .put("finishedAt", now.toString())
            changed = true
            break
        }
        return changed
    }

    fun context(records: JSONArray?, now: Instant): String {
        val recent = (0 until (records?.length() ?: 0)).mapNotNull { records?.optJSONObject(it) }
            .filter { entry -> runCatching { Instant.parse(entry.optString("finishedAt").ifBlank { entry.optString("at") }) }
                .getOrNull()?.let { !it.isAfter(now) && Duration.between(it, now) <= Duration.ofDays(3) } == true }
            .takeLast(4)
        if (recent.isEmpty()) return ""
        return buildString {
            appendLine("【做事以前真实留下的期待与后来的结果｜自己的主观在意】")
            recent.forEach { entry ->
                val isSocial = entry.optString("kind") == "social_bid"
                val status = entry.optString("status")
                if (isSocial) {
                    appendLine("- 互动期待（${entry.optString("tool")}）；发出前期待=${entry.optString("wanted")}；在意因为=${entry.optString("why")}；投入=${entry.optString("investment")}")
                    when (status) {
                        "response_recorded" -> {
                            val wait = entry.optLong("waitMinutes", -1L).takeIf { it >= 0 }
                                ?.let { "间隔约${it}分钟，" }.orEmpty()
                            appendLine("  对方后续真实回应（${wait}evidenceId=${entry.optString("evidenceId")}）：${entry.optString("result")}")
                        }
                        else -> appendLine("  尚无后续回应，不能提前失望、脑补冷淡或庆祝；时间过去也不证明对方拒绝。")
                    }
                } else {
                    appendLine("- ${entry.optString("tool")}；当时希望=${entry.optString("wanted")}；在意因为=${entry.optString("why")}；投入=${entry.optString("investment")}")
                    if (status == "result_recorded")
                        appendLine("  结果 evidenceId=${entry.optString("evidenceId")}；执行成功=${entry.optBoolean("success")}；实际=${entry.optString("result")}")
                    else appendLine("  尚无结果，不能提前失望或庆祝；时间过去也不证明对方拒绝。")
                }
            }
            append("比较自己的期待、投入和真实结果/回应，再判断是否有感受变化；可以惊喜、失落、欣赏、得意、不服气、好奇、安心，或没有明显情绪。工具成功或消息送达不保证如愿；失败也不强制难过。感受沿用 innerLife.emotion/thoughts；想让用户听见什么再选择分享，别逐项汇报，别把旧结果当新刺激。")
        }.trim()
    }
}
