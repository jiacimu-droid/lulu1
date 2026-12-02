package com.wangzan101.mika.cap.phone.shell

import android.annotation.SuppressLint
import android.content.Context
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Point
import android.util.DisplayMetrics
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Looper
import android.view.Display
import android.view.Surface
import com.jiacimu.lulu.system.LuluMikaFrameMath
import com.jiacimu.lulu.system.LuluShoppingLinkShare
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Minimal shell-owned display adapter based on Mika AgentDisplay/ShellService.
 * Owner-paired ADB exec transport exclusively; no agent, model or memory.
 * SOURCE: https://github.com/wangzan101/Mika (Apache-2.0), modified for Lulu.
 */
object LuluShellDisplayMain {
    private const val MARK = "LULU_DISPLAY:"
    internal const val WECHAT_SHARE_TEST_TEXT = "露露分享测试"
    private const val TRUSTED = 1 shl 10
    private const val OWN_GROUP = 1 shl 11
    private const val ALWAYS_UNLOCKED = 1 shl 12
    private const val OWN_FOCUS = 1 shl 14
    private const val NO_FOCUS_STEAL = 1 shl 16
    private const val DISPLAY_IME_POLICY_LOCAL = 0
    private const val TOUCH = 1 shl 6
    private const val OWN_CONTENT = 1 shl 3
    private const val PUBLIC = 1
    private const val ROTATE = 1 shl 7
    private const val DESTROY = 1 shl 8
    private const val NO_TOUCH_FEEDBACK = 1 shl 13

    private var virtual: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val frameBuffer = LuluDisplayFrameBuffer<android.media.Image>()
    private var targetPackage = ""
    private data class PendingMerchantCopy(
        val packageName: String, val previousTimestamp: Long, val startedAt: Long, val merchantOnly: Boolean,
    )
    private var pendingMerchantCopy: PendingMerchantCopy? = null
    // A separate display must read back LOCAL before WeChat can request a keyboard there.
    private var localImeConfigured = false
    private var wechatImeDisplay = false
    // Never feed a pre-action ImageReader buffer back to the character as
    // proof that a just-sent gesture changed the background display.
    private var pendingActionFrameBarrierNanos = 0L
    private var pendingActionNeedsFrame = false
    private var lastDeliveredFrameNanos = 0L
    private const val FRAME_WAIT_MS = 1_600L
    private const val FRAME_POLL_MS = 80L
    internal data class ScreenGeometry(val width: Int, val height: Int, val densityDpi: Int)

    /** Use the actual phone viewport for Android layout. Some OEMs apply
     * the physical display DPI to secondary displays even if requested DPI
     * is different; scaling display pixels there would enlarge every app. */
    internal fun chooseGeometry(realWidth: Int, realHeight: Int, realDpi: Int): ScreenGeometry {
        if (realWidth <= 0 || realHeight <= 0 || realDpi <= 0)
            return ScreenGeometry(720, 1280, 320)
        return ScreenGeometry(minOf(realWidth, realHeight), maxOf(realWidth, realHeight), realDpi)
    }

    internal fun captureSize(geometry: ScreenGeometry): Pair<Int, Int> {
        val width = geometry.width.coerceAtMost(720)
        return width to ((geometry.height.toLong() * width + geometry.width / 2) /
            geometry.width).toInt().coerceAtLeast(1)
    }

    private var frameGeometry = ScreenGeometry(720, 1280, 320)
    private val WIDTH: Int get() = frameGeometry.width
    private val HEIGHT: Int get() = frameGeometry.height

