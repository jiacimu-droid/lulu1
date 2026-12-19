package com.jiacimu.lulu.ai

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.OptionalModelRolesSettings
import com.jiacimu.lulu.ai.ToolDecision.DecisionModel
import com.jiacimu.lulu.data.MemoryTestEnvironment
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.initializeBackgroundRuntime
import com.jiacimu.lulu.data.LocalPerformanceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GeminiToolDecisionModelChoiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val settings get() = app.getSharedPreferences("lulu_optional_reasoning", Context.MODE_PRIVATE)

    @Before fun setup() {
        MemoryTestEnvironment.release()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
    }

    @After fun tearDown() = MemoryTestEnvironment.release()

    private fun account(name: String) = LuluAiServices.connectionStore.saveConfiguration(
        null, name, GOOGLE_API_BASE_URL, "fake-key-$name",
    )

    /** These are the two keys written by the pre-version-selection build. */
    private fun restoreV1Settings(config: ApiConfiguration) {
        settings.edit().clear().putBoolean("gemini_tool_decision_enabled", true)
            .putString("gemini_tool_decision_configuration_id", config.id).commit()
    }

    private fun startServer(server: MockWebServer, reply: (RecordedRequest) -> MockResponse = ::validAnswer) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = reply(request)
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun validAnswer(record: RecordedRequest): MockResponse {
        val body = JSONObject(record.body.clone().readUtf8())
        val questions = body.getJSONObject("questions").keys().asSequence().toList()
        val answers = JSONObject()
        for (key in questions.reversed()) answers.put(key, JSONObject().put("type", "noul")
            .put("noul", if (key == "read_self_preface") 0.98 else 0.01)
            .put("confidence", 0.99))
        return MockResponse().setBody(JSONObject()
            .put("answers", answers).put("usage", JSONObject()
                .put("total_input_tokens", 11_200).put("total_output_tokens", 0).put("total_tokens", 11_200))
            .toString())
    }

    private suspend fun route(server: MockWebServer, role: String, trace: String, input: String = "fixture only") =
        ToolDecision.route(app, role, "fixture private chat", input, trace,
            attentionCandidates = emptyList(), privateDialogue = emptyList(),
            sceneAllowedTools = setOf("read_self_preface", "publish_moment"),
            request = ToolDecision.DecisionExchange { key, body, timing, timeout ->
                ToolDecision.exchange(key, body, server.url("/v1beta/decisions").toString(), timing, timeout)
            })

    private suspend fun wire(server: MockWebServer, config: ApiConfiguration, model: DecisionModel): JSONObject {
        val req = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }!!
        assertEquals("POST", req.method)
        assertEquals("/v1beta/decisions", req.path)
        assertEquals(config.apiKey, req.getHeader("x-goog-api-key"))
        assertNull(req.getHeader("Authorization"))
        return JSONObject(req.body.clone().readUtf8()).also { body ->
            assertEquals(setOf("model", "input", "questions"),body.keys().asSequence().toSet())
            assertEquals(model.id, body.getString("model"))
            val q = body.getJSONObject("questions")
            assertTrue(q.has("read_self_preface"))
            assertTrue(q.keys().asSequence().all { q.getJSONObject(it).getString("type") == "noul" })
        }
    }

    private suspend fun loggedUsage(trace: String, model: DecisionModel) {
        val performance = LuluRepositories.performance
        val record = withTimeout(5_000) { performance.consoleRecords.first { it.any { row -> row.turnTraceId == trace } } }
            .single { it.turnTraceId == trace }
        withTimeout(5_000) { performance.awaitPersistence() }
        val persisted = LocalPerformanceRepository(app).usageRecords.first().single { it.id == record.id }
        assertEquals(model.id, record.model)
        assertEquals(model.id, persisted.model)
        assertEquals(11_200L, persisted.promptTokens)
        assertEquals(0L, persisted.completionTokens)
        assertTrue(record.outputReported)
        assertFalse(persisted.cacheReported)
        assertFalse(persisted.estimated)
    }

    @Test fun oldBackupDefaultAndExplicitChoiceFollowActualWireAndIndependentActorPrior() = runBlocking {
        val alpha = account("one")
        val beta = account("two")
        val a = MigratedDomainStores.characters.create("fixture role A", "prior_marker_A").characterId
        val b = MigratedDomainStores.characters.create("fixture role B", "prior_marker_B").characterId
        restoreV1Settings(alpha)
        MockWebServer().use { server ->
            startServer(server)
            assertTrue(requireNotNull(route(server, a, "legacy", "current-A")).tools.contains("read_self_preface"))
            val v1 = wire(server, alpha, DecisionModel.V1)
            val inputA = JSONObject(v1.getString("input"))
            assertEquals("current-A", inputA.getString("latestUserText"))
            assertEquals("prior_marker_A", inputA.getJSONObject("actorPrior").getString("persona"))
            assertFalse(v1.toString().contains("prior_marker_B"))
            loggedUsage("legacy", DecisionModel.V1)

            ToolDecision.setSelectedModel(app, alpha.id, DecisionModel.V2)
            assertTrue(requireNotNull(route(server, b, "explicit-v2", "current-B")).tools.contains("read_self_preface"))
            val v2 = wire(server, alpha, DecisionModel.V2)
            val inputB = JSONObject(v2.getString("input"))
            assertEquals("current-B", inputB.getString("latestUserText"))
            assertEquals("prior_marker_B", inputB.getJSONObject("actorPrior").getString("persona"))
            assertFalse(v2.toString().contains("prior_marker_A"))
            loggedUsage("explicit-v2", DecisionModel.V2)

            ToolDecision.setConfigurationId(app, beta.id)
            assertEquals(DecisionModel.V1, ToolDecision.selectedModel(app, beta.id))
            assertNotNull(route(server, a, "other-account"))
            wire(server, beta, DecisionModel.V1)
            ToolDecision.setConfigurationId(app, alpha.id)
            assertEquals(DecisionModel.V2, ToolDecision.selectedModel(app, alpha.id))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun staleOrUnknownPreferenceKeepsSupportedDefaultAndCannotWriteAnotherConfig() {
        val one = account("present")
        val other = account("not-selected")
        restoreV1Settings(one)
        assertTrue(runCatching { ToolDecision.setSelectedModel(app, other.id, DecisionModel.V2) }.isFailure)
        settings.edit().putString("gemini_tool_decision_model_for_${one.id}", "future-unknown").commit()
        assertEquals(DecisionModel.V1, ToolDecision.selectedModel(app, one.id))
        settings.edit().putInt("gemini_tool_decision_model_for_${one.id}", 2).commit()
        assertEquals(DecisionModel.V1, ToolDecision.selectedModel(app, one.id))
        assertEquals(DecisionModel.V1, ToolDecision.selectedModel(app, other.id))
    }

    @Test fun providerFailureDoesNotReplayOrSuppressV1AndDoesNotPretendSuccess() = runBlocking {
        val role = MigratedDomainStores.characters.create("fixture failing role").characterId
        for (status in listOf(403, 429, 503, 404)) {
            val config = account("reject-$status")
            restoreV1Settings(config)
            ToolDecision.setSelectedModel(app, config.id, DecisionModel.V2)
            MockWebServer().use { server ->
                val calls = AtomicInteger()
                startServer(server) { req ->
                    if (calls.incrementAndGet() == 1) MockResponse().setResponseCode(status).setBody("private-fixture")
                    else validAnswer(req)
                }
                assertNull(route(server, role, "failed-$status"))
                wire(server, config, DecisionModel.V2)
                assertNull(route(server, role, "suppressed-$status"))
                val error = withTimeout(5_000) { LuluRepositories.performance.errorRecords.first {
                    it.any { row -> row.message.contains("trace=failed-$status") }
                } }.first { it.message.contains("trace=failed-$status") }
                assertTrue(error.title.contains("HTTP $status"))
                assertTrue(error.message.contains("模型=gemini-decision-2"))
                assertFalse(error.message.contains("private-fixture"))
                assertFalse(error.message.contains(config.apiKey))
                assertEquals(1, server.requestCount)
                assertTrue(LuluRepositories.performance.consoleRecords.first().none { it.turnTraceId == "failed-$status" })

                ToolDecision.setSelectedModel(app, config.id, DecisionModel.V1)
                assertNotNull(route(server, role, "explicit-back-$status"))
                wire(server, config, DecisionModel.V1)
                loggedUsage("explicit-back-$status", DecisionModel.V1)
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test fun changingSelectionDuringFlightDoesNotApplyStaleResultOrMislabelItsUsage() = runBlocking {
        val config = account("frozen-selection")
        val role = MigratedDomainStores.characters.create("fixture frozen role").characterId
        restoreV1Settings(config)
        ToolDecision.setSelectedModel(app, config.id, DecisionModel.V2)
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            startServer(server) { req ->
                check(release.await(4, TimeUnit.SECONDS)) { "test failed to release request" }
                validAnswer(req)
            }
            val pending = async { route(server, role, "in-flight") }
            try {
                wire(server, config, DecisionModel.V2)
                ToolDecision.setSelectedModel(app, config.id, DecisionModel.V1)
            } finally { release.countDown() }
            assertNull(pending.await())
            loggedUsage("in-flight", DecisionModel.V2)
            assertNotNull(route(server, role, "new-turn"))
            wire(server, config, DecisionModel.V1)
            assertEquals(2, server.requestCount)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun actualSettingsClickUsesDecision2OnTheNextRealRouteAndOnlyThen() = runBlocking {
        val config = account("settings")
        val role = MigratedDomainStores.characters.create("fixture settings role").characterId
        ToolDecision.setConfigurationId(app, config.id)
        val observedRoots = mutableListOf<ViewRootForTest>()
        val old = ViewRootForTest.onViewCreatedCallback
        ViewRootForTest.onViewCreatedCallback = { observedRoots.add(it) }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        try {
            val activity = controller.setup().get()
            // A previous Robolectric activity can leave Compose's process-wide
            // dispatcher bound to its old Choreographer. Drive this activity
            // and its dialog with one fresh lifecycle-bound test frame clock.
            val frames = BroadcastFrameClock()
            val parent = activity.window.decorView.createLifecycleAwareWindowRecomposer(
                Dispatchers.Main.immediate + frames, activity.lifecycle)
            activity.setContent(parent = parent) { MaterialTheme { OptionalModelRolesSettings() } }
            fun settle() {
                repeat(12) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    frames.sendFrame(android.os.SystemClock.elapsedRealtimeNanos())
                    observedRoots.filter { root -> root.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
                }
            }
            fun walk(node: SemanticsNode): Sequence<SemanticsNode> =
                sequenceOf(node) + node.children.asSequence().flatMap(::walk)
            fun node(text: String): SemanticsNode {
                settle()
                val nodes = observedRoots.asSequence().filter { it.view.isAttachedToWindow }
                    .flatMap { walk(it.semanticsOwner.rootSemanticsNode) }.toList()
                return checkNotNull(nodes.firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
                }) { "Missing $text: " + nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.Text) } }
            }
            fun click(text: String) = assertTrue(node(text).config[SemanticsActions.OnClick].action!!.invoke())
            node("Gemini Decision 1")
            assertEquals(ToolDecision.DecisionModel.V1, ToolDecision.selectedModel(app,config.id))
            click("更换模型")
            node("Gemini Decision 1（当前）")
            node("Gemini Decision 2")
            assertEquals(ToolDecision.DecisionModel.V1, ToolDecision.selectedModel(app,config.id))
            click("关闭")
            node("Gemini Decision 1")
            assertEquals(ToolDecision.DecisionModel.V1, ToolDecision.selectedModel(app,config.id))
            click("更换模型")
            click("Gemini Decision 2")
            node("Gemini Decision 2")
            assertEquals(ToolDecision.DecisionModel.V2, ToolDecision.selectedModel(app,config.id))
            assertEquals(config.id, ToolDecision.configurationId(app))
            assertFalse(ToolDecision.enabled(app)) // Choosing a model does not enable the router.
            MockWebServer().use { server ->
                startServer(server)
                assertNull(route(server, role, "still-disabled"))
                assertEquals(0, server.requestCount)
                ToolDecision.setEnabled(app, true)
                assertNotNull(route(server, role, "settings-opt-in"))
                wire(server, config, DecisionModel.V2)
                loggedUsage("settings-opt-in", DecisionModel.V2)
                assertEquals(1, server.requestCount)
            }
        } finally {
            try {
                controller.pause().stop().destroy()
            } finally {
                ViewRootForTest.onViewCreatedCallback = old
            }
        }
    }
}
