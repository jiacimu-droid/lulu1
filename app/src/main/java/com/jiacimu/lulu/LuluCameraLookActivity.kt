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
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object LuluCameraLook {
    private const val CHANNEL = "lulu_camera_look"
    private const val NOTICE = 42071
    private const val REQUEST_LIFETIME = 120_000L
    internal const val SOURCE = "camera-look"
    internal const val EXTRA_ID = "lulu_camera_request"
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class Request(val id: String, val role: String, val name: String, val front: Boolean, val at: Long,
        val mode: String = "look", val caption: String = "") {
        val lens get() = if (front) "前置" else "后置"
        val sendToChat get() = mode == "send" || mode == "both"
        val observe get() = mode in setOf("look", "send", "both")
    }

    internal fun validMode(mode: String) = mode in setOf("look", "send", "both")

    private var waiting: Request? = null

    fun granted(context: Context, role: String): Boolean =
        role.isNotBlank() && !role.startsWith("resident:") &&
            context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
                .getBoolean("$role:camera_look", false)

    fun systemGranted(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun revoke(context: Context, role: String) {
        if (waiting?.role != role) return
        waiting = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
    }

    private fun notificationsAvailable(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun available(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
            (AutomaticVoiceForeground.ownerActivityVisible() || notificationsAvailable(context))

    internal fun blockReason(context: Context, role: String): String? = when {
        role.isBlank() || role.startsWith("resident:") -> "当前角色不能使用设备摄像头"
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> "当前设备没有可用的摄像头"
        !granted(context, role) -> "当前角色未获独立摄像头授权，请在角色操作授权中开启"
        !systemGranted(context) -> "Android 相机权限尚未开启，请在系统应用权限中授权"
        com.jiacimu.lulu.data.CompanionPresenceStore.isInCall(role) -> "当前正在通话，角色的单次拍摄需等通话结束"
        !available(context) -> "露露机在后台，且相机邀请通知不可用；请打开露露机"
        else -> null
    }

    @Synchronized
    fun request(context: Context, role: String, lens: String, mode: String = "look", caption: String = ""): String {
        fun failure(reason: String) = JSONObject().put("success", false).put("status", "waiting_user")
            .put("error", reason).toString()

        if (lens !in setOf("front", "back")) return failure("请选择 front 或 back")
        if (!validMode(mode)) return failure("请选择 mode=look（只看）、send 或 both（感知并发图）")
        blockReason(context, role)?.let { return failure(it) }
        if (!VisionModelService.canDescribeCamera(context, role))
            return failure("当前角色需要可接收图片的聊天模型")
        val now = System.currentTimeMillis()
        if (waiting?.let { now - it.at in 0..REQUEST_LIFETIME } == true)
            return failure("已有相机邀请等待主人打开")
        val name = MigratedDomainStores.characters.get(role).displayName.ifBlank { "角色" }
        val entry = Request(UUID.randomUUID().toString(), role, name, lens == "front", now, mode, caption.take(300))
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "角色相机邀请", NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannel(channel)
        val canNotify = notificationsAvailable(context) &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        val foreground = AutomaticVoiceForeground.ownerActivityVisible() &&
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true
        if (!foreground && !canNotify) return failure("露露机不在前台，且相机邀请通知不可用；请打开露露机")
        val intent = Intent(context, LuluCameraLookActivity::class.java).putExtra(EXTRA_ID, entry.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(context, entry.id.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE)
        waiting = entry
        if (canNotify) manager.notify(NOTICE, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("${entry.name}想看一眼${entry.lens}摄像头")
            .setContentText(if (entry.sendToChat) "点这里打开取景并拍照发送到私聊" else "点这里打开取景，让角色看一眼")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true).setTimeoutAfter(REQUEST_LIFETIME).setContentIntent(open).build())
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (pending(entry.id) != null && granted(app, role) && systemGranted(app) &&
                AutomaticVoiceForeground.ownerActivityVisible() &&
                app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true) {
                runCatching { app.startActivity(intent) }
                    .onFailure { if (!canNotify) clear(entry.id) }
            }
        }
        return JSONObject().put("success", true).put("status", "pending")
            .put("mode", mode).put("sentToChat", false)
            .put("summary", if (foreground) "已请求${entry.lens}拍摄，正在尝试打开取景；尚未取得或发送照片"
                else "露露机在后台，请主人点击相机邀请通知打开取景；尚未取得或发送照片")
            .toString()
    }

    @Synchronized
    fun pending(id: String): Request? = waiting?.takeIf {
        it.id == id && System.currentTimeMillis() - it.at in 0..REQUEST_LIFETIME
    }

    @Synchronized
    fun clear(id: String) {
        if (waiting?.id == id) waiting = null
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
        if (!claim(context, request)) return false
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        val app = context.applicationContext
        val eventId = "$SOURCE-${request.id}"
        initializeBackgroundRuntime(app)
        check(canDeliver(app, request)) { "相机授权已撤回或手机已锁屏" }
        val jpeg = if (request.observe && canDeliver(app, request))
            runCatching { VisionModelService.screenFrameDataUrl(bitmap) }.getOrNull() else null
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
                deliveryMessage = "真实照片已发送到主人私聊，消息ID="+result.evidenceId
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (failure: Exception) {
                deliveryMessage = "照片已拍摄但未发送成功："+failure.message.orEmpty().take(120)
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
        if (request.sendToChat && !sent) error(deliveryMessage)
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

    private fun autoCaptureWhenReady() {
        if (autoAttempted || capture == null || lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!LuluCameraLook.granted(this, request.role) || !LuluCameraLook.systemGranted(this)) { finish(); return }
        autoAttempted = true
        status.text = if (request.sendToChat) "${request.name}正在拍摄${request.lens}照片并发送" else "${request.name}正在查看${request.lens}摄像头（单帧）"
        takePhoto()
    }

    override fun onResume() {
        super.onResume()
        if (::request.isInitialized) autoCaptureWhenReady()
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openPreview() else status.text = "相机权限未开启"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val entry = LuluCameraLook.pending(intent.getStringExtra(LuluCameraLook.EXTRA_ID).orEmpty())
        if (entry == null || !LuluCameraLook.granted(this, entry.role)) {
            finish()
            return
        }
        request = entry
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
        else permission.launch(Manifest.permission.CAMERA)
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
            }.onFailure { status.text = it.message ?: "无法打开${request.lens}摄像头" }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val photo = capture ?: return
        if (lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!LuluCameraLook.granted(this, request.role) || !LuluCameraLook.systemGranted(this) ||
            LuluCameraLook.pending(request.id) == null) {
            status.text = "这次相机邀请已过期"
            return
        }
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
        if (isDestroyed) return
        status.text = message
        shutter.isEnabled = ::request.isInitialized && LuluCameraLook.pending(request.id) != null
    }

    override fun onDestroy() {
        preview?.let { provider?.unbind(it) }
        capture?.let { provider?.unbind(it) }
        if (isFinishing && ::request.isInitialized) LuluCameraLook.clear(request.id)
        super.onDestroy()
    }
}
