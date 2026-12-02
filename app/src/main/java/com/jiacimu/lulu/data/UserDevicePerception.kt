package com.jiacimu.lulu.data

import android.Manifest
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.health.HealthRolePerception
import com.jiacimu.lulu.system.LuluAccessibilityService
import com.jiacimu.lulu.system.LuluLocationProvider
import com.jiacimu.lulu.system.LuluAmapLocation
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluMediaPlayback
import com.jiacimu.lulu.ai.LuluMusicSensoryRuntime
import com.jiacimu.lulu.system.LuluNotificationListenerService
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Shared observed user state. Location is independent of any home zone. */
internal object UserDevicePerception {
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
        if (shouldWarmLocation(context)) readLocation(context, false) { shouldWarmLocation(context) }
    }
    suspend fun context(
        context: Context,
        characterId: String,
        now: Instant = Instant.now(),
        refreshLocation: Boolean = false,
    ): String = withContext(Dispatchers.IO) { buildString {
        UserInteractionPresenceStore.initialize(context)
        HealthRolePerception.initialize(context)
        HealthRolePerception.recordLatestSleep(characterId)
        appendLine("用户现实时间：${now.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}")
        // Lead with observed user contact/time, before lower-priority device
        // telemetry; the character still decides for itself what matters.
        appendLine(UserInteractionPresenceStore.context(characterId, now))
        val isScreenInteractive = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive
        appendLine("用户屏幕交互状态：${when (isScreenInteractive) { true -> "屏幕可交互（亮屏）"; false -> "屏幕未处于交互状态（可能锁屏或熄屏，绝非睡眠证明）"; null -> "未知" }}")
        appendLine("用户手机电量：${runCatching { batteryContext(context, now) }.getOrDefault("暂时不可用")}")
        appendLine("【设备观察边界】前台应用与应用时长仅是来源和时间有限的使用记录，不能直接推断用户此刻在忙、正在学习或需要独处。她没有回复，也不等于她已经读过消息或不需要关心；学习情况以真实学习状态及获准的屏幕观察为准，缺少证据就保持未知。")
        val appAllowed = appObservationAllowed(context, characterId)
        val locationAllowed = locationObservationAllowed(context, characterId)
        val appObservation = if (appAllowed) foregroundObservation(context, now) else null
        val foregroundContext = appObservation?.let {
            it.render() + if (it.ownerDisplay) "（已有主屏前台观察，无需重复调用 get_current_app）" else ""
        }
        appendLine("用户设备最近前台应用：${foregroundContext ?: "未授权、已关闭或无可用观察"}")
        appendLine("用户设备真实使用事件：${if (appAllowed) runCatching { recentInteractionContext(context, now) }.getOrDefault("暂时无法读取使用事件；不代表用户没有操作手机") else "未授权应用感知"}")
        appendLine("用户最近两小时的应用活动：" + if (appAllowed) runCatching {
            LuluScreenAwareness.recentAppActivity(context, now.toEpochMilli())
        }.getOrDefault("暂时无法读取系统使用记录") else "未授权应用感知")
        val location = if (locationAllowed) readLocation(context, refreshLocation) { locationObservationAllowed(context, characterId) } else null
        val observedNow = maxOf(now, Instant.now())
        val locationText = if (locationAllowed) locationContext(context, location, observedNow) else "未授权"
        val locationAllowedNow = locationObservationAllowed(context, characterId)
        val validLocation = location?.takeIf { locationAllowedNow && LuluLocationProvider.valid(it, 120_000L) && it.time <= observedNow.toEpochMilli() }
        val places = if (locationAllowedNow) PersonalPlacesStore.places(context) else emptyList()
        val place = if (places.isEmpty()) null else PersonalPlacesStore.observe(places, validLocation, observedNow.toEpochMilli())
        val outcome = when {
            !locationAllowedNow -> "未授权"
            validLocation == null && location != null -> "仅有历史位置，未确认当前位置"
            validLocation == null -> "无有效定位（普通感知不等待GPS）"
            validLocation.provider == LuluAmapLocation.PROVIDER -> when (LuluAmapLocation.addressGranularity(validLocation)) {
                "sdk_approximate_address" -> "已组装高德地址与精度"
                "administrative_area" -> "已组装行政区与精度"
                else -> "已组装位置状态；高德未提供详细地址"
            }
            else -> "已组装系统定位信息"
        }
        val placeCheck = when (place?.status) {
            PersonalPlace.Status.Matched -> " · 已识别常用地点"
            PersonalPlace.Status.Outside -> " · 在常用地点范围外"
            PersonalPlace.Status.Uncertain -> if (place.candidateName != null)
                " · 有唯一可能常用地点，尚未确认" else " · 常用地点待确认"
            PersonalPlace.Status.NoFix -> " · 已保存常用地点，暂无有效定位"
            null -> if (locationAllowedNow) " · 未读取到已保存的常用地点" else ""
        }
        recordLocationCheck(characterId, LocationReadCheck(observedNow, validLocation?.time, outcome + placeCheck))
        appendLine("用户设备位置：${if (locationAllowedNow) locationText else "未授权"}")
        validLocation?.let { appendLine("当前位置参考坐标(WGS84，经度,纬度)=" + java.lang.String.format(Locale.US, "%.6f,%.6f", it.longitude, it.latitude)) }
        place?.let { appendLine(it.render(places)) }
        HomeLocationAwareness.context(context, characterId, observedNow).takeIf(String::isNotBlank)?.let(::appendLine)
        situationContext(context, characterId, observedNow, isScreenInteractive, appObservation, validLocation)
            .takeIf(String::isNotBlank)?.let(::appendLine)
        AndroidEnvironmentPerception.context(context, characterId, now)
            .takeIf(String::isNotBlank)?.let(::appendLine)
        appendLine("用户设备最近通知（总摘录最多500字）：${notificationContext(now)}")
        val musicAllowed = listOfNotNull(
            CapabilityRegistry.find("list_media_sessions"),
            CapabilityRegistry.find("control_music"),
        ).any { CapabilityRegistry.allows(context, characterId, it, userRequested = false) }
        appendLine("用户设备媒体播放：" + if (musicAllowed)
            LuluMediaPlayback.observation(context) else "角色尚未得到主动读取或控制音乐授权；当前状态未知")
        LuluMusicSensoryRuntime.roleContext(context, characterId, now)
            .takeIf(String::isNotBlank)?.let(::appendLine)
        appendLine("用户健康/手环数据：${HealthRolePerception.context(now).ifBlank { "未连接健康 App" }}")
        appendLine(fusionGuidance)
    }.trim() }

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
        HealthRolePerception.initialize(context)
        HealthRolePerception.recordLatestSleep(characterId)
        val screen = (context.getSystemService(Context.POWER_SERVICE)
            as? android.os.PowerManager)?.isInteractive
        val tracking = appObservationAllowed(context, characterId)
        val interaction = if (tracking)
            runCatching { recentInteractionContext(context, now) }
                .getOrDefault("Android 使用事件暂时不可用，活动未知")
        else "主人未授权应用使用感知，近期交互未知"
        val appObservation = if (tracking) foregroundObservation(context, now) else null
        val foreground = appObservation?.render() ?: "未授权或前台应用暂不可读"
        val location = if (locationObservationAllowed(context, characterId)) readLocation(context, false) { locationObservationAllowed(context, characterId) } else null
        val lastTouch = UserInteractionPresenceStore.state.value.lastTouchAt
            ?.takeIf { !it.isAfter(now) && Duration.between(it, now).toMinutes() in 0L..30L }
            ?.let { "露露机确有触摸事件；距今${Duration.between(it, now).toMinutes()}分钟" }
            ?: "近30分钟无可核实的露露机触摸记录（不等于没有操作其他应用）"
        val health = HealthRolePerception.reviewContext(now).ifBlank { "未连接健康 App" }
        commitmentReviewEvidenceCue(
            now.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            screen, interaction, foreground, lastTouch, health,
        ) + situationContext(context, characterId, now, screen, appObservation, location)
            .takeIf(String::isNotBlank)?.let { "\n" + it }.orEmpty() + AndroidEnvironmentPerception.context(context, characterId, now, compact = true)
            .takeIf(String::isNotBlank)?.let { "\n" + it }.orEmpty()
    }

    /** Pure and bounded projection: strong time-stamped facts go first. */
    internal fun commitmentReviewEvidenceCue(
        time: String, screenInteractive: Boolean?, usage: String,
        foreground: String, appTouch: String, health: String,
    ): String = buildString {
        appendLine("【约定结果复查｜真实观测；不等同于用户睡眠鉴定】")
        appendLine("观测时刻=$time")
        appendLine("当前屏幕=${when (screenInteractive) {
            true -> "设备报告可交互/亮屏（不能单独证明仍醒着）"
            false -> "设备报告不可交互/可能熄屏（不能证明已经睡着）"
            null -> "无法取得屏幕状态"
        }}")
        appendLine("真实使用事件=${usage.take(500)}")
        appendLine("露露机实际触摸=${appTouch.take(160)}")
        appendLine("最近前台应用=${foreground.take(210)}")
        appendLine("健康/穿戴来源=${health.take(850)}")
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

    internal fun briefPerceptionSummary(context: Context, characterId: String, now: Instant = Instant.now()): String {
        val interactive = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive
        val screenLabel = when (interactive) { true -> "亮屏"; false -> "熄屏/锁屏"; null -> "屏幕未知" }
        val appSummary = if (appObservationAllowed(context, characterId)) {
            foregroundObservation(context, now)?.render() ?: "无前台记录"
        } else "未授权"
        return "$screenLabel · 前台=$appSummary"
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

    private fun foregroundObservation(context: Context, now: Instant): DeviceAppObservation? {
        val end = now.toEpochMilli()
        // Read ONLY the owner's display-0 package, not the role's virtual screen or UI text.
        val interactive = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive
        val owner = if (interactive == true) runCatching {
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
            if (LuluScreenAwareness.isExcluded(context, latestPackage)) null
            else DeviceAppObservation(latestPackage, appLabel(context, latestPackage), latestTime, false)
        }.getOrNull()
    }

    private fun appLabel(context: Context, packageName: String): String = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString().replace(Regex("\\s+"), " ").take(40)
    }.getOrDefault(packageName)

    private suspend fun readLocation(context: Context, refresh: Boolean, allowed: () -> Boolean): Location? {
        if (!allowed() || !LuluLocationProvider.systemEnabled(context)) return null
        if (refresh) {
            val fix = LuluLocationProvider.freshLocation(context)
            return fix.takeIf { allowed() && LuluLocationProvider.systemEnabled(context) }
        }
        val cached = LuluLocationProvider.bestSystemLocation(context, LuluLocationProvider.OBSERVATION_AGE_MS)
        if (cached == null || !LuluLocationProvider.valid(cached, LuluLocationProvider.CURRENT_AGE_MS))
            LuluLocationProvider.requestAutomaticRefresh(context, allowed)
        return cached.takeIf { allowed() && LuluLocationProvider.systemEnabled(context) }
    }

    private fun situationContext(
        context: Context, characterId: String, now: Instant, screen: Boolean?,
        app: DeviceAppObservation?, location: Location?,
    ): String {
        val appAllowed = appObservationAllowed(context, characterId)
        val locationAllowed = locationObservationAllowed(context, characterId)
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

    private suspend fun locationContext(context: Context, location: Location?, now: Instant): String {
        if (location == null || !LuluLocationProvider.valid(location, LuluLocationProvider.OBSERVATION_AGE_MS) || location.time > now.toEpochMilli()) return if (!LuluLocationProvider.systemEnabled(context)) "系统定位未开启" else if (LuluAmapLocation.enabled(context)) "暂时没有可靠位置；${LuluAmapLocation.status.value}" else "暂时没有可靠位置"
        val ageMinutes = (now.toEpochMilli() - location.time) / 60_000L
        // Cached coordinates are an observation, not a reason to wait for a
        // network geocoder before every conversational model call.
        val locale = Locale.getDefault()
        val amapArea = if (location.provider == LuluAmapLocation.PROVIDER) LuluAmapLocation.readableAddress(location) else ""
        val readable = amapArea.ifBlank { LocationAddressCache.shared.peekOrRefresh(
            LocationAddressCache.Key(location.latitude, location.longitude, locale.toLanguageTag()),
        ) {
            if (!Geocoder.isPresent()) return@peekOrRefresh ""
            Geocoder(context.applicationContext, locale)
                .getFromLocation(location.latitude, location.longitude, 1)
                ?.firstOrNull()
                ?.let { address ->
                    listOfNotNull(address.subLocality, address.locality, address.adminArea, address.countryName)
                        .map(String::trim).filter(String::isNotBlank).distinct().joinToString("，")
                }.orEmpty()
        } }
        val freshness = if (LuluLocationProvider.valid(location, LuluLocationProvider.CURRENT_AGE_MS)) "最近位置" else "历史位置（当前位置未知，需要时主动调用定位工具）"
        return "$freshness：${readable.ifBlank { "仅获得坐标，未获得可靠地址" }}；来源=${location.provider}；精度约${location.accuracy.toInt()}米；数据约${ageMinutes}分钟前（实际定位时间=${Instant.ofEpochMilli(location.time)}）；这是手机的估计位置，不代表确认用户本人所在建筑或房间"
    }

    private fun notificationContext(now: Instant): String {
        if (!LuluNotificationListenerService.isConnected.value) return "未授权"
        return LuluNotificationListenerService.notifications.value.asSequence()
            .filter { Duration.between(it.postedAt, now).abs().toMinutes() <= 180 }
            .filter { it.packageName != "app.lulu" }
            .take(8)
            .joinToString("；") {
                val age = Duration.between(it.postedAt, now).toMinutes()
                "${it.packageName}｜${it.title.take(60)}｜${it.text.take(120)}（约${age.coerceAtLeast(0)}分钟前的通知，不代表当前）"
            }
            .replace(Regex("\\s+"), " ")
            .take(500)
            .ifBlank { "近3小时没有可读通知" }
    }



}
