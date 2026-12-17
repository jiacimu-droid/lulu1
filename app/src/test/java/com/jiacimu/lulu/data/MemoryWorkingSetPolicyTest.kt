package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import com.jiacimu.lulu.ai.RelayRequestPressurePolicy

class MemoryWorkingSetPolicyTest {
    @Test fun oldReceiptProjectionPreservesEveryResultAndCausalField() {
        val args = org.json.JSONObject().put("mediaMode", "voice").put("text", "起床了吗？")
        val result = org.json.JSONObject().put("success", true).put("status", "pending")
            .put("summary", "已发起来电，尚待接听").put("callNotificationShown", true)
            .put("evidenceId", "result-1")
        val raw = org.json.JSONObject().put("characterId", "role")
            .put("requestId", "call-1").put("tool", "start_call")
            .put("fingerprint", "start_call:$args").put("status", "pending")
            .put("planId", "").put("intentionId", "").put("motiveId", "")
            .put("concernId", "").put("experienceId", "").put("expectedPlanDueAt", "")
            .put("causeEvidenceId", "cause-1").put("causeEvidenceRevision", 2)
            .put("reason", "").put("result", result.toString()).toString()
        val event = SharedTimelineEvent("tool-role-call-1", "role", "实际工具执行", "执行器",
            raw, java.time.Instant.parse("2026-11-03T00:00:00Z"), source = "tool-router",
            evidenceKind = EventEvidenceKind.ToolResult, revision = 4)
        val projection = MemoryEvidenceSelection.historicalReceiptProjection(event)!!
        val json = org.json.JSONObject(projection.substringAfter('】'))
        assertEquals("pending", json.getString("status"))
        assertEquals("已发起来电，尚待接听", json.getJSONObject("result").getString("summary"))
        assertEquals(result.toString(), json.getJSONObject("result").toString())
        assertEquals(args.toString(), json.getJSONObject("args").toString())
        assertEquals("cause-1", json.getString("causeEvidenceId"))
        assertEquals(2, json.getInt("causeEvidenceRevision"))
        assertFalse(json.has("planId"))
        assertEquals(raw, event.content)
        assertNull(MemoryEvidenceSelection.historicalReceiptProjection(event.copy(characterId = "other")))
        assertNull(MemoryEvidenceSelection.historicalReceiptProjection(event.copy(source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)))
        val context = UnifiedMemoryContext(characterId = "role", sourceEvents = listOf(event),
            retrievalFocus = "早上叫醒")
        val budget = PromptContextBudget(26, 2_000, 5_000, 3_800, false, false,
            0, false, workingSetCharacters = 7_000)
        val working = MemoryWorkingSet.assemble(context, emptyList(), emptyList(), budget, "")
        assertTrue(working.selected.contains("event:tool-role-call-1@4:receipt-projection"))
        assertTrue(working.sections.values.joinToString("\n").contains("尚待接听"))
        assertTrue(working.sections.values.joinToString("\n").contains("eventId=tool-role-call-1@4"))
        val historical = MemoryWorkingSet.assemble(context.copy(retrievalFocus = "上次怎么叫醒的？"),
            emptyList(), emptyList(), budget, "")
        assertFalse(historical.selected.any { it.endsWith(":receipt-projection") })
    }

    @Test fun actualInjectionAuditFollowsFinalRelayPayloadNotBudgetCandidates() {
        val label = MemoryWorkingSet.SUMMARY
        val rows = (1..24).map { index ->
            MemoryPromptCandidate("memory:test-$index", label,
                "- [原始来源] memoryId=test-$index " + "日常经历".repeat(75),
                500 - index, payload = "source-$index", sources = setOf("event-$index"))
        }
        val working = MemoryWorkingSetPolicy.select(rows, 30_000)
        val originalSections = working.sections.toList()
        assertEquals(24, working.selected.size)
        assertEquals(working.selected,
            MemoryWorkingSetPolicy.actuallyInjectedIds(working, originalSections))
        // The transport keeps complete lines but drops the later summaries.
        // The diagnostics must not keep claiming every selected ID was sent.
        val reducedSections = RelayRequestPressurePolicy.compactSectionPairs(originalSections)
        val injected = MemoryWorkingSetPolicy.actuallyInjectedIds(working, reducedSections)
        assertTrue(injected.isNotEmpty())
        assertTrue(injected.size < working.selected.size)
        assertTrue("memory:test-1" in injected)
        assertFalse("memory:test-24" in injected)
        assertTrue(injected.all { id ->
            val (section, snippet) = working.selectedFragments.getValue(id)
            reducedSections.any { it.first == section && it.second.contains(snippet) }
        })
        assertTrue(MemoryWorkingSetPolicy.actuallyInjectedIds(working, emptyList()).isEmpty())
    }

