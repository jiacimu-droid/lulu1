package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class MemoryAuxiliaryIndexPolicyTest {
    @Test fun vectorIdentitySeparatesRoleAndOriginalLedger() {
        assertEquals(MemoryAuxiliaryIndex.learningId("a", "id"), MemoryAuxiliaryIndex.learningId("a", "id"))
        assertNotEquals(MemoryAuxiliaryIndex.learningId("a", "id"), MemoryAuxiliaryIndex.learningId("b", "id"))
        assertNotEquals(MemoryAuxiliaryIndex.learningId("a", "id"), MemoryAuxiliaryIndex.developmentId("a", "id"))
    }
    @Test fun vectorMatchCanRecoverOldGrowthWithoutKeywordOverlap() {
        val now = Instant.parse("2026-11-26T00:00:00Z")
        val old = DevelopmentRecord("old", "role", "topic-a", DevelopmentKind.VerifiedMethod,
            "给彼此留出一些独处空间", 0.8, emptyMap(), emptyMap(), 1, now.minusSeconds(86400L * 90))
        val latest = old.copy(id = "recent", slot = "topic-b", content = "记录阅读材料", createdAt = now)
        assertEquals(listOf(old), CharacterDevelopmentRecall.select(listOf(old, latest), "安静", 1, now,
            semanticIds = setOf(MemoryAuxiliaryIndex.developmentId("role", old.id))))
    }
}
