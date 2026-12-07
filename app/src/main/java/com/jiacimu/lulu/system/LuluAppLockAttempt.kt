package com.jiacimu.lulu.system

/** Paces actions within one blocked foreground visit without delaying a new visit. */
internal class LuluAppLockAttempt {
    enum class Action { NONE, BACK, HOME }

    companion object {
        private const val BACK_SETTLE_MS = 150L
        private const val HOME_SETTLE_MS = 400L

        /** Only the initial, accepted dispatch gets a short verification. */
        fun initialVerificationDelay(action: Action, accepted: Boolean, firstDispatch: Boolean): Long? =
            if (!accepted || !firstDispatch) null else when (action) {
                Action.BACK -> BACK_SETTLE_MS
                Action.HOME -> HOME_SETTLE_MS
                Action.NONE -> null
            }
    }

    private var target: String? = null
    private var windowId = -1
    private var nextActionAt = 0L

    fun observe(blockedPackage: String?, observedWindow: Int, now: Long, homeFirst: Boolean = false): Action {
        if (blockedPackage == null) {
            target = null
            return Action.NONE
        }
        if (target != blockedPackage) {
            target = blockedPackage
            windowId = observedWindow
            nextActionAt = now + (if (homeFirst) HOME_SETTLE_MS else BACK_SETTLE_MS)
            return if (homeFirst) Action.HOME else Action.BACK
        }
        if (windowId == observedWindow && now < nextActionAt) return Action.NONE
        windowId = observedWindow
        nextActionAt = now + HOME_SETTLE_MS
        return Action.HOME
    }

    fun backRejected(now: Long) {
        nextActionAt = now
    }
}

/** A short-lived real-display event hint never overrides an observed root or system dialog. */
internal data class LuluLockWindowHint(val pkg: String, val windowId: Int, val eventAt: Long) {
    fun resolve(currentWindowId: Int, activeApplication: Boolean, now: Long): String? =
        pkg.takeIf { it.isNotBlank() && activeApplication && windowId == currentWindowId &&
            now - eventAt in 0L..500L }
}
