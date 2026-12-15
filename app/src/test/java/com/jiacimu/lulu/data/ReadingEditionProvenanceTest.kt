package com.jiacimu.lulu.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.study.*
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class ReadingEditionProvenanceTest {
    private lateinit var app: Context
    private lateinit var role: String
    private val bridge = ReadingBackgroundBridge
    private val reflections = ReadingReflectionStore
    private val timeline = SharedExperienceTimeline
    private val series = "合成篇章-${UUID.randomUUID()}"
    private val text = "纸舟。".repeat(50) + "门外是雨。"
    private val revised = text.replace("雨", "雪")

    @Before fun start() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        CompanionPresenceStore.initialize(app)
        timeline.initialize(app)
        StarWishStores.initialize(app)
        LuluAiServices.initialize(app)
        role = MigratedDomainStores.characters.create("合成读者", "只读本地样例").characterId
    }

    @After fun stop() = MemoryTestEnvironment.release()

    private fun chapter(number: Int, body: String) = StarWishTheaterChapter(
        theater = series, chapter = number, title = "第${number}节", content = body, userInfluence = "",
    ).also(StarWishStores.main::addChapter)
    private fun id(chapter: StarWishTheaterChapter) = "theater-chapter:${chapter.id}"
    private fun edit(chapter: StarWishTheaterChapter, body: String) {
        StarWishStores.main.updateChapter(series, chapter.id, chapter.title, body)
    }
    private fun book(id: String) = bridge.books(app).single { it.id == id }
    private fun next(id: String, who: String = role) = bridge.nextSlice(app, who, id)

    private fun finish(id: String, note: String = "合成观感"): ReadingReflectionRecord {
        val slice = next(id)!!
        val r = ReadingReflectionRecord(characterId = role, bookId = id, bookTitle = slice.book.title,
            chapterTitle = slice.book.title, revision = readingRevision(slice.book), startOffset = slice.startOffset,
            endOffset = slice.endOffset, reflection = note, occurredAt = Instant.now(), sourceText = slice.text)
        reflections.completeRead(r, slice, reflections.generation(role)) {
            timeline.record(r.id, role, "独自阅读《${slice.book.title}》", "合成读者", slice.text,
                r.occurredAt, triggerExtraction = false, sessionId = r.id, source = "reading:$id",
                evidenceKind = EventEvidenceKind.Observation)
        }
        return r
    }

    private fun seedLegacyCursor(book: BackgroundReadingBook, end: Int): String {
        val p = app.getSharedPreferences("lulu_background_reading_progress_v1", 0)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${book.id}\u0000${book.content.length}\u0000${book.content.take(128)}".toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        val key = "cursor:$role:${book.id}:$digest"
        val edit = p.edit()
        p.all.keys.filter { it.startsWith("cursor:$role:${book.id}:v2:") }.forEach(edit::remove)
        assertTrue(edit.putInt(key, end).commit())
        return key
    }

    @Test fun legacyCursorRequiresSameEditionAndOnlyUnverifiedPrefixNeverSkipsChapter() {
        val first = chapter(1, text)
        val second = chapter(2, "尾声。")
        val firstId = id(first)
        val old = finish(firstId)
        val oldKey = seedLegacyCursor(book(firstId), old.endOffset)
        reflections.reload(app)
        // The previous stored cursor was genuine for the exact original edition.
        assertEquals("进度 ${text.length}/${text.length}（100%）", bridge.progressLabel(app, role, book(firstId)))
        assertNull(next(firstId))
        assertNotNull(next(id(second)))
        assertEquals(0, next(firstId, "another-reader")?.startOffset)
        edit(first, revised)
        assertNotEquals(old.revision, readingRevision(book(firstId)))
        assertEquals(0, next(firstId)?.startOffset)
        assertNull(next(id(second)))
        assertEquals(old, reflections.get(old.id))
        val now = finish(firstId) // The staged receipt cannot make the stale prefix key jump.
        assertEquals(0, now.startOffset)
        assertEquals(revised, now.sourceText)
        timeline.deleteEvent(old.id)
        assertNull(reflections.get(old.id))
        assertEquals(now, reflections.get(now.id))
        assertNull(next(firstId))
        assertNotNull(next(id(second)))
        assertEquals(old.endOffset, app.getSharedPreferences("lulu_background_reading_progress_v1", 0)
            .getInt(oldKey, -1)) // Leave the old bits intact without treating them as the new truth.
        edit(first, text)
        assertEquals(0, next(firstId)?.startOffset)
        assertNull(next(id(second)))
    }

    @Test fun deletingAnArchivedVersionRewindsItsOwnCursorNotTheCurrentVersion() {
        val c = chapter(1, text)
        val firstId = id(c)
        val old = finish(firstId)
        edit(c, revised)
        val current = finish(firstId)
        timeline.deleteEvent(old.id)
        assertNull(next(firstId))
        reflections.reload(app)
        assertEquals(current, reflections.get(current.id))
        edit(c, text)
        assertEquals(0, next(firstId)?.startOffset)
        edit(c, revised)
        assertNull(next(firstId))
    }

    class Texts : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            args: Array<out String>?, order: String?): Cursor =
            MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf("门后.txt")) }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("只读")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("只读")
        override fun insert(uri: Uri, values: ContentValues?) = error("只读")
    }

    private fun upload(body: String): BackgroundReadingBook {
        val uri = Uri.parse("content://synthetic.reading/${UUID.randomUUID()}")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(body.toByteArray()) }
        return ReadingTxtLibrary.importBook(app, uri)
    }

    private fun legacy(event: String, source: String, book: BackgroundReadingBook, quote: String?,
        count: Int = quote?.length ?: 3, note: String = event) {
        val content = "阅读《${book.title}》字符 0—$count/${book.content.length}\n阅读感想：$note" +
            if (quote == null) "" else "\n本次实际提供的原文节选（书中内容，不是本人生活经历）：\n$quote"
        timeline.record(event, role, "独自阅读《${book.title}》", "合成读者", content, Instant.now(),
            triggerExtraction = false, sessionId = event, source = source, evidenceKind = EventEvidenceKind.Observation)
    }

    @Test fun sameTitleLegacyRowsUseStableIdentityOrUniqueFullTextAndKeepRawEvidence() {
        Robolectric.setupContentProvider(Texts::class.java, "synthetic.reading")
        val x = upload("旧故事：雨夜。")
        val y = upload("新故事：晴天。")
        assertEquals(x.title, y.title)
        assertNotEquals(x.id, y.id)
        legacy("identified", "reading:${x.id}", x, x.content, note = "这是感想，不是书的正文")
        legacy("verified-full", "legacy", x, x.content)
        legacy("partial-known", "reading:${x.id}", x, "旧故事")
        legacy("title-ambiguous", "legacy", x, null)
        legacy("missing-native-id", "reading:missing-id", y, y.content)
        legacy("deleted-before", "reading:${x.id}", x, x.content)
        legacy("old-misbound-row", "reading:${x.id}", x, x.content)
        // Old APKs could already have saved the wrong ID/revision with no corresponding sourceText.
        val oldMisbound = ReadingReflectionRecord(id = "old-misbound-row", characterId = role, bookId = y.id,
            bookTitle = y.title, chapterTitle = y.title, revision = readingRevision(y), startOffset = 0,
            endOffset = x.content.length, reflection = "旧档原样保留", occurredAt = Instant.now())
        reflections.save(oldMisbound)
        timeline.deleteEvent("deleted-before")
        repeat(2) { reflections.migrateLegacyHistory(app) }
        reflections.reload(app)
        val trueX = reflections.get("identified")!!
        assertEquals(x.id, trueX.bookId)
        assertEquals(readingRevision(x), trueX.revision)
        assertEquals("这是感想，不是书的正文", trueX.reflection)
        assertEquals(x.content, trueX.sourceText)
        assertEquals(x.id, reflections.get("verified-full")?.bookId)
        val historical = reflections.get("partial-known")!!
        assertEquals(x.id, historical.bookId)
        assertEquals("", historical.revision)
        assertEquals("旧故事", historical.sourceText)
        assertNull(reflections.get("title-ambiguous"))
        assertNull(reflections.get("missing-native-id"))
        assertNull(reflections.get("deleted-before"))
        assertEquals(2, timeline.eventsByIds(role, listOf("title-ambiguous", "missing-native-id")).size)
        assertEquals(oldMisbound, reflections.get("old-misbound-row"))
        assertTrue(readingReflectionsForEdition(reflections.records.value, y, role).isEmpty())
        assertEquals(2, readingReflectionsForEdition(reflections.records.value, x, role).size)
        assertEquals(0, next(x.id)?.startOffset)
        assertEquals(0, next(y.id)?.startOffset)
        timeline.deleteEvent("identified")
        reflections.migrateLegacyHistory(app)
        assertNull(reflections.get("identified"))
        assertNull(reflections.get("deleted-before"))
    }

    @Test fun realReadingRequestUsesPriorReactionsOnlyForTheSameTextVersion() = runBlocking {
        val c = chapter(1, "第一章 门外\n$text\n第二章 夜\n不变的尾声。")
        val firstId = id(c)
        val previous = finish(firstId, "仅原版的真实感想")
        val server = MockWebServer()
        repeat(2) {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}"""))
        }
        server.start()
        try {
            val conns = LuluAiServices.connectionStore
            val config = conns.saveConfiguration(null, "synthetic-reader", server.url("/").toString(), "test")
            conns.addArchive(config.id, "test")
            suspend fun actualRead(): String {
                val res = CompanionActionRuntime.execute(app, role, "read_book",
                    JSONObject().put("readingBookId", firstId))
                assertTrue(res.summary, res.success)
                val wire = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
                assertTrue(wire.contains("程序实际提供"))
                return wire.substringAfter("程序实际提供").substringBefore("以下是唯一实际读到的原文")
            }
            assertTrue(actualRead().contains("仅原版的真实感想"))
            edit(c, "第一章 门外\n$revised\n第二章 夜\n不变的尾声。")
            assertFalse(actualRead().contains("仅原版的真实感想"))
            assertEquals(previous, reflections.get(previous.id))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }
}
