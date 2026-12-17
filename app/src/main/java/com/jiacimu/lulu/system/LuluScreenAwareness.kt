package com.jiacimu.lulu.system

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.content.BroadcastReceiver
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.CompanionActionRuntime
import com.jiacimu.lulu.data.initializeBackgroundRuntime
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.ai.VisionModelService
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Pure authorization/state boundary: role intent never bypasses owner's control. */
internal object LuluDirectReturnPolicy {
    fun blockReason(
        granted: Boolean, tracking: Boolean, connected: Boolean,
        interactive: Boolean, locked: Boolean, foregroundPackage: String,
        luluPackage: String, protectedApp: Boolean,
    ): String? = when {
        !granted -> "主人未开启「允许角色直接切回露露机」"
        !tracking -> "主人关闭了应用使用感知"
        !connected -> "主屏无障碍服务未连接，不能切换应用"
        !interactive || locked -> "手机已锁屏或屏幕未唤醒，不主动打断"
        foregroundPackage.isBlank() -> "无法核实主人主屏正在使用的应用"
        foregroundPackage == luluPackage -> "露露机已经在前台，无须切换"
        protectedApp -> "当前是系统或敏感应用，禁止强制切换"
        else -> null
    }
}

/** Independent Android implementation. No Veglia server, polling loop, or screenshot files. */
object LuluScreenAwareness {
    private const val PREFS = "lulu_screen_awareness_v1"
    const val CONSENT = "owner_consented"
    const val TRACK_APPS = "track_apps"
    const val ON_DEMAND = "on_demand"
    const val AUTONOMOUS = "autonomous"
    const val SUMMON = "summon"
    const val DIRECT_RETURN = "direct_return"
    const val EXCLUDED = "excluded_packages"
    private const val LAST_AUTO = "last_autonomous_attempt"
    private const val LAST_DIAG = "last_diagnostic"
    private const val PENDING_CAPTURE = "pending_capture_permission"
    private const val CAPTURE_CHANNEL = "lulu_screen_requests_v1"
    // One-shot screenshot progress must not produce a heads-up overlay:
    // a high-importance SystemUI window can change the observed foreground.
    // Keep the existing high-priority channel only for requests that need approval.
    private const val CAPTURE_PROGRESS_CHANNEL = "lulu_screen_progress_v2"
    private const val CAPTURE_NOTIFICATION_ID = 41032
    private const val CAPTURE_EXPIRES_MS = 120_000L
     private val busy = AtomicBoolean(false)
    private val blockedPrefixes = listOf(
        "com.android.systemui", "com.android.settings", "com.android.permissioncontroller",
        "com.google.android.permissioncontroller", "com.google.android.apps.authenticator",
        "com.google.android.gms.auth", "com.google.android.apps.wallet",
        "com.android.vending.billing", "com.miui.securitycenter",
        "com.android.incallui", "com.android.dialer", "com.google.android.dialer",
    )

    fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun consented(context: Context) = preferences(context).getBoolean(CONSENT, false)
    fun appTracking(context: Context) = preferences(context).getBoolean(TRACK_APPS, true)
    /**
     * A role's existing screen-operation grant also authorizes foreground
     * accessibility screenshots for that SAME role. Older global consent
     * remains valid. The owner's switches can still disable observation.
     * The owner's role grant is persistent, not a timed screenshot session.
     * A previous screenshot, a stopped request, or an expired pending dialog
     * cannot revoke it. Report exactly which saved switch prevents execution.
     */
    fun authorizationBlockReason(
        context: Context, characterId: String, userRequested: Boolean,
    ): String? {
        val p = preferences(context)
        val ownerAuthorized = p.getBoolean(CONSENT, false) ||
            LuluRolePhoneAuthorization.isGranted(context, characterId)
        return when {
            !ownerAuthorized ->
                "尚未授予本角色屏幕操作或屏幕视觉授权（无需MediaProjection录屏弹窗）"
            !p.getBoolean(ON_DEMAND, true) ->
                "主人关闭了按需屏幕视觉开关；已保存的角色授权并没有过期"
            !userRequested && !p.getBoolean(AUTONOMOUS, true) ->
                "主人关闭了角色自主屏幕观察；明确请求的按需截图仍获授权"
            else -> null
        }
    }
    fun onDemandAllowed(context: Context, characterId: String = ""): Boolean =
        authorizationBlockReason(context, characterId, userRequested = true) == null
    fun autonomousAllowed(context: Context, characterId: String = ""): Boolean =
        authorizationBlockReason(context, characterId, userRequested = false) == null
    fun summonAllowed(context: Context) = consented(context) &&
        preferences(context).getBoolean(SUMMON, true)

    /** This is a separately opt-in interruption, NEVER part of general screen
     * or virtual-device permission. An old install defaults to DISABLED. */
    fun directReturnAllowed(context: Context) = consented(context) &&
        preferences(context).getBoolean(DIRECT_RETURN, false)

