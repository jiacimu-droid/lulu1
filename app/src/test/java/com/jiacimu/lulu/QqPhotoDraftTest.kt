package com.jiacimu.lulu

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.jiacimu.lulu.data.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.*
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = android.app.Application::class)
class QqPhotoDraftTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val files get() = File(app.filesDir, "qq-user-photos")
    private val sessions = QqPhotoSessions(Dispatchers.Unconfined)
    private val db by lazy { reopen() }
    private val id by lazy { db.ensureConversation("local-photo", "A").id }

    private fun reopen() = InMemoryLuluChatStore(incrementalStorage = true).also { it.initialize(app) }

    private fun source(label: String): Uri = Uri.fromFile(
        File.createTempFile("synthetic-", ".jpg", app.cacheDir).apply { writeText(label) }
    )
    private fun file(uri: String) = File(Uri.parse(uri).path!!)
    private fun QqPhotoDraft.load(label: String): String {
        pick(source(label))
        return checkNotNull(imageUri).also { assertEquals(label, file(it).readText()) }
    }
    private fun archive(): Map<String, String> {
        val out = ByteArrayOutputStream()
        LuluDataBackup.exportZip(app.filesDir.parentFile!!, out)
        val entries = mutableMapOf<String, String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                assertFalse(entry.name.contains(".owner-pending-v1"))
                assertFalse(entry.name.startsWith("cache/"))
                if (!entry.isDirectory && entry.name.startsWith("files/qq-user-photos/"))
                    entries[entry.name.substringAfterLast('/')] = zip.readBytes().decodeToString()
            }
        }
        return entries
    }
    private fun ticket(target: File) = File(files, ".owner-pending-v1/${target.name}")
    private fun intercept(action: (String, String, String?) -> LuluChatMessage) = object : LuluChatStore by db {
        override fun sendUserMessage(conversationId: String, content: String, replyToMessageId: String?) =
            action(conversationId, content, replyToMessageId)
    }
    private fun sql(text: String) {
        SQLiteDatabase.openDatabase(app.getDatabasePath(ChatRowStorage.FILE_NAME).path, null,
            SQLiteDatabase.OPEN_READWRITE).use { it.execSQL(text) }
    }

    @Test fun twoPagesRotationRemovalAndExitNeverPublishOrDeleteOlderMedia() {
        val old = File(files.apply { mkdirs() }, "chat-photo-old.jpg").apply { writeText("legacy") }
        val a = sessions.open(app, id, "first")
        val b = sessions.open(app, id, "second")
        val first = a.load("a")
        val other = b.load("b")
        assertNotEquals(first, other)
        assertEquals(mapOf(old.name to "legacy"), archive())
        sessions.detach(id, "first", rotating = true)
        assertSame(a, sessions.open(app, id, "first"))
        assertEquals(first, a.imageUri)
        assertNull(a.claim("wrong-chat", first))
        assertNull(a.claim(id, other))
        val next = a.load("a2")
        assertFalse(file(first).exists())
        a.discard()
        assertFalse(file(next).exists())
        assertTrue(file(other).exists())
        sessions.detach(id, "second", rotating = false)
        assertFalse(file(other).exists())
        assertNull(sessions.open(app, id, "second").imageUri)
        assertEquals(mapOf(old.name to "legacy"), archive())
        assertEquals("legacy", old.readText())
    }

    @Test fun viewModelCanBeReacquiredByANewOwnerAndCleared() {
        val store = ViewModelStore()
        fun owner() = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[QqPhotoSessions::class.java]
        val session = owner().open(app, id, "page")
        owner().detach(id, "page", rotating = true)
        assertSame(session, owner().open(app, id, "page"))
        store.clear()
        assertNotSame(session, owner().open(app, id, "page"))
    }

    @Test fun delayedImportsCannotReplaceANewerChoiceOrRepopulateADetachedPage() {
        val work = ArrayDeque<Runnable>()
        val holder = QqPhotoSessions(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
        })
        val slot = holder.open(app, id, "page")
        slot.pick(source("late"))
        slot.pick(source("current"))
        assertTrue(slot.importing)
        while (work.isNotEmpty()) work.removeLast().run()
        assertEquals("current", file(checkNotNull(slot.imageUri)).readText())
        slot.pick(source("abandoned"))
        holder.detach(id, "page", rotating = false)
        while (work.isNotEmpty()) work.removeFirst().run()
        assertNull(slot.imageUri)
        assertTrue(File(app.cacheDir, QqPhotoPublication.DRAFTS).list().isNullOrEmpty())
        assertTrue(archive().isEmpty())
    }

    @Test fun badReplacementRetainsOriginalAndGalleryBytesNeverBecomeOurs() {
        val original = source("gallery")
        val slot = sessions.open(app, id, "page")
        slot.pick(original)
        val copy = checkNotNull(slot.imageUri)
        slot.pick(Uri.fromFile(File(app.cacheDir, "missing-photo.jpg")))
        assertEquals(copy, slot.imageUri)
        assertTrue(slot.error.isNotBlank())
        slot.discard()
        assertFalse(file(copy).exists())
        assertEquals("gallery", file(original.toString()).readText())
        assertTrue(archive().isEmpty())
    }

    @Test fun queueRetainsPhotoAfterExitAndZipOnlySeesCommittedOwnerRow() = runBlocking {
        val slot = sessions.open(app, id, "page")
        val uri = slot.load("accepted")
        val task = checkNotNull(slot.claim(id, uri))
        assertNull(slot.claim(id, uri))
        sessions.detach(id, "page", rotating = false)
        val sender = intercept { chatId, body, quote ->
            val decoded = checkNotNull(decodeQqChatImage(body))
            val target = file(decoded.imageUri)
            assertEquals("caption", decoded.caption)
            assertEquals("description", decoded.imageDescription)
            assertEquals("accepted", target.readText())
            assertTrue(ticket(target).isFile)
            assertTrue(archive().isEmpty())
            db.sendUserMessage(chatId, body, quote).also {
                assertFalse(ticket(target).exists())
                assertEquals(mapOf(target.name to "accepted"), archive())
            }
        }
        assertFalse(task.deliver(sender, "caption", "description", "quote"))
        assertTrue(runCatching { task.deliver(sender, "", "", null) }.isFailure)
        val saved = reopen().messages(id).value.single()
        assertEquals("quote", saved.replyToMessageId)
        assertEquals("accepted", file(decodeQqChatImage(saved.content)!!.imageUri).readText())
        assertFalse(file(uri).exists())
    }

    @Test fun realSqliteRollbackReturnsTheExactDraftAndRetryPublishesOnce() = runBlocking {
        val slot = sessions.open(app, id, "page")
        val uri = slot.load("retry")
        sql("CREATE TRIGGER reject_send BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        val failed = checkNotNull(slot.claim(id, uri))
        assertTrue(runCatching { failed.deliver(db, "caption", "", null) }.isFailure)
        assertTrue(failed.isCurrent)
        assertEquals(uri, slot.imageUri)
        assertEquals("retry", file(uri).readText())
        assertTrue(archive().isEmpty())
        assertTrue(reopen().messages(id).value.isEmpty())
        assertFalse(files.listFiles().orEmpty().any { it.isFile })
        sql("DROP TRIGGER reject_send")
        assertFalse(slot.claim(id, uri)!!.deliver(db, "caption", "", null))
        assertEquals(1, reopen().messages(id).value.size)
        assertEquals(listOf("retry"), archive().values.toList())
    }

    @Test fun failedOlderQueueNeverReplacesLaterDraftOrSurvivesExit() = runBlocking {
        val slot = sessions.open(app, id, "page")
        val uri = slot.load("old")
        val task = checkNotNull(slot.claim(id, uri))
        val newer = slot.load("next")
        val rejected = intercept { _, _, _ -> error("before write") }
        assertTrue(runCatching { task.deliver(rejected, "", "", null) }.isFailure)
        assertFalse(task.isCurrent)
        assertEquals(newer, slot.imageUri)
        assertFalse(file(uri).exists())
        val pending = slot.claim(id, newer)!!
        sessions.detach(id, "page", false)
        assertTrue(runCatching { pending.deliver(rejected, "", "", null) }.isFailure)
        assertFalse(file(newer).exists())
        assertTrue(archive().isEmpty())
    }

    @Test fun observersThrowingAfterCommitCannotRequeueOrDiscardThePhoto() = runBlocking {
        val slot = sessions.open(app, id, "page")
        val task = checkNotNull(slot.claim(id, slot.load("stored")))
        val sender = intercept { chatId, body, quote ->
            db.sendUserMessage(chatId, body, quote)
            error("synthetic observer failure")
        }
        assertTrue(task.deliver(sender, "same caption", "", null))
        assertNull(slot.imageUri)
        val saved = reopen().messages(id).value.single()
        val path = file(decodeQqChatImage(saved.content)!!.imageUri)
        assertEquals(mapOf(path.name to "stored"), archive())
    }

    // Simulate process death: no catch/finally handling in the abandoned writer.
    private class ProcessStopped : Error()

    @Test fun coldReadOnlyRecoversMatchingCommittedGenerationNeverAWrongChatOrPartialWrite() = runBlocking {
        val slot = sessions.open(app, id, "page")
        val orphan = checkNotNull(slot.claim(id, slot.load("orphan")))
        lateinit var orphanBody: String
        val stop = intercept { _, body, _ -> orphanBody = body; throw ProcessStopped() }
        assertTrue(runCatching { orphan.deliver(stop, "draft", "", null) }.exceptionOrNull() is ProcessStopped)
        val path = file(decodeQqChatImage(orphanBody)!!.imageUri)
        assertTrue(ticket(path).isFile)
        assertTrue(reopen().messages(id).value.isEmpty())
        assertTrue(archive().isEmpty())
        val unrelated = db.ensureConversation("local-photo-other", "B")
        db.sendUserMessage(unrelated.id, orphanBody)
        db.sendUserMessage(id, encodeQqChatImage(Uri.fromFile(path).toString(), "changed"))
        reopen()
        assertTrue(ticket(path).isFile)
        assertTrue(archive().isEmpty())
        val actual = checkNotNull(slot.claim(id, slot.load("actual")))
        lateinit var sent: File
        val stop2 = intercept { chatId, body, quote ->
            sent = file(decodeQqChatImage(body)!!.imageUri)
            val marker = ticket(sent).readBytes()
            db.sendUserMessage(chatId, body, quote)
            // Reconstruct the disk state exactly between SQLite commit and unlink.
            ticket(sent).writeBytes(marker)
            throw ProcessStopped()
        }
        assertTrue(runCatching { actual.deliver(stop2, "ok", "", null) }.exceptionOrNull() is ProcessStopped)
        assertTrue(archive().isEmpty())
        assertEquals(2, reopen().messages(id).value.size)
        assertFalse(ticket(sent).exists())
        assertTrue(ticket(path).exists())
        assertEquals(mapOf(sent.name to "actual"), archive())
    }

    @Test fun cancellationAfterCopyBeforeDispatchBackNeverLeavesAHiddenDraft() {
        val work = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val holder = QqPhotoSessions(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { work.add(block) }
        })
        val slot = holder.open(app, id, "page")
        slot.pick(source("abandoned"))
        val job = Thread(work.remove()).apply { start(); join(5000) }
        assertFalse(job.isAlive)
        val cache = File(app.cacheDir, QqPhotoPublication.DRAFTS)
        assertEquals(1, cache.list()?.size)
        holder.detach(id, "page", false)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        while (work.isNotEmpty()) work.remove().run()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(cache.list().isNullOrEmpty())
        assertNull(slot.imageUri)
        assertTrue(archive().isEmpty())
    }

    // Stop only the directory iterator, after the physical row DB has already been zipped.
    // No sleeping, no simulated time or app lock. The sender and the other ZIP must still make progress.
    private fun atFiles(afterRows: () -> Unit): File = object : File(app.filesDir.parentFile!!.path) {
        override fun listFiles(): Array<File>? = super.listFiles()?.map { child ->
            if (child.name != "files") child else object : File(child.path) {
                override fun listFiles(): Array<File>? {
                    afterRows()
                    return super.listFiles()
                }
            }
        }?.toTypedArray()
    }

    private fun snapshot(root: File): Pair<Set<String>, Set<String>> {
        val out = ByteArrayOutputStream()
        LuluDataBackup.exportZip(root, out)
        val dbFile = File.createTempFile("archive-copy-", ".db", app.cacheDir)
        val names = mutableSetOf<String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                when {
                    entry.name == "databases/${ChatRowStorage.FILE_NAME}" -> dbFile.writeBytes(zip.readBytes())
                    entry.name.contains(".owner-pending-v1") -> fail("pending ticket leaked")
                    entry.name.startsWith("files/qq-user-photos/") && !entry.isDirectory -> names.add(entry.name.substringAfterLast('/'))
                }
            }
        }
        val references = mutableSetOf<String>()
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
            copy.rawQuery("SELECT body FROM messages", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val body = org.json.JSONObject(cursor.getString(0)).getString("content")
                    decodeQqChatImage(body)?.let { references += file(it.imageUri).name }
                }
            }
        }
        return references to names
    }

    private fun readers(): Int {
        val field = QqPhotoPublication::class.java.getDeclaredField("backups").apply { isAccessible = true }
        return (field.get(QqPhotoPublication) as Collection<*>).size
    }

    @Test fun twoParallelExportsEachContainExactlyTheirOwnSqlitePhotoRows() = runBlocking {
        val old = File(files.apply { mkdirs() }, "chat-photo-legacy.jpg").apply { writeText("legacy") }
        db.sendUserMessage(id, encodeQqChatImage(Uri.fromFile(old).toString()))
        val slot = sessions.open(app, id, "page")
        val workers = Executors.newFixedThreadPool(2)
        val release = CountDownLatch(1)
        fun freeze(): Future<Pair<Set<String>, Set<String>>> {
            val entered = CountDownLatch(1)
            val source = atFiles { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
            val result = workers.submit<Pair<Set<String>, Set<String>>> { snapshot(source) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            return result
        }
        try {
            val first = freeze()
            assertFalse(slot.claim(id, slot.load("middle"))!!.deliver(db, "one", "", null))
            val second = freeze()
            assertFalse(slot.claim(id, slot.load("last"))!!.deliver(db, "two", "", null))
            release.countDown()
            listOf(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS),
                snapshot(app.filesDir.parentFile!!)).forEachIndexed { i, (rows, images) ->
                assertEquals(i + 1, rows.size)
                assertTrue(rows.contains(old.name))
                assertEquals(rows, images)
            }
            assertEquals(0, readers())
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun failedArchiveDetachesBeforeLaterWrites() = runBlocking {
        id // initialize the row database
        val broken = atFiles { throw java.io.IOException("synthetic archive failure") }
        assertTrue(runCatching { snapshot(broken) }.exceptionOrNull() is java.io.IOException)
        assertEquals(0, readers())
        val slot = sessions.open(app, id, "page")
        assertFalse(slot.claim(id, slot.load("ok"))!!.deliver(db, "", "", null))
        val (rows, media) = snapshot(app.filesDir.parentFile!!)
        assertEquals(1, rows.size)
        assertEquals(rows, media)
        assertEquals(0, readers())
    }
}
