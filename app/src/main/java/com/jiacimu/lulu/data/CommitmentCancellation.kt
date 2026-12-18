package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant

/** Kept on the original task (whole) or its exact daily attempt (one occurrence).
 * A statement reference is not a creation source or evidence of completion. */
data class CommitmentCancellation(
    val origin: Origin,
    val reason: String,
    val recordedAt: Instant,
    val turnId: String = "",
    val evidenceId: String = "",
    val previousResult: String = "",
) {
    enum class Origin { UserControl, UserStatement, Character, Unspecified }

    internal fun receipt(occurrence: Boolean): String {
        val subject = when (origin) {
            Origin.UserControl -> "用户在界面操作"
            Origin.UserStatement -> "用户明确要求停止"
            Origin.Character -> "角色自主取消"
            Origin.Unspecified -> "取消来源未记录"
        }
        val action = if (occurrence) DAILY_SKIP_RECEIPT else "已取消整项约定，未标记完成"
        return listOf(subject, reason, action).filter(String::isNotBlank).joinToString("；")
    }

    internal fun json(): JSONObject = JSONObject().apply {
        put("origin", origin.name)
        put("reason", reason)
        put("recordedAt", recordedAt.toString())
        if (turnId.isNotBlank()) put("turnId", turnId)
        if (evidenceId.isNotBlank()) put("evidenceId", evidenceId)
        if (previousResult.isNotBlank()) put("previousResult", previousResult)
    }

    companion object {
        internal fun read(row: JSONObject): CommitmentCancellation? {
            val data = row.optJSONObject("cancellation") ?: return null
            fun string(key: String) = (data.opt(key) as? String).orEmpty()
            val at = runCatching { Instant.parse(string("recordedAt")) }.getOrNull() ?: return null
            val origin = Origin.entries.firstOrNull { it.name == string("origin") } ?: Origin.Unspecified
            return CommitmentCancellation(origin, string("reason"), at, string("turnId"),
                string("evidenceId"), string("previousResult"))
        }
    }
}

// Old automatic wording was shared by user and character decisions. Preserve
// the raw payload; never reattribute it from a name or a free-form sentence.
internal fun DailyCommitmentAttempt.readableResult(): String {
    val old = "主人取消本次；停止当次未执行的提醒和复查，不代表已履行；每日约定保留"
    return if (status == DAILY_SKIP_STATUS && cancellation == null && result.endsWith(old))
        result.removeSuffix(old) + "取消来源未记录；" + DAILY_SKIP_RECEIPT
    else result
}
