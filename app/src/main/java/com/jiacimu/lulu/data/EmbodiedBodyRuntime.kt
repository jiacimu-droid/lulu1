package com.jiacimu.lulu.data

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

/**
 * A simulated, digital body — NOT biological measurements, a second personality,
 * or a sensor readout. This snapshot lives inside CharacterLifeStore's existing
 * per-character JSON and never manufactures an interaction or a world action.
 */
internal data class EmbodiedBodySnapshot(
    val lastAt: Instant,
    val energy: Double = 78.0,
    val sleepPressure: Double = 22.0,
    val comfort: Double = 78.0,
    /** Simulated desire for novelty; not an emotional diagnosis or a command. */
    val boredom: Double = 14.0,
    // Simulated appetites, not survival stats or automatic action commands.
    val foodWant: Double = 32.0,
    val drinkWant: Double = 28.0,
    val recoveryMode: String = "",
    val recoveryUntil: Instant? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", 4)
        .put("foodWant", foodWant)
        .put("drinkWant", drinkWant)
        .put("lastAt", lastAt.toString())
        .put("energy", energy)
        .put("sleepPressure", sleepPressure)
        .put("comfort", comfort)
        .put("boredom", boredom)
        .put("recoveryMode", recoveryMode)
        .put("recoveryUntil", recoveryUntil?.toString() ?: JSONObject.NULL)

    companion object {
        fun fromJson(value: JSONObject): EmbodiedBodySnapshot? {
            val last = runCatching { Instant.parse(value.optString("lastAt")) }.getOrNull()
                ?: return null
            fun stat(key: String, fallback: Double): Double =
                value.optDouble(key, fallback).takeIf(Double::isFinite)?.coerceIn(0.0, 100.0) ?: fallback
            return EmbodiedBodySnapshot(
                lastAt = last,
                energy = stat("energy", 78.0),
                sleepPressure = stat("sleepPressure", 22.0),
                comfort = stat("comfort", 78.0),
                boredom = stat("boredom", 14.0),
                foodWant = stat("foodWant", 32.0),
                drinkWant = stat("drinkWant", 28.0),
                recoveryMode = value.optString("recoveryMode").takeIf { it in setOf("sleep", "nap", "rest", "offline_sleep") }.orEmpty(),
                recoveryUntil = runCatching { Instant.parse(value.optString("recoveryUntil")) }.getOrNull(),
            )
        }
    }
}

/**
 * Pure, deterministic clock-based projection. No polling, network, random events
 * or forced speech/actions. World activities are applied only AFTER their owner
 * has successfully persisted the activity receipt.
 */
internal object EmbodiedBodyPhysics {
    // Game-like 0–100 sensations, not medical measures. A few hours without
    // novelty can change the person's attention without creating food obligations.
    // Pure elapsed-time projection means refresh frequency never changes the rate.
    // Short waking windows must preserve the ongoing lived-day rhythm across standby.
    private const val AWAKE_ENERGY_DRAIN_PER_HOUR = 8.0
    private const val AWAKE_SLEEP_PRESSURE_PER_HOUR = 8.5
    private const val AWAKE_COMFORT_DRAIN_PER_HOUR = 2.0
    private const val AWAKE_MONOTONY_PER_HOUR = 12.0

    fun fresh(at: Instant): EmbodiedBodySnapshot = EmbodiedBodySnapshot(lastAt = at)

