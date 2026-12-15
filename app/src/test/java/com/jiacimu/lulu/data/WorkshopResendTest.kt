package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
@Config(manifest = Config.NONE, sdk = [28])
class WorkshopResendTest {
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val chat get() = MigratedDomainStores.chat

    @Before fun setUp() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        role = MigratedDomainStores.characters.create("工坊校验角色").characterId
        room = chat.ensureConversation(role, "原私聊").id
    }

    @After fun tearDown() { MemoryTestEnvironment.release() }

    private fun create(publish: Boolean) = JSONObject().put("op", "work_create")
        .put("title", "雨窗合成件").put("text", "这是本地合成原稿。").put("publish", publish)
    private fun version(op: String, id: String, v: Int) = JSONObject()
        .put("op", op).put("id", id).put("expectedVersion", v)
    private fun cards(roomId: String = room) = chat.recordedMessages(roomId).filter {
        WorkshopHtmlWorks.giftRef(it.content) != null && it.sender == LuluChatMessage.Sender.Character
    }
    private fun receipt(id: String) = SharedExperienceTimeline.eventsByIds(role, listOf("tool-$role-$id")).single()
    private suspend fun tool(id: String, args: JSONObject, owner: String = role, cause: String = "") =
        JSONObject(ToolRouter.execute(app, owner, "self_workshop", args, requestId = id, causeEvidenceId = cause))
    private fun assertSuccess(result: JSONObject) = assertTrue(result.toString(), result.getBoolean("success"))
    private suspend fun resend(
        request: String, args: JSONObject, source: LuluChatMessage, owner: String = role,
        expected: List<LuluChatMessage> = listOf(source),
    ) = withContext(PrivateTurnSources(owner, expected)) { tool(request, args, owner, source.id) }

    @Test(timeout = 30_000) fun firstAndSecondPublishKeepDedupeButExplicitNewTurnGetsNewNativeCard() = runBlocking {
        val created = tool("draft-only", create(false))
        assertSuccess(created)
        assertTrue(cards().isEmpty())
        val id = created.getString("id")
        val publish = version("work_publish", id, 1)
        assertSuccess(tool("publish-first", publish))
        val original = cards().single()
        assertSuccess(tool("publish-again", publish))
        assertEquals(listOf(original), cards())
        val literalReplay = JSONObject(ToolRouter.execute(app, role, "send_private_message",
            JSONObject().put("text", original.content), requestId = "legacy-plain"))
        assertSuccess(literalReplay)
        assertEquals(listOf(original), cards())
        val originalPublication = WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), true).single().toString()
        val originalDraft = WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), false).single().toString()

        val input = chat.sendUserMessage(room, "再发我这一版。")
        val args = version("work_resend", id, 1).put("reason", "给同一会话重发原件")
        val sent = resend("native-resend", args, input)
        assertSuccess(sent)
        assertEquals(room, sent.getString("conversationId"))
        assertEquals("unknown", sent.getString("openedStatus"))
        assertTrue(sent.getBoolean("executedThisInvocation"))
        val appeared = cards().last()
        assertEquals(2, cards().size)
        assertEquals(appeared.id, sent.getJSONArray("deliveredMessageIds").getString(0))
        assertNotEquals(original.id, appeared.id)
        assertEquals(original.content, appeared.content)
        assertEquals(role, appeared.authorCharacterId)
        assertFalse(appeared.voiceNote)
        assertNotNull(WorkshopHtmlWorks.published(CharacterLifeStore.state(role),
            requireNotNull(WorkshopHtmlWorks.giftRef(appeared.content))))
        assertEquals(originalPublication, WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), true).single().toString())
        assertEquals(originalDraft, WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), false).single().toString())
        assertFalse(SearchReceiptFeedback.completedEvidence(receipt("native-resend")))
        assertFalse(SearchReceiptFeedback.needsImmediatePerception(receipt("native-resend")))

        val sameCall = resend("native-resend", args, input)
        assertTrue(sameCall.getBoolean("replayedHistoricalReceipt"))
        assertFalse(sameCall.getBoolean("executedThisInvocation"))
        val sameTurn = resend("different-model-dispatch-same-owner-bubble", args, input)
        assertTrue(sameTurn.getBoolean("replayedHistoricalReceipt"))
        assertEquals(appeared.id, sameTurn.getString("existingMessageId"))
        assertFalse(sameTurn.has("deliveredMessageIds"))
        val reopened = InMemoryLuluChatStore(true).also { it.initialize(app) }
        assertEquals(listOf(original.id, appeared.id), reopened.recordedMessages(room).filter {
            WorkshopHtmlWorks.giftRef(it.content) != null
        }.map { it.id })
        assertEquals(2, cards().size)

        val nextInput = chat.sendUserMessage(room, "请再给我同一个版本。")
        assertSuccess(resend("new-owner-turn", args, nextInput))
        assertEquals(3, cards().map { it.id }.distinct().size)
        assertTrue(cards().all { it.content == original.content })
    }

    @Test(timeout = 30_000) fun publishedOldVersionCanBeResentDespiteNewDraftButNeverAfterWithdrawal() = runBlocking {
        val first = tool("draft", create(false))
        val id = first.getString("id")
        val v1 = version("work_resend", id, 1)
        val draftAsk = chat.sendUserMessage(room, "发这版。")
        val refused = resend("unpublished-draft", v1, draftAsk)
        assertFalse(refused.getBoolean("success"))
        assertTrue(cards().isEmpty())
        assertFalse(SearchReceiptFeedback.needsImmediatePerception(receipt("unpublished-draft")))

        assertSuccess(tool("publish", version("work_publish", id, 1)))
        assertSuccess(tool("write-new-draft", version("work_revise", id, 1)
            .put("title", "只修改草稿").put("text", "不应该送出这版。").put("publish", false)))
        val input = chat.sendUserMessage(room, "发已发布的那版。")
        assertFalse(resend("unpublished-newer", version("work_resend", id, 2), input).getBoolean("success"))
        assertSuccess(resend("older-still-published", v1, input))
        assertEquals(listOf(1, 1), cards().map { WorkshopHtmlWorks.giftRef(it.content)?.version })
        val count = cards().size

        assertSuccess(tool("withdraw", JSONObject().put("op", "work_unpublish").put("id", id)))
        val next = chat.sendUserMessage(room, "再发一次。")
        assertFalse(resend("withdrawn", v1, next).getBoolean("success"))
        assertEquals(count, cards().size)
        assertNull(WorkshopHtmlWorks.published(CharacterLifeStore.state(role),
            requireNotNull(WorkshopHtmlWorks.giftRef(cards().first().content))))
    }

    @Test(timeout = 30_000) fun cannotSendFromOtherRoleGroupOrEditedOrMissingOwnerProof() = runBlocking {
        val first = tool("published", create(true))
        val id = first.getString("id")
        val args = version("work_resend", id, 1)
        val roleB = MigratedDomainStores.characters.create("其他角色").characterId
        val otherRoom = chat.ensureConversation(roleB, "其他角色的私聊").id
        val otherInput = chat.sendUserMessage(otherRoom, "给我你同事的原稿。")
        assertFalse(resend("other-role", args, otherInput, roleB).getBoolean("success"))
        assertTrue(cards(otherRoom).isEmpty())
        assertFalse(resend("foreign-source-in-role-a", args, otherInput).getBoolean("success"))
        val group = chat.createGroupConversation("公聊", listOf(role, roleB))
        val groupInput = chat.sendUserMessage(group.id, "发到这里。")
        assertFalse(resend("group", args, groupInput).getBoolean("success"))
        assertTrue(cards(group.id).isEmpty())
        val input = chat.sendUserMessage(room, "给我原版。")
        assertFalse(tool("without-source-lease", args, role, input.id).getBoolean("success"))
        assertFalse(resend("wrong-target", JSONObject(args.toString()).put("conversationId", otherRoom), input)
            .getBoolean("success"))
        assertFalse(resend("non-string-metadata-is-not-authority", JSONObject(args.toString())
            .put("reason", JSONObject().put("conversationId", otherRoom)), input).getBoolean("success"))
        val frozen = PrivateTurnSources(role, listOf(input))
        assertTrue(chat.editMessage(input.id, "不用发了。"))
        assertFalse(withContext(frozen) { tool("changed-source", args, role, input.id) }.getBoolean("success"))
        assertEquals(1, cards().size)
    }

    @Test(timeout = 30_000) fun explicitNewOwnerTurnCanResendButSameTurnDoesNotResurrectDeletedCard() = runBlocking {
        val id = tool("published", create(true)).getString("id")
        val args = version("work_resend", id, 1)
        val source = chat.sendUserMessage(room, "再发。")
        val actual = resend("first-send", args, source)
        assertSuccess(actual)
        val removed = actual.getJSONArray("deliveredMessageIds").getString(0)
        assertTrue(chat.deleteMessage(removed))
        assertFalse(resend("one-turn-retry-with-another-request", args, source).getBoolean("success"))
        assertEquals(1, cards().size)
        val next = chat.sendUserMessage(room, "现在我想再要一份。")
        assertSuccess(resend("independent-request", args, next))
        assertEquals(2, cards().size)
        assertTrue(cards().none { it.id == removed })
    }
    @Test(timeout = 30_000) fun failedPublishCommitNeverAuthorizesResend() = runBlocking {
        val created = tool("draft-before-failure", create(false))
        val id = created.getString("id")
        val prefField = CharacterLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefField.get(CharacterLifeStore) as android.content.SharedPreferences
        val failed = object : android.content.SharedPreferences by original {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = original.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean = false
                }
            }
        }
        prefField.set(CharacterLifeStore, failed)
        try {
            assertTrue(runCatching { CharacterLifeStore.executeWorkshop(role, version("work_publish", id, 1)) }
                .isFailure)
        } finally {
            prefField.set(CharacterLifeStore, original)
        }
        val source = chat.sendUserMessage(room, "发刚才那版。")
        assertFalse(resend("try-after-publish-failure", version("work_resend", id, 1), source).getBoolean("success"))
        assertTrue(WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), true).isEmpty())
        assertTrue(cards().isEmpty())
    }

    @Test(timeout = 30_000) fun successfullySavedCardRemainsDeliveredIfLaterTimelineProjectionThrows() = runBlocking {
        val id = tool("published-before-timeline-failure", create(true)).getString("id")
        val args = version("work_resend", id, 1)
        val source = chat.sendUserMessage(room, "把已发布版给我。")
        val dbHelper = SharedExperienceTimeline::class.java.getDeclaredField("helper").apply { isAccessible = true }
            .get(SharedExperienceTimeline) as android.database.sqlite.SQLiteOpenHelper
        val db = dbHelper.writableDatabase
        db.execSQL("CREATE TRIGGER fail_only_synthetic_resend BEFORE INSERT ON timeline_events " +
            "WHEN NEW.id LIKE 'work-resend-%' BEGIN SELECT RAISE(ABORT, 'synthetic timeline failure'); END")
        val cardId: String
        try {
            val sent = resend("send-with-postcommit-failure", args, source)
            assertSuccess(sent)
            assertTrue(sent.getBoolean("executedThisInvocation"))
            cardId = sent.getJSONArray("deliveredMessageIds").getString(0)
            assertEquals(cards().last().id, cardId)
            assertEquals(2, cards().size)
            assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(cardId)).isEmpty())
            val cold = InMemoryLuluChatStore(true).also { it.initialize(app) }
            assertNotNull(cold.recordedMessage(room, cardId))
        } finally {
            db.execSQL("DROP TRIGGER fail_only_synthetic_resend")
        }
        val sameTurn = resend("recover-with-same-user-source", args, source)
        assertTrue(sameTurn.getBoolean("replayedHistoricalReceipt"))
        assertEquals(cardId, sameTurn.getString("existingMessageId"))
        assertEquals(2, cards().size)
        assertEquals(cardId, SharedExperienceTimeline.eventsByIds(role, listOf(cardId)).single().id)
    }

    @Test(timeout = 30_000) fun concurrentWithdrawalThatWinsBeforeChatCommitCannotLeaveANewCard() = runBlocking {
        val work = tool("publish-for-race", create(true))
        val id = work.getString("id")
        val source = chat.sendUserMessage(room, "再发这一版。")
        val evidence = SharedExperienceTimeline.eventsByIds(role, listOf(source.id)).single()
        val lease = PrivateTurnSources(role, listOf(source))
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val checks = java.util.concurrent.atomic.AtomicInteger()
        val pending = async(kotlinx.coroutines.Dispatchers.IO + lease) {
            runCatching {
                WorkshopResend.deliver(role, version("work_resend", id, 1), evidence, false) {
                    // Admission succeeds. Pause the second check inside the
                    // chat lock, just before the publication-aware native write.
                    if (checks.incrementAndGet() == 2) {
                        entered.countDown()
                        check(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    true
                }
            }
        }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertSuccess(CharacterLifeStore.executeWorkshop(role,
                JSONObject().put("op", "work_unpublish").put("id", id)))
        } finally {
            resume.countDown()
        }
        assertTrue(pending.await().isFailure)
        assertEquals(2, checks.get())
        assertEquals(1, cards().size)
        assertTrue(WorkshopHtmlWorks.visible(CharacterLifeStore.state(role), true).isEmpty())
    }
}
