package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MemoryTestEnvironment
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.ToolExecutionStatus
import com.jiacimu.lulu.data.ToolRouter
import com.jiacimu.lulu.system.LuluRolePhoneAuthorization
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.PendingScreenResult
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The two listeners hear one statement, but never inherit each other's authority. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class GroupCallPendingScreenTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val chat get() = MigratedDomainStores.chat
    private lateinit var first: String
    private lateinit var second: String
    private lateinit var room: String
    private lateinit var sourceId: String
    private lateinit var call: GroupScreenLifetime
    private lateinit var turn: GroupScreenUtterance

    @Before fun setup() {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        first = MigratedDomainStores.characters.create("甲").characterId
        second = MigratedDomainStores.characters.create("乙").characterId
        room = chat.createGroupConversation("通话测试", listOf(first, second)).id
        call = GroupScreenLifetime(room)
        turn = call.acceptSpeech("窗台的纸是什么颜色")
        sourceId = chat.messages(room).value.last { it.sender == LuluChatMessage.Sender.User }.id
        LuluScreenAwareness.preferences(app).edit().putBoolean(LuluScreenAwareness.CONSENT, false)
            .putBoolean(LuluScreenAwareness.ON_DEMAND, true)
            .putBoolean(LuluScreenAwareness.AUTONOMOUS, true).commit()
        for (id in listOf(first, second)) assertTrue(LuluRolePhoneAuthorization.setGranted(app, id, true))
    }

    @After fun release() { MemoryTestEnvironment.release() }

    private fun member(role: String): GroupScreenMember {
        val source = requireNotNull(captureReplySourceWatermark(room, role, setOf(sourceId)))
        return turn.forMember(role, requireNotNull(source.visibleGroupScene), source)
    }

    private fun proof(role: String) = listOf("$sourceId:group:$role")

    private fun observed(role: String): PendingScreenResult.Gate {
        val owner = member(role)
        val args = JSONObject().put("_handoffToRole", true)
        val pending = requireNotNull(PendingScreenResult.begin(app, role, "turn", "capture_screen",
            args, null, null, ""))
        val result = JSONObject().put("success", true).put("status", "observed")
            .put("packageName", "fixture.display").put("framePendingModel", true)
            .put("frameUserRequested", false).toString()
        val receipt = JSONObject().put("characterId", role).put("requestId", "turn")
            .put("tool", "capture_screen").put("fingerprint", ToolRouter.requestFingerprint("capture_screen", args))
            .put("result", result).toString()
        SharedExperienceTimeline.record("tool-$role-turn", role, "测试", "工具", receipt,
            triggerExtraction = false, source = "tool-router", taskId = "turn",
            evidenceKind = EventEvidenceKind.ToolResult)
        return pending.bind(result) { owner.matches(role, proof(role)) }.also { assertTrue(it()) }
    }

    @Test fun repeatedSpeakerGetsExecutionFactsNotTheStoredOwnerScreen() {
        for (tool in listOf("capture_screen", "read_screen", "phone_ui")) {
            val args = JSONObject().put("_handoffToRole", true)
            if (tool == "phone_ui") args.put("action", "inspect")
            val pending = requireNotNull(PendingScreenResult.begin(app, first, "turn", tool, args,
                null, null, ""))
            val raw = JSONObject().put("success", true).put("status", "observed")
                .put("framePendingModel", true).put("visibleText", "private-body")
                .put("packageName", "private-pkg").put("summary", "private-summary")
                .put("controls", org.json.JSONArray().put(JSONObject().put("description", "private-node")))
                .put("screenRecordId", "record").put("screenRecordSaved", true)
            if (tool == "phone_ui") raw.put("mode", "foreground_accessibility")
            assertNull(pending.replayFacts(raw)) // first delivery retains the live frame and its original gate
            val replay = JSONObject(ToolExecutionStatus.recoveredReceipt(raw.toString(), "then", "turn"))
            val original = replay.toString()
            val facts = requireNotNull(pending.replayFacts(replay))
            assertTrue(facts.getBoolean("success"))
            assertTrue(facts.getBoolean("replayedHistoricalReceipt"))
            assertFalse(facts.getBoolean("executedThisInvocation"))
            assertEquals("observed", facts.getString("status"))
            assertEquals("turn", facts.getString("originalRequestId"))
            assertEquals("then", facts.getString("originalFinishedAt"))
            assertEquals("record", facts.getString("screenRecordId"))
            assertFalse(facts.toString().contains("private-"))
            assertFalse(facts.has("sentToChat"))
            assertEquals(original, replay.toString())
        }
    }

    @Test fun replayPreservesActualPrivateSendAndDoesNotProjectVirtualScreens() {
        val args = JSONObject().put("_handoffToRole", true).put("sendToChat", true)
        val pending = requireNotNull(PendingScreenResult.begin(app, first, "turn", "capture_screen", args,
            null, null, ""))
        val raw = JSONObject().put("success", true).put("status", "observed")
            .put("sentToChat", true).put("conversationId", "inbox").put("evidenceId", "message")
            .put("deliveredMessageIds", org.json.JSONArray().put("message")).put("visibleText", "private-body")
        val replay = JSONObject(ToolExecutionStatus.recoveredReceipt(raw.toString(), "then", "turn"))
        val facts = requireNotNull(pending.replayFacts(replay))
        assertTrue(facts.getBoolean("sentToChat"))
        assertEquals("message", facts.getString("evidenceId"))
        assertEquals("inbox", facts.getString("conversationId"))
        assertEquals("message", facts.getJSONArray("deliveredMessageIds").getString(0))
        assertFalse(facts.toString().contains("private-body"))
        assertNull(PendingScreenResult.begin(app, first, "turn", "background_phone", args, null, null, ""))
        assertNull(pending.replayFacts(replay.put("mode", "independent_virtual_display")))
        replay.remove("mode")
        assertNull(pending.replayFacts(replay.put("success", false)))
    }

    @Test fun revokedMemberStopsBeforeWriteWhilePeerAndItsReceiptSurvive() {
        val a = observed(first)
        val b = observed(second)
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, first, false))
        assertFalse(a.beforeWrite())
        assertFalse(a.terminal().previousWriteStarted)
        assertTrue(b.beforeWrite())
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, first, true))
        assertFalse(a())
        call.end()
        assertFalse(b())
        assertTrue(b.terminal().previousWriteStarted)
        for (id in listOf(first, second)) {
            assertEquals("turn", SharedExperienceTimeline.eventsByIds(id, listOf("tool-$id-turn")).single().taskId)
        }
    }

    @Test fun originalSourceIsPerRoleAndDoesNotRejectAnUnrelatedNewSentence() {
        val a = member(first)
        val b = member(second)
        assertFalse(a.matches(second, proof(second)))
        assertFalse(a.matches(first, proof(second)))
        chat.sendUserMessage(room, "还有另一件事")
        assertTrue(a.matches(first, proof(first)))
        val id = proof(second).single()
        val prior = SharedExperienceTimeline.eventsByIds(second, listOf(id)).single()
        for (text in listOf("更新", prior.content)) {
            SharedExperienceTimeline.record(id, second, prior.channel, prior.speaker, text,
                prior.occurredAt, false, prior.sessionId, prior.source, prior.evidenceKind, prior.taskId)
        }
        assertTrue(a.matches(first, proof(first)))
        assertFalse(b.matches(second, proof(second)))
        chat.appendSystemMessage(room, "[撤回|$sourceId] 这条消息已撤回")
        assertFalse(a.matches(first, proof(first)))
    }

    @Test fun recalledUnansweredLineCannotVetoTheNextIndependentUtterance() {
        val old = observed(first)
        val oldId = sourceId
        chat.appendSystemMessage(room, "[撤回|$oldId] 这条消息已撤回")
        val recalled = recalledMessageIds(chat.messages(room).value)
        assertTrue(turn.includesSource(oldId, recalled))
        assertFalse(old.beforeWrite())
        turn = call.acceptSpeech("现在是另一份材料")
        sourceId = chat.messages(room).value.last { it.sender == LuluChatMessage.Sender.User }.id
        assertFalse(turn.includesSource(oldId, recalled))
        assertTrue(turn.includesSource(sourceId, recalled))
        assertTrue(member(first).matches(first, proof(first)))
        assertFalse(old())
    }

    @Test fun leavingTheRoomInvalidatesAPendingBody() {
        val gate = observed(first)
        val group = requireNotNull(chat.conversations.value.first { it.id == room }.groupChat)
        assertTrue(chat.updateGroupConversation(room, group.copy(ownerIncluded = false)))
        assertFalse(gate.beforeWrite())
        assertFalse(gate.terminal().previousWriteStarted)
    }
}
