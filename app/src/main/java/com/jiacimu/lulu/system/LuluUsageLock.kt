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
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * Owner-configured local screen-time guard. It uses display-0 accessibility windows,
 * never the role's virtual display, and cannot force-stop or disable other applications.
 * A user-visible notification always offers an escape route.
 */
internal object LuluUsageLockPolicy {
    fun shouldRedirect(
        locked: Boolean, temporarilyAllowed: Boolean, foreground: String,
        launcher: String?, ownPackage: String, protectedApp: Boolean,
        selectedPackages: Set<String>, restrictAll: Boolean,
    ): Boolean = locked && !temporarilyAllowed && launcher != null &&
        foreground.isNotBlank() && foreground != launcher &&
        foreground != ownPackage && !protectedApp &&
        (restrictAll || foreground in selectedPackages)
}

object LuluUsageLock {
    private const val PREFS = "lulu_usage_lock_v1"
    private const val CHANNEL = "lulu_usage_lock"
    private const val NOTICE_ID = 42082
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGETS = "packages"
    private const val KEY_WARN = "warn_minutes"
    private const val KEY_LIMIT = "limit_minutes"
    private const val KEY_DURATION = "lock_minutes"
    private const val KEY_ALL = "lock_all"
    private const val KEY_OBSERVED = "observed"
    private const val KEY_STARTED_WALL = "started_wall"
    private const val KEY_LAST_WALL = "last_wall"
    private const val KEY_LAST_ELAPSED = "last_elapsed"
    private const val KEY_WARNED = "warned"
    private const val KEY_LOCK_UNTIL = "lock_until"
    private const val KEY_PAUSE_UNTIL = "pause_until"
    private var lastRedirectAt = 0L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, false)
    fun targets(context: Context): Set<String> = prefs(context).getString(KEY_TARGETS, "")
        .orEmpty().split("|").filter(String::isNotBlank).toSet()
    fun warningMinutes(context: Context) = prefs(context).getInt(KEY_WARN, 20)
    fun limitMinutes(context: Context) = prefs(context).getInt(KEY_LIMIT, 40)
    fun lockMinutes(context: Context) = prefs(context).getInt(KEY_DURATION, 60)
    fun restrictAll(context: Context) = prefs(context).getBoolean(KEY_ALL, false)
    fun lockedUntil(context: Context) = prefs(context).getLong(KEY_LOCK_UNTIL, 0L)
    fun pauseUntil(context: Context) = prefs(context).getLong(KEY_PAUSE_UNTIL, 0L)
    fun observedPackage(context: Context) = prefs(context).getString(KEY_OBSERVED, "").orEmpty()
    fun observedMinutes(context: Context, now: Long = System.currentTimeMillis()): Int {
        val p = prefs(context)
        return if (p.getString(KEY_OBSERVED, "").isNullOrBlank()) 0
        else ((now - p.getLong(KEY_STARTED_WALL, now)).coerceAtLeast(0L) / 60_000L).toInt()
    }

    /** Explicit opt-in: an old install is never silently locked. */
    fun prerequisite(context: Context): String? = when {
        !LuluScreenAwareness.consented(context) -> "需要先授权屏幕感知"
        !LuluScreenAwareness.appTracking(context) -> "需要开启应用使用感知"
        !LuluScreenAwareness.directReturnAllowed(context) -> "需要开启「允许直接切回」"
        !LuluAccessibilityService.state.value.connected -> "需要在系统设置启用露露无障碍服务"
        LuluAccessibilityService.ownerHomePackage(context) == null -> "无法识别系统默认桌面"
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED -> "需要授权通知权限，以便随时关闭锁定"
        !NotificationManagerCompat.from(context).areNotificationsEnabled() ->
            "需要开启露露机的通知，以便随时关闭锁定"
        else -> null
    }

    private fun resetObservation(context: Context) {
        prefs(context).edit().remove(KEY_OBSERVED).remove(KEY_STARTED_WALL)
            .remove(KEY_LAST_WALL).remove(KEY_LAST_ELAPSED).remove(KEY_WARNED).apply()
    }

    @Synchronized
    fun configurePackages(context: Context, packages: Set<String>) {
        val approved = packages.filter {
            it.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")) &&
                it != context.packageName && !LuluScreenAwareness.isExcluded(context, it) &&
                it != LuluAccessibilityService.ownerHomePackage(context)
        }.sorted().take(64)
        prefs(context).edit().putString(KEY_TARGETS, approved.joinToString("|"))
            .remove(KEY_LOCK_UNTIL).remove(KEY_PAUSE_UNTIL).commit()
        resetObservation(context)
        if (enabled(context)) showNotice(context, "受监管应用已更新")
    }

    @Synchronized
    fun configureTimes(context: Context, warnMinutes: Int, limitMinutes: Int, lockMinutes: Int) {
        val warn = warnMinutes.coerceIn(5, 60)
        val limit = limitMinutes.coerceIn(warn + 5, 120)
        prefs(context).edit().putInt(KEY_WARN, warn).putInt(KEY_LIMIT, limit)
            .putInt(KEY_DURATION, lockMinutes.coerceIn(15, 180)).commit()
        resetObservation(context)
        if (enabled(context)) showNotice(context, "使用时长规则已更新")
    }

    fun configureRestrictAll(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALL, value).commit()
        if (enabled(context)) showNotice(context, "锁定范围已更新")
    }

    @Synchronized
    fun setEnabled(context: Context, value: Boolean): Boolean {
        if (value && (targets(context).isEmpty() || prerequisite(context) != null)) return false
        if (!prefs(context).edit().putBoolean(KEY_ENABLED, value)
                .remove(KEY_LOCK_UNTIL).remove(KEY_PAUSE_UNTIL).commit()) return false
        resetObservation(context)
        if (value) showNotice(context, "使用监管已开启")
        else context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        return true
    }

    @Synchronized
    fun temporaryAllow(context: Context, minutes: Int = 5) {
        if (!enabled(context)) return
        prefs(context).edit().putLong(KEY_PAUSE_UNTIL,
            System.currentTimeMillis() + minutes.coerceIn(1, 30) * 60_000L).commit()
        resetObservation(context)
        showNotice(context, "临时放行 " + minutes.coerceIn(1, 30) + " 分钟")
    }

    /** Called on boot, package replacement, or accessibility reconnection.
     * A persisted lock remains in force, but an unverified running session
     * does not continue accumulating time across reboot/process death. */
    @Synchronized
    fun restore(context: Context) {
        resetObservation(context)
        if (enabled(context)) showNotice(context, "使用监管仍已开启")
    }

    @Synchronized
    fun onWindowChanged(context: Context, event: AccessibilityEvent) {
        if (!enabled(context)) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (Build.VERSION.SDK_INT >= 30 && event.displayId != Display.DEFAULT_DISPLAY) return
        observe(context, event.packageName?.toString())
    }

    @Synchronized
    fun onPulse(context: Context) {
        if (enabled(context)) observe(context, null)
    }

    private fun observe(context: Context, eventPackage: String?) {
        if (prerequisite(context) != null) return
        val km = context.getSystemService(KeyguardManager::class.java)
        val pm = context.getSystemService(PowerManager::class.java)
        if (km?.isKeyguardLocked != false || pm?.isInteractive != true) {
            resetObservation(context)
            return
        }
        val foreground = LuluAccessibilityService.ownerForegroundPackage().orEmpty()
        if (foreground.isBlank() || (eventPackage != null && eventPackage != foreground)) return
        val home = LuluAccessibilityService.ownerHomePackage(context)
        val now = System.currentTimeMillis()
        val uptime = SystemClock.elapsedRealtime()
        val p = prefs(context)
        val lockedUntil = p.getLong(KEY_LOCK_UNTIL, 0L)

        if (lockedUntil > 0L && now >= lockedUntil) {
            p.edit().remove(KEY_LOCK_UNTIL).remove(KEY_PAUSE_UNTIL).commit()
            resetObservation(context)
            showNotice(context, "本次锁定已到期")
            return
        }
        if (lockedUntil > now) {
            val safe = LuluScreenAwareness.isExcluded(context, foreground) ||
                foreground == "android" || foreground.startsWith("com.android.")
                    && foreground != context.packageName
            if (LuluUsageLockPolicy.shouldRedirect(
                    true, p.getLong(KEY_PAUSE_UNTIL, 0L) > now, foreground, home,
                    context.packageName, safe, targets(context), restrictAll(context)
                ) && uptime - lastRedirectAt >= 1500L) {
                lastRedirectAt = uptime
                LuluAccessibilityService.requestOwnerHome()
            }
            return
        }

        // Only uninterrupted, verified owner-screen use counts. No lock screen,
        // private window, HOME, unknown background gap or virtual screen counts.
        if (foreground == home || foreground == context.packageName ||
            LuluScreenAwareness.isExcluded(context, foreground) ||
            foreground !in targets(context)) {
            if (p.contains(KEY_OBSERVED)) resetObservation(context)
            return
        }
        if (p.getLong(KEY_PAUSE_UNTIL, 0L) > now) return
        val priorPkg = p.getString(KEY_OBSERVED, "")
        val priorWall = p.getLong(KEY_LAST_WALL, 0L)
        val priorElapsed = p.getLong(KEY_LAST_ELAPSED, 0L)
        val deltaWall = now - priorWall
        val deltaElapsed = uptime - priorElapsed
        val sameSession = priorPkg == foreground && priorWall > 0 &&
            deltaWall in 0..120_000L && deltaElapsed in 0..120_000L &&
            abs(deltaWall - deltaElapsed) <= 15_000L
        if (!sameSession) {
            p.edit().putString(KEY_OBSERVED, foreground)
                .putLong(KEY_STARTED_WALL, now).putLong(KEY_LAST_WALL, now)
                .putLong(KEY_LAST_ELAPSED, uptime).putBoolean(KEY_WARNED, false).commit()
            return
        }
        p.edit().putLong(KEY_LAST_WALL, now).putLong(KEY_LAST_ELAPSED, uptime).apply()
        val used = now - p.getLong(KEY_STARTED_WALL, now)
        if (used >= limitMinutes(context) * 60_000L) {
            val until = now + lockMinutes(context) * 60_000L
            if (p.edit().putLong(KEY_LOCK_UNTIL, until)
                    .remove(KEY_PAUSE_UNTIL).commit()) {
                resetObservation(context)
                showNotice(context, "连续使用达到 " + limitMinutes(context) + " 分钟，已限制访问")
                if (uptime - lastRedirectAt >= 1500L) {
                    lastRedirectAt = uptime
                    LuluAccessibilityService.requestOwnerHome()
                }
            }
        } else if (used >= warningMinutes(context) * 60_000L &&
            !p.getBoolean(KEY_WARNED, false)) {
            if (p.edit().putBoolean(KEY_WARNED, true).commit())
                showNotice(context, "已经连续使用 " + warningMinutes(context) + " 分钟啦")
        }
    }

    private fun showNotice(context: Context, message: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, "露露机 · 使用时长锁定", NotificationManager.IMPORTANCE_DEFAULT))
        val disable = PendingIntent.getBroadcast(context, 42083,
            Intent(context, LuluUsageLockReceiver::class.java).setAction("lulu.usage.DISABLE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getBroadcast(context, 42084,
            Intent(context, LuluUsageLockReceiver::class.java).setAction("lulu.usage.PAUSE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = message + " · 通知栏可暂停或关闭"
        manager.notify(NOTICE_ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("露露机 · 应用使用监管")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(false).setOngoing(true)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "放行 5 分钟", pause).build())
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
