package com.jiacimu.lulu.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class IndependentReadLaneTest {
    @Test fun onlyStandaloneReadOperationsAreEligible() {
        fun args(op: String) = JSONObject().put("op", op).put("query", "真实查询")
        assertTrue(IndependentReadLane.supports("web_search", args("search")))
        assertTrue(IndependentReadLane.supports("web_search", args("search_read")))
        assertTrue(IndependentReadLane.supports("image_search", args("search")))
        assertFalse(IndependentReadLane.supports("image_search", args("search_send")))
        assertFalse(IndependentReadLane.supports("image_search", args("send")))
        assertFalse(IndependentReadLane.supports("background_phone", args("search")))
        assertFalse(IndependentReadLane.supports("web_search", args("search").put("planId", "responsibility")))
        assertFalse(IndependentReadLane.supports("web_search", JSONObject()))
    }

    @Test fun aSelectedPublicWebPageNeedsNoQueryAndTheWaitingClueOmitsUrlParameters() {
        fun read(url: String) = JSONObject().put("op", "read").put("url", url)
        val args = read("https://example.com/article?private_parameter=test#page")
        assertTrue(IndependentReadLane.supports("web_search", args))
        assertEquals("已选网页（example.com）", IndependentReadLane.subject("web_search", args))
        assertFalse(IndependentReadLane.supports("web_search", read("")))
        assertFalse(IndependentReadLane.supports("web_search", read("http://example.com/article")))
        assertFalse(IndependentReadLane.supports("web_search", read("https://localhost/article")))
        assertFalse(IndependentReadLane.supports("web_search", read("https://example.com/article").put("planId", "scheduled")))
        assertFalse(IndependentReadLane.supports("background_phone", args))
    }

    @Test fun externalReadingGuidanceRespectsTheActualToolSelection() {
        val web = proactiveDecisionInstruction("outside-reader-web", selectedTools = setOf("web_search"))
        assertTrue(web.contains("不以书架导入为前提"))
        assertTrue(web.contains("web_search 可从真实搜索结果打开公开网页正文"))
        assertFalse(web.contains("background_phone 可在已授权的后台虚拟屏"))
        val screen = proactiveDecisionInstruction("outside-reader-screen", selectedTools = setOf("background_phone"))
        assertTrue(screen.contains("background_phone 可在已授权的后台虚拟屏"))
        assertFalse(screen.contains("web_search 可从真实搜索结果打开公开网页正文"))
        val noRead = proactiveDecisionInstruction("outside-reader-none", selectedTools = emptySet())
        assertFalse(noRead.contains("不以书架导入为前提"))
    }

    @Test fun cancellingTheWaitingTurnDoesNotCancelAcceptedQuery() = runBlocking {
        val lane = IndependentReadLane(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val directRead = JSONObject().put("op", "read").put("url", "https://example.com/article")
        val original = checkNotNull(lane.start("a", "web_search", IndependentReadLane.subject("web_search", directRead)) {
            calls++
            started.complete(Unit)
            release.await()
            JSONObject().put("success", true)
        })
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { original.await() }
        withTimeout(2_000) { started.await() }
        waiter.cancel()
        waiter.join()
        assertFalse(original.isCancelled)
        assertTrue(lane.context("a").contains("example.com"))
        assertTrue(lane.context("a").contains("真实结果尚未回流"))
        assertTrue(lane.context("b").isEmpty())
        assertNull(lane.start("a", "image_search", "重复查询") { error("不得发起第二项查询") })
        val other = checkNotNull(lane.start("b", "web_search", "另一角色的问题") {
            JSONObject().put("success", true)
        })
        assertTrue(withTimeout(2_000) { other.await() }.getBoolean("success"))
        release.complete(Unit)
        assertTrue(withTimeout(2_000) { original.await() }.getBoolean("success"))
        assertEquals(1, calls)
        assertTrue(lane.context("a").isEmpty())
    }

    @Test fun aThirdMessageCanSupersedeTheQueuedReadWithoutCancellingTheAcceptedOne() = runBlocking {
        val role = "consecutive-chat-searches"
        val lane = IndependentReadLane(this)
        val firstStarted = CompletableDeferred<Unit>()
        val firstMayFinish = CompletableDeferred<Unit>()
        val original = checkNotNull(lane.start(role, "web_search", "first") {
            firstStarted.complete(Unit)
            firstMayFinish.await()
            JSONObject().put("requestId", "original-receipt")
        })
        withTimeout(2_000) { firstStarted.await() }

        val secondVersion = OnlineChatBatchStore.userBubbleVersion(role)
        val secondIsWaitingForSlot = CompletableDeferred<Unit>()
        var secondCalls = 0
        val second = async {
            lane.startWhenFree(role, "web_search", "second",
                isCurrent = { OnlineChatBatchStore.userBubbleVersion(role) == secondVersion },
                waitForRelease = { prior ->
                    secondIsWaitingForSlot.complete(Unit)
                    OnlineChatBatchStore.untilNextUserBubble(role, secondVersion) { prior.join() } != null
                },
                work = { secondCalls++; JSONObject() })
        }
        withTimeout(2_000) { secondIsWaitingForSlot.await() }
        OnlineChatBatchStore.interruptOwnerTurn(role)
        assertNull(withTimeout(2_000) { second.await() })
        assertEquals(0, secondCalls)
        assertFalse(original.isCompleted)
        assertTrue(lane.context(role).contains("first"))

        firstMayFinish.complete(Unit)
        assertEquals("original-receipt", withTimeout(2_000) { original.await().getString("requestId") })
    }

    @Test fun aStillCurrentChoiceStartsExactlyOnceAfterTheOccupiedLaneClears() = runBlocking {
        val role = "consecutive-chat-searches-in-order"
        val lane = IndependentReadLane(this)
        val firstMayFinish = CompletableDeferred<Unit>()
        val original = checkNotNull(lane.start(role, "web_search", "first") {
            firstMayFinish.await()
            JSONObject().put("requestId", "original-receipt")
        })
        val waiting = CompletableDeferred<Unit>()
        var calls = 0
        val next = async {
            lane.startWhenFree(role, "image_search", "second",
                isCurrent = { true },
                waitForRelease = { prior -> waiting.complete(Unit); prior.join(); true },
                work = { calls++; JSONObject().put("requestId", "separate-receipt") })
        }
        withTimeout(2_000) { waiting.await() }
        assertEquals(0, calls)
        firstMayFinish.complete(Unit)
        assertEquals("separate-receipt", withTimeout(2_000) { next.await()?.await()?.getString("requestId") })
        assertEquals("original-receipt", original.await().getString("requestId"))
        assertEquals(1, calls)
    }

}
