package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class DeepMemoryRetrievalRegressionTest {
    private val now = Instant.parse("2026-11-26T03:00:00Z")
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun longMemoryHasDistinctStableFacetsAndMetadataChangesInvalidateKeys() {
        val text = "甲".repeat(850) + "旧车站的蓝色信封" + "乙".repeat(900)
        val memory = MemoryEntry("long", "role", text, MemoryKind.Fact, "manual",
            null, now, 5, false, true).copy(subject = "旧车站", slot = "经历")
        val model = ModelConnection("https://example.invalid", "test", "embed")
        val documents = MemoryEmbeddingIndex.documents(model, memory)
        assertTrue(documents.size > 1)
        assertEquals(documents.size, documents.map { it.key }.distinct().size)
        assertTrue(documents.all { it.text.contains("旧车站；经历") })
        val excerpt = documents.mapNotNull { it.exactExcerpt }.first { it.contains("蓝色信封") }
        assertTrue(excerpt.contains("其余未注入"))
        assertEquals(documents, MemoryEmbeddingIndex.documents(model, memory))
        assertNotEquals(documents.first().key,
            MemoryEmbeddingIndex.key(model, memory.copy(slot = "物品")))
        val selected = selectMemoryWithinBudget(listOf(memory), 900,
            projectedLengths = mapOf(memory.id to excerpt.length))
        assertEquals(listOf(memory), selected)
        assertTrue(PromptMemoryRenderer.renderWithTrace(selected, 900,
            mapOf(memory.id to excerpt)).text.contains("蓝色信封"))
    }

    @Test fun preciseWeekdaysAndMonthRangesAreNotWholeWeekOrCurrentYearGuesses() {
        assertEquals(Instant.parse("2026-11-17T16:00:00Z"),
            memoryTimeRange("上周三发生了什么", now, zone)?.first)
        assertEquals(Instant.parse("2026-11-18T16:00:00Z"),
            memoryTimeRange("上周三发生了什么", now, zone)?.second)
        assertEquals(Instant.parse("2025-11-30T16:00:00Z"),
            memoryTimeRange("12月份聊过什么", now, zone)?.first)
        assertEquals(Instant.parse("2026-08-31T16:00:00Z"),
            memoryTimeRange("2个月前发生了什么", now, zone)?.first)
        assertEquals(Instant.parse("2026-08-31T16:00:00Z"),
            memoryTimeRange("当前输入:2月前发生了什么", now, zone)?.first)
    }
}
