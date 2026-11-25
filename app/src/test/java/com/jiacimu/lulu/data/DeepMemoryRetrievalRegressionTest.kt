package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class DeepMemoryRetrievalRegressionTest {
    private val now = Instant.parse("2026-11-26T03:00:00Z")
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun preciseWeekdaysAndMonthRangesAreNotWholeWeekOrCurrentYearGuesses() {
        assertEquals(Instant.parse("2026-11-17T16:00:00Z"),
            memoryTimeRange("上周三发生了什么", now, zone)?.first)
        assertEquals(Instant.parse("2026-11-18T16:00:00Z"),
            memoryTimeRange("上周三发生了什么", now, zone)?.second)
        assertEquals(Instant.parse("2025-11-30T16:00:00Z"),
            memoryTimeRange("12月份聊过什么", now, zone)?.first)
        assertEquals(Instant.parse("2026-08-31T16:00:00Z"),
            memoryTimeRange("2个月前发生了什么", now, zone)?.first)
    }
}
