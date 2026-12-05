package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.roundToLong

enum class PerceptionIntervalUnit(val label: String) {
    Minutes("分钟"),
    Hours("小时"),
}

data class ProactivePerceptionPolicy(
    val enabled: Boolean = true,
    val adaptiveFrequency: Boolean = true,
    val quietHoursEnabled: Boolean = false,
    val rememberedAdaptiveFrequency: Boolean = true,
    val rememberedQuietHoursEnabled: Boolean = false,
    val quietStartMinutesOfDay: Int = 23 * 60,
    val quietEndMinutesOfDay: Int = 7 * 60,
    val intervalValue: Int = 2,
    /** Price-aware autonomous thinking cadence while online; incoming events are independent. */
    val onlinePulseSeconds: Int = CharacterSceneCadence.PRIVATE_ONLINE_PULSE_SECONDS,
    val intervalUnit: PerceptionIntervalUnit = PerceptionIntervalUnit.Hours,
) {
    val baseIntervalMinutes: Long
        get() = when (intervalUnit) {
            PerceptionIntervalUnit.Minutes -> intervalValue.toLong()
            PerceptionIntervalUnit.Hours -> intervalValue.toLong() * 60L
        }.coerceAtLeast(1L)

    /** When adaptive is on, the configured night window is a reference, not a veto. */
    val enforcesQuietHours: Boolean get() = quietHoursEnabled && !adaptiveFrequency

    fun rhythmContext(): String {
        fun clock(minutes: Int) = "%02d:%02d".format(minutes / 60, minutes % 60)
        val night = if (quietHoursEnabled) "${clock(quietStartMinutesOfDay)} 至 ${clock(quietEndMinutesOfDay)}" else "未设置"
        return "【作息】普通感知参考间隔=${baseIntervalMinutes}分钟；夜间作息=$night；角色自适应=$adaptiveFrequency。" +
            if (adaptiveFrequency) "这些是习惯模板而非命令。角色没有精力或疲劳机制，睡觉只是生活习惯。结合真实的当日生活、已知用户作息变化、个人兴趣和承诺，自选何时休息、继续清醒或醒来；可以早睡、晚睡、通宵、延迟起床或提前起床。用户作息未知就不猜，不要求与用户同步。约定照常履行。"
            else "未开启自适应，普通感知和夜间时段沿用户设置；明确消息和正式责任仍独立处理。"
    }

    fun intervalMinutes(adaptiveMultiplier: Double = 1.0): Long =
        (baseIntervalMinutes * adaptiveMultiplier.coerceIn(0.1, 10.0)).roundToLong().coerceAtLeast(1L)

    fun normalized(): ProactivePerceptionPolicy = copy(
        quietStartMinutesOfDay = quietStartMinutesOfDay.coerceIn(0, 24 * 60 - 1),
        quietEndMinutesOfDay = quietEndMinutesOfDay.coerceIn(0, 24 * 60 - 1),
        intervalValue = intervalValue.coerceIn(1, 999),
        onlinePulseSeconds = if (onlinePulseSeconds == 60) 60 else 300,
        adaptiveFrequency = if (enabled) adaptiveFrequency else false,
        quietHoursEnabled = if (enabled) quietHoursEnabled else false,
    )
}

/** Per-character timing and quiet-hours policy for the low-frequency proactive perception runtime. */
object ProactivePerceptionPolicyStore {
    private const val PREFS_NAME = "lulu_proactive_perception_policies"
    private const val KEY_POLICIES = "policies_v1"
    private const val CONTACT_FREEDOM_MIGRATION = "owner_proactive_contact_2026_10"