    fun excluded(context: Context): Set<String> = preferences(context).getString(EXCLUDED, "")
        .orEmpty().split(Regex("[,;\\s]+")).map(String::trim)
        .filter { it.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")) }.toSet()

    fun isExcluded(context: Context, packageName: String): Boolean =
        packageName.isBlank() ||
        blockedPrefixes.any { packageName == it || packageName.startsWith(it + ".") } ||
        packageName.contains("bank", ignoreCase = true) ||
        packageName.contains("password", ignoreCase = true) ||
        packageName.contains("authenticator", ignoreCase = true) ||
        packageName in excluded(context)

    /**
     * Viewing a screen is distinct from acting inside a protected application.
     * For owner-authorized one-shot screenshots, honor the owner's own app
     * exclusions. Android may still reject secure or locked screenshots.
     * Device operations keep stronger system/password/payment guards.
     */
    internal fun isCaptureExcluded(context: Context, packageName: String): Boolean =
        packageName.isNotBlank() && packageName in excluded(context)

    /**
     * A missing accessibility root means the window is UNKNOWN, not private.
     * Keeping those cases distinct prevents a role from falsely attributing
     * a lost focus/window to the owner's privacy preferences.
     */
    internal fun screenWindowBlockReason(context: Context, packageName: String): String? =
        when {
            packageName.isBlank() ->
                "暂时无法识别当前主屏窗口（无障碍窗口未就绪），并非隐私规则禁止；请重新观察"
            isCaptureExcluded(context, packageName) ->
                "主人在屏幕视觉设置中明确排除了这个 App：$packageName"
            else -> null
        }

    /**
     * Display-0 pixels remain real even without an accessibility tree.
     * An unidentified app is allowed only when the owner has no excluded
     * packages, because otherwise the exclusion could not be verified.
     */
    internal fun captureWindowReason(context: Context, packageName: String): String? = when {
        isCaptureExcluded(context, packageName) ->
            "主人明确排除了这个 App 的截图：$packageName"
        packageName.isBlank() && excluded(context).isNotEmpty() ->
            "当前App未知，无法核实主人自定义排除项；请重新观察"
        else -> null
    }

    /**
     * Android may briefly hand us an empty root or a transient SystemUI window
     * while an IME/heads-up notice changes focus. Wait for stable owner-display
     * evidence, but never substitute an old screenshot or another display.
     */
    private suspend fun freshOwnerSnapshot(expectedPackage: String? = null): AccessibilitySnapshot {
        var snapshot = withContext(Dispatchers.Main) { LuluAccessibilityService.observe() }
        repeat(3) { attempt ->
            if (!snapshot.connected) return snapshot
            if (snapshot.packageName.isNotBlank() &&
                (expectedPackage == null || snapshot.packageName == expectedPackage))
                return snapshot
            delay(160L + attempt * 70L)
            snapshot = withContext(Dispatchers.Main) { LuluAccessibilityService.observe() }
        }
        return snapshot
    }

    fun diagnostics(context: Context) =
        preferences(context).getString(LAST_DIAG, "尚未尝试获取屏幕图像").orEmpty()
    private fun report(context: Context, state: String) {
        preferences(context).edit().putString(LAST_DIAG,
            Instant.now().toString() + " · " + state.take(130)).apply()
    }
    private fun rejected(context: Context, reason: String, status: String = "waiting_user"): String {
        report(context, reason)
        return JSONObject().put("success", false).put("status", status).put("error", reason).toString()
    }

    private fun notificationsAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CAPTURE_CHANNEL,
            "屏幕查看请求", NotificationManager.IMPORTANCE_HIGH))
        return manager.getNotificationChannel(CAPTURE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * A screenshot already permitted by the owner needs only an unobtrusive
     * status notice, NOT the unrelated high-priority permission-request channel.
     * Disabling heads-up approval banners must not disable approved viewing.
     */
    private fun progressNotificationsAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CAPTURE_PROGRESS_CHANNEL,
            "屏幕查看状态", NotificationManager.IMPORTANCE_LOW))
        return manager.getNotificationChannel(CAPTURE_PROGRESS_CHANNEL)?.importance !=
            NotificationManager.IMPORTANCE_NONE
    }

    private fun requestCapture(context: Context, characterId: String, requestId: String): String {
        val canNotify = notificationsAvailable(context)
        if (!canNotify && !LuluScreenRequestPopup.available(context)) return rejected(context,
            "未开启悬浮窗和通知权限，无法让主人看见屏幕查看请求")
        val prefs = preferences(context)
        val existing = runCatching { JSONObject(prefs.getString(PENDING_CAPTURE, "{}")) }.getOrNull()
        val now = System.currentTimeMillis()
        if (existing != null && existing.optString("id").isNotBlank() &&
            now - existing.optLong("at") in 0L..CAPTURE_EXPIRES_MS) {
            return rejected(context, "已有一条屏幕查看请求等待主人选择", "waiting_user")
        }
        val id = requestId.ifBlank { java.util.UUID.randomUUID().toString() }
        val payload = JSONObject().put("id", id).put("characterId", characterId)
            .put("at", now)
        if (!prefs.edit().putString(PENDING_CAPTURE, payload.toString()).commit())
            return rejected(context, "无法保存屏幕查看请求", "failed")
        val roleName = runCatching {
            MigratedDomainStores.characters.get(characterId).displayName
        }.getOrNull()?.takeIf(String::isNotBlank) ?: "角色"
        fun decisionIntent(approved: Boolean): PendingIntent {
            val intent = Intent(context, LuluScreenRequestReceiver::class.java)
                .setAction(if (approved) "lulu.screen.ALLOW" else "lulu.screen.DENY")
                .putExtra("requestId", id).putExtra("characterId", characterId)
            return PendingIntent.getBroadcast(context, id.hashCode() + if (approved) 1 else 2,
                intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        if (canNotify) {
        val notice = Notification.Builder(context, CAPTURE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("$roleName 想看屏幕")
            .setContentText("允许一次 · 拒绝")
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_view,
                "允许一次", decisionIntent(true)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,
                "拒绝", decisionIntent(false)).build())
            .setCategory(Notification.CATEGORY_REMINDER)
            .setPriority(Notification.PRIORITY_HIGH)
            .setAutoCancel(false)
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(CAPTURE_NOTIFICATION_ID, notice)
        }
        val popup = LuluScreenRequestPopup.showCapture(
            context, roleName, id,
            stillPending = {
                val pending = runCatching {
                    JSONObject(prefs.getString(PENDING_CAPTURE, "{}"))
                }.getOrNull()
                pending?.optString("id") == id && pending?.optString("characterId") == characterId
            },
            onAllow = { handleCaptureResponse(context.applicationContext, id, characterId, true) },
            onDeny = { handleCaptureResponse(context.applicationContext, id, characterId, false) },
            onFailure = {
                report(context, if (canNotify) "系统拒绝悬浮弹窗；已保留通知栏中的查看请求"
                    else "系统拒绝悬浮弹窗；未截图，可到权限与能力页检查悬浮窗权限")
            },
        )
        if (!canNotify && !popup) {
            prefs.edit().remove(PENDING_CAPTURE).commit()
            return rejected(context, "悬浮弹窗无法显示且通知不可用，未截图", "failed")
        }
        report(context, if (popup) "请求查看屏幕 · 已尝试悬浮弹窗，等待主人允许（未截图）"
            else "请求查看屏幕 · 通知后备，等待主人允许（未截图）")
        return JSONObject().put("success", true).put("status", "pending")
            .put("summary", if (popup) "已请求显示「请求查看屏幕」悬浮弹窗，尚未截图；主人可允许一次或拒绝"
                else "悬浮窗未授权，已发送「请求查看屏幕」通知；尚未截图").toString()
    }

    internal fun handleCaptureResponse(context: Context, id: String, characterId: String,
        approved: Boolean) {
        val prefs = preferences(context)
        val saved = runCatching { JSONObject(prefs.getString(PENDING_CAPTURE, "{}")) }.getOrNull()
            ?: return
        if (saved.optString("id") != id || saved.optString("characterId") != characterId) return
        val age = System.currentTimeMillis() - saved.optLong("at")
        if (age !in 0L..CAPTURE_EXPIRES_MS) {
            prefs.edit().remove(PENDING_CAPTURE).commit()
            report(context, "屏幕查看请求已过期，没有截图")
            return
        }
        if (!prefs.edit().remove(PENDING_CAPTURE).commit()) return
        LuluScreenRequestPopup.dismissCapture(id)
        context.getSystemService(NotificationManager::class.java)
            .cancel(CAPTURE_NOTIFICATION_ID)
        val canProceed = approved && autonomousAllowed(context)
        if (!canProceed) report(context, if (approved) "角色屏幕授权已撤销，未截图" else "主人拒绝查看屏幕，未截图")
        else report(context, "主人允许本次截图 · 等待实际截图")
        // Even a refusal is durable feedback to the character, never silent success.
        val work = OneTimeWorkRequestBuilder<LuluApprovedScreenWorker>()
            .setInputData(Data.Builder().putString("characterId", characterId)
                .putString("requestId", id).putBoolean("approved", canProceed).build())
            .setInitialDelay(if (canProceed) 2L else 0L, java.util.concurrent.TimeUnit.SECONDS).build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("screen-approved-$id", ExistingWorkPolicy.KEEP, work)
    }

    private fun viewingNotice(context: Context, title: String, message: String,
        finished: Boolean = false) {
        if (!progressNotificationsAvailable(context)) return
        context.getSystemService(NotificationManager::class.java)
            .notify(CAPTURE_NOTIFICATION_ID, Notification.Builder(context, CAPTURE_PROGRESS_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(title).setContentText(message)
                .setCategory(Notification.CATEGORY_STATUS)
                .setOnlyAlertOnce(true).setAutoCancel(finished)
                .setOngoing(!finished).build())
    }

    /** Owner-authorized on-demand/autonomous single-frame capture. The Android
     * permission, unlock state, exclusion list, visible notice and revocation
     * remain mandatory; autonomy does not mean hidden continuous recording. */
    suspend fun capture(context: Context, userRequested: Boolean,
        characterId: String = "", requestId: String = "", approved: Boolean = false,
        sessionId: String = "", saveToAlbum: Boolean = false,
        handoffToRole: Boolean = false, sendToChat: Boolean = false,
        chatCaption: String = "", handoffToPerception: Boolean = false,
        screenDemand: com.jiacimu.lulu.data.ScreenDemand? = null): String {
        authorizationBlockReason(context, characterId, userRequested)?.let { reason ->
            return rejected(context, reason)
        }
        fun studySessionValid(): Boolean = sessionId.isBlank() ||
            LuluStudyWatch.canObserve(context, characterId, sessionId)
        if (!studySessionValid()) return rejected(context, "学习监督已停止或到期，禁止继续截图")
        if (sendToChat && (characterId.isBlank() || characterId.startsWith("resident:") ||
            sessionId.isNotBlank()))
            return rejected(context, "屏幕分享仅限真实角色主动选择的一次私聊截图", "failed")
        if (Build.VERSION.SDK_INT < 30) return rejected(context, "Android 11 以下不支持", "failed")
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
            return rejected(context, "手机已锁屏，本次未截图", "failed")
        val first = freshOwnerSnapshot()
        if (!first.connected) return rejected(context, "Android 无障碍服务未连接，本次未截图", "failed")
        captureWindowReason(context, first.packageName)?.let { reason ->
            return rejected(context, reason,
                if (first.packageName.isBlank()) "unverified" else "denied")
        }
        // Autonomous owner consent is durable: no second approval dialog or
        // arbitrary five-minute veto after the role elects to observe.
        // Every invocation still obtains one new frame, never a recording.
        // A study session already has a separately enabled, ongoing STOP notification.
        // Do not gate approved monitoring on the unrelated one-off screenshot request channel.
        if (sessionId.isBlank() && !progressNotificationsAvailable(context) &&
            !LuluScreenRequestPopup.available(context))
            return rejected(context, "屏幕查看状态通知与悬浮提示都不可用；请开启其中一种提醒方式", "failed")
        if (!busy.compareAndSet(false, true)) return rejected(context, "当前已有识图请求", "busy")
        // The approved study session already has an ongoing, stoppable indicator.
        // Do not pop up another notice over the very screen we are capturing.
        if (sessionId.isBlank()) viewingNotice(context, "正在查看屏幕", "识别中")
        try {
            val bitmap = try {
                LuluAccessibilityService.captureBitmap(canCapture = screenDemand?.let { claim ->
                    { claim.current() && onDemandAllowed(context, characterId) }
                })
            }
                catch (error: Exception) {
                    return rejected(context, "Android 截图失败：" +
                        error.message.orEmpty().take(90), "failed")
                }
            val capturedAt = Instant.now()
            try {
                val fresh = freshOwnerSnapshot(expectedPackage = first.packageName)
                // Never deliver a frame when the owner app changed, the root
                // is unknown, access was revoked, or a protected page appeared.
                val verifiedPackage = fresh.packageName.ifBlank { first.packageName }
                val switchedKnownApps = first.packageName.isNotBlank() &&
                    fresh.packageName.isNotBlank() && first.packageName != fresh.packageName
                val exclusionsUnverifiable = excluded(context).isNotEmpty() &&
                    (first.packageName.isBlank() || fresh.packageName.isBlank())
                if (screenDemand?.current() == false || !onDemandAllowed(context, characterId) ||
                    (!userRequested && !autonomousAllowed(context, characterId)) ||
                    switchedKnownApps || exclusionsUnverifiable ||
                    captureWindowReason(context, verifiedPackage) != null ||
                    context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
                    return rejected(context, "截图期间页面切换、主人排除项无法核实或授权撤销，画面已丢弃", "unverified")
                if (!userRequested) preferences(context).edit()
                    .putLong(LAST_AUTO, System.currentTimeMillis()).apply()
                if (!studySessionValid()) return rejected(context, "监督授权已结束，已丢弃截图")
                // The owner asked to inspect the actual pictures the role saw.
                // Archive only a consented, verified frame, before optional vision
                // or chat delivery. A failed model call must not erase the picture;
                // an archive I/O error must not falsify the screen observation.
                val screenRecord = if (characterId.isNotBlank()) runCatching {
                    withContext(Dispatchers.IO) {
                        com.jiacimu.lulu.RolePhotoAlbumStore.recordScreenObservation(
                            context, characterId, bitmap, verifiedPackage, capturedAt,
                            studyWatch = sessionId.isNotBlank())
                    }
                } else null
                fun withScreenRecord(result: JSONObject): JSONObject =
                    result.put("screenRecordSaved", screenRecord?.isSuccess == true)
                        .put("screenRecordId", screenRecord?.getOrNull()?.id.orEmpty())
                        .put("screenRecordError",
                            screenRecord?.exceptionOrNull()?.message.orEmpty().take(100))
                report(context, if (sendToChat) "已取得截图，准备作为私聊图片发送"
                    else "已取得一帧截图，识图进行中")
                // Show only after a verified frame so this overlay cannot contaminate the screenshot.
                LuluScreenRequestPopup.showProgress(context)
                // An explicitly selected screen share is a REAL image message,
                // not a textual vision summary or a claimed screenshot. Never
                // deliver study-watch captures, excluded apps or revoked frames.
                // No extra paid vision call is needed just to forward pixels.
                if (sendToChat) {
                    val sent = try {
                        CompanionActionRuntime.sendCapturedScreenshot(
                            context, characterId, bitmap, chatCaption, verifiedPackage)
                    } catch (error: Exception) {
                        return rejected(context, "已取得截图，但图片未发送：" +
                            error.message.orEmpty().take(90), "failed")
                    }
                    if (handoffToRole && requestId.startsWith("reply-")) {
                        // Same-frame optional continuation; no second screenshot.
                        runCatching {
                            LuluScreenFrameHandoff.put(characterId, requestId,
                                VisionModelService.screenFrameDataUrl(bitmap))
                        }
                    }
                    val result = JSONObject(sent.asJson())
                        .put("status", "observed").put("sentToChat", true)
                        .put("packageName", verifiedPackage)
                        .put("capturedAt", capturedAt.toString())
                        .put("visibleText", fresh.visibleText.take(4500))
                        .put("verification", "本机真实单帧与角色私聊图片消息已持久化；不是持续录屏")
                    if (saveToAlbum) {
                        val photo = runCatching {
                            com.jiacimu.lulu.RolePhotoAlbumStore.saveCapture(
                                context, characterId, bitmap, "已发送给主人的手机屏幕截图")
                        }
                        result.put("albumSaved", photo.isSuccess)
                            .put("albumPhotoId", photo.getOrNull()?.id.orEmpty())
                            .put("albumError", photo.exceptionOrNull()?.message.orEmpty().take(100))
                    }
                    report(context, "已截图，并真正发出一条私聊图片消息")
                    return withScreenRecord(result).toString()
                }
                // A normal chat tool call can hand this real frame to the SAME
                // character's immediate next model request, beside accessibility text.
                // A focus screenshot is also sensory input for the same role.
                if ((sessionId.isNotBlank() || handoffToPerception || (handoffToRole && requestId.startsWith("reply-"))) &&
                    requestId.isNotBlank() && characterId.isNotBlank() && !saveToAlbum) {
                    if (!studySessionValid()) return rejected(context, "专注计时已暂停或结束，已丢弃截图")
                    val dataUrl = withContext(Dispatchers.Default) {
                        VisionModelService.screenFrameDataUrl(bitmap)
                    }
                    if (!studySessionValid()) return rejected(context, "专注期间的看屏授权已结束")
                    if (handoffToPerception && sessionId.isBlank())
                        LuluScreenFrameHandoff.putObservation(characterId, requestId, dataUrl, capturedAt.toString())
                    else LuluScreenFrameHandoff.put(characterId, requestId, dataUrl)
                    report(context, "已取得截图；交给同一角色的下一轮模型直接理解")
                    return withScreenRecord(JSONObject().put("success", true).put("status", "observed")
                        .put("summary", "已取得真实单帧，等待同一角色直接理解；尚无视觉理解结论")
                        .put("framePendingModel", true)
                        .put("frameUserRequested", userRequested)
                        .put("packageName", verifiedPackage)
                        .put("capturedAt", capturedAt.toString())
                        .put("visibleText", fresh.visibleText.take(4500))
                        .put("verification", "只取得真实单帧；原始图片不写入模型工具回执，独立截图记录可在查手机查看")
                        ).toString()
                }
                if (sessionId.isNotBlank())
                    return rejected(context, "专注截图缺少角色交接信息，已丢弃", "failed")
                val description = VisionModelService.describeScreenFrame(
                    context, bitmap, characterId = characterId).getOrElse {
                    return rejected(context, "识图失败：" + it.message.orEmpty().take(90), "failed")
                }
                val evidence = describedCapture(context, userRequested, characterId, sessionId,
                    verifiedPackage, capturedAt, description)
                // The owner's screen-history copy is independent of an explicit
                // character choice to add a second copy to their own album.
                // Do not claim this branch performed another capture.
                if (saveToAlbum && characterId.isNotBlank() &&
                    runCatching { JSONObject(evidence).optBoolean("success") }.getOrDefault(false)) {
                    val photo = runCatching {
                        com.jiacimu.lulu.RolePhotoAlbumStore.saveCapture(
                            context, characterId, bitmap, description)
                    }
                    return withScreenRecord(JSONObject(evidence).put("albumSaved", photo.isSuccess)
                        .put("albumPhotoId", photo.getOrNull()?.id.orEmpty())
                        .put("albumError", photo.exceptionOrNull()?.message.orEmpty().take(100)))
                        .toString()
                }
                return withScreenRecord(JSONObject(evidence)).toString()
            } finally { bitmap.recycle() }
        } finally {
            busy.set(false)
            LuluScreenRequestPopup.dismissProgress()
            if (sessionId.isBlank()) {
                viewingNotice(context, "屏幕查看已结束",
                    diagnostics(context).substringAfter(" · ").take(100), true)
            }
        }
    }

    /** Commit the description of the already captured frame, not a new observation
     * at model completion time. Permission may have changed during that request. */
    internal fun describedCapture(context: Context, userRequested: Boolean,
        characterId: String, sessionId: String, packageName: String,
        capturedAt: Instant, description: String, analyzedAt: Instant = Instant.now()): String {
        if (!onDemandAllowed(context, characterId) ||
            (!userRequested && !autonomousAllowed(context, characterId)) ||
            (sessionId.isNotBlank() && !LuluStudyWatch.canObserve(context, characterId, sessionId)))
            return rejected(context, "屏幕授权或学习监督已结束，丢弃本次识图结果")
        report(context, "识图完成")
        return JSONObject().put("success", true).put("status", "observed")
            .put("packageName", packageName).put("capturedAt", capturedAt.toString())
            .put("analyzedAt", analyzedAt.toString())
            .put("summary", "真实看到的屏幕内容：" + description.take(280))
            .put("visibleDescription", description.take(1300))
            .put("studyFocus", if (sessionId.isNotBlank())
                LuluStudyWatch.classifyVision(description) else "unknown")
            .put("verification", "真实截图＋视觉模型描述，不代表持续监看").toString()
    }

    /** Owner-authorized one-shot switch from a live other app to Lulu's real
     * Android task. No force-stop, app ban, screenshot or virtual-display action.
     * Success means Android's owner display NOW reports Lulu in the foreground,
     * not that the user went to sleep or stayed inside the app afterwards. */
    suspend fun directReturn(context: Context): String {
        val app = context.applicationContext
        val connected = LuluAccessibilityService.state.value.connected
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val interactive = power?.isInteractive == true
        val locked = keyguard?.isKeyguardLocked != false
        val before = withContext(Dispatchers.Main) {
            LuluAccessibilityService.ownerForegroundPackage().orEmpty()
        }
        val denial = LuluDirectReturnPolicy.blockReason(
            granted = directReturnAllowed(app),
            tracking = appTracking(app),
            connected = connected,
            interactive = interactive,
            locked = locked,
            foregroundPackage = before,
            luluPackage = app.packageName,
            protectedApp = isExcluded(app, before),
        )
        if (denial != null) return rejected(app, denial)
        // Consent or foreground focus can change while a model response is
        // pending. Verify again immediately before crossing the UI boundary.
        val accepted = withContext(Dispatchers.Main) {
            val current = LuluAccessibilityService.ownerForegroundPackage().orEmpty()
            if (!directReturnAllowed(app) || !appTracking(app) ||
                current != before || isExcluded(app, current)) false
            else LuluAccessibilityService.requestLuluForeground(app)
        }
        if (!accepted) return rejected(app,
            "切换前授权或前台窗口发生变化，或 Android 拒绝启动露露机；未确认切换", "unverified")
        var observed = ""
        repeat(3) {
            kotlinx.coroutines.delay(400)
            observed = withContext(Dispatchers.Main) {
                LuluAccessibilityService.ownerForegroundPackage().orEmpty()
            }
            if (observed == app.packageName) {
                report(app, "已核实主屏从 $before 切到露露机")
                return JSONObject().put("success", true).put("status", "observed")
                    .put("accepted", true).put("previousPackageName", before)
                    .put("observedPackageName", observed)
                    .put("summary", "已经实际将露露机切到主人手机前台；原应用进入后台，未被强行停止")
                    .put("verification", "已重新读取真实主屏(displayId=0)的前台应用")
                    .toString()
            }
        }
        report(app, "已申请直接切回，但系统未核实露露机在前台")
        return JSONObject().put("success", false).put("status", "unverified")
            .put("accepted", true).put("previousPackageName", before)
            .put("observedPackageName", observed)
            .put("summary", "已请求 Android 切到露露机，但当前主屏未核实成功；不能声称已强制返回")
            .toString()
    }

    /** A notification the phone owner may tap, never a background Activity hijack. */
    fun summon(context: Context, characterId: String = ""): String {
        if (!summonAllowed(context)) return rejected(context, "未授权邀请返回露露机")
        val canNotify = (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (!canNotify && !LuluScreenRequestPopup.available(context))
            return rejected(context, "未开启悬浮窗或通知，无法让主人收到返回露露机的请求")
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return rejected(context, "未找到露露机启动入口", "failed")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 41031, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "lulu_summon_v1"
        manager.createNotificationChannel(NotificationChannel(channel, "角色邀请返回",
            NotificationManager.IMPORTANCE_HIGH))
        val channelAvailable = canNotify &&
            manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
        val roleName = runCatching {
            MigratedDomainStores.characters.get(characterId).displayName
        }.getOrNull()?.takeIf(String::isNotBlank) ?: "角色"
        if (channelAvailable) {
            manager.notify(41031, Notification.Builder(context, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("$roleName 邀请你回来").setContentText("返回露露机")
                .setCategory(Notification.CATEGORY_REMINDER).setPriority(Notification.PRIORITY_HIGH)
                .setContentIntent(pending).setAutoCancel(true).build())
        }
        val popup = LuluScreenRequestPopup.showReturn(context, roleName,
            onReturn = {
                manager.cancel(41031)
                report(context, "主人点击了「返回露露机」，正在交由 Android 打开")
                runCatching { pending.send() }.onFailure {
                    report(context, "主人点击返回，但 Android 未成功启动：" +
                        it.message.orEmpty().take(75))
                }
            },
            onLater = {
                manager.cancel(41031)
                report(context, "主人选择了「稍后」，本次不打开露露机")
            },
            onFailure = {
                report(context, if (channelAvailable) "系统拒绝悬浮弹窗；已保留返回通知"
                    else "系统拒绝悬浮弹窗，返回邀请未能显示")
            },
        )
        if (!channelAvailable && !popup)
            return rejected(context, "悬浮窗未显示，且返回通知不可用", "failed")
        report(context, if (popup) "请求返回露露机 · 已尝试悬浮弹窗，等待主人操作"
            else "请求返回露露机 · 通知后备，等待主人点击")
        return JSONObject().put("success", true)
            .put("status", if (popup) "popup_requested" else "notification_posted")
            .put("summary", if (popup) "已尝试弹出「请求返回露露机」，主人可返回或稍后；尚未确认返回"
                else "已发送「请求返回露露机」通知；主人是否点击尚未确认").toString()
    }

    /**
     * A scheduled request to return has an explicit owner-chosen action.
     * The overlay is a first-class UI, the notification only a fallback when
     * Android blocks overlays. Merely showing it is NOT confirmation the
     * owner returned or completed the task.
     */
    fun scheduledReminder(context: Context, characterId: String, title: String,
        requestId: String, conversationId: String = ""): String {
        if (characterId.isBlank() || requestId.isBlank()) return rejected(
            context, "定时提醒缺少角色或事件ID", "failed")
        val app = context.applicationContext
        val canNotify = (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        if (!canNotify && !LuluScreenRequestPopup.available(app))
            return rejected(app, "定时提醒需要通知或悬浮窗权限；未显示", "failed")
        val launch = Intent(app, com.jiacimu.lulu.MigrationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (conversationId.isNotBlank()) launch.putExtra("open_conversation_id", conversationId)
        val noticeId = "scheduled:$requestId".hashCode()
        val pending = PendingIntent.getActivity(app, noticeId, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val roleName = runCatching { MigratedDomainStores.characters.get(characterId).displayName }
            .getOrNull()?.takeIf(String::isNotBlank) ?: "角色"
        val shortTitle = title.trim().take(34).ifBlank { "约好的时间到了" }
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = "lulu_scheduled_return_v1"
        manager.createNotificationChannel(NotificationChannel(channel,
            "角色日程邀请", NotificationManager.IMPORTANCE_HIGH))
        val notificationReady = canNotify &&
            manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
        if (notificationReady) manager.notify(noticeId, Notification.Builder(app, channel)
            .setSmallIcon(com.jiacimu.lulu.R.drawable.lulu_exact_icon)
            .setContentTitle("$roleName 来喊你啦")
            .setContentText(shortTitle)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setPriority(Notification.PRIORITY_HIGH)
            .setContentIntent(pending).setAutoCancel(true).build())
        val popup = LuluScreenRequestPopup.showScheduledReminder(app, roleName, shortTitle,
            requestId,
            onReturn = { manager.cancel(noticeId); runCatching { pending.send() } },
            onLater = { manager.cancel(noticeId) },
            onFailure = { report(app, "系统未能显示定时提醒悬浮窗" +
                if (notificationReady) "；已保留通知" else "；通知不可用") },
        )
        if (!popup && !notificationReady)
            return rejected(app, "悬浮窗被禁止，通知不可用", "failed")
        report(app, if (popup) "已尝试显示定时提醒悬浮弹窗，等待主人选择"
            else "定时提醒改用通知后备")
        return JSONObject().put("success", true)
            .put("status", if (popup) "popup_requested" else "notification_posted")
            .put("summary", "定时邀请已请求显示；未确认主人已返回或完成事项").toString()
    }

    /** Local UsageEvents estimate; no database and no screenshot transmission. */
    fun recentAppActivity(context: Context, nowMillis: Long = System.currentTimeMillis()): String {
        if (!appTracking(context)) return "用户已关闭应用使用感知"
        val service = context.getSystemService(UsageStatsManager::class.java)
            ?: return "系统无法读取使用记录"
        val start = nowMillis - 2L * 60L * 60_000L
        val events = service.queryEvents(start, nowMillis)
        val event = UsageEvents.Event()
        val totals = mutableMapOf<String, Long>()
        var active = ""
        var began = start
        fun addUntil(until: Long) {
            if (active.isNotBlank() && !isExcluded(context, active))
                totals[active] = (totals[active] ?: 0L) + (until - began).coerceAtLeast(0L)
        }
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName.orEmpty()
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                addUntil(event.timeStamp)
                active = pkg
                began = event.timeStamp
            } else if (event.eventType == UsageEvents.Event.ACTIVITY_PAUSED && active == pkg) {
                addUntil(event.timeStamp)
                active = ""
            }
        }
        addUntil(nowMillis)
        val top = totals.entries.filter { it.value >= 60_000L }.sortedByDescending { it.value }.take(4)
        if (top.isEmpty()) return "最近两小时没有可统计的应用活动（可能未授权）"
        return top.joinToString("；") { entry ->
            val label = runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(entry.key, 0)).toString()
            }.getOrDefault(entry.key)
            label.take(30) + "约" + entry.value / 60_000L + "分钟"
        } + "（系统事件估算，不等于持续注视）"
    }
}

/** Notification actions are app-private and checked against one durable, expiring request. */
class LuluScreenRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in setOf("lulu.screen.ALLOW", "lulu.screen.DENY")) return
        LuluScreenAwareness.handleCaptureResponse(context,
            intent.getStringExtra("requestId").orEmpty(),
            intent.getStringExtra("characterId").orEmpty(),
            action == "lulu.screen.ALLOW")
    }
}