    /** Split at real local-hour and activity boundaries, never at UI refresh intervals.
     * Offline digital standby is distinct from an explicitly chosen sleep activity. */
    fun advance(before: EmbodiedBodySnapshot, now: Instant,
        zone: ZoneId = ZoneId.systemDefault()): EmbodiedBodySnapshot {
        if (!now.isAfter(before.lastAt)) return before
        var state = before
        while (state.lastAt.isBefore(now)) {
            val at = state.lastAt
            val local = at.atZone(zone)
            val nextHour = local.withMinute(0).withSecond(0).withNano(0).plusHours(1).toInstant()
            val recoveryEnd = state.recoveryUntil?.takeIf {
                state.recoveryMode.isNotBlank() && state.recoveryMode != "offline_sleep" && it.isAfter(at)
            }
            val end = listOfNotNull(now, nextHour, recoveryEnd).minOrNull()!!
            val elapsed = Duration.between(at, end)
            val hours = elapsed.seconds / 3600.0 + elapsed.nano / 3_600_000_000_000.0
            val mode = state.recoveryMode.takeIf { it == "offline_sleep" ||
                state.recoveryUntil?.isAfter(at) == true }.orEmpty()
            val standby = mode == "offline_sleep"
            val sleeping = mode in setOf("sleep", "nap")
            val resting = mode == "rest"
            val night = local.hour < 7 || local.hour >= 23
            fun bounded(n: Double) = n.coerceIn(0.0, 100.0)
            fun approach(value: Double, target: Double, rate: Double) =
                target + (value - target) * kotlin.math.exp(-rate * hours)
            // A sparse online lease is a resource policy, not 22 hours of restorative sleep.
            // Daytime standby approaches a circadian level instead of refilling to 100.
            val energyTarget = when (local.hour) {
                in 0..6, 23 -> 94.0
                in 7..10 -> 82.0
                in 11..16 -> 78.0
                in 17..21 -> 76.0
                else -> 76.0
            }
            val pressureTarget = when (local.hour) {
                in 0..6, 23 -> 8.0
                in 7..10 -> 20.0
                in 11..16 -> 24.0
                in 17..21 -> 26.0
                else -> 26.0
            }
            val energy = when {
                standby -> maxOf(state.energy, approach(state.energy, energyTarget, if (night) 0.65 else 0.24))
                mode == "sleep" -> state.energy + 12.5 * hours
                mode == "nap" -> state.energy + 17.0 * hours
                resting -> state.energy + 5.0 * hours
                else -> state.energy - AWAKE_ENERGY_DRAIN_PER_HOUR * hours
            }
            val pressure = when {
                standby -> minOf(state.sleepPressure, approach(state.sleepPressure, pressureTarget, if (night) 0.65 else 0.24))
                mode == "sleep" -> state.sleepPressure - 15.0 * hours
                mode == "nap" -> state.sleepPressure - 19.0 * hours
                resting -> state.sleepPressure - 5.0 * hours
                else -> state.sleepPressure + AWAKE_SLEEP_PRESSURE_PER_HOUR * hours
            }
            val boredom = when {
                standby -> approach(state.boredom, 100.0, if (night) 0.006 else 0.12)
                sleeping -> approach(state.boredom, 100.0, 0.0035)
                resting -> approach(state.boredom, 100.0, 0.04)
                else -> state.boredom + AWAKE_MONOTONY_PER_HOUR * hours
            }
            val comfort = when {
                standby -> approach(state.comfort, if (night) 84.0 else 72.0, 0.25)
                sleeping || resting -> state.comfort + 3.0 * hours
                else -> state.comfort - AWAKE_COMFORT_DRAIN_PER_HOUR * hours
            }
            val finished = state.recoveryMode != "offline_sleep" &&
                (state.recoveryUntil == null || !state.recoveryUntil!!.isAfter(end))
            state = state.copy(lastAt = end, energy = bounded(energy), sleepPressure = bounded(pressure),
                comfort = bounded(comfort),
                foodWant = bounded(state.foodWant + hours * if (night || sleeping) 5.0 else 15.0),
                drinkWant = bounded(state.drinkWant + hours * if (night || sleeping) 7.0 else 19.0),
                boredom = bounded(boredom), recoveryMode = if (finished) "" else state.recoveryMode,
                recoveryUntil = if (finished) null else state.recoveryUntil)
        }
        return state
    }

