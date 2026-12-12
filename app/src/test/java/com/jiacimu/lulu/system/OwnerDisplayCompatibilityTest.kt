@file:Suppress("DEPRECATION")

package com.jiacimu.lulu.system

import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.jiacimu.lulu.system.OwnerWindowEvent.Origin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

internal fun syntheticWindow(id: Int, display: Int) = AccessibilityWindowInfo.obtain().apply {
    shadowOf(this).setId(id)
    shadowOf(this).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
    if (Build.VERSION.SDK_INT >= 30) shadowOf(this).setDisplayId(display)
}

internal fun syntheticEvent(id: Int, display: Int, pkg: String = "example.fixture") =
    AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
        packageName = pkg
        shadowOf(this).setWindowId(id)
        if (Build.VERSION.SDK_INT >= 33) ReflectionHelpers.setField(this, "mSourceDisplayId", display)
    }

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class OwnerDisplayCompatibilityTest {
    @Test @Config(sdk = [29])
    fun legacyRequiresAUniqueWindowWithoutAnyModernDisplayGetter() {
        val service = LuluAccessibilityService()
        val event = syntheticEvent(3, 0)
        assertNull(OwnerWindowEvent.verify(service, event))
        shadowOf(service).setWindows(listOf(syntheticWindow(3, 0)))
        assertSame(event, OwnerWindowEvent.verify(service, event)?.event)
        shadowOf(service).setWindows(listOf(syntheticWindow(3, 0), syntheticWindow(3, 0)))
        assertNull(OwnerWindowEvent.verify(service, event))
        assertNull(OwnerWindowEvent.verify(service, syntheticEvent(-1, 0)))
    }

    @Test @Config(sdk = [30, 31, 32])
    fun windowMustBePresentUniqueAndConsistentWithItsCurrentBucket() {
        val service = LuluAccessibilityService()
        val event = syntheticEvent(12, 0)
        val owner = syntheticWindow(12, 0)
        val other = syntheticWindow(27, 4)
        assertEquals(Origin.UNKNOWN, OwnerWindowEvent.origin(null, event))
        shadowOf(service).setWindows(listOf(owner))
        shadowOf(service).setWindowsOnDisplay(4, listOf(other))
        assertEquals(Origin.OWNER, OwnerWindowEvent.origin(service, event))
        assertEquals(Origin.SECONDARY, OwnerWindowEvent.origin(service, syntheticEvent(27, 4)))
        assertEquals(Origin.UNKNOWN, OwnerWindowEvent.origin(service, syntheticEvent(28, 0)))
        assertEquals(Origin.UNKNOWN, OwnerWindowEvent.origin(service, syntheticEvent(-1, 0)))
        // The package is unchanged, but window 12 is now ambiguous, then moves off display 0.
        shadowOf(service).setWindowsOnDisplay(4, listOf(syntheticWindow(12, 4)))
        assertNull(OwnerWindowEvent.verify(service, event))
        shadowOf(service).setWindows(emptyList())
        assertEquals(Origin.SECONDARY, OwnerWindowEvent.origin(service, event))
        shadowOf(service).setWindowsOnDisplay(4, emptyList())
        shadowOf(service).setWindows(listOf(syntheticWindow(12, 4)))
        assertEquals(Origin.UNKNOWN, OwnerWindowEvent.origin(service, event))
        assertTrue(service.ownerDisplayWindows().isEmpty())
        shadowOf(service).setWindows(listOf(owner))
        assertEquals(Origin.OWNER, OwnerWindowEvent.origin(service, event))
    }

    @Test @Config(sdk = [33, 35])
    fun modernUsesExplicitEventDisplayAndUnknownIsNeverOwner() {
        val service = LuluAccessibilityService()
        shadowOf(service).setWindows(listOf(syntheticWindow(8, 0)))
        assertEquals(Origin.OWNER, OwnerWindowEvent.origin(service, syntheticEvent(8, 0)))
        assertEquals(Origin.SECONDARY, OwnerWindowEvent.origin(service, syntheticEvent(8, 7)))
        assertEquals(Origin.UNKNOWN, OwnerWindowEvent.origin(service, syntheticEvent(8, -1)))
    }
}
