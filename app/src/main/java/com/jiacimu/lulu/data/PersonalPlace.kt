package com.jiacimu.lulu.data

import java.time.Instant
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class PersonalPlace(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
    val address: String = "",
    val addressSource: String = "",
) {
    companion object {
        const val RADIUS_METERS = 150
        const val MAX_NAME_LENGTH = 20
        const val MAX_ADDRESS_LENGTH = 300
        fun cleanAddress(value: String): String = value.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("").trim().take(MAX_ADDRESS_LENGTH)
        const val MAX_PLACES = 12
        const val MAX_ANCHOR_ERROR_METERS = 75
        const val MAX_FIX_AGE_MILLIS = 120_000L
        private const val MAX_OBSERVATION_ERROR_METERS = 100

        fun validName(name: String): Boolean = name.isNotBlank() && name.length <= MAX_NAME_LENGTH &&
            name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

        fun identify(places: List<PersonalPlace>, fix: DevicePositionObservation?, nowMillis: Long): Observation {
            if (fix == null || fix.observedAt <= 0L || nowMillis - fix.observedAt !in 0L..MAX_FIX_AGE_MILLIS ||
                !validCoordinates(fix.latitude, fix.longitude)) return Observation(Status.NoFix)
            if (fix.accuracyMeters <= 0.0 || fix.accuracyMeters > MAX_OBSERVATION_ERROR_METERS ||
                !fix.accuracyMeters.isFinite()) return Observation(Status.Uncertain, fix.observedAt)

            val nearby = places.mapNotNull { place ->
                val distance = place.distanceFrom(fix)
                val error = fix.accuracyMeters + place.accuracyMeters
                if (distance - error > RADIUS_METERS) null else place to (distance + error <= RADIUS_METERS)
            }
            if (nearby.isEmpty()) return Observation(Status.Outside, fix.observedAt)
            val confirmed = nearby.singleOrNull()?.takeIf { it.second }?.first
            return if (confirmed == null) {
                // A single plausible place with its measured center inside the range
                // is useful evidence, but not a confirmed match. Never pick between overlaps.
                val candidate = nearby.singleOrNull()?.first?.takeIf { it.distanceFrom(fix) <= RADIUS_METERS }
                Observation(Status.Uncertain, fix.observedAt, candidateName = candidate?.name)
            } else Observation(Status.Matched, fix.observedAt, confirmed.name)
        }

        fun validCoordinates(latitude: Double, longitude: Double): Boolean =
            latitude in -90.0..90.0 && longitude in -180.0..180.0
    }

    enum class Status { Matched, Outside, Uncertain, NoFix }

    data class Observation(
        val status: Status, val capturedAt: Long? = null, val name: String? = null,
        val candidateName: String? = null,
    ) {
        fun summary(): String = when (status) {
            Status.Matched -> "设备位于「$name」范围内"
            Status.Outside -> "设备在已标记的常用地点范围外"
            Status.Uncertain -> candidateName?.let { "设备可能位于「$it」附近，定位误差较大，尚未确认" }
                ?: "根据本次定位无法确认常用地点"
            Status.NoFix -> "暂无新鲜定位，当前常用地点未知"
        }

        fun render(places: List<PersonalPlace>): String = buildString {
            append("【用户标记的现实常用地点】")
            append(places.joinToString("、") { "「${it.name}」" })
            append("（由用户亲自命名，属于用户现实生活中的地点，不是角色自己的地点）。")
            places.forEach { place ->
                append("\n「${place.name}」：")
                append(place.address.ifBlank { "地址暂未解析，可使用参考坐标" })
                if (place.address.isNotBlank()) append("（来源：${if (place.addressSource == "user") "用户填写" else "地图估计地址"}）")
                append("；参考坐标(WGS84，经度,纬度)=")
                append(java.lang.String.format(java.util.Locale.US, "%.6f,%.6f", place.longitude, place.latitude))
                append("；保存定位精度约${place.accuracyMeters.toInt()}米。")
            }
            append("\n当前位置匹配：${summary()}。")
            capturedAt?.let { append("定位采样时间=${Instant.ofEpochMilli(it)}。") }
            append("地点名称来自用户标记，范围只反映手机位置，无法确认楼层或房间。明确匹配时直接采用用户标记的名称理解当前位置，无需例行追问；可能匹配时可自然使用该名称并保留不确定性。地点是否匹配不影响地点档案的长期有效性；这些是静态参照，不是当前用户位置。地理推理可使用地址和坐标，真实道路距离与方向需查地图，不凭直线距离猜路线。")
        }
    }

    private fun distanceFrom(fix: DevicePositionObservation): Double {
        val a = sin(Math.toRadians(fix.latitude - latitude) / 2)
        val b = sin(Math.toRadians(fix.longitude - longitude) / 2)
        val h = a * a + cos(Math.toRadians(latitude)) * cos(Math.toRadians(fix.latitude)) * b * b
        return 12_742_000 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
