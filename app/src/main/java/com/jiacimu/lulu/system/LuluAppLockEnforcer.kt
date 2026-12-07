package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/** Real-display app lock. Neither foreground events nor this short probe interval runs the model. */
internal class LuluAppLockEnforcer(private val service: LuluAccessibilityService) {
    private val handler = Handler(Looper.getMainLooper())
    private val notice = LuluAppLockNotice(service)
    private val attempt = LuluAppLockAttempt()
    private val watchdog = Runnable { scan() }
    private var normalEventTimeout: Long? = null
    private var lease: String? = null
    private var receipt: Receipt? = null
    private var fastVerification: Runnable? = null
    private var lastContentScanAt = -1L
    private var windowHint: LuluLockWindowHint? = null
    private var screenReceiverRegistered = false
    private val power = service.getSystemService(PowerManager::class.java)
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private fun interactive(): Boolean =
        power?.isInteractive == true && keyguard?.isKeyguardLocked == false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> suspendScanning()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> scan()
            }
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        ContextCompat.registerReceiver(service, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
    }

    private fun suspendScanning() {
        handler.removeCallbacks(watchdog)
        windowHint = null
        lastContentScanAt = -1L
        resetVisit()
        notice.dismiss()
        setFastEvents(false)
    }

    private data class Foreground(val pkg: String, val windowId: Int)
    private data class Receipt(val session: String, val role: String, val pkg: String, val mode: String,
        var accepted: Boolean, val visitId: String = java.util.UUID.randomUUID().toString(),
        val attemptedAt: Long = System.currentTimeMillis())

    private data class Verification(val visitId: String, val windowId: Int)

    private fun startVisit(id: String, role: String, pkg: String, mode: String, accepted: Boolean,
        action: LuluAppLockAttempt.Action, windowId: Int) {
        val visit = Receipt(id, role, pkg, mode, accepted)
        receipt = visit
        val delay = LuluAppLockAttempt.initialVerificationDelay(action, accepted, firstDispatch = true)
        if (delay != null) {
            clearFastVerification()
            val verification = Verification(visit.visitId, windowId)
            val probe = Runnable {
                fastVerification = null
                if (interactive() && receipt?.visitId == verification.visitId) scan(verification)
            }
            fastVerification = probe
            handler.postDelayed(probe, delay)
        }
        LuluStrictMode.recordAppLockAttempt(service, id, role, pkg, mode, accepted, visit.visitId)
    }

    private fun clearFastVerification() {
        fastVerification?.let(handler::removeCallbacks)
        fastVerification = null
    }

    fun refresh() {
        if (Looper.myLooper() == Looper.getMainLooper()) scan()
        else handler.post { scan() }
    }

    fun onWindow(event: AccessibilityEvent) {
        if (lease == null || !interactive()) return
        if (Build.VERSION.SDK_INT >= 30 && event.displayId != Display.DEFAULT_DISPLAY) return
        val now = SystemClock.uptimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Unit
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> Unit
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (lastContentScanAt >= 0 && now - lastContentScanAt < 750L) return
                lastContentScanAt = now
            }
            else -> return
        }
        // A recent event is only a candidate; the display-0 window ID and
        // application-window type must still be verified before acting.
        if (Build.VERSION.SDK_INT >= 30 &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            if (pkg.isNotBlank() && event.windowId >= 0 &&
                now - event.eventTime in 0L..500L) {
                windowHint = LuluLockWindowHint(pkg, event.windowId, event.eventTime)
            }
        }
        scan()
    }

    private fun scan(verification: Verification? = null) {
        handler.removeCallbacks(watchdog)
        if (!LuluAccessibilityService.isBound(service)) {
            close()
            return
        }
        val session = LuluStrictMode.active(service)?.takeIf { LuluStrictMode.usesFastEnforcer(it.optString("mode")) }
        if (session == null || !LuluScreenAwareness.directReturnAllowed(service)) {
            close()
            return
        }
        val id = session.optString("id")
        val endsAt = session.optLong("endsAt")
        val remaining = endsAt - System.currentTimeMillis()
        if (remaining <= 0) {
            close()
            return
        }
        val mode = session.optString("mode")
        val currentLease = "$id:$endsAt:$mode:${session.optJSONArray("exceptPackages")}:${session.optJSONArray("blockedPackages")}"
        if (lease != currentLease) {
            if (!androidx.core.app.NotificationManagerCompat.from(service).areNotificationsEnabled()) {
                close()
                LuluStrictMode.stop(service, id, "监督通知已关闭")
                return
            }
            lease = currentLease
            resetVisit()
            notice.dismiss()
        }
        registerScreenReceiver()
        if (!interactive()) {
            suspendScanning()
            return
        }
        setFastEvents(true)
        // Window switches still enforce immediately. The watchdog is only a
        // recovery probe, not the normal trigger for a new blocked visit.
        handler.postDelayed(watchdog, minOf(remaining, 1_000L))
        // An accessibility overlay emits events under our own package too.
        // Only actual owner Activity/window visibility is a reason to reset.
        if (LuluAccessibilityService.ownerAppVisible(service)) {
            resetVisit()
            LuluStrictMode.reportEnforcement(id, "露露机自身始终放行")
            return
        }
        val foreground = focusedWindow()
        if (foreground == null) {
            notice.removeCover()
            LuluStrictMode.reportEnforcement(id, "等待主屏窗口识别，尚未确认拦截")
            return
        }
        val pkg = foreground.pkg
        if (receipt?.pkg != pkg) finishVisit(pkg)
        // The one-shot probe verifies the original visit and must not act on
        // another window. The normal event/watchdog path handles a new visit.
        if (verification != null && (receipt?.visitId != verification.visitId ||
                foreground.windowId != verification.windowId)) return
        val blocked = session.optJSONArray("blockedPackages")
        val exceptions = session.optJSONArray("exceptPackages")
        val blockedSet = (0 until (blocked?.length() ?: 0)).map { blocked!!.optString(it) }.toSet()
        val exceptionSet = (0 until (exceptions?.length() ?: 0)).map { exceptions!!.optString(it) }.toSet()
        val launcher = LuluAccessibilityService.ownerHomePackage(service)
        if (launcher == null) {
            resetVisit()
            LuluStrictMode.reportEnforcement(id, "无法确认默认桌面，暂停拦截")
            return
        }
        val protected = pkg == launcher || pkg == "android" || LuluScreenAwareness.isExcluded(service, pkg)
        if (!LuluStrictMode.shouldReturn(mode, pkg, service.packageName, exceptionSet, protected, blockedSet)) {
            resetVisit()
            return
        }
        if (!androidx.core.app.NotificationManagerCompat.from(service).areNotificationsEnabled()) {
            close()
            LuluStrictMode.stop(service, id, "监督通知已关闭")
            return
        }
        if (LuluAccessibilityService.ownerAppVisible(service)) {
            resetVisit()
            return
        }
        val now = SystemClock.elapsedRealtime()
        when (val action = attempt.observe(pkg, foreground.windowId, now,
                homeFirst = LuluStrictMode.isBlanketMode(mode))) {
            LuluAppLockAttempt.Action.BACK -> {
                notice.showCover()
                val accepted = if (LuluAccessibilityService.ownerAppVisible(service)) false
                    else service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                startVisit(id, session.optString("characterId"), pkg, mode, accepted, action, foreground.windowId)
                LuluStrictMode.reportEnforcement(id, "已尝试返回 $pkg；系统接收=$accepted，等待核实")
                notice.show(pkg, endsAt, session.optString("goal"))
                if (!accepted) {
                    attempt.backRejected(now)
                    handler.removeCallbacks(watchdog)
                    handler.post(watchdog)
                }
            }
            LuluAppLockAttempt.Action.HOME -> {
                if (mode == "home") notice.showCover()
                val first = receipt == null
                val accepted = LuluAccessibilityService.requestOwnerHome()
                if (first) {
                    startVisit(id, session.optString("characterId"), pkg, mode, accepted, action, foreground.windowId)
                    notice.show(pkg, endsAt, session.optString("goal"))
                } else receipt?.let { it.accepted = it.accepted || accepted }
                LuluStrictMode.reportEnforcement(id, "已尝试切回桌面：$pkg；系统接收=$accepted，等待核实")
            }
            LuluAppLockAttempt.Action.NONE -> Unit
        }
    }

    private fun focusedWindow(): Foreground? {
        val windows = if (Build.VERSION.SDK_INT >= 30)
            service.windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY).orEmpty() else service.windows.orEmpty()
        val window = windows.asSequence().filter {
            // Status/navigation bars can be permanently above the app without
            // owning focus. Keep real active system dialogs as safety barriers.
            (it.isActive || it.isFocused || it.type == AccessibilityWindowInfo.TYPE_APPLICATION) &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        }.sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive || it.isFocused }
            .thenByDescending { it.layer }).firstOrNull() ?: return null
        // Only fall back to a matching, verified real-display application event.
        val pkg = window.root?.packageName?.toString()?.takeIf(String::isNotBlank)
            ?: windowHint?.resolve(window.id,
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (window.isActive || window.isFocused), SystemClock.uptimeMillis())
            ?: return null
        return Foreground(pkg, window.id)
    }

    private fun finishVisit(after: String) {
        val previous = receipt ?: return
        clearFastVerification()
        receipt = null
        LuluStrictMode.recordAppLockObservation(service, previous.session, previous.role,
            previous.pkg, after, previous.accepted, previous.mode, previous.visitId, previous.attemptedAt)
    }

    private fun resetVisit() {
        // A screen-off, service stop or lease change is not proof of an exit.
        if (receipt != null) finishVisit("")
        receipt = null
        attempt.observe(null, -1, 0)
        notice.removeCover()
    }

    private fun setFastEvents(enabled: Boolean) {
        val info = service.serviceInfo ?: return
        if (enabled && normalEventTimeout == null) {
            normalEventTimeout = info.notificationTimeout
            info.notificationTimeout = 0
            runCatching { service.serviceInfo = info }
        } else if (!enabled) {
            val previous = normalEventTimeout ?: return
            normalEventTimeout = null
            info.notificationTimeout = previous
            runCatching { service.serviceInfo = info }
        }
    }

    fun close() {
        handler.removeCallbacksAndMessages(null)
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { service.unregisterReceiver(screenReceiver) }
        }
        lease = null
        windowHint = null
        lastContentScanAt = -1L
        resetVisit()
        notice.dismiss()
        setFastEvents(false)
    }
}
