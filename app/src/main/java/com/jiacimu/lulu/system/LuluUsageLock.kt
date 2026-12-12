package com.jiacimu.lulu.system

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.initializeBackgroundRuntime
import org.json.JSONArray
import java.util.UUID

/**
 * Local Android detects continuous foreground use. It does NOT choose
 * which app is "bad", auto-block at a threshold, or pay for each pulse.
 * The owner's nominated existing companion decides through strict_supervision.
 */
internal object LuluUsageReviewPolicy {
    fun pulseInterval(strictActive: Boolean, usageNeeded: Boolean): Long? = when {
        strictActive -> LuluStrictMode.LOCAL_SAMPLE_GAP
        usageNeeded -> 30_000L
        else -> null
    }

    fun stage(elapsedMillis: Long): Int = when {
        elapsedMillis >= 40 * 60_000L -> 2
        elapsedMillis >= 20 * 60_000L -> 1
        else -> 0
    }

    fun shouldRequest(stage: Int, lastRequestedStage: Int, recentlyAsked: Boolean) =
        stage > lastRequestedStage && stage in 1..2 && !recentlyAsked
}

object LuluUsageLock {
    private const val PREFS = "lulu_usage_lock_v1"
    private const val CHANNEL = "lulu_usage_lock"
    private const val NOTICE_ID = 42082
    private const val ENABLED = "enabled"
    private const val SUPERVISOR = "supervisor_character_id"
    private const val OBSERVED = "observed"
    private const val SESSION_ID = "observation_id"
    private const val STARTED = "started_wall"
    private const val LAST_WALL = "last_wall"
    private const val LAST_ELAPSED = "last_elapsed"
    private const val STAGE = "last_stage"
    private const val PAUSE_UNTIL = "pause_until"
    private const val REVIEW_COOLDOWN = 60 * 60_000L
    private const val ACCUMULATED = "accumulated_ms"
    private var liveObservation: LuluUsageObservation? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(context: Context) = LuluStrictMode.ownerGranted(context)
    internal fun hasAuthorizedObserver(context: Context): Boolean =
        enabled(context) && LuluScreenAwareness.appTracking(context) &&
            LuluScreenAwareness.directReturnAllowed(context) &&
            MigratedDomainStores.characters.settings.value.keys.any { LuluStrictMode.roleGranted(context, it) }

    @Synchronized
    internal fun onScreenUnavailable(context: Context) {
        clearObservation(context)
    }

    fun supervisor(context: Context) = prefs(context).getString(SUPERVISOR, "").orEmpty()
    fun pauseUntil(context: Context) = prefs(context).getLong(PAUSE_UNTIL, 0L)
    fun observedPackage(context: Context) = prefs(context).getString(OBSERVED, "").orEmpty()
    @Synchronized
    fun observedMinutes(context: Context): Int {
        val p = prefs(context)
        val session = p.getString(SESSION_ID, "").orEmpty()
        if (session.isBlank()) return 0
        val observed = liveObservation?.takeIf { it.sessionId == session }?.accumulatedMillis
            ?: p.getLong(ACCUMULATED, (p.getLong(LAST_WALL, 0L) - p.getLong(STARTED, 0L)).coerceAtLeast(0L))
        return (observed / 60_000L).toInt()
    }

    fun prerequisite(context: Context): String? = when {
        !LuluScreenAwareness.consented(context) -> "请先授权屏幕感知"
        !LuluScreenAwareness.appTracking(context) -> "请先开启应用使用感知"
        !LuluScreenAwareness.directReturnAllowed(context) -> "请开启允许直接切回"
        !LuluAccessibilityService.state.value.connected -> "请启用无障碍服务"
        LuluAccessibilityService.ownerHomePackage(context) == null -> "无法识别默认桌面"
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED -> "请开启通知权限"
        !NotificationManagerCompat.from(context).areNotificationsEnabled() ->
            "请开启通知，以便随时取消监管"
        else -> null
    }

