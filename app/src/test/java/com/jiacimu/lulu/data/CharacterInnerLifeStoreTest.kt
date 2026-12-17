package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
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
class CharacterInnerLifeStoreTest {

    @Test fun compactMentalContextKeepsRecentAuthoredVoiceForComparison() {
        start()
        val role = "voice-compare-role"
        val now = Instant.parse("2026-11-20T00:00:00Z")
        CharacterInnerLifeStore.recordInnerVoice(role, "voice-source-1",
            "刚才只想先让她休息，不想打扰她。", now)
        repeat(6) { index ->
            CharacterInnerLifeStore.recordCausalTransition(role, "quiet-source-$index",
                JSONObject().put("meaning", "后续普通观察$index"), null, null,
                "silent", "", "", now.plusSeconds(index.toLong() + 1))
        }
        val compact = CharacterInnerLifeStore.compactContext(role, now.plusSeconds(10))
        assertTrue(compact.contains("【最近真实心声｜用于对照心理变化，不代表当下事实】"))
        assertTrue(compact.contains("刚才只想先让她休息，不想打扰她。"))
        assertTrue(compact.contains("不是对方拒绝联系的证据"))
        assertFalse(CharacterInnerLifeStore.compactContext("another-voice-role", now.plusSeconds(10))
            .contains("刚才只想先让她休息"))
    }

