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
import org.json.JSONObject
import com.jiacimu.lulu.system.LuluVirtualTextInputPolicy
import java.util.concurrent.TimeUnit

/**
 * The ordinary app process cannot write to a third-party editor omitted from the
 * virtual-display accessibility tree. The ADB-shell process that OWNS that
 * display can send keyboard events with both displayId and target app UID.
 * This is a transport, NOT proof that any message was typed or sent.
 */
internal object LuluShellTextInput {
    private const val WAIT_FOR_FINISH = 2
    private const val VIRTUAL_KEYBOARD = -1
    private val imeTargetLine = Regex(
        """imeInputTarget in display#\s*(\d+)\s+Window\{[0-9a-fA-F]+\s+u\d+\s+([A-Za-z0-9_.]+)/[^}\s]+[^}]*}"""
    )

    /** Only Android's input target counts; IME layering/control targets can
     * exist without an app receiving text. Match the full package and display. */
    internal fun ownsImeInputTarget(lines: Sequence<String>, displayId: Int, packageName: String): Boolean {
        if (displayId <= 0 || packageName.isBlank()) return false
        val matches = lines.mapNotNull { imeTargetLine.matchEntire(it.trim()) }
            .filter { it.groupValues[1].toIntOrNull() == displayId }.toList()
        return matches.singleOrNull()?.groupValues?.get(2) == packageName
    }

    private fun hasOwnedImeInputTarget(displayId: Int, packageName: String): Boolean = runCatching {
        val process = ProcessBuilder("dumpsys", "-t", "2", "window", "windows")
            .redirectErrorStream(true).start()
        try {
            // Consume output while the bounded dump runs. Window names stay
            // inside the helper; only a yes/no status crosses the wire.
            val found = process.inputStream.bufferedReader().useLines {
                ownsImeInputTarget(it, displayId, packageName)
            }
            process.waitFor(1, TimeUnit.SECONDS) && process.exitValue() == 0 && found
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrDefault(false)

    /** One device-wide text transport, not a WeChat feature. Authorization,
     * target-window ownership, privacy exclusions and input focus evidence are
     * rechecked in the app session before the shell can ever receive this
     * private command. Shell additionally binds events to this display and
     * the launched package's UID; it never injects to display 0. */
    fun mayPaste(displayId: Int, packageName: String, text: String, launchedPackage: String): Boolean =
        displayId > 0 && packageName == launchedPackage &&
        packageName.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")) &&
        text.isNotBlank() && text.length <= LuluVirtualTextInputPolicy.MAX_TEXT_CHARS && Build.VERSION.SDK_INT >= 34

    @SuppressLint("PrivateApi")
    internal fun injectTargeted(event: InputEvent, displayId: Int, targetUid: Int): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.java).invoke(event, displayId)
        val manager = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrNull() ?: Class.forName("android.hardware.input.InputManager")
            .getMethod("getInstance").invoke(null)
        manager.javaClass.getMethod("injectInputEvent",
            InputEvent::class.java, Int::class.java, Int::class.java)
            .invoke(manager, event, WAIT_FOR_FINISH, targetUid) as Boolean
    } catch (_: Throwable) {
        false
    }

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
                else "独立屏定向返回未确认，未切换到其他屏幕或补发手势")
        if (!canBack(displayId, packageName, launchedPackage))
            return receipt(false, false, "virtual_back_target_invalid")
        val uid = runCatching { context.packageManager.getPackageUid(packageName, 0) }
            .getOrNull()?.takeIf { it >= 0 }
            ?: return receipt(false, false, "virtual_back_uid_unverified")
        val now = SystemClock.uptimeMillis()
        fun send(action: Int): Boolean = injectTargeted(
            KeyEvent(now, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0, 0,
                VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
            displayId, uid,
        )
        val down = send(KeyEvent.ACTION_DOWN)
        val up = down && send(KeyEvent.ACTION_UP)
        return receipt(up, true, if (up) "" else "virtual_back_dispatch_unverified")
    }

    private fun combo(displayId: Int, uid: Int, letter: Int): Pair<Boolean, Boolean> {
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun key(code: Int, action: Int, modifiers: Int): KeyEvent =
            KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0,
                modifiers, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val ctrlDown = injectTargeted(key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, 0), displayId, uid)
        if (!ctrlDown) return false to false
        var letterSent = false
        var complete = false
        try {
            val down = injectTargeted(key(letter, KeyEvent.ACTION_DOWN, meta), displayId, uid)
            if (down) {
                letterSent = true
                complete = injectTargeted(key(letter, KeyEvent.ACTION_UP, meta), displayId, uid)
            }
        } finally {
            // Never leave Ctrl held after a failed injection.
            val ctrlUp = key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, 0)
            if (!injectTargeted(ctrlUp, displayId, uid)) injectTargeted(ctrlUp, displayId, uid)
        }
        return complete to letterSent
    }

    /** Called only after owner authorization, verified virtual window, and a
     * model-selected one-time tap of the real screenshot's composer region.
     * Any uncertain/partial key dispatch is terminal: no duplicate paste. */
    fun paste(
        context: Context, displayId: Int, packageName: String,
        launchedPackage: String, text: String, requireImeTarget: Boolean = false,
    ): JSONObject {
        var imeTargetVerified = false
        fun result(code: String, pressed: Boolean, restored: Boolean) = JSONObject()
            .put("accepted", pressed && restored && code.isBlank())
            .put("inputDispatched", pressed)
            .put("clipboardRestored", restored)
            .put("systemImeTargetVerified", imeTargetVerified)
            .put("errorCode", code)
            .put("actionMethod", "mika_shell_target_uid_unicode_paste")
            .put("displayId", displayId)
            .put("taskCompleted", false)
        if (!mayPaste(displayId, packageName, text, launchedPackage))
            return result("visual_input_not_authorized", false, true)
        val uid = runCatching { context.packageManager.getPackageUid(packageName, 0) }
            .getOrNull()?.takeIf { it >= 0 }
            ?: return result("visual_input_target_uid_unverified", false, true)
        if (requireImeTarget) {
            imeTargetVerified = hasOwnedImeInputTarget(displayId, packageName)
            if (!imeTargetVerified) return result("visual_input_ime_target_unverified", false, true)
        }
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
                val selected = combo(displayId, uid, KeyEvent.KEYCODE_A)
                if (!selected.first) {
                    code = if (selected.second) "visual_input_selection_ambiguous"
                        else "visual_input_target_focus_rejected"
                } else {
                    val pasted = combo(displayId, uid, KeyEvent.KEYCODE_V)
                    pressed = pasted.second
                    if (!pasted.first) code = if (pasted.second)
                        "visual_input_paste_ambiguous" else "visual_input_paste_rejected"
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
            pressed, restored)
    }
}
