package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ChatReceiptRunsTest {
    private fun message(id: String, sender: LuluChatMessage.Sender) = LuluChatMessage(id, "chat", sender, id, createdAt = Instant.parse("2026-12-01T03:00:00Z"))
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
