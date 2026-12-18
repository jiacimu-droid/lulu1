package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.SemanticBubbleSeparator
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.time.Instant
import java.util.UUID

/** Local HTTP model stub, real perception decision, dispatch and stores. */
internal suspend fun runPrivateAudienceTurn(app: Context, role: String, room: String, choice: JSONObject,
    ownerText: String = "现在有什么新鲜事？",
): String {
    MigratedDomainStores.chat.sendUserMessage(room, ownerText)
    OnlineChatBatchStore.cancel(app, role)
    val batch = OnlineChatBatchStore.onUserBubble(app, role,
        atMillis = System.currentTimeMillis() - OnlineChatBatchStore.QUIET_MILLIS - 1_000L)
    val server = MockWebServer()
    val body = JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
    server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
            if (server.requestCount == 1) MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString())
            else MockResponse().setResponseCode(400)
    }
    server.start()
    try {
        val store = LuluAiServices.connectionStore
        val config = store.saveConfiguration(null, "audience-${UUID.randomUUID()}", server.url("/").toString(), "test")
        val archive = store.addArchive(config.id, "test")
        ScopedModelSelections.initialize(app)
        ScopedModelSelections.selectCharacterChatArchive(role, archive.id, store.library.value)
        ProactivePerceptionRuntime.runDueCycle(app, "私聊新消息", role, force = true,
            onlineRevision = batch.revision, requiresUnread = true)
        assertEquals(1, server.requestCount)
        return requireNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8()
    } finally {
        OnlineChatBatchStore.cancel(app, role)
        server.shutdown()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PrivateReplyAudienceTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val chat get() = MigratedDomainStores.chat

    @Before fun setup() {
        MemoryTestEnvironment.release()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
    }

    @After fun close() = MemoryTestEnvironment.release()

    private fun role(): String {
        val actor = MigratedDomainStores.characters.create("合成角色-${UUID.randomUUID()}")
        DigitalLifeProfileStore.registerNewLife(actor.characterId, actor.displayName, "数字生命", Instant.now())
        return actor.characterId
    }

    @Test(timeout = 60_000) fun ordinaryPrivateRequestSharesGameAndCallGuidesWithoutDroppingCapabilities() = runBlocking {
        val actor = role()
        val role = MigratedDomainStores.characters.get(actor)
        // This fixture explicitly grants outgoing calls. Otherwise the actual
        // tool table correctly omits start_call and the fallback keeps its guide.
        MigratedDomainStores.characters.update(role.copy(
            contactPolicy = role.contactPolicy.copy(proactiveCallsEnabled = true)))
        val room = chat.ensureConversation(actor, "合成真实私聊")
        val owner = "不急，你按自己的意思决定。"
        val request = runPrivateAudienceTurn(app, actor, room.id,
            JSONObject().put("action", "message").put("text", "好，我听见了。"), owner)
        val messages = JSONObject(request).getJSONArray("messages")
        val wire = (0 until messages.length()).joinToString("\n") {
            messages.getJSONObject(it).optString("content")
        }
        val game = CompanionActionRuntime.gameInvitationCapabilityGuide
        val call = com.jiacimu.lulu.CallOpeningTurn.incomingLineContract
        assertEquals(1, Regex(Regex.escape(game)).findAll(wire).count())
        assertEquals(1, Regex(Regex.escape(call)).findAll(wire).count())
        assertTrue(wire.contains("- start_call，args="))
        assertTrue(wire.contains("mediaMode"))
        assertTrue(wire.contains("gameId"))
        assertTrue(wire.contains("【候选工具调用参数】"))
        assertTrue(wire.contains("想邀请时可选 action=game_invite"))
        assertTrue(wire.contains("来电开场契约见本轮任务指令。"))
        assertTrue(wire.contains("送达回执见本轮任务指令的【可执行的共同游戏邀请】"))
        assertEquals(owner, messages.getJSONObject(messages.length() - 1).getString("content"))
        assertTrue(chat.recordedMessages(room.id).any { it.content == "好，我听见了。" })
    }

    @Test(timeout = 60_000) fun workshopUnknownAndFirsthandFeedbackReachTheSamePrivateRequest() = runBlocking {
        val explanation = "打开未知不代表未打开；用户明确说看过是本人反馈，不代表已读完或喜欢"
        for ((hasWork, ownerText) in listOf(true to "我已经看过这份作品了。",
            true to "我还没看这份作品。", false to "我们聊点别的吧。")) {
            val actor = role()
            val room = chat.ensureConversation(actor, "合成工坊反馈")
            if (hasWork) {
                val result = JSONObject(ToolRouter.execute(app, actor, "self_workshop", JSONObject()
                    .put("op", "work_create").put("title", "合成作品").put("text", "合成正文")
                    .put("publish", true), requestId = "workshop-feedback-fixture-$actor"))
                assertTrue(result.toString(), result.optBoolean("success"))
                assertTrue(chat.recordedMessages(room.id).any { it.content == result.getString("chatCard") })
            }
            fun workState() = CharacterLifeStore.state(actor).optJSONArray("workshopHtmlWorks")?.toString()
            val before = workState()
            val withoutWorkshop = CompanionActionRuntime.sharedDecisionCapabilities(app, actor, selected = emptySet())
            val request = runPrivateAudienceTurn(app, actor, room.id, JSONObject()
                .put("action", "message").put("text", "收到当前反馈。"), ownerText)
            assertTrue(request.contains(ownerText))
            assertEquals(hasWork, request.contains(explanation))
            assertEquals(hasWork, withoutWorkshop.contains(explanation))
            assertFalse(withoutWorkshop.contains("work_resend"))
            assertEquals(hasWork, request.contains("已送达私聊（是否打开未知）"))
            assertEquals(before, workState())
        }
    }

    private suspend fun route(action: String) {
        val actor = role()
        val peer = role()
        val owner = chat.ensureConversation(actor, "单人")
        val group = chat.createGroupConversation("合成小组", listOf(actor, peer))
        val other = chat.createGroupConversation("另一组", listOf(actor, peer))
        val userOnly = "只告诉你这件事。"
        val groupOnly = "大家早上好！"
        val postOnly = "今天去公园了。"
        val primary = JSONObject().put("action", action).put("reason", "分别回应")
        val steps = JSONArray()
        if (action == "message") {
            primary.put("text", userOnly)
            steps.put(JSONObject().put("action", "group_message").put("text", groupOnly).put("groupId", group.id))
            steps.put(JSONObject().put("tool", "publish_moment").put("args", JSONObject().put("text", postOnly)))
        } else {
            if (action == "group_message") primary.put("text", groupOnly).put("groupId", group.id)
            else primary.put("text", postOnly)
            steps.put(JSONObject().put("tool", "send_private_message").put("args", JSONObject().put("text", userOnly)))
        }
        runPrivateAudienceTurn(app, actor, owner.id, primary.put("steps", steps))
        fun lines(id: String) = chat.recordedMessages(id).filter {
            it.sender == LuluChatMessage.Sender.Character && it.authorCharacterId == actor
        }.map { it.content }
        assertEquals(if (action == "moment") emptyList() else listOf(groupOnly), lines(group.id))
        assertTrue(lines(other.id).isEmpty())
        val posts = MomentsStore.posts.value.filter { it.authorCharacterId == actor }.map { it.content }
        assertEquals(if (action == "group_message") emptyList() else listOf(postOnly), posts)
        assertEquals(listOf(userOnly), lines(owner.id))
        val tools = SharedExperienceTimeline.all(actor).filter { it.channel == "实际工具执行" }
            .map { JSONObject(it.content) }.filter { JSONObject(it.getString("result")).optBoolean("success") }
            .map { it.getString("tool") }
        assertEquals(when (action) {
            "message" -> listOf("send_private_message", "send_group_message", "publish_moment")
            "moment" -> listOf("publish_moment", "send_private_message")
            else -> listOf("send_group_message", "send_private_message")
        }, tools)
    }

    @Test(timeout = 60_000) fun groupSpeechCannotInheritPrivateStep() = runBlocking { route("group_message") }
    @Test(timeout = 60_000) fun socialPostCannotInheritPrivateStep() = runBlocking { route("moment") }
    @Test(timeout = 60_000) fun privatePrimaryPreservesDistinctPublicSteps() = runBlocking { route("message") }

    @Test(timeout = 60_000) fun anIneligibleGroupCannotBorrowThePrivateRoomOrSatisfyADependency() = runBlocking {
        val actor = role()
        val room = chat.ensureConversation(actor, "私聊")
        val forbidden = chat.createGroupConversation("未加入", listOf(role(), role()))
        val steps = JSONArray()
            .put(JSONObject().put("action", "message").put("text", "只有群里成功后才说。")
                .put("requiresPreviousSuccess", true))
            .put(JSONObject().put("action", "message").put("text", "单独告诉你。"))
        runPrivateAudienceTurn(app, actor, room.id, JSONObject().put("action", "group_message")
            .put("text", "给指定群。").put("groupId", forbidden.id).put("steps", steps))
        assertTrue(chat.recordedMessages(forbidden.id).none { it.authorCharacterId == actor })
        assertEquals(listOf("单独告诉你。"), chat.recordedMessages(room.id)
            .filter { it.sender == LuluChatMessage.Sender.Character }.map { it.content })
        val receipts = SharedExperienceTimeline.all(actor).filter { it.channel == "实际工具执行" }.map {
            val entry = JSONObject(it.content)
            entry.getString("tool") to JSONObject(entry.getString("result")).optBoolean("success")
        }
        assertEquals(listOf("send_group_message" to false, "send_private_message" to true), receipts)
    }

    @Test(timeout = 60_000) fun mailForAnotherRoleIsNotAnOwnerReply() = runBlocking {
        checkMail("step")
    }

    @Test(timeout = 60_000) fun flatMailHasNoImplicitOwnerReply() = runBlocking {
        checkMail("flat")
    }

    @Test(timeout = 60_000) fun ownerBubblesCannotDisplaceThePeerLetter() = runBlocking {
        checkMail("outer")
    }

    private suspend fun checkMail(form: String) {
        val actor = role()
        val peer = role()
        val room = chat.ensureConversation(actor, "私聊")
        ResidentSocialMailbox.initialize(app)
        assertTrue(MomentFriendAccess.setFriends(actor, peer, true))
        val mail = JSONObject().put("action", "tool").put("tool", "send_character_message")
        if (form == "flat") mail.put("targetCharacterId", peer).put("text", "给朋友的私信。")
        else {
            mail.put("args", JSONObject().put("targetCharacterId", peer).put("text", "给朋友的私信。"))
            if (form == "outer") mail.put("bubbles", JSONArray().put("给你的回复。"))
            else mail.put("steps", JSONArray().put(JSONObject().put("action", "message").put("text", "给你的回复。")))
        }
        runPrivateAudienceTurn(app, actor, room.id, mail)
        assertEquals(listOf("给朋友的私信。"), ResidentSocialMailbox.historyForInspection(peer)
            .filter { it.fromId == actor }.map { it.content })
        assertEquals(if (form == "flat") emptyList() else listOf("给你的回复。"), chat.recordedMessages(room.id)
            .filter { it.sender == LuluChatMessage.Sender.Character }.map { it.content })
    }

    @Test fun aPublicStepBeforePrivateSpeechKeepsItsPosition() {
        val steps = JSONArray().put(JSONObject().put("action", "group_message").put("groupId", "room")
            .put("text", "大家早上好。")).put(JSONObject().put("action", "message").put("text", "之后再聊。"))
        val result = singlePrivateInboundReply("先回答你。", steps)
        assertEquals(steps.toString(), result.actions.toString())
        assertEquals("先回答你。", result.text)
    }

    @Test fun aShortVoiceIsNotAnAccidentalMirrorOfPartOfASentence() {
        val voice = JSONObject().put("tool", "send_private_message")
            .put("args", JSONObject().put("text", "在。").put("bubbleDeliveries", JSONArray().put("voice"))
                .put("bubbleSpeechTracks", JSONArray().put("在。")))
        val spoken = singlePrivateInboundReply("你以为我不在。", JSONArray().put(voice))
        assertEquals("你以为我不在。" + SemanticBubbleSeparator + "在。", spoken.text)
        assertEquals(listOf("voice"), spoken.addedModes)
        assertEquals(listOf("在。"), spoken.addedTracks)
        val split = JSONArray().put(JSONObject().put("action", "message").put("text", "你以为我不")).put(voice)
        assertEquals("你以为我不在。", singlePrivateInboundReply("你以为我不在。", split).text)
        assertEquals(setOf(0, 1), mirroredPrivateReplyStepIndices(split, "你以为我不在。"))
    }

    @Test fun aPlanOrConditionalEffectSurvivesBothMirrorChecks() {
        val plain = "我要出门了。"
        val scheduled = JSONObject().put("action", "message").put("text", plain).put("planId", "plan-1")
        val conditional = JSONObject().put("action", "message").put("text", plain).put("requiresPreviousSuccess", true)
        val steps = JSONArray().put(scheduled).put(conditional)
        val plan = singlePrivateInboundReply(plain, steps)
        assertEquals(0, plan.absorbedSends)
        assertEquals(steps.toString(), plan.actions.toString())
        assertTrue(mirroredPrivateReplyStepIndices(steps, plain).isEmpty())
    }
}
