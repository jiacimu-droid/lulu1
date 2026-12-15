package com.jiacimu.lulu.study

import android.content.Context
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.SharedTimelineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class ReadingReflectionRecord(
    val id: String = UUID.randomUUID().toString(), val characterId: String, val bookId: String,
    val bookTitle: String, val chapterTitle: String, val revision: String,
    val startOffset: Int, val endOffset: Int, val reflection: String, val occurredAt: Instant,
    val moments: List<ReadingMoment> = emptyList(), val sourceText: String = "",
    val mood: String = "", val innerThought: String = "",
    val sourceRevision: Long = 1,
)

/** Chapter-adjacent reflections are durable app data, not text squeezed into a chat receipt. */
object ReadingReflectionStore {
    private val generations = mutableMapOf<String, Long>()
    @Synchronized fun generation(characterId: String) = generations[characterId] ?: 0L
    private var application: Context? = null
    private var prefs: android.content.SharedPreferences? = null
    private val mutable = MutableStateFlow<List<ReadingReflectionRecord>>(emptyList())
    val records = mutable.asStateFlow()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending = emptySet<ReadingNoticeWithdrawal>()
    private var recovering = false
    private var checkedTimeline = false

    fun initialize(context: Context) {
        val withdrawn = synchronized(this) { load(context) }
        if (withdrawn.isNotEmpty()) finishWithdrawals(withdrawn)
        resumeExcept(withdrawn)
    }

    private fun load(context: Context): List<ReadingWithdrawal> {
        if (prefs != null) return validateLoaded()
        checkedTimeline = false
        application = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences("lulu_reading_reflections", Context.MODE_PRIVATE)
        val array = runCatching { JSONArray(prefs?.getString("records", "[]")) }.getOrDefault(JSONArray())
        val loaded = (0 until array.length()).mapNotNull { index -> runCatching {
            val o = array.getJSONObject(index)
            ReadingReflectionRecord(o.getString("id"), o.getString("characterId"), o.getString("bookId"),
                o.getString("bookTitle"), o.getString("chapterTitle"), o.getString("revision"),
                o.getInt("startOffset"), o.getInt("endOffset"), o.optString("reflection"), Instant.parse(o.getString("occurredAt")),
                ReadingReactionPolicy.decodeMoments(o.optJSONArray("moments")), o.optString("sourceText"),
                o.optString("mood"), o.optString("innerThought"), o.optLong("sourceRevision", 1))
        }.getOrNull() }
        mutable.value = loaded
        pending = ReadingNoticeWithdrawal.decode(prefs?.getString(ReadingNoticeWithdrawal.KEY, null))
        return validateLoaded()
    }

    private fun validateLoaded(): List<ReadingWithdrawal> {
        if (!checkedTimeline && SharedExperienceTimeline.isInitialized()) {
            val loaded = mutable.value
            val invalid = loaded.filter { record ->
                SharedExperienceTimeline.eventsByIds(record.characterId, listOf(record.id))
                    .firstOrNull()?.revision != record.sourceRevision
            }
            return invalid.mapNotNull { invalidateForTimeline(it.id) }.also { checkedTimeline = true }
        }
        return emptyList()
    }

    internal fun reload(context: Context) {
        val withdrawn = synchronized(this) {
            prefs = null
            claims.clear()
            load(context)
        }
        if (withdrawn.isNotEmpty()) finishWithdrawals(withdrawn)
        resumeExcept(withdrawn)
    }
    @Synchronized fun save(record: ReadingReflectionRecord) {
        check(prefs != null) { "阅读存档尚未初始化" }
        persist(mutable.value.filterNot { it.id == record.id } + record)
    }
    fun get(id: String) = mutable.value.firstOrNull { it.id == id }
    /** A removed/edited raw reading cannot remain visible as a personal feeling or source snapshot. */
    fun invalidateEvidence(id: String) {
        invalidateForTimeline(id)?.let { finishWithdrawals(listOf(it)) }
    }

