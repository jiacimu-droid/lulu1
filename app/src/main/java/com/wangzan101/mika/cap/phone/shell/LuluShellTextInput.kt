/*
 * Isolated-display keyboard injection adapted from Mika ShellService.kt
 * (Apache-2.0, Copyright 2026 Mika authors).
 * SOURCE: https://github.com/wangzan101/Mika
 * THIRD_PARTY_MODIFIED: targeted paste and BACK only, never main display or arbitrary key events.
 */
package com.wangzan101.mika.cap.phone.shell

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.InvocationTargetException
import org.json.JSONObject
import com.jiacimu.lulu.system.LuluVirtualTextInputPolicy

/**
 * The ordinary app process cannot write to a third-party editor omitted from the
 * virtual-display accessibility tree. The ADB-shell process that OWNS that
 * display can send keyboard events with both displayId and target app UID.
 * This is a transport, NOT proof that any message was typed or sent.
 */
internal object LuluShellTextInput {
    private const val WAIT_FOR_DISPATCH = 1
    private const val VIRTUAL_KEYBOARD = -1
    /** One device-wide text transport, not a WeChat feature. Authorization,
     * target-window ownership, privacy exclusions and input focus evidence are
     * rechecked in the app session before the shell can ever receive this
     * private command. Shell additionally binds events to this display and
     * the launched package's UID; it never injects to display 0. */
    fun mayPaste(displayId: Int, packageName: String, text: String, launchedPackage: String): Boolean =
        displayId > 0 && packageName == launchedPackage &&
        packageName.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")) &&
        text.isNotBlank() && text.length <= LuluVirtualTextInputPolicy.MAX_TEXT_CHARS && Build.VERSION.SDK_INT >= 34

    internal enum class Delivery(val wire: String) {
        ACCEPTED("accepted"), INVALID_TARGET("target_invalid"),
        API_UNAVAILABLE("api_unavailable"), PERMISSION_DENIED("permission_denied"),
        TARGET_MISMATCH("target_mismatch"), UNCONFIRMED("unconfirmed"),
    }

    internal fun injectionFailure(error: Throwable): Delivery {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        return when {
            cause is SecurityException -> Delivery.PERMISSION_DENIED
            cause is ReflectiveOperationException || cause is LinkageError -> Delivery.API_UNAVAILABLE
            cause is IllegalArgumentException &&
                cause.message.orEmpty().contains("was not directed at a window owned by uid") ->
                Delivery.TARGET_MISMATCH
            else -> Delivery.UNCONFIRMED
        }
    }

    // Do not log the event or the user's text. Keep the concrete system
    // permission name so an owner can distinguish OEM input restrictions
    // from a disconnected wireless transport.
    private fun inputPermissionHelp(): String {
        val maker = Build.MANUFACTURER.orEmpty().lowercase(java.util.Locale.ROOT)
        return if (maker in setOf("xiaomi", "redmi", "poco"))
            "Android拒绝了本次独立屏模拟输入（INJECT_EVENTS）。这条回执无法读取USB调试（安全设置）开关的状态；开关已开启时仍可能收到系统拒绝"
        else "Android拒绝了本次独立屏模拟输入（INJECT_EVENTS）"
    }