    @Test fun zeroEvidenceLimitCannotBorrowSpareQuotaButPositiveLimitsRemainSoft() {
        val evidence = MemoryPromptCandidate("event:source", MemoryWorkingSet.EVIDENCE,
            "来源证据：只有本人答应以后才能发消息", 950, sources = setOf("source"),
            originalEvidence = true)
        val recalled = MemoryPromptCandidate("memory:source", MemoryWorkingSet.SUMMARY,
            "记忆：只有答应后才可以发消息", 650, sources = setOf("source"),
            derivedSummary = true)
        val disabled = MemoryWorkingSetPolicy.select(listOf(evidence, recalled), 4_000,
            sectionLimits = mapOf(MemoryWorkingSet.EVIDENCE to 0,
                MemoryWorkingSet.SUMMARY to 1_000),
            borrowUnusedSectionBudget = true)
        assertEquals(listOf("memory:source"), disabled.selected)
        assertEquals("类别上下文字数预算", disabled.omitted["event:source"])
        assertFalse(disabled.sections.containsKey(MemoryWorkingSet.EVIDENCE))

        val allowed = MemoryWorkingSetPolicy.select(listOf(evidence, recalled), 4_000,
            sectionLimits = mapOf(MemoryWorkingSet.EVIDENCE to 1,
                MemoryWorkingSet.SUMMARY to 1_000),
            borrowUnusedSectionBudget = true)
        // The soft-cap borrow happens after the first-pass summary; this test
        // checks eligibility, not a retroactive deduplication of earlier rows.
        assertTrue("event:source" in allowed.selected)
        assertTrue(allowed.usedCharacters <= allowed.budget)
    }

    @Test fun longMiddleConditionIsInjectedAsSourcedRangeInsteadOfHeadTailPreview() {
        val original = "开头".repeat(600) + "没说完".repeat(350) +
            "只有用户确认后才能执行，未确认绝对不要发送" + "结尾".repeat(750)
        val event = SharedTimelineEvent("source-100", "owner", "私聊", "用户", original,
            java.time.Instant.parse("2026-11-03T00:00:00Z"), revision = 4,
            evidenceKind = EventEvidenceKind.UserStatement)
        val context = UnifiedMemoryContext(characterId = "owner", sourceEvents = listOf(event),
            retrievalFocus = "用户确认后才能执行")
        val budget = PromptContextBudget(26, 2_000, 5_000, 3_800, false, false,
            0, false, workingSetCharacters = 7_000)
        val selection = MemoryWorkingSet.assemble(context, emptyList(), emptyList(), budget, "")
        val text = selection.sections.values.joinToString("\n")
        assertTrue(text.contains("只有用户确认后才能执行，未确认绝对不要发送"))
        assertTrue(text.contains("eventId=source-100@4"))
        assertTrue(text.contains("原文片段字符"))
        assertTrue(selection.selected.any { it.startsWith("event:source-100@4:") })
        assertTrue(selection.usedCharacters <= selection.budget)
        val changed = event.copy(revision = 5,
            content = original.replace("只有用户确认后才能执行，未确认绝对不要发送",
                "用户已确认周五执行"))
        val updated = MemoryWorkingSet.assemble(
            context.copy(sourceEvents = listOf(changed), retrievalFocus = "周五执行"),
            emptyList(), emptyList(), budget, "")
        val updatedText = updated.sections.values.joinToString("\n")
        assertTrue(updatedText.contains("用户已确认周五执行"))
        assertFalse(updatedText.contains("未确认绝对不要发送"))
        assertTrue(updatedText.contains("eventId=source-100@5"))
        val tightBudget = budget.copy(evidenceCharacters = 1_600, workingSetCharacters = 2_000)
        val underPressure = MemoryWorkingSet.assemble(context, emptyList(), emptyList(),
            tightBudget, "")
        val visible = underPressure.sections.values.joinToString("\n")
        assertTrue(visible.contains("只有用户确认后才能执行，未确认绝对不要发送"))
        assertTrue(underPressure.omitted.keys.any { it.startsWith("event:source-100@4:") })
        assertTrue(underPressure.usedCharacters <= tightBudget.workingSetCharacters)
        val deletedSource = MemoryWorkingSet.assemble(
            context.copy(sourceEvents = emptyList()), emptyList(), emptyList(), budget, "")
        assertFalse(deletedSource.sections.values.joinToString("\n").contains("source-100"))
        val otherRole = MemoryWorkingSet.assemble(
            context.copy(sourceEvents = listOf(event.copy(characterId = "stranger"))),
            emptyList(), emptyList(), budget, "")
        assertFalse(otherRole.sections.values.joinToString("\n").contains("source-100"))
    }