    private val mutablePolicies = MutableStateFlow<Map<String, ProactivePerceptionPolicy>>(emptyMap())
    val policies: StateFlow<Map<String, ProactivePerceptionPolicy>> = mutablePolicies.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = decode(prefs?.getString(KEY_POLICIES, null))
        // One-time owner request: lift earlier generic do-not-contact/quiet defaults.
        // A later explicit switch in settings always remains authoritative.
        val migrate = prefs?.getBoolean(CONTACT_FREEDOM_MIGRATION, false) != true
        mutablePolicies.value = if (migrate) previous.mapValues { (role, policy) ->
            if (role.startsWith("resident:")) policy else policy.copy(
                enabled = true, quietHoursEnabled = false, rememberedQuietHoursEnabled = false,
            ).normalized()
        } else previous
        if (migrate) {
            persist()
            check(prefs?.edit()?.putBoolean(CONTACT_FREEDOM_MIGRATION, true)?.commit() == true) {
                "主动联系偏好迁移未保存"
            }
        }
    }

    fun get(characterId: String): ProactivePerceptionPolicy {
        if (MigratedDomainStores.characters.isDeleted(characterId)) {
            return ProactivePerceptionPolicy(enabled = false, adaptiveFrequency = false)
        }
        mutablePolicies.value[characterId]?.let { return it }
        val legacy = MigratedDomainStores.characters.get(characterId).contactPolicy
        // Native citizens have a genuine independent mind, but twelve
        // residents must not silently create twelve two-hourly paid model
        // loops. Their deterministic jobs are free; editable companionship
        // settings still allow more frequent autonomous thoughts if desired.
        if (characterId.startsWith("resident:")) {
            return ProactivePerceptionPolicy(
                // Ordinary user-directed chat still wakes the recipient.
                // Unsolicited world/day planning belongs to the separate
                // once-daily native planner, not a second paid general sweep.
                enabled = false,
                adaptiveFrequency = false,
                rememberedAdaptiveFrequency = false,
                quietHoursEnabled = true,
                intervalValue = 24,
                intervalUnit = PerceptionIntervalUnit.Hours,
            )
        }
        return ProactivePerceptionPolicy(
            // An absent new policy is not an old butler-era veto.
            enabled = true,
            adaptiveFrequency = legacy.adaptiveFrequency,
            quietHoursEnabled = false,
            rememberedAdaptiveFrequency = legacy.adaptiveFrequency,
            rememberedQuietHoursEnabled = false,
            quietStartMinutesOfDay = legacy.quietStartHour * 60,
            quietEndMinutesOfDay = legacy.quietEndHour * 60,
        )
    }

    @Synchronized
    fun update(characterId: String, transform: (ProactivePerceptionPolicy) -> ProactivePerceptionPolicy) {
        val cleanId = characterId.trim().ifBlank { "lulu" }
        val next = transform(get(cleanId)).normalized()
        mutablePolicies.value = mutablePolicies.value + (cleanId to next)
        persist()
        appContext?.let { context ->
            CharacterMotiveReviewScheduler.schedule(context, cleanId,
                CharacterInnerLifeStore.snapshot(cleanId), force = true)
            ProactivePerceptionScheduler.scheduleNextDue(context)
            if (UserInteractionPresenceStore.state.value.appVisible == true) BackgroundCompanionControl.refresh(context)
        }
    }

    private fun persist() {
        val root = JSONObject()
        mutablePolicies.value.forEach { (characterId, policy) ->
            root.put(characterId, JSONObject().apply {
                put("enabled", policy.enabled)
                put("adaptiveFrequency", policy.adaptiveFrequency)
                put("quietHoursEnabled", policy.quietHoursEnabled)
                put("rememberedAdaptiveFrequency", policy.rememberedAdaptiveFrequency)
                put("rememberedQuietHoursEnabled", policy.rememberedQuietHoursEnabled)
                put("quietStartMinutesOfDay", policy.quietStartMinutesOfDay)
                put("quietEndMinutesOfDay", policy.quietEndMinutesOfDay)
                put("intervalValue", policy.intervalValue)
                put("onlinePulseSeconds", policy.onlinePulseSeconds)
                put("intervalUnit", policy.intervalUnit.name)
            })
        }
        prefs?.edit()?.putString(KEY_POLICIES, root.toString())?.apply()
    }

    private fun decode(raw: String?): Map<String, ProactivePerceptionPolicy> = runCatching {
        val root = JSONObject(raw ?: "{}")
        buildMap {
            root.keys().forEach { characterId ->
                val item = root.optJSONObject(characterId) ?: return@forEach
                val enabled = item.optBoolean("enabled", true)
                val adaptive = item.optBoolean("adaptiveFrequency", true)
                val quiet = item.optBoolean("quietHoursEnabled", false)
                put(
                    characterId,
                    ProactivePerceptionPolicy(
                        enabled = enabled,
                        adaptiveFrequency = adaptive,
                        quietHoursEnabled = quiet,
                        rememberedAdaptiveFrequency = item.optBoolean("rememberedAdaptiveFrequency", adaptive),
                        rememberedQuietHoursEnabled = item.optBoolean("rememberedQuietHoursEnabled", quiet),
                        quietStartMinutesOfDay = item.optInt("quietStartMinutesOfDay", 23 * 60),
                        quietEndMinutesOfDay = item.optInt("quietEndMinutesOfDay", 7 * 60),
                        intervalValue = item.optInt("intervalValue", 2),
                        onlinePulseSeconds = item.optInt("onlinePulseSeconds", 300),
                        intervalUnit = runCatching {
                            PerceptionIntervalUnit.valueOf(item.optString("intervalUnit", PerceptionIntervalUnit.Hours.name))
                        }.getOrDefault(PerceptionIntervalUnit.Hours),
                    ).normalized(),
                )
            }
        }
    }.getOrDefault(emptyMap())
}
