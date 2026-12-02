package com.jiacimu.lulu.system

/**
 * Input belongs to the virtual phone, not a particular third-party app.
 * Text insertion is a reversible draft operation; sending, publishing,
 * checkout and search submission remain separate explicit actions.
 */
internal object LuluVirtualTextInputPolicy {
    // Bounded to fit the shell transport's 4000-character JSON line,
    // but not the old search-only 500-character limit. Long drafts are
    // independent of chat / search / purchase submission constraints.
    const val MAX_TEXT_CHARS = 1800

    const val WECHAT_INPUT_ROUTE_UNAVAILABLE = "virtual_wechat_input_route_unavailable"
    const val WECHAT_IME_DISPLAY_FAILED = "wechat_ime_display_start_failed"
    const val WECHAT_IME_DISPLAY_REOPENED = "wechat_ime_display_reopened"

    fun mayReopenWechatForIme(packageName: String, action: String, alreadyEnabled: Boolean,
        errorCode: String, inputAttempted: Boolean, sendAttempted: Boolean,
    ): Boolean = packageName == "com.tencent.mm" && action in setOf("type", "search", "send_chat_message") &&
        !alreadyEnabled && errorCode == WECHAT_INPUT_ROUTE_UNAVAILABLE && !inputAttempted && !sendAttempted

    // android.view.Display flags, as returned by Display.getFlags().
    private const val OWN_FOCUS = 1 shl 11
    private const val STEAL_TOP_FOCUS_DISABLED = 1 shl 12

    fun missingWeChatInputRoute(displayId: Int, displayFlags: Int, diagnostic: String,
        imeWindowCount: Int,
    ): Boolean = displayId > 0 && displayFlags and OWN_FOCUS != 0 &&
        displayFlags and STEAL_TOP_FOCUS_DISABLED != 0 &&
        diagnostic == "app_root_empty" && imeWindowCount == 0

    /** An actual keyboard appearing on the owned display after a footer tap
     * can justify checking Android's live editor connection, independently
     * of OCR. This does NOT authorize blind paste or message submission. */
    fun mayProbeWechatComposerConnection(
        packageName: String, x: Int, y: Int, keyboardBefore: Boolean,
        keyboardAfter: Boolean, targetedTapAccepted: Boolean, hasSelectedEditor: Boolean,
        imeBefore: Int? = null, imeAfter: Int? = null,
    ): Boolean = packageName == "com.tencent.mm" && keyboardAfter &&
        targetedTapAccepted && !hasSelectedEditor &&
        LuluVisualChatDraftPolicy.composerPointSafe(x, y) &&
        if (keyboardBefore) {
            // The same keyboard can remain open while the role taps the
            // relocated composer. Require its actual boundary on both reads.
            imeBefore != null && imeAfter != null &&
                LuluVisualChatDraftPolicy.nearComposerRow(y, imeBefore) &&
                LuluVisualChatDraftPolicy.nearComposerRow(y, imeAfter)
        } else LuluVisualChatDraftPolicy.nearComposerRow(y, null)

    /** An IME layout transition may temporarily hide the target window from
     * accessibility. Only read-only polling is permitted while it is absent;
     * a different nonempty identity must never inherit the original tap. */
    fun mayWaitForOriginalInputWindow(expected: String, observed: String,
        authorized: Boolean): Boolean = authorized && expected.isNotBlank() && observed.isBlank()

    /** The previous tap remains useful if the same owned window survives a
     * delayed IME callback. Retry only a connection that never attempted IO. */
    fun mayRetryComposerConnection(errorCode: String, attempted: Boolean,
        dispatched: Boolean): Boolean = !attempted && !dispatched &&
        errorCode in setOf("input_connection_no_editor", "input_connection_unavailable",
            "input_connection_display_unverified", "input_connection_service_unavailable")

    /** Reject passwords, PINs and unknown editor types. */
    fun safeConnectionTextType(inputType: Int): Boolean =
        (inputType and 0x0f) == 1 && (inputType and 0xff0) in setOf(0x00, 0x40, 0x50, 0xb0)

    fun connectionContainsExactText(surrounding: CharSequence, offset: Int, expected: String): Boolean =
        offset == 0 && expected.contentEquals(surrounding)

    fun inputPointSafe(x: Int, y: Int, imeTopPermille: Int?): Boolean =
        x in 15..985 && y in 35..990 &&
            (imeTopPermille == null || y < imeTopPermille - 8)

    fun weChatSearchPoint(x: Int, y: Int): Boolean = x in 120..760 && y in 35..145

    /** A visual click may expose a focused accessibility editor only AFTER
     * the tap. Authorize an accessibility write solely when the actual field
     * contains the model-selected screenshot point on the SAME display. */
    fun focusedFieldContainsSelectedPoint(
        x: Int, y: Int, displayWidth: Int, displayHeight: Int,
        left: Int, top: Int, right: Int, bottom: Int,
    ): Boolean {
        if (displayWidth <= 1 || displayHeight <= 1 ||
            !inputPointSafe(x, y, null) || left >= right || top >= bottom ||
            left < 0 || top < 0 || right > displayWidth || bottom > displayHeight ||
            ((right - left) >= displayWidth * 95L / 100L &&
                (bottom - top) >= displayHeight * 70L / 100L)) return false
        val px = ((displayWidth - 1L) * x / 1000L).toInt()
        val py = ((displayHeight - 1L) * y / 1000L).toInt()
        return px >= left && px < right && py >= top && py < bottom
    }

    fun requiresVisualSnapshot(hasX: Boolean, hasY: Boolean): Boolean = hasX && hasY

    enum class VisualInputRoute { WAIT, SET_TEXT, TARGETED_PASTE }

    /** Mika's explicit-point path can use a focused app window for a custom
     * editor, even when Android does not list a soft keyboard on that display. */
    fun visualInputRoute(
        safeFocus: Boolean, hasKnownEditor: Boolean, matchesEditor: Boolean,
        supportsSetText: Boolean, sameWindow: Boolean, targetWindowFocused: Boolean,
        localImeVisible: Boolean, targetedPointTapped: Boolean = false,
        visualComposerVerified: Boolean = false,
    ): VisualInputRoute = when {
        !safeFocus || (hasKnownEditor && !matchesEditor) -> VisualInputRoute.WAIT
        matchesEditor && supportsSetText -> VisualInputRoute.SET_TEXT
        // An explicit native tap or a fresh visual composer check can
        // establish the target without a visible accessibility editor.
        // A UID-bound selection is still the first key dispatch.
        sameWindow && (targetedPointTapped || visualComposerVerified) && !hasKnownEditor ->
            VisualInputRoute.TARGETED_PASTE
        (sameWindow || matchesEditor) && (targetWindowFocused || localImeVisible) ->
            VisualInputRoute.TARGETED_PASTE
        else -> VisualInputRoute.WAIT
    }

    fun stage(accepted: Boolean, exactReadback: Boolean): String = when {
        !accepted -> "input_not_dispatched"
        exactReadback -> "draft_verified"
        else -> "input_dispatched_unverified"
    }
}
