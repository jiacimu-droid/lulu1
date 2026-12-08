package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CloudTaskPollingTest {
    private val service = "https://tasks.example.test"

    private fun task(status: String, requestId: String, remoteId: String = "") =
        JSONObject().put("status", status).put("requestId", requestId).put("id", remoteId)
            .put("payload", JSONObject().put("request", "keep me"))

    @Test fun authenticationFailuresParkOnlyTheRejectedTasksAcrossReload() {
        val rejected = task("running", "r1", "server-id")
        val refused = task("waiting_network", "r2")
        val healthy = task("queued", "r3")
        val finished = task("succeeded", "r4").put("result", "unchanged")
        assertTrue(CloudTaskPolling.parkOnHttpError(rejected, 401, service))
        assertTrue(CloudTaskPolling.parkOnHttpError(refused, 403, service))
        assertFalse(CloudTaskPolling.parkOnHttpError(healthy, 429, service))
        assertFalse(CloudTaskPolling.parkOnHttpError(finished, 401, service))
        val disk = JSONArray(JSONArray(listOf(rejected, refused, healthy, finished)).toString())
        val jobs = (0 until disk.length()).map(disk::getJSONObject)
        assertEquals(listOf("r3"), jobs.filter(CloudTaskPolling::shouldPoll).map { it.getString("requestId") })
        assertFalse(jobs.filterNot { it.getString("requestId") == "r3" }.any(CloudTaskPolling::shouldPoll))
        assertEquals("unchanged", jobs.last().getString("result"))
    }

    @Test fun reauthorizationRestoresPreviousStateWithoutErasingOrRepostingRemoteIdentity() {
        val job = task("running", "r1", "server-id")
        CloudTaskPolling.parkOnHttpError(job, 403, service)
        CloudTaskPolling.resumeAfterAuthorization(job, "https://different.example.test")
        assertFalse(CloudTaskPolling.shouldPoll(job))
        CloudTaskPolling.resumeAfterAuthorization(job, service)
        assertTrue(CloudTaskPolling.shouldPoll(job))
        assertEquals("running", job.getString("status"))
        assertEquals("server-id", job.getString("id"))
        assertEquals("r1", job.getString("requestId"))
        assertEquals("keep me", job.getJSONObject("payload").getString("request"))
        assertFalse(job.has("connectionError"))
    }
}
