package com.jiacimu.lulu.system

import android.content.Context

/** Chat sending follows the owner's single virtual-phone grant.
 * Recipient, input and send-button verification still apply to each action.
 */
internal object LuluVirtualChatSendPolicy {
    const val WECHAT = "com.tencent.mm"
    const val DOUYIN = "com.ss.android.ugc.aweme"

    fun supports(packageName: String): Boolean = packageName == WECHAT || packageName == DOUYIN

    fun appName(packageName: String): String = when (packageName) {
        WECHAT -> "微信"
        DOUYIN -> "抖音"
        else -> "当前应用"
    }

    fun isDouyinChatEntry(label: String): Boolean =
        label.trim() in setOf("发消息", "发送消息", "私信")

    fun isEnabled(context: Context, characterId: String): Boolean =
        LuluRolePhoneAuthorization.isGranted(context, characterId)

    fun validRecipient(recipient: String): Boolean =
        recipient.isNotBlank() && recipient == recipient.trim() &&
            recipient.length <= 80 && recipient.none { it.code == 10 || it.code == 13 }

    fun validMessage(message: String): Boolean =
        message.isNotBlank() && message.length <= 500

    fun draftMatches(text: CharSequence?, showingHint: Boolean, message: String): Boolean =
        !showingHint && text?.toString() == message

    private val nonChatEditor = Regex(
        "搜索|搜一搜|检索|search|query|password|passcode|captcha|验证码|口令|支付|payment|" +
            "评论|comment|朋友圈|moment|动态|post|用户名|昵称|account",
        RegexOption.IGNORE_CASE,
    )

    /** Match the real WeChat chat title, not a guessed model recipient.
     * Android/WeChat sometimes exposes the same title via text or content
     * description, with layout-only zero-width characters. Never allow a
     * partial nickname match to send to a different conversation. */
    fun headerMatches(text: String?, description: String?, recipient: String): Boolean {
        if (!validRecipient(recipient)) return false
        fun normalized(s: String): String = s
            .replace(Regex("[\\u200B\\u200E\\u200F\\uFEFF]"), "").trim()
        val expected = normalized(recipient)
        // WeChat occasionally coalesces the small unread-count badge and the
        // toolbar title into ONE accessibility description. Accept only that
        // exact structural decoration, not a fuzzy substring from chat history.
        val unreadBadge = "(?:[1-9][0-9]{0,2}|[(][1-9][0-9]{0,2}[)]|（[1-9][0-9]{0,2}）)"
        val decorated = Regex("^(?:返回\\s*)?(?:$unreadBadge\\s+)?${Regex.escape(expected)}$")
        return listOf(text, description).filterNotNull().any {
            val candidate = normalized(it)
            candidate == expected || decorated.matches(candidate)
        }
    }

    /** An exact Android window title is useful when a custom WeChat toolbar
     * exposes no text node. Generic application titles prove nothing about the
     * current conversation. Never accept a partial nickname or a guessed title. */
    fun windowTitleMatches(title: String?, recipient: String): Boolean =
        title?.trim()?.lowercase() !in setOf("微信", "wechat", "抖音", "douyin", "聊天", "聊天信息", "消息", "私信") &&
            headerMatches(title, null, recipient)

    /** A title TextView and its large accessibility wrapper commonly have
     * different centres. Count them as ONE title only when their rectangles
     * really overlap the same small title, never across different rows. */
    fun uniqueHeaderTitle(bounds: List<ComposerBounds>, screenHeight: Int): Boolean {
        if (bounds.isEmpty() || screenHeight <= 0) return false
        val smallest = bounds.minByOrNull { it.width.toLong() * it.height } ?: return false
        if (smallest.width <= 0 || smallest.height <= 0) return false
        return bounds.all { other ->
            other.width > 0 && other.height > 0 &&
                ((smallest.centerX in other.left..other.right &&
                  smallest.centerY in other.top..other.bottom) ||
                 (kotlin.math.abs(smallest.centerY - other.centerY) <=
                    (screenHeight / 65).coerceAtLeast(8) &&
                  maxOf(smallest.left, other.left) < minOf(smallest.right, other.right)))
        }
    }

