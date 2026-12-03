package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import java.time.Instant

/**
 * Structured, character-evolvable behavioral parameters (butler pacing, strictness, humor).
 * Lets self-review and owner feedback directly reshape how this character plans, nudges and talks,
 * rather than only appending prose notes to the prompt.
 */
internal object CharacterBehaviorPolicyStore {
    private const val PREFS = "lulu_character_behavior_policy_v1"

    data class Policy(
        val bedtimeLeadMinutes: Int = 30,
        val wakeEscalationMinutes: Int = 5,
        val proactiveCadence: String = "balanced", // quiet | balanced | lively
        val strictnessLevel: String = "firm",      // gentle | firm | strict
        val humorStyle: String = "",
        val updatedAt: String = "",
        val lastReason: String = "",
    )

    private var appContext: Context? = null

    fun initialize(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun prefs(context: Context? = appContext) =
        context?.applicationContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(characterId: String, context: Context? = appContext): Policy {
        val raw = prefs(context)?.getString("policy:$characterId", null) ?: return Policy()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return Policy()
        return Policy(
            bedtimeLeadMinutes = obj.optInt("bedtimeLeadMinutes", 30).coerceIn(10, 120),
            wakeEscalationMinutes = obj.optInt("wakeEscalationMinutes", 5).coerceIn(2, 30),
            proactiveCadence = obj.optString("proactiveCadence", "balanced").ifBlank { "balanced" },
            strictnessLevel = obj.optString("strictnessLevel", "firm").ifBlank { "firm" },
            humorStyle = obj.optString("humorStyle", "").take(80),
            updatedAt = obj.optString("updatedAt", ""),
            lastReason = obj.optString("lastReason", "").take(160),
        )
    }

    fun evolve(context: Context, characterId: String, args: JSONObject): JSONObject {
        initialize(context)
        val current = get(characterId, context)
        val next = current.copy(
            bedtimeLeadMinutes = if (args.has("bedtimeLeadMinutes"))
                args.optInt("bedtimeLeadMinutes", current.bedtimeLeadMinutes).coerceIn(10, 120)
                else current.bedtimeLeadMinutes,
            wakeEscalationMinutes = if (args.has("wakeEscalationMinutes"))
                args.optInt("wakeEscalationMinutes", current.wakeEscalationMinutes).coerceIn(2, 30)
                else current.wakeEscalationMinutes,
            proactiveCadence = args.optString("proactiveCadence").trim().lowercase()
                .takeIf { it in setOf("quiet", "balanced", "lively") } ?: current.proactiveCadence,
            strictnessLevel = args.optString("strictnessLevel").trim().lowercase()
                .takeIf { it in setOf("gentle", "firm", "strict") } ?: current.strictnessLevel,
            humorStyle = if (args.has("humorStyle"))
                args.optString("humorStyle").trim().take(80) else current.humorStyle,
            updatedAt = Instant.now().toString(),
            lastReason = args.optString("reason").trim().take(160),
        )
        val encoded = JSONObject()
            .put("bedtimeLeadMinutes", next.bedtimeLeadMinutes)
            .put("wakeEscalationMinutes", next.wakeEscalationMinutes)
            .put("proactiveCadence", next.proactiveCadence)
            .put("strictnessLevel", next.strictnessLevel)
            .put("humorStyle", next.humorStyle)
            .put("updatedAt", next.updatedAt)
            .put("lastReason", next.lastReason)
        val ok = prefs(context)?.edit()?.putString("policy:$characterId", encoded.toString())?.commit() == true
        return JSONObject().put("success", ok).put("status", if (ok) "succeeded" else "failed")
            .put("policy", encoded)
            .put("summary", if (ok)
                "已更新本人可演化行为策略：睡前提前${next.bedtimeLeadMinutes}分钟准备、叫醒升级间隔${next.wakeEscalationMinutes}分钟、主动节奏=${next.proactiveCadence}、管教力度=${next.strictnessLevel}"
            else "保存行为策略失败")
    }

    fun context(characterId: String): String {
        val p = get(characterId)
        if (p.updatedAt.isBlank() && p.humorStyle.isBlank()) return ""
        val humor = if (p.humorStyle.isNotBlank()) "；说话风格偏好=${p.humorStyle}" else ""
        val reason = if (p.lastReason.isNotBlank()) "（演化依据：${p.lastReason}）" else ""
        return "【本人当前演化策略｜来自过往真实经验】睡前提前${p.bedtimeLeadMinutes}分钟倒推安排洗漱/收尾；叫醒升级间隔${p.wakeEscalationMinutes}分钟；主动节奏=${p.proactiveCadence}；管教力度=${p.strictnessLevel}$reason$humor。后续执行优先沿用已验证有效的新策略，不退回已证明无效的老办法。"
    }
}
