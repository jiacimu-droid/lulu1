package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.retractCharacterMessage
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryPolicy
import com.jiacimu.lulu.core.MemoryTier
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryEvidenceCommitIntegrationTest {
    private val role = "memory-lifecycle"
    private val now = Instant.now()
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }

    private fun initialize(server: MockWebServer? = null): Context {
        val context = RuntimeEnvironment.getApplication() as Context
        if (server != null) context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE).edit()
            .putString("memory_extract_url", server.url("/").toString())
            .putString("memory_extract_key", "test-only").putString("memory_extract_model", "test-memory").commit()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        LuluAiServices.initialize(context)
        MemoryValidityStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(MemoryValidityStore, null)
        MemoryValidityStore.initialize(context)
        return context
    }
    private fun event(id: String, content: String, user: Boolean = true, at: Instant = now) =
        SharedExperienceTimeline.record(id, role, "私聊", if (user) "用户" else "角色", content, at,
            triggerExtraction = false, evidenceKind = if (user) EventEvidenceKind.UserStatement else EventEvidenceKind.CharacterStatement)
    private fun entry(id: String, text: String, source: String = "手动") =
        MemoryEntry(id, role, text, MemoryKind.Fact, source, now, now, 7, false, true)
    private fun reply(content: String, kind: String = "Fact", source: String = "target", supersedes: String? = null): MockResponse {
        val item = JSONObject().put("kind", kind).put("content", content).put("sourceEventIds", JSONArray().put(source))
        supersedes?.let { item.put("supersedes", JSONArray().put(it)) }
        return MockResponse().setHeader("Content-Type", "application/json").setBody(JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", JSONArray().put(item).toString())).put("finish_reason", "stop"))).toString())
    }

    @Test(timeout = 60000) fun versionedSourceAndPartialFailureResumeFromCommittedTurns() = runBlocking {
        val server = MockWebServer()
        fun modelJson(value: String) = MockResponse().setHeader("Content-Type", "application/json")
            .setBody(JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", value))
                .put("finish_reason", "stop"))).toString())
        server.enqueue(modelJson("[]"))
        server.enqueue(modelJson("""[
            {"kind":"Timeline","content":"在桥边看到猫","sourceEventIds":["old-2@1"]},
            {"kind":"Timeline","content":"没有来源的猜测"},
            {"kind":"Timeline","content":"跨批次的旧引用","sourceEventIds":["old-0"]},
            {"kind":"Timeline","content":"错误版本的引用","sourceEventIds":["old-2@9"]}
        ]""".trimIndent()))
        server.enqueue(modelJson("""[{"kind":"Timeline","content":"后来找到落下的钥匙","sourceEventIds":["new-3"]}]"""))
        server.enqueue(modelJson("""[{"kind":"Emotion","content":"当时因为猫走失而担心","sourceEventIds":["old-2"]}]"""))
        server.start()
        try {
            val context = initialize(server)
            val original = LuluRepositories.memory
            original.updatePersonalPolicy(role, MemoryPolicy(0, 2))
            event("old-0", "先去买了一杯豆浆")
            event("old-1", "之后聊到了窗台", user = false, at = now.plusSeconds(1))
            original.summarizeNow(role)
            assertEquals(0, original.pendingMessageCount(role))

            original.updatePersonalPolicy(role, MemoryPolicy(1, 1))
            event("old-2", "在桥边看到猫", at = now.plusSeconds(2))
            event("new-3", "后来找到落下的钥匙", user = false, at = now.plusSeconds(3))
            event("protected-4", "这轮放在近期原话里", at = now.plusSeconds(4))
            original.summarizeNow(role)
            assertEquals(3, server.requestCount)
            assertEquals(setOf("在桥边看到猫", "后来找到落下的钥匙"), original.snapshot(role).map { it.content }.toSet())
            assertEquals(1, original.pendingMessageCount(role))
            assertEquals(1, original.deferredExtractionTurnCount(role))
            // SharedExperienceTimeline stores event timestamps as SQLite epoch
            // milliseconds. Compare against the persisted source event, not the
            // nanosecond-precision test clock that was never stored in SQLite.
            val persistedSource = SharedExperienceTimeline.eventsByIds(role, listOf("old-2")).single()
            assertEquals(Instant.ofEpochMilli(now.plusSeconds(2).toEpochMilli()), persistedSource.occurredAt)
            assertEquals(persistedSource.occurredAt,
                original.snapshot(role).first { it.sourceIds() == listOf("old-2") }.occurredAt)
            repeat(3) { index ->
                val body = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()
                if (index > 0) assertFalse(body.contains("eventId=old-0@"))
                assertFalse(body.contains("eventId=protected-4@"))
            }

            var clock = Instant.now()
            val restored = LocalMemoryRepository { clock }.apply { initialize(context) }
            restored.summarizeNow(role)
            assertEquals(3, server.requestCount)
            assertFalse(restored.shouldFlushPendingTail(role, clock))
            clock = clock.plusSeconds(16 * 60)
            assertTrue(restored.shouldFlushPendingTail(role, clock))
            val attempts = context.getSharedPreferences("lulu_background_model_requests_v1", Context.MODE_PRIVATE)
            assertTrue(attempts.edit().apply {
                attempts.all.keys.filter { it.startsWith("evidence-attempt:") }.forEach { key ->
                    putLong(key, System.currentTimeMillis() - BackgroundModelRequestBudget.SAME_EVIDENCE_RETRY_MS - 1_000L)
                }
            }.commit())
            restored.summarizeNow(role)
            assertEquals(4, server.requestCount)
            assertEquals(0, restored.pendingMessageCount(role))
            assertEquals(0, restored.deferredExtractionTurnCount(role))
            assertTrue(restored.snapshot(role).any { it.kind == MemoryKind.Emotion })
        } finally { server.shutdown() }
    }

    @Test fun editedSourceInvalidatesSummaryBeforeRecordReturns() = runBlocking {
        initialize()
        event("target", "原先的相处说明")
        LuluRepositories.memory.save(entry("derived", "旧的理解", "timeline-events:target"))
        event("target", "已经修改后的相处说明")
        assertTrue(LuluRepositories.memory.snapshot(role).isEmpty())
        assertEquals("已经修改后的相处说明", SharedExperienceTimeline.all(role).single().content)
        assertTrue(LocalMemoryRepository().apply { initialize(RuntimeEnvironment.getApplication()) }.snapshot(role).isEmpty())
    }

    @Test(timeout = 60000) fun changingAnUncitedNeighbourRejectsImmediateResultAndRetriesAfterRestart() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val context = initialize(server)
            event("target", "以后称呼我小辞")
            event("neighbour", "原先的附近说明", user = false, at = now.plusSeconds(1))
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    event("neighbour", "这句话的语境已经更改", user = false, at = now.plusSeconds(1))
                    return reply("旧语境下的错误理解")
                }
            }
            assertTrue(runCatching { LuluRepositories.memory.summarizeNow(role) }.isFailure)
            assertTrue(LuluRepositories.memory.snapshot(role).isEmpty())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = reply("用户希望被称为小辞")
            }
            val restored = LocalMemoryRepository().apply { initialize(context) }
            restored.summarizeNow(role)
            assertEquals("用户希望被称为小辞", restored.snapshot(role).single().content)
            restored.summarizeNow(role)
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60000) fun changingBatchContextDoesNotAdvanceTheCheckpointOfUnchangedMessages() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            initialize(server)
            LuluRepositories.memory.updatePersonalPolicy(role, MemoryPolicy(excludedRecentMessages = 0, readableThreshold = 2))
            event("target", "今天在桥上见到一只橘猫")
            event("neighbour", "橘猫在桥东", user = false, at = now.plusSeconds(1))
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    event("neighbour", "橘猫其实是在桥西", user = false, at = now.plusSeconds(1))
                    return reply("桥东的橘猫", "Timeline")
                }
            }
            assertTrue(runCatching { LuluRepositories.memory.summarizeNow(role) }.isFailure)
            assertEquals(2, LuluRepositories.memory.pendingMessageCount(role))
            assertTrue(LuluRepositories.memory.snapshot(role).isEmpty())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = reply("桥西的橘猫", "Timeline")
            }
            LuluRepositories.memory.summarizeNow(role)
            assertEquals(0, LuluRepositories.memory.pendingMessageCount(role))
            assertTrue(LuluRepositories.memory.snapshot(role).single().content.contains("桥西"))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60000) fun semanticCorrectionRetiresOldFactInTheExistingExtractionRequest() = runBlocking {
        val server = MockWebServer()
        server.enqueue(reply("用户现在只选淡茶，浓茶会让她难受", supersedes = "old-tea"))
        server.start()
        try {
            val context = initialize(server)
            LuluRepositories.memory.save(entry("old-tea", "用户喜欢浓茶").copy(tier = MemoryTier.Core))
            SharedExperienceTimeline.record("target", role, "电话", "用户", "以后只喝淡茶了，浓茶会让我难受",
                now, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
            LuluRepositories.memory.summarizeNow(role)
            val stored = LuluRepositories.memory.snapshot(role)
            val correction = stored.single { it.id != "old-tea" }
            assertFalse(MemoryValidityStore.isActive("old-tea"))
            assertEquals(2, stored.size)
            assertFalse(CoreMemoryDelivery.active(role).any { it.id == "old-tea" })
            val restored = LocalMemoryRepository().apply { initialize(context) }
            assertEquals(correction.id, restored.extractedReplacement("old-tea"))
            assertTrue(restored.extractionReviewed(correction.id))
            assertEquals(mapOf("target" to 1L), restored.snapshot(role).single { it.id == correction.id }.sourceRevisions)
            val recall = UnifiedMemoryOrchestrator.assemble(role,
                UnifiedMemoryRequest(currentInput = "淡茶"), localOnly = true)
            assertTrue(recall.memories.any { it.id == correction.id })
            assertTrue(recall.sourceEvents.any { it.id == "target" && it.channel == "电话" })
            assertTrue(recall.memories.none { it.id == "old-tea" })
            assertEquals(listOf(correction.id), LuluRepositories.memory.associatedMemories(role, stored,
                stored.filter { it.id == "old-tea" }, 6, MemoryValidityStore.supersessionSnapshot()).map { it.memory.id })
            val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(request.contains("memoryId=old-tea"))
            assertEquals(1, server.requestCount) // No separate correction/classification call.
            MemoryValidityStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(MemoryValidityStore, null)
            MemoryValidityStore.initialize(context)
            assertFalse(MemoryValidityStore.isActive("old-tea"))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60000) fun changedStudyAndSleepStateUpdatesRecallButKeepsTheOldEpisode() = runBlocking {
        val server = MockWebServer()
        fun state(text: String, source: String, supersedes: List<String> = emptyList()): MockResponse {
            val result = JSONObject().put("kind", "Timeline").put("tier", "Episode")
                .put("subject", "学习与睡眠").put("slot", "阶段状态").put("content", text)
                .put("sourceEventIds", JSONArray().put(source)).put("supersedes", JSONArray(supersedes))
            return MockResponse().setHeader("Content-Type", "application/json").setBody(
                JSONObject().put("choices", JSONArray().put(JSONObject()
                    .put("message", JSONObject().put("content", JSONArray().put(result).toString()))
                    .put("finish_reason", "stop"))).toString(),
            )
        }
        val original = "我最近学习效率很低，因为我睡眠不太好。"
        server.enqueue(state("用户说这段时间学习效率低，因为睡眠不佳。", "study-chat"))
        server.start()
        try {
            initialize(server)
            event("study-chat", original, at = now.minusSeconds(86_400))
            LuluRepositories.memory.flushNow(role)
            val earlier = LuluRepositories.memory.snapshot(role).single()
            server.enqueue(state("用户在电话里说这几天睡眠好转，学习效率也恢复。", "study-phone", listOf(earlier.id)))
            SharedExperienceTimeline.record("study-phone", role, "电话", "用户", "这几天睡眠好多了，学习效率也恢复了。",
                now, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
            LuluRepositories.memory.flushNow(role)
            val archived = LuluRepositories.memory.snapshot(role)
            val latest = archived.single { it.id != earlier.id }
            val active = RelevantMemoryRecall.recallDetailed(role, "学习睡眠", now = now, localOnly = true)
            assertTrue(latest.id in active.memories.map { it.id })
            assertFalse(earlier.id in active.memories.map { it.id })
            assertEquals(latest.id, MemoryValidityStore.replacementId(earlier.id))
            val past = RelevantMemoryRecall.recallDetailed(role, "昨天的学习和睡眠", now = now, localOnly = true)
            assertTrue(past.memories.any { it.id == earlier.id })
            assertEquals(original, SharedExperienceTimeline.eventsByIds(role, listOf("study-chat")).single().content)
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun sourceSnapshotChecksAllIdsBeyondTheSqliteChunkSizeAndDeletion() {
        initialize()
        repeat(135) { event("source-$it", "事实$it", at = now.plusSeconds(it.toLong())) }
        val snapshot = SharedExperienceTimeline.all(role)
        assertEquals(135, SharedExperienceTimeline.eventsByIds(role, snapshot.map { it.id }).size)
        var committed = false
        assertTrue(SharedExperienceTimeline.commitIfEvidenceUnchanged(role, snapshot) { committed = true })
        assertTrue(committed)
        SharedExperienceTimeline.deleteEvent("source-134")
        assertFalse(SharedExperienceTimeline.commitIfEvidenceUnchanged(role, snapshot) { fail("Cannot accept deleted input") })
    }

    @Test fun legacyRepairIsExplicitBatchedAndOnceAfterDurableSuccess() = runBlocking {
        val context = initialize()
        val activeRole = MigratedDomainStores.characters.create("旧档角色", "").characterId
        SharedExperienceTimeline.record("legacy-live", activeRole, "私聊", "用户", "现存原始证据",
            now, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        val source = SharedExperienceTimeline.eventsByIds(activeRole, listOf("legacy-live")).single()
        val live = entry("live-memory", "有旧来源的记忆", "timeline-events:legacy-live").copy(characterId = activeRole)
        val expired = entry("old-revision", "来自已经改写版本的记忆", "timeline-events:legacy-live")
            .copy(characterId = activeRole, sourceRevisions = mapOf(source.id to source.revision + 1))
        val orphaned = entry("orphan-memory", "来自不存在来源的派生记忆", "timeline-events:legacy-missing")
            .copy(characterId = activeRole)
        val manual = entry("manual-memory", "无来源的手动旧记忆").copy(characterId = activeRole)
        val unassigned = entry("old-unassigned", "没有当前归属角色的旧档，不立即删除", "timeline-events:legacy-missing")
        // Simulate an archive written before commit-time source checks.
        LuluRepositories.memory.replaceAll(listOf(live, expired, orphaned, manual, unassigned))

        var runs = 0
        MemorySourceIntegrityRuntime.repairLegacyAfterBackfill(context) { runs++; false }
        assertEquals(4, LuluRepositories.memory.snapshot(activeRole).size)
        MemorySourceIntegrityRuntime.repairLegacyAfterBackfill(context) {
            runs++
            LuluRepositories.memory.reconcileLegacyDerivedSources()
        }
        assertEquals(setOf(live.id, manual.id), LuluRepositories.memory.snapshot(activeRole).map { it.id }.toSet())
        assertEquals(listOf(unassigned), LuluRepositories.memory.snapshot(role))
        // Calling startup again is a no-op, and the runtime did not launch a
        // recurring worker after returning from the explicit repair.
        MemorySourceIntegrityRuntime.repairLegacyAfterBackfill(context) { fail("Legacy repair repeated"); true }
        assertEquals(2, runs)
    }

    @Test fun recalledGroupSourceCannotCommitInFlightMemoryButOriginalIsRetained() = runBlocking {
        initialize()
        val viewer = MigratedDomainStores.characters.create("记忆观察者", "")
        val speaker = MigratedDomainStores.characters.create("记忆发言人", "")
        val chat = MigratedDomainStores.chat
        val room = chat.createGroupConversation("记忆撤回回归", listOf(viewer.characterId, speaker.characterId))
        val bubble = chat.appendCharacterMessage(room.id, "来源与房间必须匹配", authorCharacterId = speaker.characterId)
        val validBubble = chat.appendCharacterMessage(room.id, "继续有效的来源", authorCharacterId = speaker.characterId)
        val id = viewer.characterId
        val sourceId = "${bubble.id}:group:$id"
        val validId = "${validBubble.id}:group:$id"
        val source = SharedExperienceTimeline.eventsByIds(id, listOf(sourceId)).single()
        val oldResult = entry("old-derived", "撤回的旧来源", "timeline-events:$sourceId").copy(characterId = id)
        val unchanged = entry("kept-derived", "继续有效的记忆", "timeline-events:$validId").copy(characterId = id)
        LuluRepositories.memory.save(oldResult)
        LuluRepositories.memory.save(unchanged)
        assertTrue(SharedExperienceTimeline.commitIfEvidenceUnchanged(id, listOf(source)) {})
        assertTrue(chat.retractCharacterMessage(bubble.id, speaker.displayName))
        assertEquals(listOf(source), SharedExperienceTimeline.eventsByIds(id, listOf(sourceId)))
        assertEquals(listOf(unchanged.id), LuluRepositories.memory.snapshot(id).map { it.id })
        assertFalse(SharedExperienceTimeline.commitIfEvidenceUnchanged(id, listOf(source)) {
            fail("A late extraction must not read a withdrawn group source")
        })
    }

    @Test fun memoryIsRetainedWhenItsRawSourceWasConsideredButDidNotFitThePrompt() = runBlocking {
        initialize()
        event("target", "橘猫在桥西等我" + "一段当时的原话。".repeat(70))
        LuluRepositories.memory.save(entry("cat", "橘猫在桥西等我", "timeline-events:target"))
        val assembled = UnifiedMemoryOrchestrator.assemble(role, UnifiedMemoryRequest(currentInput = "橘猫在桥西"),
            recentCharacterBudget = 0, evidenceCharacterBudget = 0, localOnly = false)
        assertTrue(assembled.memories.any { it.id == "cat" })
        assertTrue(assembled.sourceEvidence.isBlank())
        // Full-mode owner-configured recent turns are intentionally delivered
        // intact OUTSIDE the 33k working-set budget. Disabling the old compact
        // recent character cap must not delete the owner's recent originals.
        // A remembered fact must ALSO remain injectable even if the separate
        // recalled-evidence channel is disabled by an explicit zero limit.
        val full = UnifiedMemoryOrchestrator.assemble(role, UnifiedMemoryRequest(currentInput = "橘猫在桥西"),
            recentCharacterBudget = 0, evidenceCharacterBudget = 0, localOnly = false)
        val disabledEvidence = PromptContextBudget(18, 4000, 0, 0, false, false, 0, false)
        val working = MemoryWorkingSet.assemble(full, emptyList(), emptyList(), disabledEvidence, "")
        assertTrue("memory:cat" in working.selected)
        assertTrue(working.selected.any { it.startsWith("recent:target") })
        assertFalse(working.selected.any { it.startsWith("event:") })
        assertTrue(working.sections[MemoryWorkingSet.RECENT].orEmpty()
            .contains("一段当时的原话"))
        // The same source after it falls outside the configured recent turns
        // must not sneak back through a zero-budget recalled-evidence channel.
        val older = full.copy(recentEvents = emptyList(), recentTurns = emptyList())
        val withoutRecent = MemoryWorkingSet.assemble(older, emptyList(), emptyList(),
            disabledEvidence, "")
        assertTrue("memory:cat" in withoutRecent.selected)
        assertFalse(withoutRecent.selected.any { it.startsWith("recent:") || it.startsWith("event:") })
        assertTrue(withoutRecent.sections.values.any { it.contains("橘猫在桥西等我") })
    }
}