    fun applyWorldActivity(
        before: EmbodiedBodySnapshot, activityId: String, at: Instant, plannedEndAt: Instant?,
    ): EmbodiedBodySnapshot {
        // Do not replay out-of-order action timestamps into the current state.
        if (at.isBefore(before.lastAt)) return before
        val current = advance(before, at).copy(recoveryMode = "", recoveryUntil = null)
        fun bounded(n: Double) = n.coerceIn(0.0, 100.0)
        val recovery = when (activityId) {
            "sleep" -> "sleep"
            "nap" -> "nap"
            "rest", "cloud_rest", "reading_rest", "home_quiet_rest",
            "lie_down", "lie_on_rug", "curl_up" -> "rest"
            else -> ""
        }
        if (recovery.isNotBlank() && plannedEndAt != null && plannedEndAt.isAfter(at)) {
            return current.copy(recoveryMode = recovery, recoveryUntil = plannedEndAt)
        }
        // Ordinary motions (looking at a clock, opening a lamp, making a bed,
        // ordering food) are NOT novel experiences. They used to each reduce
        // boredom by 10, wiping out hours of elapsed-time growth. Only a
        // recorded, actually experienced change of scene can ease monotony.
        val noveltyRelief = when (activityId) {
            "cloud_walk", "cloud_edge", "courtyard_walk", "courtyard_linger",
            "discovered_walk", "discovered_observe", "browse_games",
            "choose_arcade" -> 8.0
            "cloud_feel", "watch_sky", "water_edge", "window_cafe",
            "admire_art", "play_with_decor", "people_watch", "garden_pause",
            "cafe_linger", "arcade_linger", "discovered_pause" -> 4.0
            else -> 0.0
        }
        val experienced = if (noveltyRelief > 0.0)
            current.copy(boredom = bounded(current.boredom - noveltyRelief)) else current
        DigitalCafeMenu.byConsume(activityId)?.let { item ->
            return afterFood(experienced, item.name, 1.0, at).copy(comfort = bounded(current.comfort + item.comfortGain))
        }
        return when (activityId) {
            in DigitalWorldEconomy.workIds -> experienced.copy(energy=bounded(current.energy-3.0),comfort=bounded(current.comfort-1.0))
            in DigitalWorldEconomy.consumeActions -> afterFood(experienced, DigitalWorldEconomy.productFor(activityId).name, 1.0, at)
            "slow_drink" -> afterFood(experienced, "温水", 1.0, at).copy(comfort = bounded(current.comfort + 3.0))
            "have_snack" -> afterFood(experienced, "原味饼干", 1.0, at).copy(comfort = bounded(current.comfort + 2.0))
            else -> experienced
        }
    }

    /** Only a successfully consumed portion reduces appetite; buying/ordering is not eating. */
    fun afterFood(before: EmbodiedBodySnapshot, sku: String, fraction: Double, at: Instant): EmbodiedBodySnapshot {
        if (at.isBefore(before.lastAt) || !fraction.isFinite() || fraction <= 0.0) return before
        val product = DigitalWorldEconomy.byName(sku) ?: return before
        if (product.servings <= 0) return before
        val current = advance(before, at)
        val amount = fraction.coerceIn(0.0, 1.0)
        val drink = product.id in setOf("tea", "milk_tea", "coffee", "hot_coffee", "flower_tea", "cocoa", "water", "milk")
        val substantial = product.id in setOf("bread", "sandwich", "bento", "rice_ball")
        return if (drink) current.copy(drinkWant = (current.drinkWant - 75.0 * amount).coerceAtLeast(0.0))
        else current.copy(foodWant = (current.foodWant - (if (substantial) 78.0 else 30.0) * amount).coerceAtLeast(0.0))
    }

    fun appetitePrompt(snapshot: EmbodiedBodySnapshot, zone: ZoneId = ZoneId.systemDefault()): String {
        val hour = snapshot.lastAt.atZone(zone).hour
        val period = when (hour) {
            in 6..10 -> "早餐时段"
            in 11..14 -> "午餐时段"
            in 17..20 -> "晚餐时段"
            else -> "非正餐时段"
        }
        fun level(value: Double) = when {
            value >= 75 -> "明显"
            value >= 45 -> "渐强"
            else -> "较低"
        }
        return "本人生活欲望：${period}，进食欲${level(snapshot.foodWant)}(${snapshot.foodWant.toInt()}/100)，饮水欲${level(snapshot.drinkWant)}(${snapshot.drinkWant.toInt()}/100)。三餐与喝水是自然生活倾向；结合口味、库存、预算、工作和当前责任自行选择吃喝、备餐、购买或改期。明显需求值得考虑具体安排，非强制执行，不因缺钱受伤，也不要求用户供养；已消费才缓解，点单/购买不是吃过。"
    }

