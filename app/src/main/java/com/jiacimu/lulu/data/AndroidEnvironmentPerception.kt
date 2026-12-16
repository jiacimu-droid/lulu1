package com.jiacimu.lulu.data

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Local, bounded observations. No additional model call, sensor stream, or private memory store. */
internal object AndroidEnvironmentPerception {
    const val SENSORS = "sensors"
    const val SCHEDULE = "schedule"
    const val CALENDAR = "calendar"
    private const val PREFS = "lulu_android_environment_v1"

    fun enabled(context: Context, key: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, false)

    fun setEnabled(context: Context, key: String, enabled: Boolean) {
        require(key in setOf(SENSORS, SCHEDULE, CALENDAR))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, enabled).apply()
    }

    internal fun roleAllowed(context: Context, characterId: String): Boolean =
        CapabilityRegistry.find("get_battery")?.let {
            CapabilityRegistry.allows(context, characterId, it, userRequested = false)
        } == true

    internal data class SensorObservation(
        val at: Instant,
        val orientation: String,
        val lightLux: Float?,
        val moving: Boolean?,
    )

    private val lastSensorByRole = java.util.concurrent.ConcurrentHashMap<String, SensorObservation>()
    private data class CachedSensorReport(val atElapsedMillis: Long, val text: String)
    private val lastSensorReportByRole = java.util.concurrent.ConcurrentHashMap<String, CachedSensorReport>()
    private const val SENSOR_REUSE_WINDOW_MILLIS = 15_000L

    internal fun describeSensorDelta(previous: SensorObservation?, current: SensorObservation): String {
        if (previous == null) return ""
        val elapsedSeconds = java.time.Duration.between(previous.at, current.at).seconds
        if (elapsedSeconds < 10L || elapsedSeconds > 4L * 3600L) return ""
        val minutes = (elapsedSeconds / 60L).coerceAtLeast(1L)
        val changes = mutableListOf<String>()
        val prevLight = previous.lightLux?.takeIf { it.isFinite() && it >= 0f }
        val curLight = current.lightLux?.takeIf { it.isFinite() && it >= 0f }
        if (prevLight != null && curLight != null) {
            when {
                prevLight >= 80f && curLight <= 15f -> changes += "环境光较约${minutes}分钟前明显转暗"
                prevLight <= 15f && curLight >= 80f -> changes += "环境光较约${minutes}分钟前明显变亮"
            }
        }
        if (previous.orientation != current.orientation &&
            !previous.orientation.contains("未知") && !current.orientation.contains("未知")) {
            changes += "手机姿态由「${previous.orientation}」变为「${current.orientation}」"
        }
        if (previous.moving != null && current.moving != null && previous.moving != current.moving) {
            changes += if (current.moving) "设备由相对静止转为出现移动" else "设备由移动转为相对静止"
        }
        return if (changes.isEmpty()) "" else "较上次观测变化（仅客观设备变化）：" + changes.joinToString("；")
    }

    internal data class Reading(val sensors: String, val other: String = "")

    /** Both normal perception and outcome review run off the main thread. */
    fun read(context: Context, characterId: String, now: Instant, compact: Boolean = false): Reading {
        val unavailable = Reading("手机传感器＝角色未获设备读取授权")
        if (!roleAllowed(context, characterId)) return unavailable
        val result = observe(context, now, compact, characterId)
        return result.takeIf { roleAllowed(context, characterId) } ?: unavailable
    }

    fun ownerPreview(context: Context): String = observe(context, Instant.now(), false, "").let {
        listOf(it.sensors, it.other).filter(String::isNotBlank).joinToString("\n")
    }

    private fun observe(context: Context, now: Instant, compact: Boolean, characterId: String): Reading {
        val sensors = if (enabled(context, SENSORS)) runCatching { sensorContext(context, characterId) }
            .getOrDefault("手机传感器＝读取失败，状态未知") else null
        val other = scheduleAndCalendar(context, now, compact, ownerPreview = characterId.isBlank())
        return Reading(sensors?.takeIf { enabled(context, SENSORS) } ?: "手机传感器＝姿态与运动感知开关已关闭", other)
    }

    private fun scheduleAndCalendar(context: Context, now: Instant, compact: Boolean, ownerPreview: Boolean): String = buildList {
        if (enabled(context, SCHEDULE)) {
            val state = runCatching { scheduleContext(context, ownerPreview) }.getOrDefault("系统模式/闹钟读取失败；当前状态未知，不以旧记录代替")
            if (enabled(context, SCHEDULE)) add(state)
        }
        if (!compact && enabled(context, CALENDAR)) {
            val calendar = runCatching { calendarContext(context, now) }.getOrDefault("系统日历读取失败，日程未知")
            if (enabled(context, CALENDAR) && calendarGranted(context)) add(calendar)
            else if (enabled(context, CALENDAR)) add("系统日历未获读取权限")
        }
    }.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "【现实环境｜本轮读取的系统模式与日程】\n").orEmpty()

    internal data class Sample(val values: FloatArray, val elapsedNanos: Long)
    private val sensorTypes = listOf(Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER,
        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_LINEAR_ACCELERATION)

    private fun sensorContext(context: Context, characterId: String = ""): String {
        val elapsedNow = SystemClock.elapsedRealtime()
        if (characterId.isNotBlank()) {
            lastSensorReportByRole[characterId]?.takeIf {
                elapsedNow >= it.atElapsedMillis && elapsedNow - it.atElapsedMillis <= SENSOR_REUSE_WINDOW_MILLIS
            }?.let { return it.text }
        }
        val manager = context.getSystemService(SensorManager::class.java) ?: return "手机传感器＝系统服务不可用"
        val available = sensorTypes.mapNotNull { manager.getDefaultSensor(it) }
        if (available.isEmpty()) return "手机传感器＝设备未提供所需传感器"
        val samples = mutableMapOf<Int, MutableList<Sample>>()
        val lock = Any()
        val thread = HandlerThread("lulu-environment-sample").apply { start() }
        val started = SystemClock.elapsedRealtimeNanos()
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (event.timestamp < started || event.values.any { !it.isFinite() }) return
                synchronized(lock) {
                    val rows = samples.getOrPut(event.sensor.type) { mutableListOf() }
                    if (rows.size < 32) rows.add(Sample(event.values.copyOf(), event.timestamp))
                }
            }
        }
        val hasGravity = available.any { it.type == Sensor.TYPE_GRAVITY || it.type == Sensor.TYPE_ACCELEROMETER }
        val hasMotionOrLight = available.any {
            it.type == Sensor.TYPE_GYROSCOPE || it.type == Sensor.TYPE_LINEAR_ACCELERATION || it.type == Sensor.TYPE_LIGHT
        }
        try {
            val handler = Handler(thread.looper)
            available.forEach { manager.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI, handler) }
            // Stop early once core orientation/motion/light samples arrive instead of always sleeping 650ms.
            val deadline = SystemClock.elapsedRealtime() + 500L
            val minWait = SystemClock.elapsedRealtime() + 200L
            while (SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(50)
                if (SystemClock.elapsedRealtime() >= minWait) {
                    val ready = synchronized(lock) {
                        val gravityReady = !hasGravity ||
                            samples.containsKey(Sensor.TYPE_GRAVITY) || samples.containsKey(Sensor.TYPE_ACCELEROMETER)
                        val otherReady = !hasMotionOrLight ||
                            samples.containsKey(Sensor.TYPE_GYROSCOPE) ||
                            samples.containsKey(Sensor.TYPE_LINEAR_ACCELERATION) ||
                            samples.containsKey(Sensor.TYPE_LIGHT)
                        gravityReady && otherReady
                    }
                    if (ready) break
                }
            }
        } finally {
            manager.unregisterListener(listener)
            thread.quitSafely()
        }
        val observed = synchronized(lock) { samples.mapValues { it.value.toList() } }
        val at = Instant.now()
        if (observed.isEmpty()) return "手机传感器采样结束=$at；本轮没有可用样本，手机姿态未知（后台或系统限制可能影响上报）"
        val gravity = observed[Sensor.TYPE_GRAVITY]?.lastOrNull()?.values
            ?: observed[Sensor.TYPE_ACCELEROMETER]?.lastOrNull()?.values
        val gyro = observed[Sensor.TYPE_GYROSCOPE].orEmpty().mapNotNull { magnitude(it.values) }
        val linear = observed[Sensor.TYPE_LINEAR_ACCELERATION].orEmpty().mapNotNull { magnitude(it.values) }
        val light = observed[Sensor.TYPE_LIGHT]?.lastOrNull()?.values?.firstOrNull()
        val proximity = observed[Sensor.TYPE_PROXIMITY]?.lastOrNull()?.values?.firstOrNull()
        val maxRange = available.firstOrNull { it.type == Sensor.TYPE_PROXIMITY }?.maximumRange
        val orientationLabel = gravity?.let(::orientation) ?: "未知"
        val moving = if (gyro.isNotEmpty() || linear.isNotEmpty())
            (gyro.maxOrNull() ?: 0f) >= 0.45f || (linear.maxOrNull() ?: 0f) >= 0.65f else null
        val currentObs = SensorObservation(at, orientationLabel, light?.takeIf { it.isFinite() && it >= 0f }, moving)
        val delta = if (characterId.isNotBlank()) {
            val prev = lastSensorByRole.put(characterId, currentObs)
            describeSensorDelta(prev, currentObs)
        } else ""
        return buildString {
            append("手机传感器采样结束=$at（短时客观设备观测；非连续监测）")
            append("；手机姿态=$orientationLabel")
            gravity?.let(::screenInclination)?.let { append("（屏幕平面与水平面约${it}°）") }
            append("；陀螺仪=${motionLabel(gyro, "rad/s")}")
            append("；线性加速度=${motionLabel(linear, "m/s²")}")
            append("；环境光=${light?.takeIf { it >= 0 }?.let { "${decimal(it)} lux" } ?: "未知"}")
            append("；距离传感器=${proximityLabel(proximity, maxRange)}")
            if (delta.isNotBlank()) append("；$delta")
            append("；只能描述手机，不能断言人正在躺着、运动或睡着；锁屏/后台/缺硬件可能无样本")
        }.also { report ->
            if (characterId.isNotBlank()) {
                lastSensorReportByRole[characterId] = CachedSensorReport(SystemClock.elapsedRealtime(), report)
            }
        }
    }

    internal fun orientation(values: FloatArray): String {
        if (values.size < 3 || values.take(3).any { !it.isFinite() }) return "未知"
        val (x, y, z) = values
        val norm = magnitude(values) ?: return "未知"
        if (norm !in 7f..13f) return "运动中或重力样本不可靠，未知"
        if (abs(z) / norm >= 0.85f) return if (z > 0) "近水平，屏幕朝上" else "近水平，屏幕朝下"
        if (abs(y) / norm >= 0.85f) return "近竖直，手机纵向"
        if (abs(x) / norm >= 0.85f) return "近竖直，手机横向"
        return "倾斜"
    }

    internal fun screenInclination(values: FloatArray): Int? {
        val norm = magnitude(values)?.takeIf { it in 7f..13f } ?: return null
        return Math.toDegrees(acos((abs(values[2]) / norm).coerceIn(0f, 1f).toDouble())).roundToInt()
    }

    private fun magnitude(v: FloatArray): Float? =
        if (v.size < 3 || v.take(3).any { !it.isFinite() }) null
        else sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).takeIf { it.isFinite() }

    private fun decimal(n: Float) = String.format(Locale.ROOT, "%.2f", n)

    internal fun motionLabel(values: List<Float>, unit: String): String {
        val valid = values.filter { it.isFinite() && it >= 0 }
        return if (valid.isEmpty()) "未知" else
            "${valid.size}个样本，峰值${decimal(valid.maxOrNull()!!)} $unit（仅设备运动）"
    }

    internal fun proximityLabel(value: Float?, maxRange: Float?): String {
        if (value == null || maxRange == null || !value.isFinite() || !maxRange.isFinite() ||
            value < 0 || maxRange <= 0) return "未知"
        return if (value < maxRange) "近物，读数${decimal(value)} cm" else "未检测到近物"
    }

    private fun scheduleContext(context: Context, ownerPreview: Boolean): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        val dnd = when (manager?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "全部通知"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "仅优先通知"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "勿扰"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "仅闹钟"
            else -> "未知"
        }
        val audio = context.getSystemService(AudioManager::class.java)
        val ringer = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "响铃"
            AudioManager.RINGER_MODE_VIBRATE -> "振动"
            AudioManager.RINGER_MODE_SILENT -> "静音"
            else -> "未知"
        }
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val next = alarmManager?.nextAlarmClock
        val observedAt = Instant.now()
        val description = if (alarmManager == null) "系统服务不可用；状态未知"
            else nextAlarmDescription(next?.triggerTime, next?.showIntent?.creatorPackage,
                context.packageName, observedAt, ownerPreview)
        return "系统勿扰=$dnd；铃声=$ringer；Android闹钟登记观测（采集=$observedAt）=$description。" +
            "此接口不读取时钟App开关或全部闹钟。当前用户明确反馈优先于历史设备观测；" +
            "设备登记不是用户安排或角色履约证据，不改变已承担的叫醒责任。"
    }

    /** Android exposes app-registered alarm clocks too; a time alone is not user intent.
     * Do not expose another role's private schedule through the device observation. */
    internal fun nextAlarmDescription(triggerTime: Long?, creatorPackage: String?,
        ownPackage: String, now: Instant, ownerPreview: Boolean = false): String {
        if (triggerTime == null || triggerTime <= now.toEpochMilli()) return "无未来公开登记；时钟App启用状态未知"
        if (!creatorPackage.isNullOrBlank() && creatorPackage == ownPackage) {
            return "本应用注册的角色提醒/复查或闹钟；不是用户自行设置闹钟的证据；具体归属和时间以本人可见的角色日程、复查计划及闹钟记录为准"
        }
        val source = if (creatorPackage.isNullOrBlank()) "来源未知" else "其他应用的显示入口"
        // The show intent identifies its creator, not necessarily the alarm's registering app.
        // Keep unverified times out of automatic actor context; the owner can inspect raw diagnostics.
        val raw = if (ownerPreview) "；公开登记时间=${localTime(triggerTime)}；显示入口包名=${creatorPackage.orEmpty().ifBlank { "未知" }}" else ""
        return "$source；存在公开登记；时钟App启用状态未知；不能确认是否由用户亲自设置或会响铃$raw"
    }

    private fun calendarGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun localTime(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

    private fun calendarContext(context: Context, now: Instant): String {
        if (!calendarGranted(context)) return "系统日历未获读取权限"
        val begin = now.toEpochMilli()
        val end = begin + 24L * 60 * 60 * 1000
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, begin)
            ContentUris.appendId(it, end)
        }.build()
        // No descriptions, attendees, meeting links, account names, or locations are read.
        val columns = arrayOf(CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE, CalendarContract.Instances.ACCESS_LEVEL,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.STATUS)
        val rows: List<String> = context.contentResolver.query(uri, columns, null, null, CalendarContract.Instances.BEGIN + " ASC")
            ?.use { cursor ->
                buildList<String> {
                    while (size < 6 && cursor.moveToNext()) {
                        if (cursor.getInt(5) == CalendarContract.Events.STATUS_CANCELED) continue
                        val start = cursor.getLong(0)
                        val finish = cursor.getLong(1)
                        if (finish <= begin || start >= end || finish < start) continue
                        val access = cursor.getInt(3)
                        val title = calendarTitle(cursor.getString(2), access)
                        val time = if (cursor.getInt(4) == 1)
                            Instant.ofEpochMilli(start).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString() + " 全天"
                        else "${localTime(start)}—${localTime(finish)}"
                        add("$time $title")
                    }
                }
            } ?: return "系统日历暂不可读"
        return if (rows.isEmpty()) "系统日历未来24小时无可读日程（不代表没有其他安排）"
            else "系统日历未来24小时（最多6条，日程不等于实际发生）：${rows.joinToString("；")}"
    }

    internal fun calendarTitle(title: String?, access: Int): String =
        if (access != CalendarContract.Events.ACCESS_PUBLIC) "日程（非公开标题隐藏）"
        else title.orEmpty().replace(Regex("[\\r\\n]+"), " ").trim().take(60).ifBlank { "日程" }
}
