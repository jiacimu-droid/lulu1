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
class ResidentEpisodePromptAuthorityTest {
    @Test fun closedEpisodeHistoryCannotDisplaceAnActuallyPendingContinuation() {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        DigitalWorldExpansionStore.initialize(app)
        val role = MigratedDomainStores.characters.create("合成居民往来").characterId
        val resident = DigitalWorldExpansionStore.residents().first()
        val now = Instant.now()
        fun save(i: Int, response: String): String {
            val at = now.minusSeconds(706L - i)
            val original = "真实见面合成稿$i"
            val reply = "亲历合成回应$i"
            val step = DigitalWorldResidentEpisodeStore.prepare(role, resident.id, "share_text",
                JSONObject().put("text", original), at)
            val receipt = "resident-episode-priority-$i"
            SharedExperienceTimeline.record(receipt, role, "数字世界见面", resident.name, reply, at,
                triggerExtraction = false, source = "meeting", evidenceKind = EventEvidenceKind.ToolResult)
            val result = DigitalWorldResidentEpisodeStore.response(step,
                JSONObject().put("episode", JSONObject().put("response", response).put("resultText", reply)
                    .put("residentTurnIndex", 1)),
                listOf(MeetingTurn("actor",role,"本人","",original,at),
                    MeetingTurn("npc","resident:${resident.id}",resident.name,"",reply,at.plusMillis(1))))
            DigitalWorldResidentEpisodeStore.commit(step,result,receipt,at)
            return step.id
        }
        val closed = (0..4).map { save(it,"declined") }
        val pending = save(5,"waiting")
        assertTrue(DigitalWorldResidentEpisodeStore.isReady(role,pending,now))
        val view = DigitalWorldResidentEpisodeStore.contextFor(role,now)
        assertTrue("still executable episode must stay in front of old history", view.contains("incidentId=$pending"))
        assertTrue(view.contains("真实见面合成稿5") && view.contains("亲历合成回应5"))
        assertTrue(closed.drop(1).all { view.contains("incidentId=$it") })
        assertFalse(view.contains("incidentId=${closed.first()}"))
        assertFalse(view.contains(resident.currentLocationCode))
        assertFalse(DigitalWorldResidentEpisodeStore.isReady(role,closed.last(),now))
        SharedExperienceTimeline.deleteEvent("resident-episode-priority-5")
        val withdrawn = DigitalWorldResidentEpisodeStore.contextFor(role,now)
        assertFalse(withdrawn.contains(pending))
        assertTrue(closed.all { withdrawn.contains(it) })
    }

    @Test fun pastMeetingDoesNotRevealResidentsCurrentLocationInAnIndependentPrivateReply() =
        checkPrivateWire(false)
    @Test fun optionalHistoryPressureStillKeepsExecutableEpisodeWithoutAnotherModelRequest() =
        checkPrivateWire(true)

