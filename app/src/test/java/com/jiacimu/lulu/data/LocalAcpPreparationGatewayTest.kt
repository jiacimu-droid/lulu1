package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ChatReplyTaskManager
import com.jiacimu.lulu.captureReplySourceWatermark
import com.jiacimu.lulu.ai.ModelHttpException
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConnection
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LocalAcpPreparationGatewayTest {
    @Test fun typedAndOrdinary502NeverSendAnotherRequest() = runBlocking {
        MemoryTestEnvironment.release()
        try {
            val context = RuntimeEnvironment.getApplication() as Context
            LuluRepositories.initialize(context)
            MigratedDomainStores.initialize(context)
            SharedExperienceTimeline.initialize(context)
            LuluAiServices.initialize(context)
            for (code in listOf("local_acp_preparation_unacknowledged", "unknown")) {
                MockWebServer().use { server ->
                    server.start(8765)
                    server.enqueue(MockResponse().setResponseCode(502).setHeader("Connection", "close")
                        .setBody("""{"error":{"message":"synthetic gateway failure","code":"$code"}}"""))
                    server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"unexpected retry"},"finish_reason":"stop"}]}"""))
                    val connection = ModelConnection("http://127.0.0.1:8765/v1", "test-only", "agy-default")
                    val result = LuluAiServices.gateway.generate("local-acp-fixture-"+code, "真实现场",
                        "正常回应", "私聊", "test", connectionOverride = connection,
                        contextMode = CompanionContextMode.Full,
                        memoryRequest = UnifiedMemoryRequest(currentInput = "保留这句原话"))
                    assertEquals("$code: ${result.exceptionOrNull()}", 1, server.requestCount)
                    val problem = result.exceptionOrNull()
                    assertNotNull(problem)
                    assertEquals(code == "local_acp_preparation_unacknowledged",
                        problem!!.message.orEmpty().contains("没有自动重发"))
                    val typed = problem as ModelHttpException
                    val expectedVerified = code == "local_acp_preparation_unacknowledged"
                    assertEquals(expectedVerified, typed.verifiedLocalAcpPreparationFailure)
                    val owner = MigratedDomainStores.characters.create("合成错误通知角色-$code").characterId
                    ProactivePerceptionPolicyStore.update(owner) { it.copy(enabled = false) }
                    val thread = MigratedDomainStores.chat.ensureConversation(owner, "独立通知对照").id
                    val chat = MigratedDomainStores.chat
                    val store = ChatReplyTaskManager.TaskContext(thread, {})
                    if (expectedVerified) {
                        fun scope(id: String): ChatReplyTaskManager.LocalAcpPreparationNotice =
                            ChatReplyTaskManager.beginLocalAcpNoticeAttempt(
                                captureReplySourceWatermark(thread, owner, setOf(id))!!,
                                OnlineChatBatchStore.userBubbleVersion(owner))
                        val first = chat.sendUserMessage(thread, "第一条原话")
                        val old = scope(first.id)
                        store.reportVerifiedLocalAcpPreparation(typed, old)
                        val state = ChatReplyTaskManager.state(thread)
                        assertTrue(ChatReplyTaskManager.noticeText(state, owner, old.bubbleVersion, true)!!.contains("没有自动重发"))
                        val automaticReview = scope(first.id)
                        val stillShown = ChatReplyTaskManager.state(thread)
                        assertEquals(state.errorId, stillShown.errorId)
                        assertNotNull(ChatReplyTaskManager.noticeText(stillShown, owner, old.bubbleVersion, true))
                        store.reportVerifiedLocalAcpPreparation(typed, old)
                        assertEquals(stillShown.errorId, ChatReplyTaskManager.state(thread).errorId)
                        store.reportVerifiedLocalAcpPreparation(typed, automaticReview)
                        assertTrue(ChatReplyTaskManager.state(thread).errorId > stillShown.errorId)

                        assertNull(ChatReplyTaskManager.noticeText(state, "different-role", old.bubbleVersion, true))
                        assertNull(ChatReplyTaskManager.noticeText(state, owner, old.bubbleVersion, false))
                        assertNull(ChatReplyTaskManager.state("different-thread").lastError)
                        val second = chat.sendUserMessage(thread, "第二条覆盖第一条")
                        assertNull(ChatReplyTaskManager.noticeText(state, owner, old.bubbleVersion, true))
                        val later = scope(second.id)
                        val latest = scope(second.id)
                        store.reportVerifiedLocalAcpPreparation(typed, latest)
                        val latestState = ChatReplyTaskManager.state(thread)
                        store.reportVerifiedLocalAcpPreparation(typed, later)
                        store.reportVerifiedLocalAcpPreparation(typed, old)
                        assertEquals(latestState.errorId, ChatReplyTaskManager.state(thread).errorId)
                        assertTrue(chat.editMessage(second.id, "第二条已更正"))
                        assertNull(ChatReplyTaskManager.noticeText(latestState, owner, latest.bubbleVersion, true))
                        assertTrue(chat.editMessage(second.id, "第二条覆盖第一条"))
                        assertNull(ChatReplyTaskManager.noticeText(latestState, owner, latest.bubbleVersion, true))
                        val afterEdit = scope(second.id)
                        store.reportVerifiedLocalAcpPreparation(typed, afterEdit)
                        val afterEditState = ChatReplyTaskManager.state(thread)
                        assertNotNull(ChatReplyTaskManager.noticeText(afterEditState, owner, afterEdit.bubbleVersion, true))
                        assertTrue(chat.deleteMessage(second.id))
                        assertNull(ChatReplyTaskManager.noticeText(afterEditState, owner, afterEdit.bubbleVersion, true))
                        val generic = scope(first.id)
                        store.reportError("较新的普通错误")
                        val latestGeneric = ChatReplyTaskManager.state(thread)
                        store.reportVerifiedLocalAcpPreparation(typed, generic)
                        assertEquals(latestGeneric.errorId, ChatReplyTaskManager.state(thread).errorId)
                    }
                    // Untrusted text may contain the entire visible message.
                    store.reportError("反重力没有确认首段上下文，未发正式回复，也没有自动重发。原始消息和记忆保留。")
                    val normal = ChatReplyTaskManager.state(thread)
                    assertNull(normal.localAcpPreparationNotice)
                    assertFalse(ChatReplyTaskManager.noticeText(normal, owner, 41L, true)!!.contains("没有自动重发"))

                }
            }
        } finally { MemoryTestEnvironment.release() }
    }
    @Test fun declared413CanRepostOnlyOnceBeforeAnyModelDispatch() = runBlocking {
        MemoryTestEnvironment.release()
        try {
            val context = RuntimeEnvironment.getApplication() as Context
            LuluRepositories.initialize(context)
            MigratedDomainStores.initialize(context)
            SharedExperienceTimeline.initialize(context)
            LuluAiServices.initialize(context)
            MockWebServer().use { server ->
                server.start(8765)
                repeat(2) {
                    server.enqueue(MockResponse().setResponseCode(413).setHeader("Connection", "close")
                        .setBody("""{"error":{"message":"synthetic early local limit","code":"local_acp_prompt_too_large"}}"""))
                }
                server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"unexpected third attempt"},"finish_reason":"stop"}]}"""))
                val connection = ModelConnection("http://127.0.0.1:8765/v1", "test-only", "agy-default")
                val facts = "【较早观测】\n" + "可再读取的非当轮材料\n".repeat(3000)
                val result = LuluAiServices.gateway.generate("local-acp-projected-fixture", facts,
                    "当轮电话原话", "电话回复", "test", connectionOverride = connection,
                    contextMode = CompanionContextMode.Full,
                    memoryRequest = UnifiedMemoryRequest(currentInput = "当轮电话原话"))
                assertTrue(result.isFailure)
                assertEquals(2, server.requestCount)
                val first = server.takeRequest().body.readUtf8()
                val second = server.takeRequest().body.readUtf8()
                assertTrue(second.toByteArray().size < first.toByteArray().size)
                assertTrue(second.contains("当轮电话原话"))
            }
        } finally { MemoryTestEnvironment.release() }
    }
}
