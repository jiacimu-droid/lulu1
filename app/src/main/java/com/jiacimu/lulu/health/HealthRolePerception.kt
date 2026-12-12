package com.jiacimu.lulu.health

import android.content.Context
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.RoleDeviceGrants
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class HealthSleepObservation(
    val date: LocalDate,
    val sleepStart: Instant?,
    val wakeTime: Instant?,
    val sleepMinutes: Int?,
    val deepSleepMinutes: Int?,
    val lightSleepMinutes: Int?,
    val remSleepMinutes: Int?,
    val awakeMinutes: Int?,
    val sleepScore: Int?,
    val importedAt: Instant?,
) {
    fun clock(value: Instant?): String = value
        ?.atZone(ZoneId.systemDefault())
        ?.format(DateTimeFormatter.ofPattern("HH:mm"))
        ?: "—"

    fun durationLabel(): String = sleepMinutes?.let { minutes ->
        val hours = minutes / 60
        val remainder = minutes % 60
        when {
            hours <= 0 -> "${remainder}分钟"
            remainder == 0 -> "${hours}小时"
            else -> "${hours}小时${remainder}分钟"
        }
    } ?: "—"

    fun rawFact(): String = buildString {
        append("日期=$date；实际入睡=${clock(sleepStart)}；实际起床=${clock(wakeTime)}")
        append("；实际睡眠=${durationLabel()}")
        val stages = buildList {
            deepSleepMinutes?.let { add("深睡${it}分钟") }
            lightSleepMinutes?.let { add("浅睡${it}分钟") }
            remSleepMinutes?.let { add("REM${it}分钟") }
            awakeMinutes?.let { add("清醒${it}分钟") }
        }
        if (stages.isNotEmpty()) append("；睡眠结构=${stages.joinToString("、")}")
        sleepScore?.let { append("；睡眠评分=$it") }
        importedAt?.let {
            val syncTime = it.atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("M-d HH:mm"))
            append("；健康数据同步于$syncTime")
        }
    }
}

/** A single role-readable source for Health app facts across chat, perception, and Study. */
internal object HealthRolePerception {
    fun initialize(context: Context) {
        GadgetbridgeHealthStore.initialize(context.applicationContext)
    }

    private const val NO_GRANT = "角色未获健康读取授权"

    private fun allowed(context: Context, role: String): Boolean =
        RoleDeviceGrants.allowed(context, role, RoleDeviceGrants.HEALTH)

    // One immutable source per projection. A refresh, disconnect or revocation
    // during assembly must not mix two exports or publish stale observations.
    private fun current(context: Context, role: String, state: GadgetbridgeHealthState): Boolean =
        GadgetbridgeHealthStore.state.value === state && allowed(context, role)

    private inline fun projection(context: Context, role: String, render: (GadgetbridgeHealthState) -> String): String {
        if (!allowed(context, role)) return NO_GRANT
        initialize(context)
        val state = GadgetbridgeHealthStore.state.value
        val body = if (state.connected) render(state) else ""
        return if (current(context, role, state)) body else if (!allowed(context, role)) NO_GRANT else "健康来源已变化，等待重新读取"
    }

    private fun recentSleeps(state: GadgetbridgeHealthState, limit: Int = 7, now: Instant = Instant.now()): List<HealthSleepObservation> {
        return state.days
            .asSequence()
            .filter { value ->
                !value.date.isAfter(now.atZone(ZoneId.systemDefault()).toLocalDate()) &&
                    listOfNotNull(value.sleepStartEpochSeconds, value.sleepEndEpochSeconds)
                        .all { it <= now.epochSecond } &&
                    (value.sleepMinutes != null || value.sleepStartEpochSeconds != null ||
                        value.sleepEndEpochSeconds != null || value.deepSleepMinutes != null ||
                        value.lightSleepMinutes != null || value.remSleepMinutes != null)
            }
            .sortedBy(GadgetbridgeDaySummary::date)
            .toList()
            .takeLast(limit.coerceIn(1, 30))
            .map { day -> day.toSleepObservation(state.lastImportedAt) }
    }