    @Test fun budgetCannotSeparateAnOldInterpretationFromItsTimeAndUncertainty() {
        val old = "【过去的主观判断｜不代表此刻事实】\n" +
            "曾经猜测她不希望被联系。\n" +
            "当时只有猜测，后来明确表示希望我主动；这个限定不能丢失。".repeat(40)
        val current = "【当前仍有效的约定】\n本人已接受跟进，结果尚未核实。"
        val rows = MemoryWorkingSetPolicy.auxiliaryCandidates(listOf("连续性" to "$old\n$current"))
        val result = MemoryWorkingSetPolicy.select(rows, 160)
        val delivered = result.sections.values.joinToString("\n\n")
        assertFalse(delivered.contains("曾经猜测"))
        assertFalse(delivered.contains("过去的主观判断"))
        assertTrue(delivered.contains(current))
        assertEquals(1, result.selected.size)
        assertEquals(1, result.omitted.size)
        assertTrue(result.usedCharacters <= result.budget)
    }

    @Test fun identicalWordsUnderDifferentAuthorityRemainDistinctCompleteBlocks() {
        val text = "【曾经的推测】\n她在休息\n" +
            "【对方本轮亲口说的话】\n她在休息"
        val rows = MemoryWorkingSetPolicy.auxiliaryCandidates(listOf("本人的上下文" to text))
        val result = MemoryWorkingSetPolicy.select(rows, 1000)
        assertEquals(2, result.selected.size)
        val delivered = result.sections.values.single()
        assertTrue(delivered.contains("【曾经的推测】\n她在休息"))
        assertTrue(delivered.contains("【对方本轮亲口说的话】\n她在休息"))
    }

    @Test fun conditionsAndNegationsStayWithTheStateAcrossBlankLinesAndCategoryLimits() {
        val state = "【本轮立场】\n愿意先等她洗澡。\n\n但没有取消跟进，后续时间由本人选择。"
        val rows = MemoryWorkingSetPolicy.auxiliaryCandidates(listOf("当前状态" to state))
        val complete = MemoryWorkingSetPolicy.select(rows, 1000)
        assertTrue(complete.sections.values.single().contains(state))
        val omitted = MemoryWorkingSetPolicy.select(rows, 1000,
            sectionLimits = mapOf("当前状态" to 25))
        assertTrue(omitted.sections.isEmpty())
        assertEquals(1, omitted.omitted.size)
        val plain = "无标题的完整状态\n除非新证据改变，否则保持原意。"
        assertEquals(plain, MemoryWorkingSetPolicy.auxiliaryCandidates(listOf("状态" to plain)).single().text)
    }

