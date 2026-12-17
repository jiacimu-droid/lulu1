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
class OnlineGrowthEvidenceProjectionTest {
    @Test fun sharedFollowUpReachesTheRealOwnerTurnOnceWithEveryFeedbackId() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        val role = "synthetic-growth-wire-role"
        val persona = "合成人设：总会绕过大路去看紫色纸鹤，也愿意听人把话说完。"
        val current = "合成主人原话：今天窗外有一棵松树。"
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成角色", persona = persona))
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "合成证据私聊")
        val past = Instant.now().minusSeconds(120)
        val feedback = listOf("你说话太官方。", "你把我弱化了。", "不要替我决定。", "我不敢信任你。")
        val followUp = (1..3).map { n -> "合成后续证据${n}：" + "窗边有松树和纸鹤".repeat(13) }
        feedback.forEachIndexed { i, raw ->
            SharedExperienceTimeline.record("growth-wire-fb-$i", role, "电话", "用户", raw, past.plusSeconds(i.toLong()),
                triggerExtraction = false, sessionId = "synthetic-call", source = "synthetic-test-call",
                evidenceKind = EventEvidenceKind.UserStatement)
        }
        followUp.forEachIndexed { i, raw ->
            SharedExperienceTimeline.record("growth-wire-follow-$i", role, "电话", "角色", raw, past.plusSeconds(10L + i),
                triggerExtraction = false, sessionId = "synthetic-call", source = "synthetic-test-call",
                evidenceKind = EventEvidenceKind.CharacterStatement)
        }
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
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            chat.sendUserMessage(room.id, current)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            val prefs = app.getSharedPreferences("lulu_online_chat_batches", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putLong("due:$role", System.currentTimeMillis() - 20L).commit())
            val expectedDialogue = SharedExperienceTimeline.all(role).filter {
                it.occurredAt.isAfter(past.plusSeconds(3)) &&
                    it.evidenceKind in setOf(EventEvidenceKind.UserStatement, EventEvidenceKind.CharacterStatement)
            }.takeLast(3).map { it.content.take(140) }
            assertEquals(3, expectedDialogue.size)
            ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息",
                targetCharacterId = role, force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                onlineRevision = batch.revision, requiresUnread = true)
            val request = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/chat/completions", request.path)
            assertEquals(1, mock.requestCount)
            val payload = request.body.readUtf8()
            val messages = JSONObject(payload).getJSONArray("messages")
            val texts = (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
            assertEquals(current, texts.last())
            assertTrue(texts.any { persona in it })
            assertTrue(chat.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character &&
                replyText in it.content })
            val evidence = texts.joinToString("\n").lineSequence()
                .dropWhile { !it.startsWith("【关系反馈的真实演进") }
                .takeWhile { !it.startsWith("真正改进要由后续言行") }.toList()
            val links = evidence.filter { "后续真实对话（" in it }
            val expectedIds = feedback.indices.map { "growth-wire-fb-$it" }
            feedback.zip(expectedIds).forEach { (raw, id) ->
                assertTrue(evidence.any { "证据ID=$id" in it && "用户原话=$raw" in it })
            }
            val wireBytes = payload.toByteArray(Charsets.UTF_8).size
            val bodyBytes = texts.sumOf { it.toByteArray(Charsets.UTF_8).size }
            val evidenceBytes = evidence.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
            println("GROWTH_WIRE_AB wire=$wireBytes text=$bodyBytes evidence=$evidenceBytes dialogueCopies=${links.size}")
            assertEquals(1, links.size)
            expectedIds.forEach { assertTrue(it in links.single()) }
            expectedDialogue.forEach { assertTrue(it in links.single()) }
        }
    }
}
