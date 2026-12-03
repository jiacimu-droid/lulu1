package com.jiacimu.lulu.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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

    @Test fun cancellingTheWaitingTurnDoesNotCancelAcceptedQuery() = runBlocking {
        val lane = IndependentReadLane(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val original = checkNotNull(lane.start("a", "web_search", "旧问题") {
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
        assertTrue(lane.context("a").contains("旧问题"))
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
}
