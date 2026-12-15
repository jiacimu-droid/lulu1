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

    private fun repeatReceipt(tool: String = "capture_screen", sent: Boolean = true,
            mode: String = "", action: String = "inspect", album: Boolean = false): com.jiacimu.lulu.data.SharedTimelineEvent {
        val task = "reply-$sourceId:group:$first"
        val request = JSONObject().put("_handoffToRole", true).put("sendToChat", sent)
        if (tool == "phone_ui") request.put("action", action)
        if (album) request.put("saveToAlbum", true)
        val result = JSONObject().put("success", true).put("status", "observed")
            .put("visibleText", "sensitive-screen-words").put("packageName", "sensitive-pkg")
            .put("controls", "sensitive-control").put("screenRecordId", "record-42")
        if (mode.isNotEmpty()) result.put("mode", mode)
        if (sent) result.put("sentToChat", true).put("evidenceId", "private-message-42").put("conversationId", "private-room")
        else result.put("framePendingModel", true)
        val row = JSONObject().put("characterId", first).put("requestId", task).put("tool", tool)
            .put("fingerprint", ToolRouter.requestFingerprint(tool, request)).put("result", result.toString())
        return com.jiacimu.lulu.data.SharedTimelineEvent("tool-$first-$task", first, "实际工具执行",
            "执行器", row.toString(), java.time.Instant.now(), source = "tool-router",
            evidenceKind = EventEvidenceKind.ToolResult, taskId = task)
    }

    @Test fun aRecalledCallReceiptDoesNotReinsertScreenBodyOrRewriteThePhoto() {
        val callMember = member(first)
        val event = repeatReceipt()
        val raw = event.content
        val picture = event.copy(id = "private-message-42", source = "message", channel = "私聊",
            evidenceKind = EventEvidenceKind.CharacterStatement, content = "private-image-reference", taskId = "")
        val memory = com.jiacimu.lulu.data.UnifiedMemoryContext(characterId = first,
            sourceEvents = listOf(event), recentEvents = listOf(picture, event),
            recentTurns = listOf(com.jiacimu.lulu.data.RecentSemanticTimeline.Turn("recent",
                com.jiacimu.lulu.data.RecentSemanticTimeline.Kind.SPEECH, listOf(picture, event))))
        val view = callMember.workingHistory(first, memory)
        assertSame(picture, view.recentEvents.first())
        assertSame(picture, view.recentTurns.single().events.first())
        val receipt = view.sourceEvents.single()
        assertEquals(receipt, view.recentTurns.single().events.last())
        assertEquals(receipt, view.recentEvents.last())
        assertEquals(event, receipt.copy(content = raw))
        assertFalse(receipt.content.contains("sensitive-"))
        assertTrue(receipt.content.contains("private-message-42"))
        assertTrue(receipt.content.contains("record-42"))
        val budget = com.jiacimu.lulu.data.PromptContextBudget(24, 2000, 5000, 3800, false, false, 0, false)
        fun render(context: com.jiacimu.lulu.data.UnifiedMemoryContext) =
            com.jiacimu.lulu.data.MemoryWorkingSet.assemble(context, emptyList(), emptyList(), budget, "")
                .sections.values.joinToString("\n")
        assertTrue(render(memory).contains("sensitive-screen-words"))
        assertFalse(render(view).contains("sensitive-"))
        val onlyRecall = view.copy(recentEvents = emptyList(), recentTurns = emptyList())
        assertFalse(render(onlyRecall).contains("sensitive-"))
        assertTrue(render(onlyRecall).contains("record-42"))
        assertEquals(raw, memory.sourceEvents.single().content)
    }

    @Test fun onlyThatMemberAndThatHandoffCanProjectTheHistory() {
        val actor = member(first)
        val original = repeatReceipt()
        fun memoryOf(event: com.jiacimu.lulu.data.SharedTimelineEvent) =
            com.jiacimu.lulu.data.UnifiedMemoryContext(characterId = first, sourceEvents = listOf(event))
        val memory = memoryOf(original)
        assertSame(memory, member(second).workingHistory(first, memory))
        assertSame(memory, actor.workingHistory(second, memory))
        for (event in listOf(repeatReceipt("read_screen", sent = false),
                repeatReceipt("phone_ui", sent = false, mode = "foreground_accessibility"))) {
            val projected = actor.workingHistory(first, memoryOf(event)).sourceEvents.single()
            assertFalse(projected.content.contains("sensitive-"))
            assertFalse(projected.content.contains("sentToChat"))
        }
        for (event in listOf(original.copy(id = "another-request"), original.copy(source = "message"),
                original.copy(taskId = "another-task"), original.copy(characterId = second),
                repeatReceipt("phone_ui", mode = "independent_virtual_display"),
                repeatReceipt("phone_ui", mode = "foreground_accessibility", action = "tap"),
                repeatReceipt("background_phone"), repeatReceipt("web_search"), repeatReceipt(album = true))) {
            val given = memoryOf(event)
            assertSame(event, actor.workingHistory(first, given).sourceEvents.single())
        }
    }

    @Test fun laterCallRequiresThatReceiptsOwnVersionedGroupCause() {
        val live = member(first)
        val origin = "old-source:group:$first"
        val task = "reply-$origin"
        val current = repeatReceipt()
        val prior = current.copy(id = "tool-$first-$task", taskId = task)
        val row = JSONObject(prior.content).put("requestId", task)
            .put("causeEvidenceId", origin).put("causeEvidenceRevision", 3L)
        fun recalled(input: JSONObject, base: com.jiacimu.lulu.data.SharedTimelineEvent = prior): String {
            val ctx = com.jiacimu.lulu.data.UnifiedMemoryContext(characterId = first,
                sourceEvents = listOf(base.copy(content = input.toString())))
            return live.workingHistory(first, ctx).sourceEvents.single().content
        }
        val history = recalled(row)
        assertFalse(history.contains("sensitive-"))
        assertTrue(history.contains("private-message-42"))
        val unproven = JSONObject(row.toString())
        unproven.put("result", JSONObject(row.getString("result")).apply { remove("evidenceId") }.toString())
        assertFalse(recalled(unproven).contains("sentToChat"))
        assertFalse(recalled(unproven).contains("sensitive-"))
        for (bad in listOf(JSONObject(row.toString()).put("causeEvidenceRevision", 0),
                JSONObject(row.toString()).put("causeEvidenceId", "other:group:$first"),
                JSONObject(row.toString()).put("characterId", second),
                JSONObject(row.toString()).put("fingerprint", "capture_screen:{}"))) {
            assertEquals(bad.toString(), recalled(bad))
        }
        for (notHere in listOf("owner-private", "old-source:group:$second")) {
            val other = JSONObject(row.toString()).put("causeEvidenceId", notHere).put("requestId", "reply-$notHere")
            val untouched = prior.copy(id = "tool-$first-reply-$notHere", taskId = "reply-$notHere")
            assertEquals(other.toString(), recalled(other, untouched))
        }
    }
}
