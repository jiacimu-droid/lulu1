package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryRecallIntegrationTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }
    private fun initialize() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        LuluAiServices.initialize(context)
        // Match production startup: the vector feature flag and connection
        // live in MemoryModelRuntime, not in the chat model gateway.
        MemoryModelRuntime.initialize(context)
    }
    private fun memory(id: String, text: String) = MemoryEntry(id, "recall-integration", text,
        MemoryKind.Fact, "manual", null, Instant.now(), 5, false, true)

    @Test fun batchSourceReadsKeepOrderAndRejectRevisedOrForeignEvidence() {
        initialize()
        val role = "recall-batch-${java.util.UUID.randomUUID()}"
        val foreign = "$role-foreign"
        val shared = "$role-shared"
        val revised = "$role-revised"
        val now = Instant.now()
        fun record(id: String, owner: String, text: String, at: Instant) {
            SharedExperienceTimeline.record(id, owner, "私聊", "用户", text,
                occurredAt = at, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        }
        record(shared, role, "约好一起看橘猫", now.minusSeconds(2))
        record(revised, role, "周二去看橘猫", now.minusSeconds(1))
        record(foreign, "$role-other", "另一个角色的橘猫", now)
        val revision = SharedExperienceTimeline.eventsByIds(role, listOf(revised)).single().revision
        val original = memory("$role-original", "约好一起看橘猫").copy(
            characterId = role, source = "timeline-events:$shared|$revised",
            sourceRevisions = mapOf(revised to revision),
        )
        val duplicate = original.copy(id = "$role-duplicate", source = "timeline-events:$shared",
            sourceRevisions = emptyMap())
        val other = duplicate.copy(id = "$role-other-memory", source = "timeline-events:$foreign")
        assertEquals(listOf(original, duplicate), memoriesWithLiveSources(listOf(original, duplicate, other), role))
        assertEquals(listOf(shared, revised), RelevantMemoryRecall.sourceEvidenceEvents(
            role, "橘猫", listOf(original, duplicate, other)).map { it.id })

        record(revised, role, "改成周三去看橘猫", now.minusSeconds(1))
        assertEquals(listOf(duplicate), memoriesWithLiveSources(listOf(duplicate, original, other), role))
        SharedExperienceTimeline.deleteEvent(shared)
        assertTrue(memoriesWithLiveSources(listOf(duplicate, original, other), role).isEmpty())
    }

    @Test fun durablePostingsRespectTheWorkingSetAndSurviveReopening() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "recall-integration"
        val seed = memory("seed", "蓝釉陶罐").copy(source = "timeline-events:arrival")
        val bridge = memory("bridge", "在石榴巷见面").copy(source = "timeline-events:arrival|follow-up")
        val downstream = memory("next", "后来给猫送了食物").copy(source = "timeline-events:follow-up")
        val foreign = bridge.copy(characterId = "another-role", content = "另一角色的小猫")
        val ordinary = (1..25).map { memory("ordinary-$it", "院子里有新叶子") }
        var archive = listOf(seed, bridge, downstream, foreign) + ordinary
        val workingSet = archive.filter { it.characterId == role }
        val terms = memorySearchTerms("蓝釉陶罐 院子")
        val expected = LayeredMemoryRecallIndex.select(workingSet, terms)

        // SQLiteOpenHelper is not AutoCloseable on the API 28 runtime.
        fun withProjection(block: (MemoryRecallProjection) -> Unit) {
            val index = MemoryRecallProjection(context)
            try {
                block(index)
            } finally {
                index.close()
            }
        }

        withProjection { index ->
            index.read(role, workingSet, { archive }) { postings ->
                val found = LayeredMemoryRecallIndex.select(workingSet, terms, postings)
                assertTrue(found.persisted)
                assertEquals(expected.effectiveTerms, found.effectiveTerms)
                assertEquals(setOf(seed.id), found.matchingIds)
                assertEquals(listOf(bridge.id, downstream.id), MemoryAssociationPolicy.expand(
                    workingSet, listOf(seed), postings = postings).map { it.memory.id })
            } ?: fail("The first read must create the persisted postings")
        }
        withProjection { index ->
            index.read(role, listOf(seed, downstream), { archive }) { postings ->
                assertTrue(seed.id in postings.lexical(setOf("蓝釉"))["蓝釉"].orEmpty())
                assertTrue(MemoryAssociationPolicy.expand(listOf(seed, downstream), listOf(seed), postings = postings)
                    .isEmpty()) // An excluded bridge cannot join two eligible memories.
            } ?: fail("A reopened database must serve postings")
            val edited = seed.copy(content = "青石花盆", source = "timeline-events:revised")
            archive = listOf(edited, downstream, foreign) + ordinary
            assertNull(index.read(role, listOf(seed), { archive }) { it.lexical(setOf("蓝釉"))["蓝釉"].orEmpty() })
            index.read(role, listOf(edited, downstream), { archive }) { postings ->
                assertTrue(postings.lexical(setOf("蓝釉"))["蓝釉"].orEmpty().isEmpty())
                assertEquals(setOf(edited.id), postings.lexical(setOf("青石"))["青石"].orEmpty())
                assertTrue(postings.related("evidence:arrival").isEmpty())
            } ?: fail("Edits and deletion must update the persisted postings")
            index.read(foreign.characterId, listOf(foreign), { archive }) { postings ->
                assertEquals(setOf(foreign.id), postings.related("evidence:arrival"))
                assertTrue(postings.lexical(setOf("青石"))["青石"].orEmpty().isEmpty())
            } ?: fail("Lookup must remain scoped to the requested role")
        }
    }

    @Test fun activeReadingPagesOnlyTheExactOwnedSourceAndInvalidatesTheReceiptAfterAnEdit() = runBlocking {
        initialize()
        val role = "recall-integration"
        val original = "甲".repeat(999) + "📗" + "乙".repeat(300)
        SharedExperienceTimeline.record("study-call", role, "电话", "用户", original, triggerExtraction = false,
            evidenceKind = EventEvidenceKind.UserStatement)
        SharedExperienceTimeline.record("other-call", "other-role", "电话", "用户", "另一人的内容",
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        val event = SharedExperienceTimeline.eventsByIds(role, listOf("study-call")).single()
        val saved = memory("study-memory", "学习期间的电话").copy(source = "timeline-events:${event.id}",
            sourceRevisions = mapOf(event.id to event.revision))
        LuluRepositories.memory.upsert(saved)
        val args = org.json.JSONObject().put("op", "memory_read").put("id", saved.id)
        val root = org.json.JSONObject()
        val heading = SelfWorkshop.execute(role, root, args).first
        assertEquals(event.id, heading.getJSONArray("rawSources").getJSONObject(0).getString("eventId"))
        val start = args.put("eventId", event.id).put("revision", event.revision)
        val response = SelfWorkshop.execute(role, root, start).first
        val first = response.getJSONObject("sourcePage")
        val next = SelfWorkshop.execute(role, root, start.put("offset", first.getInt("endOffset"))).first
            .getJSONObject("sourcePage")
        assertEquals(999, first.getInt("endOffset")) // First page ends before the emoji's surrogate pair.
        assertEquals(original, first.getString("excerpt") + next.getString("excerpt"))
        val receipt = org.json.JSONObject()
            .put("memoryRefs", PersonalMemoryRecall.memoryReceiptRefs(role, response, "memory_read"))
            .put("sourceRef", org.json.JSONObject().put("eventId", event.id).put("revision", event.revision)
                .put("offset", next.getInt("offset")))
        assertTrue(PersonalMemoryRecall.memoryFeedback(role, receipt).contains("📗乙"))
        assertTrue(runCatching {
            SelfWorkshop.execute(role, root, start.put("eventId", "other-call"))
        }.isFailure)
        SharedExperienceTimeline.record(event.id, role, "电话", "用户", "用户改写了原话",
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(PersonalMemoryRecall.memoryFeedback(role, receipt).contains("失效"))
        assertFalse(PersonalMemoryRecall.memoryFeedback(role, receipt).contains("📗"))
    }

    @Test fun smallUnSummarizedLifeEventsCanBeRecalledByAShortSpecificCue() = runBlocking {
        initialize()
        SharedExperienceTimeline.record("orange-cat", "recall-integration", "私聊", "用户",
            "今天路上遇到一只橘猫", triggerExtraction = false, sessionId = "cat-chat",
            evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(LuluRepositories.memory.snapshot("recall-integration").isEmpty())
        val assembled = UnifiedMemoryOrchestrator.assemble("recall-integration",
            UnifiedMemoryRequest(currentInput = "橘猫"), localOnly = true)
        assertTrue(assembled.sourceEvidence.contains("橘猫"))
        SharedExperienceTimeline.deleteEvent("orange-cat")
        assertTrue(UnifiedMemoryOrchestrator.assemble("recall-integration",
            UnifiedMemoryRequest(currentInput = "橘猫"), localOnly = true).sourceEvents.isEmpty())
    }

    @Test fun revisedRawChatKeepsBothTimeConditionsBeforeLongTermExtraction() = runBlocking {
        initialize()
        val role = "recall-correction-${java.util.UUID.randomUUID()}"
        val source = "$role-source"
        SharedExperienceTimeline.record(source, role, "私聊", "用户",
            "约定：每天八点练琴", triggerExtraction = false, sessionId = "piano",
            evidenceKind = EventEvidenceKind.UserStatement)
        SharedExperienceTimeline.record(source, role, "私聊", "用户",
            "练琴改一下：今天推迟到九点，明天照旧八点", triggerExtraction = false,
            sessionId = "piano", evidenceKind = EventEvidenceKind.UserStatement)
        val assembled = UnifiedMemoryOrchestrator.assemble(role,
            UnifiedMemoryRequest(currentInput = "练琴是什么时间"), localOnly = true)
        assertTrue(LuluRepositories.memory.snapshot(role).isEmpty())
        assertTrue(assembled.sourceEvidence.contains("今天推迟到九点，明天照旧八点"))
        assertFalse(assembled.sourceEvidence.contains("约定：每天八点练琴"))
        assertEquals(source, assembled.sourceEvents.single { it.id == source }.id)

        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"今天九点，明天八点。"},"finish_reason":"stop"}]}"""))
        server.start()
        try {
            val request = UnifiedMemoryRequest(currentInput = "练琴是什么时间",
                actionContext = "按练琴的最新约定自然接话")
            LuluAiServices.gateway.generate(role, "", "按约定接话", "聊天表达渲染", "test",
                connectionOverride = ModelConnection(server.url("/").toString(), "test-only", "test"),
                memoryRequest = request).getOrThrow()
            val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            val messages = body.getJSONArray("messages")
            val prompt = (0 until messages.length()).joinToString("\n") {
                messages.getJSONObject(it).optString("content")
            }
            assertTrue(prompt.contains("今天推迟到九点，明天照旧八点"))
            assertFalse(prompt.contains("约定：每天八点练琴"))
            val trace = checkNotNull(MemoryInspectionStore.snapshot(role))
            assertTrue(trace.promptRecorded)
            assertTrue(trace.injected.any { it == "event:$source" || it == "recent:$source" })
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun ordinaryMemoryBudgetIsHonoredAndTheTraceExplainsTheOmission() = runBlocking {
        initialize()
        LuluRepositories.memory.save(memory("coffee", "用户喜欢喝咖啡"))
        val assembled = UnifiedMemoryOrchestrator.assemble("recall-integration",
            UnifiedMemoryRequest(currentInput = "咖啡"), memoryCharacterBudget = 0,
            evidenceCharacterBudget = 0, localOnly = true)
        assertTrue(assembled.memories.isEmpty())
        assembled.recordActualPrompt(PromptMemoryRenderer.renderWithTrace(assembled.memories, 0))
        assertEquals("摘要字数预算", MemoryInspectionStore.snapshot("recall-integration")!!.omitted["coffee"])
        assertTrue(MemoryInspectionStore.snapshot("recall-integration")!!.injected.isEmpty())
    }

    @Test fun supersededFactsReachUnifiedContextOnlyForHistoricalQuestions() = runBlocking {
        initialize()
        val role = "revision-integration-" + java.util.UUID.randomUUID()
        val now = Instant.now()
        val oldAt = now.minusSeconds(10 * 86_400L)
        val newAt = now.minusSeconds(2 * 86_400L)
        val old = memory("$role:old", "用户喜欢喝桂花乌龙茶").copy(
            characterId = role, occurredAt = oldAt, createdAt = oldAt,
            subject = "用户", slot = "饮料偏好")
        val revised = memory("$role:new", "用户现在喜欢喝柠檬红茶").copy(
            characterId = role, occurredAt = newAt, createdAt = newAt,
            subject = "用户", slot = "饮料偏好")
        LuluRepositories.memory.save(old)
        LuluRepositories.memory.save(revised)
        MemoryValidityStore.markSuperseded(old.id, revised.id)
        try {
            val current = UnifiedMemoryOrchestrator.assemble(role,
                UnifiedMemoryRequest(currentInput = "现在喜欢喝什么茶？"), localOnly = true)
            assertTrue(current.memories.any { it.id == revised.id })
            assertFalse(current.memories.any { it.id == old.id })
            val history = UnifiedMemoryOrchestrator.assemble(role,
                UnifiedMemoryRequest(currentInput = "以前喜欢喝什么茶？"), localOnly = true)
            assertTrue(history.memories.any { it.id == old.id })
            assertTrue(PromptMemoryRenderer.render(history.memories, 4000)
                .contains("旧记录，已更正/替代，非当前事实"))
            val middle = now.minusSeconds(6 * 86_400L).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val date = UnifiedMemoryOrchestrator.assemble(role,
                UnifiedMemoryRequest(currentInput = "${middle}喜欢喝什么茶？"), localOnly = true)
            assertTrue(date.memories.any { it.id == old.id })
            assertFalse(date.memories.any { it.id == revised.id })
            assertFalse(MemoryValidityStore.isActive(old.id))
        } finally {
            MemoryValidityStore.removeMemory(old.id)
            MemoryValidityStore.removeMemory(revised.id)
        }
    }

    @Test fun embeddingRecallNeverBuysAnExtraSemanticVerificationChatRequest() = runBlocking {
        initialize()
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
        val old = listOf("memory_vector_enabled", "memory_embedding_url",
            "memory_embedding_key", "memory_embedding_model").associateWith {
            if (it == "memory_vector_enabled") prefs.getBoolean(it, false).toString()
            else prefs.getString(it, null)
        }
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"data":[{"index":0,"embedding":[1.0,0.0]}]}"""))
        server.start()
        // Stable memory IDs from unrelated tests can remain in validity stores
        // across recreated Robolectric apps. This retrieval owns unique evidence.
        val roleId = "embedding-recall-" + java.util.UUID.randomUUID()
        val entries = listOf(
            memory("night-stars", "她喜欢夜晚看星星"),
            memory("morning-tea", "她喜欢喝茶"),
            memory("garden-trip", "她去过公园"),
            memory("music-song", "她喜欢轻音乐"),
            memory("shopping", "她买了一件外套"),
        ).map { it.copy(id = "$roleId:${it.id}", characterId = roleId) }
        try {
            // Populate the durable local vector index while vector retrieval
            // is still off, so this test measures ONLY this query's HTTP calls.
            prefs.edit().putBoolean("memory_vector_enabled", false).commit()
            entries.forEach { LuluRepositories.memory.save(it) }
            val connection = ModelConnection(server.url("/").toString(), "test-key", "embed-only")
            val values = listOf(
                floatArrayOf(1f, 0f), floatArrayOf(0f, 1f),
                floatArrayOf(-1f, 0f), floatArrayOf(0f, -1f), floatArrayOf(0.3f, 0.95f),
            )
            entries.forEachIndexed { i, item ->
                val key = MemoryEmbeddingIndex.key(connection, item)
                MemoryEmbeddingIndex.put(key, item.id, values[i])
                assertArrayEquals("Seeded vector must be readable from the active app's index",
                    values[i], MemoryEmbeddingIndex.get(key, item.id), 0.00001f)
            }
            assertTrue("All seeded memories must be available for retrieval",
                LuluRepositories.memory.snapshot(roleId).map { it.id }.containsAll(entries.map { it.id }))
            prefs.edit().putBoolean("memory_vector_enabled", true)
                .putString("memory_embedding_url", server.url("/").toString())
                .putString("memory_embedding_key", "test-key")
                .putString("memory_embedding_model", "embed-only").commit()
            assertTrue("Test must initialize the production memory runtime",
                MemoryModelRuntime.vectorEnabled())
            assertEquals("embed-only", MemoryModelRuntime.embeddingConnection()?.model)
            val local = RelevantMemoryRecall.recallDetailed(
                roleId, "她喜欢喝茶", limit = 8, localOnly = false, paidRanking = false)
            assertTrue("Cheap recall must keep lexical memories", local.memories.any { it.content.contains("喝茶") })
            assertEquals("zero paid embedding/rerank calls for quiet recall", 0, server.requestCount)
            RelevantMemoryRecall.recallDetailed(
                roleId, "想看星空", limit = 8, localOnly = false)
            RelevantMemoryRecall.recallDetailed(
                roleId, "想看星空", limit = 8, localOnly = false)
            assertEquals("identical search reuses one embedding POST", 1, server.requestCount)
            assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.path!!.contains("/embeddings"))
        } finally {
            val reset = prefs.edit()
            for ((name, value) in old) {
                if (name == "memory_vector_enabled")
                    reset.putBoolean(name, value == "true")
                else if (value == null) reset.remove(name)
                else reset.putString(name, value)
            }
            reset.commit()
            entries.forEach { MemoryEmbeddingIndex.removeMemory(it.id) }
            server.shutdown()
        }
    }

    @Test fun selectedActionRetrievesItsMethodIntoTheActualLeanRequestWithNoExtraModelCall() = runBlocking {
        initialize()
        LuluRepositories.memory.save(memory("humor-method", "她不喜欢讲笑话时铺垫太长，短一点才适合她"))
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}]}"""))
        server.start()
        try {
            LuluAiServices.gateway.generate("recall-integration", "用户说有点累", "自然表达已选定的意图",
                "聊天表达渲染", "test", connectionOverride = ModelConnection(server.url("/").toString(), "test-only", "test"),
                memoryRequest = UnifiedMemoryRequest(currentInput = "有点累", actionContext = "讲笑话逗她开心")).getOrThrow()
            val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertTrue(body.getJSONArray("messages").getJSONObject(0).getString("content").contains("铺垫太长"))
            assertEquals(1, server.requestCount)
            val trace = MemoryInspectionStore.snapshot("recall-integration")!!
            assertTrue(trace.promptRecorded)
            assertTrue("memory:humor-method" in trace.injected)
        } finally { server.shutdown() }
    }
}
