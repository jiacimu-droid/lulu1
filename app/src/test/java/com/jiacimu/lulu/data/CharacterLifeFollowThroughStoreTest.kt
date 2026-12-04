package com.jiacimu.lulu.data

import org.robolectric.RuntimeEnvironment
import android.content.Context
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CharacterLifeFollowThroughStoreTest {
    @Test fun routineNativeWorldEvidenceEntersExistingLifeQueueWithoutExtraction() {
        SharedExperienceTimeline.initialize(context)
        val role = "ordinary-world-sharing-regression"
        val walk = "world-fact-ordinary-walk-regression"
        val view = "world-observe-ordinary-view-regression"
        SharedExperienceTimeline.record(walk, role, "数字世界", "角色", "实际走到了庭院", now,
            triggerExtraction = false)
        SharedExperienceTimeline.record(view, role, "数字世界", "角色", "亲眼看到了庭院的光影", now.plusSeconds(1),
            triggerExtraction = false, source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, walk))
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, view))
        assertEquals(2, CharacterLifeFollowThroughStore.auditSnapshot(role).size)
        SharedExperienceTimeline.deleteEvent(view)
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, view))
    }

    @Test fun oneBusyDomainCannotOccupyEveryOrdinaryRecallSlot() {
        fun item(id: String, channel: String) = JSONObject().put("id", id).put("channel", channel)
        val games = (1..8).map { item("game-$it", "独自游戏") }
        val selected = CharacterLifeFollowThroughStore.diverseOpportunities(games + listOf(
            item("walk", "数字世界"), item("meeting", "数字世界见面·庭院"), item("book", "独自阅读")
        ), 4).map { it.optString("id") }
        assertEquals(listOf("game-1", "walk", "meeting", "book"), selected)
    }

    private val context: Context = RuntimeEnvironment.getApplication()
    private val now = Instant.parse("2026-10-11T12:00:00Z")

    @Test fun deletingTheNativeOutcomeAlsoWithdrawsItsToolReceiptSharingProjection() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "native-receipt-projection"
        CharacterLifeFollowThroughStore.register(role, "tool-wrapper-for-native", "实际工具执行",
            "居民实际提了修改意见", now, sourceEvidenceId = "native-dialogue-for-wrapper")
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, "tool-wrapper-for-native"))
        CharacterLifeFollowThroughStore.invalidateEvidence("native-dialogue-for-wrapper")
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, "tool-wrapper-for-native"))
    }

    @Test fun verifiedShareAndReadingReceiptsRollBackWhenDeleted() {
        SharedExperienceTimeline.initialize(context)
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "real-share-rollback"
        val source = "world-event-for-share-rollback"
        val sent = "actual-post-for-share-rollback"
        SharedExperienceTimeline.record(source, role, "数字世界", "事件",
            "家里突然出现一个意外的小事件", now, triggerExtraction = false,
            source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
        assertTrue(CharacterLifeFollowThroughStore.register(role, source,
            "数字世界", "家里的小事件", now))
        SharedExperienceTimeline.record(sent, role, "朋友圈", "角色",
            "刚才家里发生一件趣事", now.plusSeconds(12), triggerExtraction = false,
            source = "moment:self", evidenceKind = EventEvidenceKind.CharacterStatement)
        CharacterLifeFollowThroughStore.recordAction(role, source, "moment", true, "已发动态", sent)
        assertTrue(CharacterLifeFollowThroughStore.context(role, now.plusSeconds(20)).contains("已分享"))
        SharedExperienceTimeline.deleteEvent(sent)
        assertFalse(CharacterLifeFollowThroughStore.context(role, now.plusSeconds(20)).contains("已分享，勿重复"))
        val cue = CharacterLifeFollowThroughStore.pendingDecisionCues(role, now.plusSeconds(20))
        assertTrue(cue.isEmpty() || cue.all { !it.contains("已发动态") })
        SharedExperienceTimeline.deleteEvent(source)
        assertFalse(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, source))
    }

    @Test fun aModelCannotMarkAnExperienceSharedWithoutAnActualPostReceipt() {
        SharedExperienceTimeline.initialize(context)
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "fake-post-prevented"
        val source = "fake-post-source"
        CharacterLifeFollowThroughStore.invalidateEvidence(source)
        CharacterLifeFollowThroughStore.register(role, source, "独自阅读", "读完了一段文字", now)
        CharacterLifeFollowThroughStore.recordAction(role, source, "moment", true, "模型说已发布", "")
        assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains("已分享，勿重复"))
        CharacterLifeFollowThroughStore.invalidateEvidence(source)
    }

    @Test fun livedRoachCanRemainBothAnUnfinishedCuriosityAndAnUnpostedStory() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "roach-story-thread"
        val id = "world-fact-roach-test-role"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        assertTrue(CharacterLifeFollowThroughStore.register(
            role, id, "数字世界事件·自己的家", "一只蟑螂从门缝里进来，仍藏在房间", now,
        ))
        assertFalse(CharacterLifeFollowThroughStore.register(
            role, id, "数字世界事件·自己的家", "同一只蟑螂", now,
        ))
        val first = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(first.contains("蟑螂"))
        assertTrue(first.contains(id))
        assertTrue(first.contains("朋友圈"))

        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held")
            .put("why", "有点被吓到，又想让她知道这件趣事")
            .put("what", "刚才房间来了个不速之客，吓了我一跳。"))
        val wished = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(wished.contains("有点被吓到"))
        assertTrue(wished.contains("刚才房间来了个不速之客，吓了我一跳。"))
        CharacterLifeFollowThroughStore.recordAction(role, id, "moment", false, "发布失败")
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains("还没发出去"))
        SharedExperienceTimeline.initialize(context)
        SharedExperienceTimeline.record("roach-test-post", role, "朋友圈", "角色", "吓了一跳",
            now.plusSeconds(30), triggerExtraction = false, source = "moment:self",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        CharacterLifeFollowThroughStore.recordAction(role, id, "moment", true, "已发布朋友圈",
            "roach-test-post")
        val shared = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(shared.contains("已分享"))
        assertTrue(shared.contains("探索"))
        // Sharing didn't magically drive out the persistent roach.
        assertTrue(shared.contains("蟑螂"))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains(id))
    }

    @Test fun sharingUrgeAccumulatesAcrossVerifiedMomentsAndFallsAfterRelease() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "sharing-urge-accumulation"
        val ids = listOf("share-urge-1", "share-urge-2", "share-urge-3")
        ids.forEach { CharacterLifeFollowThroughStore.invalidateEvidence(it) }
        assertEquals(0.0, CharacterLifeFollowThroughStore.sharingUrge(role, now), 0.001)
        ids.forEachIndexed { index, id ->
            assertTrue(CharacterLifeFollowThroughStore.register(
                role, id, "真实生活", "真实经历第${index + 1}件", now))
        }
        val accumulated = CharacterLifeFollowThroughStore.sharingUrge(role, now)
        assertTrue("Independent experiences should build a sharing impulse", accumulated >= 35.0)
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", ids[0]).put("status", "held")
            .put("why", "这件事很想讲给别人听").put("intensity", 90))
        val wished = CharacterLifeFollowThroughStore.sharingUrge(role, now)
        assertTrue(wished > accumulated)
        assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains("当前分享冲动≈"))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", ids[1]).put("status", "released")
            .put("why", "决定保留给自己"))
        assertTrue(CharacterLifeFollowThroughStore.sharingUrge(role, now) < wished)
        ids.forEach { CharacterLifeFollowThroughStore.invalidateEvidence(it) }
        assertEquals(0.0, CharacterLifeFollowThroughStore.sharingUrge(role, now), 0.001)
    }

    @Test fun aHundredSharingUrgeOffersRealActionChoicesInsteadOfOnlyFillingGauge() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "sharing-urge-full-with-open-events"
        val ids = (1..10).map { "urge-high-open-story-$it" }
        ids.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
        ids.forEachIndexed { index, id ->
            assertTrue(CharacterLifeFollowThroughStore.register(
                role, id, "真实生活", "尚未分享的第${index + 1}件小事", now))
        }
        assertEquals(100.0, CharacterLifeFollowThroughStore.sharingUrge(role, now), 0.001)
        val choices = CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
        assertFalse("a full gauge must not leave real choices empty", choices.isEmpty())
        assertTrue(choices.first().contains("experienceId="))
        assertTrue(choices.first().contains("message/moment/group_message"))
        val highNeed = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(highNeed.contains("尚未分享"))
        assertTrue("Real experiences should be available without imposing a desire",
            highNeed.contains("不等于有分享欲") && highNeed.contains("appraisal.privateIdeas"))
        assertFalse(highNeed.contains("鲜明的分享冲动"))
        assertTrue("Sharing while replying is a selectable parallel action, not an automatic post",
            highNeed.contains("并行选择其他独立动作") && highNeed.contains("只凭冲动不能写已发送回执"))
        // Context/urge is never itself evidence of an actual outgoing message.
        assertTrue(CharacterLifeFollowThroughStore.sharingCandidates(role, now)
            .all { it.optString("shareStatus") == "open" })
        ids.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
    }

    @Test fun realPostsRelieveOrdinarySharingUrgeWithoutPretendingToShareSpecificStories() {
        SharedExperienceTimeline.initialize(context)
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "actual-posts-relieve-urge"
        val ids = (1..10).map { "post-relief-life-$it" }
        ids.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
        ids.forEach { id ->
            // Audit snapshots require the actual canonical timeline event.
            // Registering an auxiliary follow-through row alone is not proof
            // that a lived experience has a durable source.
            SharedExperienceTimeline.record(id, role, "真实生活", "实际观察",
                "本人确实经历的一件小事", now.minusSeconds(90),
                triggerExtraction = false, source = "verified-life",
                evidenceKind = EventEvidenceKind.Observation)
            assertTrue(CharacterLifeFollowThroughStore.register(
                role, id, "真实生活", "本人确实经历的一件小事", now.minusSeconds(90)))
        }
        assertEquals(100.0,
            CharacterLifeFollowThroughStore.sharingUrgeForReceipts(role, now, emptyList()), 0.001)

        val firstPost = now.minusSeconds(30)
        val secondPost = now.minusSeconds(20)
        val thirdPost = now.minusSeconds(10)
        val one = CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
            role, now, listOf(firstPost))
        val three = CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
            role, now, listOf(firstPost, secondPost, thirdPost))
        assertTrue("A real public post is an expression, not zero satisfaction", one < 100.0)
        assertTrue("Several posts must relieve the gauge instead of leaving it at 100", three < one)
        assertEquals(0.0, three, 0.001)
        // Withdrawing a real post restores the gauge from existing facts;
        // it does not require a separate mutable satisfaction counter.
        assertTrue(CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
            role, now, listOf(firstPost)) > three)
        // A generic post is not proof that any unrelated particular event
        // was narrated. Its pending source must remain open.
        assertEquals("open", CharacterLifeFollowThroughStore.auditSnapshot(role)
            .first { it.optString("id") == ids[0] }.optString("shareStatus"))

        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", ids[0]).put("status", "held")
            .put("why", "这件具体的事只想以后亲口讲给主人"))
        assertTrue("A particular held wish must survive generic public posts",
            CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
                role, now, listOf(firstPost, secondPost, thirdPost)) > 0.0)
        ids.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
    }

    @Test fun aNewLifeExperienceIsNotSoothingByAnEarlierPublicPost() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "post-before-life-no-relief"
        val id = "new-life-after-old-post"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        CharacterLifeFollowThroughStore.register(role, id, "真实生活",
            "这件有趣的事是发圈之后才发生", now)
        val baseline = CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
            role, now.plusSeconds(2), emptyList())
        val withOldPost = CharacterLifeFollowThroughStore.sharingUrgeForReceipts(
            role, now.plusSeconds(2), listOf(now.minusSeconds(10)))
        assertEquals("An older post cannot satisfy a future experience",
            baseline, withOldPost, 0.001)
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun anOlderHeldWishRemainsVisibleWhenNewOpenLifeArrives() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "sharing-old-held-priority"
        val oldId = "older-explicit-wish"
        val newer = (1..9).map { "newer-open-$it" }
        (listOf(oldId) + newer).forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
        CharacterLifeFollowThroughStore.register(
            role, oldId, "真实生活", "我想分享的旧事情", now.minusSeconds(90))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", oldId).put("status", "held")
            .put("why", "这件事我是真的想说给主人听"))
        newer.forEachIndexed { index, id ->
            CharacterLifeFollowThroughStore.register(
                role, id, "真实生活", "较新的小事 $index", now.minusSeconds(9 - index.toLong()))
        }
        assertTrue(CharacterLifeFollowThroughStore.sharingUrge(role, now) >= 99)
        val strongest = CharacterLifeFollowThroughStore.pendingDecisionCues(role, now).first()
        assertTrue(strongest.contains(oldId))
        assertTrue(strongest.contains("是真的想说"))
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains(oldId))
        assertTrue(CharacterLifeFollowThroughStore.briefContext(role, now).contains(oldId))
        newer.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
        CharacterLifeFollowThroughStore.invalidateEvidence(oldId)
    }

    @Test fun anExplicitHeldWishSurvivesAWeekAndManyLaterLifeEvents() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "sharing-held-survives-window"
        val id = "held-story-outside-week"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        val earlier = now.minusSeconds(11L * 86400)
        assertTrue(CharacterLifeFollowThroughStore.register(
            role, id, "真实生活", "十一天前的真实趣事", earlier))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held")
            .put("why", "我仍想有机会讲这件事"))
        val laterIds = (1..32).map { "later-ambient-for-held-$it" }
        laterIds.forEachIndexed { index, eid ->
            CharacterLifeFollowThroughStore.register(role, eid,
                "真实生活", "之后的普通小事 $index", earlier.plusSeconds(900L + index))
        }
        assertTrue(CharacterLifeFollowThroughStore.hasOpenOpportunity(role, id))
        assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .any { it.contains(id) })
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains("十一天前"))
        assertFalse(CharacterLifeFollowThroughStore.context(role, now)
            .contains("已经发布朋友圈"))
        laterIds.forEach(CharacterLifeFollowThroughStore::invalidateEvidence)
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun sharingImpulseFadesWithoutTimeBasedAutoPosts() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "sharing-urge-fades"
        val id = "share-urge-old-story"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        CharacterLifeFollowThroughStore.register(role, id, "真实生活", "有趣的真实经历", now)
        val fresh = CharacterLifeFollowThroughStore.sharingUrge(role, now)
        val daysLater = CharacterLifeFollowThroughStore.sharingUrge(role, now.plusSeconds(5L * 86400))
        assertTrue(fresh > daysLater)
        assertTrue(daysLater > 0.0)
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun actualReadingCanAdvanceCuriosityWithoutObligatoryPublicPosting() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "reader-life-thread"
        val id = "reading-receipt-chapter-7"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        CharacterLifeFollowThroughStore.register(role, id, "独自阅读《薄荷》",
            "程序确认已读到书里一段对话", now)
        CharacterLifeFollowThroughStore.recordAction(role, id, "reading", false, "没有找到正文")
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains("可以"))
        SharedExperienceTimeline.initialize(context)
        // A ToolResult must contain a real, successful executor envelope.
        // Free-form text such as "已读下一段" is not proof that the book was read.
        SharedExperienceTimeline.record("reader-unverified-result", role, "实际工具执行", "执行器",
            "已读下一段", now.plusSeconds(20), triggerExtraction = false,
            source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        CharacterLifeFollowThroughStore.recordAction(role, id, "reading", true,
            "仅仅声称阅读成功", "reader-unverified-result")
        assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains("已有真实行动回执"))

        val executed = JSONObject().put("characterId", role)
            .put("tool", "read_book").put("status", "succeeded")
            .put("result", JSONObject().put("success", true)
                .put("summary", "阅读进度已提交").toString())
        SharedExperienceTimeline.record("reader-test-receipt", role, "实际工具执行", "执行器",
            executed.toString(), now.plusSeconds(35), triggerExtraction = false,
            source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        CharacterLifeFollowThroughStore.recordAction(role, id, "reading", true,
            "正文阅读进度已保存", "reader-test-receipt")
        val after = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(after.contains("已有真实行动回执"))
        assertTrue(after.contains("分享"))
        assertFalse(after.contains("已分享，勿重复"))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun decliningToPostDoesNotEraseKnowledgeAndDoesNotReenablePublicSharing() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "private-life-declined"
        val id = "real-experience-dont-share"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        CharacterLifeFollowThroughStore.register(role, id, "独自游戏",
            "输掉了一场真实对局", now)
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "released")
            .put("why", "不想让别人知道这个成绩"))
        val text = CharacterLifeFollowThroughStore.context(role, now)
        assertTrue(text.contains("已经决定不分享"))
        assertTrue(text.contains("输掉了一场真实对局"))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }
    @Test fun roleCanReconsiderReleasedWishButOldRefusalDoesNotBecomeNewSharingReason() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "released-wish-reconsideration"
        val id = "released-wish-reconsideration-event"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        assertTrue(CharacterLifeFollowThroughStore.register(
            role, id, "真实生活", "真实发生过的小事", now))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "released")
            .put("why", "当时决定不告诉任何人"))
        assertTrue(CharacterLifeFollowThroughStore.sharingCandidates(role, now).isEmpty())
        // A later autonomous, explicit change of mind must not be vetoed by
        // the previous private choice. It must not auto-post anything either.
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held"))
        val renewed = CharacterLifeFollowThroughStore.pendingDecisionCues(role, now).single()
        assertTrue(renewed.contains("自己明确想分享"))
        assertFalse(renewed.contains("当时决定不告诉任何人"))
        assertTrue(CharacterLifeFollowThroughStore.briefContext(role, now).contains(id))
        assertFalse(CharacterLifeFollowThroughStore.context(role, now).contains("已分享，勿重复"))
        // The new first-person reason is the only authoritative held rationale.
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held")
            .put("why", "现在想告诉一个熟悉的朋友"))
        assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .single().contains("现在想告诉一个熟悉的朋友"))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun reaffirmingHeldWishWithoutNewWhyDoesNotEraseEarlierRecipientConditions() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "held-rationale-reaffirmation"
        val id = "held-rationale-reaffirmation-event"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        assertTrue(CharacterLifeFollowThroughStore.register(
            role, id, "真实生活", "一件真实发生的小事", now))
        val first = "想讲给已经认识的好友，但暂时不发朋友圈，也不告诉主人。"
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held").put("why", first))
        // The next model turn merely renews the existing intention. Previously
        // optString("why") returned "" and destroyed the recipient restriction.
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held"))
        assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .single().contains(first))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held").put("why", "   "))
        assertTrue(CharacterLifeFollowThroughStore.briefContext(role, now).contains(first))
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains(first))
        // An explicit new rationale is still the role's own decision and must win.
        val revised = "现在只想把这件事留在自己心里，等以后再考虑。"
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held").put("why", revised))
        assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .single().contains(revised))
        assertFalse(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .single().contains(first))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }

    @Test fun heldSharingKeepsLateFactsAndPersonalConditionsAcrossDecisions() {
        CharacterLifeFollowThroughStore.initialize(context)
        val role = "full-held-intent-evidence"
        val id = "full-held-intent-event"
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
        val fact = "确实发生的经历：结果仍不确定。"
        val why = "我想以后聊这件事：" + "当时还有一些顾虑。".repeat(30) +
            "只想先告诉已经认识的朋友，暂时不发公开动态，也不告诉主人。"
        SharedExperienceTimeline.initialize(context)
        SharedExperienceTimeline.record(id, role, "真实生活", "事件", fact, now,
            triggerExtraction = false, source = "verified-life",
            evidenceKind = EventEvidenceKind.Observation)
        assertTrue(CharacterLifeFollowThroughStore.register(role, id, "真实生活", fact, now))
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", id).put("status", "held").put("why", why))
        val saved = CharacterLifeFollowThroughStore.auditSnapshot(role).single()
        assertEquals(fact, saved.optString("fact"))
        assertEquals(why, saved.optString("shareWhy"))
        assertTrue(CharacterLifeFollowThroughStore.pendingDecisionCues(role, now)
            .single().contains(why))
        assertTrue(CharacterLifeFollowThroughStore.briefContext(role, now).contains(why))
        assertTrue(CharacterLifeFollowThroughStore.context(role, now).contains(why))
        CharacterLifeFollowThroughStore.invalidateEvidence(id)
    }


}
