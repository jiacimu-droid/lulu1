package com.jiacimu.lulu.system

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Exercise Android’s real JSONObject implementation, not the JVM Android stub.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LuluPhoneBatchTest {
    private fun step(action: String) = JSONObject()
        .put("action", action).put("requireText", "搜索")
    private fun batch(vararg steps: JSONObject) = JSONObject()
        .put("decision", "batch").put("steps", JSONArray(steps.toList()))
    private fun page() = JSONObject()
        .put("mode", LuluBackgroundPhoneArgumentPolicy.INDEPENDENT_MODE)
        .put("packageName", "com.tencent.mm").put("targetWindowVerified", true)
        .put("screenSnapshotId", "real-token").put("visibleText", "微信 搜索")
        .put("success", true).put("status", "observed")

    @Test fun acceptsMixedSemanticPlan() {
        val plan = batch(
            step("navigate").put("navigationLabels", JSONArray(listOf("搜索"))),
            step("search").put("text", "联系人"),
            step("observe").put("expectedText", "结果"))
        assertEquals(3, LuluBackgroundPhoneContinuation.parseBatch(plan)?.size)
    }

    @Test fun rejectsRawCoordinatesAndOutwardOperations() {
        val read = step("observe").put("expectedText", "结果")
        assertNull(LuluBackgroundPhoneContinuation.parseBatch(batch(read, step("send_chat_message"))))
        assertNull(LuluBackgroundPhoneContinuation.parseBatch(batch(read, step("search")
            .put("text", "关键词").put("x", 100))))
        assertNull(LuluBackgroundPhoneContinuation.parseBatch(batch(read, step("observe")
            .put("expectedText", "结果").put("sendToChat", true))))
        assertNull(LuluBackgroundPhoneContinuation.parseBatch(batch(read)))
    }

    @Test fun pagePrerequisiteRejectsWrongAppOldReceiptOrMissingText() {
        assertTrue(LuluBackgroundPhoneContinuation.batchPageReady(page(), "com.tencent.mm", "搜索"))
        assertFalse(LuluBackgroundPhoneContinuation.batchPageReady(page(), "com.other", "搜索"))
        assertFalse(LuluBackgroundPhoneContinuation.batchPageReady(page(), "com.tencent.mm", "未出现"))
        assertFalse(LuluBackgroundPhoneContinuation.batchPageReady(
            page().put("replayedHistoricalReceipt", true), "com.tencent.mm", "搜索"))
        assertFalse(LuluBackgroundPhoneContinuation.batchPageReady(
            page().put("needsHuman", true), "com.tencent.mm", "搜索"))
    }

    @Test fun onlyVerifiedSearchSubmissionAdvances() {
        val search = step("search").put("text", "联系人")
        assertFalse(LuluBackgroundPhoneContinuation.batchStepSucceeded(search, page()))
        val submitted = page().put("searchSubmitted", true)
        assertFalse(LuluBackgroundPhoneContinuation.batchStepSucceeded(search, submitted))
        submitted.put("searchInputVerifiedBeforeSubmit", true)
        assertTrue(LuluBackgroundPhoneContinuation.batchStepSucceeded(search, submitted))
        assertFalse(LuluBackgroundPhoneContinuation.batchStepSucceeded(search,
            submitted.put("actionFrameUnverified", true)))
    }

    @Test fun readWaitAndNavigationRequireTheirOwnEvidence() {
        val read = step("observe").put("expectedText", "结果")
        assertFalse(LuluBackgroundPhoneContinuation.batchStepSucceeded(read, page()))
        assertTrue(LuluBackgroundPhoneContinuation.batchStepSucceeded(read, page().put("visibleText", "结果")))
        val navigate = step("navigate")
        assertFalse(LuluBackgroundPhoneContinuation.batchStepSucceeded(navigate, page()))
        assertTrue(LuluBackgroundPhoneContinuation.batchStepSucceeded(navigate,
            page().put("navigationCompleted", true)))
    }
}
