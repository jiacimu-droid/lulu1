package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class DeviceSituationHistoryTest {
    private val now = 10_000_000L
    private fun app(name: String, at: Long, owner: Boolean = true) =
        DeviceAppObservation(name, name, at, owner)
    private fun row(at: Long, name: String?, pos: DevicePositionObservation? = null) =
        DeviceSituationFrame(at, true, name?.let { app(it, at) }, pos)

    @Test fun timelineCarriesDifferentApplicationsAcrossRoundsWithoutInferringIntent() {
        val rows = DeviceSituationHistory.merge(
            listOf(row(now - 300_000, "map"), row(now - 120_000, "map")),
            row(now, "food"), true, false, { false })
        val text = DeviceSituationHistory.render(rows, now)
        assertTrue(text.indexOf("map") < text.indexOf("food"))
        assertTrue(text.contains("主屏窗口实际观察"))
        assertTrue(text.contains("可引起本人好奇或关心"))
        assertFalse(text.contains("已经到达"))
    }

    @Test fun repeatedSamplesShareLabelsButNotTimeOrObservationScope() {
        val rows = listOf(row(now - 300_000, "map"), row(now - 240_000, "map"),
            DeviceSituationFrame(now - 180_000, true, app("map", now - 180_000, false), null),
            row(now - 120_000, "food"), row(now, "map"))
        val text = DeviceSituationHistory.render(rows, now)
        assertEquals(4, Regex("应用：").findAll(text).count())
        assertTrue(text.contains("同应用独立采样=" + DeviceSituationHistory.clock(now - 300_000) +
            "、" + DeviceSituationHistory.clock(now - 240_000)))
        assertTrue(text.contains("采样间状态未知"))
        assertTrue(text.contains("屏幕与操作者未知"))
    }

    @Test fun expiredFutureExcludedAndRevokedFactsAreNotReturned() {
        val pos = DevicePositionObservation(now - 60_000, 30.0, 104.0, 15.0)
        val prior = listOf(row(now - 3_700_000, "expired"), row(now + 1, "future"),
            row(now - 60_000, "private", pos), row(now - 50_000, "allowed"))
        val rows = DeviceSituationHistory.merge(prior, row(now, "new"), true, false, { it == "private" })
        val text = DeviceSituationHistory.render(rows, now)
        assertFalse(text.contains("expired"))
        assertFalse(text.contains("future"))
        assertFalse(text.contains("private"))
        assertFalse(text.contains("最新有效位置样本"))
        assertTrue(text.contains("allowed"))
        val revoked = DeviceSituationHistory.merge(rows, row(now, "new"), false, false, { false })
        assertEquals("", DeviceSituationHistory.render(revoked, now))
    }

    @Test fun locationRequiresDistinctRealTimesAndAccuracyBeforeReportingMovement() {
        val first = DevicePositionObservation(now - 300_000, 30.0, 104.0, 15.0)
        val second = first.copy(observedAt = now, latitude = 30.01)
        assertNull(DeviceSituationHistory.displacement(first, first))
        assertNull(DeviceSituationHistory.displacement(first, first.copy(observedAt = now, latitude = 30.00001)))
        assertTrue(DeviceSituationHistory.displacement(first, second)!! > 1_000)
        val rows = DeviceSituationHistory.merge(listOf(row(now - 300_000, null, first)),
            row(now, null, second), false, true, { false })
        val text = DeviceSituationHistory.render(rows, now)
        assertTrue(text.contains("直线距离"))
        assertFalse(text.contains("104.0"))
        assertFalse(text.contains("30.01"))
    }

    @Test fun lateFallbackHistoryIsOrderedByEventTimeNotReadTime() {
        val old = DeviceSituationFrame(now - 120_000, true, app("current", now - 120_000), null)
        val next = DeviceSituationFrame(now, false, app("older", now - 240_000, false), null)
        val rows = DeviceSituationHistory.merge(listOf(old), next, true, false, { false })
        val text = DeviceSituationHistory.render(rows, now)
        assertTrue(text.indexOf("older") < text.indexOf("current"))
        assertTrue(text.contains("可交互"))
        assertTrue(text.contains("不可交互"))
    }

    @Test fun usageHistoryIsNotOwnerScreenAndRepeatedCachedFixIsNotMovement() {
        val pos = DevicePositionObservation(now - 300_000, 30.0, 104.0, 15.0)
        val old = DeviceSituationFrame(now - 200_000, true, app("map", now - 300_000, false), pos)
        val next = old.copy(atMillis = now)
        val rows = DeviceSituationHistory.merge(listOf(old), next, true, true, { false })
        val text = DeviceSituationHistory.render(rows, now)
        assertTrue(text.contains("屏幕与操作者未知"))
        assertTrue(text.contains("暂无第二次独立定位样本"))
        assertEquals(1, Regex("应用：").findAll(text).count())
    }
}
