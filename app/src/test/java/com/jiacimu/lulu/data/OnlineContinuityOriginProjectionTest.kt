package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.ToolDecision
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class OnlineContinuityOriginProjectionTest {
    @Test fun longPriorBubblesAreSentOnceAndContinuityPointsToTheActualDialogue() =
        verifyWorker(rejectForPressure = false)

    @Test fun existingPressureRetryRetainsBothReferencedOriginals() =
        verifyWorker(rejectForPressure = true)

    private fun verifyWorker(rejectForPressure: Boolean) = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        val role = "synthetic-continuity-wire-${if (rejectForPressure) "pressure" else "primary"}"
        val persona = "合成人设：总会绕过大路去看紫色纸鹤，也愿意听人把话说完。"
        val current = "合成主人原话：今天窗外有一棵松树。"
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成角色", persona = persona))
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成证据私聊")
        val oldUser = "合成用户旧原话：" + "窗边的松树留住一点晚光。".repeat(160)
        val oldReply = "合成角色旧原话：" + "我回头时发现纸鹤还在抽屉里。".repeat(125)
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake,
            "合成私聊准备", perceiveNow = false)
        val additionalSources = (1..4).map { n ->
            val msg = chat.sendUserMessage(room.id, "合成旧消息序号$n：" + "在纸本里记录一处明确色调。".repeat(46))
            CompanionOnlineStore.markSeen(role, CompanionOnlineStore.unreadChatSnapshot(role))
            chat.appendCharacterMessage(room.id, "我记得那处色调$n。", role)
            msg
        }
        val oldUserBubble = chat.sendUserMessage(room.id, oldUser)
        val before = CompanionOnlineStore.unreadChatSnapshot(role)
        assertTrue(oldUserBubble.id in before.messageIds)
        CompanionOnlineStore.markSeen(role, before)
        val oldReplyBubble = chat.appendCharacterMessage(room.id, oldReply, role)
        val timeline = SharedExperienceTimeline.eventsByIds(role, listOf(oldUserBubble.id, oldReplyBubble.id))
        assertEquals(setOf(oldUserBubble.id, oldReplyBubble.id), timeline.map { it.id }.toSet())
        assertTrue(timeline.all { it.sessionId == room.id && it.revision == 1L })
        Thread.sleep(5)
        UserInteractionPresenceStore.setAppVisible(false)
        UserInteractionPresenceStore.setConversation("irrelevant-room")
        MockWebServer().use { mock ->
            mock.start()
            val connections = LuluAiServices.connectionStore
            val cfg = connections.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = connections.addArchive(cfg.id, "fixture-local-model")
            connections.selectArchive(archive.id, ModelUsage.Chat)
            val replyText = "松树会不会给纸鹤挡一点风？"
            val choice = JSONObject().put("action", "message").put("text", replyText).put("reason", "合成直接回应")
            val response = JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
            if (rejectForPressure) mock.enqueue(MockResponse().setResponseCode(503)
                .setBody("""{"error":{"message":"Relay request body memory guard"}}"""))
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            chat.sendUserMessage(room.id, current)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            val prefs = app.getSharedPreferences("lulu_online_chat_batches", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putLong("due:$role", System.currentTimeMillis() - 20L).commit())
            val unread = CompanionOnlineStore.unreadChatSnapshot(role)
            assertFalse(oldUserBubble.id in unread.messageIds)
            assertEquals(setOf(room.id), unread.conversationIds)
            ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息",
                targetCharacterId = role, force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                onlineRevision = batch.revision, requiresUnread = true)
            val attempts = if (rejectForPressure) 2 else 1
            assertEquals(attempts, mock.requestCount)
            val payloads = (1..attempts).map {
                val request = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/v1/chat/completions", request.path)
                request.body.readUtf8()
            }
            if (rejectForPressure) assertTrue(payloads.last().length < payloads.first().length)
            assertTrue(chat.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character &&
                replyText in it.content })
            payloads.forEachIndexed { index, payload ->
                assertWire(payload, persona, current, oldUser, oldReply, oldUserBubble.id, oldReplyBubble.id,
                    if (index == 0) "primary" else "pressure", additionalSources)
            }
        }
    }

    private fun assertWire(payload: String, persona: String, current: String, oldUser: String, oldReply: String,
                           oldUserId: String, oldReplyId: String, label: String,
                           additionalSources: List<LuluChatMessage>) {
        val messages = JSONObject(payload).getJSONArray("messages")
        val texts = (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
        assertEquals(current, texts.last())
        assertTrue(texts.any { persona in it })
        val wireRows = (0 until messages.length()).map { i -> messages.getJSONObject(i).let {
            it.getString("role") to it.getString("content")
        } }
        assertEquals(1, wireRows.count { it == ("user" to oldUser) })
        assertEquals(1, wireRows.count { it == ("assistant" to oldReply) })
        val continuity = texts.joinToString("\n").lineSequence()
            .dropWhile { !it.startsWith("【人物连续性锚点") }.drop(1)
            .takeWhile { !it.startsWith("【") && it.isNotBlank() }.toList()
        assertTrue(continuity.any { "距上一条真实双方互动" in it })
        val userRow = continuity.single { it.startsWith("用户上一次真实说过：") }
        val ownRow = continuity.single { it.startsWith("角色自己上一次真实说过：") }
        assertTrue("场景：私聊" in ownRow)
        println("CONTINUITY_WIRE_AB route=$label wire=${payload.toByteArray(Charsets.UTF_8).size} " +
            "text=${texts.sumOf { it.toByteArray(Charsets.UTF_8).size }} " +
            "twoAnchors=${(userRow + ownRow).toByteArray(Charsets.UTF_8).size}")
        assertTrue("prior user text remains duplicated", oldUser !in userRow)
        assertTrue("prior actor text remains duplicated", oldReply !in ownRow)
        assertTrue("倒数第1条用户发言" in userRow && oldUserId in userRow)
        assertTrue("倒数第1条角色发言" in ownRow && oldReplyId in ownRow)
        val activity = texts.joinToString("\n").lineSequence()
            .firstOrNull { it.contains("｜用户真实消息ID=$oldUserId｜") }
        if (label == "primary") assertNotNull("original receipt indexing must remain", activity)
        activity?.let {
            assertTrue(it.contains("已看见/已回应") && it.contains("私聊历史倒数第1条用户原话"))
            assertFalse(oldUser.take(500) in it)
        }
        var additionalOmittedBytes = 0
        var retainedReferences = 0
        for (original in additionalSources) {
            assertEquals(1, wireRows.count { it == ("user" to original.content) })
            val ref = texts.asSequence().flatMap(String::lineSequence)
                .firstOrNull { it.contains("｜用户真实消息ID=${original.id}｜") }
            if (label == "primary") assertNotNull("must retain source ID and reply state", ref)
            if (ref != null) {
                val pointer = ref.substringAfterLast('｜')
                assertTrue(pointer.startsWith("见本轮新消息前私聊历史倒数第"))
                assertTrue(ref.contains("已看见/已回应"))
                additionalOmittedBytes += original.content.take(500).toByteArray(Charsets.UTF_8).size -
                    pointer.toByteArray(Charsets.UTF_8).size
                retainedReferences++
            }
        }
        println("ACTIVITY_COPY_EXTRA route=$label sources=" + retainedReferences +
            " netAvoidedTextBytes=" + additionalOmittedBytes)
        println("ACTIVITY_COPY_WIRE route=$label activityBytes=" +
            (activity?.toByteArray(Charsets.UTF_8)?.size ?: 0) +
            " duplicatePreviewBytes=" + oldUser.take(500).toByteArray(Charsets.UTF_8).size)

    }
}