    @Test fun latestCorrectionWinsUnderPressureAndTheEntireRenderedViewFits() {
        val old = MemoryPromptCandidate("old", "往事", "旧计划".repeat(50), 20)
        val correction = MemoryPromptCandidate("new", "原话", "计划已经更正，明天上午十点出发", 100)
        val result = MemoryWorkingSetPolicy.select(listOf(old, correction), 100, protectedCharacters = 25)
        assertEquals(listOf("new"), result.selected)
        assertTrue(result.omitted.containsKey("old"))
        assertEquals(result.usedCharacters, result.sections.values.joinToString("\n\n").length)
        assertTrue(result.usedCharacters + result.protectedCharacters <= result.budget)
    }

    @Test fun originalEvidenceReplacesItsSummaryButKeepsTheCharactersSubjectiveConcern() {
        val rows = listOf(
            MemoryPromptCandidate("raw", "原话", "用户：周末有考试", 100, sources = setOf("event"), originalEvidence = true),
            MemoryPromptCandidate("summary", "往事", "用户周末考试", 50, sources = setOf("event"), derivedSummary = true),
            MemoryPromptCandidate("concern", "挂心", "我担心她又熬夜复习，想晚点问问她", 40, sources = setOf("event")),
        )
        val result = MemoryWorkingSetPolicy.select(rows, 1_000)
        assertEquals(listOf("raw", "concern"), result.selected)
        assertTrue(result.omitted["summary"]!!.contains("原文"))
    }

    @Test fun oppositePreferencesAreNotTextualDuplicatesAndOneFactCannotCoverAnother() {
        val rows = listOf(
            MemoryPromptCandidate("like", "偏好", "用户喜欢咖啡", 100, sources = setOf("same-event"), derivedSummary = true),
            MemoryPromptCandidate("dislike", "偏好", "用户不喜欢咖啡", 90, sources = setOf("same-event"), derivedSummary = true),
        )
        assertEquals(2, MemoryWorkingSetPolicy.select(rows, 1_000).selected.size)
    }

    @Test fun largeArchiveRemainsBoundedAndProtectedOverflowIsExplicit() {
        val rows = (1..2_000).map { MemoryPromptCandidate("record:$it", "往事", "$it：" + "经历".repeat(100), 10) }
        val bounded = MemoryWorkingSetPolicy.select(rows, 2_000, 200)
        assertTrue(bounded.usedCharacters + bounded.protectedCharacters <= 2_000)
        assertTrue(bounded.omitted.size > 1_900)
        val overflow = MemoryWorkingSetPolicy.select(rows, 100, 300)
        assertTrue(overflow.selected.isEmpty())
        assertEquals(300, overflow.protectedCharacters)
    }

    @Test fun sameWordsFromDistinctOriginalEventsMustKeepSeparateProvenance() {
        val words = "明天再联系"
        val rows = listOf(
            MemoryPromptCandidate("first", "原始证据", "用户在周一说：$words",
                100, payload = words, sources = setOf("user-monday"), originalEvidence = true),
            MemoryPromptCandidate("second", "原始证据", "角色在周二说：$words",
                90, payload = words, sources = setOf("character-tuesday"), originalEvidence = true),
            MemoryPromptCandidate("duplicate", "原始证据", "同源重复：$words",
                80, payload = words, sources = setOf("user-monday"), originalEvidence = true),
            MemoryPromptCandidate("summary", "往事", "周一用户曾说：$words",
                70, payload = "提取的结论", sources = setOf("user-monday"), derivedSummary = true),
        )
        val result = MemoryWorkingSetPolicy.select(rows, 2_000)
        assertEquals(listOf("first", "second"), result.selected)
        assertTrue(result.omitted.containsKey("duplicate"))
        assertTrue(result.omitted.containsKey("summary"))
        assertTrue(result.sections.values.single().contains("用户在周一说"))
        assertTrue(result.sections.values.single().contains("角色在周二说"))
    }