    @Synchronized internal fun invalidateForTimeline(id: String): ReadingWithdrawal? {
        if (prefs == null) return null
        val record = get(id) ?: return null
        val role = record.characterId
        val version = generation(role) + 1
        generations[role] = version
        // A staged record has not advanced any cursor. Never rewind another
        // reader's successfully committed slice on behalf of a failed attempt.
        if (claims.values.none { it === record })
            application?.let { ReadingBackgroundBridge.rewindDeletedRead(it, record) }
        val notices = ReadingNoticeWithdrawal.capture(record, version)
        persist(mutable.value.filterNot { it.id == id }, pending + notices)
        return ReadingWithdrawal(role, id, notices)
    }

    internal fun finishWithdrawals(batch: List<ReadingWithdrawal>) {
        // External synchronized(timeline) callers and cold timeline setup can
        // still own an outer monitor. Let the app IO dispatcher take that case.
        if (Thread.holdsLock(SharedExperienceTimeline) || Thread.holdsLock(this)) {
            io.launch {
                synchronized(SharedExperienceTimeline) { Unit }
                synchronized(this@ReadingReflectionStore) { Unit }
                finishWithdrawals(batch)
            }
            return
        }
        for (item in batch) {
            if (get(item.id) == null) runCatching {
                com.jiacimu.lulu.data.CompanionPresenceStore.rollbackMeetingProvenance(setOf(item.id), emptyMap())
            }.onFailure { android.util.Log.w("LuluReading", "撤回阅读动态失败", it) }
        }
        clean(batch.flatMapTo(mutableSetOf()) { it.notices })
    }

    // Cold chat and timeline initialization can happen in either order.
    // No polling. Only exact, already-issued notices are ever persisted.
    internal fun resumeWithdrawals() = resumeExcept(emptyList())

    private fun resumeExcept(alreadyHandled: List<ReadingWithdrawal>) {
        val snapshot = synchronized(this) {
            if (prefs == null || recovering || pending.isEmpty()) return
            recovering = true
            pending // copy-on-write: all mutations replace the set
        }
        io.launch {
            try {
                // This load may have just invalidated another reading. Exclude
                // those exact versions, even if their initial removal failed.
                // Never page against the shrinking live queue or loop on failures.
                val skip = alreadyHandled.flatMapTo(hashSetOf()) { it.notices }
                for (batch in snapshot.asSequence().filterNot { it in skip }.chunked(16)) {
                    clean(batch.toSet()) // rechecks pending, role, room, row and content
                    yield()
                }
            } finally {
                synchronized(this@ReadingReflectionStore) { recovering = false }
            }
        }
    }

    internal fun withdrawIfStale(record: ReadingReflectionRecord) {
        val batch = synchronized(this) {
            if (get(record.id) != null) return
            val items = ReadingNoticeWithdrawal.capture(record, generation(record.characterId))
            if (items.isEmpty()) return
            val next = pending + items
            if (next != pending) {
                check(prefs?.edit()?.putString(ReadingNoticeWithdrawal.KEY,
                    ReadingNoticeWithdrawal.encode(next))?.commit() == true)
                pending = next
            }
            items
        }
        clean(batch)
    }

    private fun clean(batch: Set<ReadingNoticeWithdrawal>) {
        if (batch.isEmpty()) return
        val done = batch.filter { original ->
            synchronized(this) { original in pending } && runCatching {
                MigratedDomainStores.chat.removeReadingNoticeIfCurrent(original)
            }.getOrElse {
                android.util.Log.w("LuluReading", "阅读通知撤回待恢复", it)
                false
            }
        }
        if (done.isEmpty()) return
        synchronized(this) {
            val next = pending - done.toSet()
            if (next != pending) {
                val editor = prefs?.edit() ?: return
                if (next.isEmpty()) editor.remove(ReadingNoticeWithdrawal.KEY)
                else editor.putString(ReadingNoticeWithdrawal.KEY, ReadingNoticeWithdrawal.encode(next))
                editor.apply() // A crash before ACK simply rechecks the same receipt.
                pending = next
            }
        }
    }

