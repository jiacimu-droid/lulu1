package com.jiacimu.lulu.data

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import androidx.work.Configuration
import androidx.work.WorkManager
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ToolReceiptContinuationTest {
    private lateinit var app: Context
    private val role = "receipt-resume-owner"
    private val queue = ProactivePerceptionScheduler
    private val ledger = PerceptionStimulusLedger
    private val timeline = SharedExperienceTimeline
    private val time = Instant.now().minusSeconds(60)

    private fun closeStores() {
        MemoryTestEnvironment.release()
        synchronized(ledger) {
            for (field in listOf("helper", "legacy")) {
                ledger.javaClass.getDeclaredField(field).apply {
                    isAccessible = true
                    (get(ledger) as? SQLiteOpenHelper)?.close()
                    set(ledger, null)
                }
            }
        }
    }

    private fun reopen() {
        closeStores()
        LuluRepositories.initialize(app)
        timeline.initialize(app)
        ledger.initialize(app)
    }

    @Before fun before() {
        app = RuntimeEnvironment.getApplication()
        try {
            WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        reopen()
    }

    @After fun after() = closeStores()

    private fun record(id: String, summary: String, at: Instant = time): SharedTimelineEvent {
        val result = JSONObject().put("success", true).put("status", "succeeded").put("summary", summary)
        val payload = JSONObject().put("tool", "web_search").put("status", "succeeded")
            .put("result", result.toString())
        timeline.record(id, role, "实际工具执行", "执行器", payload.toString(),
            occurredAt = at, triggerExtraction = false, source = "tool-router",
            evidenceKind = EventEvidenceKind.ToolResult)
        return timeline.eventsByIds(role, listOf(id)).single()
    }

    @Test fun staleInlineReceiptCannotBorrowTheCorrectionOrItsWakeBudget() {
        val old = record("one-search", "最初返回的网页摘要")
        queue.scheduleToolResultPerception(app, role, old.id, recoveringWake = true)
        assertTrue(queue.inlineToolResultAllowed(app, role, old))
        val corrected = record(old.id, "修正后的网页摘要")
        assertTrue(corrected.revision > old.revision)
        assertFalse("stale receipt was still accepted", queue.inlineToolResultAllowed(app, role, old))
        assertFalse(queue.inlineToolResultAllowed(app, role, corrected))
        assertEquals(corrected, queue.pendingToolResult(app, role, old.id))
        queue.scheduleToolResultPerception(app, role, corrected.id, recoveringWake = true)
        assertTrue(queue.inlineToolResultAllowed(app, role, corrected))
        assertFalse(queue.inlineToolResultAllowed(app, role, old))
        assertFalse(queue.inlineToolResultAllowed(app, "other", corrected))
        assertFalse(queue.inlineToolResultAllowed(app, role, corrected.copy(content = old.content)))
        timeline.deleteEvent(corrected.id)
        assertFalse(queue.inlineToolResultAllowed(app, role, corrected))
        assertNull(queue.pendingToolResult(app, role, old.id))
    }

    @Test fun pendingReadResumesOnceAfterReloadWithoutAcknowledgingItsSiblingOrReplayingTheTool() {
        val first = record("search-first", "内容相同的两次独立执行")
        val second = record("search-second", "内容相同的两次独立执行", time.plusSeconds(1))
        for (event in listOf(first, second, first))
            queue.scheduleToolResultPerception(app, role, event.id, recoveringWake = true)
        val prefs = app.getSharedPreferences("lulu_search_result_reperception_v1", Context.MODE_PRIVATE)
        assertEquals(2, prefs.getInt("count:$role", -1))
        ledger.markInlineFeedbackDelivered(app, first)
        reopen()
        assertFalse(queue.inlineToolResultAllowed(app, role, first))
        assertFalse(ledger.hasSeen(app, role, first.id, first.revision))
        assertEquals(second, queue.pendingToolResult(app, role, first.id, recoverableReadsOnly = true))
        assertTrue(queue.inlineToolResultAllowed(app, role, second))
        assertTrue(ledger.claim(app, role, CharacterPerceptionContext.stimulus(second)))
        reopen()
        assertNull(queue.pendingToolResult(app, role, second.id, recoverableReadsOnly = true))
        assertFalse(queue.inlineToolResultAllowed(app, role, second))
        assertEquals(setOf(first, second), timeline.eventsByIds(role, listOf(first.id, second.id)).toSet())
        assertEquals(2, prefs.getInt("count:$role", -1))
    }

    @Test fun sameRoleBubbleInterruptsSuspendedResultAndLeavesItsDurableEvidencePending() = runBlocking {
        val receipt = record("interrupted-read", "工具已执行，续接还在等待")
        queue.scheduleToolResultPerception(app, role, receipt.id, recoveringWake = true)
        val version = OnlineChatBatchStore.userBubbleVersion(role)
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        var advances = 0
        val ownerBatch = withTimeout(10_000L) {
            val job = async {
                runReceiptLoop(receipt, key = { it.id to it.revision }, eligible = {
                    OnlineChatBatchStore.userBubbleVersion(role) == version &&
                        queue.inlineToolResultAllowed(app, role, it)
                }) { _, _ ->
                    advances++
                    OnlineChatBatchStore.untilNextUserBubble<SharedTimelineEvent>(role, version) {
                        try {
                            entered.complete(Unit)
                            awaitCancellation()
                        } finally {
                            cancelled = true
                        }
                    }
                }
            }
            entered.await()
            OnlineChatBatchStore.onUserBubble(app, "another-role")
            yield()
            assertTrue(job.isActive)
            val batch = OnlineChatBatchStore.onUserBubble(app, role)
            job.await()
            batch
        }
        assertTrue(cancelled)
        assertEquals(1, advances)
        assertFalse(ledger.hasSeen(app, role, receipt.id, receipt.revision))
        reopen()
        assertTrue(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role))
        OnlineChatBatchStore.finish(app, role, ownerBatch.revision)
        assertFalse(OnlineChatBatchStore.shouldDeferBackgroundWake(app, role))
        assertEquals(receipt, queue.pendingToolResult(app, role, receipt.id, recoverableReadsOnly = true))
        assertTrue(ledger.claim(app, role, CharacterPerceptionContext.stimulus(receipt)))
        assertNull(queue.pendingToolResult(app, role, receipt.id))
        assertEquals(listOf(receipt), timeline.eventsByIds(role, listOf(receipt.id)))
    }

    @Test fun overflowRemainsPendingAcrossReloadAndCanResumeOnlyAfterTheExistingWindow() {
        val reads = (1..4).map { record("burst-$it", "同一资料", time.plusSeconds(it.toLong())) }
        for (event in reads + reads.last())
            queue.scheduleToolResultPerception(app, role, event.id, recoveringWake = true)
        val prefs = app.getSharedPreferences("lulu_search_result_reperception_v1", Context.MODE_PRIVATE)
        assertEquals(3, prefs.getInt("count:$role", -1))
        for (event in reads.take(3)) {
            assertTrue(queue.inlineToolResultAllowed(app, role, event))
            assertTrue(ledger.claim(app, role, CharacterPerceptionContext.stimulus(event)))
        }
        val deferred = reads.last()
        reopen()
        assertEquals(deferred, queue.pendingToolResult(app, role, recoverableReadsOnly = true))
        assertEquals(ProactivePerceptionScheduler.ReceiptWake.DEFERRED, queue.prepareToolResultWake(app, deferred))
        assertFalse(queue.inlineToolResultAllowed(app, role, deferred))
        assertFalse(ledger.hasSeen(app, role, deferred.id, deferred.revision))
        assertTrue(prefs.edit().putLong("window:$role", System.currentTimeMillis() - 300_001L).commit())
        assertEquals(ProactivePerceptionScheduler.ReceiptWake.READY, queue.prepareToolResultWake(app, deferred))
        queue.scheduleToolResultPerception(app, role, deferred.id, recoveringWake = true)
        assertEquals(1, prefs.getInt("count:$role", -1))
        assertTrue(queue.inlineToolResultAllowed(app, role, deferred))
        assertTrue(ledger.claim(app, role, CharacterPerceptionContext.stimulus(deferred)))
        assertNull(queue.pendingToolResult(app, role))
    }

    @Test fun replacedWakeCannotSpendTheThirdSlotTwiceOrRunAnOutdatedSnapshot() = runBlocking {
        val prefs = app.getSharedPreferences("lulu_search_result_reperception_v1", Context.MODE_PRIVATE)
        val reads = (1..3).map { record("booked-$it", "原始网页", time.plusSeconds(it.toLong())) }
        for (event in reads)
            queue.scheduleToolResultPerception(app, role, event.id, recoveringWake = true)
        val old = reads.last()
        assertEquals(ProactivePerceptionScheduler.ReceiptWake.READY, queue.prepareToolResultWake(app, old))
        assertEquals(3, prefs.getInt("count:$role", -1))
        val corrected = record(old.id, "页面更正")
        assertEquals(corrected, queue.pendingToolResult(app, role, old.id))
        assertEquals(ProactivePerceptionScheduler.ReceiptWake.DEFERRED, queue.prepareToolResultWake(app, corrected))
        assertFalse(queue.inlineToolResultAllowed(app, role, corrected))
        assertFalse(queue.inlineToolResultAllowed(app, role, old))
        assertEquals(0, ProactivePerceptionRuntime.runDueCycle(
            app, "回执续接测试", targetCharacterId = role, force = true,
            requiredInteractionEvidenceId = old.id, expectedToolReceipt = old))
        assertEquals(3, prefs.getInt("count:$role", -1))
        assertFalse(ledger.hasSeen(app, role, corrected.id, corrected.revision))
        assertEquals(corrected, queue.pendingToolResult(app, role, old.id))
    }
}