    @Test fun fullLifeCanBorrowUnusedCategoryCapacityWithoutDroppingCurrentState() {
        val state = MemoryPromptCandidate("live-state", "当前状态",
            "【现在】真实收到的新消息，需要先回应与核查。", 950)
        val evidence = MemoryPromptCandidate("live-evidence", "原始证据",
            "用户明确说：不要把暂时沉默当作同意。", 850,
            sources = setOf("raw-source"), originalEvidence = true)
        val older = (1..18).map { index ->
            MemoryPromptCandidate("memory:$index", "往事",
                "第$index 条已核实的不同经历：" + "过去的真实经历".repeat(30), 650 - index,
                sources = setOf("old-$index"))
        }
        val rows = listOf(state, evidence) + older
        val limits = mapOf("往事" to 900, "原始证据" to 1_000)
        val firstPass = MemoryWorkingSetPolicy.select(rows, 4_800,
            protectedCharacters = 500, sectionLimits = limits)
        val flexible = MemoryWorkingSetPolicy.select(rows, 4_800,
            protectedCharacters = 500, sectionLimits = limits,
            borrowUnusedSectionBudget = true)
        assertEquals("live-state", flexible.selected.first())
        assertTrue("live-evidence" in flexible.selected)
        assertTrue(flexible.sections.values.any { it.contains("不要把暂时沉默当作同意") })
        assertTrue(flexible.selected.size > firstPass.selected.size)
        assertTrue(flexible.usedCharacters > firstPass.usedCharacters)
        assertTrue(flexible.usedCharacters + flexible.protectedCharacters <= flexible.budget)
        assertFalse(flexible.omitted.containsKey("live-evidence"))
        // Borrowing is opt-in: specialized compact callers retain their quotas.
        assertTrue(firstPass.selected.size < flexible.selected.size)
    }

    @Test fun categoryQuotaCannotConsumeOtherCategoriesAndExactDuplicatesAreReported() {
        val rows = listOf(
            MemoryPromptCandidate("huge", "日记", "一".repeat(300), 100),
            MemoryPromptCandidate("small", "往事", "确切事实", 50),
            MemoryPromptCandidate("copy", "收藏", "确切事实", 40),
        )
        val result = MemoryWorkingSetPolicy.select(rows, 2_000, sectionLimits = mapOf("日记" to 100))
        assertEquals(listOf("small"), result.selected)
        assertTrue(result.omitted.containsKey("huge"))
        assertTrue(result.omitted.containsKey("copy"))
    }
    @Test fun ordinaryEvidenceCannotBorrowButOtherMemoryCan() {
        val evidence = MemoryPromptCandidate("raw", "证据", "原始历史".repeat(40), 900)
        val summary = MemoryPromptCandidate("memory", "回忆", "相关记忆".repeat(30), 800)
        val result = MemoryWorkingSetPolicy.select(listOf(evidence, summary), 1000,
            sectionLimits = mapOf("证据" to 80, "回忆" to 80),
            borrowUnusedSectionBudget = true, nonBorrowableSections = setOf("证据"))
        assertFalse(result.selected.contains("raw"))
        assertTrue(result.selected.contains("memory"))
    }

    @Test fun chronologicalWireOrderDoesNotChangePriorityBudgetOrSelection() {
        val oldest = java.time.Instant.parse("2026-11-01T00:00:00Z")
        val latest = oldest.plusSeconds(500)
        val candidates = listOf(
            MemoryPromptCandidate("recent", "证据", "较近原话", 1000, occurredAt = latest),
            MemoryPromptCandidate("older", "证据", "较早原话", 990, occurredAt = oldest),
            MemoryPromptCandidate("long", "证据", "无关".repeat(100), 20, occurredAt = oldest),
        )
        val normal = MemoryWorkingSetPolicy.select(candidates, 30)
        val ordered = MemoryWorkingSetPolicy.select(candidates, 30, chronologicalOutput = true)
        org.junit.Assert.assertEquals(normal.selected, ordered.selected)
        org.junit.Assert.assertEquals(normal.omitted, ordered.omitted)
        org.junit.Assert.assertEquals(normal.usedCharacters, ordered.usedCharacters)
        org.junit.Assert.assertEquals("证据\n较早原话\n较近原话", ordered.sections["证据"])
    }
}
