package com.jiacimu.lulu.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure bounding-box tests; no network, camera or actual device permission. */
class LuluVirtualChatTitleOcrTest {
    private fun line(text: String, l: Int, t: Int, r: Int, b: Int) =
        LuluVirtualChatTitleOcr.Line(text,
            LuluVirtualChatSendPolicy.ComposerBounds(l, t, r, b))

    @Test fun liftedComposerMustBeAboveAndNearTheOwnedKeyboard() {
        val hint = line("可按住 转文字", 145, 764, 310, 796)
        val history = line("可按住 转文字", 145, 510, 310, 542)
        val keyboard = line("可按住 转文字", 145, 905, 310, 937)
        val policy = LuluVisualChatDraftPolicy
        assertTrue(policy.bottomTextComposer(listOf(hint, history, keyboard), 720, 1280, imeTop = 650)
            ?.y == 609)
        assertTrue(policy.bottomTextComposer(listOf(history, keyboard), 720, 1280, imeTop = 650) == null)
        assertTrue(policy.bottomTextComposer(listOf(hint), 720, 1280) == null)
    }

    @Test fun exactRecipientInTopWeChatToolbarIsAccepted() {
        assertTrue(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 182, 85, 426, 152)),
            "文件传输助手", 720, 1280))
        assertTrue(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("4 文件传输助手", 134, 85, 435, 152)),
            "文件传输助手", 720, 1280))
    }

    @Test fun shortLeftAlignedChatNameFitsBetweenBackAndToolbarActions() {
        assertTrue(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("小雨", 90, 75, 147, 110)),
            "小雨", 720, 1280))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("小雨", 15, 75, 70, 110)),
            "小雨", 720, 1280))
    }

    @Test fun wechatTitleFitsAtTheTopWithoutAStatusBar() {
        val centered = line("目标联系人", 225, 9, 481, 48)
        val statusArea = line("目标联系人", 73, 9, 184, 48)
        assertTrue(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(centered), "目标联系人", 720, 1600, centeredToolbar = true))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(statusArea), "目标联系人", 720, 1600, centeredToolbar = true))
    }

    @Test fun centerCropCannotTurnAClippedNicknameIntoAnExactMatch() {
        val clipped = line("目标联系人", 0, 20, 261, 61)
        val whole = line("目标联系人", 36, 20, 271, 61)
        val cropped = LuluVirtualChatTitleOcr.interiorToolbarLines(listOf(clipped, whole), 144, 576)
        assertTrue(cropped.size == 1 && cropped.single().bounds.left == 180)
        assertTrue(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            cropped, "目标联系人", 720, 1600, centeredToolbar = true))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            cropped, "目标联系人甲", 720, 1600, centeredToolbar = true))
    }

    @Test fun textInChatHistoryOrSearchBelowToolbarIsNeverTitleProof() {
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 165, 395, 440, 470)),
            "文件传输助手", 720, 1280))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 165, 720, 440, 780)),
            "文件传输助手", 720, 1280))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 0, 0, 720, 45)),
            "文件传输助手", 720, 1280))
    }

    @Test fun partialNameAndConflictingHeaderPositionsAreRejected() {
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手的聊天", 182, 85, 426, 152)),
            "文件传输助手", 720, 1280))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 180, 85, 430, 128),
                   line("文件传输助手", 180, 151, 430, 190)),
            "文件传输助手", 720, 1280))
        assertFalse(LuluVirtualChatTitleOcr.hasExactToolbarTitle(
            listOf(line("文件传输助手", 180, 85, 430, 128)),
            "另一个联系人", 720, 1280))
    }

    @Test fun sharePreviewSelectsOnlyUniqueFileTransferAssistantInPicker() {
        val header = line("选择聊天", 225, 45, 480, 85)
        val listLabel = line("最近聊天", 25, 131, 160, 171)
        val assistant = line("文件传输助手", 125, 250, 375, 281)
        val picker = listOf(header, listLabel, assistant)
        assertTrue(LuluVirtualChatTitleOcr.classifySharePreview(picker, 720, 1280).recipient != null)
        assertTrue(LuluVirtualChatTitleOcr.classifySharePreview(picker.drop(1), 720, 1280).recipient == null)
        val duplicate = picker + line("文件传输助手", 120, 350, 371, 382)
        assertTrue(LuluVirtualChatTitleOcr.classifySharePreview(duplicate, 720, 1280).recipient == null)
    }

    @Test fun shareConfirmationRequiresTheFullTestTextAndShowsNoContactToSelect() {
        val dialog = listOf(
            line("文件传输助手", 120, 410, 382, 455),
            line("露露分享测试", 120, 510, 382, 545),
            line("取消", 126, 675, 209, 714),
            line("发送", 462, 675, 535, 715),
        )
        val confirmation = LuluVirtualChatTitleOcr.classifySharePreview(dialog, 720, 1280)
        assertTrue(confirmation.confirmationVisible)
        assertTrue(confirmation.recipient == null)
        assertFalse(LuluVirtualChatTitleOcr.classifySharePreview(dialog.dropLast(1), 720, 1280)
            .confirmationVisible)
    }
}
