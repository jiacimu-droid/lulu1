package com.jiacimu.lulu.data

import org.json.JSONObject

/** Actual provider report for the final ACP reply, not preload or aggregate.
 * Token fields are nullable; a provider-reported zero must survive storage. */
data class AcpReplyDiagnostics(
    val input: Long? = null,
    val output: Long? = null,
    val cached: Long? = null,
    val reasoning: Long? = null,
    val total: Long? = null,
    val submittedBytes: Long? = null,
    val reused: Boolean? = null,
    val sessionReplies: Long? = null,
    val sessionBytes: Long? = null,
) {
    internal fun encode(): JSONObject = JSONObject()
        .put("input", input as Any?).put("output", output as Any?)
        .put("cached", cached as Any?).put("reasoning", reasoning as Any?).put("total", total as Any?)
        .put("submittedBytes", submittedBytes as Any?).put("reused", reused as Any?)
        .put("sessionReplies", sessionReplies as Any?).put("sessionBytes", sessionBytes as Any?)

    companion object {
        internal fun decode(json: JSONObject): AcpReplyDiagnostics {
            fun count(key: String) = json.optLong(key, -1L).takeIf { it >= 0L }
            return AcpReplyDiagnostics(
                input = count("input"), output = count("output"), cached = count("cached"),
                reasoning = count("reasoning"), total = count("total"), submittedBytes = count("submittedBytes"),
                reused = json.opt("reused") as? Boolean, sessionReplies = count("sessionReplies"),
                sessionBytes = count("sessionBytes"),
            )
        }
    }
}
