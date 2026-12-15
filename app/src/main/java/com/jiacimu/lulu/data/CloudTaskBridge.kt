package com.jiacimu.lulu.data

import android.app.DownloadManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object CloudTaskPolling {
    const val WAITING_REAUTHORIZATION = "waiting_reauthorization"
    private const val STATUS_BEFORE_AUTH = "statusBeforeAuthorizationFailure"
    private const val AUTH_SERVICE = "authorizationFailureService"
    private val terminalStatuses = setOf("succeeded", "failed", "cancelled")

    fun terminal(job: JSONObject): Boolean = job.optString("status") in terminalStatuses
    fun shouldPoll(job: JSONObject): Boolean =
        !terminal(job) && job.optString("status") != WAITING_REAUTHORIZATION

    fun parkOnHttpError(job: JSONObject, code: Int, service: String): Boolean {
        if (code != 401 && code != 403 || !shouldPoll(job)) return false
        job.put(STATUS_BEFORE_AUTH, job.optString("status"))
            .put(AUTH_SERVICE, service)
            .put("status", WAITING_REAUTHORIZATION)
            .put("connectionError", "云端 HTTP $code：待重新授权，请保存有效凭证")
        return true
    }

    // Do not replay a formerly submitted request against a different server.
    fun resumeAfterAuthorization(job: JSONObject, service: String) {
        if (job.optString("status") != WAITING_REAUTHORIZATION || job.optString(AUTH_SERVICE) != service) return
        job.put("status", job.optString(STATUS_BEFORE_AUTH).ifBlank { "waiting_network" })
        job.remove(STATUS_BEFORE_AUTH)
        job.remove(AUTH_SERVICE)
        job.remove("connectionError")
    }
}

private class CloudTaskHttpError(val code: Int, message: String) : IllegalStateException(message)

/** A sink commits this stamp WITH its own local effect. Keep it until the cloud outbox
 * has durably acknowledged every sink, including when a newer experience has come in. */
internal class CloudReceiptStamp(val key: String) {
    private val stores = mutableSetOf<SharedPreferences>()

    fun alreadyRecorded(store: SharedPreferences): Boolean {
        stores += store
        if (!store.contains(key)) return false
        // SharedPreferences publishes a failed commit to memory too. A retry must
        // flush the current state before trusting that stamp. Presence is the ACK;
        // alternate its value so even a no-op editor cannot report a false success.
        check(store.edit().putBoolean(key, !store.getBoolean(key, false)).commit())
        return true
    }

    fun release() {
        stores.forEach { it.edit().remove(key).apply() }
    }
}

/** A persisted outbox survives process death even when submission has not reached the server. */
object CloudTaskBridge {
    @Volatile private var context: Context? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    private val refreshMutex = Mutex()

    private data class Configuration(val url: String, val token: String, val generation: Long) {
        val usable: Boolean get() = url.startsWith("https://") && token.isNotBlank()
    }

    @Synchronized
    private fun currentConfiguration() = Configuration(
        prefs?.getString("url", "").orEmpty(),
        prefs?.getString("token", "").orEmpty(),
        prefs?.getLong("authorizationGeneration", 0L) ?: 0L,
    )

    fun initialize(context: Context) {
        this.context = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences("lulu_cloud_tasks", Context.MODE_PRIVATE)
        schedule()
    }

    fun configuration(): Pair<String, String> = currentConfiguration().let { it.url to it.token }
    fun isConfigured(): Boolean = currentConfiguration().usable

