package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.RelayRequestPressurePolicy
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class RankedEvidencePressureTest {
    private val now = Instant.parse("2026-11-03T09:00:00Z")
    private val focus = "昨晚的青梅"
    private val cue = SharedTimelineEvent("cue", "actor", "电话", "用户",
        "青梅只买过一次。\n不是每天都想吃。", Instant.parse("2026-11-02T21:00:00Z"),
        sessionId = "call", source = "message", revision = 4,
        evidenceKind = EventEvidenceKind.UserStatement)
    private val budget = PromptContextBudget(26, 2_000, 10_000, 3_800, false, false,
        0, true, workingSetCharacters = 15_000)

    private fun neighbor(i: Int) = cue.copy(id = "n$i", channel = "私聊",
        content = "片段$i\n" + "无关".repeat(352) +
            "\n- [引用] [对话] [UserStatement] eventId=quoted@1 引文$i\n条件$i",
        occurredAt = cue.occurredAt.plusSeconds(i.toLong()))

    private fun episode(chronological: Boolean = true): MemoryWorkingSelection {
        val otherDay = cue.copy(id = "old", occurredAt = cue.occurredAt.minusSeconds(86_400))
        val live = listOf(cue, otherDay) + (-3..3).filter { it != 0 }.map(::neighbor)
        val hits = RawTimelineMemoryRecall.find(focus, live, now = now, zone = ZoneOffset.UTC)
        assertEquals(listOf(cue), hits)
        val episode = NarrativeEvidenceChain.expand(hits, live, now = now)
        assertEquals(7, episode.size)
        return MemoryWorkingSet.assemble(UnifiedMemoryContext(characterId = "actor",
            sourceEvents = episode, retrievalFocus = focus), emptyList(), emptyList(), budget, "",
            chronologicalOutput = chronological)
    }

    // The gateway substitutes ranked sections only for the pressure projection.
    private fun ranked(w: MemoryWorkingSelection) = w.sections.map { (label, text) ->
        label to (w.rankedSectionOverrides[label] ?: text)
    }

    private fun relay(w: MemoryWorkingSelection) =
        RelayRequestPressurePolicy.compactSectionPairs(ranked(w), MemoryWorkingSet.rankedEvidence(w))

    private fun acp(w: MemoryWorkingSelection, other: Int) =
        RelayRequestPressurePolicy.compactForLocalAcp(ranked(w), other,
            rankedEvidence = MemoryWorkingSet.rankedEvidence(w))

    private fun assertWholePrefix(w: MemoryWorkingSelection, wire: List<Pair<String, String>>, cap: Int) {
        val key = MemoryWorkingSet.EVIDENCE
        val original = ranked(w).toMap().getValue(key)
        val sent = wire.toMap().getValue(key)
        assertTrue(original.length > cap && sent.length <= cap)
        assertTrue(sent.toByteArray().size < original.toByteArray().size)
        val actual = MemoryWorkingSetPolicy.actuallyInjectedIds(w, wire)
            .filter { it.startsWith("event:") }
        assertTrue("ranked cue absent: $actual", "event:cue" in actual)
        assertTrue(sent.contains("[${memoryLocalTime(cue.occurredAt)}] [电话] [UserStatement] eventId=cue@4"))
        assertTrue(sent.contains(cue.content))
        val ids = w.selected.filter { it.startsWith("event:") }
        assertEquals(ids.take(actual.size), actual)
        assertTrue(actual.size in 2 until ids.size)
        val intact = actual.joinToString("\n", prefix = "$key\n") { w.selectedFragments.getValue(it).second }
        assertEquals(intact, sent.substringBeforeLast("\n"))
        assertTrue(sent.substringAfterLast("\n").contains("原始记录仍在手机"))
    }

    @Test fun relayKeepsRankedCallSourceNotChronologicalTailOrDetachedLines() {
        val w = episode()
        assertTrue(w.rankedSectionOverrides.containsKey(MemoryWorkingSet.EVIDENCE))
        assertWholePrefix(w, relay(w), 3_000)
    }

    @Test fun localAcpFirstAndRepeatedTrimKeepWholeSourcesWithOrWithoutCacheOrdering() {
        for (chronological in listOf(false, true)) {
            val w = episode(chronological)
            assertEquals(ranked(w), acp(w, 0))
            val first = acp(w, 175_500)
            assertWholePrefix(w, first, 4_500)
            assertTrue(first.toMap().getValue(MemoryWorkingSet.EVIDENCE).length > 3_000)
            assertWholePrefix(w, acp(w, 189_990), 3_000)
        }
    }

    @Test fun boundedUnrankedRecallKeepsOneLiteralHitBeforeUnrelatedAuxiliary() {
        val context = UnifiedMemoryContext(characterId = "actor",
            sourceEvents = listOf(neighbor(1).copy(content = "随口聊过别的东西。"), cue),
            retrievalFocus = focus)
        val aux = listOf("已读材料与可修订的理解" to ("【过去的理解】\n" + "摘要".repeat(130)))
        val tight = budget.copy(workingSetCharacters = 525)
        val w = MemoryWorkingSet.assemble(context, emptyList(), aux, tight, "")
        assertTrue("selected=${w.selected}", "event:cue" in w.selected)
        assertTrue("recall-use-guidance" in w.selected)
        assertTrue(w.usedCharacters <= tight.workingSetCharacters)
        assertTrue(w.sections.getValue(MemoryWorkingSet.EVIDENCE).contains(cue.content))
        assertFalse(w.sections.containsKey("已读材料与可修订的理解"))
    }

    @Test fun equalScoresKeepInputOrderAndNoSourceCanBypassSelection() {
        val tie = cue.copy(id = "tie")
        val context = UnifiedMemoryContext(characterId = "actor", retrievalFocus = focus,
            sourceEvents = listOf(tie, cue, cue.copy(characterId = "other", id = "foreign")))
        val w = MemoryWorkingSet.assemble(context, emptyList(), emptyList(), budget, "")
        assertEquals(listOf("event:tie", "event:cue"), w.selected.filter { it.startsWith("event:") })
        for (tiny in listOf(budget.copy(workingSetCharacters = 1), budget.copy(evidenceCharacters = 0))) {
            val disabled = MemoryWorkingSet.assemble(context, emptyList(), emptyList(), tiny, "")
            assertFalse(disabled.sections.containsKey(MemoryWorkingSet.EVIDENCE))
        }
        val revised = cue.copy(revision = 5, content = "后来的更正")
        for (live in listOf(emptyList(), listOf(revised))) {
            val stillValid = NarrativeEvidenceChain.expand(listOf(cue), live, now = now)
            val rebuilt = MemoryWorkingSet.assemble(context.copy(sourceEvents = stillValid),
                emptyList(), emptyList(), budget, "")
            assertFalse(relay(rebuilt).any { cue.content in it.second })
        }
        val fixed = MemoryWorkingSet.assemble(context.copy(sourceEvents = listOf(revised)),
            emptyList(), emptyList(), budget, "")
        val current = relay(fixed).toMap().getValue(MemoryWorkingSet.EVIDENCE)
        assertTrue("eventId=cue@5" in current && revised.content in current && cue.content !in current)
    }

    @Test fun phoneInstructionRetryStillUsesCompleteRankedSources() {
        val w = episode()
        val sections = ranked(w) + ("本轮任务指令" to "通话协议".repeat(4_000))
        val wire = RelayRequestPressurePolicy.compactPhoneForLocalAcp(
            sections, 180_000, MemoryWorkingSet.rankedEvidence(w)) { "电话协议" }
        assertEquals("电话协议", wire.toMap().getValue("本轮任务指令"))
        assertWholePrefix(w, wire, 3_000)
    }

    @Test fun legacyUnrankedEvidenceStillKeepsItsLatestSuffixOnBothTransports() {
        val key = MemoryWorkingSet.EVIDENCE
        val old = listOf(key to ("- eventId=first 旧事\n" + "- 不同记录\n".repeat(1_000) +
            "- eventId=last 新事"))
        val policy = RelayRequestPressurePolicy
        listOf(policy.compactSectionPairs(old), policy.compactForLocalAcp(old, 189_990))
            .forEach { reduced ->
                val text = reduced.toMap().getValue(key)
                assertTrue(text.endsWith("- eventId=last 新事"))
                assertFalse(text.contains("eventId=first"))
                assertTrue(text.length <= 3_000)
            }
    }

    @Test fun staleFragmentsNeverRestoreMissingEvidenceOrSplitAChangedCondition() {
        val w = episode()
        for (addition in listOf("，后面还有更正。", "\n后面还有更正。")) {
            val amended = ranked(w).map { (label, text) ->
                label to text.replace(cue.content, cue.content + addition)
            }
            val wire = RelayRequestPressurePolicy.compactSectionPairs(amended,
                MemoryWorkingSet.rankedEvidence(w))
            val text = wire.toMap().getValue(MemoryWorkingSet.EVIDENCE)
            assertFalse(text.contains(cue.content))
            assertFalse(text.contains("eventId=cue"))
            assertTrue(text.contains("原始记录仍在手机"))
        }
    }

    @Test fun eightThousandCharacterWindowStillDeliversLiteralRawHitBehindSummarySources() {
        val viaSummary = (1..13).map { neighbor(it).copy(sessionId = "") }
        val source = cue.copy(content = cue.content + "\n" + "当时的其他对话。".repeat(60))
        val live = viaSummary + source
        val hits = RawTimelineMemoryRecall.find("青梅", live, now = now, zone = ZoneOffset.UTC)
        assertEquals(listOf(source), hits)
        // Ordinary (non-date) requests can receive summary provenance before raw hits.
        val sources = NarrativeEvidenceChain.expand(viaSummary + hits, live, limit = 16, now = now)
        assertEquals(source, sources.last())
        val normal = budget.copy(precise = false, evidenceCharacters = 4_500,
            workingSetCharacters = 8_000)
        val w = MemoryWorkingSet.assemble(UnifiedMemoryContext(characterId = "actor",
            sourceEvents = sources, retrievalFocus = "青梅"), emptyList(), emptyList(), normal, "")
        assertTrue("selected=${w.selected}", "event:cue" in w.selected)
        assertTrue(w.usedCharacters in 6_000..8_000)
        assertTrue(w.sections.getValue(MemoryWorkingSet.EVIDENCE).contains(source.content))
        assertWholePrefix(w, relay(w), 3_000)
        assertWholePrefix(w, acp(w, 189_990), 3_000)
    }
}
