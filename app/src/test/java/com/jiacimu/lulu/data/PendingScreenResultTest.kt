package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.LuluVoiceCallSession
import com.jiacimu.lulu.LuluVoiceCallState
import com.jiacimu.lulu.ai.ModelPostTransport
import com.jiacimu.lulu.system.LuluRolePhoneAuthorization
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.PendingScreenResult
import com.jiacimu.lulu.system.ScreenDeliveryStopped
import com.jiacimu.lulu.system.ScreenDisclosureHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the real one-shot body without sending anything to a server. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class PendingScreenResultTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val calls = LuluVoiceCallSession::class.java.getDeclaredField("mutableState").run {
        isAccessible = true
        @Suppress("UNCHECKED_CAST")
        get(LuluVoiceCallSession) as MutableStateFlow<LuluVoiceCallState>
    }
    private val previous = calls.value
    private lateinit var role: String
    private val sink = Buffer()
    private var entries = 0

    @Before fun prepare() {
        MemoryTestEnvironment.release()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        role = MigratedDomainStores.characters.create("测试角色").characterId
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, true))
        LuluScreenAwareness.preferences(app).edit().putBoolean(LuluScreenAwareness.CONSENT, false)
            .putBoolean(LuluScreenAwareness.ON_DEMAND, true)
            .putBoolean(LuluScreenAwareness.AUTONOMOUS, true).commit()
        calls.value = LuluVoiceCallState(phase = CallPhase.Connected, characterId = role,
            conversationId = MigratedDomainStores.chat.ensureConversation(role, "测试通话").id,
            callExperienceId = "call-a")
    }

    @After fun release() {
        calls.value = previous
        MemoryTestEnvironment.release()
    }

    private fun observed(): PendingScreenResult.Gate {
        val args = JSONObject().put("_handoffToRole", true)
        val pending = requireNotNull(PendingScreenResult.begin(app, role, "turn", "capture_screen",
            args, null, null, "call-a"))
        val result = JSONObject().put("success", true).put("status", "observed")
            .put("packageName", "fixture.display").put("framePendingModel", true)
            .put("frameUserRequested", false).toString()
        val receipt = JSONObject().put("characterId", role).put("requestId", "turn")
            .put("tool", "capture_screen").put("fingerprint", ToolRouter.requestFingerprint("capture_screen", args))
            .put("result", result).toString()
        SharedExperienceTimeline.record("tool-$role-turn", role, "测试", "工具", receipt,
            triggerExtraction = false, source = "tool-router", taskId = "turn",
            evidenceKind = EventEvidenceKind.ToolResult)
        return pending.bind(result).also { assertTrue(it()) }
    }

    private fun submit(gate: PendingScreenResult.Gate?, before: () -> Unit = {}, after: () -> Unit = {}) =
        runBlocking {
            val local = OkHttpClient.Builder().addInterceptor { chain ->
                entries++
                before()
                checkNotNull(chain.request().body).writeTo(sink)
                after()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("test").body("ok".toResponseBody()).build()
            }.build()
            PendingScreenResult.submit(gate) {
                Result.success(ModelPostTransport.execute("http://127.0.0.1:1/", emptyMap(), "fixture", 5_000,
                    transportClient = local, beforeBody = gate?.let { it::beforeWrite }) { it.code })
            }
        }

    @Test fun revocationAfterCaptureIsItsOwnTerminalNotAModelErrorOrSilence() {
        val gate = observed()
        val answer = submit(gate, before = { LuluRolePhoneAuthorization.setGranted(app, role, false) })
        val stopped = answer.exceptionOrNull() as ScreenDeliveryStopped
        assertFalse(stopped.previousWriteStarted)
        assertFalse(stopped.chatAlreadySent)
        assertEquals("已取得画面，本次未传给模型", stopped.message)
        assertEquals(0L, sink.size)
        assertEquals(1, entries)
        assertEquals("turn", SharedExperienceTimeline.eventsByIds(role, listOf("tool-$role-turn")).single().taskId)
        LuluRolePhoneAuthorization.setGranted(app, role, true)
        assertFalse(gate())
    }

    private fun switch(key: String, value: Boolean) {
        assertTrue(ScreenDisclosureHistory.commit(LuluScreenAwareness.preferences(app), key, value))
    }

    @Test fun regrantBetweenTwoChecksDoesNotRescueAnOldFrame() {
        val old = observed()
        val reply = submit(old, before = {
            assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, false))
            assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, true))
        })
        assertTrue(reply.exceptionOrNull() is ScreenDeliveryStopped)
        assertEquals(0L, sink.size)
        assertTrue(LuluScreenAwareness.autonomousAllowed(app, role))
        assertEquals(200, submit(observed()).getOrThrow())
        assertEquals("fixture", sink.readUtf8())
    }

    @Test fun oneOriginalPathCanSurviveButTwoInterruptedPathsNeverCombine() {
        switch(LuluScreenAwareness.CONSENT, true)
        val old = observed()
        val inspect = ScreenDisclosureHistory.observe(app, role, requested = false, roleOnly = true)
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, false))
        assertTrue(LuluRolePhoneAuthorization.setGranted(app, role, true))
        assertTrue(old()) // this capture retained global consent throughout
        assertFalse(inspect()) // phone_ui.inspect requires the original role grant
        switch(LuluScreenAwareness.CONSENT, false)
        switch(LuluScreenAwareness.CONSENT, true)
        assertFalse(old()) // at no point were both grants off together
        assertTrue(observed()())
    }

    @Test fun directRequestsDoNotDependOnAutonomyButStillNeedOnDemand() {
        val automatic = observed()
        val direct = ScreenDisclosureHistory.observe(app, role, requested = true, roleOnly = false)
        switch(LuluScreenAwareness.AUTONOMOUS, false)
        switch(LuluScreenAwareness.AUTONOMOUS, true)
        assertFalse(automatic())
        assertTrue(direct())
        switch(LuluScreenAwareness.ON_DEMAND, false)
        switch(LuluScreenAwareness.ON_DEMAND, true)
        assertFalse(direct())
        assertTrue(observed()())
    }

    @Test fun nestedReenableIsStillANewGrant() {
        val preferences = LuluScreenAwareness.preferences(app)
        val old = observed()
        val key = LuluScreenAwareness.ON_DEMAND
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, changed ->
            if (changed == key && !prefs.getBoolean(key, true)) switch(key, true)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        try {
            switch(key, false)
            assertTrue(preferences.getBoolean(key, true))
            assertFalse(old())
            assertTrue(observed()())
        } finally {
            preferences.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test fun replacementCallCannotInheritPendingBodyButUnrelatedBodyIsUnaffected() {
        val answer = submit(observed(), before = { calls.value = calls.value.copy(callExperienceId = "call-b") })
        assertTrue(answer.exceptionOrNull() is ScreenDeliveryStopped)
        assertEquals(0L, sink.size)
        assertEquals(200, submit(null).getOrThrow())
        assertEquals("fixture", sink.readUtf8())
    }

    @Test fun ordinaryWriteIsNotReplayedOrUndoneByLaterRevocation() {
        val gate = observed()
        val result = submit(gate, after = { LuluRolePhoneAuthorization.setGranted(app, role, false) })
        assertEquals(200, result.getOrThrow())
        assertEquals("fixture", sink.readUtf8())
        assertEquals(1, entries)
        assertFalse(gate())
        assertTrue(gate.terminal().previousWriteStarted)
    }

    @Test fun unrelatedCancellationStillPropagates() {
        val cause = CancellationException("unrelated")
        val failure = runCatching {
            runBlocking { PendingScreenResult.submit<Unit>(observed()) { throw cause } }
        }.exceptionOrNull()
        // Debug stack-trace recovery at withContext may copy the exception
        // once. It must propagate the original object, never a screen stop.
        assertTrue(failure is CancellationException)
        assertEquals(cause.javaClass, failure!!.javaClass)
        assertEquals(cause.message, failure.message)
        assertSame(cause, if (failure === cause) failure else failure.cause)
    }
}
