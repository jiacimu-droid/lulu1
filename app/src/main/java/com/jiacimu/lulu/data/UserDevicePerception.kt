package com.jiacimu.lulu.data

import android.Manifest
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.location.Location
import android.os.BatteryManager
import android.os.PowerManager
import android.view.Display
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.health.HealthRolePerception
import com.jiacimu.lulu.system.LuluAccessibilityService
import com.jiacimu.lulu.system.LuluLocationProvider
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluMediaPlayback
import com.jiacimu.lulu.ai.LuluMusicSensoryRuntime
import com.jiacimu.lulu.system.LuluNotificationListenerService
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Shared observed user state. Location is independent of any home zone. */
internal object UserDevicePerception {
    const val PHONE_EVIDENCE_HEADING = "【本轮用户手机实测】"
    private const val sleepEvidenceBoundary = "判断边界：先区分【客观设备实测】与【角色自身行为】。亮屏、设备可交互、锁屏、前台应用、触摸与传感器均为系统自动采集的主人手机客观状态（亮屏指手机此刻自己亮着，不是角色发消息或锁机造成的）；你发提醒、调用锁机、设闹钟或写心声都只是自身行为，绝不等同于主人已经放下手机或入睡。" +
        "近期触摸或应用交互说明当时有操作；主屏亮屏且未锁屏或近期确有交互时，与“已经睡着/放下手机”相矛盾，不得无视当前实测、仅凭夜深或旧心声就断定用户已睡着。" +
        "亮屏、熄屏、锁屏、手机姿态、无记录或无回复都不能确认入睡；" +
        "监督模式把应用拦回桌面或调低复查频率，只反映限制和复查状态。" +
        "有冲突时优先核对当前实测和用户最新原话。缺乏直接证据时，用户是否睡着留作未知。" +
        "承担督睡/监督责任且拿不准是否真去睡了时，若主屏可用且已获授权，应主动调用 capture_screen 查看当下单帧（或调用已授权的 look_camera）核实，以实际回执为准，不要锁完机就自以为对方睡着了。"

    internal data class ScreenReading(val displayState: Int?, val interactive: Boolean?, val keyguardLocked: Boolean?) {
        fun render(): String {
            val display = when (displayState) {
                Display.STATE_ON, Display.STATE_ON_SUSPEND -> "亮屏"
                Display.STATE_OFF -> "熄屏"
                Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "低功耗显示"
                else -> "未知"
            }
            val interaction = when (interactive) { true -> "可交互"; false -> "不可交互"; null -> "未知" }
            val lock = when (keyguardLocked) { true -> "锁屏中"; false -> "未锁屏"; null -> "未知" }
            return "主屏=$display；设备交互=$interaction；系统锁屏=$lock"
        }
    }

    internal data class Reading(
        val prompt: String,
        val phoneEvidence: String,
        val observedAt: Instant,
        val factsWithoutSamplingTime: String = prompt,
        val samplingTime: String = "",
    ) {
        fun timelineEvidence(channel: String, hasNewChat: Boolean, sceneCount: Int): String =
            "本次${channel}的手机观察\n采样开始=$observedAt\n$phoneEvidence\n" +
                "有新聊天：${if (hasNewChat) "有" else "无"}；新增场景观察：$sceneCount 条"
    }

    internal data class LocationReadCheck(val assembledAt: Instant, val sampleAt: Long?, val outcome: String)
    // Debug evidence of actual context assembly, not proof of model delivery.
    // No coordinates, address strings or location history are retained here.
    private val locationChecks = kotlinx.coroutines.flow.MutableStateFlow<Map<String, LocationReadCheck>>(emptyMap())
    val locationReadChecks = locationChecks.asStateFlow()
    @Synchronized private fun recordLocationCheck(role: String, check: LocationReadCheck) {
        locationChecks.value = locationChecks.value + (role to check)
    }
    internal fun shouldWarmLocation(context: Context): Boolean =
        LuluLocationProvider.backgroundAllowed(context) && LuluLocationProvider.systemEnabled(context) &&
            MigratedDomainStores.characters.settings.value.keys.any { role ->
                ProactivePerceptionPolicyStore.get(role).enabled && locationObservationAllowed(context, role)
            }

