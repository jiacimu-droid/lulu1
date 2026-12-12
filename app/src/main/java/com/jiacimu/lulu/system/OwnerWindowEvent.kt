package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * The framework owns the event. Only pass this proof synchronously to observers
 * of the same callback. Do not cache a window ID across display changes.
 */
internal class OwnerWindowEvent private constructor(val event: AccessibilityEvent) {
    enum class Origin { OWNER, SECONDARY, UNKNOWN }

    companion object {
        fun verify(service: AccessibilityService?, event: AccessibilityEvent): OwnerWindowEvent? =
            if (origin(service, event) == Origin.OWNER) OwnerWindowEvent(event) else null

        private fun display(id: Int): Origin = when {
            id == Display.DEFAULT_DISPLAY -> Origin.OWNER
            id > Display.DEFAULT_DISPLAY -> Origin.SECONDARY
            else -> Origin.UNKNOWN
        }

        fun origin(service: AccessibilityService?, event: AccessibilityEvent): Origin {
            // AccessibilityRecord.getDisplayId arrived in 33, not in 30.
            if (Build.VERSION.SDK_INT >= 33) return display(event.displayId)
            if (service == null) return Origin.UNKNOWN
            val id = event.windowId
            if (id < 0) return Origin.UNKNOWN
            try {
                if (Build.VERSION.SDK_INT < 30) {
                    // getWindows() exposes only the default display. Do not use
                    // a matching package or focus alone as proof of origin.
                    return if (service.windows.orEmpty().singleOrNull { it.id == id } != null)
                        Origin.OWNER else Origin.UNKNOWN
                }
                // Android 11–12L: match exactly one live window, checking both
                // the display bucket and the window metadata. No root/tree read.
                val windows = service.windowsOnAllDisplays
                var found: Int? = null
                for (i in 0 until windows.size()) {
                    val bucket = windows.keyAt(i)
                    for (window in windows.valueAt(i).orEmpty()) {
                        if (window.id != id) continue
                        if (found != null || bucket != window.displayId) return Origin.UNKNOWN
                        found = bucket
                    }
                }
                return display(found ?: return Origin.UNKNOWN)
            } catch (_: SecurityException) {
                return Origin.UNKNOWN
            } catch (_: IllegalStateException) {
                return Origin.UNKNOWN
            }
        }
    }
}

/** Keep system dialogs in the returned list. Never look through a barrier by
 * selectively removing windows with inconsistent owner-display metadata. */
internal fun AccessibilityService.ownerDisplayWindows(): List<AccessibilityWindowInfo> {
    if (Build.VERSION.SDK_INT < 30) return windows.orEmpty()
    val primary = windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY).orEmpty()
    return if (primary.all { it.displayId == Display.DEFAULT_DISPLAY }) primary else emptyList()
}
