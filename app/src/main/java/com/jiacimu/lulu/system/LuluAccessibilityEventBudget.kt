package com.jiacimu.lulu.system

/** Limits expensive accessibility tree reads caused by high-frequency
 * TYPE_WINDOW_CONTENT_CHANGED / text/scroll events. This controls only the
 * passive main-display state feed; explicit owner-authorized observeDisplay
 * and tool actions are never throttled. */
internal class LuluAccessibilityEventBudget(
    private val minReadIntervalMs: Long = 750L,
    private val packageSwitchIntervalMs: Long = 220L,
) {
    private var lastObservedPackage: String? = null
    private var lastReadAtMs: Long = Long.MIN_VALUE

    fun shouldRead(eventPackage: String, nowMs: Long): Boolean {
        if (eventPackage.isBlank()) return false
        val previous = lastReadAtMs
        val elapsed = if (previous == Long.MIN_VALUE || nowMs < previous) Long.MAX_VALUE
            else nowMs - previous
        val interval = if (lastObservedPackage != eventPackage)
            packageSwitchIntervalMs else minReadIntervalMs
        if (elapsed < interval) return false
        lastObservedPackage = eventPackage
        lastReadAtMs = nowMs
        return true
    }

    fun reset() {
        lastObservedPackage = null
        lastReadAtMs = Long.MIN_VALUE
    }
}

/** Passive metadata is not a screen observation. Root identity is only
 * reverified if the reported owner package/window or its title has changed. */
internal class LuluPassiveWindowIdentity {
    private data class Window(val pkg: String, val id: Int, val title: String, val rootId: Int)
    private var verified: Window? = null

    fun needsVerification(pkg: String, id: Int, title: String): Boolean {
        if (pkg.isBlank()) return false
        val old = verified ?: return true
        return old.pkg != pkg || (id >= 0 && old.id != id) || old.title != title
    }

    /** Report a true owner-root transition, not a different event source. */
    fun verified(pkg: String, id: Int, title: String, rootId: Int = id): Boolean {
        val old = verified?.takeIf { it.pkg == pkg }
        verified = Window(pkg, if (id >= 0) id else old?.id ?: -1, title,
            if (rootId >= 0) rootId else old?.rootId ?: -1)
        return old == null || old.title != title || (rootId >= 0 && rootId != old.rootId)
    }

    fun reset() { verified = null }
}

/** One leading and one trailing sample per pending payment burst. Hot
 * subtree events can indicate an actual payment even without event text, so
 * only the full, verified root text is eligible for exact deduplication. */
internal class LuluLedgerSampleBudget {
    data class Target(val pkg: String, val windowId: Int) {
        fun sameWindow(other: Target): Boolean =
            pkg == other.pkg && (windowId < 0 || other.windowId < 0 || windowId == other.windowId)
    }
    private data class Acknowledged(val target: Target, val text: String, val at: Long, val receipt: Boolean)
    private var acknowledged: Acknowledged? = null

    fun recentDuplicate(target: Target, text: String, nowMs: Long): Boolean? {
        val previous = acknowledged ?: return null
        return previous.receipt.takeIf {
            target.windowId >= 0 && previous.target == target && previous.text == text &&
                nowMs >= previous.at && nowMs - previous.at < 1_000L
        }
    }

    fun acknowledge(target: Target, text: String, nowMs: Long, receipt: Boolean) {
        acknowledged = Acknowledged(target, text, nowMs, receipt)
    }

    fun reset() { acknowledged = null }
}

/** A verified eager sample and a delayed leading sample are mutually
 * exclusive, even when callbacks keep arriving during settlement. */
internal class LuluLedgerReadCycle {
    private var followup: Boolean? = null

    fun busy(): Boolean = followup != null

    fun schedule(isFollowup: Boolean): Long {
        followup = isFollowup
        return if (isFollowup) 750L else 150L
    }

    fun begin(): Boolean? {
        val pending = followup ?: return null
        followup = null
        return pending
    }

    fun reset() { followup = null }
}
