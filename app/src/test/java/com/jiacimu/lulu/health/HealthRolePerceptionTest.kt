package com.jiacimu.lulu.health

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class HealthRolePerceptionTest {
    @Test fun recentSamplesUseActualSampleTimeAndIndependentWindows() {
        val now = Instant.parse("2026-11-25T19:00:00Z")
        val end = now.epochSecond
        val text = HealthRolePerception.recentActivityContext(listOf(
            GadgetbridgeActivitySample(end - 600, 78, 12),
            GadgetbridgeActivitySample(end - 2700, 90, 30),
            GadgetbridgeActivitySample(end - 7300, 99, 100),
            GadgetbridgeActivitySample(end + 30, 110, 100),
        ), now)
        assertTrue(text.contains("78次/分"))
        assertTrue(text.contains("距今10分钟"))
        assertTrue(text.contains("近30分钟已导入1条步数样本，记录合计12步"))
        assertTrue(text.contains("近60分钟已导入2条步数样本，记录合计42步"))
        assertTrue(text.contains("非实时心率"))
        assertTrue(text.contains("覆盖可能不完整"))
        assertFalse(text.contains("110次/分"))
    }

    @Test fun missingAndOldSamplesStayUnknown() {
        val now = Instant.parse("2026-11-25T19:00:00Z")
        val text = HealthRolePerception.recentActivityContext(listOf(
            GadgetbridgeActivitySample(now.epochSecond - 8000, 80, 12)
        ), now)
        assertTrue(text.contains("心率采样未知"))
        assertTrue(text.contains("近30分钟无可用步数采样"))
        assertTrue(text.contains("近60分钟无可用步数采样"))
        assertFalse(text.contains("合计0步"))
    }
}