    /** This grant is separate from the old blanket strict-mode grant.
     * Only the chosen role may act under this opt-in authorization. */
    fun roleAuthorized(context: Context, characterId: String): Boolean =
        LuluStrictMode.roleGranted(context, characterId) &&
            System.currentTimeMillis() >= pauseUntil(context) &&
            LuluScreenAwareness.consented(context) &&
            LuluScreenAwareness.appTracking(context) &&
            LuluScreenAwareness.directReturnAllowed(context)

    private fun clearObservation(context: Context) {
        liveObservation = null
        val p = prefs(context)
        // The ten-second supervisory pulse can run for hours while the screen
        // is off. Do not synchronously rewrite an already empty observation.
        if (!p.contains(OBSERVED) && !p.contains(SESSION_ID) &&
            !p.contains(STARTED) && !p.contains(LAST_WALL) &&
            !p.contains(LAST_ELAPSED) && !p.contains(STAGE) &&
            !p.contains(ACCUMULATED)) return
        p.edit().remove(OBSERVED).remove(SESSION_ID)
            .remove(STARTED).remove(LAST_WALL).remove(LAST_ELAPSED)
            // The in-process clear takes effect immediately; these transient
            // samples are always cleared on service restore, so do not block
            // the accessibility/main thread on a disk flush at screen-off.
            .remove(STAGE).remove(ACCUMULATED).apply()
    }

    @Synchronized
    fun setEnabled(context: Context, value: Boolean): Boolean {
        com.jiacimu.lulu.data.RoleDeviceGrants.migrate(context)
        val ownedSession = if (!value) LuluStrictMode.active(context) else null
        if (!LuluScreenAwareness.preferences(context).edit().putBoolean(LuluStrictMode.GRANT, value).commit()) return false
        prefs(context).edit().putBoolean(ENABLED, false).remove(SUPERVISOR).remove(PAUSE_UNTIL).commit()
        clearObservation(context)
        if (value) showNotice(context, "应用监管已授权")
        else {
            if (ownedSession != null) LuluStrictMode.stop(context, ownedSession.optString("id"), "主人关闭应用监管")
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        }
        return true
    }

    /** Owner's 5 minute pause also dismisses a restriction made by this guard.
     * It does not silently revoke a separate strict-mode session. */
    @Synchronized
    fun temporaryAllow(context: Context, minutes: Int = 5) {
        if (!enabled(context)) return
        val duration = minutes.coerceIn(1, 30)
        val session = LuluStrictMode.active(context)
            ?.takeIf { it.optString("origin") == "usage_guard" }
        prefs(context).edit().putLong(PAUSE_UNTIL,
            System.currentTimeMillis() + duration * 60_000L).commit()
        clearObservation(context)
        if (session != null)
            LuluStrictMode.stop(context, session.optString("id"), "主人临时放行")
        showNotice(context, "主人临时放行 " + duration + " 分钟")
    }

    @Synchronized
    fun restore(context: Context) {
        clearObservation(context)
        if (enabled(context)) showNotice(context, "角色应用监管已恢复，等待新的真实使用证据")
    }

    fun onWindowChanged(context: Context, event: AccessibilityEvent) {
        val owner = LuluAccessibilityService.ownerEvent(event) ?: return
        onOwnerWindowChanged(context, owner)
    }

    @Synchronized
    internal fun onOwnerWindowChanged(context: Context, owner: OwnerWindowEvent) {
        val event = owner.event
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (!enabled(context)) return
        observe(context, event.packageName?.toString())
    }

    @Synchronized
    fun onPulse(context: Context) {
        if (enabled(context)) observe(context, null)
    }

