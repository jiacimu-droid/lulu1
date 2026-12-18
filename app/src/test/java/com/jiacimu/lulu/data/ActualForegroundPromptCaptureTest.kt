package com.jiacimu.lulu.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.jiacimu.lulu.ai.*
import com.jiacimu.lulu.saveLocalInputAudit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class ActualForegroundPromptCaptureTest {
    @Test fun realOwnerBubbleThroughOnlineWorkerHasSameWireAndExplicitlySavesLocally() = runBlocking<Unit> {
        val variant = System.getProperty("lulu.capture.online", "armed")
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        val role = "actual-online-audit-fixture"
        val persona = "合成角色设定：会辨认纸鹤，但从来不凭印象推断它已经收好。"
        val userText = "可复制的合成原话：紫色纸鹤还没有放进抽屉。"
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成陪聊角色", persona = persona))
        val store = MigratedDomainStores.chat
        val room = store.ensureConversation(role, "合成测试私聊")
        UserInteractionPresenceStore.setAppVisible(false)
        UserInteractionPresenceStore.setConversation("stale-unrelated-room")
        val target = OneShotPromptCapture.Target(role, room.id)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        val binding = LuluForegroundInputCapture.bindPrivateScreen(target, owner.lifecycle)
        val capture = LuluForegroundInputCapture.capture
        assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        assertTrue(LuluForegroundInputCapture.arm(target))
        assertNull(capture.localSnapshot(target))
        val mock = MockWebServer()
        mock.start()
        try {
            val connectionStore = LuluAiServices.connectionStore
            val cfg = connectionStore.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = connectionStore.addArchive(cfg.id, "fixture-local-model")
            connectionStore.selectArchive(archive.id, ModelUsage.Chat)
            val replyText = "我只记得还没收进去。"
            val choice = JSONObject().put("action", "message").put("text", replyText).put("reason", "合成直接回应")
            val response = JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            val composer = if (variant == "unrelated-origin") store else
                LuluForegroundInputCapture.ownerComposer(target, store)
            composer.sendUserMessage(room.id, userText)
            assertEquals(false, UserInteractionPresenceStore.state.value.appVisible)
            assertEquals("stale-unrelated-room", UserInteractionPresenceStore.state.value.conversationId)
            assertTrue(OnlineChatBatchStore.userBubbleVersion(role) > 0L)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            if (variant == "background") owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            if (variant == "left-chat") binding.close()
            if (variant == "bounce") {
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            // The real worker claims the durable wall-clock deadline, not its
            // injected evidence timestamp. Make only this synthetic deadline
            // elapsed instead of changing the real batching logic (8 seconds).
            val batchPrefs = app.getSharedPreferences("lulu_online_chat_batches", android.content.Context.MODE_PRIVATE)
            assertTrue(batchPrefs.edit().putLong("due:" + role, System.currentTimeMillis() - 20L).commit())
            val failure = runCatching {
                ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息", targetCharacterId = role,
                    force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                    onlineRevision = batch.revision, requiresUnread = true)
            }.exceptionOrNull()
            assertNull("Normal online worker failed: $failure", failure)
            val recorded = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS)) { "Normal online worker did not send an HTTP POST" }
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals(1, mock.requestCount)
            val wire = JSONObject(recorded.body.readUtf8()).getJSONArray("messages")
            val rows = (0 until wire.length()).map { i -> wire.getJSONObject(i).let {
                it.getString("role") to it.getString("content")
            } }
            assertEquals(userText, rows.last().second)
            assertTrue(rows.any { (_, text) -> text.contains(persona) })
            assertTrue(store.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character &&
                it.content.contains(replyText) })
            if (variant == "armed") {
                val snapshot = checkNotNull(capture.localSnapshot(target)) { "worker did not publish the armed snapshot" }
                assertEquals(rows, snapshot.parts.map { it.role to it.plainText })
                assertEquals(PromptWireTextProjection.Attempt.FIRST_MAIN_UPLOAD, snapshot.attempt)
                assertNull(capture.localSnapshot(target.copy(roleId = "another-fixture-role")))
                val localFile = File(app.cacheDir, "synthetic-input-audit-proof.txt")
                val localProvider = FakeDownloads(localFile)
                ShadowContentResolver.registerProviderInternal("media", localProvider)
                val fixtureUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "27")
                Shadows.shadowOf(app.contentResolver).registerOutputStreamSupplier(fixtureUri) {
                    localFile.outputStream()
                }
                assertFalse(localFile.exists())
                assertTrue("diagnostic output stream fixture: inserted=" + (localProvider.inserted != null) +
                    ", updated=" + (localProvider.updated != null) + ", file=" + localFile.exists(),
                    saveLocalInputAudit(app, target, snapshot))
                assertEquals("Download/Lulu", localProvider.inserted?.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
                assertEquals(1, localProvider.inserted?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
                assertEquals(0, localProvider.updated?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
                val saved = localFile.readText()
                assertTrue(saved.contains(persona) && saved.contains(userText))
                assertFalse(saved.contains("FAKE_LOCAL_KEY_ONLY") || saved.contains("fixture-local-model") ||
                    saved.contains("http://127.0.0.1"))
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                assertNull(capture.localSnapshot(target))
                assertFalse(saveLocalInputAudit(app, target, snapshot))
                localFile.delete()
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                assertTrue(LuluForegroundInputCapture.arm(target))
                assertTrue(MigratedDomainStores.characters.deleteUserCharacter(role))
                capture.onVisibilityChanged()
                assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
                assertNull(capture.localSnapshot(target))
            } else {
                assertNull(capture.localSnapshot(target))
                assertEquals(if (variant == "unrelated-origin") OneShotPromptCapture.Status.Armed
                    else OneShotPromptCapture.Status.Off, capture.status.value)
            }
        } finally { binding.close(); capture.clear(); mock.close() }
    }

    @Test fun onlineOwnerChatKeepsFullMailboxAnchorsInOneMainRequest() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        val role = "mail-projection-wire-fixture"
        val persona = "合成角色设定：会辨认纸鹤，但从来不凭印象推断它已经收好。"
        val userText = "可复制的合成原话：紫色纸鹤还没有放进抽屉。"
        val peerA = "mail-wire-peer-a"
        val peerB = "mail-wire-peer-b"
        listOf(role, peerA, peerB).forEach {
            MigratedDomainStores.characters.update(CharacterSettings(it, "合成数字角色$it"))
            DigitalLifeProfileStore.registerNewLife(it, "合成数字角色$it", "合成用户", Instant.now().minusSeconds(120))
        }
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成陪聊角色", persona = persona))
        assertTrue(MomentFriendAccess.setFriends(role, peerA, true))
        assertTrue(MomentFriendAccess.setFriends(role, peerB, true))
        val sentText = "甲收到的已送达合成来往。".repeat(11)
        val incomingText = "乙写下的独立长篇合成私信。".repeat(11)
        val sent = ResidentSocialMailbox.send(role, peerA, sentText, requestPeerReview = false)
        val received = ResidentSocialMailbox.send(peerB, role, incomingText, requestPeerReview = false)
        val store = MigratedDomainStores.chat
        val room = store.ensureConversation(role, "合成测试私聊")
        UserInteractionPresenceStore.setAppVisible(false)
        UserInteractionPresenceStore.setConversation("stale-unrelated-room")
        val target = OneShotPromptCapture.Target(role, room.id)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        val binding = LuluForegroundInputCapture.bindPrivateScreen(target, owner.lifecycle)
        val capture = LuluForegroundInputCapture.capture
        assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        assertTrue(LuluForegroundInputCapture.arm(target))
        assertNull(capture.localSnapshot(target))
        val mock = MockWebServer()
        mock.start()
        try {
            val connectionStore = LuluAiServices.connectionStore
            val cfg = connectionStore.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = connectionStore.addArchive(cfg.id, "fixture-local-model")
            connectionStore.selectArchive(archive.id, ModelUsage.Chat)
            val replyText = "我只记得还没收进去。"
            val choice = JSONObject().put("action", "message").put("text", replyText).put("reason", "合成直接回应")
            val response = JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            val composer = LuluForegroundInputCapture.ownerComposer(target, store)
            composer.sendUserMessage(room.id, userText)
            assertEquals(false, UserInteractionPresenceStore.state.value.appVisible)
            assertEquals("stale-unrelated-room", UserInteractionPresenceStore.state.value.conversationId)
            assertTrue(OnlineChatBatchStore.userBubbleVersion(role) > 0L)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            // The real worker claims the durable wall-clock deadline, not its
            // injected evidence timestamp. Make only this synthetic deadline
            // elapsed instead of changing the real batching logic (8 seconds).
            val batchPrefs = app.getSharedPreferences("lulu_online_chat_batches", android.content.Context.MODE_PRIVATE)
            assertTrue(batchPrefs.edit().putLong("due:" + role, System.currentTimeMillis() - 20L).commit())
            val failure = runCatching {
                ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息", targetCharacterId = role,
                    force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                    onlineRevision = batch.revision, requiresUnread = true)
            }.exceptionOrNull()
            assertNull("Normal online worker failed: $failure", failure)
            val recorded = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS)) { "Normal online worker did not send an HTTP POST" }
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals(1, mock.requestCount)
            val wire = JSONObject(recorded.body.readUtf8()).getJSONArray("messages")
            val rows = (0 until wire.length()).map { i -> wire.getJSONObject(i).let {
                it.getString("role") to it.getString("content")
            } }
            assertEquals(userText, rows.last().second)
            assertTrue(rows.any { (_, text) -> text.contains(persona) })
            assertTrue(store.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character &&
                it.content.contains(replyText) })

            val merged = rows.joinToString("\n") { it.second }
            assertTrue(merged.contains("targetCharacterId=$peerA"))
            assertTrue(merged.contains("targetCharacterId=$peerB"))
            assertTrue(merged.contains("mailId=${sent.id}：正文见已送达私信"))
            assertTrue(merged.contains("mailId=${received.id}：正文见待处理私信"))
            assertTrue(merged.contains("正文=${sentText.take(160)}"))
            assertTrue(merged.contains(incomingText))
            val shadowBefore = merged.replace("mailId=${sent.id}：正文见已送达私信",
                "mailId=${sent.id}：${sentText.take(105)}")
                .replace("mailId=${received.id}：正文见待处理私信",
                    "mailId=${received.id}：${incomingText.take(105)}")
                .replace("mailId=${sent.id}；正文见已送达私信", sentText.take(145))
                .replace("mailId=${received.id}；正文见待处理私信", incomingText.take(145))
            val savedBytes = shadowBefore.toByteArray().size - merged.toByteArray().size
            println("MAIL_ACTUAL_WIRE decoded_after=${merged.toByteArray().size} shadow_before=${shadowBefore.toByteArray().size} saved=$savedBytes")
            assertTrue(savedBytes > 1000)
        } finally { binding.close(); capture.clear(); mock.close() }
    }

    @Test fun measureLongPeerThreadOnRealOwnerRequest() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        ToolDecision.setEnabled(app, false)
        CommitmentTaskStore.initialize(app)
        val role = "long-peer-thread-proof"
        val persona = "合成角色设定：会辨认纸鹤，但从来不凭印象推断它已经收好。"
        val userText = "可复制的合成原话：紫色纸鹤还没有放进抽屉。"
        val peerA = "long-peer-peer-a"
        val peerB = "long-peer-peer-b"
        listOf(role, peerA, peerB).forEach {
            MigratedDomainStores.characters.update(CharacterSettings(it, "合成数字角色$it"))
            DigitalLifeProfileStore.registerNewLife(it, "合成数字角色$it", "合成用户", Instant.now().minusSeconds(7200))
        }
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成陪聊角色", persona = persona))
        assertTrue(MomentFriendAccess.setFriends(role, peerA, true))
        assertTrue(MomentFriendAccess.setFriends(role, peerB, true))
        val sentText = "甲收到的已送达合成来往。".repeat(11)
        val incomingText = "乙写下的独立长篇合成私信。".repeat(11)
        val startAt = Instant.now().minusSeconds(2_900)
        val old = (1..24).map { k ->
            val length = when (k % 3) {0 -> 180; 1 -> 530; else -> 1_800}
            val line = "【样本编号:k=$k 仅供本机去重证明】" + "桥风灯叶".repeat(length / 4 + 1).take(length)
            ResidentSocialMailbox.send(peerB, role, line,
                at = startAt.plusSeconds(k * 112L), requestPeerReview = false)
        }
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(role, old.last().id))
        val sent = ResidentSocialMailbox.send(role, peerA, sentText, requestPeerReview = false)
        val received = ResidentSocialMailbox.send(peerB, role, incomingText, requestPeerReview = false)
        val store = MigratedDomainStores.chat
        val room = store.ensureConversation(role, "合成测试私聊")
        UserInteractionPresenceStore.setAppVisible(false)
        UserInteractionPresenceStore.setConversation("stale-unrelated-room")
        val target = OneShotPromptCapture.Target(role, room.id)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        val binding = LuluForegroundInputCapture.bindPrivateScreen(target, owner.lifecycle)
        val capture = LuluForegroundInputCapture.capture
        assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        assertTrue(LuluForegroundInputCapture.arm(target))
        assertNull(capture.localSnapshot(target))
        val mock = MockWebServer()
        mock.start()
        try {
            val connectionStore = LuluAiServices.connectionStore
            val cfg = connectionStore.saveConfiguration(null, "fixture only", mock.url("/v1").toString(), "FAKE_LOCAL_KEY_ONLY")
            val archive = connectionStore.addArchive(cfg.id, "fixture-local-model")
            connectionStore.selectArchive(archive.id, ModelUsage.Chat)
            val replyText = "我只记得还没收进去。"
            val choice = JSONObject().put("action", "message").put("text", replyText).put("reason", "合成直接回应")
            val response = JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", JSONObject().put("content", choice.toString())).put("finish_reason", "stop")))
            repeat(3) { mock.enqueue(MockResponse().setBody(response.toString())) }
            val composer = LuluForegroundInputCapture.ownerComposer(target, store)
            composer.sendUserMessage(room.id, userText)
            assertEquals(false, UserInteractionPresenceStore.state.value.appVisible)
            assertEquals("stale-unrelated-room", UserInteractionPresenceStore.state.value.conversationId)
            assertTrue(OnlineChatBatchStore.userBubbleVersion(role) > 0L)
            val batch = OnlineChatBatchStore.next(app, role, collectMessages = true)
            // The real worker claims the durable wall-clock deadline, not its
            // injected evidence timestamp. Make only this synthetic deadline
            // elapsed instead of changing the real batching logic (8 seconds).
            val batchPrefs = app.getSharedPreferences("lulu_online_chat_batches", android.content.Context.MODE_PRIVATE)
            assertTrue(batchPrefs.edit().putLong("due:" + role, System.currentTimeMillis() - 20L).commit())
            val failure = runCatching {
                ProactivePerceptionRuntime.runDueCycle(app, "在线期间收到私聊新消息", targetCharacterId = role,
                    force = true, now = Instant.ofEpochMilli(batch.dueAtMillis + 1000),
                    onlineRevision = batch.revision, requiresUnread = true)
            }.exceptionOrNull()
            assertNull("Normal online worker failed: $failure", failure)
            val recorded = checkNotNull(mock.takeRequest(2, TimeUnit.SECONDS)) { "Normal online worker did not send an HTTP POST" }
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals(1, mock.requestCount)
            val wire = JSONObject(recorded.body.readUtf8()).getJSONArray("messages")
            val rows = (0 until wire.length()).map { i -> wire.getJSONObject(i).let {
                it.getString("role") to it.getString("content")
            } }
            assertEquals(userText, rows.last().second)
            assertTrue(rows.any { (_, text) -> text.contains(persona) })
            assertTrue(store.messages(room.id).value.any { it.sender == LuluChatMessage.Sender.Character &&
                it.content.contains(replyText) })

            val lane = rows.filterNot { it.first == "user" && it.second == userText }
                .joinToString("\n") { it.second }
            assertTrue("old content missing entirely", old.all { it.content in lane })
            val thread = lane.substringAfter("【当前数字人物私聊现场｜")
                .substringBefore("本轮新来信见本人的未读消息现场")
            val fullThread = old.count { it.content in thread }
            val referenceCount = Regex("原信见 eventId=").findAll(thread).count()
            assertTrue("no useful coalescing", referenceCount >= 6)
            assertEquals(24, fullThread + referenceCount)
            val system = rows.filter { it.first == "system" }.joinToString("\n") { it.second }
            fun occurrences(haystack: String, needle: String) =
                Regex(Regex.escape(needle)).findAll(haystack).count()
            val sizes = old.groupBy { it.content.length / 100 * 100 }.mapValues { (_, matches) ->
                matches.map { record ->
                    val eid = ResidentSocialMailbox.evidenceId(record, role)
                    val verifiedSource = system.lineSequence().any { row ->
                        row.contains("eventId=$eid@1 ") && row.endsWith(record.content)
                    }
                    listOf(record.content.toByteArray().size, occurrences(lane, record.content),
                        if (verifiedSource) 1 else 0)
                }
            }
            val exactDuplicateBytes = sizes.values.flatten().filter { it[2] == 1 }.sumOf { it[0] }
            val totalBody = old.sumOf { it.content.toByteArray().size }
            var restored = lane
            for (mail in old) {
                val id = ResidentSocialMailbox.evidenceId(mail, role)
                val anchor = "原信见 eventId=$id@1"
                if (anchor in restored) restored = restored.replace(anchor, mail.content)
            }
            val exactWireSaved = restored.toByteArray().size - lane.toByteArray().size
            println("PEER_THREAD_CANDIDATE bytes=${lane.toByteArray().size} references=$referenceCount history_bytes=$totalBody witnessed_exact_duplicate_bytes=$exactDuplicateBytes removed=$exactWireSaved")
            assertTrue(exactWireSaved > 8_000)
            assertTrue(old.all { mail -> occurrences(lane, mail.content) >= 1 })
        } finally { binding.close(); capture.clear(); mock.close() }
    }

    private class FakeDownloads(private val localFile: File) : ContentProvider() {
        var inserted: ContentValues? = null
        var updated: ContentValues? = null
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            inserted = values?.let(::ContentValues)
            return Uri.withAppendedPath(uri, "27")
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            updated = values?.let(::ContentValues)
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            if (localFile.delete()) 1 else 0
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                           sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri): String = "text/plain"
    }
}