    private fun checkPrivateWire(pressure: Boolean) = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        DigitalWorldExpansionStore.initialize(app)
        ToolDecision.setEnabled(app, false)
        val viewer = MigratedDomainStores.characters.create("合成来访者", "依亲历证据作答的合成人设")
        val role = viewer.characterId
        val now = Instant.now()
        DigitalLifeProfileStore.registerNewLife(role, viewer.displayName, "合成用户", now.minusSeconds(3600))
        val resident = DigitalWorldExpansionStore.residents().first()
        val home = resident.currentLocationCode
        assertTrue(home.startsWith("resident-home:") || home.contains(resident.id))
        assertNotEquals(home, DigitalWorldStore.locationOf(role))
        assertTrue(DigitalWorldExpansionStore.residentsAt(DigitalWorldStore.locationOf(role)).none { it.id == resident.id })
        if (pressure) repeat(4) { i ->
            val at = now.minusSeconds(2_700L - i)
            val old = "合成旧稿$i".repeat(80)
            // The local bridge preserves the same material as other routes.
            // Exercise real optional-history pressure, independent of port/model:
            // resultText quotes a passage of a longer witnessed dialogue.
            val excerpt = "合成旧回话$i".repeat(110)
            val oldReply = excerpt.repeat(3)
            val prior = DigitalWorldResidentEpisodeStore.prepare(role, resident.id, "share_text",
                JSONObject().put("text", old), at)
            val eid = "fixture-pressure-closed-$role-$i"
            // Keep the separate recent memory fixture short. The bulky full
            // originals still live in the real durable episode store.
            SharedExperienceTimeline.record(eid, role, "数字世界见面", resident.name, "合成已存回执$i", at,
                triggerExtraction = false, source = "meeting", evidenceKind = EventEvidenceKind.ToolResult)
            val closed = DigitalWorldResidentEpisodeStore.response(prior,
                JSONObject().put("episode", JSONObject().put("response","declined")
                    .put("resultText",excerpt).put("residentTurnIndex",1)),
                listOf(MeetingTurn("viewer",role,viewer.displayName,"",old,at),
                    MeetingTurn("resident","resident:${resident.id}",resident.name,"",oldReply,at.plusMillis(1))))
            DigitalWorldResidentEpisodeStore.commit(prior,closed,eid,at)
        }
        val contribution = "过去当面交出的合成短文：窗边的纸飞机。"
        val reply = "本人亲历的合成居民回话：等十分钟再一起修改。"
        val step = DigitalWorldResidentEpisodeStore.prepare(role, resident.id, "share_text",
            JSONObject().put("text", contribution), now.minusSeconds(700))
        val evidenceId = "local-synthetic-episode-actual-meeting-$role"
        SharedExperienceTimeline.record(evidenceId, role, "数字世界见面", resident.name, reply,
            now.minusSeconds(700), triggerExtraction = false, source = "meeting",
            evidenceKind = EventEvidenceKind.ToolResult)
        val result = DigitalWorldResidentEpisodeStore.response(step,
            JSONObject().put("episode", JSONObject().put("response", "waiting").put("residentTurnIndex", 1)
                .put("resultText", reply)),
            listOf(MeetingTurn("viewer", role, viewer.displayName, "", contribution, now.minusSeconds(702)),
                MeetingTurn("resident", "resident:${resident.id}", resident.name, "", reply, now.minusSeconds(701))))
        DigitalWorldResidentEpisodeStore.commit(step, result, evidenceId, now.minusSeconds(700))
        assertTrue(DigitalWorldResidentEpisodeStore.isReady(role, step.id, now))
        val detailed = DigitalWorldResidentEpisodeStore.contextFor(role, now)
        assertEquals("fixture must exercise the normal history budget", pressure, detailed.length > 8_500)
        MockWebServer().use { mock ->
            if (pressure) mock.start(8765) else mock.start()
            val store = LuluAiServices.connectionStore
            val cfg = store.saveConfiguration(null, "synthetic", mock.url("/v1").toString(), "SYNTHETIC_ONLY")
            store.selectArchive(store.addArchive(cfg.id, if (pressure) "agy-default" else "synthetic").id, ModelUsage.Chat)
            mock.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", JSONObject().put("action", "message")
                    .put("text", "这件小事我还记得。").toString())).put("finish_reason", "stop"))).toString()))
            val chat = MigratedDomainStores.chat
            val room = chat.ensureConversation(role, "合成输入验证")
            val owner = "这是真实走私聊入口的合成原话"
            chat.sendUserMessage(room.id, owner)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            assertTrue(app.getSharedPreferences("lulu_online_chat_batches", android.content.Context.MODE_PRIVATE)
                .edit().putLong("due:" + role, System.currentTimeMillis() - 25).commit())
            ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息", targetCharacterId = role,
                force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                onlineRevision = batch.revision, requiresUnread = true)
            val sent = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS))
            val wire = sent.body.readUtf8()
            val messages = JSONObject(wire).getJSONArray("messages")
            val actual = (0 until messages.length()).joinToString("\n") { messages.getJSONObject(it).getString("content") }
            assertEquals(1, mock.requestCount)
            println("RESIDENT_EPISODE_PRIVATE_WIRE pressure=$pressure wireBytes=${wire.toByteArray(Charsets.UTF_8).size} decodedBytes=${actual.toByteArray(Charsets.UTF_8).size}")
            val required = listOf(owner, viewer.persona, "incidentId=${step.id}", "itemId=${resident.id}",
                "evidenceId=$evidenceId", "continue_episode")
            (required + if (pressure) listOf("【居民交往的未完事项｜原话此次未展开】") else listOf(contribution,reply))
                .forEach { item -> if (item.isNotBlank()) assertTrue("missing $item", actual.contains(item)) }
            if (pressure) {
                assertFalse(actual.contains("合成旧回话0".repeat(10)))
                assertTrue(DigitalWorldResidentEpisodeStore.contextFor(role,now).contains("合成旧回话0".repeat(10)))
            }
            assertFalse("past episode may not disclose registry location", actual.contains("当前位置=$home"))
            assertFalse("episode projection may not show private home code",
                DigitalWorldResidentEpisodeStore.contextFor(role, now).contains(home))
        }
        assertEquals(home, DigitalWorldExpansionStore.residents().first { it.id == resident.id }.currentLocationCode)
        assertTrue(DigitalWorldResidentEpisodeStore.isReady(role, step.id, now))
    }
}