    /** Keep a real recent fix ready without waking a model or requiring a home reference. */
    internal suspend fun warmLocation(context: Context) {
        // Location permission is readiness only; never warm the GPS.
    }
    suspend fun context(context: Context, characterId: String, now: Instant = Instant.now()): String =
        read(context, characterId, now).prompt

    suspend fun read(context: Context, characterId: String, now: Instant): Reading = withContext(Dispatchers.IO) {
        UserInteractionPresenceStore.initialize(context)
        HealthRolePerception.recordLatestSleep(context, characterId)
        val observedAt = Instant.now()
        val sampledScreen = readScreen(context, characterId)
        val sampleApps = appObservationAllowed(context, characterId)
        val sampledApp = if (sampleApps) foregroundObservation(context, observedAt, sampledScreen) else null
        val sampledInteraction = if (sampleApps) runCatching { recentInteractionContext(context, observedAt) }
            .getOrDefault("暂时无法读取使用事件，近期活动未知") else null
        val sampledTouch = recentTouch(observedAt)
        val environment = AndroidEnvironmentPerception.read(context, characterId, now)
        val deviceReadAllowed = AndroidEnvironmentPerception.roleAllowed(context, characterId)
        val screen = if (deviceReadAllowed) sampledScreen
            else ScreenReading(null, sampledScreen.interactive, null)
        val touch = if (deviceReadAllowed) sampledTouch else "角色未获设备读取授权"
        val appAllowed = sampleApps && appObservationAllowed(context, characterId)
        val appObservation = sampledApp?.takeIf { appAllowed && !LuluScreenAwareness.isExcluded(context, it.packageName) }
        val appDisabled = "未授权或已关闭应用感知"
        val foreground = appObservation?.render() ?: if (appAllowed) "无可用记录" else appDisabled
        val interaction = sampledInteraction?.takeIf { appAllowed } ?: appDisabled
        val phoneEvidence = phoneEvidence(screen, foreground, interaction, touch, environment.sensors)
        val clock = "用户现实时间：${now.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}"
        val sampleTime = "采样开始=$observedAt"
        val body = buildString {
            appendLine(phoneEvidence)
            if (appObservation?.ownerDisplay == true) appendLine("已有主屏前台应用观察，无需重复调用 get_current_app。")
            appendLine(sleepEvidenceBoundary)
            // Lead with observed user contact/time, before lower-priority device
            // telemetry; the character still decides for itself what matters.
            appendLine(UserInteractionPresenceStore.context(characterId, now))
            appendLine("用户手机电量：${runCatching { batteryContext(context, now) }.getOrDefault("暂时不可用")}")
            appendLine("【设备观察边界】前台应用与应用时长仅是来源和时间有限的使用记录，不能直接推断用户此刻在忙、正在学习或需要独处。她没有回复，也不等于她已经读过消息或不需要关心；学习情况以真实学习状态及获准的屏幕观察为准，缺少证据就保持未知。")
            val locationAllowed = locationObservationAllowed(context, characterId)
            appendLine("用户最近两小时的应用活动：" + if (appAllowed) runCatching {
                LuluScreenAwareness.recentAppActivity(context, now.toEpochMilli())
            }.getOrDefault("暂时无法读取系统使用记录") else "未授权应用感知")
            val observedNow = maxOf(now, Instant.now())
            recordLocationCheck(characterId, LocationReadCheck(observedNow, null,
                if (locationAllowed) "已授权按需定位；普通感知未采样" else "未授权"))
            appendLine(if (locationAllowed)
                "用户设备位置：未主动读取。确有需要时可自主调用 get_location()，不必等待用户提问；普通感知不获取位置，请勿把工具当作定时轮询。"
                else "用户设备位置：未授权")
            situationContext(context, characterId, observedAt, screen.interactive, appObservation, null)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            environment.other.takeIf(String::isNotBlank)?.let(::appendLine)
            appendLine("用户设备最近通知（总摘录最多500字）：${notificationContext(now)}")
            val musicAllowed = listOfNotNull(
                CapabilityRegistry.find("list_media_sessions"),
                CapabilityRegistry.find("control_music"),
            ).any { CapabilityRegistry.allows(context, characterId, it, userRequested = false) }
            appendLine("用户设备媒体播放：" + if (musicAllowed)
                LuluMediaPlayback.observation(context) else "角色尚未得到主动读取或控制音乐授权；当前状态未知")
            LuluMusicSensoryRuntime.roleContext(context, characterId, now)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            appendLine("用户健康/手环数据：${HealthRolePerception.context(context, characterId, now).ifBlank { "未连接健康 App" }}")
            appendLine(fusionGuidance)
        }.trim()
        Reading(
            "$clock\n$PHONE_EVIDENCE_HEADING\n$sampleTime\n$body", phoneEvidence, observedAt,
            "$PHONE_EVIDENCE_HEADING\n$body", "$clock\n$sampleTime",
        )
    }