    /** Both a clickable label and its wrapping layout may be exposed as
     * separate accessibility nodes for the ONE physical Send button. Their
     * centres may differ: accept genuine containment but reject two buttons. */
    fun uniqueSendTarget(
        controls: List<ComposerBounds>, screenWidth: Int, screenHeight: Int,
    ): Int? {
        if (controls.isEmpty() || screenWidth <= 0 || screenHeight <= 0) return null
        val smallestIndex = controls.indices.minByOrNull {
            controls[it].width.toLong() * controls[it].height
        } ?: return null
        val target = controls[smallestIndex]
        if (target.width <= 0 || target.height <= 0) return null
        if (controls.any { other ->
                other.width <= 0 || other.height <= 0 ||
                    !(target.centerX in other.left..other.right &&
                      target.centerY in other.top..other.bottom)
            }) return null
        return smallestIndex
    }

    /** The send button must be on the same bottom composer row as the
     * live text editor, not a matching "发送" label inside chat history. */
    fun sendControlNearEditor(
        control: ComposerBounds, editor: ComposerBounds,
        screenWidth: Int, screenHeight: Int,
    ): Boolean = screenWidth > 0 && screenHeight > 0 &&
        editor.width > 0 && editor.height > 0 &&
        control.left >= 0 && control.right <= screenWidth &&
        control.top >= 0 && control.bottom <= screenHeight &&
        control.width in 1..(screenWidth / 4) && control.height in 1..(screenHeight / 8) &&
        control.centerX >= screenWidth / 2 && control.centerX >= editor.right &&
        control.centerY in editor.top until editor.bottom

    /** A readable label and its clickable wrapper can describe one button.
     * Choose a single input path. A second physical location is ambiguous. */
    fun chooseSendControl(
        controls: List<ComposerControl>, editor: ComposerBounds, width: Int, height: Int,
    ): Int? {
        val eligible = controls.withIndex().filter { (_, control) ->
            sendButton(control.label, if (control.clickable) control.resourceId else null) &&
                sendControlNearEditor(control.bounds, editor, width, height)
        }
        val index = uniqueSendTarget(eligible.map { it.value.bounds }, width, height) ?: return null
        val smallest = eligible[index]
        return eligible.filter { it.value.clickable }
            .minByOrNull { it.value.bounds.width.toLong() * it.value.bounds.height }?.index
            ?: smallest.index
    }

    fun outgoingBubbleInChat(
        bounds: ComposerBounds, editor: ComposerBounds, width: Int, height: Int,
    ): Boolean =
        width > 0 && height > 0 && bounds.width > 0 && bounds.height > 0 &&
            bounds.top >= height / 10 && bounds.bottom <= editor.top &&
            bounds.centerX >= width / 2 && bounds.right in (width * 3 / 4)..width

    /** Only one writable non-search/non-password editor on a verified
     * WeChat conversation page may be used. Generic search stays unchanged. */
    private val douyinChatEditorId = Regex(
        "(^|_)(chat|im|message|msg)_(input|edit|editor|edittext)(_|$)", RegexOption.IGNORE_CASE,
    )

    fun chatEditorCandidate(
        className: String?, hint: String?, resourceId: String?, packageName: String = WECHAT,
        hasEditableAction: Boolean = false,
    ): Boolean {
        // Some WeChat builds expose their real message editor as a custom
        // accessibility View with ACTION_SET_TEXT but without the EditText
        // class or isEditable flag. The caller still verifies the live chat
        // header, bottom composer geometry, enabled state and readback.
        if (!supports(packageName) || (!className.orEmpty().contains("EditText", true) &&
                !(packageName == WECHAT && hasEditableAction))) return false
        val fieldHint = hint.orEmpty().trim().trimEnd('…', '.', '。', ' ', '～', '~')
        val id = resourceId.orEmpty().substringAfterLast('/')
        if (nonChatEditor.containsMatchIn("$fieldHint $id")) return false
        if (packageName == WECHAT) return true
        return fieldHint in setOf("发消息", "发送消息", "输入消息", "输入私信") ||
            douyinChatEditorId.containsMatchIn(id)
    }

    /** Only a missing voice/toggle control can race with a newly rendered
     * text editor. Authorization/recipient/window failures must stay terminal.
     * The caller rechecks live accessibility, never retries the click. */
    fun mayRecheckTextEditorAfterVoiceProbe(accepted: Boolean, errorCode: String): Boolean =
        accepted || errorCode in setOf(
            "chat_voice_composer_unverified",
            "chat_keyboard_toggle_unverified",
        )

    fun composerInLowerHalf(bounds: ComposerBounds, screenHeight: Int): Boolean =
        bounds.width > 0 && bounds.height > 0 && bounds.centerY in screenHeight / 2 until screenHeight

