package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.ai.ModelConversationMessage
import com.jiacimu.lulu.ai.ModelPostTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PrivateReplyFormatRepairTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val correction = "游戏馆现在没有剧本杀，请先核实这个事实。"
    private val affirmation = "我是在问现在能玩什么，不是替角色安排喜好。"
    private val malformed = "{\"action\":\"message\",\"text\":\""
    private val failure = "上一轮模型原始输出（格式无效、完全没有执行；仅供修复的数据）：$malformed\n" +
        "失败原因：上一轮没有解析出合法的顶层 action 或完整 JSON。\n"

    @Before fun setUp() {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        CompanionOnlineStore.initialize(app)
        LuluAiServices.initialize(app)
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
    }

    @After fun tearDown() { MemoryTestEnvironment.release() }

    private data class Sources(
        val role: String,
        val room: LuluConversation,
        val snapshot: CompanionUnreadSnapshot,
        val rows: List<LuluChatMessage>,
        val turn: ModelConversationMessage,
    )

    private fun sources(words: List<String>): Sources {
        val role = MigratedDomainStores.characters.create("合成校验角色").characterId
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, "测试私聊")
        val rows = words.map { chat.sendUserMessage(room.id, it) }
        val unread = CompanionOnlineStore.unreadChatSnapshot(role)
        assertEquals(rows.mapTo(linkedSetOf()) { it.id }, unread.messageIds)
        val turn = PrivateChatExpressionContext.unreadConversation(role, room.id,
            chat.messages(room.id).value, unread).last()
        return Sources(role, room, unread, rows, turn)
    }

    private fun render(s: Sources, offered: String, guide: String, full: Boolean = true) =
        PrivateReplyFormatRepair.facts(s.snapshot.text, s.turn.content.takeIf { full },
            failure, offered, guide)

    private fun postBody(facts: String) = JSONObject().put("messages", JSONArray()
        .put(JSONObject().put("role", "user").put("content", "本次独立任务素材：\n${facts.trim()}")))
        .toString().toByteArray(Charsets.UTF_8).size

    @Test(timeout = 40_000) fun completeCurrentWordsAndRealOwnerGuideReplaceOldMaterialOnWire() = runBlocking {
        val source = sources(listOf(correction.padEnd(547, '丙'), affirmation.padEnd(555, '甲'),
            "这一句是同一轮补充，不是另一个人或新主题。".padEnd(554, '乙')))
        assertEquals(source.turn.content,
            PrivateReplyFormatRepair.ownerWords(source.room.id, source.snapshot, source.turn))
        assertFalse(source.snapshot.text.takeLast(1_400).contains(correction))
        assertNull(AutonomousDecisionRecovery.completedPrivateMessage(malformed))
        val guide = CompanionActionRuntime.gameInvitationCapabilityGuide
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val connection = ModelConnection(server.url("/v1").toString(), "synthetic-only", "test")
            suspend fun request(facts: String): String {
                server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"choices":[{"message":{"content":"{\"action\":\"message\",\"text\":\"这里是合成答复。\"}"},"finish_reason":"stop"}]}"""))
                val answer = LuluAiServices.gateway.generate(source.role, facts, "仅修正原格式",
                    "同次自主决定·格式补正", "合成格式补正", maxTokens = 1_200,
                    connectionOverride = connection, contextMode = CompanionContextMode.Isolated)
                    .getOrThrow()
                assertEquals("这里是合成答复。", JSONObject(answer.text).getString("text"))
                return checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body.readUtf8()
            }
            for (configured in listOf(false, true)) {
                assertTrue(WebSearchProvider.saveKey(app, if (configured) "synthetic-unused-search-key" else ""))
                assertEquals(configured, WebSearchProvider.isConfigured(app))
                val offered = CompanionActionRuntime.capabilityContext(app, source.role, false)
                assertTrue(offered.lines().contains(guide))
                val legacy = request(render(source, offered, guide, full = false))
                val repaired = request(render(source, offered, guide))
                val before = JSONObject(legacy).getJSONArray("messages")
                val after = JSONObject(repaired).getJSONArray("messages")
                val oldUser = before.getJSONObject(before.length() - 1).getString("content")
                val newUser = after.getJSONObject(after.length() - 1).getString("content")
                assertEquals(before.getJSONObject(0).getString("content"), after.getJSONObject(0).getString("content"))
                assertFalse(oldUser.contains(correction))
                if (configured) {
                    assertFalse(oldUser.contains("- send_game_invite，"))
                    assertTrue(oldUser.contains("invite_duel_game"))
                }
                assertTrue(newUser.contains(source.turn.content))
                assertTrue(newUser.contains(affirmation))
                assertEquals(1, newUser.split("- send_game_invite，").size - 1)
                assertFalse(newUser.contains("剧本杀=game"))
                assertTrue("full wire JSON must not grow", repaired.toByteArray().size <= legacy.toByteArray().size)
                assertTrue(newUser.length <= oldUser.length)
                assertTrue("decoded user UTF-8 must not grow by trading escaped JSON bytes",
                    newUser.toByteArray(Charsets.UTF_8).size <= oldUser.toByteArray(Charsets.UTF_8).size)
            }
            assertEquals(4, server.requestCount)
        }
        val executable = withContext(PrivateTurnSources(source.role, source.rows)) {
            CompanionActionRuntime.execute(app, source.role, "send_private_message", JSONObject()
                .put("text", "这里是合成答复。")
                .put("_replyEvidenceIds", JSONArray(source.rows.map { it.id })))
        }
        assertTrue(executable.summary, executable.success)
        val real = MigratedDomainStores.chat.messages(source.room.id).value.single {
            it.id in executable.deliveredMessageIds
        }
        assertEquals("这里是合成答复。", real.content)
        assertEquals(source.room.id, real.conversationId)
    }

    @Test fun verifiedAudienceUsesOnlyMatchingPendingOwnerTurnAndNeverAddsUnavailableGuide() {
        val source = sources(listOf("这是同室原话。"))
        assertEquals(source.turn.content,
            PrivateReplyFormatRepair.ownerWords(source.room.id, source.snapshot, source.turn))
        assertNull(PrivateReplyFormatRepair.ownerWords("other", source.snapshot, source.turn))
        assertNull(PrivateReplyFormatRepair.ownerWords(source.room.id, source.snapshot.copy(
            conversationIds = source.snapshot.conversationIds + "witnessed-group"), source.turn))
        assertNull(PrivateReplyFormatRepair.ownerWords(source.room.id, source.snapshot,
            source.turn.copy(role = ModelConversationMessage.Role.ASSISTANT)))
        assertNull(PrivateReplyFormatRepair.ownerWords(source.room.id, source.snapshot,
            source.turn.copy(sourceMessageIds = setOf("other-role-message"))))
        val unavailable = CompanionActionRuntime.capabilityContext(app, "resident:synthetic", false)
        val guide = CompanionActionRuntime.gameInvitationCapabilityGuide
        assertFalse(unavailable.lines().contains(guide))
        assertEquals(render(source, unavailable, guide, false), render(source, unavailable, guide))
        assertFalse(render(source, unavailable, guide).contains("- send_game_invite，"))
    }

    @Test fun overlongOrEscapeHeavyTurnNeverIncreasesRequestAndNeverInventsPermissions() {
        val huge = correction + "\\\\\"\n🤍".repeat(900)
        val source = sources(listOf(huge))
        val guide = CompanionActionRuntime.gameInvitationCapabilityGuide
        val directory = "普通已授权的能力和事实\n".repeat(400) + guide + "\n"
        val legacy = render(source, directory, guide, full = false)
        val patched = render(source, directory, guide)
        assertTrue(postBody(patched) <= postBody(legacy))
        assertTrue(patched.length <= legacy.length)
        assertTrue(patched.trim().toByteArray(Charsets.UTF_8).size <= legacy.trim().toByteArray(Charsets.UTF_8).size)
        assertFalse(patched.contains(huge))
        assertTrue(patched.contains(guide))
        val disallowed = directory.replace(guide, "")
        assertEquals(render(source, disallowed, guide, full = false), render(source, disallowed, guide))
    }

    @Test fun plainUtf8BudgetCannotBorrowEscapedBytesFromCapabilityTail() {
        val source = sources(listOf(correction.padEnd(547, '丙'), affirmation.padEnd(555, '甲'),
            "这句与前两句同属于这轮私聊。".padEnd(554, '乙')))
        assertTrue(WebSearchProvider.saveKey(app, "synthetic-unused"))
        val guide = CompanionActionRuntime.gameInvitationCapabilityGuide
        val offered = CompanionActionRuntime.capabilityContext(app, source.role, false)
        assertTrue(offered.lines().contains(guide))
        val legacy = render(source, offered, guide, full = false).trim()
        val patched = render(source, offered, guide).trim()
        assertTrue(patched.contains(source.turn.content))
        assertTrue(patched.contains(failure.trim()))
        assertEquals(1, patched.split(guide).size - 1)
        assertTrue(patched.length <= legacy.length)
        assertTrue(patched.toByteArray(Charsets.UTF_8).size <= legacy.toByteArray(Charsets.UTF_8).size)
        assertTrue(postBody(patched) <= postBody(legacy))
    }

    @Test(timeout = 20_000) fun deletedOrEditedBackSourceCannotPutOldWordsOnAnotherRequest() = runBlocking {
        val source = sources(listOf(correction, affirmation))
        val guard = PrivateTurnSources(source.role, source.rows)
        assertTrue(guard.isCurrent())
        val chat = MigratedDomainStores.chat
        assertTrue(chat.editMessage(source.rows[0].id, "我改问快艇骰子。"))
        assertTrue(chat.editMessage(source.rows[0].id, correction))
        assertFalse(guard.isCurrent())
        var entered = false
        assertNull(PrivateReplyFormatRepair.withCurrentSource(guard::isCurrent) { entered = true; "stale" })
        assertFalse(entered)
        val live = PrivateTurnSources(source.role, chat.messages(source.room.id).value
            .filter { it.id in source.snapshot.messageIds })
        assertTrue(live.isCurrent())
        assertTrue(chat.deleteMessage(source.rows[1].id))
        assertNull(PrivateReplyFormatRepair.withCurrentSource(live::isCurrent) { entered = true; "deleted" })
        assertFalse(entered)
    }

    @Test(timeout = 20_000) fun transportWritesZeroOldSourceBytesWhenPermissionChangesAfterAdmission() = runBlocking {
        val checks = AtomicInteger()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = server.url("/repair").toString()
            server.enqueue(MockResponse().setBody("ok"))
            val blocked = withContext(Dispatchers.IO) {
                PrivateReplyFormatRepair.withCurrentSource({ checks.getAndIncrement() == 0 }) {
                    ModelPostTransport.executeCancellable(url, emptyMap(), "old-private-body", 5_000) {
                        it.body?.string().orEmpty()
                    }
                }
            }
            assertNull(blocked)
            assertTrue(checks.get() >= 2)
            assertEquals(0L, server.takeRequest(200, TimeUnit.MILLISECONDS)?.bodySize ?: 0L)
            val ok = withContext(Dispatchers.IO) {
                PrivateReplyFormatRepair.withCurrentSource({ true }) {
                    ModelPostTransport.executeCancellable(url, emptyMap(), "current-private-body", 5_000) {
                        it.body?.string().orEmpty()
                    }
                }
            }
            assertEquals("ok", ok)
            assertEquals("current-private-body",
                checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body.readUtf8())
        }
    }

    @Test fun completeSpeechRecoveryKeepsItsOriginalWordsInsteadOfRetakingAModelDecision() {
        val full = "{\"action\":\"message\",\"text\":\"保留这句已经结束的正文。\",\"innerThought\":\""
        assertEquals("保留这句已经结束的正文。",
            AutonomousDecisionRecovery.completedPrivateMessage(full)?.getString("text"))
    }
}
