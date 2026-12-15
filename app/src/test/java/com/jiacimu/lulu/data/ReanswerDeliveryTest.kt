package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ChatAutoVoicePlayback
import com.jiacimu.lulu.CharacterOutgoingBubble
import com.jiacimu.lulu.SemanticBubbleSeparator
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelReply
import com.jiacimu.lulu.freshReplyWindow
import com.jiacimu.lulu.encodeQqChatImage
import com.jiacimu.lulu.reanswerDeliveryPlan
import com.jiacimu.lulu.regeneratableLatestTurn
import com.jiacimu.lulu.excludedReplyTimelineIds
import com.jiacimu.lulu.system.LuluDeviceToolBridge
import java.util.UUID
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class ReanswerDeliveryTest {
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val chat get() = MigratedDomainStores.chat

    @Before fun prepare() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("lulu_advanced_settings", 0).edit()
            .putBoolean("tts_enabled", false).putBoolean("tts_auto_speak", false).commit()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        role = MigratedDomainStores.characters.create("合成读者", "仅合成对话").characterId
        room = chat.ensureConversation(role, "合成读者").id
    }

    @After fun clean() = MemoryTestEnvironment.release()

    @Test fun oldVoiceAndEmotionCannotBeCopiedToNewTextOrVoice() = runBlocking { reanswerThroughModel(true) }
    @Test fun anOldTextBubbleDoesNotTurnAnExplicitNewNoteToText() = runBlocking { reanswerThroughModel(false) }

    private suspend fun reanswerThroughModel(oldVoice: Boolean) {
        val inbound = chat.sendUserMessage(room, "请给我另一个说法。")
        val old = chat.appendCharacterMessage(room, "同一句。", role,
            voiceNote = oldVoice, voiceSpeechText = if (oldVoice) "[angry]同一句。" else "")
        val snapshot = chat.recordedMessages(room)
        val turn = regeneratableLatestTurn(snapshot, old.id)!!
        val window = freshReplyWindow(snapshot, turn.generatedMessageIds)
        assertEquals(listOf(inbound.id), window.incomingMessages.map { it.id })
        val decision = JSONObject().put("action", "reply").put("bubbles", JSONArray()
            .put(JSONObject().put("text", "同一句。").put("delivery", "text"))
            .put(JSONObject().put("text", "同一句。").put("delivery", "voice").put("speechText", "[whispers]同一句。")))
        val envelope = JSONObject().put("choices", JSONArray().put(JSONObject()
            .put("message", JSONObject().put("content", decision.toString())).put("finish_reason", "stop")))
        val server = MockWebServer().apply {
            enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(envelope.toString()))
            start()
        }
        try {
            val connections = LuluAiServices.connectionStore
            val config = connections.saveConfiguration(null, "local-test", server.url("/").toString(), "test-only")
            val archive = connections.addArchive(config.id, "test")
            var draft: LuluDeviceToolBridge.ReconsideredChatReply? = null
            val answer = LuluDeviceToolBridge.respond(characterId = role, history = "", userText = inbound.content,
                title = "本地回归", archiveId = archive.id, sceneContext = "正在和用户进行文字聊天。",
                reconsiderationEvidenceId = "synthetic-reanswer-$role",
                regenerationExcludedEventIds = excludedReplyTimelineIds(turn.generatedMessageIds, role),
                userEvidenceIds = listOf(inbound.id),
                onReconsiderationDraft = { draft = it }).getOrThrow()
            assertEquals(1, server.requestCount)
            assertEquals(listOf("同一句。"), answer.voiceBubbleTexts)
            assertEquals(listOf("", "[whispers]同一句。"), answer.voiceBubbleSpeechTracks)
            val bubbles = checkNotNull(reanswerDeliveryPlan(answer, draft))
            assertEquals(listOf("text", "voice"), draft?.bubbleDeliveryModes)
            val replaced = checkNotNull(chat.replaceCharacterReplyBubbles(room, turn.generatedMessageIds, bubbles))
            assertEquals("actual modes and performance: " + replaced.map { it.voiceNote to it.voiceSpeechText },
                listOf(false, true), replaced.map { it.voiceNote })
            assertEquals(listOf("", "[whispers]同一句。"), replaced.map { it.voiceSpeechText })
            val reopened = reopenProductionChatFromDisk(app)
            assertEquals(inbound, reopened.recordedMessage(room, inbound.id))
            assertNull(reopened.recordedMessage(room, old.id))
            assertEquals(replaced, reopened.recordedMessages(room).filter { it.id in replaced.map(LuluChatMessage::id) })
        } finally { server.shutdown() }
    }

    @Test fun ownerProxySpeechRemainsAuthoredByOwner() {
        val ownerWords = chat.appendCharacterMessage(room, "用户代发原话", role, onBehalfByOwner = true)
        val latest = chat.recordedMessages(room)
        val candidate = regeneratableLatestTurn(latest, ownerWords.id)
        val replaced = candidate?.let {
            chat.replaceCharacterReply(room, it.generatedMessageIds, listOf("角色替主人改写"))
        }
        assertNull("Owner-proxy speech was selected as role-authored", candidate)
        assertNull(replaced)
        assertNull(chat.replaceCharacterReplyBubbles(room, listOf(ownerWords.id),
            listOf(CharacterOutgoingBubble("角色替主人改写", false))))
        assertEquals(ownerWords, chat.recordedMessage(room, ownerWords.id))
    }

    @Test fun callTranscriptAndOriginalFileAreNotARegeneratableRoleDraft() {
        ChatAutoVoicePlayback.initialize(app)
        val call = "voice-${UUID.randomUUID()}-agent-synthetic"
        val recording = ChatAutoVoicePlayback.saveOwnerVoiceNote(app, call, ByteArray(6_400))
        val saved = recording.readBytes()
        chat.appendVoiceMessage(room, call, "通话原声（合成）", true)
        val current = chat.recordedMessages(room)
        val turn = regeneratableLatestTurn(current, call)
        // Production uses the exact turn and existing durable replacement path.
        val result = turn?.let { chat.replaceCharacterReply(room, it.generatedMessageIds, listOf("不是那段录音")) }
        assertNull(turn)
        assertNull("The replacement must not consume a telephone transcript; original file still exists=${recording.exists()}", result)
        assertNull(chat.replaceCharacterReplyBubbles(room, listOf(call),
            listOf(CharacterOutgoingBubble("不是那段录音", true))))
        assertArrayEquals(saved, recording.readBytes())
        assertEquals("通话原声（合成）", chat.recordedMessage(room, call)?.content)
    }

    @Test fun anUntaggedVoiceRetainsItsPositionAndDoesNotInheritPerformance() {
        val old = chat.appendCharacterMessage(room, "同一句。", role,
            voiceNote = true, voiceSpeechText = "[angry]同一句。")
        val text = "同一句。" + SemanticBubbleSeparator + "同一句。"
        val decision = ModelReply(text, voiceBubbleTexts = listOf("同一句。"))
        val draft = LuluDeviceToolBridge.ReconsideredChatReply(text,
            bubbleDeliveryModes = listOf("voice", "text"))
        val bubbles = checkNotNull(reanswerDeliveryPlan(decision, draft))
        assertEquals(listOf(CharacterOutgoingBubble("同一句。", true),
            CharacterOutgoingBubble("同一句。", false)), bubbles)
        val replaced = checkNotNull(chat.replaceCharacterReplyBubbles(room, listOf(old.id), bubbles))
        assertEquals(listOf(true, false), replaced.map { it.voiceNote })
        assertEquals(listOf("", ""), replaced.map { it.voiceSpeechText })
    }

    @Test fun plainLegacyReplyAndAppendedStickerKeepTheirOwnModes() {
        val old = chat.appendCharacterMessage(room, "旧语音。", role,
            voiceNote = true, voiceSpeechText = "[angry]旧语音。")
        val legacy = ModelReply("这次是文字。")
        val plain = checkNotNull(reanswerDeliveryPlan(legacy, null))
        val replaced = checkNotNull(chat.replaceCharacterReplyBubbles(room, listOf(old.id), plain))
        assertFalse(replaced.single().voiceNote)
        assertEquals("", replaced.single().voiceSpeechText)

        val sticker = encodeQqChatImage("content://synthetic.local/sticker", sticker = true)
        val mixed = ModelReply("放轻声音。" + SemanticBubbleSeparator + sticker,
            voiceBubbleTexts = listOf("放轻声音。"), voiceBubbleSpeechTracks = listOf("[whispers]放轻声音。"))
        val draft = LuluDeviceToolBridge.ReconsideredChatReply(mixed.text, bubbleDeliveryModes = listOf("voice"))
        val bubble = checkNotNull(reanswerDeliveryPlan(mixed, draft))
        val withSticker = checkNotNull(chat.replaceCharacterReplyBubbles(room, replaced.map(LuluChatMessage::id), bubble))
        assertEquals(listOf("放轻声音。", sticker), withSticker.map { it.content })
        assertEquals(listOf(true, false), withSticker.map { it.voiceNote })
        assertEquals(listOf("[whispers]放轻声音。", ""), withSticker.map { it.voiceSpeechText })
        assertEquals(listOf(CharacterOutgoingBubble(sticker, false)),
            reanswerDeliveryPlan(ModelReply(sticker), LuluDeviceToolBridge.ReconsideredChatReply(sticker)))
    }

    @Test fun unresolvedPositionsAndOldReplacementSourceFailWithoutChangingHistory() {
        val old = chat.appendCharacterMessage(room, "原话。", role, voiceNote = true)
        val invalid = ModelReply("新话。", voiceBubbleTexts = listOf("新话。"))
        assertNull(reanswerDeliveryPlan(invalid, null))
        assertNull(reanswerDeliveryPlan(invalid, LuluDeviceToolBridge.ReconsideredChatReply("其他结果。",
            bubbleDeliveryModes = listOf("voice"))))
        assertNull(reanswerDeliveryPlan(invalid, LuluDeviceToolBridge.ReconsideredChatReply("新话。",
            bubbleDeliveryModes = listOf("voice", "text"))))
        val image = encodeQqChatImage("content://synthetic.local/image")
        assertNull(chat.replaceCharacterReplyBubbles(room, listOf(old.id),
            listOf(CharacterOutgoingBubble(image, true))))
        assertEquals(old, chat.recordedMessage(room, old.id))
        val user = chat.sendUserMessage(room, "已经接着聊了。")
        assertNull(chat.replaceCharacterReplyBubbles(room, listOf(old.id),
            listOf(CharacterOutgoingBubble("新话。", true, "[whispers]新话。"))))
        assertEquals(old, chat.recordedMessage(room, old.id))
        assertEquals(user, chat.recordedMessage(room, user.id))
    }

}