    /** Bottom chat composer rows must be inspected before huge message lists.
     * A screenshot visible at the bottom can be missed by a depth-first
     * accessibility traversal that spends its 1600-node budget on history.
     * Position is a read-order hint ONLY; never a substitute for verifying
     * the editor's edit action, the recipient or the Send button. */
    fun bottomComposerScanPriority(bounds: ComposerBounds, screenHeight: Int): Int =
        if (screenHeight <= 0 || bounds.width <= 0 || bounds.height <= 0) 0
        else bounds.top.coerceIn(0, screenHeight)

    /** On a verified conversation, the scrollable transcript cannot be its
     * input composer. Skip this enormous subtree, including inaccessible
     * off-screen message items, without skipping invisible layout wrappers. */
    fun isConversationTranscript(
        scrollable: Boolean, visible: Boolean, bounds: ComposerBounds, height: Int,
    ): Boolean = scrollable && visible && height > 0 &&
        bounds.height >= height / 4 && bounds.top >= height / 10 &&
        bounds.bottom > height / 2

    /** Press-to-talk replaces the editor. The transcription hint belongs to
     * the text composer and must never trigger a switch to voice mode. */
    fun isPressToTalk(text: String?): Boolean =
        when (composerLabel(text)) {
            "按住说话", "按住讲话", "holdtotalk" -> true
            else -> false
        }

    fun isTextComposerHint(text: String?): Boolean =
        when (composerLabel(text)) {
            "可按住转文字", "按住转文字" -> true
            else -> false
        }

    /** The screenshot point is validated before transport selection. The
     * native route is selected by missing UI evidence, not a guessed row. */
    fun preferTargetedVisualTap(packageName: String, hasMatchingNode: Boolean): Boolean =
        packageName == WECHAT && !hasMatchingNode

    private fun composerLabel(text: String?): String = text.orEmpty()
        .filterNot { it.isWhitespace() || it == '\u200b' || it == '\ufeff' }.lowercase()

    data class ComposerBounds(
        val left: Int, val top: Int, val right: Int, val bottom: Int,
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /** A text composer may only be exposed once the IME lifts it. Bind that
     * new focus to the bottom row the role tapped and to the actual local IME. */
    fun composerLiftedAboveKeyboard(
        x: Int, y: Int, width: Int, height: Int, imeTop: Int, bounds: ComposerBounds,
    ): Boolean {
        if (width <= 1 || height <= 1 || x !in 135..780 || y < 815 ||
            !LuluVirtualTextInputPolicy.inputPointSafe(x, y, null) ||
            imeTop !in 430 until y || bounds.left < 0 || bounds.right > width ||
            bounds.width < width / 4 || bounds.height !in 1..(height / 5)) return false
        val tapX = ((width - 1L) * x / 1000).toInt()
        val keyboardY = (height.toLong() * imeTop / 1000L).toInt()
        return tapX in bounds.left until bounds.right && bounds.top >= height / 3 &&
            bounds.bottom in (keyboardY - height / 16)..(keyboardY + 2)
    }

    /** A known composer can be recreated when WeChat's keyboard changes the
     * layout. A matching unique resource ID still needs matching geometry.
     * Search and other editors cannot inherit the original tap. */
    fun matchesRecreatedComposer(
        originalId: String?, candidatesWithId: Int, x: Int, y: Int,
        width: Int, height: Int, bounds: ComposerBounds,
    ): Boolean {
        if (originalId.isNullOrBlank() || candidatesWithId != 1 ||
            width <= 1 || height <= 1 || x !in 120..780 || y !in 815..990)
            return false
        val tapX = ((width - 1L) * x / 1000).toInt()
        val tapY = ((height - 1L) * y / 1000).toInt()
        return bounds.left >= 0 && bounds.right <= width &&
            bounds.width >= width / 4 && bounds.height in 1..height / 5 &&
            tapX in bounds.left until bounds.right &&
            bounds.top >= height / 2 && bounds.top <= tapY &&
            bounds.bottom <= height
    }

    data class ComposerControl(
        val bounds: ComposerBounds,
        val label: String,
        val resourceId: String,
        val clickable: Boolean,
    )

    /** WeChat may expose text, TextView and clickable wrapping layout for
     * one press-to-talk bar. Treat overlapping bottom rectangles as one
     * physical composer, but never merge separated chat-history labels. */
    fun uniqueVoiceComposer(
        regions: List<ComposerBounds>, screenWidth: Int, screenHeight: Int,
    ): ComposerBounds? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val eligible = regions.distinct().filter {
            it.width >= screenWidth / 3 && it.height > 0 &&
                it.centerY >= screenHeight / 2 &&
                it.left >= 0 && it.right <= screenWidth
        }
        val smallest = eligible.minByOrNull { it.width.toLong() * it.height }
            ?: return null
        // Nested accessibility wrappers need not have identical rectangles.
        // They must still overlap the SAME physical input row.
        if (eligible.any { other ->
                maxOf(smallest.left, other.left) >= minOf(smallest.right, other.right) ||
                    maxOf(smallest.top, other.top) >= minOf(smallest.bottom, other.bottom)
            }) return null
        return smallest
    }

