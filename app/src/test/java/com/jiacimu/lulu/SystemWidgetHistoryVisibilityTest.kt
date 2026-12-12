package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.CharacterSettings
import com.jiacimu.lulu.data.ChatRowStorage
import com.jiacimu.lulu.data.InMemoryLuluChatStore
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.MomentFriendAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal class LauncherFixtures(val app: Context) {
    fun row(id: String, text: String, sender: String = "Character", chat: String = "one",
        micros: String = "001000") = JSONObject().put("id", id).put("conversationId", chat)
        .put("sender", sender).put("status", "Sent").put("content", text)
        .put("createdAt", "2026-01-01T00:00:00." + micros + "Z")

    fun receipt(target: String, id: String = "notice") = row(id, "[撤回|$target] 已撤回", "System")

    fun seed(vararg history: JSONObject, second: List<JSONObject> = emptyList()): String {
        app.deleteDatabase(ChatRowStorage.FILE_NAME)
        fun conversation(id: String, role: String) = JSONObject().put("id", id).put("characterId", role)
            .put("title", role).put("lastMessage", "STALE_PREVIEW").put("unreadCount", 7)
            .put("updatedAt", "2026-01-01T00:00:00Z")
        val raw = JSONObject().put("conversations", JSONArray()
            .put(conversation("one", "a")).put(conversation("two", "b")))
            .put("messages", JSONObject().put("one", JSONArray(history.toList())).put("two", JSONArray(second)))
            .toString()
        assertTrue(app.getSharedPreferences("lulu_chat_store", 0).edit().clear().putString("state_v1", raw).commit())
        return raw
    }

    fun post(role: String, content: String) = JSONObject().put("authorType", "Character")
        .put("authorCharacterId", role).put("createdAt", "2026-01-01T04:05:06Z").put("content", content)
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SystemWidgetHistoryVisibilityTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val data = LauncherFixtures(app)

    private fun sample() = with(data) { seed(row("first", "LEGAL", micros = "000000"),
        row("latest", "RECALLED"), receipt("latest")) }

    @Test fun legacyDoesNotDisplayWithdrawnBody() {
        assertEquals("LEGAL", SystemWidgetProjection.chats(sample()).getValue("a").latest?.text)
    }

    @Test fun liveDoesNotDisplayWithdrawnBodyOrDestroyTheOriginal() {
        sample()
        val chat = MigratedDomainStores.chat
        chat.initialize(app)
        assertEquals("LEGAL", SystemWidgetProjection.liveChats()!!.getValue("a").latest?.text)
        assertEquals("RECALLED", chat.messages("one").value[1].content)
        assertEquals(7, chat.conversations.value.single { it.id == "one" }.unreadCount)
    }

    @Test fun rowsAfterMigrationDoNotLeakBodyOrStaleConversationMetadata() {
        sample()
        InMemoryLuluChatStore(incrementalStorage = true).initialize(app)
        val raw = ChatRowStorage.widgetRoot(app).toString()
        assertEquals("LEGAL", SystemWidgetProjection.chats(raw).getValue("a").latest?.text)
        assertFalse(raw.contains("RECALLED"))
        assertFalse(raw.contains("STALE_PREVIEW"))
        val reopened = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
        assertEquals("RECALLED", reopened.messages("one").value[1].content)
        assertEquals(3, reopened.messages("one").value.size)
        assertEquals(7, reopened.conversations.value.single { it.id == "one" }.unreadCount)
    }

    @Test fun receiptEditsDeletionAndFurtherMessagesUseCurrentScope() = with(data) {
        seed(row("first", "LEGAL", micros = "000000"), row("latest", "RECALLED"))
        val chat = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
        fun expect(text: String?) {
            assertEquals(text, SystemWidgetProjection.chats(ChatRowStorage.widgetRoot(app).toString())
                .getValue("a").latest?.text)
        }
        val one = chat.appendSystemMessage("one", "[撤回|latest] 已撤回")
        expect("LEGAL")
        assertTrue(chat.editMessage(one.id, "[撤回|first] 更正"))
        expect("RECALLED")
        val two = chat.appendSystemMessage("one", "[撤回|latest] 已撤回")
        expect(null)
        assertTrue(chat.deleteMessage(two.id))
        expect("RECALLED")
        chat.appendSystemMessage("one", "[撤回|latest] 已撤回")
        expect(null)
        chat.appendCharacterMessage("one", "NEW_LEGAL")
        expect("NEW_LEGAL")
    }

    @Test fun rowPositionBreaksMillisecondTiesAndOtherAuthorsCannotWithdraw() = with(data) {
        val raw = seed(row("early", "EARLY", micros = "001900"), row("late", "LATE", micros = "001100"),
            row("fake", "[撤回|late] 我说的", "User"), row("wrong", "WRONG").put("authorCharacterId", "b"),
            row("proxy", "PROXY").put("onBehalfByOwner", true), row("fail", "FAIL").put("status", "Failed"))
        MigratedDomainStores.chat.initialize(app)
        val views = listOf(SystemWidgetProjection.chats(raw), SystemWidgetProjection.liveChats()!!,
            SystemWidgetProjection.chats(ChatRowStorage.widgetRoot(app).toString()))
        views.forEach { assertEquals("LATE", it.getValue("a").latest?.text) }
    }

    @Test fun duplicatesAreFilteredByScopedIdNotText() = with(data) {
        val raw = seed(row("old", "SAME"), row("shared", "SAME"), receipt("shared"),
            second = listOf(row("shared", "B", chat = "two")))
        MigratedDomainStores.chat.initialize(app)
        fun check(expected: String?) {
            val views = listOf(SystemWidgetProjection.liveChats()!!,
                SystemWidgetProjection.chats(ChatRowStorage.widgetRoot(app).toString()))
            views.forEach {
                assertEquals(expected, it.getValue("a").latest?.text)
                assertEquals("B", it.getValue("b").latest?.text)
            }
        }
        assertEquals("SAME", SystemWidgetProjection.chats(raw).getValue("a").latest?.text)
        check("SAME")
        MigratedDomainStores.chat.appendSystemMessage("one", "[撤回|old] 已撤回")
        check(null)
    }

    @Test fun liveFeedRevocationAlsoHidesNewPostsAndRegrantRestoresAccess() {
        val id = "widget-role"
        val characters = MigratedDomainStores.characters
        characters.initialize(app)
        characters.update(CharacterSettings(id, "Widget"))
        MomentFriendAccess.initialize(app)
        fun feed(text: String) = JSONArray().put(data.post(id, text)).put(data.post("other", "OTHER")).toString()
        val original = feed("BEFORE")
        val later = feed("AFTER_UNFRIEND")
        assertEquals("BEFORE", SystemWidgetProjection.moment(original, id)?.text)
        assertTrue(MomentFriendAccess.setFriends("user", id, false))
        assertFalse(MomentFriendAccess.areFriends("user", id))
        assertNull(SystemWidgetProjection.moment(original, id))
        assertNull(SystemWidgetProjection.moment(later, id))
        MomentFriendAccess.initialize(app)
        assertNull(SystemWidgetProjection.moment(later, id))
        assertTrue(MomentFriendAccess.setFriends("user", id, true))
        assertEquals("AFTER_UNFRIEND", SystemWidgetProjection.moment(later, id)?.text)
    }
}