/** Screenshot and model interpretation may take longer than a broadcast receiver lifetime. */
class LuluApprovedScreenWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val role = inputData.getString("characterId").orEmpty()
        val requestId = inputData.getString("requestId").orEmpty()
        if (role.isBlank() || requestId.isBlank()) return Result.failure()
        initializeBackgroundRuntime(applicationContext)
        val permitted = inputData.getBoolean("approved", false)
        val response = if (!permitted) {
            JSONObject().put("success", false).put("status", "denied")
                .put("summary", "主人没有同意本次屏幕查看，没有截图")
        } else {
            val raw = LuluScreenAwareness.capture(applicationContext,
                userRequested = false, characterId = role, requestId = requestId, approved = true)
            runCatching { JSONObject(raw) }.getOrNull()
                ?: JSONObject().put("success", false).put("error", "未返回有效截图结果")
        }
        val success = response.optBoolean("success")
        // This independent evidence is created AFTER the model actually sees the image.
        // The earlier permission request's pending receipt never claims observation.
        SharedExperienceTimeline.record("screen-observation-$role-$requestId",
            role, if (success) "屏幕观察" else "屏幕观察失败", "手机",
            response.toString(), source = "screen-consent",
            taskId = requestId,
            evidenceKind = if (success) EventEvidenceKind.Observation
                else EventEvidenceKind.ToolResult)
        runCatching { com.jiacimu.lulu.data.ToolRouter.projectDeferredScreenLearning(role, requestId,
            "screen-observation-$role-$requestId") }
            .onFailure { android.util.Log.w("CharacterLearning", "Screen learning projection failed", it) }
        if (success) {
            // A planned screen request was only 'pending' when initially posted.
            // Fulfil that plan only after an approved screenshot was really understood.
            val original = runCatching {
                JSONObject(applicationContext.getSharedPreferences("lulu_tool_executions",
                    Context.MODE_PRIVATE).getString("$role:$requestId", "{}"))
            }.getOrNull()
            val planId = original?.optString("planId").orEmpty()
            if (original != null && planId.isNotBlank()) runCatching {
                com.jiacimu.lulu.data.RoleDayScheduleStore.completeFromReceipt(
                    applicationContext, role, planId, "capture_screen",
                    "screen-observation-$role-$requestId",
                    response.optString("summary"), Instant.now(), args = null, execution = original)
            }.onFailure { android.util.Log.w("LuluScreen", "Scheduled screen receipt not settled", it) }
            runCatching {
                ProactivePerceptionRuntime.runDueCycle(applicationContext,
                    trigger = "主人同意的屏幕识图已取得真实观察", targetCharacterId = role, force = true)
            }
        }
        return Result.success()
    }
}
