package com.jiacimu.lulu.ai

import org.junit.Assert.*
import org.junit.Test

class PromptPrefixReuseAuditTest {
    @Test fun actualWholeSectionPrefixAndGapAreMeasuredWithoutClaimingProviderHit() {
        val scope = listOf("prefix-test-actor", "official", "model")
        val initial = listOf("人设" to "甲乙", "空" to "", "核心" to "长期", "当前状态" to "旧")
        assertNull(PromptPrefixReuseAudit.observe(scope, initial, 1_000_000L))
        val updated = initial.dropLast(1) + ("当前状态" to "新")
        val comparison = PromptPrefixReuseAudit.observe(scope, updated, 300_001_000_000L)!!
        assertEquals(14L, comparison.sharedBytes)
        assertEquals(300_000L, comparison.gapMillis)
        assertEquals("当前状态", comparison.firstChangedSection)
        assertNull(PromptPrefixReuseAudit.observe(scope + "different actor", updated, 301_000_000_000L))
        assertNull(PromptPrefixReuseAudit.observe(scope, initial, 2_000_000L))
    }
}
