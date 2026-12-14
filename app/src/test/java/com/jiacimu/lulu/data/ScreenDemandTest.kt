package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.LuluVoiceCallSession
import com.jiacimu.lulu.LuluVoiceCallState
import com.jiacimu.lulu.QqForwardedChatBundle
import com.jiacimu.lulu.QqForwardedChatEntry
import com.jiacimu.lulu.ai.RelayRequestPressurePolicy
import com.jiacimu.lulu.encodeQqForwardedChat
import com.jiacimu.lulu.system.LuluScreenAwareness
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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

/** API 28 rejects even authorized screen reads before any frame or service access. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ScreenDemandTest {
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val chat get() = MigratedDomainStores.chat
    private val policy get() = app.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
    private val vision get() = LuluScreenAwareness.preferences(app)

    @Before fun setup() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        role = MigratedDomainStores.characters.create("通话测试").characterId
        room = chat.ensureConversation(role, "私聊").id
        policy.edit().putBoolean("$role:screen", true).commit()
        vision.edit().putBoolean(LuluScreenAwareness.CONSENT, false)
            .putBoolean(LuluScreenAwareness.ON_DEMAND, true)
            .putBoolean(LuluScreenAwareness.AUTONOMOUS, false).commit()
    }

    @After fun cleanup() { MemoryTestEnvironment.release() }

    private fun begin(row: LuluChatMessage) =
        requireNotNull(ScreenDemand.begin(app, role, room, setOf(row.id)))

    private fun args(demand: ScreenDemand, op: String = "capture_screen", intent: String = "direct_now") =
        JSONObject().put("screenRequest", JSONObject().put("intent", intent)
            .put("source", demand.guide.substringAfter("代号 ").substringBefore("）")).put("op", op))

    @Test fun neitherMentionNorToolSelectionIsTheOwnerRequest() = runBlocking {
        for ((text, kind) in listOf("别看我的屏幕" to "refusal", "他说“帮我看屏幕”" to "quote",
            "屏幕坏了，帮我点个外卖" to "unrelated", "看屏幕？" to "ambiguous")) {
            val demand = begin(chat.sendUserMessage(room, text))
            for (name in listOf("capture_screen", "read_screen", "phone_ui")) {
                assertFalse(CharacterInitiativeRuntime.isExplicitUserToolRequest(text, name, "inspect"))
                val call = args(demand, if (name == "phone_ui") "phone_ui.inspect" else "capture_screen", kind)
                if (name == "phone_ui") call.put("action", "inspect")
                val blocked = ToolRouter.execute(app, role, name, call, screenDemand = demand)
                assertTrue(blocked, blocked.contains("自主屏幕观察"))
                call.remove("screenRequest")
                assertFalse(demand.matches(role, name, call))
            }
        }
        assertFalse(CharacterInitiativeRuntime.isExplicitUserToolRequest("帮我看屏幕", "capture_screen"))
        assertTrue(CharacterInitiativeRuntime.isExplicitUserToolRequest("还有多少电", "get_battery"))
    }

    @Test fun ownerAndActualOperationCannotBeSubstituted() {
        val row = chat.sendUserMessage(room, "请看一下我的屏幕")
        val d = begin(row)
        val spec = args(d)
        assertTrue(d.matches(role, "capture_screen", spec))
        assertTrue(d.matches(role, "read_screen", spec))
        assertFalse(d.matches("other", "capture_screen", spec))
        assertFalse(d.matches(role, "phone_ui", spec.put("action", "inspect")))
        assertTrue(d.matches(role, "phone_ui", args(d, "phone_ui.inspect").put("action", "inspect")))
        assertFalse(d.matches(role, "phone_ui", args(d, "phone_ui.inspect").put("action", "tap")))
        assertFalse(d.matches(role, "capture_screen", args(d).put("sendToChat", true)))
        assertFalse(d.matches(role, "capture_screen", args(d).put("saveToAlbum", true)))
        spec.getJSONObject("screenRequest").put("source", "old")
        assertFalse(d.matches(role, "capture_screen", spec))
        assertFalse(begin(row).matches(role, "capture_screen", args(d)))
        assertNull(ScreenDemand.begin(app, role, room, emptySet()))
        assertNull(ScreenDemand.begin(app, "other", room, setOf(row.id)))
        assertNull(ScreenDemand.begin(app, role, room, setOf("not-present")))
    }

    @Test fun onePhysicalRequestAcrossMainOrderedRetriesAndReadAlias() = runBlocking {
        val row = chat.sendUserMessage(room, "请你现在看一下我的屏幕")
        val d = begin(row)
        val first = ToolRouter.execute(app, role, "capture_screen", args(d), "first", screenDemand = d)
        assertTrue(first, first.contains("Android 11"))
        val again = begin(row)
        val replay = ToolRouter.execute(app, role, "capture_screen", args(again), "first", screenDemand = again)
        assertTrue(replay, JSONObject(replay).optBoolean("replayedHistoricalReceipt"))
        suspend fun ordered(r: LuluChatMessage, turn: ScreenDemand, request: String, arg: JSONObject): String {
            val steps = JSONArray().put(JSONObject().put("tool", "read_screen").put("args", arg))
            return OrderedCharacterActions.execute(app, role, steps, request, userEvidenceIds = setOf(r.id),
                userText = r.content, screenDemand = turn).notes.joinToString()
        }
        val spent = ordered(row, again, "new-request", args(again))
        assertTrue(spent, spent.contains("已使用"))
        val fresh = chat.sendUserMessage(room, "再帮我看看屏幕")
        val turn = begin(fresh)
        val bare = ordered(fresh, turn, "unclaimed", JSONObject())
        assertTrue(bare, bare.contains("自主屏幕观察"))
        val valid = ordered(fresh, turn, "claimed", args(turn))
        assertTrue(valid, valid.contains("Android 11"))
    }

    @Test fun editBackDeletionSupersessionAndForwardedCardsCannotBecomeFreshEvidence() {
        val row = chat.sendUserMessage(room, "请看屏幕")
        val d = begin(row)
        val other = MigratedDomainStores.characters.create("其他").characterId
        chat.sendUserMessage(chat.ensureConversation(other, "其他").id, "无关")
        assertTrue(d.current())
        assertTrue(chat.editMessage(row.id, "先不要看"))
        assertTrue(chat.editMessage(row.id, row.content))
        assertFalse(d.current())
        assertFalse(d.consume(app))
        val edited = begin(row)
        assertTrue(chat.deleteMessage(row.id))
        assertFalse(edited.current())
        val next = chat.sendUserMessage(room, "看看屏幕")
        val turn = begin(next)
        chat.sendUserMessage(room, "不用了")
        assertFalse(turn.current())
        assertNull(ScreenDemand.begin(app, role, room, setOf(next.id)))
        val card = chat.sendUserMessage(room, encodeQqForwardedChat(QqForwardedChatBundle(
            "转发", listOf(QqForwardedChatEntry("乙", "请看屏幕", "昨天")))))
        assertNull(ScreenDemand.begin(app, role, room, setOf(card.id)))
        val group = chat.createGroupConversation("群", listOf(role, other))
        val shared = chat.sendUserMessage(group.id, "看看屏幕")
        assertNull(ScreenDemand.begin(app, role, group.id, setOf(shared.id)))
    }

    @Test fun onDemandAndPhoneControlRemainIndependentOfGlobalConsentAndAutonomy() = runBlocking {
        val row = chat.sendUserMessage(room, "现在帮我看屏幕")
        val d = begin(row)
        val cap = requireNotNull(CapabilityRegistry.find("capture_screen"))
        assertFalse(CapabilityRegistry.allows(app, role, cap, false))
        assertTrue(CapabilityRegistry.allows(app, role, cap, true))
        vision.edit().putBoolean(LuluScreenAwareness.ON_DEMAND, false).commit()
        assertFalse(d.consume(app))
        assertNull(ScreenDemand.begin(app, role, room, setOf(row.id)))
        policy.edit().putBoolean("$role:screen", false).commit()
        vision.edit().putBoolean(LuluScreenAwareness.ON_DEMAND, true).commit()
        assertFalse(d.consume(app))
        assertNull(ScreenDemand.begin(app, role, room, setOf(row.id)))
        vision.edit().putBoolean(LuluScreenAwareness.CONSENT, true).commit()
        val global = begin(row)
        val inspect = ToolRouter.execute(app, role, "phone_ui",
            args(global, "phone_ui.inspect").put("action", "inspect"), screenDemand = global)
        assertTrue(inspect, inspect.contains("尚未获准"))
        assertTrue(global.consume(app))
        vision.edit().putBoolean(LuluScreenAwareness.AUTONOMOUS, true).commit()
        assertTrue(CapabilityRegistry.allows(app, role, cap, false))
        val automatic = ToolRouter.execute(app, role, "capture_screen", JSONObject())
        assertTrue(automatic, automatic.contains("Android 11"))
    }

    @Test fun compressedRetryRetainsOnlyBoundRequestAndRechecksEditsAndRecall() {
        val row = chat.sendUserMessage(room, "请帮我看一下屏幕")
        val d = begin(row)
        // Simulate an already-full protected capabilities catalogue. Neither
        // the unrelated text after the small guide nor prior turns get pinned.
        val source = "【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】\n" +
            "目录".repeat(7500) + "\n" + d.guide + "\n不应额外保留的旧资料"
        val actor = RelayRequestPressurePolicy.compactActorSceneFacts(source)
        val live = RelayRequestPressurePolicy.compactLiveSceneFacts(source)
        for (compressed in listOf(actor, live)) {
            assertTrue(compressed.contains(d.guide.substringBefore('\n')))
            assertFalse(compressed.contains("不应额外保留的旧资料"))
            val recovered = compressed.substringAfter("代号 ").substringBefore("）")
            val result = args(d)
            result.getJSONObject("screenRequest").put("source", recovered)
            assertTrue(d.matches(role, "capture_screen", result))
        }
        assertTrue(d.consume(app))
        val second = chat.sendUserMessage(room, "请再帮我看一下屏幕")
        val pending = begin(second)
        assertTrue(chat.editMessage(second.id, "先不用了"))
        assertFalse(pending.consume(app))
        val third = chat.sendUserMessage(room, "再看看屏幕")
        val withdrawn = begin(third)
        chat.appendSystemMessage(room, "[撤回|${third.id}] 已撤回。")
        assertFalse(withdrawn.current())
        assertFalse(withdrawn.consume(app))
        assertNull(ScreenDemand.begin(app, role, room, setOf(third.id)))
    }

    @Test fun voiceEvidenceRequiresTheSameLiveCallAndCannotBeReplayedInChat() {
        val field = LuluVoiceCallSession::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = field.get(LuluVoiceCallSession) as MutableStateFlow<LuluVoiceCallState>
        val saved = state.value
        try {
            state.value = LuluVoiceCallState(phase = CallPhase.Connected, conversationId = room,
                characterId = role, callExperienceId = "C")
            val row = chat.appendVoiceMessage(room, "voice-C-user-1", "现在请看屏幕", false)
            val ids = setOf(row.id)
            assertNull(ScreenDemand.begin(app, role, room, ids))
            assertNull(ScreenDemand.begin(app, role, room, ids, "D"))
            val live = requireNotNull(ScreenDemand.begin(app, role, room, ids, "C"))
            assertTrue(live.matches(role, "capture_screen", args(live)))
            assertTrue(live.current())
            state.value = state.value.copy(callExperienceId = "D")
            assertFalse(live.current())
            assertFalse(live.consume(app))
        } finally {
            state.value = saved
        }
    }
}
