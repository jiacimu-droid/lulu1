package com.jiacimu.lulu.data

import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Search must be completed by ToolRouter before a role can report results. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SearchReceiptFeedbackTest {
    @Test fun criticalActionFailureReachesFeedbackWithoutPretendingToBeARead() {
        fun event(tool: String, status: String, success: Boolean): SharedTimelineEvent {
            val result = JSONObject().put("success", success).put("status", status)
                .put("summary", "actual executor result")
            val execution = JSONObject().put("tool", tool).put("status", status)
                .put("result", result)
            return SharedTimelineEvent("action-result", "role", "实际工具执行", "执行器",
                execution.toString(), java.time.Instant.now(), source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
        }
        for (tool in listOf("strict_supervision", "start_call", "create_alarm",
            "send_private_message", "publish_moment", "look_camera")) {
            val failure = event(tool, "failed", false)
            assertTrue(tool, SearchReceiptFeedback.needsImmediatePerception(failure))
            assertFalse(tool, SearchReceiptFeedback.completedEvidence(failure))
            assertFalse(tool, SearchReceiptFeedback.needsImmediatePerception(event(tool, "pending", true)))
            assertFalse(tool, SearchReceiptFeedback.needsImmediatePerception(event(tool, "succeeded", true)))
            assertFalse(tool, SearchReceiptFeedback.needsImmediatePerception(event(tool, "waiting_user", false)))
        }
    }

    @Test fun cancellingAnAcceptedSearchDoesNotSeparateItsToolReceiptFromFinalReply() = runBlocking {
        val toolStarted = CompletableDeferred<Unit>()
        val allowToolToFinish = CompletableDeferred<Unit>()
        val effects = mutableListOf<String>()
        val job = launch {
            SearchResultContinuation.finishAcceptedTurn(protect = true) {
                effects += "search receipt"
                toolStarted.complete(Unit)
                allowToolToFinish.await()
                // Exactly this missing continuation formerly ran only at the
                // next ordinary perception cycle after cancellation.
                effects += "role final reply"
            }
        }
        toolStarted.await()
        job.cancel() // A newer user bubble supersedes the old online batch.
        allowToolToFinish.complete(Unit)
        job.join()
        assertEquals(listOf("search receipt", "role final reply"), effects)
    }

    @Test fun onlyAcceptedUserSearchesOwnTheProtectedContinuation() {
        assertTrue(SearchResultContinuation.requiresCompletion(true, "web_search", null))
        assertTrue(SearchResultContinuation.requiresCompletion(true, "read_xiaohongshu", null))
        assertTrue(SearchResultContinuation.requiresCompletion(true, "",
            JSONArray().put(JSONObject().put("tool", "image_search"))))
        assertTrue(SearchResultContinuation.requiresCompletion(true, "send_private_message",
            JSONArray().put(JSONObject().put("tool", "control_volume"))
                .put(JSONObject().put("tool", "web_search"))))
        assertFalse(SearchResultContinuation.requiresCompletion(false, "web_search", null))
        assertFalse(SearchResultContinuation.requiresCompletion(true, "control_volume", null))
        assertFalse(SearchResultContinuation.requiresCompletion(true, "send_private_message",
            JSONArray().put(JSONObject().put("tool", "go_offline"))))
    }

    @Test fun completedScreenObservationReturnsToCharacterButPermissionRequestDoesNot() {
        val observed = JSONObject().put("success", true).put("status", "observed")
            .put("summary", "真实看到的屏幕内容：阅读器正在显示一篇文章")
            .put("evidenceId", "screen-real-observation")
        val result = SearchReceiptFeedback.from("capture_screen", JSONObject(), observed)
        assertNotNull(result)
        assertEquals("observe", result!!.operation)
        assertEquals("screen-real-observation", result.evidenceId)
        assertTrue(result.details.contains("阅读器"))
        assertTrue(SearchResultContinuation.requiresCompletion(true, "capture_screen", null))
        val pending = JSONObject().put("success", true).put("status", "pending")
            .put("summary", "尚未获得画面")
        assertNull(SearchReceiptFeedback.from("capture_screen", JSONObject(), pending))
        val refused = JSONObject().put("success", false).put("status", "waiting_user")
            .put("error", "未授权")
        assertNull(SearchReceiptFeedback.from("capture_screen", JSONObject(), refused))
    }

    @Test fun webSearchAndReadPreserveRealExecutorEvidence() {
        val args = JSONObject().put("op", "search_read").put("query", "第五人格活动")
        val actual = JSONObject().put("success", true)
            .put("summary", "官网：新活动详情 https://example.org/event")
            .put("evidenceId", "tool-real-execution")
        val receipt = SearchReceiptFeedback.from("web_search", args, actual)
        assertNotNull(receipt)
        assertTrue(receipt!!.success)
        assertEquals("tool-real-execution", receipt.evidenceId)
        assertTrue(receipt.details.contains("https://example.org/event"))
        assertEquals("search_read", receipt.operation)
    }

    @Test fun privateSearchKeepsItsActualReceiptWithoutSelectingAChatReport() {
        val result = JSONObject().put("success", true).put("summary", "实际结果")
            .put("evidenceId", "tool-observation")
        val args = JSONObject().put("reportToUser", false)
        val privateReceipt = SearchReceiptFeedback.from("web_search", args, result)!!
        assertTrue(privateReceipt.success)
        assertEquals("tool-observation", privateReceipt.evidenceId)
        assertFalse(privateReceipt.reportToUser)
        assertTrue(SearchReceiptFeedback.from("web_search", JSONObject(), result)!!.reportToUser)
        assertTrue(SearchReceiptFeedback.requestsPrivateReply(JSONObject().put("reportToUser", "false")))
    }

    @Test fun selfPrefaceReturnsActualPageToTheRoleWithoutRequiringAChatReport() {
        val args = JSONObject().put("area", "thoughts").put("date", "latest")
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("area", "所思").put("summary", "已读取所思")
            .put("entries", JSONArray().put(JSONObject()
                .put("title", "今天的见闻").put("body", "下课后第一次听了现场乐队")))
        val receipt = SearchReceiptFeedback.from("read_self_preface", args, result)!!
        assertEquals("thoughts:latest", receipt.operation)
        assertTrue(receipt.details.contains("下课后第一次听了现场乐队"))
        assertFalse(receipt.reportToUser)
        assertFalse(SearchResultContinuation.requiresCompletion(true, "read_self_preface", null, args))

        args.put("reportToUser", true)
        assertTrue(SearchReceiptFeedback.from("read_self_preface", args, result)!!.reportToUser)
        assertTrue(SearchResultContinuation.requiresCompletion(true, "read_self_preface", null, args))
        assertTrue(SearchResultContinuation.requiresCompletion(true, "",
            JSONArray().put(JSONObject().put("tool", "read_self_preface").put("args", args))))

        val stored = JSONObject().put("tool", "read_self_preface")
            .put("status", "succeeded").put("result", result.toString())
        assertTrue(CharacterPerceptionContext.personalOutcome("tool-router", stored.toString())
            .orEmpty().contains("下课后第一次听了现场乐队"))
    }

    @Test fun failuresAndMissingProviderAreNotRewrittenIntoSuccess() {
        val failure = JSONObject().put("success", false).put("error", "搜索渠道尚未配置")
        val actual = SearchReceiptFeedback.from("web_search", JSONObject(), failure)!!
        assertFalse(actual.success)
        assertEquals("搜索渠道尚未配置", actual.details)
        assertNull(SearchReceiptFeedback.from("control_volume", JSONObject(), failure))
        assertNull(SearchReceiptFeedback.from("image_search",
            JSONObject().put("op", "search_send"), failure))
    }

    @Test fun xiaohongshuReadReturnsVerifiedOutcomeToTheSameRoleForAReply() {
        val args = JSONObject().put("keyword", "川大法硕")
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("summary", "实际读到小红书《备考记录》；链接=https://www.xiaohongshu.com/explore/123")
            .put("evidenceId", "xhs-read-role-1")
        val feedback = SearchReceiptFeedback.from("read_xiaohongshu", args, result)
        assertNotNull(feedback)
        assertEquals("read_xiaohongshu", feedback!!.tool)
        assertEquals("search_read", feedback.operation)
        assertTrue(feedback.success)
        assertEquals("xhs-read-role-1", feedback.evidenceId)
        assertTrue(feedback.details.contains("备考记录"))
    }

    @Test fun xiaohongshuFailuresReturnTruthfulFeedbackButPendingIsNotFinishedReading() {
        val specified = JSONObject().put("url", "https://www.xiaohongshu.com/explore/123")
        val unavailable = JSONObject().put("success", false).put("status", "failed")
            .put("error", "本机阅读会话不可用")
        val failure = SearchReceiptFeedback.from("read_xiaohongshu", specified, unavailable)
        assertNotNull(failure)
        assertFalse(failure!!.success)
        assertEquals("shared_link", failure.operation)
        assertEquals("本机阅读会话不可用", failure.details)
        val pending = JSONObject().put("success", true).put("status", "pending")
            .put("summary", "只提交了阅读请求")
        assertNull(SearchReceiptFeedback.from("read_xiaohongshu", specified, pending))
        assertNull(SearchReceiptFeedback.from("read_xiaohongshu", specified,
            JSONObject().put("success", true).put("status", "running")))
        assertNull(SearchReceiptFeedback.from("web_search", JSONObject(),
            JSONObject().put("success", true).put("status", "requested_unverified")
                .put("summary", "只受理了请求")))
        assertNull(SearchReceiptFeedback.from("web_search", JSONObject(),
            JSONObject().put("success", true).put("status", "queued")))
        assertNull(SearchReceiptFeedback.from("image_search", JSONObject().put("op", "search"),
            JSONObject().put("success", false).put("status", "waiting_permission")))
        assertNotNull(SearchReceiptFeedback.from("web_search", JSONObject(),
            JSONObject().put("success", false).put("status", "failed")
                .put("error", "网页加载失败")))
    }

    @Test fun onlyVerifiedSearchOutcomeEventsCanScheduleResultPerception() {
        val now = java.time.Instant.parse("2026-10-25T10:00:00Z")
        fun event(status: String, success: Boolean): SharedTimelineEvent {
            val execution = JSONObject().put("tool", "web_search").put("status", status)
                .put("result", JSONObject().put("success", success)
                    .put("summary", "实际执行器回执").toString())
            return SharedTimelineEvent("search-${status}-${success}", "role",
                "实际工具执行", "执行器", execution.toString(), now,
                source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        }
        assertTrue(SearchReceiptFeedback.completedEvidence(event("succeeded", true)))
        assertTrue(SearchReceiptFeedback.completedEvidence(event("failed", false)))
        assertTrue(SearchReceiptFeedback.completedEvidence(event("observed", true)))
        assertFalse(SearchReceiptFeedback.completedEvidence(event("succeeded", false)))
        assertFalse(SearchReceiptFeedback.completedEvidence(event("running", true)))
        assertFalse(SearchReceiptFeedback.completedEvidence(event("requested_unverified", false)))
        assertFalse(SearchReceiptFeedback.completedEvidence(event("pending", true)))
    }

    @Test fun failedPrivateWebSearchRetainsEvidenceWithoutBuyingAnotherImmediateTurn() {
        val now = java.time.Instant.parse("2026-10-25T10:00:00Z")
        fun event(success: Boolean, report: Boolean?, tool: String = "web_search"): SharedTimelineEvent {
            val args = JSONObject().put("op", "search").put("query", "图书馆")
            if (report != null) args.put("reportToUser", report)
            val status = if (success) "succeeded" else "failed"
            val execution = JSONObject().put("tool", tool).put("status", status)
                .put("fingerprint", ToolRouter.requestFingerprint(tool, args))
                .put("result", JSONObject().put("success", success)
                    .put("summary", if (success) "真实检索资料" else "搜索渠道尚未配置"))
            return SharedTimelineEvent("private-search", "role", "实际工具执行", "执行器",
                execution.toString(), now, source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        }
        val privateFailure = event(false, false)
        assertTrue(SearchReceiptFeedback.completedEvidence(privateFailure))
        assertFalse(SearchReceiptFeedback.needsImmediatePerception(privateFailure))
        assertTrue(SearchReceiptFeedback.needsImmediatePerception(event(true, false)))
        assertTrue(SearchReceiptFeedback.needsImmediatePerception(event(false, true)))
        assertTrue(SearchReceiptFeedback.needsImmediatePerception(event(false, null)))
        assertTrue(SearchReceiptFeedback.needsImmediatePerception(event(false, false, "image_search")))
    }

    @Test fun aConsumedLatestWakeCannotHideOlderUnprocessedSearchResults() {
        val now = java.time.Instant.parse("2026-10-25T10:00:00Z")
        fun receipt(id: String, secondsAgo: Long, tool: String = "web_search",
                    status: String = "succeeded"): SharedTimelineEvent {
            val result = JSONObject().put("success", status == "succeeded")
                .put("summary", "真实搜索结果").toString()
            val execution = JSONObject().put("tool", tool).put("status", status)
                .put("result", result)
            return SharedTimelineEvent(id, "same-role", "实际工具执行", "执行器",
                execution.toString(), now.minusSeconds(secondsAgo),
                source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        }
        val older = receipt("search-earlier", 20L)
        val newest = receipt("search-newest", 2L)
        val other = receipt("tool-not-search", 10L, tool = "control_volume")
        val running = receipt("search-running", 5L, status = "running")
        val queued = listOf(newest, other, running, older)
        assertEquals(older.id, SearchReceiptFeedback.firstUnacknowledged(queued) {
            it.id == newest.id
        }?.id)
        assertEquals(newest.id, SearchReceiptFeedback.firstUnacknowledged(queued) {
            it.id == older.id
        }?.id)
        assertNull(SearchReceiptFeedback.firstUnacknowledged(queued) {
            it.id in setOf(older.id, newest.id)
        })
    }

    @Test fun searchReceiptBacklogCanDrainWithoutDuplicatingOneOriginalEffect() {
        val now = java.time.Instant.parse("2026-10-25T10:00:00Z")
        val events = (0 until 5).map { i ->
            SharedTimelineEvent("tool-$i", "role", "实际工具执行", "执行器",
                JSONObject().put("tool", "web_search").put("status", "succeeded")
                    .put("result", JSONObject().put("success", true).put("summary", "真实来源$i").toString())
                    .toString(), now.plusSeconds(i.toLong()),
                source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        }
        val acknowledged = mutableSetOf<String>()
        repeat(5) { index ->
            val next = SearchReceiptFeedback.firstUnacknowledged(events) {
                it.id in acknowledged
            } ?: error("search evidence lost")
            assertEquals(events[index].id, next.id)
            acknowledged += next.id
        }
        assertNull(SearchReceiptFeedback.firstUnacknowledged(events) { it.id in acknowledged })
        assertEquals(5, acknowledged.size)
    }

    @Test fun searchResultsWaitForTheirExistingChatOrCallOwnerWithoutClaimingKnowledge() {
        assertTrue(SearchReceiptFeedback.awaitsPrimaryConversation(
            unread = true, inCall = false, chatGenerating = false))
        assertTrue(SearchReceiptFeedback.awaitsPrimaryConversation(
            unread = false, inCall = true, chatGenerating = false))
        assertTrue(SearchReceiptFeedback.awaitsPrimaryConversation(
            unread = false, inCall = false, chatGenerating = true))
        assertFalse(SearchReceiptFeedback.awaitsPrimaryConversation(
            unread = false, inCall = false, chatGenerating = false))
        val needConsent = JSONObject().put("success", false)
            .put("status", "waiting_user").put("summary", "等待主人授权")
        assertNull(SearchReceiptFeedback.from("read_xiaohongshu", JSONObject(), needConsent))
        assertNull(SearchReceiptFeedback.from("web_search", JSONObject(), needConsent))
    }
    @Test fun imageCandidateDiscoveryNeedsFollowupButSendingImageAlreadyDeliveredIt() {
        val args = JSONObject().put("op", "search")
        val result = JSONObject().put("success", true)
            .put("summary", "找到候选 searchId=real-id ; index=0")
        assertEquals("image_search", SearchReceiptFeedback.from("image_search", args, result)!!.tool)
        assertNull(SearchReceiptFeedback.from("image_search",
            JSONObject().put("op", "send"), result))
        assertNull(SearchReceiptFeedback.from("image_search",
            JSONObject().put("op", "search_send"), result))
    }
    @Test fun workshopResultIncludesActualValueAndIsPrivateByDefault() {
        val result = JSONObject().put("success",true).put("status","succeeded")
            .put("summary","已计算").put("value",42.5)
        val args = JSONObject().put("op","run")
        val feedback = SearchReceiptFeedback.from("self_workshop",args,result)!!
        assertTrue(feedback.details.contains("42.5"))
        assertFalse(feedback.reportToUser)
        assertTrue(SearchReceiptFeedback.from("self_workshop",args.put("reportToUser",true),result)!!.reportToUser)
    }

    @Test fun workshopHousekeepingDoesNotScheduleAnotherImmediatePerceptionButFailuresAndResultsDo() {
        val args = JSONObject().put("op","rule_create")
        assertFalse(SearchReceiptFeedback.workshopNeedsImmediateFeedback(args,true))
        assertTrue(SearchReceiptFeedback.workshopNeedsImmediateFeedback(args,false))
        assertTrue(SearchReceiptFeedback.workshopNeedsImmediateFeedback(args.put("reportToUser",true),true))
        assertTrue(SearchReceiptFeedback.workshopNeedsImmediateFeedback(JSONObject().put("op","run"),true))
        assertTrue(SearchReceiptFeedback.workshopNeedsImmediateFeedback(JSONObject().put("op","memory_read"),true))
    }

}
