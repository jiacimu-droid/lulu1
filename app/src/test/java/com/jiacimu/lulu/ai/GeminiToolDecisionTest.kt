package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CapabilityRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
    @Test fun compactWorkshopMaintenanceRetainsCallableOperationsAndEvidenceBoundaries() {
        val signature = checkNotNull(CapabilityRegistry.compactManualSignature("self_workshop"))
        val required = listOf("list", "test(program,tests)", "create(title,purpose,program,tests)",
            "revise(id", "run(id,inputs)", "read(id)", "rollback(id,version)", "retire(id)",
            "memory_search(query)", "memory_read(id,eventId,revision,offset=0)", "endOffset",
            "link(from,to,why)", "unlink(from,to)", "memory_cue_set(id,recallContext)", "memory_cue_clear(id)",
            "audit", "不删原文", "rule_create(sourceEvidenceId,learningEvidenceId或advice",
            "revisesRuleId", "mode=all|any|sequence", "windowHours=0..24", "conditionEvidenceIds", "inhibitEvidenceIds",
            "topic,applicableWhen,avoidWhen", "失效/有反证不提醒", "不自动行动", "rule_retire(id)",
            "至少2个真实样例", "不访问手机/文件/网络")
        required.forEach { assertTrue("missing $it", signature.contains(it)) }
    }

    @Test fun heavyManualRoutingRetainsGrantedCompactSignaturesAndDueManuals() {
        val granted = listOf("read_book", "strict_supervision", "background_phone",
            "phone_ui", "self_workshop", "manage_self_todo").map { checkNotNull(CapabilityRegistry.find(it)) }
        val route = ToolDecision.withGrantedTools(
            ToolDecision.Route(setOf("manage_self_todo"), emptySet(), emptySet()), granted)
        assertEquals(setOf("read_book", "strict_supervision", "manage_self_todo"), route.tools)
        assertEquals(granted.map { it.name }.toSet(), route.offeredTools)
        val projection = com.jiacimu.lulu.data.ToolManualProjection.select(route.offeredTools, route.tools)
        assertEquals(setOf("background_phone", "phone_ui", "self_workshop"), projection.unexpanded)
        val signatures = com.jiacimu.lulu.data.ToolManualProjection.compactIndex(projection.unexpanded,
            CapabilityRegistry::compactManualSignature)
        projection.unexpanded.forEach { assertTrue(signatures.contains(it)) }
        assertTrue(signatures.contains("work_resend"))
        assertTrue(signatures.contains("commitmentTaskId"))
        assertTrue(signatures.contains("memory_read"))
        assertTrue(signatures.contains("expectedVersion"))
        assertFalse(signatures.contains("【送一份有心意的作品】"))
        assertTrue(com.jiacimu.lulu.data.ToolManualProjection.heavy.all {
            !CapabilityRegistry.compactManualSignature(it).isNullOrBlank()
        })
        assertFalse(com.jiacimu.lulu.data.ToolManualProjection.needsPhoneManual(setOf("click_text", "screen_action", "screen_sequence")))
        assertTrue(com.jiacimu.lulu.data.ToolManualProjection.needsPhoneManual(setOf("background_phone")))
        val revoked = com.jiacimu.lulu.data.ToolManualProjection.select(setOf("read_book"), route.tools)
        assertFalse("self_workshop" in revoked.granted)
    }

    @Test fun privateMemoAndImageSearchKeepCallableSignaturesWithoutAlwaysExpanding() {
        val granted = listOf("favorite_user_message", "send_private_sticker", "start_call",
            "strict_supervision", "verify_commitment", "image_search", "write_phone_memo")
            .map { checkNotNull(CapabilityRegistry.find(it)) }
        val route = ToolDecision.withGrantedTools(
            ToolDecision.Route(emptySet(), emptySet(), emptySet()), granted)
        assertEquals(setOf("image_search", "write_phone_memo"), route.offeredTools - route.tools)
        assertTrue(route.tools.containsAll(setOf("favorite_user_message", "send_private_sticker",
            "start_call", "strict_supervision", "verify_commitment")))
        val signatures = com.jiacimu.lulu.data.ToolManualProjection.compactIndex(
            route.offeredTools - route.tools, CapabilityRegistry::compactManualSignature)
        listOf("image_search", "search_send", "provider", "searchId", "index", "caption",
            "write_phone_memo", "op=list", "op=read", "op=update", "memoId", "kind").forEach {
            assertTrue("missing $it", signatures.contains(it))
        }
        val due = ToolDecision.limitOptionalHeavyManuals(
            linkedSetOf("background_phone", "self_workshop", "image_search", "write_phone_memo"),
            setOf("write_phone_memo"))
        assertTrue("write_phone_memo" in due)
        assertEquals(3, due.size)
        val expanded = ToolDecision.withGrantedTools(
            ToolDecision.Route(setOf("image_search"), emptySet(), emptySet()), granted)
        assertTrue("image_search" in expanded.tools)
        assertEquals(route.offeredTools, expanded.offeredTools)
    }

    @Test fun experienceFocusDoesNotTreatAlwaysVisibleToolsAsSelected() {
        val names = setOf("read_book", "strict_supervision", "background_phone", "self_workshop")
        val granted = names.map { checkNotNull(CapabilityRegistry.find(it)) }
        val route = ToolDecision.withGrantedTools(
            ToolDecision.Route(setOf("background_phone"), emptySet(), emptySet()), granted)
        assertEquals(setOf("read_book", "strict_supervision", "background_phone"), route.tools)
        assertEquals(setOf("background_phone"), route.focusedExperienceTools(route.tools))
        assertEquals(setOf("background_phone", "self_workshop"),
            route.focusedExperienceTools(route.tools + "self_workshop"))
        assertTrue(route.focusedExperienceTools(setOf("read_book", "not_granted")).isEmpty())
        val due = ToolDecision.withGrantedTools(
            ToolDecision.Route(setOf("background_phone"), emptySet(), emptySet(),
                experienceFocus = setOf("background_phone", "read_book")), granted)
        assertEquals(setOf("background_phone", "read_book"), due.focusedExperienceTools(due.tools))
    }

    @Test fun optionalHeavyManualsAreCappedButDueAndLightToolsRemain() {
        val selected = linkedSetOf("digital_world_action", "background_phone", "gig_work", "manage_self_todo", "read_book")
        assertEquals(setOf("digital_world_action", "background_phone", "manage_self_todo", "read_book"),
            ToolDecision.limitOptionalHeavyManuals(selected, setOf("manage_self_todo")))
        assertEquals(setOf("digital_world_action", "background_phone", "read_book"),
            ToolDecision.limitOptionalHeavyManuals(selected, emptySet()))
    }

    @Test fun interactiveRoutingBudgetAndProviderCooldown() {
        assertEquals(5_000L, ToolDecision.routingBudgetMillis(true))
        assertEquals(8_000L, ToolDecision.routingBudgetMillis(false))
        assertEquals(8_000L, ToolDecision.localPrepBudgetMillis())
        val cooldown = ToolDecision.TimeoutCooldown()
        assertTrue(cooldown.allows("a", 100L))
        cooldown.timedOut("a", 100L)
        assertFalse(cooldown.allows("a", 60_099L))
        assertTrue(cooldown.allows("b", 101L))
        assertTrue(cooldown.allows("a", 60_100L))
    }

    @Test fun optionalProviderFailureBacksOffOnlyThatDecisionConfiguration() {
        fun policy(status: Int? = null, timeout: Boolean = false, transport: Boolean = false) =
            ToolDecision.providerBackoff(status, timeout, transport)
        assertEquals(ToolDecision.ProviderBackoff.STANDARD, policy(status = 429))
        assertEquals(ToolDecision.ProviderBackoff.STANDARD, policy(timeout = true))
        assertEquals(ToolDecision.ProviderBackoff.TEMPORARY, policy(status = 503))
        assertEquals(ToolDecision.ProviderBackoff.TEMPORARY, policy(transport = true))
        assertEquals(ToolDecision.ProviderBackoff.NONE, policy(status = 400))
        val cooldown = ToolDecision.TimeoutCooldown(15_000L)
        cooldown.timedOut("failed", 100L)
        assertFalse(cooldown.allows("failed", 15_099L))
        assertTrue(cooldown.allows("other", 101L))
        assertTrue(cooldown.allows("failed", 15_100L))
    }

    @Test fun routingBudgetIncludesLocalPreparationAndCancelsSlowWork() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        var timedOut = false
        assertNull(ToolDecision.withinRoutingBudget<String>(250L, onTimeout = { timedOut = true }) {
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        })
        assertTrue(timedOut)
        withTimeout(2_000L) { stopped.await() }
        assertEquals("selected", ToolDecision.withinRoutingBudget(2_000L, onTimeout = { fail() }) { "selected" })
        assertNull(ToolDecision.withinRoutingBudget<String>(2_000L, onTimeout = { fail() }) { null })
    }

    @Test fun busyPreparationSlotSkipsWithoutTimeoutOrStartingWork() = runBlocking {
        val slot = java.util.concurrent.Semaphore(1)
        assertTrue(slot.tryAcquire())
        try {
            assertNull(ToolDecision.withinRoutingBudget<String>(250L, onTimeout = { fail("busy is not timeout") }, admission = slot) {
                fail("busy optional route must not start")
                "unexpected"
            })
            assertEquals(0, slot.availablePermits())
        } finally {
            slot.release()
        }
        assertEquals("ready", ToolDecision.withinRoutingBudget(2_000L, onTimeout = { fail() }, admission = slot) { "ready" })
        assertTrue(slot.tryAcquire(2, TimeUnit.SECONDS))
        slot.release()
    }

    @Test fun connectionPickerReusesOnlySavedGoogleDeveloperApiConfigurations() {
        val google = ApiConfiguration(name = "Google", baseUrl = GOOGLE_API_BASE_URL, apiKey = "fixture")
        val relay = google.copy(id = "relay", baseUrl = "https://generativelanguage.googleapis.com.relay.test/v1")
        val insecure = google.copy(id = "insecure", baseUrl = "http://generativelanguage.googleapis.com")
        val empty = google.copy(id = "empty", apiKey = "")
        val library = ModelLibraryState(configurations = listOf(google, relay, insecure, empty))
        assertEquals(listOf(google), ToolDecision.availableConfigurations(library))
    }

    @Test fun privateDecisionReusesRecentTurnsAndDoesNotResendCurrentInputOrImageEncoding() {
        fun user(text: String) = ModelConversationMessage(ModelConversationMessage.Role.USER, text)
        val prior = ToolDecision.recentPrivateDialogue(listOf(
            user("很早以前"),
            user("最近的问题"),
            ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT, "上次的回答"),
            user("data:image/png;base64,FIXTURE"),
            user("接着聊"),
            user("这一条已经在当前输入字段里"),
        ))
        assertEquals("用户：最近的问题\n角色本人：上次的回答\n用户：[聊天图片；本次不发送图像或编码]\n用户：接着聊", prior)
    }

    @Test fun nativeNetworkDeadlineReturnsWithoutWaitingForTheSocketAndDoesNotReplay() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            var timedOut = false
            val result = withTimeout(3_000L) {
                ToolDecision.withinRoutingBudget(1_000L, onTimeout = { timedOut = true }) {
                    ToolDecision.exchange("fixture-key", "{}", server.url("/v1beta/decisions").toString())
                }
            }
            assertNull(result)
            assertTrue(timedOut)
            assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals(1, server.requestCount)
        }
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
        val incompleteError = runCatching { ToolDecision.shortlist(incomplete, offered) }.exceptionOrNull()
        assertEquals(ToolDecision.ResultProblem.INCOMPLETE_ANSWERS,
            (incompleteError as ToolDecision.DecisionResultError).problem)
        val invalid = JSONObject(valid.toString())
        invalid.getJSONObject("answers").getJSONObject("get_battery").put("noul", "0.9")
        val invalidError = runCatching { ToolDecision.shortlist(invalid, offered) }.exceptionOrNull()
        assertEquals(ToolDecision.ResultProblem.INVALID_PROBABILITY,
            (invalidError as ToolDecision.DecisionResultError).problem)
    }

    @Test fun validProbabilitiesDoNotDependOnWhetherOutputUsageWasReported() {
        val offered = setOf("get_battery", "read_self_preface")
        val explicitZero = response(offered, setOf("read_self_preface"))
        val absent = JSONObject(explicitZero.toString())
        absent.getJSONObject("usage").remove("total_output_tokens")
        val malformed = JSONObject(explicitZero.toString())
        malformed.getJSONObject("usage").put("total_output_tokens", -1)
        val explicit = ToolDecision.decisionUsage(explicitZero)
        assertEquals(900, explicit.inputTokens)
        assertEquals(0, explicit.outputTokens)
        assertEquals("输出用量实报 0", explicit.outputLabel)
        assertNull(ToolDecision.decisionUsage(absent).outputTokens)
        assertEquals("输出用量未上报", ToolDecision.decisionUsage(malformed).outputLabel)
        assertEquals(ToolDecision.probabilities(explicitZero, offered), ToolDecision.probabilities(absent, offered))
    }

    @Test fun distinguishesEmptyInvalidAndMissingDecisionResponsesWithoutReplay() = runBlocking {
        val cases = listOf(
            "" to ToolDecision.ResultProblem.EMPTY_BODY,
            "<provider-error>do-not-expose</provider-error>" to ToolDecision.ResultProblem.INVALID_JSON,
            "{}" to ToolDecision.ResultProblem.MISSING_ANSWERS,
        )
        MockWebServer().use { server ->
            cases.forEach { (body, _) -> server.enqueue(MockResponse().setBody(body)) }
            server.start()
            cases.forEach { (_, expected) ->
                val error = runCatching {
                    val result = ToolDecision.exchange("fixture-key", "{}", server.url("/v1beta/decisions").toString())
                    ToolDecision.probabilities(result, setOf("get_battery"))
                }.exceptionOrNull() as ToolDecision.DecisionResultError
                assertEquals(expected, error.problem)
                assertFalse(error.message.orEmpty().contains("do-not-expose"))
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test fun moderateCandidatesAreRetainedButWeakCandidatesAreNot() {
        val offered = setOf("get_battery", "read_self_preface", "publish_moment")
        val result = response(offered, emptySet())
        val answers = result.getJSONObject("answers")
        answers.getJSONObject("get_battery").put("noul", 0.24)
        answers.getJSONObject("read_self_preface").put("noul", 0.25)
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
        assertTrue(world.take(48).contains("数字币转账") && world.contains("换装") && world.contains("赠家具"))
        val supervision = CapabilityRegistry.decisionPurpose(checkNotNull(CapabilityRegistry.find("strict_supervision")))
        assertTrue(supervision.contains("授权") && supervision.contains("结束"))
        assertTrue(supervision.contains("lockdown") && supervision.contains("allowlist"))
        assertTrue(supervision.contains("不能单独锁"))
        val tools = (CapabilityRegistry.device + CapabilityRegistry.application)
            .filterNot { it.retired || it.name == "read_screen" }
        assertTrue(tools.all { CapabilityRegistry.decisionPurpose(it) != it.name.replace('_', ' ') })
    }

    @Test fun livedGrowthIsSeparateFromToolsAndBounded() {
        val state = ToolDecision.actorState("后台", "", "", emptyList(), "",
            ToolDecision.actorPrior("", emptyList(), ""), "", "", "", "", "", "",
            growthCues = "曾决定先听实际反馈。" + "成长".repeat(1000))
        assertTrue(state.getString("livedGrowth").startsWith("曾决定先听实际反馈"))
        assertEquals(1800, state.getString("livedGrowth").length)
        assertEquals("", state.getString("familiarMethods"))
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
        assertEquals(setOf("挂心:low", "私人念头:high", "持续目标:due"), route.attention)
        assertEquals(setOf("history"), route.materials)
        val focused = com.jiacimu.lulu.data.CharacterUnfinishedActionContext.focused(cues, route.attention)
        assertEquals(setOf("low", "high", "due"), focused.map { it.id }.toSet())
        assertEquals(cues, com.jiacimu.lulu.data.CharacterUnfinishedActionContext.focused(cues, null))
        assertFalse(com.jiacimu.lulu.data.CharacterUnfinishedActionContext.render(focused, routed = true).contains("本轮可独立回看的旧主题"))
    }

    @Test fun activeGoalsAndConcernsNeverNeedProbabilityAnswers() {
        val now = java.time.Instant.EPOCH
        val cues = listOf(
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("挂心", "c", "关心", "", now),
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("持续目标", "g", "未到期目标", "", now),
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("长期责任", "r", "责任", "", now),
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("私人念头", "t", "念头", "", now),
        )
        assertEquals(setOf("attention_3"), ToolDecision.attentionQuestions(cues).keys)
        val scores = ToolDecision.materialQuestions.keys.associate { "material_$it" to 0.1 } +
            mapOf("attention_3" to 0.1)
        val routed = ToolDecision.routeFromScores(scores, emptySet(), cues)
        assertEquals(setOf("挂心:c", "持续目标:g", "长期责任:r"), routed.attention)
        assertEquals(cues.take(3), routed.focusedCues)
        assertEquals(8, ToolDecision.attentionQuestions(List(18) { i -> cues.last().copy(id = "$i") }).size)
    }

    @Test fun recallRunsConcurrentlyAndOnlyReusesExactQueryAndVisibility() = runBlocking {
        val session = com.jiacimu.lulu.data.ActorRecallSession()
        val request = com.jiacimu.lulu.data.UnifiedMemoryRequest(currentInput = "测试", hiddenEventIds = setOf("hidden"))
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val route = kotlinx.coroutines.withTimeout(5_000L) {
            session.withPrefetchedRanking("role", request, "聊天工具规划", rank = { _, _ ->
                calls++
                started.complete(Unit)
                release.await()
                com.jiacimu.lulu.data.MemoryRecallResult()
            }) {
                started.await()
                kotlinx.coroutines.coroutineScope {
                    val ongoing = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        session.takeRanked("role", request, true, 40)
                    }
                    assertFalse(ongoing.isCompleted)
                    release.complete(Unit)
                    assertNotNull(ongoing.await())
                }
                "route"
            }
        }
        assertEquals("route", route)
        assertEquals(1, calls)
        assertNull(session.takeRanked("role", request, true, 40))
        session.withPrefetchedRanking("role", request, "聊天工具规划", rank = { _, _ ->
            com.jiacimu.lulu.data.MemoryRecallResult()
        }) { Unit }
        assertNull(session.takeRanked("role", request.copy(hiddenEventIds = emptySet()), true, 40))
    }

    @Test fun recentActionsAreContextNotAnInstructionToAct() {
        val state = ToolDecision.actorState("私聊", "", "", emptyList(), "",
            ToolDecision.actorPrior("", emptyList(), ""), "", "", "", "", "", "",
            recentActions = "30秒前；play_solo_game；状态=success")
        assertTrue(state.getString("recentActualActions").contains("play_solo_game"))
        assertTrue(state.getString("scope").contains("全不选是正常结果"))
        assertTrue(state.getString("scope").contains("绝不是本人决定"))
    }

    @Test fun strongMotiveCanExposeRelatedRareToolButNeverAnUnpermittedOrUnrelatedOne() {
        val scores = mapOf("read_book" to .80, "self_workshop" to .24, "get_battery" to .24,
            "sing_song" to .22, "learn_topic" to .02)
        val allowed = setOf("read_book", "self_workshop", "get_battery", "learn_topic")
        assertEquals(setOf("read_book"), ToolDecision.contextualShortlist(scores, allowed, mapOf("create" to .2)))
        assertEquals(setOf("read_book", "self_workshop"), ToolDecision.contextualShortlist(scores, allowed, mapOf("create" to .9)))
        assertTrue(ToolDecision.contextualShortlist(mapOf("self_workshop" to .01), allowed, mapOf("create" to 1.0)).isEmpty())
    }

    @Test fun motiveSupplementRespectsTotalBudgetAndIsNotAnAction() {
        val scores = (1..12).associate { "normal_$it" to .8 } + mapOf(
            "self_workshop" to .24, "sing_song" to .23, "write_phone_memo" to .22, "decorate_desktop_widget" to .21)
        val selected = ToolDecision.contextualShortlist(scores, scores.keys, mapOf("create" to .9))
        assertEquals(10, selected.size)
        assertTrue(selected.containsAll(setOf("self_workshop", "sing_song", "write_phone_memo")))
        assertFalse("decorate_desktop_widget" in selected)
        val questions = ToolDecision.motiveQuestionsPayload()
        assertEquals(ToolDecision.motiveQuestions.size, questions.size)
        assertTrue(questions.keys.all { it.startsWith("motive_") })
        val context = ToolDecision.Route(emptySet(), emptySet(), emptySet(),
            motiveScores = mapOf("share" to .92), additionalIndex = "self_workshop=自创工具",
            offeredTools = setOf("self_workshop")).motiveContext()
        assertTrue(context.contains("分享与表达"))
        assertFalse(context.contains("92/100"))
        assertTrue(context.contains("不是本人已产生的欲望"))
        assertTrue(context.contains("没有优先排名"))
        assertTrue(context.contains("可直接在本轮 action=tool 或 steps 中调用"))
        assertTrue(context.contains("expandCapabilities"))
    }

    @Test fun physiologicalAndPsychologicalEvidenceAreSeparateFromModelJudgments() {
        val state = ToolDecision.actorState("后台", "", "", emptyList(), "",
            ToolDecision.actorPrior("爱阅读", emptyList(), ""), "", "", "", "", "", "",
            lifeDesires = "单调感=88", psychologicalDrives = "好奇=80；依据=上次探索", shareEvidence = "分享欲=75；真实经历ID=fixture")
        assertEquals("单调感=88", state.getString("lifeDesires"))
        assertTrue(state.getString("psychologicalDrives").contains("依据"))
        assertTrue(state.getString("shareEvidence").contains("fixture"))
        assertFalse(state.has("action"))
        assertFalse(state.has("motiveScores"))
    }

    @Test fun failedOrUnrelatedToolReceiptsDoNotSatisfyCuriosity() {
        fun event(tool: String, status: String, kind: com.jiacimu.lulu.data.EventEvidenceKind = com.jiacimu.lulu.data.EventEvidenceKind.ToolResult,
                  nestedStatus: String = status, nestedSuccess: Boolean = status == "succeeded") =
            com.jiacimu.lulu.data.SharedTimelineEvent("fixture", "role", "实际工具执行", "执行器",
                JSONObject().put("tool", tool).put("status", status).put("result",
                    JSONObject().put("success", nestedSuccess).put("status", nestedStatus).toString()).toString(),
                java.time.Instant.EPOCH, source = "tool-router", evidenceKind = kind)
        val check = com.jiacimu.lulu.data.DigitalLifeDriveContext::isExplorationReceipt
        assertTrue(check(event("web_search", "succeeded")))
        assertFalse(check(event("web_search", "failed")))
        assertFalse(check(event("get_battery", "succeeded")))
        assertFalse(check(event("web_search", "succeeded", nestedStatus = "pending")))
        assertFalse(check(event("web_search", "succeeded", nestedSuccess = false)))
        assertFalse(check(event("web_search", "succeeded", com.jiacimu.lulu.data.EventEvidenceKind.CharacterStatement)))
    }

    @Test fun actualSoloGameReceiptDoesNotDependOnDisplayName() {
        val event = com.jiacimu.lulu.data.SharedTimelineEvent("game-solo-fixture", "role", "独自游戏《记忆翻牌》",
            "游戏馆记录", "得分：20", java.time.Instant.EPOCH, source = "solo-game",
            evidenceKind = com.jiacimu.lulu.data.EventEvidenceKind.ToolResult)
        val check = com.jiacimu.lulu.data.DigitalLifeDriveContext::isSoloGameReceipt
        assertTrue(check(event))
        assertFalse(check(event.copy(source = "message")))
        assertFalse(check(event.copy(evidenceKind = com.jiacimu.lulu.data.EventEvidenceKind.CharacterStatement)))
    }

    @Test fun explicitExpansionReusesTheSameActorAndOnlyRequestsOneAdditionalGeneration() = runBlocking {
        val route = ToolDecision.Route(setOf("read_book"), emptySet(), emptySet(),
            offeredTools = setOf("read_book", "self_workshop", "sing_song"))
        val calls = mutableListOf<Pair<Set<String>?, String>>()
        val final = ToolDecision.withExpansion(route, true,
            currentTools = { setOf("read_book", "self_workshop") }, raw = { it: String -> it }) { selected, instruction ->
            calls += selected to instruction
            Result.success(if (calls.size == 1) """{"expandCapabilities":["self_workshop"]}""" else """{"action":"reply","text":"完成判断"}""")
        }
        assertTrue(final.isSuccess)
        assertEquals(2, calls.size)
        assertEquals(setOf("read_book", "self_workshop"), calls.last().first)
        assertTrue(calls.last().second.contains(ToolDecision.FINAL_EXPANSION_INSTRUCTION))
    }

    @Test fun expansionRejectsMixedActionsRevokedNamesUnknownNamesAndRepeatedRequests() = runBlocking {
        val initial = setOf("read_book")
        val offered = initial + setOf("self_workshop", "sing_song")
        val allowed = initial + "self_workshop"
        fun names(raw: String) = ToolDecision.expansionNames(
            requireNotNull(ToolDecision.expansionRequest(raw)), initial, offered, allowed)
        assertEquals(setOf("self_workshop"), names("""{"expandCapabilities":["self_workshop"]}"""))
        assertTrue(names("""{"expandCapabilities":["sing_song"]}""").isEmpty())
        assertTrue(names("""{"expandCapabilities":["get_battery"]}""").isEmpty())
        assertTrue(names("""{"expandCapabilities":["read_book"]}""").isEmpty())
        assertTrue(names("""{"expandCapabilities":["self_workshop"],"action":"tool"}""").isEmpty())
        val route = ToolDecision.Route(initial, emptySet(), emptySet(), offeredTools = offered)
        var count = 0
        val result = ToolDecision.withExpansion(route, true, { allowed }, { it: String -> it }) { _, _ ->
            count++
            Result.success("""{"expandCapabilities":["self_workshop"]}""")
        }
        assertEquals(2, count)
        assertTrue(result.isFailure)
    }

    @Test fun ordinaryDecisionDoesNotCauseAnAdditionalCall() = runBlocking {
        val route = ToolDecision.Route(emptySet(), emptySet(), emptySet(), offeredTools = setOf("self_workshop"))
        var count = 0
        val result = ToolDecision.withExpansion(route, true, { route.offeredTools }, { it: String -> it }) { _, _ ->
            count++
            Result.success("""{"action":"silent"}""")
        }
        assertTrue(result.isSuccess)
        assertEquals(1, count)
    }

    @Test fun streamingUsesLiveCatalogueInOneCallAndFinalPassDoesNotAdvertiseStaleIndex() = runBlocking {
        val route = ToolDecision.Route(setOf("read_book"), emptySet(), emptySet(),
            additionalIndex = "self_workshop=创作；sing_song=唱歌",
            offeredTools = setOf("read_book", "self_workshop", "sing_song"))
        val allowed = setOf("read_book","self_workshop")
        var calls = 0
        val result = ToolDecision.withExpansion(route, false, { allowed }, { it: String -> it },
            showAllWhenNoExpansion = true) { tools, instruction ->
            calls++
            assertEquals(allowed,tools)
            assertTrue(instruction.isBlank())
            Result.success("""{"action":"reply","text":"你好"}""")
        }
        assertTrue(result.isSuccess)
        assertEquals(1,calls)
        assertFalse(route.motiveContext(setOf("read_book"),allowed).contains("sing_song"))
        assertFalse(route.motiveContext(allowed,allowed).contains("self_workshop"))
        assertFalse(route.motiveContext(canExpand = false).contains("仅索引"))
        val finalIndex = route.motiveContext(setOf("read_book"), allowed, canExpand = false)
        assertTrue(finalIndex.contains("self_workshop=创作"))
        assertFalse(finalIndex.contains("sing_song"))
        assertFalse(finalIndex.contains("可按本轮协议请求说明"))
    }

    @Test fun grantedSupervisionControlsRemainVisibleEvenWhenDecisionScoresThemLow() {
        val granted = listOf("strict_supervision", "look_camera", "get_battery", "background_phone", "manage_self_todo")
            .map { checkNotNull(CapabilityRegistry.find(it)) }
        val preliminary = ToolDecision.Route(setOf("manage_self_todo"), emptySet(), emptySet())
        val visible = ToolDecision.withGrantedTools(preliminary, granted)
        assertEquals(setOf("strict_supervision", "look_camera", "get_battery", "manage_self_todo"), visible.tools)
        assertTrue(visible.additionalIndex.startsWith("background_phone="))
        val revoked = ToolDecision.withGrantedTools(preliminary, granted.filter { it.name != "strict_supervision" })
        assertFalse("strict_supervision" in revoked.tools)
        assertFalse("strict_supervision" in revoked.offeredTools)
    }

    @Test fun duePlanDocumentationSurvivesLowScoresWithoutExceedingBudgetOrAuthorization() {
        val scores = (1..12).associate { "normal_$it" to .9 } +
            mapOf("read_book" to .01, "self_workshop" to .24, "sing_song" to .01)
        val allowed = scores.keys - "sing_song"
        val selected = ToolDecision.contextualShortlist(scores, allowed, mapOf("create" to .9),
            protectedTools = linkedSetOf("read_book", "sing_song"))
        assertEquals(10, selected.size)
        assertTrue("read_book" in selected)
        assertTrue("self_workshop" in selected)
        assertFalse("sing_song" in selected)
        val saturated = ToolDecision.contextualShortlist(scores, allowed, emptyMap(), allowed)
        assertEquals(10, saturated.size)
        assertTrue(saturated.all { it in allowed })
    }

    @Test fun system1CognitiveGatingRoutesSpontaneousBalancedAndDeepModesAndPrimesRecallWithoutLeakingScores() {
        val questions = ToolDecision.cognitionQuestionsPayload()
        assertEquals(setOf("cognition_deliberation", "cognition_affect_salience", "cognition_spontaneous_chat"), questions.keys)
        assertTrue(questions.keys.all { it.startsWith("cognition_") })

        val now = java.time.Instant.EPOCH
        val cues = listOf(
            com.jiacimu.lulu.data.CharacterUnfinishedActionContext.Cue("挂心", "c1", "想哄回刚才的小别扭", "", now),
        )
        val baseMaterials = ToolDecision.materialQuestions.keys.associate { "material_$it" to 0.1 }

        val spontaneousScores = baseMaterials + mapOf(
            "read_book" to 0.1,
            "attention_0" to 0.8,
            "motive_affiliation" to 0.82,
            "cognition_deliberation" to 0.15,
            "cognition_deep_memory" to 0.10,
            "cognition_affect_salience" to 0.20,
            "cognition_spontaneous_chat" to 0.85,
        )
        val spontaneous = ToolDecision.routeFromScores(spontaneousScores, setOf("read_book"), cues)
        assertEquals(ToolDecision.CognitiveMode.SPONTANEOUS, spontaneous.cognitiveMode)
        assertTrue(spontaneous.fastSceneCandidate)
        assertFalse(spontaneous.wantsDeepMemory)
        val hints = spontaneous.intuitiveMemoryHints()
        assertTrue(hints.contains("想哄回刚才的小别扭"))
        assertTrue(hints.contains("亲近与共同生活"))
        assertFalse(hints.contains("82"))
        assertFalse(hints.contains("0.82"))

        val withToolScores = spontaneousScores + mapOf("read_book" to 0.85)
        val withTool = ToolDecision.routeFromScores(withToolScores, setOf("read_book"), cues)
        assertEquals(ToolDecision.CognitiveMode.BALANCED, withTool.cognitiveMode)
        assertFalse(withTool.fastSceneCandidate)

        val deepScores = baseMaterials + mapOf(
            "read_book" to 0.1,
            "attention_0" to 0.8,
            "cognition_deliberation" to 0.25,
            "cognition_deep_memory" to 0.72,
            "cognition_affect_salience" to 0.78,
            "cognition_spontaneous_chat" to 0.80,
        )
        val deep = ToolDecision.routeFromScores(deepScores, setOf("read_book"), cues)
        assertEquals(ToolDecision.CognitiveMode.DEEP, deep.cognitiveMode)
        assertFalse(deep.fastSceneCandidate)
        assertTrue(deep.wantsDeepMemory)

        val memoryQuery = com.jiacimu.lulu.data.UnifiedMemoryRequest(
            currentInput = "在干嘛呢",
            intuitiveHints = hints,
        ).retrievalQuery()
        assertTrue(memoryQuery.contains("直觉联想线索："))
        assertTrue(memoryQuery.contains("想哄回刚才的小别扭"))

        assertFalse("cognition_temporal_horizon" in questions)
        assertFalse("cognition_model_update" in questions)
        assertFalse("cognition_deep_memory" in questions)
        val divergentRoute = ToolDecision.Route(
            emptySet(), emptySet(), emptySet(),
            cognitionScores = mapOf("temporal_horizon" to 0.72, "model_update" to 0.40),
        )
        val divergentText = divergentRoute.motiveContext()
        assertTrue(divergentText.contains("【直觉思维延展线索】"))
        assertFalse(divergentText.contains("72"))
        val quietRoute = ToolDecision.Route(
            emptySet(), emptySet(), emptySet(),
            cognitionScores = mapOf("temporal_horizon" to 0.20, "model_update" to 0.25),
        )
        assertFalse(quietRoute.motiveContext().contains("【直觉思维延展线索】"))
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