    @JvmStatic
    fun main(args: Array<String>) {
        check(android.os.Process.myUid() == 2000) { "ADB shell uid required" }
        check(Build.VERSION.SDK_INT >= 34) { "Android 14+ required for isolated focus" }
        Looper.prepareMainLooper()
        val context = ShellContext.create()
        @SuppressLint("PrivateApi")
        val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val input = System.`in`.bufferedReader()
        try {
            while (true) {
                val raw = input.readLine() ?: break
                val request = try {
                    require(raw.length <= 4000)
                    JSONObject(raw)
                } catch (_: Exception) {
                    reply(JSONObject().put("success", false).put("error", "invalid command"))
                    continue
                }
                val response = runCatching { execute(manager, request) }.getOrElse {
                    JSONObject().put("success", false)
                        .put("error", (it.message ?: it.javaClass.simpleName).take(180))
                        .apply {
                            if (request.optString("action") in setOf("switch_wechat_ime", "prepare_wechat_ime"))
                                put("displayId", virtual?.display?.displayId ?: -1)
                        }
                }
                reply(response)
                if (request.optString("action") == "stop") break
            }
        } finally { release() }
    }

    private fun reply(value: JSONObject) {
        System.out.println(MARK + value.toString())
        System.out.flush()
    }

    internal fun flags(allowWechatIme: Boolean = false): Int =
        PUBLIC or OWN_CONTENT or TOUCH or ROTATE or DESTROY or NO_TOUCH_FEEDBACK or
            TRUSTED or OWN_GROUP or ALWAYS_UNLOCKED or OWN_FOCUS or
            (if (allowWechatIme) 0 else NO_FOCUS_STEAL)

