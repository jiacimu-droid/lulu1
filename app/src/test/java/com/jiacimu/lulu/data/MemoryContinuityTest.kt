package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MemoryContinuityTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }
    private fun memory(id: String, content: String, source: String = "手动") = MemoryEntry(id, "role", content,
        MemoryKind.Fact, source, null, Instant.now(), 8, false, true)

    @Test fun legacySnapshotMigratesWithoutDroppingRowsAndNoOpMaintenanceDoesNotWrite() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences(MemorySnapshotStorage.PREFS_NAME, Context.MODE_PRIVATE)
        val role = "large-archive"
        val payload = "保留完整记忆和\\\"引号\\\"、换行\n".repeat(8192)
        val legacy = org.json.JSONObject()
            .put("entries", org.json.JSONArray().put(org.json.JSONObject()
                .put("id", "legacy-memory").put("characterId", role)
                .put("content", payload).put("kind", "Fact").put("source", "手动")
                .put("createdAt", "2026-11-15T03:00:00Z")))
            .put("processedMessageIds", org.json.JSONObject().put(role, org.json.JSONArray().put("event-1")))
        assertTrue(prefs.edit().clear().putString(MemorySnapshotStorage.LEGACY_KEY, legacy.toString()).commit())
        val repository = LocalMemoryRepository().apply { initialize(context) }
        assertEquals(payload, repository.snapshot(role).single().content)
        assertEquals(0, repository.maintain(role))
        assertFalse("No-op must not serialize or migrate a snapshot", prefs.getBoolean(MemorySnapshotStorage.FILE_KEY, false))
        repository.save(memory("new-memory", "新的记忆").copy(characterId = role))
        assertTrue(prefs.getBoolean(MemorySnapshotStorage.FILE_KEY, false))
        assertFalse(prefs.contains(MemorySnapshotStorage.LEGACY_KEY))
        val restored = LocalMemoryRepository().apply { initialize(context) }
        assertEquals(2, restored.snapshot(role).size)
        assertEquals(payload, restored.snapshot(role).single { it.id == "legacy-memory" }.content)
        assertEquals("event-1", MemorySnapshotStorage.readRoot(context, prefs)
            .getJSONObject("processedMessageIds").getJSONArray(role).getString(0))
        val file = java.io.File(context.filesDir, "memory-state-v2.json")
        assertTrue(file.setLastModified(100000L))
        val unchanged = file.lastModified()
        assertEquals(0, restored.maintain(role))
        assertEquals(unchanged, file.lastModified())
    }

    @Test fun thirtyCoreFactsSurviveOrdinaryAndCompactPromptBudgets() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        repeat(30) { index -> LuluRepositories.memory.save(memory("core-$index", "核心事实编号$index").copy(tier = MemoryTier.Core)) }
        repeat(60) { index -> LuluRepositories.memory.save(memory("ordinary-$index", "今天饮食聊天编号$index")) }
        val assembled = UnifiedMemoryOrchestrator.assemble("role", "普通问候", recallLimit = 1)
        assertEquals(30, assembled.coreMemories.size)
        assertTrue(assembled.memories.isEmpty())
        repeat(30) { index -> assertTrue(assembled.compactPromptSection(900).contains("核心事实编号$index")) }
        val restored = LocalMemoryRepository().apply { initialize(context) }
        assertEquals(30, restored.snapshot("role").count { it.tier == MemoryTier.Core })
    }

    @Test fun deletedOrDisabledMemoryCannotReturnThroughRawFallback() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        SharedExperienceTimeline.record("food-event", "role", "私聊", "用户", "我喜欢喝奶茶", triggerExtraction = false,
            evidenceKind = EventEvidenceKind.UserStatement)
        val entry = memory("food", "用户喜欢喝奶茶", "timeline-events:food-event")
        LuluRepositories.memory.save(entry)
        assertTrue(RawTimelineMemoryRecall.find("role", "喜欢喝奶茶").isNotEmpty())
        LuluRepositories.memory.toggleRecall(entry.id)
        assertTrue(RawTimelineMemoryRecall.find("role", "喜欢喝奶茶").isEmpty())
        LuluRepositories.memory.toggleRecall(entry.id)
        LuluRepositories.memory.deleteEverywhereEquivalent(entry.id)
        assertTrue(RawTimelineMemoryRecall.find("role", "喜欢喝奶茶").isEmpty())
        val restored = LocalMemoryRepository().apply { initialize(context) }
        assertFalse(restored.allowsRawRecall(SharedExperienceTimeline.all("role").single()))
    }

    @Test fun deletingAnEquivalentMemoryNeverDeletesAnotherCharactersPersonalHistory() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        val repository = LocalMemoryRepository().apply { initialize(context) }
        val suffix = java.util.UUID.randomUUID().toString()
        val roleA = "archive-a-$suffix"
        val roleB = "archive-b-$suffix"
        val sentence = "两个人亲历相同的雨天仍各自保存属于自己的记忆"
        val a = memory("memory-a-$suffix", sentence).copy(characterId = roleA)
        val b = memory("memory-b-$suffix", sentence).copy(characterId = roleB)
        repository.save(a)
        repository.save(b)
        assertEquals(1, repository.snapshot(roleA).size)
        assertEquals(1, repository.snapshot(roleB).size)
        assertEquals(1, repository.deleteEverywhereEquivalent(a.id))
        assertTrue(repository.snapshot(roleA).isEmpty())
        assertEquals(listOf(b.id), repository.snapshot(roleB).map(MemoryEntry::id))
        val reloaded = LocalMemoryRepository().apply { initialize(context) }
        assertEquals(listOf(b.id), reloaded.snapshot(roleB).map(MemoryEntry::id))
        assertEquals(1, reloaded.snapshot(roleB).size)
    }

    @Test fun extractionAndDailyMaintenanceKeepEveryDistinctDetailAndEpisode() {
        val at = Instant.parse("2026-11-15T03:00:00Z")
        val original = memory("a", "今天和主人喝了无糖红茶").copy(
            source = "timeline-events:tea-first", occurredAt = at,
            subject = "主人", slot = "饮品",
            sceneKey = "喝茶|家里|两人|清晨",
            measureKind = "cups", measureValue = 1.0, measureUnit = "杯",
        )
        val sameFact = original.copy(id = "b", source = "timeline-events:tea-second")
        assertTrue(memoriesEquivalentForMaintenance(original, sameFact))
        assertFalse(memoriesEquivalentForMaintenance(original,
            sameFact.copy(id = "day-two", occurredAt = at.plusSeconds(86_400))))
        assertFalse(memoriesEquivalentForMaintenance(original,
            sameFact.copy(id = "at-cafe", sceneKey = "喝茶|咖啡馆|两人|清晨")))
        assertFalse(memoriesEquivalentForMaintenance(original,
            sameFact.copy(id = "quantity", measureValue = 2.0)))
        assertFalse(memoriesEquivalentForMaintenance(original,
            sameFact.copy(id = "slot", slot = "早餐")))
        assertFalse(memoriesEquivalentForMaintenance(original,
            sameFact.copy(id = "more", content = "今天和主人喝了无糖红茶，她特别喜欢这个杯子")))
        val prefix = "当时主人和角色共同经历的真实细节".repeat(19)
        val longFact = original.copy(id = "long", content = prefix + "，最后两人决定留下")
        val revised = longFact.copy(id = "revised", content = prefix + "，最后两人决定离开")
        assertFalse("字数上限不能吃掉末尾的关键区别",
            memoriesEquivalentForMaintenance(longFact, revised))
        assertFalse(memoriesEquivalentForMaintenance(original,
            original.copy(id = "hand-edited", source = "手动")))
        val secondEpisode = original.copy(id = "episode", kind = MemoryKind.Timeline)
        assertFalse(memoriesEquivalentForMaintenance(secondEpisode,
            secondEpisode.copy(id = "another-episode", source = "timeline-events:tea-other")))
    }

    @Test fun writeAndDailyMaintenanceDeduplicateDatedCoreFactsAndRetainEvidence() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val repository = LocalMemoryRepository().apply { initialize(context) }
        MemoryValidityStore.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val at = Instant.parse("2026-11-01T03:00:00Z")
        fun agreement(id: String, event: String, content: String, at: Instant): MemoryEntry {
            SharedExperienceTimeline.record(event, "role", "私聊", "用户", content, at,
                triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
            val revision = SharedExperienceTimeline.eventsByIds("role", listOf(event)).single().revision
            return memory(id, content, "timeline-events:$event").copy(
                tier = MemoryTier.Core, subject = "双方", slot = "长期约定", occurredAt = at,
                sourceRevisions = mapOf(event to revision),
            )
        }
        val first = agreement("core-a", "core-event-a", "双方的长期约定：每周日一起读书。", at)
        val second = agreement("core-b", "core-event-b", "双方有长期约定：每周日一起读书！", at.plusSeconds(86_400))
        repository.save(first)
        repository.upsert(second)
        assertEquals(setOf("core-event-a", "core-event-b"), repository.snapshot("role").single().sourceIds().toSet())
        assertEquals(second.occurredAt, repository.snapshot("role").single().occurredAt)

        val inspection = memory("review", "结果复查：实际效果仍未确认，无达标证据").copy(tier = MemoryTier.Core)
        repository.save(inspection)
        assertFalse(repository.snapshot("role").single { it.id == inspection.id }.isCoreMemory())
        repository.togglePinned(inspection.id)
        assertFalse(repository.snapshot("role").single { it.id == inspection.id }.isCoreMemory())

        repository.replaceAll(listOf(first, second, inspection))
        assertEquals(listOf(second.id), CoreMemoryDelivery.distinctCore(listOf(first, second)).map { it.id })
        assertEquals(1, repository.maintain("role"))
        assertEquals(second.id, MemoryValidityStore.equivalenceSnapshot()[first.id])
        val archived = repository.snapshot("role").single { it.id == first.id }
        assertEquals(listOf("core-event-a"), archived.sourceIds())
        assertEquals(first.sourceRevisions, archived.sourceRevisions)
        assertEquals(listOf("core-event-a"), repository.equivalentSourceIds("role", second.id))
        assertFalse(repository.snapshot("role").single { it.id == inspection.id }.isCoreMemory())
        assertTrue(repository.allowsRawRecall(SharedExperienceTimeline.eventsByIds("role", archived.sourceIds()).single()))
        assertEquals(0, repository.maintain("role"))
    }

    @Test fun oppositePreferencesAreNeverMergedByTextSimilarity() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val repository = LocalMemoryRepository().apply { initialize(context) }
        repository.save(memory("yes", "用户明确表示自己平时很喜欢吃麻辣火锅"))
        repository.save(memory("no", "用户明确表示自己平时不喜欢吃麻辣火锅"))
        assertEquals(0, repository.maintain("role"))
        assertEquals(2, repository.snapshot("role").size)
    }

    @Test fun oldMemoryDefaultsAndResolvedConcernsPersistWithoutDiaryEviction() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        LuluRepositories.lexicon.initialize(context)
        val old = memory("old", "普通偏好")
        LuluRepositories.memory.save(old)
        assertEquals(MemoryTier.Stable, LocalMemoryRepository().apply { initialize(context) }.snapshot("role").single().tier)
        val now = Instant.now()
        val concern = LexiconEntry("concern", "role", LexiconSection.Concern, "等待结果", "考试结果还没出来", null, now, now)
        LuluRepositories.lexicon.save(concern)
        repeat(60) { index -> LuluRepositories.lexicon.save(LexiconEntry("diary-$index", "role", LexiconSection.Diary, "日记$index", "无关日记", null, now, now.plusSeconds(index.toLong()))) }
        assertFalse(LexiconMemoryContext.select("role", "普通问候").any { it.id == concern.id })
        val legacy = LexiconMemoryContext.select("role", "等待结果 考试结果还没出来")
        assertTrue(legacy.any { it.id == concern.id })
        val historicalSet = MemoryWorkingSet.assemble(UnifiedMemoryContext(), legacy, emptyList(),
            PromptContextBudget(18, 1000, 1000, 1000, false, false, 1500, false,
                workingSetCharacters = 4000), "")
        val historicalNotes = historicalSet.sections[MemoryWorkingSet.LEXICON].orEmpty()
        assertTrue(historicalNotes.contains("旧版关心笔记/历史参考"))
        assertTrue(historicalNotes.contains("考试结果还没出来"))
        SharedExperienceTimeline.initialize(context)
        SharedExperienceTimeline.record("event", "role", "私聊", "用户", "考试结果出来了", now,
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        LuluRepositories.lexicon.save(concern.copy(status = LexiconStatus.Resolved, sourceEventIds = listOf("event"), lastFollowUpAt = now))
        assertFalse(LexiconMemoryContext.select("role", "普通问候").any { it.id == concern.id })
        val restored = InMemoryLexiconRepository().apply { initialize(context) }.snapshot("role").first { it.id == concern.id }
        assertEquals(LexiconStatus.Resolved, restored.status)
        assertEquals(listOf("event"), restored.sourceEventIds)
        assertEquals(now, restored.lastFollowUpAt)
    }
    @Test fun activeResponsibilityKeepsLateConditionsAndFailedOutcomeInBothPromptViews() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CommitmentTaskStore.initialize(context)
        val role = "complete-duty-" + java.util.UUID.randomUUID()
        val goal = "原先讨论的目标及背景。".repeat(40) + "但尚未得到许可，不能替对方提交。"
        val condition = "需结合已取得的反馈继续判断。".repeat(30) +
            "最后一步仍未确认，不能把已经提醒视为目标完成。"
        val outcome = "已执行部分步骤并收到中间反馈。".repeat(30) +
            "最终提交失败，目标尚未达成。"
        val task = CommitmentTask(characterId = role, goal = goal,
            completionCondition = condition, lastActionResult = outcome,
            status = CommitmentTaskStatus.WaitingForFeedback)
        val foreign = CommitmentTask(characterId = role + "-other",
            goal = "另一人物的私有目标不得进入这轮",
            status = CommitmentTaskStatus.WaitingForFeedback)
        CommitmentTaskStore.save(task)
        CommitmentTaskStore.save(foreign)
        try {
            val assembled = UnifiedMemoryOrchestrator.assemble(role,
                UnifiedMemoryRequest(currentInput = "接着聊刚才的事"))
            // The full gateway uses activeTaskContext, and the compact gateway
            // also carries this protected responsibility block.
            listOf(assembled.activeTaskContext, assembled.recentTimeline,
                assembled.compactPromptSection(900)).forEach { prompt ->
                assertTrue(prompt.contains("taskId=" + task.id))
                assertTrue(prompt.contains(goal))
                assertTrue(prompt.contains(condition))
                assertTrue(prompt.contains(outcome))
                assertFalse(prompt.contains(foreign.goal))
            }
        } finally {
            CommitmentTaskStore.remove(task.id)
            CommitmentTaskStore.remove(foreign.id)
        }
    }


}
