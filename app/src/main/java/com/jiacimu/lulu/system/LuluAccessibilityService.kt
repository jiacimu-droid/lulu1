package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import androidx.core.content.ContextCompat
import com.jiacimu.lulu.LedgerStore
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.accessibilityservice.GestureDescription
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.inputmethod.EditorInfo
import java.util.concurrent.Executors
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

/**
 * Local accessibility bridge used by Lulu's phone-assistant and perception layers.
 * Screen state is a readable context source only; screen changes no longer wake the AI runtime.
 */
class LuluAccessibilityService : AccessibilityService() {
    private val passiveIdentity = LuluPassiveWindowIdentity()
    private val ledgerEventBudget = LuluAccessibilityEventBudget()
    private val ledgerContentBudget = LuluLedgerSampleBudget()
    private var ledgerSampleTarget: LuluLedgerSampleBudget.Target? = null
    private val ledgerReadCycle = LuluLedgerReadCycle()
    private var ledgerSample = LedgerSample(LedgerStore.autoEpoch)
    private inner class LedgerSample(val epoch: LedgerStore.AutoEpoch) : Runnable {
        override fun run() {
            // A delayed old callback must not consume a new read cycle.
            if (epoch !== LedgerStore.autoEpoch) return
            val followup = ledgerReadCycle.begin() ?: return
            val target = ledgerSampleTarget ?: return
            if (instance !== this@LuluAccessibilityService || !com.jiacimu.lulu.AutoLedger.enabled(applicationContext)) return
            readLedgerScreen(target, epoch)
            // Keep a single tail for late settlement text, even if the
            // leading read raced with a window transition.
            if (!followup && epoch === LedgerStore.autoEpoch) scheduleLedgerSample(followup = true)
        }
    }

    private fun scheduleLedgerSample(followup: Boolean) {
        strictPulseHandler.postDelayed(ledgerSample, ledgerReadCycle.schedule(followup))
    }

    private fun cancelLedgerSamples() {
        strictPulseHandler.removeCallbacks(ledgerSample)
        ledgerReadCycle.reset()
        ledgerSampleTarget = null
        ledgerContentBudget.reset()
    }