    @Synchronized fun clearCharacter(characterId: String) {
        generations[characterId] = generation(characterId) + 1
        persist(mutable.value.filterNot { it.characterId == characterId })
        application?.let { ReadingBackgroundBridge.clearCharacter(it, characterId) }
    }
    private data class SliceKey(val role: String, val book: String, val revision: String, val start: Int)
    private val claims = mutableMapOf<SliceKey, ReadingReflectionRecord>()

    @Synchronized internal fun provenLegacyCursor(role: String, book: BackgroundReadingBook,
        revision: String, upperBound: Int): Int {
        // A retained receipt must independently prove a continuous read of this edition.
        // An in-flight modern receipt hasn't committed its cursor and cannot prove an old key.
        if (!checkedTimeline) return 0
        val proved = mutable.value.filter {
            it.characterId == role && it.endOffset <= upperBound && it.provesReadingEdition(book, revision) &&
                claims[SliceKey(role, book.id, revision, it.startOffset)] !== it
        }.sortedBy { it.startOffset }
        var cursor = 0
        for (record in proved) {
            if (record.startOffset > cursor) break
            cursor = maxOf(cursor, record.endOffset)
        }
        return cursor
    }

    internal fun completeRead(record: ReadingReflectionRecord, slice: BackgroundReadingSlice,
        expectedGeneration: Long, afterSave: () -> Unit) {
        val role = record.characterId
        val key = SliceKey(role, record.bookId, record.revision, record.startOffset)
        val context = synchronized(this) { checkNotNull(application) }
        fun validateBook() {
            // Book loading and hashing are deliberately outside the shared monitors.
            check(ReadingBackgroundBridge.books(context).any {
                it.id == record.bookId && it.content == slice.book.content
            }) { "阅读原文已变化，请重新读取" }
        }
        fun stillMine() = application === context && generation(role) == expectedGeneration &&
            claims[key] === record
        fun original() = SharedExperienceTimeline.eventsByIds(role, listOf(record.id)).singleOrNull()?.takeIf {
            it.characterId == role && it.id == record.id && it.source == "reading:${record.bookId}" &&
                it.sessionId == record.id && it.revision == 1L && it.revision == record.sourceRevision &&
                it.occurredAt.toEpochMilli() == record.occurredAt.toEpochMilli() &&
                it.evidenceKind == com.jiacimu.lulu.data.EventEvidenceKind.Observation &&
                it.content.endsWith(slice.text.trimEnd())
        }
        check(record.id.isNotBlank() && role.isNotBlank() && slice.book.id == record.bookId &&
            readingRevision(slice.book) == record.revision && record.sourceRevision == 1L &&
            slice.startOffset == record.startOffset && slice.endOffset == record.endOffset &&
            slice.startOffset >= 0 && slice.startOffset < slice.endOffset &&
            slice.endOffset <= slice.book.content.length &&
            slice.text == slice.book.content.substring(slice.startOffset, slice.endOffset)) { "阅读片段已变化" }
        validateBook()
        synchronized(this) {
            check(application === context && generation(role) == expectedGeneration) { "角色记忆已清空，本次阅读结果已取消" }
            check(key !in claims && claims.values.none { it.id == record.id } && get(record.id) == null &&
                ReadingBackgroundBridge.atStart(context, role, slice)) { "阅读进度已变化，请重新读取" }
            claims[key] = record
        }
        var mayOwnSource = false
        try {
            check(!SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(record.id)) { "阅读记录已经存在或撤回" }
            mayOwnSource = true
            // No R -> T lock inversion. Only the native source write runs here.
            afterSave()
            val source = checkNotNull(original()) { "阅读原始记录未能保存，进度保留" }
            validateBook()
            synchronized(this) {
                check(stillMine() && get(record.id) == null) { "阅读依据已撤回，本次结果取消" }
                save(record)
            }
            // Same ordering as source edits/deletes (T -> R). Only the cursor
            // compare-and-commit is inside both, never the whole book or callback.
            check(SharedExperienceTimeline.commitIfEvidenceUnchanged(role, listOf(source)) {
                synchronized(this) {
                    check(stillMine() && get(record.id) === record) { "阅读依据已撤回，本次结果取消" }
                    check(ReadingBackgroundBridge.commitSlice(context, role, slice)) { "阅读进度已变化，请重新读取" }
                    claims.remove(key)
                }
            }) { "阅读依据已变化，请重新读取" }
        } catch (error: Throwable) {
            // A concurrent edit owns the new revision. An earlier, unrelated
            // record with the same id or a user tombstone must never be changed.
            runCatching {
                synchronized(this) {
                    if (get(record.id) === record) persist(mutable.value.filterNot { it === record })
                }
            }.onFailure(error::addSuppressed)
            runCatching {
                if (mayOwnSource) original()?.let { source ->
                    SharedExperienceTimeline.commitIfEvidenceUnchanged(role, listOf(source)) {
                        if (synchronized(this) { claims[key] === record && get(record.id) == null })
                            SharedExperienceTimeline.deleteEvent(record.id)
                    }
                }
            }.onFailure(error::addSuppressed)
            throw error
        } finally {
            synchronized(this) { if (claims[key] === record) claims.remove(key) }
        }
    }

