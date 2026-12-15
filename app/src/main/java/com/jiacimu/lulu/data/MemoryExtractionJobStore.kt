package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.ModelHttpException
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class MemoryExtractionJob(
    val id: String,
    val characterId: String,
    val conversationId: String = "",
    val sourceReplyId: String = "",
    val revision: Long = 1,
    val attempts: Int = 0,
    val lastError: String = "",
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
    /** Future date set only for unpaid resident quota deferral, not for a failure. */
    val deferredUntil: Instant? = null,
)

internal object MemoryExtractionJobStore {
    private const val PREFS_NAME = "lulu_memory_extraction_jobs"
    private const val KEY_JOBS = "jobs_v1"
    private var prefs: android.content.SharedPreferences? = null
    private var jobs: List<MemoryExtractionJob> = emptyList()

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        jobs = decode(prefs?.getString(KEY_JOBS, null)).groupBy { it.characterId }.map { (characterId, old) ->
            val latest = old.maxBy { it.updatedAt }
            latest.copy(id = latest.id.takeIf { old.size == 1 && it.startsWith("memory:$characterId") }
                ?: "memory:$characterId:${UUID.randomUUID()}", revision = old.sumOf { it.revision },
                createdAt = old.minOf { it.createdAt })
        }
        persist()
    }

    @Synchronized
    fun pending(): List<MemoryExtractionJob> = jobs.sortedBy(MemoryExtractionJob::createdAt)

    @Synchronized
    fun enqueue(characterId: String, conversationId: String = "", sourceReplyId: String = ""): MemoryExtractionJob =
        enqueueLocked(characterId, conversationId, sourceReplyId, null)

    @Synchronized
    fun enqueueCloudReceipt(characterId: String, sourceEventId: String, receipt: CloudReceiptStamp) {
        val store = checkNotNull(prefs)
        if (receipt.alreadyRecorded(store)) return
        val before = jobs
        try {
            enqueueLocked(characterId, "", sourceEventId, receipt)
        } catch (failure: Exception) {
            if (!store.contains(receipt.key)) jobs = before
            throw failure
        }
    }

    private fun enqueueLocked(
        characterId: String, conversationId: String, sourceReplyId: String, receipt: CloudReceiptStamp?,
    ): MemoryExtractionJob {
        require(characterId.isNotBlank())
        val old = jobs.firstOrNull { it.characterId == characterId }
        val now = Instant.now()
        val job = MemoryExtractionJob(
            id = old?.id ?: "memory:$characterId:${UUID.randomUUID()}",
            characterId = characterId,
            conversationId = conversationId,
            sourceReplyId = sourceReplyId,
            revision = (old?.revision ?: 0) + 1,
            attempts = old?.attempts ?: 0,
            lastError = old?.lastError.orEmpty(),
            createdAt = old?.createdAt ?: now,
            // A new event does not erase a failing extractor's backoff.
            updatedAt = old?.updatedAt ?: now,
            deferredUntil = old?.deferredUntil,
        )
        jobs = jobs.filterNot { it.characterId == characterId } + job
        persist(receipt)
        return job
    }

    /** Keep the same dirty watermark and all later arrivals. An exhausted
     * daily quota is not a failed model request and must not increment retries. */
    @Synchronized
    fun defer(expected: MemoryExtractionJob, until: Instant) {
        jobs = jobs.map { job ->
            if (job.id != expected.id) job else job.copy(
                attempts = 0, lastError = "", updatedAt = Instant.now(),
                deferredUntil = until,
            )
        }
        persist()
    }

    @Synchronized
    fun failed(id: String, error: Throwable, revision: Long? = null) {
        jobs = jobs.map { job ->
            if (job.id != id || (revision != null && revision != job.revision)) job else job.copy(
                attempts = job.attempts + 1,
                lastError = error.message.orEmpty().take(500),
                updatedAt = Instant.now(),
                deferredUntil = null,
            )
        }
        persist()
    }

    @Synchronized
    fun complete(id: String, revision: Long? = null) {
        jobs = jobs.filterNot { it.id == id && (revision == null || it.revision == revision) }
        persist()
    }

    fun complete(expected: MemoryExtractionJob) = complete(expected.id, expected.revision)
    fun failed(expected: MemoryExtractionJob, error: Throwable) = failed(
        expected.id, error,
        // A new event cannot repair a broken socket or an ambiguous HTTP 5xx. Preserve network backoff
        // for this queue identity even if its dirty watermark advanced in flight.
        // Content/validation errors still belong to their exact input revision.
        if (error is java.io.IOException ||
            (error is ModelHttpException && error.status >= 500)) null else expected.revision,
    )

    @Synchronized
    fun removeBySourceEvent(eventId: String) {
        if (eventId.isBlank()) return
        val next = jobs.map { job ->
            val matches = job.sourceReplyId == eventId || job.sourceReplyId.startsWith("$eventId:group:") ||
                (job.sourceReplyId.isNotBlank() && eventId.startsWith("${job.sourceReplyId}:group:"))
            if (matches) job.copy(sourceReplyId = "", revision = job.revision + 1) else job
        }
        if (next != jobs) { jobs = next; persist() }
    }

    @Synchronized
    fun clearCharacter(characterId: String) {
        jobs = jobs.filterNot { it.characterId == characterId }
        persist()
    }

    private fun persist(receipt: CloudReceiptStamp? = null) {
        val array = JSONArray().apply {
            jobs.forEach { job ->
                put(JSONObject()
                    .put("id", job.id)
                    .put("characterId", job.characterId)
                    .put("conversationId", job.conversationId)
                    .put("sourceReplyId", job.sourceReplyId)
                    .put("revision", job.revision)
                    .put("attempts", job.attempts)
                    .put("lastError", job.lastError)
                    .put("createdAt", job.createdAt.toString())
                    .put("updatedAt", job.updatedAt.toString())
                    .put("deferredUntil", job.deferredUntil?.toString() ?: JSONObject.NULL))
            }
        }
        prefs?.let {
            val edit = it.edit().putString(KEY_JOBS, array.toString())
            if (receipt != null) edit.putBoolean(receipt.key, true)
            check(edit.commit()) { "记忆整理队列保存失败" }
        }
    }

    private fun decode(raw: String?): List<MemoryExtractionJob> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val characterId = item.optString("characterId").trim()
                    if (characterId.isBlank()) continue
                    add(MemoryExtractionJob(
                        id = item.optString("id").ifBlank { "$characterId:${item.optString("sourceReplyId")}" },
                        characterId = characterId,
                        revision = item.optLong("revision", 1),
                        conversationId = item.optString("conversationId"),
                        sourceReplyId = item.optString("sourceReplyId"),
                        attempts = item.optInt("attempts", 0),
                        lastError = item.optString("lastError"),
                        createdAt = item.optString("createdAt").toJobInstant(),
                        updatedAt = item.optString("updatedAt").toJobInstant(),
                        deferredUntil = item.optString("deferredUntil")
                            .takeIf { it.isNotBlank() && it != "null" }
                            ?.let { value -> runCatching { Instant.parse(value) }.getOrNull() },
                    ))
                }
            }
        }.getOrDefault(emptyList())
    }
}

private fun String.toJobInstant(): Instant = runCatching { Instant.parse(this) }.getOrDefault(Instant.now())
