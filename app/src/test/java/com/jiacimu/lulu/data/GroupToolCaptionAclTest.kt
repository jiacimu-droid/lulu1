package com.jiacimu.lulu.data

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
class GroupToolCaptionAclTest {
    @Test fun currentGroupCapabilityCannotShowAnUnwitnessedOrWithdrawnGroupPreview() {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        val host = MigratedDomainStores.characters.create("合成群主")
        val viewer = MigratedDomainStores.characters.create("合成新成员")
        val other = MigratedDomainStores.characters.create("合成原成员")
        listOf(host, viewer, other).forEach {
            DigitalLifeProfileStore.registerNewLife(it.characterId, it.displayName, "合成用户",
                Instant.now().minusSeconds(120))
        }
        val chat = MigratedDomainStores.chat
        val group = chat.createGroupConversation("合成群聊权限", listOf(host.characterId, other.characterId), ownerIncluded=false)
        val old = chat.appendCharacterMessage(group.id, "先前同伴独有的未见原话", host.characterId)
        val spec = group.groupChat!!
        val member = LuluGroupMember(viewer.characterId)
        assertTrue(chat.updateGroupConversation(group.id,spec.copy(members=spec.members + member)))
        fun catalog(id: String) = CompanionActionRuntime.actorDecisionContext(app, id,
            setOf("send_group_message"), userRequested=true)
        assertTrue(catalog(viewer.characterId).contains("groupId=${group.id}"))
        assertFalse(catalog(viewer.characterId).contains(old.content))
        val actual = chat.appendCharacterMessage(group.id, "加入后证明曾收过的群消息", host.characterId)
        assertTrue(catalog(viewer.characterId).contains(actual.content))
        SharedExperienceTimeline.deleteEvent("${actual.id}:group:${viewer.characterId}")
        val final = catalog(viewer.characterId)
        assertFalse("已撤的原话不能经工具目录再次注入", final.contains(actual.content))
        assertFalse(final.contains(old.content))
        assertTrue(final.contains("groupId=${group.id}"))
        assertTrue(catalog(other.characterId).contains(actual.content))
    }


    @Test fun workerKeepsExecutableGroupAddressButDoesNotRestoreWithdrawnPreview() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        val viewer = MigratedDomainStores.characters.create("合成私聊参与者", "合成设定按事实说话")
        val host = MigratedDomainStores.characters.create("合成群联系人")
        val outsider = MigratedDomainStores.characters.create("合成未入群角色")
        listOf(viewer, host, outsider).forEach {
            DigitalLifeProfileStore.registerNewLife(it.characterId, it.displayName, "合成用户",
                Instant.now().minusSeconds(120))
        }
        val role = viewer.characterId
        val chat = MigratedDomainStores.chat
        val group = chat.createGroupConversation("当前实际加入的合成群", listOf(host.characterId, role), ownerIncluded=false)
        val otherGroup = chat.createGroupConversation("不属于当前角色的合成群",
            listOf(host.characterId,outsider.characterId), ownerIncluded=false)
        val seen = chat.appendCharacterMessage(group.id, "已经确实见过的安全见证", host.characterId)
        val wrong = chat.appendCharacterMessage(group.id, "已撤去的合成末条预览", host.characterId)
        val foreign = chat.appendCharacterMessage(otherGroup.id, "其他群的合成未见私话", host.characterId)
        SharedExperienceTimeline.deleteEvent("${wrong.id}:group:$role")
        assertTrue(chat.conversations.value.first { it.id==group.id }.lastMessage.contains(wrong.content))
        assertTrue(CharacterEverydaySocialContext.witnessedGroupDialogue(role,group).any { it.contains(seen.content) })
        MockWebServer().use { mock ->
            mock.start()
            val store = LuluAiServices.connectionStore
            val cfg = store.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = store.addArchive(cfg.id,"fixture-model")
            store.selectArchive(archive.id, ModelUsage.Chat)
            val choice = JSONObject().put("action","message").put("text","我看到了自己的这边")
            mock.enqueue(MockResponse().setBody(JSONObject().put("choices",JSONArray().put(JSONObject()
                .put("message",JSONObject().put("content",choice.toString())).put("finish_reason","stop"))).toString()))
            val room = chat.ensureConversation(role, "合成拥有角色的私聊")
            val ownerText = "本轮真实的合成私聊消息"
            chat.sendUserMessage(room.id,ownerText)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages=true)
            assertTrue(app.getSharedPreferences("lulu_online_chat_batches",android.content.Context.MODE_PRIVATE)
                .edit().putLong("due:"+role,System.currentTimeMillis()-25).commit())
            val failed = runCatching {
                ProactivePerceptionRuntime.runDueCycle(app,"在线期间收到私聊新消息",targetCharacterId=role,
                    force=true,now=Instant.ofEpochMilli(batch.dueAtMillis+1000),onlineRevision=batch.revision,requiresUnread=true)
            }.exceptionOrNull()
            assertNull(failed?.toString(),failed)
            val event = assertNotNullOrCaptured(mock.takeRequest(2,TimeUnit.SECONDS))
            assertEquals(1,mock.requestCount)
            val messages = JSONObject(event.body.readUtf8()).getJSONArray("messages")
            val decoded = (0 until messages.length()).joinToString("\n") { messages.getJSONObject(it).getString("content") }
            assertTrue(decoded.contains("groupId=${group.id}"))
            assertTrue(decoded.contains(seen.content))
            assertTrue(decoded.contains(ownerText))
            assertFalse(decoded.contains(wrong.content))
            assertFalse(decoded.contains(otherGroup.id))
            assertFalse(decoded.contains(foreign.content))
            assertTrue(chat.messages(room.id).value.any {
                it.sender == LuluChatMessage.Sender.Character && it.content.contains("我看到了自己的这边")
            })
        }
    }

    private fun <T> assertNotNullOrCaptured(value: T?): T = checkNotNull(value) { "私聊 Worker 没有发送请求" }
}