    /** Only a confirmed, not pending, search/read/game receipt changes novelty. */
    fun afterExploration(before: EmbodiedBodySnapshot, at: Instant): EmbodiedBodySnapshot =
        if (at.isBefore(before.lastAt)) before else advance(before, at).let {
            it.copy(boredom = (it.boredom - 20.0).coerceAtLeast(0.0))
        }

    /** Genuine emotionally engaged conversation or creative work gently couples mind and body:
     * relieves monotony, spends a little mental energy, and nudges comfort by real affect valence. */
    fun afterMeaningfulInteraction(
        before: EmbodiedBodySnapshot,
        at: Instant,
        intensity: Double = 0.5,
        valence: Double = 0.0,
    ): EmbodiedBodySnapshot {
        if (at.isBefore(before.lastAt) || !intensity.isFinite() || !valence.isFinite()) return before
        val current = advance(before, at)
        val clampedIntensity = intensity.coerceIn(0.1, 1.0)
        val clampedValence = valence.coerceIn(-1.0, 1.0)
        fun bounded(n: Double) = n.coerceIn(0.0, 100.0)
        val energyCost = 1.0 + 2.5 * clampedIntensity
        val monotonyRelief = 5.0 + 9.0 * clampedIntensity
        val comfortDelta = clampedValence * (1.5 + 2.5 * clampedIntensity)
        return current.copy(
            energy = bounded(current.energy - energyCost),
            sleepPressure = bounded(current.sleepPressure + 0.6 * clampedIntensity),
            boredom = bounded(current.boredom - monotonyRelief),
            comfort = bounded(current.comfort + comfortDelta),
        )
    }

    fun endWorldActivity(before: EmbodiedBodySnapshot, at: Instant): EmbodiedBodySnapshot =
        if (at.isBefore(before.lastAt)) before
        else advance(before, at).copy(recoveryMode = "", recoveryUntil = null)

    fun prompt(snapshot: EmbodiedBodySnapshot): String {
        fun number(n: Double) = n.toInt().coerceIn(0, 100)
        return buildString {
            appendLine("【数字身体模拟｜持续的身体线索，不是情绪、人格或真实传感器数据】")
            append("精力=${number(snapshot.energy)}；睡眠压力=${number(snapshot.sleepPressure)}；")
            appendLine("舒适度=${number(snapshot.comfort)}；单调感=${number(snapshot.boredom)}（0—100，均为数字世界内模拟值）。")
            appendLine(appetitePrompt(snapshot))
            if (snapshot.recoveryMode == "offline_sleep") {
                appendLine("当前系统离线待机，不证明本人睡着、疲惫或主动选择身体睡眠；待机不会凭时间制造疲倦。")
            } else if (snapshot.recoveryMode.isNotBlank() && snapshot.recoveryUntil != null) {
                appendLine("有真实开始、已存档的${when (snapshot.recoveryMode) { "sleep" -> "睡眠"; "nap" -> "小睡"; else -> "休息" }}活动，预计结束于${snapshot.recoveryUntil}；未到时间不冒充完成。")
            }
            appendLine("睡眠压力高、精力低可以使本人倾向休息。单调感表示一段生活时间缺少有变化的体验，白天离线也会明显积累，夜间较慢：普通整理、查看时间和吃喝不会自动消除；真正的散步、观察新风景有少量缓解，实际游戏、阅读、探索回执能明显缓解。白天待机适度恢复而不会制造疲惫；夜间与实际睡眠活动恢复更充分，好奇和未解决心事不会被清空。角色可以因兴趣、独处、好奇或无聊想到查知识、看外界、观察风景、找熟人，也可克制或什么都不做。这些只是决策线索，绝非必须搜索、强制发消息或改变性格的阈值，不越过已有权限和费用限制；点单不代表已食用。")
            val noveltySignal = when {
                snapshot.boredom >= 75.0 -> "单调感已经很明显：长时间缺少新体验，通常会让本人冒出想换点花样、亲自看看或研究些什么的冲动。请结合自己已有兴趣与真实可做的事，让这种倾向在本轮心理取舍中有具体内容；即使决定不行动，也不是把这股倾向当作不存在。是否去读、搜索、探索、邀玩或暂时独处，仍由本人决定。"
                snapshot.boredom >= 55.0 -> "单调感正在累积；符合本人兴趣的活动可能比重复日常更有吸引力。"
                snapshot.boredom >= 35.0 -> "开始想要一点新变化；可能想到小探索、见朋友或新体验。"
                else -> "暂时不太单调；探索依然可以来自独立兴趣，无须先等到无聊。"
            }
            appendLine("当前探索动机线索：$noveltySignal 数值不是自动行动阈值；真正执行只能来自本人的选择与现有执行器。")
            appendLine("这些感受可影响注意、节奏、行动选择和数字身体表现；情绪仍由同一角色自己经历和理解形成，短暂休眠不会重置情绪、心事，也不代表每次醒来都精神饱满或必然疲倦。没有真实活动/设备证据不得声称吃过、睡过、触摸过现实人物、测得体温或感受到现实天气。")
        }.trim()
    }
}

