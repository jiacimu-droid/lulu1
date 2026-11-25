package com.jiacimu.lulu.system

/** Paces actions within one blocked foreground visit without delaying a new visit. */
internal class LuluAppLockAttempt {
    enum class Action { NONE, BACK, HOME }

    private var target: String? = null
    private var windowId = -1
    private var nextActionAt = 0L

    fun observe(blockedPackage: String?, observedWindow: Int, now: Long): Action {
        if (blockedPackage == null) {
            target = null
            return Action.NONE
        }
        if (target != blockedPackage) {
            target = blockedPackage
            windowId = observedWindow
            nextActionAt = now + 150L
            return Action.BACK
        }
        if (windowId == observedWindow && now < nextActionAt) return Action.NONE
        windowId = observedWindow
        nextActionAt = now + 400L
        return Action.HOME
    }

    fun backRejected(now: Long) {
        nextActionAt = now
    }
}
