package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GrowthReflectionInputTest {
    private val start = Instant.parse("2026-11-01T08:00:00Z")
    private fun event(index: Int, kind: EventEvidenceKind, dayOffset: Long = 0L,
        source: String = "message", channel: String = "私聊"): SharedTimelineEvent =
        SharedTimelineEvent("growth-source-$index", "growth-role",
            channel, "实际来源", "真实经历片段$index", start.plusSeconds(dayOffset),
            source = source, evidenceKind = kind)

    @Test fun fastPrivateBubblesCannotTriggerAnIndependentPaidGrowthReview() {
        val bursts = (0 until 12).map { event(it, EventEvidenceKind.UserStatement,
            dayOffset = it * 10L) }
        assertFalse(GrowthReflectionInput.shouldConsolidate(bursts))
        assertFalse(GrowthReflectionInput.shouldConsolidate(
            listOf(event(1, EventEvidenceKind.UserStatement))))
        assertFalse(GrowthReflectionInput.shouldConsolidate(
            (0 until 20).map { event(it, EventEvidenceKind.Observation,
                source = "online-awareness") }))
    }

    @Test fun independentExperiencesAcrossDaysOrLongRealActionsCanConsolidate() {
        val multiDay = (0 until 7).map {
            event(it, EventEvidenceKind.UserStatement, it * 24L * 3600)
        }
        assertTrue(GrowthReflectionInput.shouldConsolidate(multiDay))
        val ongoing = (0 until 7).map {
            event(it, EventEvidenceKind.ToolResult, it * 10L)
        }
        assertTrue(GrowthReflectionInput.shouldConsolidate(ongoing))
    }

    @Test fun growthInputIsBalancedAndNeverResendsTheEntireChronicle() {
        val owner = (0 until 50).map {
            event(it, EventEvidenceKind.UserStatement, it * 86_400L)
        }
        val tools = (50 until 80).map {
            event(it, EventEvidenceKind.ToolResult, it * 86_400L,
                source = "tool-router", channel = "工具回执")
        }
        val observation = (80 until 100).map {
            event(it, EventEvidenceKind.Observation, it * 86_400L,
                source = "digital-world", channel = "数字世界")
        }
        val source = owner + tools + observation
        val selected = GrowthReflectionInput.select(source)
        assertTrue(selected.isNotEmpty())
        assertTrue(selected.size < source.size / 2)
        assertEquals(selected.size, selected.map { it.id }.distinct().size)
        assertTrue(selected.any { it.evidenceKind == EventEvidenceKind.UserStatement })
        assertTrue(selected.any { it.evidenceKind == EventEvidenceKind.ToolResult })
        assertTrue(selected.any { it.evidenceKind == EventEvidenceKind.Observation })
        assertTrue(GrowthReflectionInput.evidenceText(selected).length < 20_000)
    }

    @Test fun naturalRelationshipFeedbackSurvivesLaterOrdinaryChatWithoutRatings() {
        val feedback = event(0, EventEvidenceKind.UserStatement)
            .copy(content = "你说话太官方，我不喜欢这种说话")
        val newer = (1..40).map { event(it, EventEvidenceKind.UserStatement, it * 60L) }
        val selected = GrowthReflectionInput.select(listOf(feedback) + newer)
        assertTrue(selected.any { it.id == feedback.id })
        assertTrue(selected.any { it.id == newer.last().id })
        assertFalse(selected.any { it.source == "persona-feedback" })
        assertTrue(GrowthReflectionInput.evidenceText(selected).contains(feedback.content))
    }

    @Test fun personaIsNeverChangedWhenSelectingACompactWorkingCopy() {
        val persona = "不变的核心人设；" + "本人长期稳定价值观".repeat(1_200) +
            "末尾真实人格约束"
        val compact = GrowthReflectionInput.personaBrief(persona)
        assertTrue(compact.length < persona.length)
        assertTrue(compact.length < 6_500)
        assertTrue(compact.startsWith("不变的核心人设"))
        assertTrue(compact.endsWith("末尾真实人格约束"))
        val short = "原本人设"
        assertEquals(short, GrowthReflectionInput.personaBrief(short))
    }
    @Test fun privateSelfCorrectionParticipatesOnlyWithItsRealSelectedEvidence() {
        val source = event(90, EventEvidenceKind.ToolResult,
            source = "actual-wake-call", channel = "工具回执")
        val other = event(91, EventEvidenceKind.UserStatement)
        val mind = JSONObject()
            .put("causalTransitions", JSONArray()
                .put(JSONObject()
                    .put("evidenceId", source.id)
                    .put("at", source.occurredAt.plusSeconds(30).toString())
                    .put("stateDelta", JSONObject()
                        .put("selfCorrection", "下次来电和本机闹钟双重保障"))
                    .put("innerThought", "要先检查真实拨号记录")))
            .put("innerVoices", JSONArray()
                .put(JSONObject()
                    .put("evidenceId", source.id)
                    .put("occurredAt", source.occurredAt.plusSeconds(31).toString())
                    .put("thought", "通知不等于醒来"))
                .put(JSONObject()
                    .put("evidenceId", "missing-evidence")
                    .put("occurredAt", source.occurredAt.toString())
                    .put("thought", "伪造的成功经验")))
        val reflection = GrowthReflectionInput.subjectiveEvidenceText(listOf(source, other), mind)
        assertTrue(reflection.contains(source.id))
        assertTrue(reflection.contains("来电和本机闹钟双重保障"))
        assertTrue(reflection.contains("先检查真实拨号记录"))
        assertTrue(reflection.contains("通知不等于醒来"))
        assertFalse(reflection.contains("伪造的成功经验"))
        assertEquals("", GrowthReflectionInput.subjectiveEvidenceText(listOf(other), mind))
        assertEquals("", GrowthReflectionInput.subjectiveEvidenceText(emptyList(), mind))
    }

    @Test fun growthReflectionDoesNotAcceptPrivateClaimsFromFutureOrBeforeSource() {
        val source = event(92, EventEvidenceKind.ToolResult)
        val mind = JSONObject().put("innerVoices", JSONArray()
            .put(JSONObject().put("evidenceId", source.id)
                .put("occurredAt", source.occurredAt.minusSeconds(3_600).toString())
                .put("thought", "未见证的回顾"))
            .put(JSONObject().put("evidenceId", source.id)
                .put("occurredAt", Instant.now().plusSeconds(3_600).toString())
                .put("thought", "来自未来的判断")))
        assertEquals("", GrowthReflectionInput.subjectiveEvidenceText(listOf(source), mind))
    }

}