    private fun GadgetbridgeDaySummary.toSleepObservation(importedAt: Instant?): HealthSleepObservation {
        val start = sleepStartEpochSeconds?.let(Instant::ofEpochSecond)
        val end = sleepEndEpochSeconds?.let(Instant::ofEpochSecond)
        val windowMinutes = if (start != null && end != null && end.isAfter(start)) {
            Duration.between(start, end).toMinutes().toInt().takeIf { it in 1..1_200 }
        } else null
        return HealthSleepObservation(
            date = date,
            sleepStart = start,
            wakeTime = end,
            sleepMinutes = sleepMinutes ?: windowMinutes,
            deepSleepMinutes = deepSleepMinutes,
            lightSleepMinutes = lightSleepMinutes,
            remSleepMinutes = remSleepMinutes,
            awakeMinutes = awakeSleepMinutes,
            sleepScore = sleepScore,
            importedAt = importedAt,
        )
    }

    fun sleepJudgmentContext(context: Context, role: String, observation: HealthSleepObservation): String =
        projection(context, role) { state ->
            val sleeps = recentSleeps(state)
            if (observation !in sleeps) return@projection ""
            buildString {
                appendLine("本次真实记录：${observation.rawFact()}")
                val history = sleeps.filter { it.date < observation.date }.takeLast(6)
                if (history.isNotEmpty()) {
                    appendLine("此前睡眠趋势（用于判断真实进步，不是固定达标线）：")
                    history.forEach { item ->
                        val sleepAt = item.clock(item.sleepStart)
                        val wakeAt = item.clock(item.wakeTime)
                        appendLine("- ${item.date}：入睡$sleepAt，起床$wakeAt，睡眠${item.durationLabel()}")
                    }
                }
            }.trim()
        }

    fun context(context: Context, role: String, now: Instant = Instant.now()): String =
        projection(context, role) { state -> render(state, now) }

    private fun render(state: GadgetbridgeHealthState, now: Instant): String {
        val today = now.atZone(ZoneId.systemDefault()).toLocalDate()
        val day = state.days.filter { !it.date.isAfter(today) }.maxByOrNull { it.date }
        val sleeps = recentSleeps(state, now = now)
        val sleep = sleeps.lastOrNull()
        if (day == null && sleep == null && state.activitySamples.isEmpty())
            return "健康 App 已连接，但暂时没有可读数据"
        val facts = buildList {
            add("健康来源=已导入的健康记录；导入时间不等于实际测量时间")
            sleep?.let { add("最近一次睡眠：${it.rawFact()}") }
            add(recentActivityContext(state.activitySamples, now))
            val trend = sleeps.dropLast(1).takeLast(3)
            if (trend.isNotEmpty()) {
                add(
                    "此前睡眠=" + trend.joinToString("；") { item ->
                        val sleepAt = item.clock(item.sleepStart)
                        val wakeAt = item.clock(item.wakeTime)
                        "${item.date} 入睡$sleepAt 起床$wakeAt ${item.durationLabel()}"
                    },
                )
            }
            day?.let { add("以下为${it.date}的日汇总（${if (it.date == today) "当天已导入部分" else "历史数据，不代表今天"}）") }
            day?.steps?.takeIf { it > 0 }?.let { add("步数=$it") }
            day?.calories?.let { add("活动热量=${it}千卡") }
            day?.distanceMeters?.let { meters ->
                add(
                    if (meters >= 1_000) {
                        "活动距离=${"%.2f".format(Locale.getDefault(), meters / 1_000f)}公里"
                    } else {
                        "活动距离=${meters}米"
                    },
                )
            }
            day?.activeMinutes?.let { add("活跃=${it}分钟") }
            day?.floorsClimbed?.let { add("爬楼=${it}层") }
            day?.minimumHeartRate?.let { min -> add("心率范围=$min—${day.maximumHeartRate ?: min}次/分") }
            day?.averageHeartRate?.let { add("平均心率=${it}次/分") }
            day?.restingHeartRate?.let { add("静息心率=${it}次/分") }
            day?.spo2?.let { add("血氧=$it%") }
            day?.stress?.let { add("压力=$it") }
            day?.hrvMillis?.let { add("HRV=${it}毫秒") }
            day?.respiratoryRate?.let { add("呼吸率=${it}次/分") }
            day?.skinTemperatureCelsius?.let { add("皮肤温度=$it℃") }
            day?.bodyEnergy?.let { add("身体能量=$it") }
            if (day?.systolicBloodPressure != null || day?.diastolicBloodPressure != null) {
                add("血压=${day?.systolicBloodPressure ?: "—"}/${day?.diastolicBloodPressure ?: "—"}mmHg")
            }
        }
        val sync = state.lastImportedAt?.atZone(ZoneId.systemDefault())
            ?.format(DateTimeFormatter.ofPattern("M-d HH:mm"))
            ?: "未知"
        return facts.joinToString("；") +
            "；健康 App最后同步=$sync。手环再次导出前，数据可能保持不变。"
    }

