package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class ChatTimingTraceTest {
    private fun timing(stage: String, ms: Long, trace: String = "", note: String = "") =
        PerformanceTimingRecord(stage = stage, durationMillis = ms, recordedAtMillis = ms,
            traceId = trace, detail = note)

    @Test fun retriesAndToolContinuationKeepTheirOwnTimings() {
        val first = ChatTimingTrace.newPerceptionAttempt()
        val retry = ChatTimingTrace.newPerceptionAttempt()
        val toolResult = ChatTimingTrace.perceptionToolResult(retry)
        val groups = ChatTimingTrace.group(listOf(
            timing("感知现场准备", 54_900, first, "批次=724"),
            timing("感知现场准备", 1_000, retry, "批次=724"),
            timing("感知现场准备", 200, toolResult),
            timing("消息到首条回复入库", 60_600, retry),
        )).associateBy { it.id }
        assertEquals(3, groups.size)
        assertEquals(54_900L, groups.getValue(first).records.single().durationMillis)
        assertEquals(200L, groups.getValue(toolResult).records.single().durationMillis)
        assertEquals(60_600L, groups.getValue(retry).firstBubbleMillis)
        assertNull(groups.getValue(first).firstBubbleMillis)
        assertFalse(ChatTimingTrace.isLegacyOnlineBatch(retry))
        assertTrue(ChatTimingTrace.isLegacyOnlineBatch("chat-legacy-batch"))
    }

    @Test fun anotherSendWithinTheSameAttemptDoesNotReplaceTheFirstBubble() {
        val trace = ChatTimingTrace.newPerceptionAttempt()
        val first = timing("消息到首条回复入库", 1_500, trace).copy(recordedAtMillis = 10_000)
        val followUp = timing("消息到首条回复入库", 5_500, trace).copy(recordedAtMillis = 14_000)
        assertEquals(1_500L, ChatTimingTrace.group(listOf(followUp, first)).single().firstBubbleMillis)
    }

    @Test fun oldUnlinkedRecordsCannotBeInferredByTimestamp() {
        val old = timing("消息到首条回复入库", 214779)
        val traced = timing("P08a在线决定", 0, note = "trace=recorded-trace;batch=7")
        assertEquals(listOf(old), ChatTimingTrace.legacy(listOf(old, traced)))
        assertEquals("recorded-trace", ChatTimingTrace.group(listOf(old, traced)).single().id)
    }

    @Test fun millisecondsDisplayAsReadableDurations() {
        assertEquals("0 ms", ChatTimingTrace.duration(0))
        assertEquals("1.0 秒", ChatTimingTrace.duration(1038))
        assertEquals("3 分 34 秒", ChatTimingTrace.duration(214779))
    }
}
