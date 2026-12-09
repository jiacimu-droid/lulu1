package com.jiacimu.lulu

import com.jiacimu.lulu.core.LexiconEntry
import com.jiacimu.lulu.core.LexiconSection
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryTier
import com.jiacimu.lulu.data.CharacterDevelopmentStore
import com.jiacimu.lulu.data.CharacterLearningLedger
import com.jiacimu.lulu.data.CharacterRememberedItem
import com.jiacimu.lulu.data.CharacterRuntime
import com.jiacimu.lulu.data.DevelopmentKind
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.SharedExperienceTimeline
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterRememberedThingsScreenTest {
    @Test fun batchDispatchDeduplicatesTargetsAndContinuesAfterAnItemFails() = runBlocking {
        val targets = MemoryDeletionKind.entries.map { MemoryDeletionTarget(it, "same-id") }
        val visited = mutableListOf<MemoryDeletionTarget>()
        val result = deleteMemorySelection(targets + targets.first()) { target ->
            visited += target
            when (target.kind) {
                MemoryDeletionKind.Note -> error("write failed")
                MemoryDeletionKind.Timeline -> false
                else -> true
            }
        }
        assertEquals(targets, visited)
        assertEquals(MemoryBatchResult(3, 2), result)
    }

    @Test fun deletingAllMemoryRowTypesLeavesOriginalChatAndOtherRoleIntact() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(context)
        LuluRepositories.lexicon.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterLearningLedger.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val now = Instant.now()
        val role = "memory-selection-owner"
        val otherRole = "memory-selection-other"
        val raw = "memory-selection-original"
        SharedExperienceTimeline.record(raw, role, "私聊", "用户", "我喜欢一起读书", now,
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        val memory = MemoryEntry("memory-selected", role, "喜欢一起读书", MemoryKind.Fact,
            "timeline-events:$raw", now, now, 5, true, true, tier = MemoryTier.Core)
        val other = memory.copy(id = "other-memory", characterId = otherRole, source = "手动")
        val note = LexiconEntry("life-selected", role, LexiconSection.Life, "一起阅读",
            "读过一本小说", createdAt = now, updatedAt = now)
        LuluRepositories.memory.save(memory)
        LuluRepositories.memory.save(other)
        LuluRepositories.lexicon.save(note)
        assertTrue(CharacterLearningLedger.recordExperience(role, JSONObject()
            .put("experienceType", "interaction").put("topic", "一起阅读")
            .put("understanding", "读到有趣的段落时可以邀请一起读")
            .put("applicableWhen", "双方都有时间").put("feedbackEvidenceId", raw)
            .put("feedbackQuote", "我喜欢一起读书")))
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "reading-selection", DevelopmentKind.Judgment,
            "愿意分享真实读到的片段", listOf(raw), emptyList(), CharacterRuntime.personaConstraintSnapshot(role)))
        val insight = CharacterLearningLedger.listInsights(role).single()
        val growth = CharacterDevelopmentStore.active(role).single()
        val requested = setOf(memory.id, other.id)
        assertEquals(1, LuluRepositories.memory.clearCoreStatus(role, requested))
        assertEquals(0, LuluRepositories.memory.clearCoreStatus(role, requested))
        assertTrue(LuluRepositories.memory.snapshot(otherRole).single().pinned)
        val rows = listOf(
            CharacterRememberedItem("row", "记忆", memory.content, now, listOf(raw), memory = memory),
            CharacterRememberedItem("note-row", note.title, note.content, now, emptyList(), note = note),
            CharacterRememberedItem("insight-row", insight.topic, insight.understanding, now,
                listOf(raw), insight = insight),
        )
        val targets = rows.mapNotNull { it.deletionTarget() } + MemoryDeletionTarget(MemoryDeletionKind.Growth, growth.id)
        assertEquals(MemoryBatchResult(4, 0), deleteMemorySelection(targets) { deleteMemoryTarget(role, it) })
        assertTrue(CharacterLearningLedger.listInsights(role).isEmpty())
        assertTrue(CharacterDevelopmentStore.active(role).isEmpty())
        assertEquals(growth.id, CharacterDevelopmentStore.history(role).single().id)
        assertTrue(LuluRepositories.memory.snapshot(role).isEmpty())
        assertTrue(LuluRepositories.lexicon.snapshot(role).isEmpty())
        assertEquals(listOf(raw), SharedExperienceTimeline.eventsByIds(role, listOf(raw)).map { it.id })
        assertEquals(listOf(other.id), LuluRepositories.memory.snapshot(otherRole).map { it.id })
    }
}
