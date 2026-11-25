package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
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

    private data class Foreground(val pkg: String, val windowId: Int)
    private data class Receipt(val session: String, val role: String, val pkg: String, var accepted: Boolean)

    fun refresh() {
        if (Looper.myLooper() == Looper.getMainLooper()) scan()
        else handler.post { scan() }
    }

    fun onWindow(event: AccessibilityEvent) {
        if (lease == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (Build.VERSION.SDK_INT >= 30 && event.displayId > Display.DEFAULT_DISPLAY) return
        scan()
    }

    private fun scan() {
        handler.removeCallbacks(watchdog)
        if (!LuluAccessibilityService.isBound(service)) {
            close()
            return
        }
        val session = LuluStrictMode.active(service)?.takeIf { it.optString("mode") == "home" }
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
        val currentLease = "$id:$endsAt"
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
        setFastEvents(true)
        val interactive = service.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            service.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
        handler.postDelayed(watchdog, minOf(remaining, if (interactive) 180L else 1000L))
        if (!interactive) {
            resetVisit()
            notice.dismiss()
            return
        }
        val foreground = focusedWindow()
        if (foreground == null) {
            notice.removeCover()
            return
        }
        val pkg = foreground.pkg
        if (receipt?.pkg != pkg) finishVisit(pkg)
        val blocked = session.optJSONArray("blockedPackages")
        val exceptions = session.optJSONArray("exceptPackages")
        val targeted = blocked != null && (0 until blocked.length()).any { blocked.optString(it) == pkg }
        val excepted = exceptions != null && (0 until exceptions.length()).any { exceptions.optString(it) == pkg }
        if (!targeted || excepted || pkg == service.packageName ||
            pkg == LuluAccessibilityService.ownerHomePackage(service) || LuluScreenAwareness.isExcluded(service, pkg)) {
            resetVisit()
            return
        }
        if (!androidx.core.app.NotificationManagerCompat.from(service).areNotificationsEnabled()) {
            close()
            LuluStrictMode.stop(service, id, "监督通知已关闭")
            return
        }
        val now = SystemClock.elapsedRealtime()
        when (attempt.observe(pkg, foreground.windowId, now)) {
            LuluAppLockAttempt.Action.BACK -> {
                notice.showCover()
                val accepted = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                receipt = Receipt(id, session.optString("characterId"), pkg, accepted)
                notice.show(pkg, endsAt, session.optString("goal"))
                if (!accepted) {
                    attempt.backRejected(now)
                    handler.removeCallbacks(watchdog)
                    handler.post(watchdog)
                }
            }
            LuluAppLockAttempt.Action.HOME -> {
                notice.showCover()
                val accepted = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                receipt?.let { it.accepted = it.accepted || accepted }
            }
            LuluAppLockAttempt.Action.NONE -> Unit
        }
    }

    private fun focusedWindow(): Foreground? {
        val windows = if (Build.VERSION.SDK_INT >= 30)
            service.windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY).orEmpty() else service.windows.orEmpty()
        val window = windows.asSequence().filter {
            (it.isActive || it.isFocused) && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        }.maxByOrNull { it.layer } ?: return null
        val pkg = window.root?.packageName?.toString()?.takeIf(String::isNotBlank) ?: return null
        return Foreground(pkg, window.id)
    }

    private fun finishVisit(after: String) {
        val previous = receipt ?: return
        receipt = null
        LuluStrictMode.recordAppLockObservation(service, previous.session, previous.role,
            previous.pkg, after, previous.accepted)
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
        lease = null
        resetVisit()
        notice.dismiss()
        setFastEvents(false)
    }
}
