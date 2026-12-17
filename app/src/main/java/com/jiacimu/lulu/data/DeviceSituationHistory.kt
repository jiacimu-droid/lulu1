package com.jiacimu.lulu.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*

internal data class DeviceAppObservation(
    val packageName: String, val label: String, val observedAt: Long, val ownerDisplay: Boolean,
) {
    fun render(): String = "${label.take(40)}（${packageName.take(100)}；${DeviceSituationHistory.clock(observedAt)}；" +
        (if (ownerDisplay) "主屏窗口实际观察，不等于本人正在操作" else "系统历史打开事件，屏幕与操作者未知") + "）"
}

internal data class DevicePositionObservation(
    val observedAt: Long, val latitude: Double, val longitude: Double, val accuracyMeters: Double,
)

internal data class DeviceSituationFrame(
    val atMillis: Long, val screenInteractive: Boolean?, val app: DeviceAppObservation?,
    val position: DevicePositionObservation?,
)

/** Short-lived device observation working set, not memories or a second character state.
 * Sampling piggybacks on existing model inputs. No background polling, raw location persistence,
 * screenshot, or additional model call. System time and permissions are checked on every projection.
 */
internal object DeviceSituationHistory {
    private const val WINDOW = 60 * 60_000L
    private const val MAX_FRAMES = 16
    private val frames = linkedMapOf<String, List<DeviceSituationFrame>>()

    @Synchronized
    fun observe(
        characterId: String, current: DeviceSituationFrame, appAllowed: Boolean,
        locationAllowed: Boolean, excluded: (String) -> Boolean,
    ): String {
        if (!appAllowed && !locationAllowed) {
            frames.remove(characterId)
            return ""
        }
        val now = current.atMillis
        val next = merge(frames[characterId].orEmpty(), current, appAllowed, locationAllowed, excluded)
        frames.remove(characterId)
        frames[characterId] = next
        while (frames.size > 16) frames.remove(frames.keys.first())
        return render(next, now)
    }

    internal fun merge(
        previous: List<DeviceSituationFrame>, current: DeviceSituationFrame,
        appAllowed: Boolean, locationAllowed: Boolean, excluded: (String) -> Boolean,
    ): List<DeviceSituationFrame> {
        val now = current.atMillis
        return (previous + current).filter { it.atMillis in (now - WINDOW)..now }
            .map { frame ->
                frame.copy(
                    app = frame.app?.takeIf {
                        appAllowed && !excluded(it.packageName) && it.observedAt in (now - WINDOW)..frame.atMillis
                    },
                    position = frame.position?.takeIf {
                        locationAllowed && it.observedAt in (now - WINDOW)..frame.atMillis &&
                            it.latitude.isFinite() && it.latitude in -90.0..90.0 &&
                            it.longitude.isFinite() && it.longitude in -180.0..180.0 &&
                            it.accuracyMeters.isFinite() && it.accuracyMeters > 0
                    },
                )
            }.distinctBy { it.atMillis to it.app?.packageName }.sortedBy { it.atMillis }
            .takeLast(MAX_FRAMES)
    }

    internal fun clock(at: Long): String = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm:ss"))

    internal fun displacement(a: DevicePositionObservation, b: DevicePositionObservation): Double? {
        if (b.observedAt <= a.observedAt) return null
        val lat = Math.toRadians(b.latitude - a.latitude)
        val lon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(lat / 2).pow(2) + cos(Math.toRadians(a.latitude)) *
            cos(Math.toRadians(b.latitude)) * sin(lon / 2).pow(2)
        val distance = 12_742_000 * asin(sqrt(h.coerceIn(0.0, 1.0)))
        return distance.takeIf { it > a.accuracyMeters + b.accuracyMeters }
    }

    internal fun render(rows: List<DeviceSituationFrame>, now: Long): String = buildString {
        val valid = rows.filter { it.atMillis in (now - WINDOW)..now }
        val apps = valid.mapNotNull { it.app }
            .distinctBy { Triple(it.packageName, it.observedAt, it.ownerDisplay) }
            .sortedBy { it.observedAt }.takeLast(8)
        val positions = valid.mapNotNull { it.position }.distinctBy { it.observedAt }.sortedBy { it.observedAt }
        if (apps.isEmpty() && positions.isEmpty()) return@buildString
        appendLine("【连续现实观察｜最近一小时，按真实采样，不是连续监控】")
        val appRuns = mutableListOf<MutableList<DeviceAppObservation>>()
        apps.forEach { sample ->
            val last = appRuns.lastOrNull()?.lastOrNull()
            if (last != null && last.packageName == sample.packageName &&
                last.label == sample.label && last.ownerDisplay == sample.ownerDisplay)
                appRuns.last().add(sample)
            else appRuns.add(mutableListOf(sample))
        }
        appRuns.forEach { run ->
            val first = run.first()
            if (run.size == 1) appendLine("- 应用：${first.render()}")
            else appendLine("- 应用：${first.label.take(40)}（${first.packageName.take(100)}；" +
                "同应用独立采样=${run.joinToString("、") { clock(it.observedAt) }}；" +
                (if (first.ownerDisplay) "主屏窗口实际观察" else "系统历史打开事件，屏幕与操作者未知") +
                "；采样间状态未知，不等于持续停留或本人正在操作）")
        }
        val screen = valid.filter { it.screenInteractive != null }.fold(mutableListOf<DeviceSituationFrame>()) { changes, row ->
            if (changes.lastOrNull()?.screenInteractive != row.screenInteractive) changes.add(row)
            changes
        }.takeLast(4)
        if (screen.isNotEmpty()) appendLine("- 屏幕采样：" + screen.joinToString(" → ") {
            "${clock(it.atMillis)} ${if (it.screenInteractive == true) "可交互" else "不可交互"}"
        } + "（只反映设备，不证明人在使用或入睡）")
        val last = positions.lastOrNull()
        if (last != null) {
            appendLine("- 最新有效位置样本：${clock(last.observedAt)}，距今${(now - last.observedAt) / 60_000}分钟，精度约${last.accuracyMeters.toInt()}米")
            val prior = positions.dropLast(1).lastOrNull()
            if (prior != null) {
                val moved = displacement(prior, last)
                appendLine("- ${clock(prior.observedAt)}→${clock(last.observedAt)}：${if (moved == null) "两次定位差异不足以确认位移（不能断言停留）" else "两次设备定位相距约${moved.roundToLong()}米（直线距离，非路线、交通方式或目的地）"}")
            } else appendLine("- 暂无第二次独立定位样本；不能判断移动或到达")
        }
        append("这些线索可与前次聊天、心事及本人目标连续理解；新变化可引起本人好奇或关心，也可无关。不要把旧记录或同一定位缓存当新活动；主动求证仍需原授权，用户可能正在路上时不要要求立即回复。")
    }.trim()
}