    internal fun phoneEvidence(screen: ScreenReading, foreground: String, interaction: String, touch: String,
        sensors: String): String = listOf(
        screen.render(), "最近前台应用=$foreground", "应用交互=$interaction", "露露机实际触摸=$touch", sensors,
    ).joinToString("\n")

    private fun readScreen(context: Context, characterId: String): ScreenReading {
        val interactive = runCatching { context.getSystemService(PowerManager::class.java)?.isInteractive }.getOrNull()
        if (!AndroidEnvironmentPerception.roleAllowed(context, characterId))
            return ScreenReading(null, interactive, null)
        val display = runCatching {
            context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        }.getOrNull()
        val keyguard = runCatching { context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull()
        return ScreenReading(display, interactive, keyguard)
    }

    private fun recentTouch(now: Instant): String = UserInteractionPresenceStore.state.value.lastTouchAt
        ?.takeIf { !it.isAfter(now) && Duration.between(it, now) <= Duration.ofMinutes(30) }
        ?.let { "露露机确有触摸事件；距今${Duration.between(it, now).toMinutes()}分钟" }
        ?: "近30分钟无可核实的露露机触摸记录（不等于没有操作其他应用）"

    /**
     * The commitment alarm uses a small, evidence-first observation, not the
     * first N characters of the generic long device report. Previously that
     * truncation could remove the actual usage events and health source after
     * the lengthy conversation/presence preamble.
     *
     * Only permitted Android/health signals; no screenshot is taken and no
     * user sleep or intention is inferred by the system.
     */
    suspend fun commitmentReviewContext(
        context: Context, characterId: String, now: Instant = Instant.now(),
    ): String = withContext(Dispatchers.IO) {
        UserInteractionPresenceStore.initialize(context)
        HealthRolePerception.recordLatestSleep(context, characterId)
        val screen = readScreen(context, characterId)
        val tracking = appObservationAllowed(context, characterId)
        val interaction = if (tracking)
            runCatching { recentInteractionContext(context, now) }
                .getOrDefault("Android 使用事件暂时不可用，活动未知")
        else "主人未授权应用使用感知，近期交互未知"
        val appObservation = if (tracking) foregroundObservation(context, now, screen) else null
        val foreground = appObservation?.render() ?: "未授权或前台应用暂不可读"
        val sampledTouch = recentTouch(now)
        val environment = AndroidEnvironmentPerception.read(context, characterId, now, compact = true)
        val deviceReadAllowed = AndroidEnvironmentPerception.roleAllowed(context, characterId)
        val effectiveScreen = if (deviceReadAllowed) screen else ScreenReading(null, screen.interactive, null)
        val lastTouch = if (deviceReadAllowed) sampledTouch else "角色未获设备读取授权"
        val situation = situationContext(context, characterId, now, effectiveScreen.interactive, appObservation, null)
        val health = HealthRolePerception.reviewContext(context, characterId, now).ifBlank { "未连接健康 App" }
        commitmentReviewEvidenceCue(
            now.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            effectiveScreen, interaction, foreground, lastTouch, health, environment.sensors,
        ) + situation
            .takeIf(String::isNotBlank)?.let { "\n" + it }.orEmpty() + environment.other
            .takeIf(String::isNotBlank)?.let { "\n" + it }.orEmpty()
    }

    /** Pure and bounded projection: strong time-stamped facts go first. */
    internal fun commitmentReviewEvidenceCue(
        time: String, screen: ScreenReading, usage: String,
        foreground: String, appTouch: String, health: String, sensors: String,
    ): String = buildString {
        appendLine("【约定结果复查｜真实观测；不等同于用户睡眠鉴定】")
        appendLine("观测时刻=$time")
        appendLine(phoneEvidence(screen, foreground.take(210), usage.take(500), appTouch.take(160), sensors))
        appendLine("健康/穿戴来源=${health.take(850)}")
        appendLine(sleepEvidenceBoundary)
        appendLine(fusionGuidance)
        appendLine("判断边界：近期真实交互或触摸是该时段手机被操作的正向线索，" +
            "与‘没有任何使用活动’相矛盾；前台切换只证明切换。屏幕亮、手机在用" +
            "仍无法单独判定是谁操作、此刻是否还醒着；无事件或息屏也不能当作入睡成功。")
        appendLine("若已有仍待达成的时间性承诺，角色须结合这些实际时间线索、原目标、" +
            "上次行动及真实权限选择继续做、取得新证据、明确暂缓或复查；" +
            "不能只凭猜测‘正在入睡所以不要打扰’就宣告目标改善。")
    }.trim()

    /** Minimal, local device samples; not a user sleep state or a character memory. */
    private fun batteryContext(context: Context, now: Instant): String {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level < 0 || scale <= 0) return "暂时不可用"
        val percent = level * 100 / scale
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val sample = context.getSharedPreferences("lulu_device_battery_sample_v1", Context.MODE_PRIVATE)
        val lastAt = sample.getLong("observedAt", 0L)
        val lastLevel = sample.getInt("level", -1)
        val previousCharging = sample.getBoolean("charging", false)
        val observation = batteryDeltaCue(
            percent, charging, now.toEpochMilli(), lastLevel, previousCharging, lastAt)
        if (now.toEpochMilli() > lastAt) sample.edit()
            .putLong("observedAt", now.toEpochMilli())
            .putInt("level", percent).putBoolean("charging", charging).apply()
        return "$percent%${if (charging) "，正在充电" else "，未充电"}$observation"
    }

