/*
 * Targeted input transport adapted from Mika ShellService.kt (Apache-2.0).
 * Copyright 2026 wangzan101 / Mika authors.
 * SOURCE: https://github.com/wangzan101/Mika/blob/84cbb1d2e4b9793c8026b23c72cffda09d13e6aa/app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt
 * THIRD_PARTY_MODIFIED: verified owned display only; one touch sequence,
 * no input-command/main-display fallback, partial dispatch is not repeated.
 */
package com.wangzan101.mika.cap.phone.shell

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import com.jiacimu.lulu.system.LuluPhoneInteractionPolicy
import org.json.JSONObject

internal object LuluShellTouchInput {
    const val METHOD = "shell_owned_display_pointer"

    data class Dispatch(val attempted: Boolean, val down: Boolean, val up: Boolean)

    fun allowed(displayId: Int, requestedPackage: String, launchedPackage: String,
        x: Int, y: Int, holdMs: Int): Boolean = displayId > 0 &&
        requestedPackage.isNotBlank() && requestedPackage == launchedPackage &&
        x in 0..1000 && y in 0..1000 && holdMs in 1..LuluPhoneInteractionPolicy.MAX_HOLD_MS

    /** Once DOWN was tried, never invoke another click transport. Cancel only
     * releases an uncertain pressed pointer; it cannot activate the button. */
    fun dispatch(sendDown: () -> Boolean, sendUp: () -> Boolean, cancel: () -> Unit): Dispatch {
        var down = false
        var up = false
        try {
            down = sendDown()
            if (down) up = sendUp()
        } catch (_: Exception) {
            // Android may already have received DOWN even when reflection threw.
        } finally {
            if (!up) cancel()
        }
        return Dispatch(true, down, up)
    }

    fun touch(displayId: Int, requestedPackage: String, launchedPackage: String,
        x: Int, y: Int, width: Int, height: Int, holdMs: Int): JSONObject {
        fun receipt(attempted: Boolean, accepted: Boolean, code: String) = JSONObject()
            .put("accepted", accepted).put("dispatchAttempted", attempted)
            .put("displayId", displayId).put("taskCompleted", false)
            .put("actionMethod", METHOD).put("errorCode", code)
        if (!allowed(displayId, requestedPackage, launchedPackage, x, y, holdMs) || width <= 0 || height <= 0)
            return receipt(false, false, "virtual_touch_target_invalid")
        if (LuluShellInputTarget.userOfTopApp(displayId, requestedPackage) == null)
            return receipt(false, false, "virtual_touch_top_app_unverified")
                .put("verification", "独立屏顶部应用未核实，未派发触摸")
        val px = (width - 1) * x / 1000f
        val py = (height - 1) * y / 1000f
        val started = SystemClock.uptimeMillis()
        val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val position = MotionEvent.PointerCoords().apply { this.x = px; this.y = py; size = 1f }
        fun send(action: Int): LuluShellTextInput.Delivery {
            position.pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, 1,
                arrayOf(finger), arrayOf(position), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            return try { LuluShellTextInput.injectPointer(event, displayId) }
            finally { event.recycle() }
        }
        var down: LuluShellTextInput.Delivery? = null
        var up: LuluShellTextInput.Delivery? = null
        val actual = dispatch(
            sendDown = {
                down = send(MotionEvent.ACTION_DOWN)
                down == LuluShellTextInput.Delivery.ACCEPTED
            },
            sendUp = {
                SystemClock.sleep(holdMs.toLong())
                up = send(MotionEvent.ACTION_UP)
                up == LuluShellTextInput.Delivery.ACCEPTED
            },
            cancel = {
                if (down == null || down == LuluShellTextInput.Delivery.UNCONFIRMED ||
                    down == LuluShellTextInput.Delivery.ACCEPTED) runCatching { send(MotionEvent.ACTION_CANCEL) }
                Unit
            },
        )
        val accepted = actual.down && actual.up
        val outcome = (up ?: down)?.wire ?: "unconfirmed"
        return receipt(actual.attempted, accepted, if (accepted) "" else "virtual_touch_" + outcome)
            .put("inputDownStatus", down?.wire ?: "unconfirmed")
            .put("inputUpStatus", up?.wire ?: "not_dispatched")
            .put("verification", if (accepted)
                "Android已接收独立屏的按下和抬起，仍需核对页面效果"
                else "独立屏触摸回执：" + (if (actual.down) "抬起" else "按下") + "未确认（" + outcome + "）")
    }
}