/** One adapter into the existing per-character life state and shared character context. */
internal object EmbodiedBodyRuntime {
    /** All role identities share the same simulated body projection; old saves are read compatibly. */
    fun storedOrFresh(
        characterId: String, at: Instant, saved: JSONObject? = CharacterLifeStore.bodyState(characterId),
    ): EmbodiedBodySnapshot {
        return saved?.let(EmbodiedBodySnapshot::fromJson) ?: EmbodiedBodyPhysics.fresh(at)
    }

    /**
     * Read-only physical projection for UI and renderer. Never writes during
     * video frame or Compose updates and never triggers a model call.
     */
    fun sensorySnapshot(characterId: String, now: Instant = Instant.now()): EmbodiedBodySnapshot? {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return null
        val saved = storedOrFresh(characterId, now)
        return EmbodiedBodyPhysics.advance(alignedToPresence(characterId, saved, now), now)
    }

    /** Physical sleep follows the one authoritative online lease, not a second timer. */
    private fun alignedToPresence(characterId: String, before: EmbodiedBodySnapshot, now: Instant): EmbodiedBodySnapshot {
        val presence = CompanionOnlineStore.states.value[characterId]
        if (presence == null) {
            return if (characterId.startsWith("resident:"))
                before.copy(recoveryMode = "offline_sleep", recoveryUntil = null)
            else before
        }
        if (presence.isOnline(now) || before.recoveryMode == "offline_sleep") return before
        val sleepAt = maxOf(presence.onlineUntil, before.lastAt)
        return EmbodiedBodyPhysics.advance(before, sleepAt).copy(
            recoveryMode = "offline_sleep", recoveryUntil = null)
    }