    /** A falling battery cannot be promoted into evidence that anyone is awake. */
    internal fun batteryDeltaCue(
        level: Int, charging: Boolean, nowMillis: Long,
        previousLevel: Int, previousCharging: Boolean, previousAt: Long,
    ): String {
        val elapsed = nowMillis - previousAt
        // A zero/negative timestamp is the sentinel for "no previous sample", not
        // a real battery reading at the Unix epoch. Never fabricate an elapsed interval.
        if (previousAt <= 0L || nowMillis <= previousAt ||
            previousLevel !in 0..100 || level !in 0..100 ||
            elapsed !in 60_000L..(6L * 60 * 60_000L)) return ""
        val minutes = elapsed / 60_000L
        val delta = level - previousLevel
        val changed = when {
            delta > 0 -> "增加了$delta 个百分点"
            delta < 0 -> "减少了${-delta} 个百分点"
            else -> "没有可分辨的百分比变化"
        }
        val chargingChanged = if (charging != previousCharging) "；期间充电状态可能改变" else ""
        return "；距上次设备采样约$minutes 分钟，电量$changed$chargingChanged（只能说明设备耗电/充电，不能推断主人是否睡着）"
    }

    /** Android's actual usage-event evidence. No events means UNKNOWN, never asleep. */
    private fun recentInteractionContext(context: Context, now: Instant): String {
        if (!LuluScreenAwareness.appTracking(context)) return "主人已关闭应用使用感知，活动未知"
        val manager = context.getSystemService(UsageStatsManager::class.java)
            ?: return "系统使用事件不可用，活动未知"
        val end = now.toEpochMilli()
        val events = manager.queryEvents(end - 60L * 60_000L, end)
        val event = UsageEvents.Event()
        var interactionAt = 0L
        var foregroundChangeAt = 0L
        var foregroundPackage = ""
        var interactions30 = 0
        var interactions60 = 0
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.timeStamp > end || event.timeStamp <= end - 60L * 60_000L ||
                event.packageName.isNullOrBlank() || LuluScreenAwareness.isExcluded(context, event.packageName)) continue
            when (event.eventType) {
                UsageEvents.Event.USER_INTERACTION -> {
                    interactions60++
                    if (event.timeStamp > end - 30L * 60_000L) interactions30++
                    interactionAt = maxOf(interactionAt, event.timeStamp)
                }
                UsageEvents.Event.ACTIVITY_RESUMED -> if (event.timeStamp >= foregroundChangeAt) {
                    foregroundChangeAt = event.timeStamp
                    foregroundPackage = event.packageName.orEmpty()
                }
            }
        }
        return activityEvidenceCue(end, interactionAt, foregroundChangeAt,
            foregroundPackage.isNotBlank()) + interactionWindowCue(interactions30, interactions60)
    }

    internal fun interactionWindowCue(count30: Int, count60: Int): String =
        "；近30/60分钟非排除应用上报交互事件分别为${count30}次/${count60}次（事件次数不是使用分钟数；零或缺报不证明无活动）"

    internal const val fusionGuidance = "【综合现实感知】结合时间、近期原话与个人习惯、设备交互、健康样本及已有目标/上次回执；先辨别观测来源、时间和矛盾，再由本人判断可能的处境及未知。不要把日汇总当实时、把手机使用当情绪、把无数据当睡眠。仍想取得的实际效果沿原目标继续，选择下一步、询问或复查；一次提醒或送达不是效果。若证据不足，可保留不确定，不必每轮行动或新增目标。"

    /** Portable rendering also tested without any Android usage service. */
    internal fun activityEvidenceCue(
        nowMillis: Long, lastInteractionAt: Long,
        lastForegroundChangeAt: Long, foregroundAllowed: Boolean,
    ): String {
        fun age(at: Long): Long? =
            (nowMillis - at).takeIf { at > 0L && it in 0L..(30L * 60_000L) }?.div(60_000L)
        val interactionAge = age(lastInteractionAt)
        val switchAge = if (foregroundAllowed) age(lastForegroundChangeAt) else null
        return buildString {
            if (interactionAge != null) append("Android 记录约$interactionAge 分钟前有应用交互事件")
            if (switchAge != null) {
                if (isNotEmpty()) append("；")
                append("约$switchAge 分钟前发生应用前台切换")
            }
            if (isEmpty()) append("近30分钟没有可用的应用交互/切换事件记录（可能无权限、系统未上报或应用持续打开）")
            if (interactionAge != null)
                append("；这意味着上述时刻确有应用交互活动，不能把那一时刻描写成完全没有手机活动或已确认进入睡眠")
            append("；这些是设备事件，不等于持续使用、屏幕内容或用户睡眠状态；没有事件不代表主人睡了")
        }
    }

    internal fun appObservationAllowed(context: Context, characterId: String): Boolean =
        LuluScreenAwareness.appTracking(context) && CapabilityRegistry.find("get_current_app")?.let {
            CapabilityRegistry.allows(context, characterId, it, userRequested = false)
        } == true

    internal fun locationObservationAllowed(context: Context, characterId: String): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED && CapabilityRegistry.find("get_location")?.let {
            CapabilityRegistry.allows(context, characterId, it, userRequested = false)
        } == true

    private fun foregroundObservation(context: Context, now: Instant, screen: ScreenReading): DeviceAppObservation? {
        val end = now.toEpochMilli()
        // Read ONLY the owner's display-0 package, not the role's virtual screen or UI text.
        val owner = if (screen.interactive == true && screen.keyguardLocked != true &&
            screen.displayState != Display.STATE_OFF) runCatching {
            LuluAccessibilityService.ownerForegroundPackage()
        }.getOrNull() else null
        if (!owner.isNullOrBlank()) {
            if (LuluScreenAwareness.isExcluded(context, owner)) return null
            return DeviceAppObservation(owner, appLabel(context, owner), end, true)
        }
        // UsageEvents does not identify the display or who opened the app. Do not promote it to a main-screen observation.
        return runCatching {
            val usage = context.getSystemService(UsageStatsManager::class.java) ?: return@runCatching null
            val events = usage.queryEvents(end - 15 * 60_000L, end)
            val event = UsageEvents.Event()
            var latestPackage = ""
            var latestTime = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                    event.timeStamp in (end - 15 * 60_000L)..end && event.timeStamp >= latestTime) {
                    latestPackage = event.packageName.orEmpty()
                    latestTime = event.timeStamp
                }
            }
            if (latestPackage.isBlank() || LuluScreenAwareness.isExcluded(context, latestPackage)) null
            else DeviceAppObservation(latestPackage, appLabel(context, latestPackage), latestTime, false)
        }.getOrNull()
    }

    private fun appLabel(context: Context, packageName: String): String = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString().replace(Regex("\\s+"), " ").take(40)
    }.getOrDefault(packageName)

    private fun situationContext(
        context: Context, characterId: String, now: Instant, screen: Boolean?,
        app: DeviceAppObservation?, location: Location?,
    ): String {
        val appAllowed = appObservationAllowed(context, characterId)
        // Ordinary perception must not replay or collect location history.
        val locationAllowed = false
        val frame = DeviceSituationFrame(
            atMillis = now.toEpochMilli(),
            screenInteractive = screen,
            app = app.takeIf { appAllowed && !LuluScreenAwareness.isExcluded(context, it?.packageName.orEmpty()) },
            position = location?.takeIf { locationAllowed && it.hasAccuracy() }?.let {
                DevicePositionObservation(it.time, it.latitude, it.longitude, it.accuracy.toDouble())
            },
        )
        return DeviceSituationHistory.observe(characterId, frame, appAllowed, locationAllowed) {
            LuluScreenAwareness.isExcluded(context, it)
        }
    }

    private fun notificationContext(now: Instant): String {
        if (!LuluNotificationListenerService.isConnected.value) return "未授权"
        return notificationProjection(LuluNotificationListenerService.notifications.value, now)
    }

    /** Only the passive prompt projection is compacted. Keep the original
     * listener history, payment ingestion, important-event delivery and
     * explicit read_recent_notifications untouched. Identical notification
     * text can be repeated by different real events; preserve counts/times. */
    internal fun notificationProjection(
        notifications: List<com.jiacimu.lulu.system.LuluNotificationSnapshot>, now: Instant,
    ): String = notifications.asSequence()
        .filter { Duration.between(it.postedAt, now).abs().toMinutes() <= 180 }
        .filter { it.packageName != "app.lulu" }
        .sortedByDescending { it.postedAt }
        .groupBy { Triple(it.packageName, it.title, it.text) }.values
        .take(8)
        .joinToString("；") { group ->
            val latest = group.first()
            val ages = group.map { Duration.between(it.postedAt, now).toMinutes().coerceAtLeast(0) }
            val time = if (group.size == 1) "约${ages.first()}分钟前的通知，不代表当前"
                else "相同文字共${group.size}次，最早约${ages.last()}、最新约${ages.first()}分钟前，不代表同一次事件或当前"
            "${latest.packageName}｜${latest.title.take(60)}｜${latest.text.take(120)}（$time）"
        }
        .replace(Regex("\\s+"), " ")
        .take(500)
        .ifBlank { "近3小时没有可读通知" }



}
