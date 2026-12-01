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
import android.view.Display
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
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.initializeBackgroundRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/** Role-selected, temporary app supervision. The owner can revoke it at any time. */
internal object LuluStrictMode {
    const val GRANT = "strict_mode_owner_grant"
    private const val PREFS = "lulu_strict_mode_v1"
    private const val ACTIVE = "active"
    private const val CHANNEL = "lulu_strict_mode"
    private const val NOTICE_ID = 42081
    internal const val REVIEW_GAP = 60_000L
    private val reviewScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reviewInFlight = AtomicBoolean(false)
    @Volatile private var reviewDiagnostic: Pair<String, String>? = null
    internal const val LOCAL_SAMPLE_GAP = 10_000L
    private const val MAX_LEASE_MINUTES = 120
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "lulu-strict-receipts").apply { isDaemon = true }
    }
    private var lastPackage = ""
    private var lastObservationAt = 0L
    private var lastReturnAttemptAt = 0L
    @Volatile private var enforcementDiagnostic: Pair<String, String>? = null

    internal fun usesFastEnforcer(mode: String) = mode == "home" || isBlanketMode(mode)

    internal fun isBlanketMode(mode: String) = mode == "lockdown" || mode == "allowlist"

    internal fun highFrequency(session: JSONObject): Boolean =
        session.optBoolean("highFrequency", true)

    /** A new intervention starts with close attention, independently of its
     * lease. Repeated adjustments of the same restriction do not reset it. */
    internal fun startsHighFrequencyPhase(previous: JSONObject?, mode: String,
        blocked: Set<String>): Boolean {
        if (previous == null) return true
        if (mode != "observe" && mode != previous.optString("mode")) return true
        if (mode != "home") return false
        val old = previous.optJSONArray("blockedPackages") ?: JSONArray()
        val oldPackages = (0 until old.length()).map { old.optString(it) }.toSet()
        return blocked.any { it !in oldPackages }
    }

    internal fun chooseHighFrequency(previous: JSONObject?, newPhase: Boolean,
        requested: Boolean?, now: Long): Boolean {
        if (newPhase || previous == null) return true
        val current = highFrequency(previous)
        if (requested == false && current) {
            val since = previous.optLong("highFrequencySince", previous.optLong("startedAt"))
            // Give a newly started high-frequency phase its first minute
            // before accepting a downgrade. Stopping supervision is always allowed.
            if (now - since < REVIEW_GAP) return true
        }
        return requested ?: current
    }

    internal fun reportEnforcement(id: String, detail: String) {
        enforcementDiagnostic = id to detail
    }

    internal fun enforcementStatus(context: Context): String {
        val session = active(context) ?: return "未启用"
        if (!LuluAccessibilityService.state.value.connected) return "未执行：无障碍服务未连接"
        if (!LuluScreenAwareness.directReturnAllowed(context) && session.optString("mode") != "observe")
            return "未执行：直接切回授权已关闭"
        return enforcementDiagnostic?.takeIf { it.first == session.optString("id") }?.second
            ?: "会话已登记，尚未取得实际拦截回执"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun stored(context: Context): JSONObject =
        runCatching { JSONObject(prefs(context).getString(ACTIVE, "{}")) }.getOrDefault(JSONObject())

    fun ownerGranted(context: Context): Boolean {
        com.jiacimu.lulu.data.RoleDeviceGrants.migrate(context)
        return LuluScreenAwareness.consented(context) && LuluScreenAwareness.preferences(context).getBoolean(GRANT, false)
    }

    fun roleGranted(context: Context, role: String): Boolean =
        com.jiacimu.lulu.data.RoleDeviceGrants.allowed(context, role, com.jiacimu.lulu.data.RoleDeviceGrants.STRICT) && ownerGranted(context)

    @Synchronized
    fun active(context: Context, now: Long = System.currentTimeMillis()): JSONObject? {
        val value = stored(context)
        return value.takeIf { it.optString("id").isNotBlank() &&
            it.optLong("startedAt") <= now && it.optLong("endsAt") > now &&
            roleGranted(context, value.optString("characterId")) &&
            (value.optString("origin") != "usage_guard" || LuluUsageLock.roleAuthorized(context, value.optString("characterId"))) &&
                LuluScreenAwareness.appTracking(context) }
    }

    internal fun isOwnPackage(pkg: String, runtimePackage: String): Boolean =
        pkg.isNotBlank() && (pkg == runtimePackage || pkg == "app.lulu" || pkg == "com.jiacimu.lulu")

    internal fun shouldReturn(
        mode: String, foreground: String, lulu: String,
        exceptions: Set<String>, isProtected: Boolean,
        blockedPackages: Set<String> = emptySet(),
    ): Boolean = foreground.isNotBlank() && !isOwnPackage(foreground, lulu) && !isProtected &&
        when (mode) {
            // Lockdown is an explicit separate role choice. No custom allowlist
            // overrides it; Android/system/privacy exceptions are still enforced.
            "lockdown" -> true
            "allowlist" -> foreground !in exceptions
            "return" -> foreground !in exceptions &&
                (blockedPackages.isEmpty() || foreground in blockedPackages)
            "home" -> foreground !in exceptions &&
                blockedPackages.isNotEmpty() && foreground in blockedPackages
            else -> false
        }

    private fun notificationsReady(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            "角色临时强制监督", NotificationManager.IMPORTANCE_LOW))
        return manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun showNotice(context: Context, value: JSONObject) {
        val id = value.optString("id")
        val stop = PendingIntent.getBroadcast(context, id.hashCode(),
            Intent(context, LuluStrictModeReceiver::class.java)
                .setAction("lulu.strict.STOP").putExtra("sessionId", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val label = when (value.optString("mode")) {
            "return" -> "即时切回露露机"
            "home" -> "指定应用锁定"
            "lockdown" -> "全面限制普通应用"
            "allowlist" -> "全面限制 · 白名单放行"
            else -> "高频观察应用"
        }
        context.getSystemService(NotificationManager::class.java).notify(
            NOTICE_ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("露露机 · 临时强制监督")
                .setContentText(label + " · " + displayGoal(value.optString("goal")).ifBlank { "限时监督" }.take(30) + " · 可随时结束")
                .setOngoing(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel, "立即结束", stop).build())
                .build())
    }

    /** A goal is free-form intent, not a second authority for the unlock clock. */
    internal fun displayGoal(goal: String): String {
        val time = Regex("""\d{1,2}[:：]\d{2}|\d+\s*(?:分钟|小时|秒|点|时)|[一二三四五六七八九十两半]+\s*(?:分钟|小时|点|时)|到点|届时|准时""")
        val unlock = Regex("""解锁|解除(?:锁定|限制|监督)|(?:自动|准时|到时|届时)放行|结束(?:锁定|限制|监督)""")
        return goal.split(Regex("""[，,。；;！!？?\n]+"""))
            .map(String::trim)
            .filter { it.isNotBlank() && !(time.containsMatchIn(it) && unlock.containsMatchIn(it)) }
            .joinToString("，")
    }

    internal fun localDeadline(endsAt: Long): String = Instant.ofEpochMilli(endsAt)
        .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX"))

    /** Minutes always mean remaining time from this call, never from original start. */
    internal fun resolveDeadline(now: Long, startedAt: Long, minutes: Int): Long? {
        if (minutes !in 5..MAX_LEASE_MINUTES) return null
        val requested = now + minutes * 60_000L
        return requested.takeIf { it <= startedAt + MAX_LEASE_MINUTES * 60_000L }
    }

    private fun response(success: Boolean, status: String, message: String): String =
        JSONObject().put("success", success).put("status", status)
            .put(if (success) "summary" else "error", message).toString()

    /** Resolve only the apps explicitly chosen by the role; never guess or
     * partially apply a whitelist when one name cannot be resolved. */
    internal fun resolveExceptionNames(args: JSONObject, resolve: (String) -> String): JSONArray =
        resolveAppNames(args, "exceptAppNames", "exceptPackages", resolve)

    internal fun resolveBlockedNames(args: JSONObject, resolve: (String) -> String): JSONArray =
        resolveAppNames(args, "blockedAppNames", "blockedPackages", resolve)

    private fun resolveAppNames(args: JSONObject, namesKey: String, packagesKey: String,
        resolve: (String) -> String): JSONArray {
        require(!args.has(packagesKey)) { "$namesKey 与 $packagesKey 二选一" }
        val names = args.optJSONArray(namesKey)
            ?: error("$namesKey 需要应用显示名称数组")
        require(names.length() in 1..32) { "$namesKey 需要1至32个应用名称" }
        val packages = (0 until names.length()).map { index ->
            val name = names.opt(index) as? String ?: error("应用名称必须是文字")
            require(name.isNotBlank() && name.length <= 80) { "请提供准确应用显示名称" }
            resolve(name)
        }.distinct()
        return JSONArray(packages)
    }

    // Reuse only an explicitly authored reason or a deliberately selected, role-owned goal.
    // Never pick a goal based on keywords or silently change an existing session's purpose.
    internal fun supervisionGoal(args: JSONObject, previous: JSONObject?, reason: String,
        lookupGoal: (String) -> String?): String? {
        val taskId = args.optString("goalTaskId").trim()
        val explicit = args.optString("goal").trim()
        if (taskId.isNotEmpty()) {
            if (explicit.isNotEmpty()) return null
            return lookupGoal(taskId)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 160 }
        }
        val chosen = if (args.has("goal")) explicit
            else previous?.optString("goal").orEmpty().trim().ifBlank { reason.trim() }
        return chosen.takeIf { it.isNotEmpty() && it.length <= 160 }
    }

    /** start/adjust/stop/status is a genuine role tool, not an automatic bedtime rule. */
    @Synchronized
    fun command(context: Context, role: String, args: JSONObject, reason: String = ""): String {
        if (role.isBlank() || role.startsWith("resident:"))
            return response(false, "denied", "居民不能控制主人的手机")
        val action = args.optString("action", "status").lowercase()
        if (action == "status") return status(context, role)
        val previous = active(context)
        if (action == "stop") {
            if (previous?.optString("characterId") != role)
                return response(false, "inactive", "本角色没有正在监督的会话")
            val stopped = stop(context, previous.optString("id"), "角色决定结束监督")
            return response(stopped, if (stopped) "stopped" else "failed",
                if (stopped) "限时监督已经结束" else "结束监督时保存失败")
        }
        if (action !in setOf("start", "adjust"))
            return response(false, "invalid", "action 必须是 start/adjust/stop/status")
        if (!roleGranted(context, role) || !LuluScreenAwareness.appTracking(context))
            return response(false, "denied", "主人未单独授权强制模式或关闭了应用使用感知")
        if (!LuluAccessibilityService.state.value.connected)
            return response(false, "unavailable", "无障碍服务未连接")
        if (!notificationsReady(context))
            return response(false, "unavailable", "必须开启带立即结束按钮的持续通知")
        if (previous != null && previous.optString("characterId") != role)
            return response(false, "busy", "另一角色正在负责本段监督")
        if (action == "adjust" && previous == null)
            return response(false, "inactive", "没有可以调整的监督会话")
        val mode = args.optString("mode", previous?.optString("mode") ?: "observe")
        if (mode !in setOf("observe", "return", "home", "lockdown", "allowlist"))
            return response(false, "invalid", "mode 仅支持 observe/return/home/lockdown/allowlist")
        if (mode != "observe" && !LuluScreenAwareness.directReturnAllowed(context))
            return response(false, "denied", "主人未开启「直接切回授权」，请到设置→屏幕与监督中开启后即可自动锁机/切回")
        // Without an authoritative launcher package we cannot make the HOME
        // exemption or verify success; fail closed instead of a lock/retry loop.
        if (mode != "observe" && LuluAccessibilityService.ownerHomePackage(context) == null)
            return response(false, "unavailable", "无法确认默认手机桌面，请先设置默认桌面或检查系统权限")
        if (args.has("highFrequency") && args.opt("highFrequency") !is Boolean)
            return response(false, "invalid", "highFrequency 必须为 true 或 false")
        val requestedFrequency = if (args.has("highFrequency")) args.optBoolean("highFrequency") else null
        val goal = supervisionGoal(args, previous, reason) { taskId ->
            com.jiacimu.lulu.data.CommitmentTaskStore.initialize(context)
            com.jiacimu.lulu.data.CommitmentTaskStore.active(role)
                .firstOrNull { it.id == taskId }?.goal
        } ?: return response(false, "invalid",
            "本次未启动或修改监督。请提供具体 goal（1至160字）或本人当前有效约定 goalTaskId（二选一）；也可复用本次已明确写出的行动理由。修正后可重新调用。")
        // The lease is a safety backstop, never evidence of goal completion.
        val retainDeadline = previous != null && !args.has("minutes")
        val duration = if (args.has("minutes")) args.optInt("minutes", -1)
            else if (usesFastEnforcer(mode)) 0 else MAX_LEASE_MINUTES
        if (!retainDeadline && duration !in 5..MAX_LEASE_MINUTES)
            return response(false, "invalid", "请明确提供从现在起剩余 5 至 120 分钟的监督时长；立即解锁请用 stop")
        val exceptions = mutableSetOf<String>()
        if (args.has("exceptAppNames") && mode != "allowlist")
            return response(false, "invalid", "按应用名称设置白名单必须使用 mode=allowlist；不要改用指定应用黑名单")
        val chosen: JSONArray = if (args.has("exceptAppNames")) {
            val resolved = runCatching {
                resolveExceptionNames(args) { LuluInstalledAppResolver.resolve(context, it) }
            }
            resolved.getOrElse {
                return response(false, "app_resolution_failed",
                    it.message ?: "未能核实全部白名单应用；原监督保持不变")
            }
        } else if (args.has("exceptPackages")) {
            args.optJSONArray("exceptPackages")
                ?: return response(false, "invalid", "exceptPackages 需要应用包名数组")
        } else if (mode == "allowlist" && previous?.optString("mode") != "allowlist") JSONArray()
        else previous?.optJSONArray("exceptPackages") ?: JSONArray()
        if (chosen.length() > 32) return response(false, "invalid", "临时例外应用不能超过32个")
        for (index in 0 until chosen.length()) {
            val pkg = chosen.optString(index)
            if (!pkg.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")))
                return response(false, "invalid", "例外应用必须是真实包名")
            exceptions.add(pkg)
        }
        if (mode == "allowlist" && exceptions.isEmpty())
            return response(false, "invalid", "白名单模式至少需要一个允许使用的应用；全面封锁请用 lockdown")
        val blocked = mutableSetOf<String>()
        val ownerLauncher = LuluAccessibilityService.ownerHomePackage(context)
        if (args.has("blockedAppNames") && mode !in setOf("home", "return"))
            return response(false, "invalid", "blockedAppNames 仅用于指定应用模式 home/return；本次未修改监督")
        val blockedArray = if (isBlanketMode(mode)) JSONArray()
        else if (args.has("blockedAppNames")) {
            runCatching {
                resolveBlockedNames(args) { LuluInstalledAppResolver.resolve(context, it) }
            }.getOrElse {
                return response(false, "app_resolution_failed",
                    it.message ?: "未能核实全部禁止应用；原监督保持不变")
            }
        } else if (args.has("blockedPackages")) {
            args.optJSONArray("blockedPackages")
                ?: return response(false, "invalid", "blockedPackages 需要应用包名数组")
        } else previous?.optJSONArray("blockedPackages") ?: JSONArray()
        if (blockedArray.length() > 32) return response(false, "invalid", "禁止应用不能超过32个")
        for (index in 0 until blockedArray.length()) {
            val pkg = blockedArray.optString(index)
            if (!pkg.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")))
                return response(false, "invalid", "禁止应用必须是真实包名")
            if (LuluScreenAwareness.isExcluded(context, pkg) || isOwnPackage(pkg, context.packageName) || pkg == ownerLauncher)
                return response(false, "denied", "系统、隐私或露露机自身不能加入禁止应用")
            blocked.add(pkg)
        }
        // home is a blocklist; lockdown and allowlist are distinct blanket modes.
        if (mode == "home" && blocked.isEmpty())
            return response(false, "invalid", "指定应用锁定 home 必须提供 blockedAppNames（准确显示名称数组）或 blockedPackages；全应用限制请明确选 lockdown；本次未修改监督")
        val now = System.currentTimeMillis()
        val startedAt = previous?.optLong("startedAt") ?: now
        val endsAt = if (retainDeadline) previous!!.optLong("endsAt") else
            resolveDeadline(now, startedAt, duration)
                ?: return response(false, "invalid", "请求超过本段监督的120分钟安全上限；最晚截止 " +
                    localDeadline(startedAt + MAX_LEASE_MINUTES * 60_000L) + "，原锁定时间未修改")
        val newPhase = startsHighFrequencyPhase(previous, mode, blocked)
        val fastReview = chooseHighFrequency(previous, newPhase, requestedFrequency, now)
        val enteringHigh = newPhase || (fastReview && previous?.let(::highFrequency) != true)
        val highSince = if (!fastReview) 0L else if (enteringHigh) now
            else previous?.optLong("highFrequencySince", previous.optLong("startedAt")) ?: now
        val session = JSONObject()
            .put("id", previous?.optString("id") ?: UUID.randomUUID().toString())
            .put("characterId", role).put("mode", mode).put("goal", goal)
            .put("highFrequency", fastReview)
            .put("highFrequencySince", highSince)
            .put("origin", if (LuluUsageLock.roleAuthorized(context, role)) "usage_guard" else previous?.optString("origin", "standalone") ?: "standalone")
            .put("startedAt", startedAt)
            .put("endsAt", endsAt)
            .put("exceptPackages", JSONArray(exceptions.toList()))
            .put("blockedPackages", JSONArray(blocked.toList()))
        if (!prefs(context).edit().putString(ACTIVE, session.toString()).commit())
            return response(false, "failed", "无法持久化强制监督会话")
        enforcementDiagnostic = null
        LuluAccessibilityService.refreshAppLock()
        lastPackage = ""
        lastObservationAt = 0L
        lastReturnAttemptAt = 0L
        if (enteringHigh || previous == null || fastReview != highFrequency(previous)) {
            prefs(context).edit().putLong("lastReview", now).apply()
            reviewDiagnostic = null
        }
        showNotice(context, session)
        // Expiry is a local time limit, not a character decision to continue watching.
        val expiry = OneTimeWorkRequestBuilder<LuluStrictExpiryWorker>()
            .setInitialDelay(session.optLong("endsAt") - now + 2_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString("sessionId", session.optString("id")).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-strict-expiry-" + session.optString("id"), ExistingWorkPolicy.REPLACE, expiry)
        writer.execute {
            record(role, "strict-mode-" + session.optString("id") + "-" + now,
                "角色目标=" + goal + "；监督方式=" + mode + "；安全租约到期=" +
                    Instant.ofEpochMilli(session.optLong("endsAt")) +
                    "；高频感知=" + fastReview + "；禁止应用=" + blocked.joinToString() + "；例外应用=" + exceptions.joinToString() +
                    "。主人可随时退出", EventEvidenceKind.ToolResult)
        }
        return JSONObject().put("success", true).put("status", "active")
            .put("sessionId", session.optString("id"))
            .put("mode", mode).put("goal", goal).put("highFrequency", fastReview)
            .put("exceptPackages", JSONArray(exceptions.toList()))
            .put("blockedPackages", JSONArray(blocked.toList()))
            .put("endsAt", Instant.ofEpochMilli(session.optLong("endsAt")).toString())
            .put("endsAtLocal", localDeadline(endsAt))
            .put("remainingSeconds", ((endsAt - now + 999L) / 1000L).coerceAtLeast(0L))
            .put("deadlineChanged", previous?.optLong("endsAt") != endsAt)
            .put("summary", if (requestedFrequency == false && fastReview)
                "新干预先进入高频感知，首分钟后可根据实际反馈降频；安全租约到期不代表目标完成"
                else "目标监督已启动或调整；安全租约到期不代表目标已完成").toString()
    }

    fun status(context: Context, role: String, includeRecent: Boolean = true): String {
        val state = active(context)
        if (state?.optString("characterId") != role)
            return response(true, "inactive", "本角色当前没有有效强制模式")
        return JSONObject().put("success", true).put("status", "active")
            .put("mode", state.optString("mode"))
            .put("goal", state.optString("goal"))
            .put("blockedPackages", state.optJSONArray("blockedPackages") ?: JSONArray())
            .put("exceptPackages", state.optJSONArray("exceptPackages") ?: JSONArray())
            .put("endsAt", Instant.ofEpochMilli(state.optLong("endsAt")).toString())
            .put("endsAtLocal", localDeadline(state.optLong("endsAt")))
            .put("remainingSeconds", ((state.optLong("endsAt") - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(0L))
            .put("execution", enforcementStatus(context))
            .put("review", reviewStatus(context))
            .put("highFrequency", highFrequency(state))
            .put("highFrequencySince", state.optLong("highFrequencySince", state.optLong("startedAt")))
            .put("reviewIntervalSeconds", if (highFrequency(state)) REVIEW_GAP / 1000 else 0)
            .apply {
                if (includeRecent) put("recent", prefs(context).getString("recent_" + state.optString("id"), "[]"))
            }
            .toString()
    }

    /** General supervision uses its existing low-frequency observation path. */
    @Synchronized
    fun onWindowChanged(context: Context, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (Build.VERSION.SDK_INT >= 30 && event.displayId > Display.DEFAULT_DISPLAY) return
        val expected = if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            event.packageName?.toString() else null
        observeForeground(context, expected)
    }

    @Synchronized
    fun onPulse(context: Context) {
        observeForeground(context, null)
        requestPeriodicReview(context)
    }

    internal fun reviewDue(startedAt: Long, lastAttemptAt: Long, now: Long): Boolean =
        now >= maxOf(startedAt, lastAttemptAt) &&
            now - maxOf(startedAt, lastAttemptAt) >= REVIEW_GAP

    internal fun reviewAllowed(context: Context, id: String, role: String): Boolean {
        val session = active(context) ?: return false
        return id.isNotBlank() && session.optString("id") == id &&
            session.optString("characterId") == role && highFrequency(session) &&
            LuluAccessibilityService.state.value.connected &&
            (session.optString("mode") == "observe" || LuluScreenAwareness.directReturnAllowed(context)) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    internal fun reviewStatus(context: Context): String {
        val session = active(context) ?: return "未启用"
        val id = session.optString("id")
        if (!highFrequency(session)) return "角色选择普通感知；本地限制仍有效"
        return reviewDiagnostic?.takeIf { it.first == id }?.second ?: "高频感知：约每1分钟复议"
    }

    /** The existing connected service pulse provides the deadline even when
     * the owner never switches apps. No extra screenshot or polling model. */
    @Synchronized
    internal fun requestPeriodicReview(context: Context) {
        val app = context.applicationContext
        val session = active(app) ?: return
        val id = session.optString("id")
        val role = session.optString("characterId")
        if (!reviewAllowed(app, id, role)) return
        val now = System.currentTimeMillis()
        val p = prefs(app)
        if (!reviewDue(session.optLong("startedAt"), p.getLong("lastReview", 0L), now)) return
        // Prefer the existing role-authored minute appointment if it is due
        // now or about to run. Both consume the same live supervision context.
        if (com.jiacimu.lulu.data.RoleDayScheduleStore.hasImminentQuickConcernCheck(
                app, role, Instant.ofEpochMilli(now), LOCAL_SAMPLE_GAP)) return
        if (com.jiacimu.lulu.data.CharacterMotiveReviewScheduler.hasImminentAttention(
                role, Instant.ofEpochMilli(now), LOCAL_SAMPLE_GAP)) return
        if (!reviewInFlight.compareAndSet(false, true)) return
        if (!p.edit().putLong("lastReview", now).commit()) {
            reviewInFlight.set(false)
            return
        }
        // Snapshot only non-sensitive, observed foreground evidence, on the
        // accessibility callback thread. Do not infer sleep from a dark screen.
        val observed = runCatching {
            val locked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked
            val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive
            val pkg = if (interactive == true && locked == false)
                LuluAccessibilityService.ownerForegroundPackage().orEmpty() else ""
            when {
                interactive == false -> "屏幕未唤醒；不能证明已经睡着"
                locked == true -> "设备锁屏；不能证明已经睡着"
                pkg.isBlank() -> "当前主屏应用未核实"
                LuluScreenAwareness.isExcluded(app, pkg) -> "当前是受保护窗口，不读取应用内容"
                else -> "当前主屏应用=$pkg"
            }
        }.getOrDefault("本次主屏状态采样失败；实际情况未知")
        reviewDiagnostic = id to "高频感知正在排队或执行"
        reviewScope.launch {
            try {
                if (!reviewAllowed(app, id, role)) return@launch
                initializeBackgroundRuntime(app)
                if (!reviewAllowed(app, id, role)) return@launch
                val snapshot = recentObservationContext(app, id)
                SharedExperienceTimeline.record(
                    "strict-review-" + id + "-" + now, role, "临时强制监督", "手机",
                    "本次真实状态（采样时刻=$now）：$observed；最近应用变化与拦截核验：$snapshot",
                    source = "strict-mode", evidenceKind = EventEvidenceKind.Observation,
                    triggerExtraction = false)
                val evaluated = ProactivePerceptionRuntime.runDueCycle(app,
                    "强制监督一分钟复议：根据本人目标、当前真实屏幕状态与拦截回执，自行决定提醒、继续、调整或结束；未收到回复或锁屏不能证明目标完成",
                    targetCharacterId = role, force = true, strictReviewSessionId = id)
                if (reviewAllowed(app, id, role)) {
                    reviewDiagnostic = id to if (evaluated > 0)
                        "最近一次高频感知已完成；约1分钟后再次检查"
                    else "本轮未产生独立感知（聊天/电话/近期感知或其他运行条件）；下个周期复查"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (reviewAllowed(app, id, role))
                    reviewDiagnostic = id to "本轮高频感知未完成；下个周期复查"
            } finally {
                reviewInFlight.set(false)
            }
        }
    }

    private fun observeForeground(context: Context, expectedPackage: String?) {
        val session = active(context) ?: return
        if (session.optString("mode") != "observe" &&
            !LuluScreenAwareness.directReturnAllowed(context)) {
            stop(context, session.optString("id"), "切回授权已撤销")
            return
        }
        // Targeted app locks are handled immediately by the accessibility service.
        if (usesFastEnforcer(session.optString("mode"))) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            stop(context, session.optString("id"), "监督通知已关闭")
            return
        }
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        if (keyguard?.isKeyguardLocked != false || power?.isInteractive != true) return
        val foreground = LuluAccessibilityService.ownerForegroundPackage().orEmpty()
        if (foreground.isBlank() || (expectedPackage != null && expectedPackage != foreground)) return
        val mode = session.optString("mode")
        if (LuluScreenAwareness.isExcluded(context, foreground)) return
        val now = System.currentTimeMillis()
        val changed = lastPackage != foreground
        if (!changed && now - lastObservationAt < LOCAL_SAMPLE_GAP) return
        lastPackage = foreground
        lastObservationAt = now
        val except = (session.optJSONArray("exceptPackages") ?: JSONArray()).let { array ->
            (0 until array.length()).map { array.optString(it) }.toSet()
        }
        val blocked = (session.optJSONArray("blockedPackages") ?: JSONArray()).let { array ->
            (0 until array.length()).map { array.optString(it) }.toSet()
        }
        val homePackage = LuluAccessibilityService.ownerHomePackage(context)
        // A launcher is a safe escape surface, never something to intercept.
        val interrupt = !LuluAccessibilityService.ownerAppVisible(context) && homePackage != null && foreground != homePackage &&
            shouldReturn(session.optString("mode"), foreground,
                context.packageName, except, false, blocked)
        val attempt = interrupt && (changed || now - lastReturnAttemptAt >= LOCAL_SAMPLE_GAP)
        if (attempt) lastReturnAttemptAt = now
        val id = session.optString("id")
        val accepted = when {
            !attempt -> false
            isBlanketMode(mode) -> LuluAccessibilityService.requestOwnerHome()
            else -> LuluAccessibilityService.requestLuluForeground(context)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (active(context)?.optString("id") != id) return@postDelayed
            val after = LuluAccessibilityService.ownerForegroundPackage().orEmpty()
            val confirmed = attempt && accepted && after.isNotBlank() &&
                when (session.optString("mode")) {
                    "lockdown", "allowlist" -> homePackage != null && after == homePackage
                    "return" -> after == context.packageName
                    else -> false
                }
            val detail = "前台应用=" + foreground + "；目标=" + session.optString("goal") +
                "；监督=" + session.optString("mode") + "；尝试切回=" + accepted +
                "；切回后核实=" + after + "；成功=" + confirmed
            writer.execute { storeObservation(context, id, session.optString("characterId"), detail) }
        }, if (attempt) 650L else 100L)
    }

    private fun appLabel(context: Context, pkg: String): String = runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** Record the visit immediately; final exit verification is separate. */
    fun recordAppLockAttempt(context: Context, id: String, role: String, target: String,
        mode: String, accepted: Boolean, visitId: String) {
        val at = Instant.now()
        val app = appLabel(context, target)
        writer.execute {
            SharedExperienceTimeline.record("app-lock-attempt-" + visitId, role,
                "应用锁尝试", "手机", JSONObject().put("app", app).put("packageName", target)
                    .put("accepted", accepted).put("mode", mode).put("visitId", visitId)
                    .put("confirmed", false).toString(), occurredAt = at, sessionId = id,
                source = "app-lock-attempt", evidenceKind = EventEvidenceKind.ToolResult,
                triggerExtraction = false)
            storeObservation(context.applicationContext, id, role,
                "尝试打开 $app ($target)；模式=$mode；系统接收=$accepted；退出尚未核实",
                JSONObject().put("kind", "attempt").put("visitId", visitId)
                    .put("app", app).put("packageName", target).put("accepted", accepted), at.toEpochMilli())
        }
    }

    fun recordAppLockObservation(context: Context, id: String, role: String,
        target: String, foreground: String, accepted: Boolean, mode: String = "home",
        visitId: String = UUID.randomUUID().toString(), attemptedAt: Long = System.currentTimeMillis()) {
        val launcher = if (isBlanketMode(mode)) LuluAccessibilityService.ownerHomePackage(context) else null
        val confirmed = accepted && foreground.isNotBlank() &&
            (if (isBlanketMode(mode)) foreground == launcher else foreground != target)
        val detail = "锁定应用=$target；模式=$mode；返回请求接收=$accepted；切回后核实=$foreground；成功=$confirmed"
        reportEnforcement(id, if (confirmed) "已核实拦截 $target" else "拦截未确认：$target；前台=$foreground")
        val at = Instant.now()
        val app = appLabel(context, target)
        writer.execute {
            // One durable receipt per actual visit, not every watchdog sample.
            // No extra model call is scheduled per interception.
            SharedExperienceTimeline.record("app-lock-visit-" + visitId, role,
                "应用锁拦截", "手机", JSONObject().put("app", app).put("packageName", target)
                    .put("confirmed", confirmed).put("accepted", accepted).put("mode", mode)
                    .put("visitId", visitId).put("attemptedAt", attemptedAt).put("afterPackage", foreground).toString(),
                occurredAt = at, sessionId = id, source = "app-lock-interception",
                evidenceKind = EventEvidenceKind.ToolResult, triggerExtraction = false)
            storeObservation(context.applicationContext, id, role,
                "$app ($target)；$detail",
                JSONObject().put("kind", "result").put("visitId", visitId)
                    .put("app", app).put("packageName", target).put("accepted", accepted)
                    .put("confirmed", confirmed).put("afterPackage", foreground), at.toEpochMilli())
            // Escalate immediately if user repeatedly hits blocked apps (3+ times within 3 minutes).
            if (confirmed) {
                val p = prefs(context.applicationContext)
                val nowMs = at.toEpochMilli()
                val recentHits = runCatching {
                    JSONArray(p.getString("rapid_hits_$id", "[]"))
                }.getOrDefault(JSONArray())
                val kept = JSONArray()
                for (idx in 0 until recentHits.length()) {
                    val ts = recentHits.optLong(idx, 0L)
                    if (nowMs - ts in 0L..180_000L) kept.put(ts)
                }
                kept.put(nowMs)
                val lastEscalate = p.getLong("rapid_escalate_$id", 0L)
                val shouldEscalate = kept.length() >= 3 && (nowMs - lastEscalate) >= 180_000L
                val editor = p.edit().putString("rapid_hits_$id", kept.toString())
                if (shouldEscalate) editor.putLong("rapid_escalate_$id", nowMs)
                editor.apply()
                if (shouldEscalate) {
                    runCatching {
                        com.jiacimu.lulu.data.ProactivePerceptionScheduler.scheduleToolResultPerception(
                            context.applicationContext, role, "app-lock-visit-$visitId"
                        )
                    }
                }
            }
        }
    }

    private fun storeObservation(context: Context, id: String, role: String, detail: String,
        fields: JSONObject = JSONObject(), observedAt: Long = System.currentTimeMillis()) {
        if (active(context)?.optString("id") != id) return
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val key = "recent_" + id
        val old = runCatching { JSONArray(p.getString(key, "[]")) }.getOrDefault(JSONArray())
        val next = JSONArray()
        for (index in (old.length() - 19).coerceAtLeast(0) until old.length()) next.put(old.opt(index))
        next.put(fields.put("at", observedAt).put("time", Instant.ofEpochMilli(observedAt)
            .atZone(java.time.ZoneId.systemDefault()).toString()).put("detail", detail))
        p.edit().putString(key, next.toString()).apply()
        // Evidence is consumed by the independent minute review, not a model call per switch.
    }

    private fun record(role: String, id: String, detail: String, kind: EventEvidenceKind) {
        runCatching {
            SharedExperienceTimeline.record(id, role, "临时强制监督", "手机", detail,
                source = "strict-mode", evidenceKind = kind, triggerExtraction = false)
        }
    }

    @Synchronized
    fun stop(context: Context, id: String = "", reason: String = "强制模式结束"): Boolean {
        val current = stored(context)
        val sessionId = current.optString("id")
        if (sessionId.isBlank() || (id.isNotBlank() && id != sessionId)) return false
        if (!prefs(context).edit().remove(ACTIVE)
                .remove("recent_" + sessionId).commit()) return false
        lastPackage = ""
        lastObservationAt = 0L
        lastReturnAttemptAt = 0L
        enforcementDiagnostic = null
        reviewDiagnostic = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
        LuluAccessibilityService.refreshAppLock()
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork("lulu-strict-review-" + sessionId)
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork("lulu-strict-expiry-" + sessionId)
        writer.execute {
            record(current.optString("characterId"), "strict-ended-" + sessionId,
                reason, EventEvidenceKind.Observation)
        }
        return true
    }

    /** Explicit owner stop revokes future automatic role restarts. */
    fun ownerStop(context: Context, reason: String = "主人结束强制监督") {
        com.jiacimu.lulu.data.RoleDeviceGrants.migrate(context)
        LuluUsageLock.setEnabled(context, false)
        stop(context, reason = reason)
    }

    fun restore(context: Context) {
        val value = stored(context)
        if (value.optString("id").isBlank()) return
        if (active(context) == null || !notificationsReady(context) ||
            (value.optString("mode") != "observe" &&
                !LuluScreenAwareness.directReturnAllowed(context)))
            stop(context, value.optString("id"), "授权、通知或时限失效")
        else {
            showNotice(context, value)
            LuluAccessibilityService.refreshAppLock()
        }
    }

    private fun recentObservationContext(context: Context, id: String): String {
        val arr = runCatching { JSONArray(prefs(context).getString("recent_" + id, "[]")) }
            .getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.takeLast(12)
            .joinToString("\n") { row ->
                val time = row.optString("time").ifBlank {
                    Instant.ofEpochMilli(row.optLong("at")).atZone(java.time.ZoneId.systemDefault()).toString()
                }
                time + "：" + row.optString("detail") +
                    row.optString("visitId").takeIf(String::isNotBlank)?.let { "；同次尝试ID=$it" }.orEmpty()
            }
    }

    fun modelContext(context: Context, role: String): String {
        if (role.startsWith("resident:")) return ""
        return "【角色自主目标监督】主人授权=" + roleGranted(context, role) +
            "；直接切回授权=" + LuluScreenAwareness.directReturnAllowed(context) +
            "；本角色状态=" + status(context, role, includeRecent = false) + "。" +
            (active(context)?.takeIf { it.optString("characterId") == role }
                ?.let { "\n【本段真实应用操作记录】\n" + recentObservationContext(context, it.optString("id")) }
                .orEmpty()) +
            "\n一次拦截尝试和后续结果有同一 visitId，不要误算成两次打开；已尝试不等于使用成功。可按本人判断主动发私聊、提醒或继续观察，不机械发送。\n" +
            "strict_supervision 支持 start/adjust/stop/status；主人授权=true 时，已获得常驻限时监督许可，可依本人对当前真实情况的判断直接 start/adjust，无需先问主人能不能开启或等本轮再次同意；若要限制应用，仍须具备直接切回授权。主人明确停止或撤权必须尊重。start 需要真实具体 goal（或明确选择本人当前约定 goalTaskId，或复用本步具体 reason）；不要重复填写同一原因。" +
            "mode=observe 只观察；mode=return 切回露露机；mode=home 限时锁定指定普通 App，重复打开会先返回并显示解锁时间，仍停在该 App 才回桌面；" +
            "mode=lockdown 是单独的全面限制模式：当你认为主人现在不该使用其他普通 App 时，" +
            "例如可根据当下真实督睡目标调用 strict_supervision，args={\"action\":\"start\",\"goal\":\"按约定结束刷手机并开始休息\",\"mode\":\"lockdown\",\"minutes\":30}；" +
            "任何非露露机、非桌面、非系统保护的普通 App 都立即尝试切回手机桌面，" +
            "忽略 blockedPackages 与 exceptPackages，不能当作真正的系统级 App 锁。" +
            "mode=allowlist 是全面限制加白名单：仅指定的普通应用放行，其余普通应用立即切回桌面，忽略 blockedPackages。若用户要求只留某个/某几个App、其他全锁，且你同意执行，必须选 allowlist，不能改成只锁几个常用App的 home 黑名单。可直接传 exceptAppNames（本机按准确显示名称查询并解析真实包名，无须打开应用或后台查手机），或者已核实的 exceptPackages（二选一）。首次进入必须提供非空名单；任何名称不明或同名会返回失败、原监督不变，不猜包名或退化成黑名单。已有监督且只改范围时调用 adjust，显式传 mode=allowlist 和名单，不传 minutes 即保留原截止时间。mode=home 仅用于指定禁止哪些应用，必须给出非空 blockedAppNames（本机按应用显示名称解析）或 blockedPackages（二选一）；例如锁微信：mode=home,blockedAppNames=[微信]；新建 home/lockdown/allowlist 必须明确 minutes（5至120）。mode=return 可以按名单或全部切回露露机。" +
            "minutes 是从本次调用时刻起的剩余分钟数，不是原始总时长。若你同意十分钟后解锁，现在就调用 strict_supervision，args={\"action\":\"adjust\",\"minutes\":10}；无需等十分钟后再联系或请主人重复请求。未提供 mode/goal/名单时保留原值；未提供 minutes 则保留原截止时间；立即解除用 stop。你可自主同意或不同意请求，不要把承诺当成执行。goal 只写监督目的，不写解锁时间。回复承诺以成功回执 endsAtLocal（手机本地时间，含时区）为准，失败不宣称已修改；到期本机自动放行，无需模型再次感知。若超过本段120分钟安全上限，调用会拒绝并返回最晚时间。" +
            "exceptPackages 适用于 allowlist、home 和 return；exceptAppNames 仅用于 allowlist；纯 lockdown 不使用白名单。须由你基于实际承诺、原因与新鲜证据选择，" +
            "不能仅因提示词示例就默认全面限制，也不可无目标永久开启。" +
            "你可决定何时停止或重新启动；安全租约默认最多120分钟，并不代表任务完成。" +
            "目标确证达成后主动 stop，未证实可继续或安排稍后复查。" +
            "home/lockdown/allowlist 通过主屏窗口事件和约180毫秒本地补查执行；其他观察模式约10秒检查前台；新启监督、切换到新的限制档位或扩大指定锁定范围时，自动先进入约一分钟一次的高频感知。首分钟后，你根据真实应用记录、用户原话及当前情况自主决定何时 adjust highFrequency=false（只恢复普通感知，锁定与原截止时间保持）或继续高频；没有固定结束时长，不因无回复自动判断目标达成。后续情况变化时可 adjust highFrequency=true 再次加密感知；停止整个监督始终可用。角色也可在无强制监督时通过 appraisal.pendingConcerns.reviewSoon=true 选择一分钟关心回看；聊天/电话优先，系统休眠可能延迟，" +
            "不是每10秒截图或付费；锁屏、无回复并不能证明睡着。" +
            "这里只能切换前台，不能真正强停或系统级锁死第三方 App；" +
            "系统/支付/通话/隐私应用受保护，主人可从设置或通知随时关闭并撤销未来重启权。" +
            "操作成功需新证据验证，旧回执不能充当现在的状态。" +
            LuluUsageLock.modelContext(context, role)
    }
}

class LuluStrictModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "lulu.strict.STOP") {
            val id = intent.getStringExtra("sessionId").orEmpty()
            if (id.isNotBlank() && LuluStrictMode.active(context)?.optString("id") == id)
                LuluStrictMode.ownerStop(context, "主人从通知栏主动停止")
        }
    }
}

class LuluStrictReviewWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Old installations may still have an event-driven worker queued.
        // The live service owns the new recurring deadline; do not double-charge.
        return Result.success()
    }
}

/** Backup expiry even when there are no later app-switch accessibility events. */
class LuluStrictExpiryWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("sessionId").orEmpty()
        val session = LuluStrictMode.active(applicationContext)
        if (id.isNotBlank() && session?.optString("id") == id) {
            // An adjusted session will have replaced this worker with its new deadline.
            return Result.success()
        }
        if (id.isNotBlank()) LuluStrictMode.stop(applicationContext, id, "限时监督到期")
        return Result.success()
    }
}
