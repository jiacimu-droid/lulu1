package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MemorySearchTermCacheTest {
    private val now: Instant = Instant.parse("2026-12-07T12:00:00Z")

    @Before fun clearCacheBefore() = MemorySearchTermCache.clear()
    @After fun clearCacheAfter() = MemorySearchTermCache.clear()

    private fun memory(id: String, content: String, subject: String = "日常") = MemoryEntry(
        id = id,
        characterId = "role",
        content = content,
        kind = MemoryKind.Fact,
        source = "test",
        occurredAt = now,
        createdAt = now,
        strength = 5,
        pinned = false,
        canRecallProactively = true,
        subject = subject,
        slot = "偏好",
        sceneKey = "家里|晚上",
    )

    private fun event(id: String, content: String, revision: Long = 1, offsetSeconds: Long = 0) =
        SharedTimelineEvent(
            id = id,
            characterId = "role",
            channel = "chat",
            speaker = "用户",
            content = content,
            occurredAt = now.plusSeconds(offsetSeconds),
            revision = revision,
        )

    @Test
    fun cachedTermsAndRecallOrderingMatchUncached() {
        val memories = (1..40).map { index ->
            memory("m$index", if (index % 5 == 0) "我每天睡觉前想喝奶茶" else "第${index}件日常小事和橘猫有关")
        }
        val queryTerms = memorySearchTerms("睡觉奶茶")
        val coldGate = RelevantMemoryRecall.gateCommonTerms(queryTerms, memories)
        val warmGate = RelevantMemoryRecall.gateCommonTerms(queryTerms, memories)
        assertEquals(coldGate, warmGate)
        memories.forEach { entry ->
            val expectedText = listOf(entry.subject, entry.slot, entry.sceneKey, entry.content).joinToString(" ")
            val (text, terms) = MemorySearchTermCache.memoryTextAndTerms(entry)
            assertEquals(expectedText, text)
            assertEquals(memorySearchTerms(expectedText), terms)
        }

        val events = (1..80).map { index ->
            event(
                "e$index",
                if (index % 4 == 0) "昨天和橘猫一起喝奶茶聊天" else "第${index}次普通散步记录",
                offsetSeconds = index.toLong(),
            )
        }
        MemorySearchTermCache.clear()
        val cold = RawTimelineMemoryRecall.find("橘猫奶茶", events, limit = 20, now = now.plusSeconds(100), zone = ZoneId.of("UTC"))
        val warm = RawTimelineMemoryRecall.find("橘猫奶茶", events, limit = 20, now = now.plusSeconds(100), zone = ZoneId.of("UTC"))
        assertEquals(cold.map(SharedTimelineEvent::id), warm.map(SharedTimelineEvent::id))
        assertTrue(cold.isNotEmpty())
    }

    @Test
    fun revisionAndDeletionNeverReturnStaleTerms() {
        val cache = BoundedMemorySearchTermCache(maxEntries = 16, maxWeight = 1_000_000)
        val originalMemory = memory("same", "喜欢喝奶茶")
        assertTrue("奶茶" in cache.memoryTextAndTerms(originalMemory).second)
        val revisedMemory = originalMemory.copy(content = "改成喜欢喝咖啡")
        val revisedTerms = cache.memoryTextAndTerms(revisedMemory).second
        assertTrue("咖啡" in revisedTerms)
        assertFalse("奶茶" in revisedTerms)

        val originalEvent = event("event", "昨天看见橘猫", revision = 7)
        assertTrue("橘猫" in cache.eventTerms(originalEvent))
        // Even if a writer forgets to bump revision, exact-source validation wins.
        val silentlyRevised = originalEvent.copy(content = "昨天看见白狗")
        val eventTerms = cache.eventTerms(silentlyRevised)
        assertTrue("白狗" in eventTerms)
        assertFalse("橘猫" in eventTerms)
        val bumped = silentlyRevised.copy(content = "昨天看见黑鸟", revision = 8)
        assertTrue("黑鸟" in cache.eventTerms(bumped))

        cache.retainMemories("role", emptySet())
        cache.retainEvents("role", emptySet())
        assertEquals(0, cache.size())

        val deleted = event("deleted", "橘猫奶茶秘密", offsetSeconds = 1)
        val kept = event("kept", "普通散步", offsetSeconds = 2)
        assertEquals(
            listOf("deleted"),
            RawTimelineMemoryRecall.find("橘猫奶茶", listOf(deleted, kept), now = now.plusSeconds(10), zone = ZoneId.of("UTC"))
                .map(SharedTimelineEvent::id),
        )
        assertTrue(
            RawTimelineMemoryRecall.find("橘猫奶茶", listOf(kept), now = now.plusSeconds(10), zone = ZoneId.of("UTC")).isEmpty(),
        )
    }

    @Test
    fun concurrentVersionedReadsAreSafeAndCacheIsBounded() {
        val cache = BoundedMemorySearchTermCache(maxEntries = 64, maxWeight = 1_000_000)
        val versions = listOf(
            memory("shared", "喜欢喝奶茶") to "奶茶",
            memory("shared", "喜欢喝咖啡") to "咖啡",
            memory("shared", "喜欢喝果汁") to "果汁",
        )
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (0 until 240).map { index ->
                pool.submit(Callable {
                    val (entry, expected) = versions[index % versions.size]
                    expected in cache.memoryTextAndTerms(entry).second
                })
            }
            assertTrue(futures.all { it.get() })
        } finally {
            pool.shutdownNow()
        }

        val bounded = BoundedMemorySearchTermCache(maxEntries = 8, maxWeight = 1_000_000)
        repeat(32) { index -> bounded.memoryTextAndTerms(memory("b$index", "第${index}条有界缓存记忆")) }
        assertTrue(bounded.size() <= 8)
    }

    @Test
    fun coldTimelinePrefilterOnlySkipsProvenNonMatchesAndSourceTermsStayExact() {
        val queryCases = listOf("橘猫奶茶", "İSTANBUL", "café", "SHELTER", "中文完整词", "狗狗")
        val events = listOf(
            event("chinese", "当前输入：我和橘猫喝奶茶"),
            event("unicode", "İSTANBUL CAFÉ Shelter"),
            event("overlap", "中文完整词\n用户本轮：狗狗"),
            event("punctuation", "橘、猫/奶—茶"),
            event("irrelevant", "晨练后步行回家"),
        )
        for (query in queryCases) {
            MemorySearchTermCache.clear()
            val queryTerms = memorySearchTerms(query)
            for (entry in events) {
                val raw = memorySearchTerms(entry.content)
                assertEquals(raw.intersect(queryTerms),
                    MemorySearchTermCache.eventTermsForOverlap(entry, queryTerms).intersect(queryTerms))
                val expected = memorySearchTerms("${entry.channel} ${entry.speaker} ${entry.evidenceContent}")
                assertEquals(expected, MemorySearchTermCache.eventEvidenceTerms(entry))
                // Keep the revision unchanged: content/metadata equality, not
                // just the database revision, must guard all derived terms.
                val edited = entry.copy(channel = "电话", speaker = "夏夏", content = "现在换个话题")
                assertEquals(memorySearchTerms("${edited.channel} ${edited.speaker} ${edited.evidenceContent}"),
                    MemorySearchTermCache.eventEvidenceTerms(edited))
            }
        }
        MemorySearchTermCache.clear()
        val recent = events.first()
        assertTrue(MemorySearchTermCache.eventTermsForOverlap(recent, memorySearchTerms("字典字体")).isEmpty())
        assertEquals(0, MemorySearchTermCache.size())
        assertTrue("橘猫" in MemorySearchTermCache.eventTermsForOverlap(recent, memorySearchTerms("橘猫奶茶")))
    }

    @Test
    fun repeatedLifetimeTokenizationBenchmark() {
        val memories = (1..1_200).map { index ->
            memory(
                "bench-m$index",
                "第${index}天晚上在家里和橘猫聊天，喝了奶茶，也聊到睡觉、工作、散步和明天的计划，细节编号${index * 37}",
            )
        }
        val events = (1..1_200).map { index ->
            event(
                "bench-e$index",
                "第${index}次原始时间线记录：用户说起橘猫、奶茶、睡觉和散步，补充了许多当天发生的具体细节，编号${index * 53}",
                offsetSeconds = index.toLong(),
            )
        }

        var uncachedChecksum = 0
        val uncachedRounds = 3
        val uncachedStart = System.nanoTime()
        repeat(uncachedRounds) {
            memories.forEach { entry ->
                val text = listOf(entry.subject, entry.slot, entry.sceneKey, entry.content).joinToString(" ")
                uncachedChecksum += memorySearchTerms(text).size
            }
            events.forEach { uncachedChecksum += memorySearchTerms(it.content).size }
        }
        val uncachedMs = (System.nanoTime() - uncachedStart) / 1_000_000.0 / uncachedRounds

        // Warm once, as after the first recall in a process, then measure the
        // repeated rounds that previously re-tokenized the whole lifetime set.
        memories.forEach { MemorySearchTermCache.memoryTextAndTerms(it) }
        events.forEach { MemorySearchTermCache.eventTerms(it) }
        var cachedChecksum = 0
        val cachedRounds = 10
        val cachedStart = System.nanoTime()
        repeat(cachedRounds) {
            memories.forEach { cachedChecksum += MemorySearchTermCache.memoryTextAndTerms(it).second.size }
            events.forEach { cachedChecksum += MemorySearchTermCache.eventTerms(it).size }
        }
        val cachedMs = (System.nanoTime() - cachedStart) / 1_000_000.0 / cachedRounds

        assertEquals(uncachedChecksum / uncachedRounds, cachedChecksum / cachedRounds)
        println(
            "MEMORY_TERM_CACHE_BENCHMARK records=${memories.size + events.size} " +
                "uncachedMsPerRound=$uncachedMs cachedMsPerRound=$cachedMs " +
                "speedup=${if (cachedMs > 0) uncachedMs / cachedMs else Double.POSITIVE_INFINITY}",
        )
    }
}