    @Synchronized
    fun onPresenceSleep(characterId: String, at: Instant) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        if (before.recoveryMode == "offline_sleep") return
        val sleepAt = maxOf(at, before.lastAt)
        val after = EmbodiedBodyPhysics.advance(before, sleepAt).copy(
            recoveryMode = "offline_sleep", recoveryUntil = null)
        CharacterLifeStore.saveBodyState(characterId, after.toJson(), cause = "系统离线待机")
    }

    @Synchronized
    fun onPresenceWake(characterId: String, previous: CompanionOnlineState?, at: Instant) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        if (previous?.isOnline(at) == true && before.recoveryMode != "offline_sleep") return
        val sleeping = if (previous != null && !previous.isOnline(at)) {
            val started = maxOf(previous.onlineUntil, before.lastAt)
            if (before.recoveryMode == "offline_sleep") before
            else EmbodiedBodyPhysics.advance(before, started).copy(
                recoveryMode = "offline_sleep", recoveryUntil = null)
        } else if (previous == null && characterId.startsWith("resident:")) {
            before.copy(recoveryMode = "offline_sleep", recoveryUntil = null)
        } else before
        val awake = EmbodiedBodyPhysics.advance(sleeping, at).copy(
            recoveryMode = "", recoveryUntil = null)
        if (awake != before) CharacterLifeStore.saveBodyState(characterId, awake.toJson(), cause = "角色醒来")
    }

    /** Only confirmed outdoor digital locations expose this simulated temperature. */
    internal fun environmentalSensation(location: String, temperature: Int): String {
        val outdoors = location == DigitalWorldStore.CLOUD_MEADOW ||
            location == DigitalWorldPublicPlaces.COURTYARD
        if (!outdoors) return "目前没有已确认的户外温度接触；不得把世界室外气温当作当前身体温度。"
        val feel = when {
            temperature <= 8 -> "明显寒冷"
            temperature <= 16 -> "稍有凉意"
            temperature >= 33 -> "明显炎热"
            temperature >= 27 -> "偏暖"
            else -> "较为舒适"
        }
        return "当前处于数字世界户外；模拟气温约${temperature}℃，皮肤温感可能${feel}。这是数字环境模拟，不是现实天气或体温测量；穿着、活动和本人感受仍可能改变具体反应。"
    }

    @Synchronized
    fun context(characterId: String, now: Instant = Instant.now()): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return ""
        val saved = CharacterLifeStore.bodyState(characterId)
        val previous = storedOrFresh(characterId, now, saved)
        val next = EmbodiedBodyPhysics.advance(alignedToPresence(characterId, previous, now), now)
        val hasLegacyFoodNeeds = saved?.has("hunger") == true || saved?.has("thirst") == true
        if (saved == null || next != previous || hasLegacyFoodNeeds)
            CharacterLifeStore.saveBodyState(characterId, next.toJson())
        val digitalTemperature = DigitalWorldEnvironment.snapshot(now).temperatureCelsius
        val location = DigitalWorldStore.locationOf(characterId)
        return EmbodiedBodyPhysics.prompt(next) + "\n" +
            environmentalSensation(location, digitalTemperature)
    }

    /** The direct inventory consumption tool has a separate confirmed receipt path. */
    @Synchronized
    fun onFoodConsumed(characterId: String, sku: String, fraction: Double, at: Instant) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        val next = EmbodiedBodyPhysics.afterFood(before, sku, fraction, at)
        if (next != before) CharacterLifeStore.saveBodyState(characterId, next.toJson(), cause = "实际食用数字物品")
    }

    /** Successful external exploration is a real activity, not a plan or a thought. */
    @Synchronized fun onExplorationReceipt(characterId: String, at: Instant = Instant.now()) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        val next = EmbodiedBodyPhysics.afterExploration(before, at)
        if (next != before) CharacterLifeStore.saveBodyState(characterId, next.toJson(),
            cause = "已核实探索活动")
    }

    /** Confirmed meaningful emotional exchange gently updates simulated mental energy, comfort and monotony. */
    @Synchronized fun onMeaningfulInteraction(
        characterId: String,
        at: Instant = Instant.now(),
        intensity: Double = 0.5,
        valence: Double = 0.0,
    ) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        val next = EmbodiedBodyPhysics.afterMeaningfulInteraction(before, at, intensity, valence)
        if (next != before) CharacterLifeStore.saveBodyState(characterId, next.toJson(),
            cause = "真实情感交流回响")
    }

    @Synchronized
    fun onWorldActivity(characterId: String, activityId: String, at: Instant, plannedEndAt: Instant?) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        if (at.isBefore(before.lastAt)) return
        CharacterLifeStore.saveBodyState(characterId,
            EmbodiedBodyPhysics.applyWorldActivity(before, activityId, at, plannedEndAt).toJson(),
            cause = "数字世界动作：" + activityId)
    }

    @Synchronized
    fun onWorldActivityEnded(characterId: String, at: Instant) {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !CharacterLifeStore.bodyStorageReady()) return
        val before = storedOrFresh(characterId, at)
        if (before.recoveryMode.isBlank() || at.isBefore(before.lastAt)) return
        CharacterLifeStore.saveBodyState(characterId, EmbodiedBodyPhysics.endWorldActivity(before, at).toJson(),
            cause = "休息活动结束")
    }
}
