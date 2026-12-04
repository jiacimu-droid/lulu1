package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ChatReceiptRunsTest {
    private fun message(id: String, sender: LuluChatMessage.Sender) = LuluChatMessage(id, "chat", sender, id, createdAt = Instant.parse("2026-12-01T03:00:00Z"))
    @Test fun longHistoryPagesByBubblesBeforeGroupingAndKeepsWithdrawalsHidden() {
        val records = (1..10_000).map { message("m-$it", LuluChatMessage.Sender.Character) }
        val recall = message("recall", LuluChatMessage.Sender.System)
            .copy(content = "[撤回|m-9999] 角色撤回了一条消息。")
        val hidden = message("hidden", LuluChatMessage.Sender.System)
            .copy(content = "[共同活动] 某角色留意到了眼前的一幕：庭院飘过一片叶子。")
        val all = records + listOf(recall, hidden)
        val recalls = recalledMessageIds(all)
        val first = recentChatBubblePage(all, recalls, CHAT_BUBBLE_PAGE_SIZE)
        val second = recentChatBubblePage(all, recalls, CHAT_BUBBLE_PAGE_SIZE * 2)
        assertEquals(41, first.size)
        assertEquals(81, second.size)
        assertEquals(first, second.take(first.size))
        assertEquals("recall", first.first().id)
        assertEquals("m-10000", first[1].id)
        assertFalse(second.any { it.id == "m-9999" || it.id == "hidden" })
        assertEquals(40, groupChatReceiptRuns(first.take(40).asReversed()).sumOf { it.messages.size })
        assertEquals(10_002, all.size)
    }

    @Test fun shortHistoryDoesNotInventAnOlderPage() {
        val records = listOf(message("one", LuluChatMessage.Sender.User))
        assertEquals(records, recentChatBubblePage(records, emptySet(), CHAT_BUBBLE_PAGE_SIZE))
        assertTrue(recentChatBubblePage(emptyList(), emptySet(), CHAT_BUBBLE_PAGE_SIZE).isEmpty())
    }

    @Test fun registrationReceiptShowsOnlyStatusAndImportantTimingWarning() {
        assertEquals("角色来电已登记", compactSystemReceiptText(
            "角色来电已登记 · 明天叫醒主人。可在「日程·约定」查看执行状态。"))
        assertEquals("本机响铃已登记 · 可能延迟", compactSystemReceiptText(
            "本机响铃已登记 · 午休叫醒。手机未授予精确闹钟权限，可能延迟。"))
        assertEquals("叫醒登记失败", compactSystemReceiptText("叫醒登记失败：权限未开启。请查看日程和相关权限。"))
        assertEquals("叫醒尚未登记", compactSystemReceiptText("叫醒尚未真正登记到手机，请检查日程任务状态。"))
        assertEquals("手机操作尚未确认完成", compactSystemReceiptText(
            "系统工具回执（不是角色发言）：后台手机操作尚未确认完成。\n后台真实详细回执"))
        assertEquals("来电未接通", compactSystemReceiptText(
            "22:00 角色发起的语音来电未接通（来电邀请超时，无接听记录）；手机来电通知实际显示与否尚未确认"))
        assertEquals("定时挂断已取消", compactSystemReceiptText("定时挂断已取消"))
        assertTrue(compactSystemReceiptText("很长的执行日志".repeat(20)).length <= 35)
    }

    @Test fun midnightBreaksReceiptAndMessageGroups() {
        val zone = ZoneId.systemDefault()
        val before = java.time.LocalDate.of(2026, 12, 1).atStartOfDay(zone).toInstant().minusSeconds(1)
        val after = before.plusSeconds(2)
        val first = message("before", LuluChatMessage.Sender.System).copy(createdAt = before)
        val second = message("after", LuluChatMessage.Sender.System).copy(createdAt = after)
        assertEquals(2, groupChatReceiptRuns(listOf(first, second)).size)
        assertFalse(sameQqMessageGroup(first.copy(replyBatchId = "batch"), second.copy(replyBatchId = "batch")))
        assertEquals("2026年12月1日", chatDateLabel(after, zone))
        assertTrue(sameChatDate(after, after.plusSeconds(60), zone))
    }

    @Test fun oldAutomaticObservationIsHiddenButActualSpeechAndOtherReceiptsAreNot() {
        val old = message("old", LuluChatMessage.Sender.System)
            .copy(content = "[共同活动] 某角色留意到了眼前的一幕：庭院飘过一片叶子。")
        assertTrue(isPrivateWorldObservationNotice(old))
        assertFalse(isPrivateWorldObservationNotice(old.copy(sender = LuluChatMessage.Sender.Character)))
        assertFalse(isPrivateWorldObservationNotice(old.copy(content = "[共同活动] 某角色送出了一份礼物")))
    }

    @Test fun onlyAdjacentSystemReceiptsFoldAndOriginalOrderIsPreserved() {
        val records = listOf(message("s1", LuluChatMessage.Sender.System), message("s2", LuluChatMessage.Sender.System),
            message("user", LuluChatMessage.Sender.User), message("s3", LuluChatMessage.Sender.System))
        val runs = groupChatReceiptRuns(records)
        assertEquals(listOf(2, 1, 1), runs.map { it.messages.size })
        assertEquals(records, runs.flatMap { it.messages })
        assertEquals(runs.size, runs.map { it.key }.toSet().size)
    }
    @Test fun thousandsOfConsecutiveReceiptsRemainOneStableGroupWithoutLosingOrder() {
        val receipts = (1..2000).map { message("log-$it", LuluChatMessage.Sender.System) }
        val all = groupChatReceiptRuns(receipts + receipts.last())
        assertEquals(1, all.size)
        assertEquals("log-1", all.single().key)
        assertEquals(receipts, all.single().messages)
        assertEquals(receipts.last().id, all.single().messages.last().id)
    }

    @Test fun newReceiptKeepsFoldKeyStableAndDuplicateDeliveryDoesNotDuplicateKeys() {
        val first = message("s1", LuluChatMessage.Sender.System)
        val second = message("s2", LuluChatMessage.Sender.System)
        val before = groupChatReceiptRuns(listOf(first)).first().key
        val after = groupChatReceiptRuns(listOf(first, second, second))
        assertEquals(before, after.single().key)
        assertEquals(2, after.single().messages.size)
    }
}