    @Synchronized
    fun configure(url: String, token: String) {
        val clean = url.trim().trimEnd('/')
        val cleanToken = token.trim()
        require(clean.isBlank() || URL(clean).protocol == "https") { "云端服务需要 HTTPS 地址" }
        val jobs = tasks()
        if (clean.startsWith("https://") && cleanToken.isNotBlank()) {
            jobs.forEach { CloudTaskPolling.resumeAfterAuthorization(it, clean) }
        }
        check(prefs?.edit()?.putString("url", clean)?.putString("token", cleanToken)
            ?.putLong("authorizationGeneration", currentConfiguration().generation + 1L)
            ?.putString("outbox", JSONArray(jobs).toString())?.commit() == true)
        // Explicit reauthorization may race an in-flight worker about to finish;
        // append one check instead of cancelling an already submitted request.
        schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    @Synchronized
    fun tasks(characterId: String? = null): List<JSONObject> {
        val array = runCatching { JSONArray(prefs?.getString("outbox", "[]")) }.getOrDefault(JSONArray())
        return (0 until array.length()).map { array.getJSONObject(it) }.filter { characterId == null || it.optString("characterId") == characterId }
    }

    @Synchronized
    fun submit(characterId: String, kind: String, payload: JSONObject, requestId: String = UUID.randomUUID().toString()): JSONObject {
        require(isConfigured()) { "请在语音设置配置云端服务地址与访问凭证" }
        require(kind in setOf("research", "pptx", "docx") && characterId.isNotBlank())
        tasks().firstOrNull { it.optString("requestId") == requestId && it.optString("characterId") == characterId }?.let { return it }
        val job = JSONObject().put("characterId", characterId).put("requestId", requestId).put("kind", kind)
            .put("payload", payload).put("status", "waiting_network").put("createdAt", Instant.now().toString())
        save(tasks() + job)
        // KEEP can drop this wake if a worker is between its last outbox
        // check and Result.success(). A queued successor safely re-reads disk.
        schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
        return job
    }

    @Synchronized
    private fun update(job: JSONObject, receiptAt: Long? = null) {
        val jobs = tasks().map {
            if (it.optString("requestId") == job.optString("requestId") &&
                it.optString("characterId") == job.optString("characterId")) job else it
        }
        save(jobs, if (receiptAt != null) receiptKey(job) to receiptAt else null)
    }

    private fun save(jobs: List<JSONObject>, pending: Pair<String, Long>? = null) {
        val edit = checkNotNull(prefs).edit().putString("outbox", JSONArray(jobs).toString())
        // Local metadata never enters a server request, public job or evidence JSON.
        if (pending != null) edit.putLong(pending.first, pending.second)
        check(edit.commit()) { "云端任务保存失败" }
    }

    private fun receiptKey(job: JSONObject) = "cloudReceipt:" + JSONArray(listOf(
        job.optString("characterId"), job.optString("requestId"), job.optString("id")
    )).toString()

    private fun pending(job: JSONObject): Boolean =
        job.optString("status") == "succeeded" && (prefs?.getLong(receiptKey(job), 0L) ?: 0L) > 0L

    /** A replay is strictly local. No missing marker is inferred from historical status,
     * and no existing timeline event, correction or withdrawal is ever overwritten. */
    private fun deliverPending(job: JSONObject, fresh: Boolean = false) {
        val p = checkNotNull(prefs)
        val key = receiptKey(job)
        val at = p.getLong(key, 0L)
        if (at <= 0L) return
        // A preceding write may have published the outbox only to process memory.
        // Require a fresh synchronous disk barrier before replaying any effects.
        val barrier = "cloudReceiptSync"
        if (!fresh) check(p.edit().putBoolean(barrier, !p.getBoolean(barrier, false)).commit())
        val role = job.getString("characterId")
        val requestId = job.getString("requestId")
        val receipt = SharedTimelineEvent("cloud-$requestId-$role", role, "云端任务", "任务服务",
            job.toString(), Instant.ofEpochMilli(at), source = "cloud-service",
            evidenceKind = EventEvidenceKind.ToolResult, taskId = requestId)
        val stamp = CloudReceiptStamp(key)
        if (publishIfCurrent(receipt, stamp)) {
            ImportantEventBridge.wakeCloudResult(checkNotNull(context), receipt, stamp)
        }
        if (!p.edit().remove(key).remove(barrier).commit()) {
            // A false commit may already have removed the in-memory marker. Restore
            // it before returning retry, and leave all sink stamps intact.
            p.edit().putLong(key, at).apply()
            error("云端任务本地回执确认失败")
        }
        stamp.release()
    }

    private fun publishIfCurrent(receipt: SharedTimelineEvent, stamp: CloudReceiptStamp): Boolean {
        val role = receipt.characterId
        if (MigratedDomainStores.characters.isDeleted(role) ||
            !DigitalLifeProfileStore.allowsTimestamp(role, receipt.occurredAt)) return false
        check(SharedExperienceTimeline.isInitialized())
        if (!SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(receipt.id)) {
            // These two downstream queues are handed off independently below. The
            // ordinary automatic extraction hook would run them twice on success.
            SharedExperienceTimeline.record(receipt.id, role, receipt.channel, receipt.speaker,
                receipt.content, receipt.occurredAt, triggerExtraction = false, source = receipt.source,
                evidenceKind = receipt.evidenceKind, taskId = receipt.taskId, expectedRevision = 0L)
        }
        check(SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(receipt.id)) { "云端任务本地回执保存失败" }
        return SharedExperienceTimeline.commitIfEvidenceUnchanged(role, listOf(receipt)) {
            MemoryExtractionJobStore.enqueueCloudReceipt(role, receipt.id, stamp)
            CharacterDevelopmentRuntime.requestCloudReceipt(role, stamp)
        }
    }

    suspend fun request(path: String, body: JSONObject? = null): JSONObject =
        requestWith(currentConfiguration(), path, body)

    private suspend fun requestWith(config: Configuration, path: String, body: JSONObject?): JSONObject =
        withContext(Dispatchers.IO) {
            require(config.usable) { "云端服务未配置" }
            val connection = (URL(config.url + path).openConnection() as HttpURLConnection).apply {
                requestMethod = if (body == null) "GET" else "POST"
                connectTimeout = 15_000; readTimeout = 60_000
                setRequestProperty("Authorization", "Bearer ${config.token}")
                setRequestProperty("Content-Type", "application/json")
                if (body != null) doOutput = true
            }
            try {
                if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = connection.responseCode
                if (code == 401 || code == 403) throw CloudTaskHttpError(code, "云端 HTTP $code：待重新授权")
                val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw CloudTaskHttpError(code,
                    runCatching { JSONObject(raw).optString("error") }.getOrDefault("").ifBlank { "云端 HTTP $code" })
                JSONObject(raw)
            } finally { connection.disconnect() }
        }

    @Synchronized
    private fun persistFailure(job: JSONObject, config: Configuration, error: Exception) {
        // A response using the old token must not park a job after the owner saved new credentials.
        if (currentConfiguration().generation != config.generation) return
        val was = job.toString()
        val parked = error is CloudTaskHttpError && CloudTaskPolling.parkOnHttpError(job, error.code, config.url)
        if (!parked) job.put("connectionError", error.message.orEmpty().take(250))
        if (job.toString() != was) update(job)
    }

    suspend fun refresh(): Boolean = refreshOutbox(localOnly = false)

    internal suspend fun refreshOutbox(localOnly: Boolean): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val config = currentConfiguration()
            for (job in tasks()) {
                try {
                    if (pending(job)) {
                        deliverPending(job)
                        continue
                    }
                    if (localOnly || !config.usable || !CloudTaskPolling.shouldPoll(job) ||
                        currentConfiguration().generation != config.generation) continue
                    val id = job.optString("id")
                    val result = if (id.isBlank()) requestWith(config, "/v1/tasks", job)
                        else requestWith(config, "/v1/tasks/$id", null)
                    val succeeded = result.optString("status") == "succeeded"
                    if (succeeded) {
                        check(listOf("characterId", "requestId", "kind").all {
                            !result.has(it) || result.optString(it) == job.optString(it)
                        } && (id.isBlank() || !result.has("id") || result.optString("id") == id)) {
                            "云端任务回执归属不符"
                        }
                    }
                    result.keys().forEach { key ->
                        if (!succeeded || key != "createdAt" && key != "payload") {
                            job.put(key, result.get(key))
                        }
                    }
                    job.remove("connectionError")
                    if (succeeded) {
                        update(job, System.currentTimeMillis())
                        deliverPending(job, fresh = true)
                        continue
                    }
                    update(job)
                    if (CloudTaskPolling.terminal(job)) {
                        val characterId = job.getString("characterId")
                        SharedExperienceTimeline.record("cloud-${job.getString("requestId")}-$characterId", characterId,
                            "云端任务", "任务服务", job.toString(), taskId = job.getString("requestId"),
                            source = "cloud-service", evidenceKind = EventEvidenceKind.ToolResult)
                        CharacterDevelopmentRuntime.request(characterId)
                        ImportantEventBridge.wake(checkNotNull(context), characterId, "重要事件·云端任务完成")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A local handoff failure cannot change a real result into a network
                    // failure or put it back on the POST/GET path.
                    if (job.optString("status") != "succeeded") persistFailure(job, config, error)
                }
            }
            // Parked tasks remain in the outbox but alone never cause Result.retry().
            val remaining = tasks()
            val pending = remaining.any(::pending)
            if (localOnly) return@withLock pending
            // A local worker can be finishing its last check. Queue a successor
            // for a newly interrupted handoff, never a repeat network submission.
            if (pending) scheduleReceipts(checkNotNull(context), ExistingWorkPolicy.APPEND_OR_REPLACE)
            isConfigured() && remaining.any(CloudTaskPolling::shouldPoll)
        }
    }

