@file:Suppress("DEPRECATION")

package com.jiacimu.lulu.system

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class OwnerDisplayServiceTest {
    private val controller = Robolectric.buildService(LuluAccessibilityService::class.java)
    private val instance = LuluAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private lateinit var service: LuluAccessibilityService

    @Before fun attachSyntheticService() {
        assertNull(instance.get(null))
        service = controller.create().get()
        instance.set(null, service)
    }

    @After fun detachSyntheticService() {
        instance.set(null, null)
        controller.destroy()
    }

    private fun root(window: AccessibilityWindowInfo, pkg: String): AccessibilityNodeInfo {
        val node = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            text = "synthetic-" + pkg
            isVisibleToUser = true
            isClickable = true
        }
        shadowOf(node).setAccessibilityWindowInfo(window)
        shadowOf(window).setRoot(node)
        return node
    }

    @Test @Config(sdk = [28, 29, 30, 32, 33])
    fun ownerForegroundAndObservationNeverBorrowSecondaryContent() {
        val owner = syntheticWindow(6, 0)
        val node = root(owner, "fixture.one")
        val keyboard = syntheticWindow(7, 0)
        shadowOf(keyboard).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        shadowOf(keyboard).setLayer(90)
        root(keyboard, "fixture.ime")
        shadowOf(service).setWindows(listOf(keyboard, owner))
        if (Build.VERSION.SDK_INT >= 30) {
            val other = syntheticWindow(9, 3)
            shadowOf(other).setLayer(200)
            val secondary = root(other, "fixture.secondary")
            shadowOf(service).setWindowsOnDisplay(3, listOf(other))
            shadowOf(service).setRootInActiveWindow(secondary)
        }
        assertEquals("fixture.one", LuluAccessibilityService.ownerForegroundPackage())
        val snapshot = LuluAccessibilityService.observe()
        assertEquals("fixture.one", snapshot.packageName)
        assertEquals("synthetic-fixture.one", snapshot.visibleText)
        assertEquals("synthetic-fixture.one", LuluAccessibilityService.controls().getJSONObject(0).getString("text"))
        shadowOf(service).setWindows(emptyList())
        assertNull(LuluAccessibilityService.ownerForegroundPackage())
        assertTrue(LuluAccessibilityService.observe().visibleText.isEmpty())
        assertEquals(0, LuluAccessibilityService.controls().length())
        shadowOf(service).setRootInActiveWindow(node)
        assertEquals("fixture.one", LuluAccessibilityService.observe().packageName)
        if (Build.VERSION.SDK_INT >= 30) {
            assertEquals("synthetic-fixture.one", LuluAccessibilityService.controls().getJSONObject(0).getString("text"))
        } else {
            assertEquals(0, LuluAccessibilityService.controls().length())
        }
        instance.set(null, null)
        assertFalse(LuluAccessibilityService.observe().connected)
        assertNull(LuluAccessibilityService.ownerForegroundPackage())
    }

    @Test @Config(sdk = [28, 29])
    fun legacyControlFallbackRequiresOneMatchingPrimaryWindow() {
        // The default window list can be stale or contain a window without
        // its own root. Only one matching top window authenticates focus.
        val active = root(syntheticWindow(6, 0), "fixture.one")
        ReflectionHelpers.setField(active, "mWindowId", 6)
        shadowOf(service).setRootInActiveWindow(active)
        assertEquals(6, service.rootInActiveWindow?.windowId)
        shadowOf(service).setWindows(emptyList())
        assertEquals(0, LuluAccessibilityService.controls().length())
        shadowOf(service).setWindows(listOf(syntheticWindow(7, 0)))
        assertEquals(0, LuluAccessibilityService.controls().length())
        shadowOf(service).setWindows(listOf(syntheticWindow(6, 0), syntheticWindow(6, 0)))
        assertEquals(0, LuluAccessibilityService.controls().length())
        shadowOf(service).setWindows(listOf(syntheticWindow(6, 0)))
        assertEquals("synthetic-fixture.one", LuluAccessibilityService.controls().getJSONObject(0).getString("text"))
    }

    @Test @Config(sdk = [30, 33])
    fun ownerControlsUseDisplayNotPackageOrAccessibilityFocus() {
        val owner = syntheticWindow(4, 0)
        root(owner, "fixture.shared")
        val other = syntheticWindow(9, 3)
        val active = root(other, "fixture.shared").apply { text = "secondary-control" }
        shadowOf(service).setWindows(listOf(owner))
        shadowOf(service).setWindowsOnDisplay(3, listOf(other))
        shadowOf(service).setRootInActiveWindow(active)
        assertEquals("secondary-control", service.rootInActiveWindow?.text)
        val hints = LuluAccessibilityService.controls()
        assertEquals(1, hints.length())
        assertEquals("synthetic-fixture.shared", hints.getJSONObject(0).getString("text"))
        assertFalse(hints.toString().contains("secondary-control"))
        shadowOf(service).setWindows(listOf(other)) // inconsistent display-0 bucket
        assertEquals(0, LuluAccessibilityService.controls().length())
    }

    @Test @Config(sdk = [29, 30, 32, 33])
    fun ownerEventsRemainLiveButUnverifiedAndDisconnectedCallbacksCannotRewriteState() {
        assertFalse(LuluUsageLock.enabled(service))
        for (n in 1..2) {
            val pkg = "fixture.owner" + n
            val window = syntheticWindow(n, 0)
            shadowOf(service).setRootInActiveWindow(root(window, pkg))
            shadowOf(service).setWindows(listOf(window))
            service.onAccessibilityEvent(syntheticEvent(n, 0, pkg))
            val snapshot = LuluAccessibilityService.state.value
            assertEquals(pkg, snapshot.packageName)
            assertTrue(snapshot.visibleText.isEmpty())
            val foreign = syntheticEvent(90, 9, pkg).apply { contentDescription = "private secondary title" }
            if (Build.VERSION.SDK_INT >= 30)
                shadowOf(service).setWindowsOnDisplay(9, listOf(syntheticWindow(90, 9)))
            service.onAccessibilityEvent(foreign)
            assertSame(snapshot, LuluAccessibilityService.state.value)
            LuluStrictMode.onWindowChanged(service, foreign)
            LuluUsageLock.onWindowChanged(service, foreign)
            assertFalse(LuluUsageLock.enabled(service))
        }
        val last = LuluAccessibilityService.state.value
        instance.set(null, null)
        service.onAccessibilityEvent(syntheticEvent(2, 0, "fixture.owner2").apply {
            contentDescription = "after disconnect"
        })
        assertSame(last, LuluAccessibilityService.state.value)
    }
}