    private fun persist(
        records: List<ReadingReflectionRecord>,
        withdrawals: Set<ReadingNoticeWithdrawal> = pending,
    ) {
        val array = JSONArray()
        records.forEach { r -> array.put(JSONObject().put("id", r.id).put("characterId", r.characterId)
            .put("bookId", r.bookId).put("bookTitle", r.bookTitle).put("chapterTitle", r.chapterTitle)
            .put("revision", r.revision).put("startOffset", r.startOffset).put("endOffset", r.endOffset)
            .put("reflection", r.reflection).put("occurredAt", r.occurredAt.toString())
            .put("moments", ReadingReactionPolicy.encodeMoments(r.moments)).put("sourceText", r.sourceText)
            .put("mood", r.mood).put("innerThought", r.innerThought).put("sourceRevision", r.sourceRevision)) }
        prefs?.let { store ->
            val previous = store.getString("records", null)
            val dirty = withdrawals != pending
            val key = ReadingNoticeWithdrawal.KEY
            val oldPending = if (dirty) store.getString(key, null) else null
            val edit = store.edit().putString("records", array.toString())
            if (dirty) edit.putString(key, ReadingNoticeWithdrawal.encode(withdrawals))
            if (!edit.commit()) {
                // commit() may fail after publishing to the process map. Keep
                // even a subsequent reload from adopting this failed batch.
                val rollback = store.edit().putString("records", previous)
                if (dirty) rollback.putString(key, oldPending)
                rollback.apply()
                error("阅读感想保存失败")
            }
        }
        pending = withdrawals
        mutable.value = records
    }
    /** Existing reading receipts already contain the reflection; retain those when upgrading. */
    fun migrateLegacyHistory(context: Context) {
        initialize(context)
        val books = ReadingBackgroundBridge.books(context)
        val existing = mutable.value.mapTo(mutableSetOf()) { it.id }
        MigratedDomainStores.characters.settings.value.keys.forEach { characterId ->
            SharedExperienceTimeline.all(characterId).filter { it.channel.startsWith("独自阅读《") && it.id !in existing }
                .forEach eventLoop@ { event ->
                    val historical = legacyReadingRecord(event, books) ?: return@eventLoop
                    synchronized(this) {
                        if (claims.values.none { it.id == event.id } && get(event.id) == null &&
                            SharedExperienceTimeline.eventsByIds(characterId, listOf(event.id)).singleOrNull() == event)
                            save(historical)
                    }
                }
        }
    }
}

