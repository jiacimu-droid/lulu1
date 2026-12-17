package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.RelayRequestPressurePolicy
import com.jiacimu.lulu.ai.ToolDecision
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class OnlineResidentContactProjectionTest {
    private fun clearFixtureBindings() {
        listOf(DigitalWorldExpansionStore, CharacterFriendRequests).forEach { store ->
            store.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(store, null)
        }
    }

    @Before fun freshSyntheticApp() {
        MemoryTestEnvironment.release()
        clearFixtureBindings()
        val app = RuntimeEnvironment.getApplication()
        // Other Robolectric fixture methods may have filled the real cap. Use
        // this fixture's fresh database without changing registration limits.
        assertTrue(app.getSharedPreferences(DigitalWorldExpansionStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("residents", "[]").commit())
        DigitalWorldExpansionStore.initialize(app)
        CharacterFriendRequests.initialize(app)
    }

    @After fun closeSyntheticApp() {
        clearFixtureBindings()
        MemoryTestEnvironment.release()
    }

    @Test fun sameSceneContactStatesReachRealWorkerOnceAndOriginalPermissionsSurvivePressure() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        check(ResidentDailyPolicy.setAutoGenerationEnabled(app, true))
        check(ResidentDailyPolicy.setMaxResidents(app, ResidentDailyPolicy.MAX_RESIDENTS))
        check(ResidentDailyPolicy.setActivityEnabled(app, true))
        val role = "resident-contact-wire-fixture"
        val persona = "合成角色，自己决定何时在庭院遇见朋友。"
        val current = "今天去庭院吗？"
        val roomName = "现实名字不写进这里"
        val now = Instant.now()
        MigratedDomainStores.characters.update(CharacterSettings(role, roomName, persona = persona))
        DigitalLifeProfileStore.registerNewLife(role, roomName, "合成创建者", now.minusSeconds(600))
        val place = DigitalWorldPublicPlaces.COURTYARD
        assertTrue(DigitalWorldStore.performAction(role, "visit_public_place",
            JSONObject().put("locationCode", place), now).success)
        val residents = (1..9).map { index ->
            DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
                id = "synthetic-wire-native-$index", name = "合成庭院居民$index", identity = "合成测试访客",
                homeLocationCode = place, createdAt = now.minusSeconds(120)))
        }
        check(ResidentDailyPolicy.setAutoGenerationEnabled(app, false))
        ResidentCharacterBridge.sync(app, now)
        residents.dropLast(1).forEach { assertNotNull(DigitalWorldExpansionStore.moveResident(it.id, place, now)) }
        val peers = residents.map { ResidentCharacterBridge.characterId(it.id) }
        CompanionOnlineStore.openResidentWindow(app, peers[0], now)
        assertTrue(CompanionOnlineStore.residentIsAwake(app, peers[0], now))
        assertFalse(CompanionOnlineStore.residentIsAwake(app, peers[1], now))
        assertTrue(ResidentSocialMailbox.canContact(role, peers[1]))
        check(MomentFriendAccess.setFriends(role, peers[1], true))
        val waiting = CharacterFriendRequests.send(role, peers[2], at = now)
        assertEquals("pending", waiting.status)
        assertFalse(ResidentSocialMailbox.canContact(role, peers.last()))
        val old = CompanionActionRuntime.residentContactContext(app, role, now)
        val projected = CompanionActionRuntime.residentContactContext(app, role, now, shareExactStatus = true)
        assertTrue(projected.toByteArray().size < old.toByteArray().size - 1_000)
        val title = CompanionActionRuntime.GROUPED_RESIDENT_CONTACT_HEADING
        fun assertSameState(block: String) {
            assertEquals(1, block.lineSequence().count { it == title })
            fun row(index: Int) = block.lineSequence().single { "targetCharacterId=${peers[index]}" in it }
            residents.dropLast(1).forEachIndexed { i, native ->
                assertTrue("itemId=${native.id}" in row(i))
                assertTrue(native.name in row(i))
                assertTrue("send_character_message(targetCharacterId,bubbles)" in row(i))
            }
            assertFalse(peers.last() in block)
            assertTrue("当前清醒，可选择当面互动" in row(0))
            assertTrue("当前休眠，不可当面交谈" in row(1) && "已是好友" in row(1))
            assertTrue("好友申请待处理，不要重复申请" in row(2) && "送达" !in row(2))
            assertTrue("尚非好友" in row(3) && "send_friend_request" in row(3))
            assertEquals(row(3), row(4)) // share an exact state, not a chosen recipient
        }
        assertSameState(projected)
        val pressure = RelayRequestPressurePolicy.compactActorSceneFacts(
            "【本轮背景】\n" + "无关旧材料\n".repeat(5_000) + projected +
                "\n【另一个非关键背景】\n" + "无关旧资料\n".repeat(5_000))
        assertTrue(projected.substringBefore("\n【其余工具与现场资料】") in pressure)
        val chat = MigratedDomainStores.chat
        val room = chat.ensureConversation(role, roomName)
        UserInteractionPresenceStore.setAppVisible(false)
        MockWebServer().use { mock ->
            mock.start()
            val cs = LuluAiServices.connectionStore
            val cfg = cs.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = cs.addArchive(cfg.id, "fixture-local-model")
            cs.selectArchive(archive.id, ModelUsage.Chat)
            val reply = "我看看今天有什么新鲜事。"
            val choice = JSONObject().put("action", "message").put("text", reply).put("reason", "合成回复")
            val response = JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            chat.sendUserMessage(room.id, current)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            val prefs = app.getSharedPreferences("lulu_online_chat_batches", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putLong("due:$role", System.currentTimeMillis() - 20L).commit())
            ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息",
                targetCharacterId = role, force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                onlineRevision = batch.revision, requiresUnread = true)
            val req = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/chat/completions", req.path)
            assertEquals(1, mock.requestCount)
            val wire = req.body.readUtf8()
            val messages = JSONObject(wire).getJSONArray("messages")
            val texts = (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
            assertEquals(current, texts.last())
            assertTrue(texts.any { persona in it })
            val section = texts.joinToString("\n").lineSequence().dropWhile { it != title }
                .takeWhile { it != "【其余工具与现场资料】" }.joinToString("\n")
            assertSameState(section)
            assertTrue(chat.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character && reply in it.content })
            println("RESIDENT_WIRE_SECTION legacy=${old.toByteArray().size} projected=${section.toByteArray().size} " +
                "withFraming=${projected.toByteArray().size} fullWire=${wire.toByteArray().size}")
        }
    }
}
