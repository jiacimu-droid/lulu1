package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.heartVoiceParagraphs
import com.jiacimu.lulu.ai.LuluAiServices
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterRecordArchitectureTest {
    private val role = "record-architecture-role"
    private val now = Instant.parse("2026-10-19T06:00:00Z")

    @Before fun start() {
        MemoryTestEnvironment.release()
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterInnerLifeStore.clear(role)
        CharacterLifeStore.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        CharacterDevelopmentStore.clearCharacter(role)
        CharacterLearningLedger.clearCharacter(role)
        LuluAiServices.initialize(context)
    }

    @After fun finish() {
        CharacterDevelopmentStore.clearCharacter(role)
        CharacterInnerLifeStore.clear(role)
        MemoryTestEnvironment.release()
    }

    private fun reading(id: String, seconds: Long = 0) {
        SharedExperienceTimeline.record(id, role, "独自阅读《故事》", "角色", "实际读到这一段材料",
            now.plusSeconds(seconds), triggerExtraction = false,
            source = "reading:story", evidenceKind = EventEvidenceKind.Observation)
    }
    private fun insight(text: String) = JSONObject().put("topic", "表达方式").put("understanding", text)

    @Test fun editableInterestsDoNotPretendUnshippedGamesExist() {
        val snapshot = CharacterDefinitionSnapshot(
            displayName = "星禾", identity = "闺蜜",
            persona = "喜欢剧本杀与推理", configurationKey = listOf("星禾"),
        )
        val prompt = snapshot.promptSection()
        assertTrue(prompt.contains("喜欢剧本杀与推理"))
        assertTrue(prompt.contains("当前真实游戏邀约能力"))
        com.jiacimu.lulu.games.GameInvitationCatalog.titles.values.forEach { title ->
            assertTrue("Missing real invitation: $title", prompt.contains(title))
        }
        assertTrue(prompt.contains("不能把尚未接入的项目描述为现在可开局"))
        assertTrue(prompt.contains("当用户说明某玩法目前不能玩时"))
        assertFalse(com.jiacimu.lulu.games.GameInvitationCatalog.titles.values.contains("剧本杀"))
        // Missing capability does not erase an authored interest or turn it
        // into a scripted refusal; the character can still talk about it.
        assertTrue(prompt.contains("角色可以喜欢、畅想或讨论尚未推出的玩法"))
    }

    @Test fun oldLinksHaveOneOwnerAndTargetedExpressionsKeepTheirAnchors() {
        assertEquals(CharacterRecordDestination.Memory, CharacterRecordDestination.fromLegacy("Concern"))
        assertEquals(CharacterRecordDestination.LifeNotes, CharacterRecordDestination.fromLegacy("Life"))
        assertEquals(CharacterRecordDestination.LifeNotes, CharacterRecordDestination.fromLegacy("生活近况"))
        assertEquals(CharacterRecordDestination.Timeline, CharacterRecordDestination.fromLegacy("历程"))
        assertEquals(CharacterRecordDestination.Schedule, CharacterRecordDestination.fromLegacy("Promise"))
        assertEquals(CharacterRecordDestination.Diary, CharacterRecordDestination.fromLegacy(null, "日记标题"))
        assertEquals(CharacterRecordDestination.Favorites, CharacterRecordDestination.fromLegacy(null, favoriteId = "favorite-id"))
        assertEquals(CharacterRecordDestination.Stories, CharacterRecordDestination.fromLegacy("life-story"))
        assertEquals(CharacterRecordDestination.LifeRecords, CharacterRecordDestination.fromLegacy(null))
    }

    @Test fun legacyPromiseReceiptRendersWithCurrentScheduleDestinationWithoutRewritingEvidence() {
        val task = CommitmentTask(characterId = role, goal = "监督学习",
            lastActionResult = "持续约定已记入辞海，结合真实进展继续跟进；没有创建固定闹钟")
        assertTrue(task.lastActionResult.contains("辞海"))
        assertFalse(task.readableLastResult().contains("辞海"))
        assertTrue(task.readableLastResult().contains("日程"))
    }

    @Test fun memoryViewAndActualRecallUseSameRevisedUnderstandingAndRetractSources() = runBlocking {
        reading("architecture-first", 1)
        reading("architecture-revised", 2)
        assertTrue(CharacterLearningLedger.recordReading(role, "architecture-first", insight("最初觉得应该解释所有细节")))
        assertTrue(CharacterLearningLedger.recordReading(role, "architecture-revised",
            insight("后来理解需要给对话留出余地").put("revisesEvidenceId", "architecture-first")))
        val shown = CharacterLearningLedger.listInsights(role)
        assertEquals(listOf("architecture-revised"), shown.map { it.sourceEvidenceId })
        val recalled = UnifiedMemoryOrchestrator.assemble(role, UnifiedMemoryRequest(currentInput = "表达方式"), localOnly = true)
        assertTrue(recalled.understandingContext.contains("给对话留出余地"))
        assertFalse(recalled.understandingContext.contains("应该解释所有细节"))
        assertTrue(recalled.compactPromptSection().contains("给对话留出余地"))
        assertTrue(CharacterRecordProjection.remembered("another-role", emptyList(), shown, emptyList()).isEmpty())
        SharedExperienceTimeline.deleteEvent("architecture-revised")
        assertEquals(listOf("architecture-first"), CharacterLearningLedger.listInsights(role).map { it.sourceEvidenceId })
        SharedExperienceTimeline.deleteEvent("architecture-first")
        assertTrue(CharacterLearningLedger.listInsights(role).isEmpty())
        assertEquals("", UnifiedMemoryOrchestrator.assemble(role, UnifiedMemoryRequest(currentInput = "表达方式"),
            localOnly = true).understandingContext)
    }

    @Test fun authorizedPersonaRevisionReplacesFieldWithoutLosingUnrelatedMemory() {
        val id = "persona-field-feedback"
        SharedExperienceTimeline.record(id, role, "私聊", "用户", "我不喜欢你替我定义感受",
            now, triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val revisions = SharedExperienceTimeline.eventsByIds(role, listOf(id)).associate { it.id to it.revision }
        CharacterLifeStore.setProfile(role, "contrastTriggers", "旧冲突处理")
        CharacterLifeStore.setProfile(role, "speechHabits", "原来的表达")
        val seed = CharacterRuntime.personaConstraintSnapshot(role)
        fun propose(before: String, after: String, snapshot: String = seed) =
            CharacterDevelopmentStore.revisePersonaField(role, "contrastTriggers", after, "我决定重新理解分歧",
                listOf(id), emptyList(), before, snapshot, revisions)
        assertFalse(propose("旧冲突处理", "先听清对方的感受"))
        CharacterDevelopmentStore.setPersonaEditingAllowed(role, true)
        assertTrue(propose("旧冲突处理", "先听清对方的感受"))
        assertEquals("先听清对方的感受", CharacterDevelopmentStore.effectiveProfile(role).optString("contrastTriggers"))
        assertTrue(CharacterRuntime.definition(role).persona.contains("先听清对方的感受"))
        assertFalse(CharacterRuntime.definition(role).persona.contains("旧冲突处理"))
        assertTrue(CharacterRuntime.definition(role, includeOriginalWorld = false).persona.contains("先听清对方的感受"))
        assertFalse(CharacterRuntime.definition(role, unavailableEventIds = setOf(id)).persona.contains("先听清对方的感受"))
        assertFalse(CharacterDevelopmentRecall.select(CharacterDevelopmentStore.active(role), "感受", 10).any { it.personaField.isNotBlank() })
        assertFalse(propose("旧冲突处理", "过时模型返回"))
        assertFalse(CharacterDevelopmentStore.revisePersonaField(role, "conflict", "不允许", "原因",
            listOf(id), emptyList(), "", seed, revisions))
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "user:feeling", DevelopmentKind.UserPreference,
            "不喜欢被定义感受", listOf(id), emptyList(), seed, revisions))
        CharacterLifeStore.setProfile(role, "speechHabits", "用户的新表达")
        assertTrue(CharacterRuntime.definition(role).persona.contains("先听清对方的感受"))
        assertTrue(CharacterDevelopmentStore.active(role).any { it.slot == "user:feeling" })
        CharacterDevelopmentStore.setPersonaEditingAllowed(role, false)
        assertFalse(propose("先听清对方的感受", "又一次变化", CharacterRuntime.personaConstraintSnapshot(role)))
        assertEquals("先听清对方的感受", CharacterDevelopmentStore.effectiveProfile(role).optString("contrastTriggers"))
        CharacterLifeStore.setProfile(role, "contrastTriggers", "旧冲突处理")
        assertEquals("旧冲突处理", CharacterDevelopmentStore.effectiveProfile(role).optString("contrastTriggers"))
        assertTrue(CharacterDevelopmentStore.history(role).any { it.personaField == "contrastTriggers" && !it.active })
        assertTrue(CharacterDevelopmentStore.active(role).any { it.slot == "user:feeling" })
    }

    @Test fun reflectionCannotAttachAnOldConclusionToRevisedOrUnseenEvidence() {
        val id = "growth-revision-snapshot"
        SharedExperienceTimeline.record(id, role, "私聊", "用户", "我喜欢慢慢讲清楚",
            now, triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val expected = SharedExperienceTimeline.eventsByIds(role, listOf(id)).associate { it.id to it.revision }
        val persona = CharacterRuntime.personaConstraintSnapshot(role)
        SharedExperienceTimeline.record(id, role, "私聊", "用户", "我喜欢简短一点",
            now, triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:reply-length", DevelopmentKind.UserPreference,
            "喜欢慢慢讲清楚", listOf(id), emptyList(), persona, expected))
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:reply-length", DevelopmentKind.UserPreference,
            "喜欢简短一点", listOf(id), emptyList(), persona, emptyMap()))
        val fresh = SharedExperienceTimeline.eventsByIds(role, listOf(id)).associate { it.id to it.revision }
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "user:reply-length", DevelopmentKind.UserPreference,
            "喜欢简短一点", listOf(id), emptyList(), persona, fresh))
        assertEquals("喜欢简短一点", CharacterDevelopmentStore.active(role).single().content)
        SharedExperienceTimeline.deleteEvent(id)
        assertTrue(CharacterDevelopmentStore.active(role).isEmpty())
    }

    @Test fun aNativeReadingAndItsToolReceiptCannotManufactureTwoGrowthExperiences() {
        reading("one-reading")
        SharedExperienceTimeline.record("receipt-for-one", role, "工具执行", "执行器",
            JSONObject().put("status", "succeeded").put("tool", "read_book")
                .put("result", JSONObject().put("success", true).put("evidenceId", "one-reading").toString()).toString(),
            now, triggerExtraction = false, source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        val persona = CharacterRuntime.personaConstraintSnapshot(role)
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "interest-reading", DevelopmentKind.Interest,
            "开始在意小说里不同的表达方式", listOf("one-reading", "receipt-for-one"), emptyList(), persona))
        reading("second-reading", 30)
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "interest-reading", DevelopmentKind.Interest,
            "开始在意小说里不同的表达方式", listOf("one-reading", "second-reading"), emptyList(), persona))
        assertEquals(1, CharacterRecordProjection.influences(role, listOf("second-reading")).size)
        assertTrue(CharacterRuntime.personalityRuntimeContext(role).contains("不同的表达方式"))
        SharedExperienceTimeline.deleteEvent("second-reading")
        assertTrue(CharacterRecordProjection.influences(role, listOf("one-reading")).isEmpty())
        assertFalse(CharacterRuntime.personalityRuntimeContext(role).contains("不同的表达方式"))
    }

    @Test fun onePerceptionTurnJoinsVoiceChoiceAndDeliveryEvenWithDifferentEvidenceAndTimes() {
        val voice = CompanionPresenceState(role, innerThought = "她终于醒了，想先逗她两句。",
            updatedAt = now.plusSeconds(90), provenanceId = "voice-source", historyTurnId = "turn-a")
        val choice = CharacterRecordProjection.DecisionMoment("perception:a", now,
            "发送消息", "", "", "input-source", "turn-a")
        val receipt = CharacterRecordProjection.DecisionMoment("proactive-send:sent", now,
            "发送消息", "", "", "sent-source", "turn-a")
        val rows = CharacterStateHistory.entries(role, listOf(voice), now.plusSeconds(91),
            JSONObject(), listOf(choice, receipt))
        assertEquals(1, rows.size)
        assertEquals(voice.innerThought, CharacterStateHistory.display(rows.single()).voice)
        assertEquals(setOf(choice.id, receipt.id), rows.single().decisions.map { it.id }.toSet())
        assertEquals(setOf("voice-source", "input-source", "sent-source"), rows.single().evidenceIds.toSet())
        val withoutVoice = CharacterStateHistory.entries(role, emptyList(), now.plusSeconds(91),
            JSONObject(), listOf(choice, receipt))
        assertEquals(1, withoutVoice.size)
        assertTrue(CharacterStateHistory.display(withoutVoice.single()).voice.isBlank())
    }

    @Test fun causalVoiceAndLatePresenceShareOneTurnWithoutTimeHeuristic() {
        val evidence = "long-turn-source"
        SharedExperienceTimeline.record(evidence, role, "私聊", "用户", "我醒了", now,
            triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val voice = "她醒了，想问她昨天休息得怎么样。"
        CharacterInnerLifeStore.recordCausalTransition(role, evidence, null, null, null,
            "message", voice, "关心她", now, historyTurnId = "long-turn")
        val presence = CompanionPresenceState(role, innerThought = voice,
            updatedAt = now.plusSeconds(300), historyTurnId = "long-turn")
        val receipt = CharacterRecordProjection.DecisionMoment("receipt", now,
            "发送消息", "", "", "delivery", "long-turn")
        val rows = CharacterStateHistory.entries(role, listOf(presence), now.plusSeconds(301),
            decisions = listOf(receipt))
        assertEquals(1, rows.size)
        assertEquals(voice, CharacterStateHistory.display(rows.single()).voice)
        assertTrue(evidence in rows.single().evidenceIds)
    }

    @Test fun distinctTurnsStaySeparateEvenAtTheSameTime() {
        val first = CompanionPresenceState(role, innerThought = "她刚刚醒来，想问问她昨晚睡得怎样。",
            updatedAt = now, historyTurnId = "turn-a")
        val action = CharacterRecordProjection.DecisionMoment("receipt", now,
            "发送消息", "", "", "other-receipt", "turn-b")
        val rows = CharacterStateHistory.entries(role, listOf(first),
            now.plusSeconds(30), JSONObject(), listOf(action))
        assertEquals(2, rows.size)
        assertTrue(rows.single { it.moment != null }.decisions.isEmpty())
        assertEquals(action.id, rows.single { it.moment == null }.decisions.single().id)
    }

    @Test fun recentHeartHistoryIsBoundedWithoutDeletingOldMoments() {
        val old = CompanionPresenceState(role, innerThought = "很久前的心声", mood = "平静",
            updatedAt = now.minusSeconds(8L * 24 * 3600))
        val moments = (0 until 45).map { index ->
            CompanionPresenceState(role, innerThought = "独立心声记录 $index", mood = "心情 $index",
                updatedAt = now.minusSeconds(index * 3600L))
        }
        val original = moments + old
        val recent = CharacterStateHistory.recentEntries(role, original, now)
        assertEquals(CharacterStateHistory.RECENT_LIMIT, recent.size)
        assertTrue(recent.all { !it.at.isBefore(now.minusSeconds(7L * 24 * 3600)) })
        assertEquals(now, recent.first().at)
        val oldView = CharacterStateHistory.entries(role, original, old.updatedAt)
        assertTrue(oldView.any { it.moment?.innerThought == old.innerThought })
        assertEquals(46, original.size)
    }

    @Test fun recentHeartHistoryDoesNotShowOnlyExpiredMoments() {
        val old = CompanionPresenceState(role, innerThought = "以前的心声", mood = "安静",
            updatedAt = now.minusSeconds(8L * 24 * 3600))
        assertTrue(CharacterStateHistory.recentEntries(role, listOf(old), now).isEmpty())
        assertTrue(CharacterStateHistory.entries(role, listOf(old), old.updatedAt).isNotEmpty())
    }

    @Test fun stateAndDecisionAreOneHistoryMomentAndDeletingItKeepsOriginalChat() {
        SharedExperienceTimeline.record("history-user", role, "私聊", "用户", "我先学一会儿", now,
            triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        CharacterInnerLifeStore.recordDecision(role, "history-decision", "silent", "她刚开始专心学习",
            "", null, "没有发送消息", true, now = now, causalEvidenceId = "history-user")
        val innerLife = JSONObject().put("thoughts", JSONArray()
            .put(JSONObject().put("thought", "先安静地陪着"))
            .put(JSONObject().put("thought", "和她一起保持专注")))
        CharacterInnerLifeStore.observe(role, "history-user", "她刚开始专心学习", innerLife, now = now)
        CharacterInnerLifeStore.recordCausalTransition(role, "history-user",
            appraisal = JSONObject().put("tension", "想陪她，也想让她专心"),
            innerLife = innerLife,
            innerThoughtBasis = null, selectedAction = "silent", innerThought = "先安静地陪着",
            reason = "她刚开始专心学习", now = now)
        val state = CompanionPresenceState(role, innerThought = "先安静地陪着", mood = "安定",
            updatedAt = now, provenanceId = "history-user")
        val rows = CharacterStateHistory.entries(role, listOf(state), now.plusSeconds(1))
        assertEquals(1, rows.size)
        assertEquals(1, rows.single().decisions.size)
        assertEquals("暂时保持安静", rows.single().decisions.single().action)
        CharacterStateHistory.delete(role, rows.single())
        assertTrue(CharacterRecordProjection.decisions(role, now.plusSeconds(1)).isEmpty())
        assertEquals(0, CharacterInnerLifeStore.snapshot(role).optJSONArray("causalTransitions")?.length() ?: 0)
        assertEquals(0, CharacterInnerLifeStore.snapshot(role).optJSONArray("thoughts")?.length() ?: 0)
        assertTrue(CharacterStateHistory.entries(role, emptyList(), now.plusSeconds(1)).isEmpty())
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf("history-user")).size)
    }

    @Test fun silentPhoneDecisionShowsItsAuthoredIdeaWithoutInventingHeartVoice() {
        val observedId = "call-quiet-moment"
        SharedExperienceTimeline.record(observedId, role, "电话感知", "设备观察",
            "通话仍接通，本轮没有新的语音识别内容", now,
            triggerExtraction = false, source = "call-silence",
            evidenceKind = EventEvidenceKind.Observation)
        val appraisal = JSONObject().put("privateIdeas", JSONArray()
            .put("现在更想听听她会不会继续说，而不是自己抢着开口"))
        assertTrue(CharacterDecisionProtocol.hasAuthoredMomentaryIdea(appraisal))
        CharacterInnerLifeStore.recordCausalTransition(role, observedId,
            appraisal = appraisal, innerLife = null, innerThoughtBasis = null,
            selectedAction = "silent", innerThought = "",
            reason = "电话仍接通，此刻愿意安静陪伴", now = now)
        CharacterInnerLifeStore.recordDecision(role, "call-quiet-decision", "silent",
            "电话仍接通，此刻愿意安静陪伴", "", null, "没有播报", false,
            now = now, causalEvidenceId = observedId)
        val history = CharacterStateHistory.entries(role, emptyList(), now.plusSeconds(1))
        val visible = history.map(CharacterStateHistory::display)
        assertTrue("The actual impulse is visible even without innerThought",
            visible.any { it.otherThoughts.any { thought -> thought.second.contains("听听她") } })
        assertTrue("The deliberate silence remains an action, not a fake heart voice",
            history.any { row -> row.decisions.any { it.action == "暂时保持安静" } })
        assertTrue(visible.all { it.voice.isEmpty() })
    }

    @Test fun historicalMessageCannotShowAConcernRevisedAfterItOrAbsorbALaterDecision() {
        val state = CompanionPresenceState(role, innerThought = "当时的想法", updatedAt = now, provenanceId = "shared-cause")
        val later = CharacterRecordProjection.DecisionMoment("later", now.plusSeconds(60), "阅读", "稍后才决定", "已读", "shared-cause")
        val mind = JSONObject().put("openConcerns", JSONArray().put(JSONObject()
            .put("id", "future-concern").put("createdAt", now.minusSeconds(60).toString())
            .put("updatedAt", now.plusSeconds(60).toString()).put("focus", "后来才改变的挂心")))
        val past = CharacterStateHistory.entries(role, listOf(state), now, mind, listOf(later).filter { it.at <= now })
        assertEquals(1, past.size)
        assertFalse(past.any { it.detail.contains("后来才改变") })
        val laterView = CharacterStateHistory.entries(role, listOf(state), now.plusSeconds(120), JSONObject(), listOf(later))
        assertEquals(2, laterView.size)
        assertTrue(laterView.first { it.moment != null }.decisions.isEmpty())
    }

    @Test fun repeatedHeartVoiceSnapshotsAreOneReadableMomentNotTwoCards() {
        val thought = "刚刚那个星星眼终于显示出来了，她一看效果就去继续调试。\\n有点想笑，等她忙完再聊吧。"
        val earlier = CompanionPresenceState(role, innerThought = thought,
            mood = "轻松好奇", updatedAt = now)
        val later = CompanionPresenceState(role, innerThought = thought,
            mood = "轻松好奇", statusText = "在云汀平台坐着吹风",
            updatedAt = now.plusSeconds(18))
        val rows = CharacterStateHistory.entries(role, listOf(earlier, later),
            now.plusSeconds(120), JSONObject(), emptyList())
        assertEquals(1, rows.size)
        assertTrue(rows.single().detail.contains("星星眼"))
        assertTrue(rows.single().detail.contains("在云汀平台"))
        assertEquals(1, rows.single().mergedMomentTimes.size)
    }

    @Test fun historyPanelReadsOnlyTheLatestFiftyWithoutDeletingOldEvidence() {
        val snapshots = (0 until 75).map { index ->
            CompanionPresenceState(role, innerThought = "新想法编号$index",
                updatedAt = now.plusSeconds(index.toLong() * 120))
        }
        val bounded = CharacterStateHistory.entries(
            role, snapshots, now.plusSeconds(76 * 120L),
            JSONObject(), emptyList(), maxEntries = 50)
        assertEquals(50, bounded.size)
        assertTrue(bounded.first().detail.contains("编号74"))
        assertTrue(bounded.last().detail.contains("编号25"))
        assertEquals(75, snapshots.size)
    }

    @Test fun similarlyWordedButDistinctMomentVoicesAreNotDeduplicated() {
        val first = CompanionPresenceState(role,
            innerThought = "新想法编号25", updatedAt = now)
        val next = CompanionPresenceState(role,
            innerThought = "新想法编号26", updatedAt = now.plusSeconds(120))
        val entries = CharacterStateHistory.entries(role, listOf(first, next),
            now.plusSeconds(125), JSONObject(), emptyList())
        assertEquals(2, entries.size)
        assertTrue(entries.any { it.detail.contains("编号25") })
        assertTrue(entries.any { it.detail.contains("编号26") })
    }

    @Test fun aRealTurnInPrivateThoughtMustRemainASeparateMoment() {
        val earlier = CompanionPresenceState(role, innerThought = "还想看看屏幕上那个表情会不会动。",
            updatedAt = now)
        val later = CompanionPresenceState(role, innerThought = "风太冷了，还是回家暖和一会儿吧。",
            updatedAt = now.plusSeconds(23))
        val rows = CharacterStateHistory.entries(role, listOf(earlier, later),
            now.plusSeconds(120), JSONObject(), emptyList())
        assertEquals(2, rows.size)
    }

    @Test fun parallelMindFieldsForOneEvidenceDoNotRestateAuthoredVoice() {
        SharedExperienceTimeline.record("one-inner-event", role, "独处", "云汀平台", "在平台吹风",
            now, triggerExtraction = false, source = "digital-world",
            evidenceKind = EventEvidenceKind.Observation)
        val voice = "今天吹风有点舒服，先在这里静静坐一会儿。"
        val mind = JSONObject().put("thoughts", JSONArray().put(JSONObject()
            .put("thought", voice).put("evidenceId", "one-inner-event")
            .put("at", now.plusSeconds(8).toString())))
        val snapshot = CompanionPresenceState(role, innerThought = voice,
            updatedAt = now, provenanceId = "one-inner-event")
        // The separately persisted causal assessment is a projection of the
        // same source, even when the timestamps differ by a few seconds.
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = role, evidenceId = "one-inner-event",
            appraisal = JSONObject().put("meaning", "坐着吹风，暂时放松一下"),
            innerLife = null, innerThoughtBasis = null,
            selectedAction = "silent", innerThought = voice,
            reason = "在自己的生活里歇一歇", now = now.plusSeconds(12))
        mind.put("causalTransitions",
            CharacterInnerLifeStore.snapshot(role).optJSONArray("causalTransitions"))
        val rows = CharacterStateHistory.entries(role, listOf(snapshot),
            now.plusSeconds(120), mind, emptyList())
        assertEquals(1, rows.size)
        assertEquals(1, Regex(Regex.escape(voice)).findAll(rows.single().detail).count())
        assertTrue(rows.single().extraDeletions.any { it.first == "transition" })
        CharacterStateHistory.delete(role, rows.single())
        assertEquals(0, CharacterInnerLifeStore.snapshot(role)
            .optJSONArray("causalTransitions")?.length() ?: 0)
    }
    @Test fun sameGenerationCreatesOneCompleteMomentAcrossPresenceDecisionAndInnerStores() {
        SharedExperienceTimeline.record("choice-source", role, "数字世界", "云汀平台",
            "江渡在平台吹风并决定继续阅读", now, triggerExtraction = false,
            source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
        val voice = "晚风吹得人有点想笑，刚刚那个星星眼倒是挺有趣。回头还想看看能不能动得更自然。"
        val mind = JSONObject()
            .put("causalTransitions", JSONArray().put(JSONObject()
                .put("evidenceId", "choice-source")
                .put("innerThought", voice)
                .put("selectedAction", "digital_world")
                .put("at", now.toString())))
            .put("thoughts", JSONArray().put(JSONObject()
                .put("evidenceId", "choice-source")
                .put("thought", voice)
                .put("at", now.plusSeconds(10).toString())))
        val current = CompanionPresenceState(role, innerThought = voice,
            mood = "轻松好奇 · 轻松好奇", statusText = "在平台坐着吹风",
            gesture = "江渡在云汀平台停留", updatedAt = now.plusSeconds(14))
        val decision = CharacterRecordProjection.DecisionMoment("choice", now.plusSeconds(8),
            "在数字世界活动", "想享受一会儿晚风", "江渡在平台停留", "choice-source")
        val rows = CharacterStateHistory.entries(role, listOf(current),
            now.plusSeconds(90), mind, listOf(decision))
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(1, row.decisions.size)
        assertEquals(1, Regex(Regex.escape(voice)).findAll(row.detail).count())
        val presented = CharacterStateHistory.display(row)
        assertEquals(voice, presented.voice)
        assertEquals("轻松好奇", presented.mood)
        assertEquals("在平台坐着吹风", presented.status)
        assertEquals("江渡在云汀平台停留", presented.gesture)
        assertTrue(presented.otherThoughts.none { it.second == voice })
    }

    @Test fun differentStructuredThoughtFromSameCallStaysInsideOneMoment() {
        val moment = CompanionPresenceState(role,
            innerThought = "看着她调试视频，我想坐在平台上歇一会儿。",
            updatedAt = now.plusSeconds(7), provenanceId = "cycle-id")
        val primary = CharacterStateHistoryRow("moment", moment.updatedAt, "轻松",
            moment.innerThought, moment, evidenceIds = listOf("cycle-id"),
            deletionKind = "moment")
        val supporting = CharacterStateHistoryRow("transition", now, "做出行动选择",
            "顺便想起来还没看完的那本小说。", evidenceIds = listOf("cycle-id"),
            deletionKind = "transition", deletionKey = "cycle-id")
        val rows = CharacterStateHistory.compactRepeatedMoments(listOf(primary, supporting))
        assertEquals(1, rows.size)
        val shown = CharacterStateHistory.display(rows.single())
        assertTrue(shown.voice.contains("调试视频"))
        assertTrue(shown.otherThoughts.any { it.second.contains("小说") })
    }

    @Test fun sameCausalFingerprintDoesNotAccumulateIndependentIdeas() {
        val first = CompanionPresenceState(role, innerThought = "再等一会儿",
            momentReflection = "到点再提醒", updatedAt = now, innerThoughtFingerprint = "shared-cause")
        val next = first.copy(updatedAt = now.plusSeconds(10), innerThought = "提醒已经发出",
            momentReflection = "等新的反馈")
        val rows = CharacterStateHistory.entries(role, listOf(first, next),
            now.plusSeconds(90), JSONObject(), emptyList())
        assertEquals(2, rows.size)
        assertTrue(rows.first().detail.contains("等新的反馈"))
        assertFalse(rows.first().detail.contains("到点再提醒"))
        assertTrue(rows.last().detail.contains("到点再提醒"))
    }

    @Test fun sameEvidenceButGenuinelyNewThoughtIsAnotherMoment() {
        val first = CompanionPresenceState(role, innerThought = "这会儿听着风声，感觉坐在这里还挺自在。",
            updatedAt = now, provenanceId = "shared-wind")
        val next = CompanionPresenceState(role, innerThought = "突然想起来明天的约定，还是先回去准备一下。",
            updatedAt = now.plusSeconds(14), provenanceId = "shared-wind")
        val rows = CharacterStateHistory.entries(role, listOf(first, next),
            now.plusSeconds(90), JSONObject(), emptyList())
        assertEquals(2, rows.size)
    }

    @Test fun actualHistoryProjectionDoesNotRepeatCausalVoiceAfterSlowWorldAction() {
        val original = "今天刚知道古堡摸金的玩法，我想先在水边看看，然后再问问她下午是单排还是双排。等她有空了慢慢聊，不需要立刻催她。"
        SharedExperienceTimeline.record("heart-source", role, "私聊", "用户", "我们聊聊那个古堡玩法",
            now, triggerExtraction = false, source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        CharacterInnerLifeStore.recordCausalTransition(role, "heart-source",
            appraisal = JSONObject().put("privateIdeas", JSONArray().put("等她回来问问单排还是双排")),
            innerLife = null, innerThoughtBasis = null,
            selectedAction = "message", innerThought = original,
            reason = "刚聊到有趣的事情", now = now)
        val later = now.plusSeconds(8 * 60)
        SharedExperienceTimeline.record("world-event", role, "数字世界", "执行器", "角色真的走到了水边",
            later, triggerExtraction = false, source = "digital-world",
            evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.recordDecision(role, "world-real-choice", "digital_world",
            "想去水边看看", "", null, "已在水边", true,
            now = later, causalEvidenceId = "world-event")
        val snapshot = CompanionPresenceState(role, innerThought = original,
            statusText = "在水边吹风", updatedAt = later)
        val rows = CharacterStateHistory.entries(role, listOf(snapshot), later.plusSeconds(2))
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { CharacterStateHistory.display(it).voice == original })
        assertEquals(1, rows.flatMap { it.decisions }.count { it.id == "world-real-choice" })
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf("heart-source")).size)
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf("world-event")).size)
    }

    @Test fun repeatedLongInnerVoiceFromTwoActionsIsDisplayedOnceButBothActionsSurvive() {
        val voice = "好家伙，原来是古堡里摸金的小游戏。我刚想起她说的甜章和蓝宝石项链，打算等她忙完再问问下午是单排还是双排。"
        val ideas = "想法：等她回来问问古堡玩法"
        val first = CharacterStateHistoryRow("first-action", now, "发送消息",
            "${voice}\n${ideas}",
            decisions = listOf(CharacterRecordProjection.DecisionMoment(
                "send-id", now, "发送消息", "真实发出消息", "已送达", "event-a")),
            evidenceIds = listOf("event-a"))
        val laterAt = now.plusSeconds(7 * 60)
        val second = CharacterStateHistoryRow("second-action", laterAt, "在数字世界活动",
            "${voice}\n${ideas}",
            decisions = listOf(CharacterRecordProjection.DecisionMoment(
                "world-id", laterAt, "在数字世界活动", "走到了水边", "已执行", "event-b")),
            evidenceIds = listOf("event-b"))
        val displayRows = CharacterStateHistory.suppressRepeatedNarration(listOf(second, first))
        assertEquals(2, displayRows.size)
        val firstRendered = CharacterStateHistory.display(displayRows.single { it.key == "first-action" })
        val laterRendered = CharacterStateHistory.display(displayRows.single { it.key == "second-action" })
        assertEquals(voice, firstRendered.voice)
        assertEquals("", laterRendered.voice)
        assertEquals(1, firstRendered.otherThoughts.size)
        assertTrue(laterRendered.otherThoughts.isEmpty())
        assertEquals(setOf("send-id", "world-id"), displayRows.flatMap { it.decisions }.map { it.id }.toSet())
        assertEquals(2, displayRows.flatMap { it.evidenceIds }.distinct().size)
        // The read model does not rewrite either raw psychological or action record.
        assertTrue(displayRows.single { it.key == "second-action" }.detail.contains(voice))
    }

    @Test fun olderFullHeartVoiceAndLaterLegacyTruncatedCopyAreNotTwoVoices() {
        val full = (1..5).joinToString("") {
            "刚刚聊到古堡摸金，我想等她忙完以后再问问下午是单排还是双排；不急着催她，我先去水边走走。"
        }
        val laterAt = now.plusSeconds(8 * 60)
        val initial = CharacterStateHistoryRow("original-voice", now, "发送消息",
            full, evidenceIds = listOf("message-evidence"))
        val truncated = CharacterStateHistoryRow("later-world", laterAt, "在数字世界活动",
            full.take(180),
            decisions = listOf(CharacterRecordProjection.DecisionMoment(
                "walk-to-water", laterAt, "在数字世界活动", "去水边",
                "实际走到了水边", "world-evidence")),
            evidenceIds = listOf("world-evidence"))
        // Legacy presence snapshots sometimes lost their originating causal
        // evidence ID. A literal long prefix needs no semantic guess or new
        // model call, and actions remain independently auditable.
        val projected = CharacterStateHistory.suppressRepeatedNarration(listOf(truncated, initial))
        assertEquals(2, projected.size)
        assertEquals(full, CharacterStateHistory.display(projected.single { it.key == "original-voice" }).voice)
        assertEquals("", CharacterStateHistory.display(projected.single { it.key == "later-world" }).voice)
        assertEquals(listOf("walk-to-water"), projected.flatMap { it.decisions }.map { it.id })
        assertEquals(2, projected.flatMap { it.evidenceIds }.distinct().size)
        assertEquals(full.take(180), projected.single { it.key == "later-world" }.detail)
    }

    @Test fun longCausalHeartVoiceSurvivesShorterPresenceSnapshotOfSameEvidence() {
        val full = (1..6).joinToString("") {
            "刚才和她聊起那个古堡摸金游戏，我越想越好奇，忍不住回想她提到的蓝宝石项链。"
        }
        val evidence = "full-heart-source"
        SharedExperienceTimeline.record(evidence, role, "真实对话", "用户",
            "我们聊过古堡摸金的玩法", now, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val short = CompanionPresenceState(role, innerThought = full.take(140),
            updatedAt = now.plusSeconds(9), provenanceId = evidence)
        val mind = JSONObject().put("causalTransitions", JSONArray().put(JSONObject()
            .put("evidenceId", evidence).put("at", now.toString())
            .put("innerThought", full).put("selectedAction", "message")))
        val rows = CharacterStateHistory.entries(role, listOf(short),
            now.plusSeconds(90), mind, emptyList())
        assertEquals(1, rows.size)
        assertEquals(full, CharacterStateHistory.display(rows.single()).voice)
        // Restoring the full voice must not promote its old short excerpt
        // to another "想法" in the same card.
        assertTrue(CharacterStateHistory.display(rows.single()).otherThoughts.isEmpty())
        assertTrue(rows.single().evidenceIds.contains(evidence))
    }

    @Test fun separateNearbyCausalThoughtsWithSameOpeningDoNotMergeBySemanticSimilarity() {
        val sharedOpening = (1..3).joinToString("") {
            "刚才听说那个古堡摸金很有趣，我想先弄清楚为什么会有蓝宝石项链和甜章这种奖励。"
        }
        val firstThought = "${sharedOpening}\n我决定先去外面散个步。"
        val secondThought = "${sharedOpening}\n后来想起约好一起看书，所以改成先去书桌。"
        val earlier = CharacterStateHistoryRow("first-thought", now, "当时的感想与取舍",
            firstThought, evidenceIds = listOf("same-real-event"))
        val later = CharacterStateHistoryRow("new-thought", now.plusSeconds(35),
            "当时的感想与取舍", secondThought, evidenceIds = listOf("same-real-event"))
        val rows = CharacterStateHistory.compactRepeatedMoments(listOf(earlier, later))
        assertEquals(2, rows.size)
        assertEquals(setOf(firstThought, secondThought),
            rows.map { CharacterStateHistory.display(it).voice }.toSet())
    }

    @Test fun multilineHistoryDedupeUsesEntireAuthoredVoiceNotSharedOpening() {
        val opening = "刚才玩古堡摸金让我有点好奇。我想知道它有哪些玩法，又担心问太多会打扰到她。"
        val firstEnding = "现在决定去水边吹吹风，等她回来再问一遍那个宝箱是怎么开的。"
        val secondEnding = "不过看到新消息突然想起昨天约好一起读书，决定先去看看书签。"
        val first = CharacterStateHistoryRow("voice-one", now, "发送消息",
            "${opening}\n${firstEnding}\n想法：探索游戏",
            evidenceIds = listOf("message-one"))
        val later = CharacterStateHistoryRow("voice-two", now.plusSeconds(8 * 60),
            "在数字世界活动", "${opening}\n${secondEnding}\n想法：想去读书",
            evidenceIds = listOf("world-two"))
        val rows = CharacterStateHistory.suppressRepeatedNarration(listOf(later, first))
        assertEquals(2, rows.size)
        val earlierVoice = CharacterStateHistory.display(rows.single { it.key == "voice-one" }).voice
        val newVoice = CharacterStateHistory.display(rows.single { it.key == "voice-two" }).voice
        assertEquals("${opening}\n${firstEnding}", earlierVoice)
        assertEquals("${opening}\n${secondEnding}", newVoice)
        assertNotEquals(earlierVoice, newVoice)
    }

    @Test fun multilineCausalTransitionsKeepOriginalAuthoredSpeechNotOtherFactLabels() {
        val opening = "同一场游戏今天有点意思，我想起她之前问过那个蓝宝石项链的事情。"
        val initial = "${opening}\n不过我现在还不知道玩法，所以应该先问问她。"
        val revised = "${opening}\n刚才看到书桌上的书，决定先继续阅读，不再追问游戏。"
        listOf("source-transition-a" to now, "source-transition-b" to now.plusSeconds(8 * 60))
            .forEach { (id, at) ->
                SharedExperienceTimeline.record(id, role, "本人真实观察", "角色",
                    "另一项实际发生的独立事件", at, triggerExtraction = false,
                    source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
            }
        val mind = JSONObject().put("causalTransitions", JSONArray()
            .put(JSONObject().put("evidenceId", "source-transition-a")
                .put("at", now.toString()).put("innerThought", initial)
                .put("appraisal", JSONObject().put("privateIdeas", JSONArray().put("想去问问玩法"))))
            .put(JSONObject().put("evidenceId", "source-transition-b")
                .put("at", now.plusSeconds(8 * 60).toString()).put("innerThought", revised)
                .put("appraisal", JSONObject().put("privateIdeas", JSONArray().put("想继续阅读")))))
        val rows = CharacterStateHistory.entries(role, emptyList(), now.plusSeconds(9 * 60),
            mind, emptyList())
        assertEquals(2, rows.size)
        assertEquals(setOf(initial, revised),
            rows.map { CharacterStateHistory.display(it).voice }.toSet())
        assertEquals(2, rows.sumOf { CharacterStateHistory.display(it).otherThoughts.size })
    }

    @Test fun multilineExactReusedVoiceIsOnlyShownOnceWithoutDroppingItsActions() {
        val voice = "今天的古堡玩法比我想的有趣多了，原来这个游戏还可以和她一起玩。\n我想先去水边走走，等她回来再分享新的发现。"
        val laterAt = now.plusSeconds(8 * 60)
        val first = CharacterStateHistoryRow("first-heart", now, "发送消息",
            voice, evidenceIds = listOf("chat-id"))
        val second = CharacterStateHistoryRow("second-heart", laterAt, "在数字世界活动",
            voice, decisions = listOf(CharacterRecordProjection.DecisionMoment(
                "world-move", laterAt, "在数字世界活动", "想走过去", "已抵达", "world-id")),
            evidenceIds = listOf("world-id"))
        val rows = CharacterStateHistory.suppressRepeatedNarration(listOf(second, first))
        assertEquals(1, rows.count { CharacterStateHistory.display(it).voice.isNotBlank() })
        assertEquals(1, rows.flatMap { it.decisions }.count { it.id == "world-move" })
        assertEquals(2, rows.flatMap { it.evidenceIds }.distinct().size)
    }

    @Test fun newVoiceAboutSameTopicAndLongAgoRepetitionRemainVisible() {
        val firstVoice = "刚刚去古堡摸金，我想起她之前说过的那个游戏，等一会儿再跟她聊聊，看看有什么新的进展。"
        val newVoice = "刚才又去了水边，突然想起另一件完全不同的事。虽然还在玩那个游戏，我现在却开始琢磨晚上的音乐。"
        fun item(key: String, seconds: Long, text: String) =
            CharacterStateHistoryRow(key, now.plusSeconds(seconds), "这一刻", text)
        val rows = CharacterStateHistory.suppressRepeatedNarration(listOf(
            item("new", 180, newVoice), item("original", 0, firstVoice),
            item("later-day", 3600, firstVoice),
        ))
        assertEquals(3, rows.count { CharacterStateHistory.display(it).voice.isNotBlank() })
    }

    @Test fun standaloneStructuredIdeaDoesNotBecomeAFakeHeartVoice() {
        val content = "想再看看古堡游戏里的那条蓝宝石项链是怎么得到的。"
        val idea = CharacterStateHistoryRow("private-idea", now, "当时的念头",
            content, deletionKind = "thought", deletionKey = content,
            evidenceIds = listOf("idea-evidence"))
        val projection = CharacterStateHistory.display(idea)
        assertEquals("", projection.voice)
        assertEquals(listOf("想法" to content), projection.otherThoughts)
        // A real, independently authored inner voice about this subject
        // must not be consumed by the idea's text-matching deduplicator.
        val actualVoice = CharacterStateHistoryRow("causal-voice", now.plusSeconds(20),
            "当时的感想与取舍", content + " 后来想到她最近很忙，决定先安静等她回来。",
            evidenceIds = listOf("distinct-voice"))
        val rows = CharacterStateHistory.suppressRepeatedNarration(listOf(actualVoice, idea))
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { CharacterStateHistory.display(it).voice.isNotBlank() })
        assertEquals(1, rows.count { CharacterStateHistory.display(it).otherThoughts.isNotEmpty() })
    }

    @Test fun shortHumanReactionsAreNotSilencedByTextOnlyDeduplication() {
        val first = CharacterStateHistoryRow("first", now, "这一刻", "好开心")
        val next = CharacterStateHistoryRow("next", now.plusSeconds(80), "这一刻", "好开心")
        val rows = CharacterStateHistory.suppressRepeatedNarration(listOf(first, next))
        assertEquals(2, rows.count { CharacterStateHistory.display(it).voice == "好开心" })
    }

    @Test fun longInnerVoiceUsesNaturalParagraphsWithoutLosingItsWords() {
        val prose = (1..7).joinToString("") {
            "夜风吹来时，他忽然想到那个期待已久的测试结果，也想起刚刚在聊天里看到的消息。"
        }
        val paragraphs = heartVoiceParagraphs(prose)
        assertTrue(paragraphs.size > 1)
        assertEquals(prose, paragraphs.joinToString(""))
    }

    @Test fun onePsychologicalEventKeepsConcurrentIdeasAndExecutesNoImaginedAction() {
        val source = "mind-choice-2026"
        SharedExperienceTimeline.record(source, role, "私聊", "用户", "今天有一点不开心",
            now, triggerExtraction = false, source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val appraisal = JSONObject().put("privateIdeas", JSONArray()
            .put("想逗她笑").put("想先哄哄她"))
        val voice = "先想说句玩笑话。可她今天已经不开心了，还是先认真听她说吧。"
        CharacterInnerLifeStore.recordCausalTransition(role, source,
            appraisal = appraisal, innerLife = null, innerThoughtBasis = null,
            selectedAction = "silent", innerThought = voice,
            reason = "想给她留一点空间", now = now.plusSeconds(4))
        val transition = CharacterInnerLifeStore.snapshot(role)
            .getJSONArray("causalTransitions").getJSONObject(0)
        assertEquals(2, transition.getJSONObject("appraisal")
            .getJSONArray("privateIdeas").length())
        assertEquals("silent", transition.getString("selectedAction"))
        assertEquals(0, CharacterRecordProjection.decisions(role).size)

        val present = CompanionPresenceState(role, innerThought = voice,
            momentReflection = CharacterMomentSnapshot.reflection(null,
                appraisal = appraisal, innerThought = voice),
            updatedAt = now.plusSeconds(7), provenanceId = source)
        val rows = CharacterStateHistory.entries(role, listOf(present), now.plusSeconds(30))
        assertEquals(1, rows.size)
        val displayed = CharacterStateHistory.display(rows.single())
        assertEquals(voice, displayed.voice)
        assertTrue(displayed.otherThoughts.any { it.second == "想逗她笑" })
        assertTrue(displayed.otherThoughts.any { it.second == "想先哄哄她" })
        assertTrue(displayed.otherThoughts.all { it.first == "想法" })
        // A subjective thought is neither a tool receipt nor a new real event.
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf(source)).size)
        CharacterStateHistory.delete(role, rows.single())
        assertEquals(0, CharacterInnerLifeStore.snapshot(role)
            .getJSONArray("causalTransitions").length())
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf(source)).size)
    }
}