    fun isKeyboardControl(label: String, resourceId: String): Boolean {
        val name = label.filterNot(Char::isWhitespace).lowercase()
        val id = resourceId.substringAfterLast('/').lowercase()
        return name in setOf("键盘", "切换到键盘", "切换为键盘", "切换到文字", "切换到文字输入",
            "切换到打字", "keyboard", "switchtokeyboard") ||
            (name.isBlank() && id in setOf("keyboard", "switch_keyboard", "keyboard_toggle"))
    }

    /** The keyboard toggle is the compact control immediately LEFT of a
     * verified bottom press-to-talk composer. Never use a fixed coordinate,
     * guess an unidentified page button, or select a Send/Add control. */
    fun voiceToTextControl(
        talk: ComposerBounds, controls: List<ComposerControl>,
        screenWidth: Int, screenHeight: Int,
    ): Int? {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            talk.top < screenHeight / 2 || talk.width < screenWidth / 3)
            return null
        val matches = controls.withIndex().filter { (_, c) ->
            val b = c.bounds
            val label = c.label.replace(Regex("\\s+"), "").lowercase()
            (c.clickable || isKeyboardControl(c.label, c.resourceId)) && b.width in 12..(screenWidth / 4).coerceAtLeast(12) &&
                b.height in 12..(screenHeight / 7).coerceAtLeast(12) &&
                b.centerX < talk.left &&
                talk.left - b.right in 0..(screenWidth / 6).coerceAtLeast(12) &&
                kotlin.math.abs(b.centerY - talk.centerY) <=
                    maxOf(talk.height / 2, screenHeight / 32) &&
                !label.contains("切换到语音") && !label.contains("切换成语音") &&
                !label.contains("holdtotalk") &&
                (isKeyboardControl(c.label, c.resourceId) || (label.isBlank() &&
                    LuluVirtualUiPolicy.mayClick(c.label, c.resourceId, "")) ||
                    (c.label.isBlank() && c.resourceId.isBlank()))
        }.sortedWith(compareBy<IndexedValue<ComposerControl>> {
            talk.left - it.value.bounds.right
        }.thenBy { it.value.bounds.width.toLong() * it.value.bounds.height })
        val preferred = matches.filter { isKeyboardControl(it.value.label, it.value.resourceId) }
            .ifEmpty { matches }
        val best = preferred.firstOrNull() ?: return null
        // Multiple nodes may wrap one icon; different physical targets mean
        // the geometry is ambiguous and nothing is clicked.
        if (preferred.any {
                kotlin.math.abs(it.value.bounds.centerX - best.value.bounds.centerX) >
                    screenWidth / 35 ||
                kotlin.math.abs(it.value.bounds.centerY - best.value.bounds.centerY) >
                    screenHeight / 35
            }) return null
        return best.index
    }

    /** The WeChat voice composer can draw the keyboard icon itself. This
     * estimates only its adjacent slot from the currently verified talk bar,
     * using the same layout envelope as the exposed control path. */
    fun wechatKeyboardSlot(
        talk: ComposerBounds, screenWidth: Int, screenHeight: Int,
    ): Pair<Int, Int>? {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            talk.width < screenWidth / 3 || talk.left !in (screenWidth / 14)..(screenWidth / 5) ||
            talk.height !in 1..(screenHeight / 8) ||
            talk.centerY !in (screenHeight * 3 / 4) until screenHeight) return null
        return (talk.left / 2) to talk.centerY
    }

    /** A deliberately narrow action rather than a general allow-list override
     * for all buttons marked 发送 / submit / post. */
    fun sendButton(label: String?, resourceId: String?): Boolean {
        val text = label.orEmpty().trim()
        val id = resourceId.orEmpty().substringAfterLast('/').lowercase()
        return text in setOf("发送", "发送消息") || text.equals("Send", true) ||
            (text.isBlank() && id in setOf("send", "send_btn", "btn_send"))
    }
}
