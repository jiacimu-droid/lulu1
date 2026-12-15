package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.system.LuluRolePhoneAuthorization
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluScreenFrameHandoff
import com.jiacimu.lulu.system.ScreenDisclosureHistory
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

/** No capture device, call, network, account or text classifier. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class PerceptionScreenProofTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val chat get() = MigratedDomainStores.chat
    private val vision get() = LuluScreenAwareness.preferences(app)
    private val frames = LuluScreenFrameHandoff
    private val image = "data:image/jpeg;base64,QQ=="
    private lateinit var role: String
    private lateinit var room: String

    @Before fun setup() {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        role = MigratedDomainStores.characters.create("测试角色").characterId
        room = chat.ensureConversation(role, "合成私聊").id
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, true))
        assertTrue(vision.edit().putBoolean(LuluScreenAwareness.CONSENT, false)
            .putBoolean(LuluScreenAwareness.ON_DEMAND, true)
            .putBoolean(LuluScreenAwareness.AUTONOMOUS, true).commit())
    }

    @After fun release() {
        frames.clear()
        MemoryTestEnvironment.release()
    }

    private fun prepare(request: String, source: String? = null, plan: String = "",
        inFlight: () -> Unit = {}): SharedTimelineEvent {
        val demand = source?.let { checkNotNull(ScreenDemand.begin(app, role, room, setOf(it))) }
        if (demand != null) assertTrue(demand.consume(app))
        val proof = PerceptionScreenProof(app, role, request, "capture_screen", "fixture",
            demand != null, demand, demand?.privateOrigin(), plan)
        inFlight()
        frames.putObservation(role, request, image, request)
        val result = JSONObject().put("status", "observed").put("success", true)
            .put("framePendingModel", true).put("frameUserRequested", source != null)
            .put("capturedAt", request).put("packageName", "fixture.screen")
            .put("summary", "已取得主屏单帧，尚未形成结论")
        val execution = JSONObject().put("tool", "capture_screen").put("characterId", role)
            .put("fingerprint", "fixture").put("requestId", request).put("planId", plan).put("status", "observed")
            .put("result", result.toString())
        val id = "tool-$role-$request"
        SharedExperienceTimeline.record(id, role, "实际工具执行", "执行器", execution.toString(),
            source = "tool-router", taskId = request, evidenceKind = EventEvidenceKind.ToolResult,
            triggerExtraction = false)
        proof.seal(execution, result)
        return SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
    }

    private fun gate(event: SharedTimelineEvent) =
        checkNotNull(frames.takeForReceipt(app, role, event)?.gate)

    @Test fun offThenOnDuringCaptureCannotRefreshPixelsButNewOperationCanStart() {
        val first = prepare("old") {
            assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.ON_DEMAND, false))
            assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.ON_DEMAND, true))
        }
        assertNull(frames.take(role, "old"))
        assertFalse(gate(first)())
        assertNull(frames.takeForReceipt(app, role, first))
        assertTrue(gate(prepare("new"))())
    }

    @Test fun directOriginIsNotReplacedByUnrelatedTurnsOrPermissionChanges() {
        val row = chat.sendUserMessage(room, "合成原话")
        val gate = gate(prepare("direct", row.id))
        assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.AUTONOMOUS, false))
        chat.sendUserMessage(room, "另一件事情")
        assertTrue(gate())
        chat.appendSystemMessage(room, "[撤回|" + row.id + "] 这条消息已撤回")
        assertFalse(gate.beforeWrite())
        assertFalse(gate.terminal().previousWriteStarted)
    }

    @Test fun exactRevisionAndRoleRequiredAndRawImagesRemainIndependent() {
        val event = prepare("ordinary")
        assertNull(frames.takeForReceipt(app, "other", event))
        assertFalse(gate(event.copy(revision = event.revision + 1L))())
        frames.put(role, "ordinary", image)
        assertNull(frames.takeForReceipt(app, role, event))
        assertEquals(image, frames.take(role, "ordinary"))
    }

    @Test fun newGlobalPermissionCannotReplaceTheRevokedRoleGrant() {
        val pending = gate(prepare("old"))
        assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.CONSENT, true))
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, false))
        assertFalse(pending.beforeWrite())
        assertTrue(gate(prepare("renewed"))())
    }

    @Test fun removingOneOfTwoOriginalGrantsDoesNotCancelOrUndoAWrite() {
        assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.CONSENT, true))
        val pending = gate(prepare("mixed"))
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, false))
        assertTrue(pending.beforeWrite())
        assertTrue(ScreenDisclosureHistory.commit(vision, LuluScreenAwareness.CONSENT, false))
        assertFalse(pending.beforeWrite())
        assertTrue(pending.terminal().previousWriteStarted)
    }

    @Test fun actualSlotCompletionDoesNotCancelDeliveryButAReassignedTaskCannotReuseIt() {
        val plans = app.getSharedPreferences("lulu_role_day_plans_v1", Context.MODE_PRIVATE)
        val now = java.time.Instant.now().toString()
        val record = JSONObject().put("id", "slot").put("characterId", role).put("title", "合成观察")
            .put("activityAction", "capture_screen").put("dueAt", now).put("createdAt", now)
        fun write() = assertTrue(plans.edit().putString("plans", JSONArray().put(record).toString()).commit())
        write()
        val actual = prepare("observed", plan = "slot")
        val pending = gate(actual)
        assertTrue(pending())
        record.put("status", "completed").put("resultEvidenceId", actual.id)
        write()
        assertTrue(pending())
        record.put("commitmentTaskId", "reassigned")
        write()
        assertFalse(pending())
        assertEquals("reassigned", RoleDayScheduleStore.storedPlans(app, role).single().commitmentTaskId)
    }

    @Test fun stoppedHandoffCannotBuyAReplayAndDoesNotClaimAnyReadOrNewWork() {
        val prior = prepare("held")
        val queue = ProactivePerceptionScheduler
        val log = PerceptionStimulusLedger
        assertEquals(prior, queue.pendingToolResult(app, role, prior.id))
        log.stopImmediateFeedback(app, prior)
        assertNull(queue.pendingToolResult(app, role, prior.id))
        assertTrue(log.immediateFeedbackClosed(app, prior, stoppedOnly = true))
        assertFalse(log.hasInlineFeedbackDelivered(app, prior))
        assertFalse(log.peekSeen(app, role, prior.id, prior.revision))
        assertEquals(prior, SharedExperienceTimeline.eventsByIds(role, listOf(prior.id)).single())
        assertFalse(log.immediateFeedbackClosed(app, prior.copy(revision = prior.revision + 1)))
        assertFalse(log.immediateFeedbackClosed(app, prior.copy(characterId = "other")))
        val fresh = prepare("fresh")
        assertTrue(CharacterPerceptionContext.isPerceptible(fresh, java.time.Instant.now()))
        assertEquals(fresh, queue.pendingToolResult(app, role, prior.id))
        assertTrue(gate(fresh)())
        log.markInlineFeedbackDelivered(app, fresh)
        assertTrue(log.hasInlineFeedbackDelivered(app, fresh))
        assertFalse(log.immediateFeedbackClosed(app, fresh, stoppedOnly = true))
        assertNull(queue.pendingToolResult(app, role, fresh.id))
        log.invalidate(prior.id)
        assertFalse(log.immediateFeedbackClosed(app, prior))
    }
}
