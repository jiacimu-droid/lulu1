package com.jiacimu.lulu

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.jiacimu.lulu.ai.VisionModelService
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.CompanionActionRuntime
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ProactivePerceptionRuntime
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.initializeBackgroundRuntime
import com.jiacimu.lulu.system.LuluScreenFrameHandoff
import com.jiacimu.lulu.system.LuluScreenRequestPopup
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pure, testable rules for one camera invitation: its bounded lifetime and the
 * delivery path this device can really offer right now.
 *
 * Android does not let a background app open the camera page on its own. The
 * honest alternatives are a direct open from a visible owner Activity, or a
 * tappable overlay/notification that carries the owner's own touch. Neither is
 * a permission bypass: the capture still needs both grants.
 */
internal object LuluCameraInvitePolicy {
    const val LIFETIME_MILLIS = 120_000L
    const val LIFETIME_SECONDS = 120L

    enum class Delivery { DIRECT_OPEN, OWNER_INVITE, NONE }

    /** A request is alive only inside its own window; a clock jump never revives it. */
    fun isWaiting(requestedAt: Long, now: Long): Boolean = now - requestedAt in 0..LIFETIME_MILLIS

    fun isExpired(requestedAt: Long, now: Long): Boolean = !isWaiting(requestedAt, now)

    fun delivery(foreground: Boolean, overlay: Boolean, canNotify: Boolean): Delivery = when {
        foreground -> Delivery.DIRECT_OPEN
        overlay || canNotify -> Delivery.OWNER_INVITE
        else -> Delivery.NONE
    }

    fun expiredSummary(): String =
        "相机邀请在${LIFETIME_SECONDS}秒内没有被打开，本次没有拍到照片，也没有发送任何照片。"
}

internal object LuluCameraLook {
    private const val CHANNEL = "lulu_camera_look_v2"
    private const val LEGACY_CHANNEL = "lulu_camera_look"
    private const val NOTICE = 42071
    internal const val SOURCE = "camera-look"
    internal const val EXTRA_ID = "lulu_camera_request"
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    data class Request(val id: String, val role: String, val name: String, val front: Boolean, val at: Long,
        val mode: String = "look", val caption: String = "") {
        val lens get() = if (front) "前置" else "后置"
        val sendToChat get() = mode == "send" || mode == "both"
        val observe get() = mode in setOf("look", "send", "both")
    }

    internal fun validMode(mode: String) = mode in setOf("look", "send", "both")

    private var waiting: Request? = null
    private val opened = mutableSetOf<String>()

    fun granted(context: Context, role: String): Boolean =
        role.isNotBlank() && !role.startsWith("resident:") &&
            context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
                .getBoolean("$role:camera_look", false)

