package com.jiacimu.lulu.data

import android.content.Context
import android.location.Location
import com.jiacimu.lulu.system.LuluLocationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID
import kotlin.math.*

/** Opt-in local zone. Raw fixes and home center never enter the model via this monitor. */
internal object HomeLocationAwareness {
    const val SOURCE = "owner-location-transition"
    private const val PREFS = "lulu_home_location_awareness_v1"
    private const val RADIUS = 500.0
    private val lock = Mutex()
    private val updates = MutableStateFlow(0L)
    val revisions = updates.asStateFlow()
    private var lastAttempt: Long? = null

    internal fun sampleInterval(hasCandidate: Boolean): Long =
        if (hasCandidate) LuluLocationProvider.ZONE_CONFIRM_INTERVAL_MS else LuluLocationProvider.AUTOMATIC_INTERVAL_MS

    enum class Zone { Unknown, Inside, Outside }
    data class Home(val latitude: Double, val longitude: Double, val accuracy: Double)
    data class Fix(val at: Long, val latitude: Double, val longitude: Double, val accuracy: Double)
    data class State(val stable: Zone = Zone.Unknown, val candidate: Zone = Zone.Unknown,
        val candidateAt: Long = 0L, val lastFixAt: Long = 0L, val observed: Zone = Zone.Unknown)
    data class Evaluation(val state: State, val transition: Zone? = null)
    data class Settings(val enabled: Boolean, val home: Home?, val status: String)
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun rolePrefs(context: Context, role: String) = context.applicationContext.getSharedPreferences(PREFS + "_role_" + UUID.nameUUIDFromBytes(role.toByteArray(Charsets.UTF_8)), Context.MODE_PRIVATE)
    fun settings(context: Context): Settings {
        val p = prefs(context)
        val home = if (!p.contains("lat") || !p.contains("lon")) null else Home(
            Double.fromBits(p.getLong("lat", 0)), Double.fromBits(p.getLong("lon", 0)),
            Double.fromBits(p.getLong("accuracy", 0)))
        return Settings(p.getBoolean("enabled", false), home, p.getString("status", "尚未开启").orEmpty())
    }
    private fun clearState(editor: android.content.SharedPreferences.Editor) =
        editor.remove("stable").remove("candidate").remove("candidateAt").remove("lastFixAt")
            .remove("latestEvent").remove("latestAt").remove("observed")
            .remove("sentinelEvent").remove("sentinelDecision").remove("sentinelNote").remove("wakeEnqueued")
    @Synchronized fun clearRoleState(context: Context, role: String) {
        check(clearState(rolePrefs(context, role).edit()).commit())
        updates.value += 1
    }
    private fun clearAllRoleStates(context: Context) {
        MigratedDomainStores.characters.settings.value.keys.forEach { clearRoleState(context, it) }
    }
    @Synchronized fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val s = settings(context)
        RoleDeviceGrants.migrate(context)
        if (enabled && (s.home == null || !RoleDeviceGrants.locationGlobal(context) || !LuluLocationProvider.backgroundAllowed(context))) return false
        if (s.enabled == enabled) return true
        clearAllRoleStates(context)
        check(clearState(prefs(context).edit()).putBoolean("enabled", enabled)
            .putString("status", if (enabled) "已开启，等待可靠定位建立基线" else "已暂停").commit())
        updates.value += 1
        return true
    }
    @Synchronized fun setHome(context: Context, location: Location): Boolean {
        if (!LuluLocationProvider.preciseAllowed(context) ||
            !LuluLocationProvider.valid(location, 30_000L) || location.accuracy > 150f) return false
        clearAllRoleStates(context)
        check(clearState(prefs(context).edit()).putLong("lat", location.latitude.toBits())
            .putLong("lon", location.longitude.toBits()).putLong("accuracy", location.accuracy.toDouble().toBits())
            .putString("status", "参考位置已保存 · 约${location.accuracy.toInt()}米").commit())
        updates.value += 1
        return true
    }
    @Synchronized fun clearHome(context: Context) {
        clearAllRoleStates(context)
        check(clearState(prefs(context).edit()).remove("lat").remove("lon").remove("accuracy")
            .putBoolean("enabled", false).putString("status", "参考位置已删除").commit())
        updates.value += 1
    }
    fun roleAllowed(context: Context, role: String): Boolean =
        role.isNotBlank() && !role.startsWith("resident:") &&
            role in MigratedDomainStores.characters.settings.value &&
            ProactivePerceptionPolicyStore.get(role).enabled &&
            RoleDeviceGrants.allowed(context, role, RoleDeviceGrants.LOCATION) &&
            CapabilityRegistry.find("get_location")?.let {
                CapabilityRegistry.allows(context, role, it, userRequested = false)
            } == true
    private fun eligibleRoles(context: Context) = MigratedDomainStores.characters.settings.value.keys.filter { canObserve(context, it) }
    fun shouldMonitor(context: Context): Boolean = eligibleRoles(context).isNotEmpty()

    fun canObserve(context: Context, role: String): Boolean {
        val s = settings(context)
        return s.enabled && s.home != null && roleAllowed(context, role) &&
            LuluLocationProvider.backgroundAllowed(context)
    }
    fun context(context: Context, role: String, now: Instant): String {
        if (!canObserve(context, role)) return ""
        val p = rolePrefs(context, role)
        val age = now.toEpochMilli() - p.getLong("lastFixAt", 0L)
        val status = p.getString("stable", Zone.Unknown.name)
        val candidate = p.getString("candidate", Zone.Unknown.name)
        val observed = p.getString("observed", Zone.Unknown.name)
        val description = if (age in 0L..600_000L && candidate == Zone.Unknown.name && observed == status)
            when (status) {
                Zone.Inside.name -> "上次确认设备位于自设参考位置范围内"
                Zone.Outside.name -> "上次确认设备位于自设参考位置范围外"
                else -> "尚无可靠内外状态"
            } else "定位待确认或陈旧，当前内外状态未知"
        return "【用户自愿开启的出入感知】$description；半径500米。仅指设备，不证明本人行程、原因、是否告知或义务；结合近期真实聊天自行理解。"
    }
    private fun distance(home: Home, fix: Fix): Double {
        val lat = Math.toRadians(fix.latitude - home.latitude)
        val lon = Math.toRadians(fix.longitude - home.longitude)
        val h = sin(lat / 2).pow(2) + cos(Math.toRadians(home.latitude)) *
            cos(Math.toRadians(fix.latitude)) * sin(lon / 2).pow(2)
        return 12_742_000 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
    /** Two separated valid samples; uncertainty must sit entirely on one side. */
    fun evaluate(home: Home, prior: State, fix: Fix, now: Long): Evaluation {
        if (fix.at <= prior.lastFixAt || now - fix.at !in 0L..120_000L ||
            !fix.latitude.isFinite() || fix.latitude !in -90.0..90.0 ||
            !fix.longitude.isFinite() || fix.longitude !in -180.0..180.0 ||
            !fix.accuracy.isFinite() || fix.accuracy !in 1.0..100.0 ||
            !home.accuracy.isFinite() || home.accuracy !in 1.0..150.0) return Evaluation(prior)
        val meters = distance(home, fix)
        val error = home.accuracy + fix.accuracy
        val observed = when {
            meters + error <= RADIUS -> Zone.Inside
            meters - error >= RADIUS -> Zone.Outside
            else -> Zone.Unknown
        }
        val base = prior.copy(lastFixAt = fix.at, observed = observed)
        if (observed == Zone.Unknown || observed == prior.stable)
            return Evaluation(base.copy(candidate = Zone.Unknown, candidateAt = 0L))
        if (prior.candidate != observed || fix.at - prior.candidateAt > 600_000L)
            return Evaluation(base.copy(candidate = observed, candidateAt = fix.at))
        if (fix.at - prior.candidateAt < 30_000L) return Evaluation(base)
        return Evaluation(base.copy(stable = observed, candidate = Zone.Unknown, candidateAt = 0L),
            observed.takeIf { prior.stable != Zone.Unknown })
    }
    private fun readState(p: android.content.SharedPreferences) = State(
        runCatching { Zone.valueOf(p.getString("stable", "Unknown").orEmpty()) }.getOrDefault(Zone.Unknown),
        runCatching { Zone.valueOf(p.getString("candidate", "Unknown").orEmpty()) }.getOrDefault(Zone.Unknown),
        p.getLong("candidateAt", 0L), p.getLong("lastFixAt", 0L),
        runCatching { Zone.valueOf(p.getString("observed", "Unknown").orEmpty()) }.getOrDefault(Zone.Unknown))
    private fun status(context: Context, value: String) {
        val p = prefs(context)
        if (p.getString("status", "") == value) return
        p.edit().putString("status", value).apply()
        updates.value += 1
    }
    suspend fun sampleWhenDue(context: Context) = lock.withLock {
        val s = settings(context)
        if (!s.enabled) return@withLock
        val roles = eligibleRoles(context)
        if (roles.isEmpty()) {
            status(context, "等待角色授权 / 后台定位权限")
            return@withLock
        }
        // Repair a process death between committing the transition and handing
        // it to WorkManager. Only the same stable evidence identity is retried.
        roles.forEach { recoverWake(context, it) }
        val now = android.os.SystemClock.elapsedRealtime()
        val hasCandidate = roles.any { readState(rolePrefs(context, it)).candidate != Zone.Unknown }
        if (!LuluLocationProvider.automaticDue(lastAttempt, now, sampleInterval(hasCandidate))) return@withLock
        lastAttempt = now
        val fix = try { LuluLocationProvider.automaticLocation(context, precise = true) { shouldMonitor(context) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        synchronized(this@HomeLocationAwareness) {
            val current = settings(context)
            if (!current.enabled || current.home != s.home) return@synchronized
            if (fix == null || !LuluLocationProvider.valid(fix, 120_000L) || fix.accuracy > 100f ||
                (com.jiacimu.lulu.system.LuluAmapLocation.enabled(context) && fix.provider != com.jiacimu.lulu.system.LuluAmapLocation.PROVIDER)) {
                roles.forEach { role -> rolePrefs(context, role).edit().putString("observed", Zone.Unknown.name)
                    .remove("candidate").remove("candidateAt").apply() }
                status(context, "等待可靠定位 · 误差需≤100米")
                return@synchronized
            }
            for (role in roles) {
            if (!canObserve(context, role)) continue
            val p = rolePrefs(context, role)
            val saved = readState(p)
            val prior = if (saved.lastFixAt > fix.time + 120_000L || fix.time - saved.lastFixAt > 86_400_000L) State() else saved
            val result = evaluate(s.home ?: return@synchronized, prior,
                Fix(fix.time, fix.latitude, fix.longitude, fix.accuracy.toDouble()), System.currentTimeMillis())
            if (result.state == prior) continue
            val next = result.state
            val editor = p.edit().putString("stable", next.stable.name)
                .putString("candidate", next.candidate.name).putLong("candidateAt", next.candidateAt)
                .putLong("lastFixAt", next.lastFixAt).putString("observed", next.observed.name)
            var eventId: String? = null
            result.transition?.let { zone ->
                val at = Instant.ofEpochMilli(fix.time)
                val id = "owner-zone-" + UUID.nameUUIDFromBytes(("${role}:${fix.time}:$zone").toByteArray(Charsets.UTF_8))
                val action = if (zone == Zone.Outside) "从范围内到范围外（可能离开参考地点）" else "从范围外到范围内（可能返回参考地点）"
                SharedExperienceTimeline.record(id, role, "现实设备定位", "系统观察",
                    "用户自愿开启的定位感知：两次有效设备定位确认$action；参考半径500米，最后定位精度约${fix.accuracy.roundToInt()}米；该时间是确认变化的时间，不是确切出入时间。未取得本人行程、目的地、交通方式或是否事先提及的直接证据。结合真实聊天与已有约定自主判断，不要求在移动中立即回复。",
                    occurredAt = at, source = SOURCE, evidenceKind = EventEvidenceKind.Observation)
                if (SharedExperienceTimeline.eventsByIds(role, listOf(id)).none { it.id == id }) return@let
                editor.putString("latestEvent", id).putLong("latestAt", fix.time)
                    .remove("sentinelEvent").remove("sentinelDecision").remove("sentinelNote").remove("wakeEnqueued")
                eventId = id
            }
            val label = when {
                next.observed == Zone.Unknown -> "边界附近，尚不能确认"
                next.candidate != Zone.Unknown -> "等待第二次独立定位确认"
                next.stable == Zone.Inside -> "上次确认范围内"
                next.stable == Zone.Outside -> "上次确认范围外"
                else -> "边界附近，尚不能确认"
            }
            check(editor.putString("status", "$label · ${DeviceSituationHistory.clock(fix.time)} · 精度约${fix.accuracy.roundToInt()}米").commit())
            updates.value += 1
            status(context, "$label · ${DeviceSituationHistory.clock(fix.time)} · ${fix.accuracy.roundToInt()}米")
            eventId?.let { enqueueWake(context, role, it) }
            }
        }
    }
    private fun enqueueWake(context: Context, role: String, eventId: String) {
        if (ProactivePerceptionScheduler.scheduleOwnerLocation(context, role, eventId))
            rolePrefs(context, role).edit().putString("wakeEnqueued", eventId).commit()
    }

    private fun recoverWake(context: Context, role: String) {
        val p = rolePrefs(context, role)
        val id = p.getString("latestEvent", "").orEmpty()
        if (id.isBlank() || id == p.getString("wakeEnqueued", "") ||
            !latestEventAllowed(context, role, id)) return
        val event = SharedExperienceTimeline.eventsByIds(role, listOf(id)).firstOrNull() ?: return
        if (PerceptionStimulusLedger.hasSeen(context, role, id, event.revision)) {
            p.edit().putString("wakeEnqueued", id).commit()
        } else enqueueWake(context, role, id)
    }

    fun latestPending(context: Context, role: String): SharedTimelineEvent? {
        val id = rolePrefs(context, role).getString("latestEvent", "").orEmpty()
        if (id.isBlank() || !latestEventAllowed(context, role, id)) return null
        return SharedExperienceTimeline.eventsByIds(role, listOf(id)).firstOrNull {
            it.source == SOURCE && !PerceptionStimulusLedger.hasSeen(context, role, it.id, it.revision)
        }
    }

    fun sentinelArchive(context: Context): String? = prefs(context).getString("sentinelArchive", null)
    fun sentinelNote(context: Context): String = prefs(context).getString("sentinelNote", "尚无哨兵判断").orEmpty()

    @Synchronized fun selectSentinel(context: Context, archive: String?) {
        val editor = prefs(context).edit()
        if (archive == null) editor.remove("sentinelArchive") else editor.putString("sentinelArchive", archive)
        check(editor.commit())
        updates.value += 1
    }

    /** Claim before the possibly billed handoff. No repeat charge after process
     * death; an interrupted/failed sentinel cannot veto the character. */
    @Synchronized fun claimSentinel(context: Context, role: String, eventId: String): Boolean {
        if (!latestEventAllowed(context, role, eventId)) return false
        val p = rolePrefs(context, role)
        if (p.getString("sentinelEvent", null) == eventId) return false
        check(p.edit().putString("sentinelEvent", eventId).putString("sentinelDecision", "attempted")
            .putString("sentinelNote", "正在判断是否已有明确行程说明").commit())
        updates.value += 1
        return true
    }

    @Synchronized fun finishSentinel(context: Context, role: String, id: String, wake: Boolean, note: String) {
        if (!latestEventAllowed(context, role, id)) return
        val p = rolePrefs(context, role)
        if (p.getString("sentinelEvent", null) != id) return
        check(p.edit().putString("sentinelDecision", if (wake) "wake" else "normal")
            .putString("sentinelNote", note).commit())
        updates.value += 1
    }

    fun sentinelDefersWake(context: Context, role: String, id: String): Boolean {
        val p = rolePrefs(context, role)
        return p.getString("sentinelEvent", null) == id && p.getString("sentinelDecision", null) == "normal"
    }

    fun latestEventAllowed(context: Context, role: String, id: String): Boolean {
        if (!canObserve(context, role)) return false
        val p = rolePrefs(context, role)
        return id == p.getString("latestEvent", "") &&
            System.currentTimeMillis() - p.getLong("latestAt", 0) in 0L..7_200_000L
    }
}