    @SuppressLint("PrivateApi")
    private fun inject(event: InputEvent, displayId: Int, targetUid: Int?): Delivery {
        if (displayId <= 0 || (targetUid == null && event !is MotionEvent) ||
            (targetUid != null && targetUid < 0)) return Delivery.INVALID_TARGET
        return try {
            event.javaClass.getMethod("setDisplayId", Int::class.java).invoke(event, displayId)
            if (event.javaClass.getMethod("getDisplayId").invoke(event) != displayId)
                return Delivery.INVALID_TARGET
            val manager = runCatching {
                Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
            }.getOrNull() ?: Class.forName("android.hardware.input.InputManager")
                .getMethod("getInstance").invoke(null)!!
            val accepted = if (targetUid == null) {
                manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java)
                    .invoke(manager, event, WAIT_FOR_DISPATCH) as Boolean
            } else {
                manager.javaClass.getMethod("injectInputEvent",
                    InputEvent::class.java, Int::class.java, Int::class.java)
                    .invoke(manager, event, WAIT_FOR_DISPATCH, targetUid) as Boolean
            }
            if (accepted) Delivery.ACCEPTED else Delivery.UNCONFIRMED
        } catch (error: Throwable) {
            injectionFailure(error)
        }
    }

    /** An on-screen pointer is routed by the verified display ID. This entry
     * point accepts only MotionEvent. BACK and text always remain UID-bound. */
    internal fun injectPointer(event: MotionEvent, displayId: Int): Delivery =
        inject(event, displayId, targetUid = null)

    private fun injectTargeted(event: KeyEvent, displayId: Int, targetUid: Int): Delivery =
        inject(event, displayId, targetUid)

    internal fun canBack(displayId: Int, packageName: String, launchedPackage: String): Boolean =
        displayId > 0 && packageName.isNotBlank() && packageName == launchedPackage

    fun back(
        context: Context, displayId: Int, packageName: String, launchedPackage: String,
    ): JSONObject {
        fun receipt(accepted: Boolean, attempted: Boolean, code: String) = JSONObject()
            .put("accepted", accepted).put("dispatchAttempted", attempted)
            .put("displayId", displayId).put("taskCompleted", false)
            .put("actionMethod", "shell_target_uid_virtual_back").put("errorCode", code)
            .put("verification", if (accepted) "已向独立屏目标App派发一次Android返回键，仍需核对页面"
                else "独立屏定向返回未确认（" + code + "）")
        if (!canBack(displayId, packageName, launchedPackage))
            return receipt(false, false, "virtual_back_target_invalid")
        val uid = LuluShellInputTarget.uidOfTopApp(context, displayId, packageName)
            ?: return receipt(false, false, "virtual_back_uid_unverified")
        val now = SystemClock.uptimeMillis()
        fun send(action: Int): Delivery = injectTargeted(
            KeyEvent(now, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0, 0,
                VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
            displayId, uid,
        )
        val down = send(KeyEvent.ACTION_DOWN)
        val up = if (down == Delivery.ACCEPTED) send(KeyEvent.ACTION_UP) else null
        val accepted = up == Delivery.ACCEPTED
        return receipt(accepted, true, if (accepted) "" else "virtual_back_" + (up ?: down).wire)
            .put("inputDownStatus", down.wire).put("inputUpStatus", up?.wire ?: "not_dispatched")
            .apply {
                if ((up ?: down) == Delivery.PERMISSION_DENIED) {
                    put("systemInputPermissionDenied", true)
                    put("verification", "独立屏返回键被系统拒绝；" + inputPermissionHelp())
                }
            }
    }

    private fun combo(displayId: Int, uid: Int, letter: Int): Triple<Boolean, Boolean, Delivery> {
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun key(code: Int, action: Int, modifiers: Int): KeyEvent =
            KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0,
                modifiers, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val ctrlDown = injectTargeted(key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, 0), displayId, uid)
        if (ctrlDown != Delivery.ACCEPTED) return Triple(false, false, ctrlDown)
        var letterSent = false
        var delivery = Delivery.UNCONFIRMED
        try {
            val down = injectTargeted(key(letter, KeyEvent.ACTION_DOWN, meta), displayId, uid)
            delivery = down
            if (down == Delivery.ACCEPTED) {
                letterSent = true
                delivery = injectTargeted(key(letter, KeyEvent.ACTION_UP, meta), displayId, uid)
            }
        } finally {
            // Never leave Ctrl held after a failed injection.
            val ctrlUp = key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, 0)
            if (injectTargeted(ctrlUp, displayId, uid) != Delivery.ACCEPTED) injectTargeted(ctrlUp, displayId, uid)
        }
        return Triple(delivery == Delivery.ACCEPTED, letterSent, delivery)
    }

    /** Called only after owner authorization, verified virtual window, and a
     * model-selected one-time tap of the real screenshot's composer region.
     * Any uncertain/partial key dispatch is terminal: no duplicate paste. */
    fun paste(
        context: Context, displayId: Int, packageName: String,
        launchedPackage: String, text: String,
    ): JSONObject {
        var pasteAttempted = false
        fun result(code: String, pressed: Boolean, restored: Boolean) = JSONObject()
            .put("accepted", pressed && restored && code.isBlank())
            .put("inputDispatched", pressed).put("inputAttempted", pasteAttempted)
            .put("clipboardRestored", restored)
            .put("errorCode", code)
            .put("actionMethod", "mika_shell_target_uid_unicode_paste")
            .put("displayId", displayId)
            .put("taskCompleted", false)
        if (!mayPaste(displayId, packageName, text, launchedPackage))
            return result("visual_input_not_authorized", false, true)
        val uid = LuluShellInputTarget.uidOfTopApp(context, displayId, packageName)
            ?: return result("visual_input_target_uid_unverified", false, true)
        val clipboard = LuluShellClipboard(context)
        val saved = runCatching { clipboard.snapshot() }
            .getOrElse { return result("visual_input_clipboard_unreadable", false, true) }
        var pressed = false
        var restored = false
        var code = ""
        try {
            // If the original clipboard cannot be read, paste never starts.
            if (!clipboard.write(text)) {
                // Never paste the owner's old clipboard when Android ignored
                // our request to install the role's chosen Unicode draft.
                code = "visual_input_clipboard_write_unverified"
            } else {
                // A hidden editor does not need a visible soft keyboard.
                // Send the draft only if Android accepts the select-all chord
                // for this app UID on this independent display.
                val selected = combo(displayId, uid, KeyEvent.KEYCODE_A)
                if (!selected.first) {
                    code = if (selected.third == Delivery.PERMISSION_DENIED)
                        "visual_input_permission_denied"
                    else if (selected.second) "visual_input_selection_ambiguous"
                    else "visual_input_target_focus_rejected"
                } else {
                    pasteAttempted = true
                    val pasted = combo(displayId, uid, KeyEvent.KEYCODE_V)
                    pressed = pasted.second
                    if (!pasted.first) code = if (pasted.second)
                        "visual_input_paste_ambiguous"
                    else if (pasted.third == Delivery.PERMISSION_DENIED) "visual_input_permission_denied"
                    else "visual_input_paste_rejected"
                    // Apps sometimes consume clipboard asynchronously.
                    SystemClock.sleep(380)
                }
            }
        } catch (_: Throwable) {
            code = "visual_input_key_dispatch_failed"
        } finally {
            restored = runCatching { clipboard.restore(saved, text) }.getOrDefault(false)
        }
        return result(if (!restored) "visual_input_clipboard_restore_failed" else code,
            pressed, restored).apply {
                if (code.isNotBlank()) put("inputDispatchErrorCode", code)
                if (code == "visual_input_permission_denied") {
                    put("systemInputPermissionDenied", true)
                    put("verification", inputPermissionHelp())
                }
            }
    }
}
