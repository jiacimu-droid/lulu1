package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class HistoricalReceiptProjectionTest {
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
}