    private fun observe(context: Context, expected: String?) {
        // No source or notification permission means no silent restrictions.
        if (prerequisite(context) != null || MigratedDomainStores.characters.settings.value.keys.none { roleAuthorized(context, it) }) { clearObservation(context); return }
        val kg = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        if (kg?.isKeyguardLocked != false || power?.isInteractive != true) {
            clearObservation(context)
            return
        }
        val foreground = LuluAccessibilityService.ownerForegroundPackage().orEmpty()
        if (foreground.isBlank() || (expected != null && expected != foreground)) return
        val home = LuluAccessibilityService.ownerHomePackage(context)
        val now = System.currentTimeMillis()
        val uptime = SystemClock.elapsedRealtime()
        val p = prefs(context)
        if (now < pauseUntil(context)) {
            if (p.contains(OBSERVED)) clearObservation(context)
            return
        }
        // Brief switches to home/system/excluded apps (< 90s) pause rather than reset the usage window.
        val isNeutralForeground = foreground == home ||
            foreground == context.packageName || foreground == "android" ||
            foreground.startsWith("com.android.") ||
            LuluScreenAwareness.isExcluded(context, foreground)
        val savedApp = p.getString(OBSERVED, "").orEmpty()
        val sessionId = p.getString(SESSION_ID, "").orEmpty()
        val savedClock = LuluUsageObservation.Clock(p.getLong(LAST_WALL, 0L), p.getLong(LAST_ELAPSED, 0L))
        val sampleTime = LuluUsageObservation.Clock(now, uptime)
        val previousSample = if (savedApp.isBlank() || sessionId.isBlank() || savedClock.wall <= 0L) null
        else liveObservation?.takeIf { it.sessionId == sessionId && it.app == savedApp }
            ?: LuluUsageObservation(sessionId, savedApp, savedClock,
                p.getLong(ACCUMULATED, (savedClock.wall - p.getLong(STARTED, savedClock.wall)).coerceAtLeast(0L)))
        if (isNeutralForeground) {
            if (previousSample != null) {
                val paused = previousSample.pause(sampleTime)
                if (paused == null) clearObservation(context) else liveObservation = paused
            }
            return
        }

        val next = previousSample?.takeIf { it.app == foreground }?.continueInApp(sampleTime)
        if (next == null) {
            val id = UUID.randomUUID().toString()
            val saved = p.edit().putString(OBSERVED, foreground).putString(SESSION_ID, id)
                .putLong(STARTED, now).putLong(ACCUMULATED, 0L).putLong(LAST_WALL, now)
                .putLong(LAST_ELAPSED, uptime).putInt(STAGE, 0).commit()
            liveObservation = if (saved) LuluUsageObservation(id, foreground, sampleTime, 0L) else null
            return
        }
        // Every observation updates the in-memory evidence clock. Disk
        // checkpoints can still be batched without shortening the 90 s grace.
        liveObservation = next
        val stage = LuluUsageReviewPolicy.stage(next.accumulatedMillis)
        val previous = p.getInt(STAGE, 0)
        if (!next.checkpointDue(savedClock, stage > previous)) return
        p.edit().putLong(ACCUMULATED, next.accumulatedMillis)
            .putLong(LAST_WALL, now).putLong(LAST_ELAPSED, uptime).apply()
        if (stage == 0 || stage <= previous) return
        // Distinct stages are not hard-coded lock rules. They are limited
        // evidence checkpoints for the actual companion to review.
        val lastAsked = p.getLong("last_review_" + foreground + "_" + stage, 0L)
        if (LuluUsageReviewPolicy.shouldRequest(
                stage, previous, now - lastAsked < REVIEW_COOLDOWN)) {
            val roles = MigratedDomainStores.characters.settings.value.keys.filter { roleAuthorized(context, it) }
            if (roles.isNotEmpty() && p.edit().putInt(STAGE, stage)
                    .putLong("last_review_" + foreground + "_" + stage, now).commit()) {
                val id = p.getString(SESSION_ID, "").orEmpty()
                for (role in roles) {
                val request = OneTimeWorkRequestBuilder<LuluUsageReviewWorker>()
                    .setInputData(Data.Builder().putString("sessionId", id)
                        .putString("characterId", role).putString("packageName", foreground)
                        .putInt("stage", stage).build()).build()
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    "lulu-usage-review-" + id + "-" + stage + "-" + role,
                    ExistingWorkPolicy.KEEP, request)
                }
            }
        } else {
            p.edit().putInt(STAGE, stage).apply()
        }
    }

    /** Revalidate the live session BEFORE a costly model wake. */
    fun reviewStillCurrent(context: Context, role: String, pkg: String, sessionId: String,
                           stage: Int): Boolean {
        val p = prefs(context)
        return roleAuthorized(context, role) &&
            sessionId.isNotBlank() && p.getString(SESSION_ID, "") == sessionId &&
            p.getString(OBSERVED, "") == pkg && p.getInt(STAGE, 0) >= stage &&
            System.currentTimeMillis() >= pauseUntil(context) &&
            prerequisite(context) == null
    }

    fun modelContext(context: Context, characterId: String): String {
        if (!roleAuthorized(context, characterId)) return ""
        val pkg = observedPackage(context)
        val name = runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        return "【主人主动授权的应用监管】主人已指定你做监督人并授予锁机能力，鼓励你在需要时运用；单有授权不强迫无故拦截，但若你已承担督睡、督学等长期责任或当下约定，看到她深夜熬夜或沉迷刷手机停不下来却放着能力不用就是不作为。" +
            "最近主屏已连续停留=" +
            (if (pkg.isBlank()) "尚未核实" else name + "(" + pkg + ")") +
            "；连续约" + observedMinutes(context) + "分钟。" +
            "请结合你的长期责任、当前时段与真实情况果断判断：正常使用可不打扰；需要拦住她时直接调用 strict_supervision 的 start/adjust（minutes=5至120，goal/理由可省略；mode=lockdown 全面锁机，或 mode=allowlist 配合 exceptAppNames=[准确显示名称] 仅放行必要应用；旧版定向锁已停用）。主人随时可在通知栏暂停或关闭。"
    }

    private fun showNotice(context: Context, message: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, "露露机 · 角色应用监管", NotificationManager.IMPORTANCE_LOW))
        val disable = PendingIntent.getBroadcast(context, 42083,
            Intent(context, LuluUsageLockReceiver::class.java).setAction("lulu.usage.DISABLE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getBroadcast(context, 42084,
            Intent(context, LuluUsageLockReceiver::class.java).setAction("lulu.usage.PAUSE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(NOTICE_ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("露露机 · 角色应用监管")
            .setContentText(message + " · 可随时撤销")
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "放行5分钟", pause).build())
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "关闭监管", disable).build())
            .build())
    }
}

class LuluUsageLockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "lulu.usage.DISABLE" -> LuluUsageLock.setEnabled(context, false)
            "lulu.usage.PAUSE" -> LuluUsageLock.temporaryAllow(context)
        }
    }
}

/** One role assessment per real 20/40 minute episode, never each 10s sample. */
class LuluUsageReviewWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val role = inputData.getString("characterId").orEmpty()
        val pkg = inputData.getString("packageName").orEmpty()
        val sessionId = inputData.getString("sessionId").orEmpty()
        val stage = inputData.getInt("stage", 0)
        if (role.isBlank() || pkg.isBlank() || sessionId.isBlank() || stage !in 1..2)
            return Result.success()
        if (!LuluUsageLock.reviewStillCurrent(applicationContext, role, pkg, sessionId, stage))
            return Result.success()
        return runCatching {
            initializeBackgroundRuntime(applicationContext)
            if (!LuluUsageLock.reviewStillCurrent(applicationContext, role, pkg, sessionId, stage))
                return@runCatching Result.success()
            val minutes = if (stage == 1) 20 else 40
            val detail = "主人真实主屏上应用包名=" + pkg +
                "；已连续前台约" + minutes + "分钟。"
            SharedExperienceTimeline.record(
                "owner-usage-" + sessionId + "-" + stage, role,
                "手机应用使用观察", "用户主屏", detail,
                source = "usage-guard", evidenceKind = EventEvidenceKind.Observation,
                triggerExtraction = false)
            ProactivePerceptionRuntime.runDueCycle(
                applicationContext,
                "重要事件：主人主屏已连续使用应用 " + pkg + " 约" + minutes +
                    "分钟。你作为主人主动授权的监督人，请结合当前时段与约定果断处理：若是熬夜或分心，直接调用 strict_supervision 锁机或发消息介入，不要放任不管。",
                targetCharacterId = role, force = true, preserveOffline = true)
            Result.success()
        }.getOrElse { Result.retry() }
    }
}