    fun systemGranted(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun revoke(context: Context, role: String) {
        val current = waiting?.takeIf { it.role == role } ?: return
        waiting = null
        opened.remove(current.id)
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LuluScreenRequestPopup.dismissCamera(current.id)
    }

    /** The visible Activity reports that the camera page really came up. */
    @Synchronized
    fun markOpened(id: String) {
        if (opened.size > 16) opened.clear()
        opened.add(id)
    }

    @Synchronized
    fun isOpened(id: String): Boolean = id in opened

    private fun notificationsAvailable(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private fun prepareChannel(manager: NotificationManager): Boolean {
        // The old channel was created as IMPORTANCE_DEFAULT, so the invitation only
        // sat silently in the shade instead of popping up. Channel importance cannot
        // be upgraded in place, so this is a new id and the stale one is removed.
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL) }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "角色相机邀请",
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = "角色申请看一眼摄像头；点开才会取景，拍完立刻关闭"
            enableVibration(true)
            setShowBadge(true)
        })
        return manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun available(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
            (AutomaticVoiceForeground.ownerActivityVisible() || notificationsAvailable(context) ||
                LuluScreenRequestPopup.available(context))

    internal fun blockReason(context: Context, role: String): String? = when {
        role.isBlank() || role.startsWith("resident:") -> "当前角色不能使用设备摄像头"
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> "当前设备没有可用的摄像头"
        !granted(context, role) -> "当前角色未获独立摄像头授权，请在角色操作授权中开启"
        !systemGranted(context) -> "Android 相机权限尚未开启，请在系统应用权限中授权"
        !VisionModelService.canDescribeCamera(context, role) -> "当前角色的聊天模型不能接收图片，无法交给角色感知"
        com.jiacimu.lulu.data.CompanionPresenceStore.isInCall(role) -> "当前正在通话，角色的单次拍摄需等通话结束"
        !available(context) -> "露露机在后台，且相机邀请的通知与悬浮窗都不可用；请打开露露机或授予悬浮窗"
        else -> null
    }

    @Synchronized
    fun request(context: Context, role: String, lens: String, mode: String = "look", caption: String = ""): String {
        fun failure(reason: String) = JSONObject().put("success", false).put("status", "waiting_user")
            .put("error", reason).toString()

        if (lens !in setOf("front", "back")) return failure("请选择 front 或 back")
        if (!validMode(mode)) return failure("请选择 mode=look（只看）、send 或 both（感知并发图）")
        blockReason(context, role)?.let { return failure(it) }
        val now = System.currentTimeMillis()
        if (waiting?.let { LuluCameraInvitePolicy.isWaiting(it.at, now) } == true)
            return failure("已有相机邀请等待主人打开")
        val name = MigratedDomainStores.characters.get(role).displayName.ifBlank { "角色" }
        val entry = Request(UUID.randomUUID().toString(), role, name, lens == "front", now, mode, caption.take(300))
        val manager = context.getSystemService(NotificationManager::class.java)
        val canNotify = prepareChannel(manager) && notificationsAvailable(context)
        val locked = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
        val foreground = AutomaticVoiceForeground.ownerActivityVisible() && !locked
        val overlay = LuluScreenRequestPopup.available(context)
        val delivery = LuluCameraInvitePolicy.delivery(foreground, overlay, canNotify)
        if (delivery == LuluCameraInvitePolicy.Delivery.NONE)
            return failure("露露机在后台，且相机邀请的通知与悬浮窗都不可用；请打开露露机")
        val intent = Intent(context, LuluCameraLookActivity::class.java).putExtra(EXTRA_ID, entry.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(context, entry.id.hashCode(),
            intent, PendingIntent.FLAG_IMMUTABLE)
        waiting = entry
        manager.cancel(NOTICE)
        val app = context.applicationContext
        // Expiry is a real outcome, not silence: the role must learn nothing was captured.
        main.postDelayed({ expire(app, entry.id) }, LuluCameraInvitePolicy.LIFETIME_MILLIS)
        if (delivery == LuluCameraInvitePolicy.Delivery.DIRECT_OPEN) {
            main.post {
                val activity = AutomaticVoiceForeground.resumedActivity()
                runCatching {
                    if (activity != null) activity.startActivity(intent) else app.startActivity(intent)
                }
                main.postDelayed({
                    if (pending(entry.id) != null && !isOpened(entry.id)) {
                        offer(app, entry, open, canNotify && notificationsAvailable(app),
                            LuluScreenRequestPopup.available(app))
                    }
                }, 500L)
            }
            return JSONObject().put("success", true).put("status", "pending")
                .put("mode", mode).put("sentToChat", false)
                .put("summary", "已请求打开${entry.lens}取景，尚未取得或发送照片；若取景没有自动打开，会补发可点击邀请")
                .toString()
        }
        main.post { offer(app, entry, open, canNotify, overlay) }
        return JSONObject().put("success", true).put("status", "pending")
            .put("mode", mode).put("sentToChat", false)
            .put("summary", "露露机在后台，已发出${LuluCameraInvitePolicy.LIFETIME_SECONDS}秒内有效的相机邀请，需主人点开取景；尚未取得或发送照片")
            .toString()
    }

    /** Overlay first (its tap is the owner's own gesture), heads-up notification as fallback. */
    private fun offer(context: Context, entry: Request, open: PendingIntent,
                      canNotify: Boolean, overlay: Boolean) {
        if (pending(entry.id) == null) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (overlay) {
            LuluScreenRequestPopup.showCamera(context, entry.name, entry.id, entry.lens, entry.sendToChat,
                stillPending = { pending(entry.id) != null },
                onOpen = {
                    manager.cancel(NOTICE)
                    runCatching { open.send() }.onFailure {
                        cancelInvite(context, entry.id, "邀请已失效，未能打开取景")
                    }
                },
                onLater = { cancelInvite(context, entry.id, "主人这次没有打开取景") },
                onFailure = {
                    if (!canNotify) cancelInvite(context, entry.id, "系统拒绝了邀请悬浮窗，通知也不可用")
                },
            )
        }
        if (canNotify) manager.notify(NOTICE, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("${entry.name}想看一眼${entry.lens}摄像头")
            .setContentText(if (entry.sendToChat) "点这里打开取景并拍照发送到私聊" else "点这里打开取景，让角色看一眼")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setPriority(Notification.PRIORITY_HIGH)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setTimeoutAfter(LuluCameraInvitePolicy.LIFETIME_MILLIS)
            .setContentIntent(open).build())
    }

    private fun expire(context: Context, id: String) {
        val request = takeIfExpired(id, System.currentTimeMillis()) ?: return
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LuluScreenRequestPopup.dismissCamera(id)
        recordMiss(context, request, "$SOURCE-${request.id}-expired",
            LuluCameraInvitePolicy.expiredSummary())
    }

    /** The owner opened the camera page and left without a frame; that is also a real outcome. */
    fun abandon(context: Context, id: String, reason: String) {
        val request = take(id) ?: return
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LuluScreenRequestPopup.dismissCamera(id)
        recordMiss(context, request, "$SOURCE-${request.id}-abandoned",
            reason + "；也没有发送任何照片。")
    }

    private fun cancelInvite(context: Context, id: String, reason: String) {
        val request = take(id) ?: return
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LuluScreenRequestPopup.dismissCamera(id)
        recordMiss(context, request, "$SOURCE-${request.id}-declined",
            reason + "；也没有发送任何照片。")
    }

    private fun recordMiss(context: Context, request: Request, eventId: String, facts: String) {
        val app = context.applicationContext
        // Persist and wake on the IO scope: expiry callbacks arrive on the main thread
        // and a database write must never block the owner's UI.
        work.launch {
            runCatching {
                initializeBackgroundRuntime(app)
                SharedExperienceTimeline.record(eventId, request.role, "相机邀请结果", "手机", facts,
                    source = SOURCE, evidenceKind = EventEvidenceKind.ToolResult, triggerExtraction = false)
                ProactivePerceptionRuntime.runDueCycle(app,
                    facts + " 这条回执是真实结果：请据此决定是否重试或如实说明，不要声称已经看到照片。",
                    targetCharacterId = request.role, force = true,
                    requiredInteractionEvidenceId = eventId)
            }
        }
    }

    @Synchronized
    private fun take(id: String): Request? {
        val current = waiting ?: return null
        if (current.id != id) return null
        waiting = null
        opened.remove(id)
        return current
    }

    @Synchronized
    private fun takeIfExpired(id: String, now: Long): Request? {
        val current = waiting ?: return null
        if (current.id != id || !LuluCameraInvitePolicy.isExpired(current.at, now)) return null
        waiting = null
        opened.remove(id)
        return current
    }

    @Synchronized
    fun pending(id: String): Request? = waiting?.takeIf {
        it.id == id && LuluCameraInvitePolicy.isWaiting(it.at, System.currentTimeMillis())
    }

    @Synchronized
    fun clear(id: String) {
        if (waiting?.id == id) {
            waiting = null
            opened.remove(id)
        }
    }

    @Synchronized
    private fun claim(context: Context, request: Request): Boolean {
        if (!canDeliver(context, request) || pending(request.id) != request) return false
        clear(request.id)
        return true
    }

    private fun canDeliver(context: Context, request: Request): Boolean =
        granted(context, request.role) && systemGranted(context) &&
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true

    /** One real frame feeds the role’s perception once. Sending it to chat is optional;
     * the image is delivered without a pre-capture caption. A claimed capture cannot be delivered twice. */
    suspend fun deliver(context: Context, request: Request, bitmap: Bitmap): Boolean {
        if (!claim(context, request)) {
            recordMiss(context, request, "$SOURCE-${request.id}-unavailable",
                "相机邀请已失效：授权被撤回、手机已锁定或邀请已过期；这张照片没有交付，也没有发送。")
            return false
        }
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LuluScreenRequestPopup.dismissCamera(request.id)
        val app = context.applicationContext
        val eventId = "$SOURCE-${request.id}"
        val jpeg = try {
            check(canDeliver(app, request)) { "相机授权已撤回或手机已锁屏" }
            initializeBackgroundRuntime(app)
            if (request.observe) runCatching { VisionModelService.screenFrameDataUrl(bitmap) }.getOrNull()
            else null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            recordMiss(context, request, "$eventId-unavailable",
                "相机授权已撤回或手机已锁定；这张照片没有交付，也没有发送。")
            throw failure
        }
        var sent = false
        var deliveryMessage = ""
        if (request.sendToChat) {
            try {
                val result = CompanionActionRuntime.sendCapturedScreenshot(
                    app, request.role, bitmap, "", "",
                    sourceDisplay = if (request.front) "camera-front" else "camera-back",
                    beforeDelivery = { check(canDeliver(app, request)) { "相机授权已撤回或手机已锁屏" } })
                check(result.success && result.deliveredMessageIds.isNotEmpty()) { "照片消息未保存" }
                sent = true
                deliveryMessage = "真实照片已发送到主人私聊，消息ID=" + result.evidenceId
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                deliveryMessage = "照片已拍摄但未发送成功：" + failure.message.orEmpty().take(120)
            }
        }
        val facts = listOf("从${request.lens}摄像头取得一张新照片。", deliveryMessage,
            if (jpeg != null) "画面只有本轮实际附图可见。" else "本次没有向模型提供画面，不得声称看见。")
            .filter(String::isNotBlank).joinToString(" ")
        if (canDeliver(app, request)) {
            if (jpeg != null) LuluScreenFrameHandoff.put(request.role, eventId, jpeg)
            SharedExperienceTimeline.record(eventId, request.role, "相机单张照片", "手机", facts,
                source = SOURCE, evidenceKind = EventEvidenceKind.Observation, triggerExtraction = false)
            if (jpeg != null) work.launch {
                if (canDeliver(app, request)) ProactivePerceptionRuntime.runDueCycle(app,
                    "已取得你请求的授权相机单帧，请直接感知附图", targetCharacterId = request.role,
                    force = true, requiredInteractionEvidenceId = eventId)
            }
        }
        if (deliveryMessage.isNotBlank() && !sent) {
            recordMiss(context, request, "$eventId-send-failed", deliveryMessage)
            error(deliveryMessage)
        }
        return sent || jpeg != null
    }

}

/** A visible, separately authorized one-shot CameraX capture. No background camera bypass. */
class LuluCameraLookActivity : ComponentActivity() {
    private lateinit var request: LuluCameraLook.Request
    private lateinit var previewView: PreviewView
    private lateinit var status: TextView
    private lateinit var shutter: Button
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var capture: ImageCapture? = null
    private var autoAttempted = false
    private var autoScheduled = false
    private var captureInFlight = false

    private fun autoCaptureWhenReady() {
        if (autoAttempted || autoScheduled || captureInFlight || capture == null || lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!LuluCameraLook.granted(this, request.role) || !LuluCameraLook.systemGranted(this)) {
            onCaptureFailure("相机授权已撤回，本次没有拍摄")
            return
        }
        autoScheduled = true
        status.text = if (request.sendToChat) "${request.name}正在拍摄${request.lens}照片并发送" else "${request.name}正在查看${request.lens}摄像头（单帧）"
        // Binding a preview is not the same as having a rendered frame: capturing
        // at once can deliver an all-black photo the role cannot understand at all.
        previewView.postDelayed({
            autoScheduled = false
            if (isFinishing || isDestroyed) return@postDelayed
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return@postDelayed
            if (LuluCameraLook.pending(request.id) == null) return@postDelayed
            takePhoto()
        }, 700L)
    }

    override fun onResume() {
        super.onResume()
        if (::request.isInitialized) autoCaptureWhenReady()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val entry = LuluCameraLook.pending(intent.getStringExtra(LuluCameraLook.EXTRA_ID).orEmpty())
        if (entry == null || !LuluCameraLook.granted(this, entry.role)) {
            finish()
            return
        }
        request = entry
        // Only a page that really came up counts as opened; a silently blocked
        // background launch never reaches here, so the invitation is re-offered.
        LuluCameraLook.markOpened(entry.id)
        getSystemService(NotificationManager::class.java).cancel(42071)
        status = TextView(this).apply {
            text = "${entry.name} · ${entry.lens}摄像头"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
        }
        previewView = PreviewView(this)
        shutter = Button(this).apply {
            text = if (entry.sendToChat) "拍摄并发送照片" else "拍一张给${entry.name}"
            isEnabled = false
            setOnClickListener { takePhoto() }
        }
        val close = Button(this).apply {
            text = "关闭"
            setOnClickListener { finish() }
        }
        val padding = (16 * resources.displayMetrics.density).toInt()
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
            status.setPadding(padding, padding, padding, padding)
            addView(status)
            addView(previewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(LinearLayout(this@LuluCameraLookActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(padding, padding / 2, padding, padding)
                addView(shutter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            })
        })
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            openPreview()
        else onCaptureFailure("Android 相机权限已撤回，请在授权设置中重新开启")
    }

    private fun openPreview() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed || LuluCameraLook.pending(request.id) == null ||
                !LuluCameraLook.granted(this, request.role) || !LuluCameraLook.systemGranted(this)) return@addListener
            runCatching {
                val camera = future.get()
                val lens = if (request.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                check(camera.hasCamera(lens)) { "这台手机没有可用的${request.lens}摄像头" }
                val view = Preview.Builder().build()
                view.setSurfaceProvider(previewView.surfaceProvider)
                val photo = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                camera.bindToLifecycle(this, lens, view, photo)
                provider = camera
                preview = view
                capture = photo
                shutter.isEnabled = true
                autoCaptureWhenReady()
            }.onFailure { onCaptureFailure(it.message ?: "无法打开${request.lens}摄像头") }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val photo = capture ?: return
        if (captureInFlight || autoAttempted || lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!LuluCameraLook.granted(this, request.role) || !LuluCameraLook.systemGranted(this) ||
            LuluCameraLook.pending(request.id) == null ||
            getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) {
            onCaptureFailure("本次相机请求已失效、授权已撤回或设备已锁定")
            return
        }
        autoAttempted = true
        captureInFlight = true
        shutter.isEnabled = false
        photo.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bitmap = runCatching {
                    val rotation = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                    val raw = image.toBitmap()
                    try {
                        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotation, true).also {
                            if (it !== raw) raw.recycle()
                        }
                    } catch (failure: Exception) {
                        raw.recycle()
                        throw failure
                    }
                }.also { image.close() }.getOrElse {
                    onCaptureFailure("处理照片失败")
                    return
                }
                lifecycleScope.launch {
                    try {
                        if (lifecycle.currentState != Lifecycle.State.RESUMED) {
                            onCaptureFailure("相机页面已离开，本次未交付")
                        } else if (withContext(Dispatchers.IO) {
                            LuluCameraLook.deliver(this@LuluCameraLookActivity, request, bitmap)
                        }) finish() else onCaptureFailure("邀请已过期或照片交付失败")
                    } catch (failure: kotlinx.coroutines.CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        onCaptureFailure(failure.message?.take(120) ?: "照片交付失败")
                    } finally {
                        bitmap.recycle()
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) = onCaptureFailure("这次没有拍到照片")
        })
    }

    private fun onCaptureFailure(message: String) {
        if (isDestroyed || isFinishing) return
        captureInFlight = false
        status.text = message
        shutter.isEnabled = false
        if (::request.isInitialized) LuluCameraLook.abandon(this, request.id, message)
        finish()
    }

    override fun onDestroy() {
        preview?.let { provider?.unbind(it) }
        capture?.let { provider?.unbind(it) }
        if (isFinishing && ::request.isInitialized) {
            // Closing the page without a frame is a real outcome, not a silent hang.
            LuluCameraLook.abandon(this, request.id, "取景页面已关闭，本次没有拍下照片")
        }
        super.onDestroy()
    }
}