    internal fun recentActivityContext(samples: List<GadgetbridgeActivitySample>, now: Instant): String = buildString {
        val end = now.epochSecond
        val valid = samples.filter { it.epochSeconds in (end - 7200)..end }
        val heartSamples = valid.filter { (it.heartRate ?: 0) in 25..240 }
            .groupBy { it.epochSeconds }
            .mapNotNull { (_, rows) ->
                // Conflicting readings at the same instant cannot be resolved by row order.
                rows.firstOrNull()?.takeIf { rows.map { row -> row.heartRate }.distinct().size == 1 }
            }.sortedBy { it.epochSeconds }
        val heart = heartSamples.lastOrNull()
        if (heart == null) append("近2小时心率采样未知")
        else {
            val at = Instant.ofEpochSecond(heart.epochSeconds)
            append("最近导入心率样本=${heart.heartRate}次/分；采样于$at（距今${(end - heart.epochSeconds) / 60}分钟，非实时心率）")
        }
        for (minutes in listOf(30, 60)) {
            val rows = valid.filter { it.epochSeconds > end - minutes * 60L && it.steps != null }
            append("；近${minutes}分钟")
            if (rows.isEmpty()) append("无可用步数采样，活动未知")
            else {
                val latest = rows.maxOf { it.epochSeconds }
                append("已导入${rows.size}条步数样本，记录合计${rows.sumOf { it.steps!!.toLong() }}步，最新采样于${Instant.ofEpochSecond(latest)}（覆盖可能不完整，不代表全部活动）")
            }
        }
        append("；不得仅凭心率、步数或缺样判断焦虑、疲劳、清醒或入睡")
        append(heartTrendCue(heartSamples, end))
    }

    /** Read-only numeric comparisons, not a diagnosis or an estimate of live heart rate. */
    private fun heartTrendCue(samples: List<GadgetbridgeActivitySample>, end: Long): String = buildString {
        for (minutes in listOf(30, 60)) {
            val rows = samples.filter { it.epochSeconds > end - minutes * 60L }
            append("；近${minutes}分钟心率")
            if (rows.isEmpty()) append("无采样")
            else if (rows.size == 1) append("仅1个测量点，变化未知")
            else {
                val values = rows.mapNotNull { it.heartRate }
                append("${rows.size}个测量点，范围${values.minOrNull()}—${values.maxOrNull()}次/分")
                append("，首末${values.first()}→${values.last()}（采样相隔${(rows.last().epochSeconds - rows.first().epochSeconds) / 60}分钟）")
            }
        }
        append("；仅比较已测样本，非连续监测")
    }

    /** Review gets fresh samples and dated sleep first; daily summaries cannot crowd them out. */
    fun reviewContext(context: Context, role: String, now: Instant = Instant.now()): String =
        projection(context, role) { state ->
            buildList {
                add("已导入健康记录（测量时间不等于同步时间）")
                recentSleeps(state, limit = 1, now = now).lastOrNull()?.let { add("最近睡眠：${it.rawFact()}") }
                add(recentActivityContext(state.activitySamples, now))
            }.joinToString("；")
        }

    fun recordLatestSleep(context: Context, characterId: String): HealthSleepObservation? {
        if (!allowed(context, characterId)) return null
        initialize(context)
        val state = GadgetbridgeHealthStore.state.value
        if (!state.connected) return null
        val observations = recentSleeps(state)
        observations.forEach { observation ->
            val identity = listOf(
                observation.date.toString(),
                observation.sleepStart?.epochSecond?.toString().orEmpty(),
                observation.wakeTime?.epochSecond?.toString().orEmpty(),
            ).joinToString("-")
            if (!current(context, characterId, state)) return null
            SharedExperienceTimeline.record(
                eventId = "health-sleep-${characterId.hashCode()}-$identity",
                characterId = characterId,
                channel = "健康感知",
                speaker = "健康 App",
                content = observation.rawFact(),
                occurredAt = observation.wakeTime ?: observation.importedAt ?: Instant.now(),
                triggerExtraction = false,
            )
        }
        return observations.lastOrNull()?.takeIf { current(context, characterId, state) }
    }
}