    // The binder implementation is a private AIDL Proxy. Look up the methods
    // on the service interface so Java can dispatch them to that implementation.
    internal fun configureLocalImePolicy(windowManager: Any, serviceInterface: Class<*>, displayId: Int): Int {
        serviceInterface.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java)
            .invoke(windowManager, displayId, DISPLAY_IME_POLICY_LOCAL)
        return serviceInterface.getMethod("getDisplayImePolicy", Int::class.java)
            .invoke(windowManager, displayId) as Int
    }

    @SuppressLint("PrivateApi")
    private fun localImePolicy(displayId: Int): Result<Int> = runCatching {
        val serviceGetter = Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getWindowManagerService")
        val windowManager = checkNotNull(serviceGetter.invoke(null)) { "系统窗口服务不可用" }
        configureLocalImePolicy(windowManager, serviceGetter.returnType, displayId)
    }

    private fun execute(dm: DisplayManager, cmd: JSONObject): JSONObject {
        val action = cmd.optString("action")
        if (action == "stop") {
            release()
            return JSONObject().put("success", true).put("status", "stopped")
        }
        if (action in setOf("start", "switch_wechat_ime", "prepare_wechat_ime")) {
            val allowWechatIme = action != "start"
            val previousId = virtual?.display?.displayId
            if (allowWechatIme) {
                check(previousId != null && previousId > 0 &&
                    cmd.getInt("displayId") == previousId && !wechatImeDisplay)
                if (action == "switch_wechat_ime") check(targetPackage == "com.tencent.mm")
                else check(targetPackage != "com.tencent.mm")
            }
            if (virtual == null || allowWechatIme) {
                val main = dm.getDisplay(Display.DEFAULT_DISPLAY)
                val metrics = DisplayMetrics()
                val real = Point()
                val geometry = if (allowWechatIme) frameGeometry else runCatching {
                    checkNotNull(main) { "main display unavailable" }
                    main.getRealSize(real)
                    main.getRealMetrics(metrics)
                    val ownerDpi = cmd.optInt("ownerDensityDpi")
                        .takeIf { it in 72..1_200 } ?: metrics.densityDpi
                    chooseGeometry(real.x, real.y, ownerDpi)
                }.getOrDefault(ScreenGeometry(720, 1280, 320))
                val img = ImageReader.newInstance(
                    geometry.width, geometry.height, PixelFormat.RGBA_8888, 3)
                val disp = try {
                    dm.createVirtualDisplay("lulu-companion", geometry.width, geometry.height, geometry.densityDpi,
                        img.surface, flags(allowWechatIme))
                } catch (e: Exception) {
                    img.close()
                    throw IllegalStateException("系统不支持可信独立焦点虚拟屏，禁止退回主屏", e)
                }
                val verifiedLocalIme: Boolean
                try {
                    val display = disp.display
                    check(display.displayId > 0) { "virtual display id must not be 0" }
                    val observedFlags = display.flags
                    // Read the granted display flags, not the creation flags.
                    val ownFocusDisplayFlag = runCatching {
                        Display::class.java.getField("FLAG_OWN_FOCUS").getInt(null)
                    }.getOrDefault(1 shl 11)
                    check(observedFlags and ownFocusDisplayFlag != 0) {
                        "系统未授予后台屏独立焦点（displayFlags=$observedFlags）"
                    }
                    if (allowWechatIme) {
                        // AOSP disables the keyboard on displays barred from top focus.
                        val noTopFocusFlag = runCatching {
                            Display::class.java.getField("FLAG_STEAL_TOP_FOCUS_DISABLED").getInt(null)
                        }.getOrDefault(1 shl 12)
                        check(observedFlags and noTopFocusFlag == 0) {
                            "系统仍禁止微信临时屏取得顶层焦点（displayFlags=$observedFlags）"
                        }
                    }
                    val policy = localImePolicy(display.displayId)
                    if (allowWechatIme) {
                        val actualPolicy = policy.getOrElse { failure ->
                            val cause = (failure as? InvocationTargetException)?.targetException ?: failure
                            val reason = cause.message.orEmpty().take(75)
                            error("微信临时屏输入法策略调用失败（displayFlags=$observedFlags，${cause.javaClass.simpleName}：$reason）")
                        }
                        check(actualPolicy == DISPLAY_IME_POLICY_LOCAL) {
                            "微信临时屏输入法策略未生效（displayFlags=$observedFlags，imePolicy=$actualPolicy）"
                        }
                    }
                    verifiedLocalIme = policy.getOrNull() == DISPLAY_IME_POLICY_LOCAL
                } catch (failure: Exception) {
                    try {
                        disp.release()
                    } finally {
                        img.close()
                    }
                    throw failure
                }
                // Keep the current conversation alive until the replacement passes all checks.
                if (allowWechatIme) release()
                localImeConfigured = verifiedLocalIme
                wechatImeDisplay = allowWechatIme
                frameGeometry = geometry
                virtual = disp
                reader = img
            }
            return JSONObject().put("success", true)
                .put("displayId", if (allowWechatIme) previousId else virtual!!.display.displayId)
                .apply { if (allowWechatIme) put("newDisplayId", virtual!!.display.displayId) }
                .put("width", WIDTH).put("height", HEIGHT)
                .put("densityDpi", frameGeometry.densityDpi)
                .put("captureWidth", captureSize(frameGeometry).first)
                .put("captureHeight", captureSize(frameGeometry).second)
                .put("ownFocus", true)
                .put("ownFocusVerifiedByDisplayFlags", true)
                .put("localImePolicyVerified", localImeConfigured)
                .put("displayFlags", virtual!!.display.flags)
                .put("wechatImeDisplay", wechatImeDisplay)
        }
        val id = virtual?.display?.displayId ?: error("start virtual display first")
        check(id > 0) { "cannot inject into main display" }
        // These are the only commands between arming the copy and reading it.
        // A launch, frame read or other gesture invalidates the marker.
        if (action !in setOf("prepare_product_copy", "prepare_type", "tap", "read_product_copy"))
            pendingMerchantCopy = null
        if (action == "prepare_product_copy") {
            check(cmd.optString("packageName") == targetPackage && targetPackage.isNotBlank()) {
                "merchant copy target changed"
            }
            val merchantOnly = cmd.optBoolean("merchantOnly", true)
            check(!merchantOnly || LuluShoppingLinkShare.merchantName(targetPackage) != null) {
                "not a supported merchant copy source"
            }
            val previous = LuluShellClipboard(ShellContext.create()).descriptionTimestamp()
            pendingMerchantCopy = PendingMerchantCopy(
                targetPackage, previous, System.currentTimeMillis(), merchantOnly)
            return JSONObject().put("accepted", true).put("displayId", id)
                .put("targetPackage", targetPackage)
                .put("actionMethod", "shell_merchant_copy_marker")
        }
        if (action == "read_product_copy") {
            val pending = pendingMerchantCopy
            pendingMerchantCopy = null
            if (pending == null || pending.packageName != targetPackage ||
                cmd.optString("packageName") != targetPackage)
                return JSONObject().put("accepted", false).put("displayId", id)
                    .put("errorCode", "merchant_copy_marker_expired")
            val clipboard = LuluShellClipboard(ShellContext.create())
            var reason = "merchant_copy_not_observed"
            var freshTimestamp = 0L
            repeat(12) {
                Thread.sleep(150)
                val current = clipboard.descriptionTimestamp()
                if (!LuluShoppingLinkShare.freshCopyEvent(
                        pending.previousTimestamp, pending.startedAt, current)) return@repeat
                if (freshTimestamp != 0L && freshTimestamp != current)
                    return JSONObject().put("accepted", false).put("displayId", id).put("errorCode", "link_copy_event_changed")
                freshTimestamp = current
                val source = clipboard.sourcePackage()
                if (source != null && source != targetPackage)
                    return JSONObject().put("accepted", false).put("displayId", id)
                        .put("errorCode", "merchant_copy_source_mismatch")
                // Read CONTENT only after this newly observed copy event.
                // Unverified text stays in shell and never reaches the role.
                val clip = runCatching { clipboard.snapshot() }.getOrNull()
                if (clip == null || clip.itemCount != 1) {
                    reason = "merchant_copy_unreadable"
                    return@repeat
                }
                if (clipboard.descriptionTimestamp() != current)
                    return JSONObject().put("accepted", false).put("displayId", id).put("errorCode", "link_copy_event_changed")
                val link = LuluShoppingLinkShare.sharedCopyLink(
                    targetPackage, pending.previousTimestamp, pending.startedAt,
                    current, source, clip.getItemAt(0).text?.toString(), pending.merchantOnly)
                if (link != null) return JSONObject().put("accepted", true)
                    .put("displayId", id).put("targetPackage", targetPackage)
                    .put("actionMethod", "shell_verified_merchant_clipboard")
                    .put("link", link)
                reason = "link_copy_source_or_url_unverified"
            }
            return JSONObject().put("accepted", false).put("displayId", id).put("errorCode", reason)
                .put("targetPackage", targetPackage)
        }
        if (action == "adopt_app") {
            val pkg = cmd.getString("packageName")
            check(pkg.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+"))) { "invalid adopted package" }
            // No launch, task migration or input. The app adapter separately
            // proves this package is already topmost on this owned display.
            targetPackage = pkg
            return JSONObject().put("accepted", true).put("displayId", id)
                .put("targetPackage", pkg).put("actionMethod", "adopt_existing_virtual_window")
        }
        if (action == "observe") return screenFrame(id, cmd.optBoolean("fullResolution"))
        // ACTION_SET_TEXT happens in Lulu's accessibility process, not this
        // shell helper. Mark its frame barrier BEFORE dispatch so a buffered
        // pre-type page cannot be returned as evidence that input succeeded.
        if (action == "prepare_type") {
            check(targetPackage.isNotEmpty()) { "no target app on virtual screen" }
            pendingActionFrameBarrierNanos = discardPreActionFrames()
            pendingActionNeedsFrame = true
            return JSONObject().put("success", false).put("accepted", true)
                .put("displayId", id).put("targetPackage", targetPackage)
                .put("verification", "input frame barrier prepared")
        }
        if (action == "launch") {
            val pkg = cmd.optString("packageName")
            check(!wechatImeDisplay || pkg == "com.tencent.mm") { "temporary IME display is WeChat-only" }
            check(pkg.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+"))) {
                "invalid package name"
            }
            // Android's resolved exported launcher component is selected by
            // Lulu's owner-authorized local package manager. Launching a bare
            // package-filtered intent can fail or open a chooser instead of
            // the selected app on this display.
            val component = ComponentName.unflattenFromString(
                cmd.optString("launchComponent")) ?: error("missing explicit launcher component")
            check(component.packageName == pkg) { "launcher package mismatch" }
            val frameBarrier = discardPreActionFrames()
            // A frame belonging to a previous app must never survive a launch.
            if (pkg != targetPackage) frameBuffer.close()
            val launchResult = run(listOf("am", "start", "--display", id.toString(),
                "-n", component.flattenToString(),
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER"))
            if (launchResult.accepted) {
                targetPackage = pkg
                pendingActionFrameBarrierNanos = frameBarrier
                pendingActionNeedsFrame = true
            }
            return JSONObject().put("success", false).put("accepted", launchResult.accepted)
                .put("displayId", id).put("targetPackage", pkg)
                .put("errorCode", if (launchResult.accepted) "" else "shell_launch_rejected")
                .put("error", if (launchResult.accepted) "" else launchResult.failure)
                .put("verification", if (launchResult.accepted)
                    "launch dispatched; observe actual screen next"
                    else "虚拟屏启动应用被系统拒绝：${launchResult.failure}")
        }
        check(targetPackage.isNotEmpty()) { "no target app on virtual screen" }
        if (action == "preview_wechat_share") {
            val pkg = "com.tencent.mm"
            fun receipt(code: String) = JSONObject().put("accepted", code.isEmpty())
                .put("displayId", id).put("targetPackage", pkg).put("errorCode", code)
            val component = ComponentName.unflattenFromString(cmd.optString("shareComponent"))
                ?.takeIf { it.packageName == pkg }
                ?: return receipt("wechat_share_receiver_unverified")
            val user = LuluShellInputTarget.userOfTopApp(id, pkg)
                ?.takeIf { targetPackage == pkg }
                ?: return receipt("wechat_share_window_unverified")
            val barrier = discardPreActionFrames()
            // Fixed, non-private test content. Keep the original WeChat
            // account and use the existing shell-owned display launch path.
            val launch = run(listOf("am", "start", "--display", id.toString(),
                "--user", user.toString(), "-n", component.flattenToString(),
                "-a", android.content.Intent.ACTION_SEND, "-t", "text/plain",
                "--es", android.content.Intent.EXTRA_TEXT, WECHAT_SHARE_TEST_TEXT))
            if (!launch.accepted) return receipt("wechat_share_launch_unverified")
            pendingActionFrameBarrierNanos = barrier
            pendingActionNeedsFrame = true
            return receipt("")
        }
        if (action == "back") {
            val requested = cmd.getString("packageName")
            check(requested == targetPackage) { "back target package changed" }
            pendingActionFrameBarrierNanos = discardPreActionFrames()
            pendingActionNeedsFrame = true
            return LuluShellTextInput.back(ShellContext.create(), id, requested, targetPackage)
        }
        if (action == "tap" || action == "long_press") {
            check(cmd.optString("packageName") == targetPackage) { "touch target package changed" }
            pendingActionFrameBarrierNanos = discardPreActionFrames()
            pendingActionNeedsFrame = true
            return LuluShellTouchInput.touch(id, targetPackage, targetPackage,
                cmd.getInt("x"), cmd.getInt("y"), WIDTH, HEIGHT,
                if (action == "long_press") cmd.optInt("durationMs", android.view.ViewConfiguration.getLongPressTimeout() + 100)
                else (android.view.ViewConfiguration.getTapTimeout() / 2).coerceAtLeast(1))
        }
        if (action == "paste_text") {
            // Narrowly scoped internal channel: caller proves the exact
            // recipient using the independent display's pixels, taps a
            // model-selected composer point, and rechecks authorization.
            // The shell enforces its own display id, launched package and UID;
            // no shell 'input -d', display 0, or generic keyboard fallback.
            check(cmd.optString("packageName") == targetPackage) {
                "paste package does not match launched app"
            }
            pendingActionFrameBarrierNanos = discardPreActionFrames()
            pendingActionNeedsFrame = true
            return LuluShellTextInput.paste(ShellContext.create(), id,
                cmd.optString("packageName"), targetPackage, cmd.optString("text"))
        }
        // Only this helper-owned display, display-scoped touch and UID-targeted keys and frames
        // belong to shell. No generic keyevents or main-display fallback.
        // Reject every command outside the helper's narrow action protocol.
        return JSONObject().put("success", false).put("accepted", false)
            .put("displayId", id).put("targetPackage", targetPackage)
            .put("errorCode", "shell_input_disabled")
            .put("verification", "后台助手未授权此输入动作")
    }

    private data class ShellDispatch(val accepted: Boolean, val failure: String = "")

    /** Android's am sometimes exits 0 while printing "Error: Activity class
     * does not exist". Never claim the launch was accepted in that case. */
    internal fun shellCommandSucceeded(exitCode: Int, output: String): Boolean =
        exitCode == 0 && !Regex(
            "(?im)^\\s*(?:Error:|Error type\\s+\\d+|Exception occurred|" +
                "SecurityException:|Permission Denial:|Failure \\[)"
        ).containsMatchIn(output)

    private fun run(args: List<String>): ShellDispatch {
        val child = ProcessBuilder(args).redirectErrorStream(true).start()
        val ended = child.waitFor(7, TimeUnit.SECONDS)
        if (!ended) {
            child.destroyForcibly()
            child.waitFor(1, TimeUnit.SECONDS)
        }
        // All commands are fixed shell actions without user text; preserve the
        // bounded Android failure detail, never the user's screen or chat body.
        val output = runCatching {
            child.inputStream.bufferedReader().use { it.readText().take(400) }
        }.getOrDefault("")
        val exitCode = if (ended) child.exitValue() else -1
        val accepted = ended && shellCommandSucceeded(exitCode, output)
        val diagnostic = when {
            accepted -> ""
            !ended -> "shell subprocess timed out"
            output.isNotBlank() -> "exit=$exitCode；${output.replace(10.toChar(), ' ').take(280)}"
            else -> "shell subprocess exit=$exitCode"
        }
        return ShellDispatch(accepted, diagnostic)
    }

    /**
     * Drain queued frames BEFORE input and retain the last rendered page.
     * Its producer timestamp is the barrier, never proof of post-input change.
     */
    private fun discardPreActionFrames(): Long {
        // Establish the barrier without consuming the only rendered page.
        val timestamp = frameBuffer.latest { reader?.acquireLatestImage() }?.timestamp ?: 0L
        return LuluDisplayFrameFreshness.barrier(lastDeliveredFrameNanos, timestamp)
    }

    private fun screenFrame(displayId: Int, fullResolution: Boolean = false): JSONObject {
        val r = reader ?: error("display buffer missing")
        val barrier = pendingActionFrameBarrierNanos
        val afterAction = pendingActionNeedsFrame
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FRAME_WAIT_MS)
        var acquired: android.media.Image? = null
        while (System.nanoTime() < deadline) {
            val next = frameBuffer.latest { r.acquireLatestImage() }
            if (next != null) {
                if (LuluDisplayFrameFreshness.accepts(next.timestamp, barrier)) {
                    acquired = next
                    break
                }
                // Keep the current rendered page for observers, while waiting
                // for a genuinely post-action producer timestamp.
            }
            Thread.sleep(FRAME_POLL_MS)
        }
        val pixels = acquired ?: frameBuffer.latest { null } ?: run {
            return JSONObject().put("success", false)
                .put("status", "unverified").put("displayId", displayId)
                .put("frameFreshAfterAction", false)
                .put("verification", if (barrier > 0L)
                    "动作后尚无可读取帧；保持图像屏障，不能以旧截图证明执行成功"
                    else "独立虚拟屏尚未产生可读取的图像")
        }
        run {
            val timestamp = pixels.timestamp
            val freshAfterAction = afterAction &&
                LuluDisplayFrameFreshness.accepts(timestamp, barrier)
            val newerThanLast = LuluDisplayFrameFreshness.isNewer(
                timestamp, lastDeliveredFrameNanos)
            val plane = pixels.planes[0]
            val w = plane.rowStride / plane.pixelStride
            val full = Bitmap.createBitmap(w, pixels.height, Bitmap.Config.ARGB_8888)
            try {
                plane.buffer.rewind()
                full.copyPixelsFromBuffer(plane.buffer)
                // Offline OCR needs the actual glyph pixels, not the 720px
                // model preview recompressed at low quality.
                val (captureWidth, captureHeight) = if (fullResolution)
                    WIDTH to HEIGHT else captureSize(frameGeometry)
                val scaled = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(scaled).drawBitmap(full, Rect(0, 0, WIDTH, HEIGHT),
                        Rect(0, 0, captureWidth, captureHeight), Paint(Paint.FILTER_BITMAP_FLAG))
                    // Mika FrameMath: an accepted gesture can produce a NEW
                    // all-black virtual frame (compositor/security failure).
                    // This is not a readable screenshot; never send it to the
                    // character or silently use the owner's main display.
                    val allBlack = LuluMikaFrameMath.isBlack(captureWidth, captureHeight) { x, y ->
                        scaled.getPixel(x, y)
                    }
                    if (allBlack) {
                        lastDeliveredFrameNanos = timestamp
                        pendingActionFrameBarrierNanos = 0L
                        pendingActionNeedsFrame = false
                        return JSONObject().put("success", false)
                            .put("status", "unverified").put("displayId", displayId)
                            .put("frameBlack", true).put("frameValidated", false)
                            .put("frameTimestampNanos", timestamp)
                            .put("frameFreshAfterAction", freshAfterAction)
                            .put("verification", "后台独立屏产生了全黑新帧，无法当作可读画面；仍可仅使用目标App控件树的安全证据")
                    }
                    val bytes = ByteArrayOutputStream().use { buffer ->
                        check(scaled.compress(Bitmap.CompressFormat.JPEG,
                            if (fullResolution) 95 else 65, buffer))
                        buffer.toByteArray()
                    }
                    check(bytes.size <= if (fullResolution) 4_000_000 else 700_000) { "image buffer too large" }
                    lastDeliveredFrameNanos = timestamp
                    if (!afterAction || freshAfterAction) {
                        pendingActionFrameBarrierNanos = 0L
                        pendingActionNeedsFrame = false
                    }
                    return JSONObject().put("success", true).put("status", "captured")
                        .put("displayId", displayId).put("targetPackage", targetPackage)
                        .put("frameTimestampNanos", timestamp)
                        .put("frameValidated", true)
                        .put("displayWidth", WIDTH).put("displayHeight", HEIGHT)
                        .put("captureWidth", captureWidth).put("captureHeight", captureHeight)
                        .put("frameFreshAfterAction", freshAfterAction)
                        .put("actionFrameUnverified", afterAction && !freshAfterAction)
                        .put("verification", if (afterAction && !freshAfterAction)
                            "当前仅有动作前的最后渲染画面；可查看，不能证明动作生效或用于发送核验"
                            else "已取得独立屏当前渲染画面；重复读取不等于页面变化")
                        .put("newerThanPreviousCapture", newerThanLast)
                        .put("imageDataUrl", "data:image/jpeg;base64," +
                            Base64.getEncoder().encodeToString(bytes))
                } finally { scaled.recycle() }
            } finally { full.recycle() }
        }
    }

    private fun release() {
        pendingMerchantCopy = null
        localImeConfigured = false
        wechatImeDisplay = false
        targetPackage = ""
        pendingActionFrameBarrierNanos = 0L
        pendingActionNeedsFrame = false
        lastDeliveredFrameNanos = 0L
        runCatching { frameBuffer.close() }
        runCatching { virtual?.release() }
        runCatching { reader?.close() }
        virtual = null
        reader = null
        frameGeometry = ScreenGeometry(720, 1280, 320)
    }
}
