package com.jiacimu.lulu.study

import android.content.Context
import org.json.JSONArray
import java.security.MessageDigest

internal data class BackgroundReadingBook(
    val id: String,
    val title: String,
    val content: String,
    val source: String,
    val seriesId: String = "",
    val chapterNumber: Int = 0,
) {
    // A shelf pass can recheck the same chapter many times, but this immutable
    // book snapshot hashes its full text at most once.
    internal val contentRevision: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

internal data class BackgroundReadingSlice(
    val book: BackgroundReadingBook,
    val text: String,
    val startOffset: Int,
    val endOffset: Int,
    val totalLength: Int,
    val completed: Boolean,
)

/** Read-only content bridge plus program-owned, per-character reading progress. */
internal object ReadingBackgroundBridge {
    private const val PROGRESS_PREFS = "lulu_background_reading_progress_v1"

    fun books(context: Context): List<BackgroundReadingBook> =
        userBooks(context).ifEmpty { ReadingStarterLibrary.books() }

    /** User-visible bookshelf never fills itself with program-only sample text. */
    fun userBooks(context: Context): List<BackgroundReadingBook> {
        // ToolRouter, scheduled world actions and reading workers can start
        // without MigrationActivity. This bridge owns the only dependency on
        // the theater library, so prepare it here instead of relying on UI
        // startup or initializing every unrelated tool.
        StarWishStores.initialize(context.applicationContext)
        val uploaded = loadUploaded(context)
        val theaterChapters = StarWishStores.main.state.value.theaterChapters
            .flatMap { (theaterTitle, chapters) ->
                chapters.map { chapter ->
                    BackgroundReadingBook(
                        id = "theater-chapter:${chapter.id}",
                        title = "《$theaterTitle》·第${chapter.chapter}章 ${chapter.title}",
                        content = chapter.content,
                        source = "小剧场章节",
                        seriesId = theaterTitle,
                        chapterNumber = chapter.chapter,
                    ) to chapter.createdAtMillis
                }
            }
            .sortedWith(compareBy<Pair<BackgroundReadingBook, Long>> { it.first.seriesId }.thenBy { it.first.chapterNumber })
            .map { (book, _) -> book }
        // Reuse earlier saved one-shot and character-authored story texts. The
        // studio is still available, but its finished works also live on the reading shelf.
        val savedStories = MiniTheaterLibrary.get(context).items.value
            .filter { it.text.isNotBlank() && !it.builtIn }
            .map { item ->
                BackgroundReadingBook(
                    id = "saved-theater:${item.id}",
                    title = item.title,
                    content = item.text,
                    source = if (item.characterId.isBlank()) "已保存故事" else "角色番外",
                )
            }
        val personalLibrary = (interleave(theaterChapters, uploaded) + savedStories)
            .distinctBy(BackgroundReadingBook::id)
        return personalLibrary
    }

    fun availableBooks(context: Context, characterId: String): List<BackgroundReadingBook> =
        books(context).let { books ->
            books.filter { book ->
                progress(context, characterId, book) < book.content.length &&
                    (book.seriesId.isBlank() || books.none { earlier ->
                        earlier.seriesId == book.seriesId && earlier.chapterNumber < book.chapterNumber &&
                            progress(context, characterId, earlier) < earlier.content.length
                    })
            }
        }

    /**
     * New autonomous selections come from the Theater. The compatibility
     * [availableBooks] and [nextSlice] still allow previously uploaded material
     * and legacy reading records to be resolved without deleting user data.
     */
    fun theaterBooks(context: Context, characterId: String): List<BackgroundReadingBook> =
        availableBooks(context, characterId).filter { it.source == "小剧场章节" }

    fun progressLabel(context: Context, characterId: String, book: BackgroundReadingBook): String {
        val offset = progress(context, characterId, book)
        val percent = if (book.content.isEmpty()) 100 else (offset * 100 / book.content.length).coerceIn(0, 100)
        return "进度 $offset/${book.content.length}（$percent%）"
    }

    /**
     * Returns the exact next excerpt; commitSlice advances the cursor only after a successful read. A completed book does not
     * silently restart; it disappears from [availableBooks] until the source text changes.
     */
    fun nextSlice(
        context: Context,
        characterId: String,
        bookId: String,
        maxChars: Int = 6_000,
    ): BackgroundReadingSlice? {
        val book = availableBooks(context, characterId).firstOrNull { it.id == bookId } ?: return null
        if (book.content.isEmpty()) return null
        val start = progress(context, characterId, book)
        if (start >= book.content.length) return null
        val chapterEnd = readingSections(book).firstOrNull { start in it.start until it.end }?.end ?: book.content.length
        val end = minOf(start + maxChars.coerceIn(800, 12_000), chapterEnd, book.content.length)
        return BackgroundReadingSlice(
            book = book,
            text = book.content.substring(start, end),
            startOffset = start,
            endOffset = end,
            totalLength = book.content.length,
            completed = end >= book.content.length,
        )
    }

    internal fun atStart(context: Context, characterId: String, slice: BackgroundReadingSlice) =
        progress(context, characterId, slice.book) == slice.startOffset

    fun commitSlice(context: Context, characterId: String, slice: BackgroundReadingSlice): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        val key = progressKey(characterId, slice.book.id, readingRevision(slice.book))
        val saved = prefs.getInt(key, -1)
        if (progress(context, characterId, slice.book) != slice.startOffset) return false
        if (prefs.edit().putInt(key, slice.endOffset).commit()) return true
        // SharedPreferences may have updated the process-local map before disk failure.
        if (prefs.getInt(key, -1) == slice.endOffset)
            prefs.edit().apply { if (saved < 0) remove(key) else putInt(key, saved) }.commit()
        return false
    }

    fun clearCharacter(context: Context, characterId: String) {
        val prefs = context.applicationContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("cursor:$characterId:") }.forEach(editor::remove)
        editor.commit()
    }

    internal fun rewindDeletedRead(context: Context, record: ReadingReflectionRecord) {
        if (record.revision.isBlank() || record.sourceText.isEmpty() ||
            record.startOffset < 0 || record.endOffset <= record.startOffset) return
        val prefs = context.applicationContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        // An archived edition can be withdrawn even while a newer edition is on the shelf.
        val key = progressKey(record.characterId, record.bookId, record.revision)
        val saved = prefs.getInt(key, -1)
        val cursor = if (saved >= 0) saved else {
            val book = runCatching { books(context).firstOrNull {
                record.provesReadingEdition(it)
            } }.getOrNull() ?: return
            progress(context, record.characterId, book)
        }
        if (cursor >= record.endOffset)
            check(prefs.edit().putInt(key, record.startOffset).commit()) { "撤回阅读进度失败" }
    }

    private fun progress(context: Context, characterId: String, book: BackgroundReadingBook): Int {
        val prefs = context.applicationContext.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        val revision = readingRevision(book)
        val value = prefs.getInt(progressKey(characterId, book.id, revision), -1)
        if (value >= 0) return value.coerceIn(0, book.content.length)
        // The old key proves only a common prefix and length, not the edition.
        val legacy = prefs.getInt(legacyProgressKey(characterId, book), 0)
        return if (legacy > 0) ReadingReflectionStore.provenLegacyCursor(characterId, book, revision,
            legacy.coerceAtMost(book.content.length)) else 0
    }

    private fun progressKey(characterId: String, bookId: String, revision: String): String =
        "cursor:$characterId:$bookId:v2:$revision"

    private fun legacyProgressKey(characterId: String, book: BackgroundReadingBook): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${book.id}\u0000${book.content.length}\u0000${book.content.take(128)}".toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "cursor:$characterId:${book.id}:$digest"
    }

    /** Keep both generated chapters and uploaded books visible in a bounded model context. */
    private fun interleave(
        theaterChapters: List<BackgroundReadingBook>,
        uploaded: List<BackgroundReadingBook>,
    ): List<BackgroundReadingBook> = buildList {
        val size = maxOf(theaterChapters.size, uploaded.size)
        repeat(size) { index ->
            theaterChapters.getOrNull(index)?.let(::add)
            uploaded.getOrNull(index)?.let(::add)
        }
    }

    private fun loadUploaded(context: Context): List<BackgroundReadingBook> = runCatching {
        val raw = context.getSharedPreferences("lulu_reading_library", Context.MODE_PRIVATE)
            .getString("books_v1", "[]")
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                val title = item.optString("title").trim()
                val content = item.optString("content").trim()
                if (id.isBlank() || title.isBlank() || content.isBlank()) continue
                add(BackgroundReadingBook(id, title, content, "用户上传"))
            }
        }
    }.getOrDefault(emptyList())
}
