package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterDeliberationContextTest {
    private val now = Instant.parse("2026-10-11T12:00:00Z")

    @Test fun exactVoiceReferenceDoesNotMergeAnotherEventOrTruncatedVoice() {
        val thought = "先让她安静休息，想说的话留到下一次见面再慢慢说清楚。".repeat(3)
        val voice = JSONObject().put("evidenceId", "source-one").put("thought", thought)
        val transition = JSONObject().put("at", now.minusSeconds(20).toString())
            .put("evidenceId", "source-one").put("innerThought", thought)
            .put("appraisal", JSONObject().put("responseAim", "留给本人自由选择"))
        val transitions = JSONArray().put(transition)
        val voices = JSONArray().put(voice)
        val before = transitions.toString()
        val references = CharacterDeliberationContext.visibleVoiceReferences(voices, 2)
        val projected = CharacterDeliberationContext.summary(transitions, now, visibleVoices = references)
        assertTrue(projected.contains("同原始事件ID的心声见心声记录"))
        assertTrue(projected.contains("原始事件=source-one"))
        assertTrue(projected.contains("留给本人自由选择"))
        assertFalse(projected.contains(thought))
        assertTrue(CharacterDeliberationContext.summary(transitions, now).contains(thought))
        assertTrue(CharacterDeliberationContext.summary(transitions, now,
            visibleVoices = mapOf("other-source" to thought)).contains(thought))
        assertTrue(CharacterDeliberationContext.summary(transitions, now,
            visibleVoices = CharacterDeliberationContext.visibleVoiceReferences(voices, 2, 10))
            .contains(thought))
        assertEquals(before, transitions.toString())
    }

    @Test fun routineReceiptsDoNotEvictEarlierAuthoredIdeas() {
        val transitions = JSONArray().put(JSONObject().put("at", now.minusSeconds(90).toString())
            .put("evidenceId", "real-book").put("selectedAction", "silent")
            .put("appraisal", JSONObject().put("privateIdeas", JSONArray().put("想试试那本书里的玩法"))))
        repeat(8) { i -> transitions.put(JSONObject().put("at", now.minusSeconds(80L - i).toString())
            .put("selectedAction", "tool").put("reason", "例行操作回执")) }
        val before = transitions.toString()
        val summary = CharacterDeliberationContext.summary(transitions, now)
        assertTrue(summary.contains("想试试那本书里的玩法"))
        assertTrue(summary.contains("原始事件=real-book"))
        assertFalse(summary.contains("例行操作回执"))
        assertEquals(before, transitions.toString())
    }

    @Test fun interpretationAndClarificationSurviveWithoutInventingAnInnerVoice() {
        val appraisals = listOf(
            JSONObject().put("meaning", "她说想安静一会")
                .put("uncertainty", "还不知道她是否想继续这个话题"),
            JSONObject().put("commonGroundUpdate", "她刚澄清只是累了，旧猜测需要修正"),
        )
        val transitions = JSONArray()
        appraisals.forEachIndexed { i, appraisal ->
            transitions.put(JSONObject().put("at", now.minusSeconds(10L - i).toString())
                .put("appraisal", CharacterDeliberationContext.conciseAppraisal(appraisal)))
        }
        val summary = CharacterDeliberationContext.summary(transitions, now)
        assertTrue(summary.contains("当时理解：她说想安静一会"))
        assertTrue(summary.contains("当时未确定"))
        assertTrue(summary.contains("当时修正的语境：她刚澄清"))
        assertFalse(summary.contains("没说出口"))
    }

    @Test fun emptyFutureAndMalformedHistoryDoesNotCreatePsychologicalContext() {
        val transitions = JSONArray().put(JSONObject().put("at", now.toString()).put("reason", "动作记录"))
            .put(JSONObject().put("at", now.plusSeconds(1).toString()).put("innerThought", "未来想法"))
            .put(JSONObject().put("at", "broken").put("innerThought", "时间无效"))
        assertEquals("", CharacterDeliberationContext.summary(transitions, now))
    }

    @Test fun multipleGuessesStayPrivateAndAreCarriedToNextDecision() {
        val appraisal = JSONObject()
            .put("meaning", "电话仍在接通")
            .put("possibleReadings", JSONArray().put("可能正在忙").put("也可能没听清").put("可能只是想安静"))
            .put("tension", "想问一声，又担心打扰")
        val normalized = CharacterDeliberationContext.conciseAppraisal(appraisal)
        assertEquals(3, normalized?.optJSONArray("possibleReadings")?.length())
        val transition = JSONObject()
            .put("at", now.minusSeconds(60).toString())
            .put("selectedAction", "silent")
            .put("appraisal", normalized)
            .put("innerThought", "再听一会儿，别急着下结论")
        val prompt = CharacterDeliberationContext.summary(JSONArray().put(transition), now)
        assertTrue(prompt.contains("可能正在忙"))
        assertTrue(prompt.contains("也可能没听清"))
        assertTrue(prompt.contains("想问一声，又担心打扰"))
        assertTrue(prompt.contains("没说出口"))
        assertTrue(prompt.contains("主观"))
    }

    @Test fun boundedHypothesesCannotGrowWithModelOutput() {
        val guesses = JSONArray().put("A").put("A").put("B").put("C").put("D")
        val normalized = CharacterDeliberationContext.conciseAppraisal(
            JSONObject().put("possibleReadings", guesses))
        assertEquals(2, normalized?.optJSONArray("possibleReadings")?.length())
        assertEquals(5, guesses.length())
    }

    @Test fun changedUncertaintyIsGenuineStateDeltaWithoutInventingAnExternalEvent() {
        val prior = JSONObject().put("causalTransitions", JSONArray().put(JSONObject()
            .put("appraisal", JSONObject().put("possibleReadings", JSONArray().put("也许只是忙碌"))
                .put("tension", "暂时不想打扰"))))
        val changed = PrivateStateDeltaEngine.evaluate(
            previous = prior,
            proposal = null,
            appraisal = JSONObject().put("possibleReadings", JSONArray().put("也许忘了手机还连着"))
                .put("tension", "想提醒一下又有点犹豫"),
            basis = JSONObject().put("focus", "电话仍然安静")
                .put("unsaidWhy", "不想打断对方"),
            thought = "要不要叫一声？",
        )
        assertTrue(changed.appraisalChanged)
        assertTrue(changed.meaningful)
        assertTrue(changed.privateResidue)
    }

    @Test fun oldConflictingThoughtsDoNotRemainAForcedScript() {
        val old = JSONObject()
            .put("at", now.minusSeconds(13L * 3600).toString())
            .put("selectedAction", "silent")
            .put("innerThought", "旧的犹豫")
        assertEquals("", CharacterDeliberationContext.summary(JSONArray().put(old), now))
    }

    @Test fun conflictingPrivateIdeasSurviveAsOneSubjectiveEventWithoutBecomingActions() {
        val impulses = JSONArray().put("想逗她开心").put("又想先好好安慰她").put("想逗她开心")
        val appraisal = JSONObject().put("privateIdeas", impulses)
            .put("tension", "两种心思都在，不知道这会儿哪种更合适")
        val saved = CharacterDeliberationContext.conciseAppraisal(appraisal)!!
        assertEquals(2, saved.getJSONArray("privateIdeas").length())
        val trace = JSONObject().put("at", now.toString())
            .put("selectedAction", "silent")
            .put("appraisal", saved)
        val context = CharacterDeliberationContext.summary(JSONArray().put(trace), now)
        assertTrue(context.contains("想逗她开心"))
        assertTrue(context.contains("好好安慰她"))
        assertTrue(context.contains("只是心理历史"))
        assertEquals(3, impulses.length())
    }

    @Test fun aNarratedInnerVoiceDoesNotSuppressTheConciseAAndBImpulses() {
        val impulses = JSONArray().put("想逗她").put("想哄她")
        val mind = "一开始真想拿这事逗逗她，结果看她情绪不太好，唉，还是先哄哄吧。"
        val summary = CharacterMomentSnapshot.reflection(null,
            appraisal = JSONObject().put("privateIdeas", impulses),
            innerThought = mind)
        assertTrue(summary.contains("想逗她"))
        assertTrue(summary.contains("想哄她"))
        assertFalse(summary.contains("唉，还是先哄哄吧"))
        val noImpulse = CharacterMomentSnapshot.reflection(null,
            appraisal = JSONObject().put("uncertainty", "不知道她在想什么"),
            innerThought = mind)
        assertEquals("", noImpulse)
    }

    @Test fun aNewPrivateIdeaIsARealInnerDeltaEvenWithoutNewEmotionOrSpeech() {
        val previous = JSONObject().put("causalTransitions", JSONArray().put(JSONObject()
            .put("appraisal", JSONObject().put("privateIdeas",
                JSONArray().put("想先逗她开心")))))
        val changed = PrivateStateDeltaEngine.evaluate(previous, null,
            JSONObject().put("privateIdeas", JSONArray()
                .put("想先逗她开心").put("又想认真陪她说说话")),
            null, "")
        assertTrue(changed.appraisalChanged)
        assertTrue(changed.meaningful)
        val unchanged = PrivateStateDeltaEngine.evaluate(previous, null,
            JSONObject().put("privateIdeas", JSONArray().put("想先逗她开心")),
            null, "")
        assertFalse(unchanged.appraisalChanged)
    }
    @Test fun latestAndHistoricalAppraisalsAreDisjoint() {
        val time = java.time.Instant.parse("2026-11-26T12:00:00Z")
        val entries = org.json.JSONArray()
        for (i in 1..4) entries.put(org.json.JSONObject()
            .put("at", time.minusSeconds((5-i).toLong()).toString())
            .put("evidenceId", "event-$i")
            .put("innerThought", "独立心理记录$i"))
        val live = CharacterDeliberationContext.summary(entries, time, maxEntries = 1)
        val old = CharacterDeliberationContext.summary(entries, time, maxEntries = 3, skipNewest = 1)
        assertTrue(live.contains("独立心理记录4"))
        assertFalse(live.contains("独立心理记录3"))
        assertTrue(old.contains("独立心理记录1"))
        assertFalse(old.contains("独立心理记录4"))
    }

}