    private fun ownerRoot(packageName: String, verifiedEventWindow: Int = -1): AccessibilityNodeInfo? {
        if (packageName.isBlank()) return null
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != packageName) return null
        if (Build.VERSION.SDK_INT >= 30) {
            val display = root.window?.displayId
            if (display != Display.DEFAULT_DISPLAY &&
                !(display == null && verifiedEventWindow >= 0 && root.windowId == verifiedEventWindow)) return null
        }
        return root
    }

    private fun readLedgerScreen(target: LuluLedgerSampleBudget.Target, epoch: LedgerStore.AutoEpoch,
                                 root: AccessibilityNodeInfo? = null): Boolean {
        // A metadata fallback needs a verified event window; payment reads
        // additionally require a positively identified owner-display root.
        if (!ownerScreenInteractive()) return false
        val verified = root?.takeIf {
            Build.VERSION.SDK_INT < 30 || it.window?.displayId == Display.DEFAULT_DISPLAY
        } ?: ownerRoot(target.pkg) ?: return false
        val window = LuluLedgerSampleBudget.Target(target.pkg, verified.windowId)
        if (ledgerSampleTarget?.pkg == window.pkg) ledgerSampleTarget = window
        val text = verified.collectLedgerText(target.pkg)
        val uptime = SystemClock.uptimeMillis()
        val now = System.currentTimeMillis()
        val duplicate = ledgerContentBudget.recentDuplicate(window, text, uptime)
        if (duplicate != null && com.jiacimu.lulu.AutoLedger.repeatScreen(duplicate, now)) return true
        when (com.jiacimu.lulu.AutoLedger.screen(applicationContext, target.pkg, text, now, epoch)) {
            com.jiacimu.lulu.AutoLedger.ScreenRead.Receipt ->
                ledgerContentBudget.acknowledge(window, text, uptime, receipt = true)
            com.jiacimu.lulu.AutoLedger.ScreenRead.Incomplete ->
                ledgerContentBudget.acknowledge(window, text, uptime, receipt = false)
            com.jiacimu.lulu.AutoLedger.ScreenRead.Retry -> {
                ledgerContentBudget.reset()
                return false
            }
        }
        return true
    }

    // Only actual supervision needs a local pulse. Keep strict reviews
    // (including sleep supervision with the screen off) on their old cadence.
    private val strictPulseHandler = Handler(Looper.getMainLooper())
    private val appLockEnforcer by lazy { LuluAppLockEnforcer(this) }
    private var pulseScheduled = false
    private var pulseObserversRegistered = false
    private fun ownerScreenInteractive(): Boolean =
        getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun usagePulseNeeded(): Boolean =
        ownerScreenInteractive() && LuluUsageLock.hasAuthorizedObserver(applicationContext)

    private val strictPulse = object : Runnable {
        override fun run() {
            pulseScheduled = false
            if (instance !== this@LuluAccessibilityService) return
            val strict = LuluStrictMode.active(applicationContext) != null
            val usage = usagePulseNeeded()
            if (strict) LuluStrictMode.onPulse(applicationContext)
            if (usage) LuluUsageLock.onPulse(applicationContext)
            scheduleSupervisionPulse()
        }
    }

    private fun scheduleSupervisionPulse(immediate: Boolean = false) {
        if (instance !== this) return
        val interval = LuluUsageReviewPolicy.pulseInterval(
            LuluStrictMode.active(applicationContext) != null, usagePulseNeeded())
        if (interval == null) {
            strictPulseHandler.removeCallbacks(strictPulse)
            pulseScheduled = false
            return
        }
        if (pulseScheduled && !immediate) return
        strictPulseHandler.removeCallbacks(strictPulse)
        pulseScheduled = true
        strictPulseHandler.postDelayed(strictPulse, if (immediate) 0L else interval)
    }

    private val refreshSupervision = Runnable {
        if (instance === this) {
            if (!usagePulseNeeded()) LuluUsageLock.onScreenUnavailable(applicationContext)
            scheduleSupervisionPulse(immediate = true)
        }
    }
    private fun refreshSupervisionSoon() {
        strictPulseHandler.removeCallbacks(refreshSupervision)
        strictPulseHandler.post(refreshSupervision)
    }
    private val supervisionPreferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == LuluStrictMode.GRANT || key == LuluScreenAwareness.CONSENT ||
            key == LuluScreenAwareness.TRACK_APPS || key == LuluScreenAwareness.DIRECT_RETURN ||
            key.endsWith(":strict_mode")) refreshSupervisionSoon()
    }
    private val supervisionScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF)
                LuluUsageLock.onScreenUnavailable(applicationContext)
            refreshSupervisionSoon()
        }
    }
    private fun registerPulseObservers() {
        if (pulseObserversRegistered) return
        LuluScreenAwareness.preferences(applicationContext)
            .registerOnSharedPreferenceChangeListener(supervisionPreferences)
        applicationContext.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(supervisionPreferences)
        ContextCompat.registerReceiver(this, supervisionScreenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        pulseObserversRegistered = true
    }
    private fun unregisterPulseObservers() {
        strictPulseHandler.removeCallbacks(strictPulse)
        strictPulseHandler.removeCallbacks(refreshSupervision)
        pulseScheduled = false
        if (!pulseObserversRegistered) return
        pulseObserversRegistered = false
        LuluScreenAwareness.preferences(applicationContext)
            .unregisterOnSharedPreferenceChangeListener(supervisionPreferences)
        applicationContext.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(supervisionPreferences)
        runCatching { unregisterReceiver(supervisionScreenReceiver) }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Mika also reasserts this at connection time. On some ROMs a
        // previously enabled service retains stale runtime flags even after
        // its XML requested complete interactive-window content.
        serviceInfo?.let { info ->
            val expected = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                (if (Build.VERSION.SDK_INT >= 33) AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR else 0)
            if (info.flags and expected != expected) {
                info.flags = info.flags or expected
                serviceInfo = info
            }
        }
        passiveIdentity.reset()
        ledgerEventBudget.reset()
        cancelLedgerSamples()
        instance = this
        mutableState.value = mutableState.value.copy(connected = true)
        LuluStrictMode.restore(applicationContext)
        LuluUsageLock.restore(applicationContext)
        appLockEnforcer.refresh()
        registerPulseObservers()
        scheduleSupervisionPulse(immediate = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val source = event ?: return
        if (instance !== this) return
        val ledgerEpoch = LedgerStore.autoEpoch
        // AccessibilityService callbacks run on the application's MAIN
        // thread. Virtual apps can emit dozens of scroll/text/content events
        // per second; traversing the entire tree for every one causes ANRs.
        // Explicit role-owned observeDisplay() and owner screenshot requests
        // are NOT throttled by this passive feed.
        when (source.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> Unit
            else -> return
        }
        // Check origin once, after the cheap type filter and before reading any
        // event payload. Unverified events cannot become display-0 evidence.
        val owner = OwnerWindowEvent.verify(this, source) ?: return
        // This narrow window handler runs before passive screenshot/text throttling.
        appLockEnforcer.onOwnerWindow(owner)
        LuluStrictMode.onOwnerWindowChanged(applicationContext, owner)
        LuluUsageLock.onOwnerWindowChanged(applicationContext, owner)
        if (!pulseScheduled && (source.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                source.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)) scheduleSupervisionPulse()
        val packageName = source.packageName?.toString().orEmpty()
        val previous = mutableState.value
        val title = if (source.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            source.contentDescription?.toString()?.take(140).orEmpty()
        } else if (previous.packageName == packageName) previous.windowTitle else ""
        val needsIdentity = previous.packageName != packageName ||
            passiveIdentity.needsVerification(packageName, source.windowId, title)
        // Same verified identity is a no-op. Explicit observe()/observeDisplay()
        // still read their own current text; the passive feed never scans text
        // just to tell consumers that the app is connected/in the foreground.
        val root = if (needsIdentity) ownerRoot(packageName, source.windowId) else null
        if (root != null) {
            val verifiedChange = passiveIdentity.verified(packageName, source.windowId, title, root.windowId)
            if (verifiedChange || previous.packageName != packageName || previous.windowTitle != title) {
                mutableState.value = AccessibilitySnapshot(
                    connected = true, packageName = packageName,
                    windowTitle = title, capturedAt = Instant.now(),
                )
                if (com.jiacimu.lulu.AutoLedgerParser.app(packageName) == null) {
                    com.jiacimu.lulu.AutoLedger.leavePaymentScreen()
                }
            }
        }

        // Scrolling and typing alone are not settlement signals. Keep any
        // pending tail from a prior click or window/content transition.
        if (source.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            source.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        if (com.jiacimu.lulu.AutoLedgerParser.app(packageName) != null &&
            ledgerEpoch === LedgerStore.autoEpoch && com.jiacimu.lulu.AutoLedger.enabled(applicationContext)) {
            if (ledgerSample.epoch !== ledgerEpoch) {
                cancelLedgerSamples()
                ledgerSample = LedgerSample(ledgerEpoch)
            }
            val current = ledgerSampleTarget
            // Secondary windows can emit different event IDs continuously
            // while the owner stays on the same payment page. Only a verified
            // change of the actual owner root should restart the sample pair.
            val target = LuluLedgerSampleBudget.Target(packageName,
                root?.windowId ?: current?.takeIf { it.pkg == packageName }?.windowId ?: -1)
            if (current != null && !current.sameWindow(target)) cancelLedgerSamples()
            if (ledgerSampleTarget == null || target.windowId >= 0) ledgerSampleTarget = target
            // There used to be two independent reads: eager passive and
            // delayed payment. An eager payment read now *is* the leading
            // sample. The settled tail still catches inaccessible/late text.
            if (!ledgerReadCycle.busy()) {
                if (ledgerEventBudget.shouldRead(packageName, SystemClock.uptimeMillis()) &&
                    readLedgerScreen(target, ledgerEpoch, root)) {
                    scheduleLedgerSample(followup = true)
                } else {
                    scheduleLedgerSample(followup = false)
                }
            }
        } else if (source.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            cancelLedgerSamples()
            com.jiacimu.lulu.AutoLedger.leavePaymentScreen()
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        unregisterPulseObservers()
        cancelLedgerSamples()
        appLockEnforcer.close()
        if (instance === this) {
            instance = null
            mutableState.value = AccessibilitySnapshot()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        passiveIdentity.reset()
        ledgerEventBudget.reset()
        cancelLedgerSamples()
        unregisterPulseObservers()
        strictPulseHandler.removeCallbacksAndMessages(null)
        appLockEnforcer.close()
        if (instance === this) instance = null
        mutableState.value = AccessibilitySnapshot()
        super.onDestroy()
    }

    companion object {
        // Screenshot pixel conversion can allocate several MB; never run it on the UI thread.
        private val screenshotCopyExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "lulu-screenshot-copy").apply { isDaemon = true }
        }
        private var instance: LuluAccessibilityService? = null
        private val mutableState = MutableStateFlow(AccessibilitySnapshot())
        val state: StateFlow<AccessibilitySnapshot> = mutableState.asStateFlow()

        /** Obtain one Android 11+ screen frame; this service never stores or uploads it. */
        suspend fun captureBitmap(displayId: Int = Display.DEFAULT_DISPLAY,
            canCapture: (() -> Boolean)? = null): Bitmap = suspendCancellableCoroutine { cont ->
            val service = instance
            if (service == null || Build.VERSION.SDK_INT < 30) {
                cont.resumeWithException(IllegalStateException("无障碍服务未连接或系统版本不支持"))
                return@suspendCancellableCoroutine
            }
            Handler(Looper.getMainLooper()).post {
                if (!cont.isActive) return@post
                try {
                    check(canCapture?.invoke() != false) { "本轮看屏请求或授权已变更，未截图" }
                    service.takeScreenshot(displayId,
                        screenshotCopyExecutor, object : TakeScreenshotCallback {
                            override fun onSuccess(result: ScreenshotResult) {
                                try {
                                    val buffer = result.hardwareBuffer
                                    // A cancelled capture still owns the incoming hardware buffer,
                                    // but must not allocate a full-size software bitmap.
                                    if (!cont.isActive) {
                                        buffer.close()
                                        return
                                    }
                                    val pixels = try {
                                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                            ?: error("截图像素不可读取")
                                        try { hardware.copy(Bitmap.Config.ARGB_8888, false)
                                            ?: error("截图像素无法复制") } finally { hardware.recycle() }
                                    } finally { buffer.close() }
                                    if (cont.isActive) {
                                        // Cancellation can win after resume but before the caller receives
                                        // the frame. The continuation owns recycling in that race.
                                        cont.resume(pixels, onCancellation = { pixels.recycle() })
                                    } else pixels.recycle()
                                } catch (e: Exception) {
                                    if (cont.isActive) cont.resumeWithException(e)
                                }
                            }
                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resumeWithException(
                                    IllegalStateException("屏幕受保护或系统拒绝截图：" + errorCode))
                            }
                        })
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

        private fun List<AccessibilityWindowInfo>.ownerForegroundWindow() =
            filterNot {
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    it.type == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY ||
                    it.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
            }.maxByOrNull { it.layer }

        private fun LuluAccessibilityService.activeOwnerRoot(
            foreground: AccessibilityWindowInfo?,
        ): AccessibilityNodeInfo? {
            // An OEM can expose only the virtual-display window in this array
            // while rootInActiveWindow still points to the real owner screen.
            // An older 'displays.size()>0' check rejected that valid owner
            // root. Since API 30 require an explicit display-0 window. Older
            // systems only expose default-display windows: if a top window is
            // known, never read an unrelated root behind it.
            return rootInActiveWindow?.takeIf {
                if (Build.VERSION.SDK_INT >= 30) it.window?.displayId == Display.DEFAULT_DISPLAY
                else foreground == null || foreground.id == it.windowId
            }
        }

        /**
         * Read the owner's actual display, not whichever virtual app/IME most
         * recently held accessibility focus. A missing root is UNKNOWN, never
         * proof that the owner opened a privacy-excluded application.
         */
        fun observe(): AccessibilitySnapshot {
            val service = instance ?: return AccessibilitySnapshot()
            val foreground = service.ownerDisplayWindows().ownerForegroundWindow()
            val root = foreground?.root ?: service.activeOwnerRoot(foreground)
            return AccessibilitySnapshot(
                connected = true,
                packageName = root?.packageName?.toString().orEmpty(),
                windowTitle = foreground?.title?.toString().orEmpty().take(140),
                visibleText = root.collectVisibleText().take(6_000),
                capturedAt = Instant.now(),
            ).also { mutableState.value = it }
        }

        /** Inspect ONLY the owner's real display (0), never the independent
         * virtual screen. An IME may temporarily be the highest layer, but an
         * Android permission dialog is a barrier and must not be skipped. */
        fun ownerForegroundPackage(): String? {
            val service = instance ?: return null
            val window = service.ownerDisplayWindows().ownerForegroundWindow()
            return window?.root?.packageName?.toString()?.takeIf(String::isNotBlank)
        }

        /** Resolve the user's selected launcher; a global HOME action returning
         * true does not by itself prove which app is now visible. */
        fun ownerHomePackage(context: android.content.Context): String? {
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
            return context.packageManager.resolveActivity(home,
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" }
        }

        internal fun ownerEvent(event: AccessibilityEvent): OwnerWindowEvent? =
            OwnerWindowEvent.verify(instance, event)

        /** A positive self-visibility signal overrides a stale foreign root.
         * Only display 0 may affect the owner's app-lock decisions. */
        internal fun ownerAppVisible(context: android.content.Context, event: AccessibilityEvent? = null): Boolean {
            if (com.jiacimu.lulu.AutomaticVoiceForeground.ownerActivityVisible()) return true
            val runtime = context.applicationContext.packageName
            if (event != null && ownerEvent(event) != null &&
                LuluStrictMode.isOwnPackage(event.packageName?.toString().orEmpty(), runtime)) return true
            val service = instance ?: return false
            val windows = service.ownerDisplayWindows()
            return windows.any { window ->
                (window.isActive || window.isFocused) &&
                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                    LuluStrictMode.isOwnPackage(window.root?.packageName?.toString().orEmpty(), runtime)
            }
        }

        /** Home is an accessibility global action, not force-stop or an
         * application lock. A true return result still requires observation. */
        fun requestOwnerHome(): Boolean {
            val service = instance ?: return false
            if (ownerAppVisible(service)) return false
            return runCatching {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }.getOrDefault(false)
        }

        internal fun isBound(service: LuluAccessibilityService): Boolean = instance === service

        internal fun refreshAppLock() {
            instance?.let {
                it.appLockEnforcer.refresh()
                it.refreshSupervisionSoon()
            }
        }

        /** An authorized, single foreground switch, initiated FROM the bound
         * AccessibilityService. startActivity returning normally is NOT proof
         * Android accepted the background launch. The caller observes display 0
         * again before reporting success; no force-stop or third-party click. */
        fun requestLuluForeground(context: android.content.Context): Boolean {
            val service = instance ?: return false
            val intent = android.content.Intent(context,
                com.jiacimu.lulu.MigrationActivity::class.java).addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return runCatching {
                service.startActivity(intent)
                true
            }.getOrDefault(false)
        }


        /**
         * The virtual display has a different Android display ID.
         * Never mix its windows with rootInActiveWindow (owner's main screen).
         * A missing/ambiguous window produces an unverified observation.
         */
        fun observeDisplay(displayId: Int): AccessibilitySnapshot {
            val service = instance ?: return AccessibilitySnapshot()
            if (android.os.Build.VERSION.SDK_INT < 30 || displayId <= 0) return AccessibilitySnapshot()
            val all = service.windowsOnAllDisplays
            // An IME may own input focus on the SAME virtual display while
            // the app's search editor is open. Treating that keyboard as the
            // app's top window makes searches fail package verification.
            // Mika's ScreenReader likewise excludes IME/accessibility overlays.
            // Do NOT skip TYPE_SYSTEM: a permission/payment dialog must still
            // interrupt normal app operation rather than click underneath it.
            val windows = all.get(displayId).orEmpty().filterNot {
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY ||
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
            }
            // Prefer the highest real content window, not an app window
            // underneath a system permission/payment dialog. The IME is the
            // sole intentional focus-owning window ignored above.
            val window = windows.maxByOrNull { it.layer }
            val root = window?.root
            return AccessibilitySnapshot(
                connected = root != null,
                packageName = root?.packageName?.toString().orEmpty(),
                visibleText = root.collectVisibleText().take(6_000),
                capturedAt = Instant.now(),
            )
        }

        /** Reports ONLY the top real window on the character's independent
         * display. IME/assistive overlays are not task windows, but system
         * permission/picker dialogs are barriers even if the same package. */
        fun virtualWindowStatus(displayId: Int, targetPackage: String): JSONObject {
            val service = instance
            fun unknown(reason: String): JSONObject = JSONObject()
                .put("kind", "unknown").put("targetWindowVerified", false)
                .put("windowDiagnostic", reason)
            if (service == null) return unknown("accessibility_disconnected")
            if (Build.VERSION.SDK_INT < 30) return unknown("unsupported_sdk")
            if (displayId <= 0) return unknown("invalid_display")
            if (targetPackage.isBlank()) return unknown("target_unspecified")
            val window = service.windowsOnAllDisplays.get(displayId).orEmpty()
                .filterNot {
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY ||
                        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                }.maxByOrNull { it.layer } ?: return unknown("no_window")
            val root = window.root
            val pkg = root?.packageName?.toString().orEmpty()
            val kind = LuluVirtualWindowPolicy.classify(targetPackage, pkg, window.type)
            val diagnostic = when {
                kind != LuluVirtualWindowPolicy.Kind.UNKNOWN -> ""
                root == null -> "root_unreadable"
                pkg.isBlank() -> "package_unreadable"
                else -> "window_identity_unknown"
            }
            return JSONObject().put("kind", kind.name.lowercase())
                .put("actualPackage", pkg.take(160))
                .put("windowType", window.type)
                .put("windowDiagnostic", diagnostic)
                .put("targetWindowVerified", kind == LuluVirtualWindowPolicy.Kind.TARGET)
        }

        /** Actual orientation-aware virtual display dimensions.
         * Avoid assuming 720×1280 when the target rotates or IME resizes. */
        private fun virtualDimensions(
            service: LuluAccessibilityService, displayId: Int,
        ): Pair<Int, Int>? {
            if (displayId <= 0) return null
            val screen = service.getSystemService(DisplayManager::class.java)
                ?.getDisplay(displayId) ?: return null
            val size = Point()
            screen.getRealSize(size)
            return if (size.x > 0 && size.y > 0) size.x to size.y else null
        }

        /** Set Unicode text ONLY in an editable, non-password node on the owned display. */
        /**
         * Deny tapping labeled irreversible/sensitive controls on the virtual
         * screen. This is a conservative guard, NOT a complete transaction
         * detector; unknown controls remain unverified, never auto-approved.
         */
        fun isSensitiveVirtualTap(
            displayId: Int, packageName: String, x: Int, y: Int,
            ordinaryInteractionAllowed: Boolean = false,
        ): Boolean {
            val service = instance ?: return true
            val dimensions = virtualDimensions(service, displayId) ?: return true
            if (packageName.isBlank() || observeDisplay(displayId).packageName != packageName ||
                x !in 0..1000 || y !in 0..1000) return true
            val px = (dimensions.first - 1L) * x / 1000L
            val py = (dimensions.second - 1L) * y / 1000L
            val root = service.windowsOnAllDisplays.get(displayId).orEmpty()
                .mapNotNull { it.root }
                .firstOrNull { it.packageName?.toString() == packageName } ?: return true
            val risky = Regex(
                "(付款|支付|转账|立即购买|确认购买|购买|下单|购物车|加购|去结算|结算|发送|发布|发表|提交|永久删除|清空|解绑|注销|授权支付|确认交易|" +
                    "buy|purchase|shopping.?cart|checkout|payment|pay|place.?order|submit.?order|transfer|send|publish|delete)",
                RegexOption.IGNORE_CASE,
            )
            var blocked = false
            var visited = 0
            fun checkNode(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 28 || visited++ >= 400) return
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.contains(px.toInt(), py.toInt()) && node.isVisibleToUser) {
                    if (node.isPassword) blocked = true
                    val label = node.text?.toString().orEmpty() + " " +
                        node.contentDescription?.toString().orEmpty() + " " +
                        node.viewIdResourceName.orEmpty()
                    val ownLabel = node.contentDescription?.toString().orEmpty()
                        .ifBlank { node.text?.toString().orEmpty() }
                    val commentEntry = LuluVirtualCommentPolicy.isReadOnlyEntry(ownLabel,
                        visibleEditors(root).any { !searchEditor(it) })
                    if (ordinaryInteractionAllowed) {
                        // Actual actionable labels, not article prose or the
                        // old ban on send/post/comment/like buttons.
                        if ((node.isClickable || node.isLongClickable || node.isEditable || node.childCount == 0) &&
                            LuluPhoneInteractionPolicy.hardBlocked(
                                if (safeEditable(node)) node.hintText?.toString().orEmpty() else ownLabel,
                                node.viewIdResourceName.orEmpty())) blocked = true
                    } else if (safeEditable(node)) {
                        // A draft such as “发送给我” is ordinary editor content.
                        if (LuluPhoneInteractionPolicy.hardBlocked(
                                node.hintText?.toString().orEmpty(), node.viewIdResourceName.orEmpty()))
                            blocked = true
                    } else if (!commentEntry && (risky.containsMatchIn(label) ||
                            LuluVirtualCommentPolicy.isSubmitLabel(ownLabel))) blocked = true
                    for (i in 0 until node.childCount) checkNode(node.getChild(i), depth + 1)
                }
            }
            checkNode(root, 0)
            return blocked
        }

        private fun safeEditable(node: AccessibilityNodeInfo): Boolean =
            node.isVisibleToUser && node.isEnabled && !node.isPassword &&
                (node.isEditable || node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
                })

        private fun searchEditor(node: AccessibilityNodeInfo): Boolean =
            safeEditable(node) && LuluVirtualSearchFieldPolicy.isSearchEditor(
                node.className?.toString(), node.hintText?.toString(),
                node.viewIdResourceName)

        /** Scan only the verified app's actual accessibility tree, never the IME
         * or the owner's display 0. This is a focus recovery, not a text guess. */
        private fun visibleEditors(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val editors = mutableListOf<AccessibilityNodeInfo>()
            var visited = 0
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                if (depth > 80 || visited++ >= 1600 || node.isPassword) return
                if (safeEditable(node)) editors.add(node)
                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let { visit(it, depth + 1) }
                }
            }
            visit(root, 0)
            return editors
        }

        /** A chat is not a generic search page. Traverse the composer before
         * the huge scrollable message transcript, whose off-screen children can
         * otherwise exhaust the ordinary 1600-node scan. Never infer an editor
         * from its position alone: every returned node still needs SET_TEXT,
         * visible/enabled state and explicit candidate validation. */
        private fun chatComposerEditors(
            root: AccessibilityNodeInfo, packageName: String, height: Int,
        ): List<AccessibilityNodeInfo> {
            val candidates = mutableListOf<AccessibilityNodeInfo>()
            val complete = LuluVirtualA11yTraversal.forEachVisible(
                roots = listOf(root),
                childCount = { it.childCount },
                childAt = { node, index -> node.getChild(index) },
                isProtected = { node ->
                    node.isPassword || (packageName == LuluVirtualChatSendPolicy.WECHAT && !safeEditable(node) &&
                        LuluVirtualChatSendPolicy.isConversationTranscript(
                            node.isScrollable, node.isVisibleToUser,
                            composerBounds(node), height))
                },
                isVisible = { it.isVisibleToUser },
                priority = { node ->
                    LuluVirtualChatSendPolicy.bottomComposerScanPriority(
                        composerBounds(node), height)
                },
            ) { node ->
                if (safeEditable(node)) candidates.add(node)
            }
            // A partial tree is insufficient for deciding which editor
            // receives a potentially external message.
            return if (complete) candidates else emptyList()
        }

        private fun uniqueSearchEditor(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val editors = visibleEditors(root)
            val searches = editors.filter(::searchEditor)
            return searches.singleOrNull()?.takeIf {
                LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                    searches.size, editors.size - searches.size)
            }
        }

        private fun ownedVirtualRoots(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
        ): List<AccessibilityNodeInfo> = service.windowsOnAllDisplays.get(displayId).orEmpty()
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }.mapNotNull { it.root }
            .filter { it.packageName?.toString() == packageName }

        private fun topVirtualAppWindow(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
        ): android.view.accessibility.AccessibilityWindowInfo? =
            service.windowsOnAllDisplays.get(displayId).orEmpty()
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .maxByOrNull { it.layer }
                ?.takeIf { it.root?.packageName?.toString() == packageName }

        /** Requery a zero-child root on the owned window. The default
         * WindowInfo.root lookup may keep returning a cached node from an
         * earlier layout. Clearing only that subtree allows a fresh query
         * without changing focus or discarding the owner's window cache. */
        fun recoverEmptyWeChatRoot(displayId: Int, packageName: String): JSONObject? {
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < 33 || displayId <= 0 ||
                packageName != LuluVirtualChatSendPolicy.WECHAT ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target") return null
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return null
            val before = window.root ?: return null
            if (before.windowId != window.id || before.packageName?.toString() != packageName ||
                before.childCount != 0) return null

            val result = JSONObject().put("rootChildCountBefore", 0).put("windowId", window.id)
            val invalidated = service.clearCachedSubtree(before)
            result.put("cacheInvalidated", invalidated)
            val root = window.getRoot(0)
                ?: return result.put("status", "root_unavailable")
            if (root.windowId != window.id || root.packageName?.toString() != packageName ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                topVirtualAppWindow(service, displayId, packageName)?.id != window.id)
                return result.put("status", "window_changed")
            val children = root.childCount
            return result.put("rootChildCountAfter", children)
                .put("status", if (children > 0) "children_restored" else "still_empty")
        }

        private fun virtualChatEditor(
            node: AccessibilityNodeInfo, packageName: String, height: Int,
        ): Boolean = safeEditable(node) && LuluVirtualChatSendPolicy.chatEditorCandidate(
            node.className?.toString(), node.hintText?.toString()
                ?: node.text?.toString()?.takeIf { node.isShowingHintText }
                ?: node.contentDescription?.toString(),
            node.viewIdResourceName, packageName,
            hasEditableAction = node.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
            },
        ) && LuluVirtualChatSendPolicy.composerInLowerHalf(composerBounds(node), height)

        private fun composerBounds(node: AccessibilityNodeInfo): LuluVirtualChatSendPolicy.ComposerBounds {
            val r = Rect().also(node::getBoundsInScreen)
            return LuluVirtualChatSendPolicy.ComposerBounds(r.left, r.top, r.right, r.bottom)
        }

        /** Mika's descendant-label idea for clickable card containers.
         * Do not traverse private/password nodes or unbounded WebView trees. */
        private fun clickableDescendantLabel(container: AccessibilityNodeInfo): String {
            var inspected = 0
            fun find(node: AccessibilityNodeInfo, depth: Int): String {
                if (depth > 3 || inspected++ > 24 || !node.isVisibleToUser ||
                    node.isPassword) return ""
                if (depth > 0) {
                    val own = node.contentDescription?.toString().orEmpty()
                        .ifBlank { node.text?.toString().orEmpty() }.trim()
                    if (own.isNotBlank()) return own.take(90)
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    val found = find(child, depth + 1)
                    if (found.isNotEmpty()) return found
                }
                return ""
            }
            return find(container, 0)
        }

        private data class VirtualUiNode(
            val node: AccessibilityNodeInfo,
            val ref: String,
            val label: String,
            val resourceId: String,
            val fingerprintPart: String,
            val bounds: Rect,
            val descriptor: JSONObject,
        )

        /** Deterministic inspection of the ACTUAL app window on the separate
         * display. No stored AccessibilityNodeInfo escapes this call. The
         * owner screen, IME and system dialogs never become action targets. */
        private fun virtualUiNodes(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
        ): List<VirtualUiNode> {
            if (displayId <= 0 || packageName.isBlank() ||
                observeDisplay(displayId).packageName != packageName) return emptyList()
            val (width, height) = virtualDimensions(service, displayId) ?: return emptyList()
            val collected = mutableListOf<VirtualUiNode>()
            var visited = 0
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                // Follow Mika: invisible layout wrappers do not hide their visible children.
                // WeChat's real toolbar and editor may be nested much deeper than 25 levels.
                if (depth > 80 || visited++ >= 1600 || node.isPassword) return
                val rect = Rect().also(node::getBoundsInScreen)
                val usable = rect.width() >= 6 && rect.height() >= 6 &&
                    rect.right > 0 && rect.bottom > 0 &&
                    rect.left < width && rect.top < height
                val editable = safeEditable(node)
                val longClickable = node.isLongClickable
                val interactive = node.isClickable || longClickable || node.isScrollable || editable
                if (node.isVisibleToUser && node.isEnabled &&
                    usable && (interactive || node.isSelected) && (collected.size < 64 || editable || node.isSelected ||
                        (node.isClickable && (LuluVirtualCommentPolicy.isSubmitLabel(node.text?.toString().orEmpty()) ||
                            LuluVirtualCommentPolicy.isSubmitLabel(node.contentDescription?.toString().orEmpty()))))) {
                    // Never emit a search box's typed content as a control label.
                    val ownLabel = (if (editable) node.hintText?.toString()
                        ?: node.contentDescription?.toString()
                        else node.contentDescription?.toString()
                            ?: node.text?.toString()).orEmpty().trim()
                    val label = ownLabel.ifBlank {
                        if (node.isClickable && !editable)
                            clickableDescendantLabel(node) else ""
                    }.take(90)
                    val rid = node.viewIdResourceName.orEmpty().substringAfterLast('/').take(70)
                    // Include actual unnamed clickable icons as snapshot evidence.
                    // Tap eligibility remains controlled by LuluVirtualUiPolicy.
                    if (label.isNotBlank() || rid.isNotBlank() || node.isClickable || longClickable || node.isScrollable || editable || node.isSelected) {
                        val ref = "e" + (collected.size + 1)
                        val x = (rect.centerX().coerceIn(0, width - 1) * 1000L /
                            (width - 1).coerceAtLeast(1)).toInt()
                        val y = (rect.centerY().coerceIn(0, height - 1) * 1000L /
                            (height - 1).coerceAtLeast(1)).toInt()
                        val role = node.className?.toString().orEmpty().substringAfterLast('.').take(60)
                        val descriptor = JSONObject()
                            .put("ref", ref).put("name", label).put("role", role)
                            .put("resourceId", rid).put("x", x).put("y", y)
                            .put("clickable", node.isClickable)
                            .put("longClickable", longClickable)
                            .put("editable", editable).put("scrollable", node.isScrollable)
                            .put("selected", node.isSelected).put("checkable", node.isCheckable)
                        val identity = listOf(ref, label, rid, role,
                            rect.flattenToString(), node.isClickable.toString(), longClickable.toString(),
                            node.isEnabled.toString(), node.isFocused.toString(),
                            node.isChecked.toString(), node.isSelected.toString()).joinToString("|")
                        collected.add(VirtualUiNode(node, ref, label, rid, identity, Rect(rect), descriptor))
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
            }
            ownedVirtualRoots(service, displayId, packageName).forEach { visit(it, 0) }
            return collected
        }

        /** A read-only semantic UI reference, bound to the verified target app.
         * Fingerprint changes on node order, geometry, label, state or focus. */
        private fun virtualUiFingerprint(
            displayId: Int, packageName: String, nodes: List<VirtualUiNode>,
        ): String {
            val observed = observeDisplay(displayId)
            if (!observed.connected || observed.packageName != packageName) return ""
            // Mika hashes more than clickable controls. On a scrolling feed,
            // visually identical action buttons can point to a different post:
            // include the actual visible page text in the snapshot identity.
            val parts = nodes.map { it.fingerprintPart } +
                listOf("display:$displayId", "app:$packageName",
                    "page:" + observed.visibleText.take(5_500))
            return LuluVirtualUiPolicy.fingerprint(parts)
        }

        /** Give the character real top-of-conversation text rather than
         * making it guess the recipient from a scaled screenshot. Only this
         * verified virtual app window contributes candidate titles. */
        private fun virtualChatHeaderTexts(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
        ): JSONArray {
            if (!LuluVirtualChatSendPolicy.supports(packageName) ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return JSONArray()
            val (_, height) = virtualDimensions(service, displayId) ?: return JSONArray()
            val labels = linkedSetOf<String>()
            // Mika's ScreenReader carries the actual AccessibilityWindowInfo.title.
            // A WeChat custom toolbar may expose its chat title at the WINDOW
            // level while its TextView is missing from the node tree.
            val topWindow = topVirtualAppWindow(service, displayId, packageName)
            topWindow?.title?.toString()?.takeIf {
                LuluVirtualChatSendPolicy.windowTitleMatches(it, it.trim())
            }?.let(labels::add)
            LuluVirtualA11yTraversal.forEachVisible(
                roots = listOfNotNull(topWindow?.root),
                childCount = { it.childCount },
                childAt = { node, index -> node.getChild(index) },
                isProtected = { it.isPassword },
                isVisible = { it.isVisibleToUser },
            ) { node ->
                val r = Rect().also(node::getBoundsInScreen)
                if (r.top >= 0 && r.bottom <= height * 18 / 100 &&
                    !node.isEditable && r.width() > 0) {
                    listOf(node.text?.toString(), node.contentDescription?.toString())
                        .filterNotNull().map { it.trim() }
                        .filter { it.length in 1..80 && !it.contains('\n') }
                        .forEach { labels.add(it) }
                }
            }
            return JSONArray().apply { labels.take(12).forEach { put(it) } }
        }

        fun virtualUiSnapshot(displayId: Int, packageName: String): JSONObject {
            val service = instance ?: return JSONObject()
            val nodes = virtualUiNodes(service, displayId, packageName)
            // A verified app root can expose readable composer text even when
            // WebView/custom icon buttons have no accessible name or view ID.
            // Keep a read-only snapshot token with [] controls rather than
            // misreporting the service as disconnected.
            val fingerprint = virtualUiFingerprint(displayId, packageName, nodes)
            if (fingerprint.isBlank()) return JSONObject()
            val elements = JSONArray()
            nodes.forEach { elements.put(it.descriptor) }
            return JSONObject()
                .put("fingerprint", fingerprint)
                .put("elements", elements)
                .put("chatHeaderTexts", virtualChatHeaderTexts(service, displayId, packageName))
                .apply {
                    if (packageName == LuluVirtualChatSendPolicy.WECHAT && nodes.isEmpty())
                        put("chatInputDiagnostics", virtualChatInputDiagnostics(displayId, packageName))
                }
        }

        fun virtualNavigationPageKey(displayId: Int, packageName: String): String {
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target") return ""
            val inventory = virtualUiSnapshot(displayId, packageName)
            if (inventory.optString("fingerprint").isBlank()) return ""
            return LuluVirtualNavigation.pageKey(packageName, inventory.optJSONArray("elements"))
        }

        /** PhoneGo's ACTION_SCROLL_FORWARD/BACKWARD idea with stricter Lulu
         * ownership, current snapshot and exact selected node checks. This
         * performs one action on the intended container, not the first list. */
        fun scrollVirtualElement(displayId: Int, packageName: String, expectedFingerprint: String,
            elementRef: String, forward: Boolean, authorized: () -> Boolean): JSONObject {
            fun result(accepted: Boolean, code: String, attempted: Boolean = false) = JSONObject()
                .put("accepted", accepted).put("actionMethod", "accessibility_exact_container_scroll")
                .put("errorCode", code).put("dispatchAttempted", attempted)
                .put("taskCompleted", false)
            val service = instance ?: return result(false, "accessibility_disconnected")
            if (!authorized() || displayId <= 0 ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return result(false, "scroll_target_unverified")
            val nodes = virtualUiNodes(service, displayId, packageName)
            if (expectedFingerprint.isBlank() ||
                virtualUiFingerprint(displayId, packageName, nodes) != expectedFingerprint)
                return result(false, "virtual_snapshot_expired")
            val target = nodes.singleOrNull { it.ref == elementRef } ?: return result(false, "scroll_target_missing")
            val node = target.node
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || !node.isScrollable ||
                node.isPassword || node.windowId != topVirtualAppWindow(service, displayId, packageName)?.id ||
                node.packageName?.toString() != packageName || node.actionList.none { it.id == action } ||
                !authorized() || virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return result(false, "scroll_action_unavailable")
            val accepted = runCatching { node.performAction(action) }.getOrElse {
                return result(false, "scroll_dispatch_unknown", true)
            }
            return result(accepted, if (accepted) "" else "scroll_action_rejected", true)
        }

        /** Direct node-bound input, instead of rediscovering keyboard coordinates.
         * Never select the first editor in a multi-editor page. A failed focus
         * or write returns evidence without falling back to typing elsewhere. */
        suspend fun typeVirtualElement(displayId: Int, packageName: String, expectedFingerprint: String,
            elementRef: String, text: String, authorized: () -> Boolean): JSONObject {
            fun denied(code: String) = JSONObject().put("accepted", false)
                .put("inputTextReadbackVerified", false).put("errorCode", code)
                .put("taskCompleted", false).put("actionMethod", "accessibility_exact_editor_set_text")
            val service = instance ?: return denied("accessibility_disconnected")
            if (!authorized() || displayId <= 0 || text.isBlank() ||
                text.length > LuluVirtualTextInputPolicy.MAX_TEXT_CHARS ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return denied("virtual_input_target_unverified")
            val nodes = virtualUiNodes(service, displayId, packageName)
            if (expectedFingerprint.isBlank() ||
                virtualUiFingerprint(displayId, packageName, nodes) != expectedFingerprint)
                return denied("virtual_snapshot_expired")
            val field = nodes.singleOrNull { it.ref == elementRef }?.node
                ?: return denied("virtual_input_focused_editor_missing")
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return denied("virtual_input_target_unverified")
            val identity = virtualChatWindowIdentity(displayId, packageName)
            if (!field.refresh() || !safeEditable(field) || protectedEditor(field) ||
                field.windowId != window.id || field.packageName?.toString() != packageName)
                return denied("virtual_input_target_unverified")
            if (!field.isFocused) {
                if (requestVisualEditorFocus(displayId, packageName, field, identity, authorized)) {
                    // Focus and the IME layout update asynchronously.
                    for (attempt in 0 until 5) {
                        if (!authorized() || virtualChatWindowIdentity(displayId, packageName) != identity)
                            return denied("virtual_input_target_unverified")
                        if (!field.refresh() || field.isFocused) break
                        kotlinx.coroutines.delay(100)
                    }
                }
            }
            val exactWechatComposer = packageName == LuluVirtualChatSendPolicy.WECHAT &&
                virtualDimensions(service, displayId)?.second?.let { virtualChatEditor(field, packageName, it) } == true
            if (virtualChatWindowIdentity(displayId, packageName) != identity || identity.isBlank())
                return denied("virtual_input_target_unverified")
            return typeVerifiedVirtualEditor(
                displayId, packageName, field, text, authorized, requireFocus = !exactWechatComposer)
                ?.apply {
                    if (optString("inputMethod") != "accessibility_input_connection")
                        put("inputMethod", "exact_editor_ref_accessibility")
                }
                ?: denied("virtual_input_focused_editor_missing")
        }

        /** Mika ClickFallback.pickTarget adapted for a single safe FIRST tap.
         * This only selects a candidate: execute still compares fresh tree and
         * uses one ACTION_CLICK; never repeats a possibly successful tap. */
        fun safeVirtualTapTarget(
            displayId: Int, packageName: String, x: Int, y: Int,
        ): JSONObject {
            val service = instance ?: return JSONObject()
            val dimensions = virtualDimensions(service, displayId) ?: return JSONObject()
            if (x !in 0..1000 || y !in 0..1000) return JSONObject()
            val nodes = virtualUiNodes(service, displayId, packageName)
            val fingerprint = virtualUiFingerprint(displayId, packageName, nodes)
            if (fingerprint.isBlank()) return JSONObject()
            val px = ((dimensions.first - 1L) * x / 1000L).toInt()
            val py = ((dimensions.second - 1L) * y / 1000L).toInt()
            val candidate = LuluMikaClickFallback.pickTarget(
                px, py, dimensions.first, dimensions.second, nodes.filter { it.node.isClickable }.map { node ->
                    LuluMikaClickFallback.Candidate(
                        item = node.ref,
                        left = node.bounds.left.coerceAtLeast(0),
                        top = node.bounds.top.coerceAtLeast(0),
                        right = node.bounds.right.coerceAtMost(dimensions.first),
                        bottom = node.bounds.bottom.coerceAtMost(dimensions.second),
                        label = node.label,
                        resourceId = node.resourceId,
                        scrollable = node.node.isScrollable,
                        webView = node.node.className?.toString()
                            ?.contains("WebView", ignoreCase = true) == true,
                    )
                }
            )
            return if (candidate.isNullOrBlank()) JSONObject()
                else JSONObject().put("elementRef", candidate)
                    .put("fingerprint", fingerprint)
        }

        /** Click by verified snapshot reference only. No coordinate guessing,
         * repeated click fallback, or untrusted off-display IME clicks. */
        fun tapVirtualUiElement(
            displayId: Int, packageName: String, expectedFingerprint: String,
            elementRef: String, shoppingAllowed: Boolean = false,
            ordinaryInteractionAllowed: Boolean = false, longPress: Boolean = false,
        ): Boolean {
            val service = instance ?: return false
            val nodes = virtualUiNodes(service, displayId, packageName)
            if (nodes.isEmpty() ||
                virtualUiFingerprint(displayId, packageName, nodes) != expectedFingerprint)
                return false
            val chosen = nodes.singleOrNull { it.ref == elementRef } ?: return false
            val node = chosen.node
            if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled ||
                (if (longPress) !node.isLongClickable else !node.isClickable) || node.isPassword) return false
            // A clickable container may have an empty name but dangerous child
            // labels; inspect its descendants before any irreversible tap.
            val content = StringBuilder()
            var visited = 0
            fun labels(n: AccessibilityNodeInfo, depth: Int) {
                if (visited++ >= 55 || depth > 7) return
                if (n.isPassword) { content.append(" password "); return }
                if (safeEditable(n)) {
                    content.append('\n').append(n.hintText?.toString().orEmpty().take(100))
                    return // entered draft prose is not a permission command
                }
                content.append('\n').append(n.text?.toString().orEmpty().take(100))
                content.append('\n').append(n.contentDescription?.toString().orEmpty().take(100))
                for (i in 0 until n.childCount) n.getChild(i)?.let { labels(it, depth + 1) }
            }
            labels(node, 0)
            val root = topVirtualAppWindow(service, displayId, packageName)?.root ?: return false
            if (node.windowId != root.windowId ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return false
            val exactLabel = node.contentDescription?.toString().orEmpty()
                .ifBlank { node.text?.toString().orEmpty() }.ifBlank { chosen.label }.trim()
            // "发消息" on a profile opens a conversation. A live composer on
            // the same page means the label can instead be a submit button.
            val commentEntry = LuluVirtualCommentPolicy.isReadOnlyEntry(exactLabel,
                visibleEditors(root).any { !searchEditor(it) })
            val namedNavigation = (commentEntry || when (packageName) {
                LuluVirtualChatSendPolicy.DOUYIN ->
                    LuluVirtualChatSendPolicy.isDouyinChatEntry(exactLabel)
                LuluVirtualChatSendPolicy.WECHAT ->
                    LuluWeChatMomentsPolicy.isNavigation(exactLabel)
                else -> false
            } && visibleEditors(root).isEmpty()) &&
                content.lineSequence().none { it.trim() in setOf("password", "支付", "付款", "转账", "删除") }
            if (!namedNavigation && !LuluVirtualUiPolicy.mayClick(
                    chosen.label, chosen.resourceId, content.toString(),
                    shoppingAllowed = shoppingAllowed,
                    ordinaryInteractionAllowed = ordinaryInteractionAllowed,
                )) return false
            return node.performAction(if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK
                else AccessibilityNodeInfo.ACTION_CLICK)
        }

        /** Already typed draft + explicit live editor/button refs. No generic
         * coordinate submission, IME click, automatic retype or second send. */
        suspend fun publishVirtualComment(
            displayId: Int, packageName: String, expectedFingerprint: String,
            editorRef: String, buttonRef: String, text: String, contextText: String,
            stillAuthorized: () -> Boolean, onDispatch: () -> Unit,
        ): JSONObject {
            fun denied(code: String) = JSONObject().put("accepted", false)
                .put("commentPublishAttempted", false).put("commentAppeared", false)
                .put("commentDeliveryVerified", false).put("errorCode", code)
            val service = instance ?: return denied("accessibility_disconnected")
            if (displayId <= 0 || packageName.isBlank() || !stillAuthorized() ||
                contextText.isBlank() || contextText == text)
                return denied("comment_window_unverified")
            val dimensions = virtualDimensions(service, displayId)
                ?: return denied("comment_display_unverified")
            fun box(node: AccessibilityNodeInfo) = composerBounds(node).let {
                LuluVirtualCommentPolicy.Box(it.left, it.top, it.right, it.bottom)
            }
            val originalWindow = topVirtualAppWindow(service, displayId, packageName)?.id
                ?: return denied("comment_window_unverified")
            data class Page(val root: AccessibilityNodeInfo, val nodes: List<VirtualUiNode>,
                val complete: Boolean, val contextMatches: Boolean, val occurrences: Int)
            fun page(): Page? {
                if (!stillAuthorized() ||
                    virtualWindowStatus(displayId, packageName).optString("kind") != "target") return null
                val window = topVirtualAppWindow(service, displayId, packageName)
                    ?.takeIf { it.id == originalWindow } ?: return null
                val root = window.root ?: return null
                var contextMatches = false
                val occurrences = mutableSetOf<String>()
                val complete = LuluVirtualA11yTraversal.forEachVisible(
                    roots = listOf(root), childCount = { it.childCount },
                    childAt = { node, i -> node.getChild(i) }, isProtected = { it.isPassword },
                    isVisible = { it.isVisibleToUser },
                ) { node ->
                    // The draft cannot prove the target post or its own publication.
                    var ancestor: AccessibilityNodeInfo? = node
                    var insideEditor = false
                    for (level in 0..80) {
                        val current = ancestor ?: break
                        if (safeEditable(current)) { insideEditor = true; break }
                        ancestor = current.parent
                    }
                    if (!insideEditor && !node.isShowingHintText) {
                        val label = node.text?.toString().orEmpty().trim()
                        if (label.contains(contextText)) contextMatches = true
                        if (label == text) occurrences += composerBounds(node).toString()
                    }
                }
                return Page(root, virtualUiNodes(service, displayId, packageName),
                    complete, contextMatches, occurrences.size)
            }
            var lastError = "comment_target_unverified"
            fun resolve(p: Page): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? {
                val editor = p.nodes.singleOrNull { it.ref == editorRef }?.node
                val button = p.nodes.singleOrNull { it.ref == buttonRef }?.node
                val label = button?.contentDescription?.toString().orEmpty()
                    .ifBlank { button?.text?.toString().orEmpty() }
                    .ifBlank { button?.let(::clickableDescendantLabel).orEmpty() }
                val error = LuluVirtualCommentPolicy.rejection(LuluVirtualCommentPolicy.Evidence(
                    snapshotCurrent = virtualUiFingerprint(displayId, packageName, p.nodes) == expectedFingerprint,
                    ownedWindow = p.root.windowId == originalWindow && stillAuthorized(),
                    scanComplete = p.complete, contextMatches = p.contextMatches,
                    editorVerified = editor != null && safeEditable(editor) && editor.windowId == originalWindow &&
                        LuluVirtualCommentPolicy.isCommentEditor(editor.hintText?.toString()
                            ?: editor.contentDescription?.toString(), editor.viewIdResourceName),
                    draftMatches = editor != null && !editor.isShowingHintText && editor.text?.toString() == text,
                    buttonVerified = button != null && button != editor && button.windowId == originalWindow &&
                        button.isVisibleToUser && button.isEnabled && button.isClickable &&
                        !button.isPassword && !safeEditable(button) && LuluVirtualCommentPolicy.isSubmitLabel(label) &&
                        editor != null && LuluVirtualCommentPolicy.besideEditor(
                            box(editor), box(button), dimensions.first, dimensions.second),
                ))
                if (error != null) { lastError = error; return null }
                return checkNotNull(editor) to checkNotNull(button)
            }
            val before = page() ?: return denied("comment_window_unverified")
            val target = resolve(before) ?: return denied(lastError)
            // Refresh and resolve once more before crossing the outward boundary.
            if (!target.first.refresh() || !target.second.refresh()) return denied("comment_target_changed")
            val dispatchPage = page() ?: return denied("comment_window_unverified")
            val (_, button) = resolve(dispatchPage) ?: return denied(lastError)
            if (!stillAuthorized()) return denied("comment_authorization_revoked")
            // Even false/throw may have crossed the dispatch boundary. Never retry.
            val dispatch = LuluVirtualCommentPolicy.dispatchOnce(
                recheck = {
                    if (!stillAuthorized() || virtualDimensions(service, displayId) != dimensions ||
                        virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                        topVirtualAppWindow(service, displayId, packageName)?.id != originalWindow)
                        "comment_window_changed" else null
                }, markAttempt = onDispatch,
                click = { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) },
            )
            if (!dispatch.attempted) return denied(dispatch.error)
            val clicked = dispatch.clicked
            var appeared = false
            repeat(5) {
                if (!appeared) {
                    kotlinx.coroutines.delay(120)
                    val after = page()
                    if (after != null && after.complete) {
                        val draftStillPresent = after.nodes.any { safeEditable(it.node) &&
                            !it.node.isShowingHintText && it.node.text?.toString() == text }
                        appeared = LuluVirtualCommentPolicy.appeared(dispatchPage.occurrences,
                            after.occurrences, after.contextMatches, !draftStillPresent)
                    }
                }
            }
            return JSONObject().put("accepted", clicked).put("commentPublishAttempted", true)
                .put("commentPublishClicked", clicked).put("commentDraftVerified", true)
                .put("commentAppeared", appeared).put("commentDeliveryVerified", false)
                .put("taskCompleted", false).put("actionMethod", "verified_comment_accessibility_click")
                .put("errorCode", if (appeared) "" else "comment_result_unverified")
        }

        /**
         * Window-only identity for OCR verification on real independent displays.
         * Unlike virtualNavigationFingerprint, this must NEVER traverse the
         * target app's accessibility tree. When HyperOS provides a valid window
         * and real pixels but zero children, tying the screenshot verifier to a
         * tree fingerprint would disable the only remaining evidence channel.
         * App changes still invalidate the identity, and OCR checks a fresh
         * EXACT chat title on the same capture before any external send.
         */
        fun virtualChatWindowIdentity(displayId: Int, packageName: String): String {
            val service = instance ?: return ""
            if (displayId <= 0 ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target") return ""
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return ""
            val root = window.root ?: return ""
            if (root.packageName?.toString() != packageName) return ""
            return LuluVirtualUiPolicy.fingerprint(listOf(
                "display:$displayId", "window:${window.id}",
                "package:$packageName", "type:${window.type}",
                "root:${root.className}",
            ))
        }

        /** Read structural evidence without conversation previews, tickers or
         * other changing page prose that could look like successful navigation. */
        fun virtualNavigationFingerprint(displayId: Int, packageName: String): String {
            val service = instance ?: return ""
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target") return ""
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return ""
            val root = window.root ?: return ""
            val parts = mutableListOf(window.id.toString(), window.title?.toString().orEmpty())
            if (!forEachVirtualNode(root) { node ->
                    if (node.isClickable || node.isSelected || node.isEditable) {
                        val r = Rect().also(node::getBoundsInScreen)
                        parts += listOf(node.className, node.viewIdResourceName, r.flattenToString(),
                            node.isSelected, node.isChecked, node.isEditable,
                            if (node.isEditable) "" else LuluVirtualNavigation.label(
                                node.contentDescription?.toString() ?: node.text?.toString()).take(60)).joinToString("|")
                    }
                }) return ""
            return LuluVirtualUiPolicy.fingerprint(parts)
        }

        private data class VisibleNavigationTarget(
            val label: AccessibilityNodeInfo, val node: AccessibilityNodeInfo?,
            val hit: Rect, val bounds: Rect, val allowTouch: Boolean,
        )

        // A row's displayed name may be a non-clickable TextView. Walk to its
        // nearest clickable ancestor, preserving the actual name and hit point.
        private fun visibleNavigationTargets(
            root: AccessibilityNodeInfo, packageName: String, targetLabel: String, width: Int, height: Int,
        ): Pair<Boolean, List<VisibleNavigationTarget>> {
            val matches = linkedMapOf<Any, VisibleNavigationTarget>()
            val douyinEntry = packageName == LuluVirtualChatSendPolicy.DOUYIN &&
                LuluVirtualChatSendPolicy.isDouyinChatEntry(targetLabel) && visibleEditors(root).isEmpty()
            val momentsEntry = packageName == LuluVirtualChatSendPolicy.WECHAT &&
                LuluWeChatMomentsPolicy.isNavigation(targetLabel)
            val commentEntry = LuluVirtualCommentPolicy.isReadOnlyEntry(targetLabel,
                visibleEditors(root).any { !searchEditor(it) })
            val namedEntry = douyinEntry || momentsEntry || commentEntry
            if (!namedEntry && LuluMikaClickFallback.mayBeOutward(targetLabel, null))
                return true to emptyList()
            val complete = forEachVirtualNode(root) { label ->
                if (label.isEditable || label.isPassword || !label.isEnabled ||
                    listOf(label.text, label.contentDescription).none {
                        LuluVirtualNavigation.label(it?.toString()) == targetLabel
                    }) return@forEachVirtualNode
                val hit = Rect().also(label::getBoundsInScreen)
                if (hit.width() <= 0 || hit.height() !in 1..(height / 6) ||
                    hit.centerX() !in 0 until width || hit.centerY() !in 0 until height) return@forEachVirtualNode
                var current: AccessibilityNodeInfo? = label
                var foundClickable = false
                for (level in 0..12) {
                    val node = current ?: break
                    if (node == root) break
                    if (node.windowId != root.windowId || node.isPassword) return@forEachVirtualNode
                    if (node.isClickable && node.isVisibleToUser && node.isEnabled) {
                        foundClickable = true
                        val bounds = Rect().also(node::getBoundsInScreen)
                        val ownLabel = node.contentDescription?.toString().orEmpty()
                            .ifBlank { node.text?.toString().orEmpty() }
                        val safe = !LuluMikaClickFallback.mayBeOutward(ownLabel, node.viewIdResourceName)
                        val namedControl = namedEntry && (ownLabel.isBlank() ||
                            LuluVirtualNavigation.label(ownLabel) == targetLabel)
                        if (!node.isCheckable && !node.isEditable && !node.isScrollable &&
                            bounds.width() > 0 && bounds.height() in 1..(height / 4) &&
                            bounds.contains(hit.centerX(), hit.centerY()) && (safe || namedControl)) {
                            matches.putIfAbsent(node, VisibleNavigationTarget(
                                label, node, hit, bounds, allowTouch = safe && !douyinEntry))
                        }
                        break
                    }
                    current = node.parent
                }
                if (!foundClickable && (current == root || current == null) && !douyinEntry &&
                    !LuluMikaClickFallback.mayBeOutward(targetLabel, label.viewIdResourceName)) {
                    matches.putIfAbsent(hit, VisibleNavigationTarget(label, null, hit, hit, allowTouch = true))
                }
            }
            return complete to matches.values.toList()
        }

        suspend fun navigateVirtualVisibleLabel(
            displayId: Int, packageName: String, label: String, stillAuthorized: () -> Boolean,
        ): JSONObject {
            fun receipt(code: String) = JSONObject().put("accepted", false).put("errorCode", code)
            val service = instance ?: return receipt("accessibility_disconnected")
            val (width, height) = virtualDimensions(service, displayId)
                ?: return receipt("navigation_display_unavailable")
            fun resolve(): Pair<String, VisibleNavigationTarget?> {
                if (virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                    return "navigation_window_unverified" to null
                val root = topVirtualAppWindow(service, displayId, packageName)?.root
                    ?: return "navigation_window_unverified" to null
                val (complete, candidates) = visibleNavigationTargets(root, packageName, label, width, height)
                if (!complete) return "navigation_tree_incomplete" to null
                return LuluVirtualNavigation.resolution(candidates.size).code to candidates.singleOrNull()
            }
            val (error, found) = resolve()
            val target = found ?: return receipt(error)
            if (!stillAuthorized() || !target.label.refresh() || !target.label.isVisibleToUser ||
                Rect().also(target.label::getBoundsInScreen) != target.hit ||
                listOf(target.label.text, target.label.contentDescription).none {
                    LuluVirtualNavigation.label(it?.toString()) == label
                } || virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return receipt("navigation_target_changed")
            val node = target.node
            if (node != null) {
                if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || !node.isClickable ||
                    Rect().also(node::getBoundsInScreen) != target.bounds)
                    return receipt("navigation_target_changed")
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return JSONObject()
                    .put("accepted", true).put("actionMethod", "visible_label_accessibility_click")
            }
            // Recheck the exact hit for custom-drawn labels, or once after a
            // rejected node click. Never repeat a platform-accepted click.
            val (_, fresh) = resolve()
            val sameTarget = fresh != null && fresh.node == node && fresh.label == target.label &&
                fresh.bounds == target.bounds && fresh.hit == target.hit
            if (!stillAuthorized() ||
                !LuluVirtualNavigation.allowsTouchFallback(
                    nodeRejectedOrUnavailable = true, sameTarget = sameTarget, navigationOnly = target.allowTouch) ||
                isSensitiveVirtualTap(displayId, packageName,
                    target.hit.centerX() * 1000 / (width - 1).coerceAtLeast(1),
                    target.hit.centerY() * 1000 / (height - 1).coerceAtLeast(1)))
                return receipt("navigation_click_rejected")
                    .put("actionMethod", if (node == null) "visible_label_virtual_touch"
                        else "visible_label_accessibility_click")
            return tapVirtualDisplay(displayId, packageName,
                target.hit.centerX() * 1000 / (width - 1).coerceAtLeast(1),
                target.hit.centerY() * 1000 / (height - 1).coerceAtLeast(1), stillAuthorized,
            ).put("actionMethod", "visible_label_virtual_touch")
        }

        private fun snapshotRoot(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
            fingerprint: String,
        ): AccessibilityNodeInfo? {
            if (fingerprint.isBlank() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                virtualUiSnapshot(displayId, packageName).optString("fingerprint") != fingerprint)
                return null
            return topVirtualAppWindow(service, displayId, packageName)?.root
        }

        fun openVirtualWeChatMomentsComposer(
            displayId: Int, fingerprint: String, elementRef: String, stillAuthorized: () -> Boolean,
        ): Boolean {
            val service = instance ?: return false
            val app = LuluVirtualChatSendPolicy.WECHAT
            val root = snapshotRoot(service, displayId, app, fingerprint) ?: return false
            val (width, height) = virtualDimensions(service, displayId) ?: return false
            val nodes = virtualUiNodes(service, displayId, app)
            if (virtualUiFingerprint(displayId, app, nodes) != fingerprint) return false
            val camera = nodes.singleOrNull { it.ref == elementRef } ?: return false
            if (camera.node.windowId != root.windowId || !camera.node.isLongClickable ||
                !LuluWeChatMomentsPolicy.isCameraControl(composerBounds(camera.node), width, height, camera.label))
                return false
            var hasFeedTitle = LuluWeChatMomentsPolicy.isFeedTitle(
                topVirtualAppWindow(service, displayId, app)?.title?.toString().orEmpty())
            val complete = forEachVirtualNode(root) { node ->
                if (LuluWeChatMomentsPolicy.isTopToolbar(composerBounds(node), height) &&
                    listOf(node.text, node.contentDescription).any {
                        LuluWeChatMomentsPolicy.isFeedTitle(it?.toString().orEmpty())
                    }) hasFeedTitle = true
            }
            val eligible = nodes.filter {
                it.node.windowId == root.windowId && it.node.isLongClickable &&
                    LuluWeChatMomentsPolicy.isCameraControl(composerBounds(it.node), width, height, it.label)
            }
            if (!complete || !hasFeedTitle || eligible.size != 1 || !stillAuthorized() ||
                !camera.node.refresh() || !camera.node.isVisibleToUser || !camera.node.isLongClickable ||
                !camera.node.isEnabled || camera.node.isPassword ||
                snapshotRoot(service, displayId, app, fingerprint)?.windowId != root.windowId)
                return false
            return camera.node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        }

        private fun forEachVirtualNode(
            root: AccessibilityNodeInfo, inspect: (AccessibilityNodeInfo) -> Unit,
        ): Boolean = LuluVirtualA11yTraversal.forEachVisible(
            roots = listOf(root), childCount = { it.childCount },
            childAt = { node, index -> node.getChild(index) },
            isProtected = { it.isPassword }, isVisible = { it.isVisibleToUser }, inspect = inspect,
        )

        private data class MomentsComposer(
            val windowId: Int, val editor: AccessibilityNodeInfo, val publish: AccessibilityNodeInfo,
        )

        private fun momentsComposer(root: AccessibilityNodeInfo, width: Int, height: Int): MomentsComposer? {
            val cancel = mutableListOf<AccessibilityNodeInfo>()
            val publish = mutableListOf<AccessibilityNodeInfo>()
            val editors = mutableListOf<AccessibilityNodeInfo>()
            if (!forEachVirtualNode(root) { node ->
                    val bounds = composerBounds(node)
                    if (LuluWeChatMomentsPolicy.isTopToolbar(bounds, height) && node.isClickable) {
                        val labels = listOf(node.text, node.contentDescription, clickableDescendantLabel(node))
                        if (labels.any { LuluWeChatMomentsPolicy.isCancel(it?.toString().orEmpty()) })
                            cancel.add(node)
                        if (labels.any { LuluWeChatMomentsPolicy.isPublish(it?.toString().orEmpty()) })
                            publish.add(node)
                    }
                    if (safeEditable(node)) editors.add(node)
                }) return null
            val left = cancel.distinctBy(::composerBounds).singleOrNull() ?: return null
            val right = publish.distinctBy(::composerBounds).singleOrNull() ?: return null
            val toolbar = composerBounds(right)
            if (!LuluWeChatMomentsPolicy.composerToolbar(composerBounds(left), toolbar, width, height))
                return null
            val editor = editors.distinctBy(::composerBounds).singleOrNull() ?: return null
            if (!LuluWeChatMomentsPolicy.composerEditor(
                    composerBounds(editor), toolbar, width, height,
                    editor.hintText?.toString(), editor.viewIdResourceName,
                )) return null
            return MomentsComposer(root.windowId, editor, right)
        }

        fun virtualWeChatMomentsComposerVisible(displayId: Int): Boolean {
            val service = instance ?: return false
            val app = LuluVirtualChatSendPolicy.WECHAT
            if (virtualWindowStatus(displayId, app).optString("kind") != "target") return false
            val (width, height) = virtualDimensions(service, displayId) ?: return false
            val root = topVirtualAppWindow(service, displayId, app)?.root ?: return false
            return momentsComposer(root, width, height) != null
        }

        fun publishVirtualWeChatMoment(
            displayId: Int, fingerprint: String, text: String, stillAuthorized: () -> Boolean,
        ): JSONObject {
            val result = JSONObject().put("accepted", false).put("momentPublishAttempted", false)
            val service = instance ?: return result.put("errorCode", "accessibility_disconnected")
            val app = LuluVirtualChatSendPolicy.WECHAT
            val (width, height) = virtualDimensions(service, displayId)
                ?: return result.put("errorCode", "moments_display_unavailable")
            val root = snapshotRoot(service, displayId, app, fingerprint)
                ?: return result.put("errorCode", "moments_snapshot_expired")
            val composer = momentsComposer(root, width, height)
                ?: return result.put("errorCode", "moments_composer_unverified")
            if (!stillAuthorized() || !composer.editor.refresh() || !safeEditable(composer.editor))
                return result.put("errorCode", "moments_editor_unavailable")
            val input = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (!composer.editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
                return result.put("errorCode", "moments_input_rejected")
            val after = topVirtualAppWindow(service, displayId, app)?.root
                ?.let { momentsComposer(it, width, height) }
            if (after == null || after.windowId != composer.windowId ||
                after.editor != composer.editor || after.editor.isShowingHintText ||
                after.editor.text?.toString() != text)
                return result.put("errorCode", "moments_input_unverified")
            result.put("momentInputReadbackVerified", true)
            if (!stillAuthorized() || virtualWindowStatus(displayId, app).optString("kind") != "target" ||
                !after.publish.refresh() || !after.publish.isVisibleToUser || !after.publish.isEnabled ||
                !after.publish.isClickable || after.publish.isPassword)
                return result.put("errorCode", "moments_publish_control_unverified")
            result.put("momentPublishAttempted", true)
            val clicked = runCatching {
                after.publish.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            return result.put("accepted", clicked).put("momentPublishClicked", clicked)
                .put("errorCode", if (clicked) "" else "moments_publish_click_unverified")
        }

        /** Exact live chat-header verification on the owned virtual display.
         * Header evidence is not inferred from the model's screenshot description. */
        private fun virtualChatHeaderMatches(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
            recipient: String, height: Int,
        ): Boolean {
            val width = virtualDimensions(service, displayId)?.first ?: return false
            // Inspect only the top verified WeChat application window. Never
            // read a covered/older chat behind another same-package window.
            val topWindow = topVirtualAppWindow(service, displayId, packageName) ?: return false
            if (LuluVirtualChatSendPolicy.windowTitleMatches(
                    topWindow.title?.toString(), recipient)) return true
            val titleBounds = mutableListOf<LuluVirtualChatSendPolicy.ComposerBounds>()
            val complete = LuluVirtualA11yTraversal.forEachVisible(
                roots = listOfNotNull(topWindow.root),
                childCount = { it.childCount },
                childAt = { node, index -> node.getChild(index) },
                isProtected = { node ->
                    node.isPassword || (node.isScrollable && node.isVisibleToUser &&
                        Rect().also(node::getBoundsInScreen).top >= height * 14 / 100)
                },
                isVisible = { it.isVisibleToUser },
            ) { node ->
                val bounds = Rect().also(node::getBoundsInScreen)
                // Keep actual title inside the top toolbar, never chat history.
                if (bounds.top >= 0 && bounds.centerY() <= height * 14 / 100 &&
                    bounds.bottom <= height * 18 / 100 &&
                    bounds.width() in 1..width &&
                    bounds.height() in 1..(height / 6).coerceAtLeast(1) &&
                    !node.isEditable && LuluVirtualChatSendPolicy.headerMatches(
                        node.text?.toString(), node.contentDescription?.toString(), recipient))
                    titleBounds.add(LuluVirtualChatSendPolicy.ComposerBounds(
                        bounds.left, bounds.top, bounds.right, bounds.bottom))
            }
            // Nested title wrappers are the same physical label; two different
            // visible header positions must remain ambiguous (no send).
            return complete && LuluVirtualChatSendPolicy.uniqueHeaderTitle(titleBounds, height)
        }

        /**
         * When WeChat renders the name but omits its accessibility text,
         * verify fresh pixels from this independently owned display with
         * offline OCR. Never trust the model's screenshot claim for sending.
         */
        private suspend fun verifiedChatHeader(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
            recipient: String, height: Int, forceFresh: Boolean = false,
            frameSource: suspend () -> Bitmap? = { null },
        ): Boolean = virtualChatHeaderMatches(
            service, displayId, packageName, recipient, height
        ) || LuluVirtualChatTitleOcr.matches(
            displayId, packageName, recipient, forceFresh = forceFresh, frameSource = frameSource)

        /** WeChat voice-composer recovery is a deliberately narrow navigation
         * action chosen by the role. It never types or clicks a send control.
         * A real press-to-talk element AND a unique small toggle immediately
         * left of it must be witnessed on this exact virtual display. */
        suspend fun switchVirtualChatToText(
            displayId: Int, packageName: String, recipient: String,
            expectedFingerprint: String,
            frameSource: suspend () -> Bitmap? = { null },
            stillAuthorized: () -> Boolean,
        ): JSONObject {
            fun result(accepted: Boolean, code: String, detail: String,
                clicked: Boolean = false, ready: Boolean = false): JSONObject =
                JSONObject().put("accepted", accepted)
                    .put("actionMethod", "wechat_voice_to_text_accessibility_node")
                    .put("errorCode", code)
                    .put("inputModeSwitchClicked", clicked)
                    .put("inputModeTextVerified", ready)
                    .put("taskCompleted", false).put("verification", detail)
            if (packageName != LuluVirtualChatSendPolicy.WECHAT ||
                !LuluVirtualChatSendPolicy.validRecipient(recipient))
                return result(false, "chat_target_invalid", "未选定合法的微信收件人")
            val service = instance ?: return result(false, "accessibility_disconnected",
                "无障碍服务没有连接")
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return result(false, "chat_window_unverified",
                    "没有核实此后台屏上的微信窗口，不操作")
            if (expectedFingerprint.isBlank())
                return result(false, "chat_snapshot_expired", "缺少已授权后台会话的观察快照")
            val dimensions = virtualDimensions(service, displayId)
                ?: return result(false, "chat_display_unavailable", "后台屏实际尺寸不可用")
            if (!verifiedChatHeader(service, displayId, packageName,
                    recipient, dimensions.second, frameSource = frameSource))
                return result(false, "chat_recipient_unverified",
                    "微信顶部没有找到与收件人一致的可验证标题，未切换也未发送")
                    .put("observedChatHeaderTexts",
                        virtualChatHeaderTexts(service, displayId, packageName))
            val root = topVirtualAppWindow(service, displayId, packageName)?.root
                ?: return result(false, "chat_window_unverified", "微信会话窗口已变化")
            if (chatComposerEditors(root, packageName, dimensions.second)
                    .any { virtualChatEditor(it, packageName, dimensions.second) }) {
                return result(true, "", "当前会话已经有可输入文字的编辑框，未重复切换",
                    ready = true)
            }
            val buttons = mutableListOf<AccessibilityNodeInfo>()
            val controls = mutableListOf<LuluVirtualChatSendPolicy.ComposerControl>()
            val voiceRegions = mutableListOf<LuluVirtualChatSendPolicy.ComposerBounds>()
            var textComposerHint = false
            val scanComplete = LuluVirtualA11yTraversal.forEachVisible(
                roots = listOf(root),
                childCount = { it.childCount },
                childAt = { node, index -> node.getChild(index) },
                isProtected = { node ->
                    node.isPassword || LuluVirtualChatSendPolicy.isConversationTranscript(
                        node.isScrollable, node.isVisibleToUser,
                        composerBounds(node), dimensions.second)
                },
                isVisible = { it.isVisibleToUser },
                priority = { node ->
                    LuluVirtualChatSendPolicy.bottomComposerScanPriority(
                        composerBounds(node), dimensions.second)
                },
            ) { node ->
                val rect = Rect().also(node::getBoundsInScreen)
                if (node.isEnabled && rect.width() > 0 && rect.height() > 0) {
                    val text = node.text?.toString().orEmpty()
                    val description = node.contentDescription?.toString().orEmpty()
                    val label = description.ifBlank { text }
                    if (rect.centerY() in (dimensions.second * 4 / 5) until dimensions.second &&
                        listOf(node.hintText?.toString(), text, description).any(LuluVirtualChatSendPolicy::isTextComposerHint)) {
                        textComposerHint = true
                    }
                    if (rect.top >= dimensions.second / 2 &&
                        (LuluVirtualChatSendPolicy.isPressToTalk(text) ||
                            LuluVirtualChatSendPolicy.isPressToTalk(description))) {
                        voiceRegions.add(LuluVirtualChatSendPolicy.ComposerBounds(
                            rect.left, rect.top, rect.right, rect.bottom))
                    }
                    if (node.isClickable ||
                        LuluVirtualChatSendPolicy.isKeyboardControl(label, node.viewIdResourceName.orEmpty())) {
                        buttons.add(node)
                        controls.add(LuluVirtualChatSendPolicy.ComposerControl(
                            LuluVirtualChatSendPolicy.ComposerBounds(
                                rect.left, rect.top, rect.right, rect.bottom),
                            label, node.viewIdResourceName.orEmpty(), node.isClickable))
                    }
                }
            }
            if (!scanComplete) return result(false, "chat_voice_composer_unverified",
                "后台聊天栏遍历仍不完整，无法安全切换键盘")
            if (textComposerHint) return result(false, "chat_text_composer_needs_visual_point",
                "当前聊天文字栏显示「可按住 转文字」。请按新画面点选中央输入框，或提供文字框坐标后继续。")
            val voice = LuluVirtualChatSendPolicy.uniqueVoiceComposer(
                voiceRegions, dimensions.first, dimensions.second)
                ?: return result(false, "chat_voice_composer_unverified",
                    "未核实唯一的底部按住说话输入栏")
            val index = LuluVirtualChatSendPolicy.voiceToTextControl(
                voice, controls, dimensions.first, dimensions.second)
            val button = index?.let(buttons::get)
            val target = index?.let { controls[it].bounds.let { area -> area.centerX to area.centerY } }
                ?: LuluVirtualChatSendPolicy.wechatKeyboardSlot(voice, dimensions.first, dimensions.second)
                    ?.takeIf { (x, y) ->
                        controls.none { candidate ->
                            x in candidate.bounds.left until candidate.bounds.right &&
                                y in candidate.bounds.top until candidate.bounds.bottom &&
                                candidate.bounds.width <= dimensions.first / 4
                        }
                    }
                ?: return result(false, "chat_keyboard_toggle_unverified",
                    "语音栏左侧的键盘位置无法核实")
            val before = virtualNavigationFingerprint(displayId, packageName)
            if (before.isBlank() ||
                !verifiedChatHeader(service, displayId, packageName, recipient,
                    dimensions.second, frameSource = frameSource) ||
                !stillAuthorized() || virtualNavigationFingerprint(displayId, packageName) != before)
                return result(false, "chat_changed_before_toggle", "微信会话切换前发生变化")
            if (button != null && (!button.refresh() || !button.isVisibleToUser || !button.isEnabled ||
                    composerBounds(button) != controls[checkNotNull(index)].bounds))
                return result(false, "chat_keyboard_toggle_expired", "键盘控件已变化")
            val nativeClicked = button?.isClickable == true &&
                button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val viaTouch = if (!nativeClicked && stillAuthorized() &&
                virtualNavigationFingerprint(displayId, packageName) == before) {
                val x = target.first * 1000 / (dimensions.first - 1).coerceAtLeast(1)
                val y = target.second * 1000 / (dimensions.second - 1).coerceAtLeast(1)
                if (isSensitiveVirtualTap(displayId, packageName, x, y)) null
                else tapVirtualDisplay(displayId, packageName, x, y)
            } else null
            val accepted = nativeClicked || viaTouch?.optBoolean("accepted") == true
            val dispatched = nativeClicked || viaTouch?.optBoolean("dispatchAttempted") == true
            return result(accepted, if (accepted) "" else "chat_keyboard_toggle_rejected",
                if (accepted) "已尝试切换微信文字模式，等待实际文字框出现"
                else "未确认微信接受键盘切换",
                clicked = dispatched,
            ).put("chatRecipientVerified", true).put("actionMethod", if (viaTouch != null) "wechat_voice_to_text_virtual_touch"
                else "wechat_voice_to_text_accessibility_node")
        }

        /** A system keyboard on THIS independent display is the minimum
         * focus evidence for zero-tree visual text entry. IME on the owner's
         * display 0 does not count; a system dialog blocks the window gate. */
        /** All third-party apps use the same independent-display keyboard.
         * This validates the IME window, not its (often missing) node tree. */
        fun virtualInputKeyboardVisible(displayId: Int, packageName: String): Boolean {
            val service = instance ?: return false
            if (displayId <= 0 || packageName.isBlank() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return false
            val height = virtualDimensions(service, displayId)?.second ?: return false
            return service.windowsOnAllDisplays.get(displayId).orEmpty().any { window ->
                if (window.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD)
                    false
                else Rect().also(window::getBoundsInScreen).let {
                    it.width() > 0 && it.height() > 0 &&
                        it.top > 0 && it.top < height && it.bottom <= height
                }
            }
        }

        /** Upper boundary of the ACTUAL virtual-display IME, in permille.
         * The visual Send button must belong to WeChat ABOVE this boundary,
         * never a keyboard action key such as Next / Search / Send. */
        /** Generic IME top edge for screenshot-coordinate taps in any app.
         * The chat-specific method below remains a compatibility delegate. */
        fun virtualInputImeTopPermille(displayId: Int, packageName: String): Int? {
            val service = instance ?: return null
            if (displayId <= 0 || packageName.isBlank() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return null
            val height = virtualDimensions(service, displayId)?.second ?: return null
            val ime = service.windowsOnAllDisplays.get(displayId).orEmpty()
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .singleOrNull() ?: return null
            val rect = Rect().also(ime::getBoundsInScreen)
            if (rect.top <= 0 || rect.top >= height) return null
            return (rect.top * 1000L / height).toInt()
        }

        fun virtualChatImeTopPermille(displayId: Int, packageName: String): Int? =
            if (packageName == LuluVirtualChatSendPolicy.WECHAT)
                virtualInputImeTopPermille(displayId, packageName) else null

        /** Evidence for OEMs where a virtual display has real pixels but
         * Android exposes no useful accessibility children. Counts and flags
         * only: never serialize message text, private editor content, or nodes
         * from the owner's display 0. A screenshot is not proof of an editor. */
        fun virtualChatInputDiagnostics(displayId: Int, packageName: String): JSONObject {
            val result = JSONObject().put("displayId", displayId)
                .put("packageName", packageName)
            val service = instance ?: return result.put("reason", "accessibility_disconnected")
            if (!LuluVirtualChatSendPolicy.supports(packageName) || displayId <= 0)
                return result.put("reason", "invalid_chat_display")
            val display = service.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
            if (display != null) result.put("displayFlags", display.flags)
            val flags = service.serviceInfo?.flags ?: 0
            val expected = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            result.put("serviceFlagsReady", flags and expected == expected)
            val windows = service.windowsOnAllDisplays.get(displayId).orEmpty()
            result.put("windowCount", windows.size)
                .put("imeWindowCount", windows.count {
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
                })
            val gate = virtualWindowStatus(displayId, packageName)
            result.put("windowKind", gate.optString("kind"))
                .put("windowDiagnostic", gate.optString("windowDiagnostic"))
            if (gate.optString("kind") != "target")
                return result.put("reason", "app_window_unverified")
            val root = topVirtualAppWindow(service, displayId, packageName)?.root
                ?: return result.put("reason", "app_root_missing")
            val height = virtualDimensions(service, displayId)?.second
                ?: return result.put("reason", "display_dimensions_missing")
            result.put("rootChildCount", root.childCount)
            var visible = 0
            var writable = 0
            var voice = 0
            var textHints = 0
            var clickable = 0
            val complete = LuluVirtualA11yTraversal.forEachVisible(
                roots = listOf(root),
                childCount = { it.childCount },
                childAt = { node, index -> node.getChild(index) },
                isProtected = { node ->
                    node.isPassword || (packageName == LuluVirtualChatSendPolicy.WECHAT && !safeEditable(node) &&
                        LuluVirtualChatSendPolicy.isConversationTranscript(
                            node.isScrollable, node.isVisibleToUser,
                            composerBounds(node), height))
                },
                isVisible = { it.isVisibleToUser },
                priority = { node ->
                    LuluVirtualChatSendPolicy.bottomComposerScanPriority(
                        composerBounds(node), height)
                },
            ) { node ->
                visible++
                if (node.isClickable && node.isEnabled) clickable++
                if (virtualChatEditor(node, packageName, height)) writable++
                if (LuluVirtualChatSendPolicy.composerInLowerHalf(composerBounds(node), height)) {
                    val labels = listOf(node.text?.toString(), node.contentDescription?.toString(),
                        node.hintText?.toString())
                    if (labels.any(LuluVirtualChatSendPolicy::isPressToTalk)) voice++
                    if (packageName == LuluVirtualChatSendPolicy.WECHAT &&
                        labels.any(LuluVirtualChatSendPolicy::isTextComposerHint)) textHints++
                }
            }
            result.put("traversalComplete", complete)
                .put("visibleNodeCount", visible)
                .put("chatEditorCount", writable)
                .put("voiceComposerLabelCount", voice)
                .put("textComposerHintCount", textHints)
                .put("clickableNodeCount", clickable)
            return result.put("reason", when {
                !complete -> "a11y_tree_incomplete"
                visible <= 1 && root.childCount == 0 -> "app_root_empty"
                writable == 0 && textHints > 0 -> "chat_text_composer_needs_visual_point"
                writable == 0 && voice == 0 -> "chat_composer_not_exposed"
                writable == 0 -> "chat_text_editor_not_exposed"
                else -> "chat_composer_exposed"
            })
        }

        /** Inspect the composer before attempting WeChat's voice switch. */
        fun virtualChatTextInputVisible(displayId: Int, packageName: String): Boolean {
            val service = instance ?: return false
            if (!LuluVirtualChatSendPolicy.supports(packageName) ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return false
            val height = virtualDimensions(service, displayId)?.second ?: return false
            val root = topVirtualAppWindow(service, displayId, packageName)?.root ?: return false
            return chatComposerEditors(root, packageName, height)
                .any { virtualChatEditor(it, packageName, height) }
        }

        /** Resolve the role's explicit BACK request on the OWNED virtual
         * app page. Many mini-apps (such as an orders WebView) have an in-page
         * arrow but ignore Android's system edge-back gesture.
         *
         * Only one live, top-left toolbar node is clicked. An unnamed node is
         * considered solely if the real tree also has the adjacent wide
         * header/search control. When no unique control is found, the caller
         * can choose the owned display's Android BACK transport.
         */
        fun tapVirtualAppBackControl(
            displayId: Int, packageName: String, expectedFingerprint: String,
            stillAuthorized: () -> Boolean,
        ): JSONObject {
            fun receipt(attempted: Boolean, accepted: Boolean,
                code: String, detail: String): JSONObject = JSONObject()
                .put("attempted", attempted).put("accepted", accepted)
                .put("actionMethod", "accessibility_app_back_node")
                .put("errorCode", code).put("taskCompleted", false)
                .put("verification", detail)
            val service = instance ?: return receipt(true, false,
                "accessibility_disconnected", "无障碍未连接，没有操作虚拟屏")
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return receipt(true, false, "virtual_back_window_unverified",
                    "独立屏不是目标App窗口，没有点击返回或发送全局返回")
            val dimensions = virtualDimensions(service, displayId)
                ?: return receipt(true, false, "virtual_back_dimensions_missing",
                    "后台屏幕尺寸不可用，没有猜测按钮位置")
            if (expectedFingerprint.isBlank()) return receipt(false, false,
                "virtual_app_back_control_missing", "没有可核实的应用内返回按钮")
            if (virtualUiSnapshot(displayId, packageName).optString("fingerprint") != expectedFingerprint)
                return receipt(true, false, "virtual_back_snapshot_changed",
                    "后台App页面已改变，旧的返回目标无效；先重新观察")
            val buttons = mutableListOf<AccessibilityNodeInfo>()
            val hints = mutableListOf<LuluVirtualUiPolicy.AppBarControl>()
            var visited = 0
            var scanComplete = true
            fun scan(node: AccessibilityNodeInfo, depth: Int) {
                // Match the bounded virtual UI traversal: invisible layout wrappers
                // may contain a visible toolbar, but protected subtrees stay closed.
                if (depth > 80 || visited++ >= 1600) {
                    scanComplete = false
                    return
                }
                if (node.isPassword) return
                val rect = Rect().also(node::getBoundsInScreen)
                if (node.isVisibleToUser && node.isEnabled &&
                    rect.width() > 0 && rect.height() > 0 && node.isClickable) {
                    val label = node.contentDescription?.toString().orEmpty()
                        .ifBlank { node.text?.toString().orEmpty() }
                        .ifBlank { clickableDescendantLabel(node) }.trim().take(90)
                    hints.add(LuluVirtualUiPolicy.AppBarControl(
                        rect.left, rect.top, rect.right, rect.bottom, label,
                        node.viewIdResourceName.orEmpty(), clickable = true))
                    buttons.add(node)
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { scan(it, depth + 1) }
            }
            ownedVirtualRoots(service, displayId, packageName).forEach { scan(it, 0) }
            val selected = LuluVirtualUiPolicy.appBackControlIndex(
                dimensions.first, dimensions.second, hints, scanComplete = scanComplete)
                ?: return if (!scanComplete) receipt(true, false,
                    "virtual_app_back_scan_incomplete",
                    "后台控件树超过深度或节点预算，不能确认唯一返回按钮；未点击且禁止自动补发边缘手势")
                else receipt(false, false, "virtual_app_back_control_missing",
                    "当前页面没有唯一可核实的左上角返回按钮")
            val node = buttons[selected]
            if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled ||
                !node.isClickable || node.isPassword)
                return receipt(true, false, "virtual_app_back_control_expired",
                    "返回按钮失效，未点击，也不会盲目补发边缘手势")
            if (!stillAuthorized() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                virtualUiSnapshot(displayId, packageName).optString("fingerprint") != expectedFingerprint)
                return receipt(true, false, "virtual_app_back_page_changed",
                    "返回前页面已变化，拒绝点击旧目标")
            val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return receipt(true, clicked,
                if (clicked) "" else "virtual_app_back_click_rejected",
                if (clicked) "已单次点击目标App左上角实际返回控件；需核对新页面才算返回成功"
                else "目标App拒绝了左上角返回控件的点击；未重复点击或触碰主屏")
                .put("dispatchAttempted", true)
        }

        /** Count only outgoing-side text bubbles currently visible on the
         * owned virtual conversation screen. Used to distinguish an accepted
         * Send click from a new client-side message appearance. A count is NOT
         * server delivery confirmation and must never trigger another click. */
        suspend fun virtualChatOutgoingTextCount(
            displayId: Int, packageName: String, recipient: String, message: String,
            frameSource: suspend () -> Bitmap? = { null },
        ): Int {
            val service = instance ?: return -1
            if (!LuluVirtualChatSendPolicy.supports(packageName) ||
                !LuluVirtualChatSendPolicy.validRecipient(recipient) ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return -1
            val dimensions = virtualDimensions(service, displayId) ?: return -1
            if (!verifiedChatHeader(
                    service, displayId, packageName, recipient, dimensions.second, frameSource = frameSource)) return -1
            val root = topVirtualAppWindow(service, displayId, packageName)?.root ?: return -1
            val editor = chatComposerEditors(root, packageName, dimensions.second)
                .filter { virtualChatEditor(it, packageName, dimensions.second) }
                .distinctBy(::composerBounds).singleOrNull() ?: return -1
            if (!editor.isShowingHintText && !editor.text.isNullOrEmpty()) return -1
            return outgoingTextCount(root, composerBounds(editor), dimensions, message)
        }

        private fun outgoingTextCount(
            root: AccessibilityNodeInfo, composer: LuluVirtualChatSendPolicy.ComposerBounds,
            dimensions: Pair<Int, Int>, message: String,
        ): Int {
            val positions = mutableSetOf<Pair<Int, Int>>()
            val complete = forEachVirtualNode(root) { node ->
                if (!node.isEditable && node.text?.toString() == message) {
                    val bounds = composerBounds(node)
                    if (LuluVirtualChatSendPolicy.outgoingBubbleInChat(
                            bounds, composer, dimensions.first, dimensions.second))
                        positions += bounds.centerX / 12 to bounds.centerY / 12
                }
            }
            return if (complete) positions.size else -1
        }

        private fun findChatSendControl(
            sendRoot: AccessibilityNodeInfo,
            composer: LuluVirtualChatSendPolicy.ComposerBounds,
            dimensions: Pair<Int, Int>,
        ): Pair<AccessibilityNodeInfo, LuluVirtualChatSendPolicy.ComposerControl>? {
            val buttons = mutableListOf<AccessibilityNodeInfo>()
            val controls = mutableListOf<LuluVirtualChatSendPolicy.ComposerControl>()
            val complete = forEachVirtualNode(sendRoot) { node ->
                val bounds = composerBounds(node)
                if (!node.isEditable && node.isEnabled &&
                    LuluVirtualChatSendPolicy.sendControlNearEditor(
                        bounds, composer, dimensions.first, dimensions.second)) {
                    val candidates = listOf(
                        node.contentDescription?.toString().orEmpty(),
                        node.text?.toString().orEmpty(),
                        if (node.isClickable) clickableDescendantLabel(node) else "",
                    )
                    val label = candidates.firstOrNull {
                        LuluVirtualChatSendPolicy.sendButton(it, null)
                    }.orEmpty()
                    if (label.isNotBlank() || (node.isClickable &&
                            LuluVirtualChatSendPolicy.sendButton(null, node.viewIdResourceName))) {
                        buttons.add(node)
                        controls.add(LuluVirtualChatSendPolicy.ComposerControl(
                            bounds, label, node.viewIdResourceName.orEmpty(), node.isClickable))
                    }
                }
            }
            val sendTarget = if (complete) LuluVirtualChatSendPolicy.chooseSendControl(
                controls, composer, dimensions.first, dimensions.second) else null
            return sendTarget?.let { buttons[it] to controls[it] }
        }

        /** An explicit, owner-authorized WeChat send is a separate atomic
         * action, never a search Enter or a generic permissive tap. This makes
         * ONE attempt after verifying the actual conversation and readback.
         * ACTION_CLICK acceptance does not establish server delivery. */
        suspend fun sendVirtualChatMessage(
            displayId: Int, packageName: String, recipient: String, message: String,
            expectedFingerprint: String,
            frameSource: suspend () -> Bitmap? = { null },
            beforeTextInput: suspend () -> Boolean = { true },
            stillAuthorized: () -> Boolean,
        ): JSONObject {
            var recipientVerified = false
            var inputAttempted = false
            var inputDispatched = false
            fun denied(reason: String): JSONObject = JSONObject()
                .put("accepted", false).put("messageSendClicked", false)
                .put("inputAttempted", inputAttempted).put("inputDispatched", inputDispatched)
                .put("inputMethod", "chat_accessibility_set_text")
                .put("chatRecipientVerified", recipientVerified)
                .put("errorCode", reason).put("taskCompleted", false)
            if (!LuluVirtualChatSendPolicy.supports(packageName) ||
                !LuluVirtualChatSendPolicy.validRecipient(recipient) ||
                !LuluVirtualChatSendPolicy.validMessage(message) || !stillAuthorized())
                return denied("chat_send_not_authorized")
            val service = instance ?: return denied("accessibility_disconnected")
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return denied("chat_window_unverified")
            if (expectedFingerprint.isBlank()) return denied("chat_snapshot_expired")
            val dimensions = virtualDimensions(service, displayId)
                ?: return denied("chat_display_unavailable")
            fun liveRoot() = topVirtualAppWindow(service, displayId, packageName)?.root
            suspend fun uniqueRecipientInHeader(forceFresh: Boolean = false): Boolean =
                verifiedChatHeader(service, displayId, packageName, recipient,
                    dimensions.second, forceFresh = forceFresh, frameSource = frameSource)
            if (!uniqueRecipientInHeader()) return denied("chat_recipient_unverified")
                .put("observedChatHeaderTexts",
                    virtualChatHeaderTexts(service, displayId, packageName))
                .put("targetWindowVerified", true)
            recipientVerified = true
            val root = liveRoot() ?: return denied("chat_window_unverified")
            // Search and other non-chat fields can coexist in the same
            // app window. They cannot make the one real composer ambiguous.
            val editors = chatComposerEditors(root, packageName, dimensions.second)
                .filter { virtualChatEditor(it, packageName, dimensions.second) }
                .distinctBy(::composerBounds)
            if (editors.size != 1) return denied(
                if (root.collectVisibleText(maxNodes = 460, maxChars = 3_000)
                        .lineSequence().any(LuluVirtualChatSendPolicy::isPressToTalk)) "chat_voice_mode_requires_text_switch" else "chat_editor_ambiguous"
            )
            val editor = editors.single()
            if (!virtualChatEditor(editor, packageName, dimensions.second) ||
                !stillAuthorized() || !editor.refresh() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                liveRoot()?.windowId != root.windowId)
                return denied("chat_editor_unverified")
            val editorSlot = composerBounds(editor)
            if (!LuluVirtualChatSendPolicy.draftMatches(editor.text, editor.isShowingHintText, message)) {
                if (!beforeTextInput() || !stillAuthorized() ||
                    virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                    !editor.refresh() || !virtualChatEditor(editor, packageName, dimensions.second))
                    return denied("chat_editor_unverified")
                val input = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
                }
                inputAttempted = true
                inputDispatched = editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input)
                if (!inputDispatched) return denied("chat_input_rejected")
            }
            // A failed readback leaves only an unsent draft; never click Send.
            val editorId = editor.viewIdResourceName
            fun liveDraftEditor(): AccessibilityNodeInfo? = liveRoot()
                ?.takeIf { it.windowId == root.windowId }
                ?.let { chatComposerEditors(it, packageName, dimensions.second) }
                ?.filter {
                    it == editor || (!editorId.isNullOrBlank() && it.viewIdResourceName == editorId) ||
                        (packageName == LuluVirtualChatSendPolicy.WECHAT &&
                            virtualChatEditor(it, packageName, dimensions.second) &&
                            composerBounds(it) == editorSlot)
                }?.distinctBy(::composerBounds)
                ?.singleOrNull()?.takeIf {
                    LuluVirtualChatSendPolicy.draftMatches(it.text, it.isShowingHintText, message)
                }
            var draft = liveDraftEditor()
            for (attempt in 0 until 5) {
                if (draft != null || !stillAuthorized()) break
                kotlinx.coroutines.delay(120)
                draft = liveDraftEditor()
            }
            if (draft == null)
                return denied("chat_input_unverified")
                    .put("messageInputReadbackVerified", false)
            val composer = composerBounds(checkNotNull(draft))
            fun sendTarget() = liveRoot()?.takeIf { it.windowId == root.windowId }
                ?.let { findChatSendControl(it, composer, dimensions) }
            var target = sendTarget()
            // The application may update the actual Send control on a later
            // layout pass after it exposes the new text in accessibility.
            for (attempt in 0 until 4) {
                if (target != null || !stillAuthorized() ||
                    virtualWindowStatus(displayId, packageName).optString("kind") != "target") break
                kotlinx.coroutines.delay(120)
                target = sendTarget()
            }
            if (target == null)
                return denied("chat_send_button_or_context_unverified")
                    .put("messageInputReadbackVerified", true)
            val sendRoot = liveRoot()?.takeIf { it.windowId == root.windowId }
                ?: return denied("chat_changed_before_send").put("messageInputReadbackVerified", true)
            if (!stillAuthorized() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                !uniqueRecipientInHeader(forceFresh = true))
                return denied("chat_changed_before_send").put("messageInputReadbackVerified", true)

            // The fresh identity check also covers this read-only comparison.
            // Another OCR round before the click would wait for a new frame
            // although the app has already settled and may produce none.
            val outgoingBefore = outgoingTextCount(sendRoot, composer, dimensions, message)
            val currentDraft = liveDraftEditor()
            val (button, control) = sendTarget()
                ?: return denied("chat_send_button_expired").put("messageInputReadbackVerified", true)
            if (!stillAuthorized() || virtualDimensions(service, displayId) != dimensions ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                currentDraft == null || composerBounds(currentDraft) != composer ||
                !button.refresh() || !button.isVisibleToUser || !button.isEnabled ||
                button.isEditable || button.isClickable != control.clickable ||
                composerBounds(button) != control.bounds)
                return denied("chat_changed_before_send").put("messageInputReadbackVerified", true)
            val liveLabel = listOf(button.text?.toString(), button.contentDescription?.toString(),
                if (button.isClickable) clickableDescendantLabel(button) else null)
                .firstOrNull { LuluVirtualChatSendPolicy.sendButton(it, null) }
            if (!LuluVirtualChatSendPolicy.sendButton(
                    liveLabel, if (control.clickable) button.viewIdResourceName else null))
                return denied("chat_send_button_expired").put("messageInputReadbackVerified", true)

            // Both paths are bound to the verified button and display. Choose
            // once BEFORE dispatch: an Android rejection is still ambiguous
            // and must never trigger an alternate-channel send.
            val clicked = if (control.clickable) runCatching {
                button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false) else tapVirtualDisplay(
                displayId, packageName,
                control.bounds.centerX * 1000 / (dimensions.first - 1).coerceAtLeast(1),
                control.bounds.centerY * 1000 / (dimensions.second - 1).coerceAtLeast(1),
            ).optBoolean("accepted")
            return JSONObject().put("accepted", clicked)
                .put("inputAttempted", inputAttempted).put("inputDispatched", inputDispatched)
                .put("inputMethod", "chat_accessibility_set_text")
                .put("messageInputReadbackVerified", true)
                .put("chatRecipientVerified", true)
                .put("messageSendAttempted", true)
                .put("messageSendClicked", clicked)
                .put("messageSendMethod", if (control.clickable) "accessibility" else "virtual_touch")
                .put("outgoingVisibleBefore", outgoingBefore)
                .put("messageDeliveryVerified", false)
                .put("taskCompleted", false)
                .put("errorCode", if (clicked) "" else "chat_send_click_unverified")
        }

        /** Mika-style target discovery based on the verified virtual app.
         * Only editor metadata/geometry, never entered text or display 0. */
        fun virtualSearchFieldStatus(displayId: Int, packageName: String): JSONObject {
            val result = JSONObject().put("uniqueSearchField", false)
                .put("focusedSearchField", false).put("searchEditorCount", 0)
            val service = instance ?: return result
            if (displayId <= 0 || packageName.isBlank()) return result
            val roots = ownedVirtualRoots(service, displayId, packageName)
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            val unique = LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                searches.size, editors.size - searches.size)
            result.put("searchEditorCount", searches.size)
                .put("uniqueSearchField", unique)
            if (unique) {
                val target = searches.single()
                result.put("focusedSearchField", target.refresh() && target.isFocused && searchEditor(target))
                    .put("searchEditorSupportsSetText",
                        target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                val rect = Rect().also(target::getBoundsInScreen)
                if (rect.width() > 0 && rect.height() > 0) {
                    val size = virtualDimensions(service, displayId)
                    if (size != null) {
                        result.put("centerX", (rect.centerX().coerceIn(0, size.first - 1) *
                            1000L / (size.first - 1).coerceAtLeast(1)).toInt())
                            .put("centerY", (rect.centerY().coerceIn(0, size.second - 1) *
                                1000L / (size.second - 1).coerceAtLeast(1)).toInt())
                    }
                }
                result.put("hint", target.hintText?.toString().orEmpty().take(90))
            }
            return result
        }

        /** Semantic focus: only when exactly one safe search editor exists. */
        fun focusUniqueVirtualSearchEditor(displayId: Int, packageName: String): Boolean {
            val service = instance ?: return false
            if (displayId <= 0 || packageName.isBlank()) return false
            val roots = ownedVirtualRoots(service, displayId, packageName)
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            if (!LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                    searches.size, editors.size - searches.size)) return false
            val target = searches.single()
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.refresh()
            if (!target.isFocused) target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return hasFocusedVirtualSearchEditor(displayId, packageName)
        }

        /** Explicit human-only field detection on this verified virtual App.
         * Password contents are never accessed or forwarded. */
        fun virtualHasPasswordField(displayId: Int, packageName: String): Boolean {
            val service = instance ?: return false
            if (displayId <= 0 || packageName.isBlank() ||
                observeDisplay(displayId).packageName != packageName) return false
            // Match the deep, invisible-wrapper-tolerant virtual UI reader.
            // An incomplete scan must never be treated as proof that a screen
            // contains no password field.
            var inspected = 0
            var incomplete = false
            fun hasPassword(node: AccessibilityNodeInfo, depth: Int): Boolean {
                if (node.isPassword) return true
                if (depth > 80 || inspected >= 1600) {
                    incomplete = true
                    return false
                }
                inspected++
                return (0 until node.childCount).any { index ->
                    node.getChild(index)?.let { hasPassword(it, depth + 1) } == true
                }
            }
            val found = ownedVirtualRoots(service, displayId, packageName)
                .any { hasPassword(it, 0) }
            return found || incomplete
        }

        /** The only text the local type verifier can read: one focused,
         * owner-verified search field. Never put this text in UI node metadata. */
        fun readVirtualSearchFieldText(displayId: Int, packageName: String): String? {
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 || packageName.isBlank() ||
                observeDisplay(displayId).packageName != packageName) return null
            val roots = ownedVirtualRoots(service, displayId, packageName)
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            if (!LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                    searches.size, editors.size - searches.size)) return null
            val field = searches.single()
            if (!field.refresh() || !field.isFocused || !safeEditable(field))
                return null
            return if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        }

        /** Never type in an arbitrary focused editor on the virtual phone.
         * IMEs can shift focus to a comment/message box even after a search
         * attempt. Only ONE recognisable safe search input may receive text.
         * This also prevents a false readback from a different field. */
        fun typeOnDisplay(displayId: Int, packageName: String, text: String): Boolean {
            val service = instance ?: return false
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 || packageName.isBlank() ||
                text.length > 500) return false
            val roots = ownedVirtualRoots(service, displayId, packageName)
            if (roots.isEmpty() || observeDisplay(displayId).packageName != packageName)
                return false
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            if (!LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                    searches.size, editors.size - searches.size)) return false
            val field = searches.single()
            val currentlyFocused = roots.mapNotNull {
                it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.firstOrNull(::safeEditable)
            if (currentlyFocused != null && !searchEditor(currentlyFocused)) return false
            if (!field.isFocused) field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!field.refresh() || !safeEditable(field) || !searchEditor(field) ||
                !field.isFocused) return false
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }

        private fun focusedVirtualEditor(
            service: LuluAccessibilityService, displayId: Int, packageName: String,
        ): AccessibilityNodeInfo? {
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return null
            val root = window.root ?: return null
            val height = virtualDimensions(service, displayId)?.second ?: return null
            return virtualInputFocusNode(root, packageName, height)?.takeIf {
                it.refresh() && it.isFocused && safeEditable(it) && it.windowId == window.id &&
                    it.packageName?.toString() == packageName && !protectedEditor(it)
            }
        }

        private fun protectedEditor(node: AccessibilityNodeInfo): Boolean = node.isPassword ||
            LuluPhoneInteractionPolicy.hardBlocked(node.hintText?.toString().orEmpty(),
                node.viewIdResourceName.orEmpty())

        /** WeChat may report a container as input focus. Recover one live
         * focused editor from its children, including the top search field. */
        private fun virtualInputFocusNode(
            root: AccessibilityNodeInfo, packageName: String, height: Int,
        ): AccessibilityNodeInfo? {
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus != null && (protectedEditor(focus) ||
                    (focus.refresh() && focus.isFocused && safeEditable(focus)))) return focus
            if (packageName != LuluVirtualChatSendPolicy.WECHAT) {
                return visibleEditors(root).asSequence()
                    .filter { it.windowId == root.windowId && it.packageName?.toString() == packageName }
                    .filter { it.refresh() && it.isFocused && safeEditable(it) && !protectedEditor(it) }
                    .distinct().toList().singleOrNull()
            }
            val composers = chatComposerEditors(root, packageName, height)
                .filter { it.isFocused && virtualChatEditor(it, packageName, height) && !protectedEditor(it) }
                .distinctBy(::composerBounds)
            if (composers.isNotEmpty()) return composers.singleOrNull() ?: focus
            return visibleEditors(root).filter {
                it.isFocused && searchEditor(it) && !protectedEditor(it) &&
                    it.packageName?.toString() == packageName && it.windowId == root.windowId
            }.distinctBy(::composerBounds).singleOrNull() ?: focus
        }

        fun currentVisualEditor(
            displayId: Int, packageName: String,
        ): AccessibilityNodeInfo? = instance?.let { focusedVirtualEditor(it, displayId, packageName) }

        private fun editorContainsPoint(
            field: AccessibilityNodeInfo, width: Int, height: Int, x: Int, y: Int,
        ): Boolean {
            val bounds = Rect().also(field::getBoundsInScreen)
            return LuluVirtualTextInputPolicy.focusedFieldContainsSelectedPoint(
                x, y, width, height, bounds.left, bounds.top, bounds.right, bounds.bottom)
        }

        fun visualEditorAtPoint(
            displayId: Int, packageName: String, x: Int, y: Int,
        ): AccessibilityNodeInfo? {
            val service = instance ?: return null
            val (width, height) = virtualDimensions(service, displayId) ?: return null
            val root = topVirtualAppWindow(service, displayId, packageName)?.root ?: return null
            if (packageName == LuluVirtualChatSendPolicy.WECHAT && y >= 500) {
                val composer = chatComposerEditors(root, packageName, height).filter {
                    virtualChatEditor(it, packageName, height) && editorContainsPoint(it, width, height, x, y)
                }
                if (composer.isNotEmpty()) return composer.singleOrNull()
            }
            return visibleEditors(root).singleOrNull { editorContainsPoint(it, width, height, x, y) }
        }

        /** The original editable node is the only eligible focus target after a tap.
         * ACTION_FOCUS changes input focus without clicking a second time. */
        fun requestVisualEditorFocus(
            displayId: Int, packageName: String, field: AccessibilityNodeInfo,
            expectedWindow: String, authorized: () -> Boolean,
        ): Boolean {
            val service = instance ?: return false
            if (expectedWindow.isBlank() || virtualChatWindowIdentity(displayId, packageName) != expectedWindow ||
                topVirtualAppWindow(service, displayId, packageName)?.id != field.windowId ||
                !field.refresh() || field.packageName?.toString() != packageName ||
                !safeEditable(field) || field.isFocused || !field.isFocusable ||
                field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_FOCUS } ||
                LuluPhoneInteractionPolicy.hardBlocked(
                    field.hintText?.toString().orEmpty(), field.viewIdResourceName.orEmpty()) || !authorized())
                return false
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return true // Attempted; the caller must check that focus actually changed.
        }

        internal data class VisualInputFocus(
            val route: LuluVirtualTextInputPolicy.VisualInputRoute,
            val editor: AccessibilityNodeInfo? = null,
            val blocker: String? = null,
        )

        /** Resolve focus on the top window of the owned display. Retaining the
         * pre-tap node lets the same editor move when the keyboard resizes the page. */
        internal fun visualInputFocus(
            displayId: Int, packageName: String, x: Int, y: Int,
            selectedEditor: AccessibilityNodeInfo?, previousWindow: String,
            previousEditor: AccessibilityNodeInfo?, imeBefore: Int?, targetedPointTapped: Boolean,
            observedComposerY: Int? = null, observedSearchY: Int? = null,
        ): VisualInputFocus {
            fun wait(reason: String) =
                VisualInputFocus(LuluVirtualTextInputPolicy.VisualInputRoute.WAIT, blocker = reason)
            val service = instance ?: return wait("accessibility_disconnected")
            val identity = virtualChatWindowIdentity(displayId, packageName)
            if (identity.isBlank()) return wait("target_window_unverified")
            val window = topVirtualAppWindow(service, displayId, packageName)
                ?: return wait("target_window_unverified")
            val root = window.root ?: return wait("app_root_missing")
            val (width, height) = virtualDimensions(service, displayId)
                ?: return wait("display_dimensions_missing")
            val imeTop = virtualInputImeTopPermille(displayId, packageName)
            val localKeyboard = virtualInputKeyboardVisible(displayId, packageName)
            val verifiedSearch = observedSearchY != null && localKeyboard && root.childCount == 0
            val reportedFocus = virtualInputFocusNode(root, packageName, height)?.takeUnless {
                packageName == LuluVirtualChatSendPolicy.WECHAT && it == root &&
                    (imeTop != null || observedComposerY != null || verifiedSearch) && !it.isEditable &&
                    !protectedEditor(it) && it.actionList.none { action -> action.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }
            val focus = reportedFocus?.takeIf { it.refresh() }
            if (reportedFocus != null && focus == null)
                return wait("focus_node_stale")
            val offersSetText = focus?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } == true
            val editable = focus?.isEditable == true || offersSetText
            val safeFocus = focus == null || (focus.packageName?.toString() == packageName &&
                focus.windowId == window.id && !protectedEditor(focus) &&
                focus.isEnabled && focus.isVisibleToUser)
            val sameWindow = identity == previousWindow
            val focusedEditor = focus?.takeIf { sameWindow && editable && it.isFocused }
            val matchedEditor = focusedEditor?.takeIf { field ->
                if (selectedEditor == null) {
                    editorContainsPoint(field, width, height, x, y) ||
                        (packageName == LuluVirtualChatSendPolicy.WECHAT &&
                            observedComposerY != null && virtualChatEditor(field, packageName, height) &&
                            editorContainsPoint(field, width, height, x, observedComposerY)) ||
                        (packageName == LuluVirtualChatSendPolicy.WECHAT && field != previousEditor &&
                            imeBefore == null && imeTop != null && virtualChatEditor(field, packageName, height) &&
                            LuluVirtualChatSendPolicy.composerLiftedAboveKeyboard(
                                x, y, width, height, imeTop, composerBounds(field)))
                } else if (field == selectedEditor) true
                else {
                    val editorId = field.viewIdResourceName
                    packageName == LuluVirtualChatSendPolicy.WECHAT &&
                        !editorId.isNullOrBlank() && editorId == selectedEditor.viewIdResourceName &&
                        field.className?.toString() == selectedEditor.className?.toString() &&
                        virtualChatEditor(selectedEditor, packageName, height) &&
                        virtualChatEditor(field, packageName, height) &&
                        LuluVirtualChatSendPolicy.matchesRecreatedComposer(
                            editorId, chatComposerEditors(root, packageName, height)
                                .filter { it.viewIdResourceName == editorId }
                                .distinctBy(::composerBounds).size,
                            x, y, width, height, composerBounds(field))
                }
            }
            val hasKnownEditor = editable || selectedEditor != null
            val route = LuluVirtualTextInputPolicy.visualInputRoute(
                safeFocus = safeFocus,
                hasKnownEditor = hasKnownEditor,
                matchesEditor = matchedEditor != null,
                supportsSetText = offersSetText,
                sameWindow = sameWindow,
                targetWindowFocused = window.isFocused || focus?.isFocused == true,
                localImeVisible = localKeyboard,
                targetedPointTapped = targetedPointTapped,
                visualComposerVerified = packageName == LuluVirtualChatSendPolicy.WECHAT &&
                    (observedComposerY != null || verifiedSearch),
            )
            if (route != LuluVirtualTextInputPolicy.VisualInputRoute.WAIT)
                return VisualInputFocus(route, matchedEditor)
            return wait(when {
                !sameWindow -> "target_window_changed"
                !safeFocus -> "focus_node_unsafe"
                focusedEditor != null && matchedEditor == null -> "focused_editor_mismatch"
                hasKnownEditor && focusedEditor == null -> "known_editor_not_focused"
                else -> "no_verified_editor_or_keyboard_route"
            })
        }

        /** ACTION_SET_TEXT targets a node directly, even if the view does not
         * expose input focus. Only an explicit, live WeChat composer may use
         * that route. An acknowledged or ambiguous write must never trigger
         * another input. An explicit rejection with a still-empty, identical
         * focused field can use the verified Android input connection. */
        suspend fun typeVerifiedVirtualEditor(
            displayId: Int, packageName: String, field: AccessibilityNodeInfo, text: String,
            authorized: () -> Boolean, requireFocus: Boolean = true,
        ): JSONObject? {
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 || packageName.isBlank() ||
                text.isBlank() || text.length > LuluVirtualTextInputPolicy.MAX_TEXT_CHARS) return null
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return null
            if (window.id != field.windowId || !field.refresh() ||
                field.packageName?.toString() != packageName || !safeEditable(field) || protectedEditor(field) ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                !authorized()) return null
            val focused = field.isFocused
            if (!focused && (requireFocus || packageName != LuluVirtualChatSendPolicy.WECHAT)) return null
            if (!focused) {
                val root = window.root ?: return null
                val height = virtualDimensions(service, displayId)?.second ?: return null
                val otherFocus = virtualInputFocusNode(root, packageName, height)?.takeUnless { it == field }
                if (!virtualChatEditor(field, packageName, height) ||
                    field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } ||
                    (otherFocus != null && (safeEditable(otherFocus) || protectedEditor(otherFocus))))
                    return null
            }
            if (virtualWindowStatus(displayId, packageName).optString("kind") != "target" ||
                topVirtualAppWindow(service, displayId, packageName)?.id != window.id || !authorized())
                return null
            fun receipt(accepted: Boolean, verified: Boolean, code: String) =
                JSONObject().put("accepted", accepted)
                    .put("inputTextReadbackVerified", verified)
                    .put("inputVerification", if (verified) "match" else "unverified")
                    .put("inputMethod", if (focused) "visual_point_focused_accessibility"
                        else "wechat_exact_composer_accessibility")
                    .put("actionMethod", "accessibility_exact_point_set_text")
                    .put("inputDispatched", accepted)
                    .put("errorCode", code)
                    .put("taskCompleted", false)
            if (!field.isShowingHintText && field.text?.toString() == text &&
                virtualWindowStatus(displayId, packageName).optString("kind") == "target") {
                return receipt(true, true, "")
                    .put("inputDispatched", false)
                    .put("verification", "本次目标输入框已有完全匹配的文字，未再次输入")
            }
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                val fallback = tryRejectedSetTextConnection(
                    displayId, packageName, field, text, authorized, requireFocus = focused)
                if (fallback != null) return fallback
                return receipt(false, false, "virtual_input_set_text_rejected")
                    .put("inputAttempted", true)
                    .put("verification", "当前输入框拒绝无障碍写入；未核实安全备用路径，不重复输入")
            }
            val exact = selectedVirtualDraftMatches(displayId, packageName, field, text, requireFocus)
            return receipt(true, exact, if (exact) "" else "virtual_input_readback_unverified")
                .put("inputAttempted", true)
                .put("verification", if (exact)
                    "当前后台屏点选的真实输入框已写入文字并精确读回；仅是草稿，尚未提交"
                    else "已向同一输入框派发文字，但没有精确读回；不能重复粘贴")
        }

        fun selectedVirtualDraftMatches(
            displayId: Int, packageName: String, field: AccessibilityNodeInfo,
            expected: String, requireFocus: Boolean,
        ): Boolean {
            val service = instance ?: return false
            return field.refresh() && (!requireFocus || field.isFocused) && safeEditable(field) &&
                !protectedEditor(field) && field.packageName?.toString() == packageName &&
                !field.isShowingHintText && field.text?.toString() == expected &&
                virtualWindowStatus(displayId, packageName).optString("kind") == "target" &&
                topVirtualAppWindow(service, displayId, packageName)?.id == field.windowId
        }

        /**
         * Inspired by Pinky's multi-route text input (DIYgod/pinky, Apache-2.0).
         * Only a definitively rejected SET_TEXT with a stable empty editor may
         * fall through. Never replay a possibly successful or partial write.
         * This is a draft operation: the input connection never submits here.
         */
        private suspend fun tryRejectedSetTextConnection(
            displayId: Int, packageName: String, field: AccessibilityNodeInfo,
            text: String, authorized: () -> Boolean, requireFocus: Boolean,
        ): JSONObject? {
            val service = instance ?: return null
            val identity = virtualChatWindowIdentity(displayId, packageName)
            if (identity.isBlank()) return null
            fun sameField(): Boolean =
                authorized() && instance === service &&
                    virtualChatWindowIdentity(displayId, packageName) == identity &&
                    virtualWindowStatus(displayId, packageName).optString("kind") == "target" &&
                    field.refresh() && safeEditable(field) && !protectedEditor(field) &&
                    field.packageName?.toString() == packageName &&
                    topVirtualAppWindow(service, displayId, packageName)?.id == field.windowId &&
                    (!requireFocus || focusedVirtualEditor(service, displayId, packageName) == field)
            fun emptyField(): Boolean =
                field.isShowingHintText || field.text?.isEmpty() == true
            repeat(2) {
                if (!sameField()) return null
                if (!field.isShowingHintText && field.text?.toString() == text)
                    return JSONObject().put("accepted", true)
                        .put("inputAttempted", true).put("inputDispatched", true)
                        .put("inputTextReadbackVerified", true).put("inputVerification", "match")
                        .put("inputMethod", "accessibility_set_text_readback")
                        .put("actionMethod", "accessibility_set_text_readback")
                        .put("errorCode", "").put("taskCompleted", false)
                if (!emptyField()) return null
                kotlinx.coroutines.delay(100L)
            }
            if (Build.VERSION.SDK_INT < 33 || !requireFocus || !sameField() || !emptyField())
                return null
            val input = tryVirtualInputConnection(
                displayId, packageName, identity, text,
                authorized = { sameField() },
                searchOnly = searchEditor(field),
            )
            return input.put("primaryInputMethod", "accessibility_set_text")
                .put("primaryInputRejected", true)
                // The first attempted route must remain visible to callers
                // even when the connection could not be used.
                .put("inputAttempted", true)
        }

        /** Public Android 13 IME path. The connection is global, not display
         * addressable: never use it without proof of the owned active window. */
        @android.annotation.TargetApi(33)
        suspend fun tryVirtualInputConnection(
            displayId: Int, packageName: String, expectedWindow: String, text: String,
            authorized: () -> Boolean,
            searchOnly: Boolean = false,
            beforeSearchSubmit: (suspend () -> Boolean)? = null,
            chatOnly: Boolean = false,
        ): JSONObject {
            fun result(code: String, attempted: Boolean = false, dispatched: Boolean = false,
                verified: Boolean = false, submitted: Boolean = false,
            ) = JSONObject().put("accepted", if (beforeSearchSubmit == null) dispatched || verified else submitted)
                    .put("inputAttempted", attempted).put("inputDispatched", dispatched)
                    .put("inputTextReadbackVerified", verified)
                    .put("inputVerification", if (verified) "match" else "unverified")
                    .put("searchSubmitted", submitted).put("taskCompleted", false)
                    .put("inputMethod", "accessibility_input_connection")
                    .put("actionMethod", if (submitted) "accessibility_input_connection_search"
                        else "accessibility_input_connection_commit_text")
                    .put("errorCode", code).put("verification", when {
                        submitted -> "已从当前搜索框读回完整关键词，并提交了一次搜索；请核对结果页面"
                        verified -> "已从当前输入连接读回完整文字"
                        attempted -> "已尝试一次安卓输入连接；必须核对新画面，不自动重复输入"
                        else -> "安卓输入连接不可用（$code），未写入正文"
                    })
            val service = instance ?: return result("accessibility_disconnected")
            if (Build.VERSION.SDK_INT < 33 || displayId <= 0 || expectedWindow.isBlank() ||
                text.isBlank() || text.length > LuluVirtualTextInputPolicy.MAX_TEXT_CHARS)
                return result("input_connection_unsupported")
            fun targetStillOwned(): Boolean {
                if (!authorized() || instance !== service ||
                    virtualChatWindowIdentity(displayId, packageName) != expectedWindow ||
                    virtualWindowStatus(displayId, packageName).optString("kind") != "target") return false
                val target = topVirtualAppWindow(service, displayId, packageName) ?: return false
                val active = service.rootInActiveWindow ?: return false
                if (!target.isFocused || active.windowId != target.id ||
                    active.packageName?.toString() != packageName) return false
                val all = service.windowsOnAllDisplays
                if (all.get(Display.DEFAULT_DISPLAY).isNullOrEmpty()) return false
                for (i in 0 until all.size()) {
                    if (all.keyAt(i) == displayId) continue
                    if (all.valueAt(i).any { w ->
                            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                                (w.root == null || w.root?.packageName?.toString() == packageName)
                        }) return false
                }
                return true
            }
            if (!targetStillOwned()) return result("input_connection_display_unverified")
            val method = service.inputMethod ?: return result("input_connection_service_unavailable")
            val editor = method.currentInputEditorInfo ?: return result("input_connection_no_editor")
            if (editor.packageName != packageName ||
                !LuluVirtualTextInputPolicy.safeConnectionTextType(editor.inputType) ||
                LuluPhoneInteractionPolicy.hardBlocked(editor.hintText?.toString().orEmpty(),
                    editor.fieldName.orEmpty())) return result("input_connection_editor_unsafe")
            if ((searchOnly || beforeSearchSubmit != null) &&
                (editor.imeOptions and EditorInfo.IME_MASK_ACTION != EditorInfo.IME_ACTION_SEARCH ||
                    editor.actionId !in setOf(0, EditorInfo.IME_ACTION_SEARCH)))
                return result("input_connection_search_editor_unverified")
            if (chatOnly && editor.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH)
                return result("input_connection_chat_editor_unverified")
            val connection = method.currentInputConnection ?: return result("input_connection_unavailable")
            fun sameEditor() = targetStillOwned() && method.currentInputStarted &&
                method.currentInputEditorInfo === editor
            // One extra character on either side makes truncated surrounding
            // text distinguishable from the entire expected editor content.
            suspend fun read() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { connection.getSurroundingText(text.length + 1, text.length + 1, 0) }.getOrNull()
            }
            val before = read() ?: return result("input_connection_readback_unavailable")
            if (!sameEditor()) return result("input_connection_target_changed")
            var verified = LuluVirtualTextInputPolicy.connectionContainsExactText(before.text, before.offset, text)
            if (!verified && (before.text.isNotEmpty() || before.offset != 0 ||
                before.selectionStart != 0 || before.selectionEnd != 0))
                return result("input_connection_draft_not_empty")
            val wroteDraft = !verified
            if (wroteDraft) {
                try {
                    connection.commitText(text, 1, null)
                } catch (_: Exception) {
                    return result("input_connection_dispatch_unconfirmed", attempted = true)
                }
                for (attempt in 0 until 3) {
                    if (!sameEditor()) break
                    val after = read()
                    if (after != null && sameEditor() &&
                        LuluVirtualTextInputPolicy.connectionContainsExactText(after.text, after.offset, text)) {
                        verified = true
                        break
                    }
                    if (attempt < 2) kotlinx.coroutines.delay(120)
                }
            }
            if (!verified) return result("input_connection_readback_unverified",
                attempted = wroteDraft, dispatched = wroteDraft)
            if (beforeSearchSubmit == null)
                return result("", attempted = wroteDraft, dispatched = wroteDraft, verified = true)
            if (!beforeSearchSubmit() || !sameEditor())
                return result("search_changed_before_submit",
                    attempted = wroteDraft, dispatched = wroteDraft, verified = true)
            val live = read()
            if (live == null || !sameEditor() ||
                !LuluVirtualTextInputPolicy.connectionContainsExactText(live.text, live.offset, text))
                return result("search_changed_before_submit", attempted = wroteDraft, dispatched = wroteDraft)
            // performEditorAction returns void. Never replay it through Enter.
            return try {
                connection.performEditorAction(EditorInfo.IME_ACTION_SEARCH)
                result("", attempted = wroteDraft, dispatched = wroteDraft, verified = true, submitted = true)
            } catch (_: Exception) {
                result("search_ime_dispatch_unconfirmed",
                    attempted = wroteDraft, dispatched = wroteDraft, verified = true)
            }
        }

        fun hasFocusedVirtualEditor(displayId: Int, packageName: String): Boolean {
            val service = instance ?: return false
            return virtualWindowStatus(displayId, packageName).optString("kind") == "target" &&
                focusedVirtualEditor(service, displayId, packageName) != null
        }

        /** Exact, read-only draft receipt for the visual Unicode input route.
         * A screenshot tap may open a real editable node only AFTER the IME
         * appears. Check the sole currently focused safe editor of the owned
         * virtual App; never accept text from IME suggestions, message
         * history, display 0, password fields or a stale target window.
         * No node text is returned to the model; only a boolean match. */
        fun focusedVirtualDraftMatches(
            displayId: Int, packageName: String, expected: String,
        ): Boolean {
            val service = instance ?: return false
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 ||
                packageName.isBlank() || expected.isBlank() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target"
            ) return false
            val window = topVirtualAppWindow(service, displayId, packageName) ?: return false
            val root = window.root ?: return false
            val height = virtualDimensions(service, displayId)?.second ?: return false
            val field = virtualInputFocusNode(root, packageName, height) ?: return false
            return field.refresh() && field.isFocused && safeEditable(field) &&
                !protectedEditor(field) &&
                field.windowId == window.id && field.packageName?.toString() == packageName &&
                !field.isShowingHintText && field.text?.toString() == expected &&
                virtualWindowStatus(displayId, packageName).optString("kind") == "target" &&
                topVirtualAppWindow(service, displayId, packageName)?.id == window.id
        }

        /** Type into the ACTUALLY focused editor of any owned app. This
         * does not submit a form, send a message, or invent a focus target.
         * For custom WebViews/ROMs with no accessible editor, the session may
         * switch to the same display's visual input + targeted shell route. */
        suspend fun typeFocusedVirtualEditor(
            displayId: Int, packageName: String, text: String, authorized: () -> Boolean,
        ): JSONObject {
            fun result(accepted: Boolean, verified: Boolean, code: String) =
                JSONObject().put("accepted", accepted)
                    .put("inputTextReadbackVerified", verified)
                    .put("inputVerification", if (verified) "match" else "unverified")
                    .put("actionMethod", "accessibility_focused_editor_set_text")
                    .put("errorCode", code).put("displayId", displayId)
                    .put("taskCompleted", false)
            val service = instance ?: return result(false, false, "accessibility_disconnected")
            if (displayId <= 0 || packageName.isBlank() || text.isBlank() ||
                text.length > LuluVirtualTextInputPolicy.MAX_TEXT_CHARS ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return result(false, false, "virtual_input_target_unverified")
            val field = focusedVirtualEditor(service, displayId, packageName)
                ?: return result(false, false, "virtual_input_focused_editor_missing")
                    .put("verification", "当前未看到已聚焦的输入框。请按新画面点进文字框，或用该输入框的坐标执行type。")
            if (!field.isShowingHintText && field.text?.toString() == text && authorized())
                return result(true, true, "").put("inputAttempted", false).put("inputDispatched", false)
            if (field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                return tryRejectedSetTextConnection(displayId, packageName, field, text, authorized, true)
                    ?: result(false, false, "virtual_input_set_text_unavailable")
                        .put("verification", "当前输入框未开放无障碍写入，备用输入连接未核实。")
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (!authorized() || focusedVirtualEditor(service, displayId, packageName) != field)
                return result(false, false, "virtual_input_target_unverified")
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
                return tryRejectedSetTextConnection(displayId, packageName, field, text, authorized, true)
                    ?: result(false, false, "virtual_input_set_text_rejected").put("inputAttempted", true)
            // The platform dispatch acknowledgement is weaker than reading
            // the exact text back from the same currently focused field.
            fun exactDraft() = authorized() &&
                focusedVirtualEditor(service, displayId, packageName) == field &&
                !field.isShowingHintText && field.refresh() && field.text?.toString() == text
            var exact = exactDraft()
            if (!exact) {
                // WebViews and IMEs can acknowledge dispatch before publishing
                // updated editor text. Re-read once, without repeating input.
                kotlinx.coroutines.delay(110L)
                exact = exactDraft()
            }
            return result(true, exact, if (exact) "" else "virtual_input_readback_unverified")
                .put("inputAttempted", true).put("inputDispatched", true)
        }

        /** Readback is from that verified search field, not an unrelated
         * focused text input. Nothing is copied into the model's node list. */
        fun typedTextReadbackOnDisplay(displayId: Int, packageName: String, text: String): Boolean {
            val service = instance ?: return false
            if (displayId <= 0 || packageName.isBlank() || text.isEmpty() ||
                observeDisplay(displayId).packageName != packageName) return false
            val roots = ownedVirtualRoots(service, displayId, packageName)
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            return LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                searches.size, editors.size - searches.size) &&
                searches.singleOrNull()?.let { field ->
                    field.refresh() && field.isFocused && field.text?.toString() == text
                } == true
        }

        /** Enter may send a message. Only a truly focused search editor on the
         * verified virtual app can authorize it; an ambiguous editor cannot. */
        fun hasFocusedVirtualSearchEditor(displayId: Int, packageName: String): Boolean {
            // Enter is never authorized by silently re-focusing another field.
            val status = virtualSearchFieldStatus(displayId, packageName)
            return status.optBoolean("uniqueSearchField") &&
                status.optBoolean("focusedSearchField")
        }

        fun perform(action: LuluScreenAction): Boolean {
            val service = instance ?: return false
            val globalAction = when (action) {
                LuluScreenAction.Back -> GLOBAL_ACTION_BACK
                LuluScreenAction.Home -> GLOBAL_ACTION_HOME
                LuluScreenAction.Recents -> GLOBAL_ACTION_RECENTS
                LuluScreenAction.Notifications -> GLOBAL_ACTION_NOTIFICATIONS
                LuluScreenAction.QuickSettings -> GLOBAL_ACTION_QUICK_SETTINGS
            }
            return service.performGlobalAction(globalAction)
        }

        suspend fun swipeVirtualDisplay(
            displayId: Int, packageName: String,
            startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int,
            stillAuthorized: () -> Boolean = { true },
        ): JSONObject = dispatchVirtualGesture(displayId, packageName,
            startX, startY, endX, endY, durationMs.coerceIn(180, 1600),
            "accessibility_gesture_virtual_display", stillAuthorized)

        /** The global accessibility Back action has no caller-specified
         * display. Only try an edge gesture if Android reports a gesture
         * region on this exact, independently owned display. */
        suspend fun backByVirtualEdgeGesture(
            displayId: Int, packageName: String, stillAuthorized: () -> Boolean,
        ): JSONObject? {
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 || !stillAuthorized() ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target") return null
            val display = service.getSystemService(DisplayManager::class.java)
                ?.getDisplay(displayId) ?: return null
            val (width, height) = virtualDimensions(service, displayId) ?: return null
            val metrics = runCatching {
                service.createDisplayContext(display)
                    .createWindowContext(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                    .getSystemService(android.view.WindowManager::class.java)?.currentWindowMetrics
            }.getOrNull() ?: return null
            if (metrics.bounds != Rect(0, 0, width, height)) return null
            val insets = metrics.windowInsets.getInsets(android.view.WindowInsets.Type.systemGestures())
            val fromLeft = when {
                insets.left > 0 -> true
                insets.right > 0 -> false
                else -> return null
            }
            return dispatchVirtualGesture(displayId, packageName,
                if (fromLeft) 0 else 1000, 350, if (fromLeft) 240 else 760, 350, 250,
                "accessibility_edge_back_virtual_display", stillAuthorized)
        }

        suspend fun tapVirtualDisplay(
            displayId: Int, packageName: String, x: Int, y: Int,
            stillAuthorized: () -> Boolean = { true },
        ): JSONObject = pressVirtualDisplay(displayId, packageName, x, y, null, stillAuthorized)

        /** Use the same display-bound Android gesture API as scrolling, even
         * when the App exposes no clickable accessibility nodes. */
        suspend fun pressVirtualDisplay(
            displayId: Int, packageName: String, x: Int, y: Int, holdMs: Int?,
            stillAuthorized: () -> Boolean,
        ): JSONObject = dispatchVirtualGesture(displayId, packageName, x, y, x, y,
            holdMs ?: (android.view.ViewConfiguration.getTapTimeout() / 2).coerceAtLeast(1),
            if (holdMs == null) "accessibility_tap_virtual_display"
            else "accessibility_long_press_virtual_display", stillAuthorized)

        internal fun virtualGesture(
            displayId: Int, width: Int, height: Int, startX: Int, startY: Int,
            endX: Int, endY: Int, durationMs: Int,
        ): GestureDescription {
            require(displayId > 0)
            val path = Path().apply {
                moveTo(LuluPhoneUiGeometry.pixel(startX, width),
                    LuluPhoneUiGeometry.pixel(startY, height))
                if (startX != endX || startY != endY)
                    lineTo(LuluPhoneUiGeometry.pixel(endX, width), LuluPhoneUiGeometry.pixel(endY, height))
            }
            return GestureDescription.Builder().setDisplayId(displayId)
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.toLong())).build()
        }

        private suspend fun dispatchVirtualGesture(
            displayId: Int, packageName: String, startX: Int, startY: Int,
            endX: Int, endY: Int, durationMs: Int, method: String,
            stillAuthorized: () -> Boolean = { true },
        ): JSONObject {
            fun receipt(accepted: Boolean, errorCode: String, detail: String,
                dispatched: Boolean = false, dispatchUncertain: Boolean = false) = JSONObject()
                .put("accepted", accepted).put("actionMethod", method)
                .put("gestureDispatched", dispatched).put("gestureCompleted", accepted)
                .put("dispatchAttempted", dispatched || dispatchUncertain)
                .put("errorCode", errorCode).put("taskCompleted", false)
                .put("verification", detail)
            val service = instance ?: return receipt(false, "accessibility_disconnected",
                "无障碍服务没有连接，没有派发触摸")
            if (Build.VERSION.SDK_INT < 30 || displayId <= 0 || packageName.isBlank())
                return receipt(false, "virtual_gesture_display_invalid",
                    "Android版本或显示屏ID不支持指定屏手势，没有派发触摸")
            val gate = virtualWindowStatus(displayId, packageName)
            if (!LuluVirtualWindowPolicy.allowsGestureOnDisplay(displayId, gate.optString("kind")))
                return receipt(false, "virtual_gesture_window_unverified",
                    "目标App窗口未核实，没有派发触摸")
            val (width, height) = virtualDimensions(service, displayId)
                ?: return receipt(false, "virtual_gesture_dimensions_missing",
                    "虚拟屏幕尺寸无法核实，没有派发触摸")
            val gesture = virtualGesture(displayId, width, height, startX, startY, endX, endY, durationMs)
            return kotlinx.coroutines.withTimeoutOrNull(maxOf(5_000L, durationMs + 1_500L)) {
                suspendCancellableCoroutine<JSONObject> { cont ->
                    val callback = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(description: GestureDescription) {
                            if (cont.isActive) cont.resume(receipt(true, "",
                                "Android已完成独立虚拟屏手势，仍需核对页面效果", dispatched = true))
                        }
                        override fun onCancelled(description: GestureDescription) {
                            if (cont.isActive) cont.resume(receipt(false, "virtual_gesture_cancelled",
                                "Android取消了虚拟屏手势，应用是否收到触摸仍需观察", dispatched = true))
                        }
                    }
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    if (!stillAuthorized()) {
                        cont.resume(receipt(false, "virtual_gesture_authorization_changed", "操作授权已变化，没有派发触摸"))
                        return@suspendCancellableCoroutine
                    }
                    val sent = runCatching {
                        service.dispatchGesture(gesture, callback, Handler(Looper.getMainLooper()))
                    }.getOrElse {
                        if (cont.isActive) cont.resume(receipt(false, "virtual_gesture_dispatch_unknown",
                            "Android未返回明确的派发结果，先观察页面", dispatchUncertain = true))
                        return@suspendCancellableCoroutine
                    }
                    if (!sent && cont.isActive) cont.resume(receipt(false,
                        "virtual_gesture_dispatch_rejected", "Android明确拒绝了这次指定屏手势"))
                }
            } ?: receipt(false, "virtual_gesture_timeout",
                "虚拟屏手势回执超时，应用是否收到触摸仍需观察", dispatchUncertain = true)
        }

        /**
         * Only a focused search editor in this app may submit IME_ENTER.
         * Android API 30+ exposes this action on editable focused nodes.
         * Never fall back to shell keyevents: those fail with INJECT_EVENTS on
         * some devices and can target an unrelated focused screen.
         */
        fun submitVirtualSearch(displayId: Int, packageName: String): JSONObject {
            fun receipt(accepted: Boolean, code: String, detail: String) = JSONObject()
                .put("accepted", accepted)
                .put("displayId", displayId)
                .put("actionMethod", "accessibility_ime_enter_virtual_search")
                .put("errorCode", code)
                .put("taskCompleted", false)
                .put("verification", detail)
            val service = instance ?: return receipt(false, "accessibility_disconnected",
                "无障碍服务未连接；未向任何屏幕提交搜索")
            if (displayId <= 0 || Build.VERSION.SDK_INT < 30 ||
                virtualWindowStatus(displayId, packageName).optString("kind") != "target")
                return receipt(false, "search_window_unverified",
                    "独立虚拟屏的搜索窗口未核实，未提交")
            val roots = ownedVirtualRoots(service, displayId, packageName)
            val editors = roots.flatMap(::visibleEditors)
            val searches = editors.filter(::searchEditor)
            if (!LuluVirtualSearchFieldPolicy.canRecoverUniqueSearchField(
                    searches.size, editors.size - searches.size))
                return receipt(false, "search_focus_unverified", "没有唯一安全搜索框，未提交")
            val field = searches.single()
            if (!field.refresh() || !field.isFocused || !safeEditable(field))
                return receipt(false, "search_focus_unverified", "搜索框已失去焦点，未提交")
            if (field.actionList.none {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                })
                return receipt(false, "search_ime_action_missing",
                    "此应用搜索框没有暴露无障碍回车动作；可观察搜索按钮后点击，未发送输入事件")
            val sent = field.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            return receipt(sent, if (sent) "" else "search_ime_action_rejected",
                if (sent) "已向独立屏搜索框提交一次IME动作；仍需观察结果页面"
                else "应用未接受搜索框的IME动作；未在主屏或Shell兜底重试")
        }

        /** Normalized 0..1000 coordinates for the currently visible display only. */
        fun tapNormalized(x: Int, y: Int): Boolean {
            val service = instance ?: return false
            val metrics = service.resources.displayMetrics
            val path = Path().apply {
                moveTo(LuluPhoneUiGeometry.pixel(x, metrics.widthPixels),
                    LuluPhoneUiGeometry.pixel(y, metrics.heightPixels))
            }
            return service.dispatchGesture(
                GestureDescription.Builder().addStroke(
                    GestureDescription.StrokeDescription(path, 0, 120)).build(),
                null, null)
        }

        fun swipeNormalized(
            startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long,
        ): Boolean {
            val service = instance ?: return false
            val metrics = service.resources.displayMetrics
            val path = Path().apply {
                moveTo(LuluPhoneUiGeometry.pixel(startX, metrics.widthPixels),
                    LuluPhoneUiGeometry.pixel(startY, metrics.heightPixels))
                lineTo(LuluPhoneUiGeometry.pixel(endX, metrics.widthPixels),
                    LuluPhoneUiGeometry.pixel(endY, metrics.heightPixels))
            }
            return service.dispatchGesture(
                GestureDescription.Builder().addStroke(
                    GestureDescription.StrokeDescription(path, 0, durationMs)).build(),
                null, null)
        }

        /** No clipboard tricks; only a focused non-password editable node. */
        fun typeIntoFocusedField(value: String): Boolean {
            val service = instance ?: return false
            val root = service.rootInActiveWindow ?: return false
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            if (!node.isEditable || node.isPassword || !node.isVisibleToUser) return false
            val extras = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, extras)
        }

        /** Read back ONLY the currently focused ordinary main-screen editor.
         * A matching word elsewhere in chat history is never proof of typing. */
        fun focusedMainEditorMatches(packageName: String, expected: String): Boolean {
            val service = instance ?: return false
            if (packageName.isBlank() || expected.isBlank()) return false
            val root = service.rootInActiveWindow ?: return false
            if (root.packageName?.toString() != packageName) return false
            val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            return field.refresh() && field.isFocused && field.isEditable &&
                !field.isPassword && field.isVisibleToUser &&
                field.packageName?.toString() == packageName &&
                !field.isShowingHintText && field.text?.toString() == expected
        }

        fun scrollVisible(direction: String): Boolean {
            val service = instance ?: return false
            val action = when (direction) {
                "forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> error("direction应为forward或backward")
            }
            val root = service.rootInActiveWindow ?: return false
            var first: AccessibilityNodeInfo? = null
            fun scan(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 32 || first != null) return
                if (node.isScrollable && node.isVisibleToUser &&
                    node.actionList.any { it.id == action }) {
                    first = node
                    return
                }
                for (i in 0 until node.childCount) scan(node.getChild(i), depth + 1)
            }
            scan(root, 0)
            return first?.performAction(action) == true
        }

        /** Bounded control hints. Password content is never exposed. */
        fun controls(): JSONArray {
            val result = JSONArray()
            val service = instance ?: return result
            // Accessibility focus can be on another display, even in the same
            // package. Hints for owner snapshots must use the owner's root too.
            val windows = service.ownerDisplayWindows()
            val foreground = windows.ownerForegroundWindow()
            val root = foreground?.root ?: run {
                // Before API 30 there is no display ID. Focus alone cannot
                // identify a control: require an unambiguous primary window,
                // then match its ID to the active root. Never inspect behind it.
                if (Build.VERSION.SDK_INT < 30 && (foreground == null || foreground.id < 0 ||
                        windows.count { it.id == foreground.id } != 1)) return result
                service.activeOwnerRoot(foreground)
            } ?: return result
            val metrics = service.resources.displayMetrics
            var visited = 0
            fun normalize(position: Int, extent: Int): Int =
                if (extent > 0) (position.toLong() * 1000 / extent)
                    .toInt().coerceIn(0, 1000) else 0
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 30 || result.length() >= 70 || visited++ >= 320) return
                if (node.isVisibleToUser &&
                    (node.isClickable || node.isScrollable || node.isEditable)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    result.put(JSONObject()
                        .put("text", if (node.isPassword) "" else node.text?.toString()?.take(100).orEmpty())
                        .put("description", if (node.isPassword) "" else node.contentDescription?.toString()?.take(80).orEmpty())
                        .put("bounds1000", JSONArray()
                            .put(normalize(rect.left, metrics.widthPixels))
                            .put(normalize(rect.top, metrics.heightPixels))
                            .put(normalize(rect.right, metrics.widthPixels))
                            .put(normalize(rect.bottom, metrics.heightPixels)))
                        .put("clickable", node.isClickable)
                        .put("scrollable", node.isScrollable)
                        .put("editable", node.isEditable && !node.isPassword))
                }
                for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
            }
            walk(root, 0)
            return result
        }

        fun clickFirstText(text: String): Boolean {
            val service = instance ?: return false
            val clean = text.trim()
            if (clean.isBlank()) return false
            val nodes = service.rootInActiveWindow?.findAccessibilityNodeInfosByText(clean).orEmpty()
            return nodes.firstOrNull { it.isVisibleToUser && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) } != null
        }
    }
}

