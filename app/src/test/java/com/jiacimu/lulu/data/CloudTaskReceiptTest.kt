package com.jiacimu.lulu.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.work.WorkManager
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Real SQLite, preferences and WorkManager; no service credential or live endpoint. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class CloudTaskReceiptTest {
    private lateinit var app: Context
    private lateinit var work: WorkManager
    private val roles = mutableSetOf<String>()
    private val at = Instant.parse("2026-12-10T05:06:07.089Z")
    private fun preferences(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val outbox get() = preferences("lulu_cloud_tasks")
    private val growth get() = preferences("lulu_development_reflection")
    private val wakes get() = preferences("lulu_event_rate_limit")
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before fun open() {
        app = RuntimeEnvironment.getApplication()
        runCatching { WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        work = WorkManager.getInstance(app)
        outbox.edit().clear().commit()
        reopen()
        CloudTaskBridge.initialize(app)
    }

    private fun reopen() {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CharacterDevelopmentRuntime.initialize(app)
    }

    @After fun close() {
        val runtime = CharacterDevelopmentRuntime
        synchronized(field(runtime, "waitingLock").get(runtime)!!) {
            val waiting = field(runtime, "waitingJobs").get(runtime) as Map<*, *>
            roles.forEach { (waiting[it] as? Job)?.cancel() }
        }
        roles.forEach { work.cancelUniqueWork(workName(it)).result.get(10, TimeUnit.SECONDS) }
        field(CloudTaskBridge, "prefs").set(CloudTaskBridge, null)
        field(CloudTaskBridge, "context").set(CloudTaskBridge, null)
        field(runtime, "prefs").set(runtime, null)
        field(runtime, "appContext").set(runtime, null)
        MemoryTestEnvironment.release()
    }

    private fun job(role: String) = JSONObject().put("characterId", role.also { roles += it })
        .put("requestId", "request").put("id", "remote-$role").put("kind", "research")
        .put("payload", JSONObject().put("request", "synthetic"))
        .put("createdAt", at.minusSeconds(300).toString()).put("status", "succeeded")
        .put("result", JSONObject().put("file", "synthetic.json"))

    private fun key(role: String) = "cloudReceipt:" + JSONArray(listOf(role, "request", "remote-$role")).toString()
    private fun id(role: String) = "cloud-request-$role"
    private fun workName(role: String) = "lulu-important-event-$role"
    private fun events(role: String) = SharedExperienceTimeline.eventsByIds(role, listOf(id(role)))
    private fun generation(role: String) = DevelopmentReflectionGeneration.snapshot(growth, role)
    private fun extractions(role: String) = MemoryExtractionJobStore.pending().filter { it.characterId == role }
    private fun wakeIds(role: String) = work.getWorkInfosForUniqueWork(workName(role))
        .get(10, TimeUnit.SECONDS).map { it.id }

    private fun stage(vararg active: String) {
        val edit = outbox.edit().putString("outbox", JSONArray(active.map(::job)).toString())
        active.forEach { edit.putLong(key(it), at.toEpochMilli()) }
        check(edit.commit())
    }

    private fun assertOnce(role: String) {
        val event = events(role).single()
        assertEquals(at, event.occurredAt)
        assertEquals(1L, event.revision)
        assertEquals("request", event.taskId)
        assertEquals(EventEvidenceKind.ToolResult, event.evidenceKind)
        assertEquals("cloud-service", event.source)
        assertEquals(job(role).toString(), event.content)
        assertEquals(1L, generation(role))
        assertEquals(1L, extractions(role).single().revision)
        assertEquals(id(role), extractions(role).single().sourceReplyId)
        assertEquals(listOf(UUID.nameUUIDFromBytes(key(role).toByteArray())), wakeIds(role))
        assertTrue(wakes.getLong(role, 0L) > 0L)
        assertFalse(wakes.contains("due:" + key(role)))
        assertFalse(outbox.contains(key(role)))
    }

    @Test fun onlyMarkedResultsRecoverOfflineEvenWithSameRequestAcrossRoles() = runBlocking {
        val old = job("legacy")
        val parked = job("parked").put("status", CloudTaskPolling.WAITING_REAUTHORIZATION)
        val finished = listOf(job("failed").put("status", "failed"), job("cancelled").put("status", "cancelled"))
        val jobs = JSONArray(listOf(job("first"), old, job("second"), parked) + finished).toString()
        check(outbox.edit().putString("outbox", jobs).putLong(key("first"), at.toEpochMilli())
            .putLong(key("second"), at.toEpochMilli()).commit())
        assertFalse(CloudTaskBridge.isConfigured())
        assertTrue(List(4) { async { CloudTaskBridge.refresh() } }.awaitAll().none { it })
        assertOnce("first")
        assertOnce("second")
        assertEquals(jobs, outbox.getString("outbox", null))
        for (role in listOf("legacy", "parked", "failed", "cancelled")) {
            assertTrue(events(role).isEmpty())
            assertEquals(0L, generation(role))
            assertFalse(wakes.contains(role))
        }
    }

    @Test fun neverRecreateHistoryOrRewriteAnExistingEvent() = runBlocking {
        stage("deleted", "corrected", "collision")
        for (role in listOf("deleted", "corrected", "collision")) {
            SharedExperienceTimeline.record(id(role), if (role == "collision") "other" else role,
                "云端任务", "任务服务", "原有事实", at, triggerExtraction = false,
                source = "cloud-service", evidenceKind = EventEvidenceKind.ToolResult, taskId = "request")
        }
        SharedExperienceTimeline.deleteEvent(id("deleted"))
        val original = events("corrected").single()
        reopen()
        assertFalse(CloudTaskBridge.refresh())
        assertTrue(SharedExperienceTimeline.isDeletedEvent(id("deleted")))
        assertTrue(events("deleted").isEmpty())
        assertEquals(original, events("corrected").single())
        assertTrue(events("collision").isEmpty())
        for (role in roles) {
            assertEquals(0L, generation(role))
            assertFalse(wakes.contains(role))
            assertFalse(outbox.contains(key(role)))
        }
    }

    /** Interrupt real commits. In false mode keep Android's changed in-process map
     * visible, but refuse durability twice, including the first recovery attempt. */
    private class StopOnce(
        val p: SharedPreferences, val after: Boolean, var skip: Int, val refuse: Boolean,
    ) : SharedPreferences by p {
        var remaining = if (refuse) 2 else 1
        override fun edit(): SharedPreferences.Editor {
            val real = p.edit()
            return object : SharedPreferences.Editor by real {
                override fun putString(key: String?, value: String?) = apply { real.putString(key, value) }
                override fun putLong(key: String?, value: Long) = apply { real.putLong(key, value) }
                override fun putBoolean(key: String?, value: Boolean) = apply { real.putBoolean(key, value) }
                override fun remove(key: String?) = apply { real.remove(key) }
                override fun commit(): Boolean {
                    if (remaining == 0 || skip-- > 0) return real.commit()
                    remaining--
                    if (refuse) {
                        val before = p.all.toMap()
                        check(real.commit())
                        assertNotEquals("only an actual change can confirm persistence", before, p.all)
                        return false
                    }
                    if (after) check(real.commit())
                    throw IOException("synthetic interruption")
                }
            }
        }
    }

    private suspend fun interrupt(role: String, sink: String, after: Boolean, refuse: Boolean = false) {
        stage(role)
        val target = when (sink) {
            "memory" -> MemoryExtractionJobStore
            "growth" -> CharacterDevelopmentRuntime
            else -> CloudTaskBridge
        }
        val access = field(target, if (sink.startsWith("wake")) "context" else "prefs")
        val original = access.get(target)
        val broken = StopOnce(if (sink.startsWith("wake")) wakes else original as SharedPreferences, after,
            if (sink == "wake" || sink == "ack") 1 else 0, refuse)
        val wrapper = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == "lulu_event_rate_limit") broken else super.getSharedPreferences(name, mode)
        }
        access.set(target, if (sink.startsWith("wake")) wrapper else broken)
        try {
            repeat(broken.remaining) {
                val outstanding = CloudTaskBridge.refreshOutbox(localOnly = true)
                val retry = refuse || sink != "ack" || !after
                assertEquals(role, retry, outstanding)
                assertEquals(role, retry, outbox.contains(key(role)))
                if (sink == "sync") assertTrue(events(role).isEmpty())
            }
            assertEquals("fault not reached: $role", 0, broken.remaining)
            if (refuse) assertFalse(CloudTaskBridge.refreshOutbox(localOnly = true))
        } finally {
            access.set(target, original)
        }
    }

    @Test fun aMemoryOnlyStampDoesNotAcknowledgeTheReceipt() = runBlocking {
        for (sink in listOf("sync", "memory", "growth", "wake", "ack")) {
            val role = "false-$sink"
            interrupt(role, sink, after = true, refuse = true)
            reopen()
            assertFalse(CloudTaskBridge.refresh())
            assertOnce(role)
        }
    }

    @Test fun interruptedLocalCommitsResumeOnceBeforeAndAfterWriting() = runBlocking {
        for (sink in listOf("memory", "growth", "wakePlan", "wake", "ack")) for (after in listOf(false, true)) {
            val role = "resume-$sink-$after"
            interrupt(role, sink, after)
            val first = events(role).single()
            reopen()
            repeat(2) { assertFalse(CloudTaskBridge.refresh()) }
            assertOnce(role)
            assertEquals(first, events(role).single())
        }
    }

    @Test fun newerExperienceWinsAndWithdrawalBeforeWakeDoesNotResend() = runBlocking {
        val role = "withdrawn"
        interrupt(role, "growth", true)
        val newer = MemoryExtractionJobStore.enqueue(role, sourceReplyId = "newer-event")
        val generation = DevelopmentReflectionGeneration.request(growth, role)
        SharedExperienceTimeline.deleteEvent(id(role))
        reopen()
        assertFalse(CloudTaskBridge.refresh())
        assertTrue(events(role).isEmpty())
        assertEquals(newer.id, extractions(role).single().id)
        assertEquals("newer-event", extractions(role).single().sourceReplyId)
        assertEquals(generation, DevelopmentReflectionGeneration.pendingGeneration(growth, role))
        assertTrue(wakeIds(role).isEmpty())
    }

    @Test fun distinctResultsForOneRoleKeepOrdinaryCoalescing() = runBlocking {
        val role = "coalesced"
        stage(role)
        assertFalse(CloudTaskBridge.refresh())
        val firstWake = wakeIds(role)
        val due = wakes.getLong(role, 0L)
        val request2 = job(role).put("requestId", "second").put("id", "remote-2")
        val otherKey = "cloudReceipt:" + JSONArray(listOf(role, "second", "remote-2")).toString()
        check(outbox.edit().putString("outbox", JSONArray(listOf(job(role), request2)).toString())
            .putLong(otherKey, at.toEpochMilli() + 20L).commit())
        assertFalse(CloudTaskBridge.refresh())
        assertEquals(firstWake, wakeIds(role))
        assertEquals(due, wakes.getLong(role, 0L))
        assertEquals(2L, generation(role))
        assertEquals(2L, extractions(role).single().revision)
        assertEquals("cloud-second-$role", extractions(role).single().sourceReplyId)
        assertEquals(1L, events(role).single().revision)
    }

    @Test fun consumedSignalsAndWithdrawnEvidenceStayConsumedAfterRestart() = runBlocking {
        val role = "consumed"
        interrupt(role, "ack", false)
        val extraction = extractions(role).single()
        MemoryExtractionJobStore.complete(extraction)
        assertTrue(DevelopmentReflectionGeneration.acknowledge(growth, role, generation(role)))
        val firstWake = wakeIds(role)
        work.cancelUniqueWork(workName(role)).result.get(10, TimeUnit.SECONDS)
        wakes.edit().putLong(role, 0L).commit()
        reopen()
        assertFalse(CloudTaskBridge.refresh())
        assertTrue(extractions(role).isEmpty())
        assertNull(DevelopmentReflectionGeneration.pendingGeneration(growth, role))
        assertEquals(1L, generation(role))
        assertEquals(firstWake, wakeIds(role))
        SharedExperienceTimeline.deleteEvent(id(role))
        reopen()
        assertFalse(CloudTaskBridge.refresh())
        assertTrue(events(role).isEmpty())
        assertFalse(outbox.contains(key(role)))
    }
}
