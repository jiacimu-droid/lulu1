package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class LayeredMemoryRecallIndexTest {
    private val now = Instant.parse("2026-12-10T12:00:00Z")
    private fun memory(id: String, text: String) =
        MemoryEntry(id, "role", text, MemoryKind.Fact, "manual", now, now, 5, false, true)

    private fun legacy(memories: List<MemoryEntry>, query: Set<String>): Pair<Set<String>, Set<String>> {
        val full = memories.associate { m ->
            m.id to memorySearchTerms(listOf(m.subject, m.slot, m.sceneKey, m.content).joinToString(" "))
        }
        val effective = if (memories.size < 20) query else query.filter { term ->
            full.values.count { term in it }.toDouble() / memories.size <= 0.15
        }.toSet().ifEmpty { query }
        return effective to full.filterValues { words -> effective.any(words::contains) }.keys
    }

    @Test fun matchesExactLegacyTokenizerAndCommonTermGate() {
        val rows = (0 until 50).map { i ->
            memory("m$i", if (i % 10 == 0) "橘猫喜欢奶茶" else "日常散步\n当前输入：普通生活")
                .copy(subject = if (i % 2 == 0) "橘猫" else "", slot = "偏好",
                    sceneKey = if (i == 11) "Kotlin café" else "")
        } + memory("latin", "foobar foo-bar CAFÉ")
        for (q in listOf("橘猫奶茶", "散步", "偏好", "foo", "café Kotlin", "当前输入", "没见过的事情", "")) {
            val query = memorySearchTerms(q)
            val expected = legacy(rows, query)
            val actual = LayeredMemoryRecallIndex.select(rows, query)
            assertEquals(q, expected.first, actual.effectiveTerms)
            assertEquals(q, expected.second, actual.matchingIds)
        }
    }

    @Test fun rareTopicDoesNotTokenizeEverySummaryOrExcludeOldMemory() {
        val old = memory("old", "曾经约好用蓝鲸作为暗号").copy(occurredAt = now.minusSeconds(10_000_000))
        val rows = (0 until 1500).map { memory("m$it", "普通日常散步记录 $it") } + old
        val result = LayeredMemoryRecallIndex.select(rows, memorySearchTerms("蓝鲸"))
        assertEquals(setOf("old"), result.matchingIds)
        assertEquals(1501, result.scannedRecords)
        assertEquals(1, result.verifiedRecords)
    }

    @Test fun changedAndDeletedRecordsNeverSurviveInTheLocator() {
        val original = memory("same", "喜欢喝奶茶")
        val query = memorySearchTerms("奶茶")
        assertEquals(setOf("same"), LayeredMemoryRecallIndex.select(listOf(original), query).matchingIds)
        assertTrue(LayeredMemoryRecallIndex.select(listOf(original.copy(content = "喜欢喝咖啡")), query).matchingIds.isEmpty())
        assertTrue(LayeredMemoryRecallIndex.select(emptyList(), query).matchingIds.isEmpty())
    }

    @Test fun substringPreflightCannotPromoteAFalseExactHit() {
        val result = LayeredMemoryRecallIndex.select(listOf(memory("a", "foobar"), memory("b", "foo")), setOf("foo"))
        assertEquals(2, result.verifiedRecords)
        assertEquals(setOf("b"), result.matchingIds)
    }
}
