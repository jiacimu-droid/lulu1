package com.jiacimu.lulu.system

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * No fake AccessibilityNodeInfo is required. Visual evidence is a separate
 * sensor from the empty tree in the Redmi/HyperOS regression.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LuluVisualChatDraftPolicyTest {
    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        LuluVirtualChatTitleOcr.Line(text,
            LuluVirtualChatSendPolicy.ComposerBounds(left, top, right, bottom))

    @Test fun outgoingEvidenceMustBeRightAlignedNotLongIncomingText() {
        val message = "你好佳辞"
        val incomingWide = line(message, 72, 430, 470, 480)
        val outgoing = line(message, 392, 500, 682, 550)
        assertEquals(0, LuluVisualChatDraftPolicy.outgoingCount(
            listOf(incomingWide), message, 720, 1280))
        assertEquals(1, LuluVisualChatDraftPolicy.outgoingCount(
            listOf(incomingWide, outgoing), message, 720, 1280))
    }

    @Test fun exactRecipientAndDraftYieldOnlyVisibleSendButtonCoordinates() {
        val lines = listOf(
            line("文件传输助手", 288, 58, 438, 99),
            line("你好佳辞", 112, 905, 324, 950),
            line("发送", 631, 913, 692, 965),
        )
        val result = LuluVisualChatDraftPolicy.verifiedDraft(
            lines, "文件传输助手", "你好佳辞", 720, 1280)
        assertNotNull(result)
        assertTrue(result!!.sendX in 850..970)
        assertTrue(result.sendY in 680..790)
        assertEquals(0, result.previousOutgoing)
    }

    @Test fun wrongRecipientAndOldOutgoingBubbleCannotAuthorizeVisualSend() {
        val oldBubble = line("你好佳辞", 390, 480, 670, 528)
        val header = line("小小草儿", 288, 58, 438, 99)
        val send = line("发送", 631, 913, 692, 965)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, oldBubble, send), "文件传输助手", "你好佳辞", 720, 1280))
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(line("文件传输助手", 288, 58, 438, 99), oldBubble, send),
            "文件传输助手", "你好佳辞", 720, 1280))
    }

    @Test fun meaningfulWhitespaceCannotBeSilentlyRemovedFromOutgoingDraft() {
        val header = line("文件传输助手", 288, 58, 438, 99)
        val send = line("发送", 631, 913, 692, 965)
        val draft = line("你好 世界", 112, 905, 324, 950)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, draft, send), "文件传输助手", "你好世界", 720, 1280))
        assertNotNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, draft, send), "文件传输助手", "你好 世界", 720, 1280))
    }

    @Test fun longerComposerTextCannotAuthorizeSendingOnlyItsSubstring() {
        val header = line("文件传输助手", 288, 58, 438, 99)
        val send = line("发送", 631, 913, 692, 965)
        val longerDraft = line("你好佳辞，明天见", 112, 905, 430, 950)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, longerDraft, send), "文件传输助手", "你好佳辞", 720, 1280))
        val exactDraft = line("你好佳辞", 112, 905, 324, 950)
        assertNotNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, exactDraft, send), "文件传输助手", "你好佳辞", 720, 1280))
    }

    @Test fun noUniqueBottomSendLabelMeansNoIrreversibleClick() {
        val title = line("文件传输助手", 288, 58, 438, 99)
        val draft = line("你好佳辞", 112, 905, 324, 950)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(title, draft), "文件传输助手", "你好佳辞", 720, 1280))
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(title, draft, line("发送", 631, 913, 692, 965),
                line("发送", 630, 850, 690, 890)),
            "文件传输助手", "你好佳辞", 720, 1280))
    }

    @Test fun keyboardSendActionCanNeverBeMistakenForAppSendButton() {
        val header = line("文件传输助手", 288, 58, 438, 99)
        val draft = line("你好佳辞", 112, 905, 324, 950)
        val imeSend = line("发送", 631, 913, 692, 965)
        assertNotNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, draft, imeSend), "文件传输助手", "你好佳辞",
            720, 1280))
        // If the IME starts at y=850, that Send belongs to the keyboard
        // and must NOT authorize an irreversible app-send gesture.
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, draft, imeSend), "文件传输助手", "你好佳辞",
            720, 1280, imeTopY = 850))
    }

    @Test fun composerPointRequiresActualBottomLeftAreaAndBothCoordinates() {
        assertTrue(LuluVisualChatDraftPolicy.composerPointSafe(480, 900))
        assertTrue(LuluVisualChatDraftPolicy.composerPointSafe(450, 968))
        assertFalse(LuluVisualChatDraftPolicy.composerPointSafe(960, 900))
        assertFalse(LuluVisualChatDraftPolicy.composerPointSafe(480, 100))
        val base = JSONObject()
            .put("recipient", "文件传输助手")
            .put("text", "测试")
            .put("screenSnapshotId", "current")
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("send_chat_message", base))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("send_chat_message",
            JSONObject(base.toString()).put("composerX", 450)))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("send_chat_message",
            JSONObject(base.toString()).put("composerX", 450).put("composerY", 1002)))
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("send_chat_message",
            JSONObject(base.toString()).put("composerX", 450).put("composerY", 900)))
    }

    @Test fun keyboardlessWeChatVerifiesOnlyTheSelectedFooterAndCountsANewBottomBubble() {
        val header = line("文件传输助手", 238, 22, 396, 53)
        val draft = line("草稿核对", 90, 1303, 184, 1327)
        val send = line("发送", 552, 1302, 603, 1328)
        val oldHistory = line("草稿核对", 410, 1182, 516, 1212)
        val before = listOf(header, draft, send, oldHistory)
        val proof = LuluVisualChatDraftPolicy.verifiedDraft(before,
            "文件传输助手", "草稿核对", 625, 1356, imeTopY = null, composerY = 968)
        assertNotNull(proof)
        assertTrue(proof!!.sendY > 965)
        assertEquals(1, proof.previousOutgoing)
        val freshBubble = line("草稿核对", 415, 1236, 519, 1262)
        assertEquals(2, LuluVisualChatDraftPolicy.outgoingCount(
            listOf(header, oldHistory, freshBubble), "草稿核对", 625, 1356, proof.sendY))
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(listOf(header, oldHistory, send),
            "文件传输助手", "草稿核对", 625, 1356, imeTopY = null, composerY = 968))
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(before,
            "文件传输助手", "草稿核对", 625, 1356, imeTopY = null, composerY = 760))
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(before,
            "文件传输助手", "草稿核对", 625, 1356, imeTopY = 1250, composerY = 968))
    }

    @Test fun freshImageDistinguishesTheLiftedTextHintFromTheVoiceBarAndAmbiguousRows() {
        val footer = line("可按住 转文字", 220, 1208, 400, 1240)
        val lifted = line("可按住 转文字", 220, 814, 400, 846)
        val voice = line("按住说话", 220, 814, 400, 846)
        fun hint(lines: List<LuluVirtualChatTitleOcr.Line>, after: Boolean, allowUnmoved: Boolean = false) =
            LuluVisualChatDraftPolicy.textComposerHintY(
                lines, 720, 1280, 450, 960, after, allowUnmovedAfterTap = allowUnmoved)
        assertEquals(956, hint(listOf(footer), after = false))
        assertEquals(648, hint(listOf(lifted), after = true))
        assertNull(hint(listOf(lifted), after = false))
        assertNull(hint(listOf(footer), after = true))
        assertEquals(956, hint(listOf(footer), after = true, allowUnmoved = true))
        assertNull(hint(listOf(voice), after = true, allowUnmoved = true))
        assertNull(hint(listOf(lifted, footer), after = true, allowUnmoved = true))
        assertEquals(LuluVisualChatDraftPolicy.ComposerPoint(430, 956),
            LuluVisualChatDraftPolicy.bottomTextComposer(listOf(lifted, footer), 720, 1280))
        assertNull(LuluVisualChatDraftPolicy.bottomTextComposer(listOf(
            footer, line("可按住 转文字", 190, 1140, 370, 1172)), 720, 1280))
        assertNull(LuluVisualChatDraftPolicy.bottomTextComposer(listOf(
            line("按住说话", 220, 1208, 400, 1240)), 720, 1280))
    }

    @Test fun alreadyOpenKeyboardKeepsTheComposerAnchoredAboveIt() {
        val lifted = line("可按住 转文字", 220, 814, 400, 846)
        val voice = line("按住说话", 220, 814, 400, 846)
        fun hint(lines: List<LuluVirtualChatTitleOcr.Line>, after: Boolean) =
            LuluVisualChatDraftPolicy.textComposerHintY(
                lines, 720, 1280, 450, 648, after, imeBefore = 688, imeAfter = 688)
        assertEquals(648, hint(listOf(lifted), false))
        assertEquals(648, hint(listOf(lifted), true))
        assertNull(hint(listOf(voice), true))
        assertNull(hint(listOf(line("可按住 转文字", 220, 900, 400, 930)), true))
    }

    @Test fun topWechatSearchRequiresTheSearchFieldAndCancelInTheSameToolbar() {
        val placeholder = line("搜索", 92, 42, 172, 65)
        val cancel = line("取消", 630, 42, 686, 65)
        val suggestion = line("文件传输助手", 84, 152, 252, 180)
        fun row(lines: List<LuluVirtualChatTitleOcr.Line>, x: Int = 400, y: Int = 42,
            expected: String? = null,
        ) = LuluVirtualChatTitleOcr.weChatSearchRow(lines, 720, 1280, x, y, expected)
        assertEquals(41, row(listOf(placeholder, cancel, suggestion)))
        assertNull(row(listOf(placeholder, suggestion)))
        assertNull(row(listOf(placeholder, cancel, suggestion), x = 920))
        assertNull(row(listOf(placeholder, cancel, suggestion), y = 900))
        assertNull(row(listOf(placeholder, cancel, suggestion), expected = "文件传输助手"))
        assertEquals(41, row(listOf(line("文件传输助手", 92, 42, 280, 65), cancel, suggestion),
            expected = "文件传输助手"))
    }

    @Test fun verifiedLiftedComposerAnchorsSendAboveAnUnreportedKeyboard() {
        val header = line("文件传输助手", 260, 54, 430, 88)
        val draft = line("测试草稿", 110, 814, 284, 846)
        val appSend = line("发送", 615, 814, 678, 846)
        val keyboardSend = line("发送", 615, 1208, 678, 1240)
        val lines = listOf(header, draft, appSend, keyboardSend)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            lines, "文件传输助手", "测试草稿", 720, 1280, imeTopY = null, composerY = 960))
        val proof = LuluVisualChatDraftPolicy.verifiedDraft(
            lines, "文件传输助手", "测试草稿", 720, 1280, imeTopY = null,
            composerY = 960, observedComposerY = 648)
        assertEquals(648, proof?.sendY)
        assertNull(LuluVisualChatDraftPolicy.verifiedDraft(
            listOf(header, draft, keyboardSend), "文件传输助手", "测试草稿", 720, 1280,
            imeTopY = null, composerY = 960, observedComposerY = 648))
    }

    @Test fun shellUnicodeTransportRefusesOwnerScreenWrongAppOrEmptyText() {
        assertFalse(com.wangzan101.mika.cap.phone.shell.LuluShellTextInput.mayPaste(
            0, "com.tencent.mm", "你好", "com.tencent.mm"))
        assertFalse(com.wangzan101.mika.cap.phone.shell.LuluShellTextInput.mayPaste(
            71, "com.tencent.mm", "你好", "com.ss.android.ugc.aweme"))
        assertFalse(com.wangzan101.mika.cap.phone.shell.LuluShellTextInput.mayPaste(
            71, "com.tencent.mm", "", "com.tencent.mm"))
        assertTrue(com.wangzan101.mika.cap.phone.shell.LuluShellTextInput.mayPaste(
            71, "com.tencent.mm", "你好", "com.tencent.mm"))
    }
}
