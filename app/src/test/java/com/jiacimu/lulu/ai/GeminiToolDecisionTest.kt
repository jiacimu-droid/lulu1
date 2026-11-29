package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CapabilityRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GeminiToolDecisionTest {
    @Test fun connectionPickerReusesOnlySavedGoogleDeveloperApiConfigurations() {
        val google = ApiConfiguration(name = "Google", baseUrl = GOOGLE_API_BASE_URL, apiKey = "fixture")
        val relay = google.copy(id = "relay", baseUrl = "https://generativelanguage.googleapis.com.relay.test/v1")
        val insecure = google.copy(id = "insecure", baseUrl = "http://generativelanguage.googleapis.com")
        val empty = google.copy(id = "empty", apiKey = "")
        val library = ModelLibraryState(configurations = listOf(google, relay, insecure, empty))
        assertEquals(listOf(google), ToolDecision.availableConfigurations(library))
    }

    @Test fun usesNativeGoogleEndpointContractAndReturnsFourCandidatesInOneRequest() = runBlocking {
        val chosen = setOf("read_self_preface", "publish_moment", "write_phone_memo", "send_game_invite")
        val offered = chosen + "go_offline"
        val response = response(offered, chosen)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(response.toString()))
            server.start()
            val input = "本轮可见的简短事实"
            val sent = ToolDecision.batch(input, offered.map { checkNotNull(CapabilityRegistry.find(it)) })
            val result = withContext(Dispatchers.IO) {
                ToolDecision.exchange("fixture-key", sent.toString(), server.url("/v1beta/decisions").toString())
            }
            assertEquals(chosen, ToolDecision.shortlist(result, offered))
            assertEquals(900, result.getJSONObject("usage").getInt("total_input_tokens"))
            assertEquals(0, result.getJSONObject("usage").getInt("total_output_tokens"))
            val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/v1beta/decisions", request.path)
            assertEquals("fixture-key", request.getHeader("x-goog-api-key"))
            assertNull(request.getHeader("Authorization"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals("gemini-decision-1", body.getString("model"))
            assertEquals(input, body.getString("input"))
            assertFalse(body.has("state"))
            val questions = body.getJSONObject("questions")
            assertEquals(offered, questions.keys().asSequence().toSet())
            assertTrue(offered.all { questions.getJSONObject(it).getString("type") == "noul" })
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun distinguishesZeroCandidatesFromMissingOrInvalidAnswers() {
        val offered = setOf("get_battery", "read_self_preface")
        val valid = response(offered, emptySet())
        assertTrue(ToolDecision.shortlist(valid, offered).isEmpty())
        val incomplete = JSONObject(valid.toString())
        incomplete.getJSONObject("answers").remove("get_battery")
        assertTrue(runCatching { ToolDecision.shortlist(incomplete, offered) }.isFailure)
        val invalid = JSONObject(valid.toString())
        invalid.getJSONObject("answers").getJSONObject("get_battery").put("noul", "0.9")
        assertTrue(runCatching { ToolDecision.shortlist(invalid, offered) }.isFailure)
    }

    @Test fun moderateCandidatesAreRetainedButWeakCandidatesAreNot() {
        val offered = setOf("get_battery", "read_self_preface", "publish_moment")
        val result = response(offered, emptySet())
        val answers = result.getJSONObject("answers")
        answers.getJSONObject("get_battery").put("noul", 0.34)
        answers.getJSONObject("read_self_preface").put("noul", 0.35)
        answers.getJSONObject("publish_moment").put("noul", 0.40)
        assertEquals(setOf("read_self_preface", "publish_moment"), ToolDecision.shortlist(result, offered))
    }

    @Test fun actorPriorUsesIndependentCurrentFieldsAndRecentDialogueWithoutInventingWeights() {
        val strict = ToolDecision.actorPrior("严格但尊重约定", listOf("关怀" to "督促", "边界" to "需授权"), "已有监督约定")
        val gentle = ToolDecision.actorPrior("温和", listOf("关怀" to "先询问", "边界" to "需授权"), "已有监督约定")
        val a = ToolDecision.actorState("私聊", "我还没开始", "学习", emptyList(), "", strict,
            "角色本人：等你准备好", "有些担心", "想帮她学习", "", "曾经主动提醒", "")
        val b = ToolDecision.actorState("私聊", "我还没开始", "学习", emptyList(), "", gentle,
            "角色本人：等你准备好", "有些担心", "想帮她学习", "", "曾经主动提醒", "")
        assertNotEquals(a.getJSONObject("actorPrior").toString(), b.getJSONObject("actorPrior").toString())
        assertEquals(a.getString("latestUserText"), b.getString("latestUserText"))
        assertTrue(a.getString("recentDialogue").contains("等你准备好"))
        assertTrue(a.getString("scope").contains("性格不增加授权"))
        assertFalse(a.has("action"))
        assertFalse(a.has("toolWeights"))
    }

    @Test fun cheapQuestionDescribesBroadWorldAndSupervisionTools() {
        val world = CapabilityRegistry.decisionPurpose(checkNotNull(CapabilityRegistry.find("digital_world_action")))
        assertTrue(world.contains("居民") && world.contains("购物") && world.contains("工作"))
        val supervision = CapabilityRegistry.decisionPurpose(checkNotNull(CapabilityRegistry.find("strict_supervision")))
        assertTrue(supervision.contains("授权") && supervision.contains("结束"))
        val tools = (CapabilityRegistry.device + CapabilityRegistry.application)
            .filterNot { it.retired || it.name == "read_screen" }
        assertTrue(tools.all { CapabilityRegistry.decisionPurpose(it) != it.name.replace('_', ' ') })
    }

    @Test fun rawChatImagesAreNotIncludedInDecisionInput() {
        val state = ToolDecision.actorState("私聊", "data:image/png;base64,private-image", "", emptyList(), "",
            ToolDecision.actorPrior("", emptyList(), ""), "", "", "", "", "", "")
        assertFalse(state.toString().contains("private-image"))
        assertTrue(state.getString("latestUserText").contains("聊天图片"))
    }

    @Test fun disabledDecisionReturnsLegacyPathBeforeReadingPersonaOrCallingApi() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        ToolDecision.setEnabled(context, false)
        assertNull(ToolDecision.recommend(context, "fixture-role", "私聊", "消息", "fixture"))
    }

    @Test fun attentionAndMaterialsAreSeparateFromToolsAndDueMotivesStayVisible() {
        val now = java.time.Instant.EPOCH
        val cues = listOf(
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("挂心", "low", "旧事", "", now),
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("私人念头", "high", "想阅读", "", now),
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("持续目标", "due", "到期", "", now, 100),
        )
        val scores = ToolDecision.materialQuestions.keys.associate { "material_$it" to if (it == "history") 0.8 else 0.1 } +
            mapOf("read_book" to 0.8, "get_battery" to 0.1, "attention_0" to 0.1,
                "attention_1" to 0.8, "attention_2" to 0.1)
        val route = ToolDecision.routeFromScores(scores, setOf("read_book", "get_battery"), cues)
        assertEquals(setOf("read_book"), route.tools)
        assertEquals(setOf("私人念头:high", "持续目标:due"), route.attention)
        assertEquals(setOf("history"), route.materials)
        val focused = com.jiacimu.lulu.data.CharacterUnfinishedActionContext.focused(cues, route.attention)
        assertEquals(setOf("high", "due"), focused.map { it.id }.toSet())
        assertEquals(cues, com.jiacimu.lulu.data.CharacterUnfinishedActionContext.focused(cues, null))
        assertFalse(com.jiacimu.lulu.data.CharacterUnfinishedActionContext.render(focused, routed = true).contains("本轮可独立回看的旧主题"))
    }

    @Test fun recentActionsAreContextNotAnInstructionToAct() {
        val state = ToolDecision.actorState("私聊", "", "", emptyList(), "",
            ToolDecision.actorPrior("", emptyList(), ""), "", "", "", "", "", "",
            recentActions = "30秒前；play_solo_game；状态=success")
        assertTrue(state.getString("recentActualActions").contains("play_solo_game"))
        assertTrue(state.getString("scope").contains("全不选是正常结果"))
        assertTrue(state.getString("scope").contains("绝不是本人决定"))
    }

    private fun response(offered: Set<String>, chosen: Set<String>) = JSONObject()
        .put("answers", JSONObject().apply {
            offered.forEach { name ->
                val probability = if (name in chosen) 0.98 else 0.05
                put(name, JSONObject().put("type", "noul").put("noul", probability)
                    .put("confidence", maxOf(probability, 1 - probability)))
            }
        })
        .put("usage", JSONObject().put("total_input_tokens", 900).put("total_output_tokens", 0))
}
