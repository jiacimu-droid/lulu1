package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** UI-02.2: legacy state_v1 edit/delete compatibility before incremental migration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ChatHistoryLegacyCompatibilityTest {

    @Test fun currentSnapshotStartupDoesNotRewriteAndReusesParsedHistory() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val raw = """{ "conversations": [], "messages": {} }"""
        try {
            assertTrue(prefs.edit().putString("state_v1", raw).commit())
            val prepared = requireNotNull(LegacyConversationMigration.migrateSavedState(app))
            assertEquals(raw, prepared.raw)
            assertEquals(raw, prefs.getString("state_v1", null))
            InMemoryLuluChatStore().initialize(app, prepared)
            assertEquals(raw, prefs.getString("state_v1", null))
            // A stale prepared root must not conceal a newer damaged archive.
            assertTrue(prefs.edit().putString("state_v1", "damaged").commit())
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app, prepared)
            runCatching { reopened.setConversationPinned("lulu-main", true) }
            assertEquals("damaged", prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun backfillSkipsOnlyCompleteUnchangedEvents() {
        val at = java.time.Instant.parse("2026-12-01T00:00:00Z")
        val message = LuluChatMessage("message", "chat", LuluChatMessage.Sender.User, "hello", createdAt = at)
        val event = SharedTimelineEvent("message", "role", "私聊", "用户", "hello", at,
            sessionId = "chat", source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(SharedExperienceTimeline.isCompleteChatBackfill(event, message, "hello"))
        assertFalse(SharedExperienceTimeline.isCompleteChatBackfill(event.copy(sessionId = ""), message, "hello"))
        assertFalse(SharedExperienceTimeline.isCompleteChatBackfill(event.copy(evidenceKind = EventEvidenceKind.Legacy), message, "hello"))
        assertFalse(SharedExperienceTimeline.isCompleteChatBackfill(event, message, "edited"))
        assertFalse(SharedExperienceTimeline.isCompleteChatBackfill(event.copy(occurredAt = at.minusSeconds(1)), message, "hello"))
    }

    @Test fun blankButPresentLegacySnapshotMustNotBeReplacedByDefaults() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        try {
            assertTrue(prefs.edit().putString("state_v1", "   ").commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            val outcome = runCatching { store.setConversationPinned("lulu-main", true) }
            assertTrue("Present unreadable history must reject new metadata writes",
                outcome.isFailure || outcome.getOrNull() == false)
            assertEquals("   ", prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            runCatching { reopened.setConversationPinned("lulu-main", true) }
            assertEquals("   ", prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun malformedLegacySnapshotMustNotBeSilentlyOverwritten() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val corrupt = """{"conversations":[{"id":"kept"}],"messages":"""
        try {
            assertTrue(prefs.edit().putString("state_v1", corrupt).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            // A corrupt but present snapshot is not an empty chat. A metadata mutation
            // must not replace the only remaining copy with a fresh default history.
            runCatching { store.setConversationPinned("lulu-main", true) }
            assertEquals(corrupt, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }


    @Test fun partiallyMalformedLegacyMessagesMustNotLoseOtherHistoryOnWrite() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val corrupt = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-partial").put("characterId", "ui02-character")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put("ui02-partial", JSONArray()
                .put(JSONObject().put("id", "ui02-good").put("conversationId", "ui02-partial")
                    .put("sender", "User").put("content", "Keep this")
                    .put("createdAt", "2026-01-01T00:00:00Z").put("status", "Sent"))
                .put("not-a-message-object"))).toString()
        try {
            assertTrue(prefs.edit().putString("state_v1", corrupt).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            runCatching { store.setConversationPinned("ui02-partial", true) }
            assertEquals("Malformed member must not be discarded by a later full rewrite",
                corrupt, prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            runCatching { reopened.setConversationPinned("ui02-partial", false) }
            assertEquals(corrupt, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun missingMessageIdentityMustNotBeRewrittenAsInventedHistory() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val damaged = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-identity").put("characterId", "ui02-character")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put("ui02-identity", JSONArray().put(JSONObject()
                .put("conversationId", "ui02-identity")
                .put("sender", "User").put("content", "Do not invent an ID")
                .put("createdAt", "2026-01-01T00:00:00Z").put("status", "Sent"))))
            .toString()
        try {
            assertTrue(prefs.edit().putString("state_v1", damaged).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            runCatching { store.setConversationPinned("ui02-identity", true) }
            assertEquals("Missing source identity must not become a generated UUID on rewrite",
                damaged, prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            runCatching { reopened.setConversationPinned("ui02-identity", false) }
            assertEquals(damaged, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun missingOriginalMessageContentMustNotBeRewrittenAsEmptyText() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val conversationId = "ui02-missing-content"
        val damaged = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", conversationId).put("characterId", "ui02-character")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put(conversationId, JSONArray().put(JSONObject()
                .put("id", "ui02-content-message").put("conversationId", conversationId)
                .put("sender", "User").put("createdAt", "2026-01-01T00:00:00Z")
                .put("status", "Sent")))).toString()
        try {
            assertTrue(prefs.edit().putString("state_v1", damaged).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            assertTrue("Invalid history must not invent a default chat", store.conversations.value.isEmpty())
            val outcome = runCatching { store.ensureConversation("ui02-new-contact", "新联系人") }
            assertTrue("Missing content must reject a real conversation write", outcome.isFailure)
            assertTrue(store.conversations.value.isEmpty())
            assertEquals("Original snapshot must survive the attempted mutation",
                damaged, prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            assertTrue(reopened.conversations.value.isEmpty())
            assertTrue(runCatching {
                reopened.ensureConversation("ui02-new-contact", "新联系人")
            }.isFailure)
            assertEquals(damaged, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun nonStringOriginalMessageContentCannotBeRewrittenAsText() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        try {
            for (invalidContent in listOf<Any>(JSONObject.NULL, 123, true, JSONObject().put("unexpected", "object"))) {
                val conversationId = "ui02-nonstring-content"
                val damaged = JSONObject()
                    .put("conversations", JSONArray().put(JSONObject()
                        .put("id", conversationId).put("characterId", "ui02-character")
                        .put("updatedAt", "2026-01-01T00:00:00Z")))
                    .put("messages", JSONObject().put(conversationId, JSONArray().put(JSONObject()
                        .put("id", "ui02-content-message").put("conversationId", conversationId)
                        .put("sender", "User").put("content", invalidContent)
                        .put("createdAt", "2026-01-01T00:00:00Z").put("status", "Sent"))))
                    .toString()
                assertTrue(prefs.edit().putString("state_v1", damaged).commit())
                repeat(2) {
                    val store = InMemoryLuluChatStore()
                    store.initialize(app)
                    assertTrue("Invalid snapshot must not create a fake default chat",
                        store.conversations.value.isEmpty())
                    assertTrue("Invalid content type must reject actual conversation persistence: $invalidContent",
                        runCatching {
                            store.ensureConversation("ui02-new-contact", "新联系人")
                        }.isFailure)
                    assertEquals("Original invalid snapshot must remain untouched", damaged,
                        prefs.getString("state_v1", null))
                }
            }
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun malformedMessageTimestampMustNotBeRewrittenAsCurrentTime() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val damaged = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-time").put("characterId", "ui02-character")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put("ui02-time", JSONArray().put(JSONObject()
                .put("id", "ui02-time-message").put("conversationId", "ui02-time")
                .put("sender", "User").put("content", "Original timestamp unknown")
                .put("createdAt", "not-a-timestamp").put("status", "Sent"))))
            .toString()
        try {
            assertTrue(prefs.edit().putString("state_v1", damaged).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            runCatching { store.setConversationPinned("ui02-time", true) }
            assertEquals("Do not invent a message timestamp on full rewrite",
                damaged, prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            runCatching { reopened.setConversationPinned("ui02-time", false) }
            assertEquals(damaged, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }

    @Test fun malformedConversationTimestampMustNotReplaceOriginalSnapshot() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val damaged = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-bad-conversation-time")
                .put("characterId", "ui02-character")
                .put("updatedAt", "invalid-original-time")))
            .put("messages", JSONObject().put("ui02-bad-conversation-time", JSONArray()
                .put(JSONObject().put("id", "ui02-valid-message")
                    .put("conversationId", "ui02-bad-conversation-time")
                    .put("sender", "User").put("content", "Keep the original")
                    .put("createdAt", "2026-01-01T00:00:00Z")
                    .put("status", "Sent")))).toString()
        try {
            assertTrue(prefs.edit().putString("state_v1", damaged).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            runCatching { store.setConversationPinned("ui02-bad-conversation-time", true) }
            assertEquals("Invalid conversation time must not become now() on rewrite",
                damaged, prefs.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            runCatching { reopened.setConversationPinned("ui02-bad-conversation-time", false) }
            assertEquals(damaged, prefs.getString("state_v1", null))
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }


    @Test fun rejectedNewConversationMustNotAppearInMemoryOrAfterReopen() {
        val base: Context = RuntimeEnvironment.getApplication()
        val real = base.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = real.getString("state_v1", null)
        val snapshot = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-existing").put("characterId", "ui02-existing-role")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put("ui02-existing", JSONArray())).toString()
        try {
            assertTrue(real.edit().putString("state_v1", snapshot).commit())
            var attempts = 0
            val rejecting = object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : android.content.SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            attempts++
                            return false
                        }
                        override fun apply() { attempts++ }
                    }
                }
            }
            val context = object : android.content.ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    if (name == "lulu_chat_store") rejecting else base.getSharedPreferences(name, mode)
            }
            val store = InMemoryLuluChatStore()
            store.initialize(context)
            val before = store.conversations.value
            assertTrue(runCatching { store.ensureConversation("ui02-new-role", "New chat") }.isFailure)
            assertEquals("New conversation must reach the durable write", 1, attempts)
            assertEquals("Rejected creation must not leak into the live projection", before, store.conversations.value)
            assertEquals(snapshot, real.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(base)
            assertEquals(before.map { it.id }, reopened.conversations.value.map { it.id })
            assertFalse(reopened.conversations.value.any { it.characterId == "ui02-new-role" })
        } finally {
            val editor = real.edit()
            if (previous == null) editor.remove("state_v1") else editor.putString("state_v1", previous)
            assertTrue(editor.commit())
        }
    }

    @Test fun rejectedGroupCreationMustNotPublishMembersOrSurviveReopen() {
        val base: Context = RuntimeEnvironment.getApplication()
        val real = base.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = real.getString("state_v1", null)
        val snapshot = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", "ui02-existing").put("characterId", "ui02-existing-role")
                .put("updatedAt", "2026-01-01T00:00:00Z")))
            .put("messages", JSONObject().put("ui02-existing", JSONArray())).toString()
        try {
            assertTrue(real.edit().putString("state_v1", snapshot).commit())
            var commits = 0
            var asyncWrites = 0
            val rejecting = object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : android.content.SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            commits++
                            return false
                        }
                        override fun apply() { asyncWrites++ }
                    }
                }
            }
            val context = object : android.content.ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    if (name == "lulu_chat_store") rejecting else base.getSharedPreferences(name, mode)
            }
            val store = InMemoryLuluChatStore()
            store.initialize(context)
            val before = store.conversations.value
            assertTrue(runCatching {
                store.createGroupConversation("Rejected group", listOf("ui02-member-a", "ui02-member-b"), true)
            }.isFailure)
            assertEquals("Group creation must attempt one durable commit", 1, commits)
            assertEquals("Async apply cannot acknowledge a group invitation", 0, asyncWrites)
            assertEquals("No phantom group may enter the live projection", before, store.conversations.value)
            assertEquals(snapshot, real.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(base)
            assertEquals(before.map { it.id }, reopened.conversations.value.map { it.id })
            assertFalse(reopened.conversations.value.any { it.groupChat != null })
        } finally {
            val editor = real.edit()
            if (previous == null) editor.remove("state_v1") else editor.putString("state_v1", previous)
            assertTrue(editor.commit())
        }
    }

    @Test fun rejectedGroupMembershipUpdateMustNotPublishOrSurviveReopen() {
        val base: Context = RuntimeEnvironment.getApplication()
        val real = base.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val original = real.getString("state_v1", null)
        try {
            val creator = InMemoryLuluChatStore()
            creator.initialize(base)
            val group = creator.createGroupConversation(
                "Before", listOf("ui02-member-a", "ui02-member-b"), true,
            )
            val snapshot = real.getString("state_v1", null)!!
            var commits = 0
            var applies = 0
            val rejecting = object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : android.content.SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean { commits++; return false }
                        override fun apply() { applies++ }
                    }
                }
            }
            val context = object : android.content.ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    if (name == "lulu_chat_store") rejecting else base.getSharedPreferences(name, mode)
            }
            val store = InMemoryLuluChatStore()
            store.initialize(context)
            val before = store.conversations.value.single { it.id == group.id }
            val beforeMessages = store.messages(group.id).value
            val changed = before.groupChat!!.copy(
                name = "After",
                members = before.groupChat.members.dropLast(1) +
                    com.jiacimu.lulu.data.LuluGroupMember("ui02-member-c"),
            )
            assertTrue(runCatching { store.updateGroupConversation(group.id, changed) }.isFailure)
            assertEquals("Membership edit must reach durable commit", 1, commits)
            assertEquals("No asynchronous write may acknowledge membership", 0, applies)
            assertEquals(before, store.conversations.value.single { it.id == group.id })
            assertEquals(beforeMessages, store.messages(group.id).value)
            assertEquals(snapshot, real.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(base)
            assertEquals(before, reopened.conversations.value.single { it.id == group.id })
            assertEquals(beforeMessages, reopened.messages(group.id).value)
        } finally {
            val editor = real.edit()
            if (original == null) editor.remove("state_v1") else editor.putString("state_v1", original)
            assertTrue(editor.commit())
        }
    }

    @Test fun rejectedMembershipNoticeMustNotPublishUndurableMessageAfterSavedRoster() {
        val base: Context = RuntimeEnvironment.getApplication()
        val real = base.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val original = real.getString("state_v1", null)
        try {
            val creator = InMemoryLuluChatStore()
            creator.initialize(base)
            val group = creator.createGroupConversation(
                "Notice durability", listOf("ui02-notice-a", "ui02-notice-b"), true,
            )
            val initial = creator.conversations.value.single { it.id == group.id }
            val initialMessages = creator.messages(group.id).value
            var commits = 0
            var applies = 0
            val failingSecondCommit = object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : android.content.SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            commits++
                            return if (commits == 2) false else editor.commit()
                        }
                        override fun apply() { applies++; editor.apply() }
                    }
                }
            }
            val context = object : android.content.ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    if (name == "lulu_chat_store") failingSecondCommit else base.getSharedPreferences(name, mode)
            }
            val store = InMemoryLuluChatStore()
            store.initialize(context)
            val changed = initial.groupChat!!.copy(
                members = initial.groupChat.members +
                    LuluGroupMember("ui02-notice-c"),
            )
            assertTrue(runCatching { store.updateGroupConversation(group.id, changed) }.isFailure)
            assertEquals("Roster and notice must each attempt a durable write", 2, commits)
            assertEquals("No asynchronous notice write may claim delivery", 0, applies)
            assertEquals(changed.members, store.conversations.value.single { it.id == group.id }.groupChat!!.members)
            assertEquals(initialMessages, store.messages(group.id).value)
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(base)
            assertEquals(changed.members, reopened.conversations.value.single { it.id == group.id }.groupChat!!.members)
            assertEquals(initialMessages, reopened.messages(group.id).value)
        } finally {
            val editor = real.edit()
            if (original == null) editor.remove("state_v1") else editor.putString("state_v1", original)
            assertTrue(editor.commit())
        }
    }

    @Test fun failedPreferencesWriteMustNotAcknowledgePinOrChangeLiveState() {
        val base: Context = RuntimeEnvironment.getApplication()
        val real = base.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val original = real.getString("state_v1", null)
        val conversationId = "ui02-write-failure"
        val snapshot = JSONObject()
            .put("conversations", JSONArray().put(JSONObject()
                .put("id", conversationId).put("characterId", "ui02-character")
                .put("updatedAt", "2026-01-01T00:00:00Z").put("pinned", false)))
            .put("messages", JSONObject().put(conversationId, JSONArray())).toString()
        try {
            assertTrue(real.edit().putString("state_v1", snapshot).commit())
            var writeAttempts = 0
            val failing = object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val underlying = real.edit()
                    return object : android.content.SharedPreferences.Editor by underlying {
                        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                            underlying.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            writeAttempts++
                            return false
                        }
                        override fun apply() { writeAttempts++ }
                    }
                }
            }
            val context = object : android.content.ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    if (name == "lulu_chat_store") failing else base.getSharedPreferences(name, mode)
            }
            val store = InMemoryLuluChatStore()
            store.initialize(context)
            val outcome = runCatching { store.setConversationPinned(conversationId, true) }
            assertEquals("The injected write failure must actually be reached", 1, writeAttempts)
            assertTrue("A failed write cannot be acknowledged as successful",
                outcome.isFailure || outcome.getOrNull() == false)
            assertFalse("A rejected mutation must not remain visible in memory",
                store.conversations.value.single { it.id == conversationId }.pinned)
            assertEquals(snapshot, real.getString("state_v1", null))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(base)
            assertFalse(reopened.conversations.value.single { it.id == conversationId }.pinned)
        } finally {
            val editor = real.edit()
            if (original == null) editor.remove("state_v1") else editor.putString("state_v1", original)
            assertTrue(editor.commit())
        }
    }

    @Test fun legacyEditAndDeleteRemainDurableAcrossReopen() {
        val app: Context = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lulu_chat_store", Context.MODE_PRIVATE)
        val previous = prefs.getString("state_v1", null)
        val first = "ui02-legacy-first"
        val second = "ui02-legacy-second"
        fun conversation(id: String) = JSONObject().put("id", id)
            .put("characterId", "ui02-$id").put("title", id)
            .put("updatedAt", "2026-01-01T00:00:00Z")
        fun message(id: String, conversationId: String, content: String) = JSONObject()
            .put("id", id).put("conversationId", conversationId).put("sender", "User")
            .put("content", content).put("createdAt", "2026-01-01T00:00:00Z")
            .put("status", "Sent")
        try {
            val snapshot = JSONObject()
                .put("conversations", JSONArray().put(conversation(first)).put(conversation(second)))
                .put("messages", JSONObject()
                    .put(first, JSONArray().put(message("ui02-edit", first, "Old"))
                        .put(message("ui02-delete", first, "Remove")))
                    .put(second, JSONArray().put(message("ui02-other", second, "Keep unrelated"))))
            assertTrue(prefs.edit().putString("state_v1", snapshot.toString()).commit())
            val store = InMemoryLuluChatStore()
            store.initialize(app)
            assertEquals(2, store.messages(first).value.size)
            assertTrue(store.editMessage("ui02-edit", "Revised; do not send"))
            assertTrue(store.deleteMessage("ui02-delete"))
            assertFalse(store.deleteMessage("ui02-delete"))
            val saved = JSONObject(prefs.getString("state_v1", null)!!)
                .getJSONObject("messages")
            assertEquals(1, saved.getJSONArray(first).length())
            assertEquals("Revised; do not send",
                saved.getJSONArray(first).getJSONObject(0).getString("content"))
            assertEquals("Keep unrelated",
                saved.getJSONArray(second).getJSONObject(0).getString("content"))
            val reopened = InMemoryLuluChatStore()
            reopened.initialize(app)
            assertEquals(listOf("ui02-edit"), reopened.messages(first).value.map { it.id })
            assertEquals("Revised; do not send", reopened.messages(first).value.single().content)
            assertEquals("Keep unrelated", reopened.messages(second).value.single().content)
            assertTrue(reopened.conversations.value.any { it.id == first })
            assertTrue(reopened.conversations.value.any { it.id == second })
        } finally {
            val edit = prefs.edit()
            if (previous == null) edit.remove("state_v1") else edit.putString("state_v1", previous)
            assertTrue(edit.commit())
        }
    }
}
