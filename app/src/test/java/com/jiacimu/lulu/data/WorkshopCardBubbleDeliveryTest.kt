package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.CharacterReplyPresentation
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.SemanticBubbleSeparator
import com.jiacimu.lulu.appendRoleReplyWithPacingReceipt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
import java.util.UUID

/** Real role workshop -> actual sender -> persisted chat and tool receipt. No audio provider. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class WorkshopCardBubbleDeliveryTest {
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val chat get() = MigratedDomainStores.chat

    @Before fun start() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        // Only real chat persistence is needed; never enable a TTS provider.
        app.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("tts_enabled", false).commit()
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        UserInteractionPresenceStore.initialize(app)
        CompanionPresenceStore.initialize(app)
        CommitmentTaskStore.initialize(app)
        role = MigratedDomainStores.characters.create("灯塔", "安静").characterId
        room = chat.ensureConversation(role, "灯塔").id
    }

    @After fun stop() {
        CommitmentTaskStore.clearCharacter(role)
        CommitmentTaskStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CommitmentTaskStore, null)
        MemoryTestEnvironment.release()
    }

    private fun createWork(publish: Boolean = true): JSONObject =
        CharacterLifeStore.executeWorkshop(role, JSONObject().put("op", "work_create")
            .put("title", "合成河灯").put("text", "第一版").put("publish", publish))
            .also { assertTrue(it.toString(), it.getBoolean("success")) }

    private fun revise(id: String, publish: Boolean): JSONObject =
        CharacterLifeStore.executeWorkshop(role, JSONObject().put("op", "work_revise")
            .put("id", id).put("expectedVersion", 1).put("title", "合成河灯").put("text", "第二版")
            .put("publish", publish)).also { assertTrue(it.toString(), it.getBoolean("success")) }

    private fun unpublish(id: String) {
        val result = CharacterLifeStore.executeWorkshop(role, JSONObject().put("op", "work_unpublish").put("id", id))
        assertTrue(result.toString(), result.getBoolean("success"))
    }

    private fun args(vararg bubbles: String, modes: List<String>? = null): JSONObject =
        JSONObject().put("text", bubbles.joinToString(SemanticBubbleSeparator)).also {
            modes?.let { modes -> it.put("bubbleDeliveries", JSONArray(modes)) }
        }

    private suspend fun send(args: JSONObject, request: String = UUID.randomUUID().toString()): JSONObject =
        JSONObject(ToolRouter.execute(app, role, "send_private_message", args, requestId = request))

    private fun delivered() = chat.recordedMessages(room).filter { it.sender == LuluChatMessage.Sender.Character }

    private fun ids(result: JSONObject): List<String> = result.optJSONArray("deliveredMessageIds")?.let {
        (0 until it.length()).map(it::getString)
    }.orEmpty()

    @Test fun oldVersionInSecondBubbleNeverDeliversOrSuppliesSuccess() = runBlocking {
        val work = createWork()
        val old = work.getString("chatCard")
        val current = revise(work.getString("id"), publish = true).getString("chatCard")
        assertFalse(send(args(old)).optBoolean("success")) // independent old card was already rejected
        val prefix = "想给你看看。"
        val mixed = send(args(prefix, old, modes = listOf("text", "text")))
        assertFalse(mixed.toString(), mixed.optBoolean("success"))
        assertTrue(delivered().isEmpty())
        assertTrue(ids(mixed).isEmpty())
        assertTrue(WorkshopHtmlWorks.deliveredForRole(role).isEmpty())
        val next = send(args(current))
        assertTrue(next.toString(), next.optBoolean("success"))
        assertEquals(listOf(current), delivered().map { it.content })
        assertEquals(delivered().map { it.id }, ids(next))
    }

    @Test fun withdrawnCardAfterAParagraphIsRejectedButAnInlineQuoteIsStillWords() = runBlocking {
        val work = createWork()
        val card = work.getString("chatCard")
        unpublish(work.getString("id"))
        val paragraphs = send(JSONObject().put("text", "想给你看看。\n\n$card"))
        assertFalse(paragraphs.toString(), paragraphs.optBoolean("success"))
        assertTrue(delivered().isEmpty())
        val quote = "旧消息写的是 $card 这段文字。"
        assertTrue(send(args(quote)).optBoolean("success"))
        assertEquals(listOf(quote), delivered().map { it.content })
        assertTrue(WorkshopHtmlWorks.deliveredForRole(role).isEmpty())
    }

    @Test fun voiceOnlyBelongsToPrefaceNotToCardForExplicitAndLegacyChoices() = runBlocking {
        val card = createWork().getString("chatCard")
        val preface = "我把灯点亮了。"
        val wrong = send(args(preface, card, modes = listOf("text", "voice")))
        assertFalse(wrong.toString(), wrong.optBoolean("success"))
        assertTrue(delivered().isEmpty())
        assertFalse(send(args(card).put("voiceBubbles", JSONArray().put(card))).optBoolean("success"))
        assertFalse(send(args(preface, card).put("voiceBubbles", JSONArray().put(card))).optBoolean("success"))
        assertTrue(delivered().isEmpty())
        val right = send(args(preface, card, modes = listOf("voice", "text"))
            .put("bubbleSpeechTracks", JSONArray().put("[whispers]$preface").put("")))
        val messages = delivered()
        assertTrue(right.toString(), right.optBoolean("success"))
        assertEquals(messages.map { it.id }, ids(right))
        assertEquals(listOf(preface, card), messages.map { it.content })
        assertEquals(listOf(true, false), messages.map { it.voiceNote })
        assertTrue(messages[0].voiceSpeechText.contains("whispers"))
        assertEquals("", messages[1].voiceSpeechText)
    }

    @Test fun replacementWhilePacingPreservesActuallySentPrefaceButNotOldCardOrTail() = runBlocking {
        val work = createWork()
        val card = work.getString("chatCard")
        val preface = "先跟你说一句。"
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            appendRoleReplyWithPacingReceipt(room, role, "灯塔", CharacterReplyPresentation(
                content = listOf(preface, card, "这句也还没送。").joinToString(SemanticBubbleSeparator),
                bubbleDeliveryModes = listOf("voice", "text", "text"),
                preserveAuthoredBubbleBoundaries = true))
        }
        assertEquals(listOf(preface), delivered().map { it.content })
        revise(work.getString("id"), publish = true)
        val sent = pending.await()
        assertFalse(sent.complete)
        assertFalse(sent.superseded)
        assertEquals(listOf(preface), delivered().map { it.content })
        assertEquals(delivered().map { it.id }, sent.messageIds)
        assertTrue(WorkshopHtmlWorks.deliveredForRole(role).isEmpty())
    }

    @Test fun publishedVersionRemainsSendableDuringOnlyDraftEditAndDedupesItsOwnReceipt() = runBlocking {
        val work = createWork()
        val old = work.getString("chatCard")
        val id = work.getString("id")
        revise(id, publish = false)
        val first = send(args(old), request = "original-card-version")
        assertTrue(first.toString(), first.optBoolean("success"))
        val original = delivered().single()
        assertFalse(original.voiceNote)
        val replay = send(args(old))
        assertTrue(replay.toString(), replay.optBoolean("success"))
        assertTrue(ids(replay).isEmpty())
        assertEquals(original, delivered().single())
        val next = CharacterLifeStore.executeWorkshop(role, JSONObject().put("op", "work_publish")
            .put("id", id).put("expectedVersion", 2)).getString("chatCard")
        assertTrue(send(args(next)).optBoolean("success"))
        assertEquals(listOf(old, next), delivered().map { it.content })
        assertEquals(original, delivered().first())
        val historical = send(args(old), request = "original-card-version")
        assertTrue(historical.toString(), historical.optBoolean("replayedHistoricalReceipt"))
        assertFalse(historical.optBoolean("executedThisInvocation", true))
        assertEquals(listOf(original.id), ids(historical))
        assertFalse(send(args("跟你分享。", old)).optBoolean("success"))
        assertEquals(listOf(old, next), delivered().map { it.content })
        val cold = reopenProductionChatFromDisk(app).recordedMessages(room)
            .filter { it.sender == LuluChatMessage.Sender.Character }
        assertEquals(delivered(), cold)
    }
}
