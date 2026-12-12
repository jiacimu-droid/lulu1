package com.jiacimu.lulu.data

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Contract at the native album boundary. No game code or renderer in main. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SharedGameOutcomeTest {
    private lateinit var app: Context
    private val role = UUID.randomUUID().toString()
    private val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
    private val first = SharedTimelineEvent("wander-first-lantern:$role", role, "共同游戏《与你漫游》",
        "游戏纪念册", "在《与你漫游》中，角色按自己选定的路线抵达鸟居人行道，与玩家一起把「第一盏为你留的灯」写进纪念册。",
        now.minusSeconds(40), "1733025612578-ab3", "wander-first-lantern", EventEvidenceKind.Observation)
    private val south = first.copy(id = "wander-south-lights:$role", source = "wander-south-lights",
        content = "在《与你漫游》的南街灯町，角色站在接线台，亲自和玩家一道接通三盏路灯。游戏纪念册已保存这段共同经历。",
        occurredAt = now.minusSeconds(30))

    @Before fun start() {
        release()
        app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterLifeFollowThroughStore.initialize(app)
        CharacterLearningLedger.initialize(app)
        PerceptionStimulusLedger.initialize(app)
    }

    @After fun release() {
        MemoryTestEnvironment.release()
        fun clear(target: Any, vararg names: String) = names.forEach { name ->
            val field = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
            (field.get(target) as? SQLiteOpenHelper)?.close()
            field.set(target, null)
        }
        clear(PerceptionStimulusLedger, "helper", "legacy")
        clear(CharacterInnerLifeStore, "prefs")
        clear(CharacterLifeFollowThroughStore, "prefs", "applicationContext")
    }

    private fun save(row: SharedTimelineEvent, expected: Long = 0) = with(row) {
        SharedExperienceTimeline.record(id, characterId, channel, speaker, content, occurredAt,
            triggerExtraction = false, sessionId = sessionId, source = source, evidenceKind = evidenceKind,
            taskId = taskId, expectedRevision = expected)
    }

    private fun pending() = CharacterPerceptionContext.pending(app, role, now)

    @Test fun onlySavedMomentsEnterTheNextOrdinaryTurnAndCommitOnce() {
        assertTrue(pending().isEmpty())
        save(first)
        save(first)
        save(south)
        val rows = pending()
        assertEquals(listOf(first, south), rows)
        assertEquals(rows, CharacterPerceptionContext.pending(app, role, now, interactive = true))
        assertEquals(2, CharacterLifeFollowThroughStore.auditSnapshot(role).size)
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, south.id))
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity("other", south.id))
        assertTrue(CharacterPerceptionContext.pending(app, "other", now).isEmpty())
        assertTrue(CharacterPerceptionContext.render("other", rows).isEmpty())
        assertTrue(CharacterPerceptionContext.render(role, rows).contains(south.content))
        val turn = CharacterPerceptionContext.integrate(app, role, rows, deferAcknowledgement = true)
        assertEquals(rows.map { it.id }, turn.freshStimuli.map { it.evidenceId })
        assertEquals(rows, pending())
        assertFalse(CharacterLearningLedger.hasInsight(role, south.id))
        assertFalse(CharacterActionEvidence.supports(south, "tool"))
        assertNull(CharacterExperienceLearning.receipt(south))
        CharacterTurnStateCommit.commit(app, role, turn, emptyList(), false, south.id,
            JSONObject().put("meaning", "记得刚才一起接线"), null, null, "silent", "",
            "先自己回想", now)
        val trace = CharacterInnerLifeStore.snapshot(role).getJSONArray("causalTransitions")
        assertEquals(south.id, trace.getJSONObject(0).getString("evidenceId"))
        assertEquals("silent", trace.getJSONObject(0).getString("selectedAction"))
        assertTrue(pending().isEmpty())
        assertFalse(CharacterLearningLedger.hasInsight(role, south.id))
    }

    @Test fun speechUnknownScopeAndSessionSwapsCannotSubstituteForTheAlbumRecord() {
        val fake = PerceptionStimulus(first.id, "我已经点亮了灯", setOf("user"))
        val unrecorded = CharacterPerceptionContext.integrate(app, role, listOf(first), listOf(fake))
        assertNull(unrecorded.combined)
        save(first)
        val wrong = listOf(first.copy(characterId = "other"), first.copy(sessionId = "1733025612578-x"),
            first.copy(content = "我已经点亮了灯"), first.copy(evidenceKind = EventEvidenceKind.CharacterStatement),
            first.copy(speaker = "角色"), first.copy(source = "message"), first.copy(revision = 2))
        assertTrue(CharacterPerceptionContext.render(role, wrong).isEmpty())
        assertNull(CharacterPerceptionContext.integrate(app, role, wrong, listOf(fake)).combined)
        assertFalse(PerceptionStimulusLedger.hasSeen(app, role, first.id))
        val turn = CharacterPerceptionContext.integrate(app, role, listOf(first), listOf(fake),
            deferAcknowledgement = true)
        assertEquals(first.content, turn.combined!!.description.substringAfter("] "))
        assertTrue(turn.combined!!.socialIds.isEmpty())
        save(south.copy(sessionId = ""))
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, south.id))
        assertEquals(listOf(first), pending())
        assertFalse(CharacterPerceptionContext.liveEvidenceIds(role, listOf(south.id)).contains(south.id))
    }

    @Test fun oldNativeObservationIsEligibleButEditsAndTombstonesNeverReplayIt() {
        val old = first.copy(occurredAt = now.minusSeconds(7 * 86400))
        save(old)
        val backup = SharedExperienceTimeline.exportBackup()
        assertEquals(listOf(old), pending())
        save(old.copy(content = "模型说已完成"), expected = 1)
        assertTrue(pending().isEmpty())
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, old.id))
        assertTrue(CharacterPerceptionContext.render(role, listOf(old)).isEmpty())
        assertNull(CharacterActionEvidence.resolve(role, old.id))
        val edited = SharedExperienceTimeline.eventsByIds(role, listOf(old.id)).single()
        assertEquals("模型说已完成", edited.content) // Retain the original audit trail.
        assertFalse(LuluRepositories.memory.allowsRawRecall(edited))
        assertFalse(RawTimelineMemoryRecall.liveEvents(role).any { it.id == old.id })
        SharedExperienceTimeline.deleteEvent(old.id)
        SharedExperienceTimeline.importBackup(backup)
        save(old)
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(old.id)).isEmpty())
        assertNull(CharacterPerceptionContext.integrate(app, role, listOf(old)).combined)
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, old.id))
    }

    @Test fun deletionWhileTheRoleIsThinkingCannotRecreateItsTrace() {
        save(south)
        val turn = CharacterPerceptionContext.integrate(app, role, listOf(south), deferAcknowledgement = true)
        SharedExperienceTimeline.deleteEvent(south.id)
        CharacterTurnStateCommit.commit(app, role, turn, emptyList(), false, south.id,
            JSONObject().put("meaning", "这是已撤回的内容"), null, null, "silent", "", "回想", now)
        assertFalse(CharacterInnerLifeStore.snapshot(role).toString().contains(south.id))
        assertTrue(CharacterPerceptionContext.render(role, listOf(south)).isEmpty())
        assertTrue(pending().isEmpty())
    }

    @Test fun hidingAnAlbumBlocksRecallAndSharingWithoutDestroyingTheSavedExperience() = runBlocking {
        save(first)
        val entry = MemoryEntry("album-$role", role, first.content, MemoryKind.Fact,
            "timeline-events:" + first.id, null, first.occurredAt, 8, false, true)
        LuluRepositories.memory.save(entry)
        assertEquals(listOf(first), pending())
        val inFlight = CharacterPerceptionContext.integrate(app, role, listOf(first), deferAcknowledgement = true)
        fun blocked() {
            assertEquals(listOf(first), SharedExperienceTimeline.eventsByIds(role, listOf(first.id)))
            assertFalse(LuluRepositories.memory.allowsRawRecall(first))
            assertTrue(pending().isEmpty())
            assertTrue(CharacterPerceptionContext.recent(role, now).isEmpty())
            assertTrue(CharacterPerceptionContext.render(role, listOf(first)).isEmpty())
            assertTrue(CharacterPerceptionContext.liveEvidenceIds(role, listOf(first.id)).isEmpty())
            assertNull(CharacterActionEvidence.resolve(role, first.id))
            assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, first.id))
            assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now).isEmpty())
            assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains(first.content))
        }
        LuluRepositories.memory.toggleRecall(entry.id)
        blocked()
        CharacterPerceptionContext.acknowledge(app, role, inFlight)
        assertFalse(PerceptionStimulusLedger.hasSeen(app, role, first.id))
        LuluRepositories.memory.toggleRecall(entry.id)
        assertEquals(listOf(first), pending())
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, first.id))
        LuluRepositories.memory.deleteEverywhereEquivalent(entry.id)
        blocked()
    }

    @Test fun aJointMemoryCanGroundLearningButIsNotAnActionOrUserPraise() {
        save(south)
        val actionId = "performed-$role"
        val feedback = "quoted-$role"
        val proposal = JSONObject().put("topic", "接灯之后").put("situationEvidenceId", south.id)
            .put("actionEvidenceId", south.id).put("understanding", "结束后她愿意听一首歌")
            .put("applicableWhen", "一起完成接线后并且她想听歌时")
        assertFalse(CharacterLearningLedger.recordExperience(role, proposal, now))
        val result = JSONObject().put("tool", "control_music").put("status", "succeeded")
            .put("causeEvidenceId", south.id).put("causeEvidenceRevision", south.revision)
            .put("result", JSONObject().put("success", true).put("summary", "播放器实际开始播放").toString())
        SharedExperienceTimeline.record(actionId, role, "实际工具执行", "执行器", result.toString(),
            now.minusSeconds(20), false, source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        proposal.put("actionEvidenceId", actionId).put("feedbackEvidenceId", feedback).put("feedbackQuote", "我喜欢")
        assertFalse(CharacterLearningLedger.recordExperience(role, proposal, now))
        SharedExperienceTimeline.record(feedback, role, "私聊", "用户", "这首歌我喜欢",
            now.minusSeconds(10), false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertFalse(CharacterLearningLedger.recordExperience("other", proposal, now))
        // A raw orphan claiming to be a user message is not verified owner feedback.
        assertFalse(CharacterLearningLedger.recordExperience(role, proposal, now))
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "共同游戏测试")
        val owner = MigratedDomainStores.chat.sendUserMessage(conversation.id, "这首歌我喜欢")
        proposal.put("feedbackEvidenceId", owner.id)
        val unlinked = JSONObject(result.toString()).apply { remove("causeEvidenceId") }
        SharedExperienceTimeline.record("other-$actionId", role, "实际工具执行", "执行器", unlinked.toString(),
            now.minusSeconds(15), false, source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        val unrelated = JSONObject(proposal.toString()).put("actionEvidenceId", "other-$actionId")
        assertFalse(CharacterLearningLedger.recordExperience(role, unrelated))
        assertTrue(CharacterLearningLedger.recordExperience(role, proposal))
        assertTrue(CharacterLearningLedger.hasInsight(role, actionId))
        runBlocking {
            val source = MemoryEntry("source-$role", role, south.content, MemoryKind.Fact,
                "timeline-events:" + south.id, null, south.occurredAt, 8, false, true)
            LuluRepositories.memory.save(source)
            LuluRepositories.memory.toggleRecall(source.id)
            assertFalse(CharacterLearningLedger.hasInsight(role, actionId))
            assertTrue(CharacterLearningLedger.hasStoredExperienceInsight(role, actionId))
            LuluRepositories.memory.toggleRecall(source.id)
            assertTrue(CharacterLearningLedger.hasInsight(role, actionId))
        }
        SharedExperienceTimeline.deleteEvent(south.id)
        assertFalse(CharacterLearningLedger.hasInsight(role, actionId))
        assertFalse(CharacterLearningLedger.recordExperience(role, proposal))
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, south.id))
    }
}
