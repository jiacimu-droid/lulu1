package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun sameChatDate(previous: Instant, current: Instant, zone: ZoneId = ZoneId.systemDefault()): Boolean =
    previous.atZone(zone).toLocalDate() == current.atZone(zone).toLocalDate()

internal fun chatDateLabel(at: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    at.atZone(zone).format(DateTimeFormatter.ofPattern("yyyy年M月d日"))

/** Hide only legacy automatic observation notices, never actual character speech. */
internal fun isPrivateWorldObservationNotice(message: LuluChatMessage): Boolean =
    message.sender == LuluChatMessage.Sender.System &&
        message.content.startsWith("[共同活动] ") &&
        message.content.substringAfter("[共同活动] ").substringBefore('：').endsWith("留意到了眼前的一幕") &&
        message.content.contains("留意到了眼前的一幕：")

/** Chat avatar identity follows true message batches, never an arbitrary 2-minute cutoff. */
internal fun sameQqMessageGroup(previous: LuluChatMessage, current: LuluChatMessage): Boolean {
    if (!sameChatDate(previous.createdAt, current.createdAt)) return false
    if (previous.sender != current.sender || previous.authorCharacterId != current.authorCharacterId) return false
    if (previous.replyBatchId != null || current.replyBatchId != null) {
        return previous.replyBatchId != null && previous.replyBatchId == current.replyBatchId
    }
    val gap = Duration.between(previous.createdAt, current.createdAt)
    return !gap.isNegative && gap < Duration.ofMinutes(2)
}