    @Test(timeout = 15_000)
    fun evidenceInvalidationDoesNotHoldInnerLifeLockAcrossStoreCallbacks() {
        start()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val worker = Thread({
            try {
                CharacterInnerLifeStore.invalidateEvidence("lock-order-unused-evidence")
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, "inner-life-invalidation").apply { isDaemon = true }
        val reader = Thread({
            try {
                CharacterInnerLifeStore.snapshot("inside-test-a")
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, "inner-life-reader").apply { isDaemon = true }

        // Hold the *other* monitor while invalidation reaches that owner.
        // Its pending callback must not hold the inner-life monitor, or an
        // independently scheduled initialization/reader can form a lock cycle.
        synchronized(CharacterRelationalInitiative) {
            worker.start()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            var waitingForRelation = false
            while (System.nanoTime() < deadline) {
                if (worker.state == Thread.State.BLOCKED &&
                    worker.stackTrace.any {
                        it.className.contains("CharacterRelationalInitiative") &&
                            it.methodName == "invalidateEvidence"
                    }) {
                    waitingForRelation = true
                    break
                }
                if (!worker.isAlive) break
                Thread.sleep(10)
            }
            assertTrue("invalidation did not reach the relational owner", waitingForRelation)
            reader.start()
            reader.join(1_500)
            assertFalse("inner-life monitor held while awaiting another Store", reader.isAlive)
        }
        worker.join(5_000)
        assertFalse("invalidation did not complete after releasing the other Store", worker.isAlive)
        failure.get()?.let { throw AssertionError("concurrent store operation failed", it) }
    }
    @Test fun compactAndFullScenesShareTheSameSourceBoundInterpretation() {
        start()
        val role = "inside-test-a"
        val now = Instant.parse("2026-10-26T00:00:00Z")
        val appraisal = JSONObject().put("meaning", "她只是想让我听一听")
            .put("commonGroundUpdate", "不需要重新安排她的一天")
            .put("uncertainty", "还不清楚她要不要聊那件旧事")
            .put("expression", JSONObject().put("subtext", "愿意陪她坐一会"))
        CharacterInnerLifeStore.recordCausalTransition(role, "companion-source", appraisal,
            null, null, "silent", "", "", now)
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONArray("causalTransitions")
            .getJSONObject(0).getJSONObject("appraisal")
        assertEquals("愿意陪她坐一会", saved.getJSONObject("expression").getString("subtext"))
        val compact = CharacterInnerLifeStore.compactContext(role, now)
        val full = CharacterInnerLifeStore.context(role, now)
        listOf(compact, full).forEach { context ->
            assertTrue(context.contains("旧心声、私人看法和上轮行动理由都是本人当时的主观解释"))
            assertTrue(context.contains("按用户最新原话、有时间来源的真实记录和获准观察理解当下"))
            assertTrue(context.contains("忙碌、入睡、是否接受联系各有独立证据，未知就保留未知"))
            assertTrue(context.contains("由本人根据关系和当前意愿安排交流"))
            assertTrue(context.contains("当时理解：她只是想让我听一听"))
            assertTrue(context.contains("不需要重新安排她的一天"))
            assertTrue(context.contains("还不清楚她要不要聊那件旧事"))
        }
        assertFalse(CharacterInnerLifeStore.context("inside-test-b", now).contains("companion-source"))
        CharacterInnerLifeStore.invalidateEvidence("companion-source")
        assertFalse(CharacterInnerLifeStore.compactContext(role, now).contains("她只是想让我听一听"))
        assertFalse(CharacterInnerLifeStore.context(role, now).contains("她只是想让我听一听"))
    }

    @Test fun uncertaintyOnlyAndExpressionOnlyUpdatesAreNotDropped() {
        start()
        val now = Instant.parse("2026-10-26T00:00:00Z")
        val role = "inside-test-a"
        listOf(JSONObject().put("uncertainty", "这次是否适合提起旧事还未知"),
            JSONObject().put("expression", JSONObject().put("subtext", "不必把全部理由说破")))
            .forEachIndexed { i, appraisal ->
                CharacterInnerLifeStore.recordCausalTransition(role, "small-change-$i", appraisal,
                    null, null, "silent", "", "", now.plusSeconds(i.toLong()))
            }
        assertEquals(2, CharacterInnerLifeStore.snapshot(role).getJSONArray("causalTransitions").length())
    }

    @Test fun authoredAppraisalAndThoughtKeepTheirMeaningfulTailsAcrossTheNextTurn() {
        start()
        val now = Instant.parse("2026-10-26T00:00:00Z")
        val role = "inside-test-a"
        fun longTail(prefix: String, tail: String) = prefix.repeat(36) + tail
        val meaning = longTail("当时的理解", "；但她并没有取消让我主动跟进的约定")
        val responseAim = longTail("希望下一轮达到的结果", "；不要把责任推回给她")
        val uncertainty = longTail("仍然没有证实的部分", "；不能据此认定她已经睡着")
        val commonGround = longTail("这轮新增的共同语境", "；之前的约定仍然有效")
        val tension = longTail("当时并存的两种感受", "；最后仍决定主动确认")
        val reading = longTail("可能的解释", "；但不能当成事实")
        val idea = longTail("本人当时的另一个想法", "；还没有决定执行")
        val focus = longTail("当时关注的重点", "；先看她是否需要帮助")
        val change = longTail("当时察觉的变化", "；没有证据证明目标已完成")
        val conflict = longTail("当时的内心冲突", "；不等于决定放弃")
        val unsaidWhy = longTail("当时没说出口的缘由", "；仍愿意承担后续")
        val spontaneousTurn = longTail("当时自然冒出的转念", "；没有因此改变原目标")
        val thought = longTail("当时没说出口的完整想法", "；但这件事还没有结束")
        val appraisal = JSONObject()
            .put("meaning", meaning).put("responseAim", responseAim)
            .put("interactionMove", "repair").put("uncertainty", uncertainty)
            .put("commonGroundUpdate", commonGround).put("tension", tension)
            .put("possibleReadings", JSONArray().put(reading))
            .put("privateIdeas", JSONArray().put(idea))
        val basis = JSONObject().put("focus", focus).put("change", change)
            .put("conflict", conflict).put("unsaidWhy", unsaidWhy)
            .put("spontaneousTurn", spontaneousTurn)
        CharacterInnerLifeStore.recordCausalTransition(role, "long-appraisal-source",
            appraisal, null, basis, "reply", thought, "", now)
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONArray("causalTransitions").getJSONObject(0)
        val storedAppraisal = saved.getJSONObject("appraisal")
        assertEquals(meaning, storedAppraisal.getString("meaning"))
        assertEquals(responseAim, storedAppraisal.getString("responseAim"))
        assertEquals(uncertainty, storedAppraisal.getString("uncertainty"))
        assertEquals(commonGround, storedAppraisal.getString("commonGroundUpdate"))
        assertEquals(tension, storedAppraisal.getString("tension"))
        assertEquals(reading, storedAppraisal.getJSONArray("possibleReadings").getString(0))
        assertEquals(idea, storedAppraisal.getJSONArray("privateIdeas").getString(0))
        val storedBasis = saved.getJSONObject("innerThoughtBasis")
        assertEquals(focus, storedBasis.getString("focus"))
        assertEquals(change, storedBasis.getString("change"))
        assertEquals(conflict, storedBasis.getString("conflict"))
        assertEquals(unsaidWhy, storedBasis.getString("unsaidWhy"))
        assertEquals(spontaneousTurn, storedBasis.getString("spontaneousTurn"))
        assertEquals(thought, saved.getString("innerThought"))
        listOf(CharacterInnerLifeStore.compactContext(role, now),
            CharacterInnerLifeStore.context(role, now)).forEach { context ->
            listOf("当时希望达到：$responseAim", "当时互动取向：repair",
                "当时理解：$meaning", "当时未确定：$uncertainty",
                "当时修正的语境：$commonGround", "当时纠结：$tension",
                "当时想到的不同可能：$reading", "当时并存的想法：$idea",
                "当时关注点：$focus", "当时察觉的变化：$change",
                "当时冲突：$conflict", "当时没说出的缘由：$unsaidWhy",
                "当时自然冒出的转念：$spontaneousTurn", "没说出口：$thought")
                .forEach { assertTrue(context.contains(it)) }
        }
    }

    @Test fun responseAimAndInteractionMoveAloneAreNotFilteredOutOfContinuity() {
        start()
        val now = Instant.parse("2026-10-26T00:00:00Z")
        val role = "inside-test-a"
        CharacterInnerLifeStore.recordCausalTransition(role, "aim-only",
            JSONObject().put("responseAim", "下一轮仍要由我主动完成跟进"), null,
            null, "silent", "", "", now)
        CharacterInnerLifeStore.recordCausalTransition(role, "move-only",
            JSONObject().put("interactionMove", "repair"), null,
            null, "silent", "", "", now.plusSeconds(1))
        val transitions = CharacterInnerLifeStore.snapshot(role).getJSONArray("causalTransitions")
        assertEquals(2, transitions.length())
        val context = CharacterDeliberationContext.summary(transitions, now.plusSeconds(2))
        assertTrue(context.contains("当时希望达到：下一轮仍要由我主动完成跟进"))
        assertTrue(context.contains("当时互动取向：repair"))
    }

    private fun start() {
        CharacterInnerLifeStore.initialize(RuntimeEnvironment.getApplication() as Context)
        CharacterInnerLifeStore.clear("inside-test-a")
        CharacterInnerLifeStore.clear("inside-test-b")
    }



    @Test fun largeGoalSetRotatesFocusRatherThanStarvingLaterGoals() {
        start()
        val role = "inside-motive-focus-rotation"
        CharacterInnerLifeStore.clear(role)
        repeat(15) { i ->
            CharacterInnerLifeStore.observe(role, "motive-rotation-source-" + i, "本人考虑了新的可能",
                JSONObject().put("motives", JSONArray().put(JSONObject()
                    .put("op", "start").put("aim", "思考第" + i + "种可能")
                    .put("why", "这是不同的独立愿望"))))
        }
        val motives = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
        val seen = mutableSetOf<String>()
        val day = Instant.parse("2026-10-24T00:00:00Z")
        repeat(30) { offset ->
            val focus = CharacterMotiveState.workingSet(motives, day.plusSeconds(offset.toLong() * 86400))
            assertEquals(6, focus.size)
            focus.forEach { seen.add(it.getString("id")) }
        }
        assertEquals(15, seen.size)
        CharacterInnerLifeStore.clear(role)
    }
    @Test fun contrastingWishesComeFromTheSameVisibleMotiveSetAsTheDetailedPrompt() {
        start()
        val role = "inner-motive-single-focus-test"
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-10-26T14:00:00Z")
        repeat(19) { index ->
            val wish = JSONObject().put("op", "start")
                .put("aim", "不同探索方向${index}")
                .put("why", "本人在乎这条具体线索")
                .put("successCondition", "实际取得独立证据${index}才算完成")
                .put("stopCondition", "该方向${index}明确不再适用")
                .put("completionKind", "effect")
            val change = JSONObject().put("motives", JSONArray().put(wish))
            CharacterInnerLifeStore.observe(
                role, "motive-focus-$index", "本人对新的方向形成持续想法",
                change, now = now.minusSeconds(120),
            )
        }
        val all = CharacterInnerLifeStore.snapshot(role).optJSONArray("motives")
        val selection = CharacterMotiveState.workingSet(all, now)
        assertEquals(6, selection.size)
        val text = CharacterInnerLifeStore.context(role, now)
        val comparison = text.lineSequence()
            .first { it.startsWith("当下可权衡的心愿：") }
        val detailed = text.lineSequence()
            .filter { it.startsWith("· 动机 id=") }.toList()
        assertEquals(6, detailed.size)
        selection.take(3).forEach { motive ->
            val aim = motive.getString("aim")
            assertTrue(comparison.contains(aim))
            assertTrue(detailed.any { it.contains("目标$aim") })
        }
        assertEquals(19, CharacterMotiveState.active(all).size)
        // Detail rotates between six motives, but none of the other thirteen
        // can disappear entirely from this person's current understanding.
        val other = text.lineSequence().filter { it.startsWith("· 持续动机 id=") }.toList()
        assertEquals(13, other.size)
        for (index in 0 until 19) {
            assertTrue("Live motive $index lost from model input",
                text.contains("目标不同探索方向$index") ||
                    text.contains("目标=不同探索方向$index"))
        }
        val compact = CharacterInnerLifeStore.compactContext(role, now)
        assertEquals(13, compact.lineSequence().count { it.startsWith("· 持续动机 id=") })
        for (index in 0 until 19) {
            val condition = "实际取得独立证据${index}才算完成"
            val stop = "该方向${index}明确不再适用"
            assertTrue("Full goal condition missing: $index", text.contains(condition))
            assertTrue("Compact goal condition missing: $index", compact.contains(condition))
            assertTrue("Full stop condition missing: $index", text.contains(stop))
            assertTrue("Compact stop condition missing: $index", compact.contains(stop))
        }
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun offeredAttentionIsAnAuditOfContextNotAnInferredModelDecision() {
        start()
        val role = "inside-attention-evidence"
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-10-26T03:45:00Z")
        CharacterInnerLifeStore.recordDecision(role, "decision-1", "silent",
            "今天想先自己安静一会儿", "", null,
            "没有执行外部动作", false, now = now,
            attentionOffered = listOf("持续目标:old-1", "想分享:story-2",
                "好奇:research-3", "想分享:story-2"))
        val entries = CharacterInnerLifeStore.snapshot(role).getJSONArray("decisions")
        val record = entries.getJSONObject(entries.length() - 1)
        assertEquals("silent", record.getString("selected"))
        assertEquals("今天想先自己安静一会儿", record.getString("reason"))
        assertEquals(listOf("持续目标:old-1", "想分享:story-2", "好奇:research-3"),
            record.getJSONArray("attentionOffered").let { a ->
                (0 until a.length()).map(a::getString)
            })
        assertFalse(record.getBoolean("succeeded"))
        assertNull(CharacterInnerLifeStore.snapshot("inside-test-b").optJSONArray("decisions"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun proactiveSendReceiptsStayFilterableForLaterReplyRate() {
        start()
        val role = "inside-proactive-send-receipt"
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-10-26T03:45:00Z")
        CharacterInnerLifeStore.recordDecision(role, "proactive-send:ev-1", "send_private_message",
            "主动问候", "", null, "已送达", true, now = now, causalEvidenceId = "ev-1")
        CharacterInnerLifeStore.recordDecision(role, "decision-2", "silent",
            "安静", "", null, "没有执行外部动作", false, now = now)
        val entries = CharacterInnerLifeStore.snapshot(role).getJSONArray("decisions")
        val sends = (0 until entries.length()).map(entries::getJSONObject)
            .filter { it.optString("id").startsWith("proactive-send:") }
        assertEquals(1, sends.size)
        assertEquals("send_private_message", sends.single().getString("selected"))
        assertTrue(sends.single().getBoolean("succeeded"))
        CharacterInnerLifeStore.recordDecision(role, "proactive-send:ev-1", "send_private_message",
            "主动问候", "", null, "已送达", true, now = now, causalEvidenceId = "ev-1")
        assertEquals(2, CharacterInnerLifeStore.snapshot(role).getJSONArray("decisions").length())
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun archivedDecisionIdsRemainExactAfterRotationAndReset() {
        start()
        val role = "decision-index-regression"
        val now = Instant.parse("2026-10-24T10:00:00Z")
        CharacterInnerLifeStore.clear(role)
        fun record(id: String) = CharacterInnerLifeStore.recordDecision(role, id, "message",
            "真实选择", "", null, "已登记", false, now = now)
        try {
            repeat(65) { record("decision-$it") }
            record("decision-0")
            assertEquals(65, CharacterInnerLifeStore.historySnapshot(role, 100)
                .getJSONArray("decisions").length())
            record("decision-new")
            assertEquals(66, CharacterInnerLifeStore.historySnapshot(role, 100)
                .getJSONArray("decisions").length())
            CharacterInnerLifeStore.clear(role)
            record("decision-0")
            assertEquals(1, CharacterInnerLifeStore.snapshot(role).getJSONArray("decisions").length())
        } finally {
            CharacterInnerLifeStore.clear(role)
        }
    }

    @Test fun pagedHistorySurvivesHotWindowAndRetractsOldEvidence() {
        start()
        val role = "inner-history-paged-test"
        CharacterInnerLifeStore.clear(role)
        val startAt = Instant.parse("2026-10-24T10:00:00Z")
        repeat(94) { index ->
            CharacterInnerLifeStore.recordInnerVoice(role, "archive-source-" + index,
                "这次新的主观念头有一个单独的线索编号" + (index * 947) + "，需要留下记录",
                startAt.plusSeconds(index.toLong() * 90))
        }
        assertEquals(12, CharacterInnerLifeStore.snapshot(role).getJSONArray("innerVoices").length())
        val all = CharacterInnerLifeStore.historySnapshot(role, 200).getJSONArray("innerVoices")
        assertEquals(94, all.length())
        assertEquals("archive-source-0", all.getJSONObject(0).getString("evidenceId"))
        CharacterInnerLifeStore.invalidateEvidence("archive-source-0")
        assertEquals(93, CharacterInnerLifeStore.historySnapshot(role, 200)
            .getJSONArray("innerVoices").length())
        CharacterInnerLifeStore.clear(role)
        assertEquals(0, CharacterInnerLifeStore.historySnapshot(role, 200)
            .getJSONArray("innerVoices").length())
    }

    @Test fun longThoughtHistoryRemainsOutsideNormalContext() {
        start()
        val role = "inner-history-thoughts-test"
        CharacterInnerLifeStore.clear(role)
        repeat(63) { index ->
            CharacterInnerLifeStore.observe(role, "source-thought-" + index, "第" + index + "次观察",
                JSONObject().put("thoughts", JSONArray().put(
                    JSONObject().put("thought", "第" + index + "次经历形成不同心事"))),
                now = Instant.parse("2026-10-24T10:00:00Z").plusSeconds(index.toLong()))
        }
        assertEquals(32, CharacterInnerLifeStore.snapshot(role).getJSONArray("thoughts").length())
        assertEquals(63, CharacterInnerLifeStore.historySnapshot(role, 1000)
            .getJSONArray("thoughts").length())
        assertTrue(CharacterInnerLifeStore.compactContext(role).length < 10000)
        CharacterInnerLifeStore.clear(role)
    }
    @Test fun expiryCueReadsSameRoleEmotionWithoutCreatingSleepStateOrNewEvidence() {
        start()
        val now = Instant.parse("2026-10-23T06:00:00Z")
        val role = "inside-test-a"
        val other = "inside-test-b"
        CharacterInnerLifeStore.observe(role, "actual-conversation-before-expiry",
            "刚才确实经历了一段复杂的聊天", JSONObject().put("emotion", JSONObject()
                .put("feeling", "紧张过后想静一静")
                .put("cause", "刚才的聊天"
                ).put("strength", 3).put("halfLifeMinutes", 60)
                .put("arousal", 0.8).put("valence", -0.4)), now = now)
        val before = CharacterInnerLifeStore.snapshot(role).toString()
        val cue = OnlineContinuationPolicy.affectCue(role, now.plusSeconds(30 * 60))
        assertTrue(cue.contains("当前唤醒度=+0.57"))
        assertTrue(cue.contains("当前愉悦度=-0.28"))
        assertTrue(cue.contains("休眠仅结束本轮在线注意力"))
        assertEquals(before, CharacterInnerLifeStore.snapshot(role).toString())
        assertEquals("", OnlineContinuationPolicy.affectCue(other, now.plusSeconds(30 * 60)))
        assertEquals("", OnlineContinuationPolicy.affectCue(role, now.plusSeconds(60 * 60 * 6)))
        CharacterInnerLifeStore.invalidateEvidence("actual-conversation-before-expiry")
        assertEquals("", OnlineContinuationPolicy.affectCue(role, now.plusSeconds(30 * 60)))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun timedEmotionIsOneProjectionForCompactAndFullAcrossScenes() {
        start()
        val role = "inside-test-a"
        val otherRole = "inside-test-b"
        val origin = Instant.parse("2026-10-22T12:00:00Z")
        val emotion = JSONObject().put("emotion", JSONObject()
            .put("feeling", "有一点兴奋和紧张")
            .put("cause", "刚刚发现一本很有意思的书")
            .put("strength", 3)
            .put("halfLifeMinutes", 30)
            .put("valence", 0.8)
            .put("arousal", -0.8))
        CharacterInnerLifeStore.observe(
            role, "reading-event-unified", "确实开始读一本新书", emotion, now = origin)
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONObject("emotion")
        assertEquals("reading-event-unified", saved.getString("evidenceId"))
        assertNull(CharacterInnerLifeStore.emotionInfluence(saved, origin.minusSeconds(1)))
        assertEquals(3.0, CharacterInnerLifeStore.emotionInfluence(saved, origin)!!
            .remainingStrength, 0.0001)

        val halfLifeLater = origin.plusSeconds(30L * 60)
        val shared = CharacterInnerLifeStore.emotionInfluence(saved, halfLifeLater)!!
        assertEquals(1.5, shared.remainingStrength, 0.0001)
        assertEquals(0.4, shared.valence!!, 0.0001)
        assertEquals(-0.4, shared.arousal!!, 0.0001)
        val compact = CharacterInnerLifeStore.compactContext(role, halfLifeLater)
        val full = CharacterInnerLifeStore.context(role, halfLifeLater)
        assertTrue(compact.contains("当前影响=中等"))
        assertTrue(full.contains("当前影响=中等"))
        assertTrue(compact.contains("刚刚发现一本很有意思的书"))
        assertTrue(full.contains("刚刚发现一本很有意思的书"))
        assertTrue(compact.contains("愉悦体验偏正向"))
        assertTrue(full.contains("情绪激活偏低"))
        assertNull(CharacterInnerLifeStore.emotionInfluence(
            CharacterInnerLifeStore.snapshot(otherRole).optJSONObject("emotion"), halfLifeLater))
        assertTrue(CharacterInnerLifeStore.emotionInfluenceTrace(role, halfLifeLater)
            .contains("reading-event-unified"))

        val afterFade = origin.plusSeconds(30L * 60 * 6)
        assertNull(CharacterInnerLifeStore.emotionInfluence(saved, afterFade))
        assertFalse(CharacterInnerLifeStore.compactContext(role, afterFade).contains("现在感受="))
        assertFalse(CharacterInnerLifeStore.context(role, afterFade).contains("当前情绪："))
        // The underlying evidence and historical source do NOT disappear when affect fades.
        assertEquals("reading-event-unified", CharacterInnerLifeStore.snapshot(role)
            .getJSONObject("emotion").getString("evidenceId"))
        CharacterInnerLifeStore.invalidateEvidence("reading-event-unified")
        assertNull(CharacterInnerLifeStore.snapshot(role).optJSONObject("emotion"))
        assertNull(CharacterInnerLifeStore.emotionInfluence(
            CharacterInnerLifeStore.snapshot(role).optJSONObject("emotion"), halfLifeLater))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun optionalAffectDimensionsDoNotCreateSyntheticEmotionsOrPersonaRules() {
        start()
        val now = Instant.parse("2026-10-22T14:00:00Z")
        assertNull(CharacterInnerLifeStore.emotionInfluence(null, now))
        val role = "inside-test-a"
        CharacterInnerLifeStore.observe(role, "role-a-genuine-event", "角色真实听到一段趣事",
            JSONObject().put("emotion", JSONObject()
                .put("feeling", "有点好笑")
                .put("cause", "自己听到了有趣的故事")
                .put("strength", 2)
                .put("halfLifeMinutes", 60)
                .put("valence", 5.0)
                .put("arousal", "unknown")), now = now)
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONObject("emotion")
        assertEquals(1.0, saved.getDouble("valence"), 0.0001)
        assertFalse(saved.has("arousal"))
        val current = CharacterInnerLifeStore.emotionInfluence(saved, now)!!
        assertEquals(1.0, current.valence!!, 0.0001)
        assertNull(current.arousal)
        assertTrue(CharacterInnerLifeStore.context(role, now).contains("当前影响=中等"))
        assertFalse(CharacterInnerLifeStore.context("inside-test-b", now).contains("有点好笑"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun preActionExpectationsAndLaterAppraisalUseOneStateAndDeletionRetractsBoth() {
        start()
        val role = "inside-test-expectation-result"
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-10-16T12:00:00Z")
        CharacterInnerLifeStore.beginActivityExpectation(role, "tool-expected", "play_solo_game",
            JSONObject().put("wanted", "超过900分").put("why", "想进步一点"), now)
        CharacterInnerLifeStore.resolveActivityExpectation(role, "tool-expected", "missing-game", true, "得了840分", now)
        assertEquals("awaiting_result", CharacterInnerLifeStore.snapshot(role)
            .getJSONArray("activityExpectations").getJSONObject(0).getString("status"))
        val source = "real-game-for-expectation"
        SharedExperienceTimeline.record(source, role, "独自游戏", "游戏馆", "实际得分840，没达开局目标900分", now,
            triggerExtraction = false, source = "solo-game", evidenceKind = EventEvidenceKind.ToolResult)
        CharacterInnerLifeStore.resolveActivityExpectation(role, "tool-expected", source, true, "得了840分", now)
        assertNull(CharacterInnerLifeStore.snapshot(role).optJSONObject("emotion"))
        CharacterInnerLifeStore.observe(role, source, "实际得分840", JSONObject().put("emotion", JSONObject()
            .put("feeling", "有点不服气，也觉得好笑").put("cause", "没达自己定的900分目标")), now = now)
        assertTrue(CharacterInnerLifeStore.compactContext(role, now).contains("超过900分"))
        SharedExperienceTimeline.deleteEvent(source)
        assertEquals(0, CharacterInnerLifeStore.snapshot(role).getJSONArray("activityExpectations").length())
        assertNull(CharacterInnerLifeStore.snapshot(role).optJSONObject("emotion"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun userCanWithdrawOnlyOneSubjectiveRelationshipImpression() {
        start()
        val role = "inside-test-impression-withdrawal"
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-10-20T11:00:00Z")
        val social = JSONObject().put("social", JSONObject()
            .put("targetId", "user")
            .put("interpretation", "她似乎总在逞强")
            .put("reason", "我刚才自己猜的"))
        CharacterInnerLifeStore.observe(role, "evidence-impression", "一次双方对话",
            social, setOf("user"), now)
        val before = CharacterInnerLifeStore.snapshot(role)
        assertEquals("她似乎总在逞强",
            before.getJSONObject("bonds").getJSONObject("user").getString("interpretation"))
        assertFalse(CharacterInnerLifeStore.forgetRelationshipImpression(
            role, "user", "outdated-evidence", "她似乎总在逞强"))
        assertTrue(CharacterInnerLifeStore.forgetRelationshipImpression(
            role, "user", "evidence-impression", "她似乎总在逞强"))
        assertNull(CharacterInnerLifeStore.snapshot(role)
            .optJSONObject("bonds")?.optJSONObject("user"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun strongRecordedRegretSurvivesFiveMinutePresenceWindowForAftercare() {
        start()
        val id = "inside-test-aftercare"
        CharacterInnerLifeStore.clear(id)
        val spokenAt = Instant.parse("2026-10-09T11:00:00Z")
        val proposal = JSONObject().put("emotion", JSONObject()
            .put("feeling", "对刚才的争执很歉疚")
            .put("cause", "确实失约，刚刚向用户道歉")
            .put("strength", 3)
            .put("halfLifeMinutes", 360))
        CharacterInnerLifeStore.observe(id, "sent-reply-1", "已发送的道歉", proposal, setOf("user"), spokenAt)
        assertTrue(CharacterInnerLifeStore.needsPostOnlineReflection(id, spokenAt.plusSeconds(45 * 60)))
        assertFalse(CharacterInnerLifeStore.needsPostOnlineReflection(id, spokenAt.plusSeconds(61 * 60)))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun groupThoughtsAreRemovedWhenTheirRealMessageIsDeleted() {
        start()
        val characterId = "inside-test-group-thoughts"
        CharacterInnerLifeStore.clear(characterId)
        CharacterInnerLifeStore.observe(characterId, "message-123:group:$characterId",
            "群成员在真实群聊中发生分歧", JSONObject().put("thoughts", JSONArray()
                .put(JSONObject().put("thought", "我不太赞同，但也想听完")
                    .put("impulse", "回应分歧").put("hesitation", "先听其他人说"))))
        assertEquals(1, CharacterInnerLifeStore.snapshot(characterId).getJSONArray("thoughts").length())
        CharacterInnerLifeStore.invalidateEvidence("message-123:group:$characterId")
        assertEquals(0, CharacterInnerLifeStore.snapshot(characterId).getJSONArray("thoughts").length())
        CharacterInnerLifeStore.clear(characterId)
    }

    @Test fun conflictingThoughtsAreRememberedWithoutPretendingTheyAreActions() {
        start()
        val id = "inside-test-conflicting-thoughts"
        CharacterInnerLifeStore.clear(id)
        val moment = Instant.parse("2026-10-09T11:00:00Z")
        val proposal = JSONObject().put("thoughts", JSONArray()
            .put(JSONObject().put("thought", "我很想主动弥补这次争执")
                .put("impulse", "给她解释和道歉").put("hesitation", "不想逼她马上回应"))
            .put(JSONObject().put("thought", "可是我自己也有点委屈")
                .put("impulse", "暂时独处").put("hesitation", "担心她误会我不在乎")))
        CharacterInnerLifeStore.observe(id, "real-argument", "双方确实发生了争执", proposal,
            setOf("user"), moment)
        val thoughts = CharacterInnerLifeStore.snapshot(id).getJSONArray("thoughts")
        assertEquals(2, thoughts.length())
        assertTrue(CharacterInnerLifeStore.context(id, moment.plusSeconds(20))
            .contains("我很想主动弥补这次争执"))
        assertTrue(CharacterInnerLifeStore.context(id, moment.plusSeconds(20))
            .contains("可是我自己也有点委屈"))
        // Batch 3 fix: thoughts have no time limit. A 25-hour-old thought is still
        // delivered if it has not been resolved, so it must still be present here.
        assertTrue(CharacterInnerLifeStore.context(id, moment.plusSeconds(25 * 3600))
            .contains("我很想主动弥补这次争执"))
        assertNull(CharacterInnerLifeStore.snapshot(id).optJSONArray("decisions"))
        CharacterInnerLifeStore.invalidateEvidence("real-argument")
        assertEquals(0, CharacterInnerLifeStore.snapshot(id).getJSONArray("thoughts").length())
        CharacterInnerLifeStore.clear(id)
    }


    @Test fun manyDistinctLiveMotivesSurviveWithoutArbitrarySixItemCap() {
        start()
        val role = "inside-test-many-motives"
        CharacterInnerLifeStore.clear(role)
        repeat(14) { n ->
            CharacterInnerLifeStore.observe(role, "source-motive-$n", "在考虑一个不同的真实方向",
                JSONObject().put("motives", JSONArray().put(JSONObject()
                    .put("op", "start").put("aim", "研究不同方向第$n 项")
                    .put("why", "这个独立方向有自己不同的条件"))))
        }
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
        assertEquals(14, CharacterMotiveState.active(saved).size)
        assertTrue(CharacterInnerLifeStore.compactContext(role).contains("研究不同方向"))
        CharacterInnerLifeStore.clear(role)
    }
    @Test fun endedWishesDoNotExhaustCapacityOrPolluteCurrentDeliberation() {
        start()
        val role = "inside-test-closed-goal-capacity"
        CharacterInnerLifeStore.clear(role)
        for (i in 1..6) {
            CharacterInnerLifeStore.observe(role, "new-chapter-$i", "看到了不同的悬念",
                JSONObject().put("motives", JSONArray().put(JSONObject()
                    .put("op", "start").put("aim", "读完第${i}章节中的故事")
                    .put("why", "想知道人物在第${i}章的选择"))))
            val all = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            val id = all.getJSONObject(i - 1).getString("id")
            CharacterInnerLifeStore.observe(role, "end-chapter-$i", "读完后转移了兴趣",
                JSONObject().put("motives", JSONArray().put(JSONObject()
                    .put("op", "release").put("id", id).put("reason", "不再关注这一章节"))))
        }
        CharacterInnerLifeStore.observe(role, "next-book", "开始阅读另一个故事",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "start").put("aim", "读完新发现的长篇小说")
                .put("why", "故事的新角色引起了兴趣"))))
        val all = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
        assertEquals(7, all.length())
        assertEquals(1, CharacterMotiveState.active(all).size)
        val current = CharacterInnerLifeStore.context(role)
        assertTrue(current.contains("读完新发现的长篇小说"))
        assertFalse(current.contains("读完第1章节中的故事"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun distinctWishesPersistAndOneCanBePausedWithoutDeletingOthers() {
        start()
        val proposals = JSONObject().put("motives", JSONArray()
            .put(JSONObject().put("op", "start").put("aim", "继续读小说").put("why", "想知道结局"))
            .put(JSONObject().put("op", "start").put("aim", "改天问候用户").put("why", "今天听她说累了")))
        val moment = Instant.parse("2026-10-09T11:00:00Z")
        CharacterInnerLifeStore.observe("inside-test-a", "user-msg-1", "用户谈起新书", proposals, setOf("user"), moment)
        assertEquals(2, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives").length())
        // Same event may be delivered more than once, but must not duplicate feelings or goals.
        CharacterInnerLifeStore.observe("inside-test-a", "user-msg-1", "用户谈起新书", proposals, setOf("user"), moment)
        assertEquals(2, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives").length())

        val id = CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives")
            .getJSONObject(0).getString("id")
        CharacterInnerLifeStore.observe("inside-test-a", "user-msg-2", "今天想休息", JSONObject().put("motives",
            JSONArray().put(JSONObject().put("op", "pause").put("id", id).put("reason", "当下想先休息"))),
            setOf("user"), moment.plusSeconds(90))
        assertEquals("paused", CharacterInnerLifeStore.snapshot("inside-test-a")
            .getJSONArray("motives").getJSONObject(0).getString("status"))
        assertEquals(2, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives").length())
        CharacterInnerLifeStore.stopMotive("inside-test-a", id)
        assertEquals(1, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives").length())
    }

    @Test fun relationshipRequiresWitnessAndNeverLeaksBetweenCharacters() {
        start()
        val sentiment = JSONObject().put("social", JSONObject()
            .put("targetId", "friend-b").put("interpretation", "看起来嘴硬但肯帮忙")
            .put("reason", "在共同群聊主动接了话"))
        CharacterInnerLifeStore.observe("inside-test-a", "private-1", "用户：在吗", sentiment, setOf("user"))
        assertNull(CharacterInnerLifeStore.snapshot("inside-test-a").optJSONObject("bonds"))
        CharacterInnerLifeStore.observe("inside-test-a", "group-msg-2", "朋友确实在群里主动接了话",
            sentiment, setOf("friend-b", "user"))
        assertEquals("看起来嘴硬但肯帮忙", CharacterInnerLifeStore.snapshot("inside-test-a")
            .getJSONObject("bonds").getJSONObject("friend-b").getString("interpretation"))
        assertNull(CharacterInnerLifeStore.snapshot("inside-test-b").optJSONObject("bonds"))
    }

    @Test fun commonGroundIsEvidenceBoundAndRestoresAfterDeletion() {
        start()
        val id = "inside-test-common-ground"
        CharacterInnerLifeStore.clear(id)
        val first = JSONObject()
            .put("meaning", "她在纠正我刚才的误解")
            .put("responseAim", "先修复误解")
            .put("commonGroundUpdate", "她并不是生气，只是在说明原意")
            .put("uncertainty", "她现在是否还想继续这个话题")
            .put("interactionMove", "repair")
        CharacterInnerLifeStore.recordInteractionAppraisal(id, "direct:user", "msg-ground-1", first)
        var context = CharacterInnerLifeStore.interactionContext(id, "direct:user")
        assertTrue(context.contains("修复"))
        assertTrue(context.contains("她并不是生气"))
        assertTrue(context.contains("她现在是否还想继续这个话题"))

        val second = JSONObject()
            .put("meaning", "她明确说想继续聊")
            .put("commonGroundUpdate", "她想继续这个话题")
            .put("uncertainty", "")
            .put("interactionMove", "answer")
        CharacterInnerLifeStore.recordInteractionAppraisal(id, "direct:user", "msg-ground-2", second)
        context = CharacterInnerLifeStore.interactionContext(id, "direct:user")
        assertFalse(context.contains("仍未确认的点：她现在是否还想继续这个话题"))
        CharacterInnerLifeStore.invalidateEvidence("msg-ground-2")
        context = CharacterInnerLifeStore.interactionContext(id, "direct:user")
        assertTrue(context.contains("她现在是否还想继续这个话题"))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun groundingCandidateCanBeRejectedAndRestoredWithEvidenceLifecycle() {
        start()
        val id = "inside-test-grounding-events"
        CharacterInnerLifeStore.clear(id)
        CharacterInnerLifeStore.recordGroundingCandidate(
            id, "direct:user", "msg-candidate", "超时=她想罚我", 0.74,
        )
        var context = CharacterInnerLifeStore.groundingContext(id, "direct:user")
        assertTrue(context.contains("候选理解"))
        assertTrue(context.contains("她想罚我"))
        CharacterInnerLifeStore.rejectGroundingCandidates(
            id, "direct:user", "msg-repair", "用户明确说我没理解对",
        )
        context = CharacterInnerLifeStore.groundingContext(id, "direct:user")
        assertTrue(context.contains("已被用户否定"))
        assertFalse(context.contains("候选理解（尚未确认"))
        CharacterInnerLifeStore.invalidateEvidence("msg-repair")
        context = CharacterInnerLifeStore.groundingContext(id, "direct:user")
        assertTrue(context.contains("候选理解"))
        assertFalse(context.contains("已被用户否定"))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun relationshipUsesMultiTurnTrendsInsteadOfSingleGoodwillScore() {
        start()
        val id = "inside-test-relation-trend"
        CharacterInnerLifeStore.clear(id)
        fun social(reason: String) = JSONObject().put("social", JSONObject()
            .put("targetId", "user")
            .put("interpretation", "她在认真听我说")
            .put("reason", reason)
            .put("dimensions", JSONObject()
                .put("trust", "up").put("warmth", "up").put("ease", "up")
                .put("friction", "down").put("boundarySafety", "up")))
        CharacterInnerLifeStore.observe(id, "rel-1", "用户认真回应了一次", social("第一次实际回应"), setOf("user"))
        var compact = CharacterInnerLifeStore.compactContext(id)
        assertTrue(compact.contains("信任=证据不足"))
        CharacterInnerLifeStore.observe(id, "rel-2", "用户再次认真回应", social("第二次独立回应"), setOf("user"))
        compact = CharacterInnerLifeStore.compactContext(id)
        assertTrue(compact.contains("信任=上升"))
        assertTrue(compact.contains("亲近/温度=上升"))
        assertTrue(compact.contains("未解摩擦=下降"))
        CharacterInnerLifeStore.invalidateEvidence("rel-2")
        compact = CharacterInnerLifeStore.compactContext(id)
        assertTrue(compact.contains("信任=证据不足"))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun causalTransitionIsEvidenceBoundAndDeletedWithItsSource() {
        start()
        val id = "inside-test-causal-transition"
        CharacterInnerLifeStore.clear(id)
        val appraisal = JSONObject()
            .put("meaning", "她是在纠正我的误解")
            .put("responseAim", "先修复，不抢着解释自己")
            .put("interactionMove", "repair")
        val innerLife = JSONObject().put("emotion", JSONObject()
            .put("feeling", "有点尴尬")
            .put("cause", "意识到自己刚才理解错了"))
        val basis = JSONObject()
            .put("focus", "用户明确说“不是这个意思”")
            .put("change", "从原来的判断改成承认自己理解错了")
            .put("unsaidWhy", "尴尬没有必要直接说给她听")
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = id,
            evidenceId = "causal-msg-1",
            appraisal = appraisal,
            innerLife = innerLife,
            innerThoughtBasis = basis,
            selectedAction = "reply",
            innerThought = "……刚才确实是我想岔了",
            reason = "先把误解修回来",
            now = Instant.parse("2026-10-10T10:30:00Z"),
        )
        val transitions = CharacterInnerLifeStore.snapshot(id).getJSONArray("causalTransitions")
        assertEquals(1, transitions.length())
        val entry = transitions.getJSONObject(0)
        assertEquals("causal-msg-1", entry.getString("evidenceId"))
        assertEquals("repair", entry.getJSONObject("appraisal").getString("interactionMove"))
        assertEquals("有点尴尬", entry.getJSONObject("stateDelta").getJSONObject("emotion").getString("feeling"))
        assertEquals("用户明确说“不是这个意思”", entry.getJSONObject("innerThoughtBasis").getString("focus"))
        CharacterInnerLifeStore.invalidateEvidence("causal-msg-1")
        assertEquals(0, CharacterInnerLifeStore.snapshot(id).getJSONArray("causalTransitions").length())
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun forgedSuccessfulActionCannotMoveAContinuousGoalIntoWaitingFeedback() {
        start()
        val role = "inside-test-proof"
        CharacterInnerLifeStore.clear(role)
        CharacterInnerLifeStore.observe(role, "saw-book", "想继续读一本书",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "start").put("aim", "读完这本书")
                .put("why", "自己好奇书中的人物"))))
        val id = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getString("id")
        CharacterInnerLifeStore.recordActionResult(role, id,
            "fabricated-success", "read_book", true, "我读完了")
        val goal = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals("active", goal.getString("status"))
        assertEquals(0, goal.getJSONArray("outcomes").length())
        CharacterInnerLifeStore.recordActionResult(role, id,
            "actual-attempt-failed", "read_book", false, "本次打开书失败")
        assertEquals(1, CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes").length())
    }

    @Test fun actionProofNeedsMatchingMotiveIdAndReceiptIsIdempotent() {
        start()
        CharacterInnerLifeStore.observe("inside-test-a", "msg", "他很想继续看书",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "start").put("aim", "读完故事").put("why", "喜欢里面的人物"))))
        val id = CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives").getJSONObject(0).getString("id")
        CharacterInnerLifeStore.recordActionResult("inside-test-a", "missing-id", "receipt-1", "read_book", true, "读了一章")
        CharacterInnerLifeStore.recordActionResult("inside-test-a", id, "receipt-1", "read_book", false, "书本打不开")
        CharacterInnerLifeStore.recordActionResult("inside-test-a", id, "receipt-1", "read_book", true, "假的成功")
        val outcomes = CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes")
        assertEquals(1, outcomes.length())
        assertFalse(outcomes.getJSONObject(0).getBoolean("success"))
        assertTrue(CharacterInnerLifeStore.context("inside-test-a").contains("书本打不开"))
    }

    @Test fun layeredFeelingsRememberTheirCausesAndDoNotDuplicateReplays() {
        start()
        val now = Instant.parse("2026-10-09T08:00:00Z")
        fun feeling(label: String, cause: String, impulse: String) = JSONObject().put(
            "emotion", JSONObject().put("feeling", label).put("cause", cause)
                .put("impulse", impulse).put("restraint", "不想马上表露")
                .put("otherFeeling", "还有一点犹豫"),
        )
        CharacterInnerLifeStore.observe("inside-test-a", "msg-a", "她夸了他",
            feeling("心里一热", "听到夸奖", "想多听一次"), setOf("user"), now)
        CharacterInnerLifeStore.observe("inside-test-a", "msg-b", "她转移了话题",
            feeling("略微失落", "话题突然变了", "想追问"), setOf("user"), now.plusSeconds(50))
        val root = CharacterInnerLifeStore.snapshot("inside-test-a")
        assertEquals("略微失落", root.getJSONObject("emotion").getString("feeling"))
        assertEquals(1, root.getJSONArray("emotionHistory").length())
        assertTrue(CharacterInnerLifeStore.context("inside-test-a", now.plusSeconds(60)).contains("心里一热"))
        val compact = CharacterInnerLifeStore.compactContext("inside-test-a", now.plusSeconds(60))
        assertTrue(compact.contains("心里一热"))
        assertTrue(compact.contains("略微失落"))
        assertTrue(compact.indexOf("略微失落") < compact.indexOf("此前仍可能有余波"))
        CharacterInnerLifeStore.observe("inside-test-a", "msg-b", "她转移了话题",
            feeling("略微失落", "话题突然变了", "想追问"), setOf("user"), now.plusSeconds(50))
        assertEquals(1, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("emotionHistory").length())
        CharacterInnerLifeStore.invalidateEvidence("msg-a")
        assertEquals(0, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("emotionHistory").length())
    }

    @Test fun factualAfterglowBecomesEmotionWithoutExtraModelCall() {
        start()
        val glow = JSONObject().put("feeling", "突然高兴起来")
            .put("impulse", "想再说一句").put("holdHours", 2)
        val proposed = CharacterInnerLifeStore.withAfterglow(null, glow, "用户真实发来的问候")
        assertEquals("突然高兴起来", proposed!!.getJSONObject("emotion").getString("feeling"))
        assertEquals("用户真实发来的问候", proposed.getJSONObject("emotion").getString("cause"))
        assertNull(CharacterInnerLifeStore.withAfterglow(null, glow, ""))
    }

    @Test fun severeRecentEmotionQualifiesForAftercareButOldEmotionDoesNot() {
        start()
        val now = Instant.parse("2026-10-09T09:00:00Z")
        val serious = JSONObject().put("emotion", JSONObject()
            .put("feeling", "深深后悔").put("cause", "做过的事让对方伤心")
            .put("strength", 4))
        CharacterInnerLifeStore.observe("inside-test-a", "argument-1",
            "双方真的发生过争执", serious, setOf("user"), now)
        assertTrue(CharacterInnerLifeStore.needsPostOnlineReflection("inside-test-a", now.plusSeconds(300)))
        assertTrue(CharacterInnerLifeStore.needsPostOnlineReflection("inside-test-a", now.plusSeconds(1300)))
        assertTrue(CharacterInnerLifeStore.needsPostOnlineReflection("inside-test-a", now.plusSeconds(3600)))
        assertFalse(CharacterInnerLifeStore.needsPostOnlineReflection("inside-test-a", now.plusSeconds(3660)))
        assertFalse(CharacterInnerLifeStore.needsPostOnlineReflection("inside-test-b", now.plusSeconds(300)))
    }

    @Test fun onlyIdenticalInnerVoicesWithinTenMinutesAreCoalesced() {
        start()
        val id = "inside-test-voice-dedupe"
        CharacterInnerLifeStore.clear(id)
        val now = Instant.parse("2026-10-10T08:00:00Z")
        CharacterInnerLifeStore.recordInnerVoice(id, "online-awareness-1", "还是先等她回消息吧", now)
        CharacterInnerLifeStore.recordInnerVoice(id, "online-awareness-2", "还是先等她回消息吧。", now.plusSeconds(120))
        assertEquals(1, CharacterInnerLifeStore.snapshot(id).getJSONArray("innerVoices").length())
        val qualified = "还是先等她回消息吧，但到约定时间我会再联系她"
        CharacterInnerLifeStore.recordInnerVoice(id, "online-awareness-3", qualified, now.plusSeconds(180))
        val voices = CharacterInnerLifeStore.snapshot(id).getJSONArray("innerVoices")
        assertEquals(2, voices.length())
        assertEquals(qualified, voices.getJSONObject(1).getString("thought"))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun emotionContextShowsProgrammaticTimeDecay() {
        start()
        val id = "inside-test-emotion-decay"
        CharacterInnerLifeStore.clear(id)
        val now = Instant.parse("2026-10-10T08:00:00Z")
        val proposal = JSONObject().put("emotion", JSONObject()
            .put("feeling", "有点生气").put("cause", "刚刚发生了争执")
            .put("strength", 4).put("halfLifeMinutes", 60))
        CharacterInnerLifeStore.observe(id, "argument-decay", "刚刚发生了争执", proposal, setOf("user"), now)
        val fresh = CharacterInnerLifeStore.compactContext(id, now)
        val later = CharacterInnerLifeStore.compactContext(id, now.plusSeconds(2 * 3600))
        assertTrue(fresh.contains("当前影响=强"))
        assertTrue(later.contains("当前影响=较弱"))
        assertTrue(later.contains("旧事被想起不等于重新受刺激"))
        CharacterInnerLifeStore.clear(id)
    }

    @Test fun unsaidInnerVoiceIsContinuousButDeletedWithSource() {
        start()
        CharacterInnerLifeStore.recordInnerVoice("inside-test-a", "event-true-1", "……好想多问一句")
        CharacterInnerLifeStore.recordInnerVoice("inside-test-a", "event-true-1", "重复收到了旧回复")
        CharacterInnerLifeStore.recordInnerVoice("inside-test-a", "event-true-2", "算了，先听她说完")
        assertEquals(2, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("innerVoices").length())
        assertTrue(CharacterInnerLifeStore.context("inside-test-a").contains("先听她说完"))
        CharacterInnerLifeStore.invalidateEvidence("event-true-1")
        val voices = CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("innerVoices")
        assertEquals(1, voices.length())
        assertFalse(CharacterInnerLifeStore.context("inside-test-a").contains("好想多问一句"))
    }

    @Test fun emotionsCorrectionsAndVoiceSamplesNeedAnchors() {
        start()
        val emotion = JSONObject().put("emotion", JSONObject().put("feeling", "突然很开心")
            .put("cause", "用户叫了我的小名").put("halfLifeMinutes", 30))
        val now = Instant.parse("2026-10-09T11:00:00Z")
        CharacterInnerLifeStore.observe("inside-test-a", "", "", emotion, setOf("user"), now)
        assertNull(CharacterInnerLifeStore.snapshot("inside-test-a").optJSONObject("emotion"))
        CharacterInnerLifeStore.observe("inside-test-a", "real-msg", "用户叫了我的小名", emotion, setOf("user"), now)
        assertTrue(CharacterInnerLifeStore.context("inside-test-a", now.plusSeconds(60)).contains("突然很开心"))
        assertFalse(CharacterInnerLifeStore.context("inside-test-a", now.plusSeconds(6000)).contains("突然很开心"))
        CharacterInnerLifeStore.recordSpokenText("inside-test-a", "sent-1", "……你再说一遍？")
        CharacterInnerLifeStore.recordSpokenText("inside-test-a", "sent-1", "这句是重复推送")
        assertEquals(1, CharacterInnerLifeStore.snapshot("inside-test-a").getJSONArray("voice").length())
        CharacterInnerLifeStore.clear("inside-test-a")
        assertEquals(0, CharacterInnerLifeStore.snapshot("inside-test-a").length())
    }
    @Test fun reflectionOnSameSourceDoesNotRestartEmotionClockAndCombinedDeletionClearsEmotion() {
        start()
        val now = Instant.parse("2026-10-10T06:00:00Z")
        val proposal = JSONObject().put("emotion", JSONObject().put("feeling", "还是很在意")
            .put("cause", "这次共同经历").put("halfLifeMinutes", 30))
        val source = "perception-sources:chat-source:world-touch-source:"
        CharacterInnerLifeStore.observe("inside-test-a", source, "最初理解", proposal, setOf("user"), now)
        CharacterInnerLifeStore.observe("inside-test-a", source, "再次理解同一事实", proposal, setOf("user"), now.plusSeconds(1800))
        assertEquals(now.toString(), CharacterInnerLifeStore.snapshot("inside-test-a")
            .getJSONObject("emotion").getString("startedAt"))
        assertFalse(CharacterInnerLifeStore.compactContext("inside-test-a", now.plusSeconds(6000)).contains("还是很在意"))
        CharacterInnerLifeStore.invalidateEvidence("world-touch-source")
        assertNull(CharacterInnerLifeStore.snapshot("inside-test-a").optJSONObject("emotion"))
    }

    @Test fun motiveStepPersistsAcrossRevisionsAndDeletedRevisionLosesItsPlan() {
        start()
        val role = "inside-test-linked-plans"
        CharacterInnerLifeStore.clear(role)
        val at = Instant.parse("2026-10-15T12:00:00Z")
        CharacterInnerLifeStore.observe(role, "plan-evidence-1", "确实对书有兴趣",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "start").put("ref", "read-more")
                .put("aim", "弄懂小说的悬念").put("why", "真的想知道结局")
                .put("nextStep", "接着阅读第三章").put("waitingFor", "等通话结束")
                .put("reviewAfter", "2026-10-16T12:00:00Z"))), now = at)
        val motive = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals("接着阅读第三章", motive.getString("nextStep"))
        assertFalse(CharacterMotiveProgress.isDue(motive, at))
        assertEquals(motive.getString("id"), CharacterMotiveProgress.resolveMotiveId(
            CharacterInnerLifeStore.snapshot(role).optJSONArray("motives"),
            "", "read-more", "plan-evidence-1"))
        assertEquals("", CharacterMotiveProgress.resolveMotiveId(
            CharacterInnerLifeStore.snapshot(role).optJSONArray("motives"),
            "", "read-more", "someone-elses-evidence"))
        CharacterInnerLifeStore.observe(role, "plan-evidence-2", "通话结束",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "revise").put("id", motive.getString("id"))
                .put("reason", "现在有空").put("waitingFor", "")
                .put("reviewAfter", "").put("nextStep", "打开第三章"))),
            now = at.plusSeconds(90))
        val revised = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals(motive.getString("id"), revised.getString("id"))
        assertEquals("打开第三章", revised.getString("nextStep"))
        assertTrue(CharacterMotiveProgress.isDue(revised, at.plusSeconds(91)))
        CharacterInnerLifeStore.invalidateEvidence("plan-evidence-2")
        val revoked = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertFalse(revoked.has("nextStep"))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun recentUnspokenTraceSurfacesLiveWarmthExpiresNaturallyAndRespectsDeletionAndIsolation() {
        start()
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        val roleA = "unspoken-trace-a"
        val roleB = "unspoken-trace-b"
        CharacterInnerLifeStore.clear(roleA)
        CharacterInnerLifeStore.clear(roleB)
        val now = Instant.parse("2026-11-30T10:00:00Z")
        val eventId = "unspoken-source-1"
        SharedExperienceTimeline.record(
            eventId, roleA, "私聊", "用户", "你刚刚是不是偷笑了",
            now.minusSeconds(180), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement,
        )
        val appraisal = JSONObject()
            .put("tension", "有点不好意思承认，但其实挺开心的")
            .put("expression", JSONObject()
                .put("restraint", "嘴硬没直接说其实一直在等她消息")
                .put("subtext", "藏不住的小雀跃"))
        CharacterInnerLifeStore.recordCausalTransition(
            roleA, eventId, appraisal, null, null, "message", "先逗她一下", "哼才没有", now.minusSeconds(180),
        )

        val compact = CharacterInnerLifeStore.compactContext(roleA, now)
        val full = CharacterInnerLifeStore.context(roleA, now)
        listOf(compact, full).forEach { rendered ->
            assertTrue(rendered.contains("【刚才心里还留着的一点余温"))
            assertTrue(rendered.contains("嘴硬没直接说其实一直在等她消息"))
            assertTrue(rendered.contains("藏不住的小雀跃"))
            assertTrue(rendered.contains("有点不好意思承认，但其实挺开心的"))
        }
        assertTrue(full.contains("打破克制直接流露"))
        assertFalse(CharacterInnerLifeStore.compactContext(roleB, now).contains("藏不住的小雀跃"))
        assertFalse(CharacterInnerLifeStore.compactContext(roleA, now.plusSeconds(3600)).contains("藏不住的小雀跃"))

        SharedExperienceTimeline.deleteEvent(eventId)
        assertFalse(CharacterInnerLifeStore.compactContext(roleA, now).contains("藏不住的小雀跃"))
        CharacterInnerLifeStore.clear(roleA)
        CharacterInnerLifeStore.clear(roleB)
    }

    @Test fun slowMoodBaselineRequiresMultipleLiveSourcesAndDrivesSubtleCongruentRecall() {
        start()
        val context = RuntimeEnvironment.getApplication() as Context
        SharedExperienceTimeline.initialize(context)
        val role = "mood-baseline-role"
        CharacterInnerLifeStore.clear(role)
        val now = Instant.parse("2026-11-30T18:00:00Z")
        val ev1 = "mood-ev-1"
        val ev2 = "mood-ev-2"
        SharedExperienceTimeline.record(ev1, role, "私聊", "用户", "今天带你去看晚霞好不好",
            now.minusSeconds(3600 * 10), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        SharedExperienceTimeline.record(ev2, role, "私聊", "用户", "刚才那首歌真的很好听",
            now.minusSeconds(3600 * 2), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)

        CharacterInnerLifeStore.observe(role, ev1, "很暖心", JSONObject().put("emotion", JSONObject()
            .put("feeling", "开心").put("cause", "约定看晚霞").put("strength", 3)
            .put("valence", 0.75).put("arousal", 0.45)), setOf("user"), now.minusSeconds(3600 * 10))
        // Single sample does not become a multi-day baseline yet.
        assertNull(CharacterInnerLifeStore.moodBaseline(role, CharacterInnerLifeStore.snapshot(role), now))

        CharacterInnerLifeStore.observe(role, ev2, "轻松愉悦", JSONObject().put("emotion", JSONObject()
            .put("feeling", "舒展").put("cause", "一起听歌").put("strength", 3)
            .put("valence", 0.65).put("arousal", 0.25)), setOf("user"), now.minusSeconds(3600 * 2))

        val mind = CharacterInnerLifeStore.snapshot(role)
        val baseline = requireNotNull(CharacterInnerLifeStore.moodBaseline(role, mind, now))
        assertTrue(baseline.valence > 0.5)
        assertEquals(2, baseline.sampleCount)
        assertTrue(CharacterInnerLifeStore.compactContext(role, now).contains("近期慢心境底色"))
        assertTrue(CharacterInnerLifeStore.context(role, now).contains("近期慢心境底色"))

        val valenceMap = CharacterInnerLifeStore.emotionValenceByEvidence(mind)
        val warmMemory = com.jiacimu.lulu.core.MemoryEntry(
            id = "m-warm", characterId = role, content = "一起约定看晚霞",
            kind = com.jiacimu.lulu.core.MemoryKind.Timeline, source = "timeline-events:$ev1",
            occurredAt = now.minusSeconds(3600 * 10), createdAt = now, strength = 3, pinned = false, canRecallProactively = true,
        )
        val foreignMemory = warmMemory.copy(id = "m-foreign", characterId = "other-role")
        val bonus = MemoryAffectAttention.bonus(warmMemory, role, null, null, baseline.valence, valenceMap)
        assertTrue("Expected subtle mood-congruent boost", bonus > 0.0 && bonus <= 0.06)
        assertEquals(0.0, MemoryAffectAttention.bonus(warmMemory, role, null, null, -0.7, valenceMap), 0.0001)
        assertEquals(0.0, MemoryAffectAttention.bonus(foreignMemory, role, null, null, baseline.valence, valenceMap), 0.0001)

        SharedExperienceTimeline.deleteEvent(ev1)
        assertNull(CharacterInnerLifeStore.moodBaseline(role, CharacterInnerLifeStore.snapshot(role), now))
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun prospectiveCueTriggeredThoughtResurfacesOlderHeldThoughtOnMatchingContextAndRespectsLifecycle() {
        start()
        val roleA = "prospective-thought-a"
        val roleB = "prospective-thought-b"
        CharacterInnerLifeStore.clear(roleA)
        CharacterInnerLifeStore.clear(roleB)
        val base = Instant.parse("2026-11-20T12:00:00Z")
        // Older soft wish with an event-based prospective cue.
        CharacterInnerLifeStore.observe(
            roleA, "cue-source-0", "记下一件生活小念头",
            JSONObject().put("thoughts", JSONArray().put(JSONObject()
                .put("thought", "以后想自己学着做一碗辣味夜宵给她尝尝")
                .put("impulse", "先记在心底，等合适时候再提")
                .put("triggerWhen", "聊到晚饭、宵夜或吃辣时"))),
            setOf("user"), base,
        )
        // Push 7 newer unrelated thoughts so the older one leaves the latest-6 window.
        for (i in 1..7) {
            CharacterInnerLifeStore.observe(
                roleA, "newer-source-$i", "日常念头$i",
                JSONObject().put("thoughts", JSONArray().put(JSONObject()
                    .put("thought", "后来顺手想到的普通小事$i"))),
                setOf("user"), base.plusSeconds(i * 3600L),
            )
        }
        val checkAt = base.plusSeconds(10 * 3600L)
        // Unrelated context stays quiet (no clutter).
        assertFalse(CharacterInnerLifeStore.compactContext(roleA, checkAt, query = "明天几点开会")
            .contains("以后想自己学着做一碗辣味夜宵"))
        // Matching focal cue spontaneously resurfaces the older thought in BOTH compact & full contexts.
        val matchingQuery = "今晚好想吃点辣的宵夜啊"
        val compact = CharacterInnerLifeStore.compactContext(roleA, checkAt, query = matchingQuery)
        val full = CharacterInnerLifeStore.context(roleA, checkAt, query = matchingQuery)
        listOf(compact, full).forEach { rendered ->
            assertTrue(rendered.contains("【被眼前情境自然勾起的旧念头"))
            assertTrue(rendered.contains("以后想自己学着做一碗辣味夜宵给她尝尝"))
            assertTrue(rendered.contains("触发情境=聊到晚饭、宵夜或吃辣时"))
        }
        // Strict role isolation.
        assertFalse(CharacterInnerLifeStore.compactContext(roleB, checkAt, query = matchingQuery)
            .contains("以后想自己学着做一碗辣味夜宵"))
        // Resolving via thoughtUpdates retires it from future cue resurfacing.
        CharacterInnerLifeStore.observe(
            roleA, "cue-resolve-1", "已经兑现或放下",
            JSONObject().put("thoughtUpdates", JSONArray().put(JSONObject()
                .put("op", "resolve").put("thought", "以后想自己学着做一碗辣味夜宵给她尝尝"))),
            setOf("user"), checkAt.plusSeconds(60),
        )
        assertFalse(CharacterInnerLifeStore.compactContext(roleA, checkAt.plusSeconds(120), query = matchingQuery)
            .contains("以后想自己学着做一碗辣味夜宵"))
        CharacterInnerLifeStore.clear(roleA)
        CharacterInnerLifeStore.clear(roleB)
    }

    @Test fun sessionGoalLinksToStandingCommitmentAndSurfacesRepeatedTacticStagnation() {
        val context = RuntimeEnvironment.getApplication() as Context
        CharacterInnerLifeStore.initialize(context)
        val role = "motive-commitment-link-a"
        val other = "motive-commitment-link-b"
        CharacterInnerLifeStore.clear(role)
        CharacterInnerLifeStore.clear(other)
        val now = Instant.parse("2026-11-30T16:30:00Z")
        val targetAt = now.plusSeconds(30 * 60L)
        CharacterInnerLifeStore.observe(
            role, "link-ev-1", "今晚推进具体结果目标",
            JSONObject().put("motives", JSONArray().put(JSONObject()
                .put("op", "start")
                .put("aim", "今晚01:00前促成并核实她真正去休息")
                .put("why", "已有长期督促约定，不能只停留在反复嘴上提醒")
                .put("commitmentTaskId", "duty-sleep-1")
                .put("targetAt", targetAt.toString())
                .put("successCondition", "获得本人确认或可靠休眠线索"))),
            setOf("user"), now,
        )
        val stored = CharacterInnerLifeStore.snapshot(role).optJSONArray("motives")!!.getJSONObject(0)
        assertEquals("duty-sleep-1", stored.optString("commitmentTaskId"))
        val briefBefore = CharacterMotiveProgress.brief(stored, now)
        assertTrue(briefBefore.contains("承接长期责任taskId=duty-sleep-1"))
        assertTrue(briefBefore.contains("距期望时刻还有30分钟"))
        assertFalse(briefBefore.contains("近期已以同类方式"))

        // Two repeated attempts with the same action surface factual stagnation without forcing a tool.
        stored.put("outcomes", JSONArray()
            .put(JSONObject().put("id", "r1").put("action", "message").put("success", true).put("summary", "第一次温和提醒"))
            .put(JSONObject().put("id", "r2").put("action", "message").put("success", true).put("summary", "第二次温和提醒")))
        val briefAfter = CharacterMotiveProgress.brief(stored, now.plusSeconds(45 * 60L))
        assertTrue(briefAfter.contains("已过期望时刻15分钟"))
        assertTrue(briefAfter.contains("近期已以同类方式(message)尝试2次"))
        assertFalse(briefAfter.contains("必须锁机"))
        assertEquals(1, CharacterMotiveProgress.linkedToCommitment(listOf(stored), "duty-sleep-1").size)
        assertEquals(0, CharacterMotiveProgress.linkedToCommitment(listOf(stored), "other-duty").size)
        // Role isolation check.
        assertFalse(CharacterInnerLifeStore.compactContext(other, now).contains("duty-sleep-1"))
        // Source deletion clears plan fields including commitmentTaskId.
        assertTrue(CharacterMotiveProgress.invalidatePlanIfSourceDeleted(stored, "link-ev-1"))
        assertFalse(stored.has("commitmentTaskId"))
        CharacterInnerLifeStore.clear(role)
        CharacterInnerLifeStore.clear(other)
    }


    @Test fun concurrentFeelingsHaveIndependentDecayAndShareSourceRetraction() {
        start()
        val role = "inside-test-a"
        val now = Instant.parse("2026-12-03T08:00:00Z")
        fun reaction(feeling: String, cause: String, halfLife: Int) = JSONObject()
            .put("feeling", feeling).put("cause", cause)
            .put("strength", 4).put("halfLifeMinutes", halfLife)
        val emotion = reaction("开心", "她完成学习", 180)
            .put("coexisting", JSONArray()
                .put(reaction("短暂失落", "没来得及分享", 30))
                .put(reaction("持续担心", "她之前休息不好", 1440)))
        val proposal = JSONObject().put("emotion", emotion)
        CharacterInnerLifeStore.observe(role, "parallel-feelings-event", "新的真实交流", proposal, now = now)
        CharacterInnerLifeStore.observe(role, "parallel-feelings-event", "新的真实交流", proposal, now = now)
        val root = CharacterInnerLifeStore.snapshot(role)
        assertEquals("开心", root.getJSONObject("emotion").getString("feeling"))
        assertEquals(2, root.getJSONArray("emotionHistory").length())
        val current = CharacterInnerLifeStore.compactContext(role, now)
        assertTrue(current.contains("开心"))
        assertTrue(current.contains("同一情境的并存感受：短暂失落"))
        assertTrue(current.contains("同一情境的并存感受：持续担心"))
        val after = CharacterInnerLifeStore.concurrentEmotionHistory(root, now.plusSeconds(7200))
        assertEquals(listOf("持续担心"), after.map { it.first.getString("feeling") })
        assertTrue(CharacterInnerLifeStore.concurrentEmotionHistory(root, now.minusSeconds(1)).isEmpty())
        CharacterInnerLifeStore.invalidateEvidence("parallel-feelings-event")
        val retracted = CharacterInnerLifeStore.snapshot(role)
        assertNull(retracted.optJSONObject("emotion"))
        assertTrue(CharacterInnerLifeStore.concurrentEmotionHistory(retracted, now).isEmpty())
    }

}
