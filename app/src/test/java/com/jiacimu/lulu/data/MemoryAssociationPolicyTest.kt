package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class MemoryAssociationPolicyTest {
    private val now = Instant.parse("2026-10-12T12:00:00Z")
    private fun memory(id: String, content: String, source: String = "manual", subject: String = "", slot: String = "") =
        MemoryEntry(id, "role", content, MemoryKind.Fact, source, now, now, 5, false, true,
            subject = subject, slot = slot)

    @Test fun strongerEvidenceEdgesGetPriorityOverBroadAssociations() {
        val m = memory("m", "同一段回忆")
        val event = MemoryAssociationHit(m, "seed", "同一原始事件", 1)
        val place = event.copy(reason = "同一场景")
        val subject = event.copy(reason = "同一具体对象")
        assertTrue(MemoryAssociationPolicy.associationWeight(event) >
            MemoryAssociationPolicy.associationWeight(place))
        assertTrue(MemoryAssociationPolicy.associationWeight(place) >
            MemoryAssociationPolicy.associationWeight(subject))
        assertTrue(MemoryAssociationPolicy.associationWeight(event) >
            MemoryAssociationPolicy.associationWeight(event.copy(depth = 2)))
    }

    @Test fun equallyRelevantRecentAndImportantEventsReceivePriorityWithoutErasingOlderOnes() {
        val old = memory("old", "共同经历").copy(occurredAt = now.minusSeconds(60 * 86_400))
        val recent = old.copy(id = "recent", occurredAt = now.minusSeconds(60))
        assertTrue(MemoryAssociationPolicy.priority(recent, 0.6, now = now) > MemoryAssociationPolicy.priority(old, 0.6, now = now))
        assertTrue(MemoryAssociationPolicy.priority(old.copy(strength = 10), 0.6, now = now) > MemoryAssociationPolicy.priority(old.copy(strength = 1), 0.6, now = now))
        assertTrue(MemoryAssociationPolicy.priority(old, 1.0, now = now) > MemoryAssociationPolicy.priority(recent.copy(strength = 10), 0.10, now = now))
    }

    @Test fun exactEvidenceAndSpecificSlotsExpandAtMostTwoHops() {
        val first = memory("a", "咖啡馆相遇", "timeline-events:arrival", "咖啡馆", "相遇")
        val second = memory("b", "她当时很疲惫", "timeline-events:arrival|reaction", "用户", "当时心情")
        val third = memory("c", "后来决定先安静陪她", "timeline-events:reaction|choice")
        val fourth = memory("d", "远处另一次经历", "timeline-events:choice|later")
        val hits = MemoryAssociationPolicy.expand(listOf(first, second, third, fourth), listOf(first))
        assertEquals(setOf("b", "c"), hits.map { it.memory.id }.toSet())
        assertEquals(2, hits.first { it.memory.id == "c" }.depth)
        assertTrue(hits.all { it.depth <= 2 })
    }

    @Test fun broadSubjectsAndLegacyBatchesDoNotCreateUnrelatedAssociations() {
        val seed = memory("a", "用户喜欢咖啡", "timeline-batch:1|2|3", "用户", "偏好")
        val unrelated = memory("b", "用户计划考试", "timeline-batch:1|2|3", "用户", "偏好")
        assertTrue(MemoryAssociationPolicy.expand(listOf(seed, unrelated), listOf(seed)).isEmpty())
        assertTrue(MemoryAssociationPolicy.localRelevant(listOf(unrelated), "咖啡", now = now).isEmpty())
    }

    @Test fun specificallyNamedSubjectConnectsObjectiveAndSubjectiveMemoryWithoutCrossingOwners() {
        val objective = memory("objective", "在公园喂过一只橘猫",
            "timeline-events:cat-event", "橘猫", "见面")
        val subjective = memory("subjective", "我很喜欢那只橘猫",
            "timeline-events:own-thought", "橘猫", "感想")
            .copy(perspective = com.jiacimu.lulu.core.MemoryPerspective.Subjective)
        val otherPerson = memory("other", "另一位居民在照顾橘猫",
            subject = "橘猫", slot = "日常").copy(characterId = "different-role")
        val hits = MemoryAssociationPolicy.expand(listOf(objective, subjective, otherPerson), listOf(objective))
        assertEquals(listOf("subjective"), hits.map { it.memory.id })
        assertEquals("同一具体对象", hits.single().reason)
    }

    @Test fun crowdedNamedSubjectSelectsStrongRecentOwnedRecordsWithoutFlooding() {
        val seed = memory("seed", "一次咖啡馆经历", subject = "咖啡馆", slot = "起点")
        val broad = (1..12).map { i ->
            memory("m$i", "不同经历$i", subject = "咖啡馆", slot = "细节$i")
                .copy(strength = if (i == 1) 10 else 5, occurredAt = now.plusSeconds(i.toLong()))
        }
        val other = broad.last().copy(id = "other", characterId = "other-role", strength = 10)
        val hits = MemoryAssociationPolicy.expand(listOf(seed, other) + broad, listOf(seed))
        assertEquals(listOf("m1", "m12", "m11", "m10"), hits.map { it.memory.id })
        assertTrue(hits.all { it.depth == 1 && it.reason == "同一具体对象" })
        assertEquals(hits.take(2), MemoryAssociationPolicy.expand(listOf(seed, other) + broad, listOf(seed), limit = 2))
    }

    @Test fun deletingABridgeRemovesItsAssociationsAndExpansionHonorsTheLimit() {
        val a = memory("a", "起因", "timeline-events:1")
        val b = memory("b", "经过", "timeline-events:1|2")
        val c = memory("c", "后续", "timeline-events:2")
        assertEquals(2, MemoryAssociationPolicy.expand(listOf(a, b, c), listOf(a)).size)
        assertTrue(MemoryAssociationPolicy.expand(listOf(a, c), listOf(a)).isEmpty())
        assertEquals(1, MemoryAssociationPolicy.expand(listOf(a, b, c), listOf(a), limit = 1).size)
    }

    @Test fun anActionCanFindItsEarlierMethodWithoutInjectingAllRecentLife() {
        val method = memory("method", "讲笑话时铺垫太长会让她失去兴趣")
        val unrelated = memory("unrelated", "今天洗了衣服").copy(strength = 10)
        val result = MemoryAssociationPolicy.localRelevant(listOf(method, unrelated), "讲笑话逗她开心", now = now)
        assertEquals(listOf("method"), result.map { it.id })
    }

    @Test fun explicitRevisionLinksConnectDifferentWordingWithoutGuessingCausality() {
        val old = memory("old-revision", "早起读书")
        val revised = memory("new-revision", "改为下午复习")
        val stranger = memory("other-revision", "另一人的新计划").copy(characterId = "other-role")
        val links = mapOf(old.id to revised.id, revised.id to stranger.id)
        assertTrue(MemoryAssociationPolicy.expand(listOf(old, revised), listOf(old)).isEmpty())
        val hits = MemoryAssociationPolicy.expand(listOf(old, revised, stranger), listOf(old), replacements = links)
        assertEquals(listOf(revised.id), hits.map { it.memory.id })
        assertEquals("同一事实的真实修订关系", hits.single().reason)
        assertTrue(MemoryAssociationPolicy.expand(listOf(old, stranger), listOf(old), replacements = links).isEmpty())
        assertEquals(listOf(old.id), MemoryAssociationPolicy.expand(listOf(old, revised), listOf(revised),
            replacements = links).map { it.memory.id })
    }

    @Test fun missingOrRevisedSeedCannotResurrectOldGraphEdges() {
        val old = memory("seed", "原来喜欢咖啡", "timeline-events:old", "咖啡", "饮料")
        val changed = old.copy(content = "现在喜欢茶", source = "timeline-events:new", subject = "茶")
        val neighbor = memory("neighbor", "另一次喝咖啡", "timeline-events:old", "咖啡", "饮料")
        assertTrue(MemoryAssociationPolicy.expand(listOf(neighbor), listOf(old)).isEmpty())
        assertTrue(MemoryAssociationPolicy.expand(listOf(changed, neighbor), listOf(old)).isEmpty())
        assertTrue(MemoryAssociationPolicy.expand(listOf(changed, neighbor), listOf(changed)).isEmpty())
    }

    @Test fun duplicateIdsAcrossOwnersDoNotSuppressOwnedGraphHits() {
        val a = memory("seed", "甲的猫", "timeline-events:a", "橘猫", "相遇")
        val b = a.copy(characterId = "other-role", content = "乙的猫", source = "timeline-events:b")
        val aNeighbor = memory("same-id", "甲的后续", "timeline-events:a")
        val bNeighbor = aNeighbor.copy(characterId = "other-role", content = "乙的后续", source = "timeline-events:b")
        val hits = MemoryAssociationPolicy.expand(listOf(a, b, aNeighbor, bNeighbor), listOf(a, b))
        assertEquals(setOf("role", "other-role"), hits.map { it.memory.characterId }.toSet())
        assertTrue(hits.all { it.memory.id == "same-id" })
    }

    @Test fun historicalWindowUsesObservedTimesAndDoesNotInventMissingBoundaries() {
        val old = memory("old-window", "喜欢茶").copy(occurredAt = now.minusSeconds(100))
        val changed = memory("new-window", "改喝水").copy(occurredAt = now)
        val between = now.minusSeconds(50) to now.minusSeconds(20)
        assertTrue(observedRevisionOverlaps(old, changed, between))
        assertFalse(observedRevisionOverlaps(old, changed, now to now.plusSeconds(10)))
        assertFalse(observedRevisionOverlaps(old.copy(occurredAt = null), changed, between))
        assertFalse(observedRevisionOverlaps(old, changed.copy(characterId = "other"), between))
        assertFalse(observedRevisionOverlaps(changed, old, between))
    }

    @Test fun onlyHistoricalQuestionsReopenOldRecordsNotCarriedContext() {
        assertTrue(historicalMemoryQuery("以前喜欢什么饮料？", now))
        assertTrue(historicalMemoryQuery("2026-09-01喜欢什么？", now))
        assertTrue(historicalMemoryQuery("当前输入：以前喜欢什么？", now))
        assertFalse(historicalMemoryQuery("现在喜欢什么饮料？", now))
        assertFalse(historicalMemoryQuery("近期上下文：以前喜欢什么？\n当前输入：你好", now))
        assertFalse(historicalMemoryQuery("近期上下文：以前喜欢什么？\n任务意图：问候", now))
        assertFalse(historicalMemoryQuery("2027-09-01喜欢什么？", now))
    }

    @Test fun manyRecordsWithTheSameBroadSlotCannotFloodTheGraph() {
        val records = (0..30).map {
            memory("$it", "日常记录$it", subject = "用户", slot = "饮食习惯")
                .copy(occurredAt = now.plusSeconds(it.toLong()))
        }
        val hits = MemoryAssociationPolicy.expand(records, listOf(records.first()))
        assertEquals((30 downTo 25).map { it.toString() }, hits.map { it.memory.id })
        assertTrue(hits.all { it.depth == 1 && it.reason == "同一对象的具体事实槽位" })
        // Exact evidence survives a crowded weak key and the seed never consumes a candidate slot.
        val seed = records.first().copy(source = "timeline-events:shared")
        val evidence = records[1].copy(source = "timeline-events:shared", strength = 1)
        val withEvidence = MemoryAssociationPolicy.expand(listOf(seed, evidence) + records.drop(2), listOf(seed), limit = 3)
        assertEquals(listOf("1", "30", "29"), withEvidence.map { it.memory.id })
        assertEquals("同一原始事件", withEvidence.first().reason)
        assertEquals(31, records.size)
    }
}