data class AccessibilitySnapshot(
    val connected: Boolean = false,
    val packageName: String = "",
    val windowTitle: String = "",
    val visibleText: String = "",
    val capturedAt: Instant? = null,
)

enum class LuluScreenAction { Back, Home, Recents, Notifications, QuickSettings }

/** Keep editable amounts, passwords and embedded foreign subtrees out of
 * payment evidence. Other accessibility consumers keep their own semantics. */
internal fun AccessibilityNodeInfo.collectLedgerText(ownerPackage: String) =
    collectVisibleText(maxNodes = 220, maxChars = 3_000, ledgerOwner = ownerPackage)

/** Hard cap both node visits AND emitted text. Some WebViews and feed
 * pages expose thousands of unlabelled nodes: a limit on the number of unique
 * text lines alone does not bound main-thread scanning or allocations. */
private fun AccessibilityNodeInfo?.collectVisibleText(
    maxNodes: Int = 420, maxChars: Int = 6_000, ledgerOwner: String? = null,
): String {
    val root = this ?: return ""
    val lines = LinkedHashSet<String>()
    var visited = 0
    var characters = 0
    fun add(value: CharSequence?) {
        if (value == null || characters >= maxChars) return
        // Avoid materializing multi-megabyte Spannable/web text attributes.
        val segment = value.subSequence(0, minOf(value.length, maxChars - characters + 1))
            .toString().trim()
        if (segment.isNotEmpty() && lines.add(segment)) {
            characters += segment.length + 1
        }
    }
    fun walk(node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 24 || visited++ >= maxNodes ||
            characters >= maxChars) return
        if (!node.isVisibleToUser) return
        if (ledgerOwner != null && (node.isEditable || node.isPassword || node.packageName?.toString() != ledgerOwner)) return
        add(node.text)
        add(node.contentDescription)
        for (index in 0 until node.childCount) {
            if (visited >= maxNodes || characters >= maxChars) break
            walk(node.getChild(index), depth + 1)
        }
    }
    walk(root, 0)
    return lines.joinToString("\n").take(maxChars)
}