internal data class ReadingSection(val title: String, val start: Int, val end: Int)
internal fun readingSections(book: BackgroundReadingBook): List<ReadingSection> {
    val headers = Regex("(?m)^\\s*第[零〇一二三四五六七八九十百千万0-9]+[章节回卷][^\\n]*").findAll(book.content).toList()
    if (headers.isEmpty()) return listOf(ReadingSection(book.title, 0, book.content.length))
    return buildList {
        if (headers.first().range.first > 0) add(ReadingSection("序言", 0, headers.first().range.first))
        headers.forEachIndexed { index, h -> add(ReadingSection(h.value.trim(), h.range.first,
            headers.getOrNull(index + 1)?.range?.first ?: book.content.length)) }
    }
}
internal fun readingRevision(book: BackgroundReadingBook): String = book.contentRevision

/** A migrated old receipt may identify the book, without proving its current edition. */
internal fun ReadingReflectionRecord.provesReadingEdition(book: BackgroundReadingBook,
    currentRevision: String = readingRevision(book)): Boolean =
    bookId == book.id && revision == currentRevision && startOffset >= 0 &&
        endOffset > startOffset && endOffset <= book.content.length &&
        sourceText.length == endOffset - startOffset &&
        book.content.regionMatches(startOffset, sourceText, 0, sourceText.length)

internal fun readingReflectionsForEdition(records: List<ReadingReflectionRecord>, book: BackgroundReadingBook,
    role: String): List<ReadingReflectionRecord> {
    val revision = readingRevision(book)
    return records.filter { it.characterId == role && it.provesReadingEdition(book, revision) }
}

private const val LegacyExcerptHeading = "\n本次实际提供的原文节选（书中内容，不是本人生活经历）：\n"
private val LegacyReadingOffsets = Regex("字符\\s+(\\d+)—(\\d+)(?:\\s*/\\s*(\\d+))?")

private fun legacyReadingRecord(event: SharedTimelineEvent, books: List<BackgroundReadingBook>): ReadingReflectionRecord? {
    if (event.evidenceKind !in setOf(EventEvidenceKind.Observation, EventEvidenceKind.Legacy)) return null
    val stableId = event.source.takeIf { it.startsWith("reading:") }?.removePrefix("reading:")
    // An edited native receipt cannot resurrect the original interpretation.
    if (stableId != null && event.revision > 1 && event.sessionId == event.id) return null
    val title = event.channel.removePrefix("独自阅读《").removeSuffix("》")
    val head = event.content.substringBefore(LegacyExcerptHeading)
    val reflection = head.substringAfter("阅读感想：", "").trim()
    if (reflection.isBlank()) return null
    val excerpt = event.content.substringAfter(LegacyExcerptHeading, "").trimEnd()
    val offsets = LegacyReadingOffsets.find(head.substringBefore("阅读感想："))
    val start = offsets?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val end = offsets?.groupValues?.get(2)?.toIntOrNull() ?: 0
    val total = offsets?.groupValues?.get(3)?.toIntOrNull()
    fun confirmsEdition(book: BackgroundReadingBook) = event.revision == 1L && offsets != null &&
        start == 0 && end == book.content.length && (total == null || total == end) &&
        excerpt.isNotEmpty() && excerpt == book.content.trimEnd()
    // A named native source may not be replaced by a namesake, even if its
    // original book is no longer on the shelf. Title alone never proves identity.
    val book = if (stableId != null) books.singleOrNull { it.id == stableId }
    else books.singleOrNull { it.title == title && confirmsEdition(it) }
    book ?: return null
    val confirmed = confirmsEdition(book)
    return ReadingReflectionRecord(event.id, event.characterId, book.id, title, title,
        if (confirmed) readingRevision(book) else "", start, end, reflection, event.occurredAt,
        sourceText = if (confirmed) book.content else excerpt, sourceRevision = event.revision)
}
