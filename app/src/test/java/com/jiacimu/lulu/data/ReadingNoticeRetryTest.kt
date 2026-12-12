package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.study.ReadingNoticeWithdrawal
import com.jiacimu.lulu.study.ReadingReflectionRecord
import com.jiacimu.lulu.study.ReadingReflectionStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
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
class ReadingNoticeRetryTest {
    private val readings = ReadingReflectionStore
    private val chat = MigratedDomainStores.chat
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val prefs get() = app.getSharedPreferences("lulu_reading_reflections", Context.MODE_PRIVATE)
    private fun field(obj: Any, name: String) = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before fun prepare() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        CompanionPresenceStore.initialize(app)
        SharedExperienceTimeline.initialize(app)
        role = MigratedDomainStores.characters.create("合成读者", "本地测试").characterId
        room = chat.ensureConversation(role, "合成读者").id
    }

    @After fun close() { MemoryTestEnvironment.release() }

    private fun seed(count: Int): List<ReadingNoticeWithdrawal> {
        val record = ReadingReflectionRecord(
            "r", role, "book", "书名", "章节", "rev", 0, 2, "合成反思", Instant.EPOCH,
        )
        repeat(count) { chat.appendSystemMessage(room, "[共同活动] [阅读记录|r] 合成测试 $it") }
        val issued = ReadingNoticeWithdrawal.capture(record, 1)
        assertEquals(count, issued.size)
        assertTrue(prefs.edit().putString(ReadingNoticeWithdrawal.KEY,
            ReadingNoticeWithdrawal.encode(issued)).commit())
        return issued.toList()
    }

    private fun recover(): Set<ReadingNoticeWithdrawal> {
        val running = field(readings, "recovering")
        readings.reload(app)
        val stopAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (synchronized(readings) { running.getBoolean(readings) }) {
            check(System.nanoTime() < stopAt) { "Recovery must finish even with persistent failures" }
            LockSupport.parkNanos(1_000_000)
        }
        return ReadingNoticeWithdrawal.decode(prefs.getString(ReadingNoticeWithdrawal.KEY, null))
    }

    private fun verifyCompletePass(size: Int) {
        val notices = seed(size)
        val remaining = recover()
        assertEquals("pending after a single recovery of $size", 0, remaining.size)
        assertTrue(notices.none { chat.recordedMessage(room, it.messageId) != null })
    }

    @Test fun seventeenIssuedRowsNeedOnlyOneResume() = verifyCompletePass(17)
    @Test fun thirtyThreeIssuedRowsNeedOnlyOneResume() = verifyCompletePass(33)

    @Test fun failedFirstSixteenDoNotStarveLaterNoticesOrRetryInsideTheSamePass() {
        val notices = seed(33)
        val field = field(chat, "prefs")
        val disk = field.get(chat) as SharedPreferences
        val attempts = AtomicInteger()
        assertTrue(disk.getBoolean(ChatRowStorage.MARKER, false))
        // Fail the first sixteen pre-commit checks in the real row-store path.
        val rejecting = object : SharedPreferences by disk {
            override fun getBoolean(key: String?, defValue: Boolean): Boolean {
                if (key == ChatRowStorage.MARKER && attempts.incrementAndGet() <= 16) return false
                return disk.getBoolean(key, defValue)
            }
        }
        try {
            field.set(chat, rejecting)
            val retry = recover()
            assertEquals(33, attempts.get())
            assertEquals(notices.take(16).toSet(), retry)
            assertTrue(notices.take(16).all { chat.recordedMessage(room, it.messageId) != null })
            assertTrue(notices.drop(16).none { chat.recordedMessage(room, it.messageId) != null })
            assertTrue(recover().isEmpty())
            assertEquals(49, attempts.get())
            assertTrue(notices.none { chat.recordedMessage(room, it.messageId) != null })
            assertTrue(recover().isEmpty())
            assertEquals(49, attempts.get())
        } finally {
            field.set(chat, disk)
        }
    }

    @Test fun newInvalidEvidenceDuringLoadDoesNotHideOldPendingOrImmediatelyRetryTheNewFailure() {
        val fresh = ReadingReflectionRecord(
            "new-stale", role, "other", "另一册", "第一章", "rev2", 0, 1, "测试", Instant.EPOCH,
        )
        readings.save(fresh) // No matching source survives the simulated reload.
        val notice = chat.appendSystemMessage(room, "[共同活动] [阅读记录|new-stale] 合成记录")
        val old = seed(2)
        val field = field(chat, "prefs")
        val disk = field.get(chat) as SharedPreferences
        val attempts = AtomicInteger()
        val rejecting = object : SharedPreferences by disk {
            override fun getBoolean(key: String?, defValue: Boolean): Boolean {
                if (key == ChatRowStorage.MARKER && attempts.incrementAndGet() == 1) return false
                return disk.getBoolean(key, defValue)
            }
        }
        try {
            field.set(chat, rejecting)
            val retry = recover()
            assertEquals(3, attempts.get())
            assertEquals(notice.id, retry.single().messageId)
            assertTrue(old.none { chat.recordedMessage(room, it.messageId) != null })
            assertTrue(recover().isEmpty())
            assertEquals(4, attempts.get())
        } finally {
            field.set(chat, disk)
        }
    }

    @Test fun laterPageStillChecksTheCurrentNoticeBeforeClearingTheOldReceipt() {
        val notices = seed(33)
        val id = notices.last().messageId
        val next = "[共同活动] [阅读记录|new] 已合并的下一章"
        assertTrue(chat.editMessage(id, next))
        assertTrue(recover().isEmpty())
        assertEquals(next, chat.recordedMessage(room, id)?.content)
        assertTrue(recover().isEmpty())
        assertEquals(next, chat.recordedMessage(room, id)?.content)
    }
}
