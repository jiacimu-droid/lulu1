package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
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
class CharacterGrowthTrajectoryLedgerTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }

    @Test fun sameTurnChatSelfCorrectionAppearsAsGrowthWithoutPostReplyModelCall() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        val role = "growth-trail-in-turn-role"
        val source = "in-turn-user-source"
        val now = Instant.now()
        SharedExperienceTimeline.record(source, role, "私聊", "用户",
            "你这样让我没有安全感。", now, triggerExtraction = false,
            sessionId = "the-conversation", source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val change = org.json.JSONObject().put("selfCorrection", org.json.JSONObject()
            .put("realization", "我把帮她判断变成了替她决定")
            .put("nextTime", "有分歧时也要先理解她自己的决定"))
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = role, evidenceId = source,
            appraisal = org.json.JSONObject().put("meaning", "她感到被我轻视"),
            innerLife = change, innerThoughtBasis = null,
            selectedAction = "reply", innerThought = "",
            reason = "想认真处理这次分歧", now = now.plusSeconds(1))
        val entries = CharacterGrowthTrajectory.entries(role, now.plusSeconds(3))
        assertTrue(entries.any { it.evidenceId == source &&
            it.label == "当次决定调整做法" && it.detail.contains("替她决定") })
        // There was a meaningful self-correction, not an automatically
        // executed apology, diary, or long-term personality mutation.
        assertFalse(entries.any { it.category == "成长" || it.label == "确实写下日记" })
        SharedExperienceTimeline.deleteEvent(source)
        assertFalse(CharacterGrowthTrajectory.entries(role, now.plusSeconds(5))
            .any { it.evidenceId == source })
    }

    @Test fun olderRelevantSelfCorrectionSurvivesNewerUnrelatedOneAndEvidenceDeletion() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        val role = "growth-recall-role"
        val now = Instant.now()
        fun add(id: String, insight: String, next: String, at: Instant) {
            SharedExperienceTimeline.record(id, role, "私聊", "用户", insight, at,
                triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
            CharacterInnerLifeStore.observe(role, id, insight, org.json.JSONObject().put("selfCorrection",
                org.json.JSONObject().put("realization", insight).put("nextTime", next)), now = at)
        }
        add("growth-recall-1", "哄睡不是说晚安", "哄睡时先听她的实际反馈", now.minusSeconds(4))
        add("growth-recall-2", "阅读需要耐心", "下次慢慢读", now.minusSeconds(3))
        add("growth-recall-3", "游戏需要练习", "下次先练习", now.minusSeconds(2))
        val contextText = CharacterInnerLifeStore.correctionContext(role,
            CharacterInnerLifeStore.snapshot(role), "哄睡", now, limit = 2)
        assertTrue(contextText.contains("哄睡时先听她的实际反馈"))
        assertTrue(contextText.contains("游戏需要练习"))
        assertFalse(contextText.contains("阅读需要耐心"))
        assertTrue(CharacterInnerLifeStore.compactContext(role, now, "哄睡").contains("哄睡时先听"))
        SharedExperienceTimeline.deleteEvent("growth-recall-1")
        assertFalse(CharacterInnerLifeStore.correctionContext(role,
            CharacterInnerLifeStore.snapshot(role), "哄睡", now).contains("哄睡时先听"))
        assertEquals("", CharacterInnerLifeStore.correctionContext("another-role",
            CharacterInnerLifeStore.snapshot(role), "哄睡", now))
    }

    @Test fun oneReplyCanCreateAConcernAndLaterActionReceiptsAdvanceThatSameThread() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val role = "in-turn-concern-and-action-role"
        val evidenceId = "evidence-trust-discussion"
        val now = Instant.now()
        SharedExperienceTimeline.record(evidenceId, role, "私聊", "用户",
            "我不喜欢你轻视我自己的决定。", now, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val appraisal = org.json.JSONObject()
            .put("meaning", "她需要我尊重她自己作决定的能力")
            .put("tension", "我想保护她，也不想替她做主")
            .put("pendingConcern", org.json.JSONObject()
                .put("status", "open")
                .put("focus", "怎么让她在分歧时也感到被尊重")
                .put("whyItMatters", "她明确表示我有时弱化她")
                .put("possibleNextStep", "有分歧时先听她的选择，不急于替她判断"))
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = role, evidenceId = evidenceId, appraisal = appraisal,
            innerLife = org.json.JSONObject().put("thoughts", org.json.JSONArray().put(
                org.json.JSONObject().put("thought", "要不要调整说话时替她做决定的习惯"))),
            innerThoughtBasis = null, selectedAction = "reply", innerThought = "",
            reason = "想回应但要保留自己的判断", now = now.plusSeconds(1))
        val active = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns")
        assertEquals(1, active.length())
        val thread = active.getJSONObject(0).getString("id")
        val before = CharacterGrowthTrajectory.entries(role, now.plusSeconds(2))
        assertTrue(before.any { it.category == "心事" && it.detail.contains("尊重") })
        assertTrue(before.any { it.category == "反思" && it.detail.contains("权衡") })
        assertFalse(before.any { it.category == "成长" })
        // This is a real executor receipt, not a second psychological API call.
        CharacterInnerLifeStore.recordConcernOutcome(
            role, thread, "delivered-action-receipt", "message",
            success = true, outcome = "确实发出了经过斟酌的回复",
            now = now.plusSeconds(5))
        val after = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns")
        assertEquals(thread, after.getJSONObject(0).getString("id"))
        assertTrue(after.getJSONObject(0).getJSONObject("lastOutcome").getBoolean("success"))
        // One successful message alone is not proof the relationship has healed.
        assertEquals(1, after.length())
    }

    @Test fun retryCanPersistAnUnresolvedConcernEvenWithoutNewEmotionOrSpokenInnerVoice() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        val role = "retry-unresolved-relationship-concern"
        val evidence = "actual-successful-retry-event"
        val now = Instant.now()
        SharedExperienceTimeline.record(evidence, role, "私聊交互", "界面操作",
            "已成功替换刚才的消息，双方分歧仍未有用户确认已经解决。", now,
            triggerExtraction = false, source = "interaction-signal",
            evidenceKind = EventEvidenceKind.Observation)
        val appraisal = org.json.JSONObject().put("pendingConcern", org.json.JSONObject()
            .put("status", "open")
            .put("focus", "自己的态度伤害了她，该如何认真修复")
            .put("whyItMatters", "她明确反馈自己很生气，而一次道歉未必足够")
            .put("hesitation", "不确定她现在是否想继续聊")
            .put("possibleNextStep", "之后根据真实回应选择认真解释或暂时留出空间"))
        // There is no fabricated emotional intensity or mandatory private monologue.
        com.jiacimu.lulu.system.LuluDeviceToolBridge.commitReconsideredChatReply(
            role, evidence, com.jiacimu.lulu.system.LuluDeviceToolBridge.ReconsideredChatReply(
                text = "我刚才不该那样说，抱歉。",
                appraisal = appraisal,
            ),
        )
        val concerns = CharacterInnerLifeStore.snapshot(role).optJSONArray("openConcerns")
        assertEquals(1, concerns?.length())
        assertTrue(concerns!!.getJSONObject(0).getString("focus").contains("认真修复"))
        assertTrue(CharacterInnerLifeStore.needsPostOnlineReflection(role, now.plusSeconds(300)))
        // A delivered apology did not automatically mark the concern as settled.
        assertTrue(CharacterOpenConcernRuntime.context(concerns, now.plusSeconds(300))
            .contains("仍在持续关注的心事"))
    }

    @Test fun twoConcernsFromTheSameRealUserMessageRemainVisibleAndRetractable() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val role = "two-real-anchored-concerns"
        val evidence = "real-argument-message"
        val now = Instant.now()
        SharedExperienceTimeline.record(evidence, role, "私聊", "用户",
            "你刚刚的话让我很生气，觉得没有被尊重。", now,
            triggerExtraction = false, source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val appraisal = org.json.JSONObject().put("meaning", "我需要认真看待这次冲突")
            .put("pendingConcerns", org.json.JSONArray()
                .put(org.json.JSONObject().put("status", "open")
                    .put("topicKey", "relationship_repair")
                    .put("focus", "怎样修复这次造成的伤害")
                    .put("whyItMatters", "用户明确说被伤害了"))
                .put(org.json.JSONObject().put("status", "open")
                    .put("topicKey", "change_speech_habits")
                    .put("focus", "以后如何改掉不尊重的说话方式")
                    .put("whyItMatters", "不想重犯同一问题")))
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = role, evidenceId = evidence, appraisal = appraisal,
            innerLife = null, innerThoughtBasis = null, selectedAction = "reply",
            innerThought = "", reason = "我想认真面对这次反馈", now = now.plusSeconds(1))
        val concerns = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns")
        assertEquals(2, concerns.length())
        assertEquals(2, (0 until concerns.length())
            .map { concerns.getJSONObject(it).getString("id") }.toSet().size)
        val visible = CharacterGrowthTrajectory.entries(role, now.plusSeconds(3))
            .filter { it.category == "心事" && it.evidenceId == evidence }
        assertEquals(2, visible.size)
        SharedExperienceTimeline.deleteEvent(evidence)
        assertTrue(CharacterGrowthTrajectory.entries(role, now.plusSeconds(5))
            .none { it.category == "心事" && it.evidenceId == evidence })
    }

    @Test fun emotionOnlyAfterSignificantFeedbackIsVisibleWithoutPretendingToBeAHabit() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val role = "real-emotion-in-reply-role"
        val evidenceId = "message-safety-complaint"
        val now = Instant.now()
        SharedExperienceTimeline.record(evidenceId, role, "私聊", "用户",
            "你让我没有安全感，我不想这样继续。", now, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = role, evidenceId = evidenceId, appraisal = null,
            innerLife = org.json.JSONObject().put("emotion", org.json.JSONObject()
                .put("feeling", "有些难过，也意识到她是真的不安")
                .put("cause", "她亲口说自己没有安全感")),
            innerThoughtBasis = null, selectedAction = "reply", innerThought = "",
            reason = "还没想好怎么继续谈", now = now.plusSeconds(1))
        val trace = CharacterGrowthTrajectory.entries(role, now.plusSeconds(3))
        assertTrue(trace.any { it.evidenceId == evidenceId && it.category == "反思" &&
            it.detail.contains("难过") })
        assertFalse(trace.any { it.category == "成长" })
    }

    @Test fun routineConversationalAppraisalIsNotFalselyAdvertisedAsGrowth() {
        val ordinary = org.json.JSONObject().put("selectedAction", "reply")
            .put("appraisal", org.json.JSONObject().put("meaning", "今天只是问候"))
        assertFalse(CharacterGrowthTrajectory.isSignificantInnerChange(ordinary))
        val changed = org.json.JSONObject().put("selectedAction", "reply")
            .put("stateDelta", org.json.JSONObject().put("motiveChanges", 1))
        assertTrue(CharacterGrowthTrajectory.isSignificantInnerChange(changed))
    }

    @Test fun explicitLongTermPreferenceDoesNotExpireAfterSixMonthsAndIsRevisable() {
        val ctx = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(ctx)
        SharedExperienceTimeline.initialize(ctx)
        val role = "old-but-live-relationship-preference"
        val past = Instant.parse("2025-11-01T12:00:00Z")
        SharedExperienceTimeline.record("old-style-feedback", role, "私聊", "用户",
            "你说话太官方了，请自然一点。", past, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(CharacterGrowthTrajectory.context(role, past.plusSeconds(220L * 86400))
            .contains("说话太官方"))
        SharedExperienceTimeline.record("new-style-feedback", role, "私聊", "用户",
            "我喜欢这样聊天，以后也可以这样说话。", past.plusSeconds(221L * 86400),
            triggerExtraction = false, source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val current = CharacterGrowthTrajectory.context(role, past.plusSeconds(222L * 86400))
        assertTrue(current.contains("我喜欢这样聊天"))
        assertFalse(current.contains("说话太官方"))
        SharedExperienceTimeline.deleteEvent("new-style-feedback")
        assertTrue(CharacterGrowthTrajectory.context(role, past.plusSeconds(222L * 86400))
            .contains("说话太官方"))
        SharedExperienceTimeline.deleteEvent("old-style-feedback")
    }

    @Test fun importantFeedbackIsVisibleBeforeAnyApologyAndRetractionHonorsDeletion() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        val role = "growth-trail-private-role"
        val evidence = "growth-trail-original-feedback"
        val now = Instant.now()
        SharedExperienceTimeline.record(evidence, role, "私聊", "用户",
            "你总是把我弱化，这让我很没有安全感。", now,
            triggerExtraction = false, sessionId = "our-chat", source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val trace = CharacterGrowthTrajectory.entries(role, now.plusSeconds(2))
        assertTrue(trace.any { it.evidenceId == evidence && it.category == "反馈" })
        assertFalse(trace.any { it.category == "成长" })
        assertFalse(trace.any { it.category == "反思" })
        assertTrue(CharacterGrowthTrajectory.context(role, now.plusSeconds(2)).contains("弱化"))

        SharedExperienceTimeline.deleteEvent(evidence)
        assertFalse(CharacterGrowthTrajectory.entries(role, now.plusSeconds(5))
            .any { it.evidenceId == evidence })
        assertFalse(CharacterGrowthTrajectory.context(role, now.plusSeconds(5)).contains("弱化"))
    }
    @Test fun identicalQuotationFromDifferentEventsIsNotMergedAndActorTextCannotReconcile() {
        val ctx = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(ctx)
        SharedExperienceTimeline.initialize(ctx)
        val role = "independent-feedback-evidence-role"
        val other = "different-feedback-evidence-role"
        val start = Instant.now().minusSeconds(9L * 86400)
        val later = start.plusSeconds(4L * 86400)
        val quote = "我们和好了。合成角色自己这样想，不能证明用户同意。" + "窗边的纸鹤还在。".repeat(9)
        fun record(id: String, owner: String, text: String, at: Instant, kind: EventEvidenceKind, room: String) {
            SharedExperienceTimeline.record(id, owner, "电话", "合成", text, at,
                triggerExtraction = false, sessionId = room, source = "test", evidenceKind = kind)
        }
        record("split-old-feedback", role, "你总是把我弱化。", start, EventEvidenceKind.UserStatement, "room-a")
        record("split-old-follow", role, quote, start.plusSeconds(1), EventEvidenceKind.CharacterStatement, "room-a")
        record("split-new-feedback", role, "你说话太官方。", later, EventEvidenceKind.UserStatement, "room-b")
        record("split-new-follow", role, quote, later.plusSeconds(1), EventEvidenceKind.CharacterStatement, "room-b")
        record("other-role-settlement", other, "我们和好了。", later.plusSeconds(2), EventEvidenceKind.UserStatement, "room-c")
        val unresolved = CharacterGrowthTrajectory.context(role, later.plusSeconds(3))
        assertEquals(2, unresolved.lineSequence().count { "待核对后续" in it })
        assertEquals(2, unresolved.lineSequence().count { quote in it })
        assertFalse("关联反馈证据ID" in unresolved)

        record("split-new-user-settlement", role, "我们和好了。", later.plusSeconds(4),
            EventEvidenceKind.UserStatement, "room-b")
        val resolved = CharacterGrowthTrajectory.context(role, later.plusSeconds(5))
        assertEquals(1, resolved.lineSequence().count { "待核对后续" in it })
        assertTrue(resolved.lineSequence().any {
            "已有后续转折" in it && "说话太官方" in it && "真实证据ID=split-new-user-settlement" in it
        })
        SharedExperienceTimeline.deleteEvent("split-new-user-settlement")
        val withdrawn = CharacterGrowthTrajectory.context(role, later.plusSeconds(6))
        assertEquals(unresolved, withdrawn)
    }

}
