package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.study.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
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

/** Real stores and SQLite, synthetic local shelf, no real device/model. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ReadingLocksTest {
    private val timeline = SharedExperienceTimeline
    private val readings = ReadingReflectionStore
    private val chat = MigratedDomainStores.chat
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val book = "reading-locks"
    private val body = "第一章 雨\n夜风吹来了。\n第二章 晴\n天亮了。"
    private val pool = Executors.newFixedThreadPool(3) { task -> Thread(task).apply { isDaemon = true } }

    @Before fun prepare() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        CompanionPresenceStore.initialize(app)
        timeline.initialize(app)
        StarWishStores.initialize(app)
        role = MigratedDomainStores.characters.create("合成读者", "本地测试").characterId
        room = chat.ensureConversation(role, "合成读者").id
        putBook(body)
    }

    @After fun close() {
        pool.shutdownNow()
        MemoryTestEnvironment.release()
    }

    private fun putBook(text: String) {
        assertTrue(app.getSharedPreferences("lulu_reading_library", 0).edit()
            .putString("books_v1", JSONArray().put(JSONObject().put("id", book)
                .put("title", "测试书").put("content", text)).toString()).commit())
    }

    private fun next(who: String = role) = checkNotNull(ReadingBackgroundBridge.nextSlice(app, who, book))
    private fun record(slice: BackgroundReadingSlice, who: String = role) = ReadingReflectionRecord(
        "read-test-${UUID.randomUUID()}", who, book, "测试书", "测试章节", readingRevision(slice.book),
        slice.startOffset, slice.endOffset, "合成阅读感受", Instant.now(), sourceText = slice.text)
    private fun source(r: ReadingReflectionRecord, content: String = r.sourceText) {
        timeline.record(r.id, r.characterId, "独自阅读《测试书》", "合成读者",
            content, r.occurredAt, triggerExtraction = false, sessionId = r.id,
            source = "reading:${r.bookId}", evidenceKind = EventEvidenceKind.Observation)
    }

    private fun finish(s: BackgroundReadingSlice = next()): ReadingReflectionRecord {
        val r = record(s)
        readings.completeRead(r, s, readings.generation(role)) { source(r) }
        return r
    }
    private fun event(r: ReadingReflectionRecord) = timeline.eventsByIds(r.characterId, listOf(r.id)).singleOrNull()
    private fun publish(r: ReadingReflectionRecord) {
        chat.deliverReadingNotice(r, "测试书", "第1章", r.reflection)
    }
    private fun notices() = chat.recordedMessages(room).filter {
        it.sender == LuluChatMessage.Sender.System && ReadingChatReceiptFormatter.isReadingNotice(it.content)
    }

    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition()) {
            check(System.nanoTime() < until) { "Timeout waiting for the expected stage" }
            LockSupport.parkNanos(1_000_000)
        }
    }

    /** AI1 and AI2: hold only the real reader's callback, not a synthetic store monitor.
     * The other side must finish while the callback is still waiting. */
    private fun concurrentMutation(edit: Boolean) {
        val input = chat.sendUserMessage(room, "原始消息")
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slice = next()
        val r = record(slice)
        val first = pool.submit {
            readings.completeRead(r, slice, readings.generation(role)) {
                ready.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                check(!Thread.holdsLock(readings) && !Thread.holdsLock(timeline))
                source(r)
            }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            pool.submit {
                if (edit) check(chat.editMessage(input.id, "改后的消息"))
                else timeline.deleteEvent(input.id)
            }.get(5, TimeUnit.SECONDS)
        } finally { release.countDown() }
        first.get(5, TimeUnit.SECONDS)
        assertEquals(r, readings.get(r.id))
        assertEquals(slice.endOffset, next().startOffset)
        val edited = timeline.eventsByIds(role, listOf(input.id)).singleOrNull()
        if (edit) assertEquals("改后的消息", edited?.content)
        else assertTrue(timeline.isDeletedEvent(input.id))
    }

    @Test fun deleteCanFinishWhileReadingIsAboutToPublish() = concurrentMutation(false)
    @Test fun chatEditCanFinishWhileReadingIsAboutToPublish() = concurrentMutation(true)

    /**
     * The Android Kotlin compile classpath has no java.management module, but
     * these Robolectric tests run in a full host JVM. Resolve the public JDK
     * interfaces (not the VM's non-exported implementation) without an Android
     * SDK link. Missing methods, failed invocations or bad casts fail the test.
     */
    private class HostThreadMonitors {
        private val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        private val beanType = Class.forName("java.lang.management.ThreadMXBean")
        private val infoType = Class.forName("java.lang.management.ThreadInfo")
        private val lookup = beanType.getMethod("getThreadInfo", java.lang.Long.TYPE)
        private val detailed = beanType.getMethod(
            "getThreadInfo", LongArray::class.java, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
        private val state = infoType.getMethod("getThreadState")
        private val owner = infoType.getMethod("getLockOwnerId")
        private val monitors = infoType.getMethod("getLockedMonitors")
        private val identity = Class.forName("java.lang.management.LockInfo").getMethod("getIdentityHashCode")
        private val deadlocks = beanType.getMethod("findMonitorDeadlockedThreads")

        fun blockedBy(waiterId: Long, writerId: Long): Boolean {
            val info = lookup.invoke(bean, waiterId) ?: return false
            return (state.invoke(info) as Thread.State) == Thread.State.BLOCKED &&
                (owner.invoke(info) as Long) == writerId
        }

        fun heldMonitors(id: Long): List<Int> {
            val threads = detailed.invoke(bean, longArrayOf(id), true, true) as Array<*>
            val info = checkNotNull(threads.single()) { "Remover exited before lock inspection" }
            return (monitors.invoke(info) as Array<*>).map { identity.invoke(checkNotNull(it)) as Int }
        }

        fun findMonitorDeadlockedThreads(): LongArray? = deadlocks.invoke(bean) as LongArray?
    }

    /** AI3: gate the real chat edit's durable preference commit. Only the test disk
     * is paused. The remover must be waiting for C without holding T or R. */
    @Test fun deleteOfLinkedNoticeCannotBlockTheChatWritersTimelineLease() {
        val r = finish()
        publish(r)
        assertEquals(1, notices().size)
        val input = chat.sendUserMessage(room, "未编辑")
        val storage = field(chat, "incrementalStorage")
        val preferences = field(chat, "prefs")
        val original = preferences.get(chat)
        val incremental = storage.getBoolean(chat)
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delegate = app.getSharedPreferences("reading_synthetic_chat", Context.MODE_PRIVATE)
        val disk = object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val editor = delegate.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        ready.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        return editor.commit()
                    }
                }
            }
        }
        storage.setBoolean(chat, false)
        preferences.set(chat, disk)
        val writerThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val removerThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        try {
            val writer = pool.submit {
                writerThread.set(Thread.currentThread())
                check(chat.editMessage(input.id, "编辑成功"))
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val remover = pool.submit {
                removerThread.set(Thread.currentThread())
                timeline.deleteEvent(r.id)
            }
            try {
                val mx = HostThreadMonitors()
                waitFor {
                    val task = removerThread.get() ?: return@waitFor false
                    mx.blockedBy(task.id, writerThread.get().id)
                }
                val ids = longArrayOf(removerThread.get().id)
                val held = mx.heldMonitors(ids[0])
                assertFalse(held.contains(System.identityHashCode(timeline)))
                assertFalse(held.contains(System.identityHashCode(readings)))
                assertFalse(mx.findMonitorDeadlockedThreads()?.any { it == ids[0] } == true)
                assertNull(readings.get(r.id))
            } finally { release.countDown() }
            writer.get(5, TimeUnit.SECONDS)
            remover.get(5, TimeUnit.SECONDS)
            assertEquals("编辑成功", chat.recordedMessage(room, input.id)?.content)
            assertTrue(notices().isEmpty())
            assertEquals(0, next().startOffset)
        } finally {
            release.countDown()
            preferences.set(chat, original)
            storage.setBoolean(chat, incremental)
        }
    }

    @Test fun oneClaimPerCursorOtherReadersAndRetryAreIndependent() {
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val s = next()
        val first = record(s)
        val competing = record(s)
        val count = AtomicInteger()
        val gen = readings.generation(role)
        val task = pool.submit {
            readings.completeRead(first, s, gen) {
                count.incrementAndGet()
                ready.countDown()
                check(release.await(12, TimeUnit.SECONDS))
                source(first)
            }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertTrue(runCatching {
                readings.completeRead(competing, s, gen) { count.incrementAndGet(); source(competing) }
            }.isFailure)
            val other = record(s, "reader-other")
            readings.completeRead(other, s, readings.generation(other.characterId)) { source(other) }
            assertEquals(s.endOffset, next(other.characterId).startOffset)
            assertEquals(0, next().startOffset)
        } finally { release.countDown() }
        task.get(5, TimeUnit.SECONDS)
        assertEquals(1, count.get())
        assertEquals(first, readings.get(first.id))
        assertNull(readings.get(competing.id))
        assertNull(event(competing))
        assertEquals(s.endOffset, next().startOffset)
        assertTrue(runCatching { readings.completeRead(first, s, gen) { error("重复写入") } }.isFailure)
        assertNotNull(event(first))
    }

    @Test fun failedSourceAndMissingSourceNeverAdvanceAndCanRetryWithNewId() {
        val s = next()
        val missing = record(s)
        assertTrue(runCatching { readings.completeRead(missing, s, readings.generation(role)) {} }.isFailure)
        assertNull(readings.get(missing.id))
        assertFalse(timeline.isDeletedEvent(missing.id))
        val failed = record(s)
        assertTrue(runCatching {
            readings.completeRead(failed, s, readings.generation(role)) {
                source(failed)
                error("模拟原文写入后失败")
            }
        }.isFailure)
        assertNull(event(failed))
        assertNull(readings.get(failed.id))
        assertEquals(0, next().startOffset)
        assertNotNull(event(finish()))
    }

    @Test fun staleCallbackNeverDeletesUserEditNorResurrectsTombstone() {
        val s = next()
        val edited = record(s)
        assertTrue(runCatching {
            readings.completeRead(edited, s, readings.generation(role)) {
                source(edited)
                source(edited, "主人已经修订")
            }
        }.isFailure)
        assertEquals(2L, event(edited)?.revision)
        assertEquals("主人已经修订", event(edited)?.content)
        assertFalse(timeline.isDeletedEvent(edited.id))
        assertNull(readings.get(edited.id))
        val recalled = record(s)
        assertTrue(runCatching {
            readings.completeRead(recalled, s, readings.generation(role)) {
                source(recalled)
                timeline.deleteEvent(recalled.id)
            }
        }.isFailure)
        assertNull(readings.get(recalled.id))
        assertTrue(timeline.isDeletedEvent(recalled.id))
        source(recalled)
        assertNull(event(recalled))
        assertEquals(0, next().startOffset)
    }

    @Test fun oldEventAndDifferentOwnerCannotBeAdoptedOrErased() {
        val s = next()
        val old = record(s)
        source(old)
        val attempted = AtomicInteger()
        for (candidate in listOf(old, old.copy(characterId = "unrelated"))) {
            assertTrue(runCatching {
                readings.completeRead(candidate, s, readings.generation(candidate.characterId)) {
                    attempted.incrementAndGet()
                    error("已有原文不应重写")
                }
            }.isFailure)
        }
        assertEquals(0, attempted.get())
        assertEquals(old.sourceText.trim(), event(old)?.content)
        assertFalse(timeline.isDeletedEvent(old.id))
    }

    @Test fun resetDuringCallbackOrEqualLengthBookEditMakesResultStale() {
        val s = next()
        val first = record(s)
        assertTrue(runCatching {
            readings.completeRead(first, s, readings.generation(role)) {
                readings.clearCharacter(role)
                source(first)
            }
        }.isFailure)
        assertNull(event(first))
        assertNull(readings.get(first.id))
        val revised = record(s)
        assertTrue(runCatching {
            readings.completeRead(revised, s, readings.generation(role)) {
                source(revised)
                putBook(body.replace("雨", "雪"))
            }
        }.isFailure)
        assertNull(event(revised))
        assertNull(readings.get(revised.id))
        assertEquals(0, next().startOffset)
    }

    @Test fun failedCursorCasRetainsIndependentProgress() {
        val s = next()
        val old = record(s)
        assertTrue(runCatching {
            readings.completeRead(old, s, readings.generation(role)) {
                source(old)
                check(ReadingBackgroundBridge.commitSlice(app, role, s))
            }
        }.isFailure)
        assertEquals(s.endOffset, next().startOffset)
        assertNull(readings.get(old.id))
        assertNull(event(old))
    }

    @Test fun failedReflectionCommitCannotLeakIntoNextReloadOrErasePriorChapter() {
        val prior = finish()
        val s = next()
        val failed = record(s)
        val current = app.getSharedPreferences("lulu_reading_reflections", 0)
        val exact = current.getString("records", null)
        val preferences = field(readings, "prefs")
        val failures = AtomicInteger()
        val rejecting = object : SharedPreferences by current {
            override fun edit(): SharedPreferences.Editor {
                val editor = current.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        // Mirror the Android case where a failed disk write has
                        // nevertheless exposed the process-local memory snapshot.
                        editor.apply()
                        failures.incrementAndGet()
                        return false
                    }
                }
            }
        }
        try {
            preferences.set(readings, rejecting)
            assertTrue(runCatching {
                readings.completeRead(failed, s, readings.generation(role)) { source(failed) }
            }.isFailure)
        } finally { preferences.set(readings, current) }
        assertEquals(1, failures.get())
        assertEquals(exact, current.getString("records", null))
        readings.reload(app)
        assertEquals(prior, readings.get(prior.id))
        assertNotNull(event(prior))
        assertNull(event(failed))
        assertNull(readings.get(failed.id))
        assertEquals(s.startOffset, next().startOffset)
        assertNotNull(event(finish()))
    }

    @Test fun oldReflectionsLoadBeforeTimelineThenRevalidateAndPreserveIntactHistory() {
        val s = next()
        val prior = finish(s)
        val prefs = app.getSharedPreferences("lulu_reading_reflections", 0)
        assertFalse(prefs.contains(ReadingNoticeWithdrawal.KEY))
        val other = record(next())
        // Synthetic old preferences with a row no longer present in the ledger.
        readings.save(other)
        MemoryTestEnvironment.release()
        readings.initialize(app)
        assertEquals(other, readings.get(other.id))
        LuluRepositories.initialize(app)
        timeline.initialize(app)
        assertNull(readings.get(other.id))
        assertEquals(prior, readings.get(prior.id))
        assertNotNull(event(prior))
        assertFalse(prefs.contains(ReadingNoticeWithdrawal.KEY))
        assertEquals(prior.endOffset, next().startOffset)
    }

    @Test fun legacyImportKeepsIntactReceiptsButCannotReadoptEditedNativeEvidence() {
        val intact = record(next())
        val changed = record(next())
        source(intact, "阅读《测试书》字符 0—3；阅读感想：旧版原感想")
        source(changed)
        source(changed, "阅读《测试书》字符 0—3；阅读感想：用户修订的原文")
        readings.migrateLegacyHistory(app)
        readings.migrateLegacyHistory(app)
        assertEquals("旧版原感想", readings.get(intact.id)?.reflection)
        assertEquals(1, readings.records.value.count { it.id == intact.id })
        assertEquals(2L, event(changed)?.revision)
        assertNull(readings.get(changed.id))
        assertEquals(0, next().startOffset)
    }

    @Test fun mergedNextChapterAndUserTextAreNotTheOldSystemReceipt() {
        val first = finish()
        publish(first)
        val id = notices().single().id
        publish(first)
        assertEquals(1, ReadingChatReceiptFormatter.consecutiveCount(notices().single().content))
        val second = finish()
        publish(second)
        assertEquals(id, notices().single().id)
        val stale = checkNotNull(chat.recordedMessage(room, id))
        assertEquals(second.id, ReadingChatReceiptFormatter.preview(stale.content)?.recordId)
        val user = chat.sendUserMessage(room, "[阅读记录|${first.id}]主人原话")
        timeline.deleteEvent(first.id)
        publish(first)
        assertEquals(stale, notices().single())
        assertEquals(user.content, chat.recordedMessage(room, user.id)?.content)
        assertEquals(second, readings.get(second.id))
    }

    @Test fun pendingRetirementSurvivesRestartAndRechecksMergedNotice() {
        val prefs = app.getSharedPreferences("lulu_reading_reflections", 0)
        val field = field(chat, "unreadableChatSnapshot")
        assertFalse(prefs.contains(ReadingNoticeWithdrawal.KEY))
        val r = finish()
        publish(r)
        val notice = notices().single()
        val second = chat.appendSystemMessage(room, notice.content)
        try {
            field.setBoolean(chat, true) // Fail closed when chat authority isn't available.
            timeline.deleteEvent(r.id)
        } finally { field.setBoolean(chat, false) }
        val raw = checkNotNull(prefs.getString(ReadingNoticeWithdrawal.KEY, null))
        assertEquals(2, ReadingNoticeWithdrawal.decode(raw).size)
        assertFalse(raw.contains(r.reflection))
        assertFalse(raw.contains(r.sourceText))
        assertTrue(chat.editMessage(second.id, "[共同活动] [阅读记录|next] 下一章"))
        readings.reload(app)
        waitFor { ReadingNoticeWithdrawal.decode(prefs.getString(ReadingNoticeWithdrawal.KEY, null)).isEmpty() }
        assertNull(chat.recordedMessage(room, notice.id))
        assertEquals(second.id, notices().single().id)
        assertTrue(notices().single().content.endsWith("下一章"))
        readings.reload(app)
        assertEquals(second.id, notices().single().id)
    }

    @Test fun backupRevisionAndNestedPrefixDeletionDrainAfterOutermostMonitor() {
        val item = finish()
        publish(item)
        val saved = timeline.exportBackup()
        val events = saved.getJSONArray("events")
        (0 until events.length()).map { events.getJSONObject(it) }.single { it.getString("id") == item.id }
            .put("revision", 2L).put("content", "备份里更新的原文")
        timeline.importBackup(saved)
        assertEquals("备份里更新的原文", event(item)?.content)
        assertNull(readings.get(item.id))
        assertTrue(notices().isEmpty())
        val next = finish()
        publish(next)
        timeline.deleteEventsByIdPrefix(role, next.id)
        assertTrue(timeline.isDeletedEvent(next.id))
        assertTrue(notices().isEmpty())
    }
}
