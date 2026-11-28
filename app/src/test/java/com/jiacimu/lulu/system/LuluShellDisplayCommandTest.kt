package com.jiacimu.lulu.system

import com.wangzan101.mika.cap.phone.shell.LuluShellDisplayMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android's am can print an error even with exit code 0. */
class LuluShellDisplayCommandTest {
    interface WindowManagerService {
        fun setDisplayImePolicy(displayId: Int, policy: Int)
        fun getDisplayImePolicy(displayId: Int): Int
    }

    private class WindowManagerProxy(private val acceptsPolicy: Boolean) : WindowManagerService {
        var writtenDisplay = -1
        var readDisplay = -1
        private var policy = 1

        override fun setDisplayImePolicy(displayId: Int, policy: Int) {
            writtenDisplay = displayId
            if (acceptsPolicy) this.policy = policy
        }

        override fun getDisplayImePolicy(displayId: Int): Int {
            readDisplay = displayId
            return policy
        }
    }

    @Test fun localImePolicyDispatchesThroughWindowManagerInterfaceAndReadsItBack() {
        val proxy = WindowManagerProxy(acceptsPolicy = true)
        assertEquals(0, LuluShellDisplayMain.configureLocalImePolicy(
            proxy, WindowManagerService::class.java, 43))
        assertEquals(43, proxy.writtenDisplay)
        assertEquals(43, proxy.readDisplay)
    }

    @Test fun localImePolicyReportsSystemReadbackWhenSetHasNoEffect() {
        val proxy = WindowManagerProxy(acceptsPolicy = false)
        assertEquals(1, LuluShellDisplayMain.configureLocalImePolicy(
            proxy, WindowManagerService::class.java, 43))
        assertEquals(43, proxy.writtenDisplay)
        assertEquals(43, proxy.readDisplay)
    }

    @Test fun onlyExplicitWechatImeModeRemovesNoTopFocusFlag() {
        val normal = LuluShellDisplayMain.flags()
        val temporary = LuluShellDisplayMain.flags(true)
        org.junit.Assert.assertEquals(1 shl 16, normal xor temporary)
        assertTrue(temporary and (1 shl 14) != 0)
        assertTrue(normal and (1 shl 16) != 0)
        assertFalse(temporary and (1 shl 16) != 0)
    }

    @Test fun wechatImeFallbackRequiresKnownPreInputFailure() {
        val error = LuluVirtualTextInputPolicy.WECHAT_INPUT_ROUTE_UNAVAILABLE
        fun allowed(pkg: String = "com.tencent.mm", action: String = "type", enabled: Boolean = false,
            code: String = error, input: Boolean = false, send: Boolean = false) =
            LuluVirtualTextInputPolicy.mayReopenWechatForIme(pkg, action, enabled, code, input, send)
        assertTrue(allowed())
        assertTrue(allowed(action = "send_chat_message"))
        assertFalse(allowed(pkg = "com.xunmeng.pinduoduo"))
        assertFalse(allowed(action = "observe"))
        assertFalse(allowed(enabled = true))
        assertFalse(allowed(code = "visual_input_focus_unverified"))
        assertFalse(allowed(input = true))
        assertFalse(allowed(send = true))
    }

    @Test fun successfulActivityLaunchIsStillOnlyAnAcceptedCommand() {
        assertTrue(LuluShellDisplayMain.shellCommandSucceeded(0,
            "Starting: Intent { act=android.intent.action.MAIN cmp=com.tencent.mm/.ui.LauncherUI }"))
    }

    @Test fun virtualPhonePreservesTallScreenRatioAndLogicalDensity() {
        // 1220x2712 at 480dpi must not become a 9:16 360dp-wide phone.
        val phone = LuluShellDisplayMain.chooseGeometry(1220, 2712, 480)
        org.junit.Assert.assertEquals(1220, phone.width)
        org.junit.Assert.assertEquals(2712, phone.height)
        org.junit.Assert.assertEquals(480, phone.densityDpi)
        org.junit.Assert.assertEquals(406, (phone.width * 160f / phone.densityDpi).toInt())
        // Transport resolution can be smaller without changing Android layout.
        org.junit.Assert.assertEquals(720 to 1601, LuluShellDisplayMain.captureSize(phone))
        val fallback = LuluShellDisplayMain.chooseGeometry(0, 0, 0)
        org.junit.Assert.assertEquals(720, fallback.width)
        org.junit.Assert.assertEquals(1280, fallback.height)
        org.junit.Assert.assertEquals(320, fallback.densityDpi)
        val small = LuluShellDisplayMain.chooseGeometry(480, 1024, 320)
        org.junit.Assert.assertEquals(480, small.width)
        org.junit.Assert.assertEquals(1024, small.height)
        org.junit.Assert.assertEquals(320, small.densityDpi)
    }

    @Test fun systemRejectedWechatLaunchCannotMasqueradeAsDispatched() {
        assertFalse(LuluShellDisplayMain.shellCommandSucceeded(0,
            "Error type 3\nError: Activity class {com.tencent.mm/com.tencent.mm.ui.LauncherUI} does not exist."))
        assertFalse(LuluShellDisplayMain.shellCommandSucceeded(0,
            "Exception occurred while executing 'start':\njava.lang.SecurityException: Permission Denial"))
        assertFalse(LuluShellDisplayMain.shellCommandSucceeded(1, ""))
    }
}
