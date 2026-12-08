package com.jiacimu.lulu.data

import android.app.DownloadManager
import android.content.Context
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
    private fun update(job: JSONObject) {
        save(tasks().map { if (it.optString("requestId") == job.optString("requestId") && it.optString("characterId") == job.optString("characterId")) job else it })
    }

    private fun save(jobs: List<JSONObject>) {
        check(prefs?.edit()?.putString("outbox", JSONArray(jobs).toString())?.commit() == true) { "云端任务保存失败" }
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

    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val config = currentConfiguration()
            if (!config.usable) return@withLock false
            for (job in tasks().filter(CloudTaskPolling::shouldPoll)) {
                if (currentConfiguration().generation != config.generation) break
                try {
                    val id = job.optString("id")
                    val result = if (id.isBlank()) requestWith(config, "/v1/tasks", job)
                        else requestWith(config, "/v1/tasks/$id", null)
                    result.keys().forEach { key -> job.put(key, result.get(key)) }
                    job.remove("connectionError")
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
                    persistFailure(job, config, error)
                }
            }
            // Parked tasks remain in the outbox but alone never cause Result.retry().
            isConfigured() && tasks().any(CloudTaskPolling::shouldPoll)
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

    private fun schedule(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val app = context ?: return
        if (!isConfigured() || tasks().none(CloudTaskPolling::shouldPoll)) return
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
        return if (CloudTaskBridge.refresh()) Result.retry() else Result.success()
    }
}