    fun download(job: JSONObject, preview: Boolean = false): Long {
        check(job.optString("status") == "succeeded") { "任务尚未成功" }
        val app = checkNotNull(context)
        val file = job.getJSONObject("result").getString(if (preview) "preview" else "file")
        require(Regex("[A-Za-z0-9_.-]+").matches(file))
        val (url, token) = configuration()
        val request = DownloadManager.Request(android.net.Uri.parse("$url/v1/tasks/${job.getString("id")}/files/$file"))
            .addRequestHeader("Authorization", "Bearer $token")
            .setTitle("露露任务：$file")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Lulu/${job.getString("id")}-$file")
        return (app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
    }

    private fun scheduleReceipts(app: Context, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<CloudTaskWorker>()
            .setInputData(Data.Builder().putBoolean("localOnly", true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(app).enqueueUniqueWork("lulu-cloud-receipts", policy, request)
    }

    private fun schedule(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val app = context ?: return
        val jobs = tasks()
        // A local retry must never absorb a KEEP poll or hold a network successor hostage.
        if (jobs.any(::pending)) scheduleReceipts(app, ExistingWorkPolicy.KEEP)
        if (!isConfigured() || jobs.none(CloudTaskPolling::shouldPoll)) return
        val work = OneTimeWorkRequestBuilder<CloudTaskWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(app).enqueueUniqueWork("lulu-cloud-outbox", policy, work)
    }
}

class CloudTaskWorker(context: Context, parameters: WorkerParameters): CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        initializeBackgroundRuntime(applicationContext)
        CloudTaskBridge.initialize(applicationContext)
        return if (CloudTaskBridge.refreshOutbox(inputData.getBoolean("localOnly", false))) Result.retry() else Result.success()
    }
}
