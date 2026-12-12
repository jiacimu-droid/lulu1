package com.jiacimu.lulu.study

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Length-framing keeps field boundaries unambiguous even for prose with separators. */
private fun theaterDigest(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

private fun StarWishTheaterChapter.version(requestId: String = "") = theaterDigest(
    "chapter-v1", requestId, theater, chapter.toString(), id, title, content, userInfluence,
)

internal enum class StarWishTheaterTaskStatus { QUEUED, RUNNING, SUCCEEDED, FAILED }

internal data class StarWishTheaterTask(
    val theater: String,
    val chapterNumber: Int,
    val status: StarWishTheaterTaskStatus,
    val message: String = "",
    val requestId: String = "",
    val influence: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val repairChapterId: String = "",
    val repairSource: String = "",
) {
    val active: Boolean get() = status == StarWishTheaterTaskStatus.QUEUED || status == StarWishTheaterTaskStatus.RUNNING
}

internal class StarWishTheaterGenerationManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val tasks: StateFlow<Map<String, StarWishTheaterTask>> = mutable.asStateFlow()

    init {
        val old = mutable.value.keys.filter(LegacyBuiltInTheaters::matches)
        if (old.isNotEmpty()) {
            old.forEach { title ->
                runCatching { WorkManager.getInstance(appContext).cancelUniqueWork(workName(title)) }
            }
            mutable.value = mutable.value - old.toSet()
            persist()
        }
    }

    @Synchronized fun enqueue(theater: String, influence: String, repairChapterId: String = ""): Result<Unit> = runCatching {
        val cleanTheater = theater.trim()
        require(cleanTheater.isNotBlank()) { "故事名称不能为空" }
        val existing = tasks.value[cleanTheater]
        val stale = existing?.active == true && System.currentTimeMillis() - existing.updatedAtMillis > STALE_TASK_MILLIS
        check(existing?.active != true || stale) { "这一章已经在生成中" }
        StarWishStores.initialize(appContext)
        LuluAiServices.initialize(appContext)
        check(StarWishPlanGenerationManager.get(appContext).tasks.value[cleanTheater]?.active != true) { "请等规划生成完成后再续写" }
        require(influence.trim().length <= 3_000) { "剧情要求最多3000字，请精简后重试" }
        val requestId = UUID.randomUUID().toString()
        val savedChapters = StarWishStores.main.state.value.theaterChapters[cleanTheater].orEmpty()
        val repairChapter = if (repairChapterId.isNotBlank()) savedChapters.lastOrNull()?.takeIf { it.id == repairChapterId }
            ?: error("只能补全最后一章，章节已变化，请重新进入") else null
        val chapterNumber = repairChapter?.chapter ?: savedChapters.size + 1
        check(chapterNumber <= StarWishRules.MAX_CHAPTERS_PER_THEATER) { "已达到本书章节上限" }
        setTask(StarWishTheaterTask(cleanTheater, chapterNumber, StarWishTheaterTaskStatus.QUEUED,
            if (repairChapter != null) "等待补全第 $chapterNumber 章" else "等待模型开始续写",
            requestId, influence.trim(), repairChapterId = repairChapterId, repairSource = repairChapter?.version().orEmpty()))
        val request = OneTimeWorkRequestBuilder<StarWishTheaterGenerationWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString(KEY_THEATER, cleanTheater)
                .putString(KEY_INFLUENCE, influence.trim())
                .putString(KEY_REPAIR_CHAPTER_ID, repairChapterId)
                .putString(KEY_REQUEST_ID, requestId)
                .build())
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            workName(cleanTheater),
            if (stale) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
        Unit
    }

    @Synchronized fun cancel(theater: String) {
        val cleanTheater = theater.trim()
        if (cleanTheater.isBlank()) return
        WorkManager.getInstance(appContext).cancelUniqueWork(workName(cleanTheater))
        mutable.value = mutable.value - cleanTheater
        persist()
    }

    @Synchronized internal fun owns(theater: String, requestId: String) = tasks.value[theater]?.let {
        it.requestId == requestId && it.active
    } == true

    @Synchronized internal fun commitIfCurrent(theater: String, requestId: String, action: () -> Unit) {
        check(owns(theater, requestId)) { "本次续写已取消或被替换" }
        action()
    }

    @Synchronized internal fun mark(theater: String, requestId: String, status: StarWishTheaterTaskStatus, message: String) {
        if (!owns(theater, requestId)) return
        val old = tasks.value.getValue(theater)
        setTask(old.copy(status = status, message = message, updatedAtMillis = System.currentTimeMillis()))
    }

    private fun setTask(task: StarWishTheaterTask) {
        mutable.value = mutable.value + (task.theater to task)
        persist()
    }

    private fun persist() {
        prefs.edit().putString(KEY_TASKS, JSONArray().apply {
            mutable.value.values.forEach { task ->
                put(JSONObject()
                    .put("theater", task.theater).put("chapter", task.chapterNumber)
                    .put("requestId", task.requestId).put("influence", task.influence).put("status", task.status.name).put("message", task.message).put("updatedAt", task.updatedAtMillis)
                    .put("repairChapterId", task.repairChapterId).put("repairSource", task.repairSource))
            }
        }.toString()).apply()
    }

    private fun load(): Map<String, StarWishTheaterTask> = runCatching {
        val array = JSONArray(prefs.getString(KEY_TASKS, "[]").orEmpty())
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val theater = item.optString("theater").trim()
                if (theater.isBlank()) continue
                val status = runCatching { StarWishTheaterTaskStatus.valueOf(item.optString("status")) }
                    .getOrDefault(StarWishTheaterTaskStatus.FAILED)
                put(theater, StarWishTheaterTask(
                    theater = theater,
                    chapterNumber = item.optInt("chapter", 1),
                    status = status,
                    message = item.optString("message"),
                    requestId = item.optString("requestId"),
                    influence = item.optString("influence"),
                    updatedAtMillis = item.optLong("updatedAt", System.currentTimeMillis()),
                    repairChapterId = item.optString("repairChapterId"),
                    repairSource = item.optString("repairSource"),
                ))
            }
        }
    }.getOrDefault(emptyMap())

    companion object {
        private const val PREFS_NAME = "lulu_star_wish_theater_tasks"
        private const val KEY_TASKS = "tasks_v1"
        private const val STALE_TASK_MILLIS = 20 * 60 * 1_000L
        internal const val KEY_REQUEST_ID = "request_id"
        internal const val KEY_THEATER = "theater"
        internal const val KEY_INFLUENCE = "influence"
        internal const val KEY_REPAIR_CHAPTER_ID = "repair_chapter_id"
        @Volatile private var instance: StarWishTheaterGenerationManager? = null

        fun get(context: Context): StarWishTheaterGenerationManager = instance ?: synchronized(this) {
            instance ?: StarWishTheaterGenerationManager(context.applicationContext).also { instance = it }
        }

        private fun workName(theater: String): String = "starwish-theater-${theater.hashCode()}"
    }
}

internal data class StarWishPlanTask(
    val theater: String,
    val chapterCount: Int,
    val status: StarWishTheaterTaskStatus,
    val message: String = "",
    val requestId: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val bibleOnly: Boolean = false,
) {
    val active: Boolean get() = status == StarWishTheaterTaskStatus.QUEUED || status == StarWishTheaterTaskStatus.RUNNING
}

internal class StarWishPlanGenerationManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val tasks: StateFlow<Map<String, StarWishPlanTask>> = mutable.asStateFlow()

    init {
        val old = mutable.value.keys.filter(LegacyBuiltInTheaters::matches)
        if (old.isNotEmpty()) {
            old.forEach { title ->
                runCatching { WorkManager.getInstance(appContext).cancelUniqueWork(workName(title)) }
            }
            mutable.value = mutable.value - old.toSet()
            persist()
        }
    }

    @Synchronized fun enqueue(theater: String, characterId: String, chapterCount: Int, bibleOnly: Boolean = false): Result<Unit> = runCatching {
        val cleanTheater = theater.trim()
        require(cleanTheater.isNotBlank()) { "故事名称不能为空" }
        require(chapterCount in 1..StarWishRules.MAX_CHAPTERS_PER_THEATER) { "请先用 +3章 确定章节数量" }
        val existing = tasks.value[cleanTheater]
        val stale = existing?.active == true && System.currentTimeMillis() - existing.updatedAtMillis > STALE_TASK_MILLIS
        check(existing?.active != true || stale) { "本书的规划已经在生成中" }

        StarWishStores.initialize(appContext)
        LuluAiServices.initialize(appContext)
        check(StarWishTheaterGenerationManager.get(appContext).tasks.value[cleanTheater]?.active != true) { "请等正文生成完成后再规划" }
        // Missing backstage planning is generated by the same worker before chapter plans.
        val requestId = UUID.randomUUID().toString()
        setTask(StarWishPlanTask(cleanTheater, chapterCount, StarWishTheaterTaskStatus.QUEUED, if (bibleOnly) "等待生成幕后规划" else "等待生成章节规划", requestId, bibleOnly = bibleOnly))

        val request = OneTimeWorkRequestBuilder<StarWishPlanGenerationWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(
                Data.Builder()
                    .putString(KEY_THEATER, cleanTheater)
                    .putString(KEY_CHARACTER_ID, characterId.trim())
                    .putInt(KEY_CHAPTER_COUNT, chapterCount)
                    .putBoolean(KEY_BIBLE_ONLY, bibleOnly)
                    .putString(KEY_REQUEST_ID, requestId)
                    .build(),
            )
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            workName(cleanTheater),
            if (stale) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
        Unit
    }

    @Synchronized fun cancel(theater: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(workName(theater))
        mutable.value = mutable.value - theater
        persist()
    }
    @Synchronized internal fun owns(theater: String, requestId: String) = tasks.value[theater]?.let {
        it.requestId == requestId && it.active
    } == true
    @Synchronized internal fun commitIfCurrent(theater: String, requestId: String, action: () -> Unit) {
        check(owns(theater, requestId)) { "规划已取消或被替换" }
        action()
    }
    @Synchronized internal fun mark(theater: String, requestId: String, status: StarWishTheaterTaskStatus, message: String) {
        if (!owns(theater, requestId)) return
        setTask(tasks.value.getValue(theater).copy(status = status, message = message, updatedAtMillis = System.currentTimeMillis()))
    }

    private fun setTask(task: StarWishPlanTask) {
        mutable.value = mutable.value + (task.theater to task)
        persist()
    }

    private fun persist() {
        prefs.edit().putString(KEY_TASKS, JSONArray().apply {
            mutable.value.values.forEach { task ->
                put(
                    JSONObject()
                        .put("theater", task.theater)
                        .put("chapterCount", task.chapterCount).put("requestId", task.requestId)
                        .put("bibleOnly", task.bibleOnly)
                        .put("status", task.status.name)
                        .put("message", task.message)
                        .put("updatedAt", task.updatedAtMillis),
                )
            }
        }.toString()).apply()
    }

    private fun load(): Map<String, StarWishPlanTask> = runCatching {
        val array = JSONArray(prefs.getString(KEY_TASKS, "[]").orEmpty())
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val theater = item.optString("theater").trim()
                if (theater.isBlank()) continue
                val status = runCatching { StarWishTheaterTaskStatus.valueOf(item.optString("status")) }
                    .getOrDefault(StarWishTheaterTaskStatus.FAILED)
                put(
                    theater,
                    StarWishPlanTask(
                        theater = theater,
                        requestId = item.optString("requestId"),
                        chapterCount = item.optInt("chapterCount", 0),
                        bibleOnly = item.optBoolean("bibleOnly", false),
                        status = status,
                        message = item.optString("message"),
                        updatedAtMillis = item.optLong("updatedAt", System.currentTimeMillis()),
                    ),
                )
            }
        }
    }.getOrDefault(emptyMap())

    companion object {
        private const val PREFS_NAME = "lulu_star_wish_plan_tasks"
        private const val KEY_TASKS = "tasks_v1"
        private const val STALE_TASK_MILLIS = 30 * 60 * 1_000L
        internal const val KEY_REQUEST_ID = "request_id"
        internal const val KEY_THEATER = "theater"
        internal const val KEY_CHARACTER_ID = "characterId"
        internal const val KEY_CHAPTER_COUNT = "chapterCount"
        internal const val KEY_BIBLE_ONLY = "bibleOnly"

        @Volatile private var instance: StarWishPlanGenerationManager? = null

        fun get(context: Context): StarWishPlanGenerationManager = instance ?: synchronized(this) {
            instance ?: StarWishPlanGenerationManager(context.applicationContext).also { instance = it }
        }

        private fun workName(theater: String): String = "starwish-plan-" + theater.hashCode()
    }
}

internal class StarWishPlanGenerationWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        val theater = inputData.getString(StarWishPlanGenerationManager.KEY_THEATER).orEmpty().trim()
        val characterId = inputData.getString(StarWishPlanGenerationManager.KEY_CHARACTER_ID).orEmpty().trim()
        val bibleOnly = inputData.getBoolean(StarWishPlanGenerationManager.KEY_BIBLE_ONLY, false)
        val chapterCount = inputData.getInt(StarWishPlanGenerationManager.KEY_CHAPTER_COUNT, 0)
        if (theater.isBlank() || chapterCount <= 0) return Result.failure()

        val requestId = inputData.getString(StarWishPlanGenerationManager.KEY_REQUEST_ID).orEmpty()
        val manager = StarWishPlanGenerationManager.get(applicationContext)
        if (!manager.owns(theater, requestId)) return Result.success()
        StarWishStores.initialize(applicationContext)
        LuluAiServices.initialize(applicationContext)
        LuluRepositories.worldBook.initialize(applicationContext)
        manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, if (bibleOnly) "正在生成幕后规划" else "正在生成章节规划")

        return try {
            val store = StarWishStores.main
            val planSnapshot = store.state.value
            var expected = planSnapshot
            val selectedIds = planSnapshot.theaterWorldBookIds[theater].orEmpty()
            val worldBookContext = TheaterWorldBookContext.capture(selectedIds, LuluRepositories.worldBook.snapshot())
            fun saveProgress(action: () -> Unit) {
                check(!isStopped) { "规划已停止" }
                manager.commitIfCurrent(theater, requestId) {
                    worldBookContext.requireUnchanged(selectedIds, LuluRepositories.worldBook.snapshot())
                    store.updateTheaterIfUnchanged(theater, expected, action)
                    expected = store.state.value
                }
            }
            val guide = planSnapshot.theaterGuides[theater].orEmpty().trim()
                .ifBlank { StarWishRules.theaters.firstOrNull { it.title == theater }?.prompt.orEmpty().trim() }
            check(guide.isNotBlank()) { "总大纲不能为空" }
            val writtenChapters = planSnapshot.theaterChapters[theater].orEmpty()
            val existingPlans = planSnapshot.theaterPlans[theater].orEmpty().ifEmpty {
                starWishPlansFromLegacyGuide(guide)
            }
            val ledger = planSnapshot.theaterLedgers[theater]
            val theaterWorldBook = worldBookContext.promptText()
            val existingBible = planSnapshot.theaterBibles[theater]
            if (bibleOnly) {
                val bible = StarWishTheaterPlanningEngine.generateStoryBible(
                    characterId = characterId,
                    storyTitle = theater,
                    storyGuide = guide,
                    chapterCount = chapterCount,
                    writtenChapters = writtenChapters,
                    existingBible = existingBible,
                    ledger = ledger,
                    theaterWorldBook = theaterWorldBook,
                    onProgress = { partial ->
                        saveProgress { store.setBible(theater, partial) }
                        manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING,
                            "幕后规划 ${partial.fieldValues().values.count(String::isNotBlank)}/${theaterBibleFields.size} 栏，已填内容已保存")
                    },
                ).getOrThrow()
                saveProgress { store.setBible(theater, bible) }
                manager.mark(theater, requestId, StarWishTheaterTaskStatus.SUCCEEDED, "幕后规划已保存")
                return Result.success()
            }
            var bible = existingBible
            if (bible == null || !StarWishTheaterPlanningEngine.storyBibleCompleteEnough(bible)) {
                manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "缺少幕后规划，先自动生成再规划章节")
                val generatedBible = StarWishTheaterPlanningEngine.generateStoryBible(
                    characterId = characterId,
                    storyTitle = theater,
                    storyGuide = guide,
                    chapterCount = chapterCount,
                    writtenChapters = writtenChapters,
                    existingBible = existingBible,
                    ledger = ledger,
                    theaterWorldBook = theaterWorldBook,
                    onProgress = { partial ->
                        saveProgress { store.setBible(theater, partial) }
                    },
                ).getOrThrow()
                saveProgress { store.setBible(theater, generatedBible) }
                bible = generatedBible
                manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "幕后规划已保存，开始逐章规划")
            }

            val plans = StarWishTheaterPlanningEngine.generateChapterPlans(
                characterId = characterId,
                storyTitle = theater,
                storyGuide = guide,
                chapterCount = chapterCount,
                writtenChapters = writtenChapters,
                existingPlans = existingPlans,
                storyBible = bible,
                ledger = ledger,
                theaterWorldBook = theaterWorldBook,
                onProgress = { partialPlans ->
                    saveProgress { store.setStoryPlan(theater, guide, partialPlans) }
                    val done = partialPlans.count { it.outline.isNotBlank() && it.outline != "待规划" }
                    manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "逐章规划 $done/$chapterCount，已完成部分已保存")
                },
            ).getOrThrow()

            saveProgress { store.setStoryPlan(theater, guide, plans) }
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.SUCCEEDED, "$chapterCount 章章节规划已保存")
            Result.success()
        } catch (cancelled: CancellationException) {
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.QUEUED, "任务暂时中断，等待系统继续")
            throw cancelled
        } catch (error: Throwable) {
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.FAILED, error.message ?: if (bibleOnly) "幕后规划生成失败" else "章节规划生成失败")
            Result.failure()
        }
    }
}

internal class StarWishTheaterGenerationWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        val theater = inputData.getString(StarWishTheaterGenerationManager.KEY_THEATER).orEmpty().trim()
        val influence = inputData.getString(StarWishTheaterGenerationManager.KEY_INFLUENCE).orEmpty().trim()
        val repairChapterId = inputData.getString(StarWishTheaterGenerationManager.KEY_REPAIR_CHAPTER_ID).orEmpty()
        if (theater.isBlank()) return Result.failure()
        val requestId = inputData.getString(StarWishTheaterGenerationManager.KEY_REQUEST_ID).orEmpty()
        val manager = StarWishTheaterGenerationManager.get(applicationContext)
        if (!manager.owns(theater, requestId)) return Result.success()
        StarWishStores.initialize(applicationContext)
        val store = StarWishStores.main
        val snapshot = store.state.value
        val task = manager.tasks.value[theater]?.takeIf { it.requestId == requestId } ?: return Result.success()
        val requestedChapter = task.chapterNumber
        val chapters = snapshot.theaterChapters[theater].orEmpty()
        fun stale(): Result {
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.FAILED, "章节已修改或删除，旧任务已停止，请重新生成")
            return Result.failure()
        }
        if (requestId.isBlank() || requestedChapter < 1 || task.repairChapterId != repairChapterId) return stale()
        val target = chapters.getOrNull(requestedChapter - 1)
        // Check before rebuilding continuity or treating cleaned prose as a partial draft.
        // A manual edit keeps the old receipt, but no longer matches its result digest.
        if (target?.generationRequestId == requestId) {
            if (target.generationReceipt != target.version(requestId) ||
                (repairChapterId.isNotBlank() && target.id != repairChapterId)) return stale()
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.SUCCEEDED, "第 $requestedChapter 章已保存")
            return Result.success()
        }
        val repairChapter = if (repairChapterId.isNotBlank()) {
            if (target == null || requestedChapter != chapters.size || target.id != repairChapterId ||
                target.chapter != requestedChapter ||
                (task.repairSource.isNotBlank() && task.repairSource != target.version())) return stale()
            target
        } else {
            if (chapters.size + 1 != requestedChapter) return stale()
            null
        }
        LuluRepositories.worldBook.initialize(applicationContext)
        var expected = snapshot
        val selectedIds = snapshot.theaterWorldBookIds[theater].orEmpty()
        val worldBookContext = TheaterWorldBookContext.capture(selectedIds, LuluRepositories.worldBook.snapshot())
        fun saveProgress(action: () -> Unit) {
            check(!isStopped) { "续写已停止" }
            manager.commitIfCurrent(theater, requestId) {
                worldBookContext.requireUnchanged(selectedIds, LuluRepositories.worldBook.snapshot())
                store.updateTheaterIfUnchanged(theater, expected) {
                    action()
                    expected = store.state.value
                }
            }
        }
        val theaterWorldBook = worldBookContext.promptText()
        val chapterNumber = repairChapter?.chapter ?: chapters.size + 1
        manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING,
            if (repairChapter != null) "正在补全第 $chapterNumber 章已有正文" else "正在生成第 $chapterNumber 章；退出页面也会继续")
        return try {
            // WorkManager can enter a cold process without the Activity's gateway dependencies.
            LuluRepositories.initialize(applicationContext)
            LuluAiServices.initialize(applicationContext)
            val builtInSeed = StarWishRules.theaters.firstOrNull { it.title == theater }
            var guide = snapshot.theaterGuides[theater].orEmpty().trim()
                .ifBlank { builtInSeed?.prompt.orEmpty().trim() }
            var plans = snapshot.theaterPlans[theater].orEmpty().ifEmpty { starWishPlansFromLegacyGuide(guide) }
            if (snapshot.theaterGuides[theater].isNullOrBlank() && guide.isNotBlank()) {
                saveProgress { store.setStoryPlan(theater, guide, plans) }
            }

            if (chapters.isNotEmpty() && plans.isEmpty() && !hasFullStoryMap(guide)) {
                recoverStoryMap(theater, guide, chapters)?.takeIf(String::isNotBlank)?.let { recovered ->
                    guide = recovered
                    saveProgress { store.setStoryPlan(theater, guide, plans) }
                }
            }

            var ledger = snapshot.theaterLedgers[theater] ?: StarWishStoryLedger()
            // Evidence-only ledgers already contain the exact saved text; don't
            // spend another model call rebuilding them on the very next chapter.
            // Only truly out-of-date ledgers (e.g. after manual edits) need repair.
            if (chapters.isNotEmpty() && ledger.updatedThroughChapter != chapters.size) {
                ledger = rebuildLedger(theater, guide, plans, chapters, ledger)
                    ?: theaterLedgerFromEvidence(ledger, chapters)
                saveProgress { store.setLedger(theater, ledger) }
            }

            manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "正在准备本章规划与连续性")
            val bible = snapshot.theaterBibles[theater]
            check(bible != null && StarWishTheaterPlanningEngine.storyBibleCompleteEnough(bible)) { "请先到幕后规划页面生成幕后规划" }

            var currentPlan = plans.firstOrNull { it.number == chapterNumber }
            if ((currentPlan == null || currentPlan.outline.isBlank() || currentPlan.outline == "待规划") && guide.isNotBlank()) {
                val planTarget = chapterNumber
                val futurePlans = plans.filter { it.number > planTarget }
                val plannedThroughCurrent = StarWishTheaterPlanningEngine.generateChapterPlans(
                    characterId = ISOLATED_CHARACTER_ID,
                    storyTitle = theater,
                    storyGuide = guide,
                    chapterCount = planTarget,
                    writtenChapters = chapters,
                    existingPlans = plans,
                    storyBible = bible,
                    ledger = ledger,
                    theaterWorldBook = theaterWorldBook,
                    onProgress = { partialPlans ->
                        saveProgress { store.setStoryPlan(theater, guide, (partialPlans + futurePlans).sortedBy { it.number }) }
                    },
                ).getOrThrow()
                val generatedCurrent = plannedThroughCurrent?.firstOrNull { it.number == chapterNumber }
                if (generatedCurrent != null && plannedThroughCurrent != null) {
                    plans = (plannedThroughCurrent + futurePlans).sortedBy { it.number }
                    currentPlan = generatedCurrent
                    saveProgress { store.setStoryPlan(theater, guide, plans) }
                }
            }

            val recentChapters = chapters.takeLast(3).joinToString("\n\n") { chapter ->
                "${chapter.title}\n${chapter.content.takeLast(2_400)}"
            }
            val chapterFacts = buildString {
                appendLine("独立剧场故事：《$theater》")
                appendLine("故事地图：\n${guide.ifBlank { "尚未填写故事地图" }}")
                if (theaterWorldBook.isNotBlank()) {
                    appendLine("这本剧场选用的世界书（来自世界书 App，必须遵守）：\n$theaterWorldBook")
                }
                bible?.promptText()?.takeIf(String::isNotBlank)?.let {
                    appendLine("幕后创作规划（只采用适合本作品的栏目；空白项不必补充）：\n$it")
                }
                if (plans.isNotEmpty()) {
                    appendLine("本章附近的逐章规划（本章高光优先于其余支线）：")
                    plans.filter { it.number in (chapterNumber - 2).coerceAtLeast(1)..(chapterNumber + 4) }
                        .forEach { plan -> appendLine(TheaterCanonEvidence.planningText(plan)) }
                }
                if (currentPlan != null) {
                    appendLine("本章必须兑现的具体场面，而不是再安排别的追杀来替代：")
                    appendLine(TheaterCanonEvidence.planningText(currentPlan))
                }
                if (ledger.updatedThroughChapter > 0) appendLine("截至第${ledger.updatedThroughChapter}章的连续性档案：\n${ledger.promptText()}")
                val canonicalEvidence = TheaterCanonEvidence.index(chapters)
                if (canonicalEvidence.isNotBlank()) appendLine("较早正文仍有效的原文事实锚点（从已保存章节提取，禁止无解释推翻；后文如矛盾，不能把错句当新设定）：\n$canonicalEvidence")
                val overusedPhrases = TheaterProseRhythm.overusedIn(chapters)
                if (overusedPhrases.isNotEmpty()) {
                    appendLine("最近三章重复使用的套话：${overusedPhrases.joinToString("、")}。这是文风提醒而非事实禁令：请优先以具体动作、容貌与人物主观感受替代反复套词。")
                }
                if (recentChapters.isNotBlank()) appendLine("最近章节原文：\n$recentChapters")
                chapters.lastOrNull()?.content?.takeLast(1_500)?.let { appendLine("上一章结尾连续性锚点：\n$it") }
                if (influence.isNotBlank()) appendLine("用户对本章的最高优先级要求：$influence")
            }
            val chapterInstruction = """
                写出第 $chapterNumber 章完整的中文小剧场正文，只输出正文。故事地图里的每章建议字数仅供参考，优先写完本章应有的场景、动作、细腻描写和情绪，不要因为固定字数提前收尾，也不要无谓灌水。
                这是独立的小剧场，不能引用未提供的真实聊天、用户资料、角色记忆或未被本书选用的世界书；明确选用的世界书规则必须遵守。
                第一优先级是用户原始创作要求以及由此形成的核心看点。用户若想体验无敌爽感、打脸、臣服，就在具体场面里充分兑现；若想看三四章的暧昧张力、纯情绪或无主线体验，就围绕这一体验细致展开，不强制添加成长、虐恋、幕后阴谋、反派、感情线或长篇支线。
                幕后规划的栏目是可选手段：只执行真正存在且符合核心体验的内容，没写的明暗线、伏笔和关系线不需要临时补充。角色行动和事件必须自然、合乎已写事实，但不要求每章推进两条线。
                新章紧接上章已发生内容，禁止重演既有动作、对白或发现。正文确认的生死、身份、关系、伤势、物品、地点和已知信息不可无解释推翻；最新选用世界书高于旧的未发生规划。
                根据所需文风使用环境、五感、神态、动作、心理、对白停顿和潜台词营造体验，避免流水账和抽象总结。非收束章节可留下自然承接，短篇的收束章要尽情兑现看点并允许完整结束，不能强行设续集悬念。
                不要用“长得俊美”“眼底冷光”“野狗一般”“像一柄刀”之类反复套用的泛词替代人物魅力。把视觉档案里稳定的容貌、身形、发肤、声音与动作特征有选择地融进视角：让角色对彼此的具体细节产生观察和反应；不能无凭空改换容貌、性别或身体状态。
                优先完成本章的 spotlight 与 sceneBeats：将人物的欲望、靠近/退开、对话、沉默、触碰或对抗写成有升级有回报的场面；场面应持续到情绪真正兑现，而非一句“二人关系升温”后立刻切回追杀/阴谋。关系驱动作品要展示双方各自的意志，不因为契约、身份或设定就省略自主选择。
                但不能给纯冒险、悬疑或无关系线作品擅自添加恋爱。若本章只需要一场漂亮的近距离互动，那就集中篇幅写这一场；如果是战斗/调查，则把高潮写实、写透，不套固定剧情模板。
                写作时自行核对较早正文事实锚点及时间前后：三年前与三日前、已经失语的人重新开口、已经化为灰烬的物品突然出现，都必须有明确的正文原因或修复过程。不能靠一句“修仙世界可能治好”替缺失情节补锅。
                全章确实写完时，最后单独输出固定标记【本章正文结束】，程序会自动隐藏；在写完整个本章前绝不能输出这个标记。不要为了省 token 只写半章，不要省略关键场面。
                不输出提纲、作者解释、标题或系统提示（上述结尾标记除外）。
            """.trimIndent()

            manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "正在写第 $chapterNumber 章正文")
            val connection = ScopedModelSelections.resolveConnection(ScopedModelSelections.THEATER)
            // Only actual prompt inputs, selected rule identities and the full repair source.
            // No request id, timestamps, unrelated books or unused distant plans.
            val draftFingerprint = theaterDigest(
                "theater-draft-v2", theater, chapterNumber.toString(), chapterFacts, chapterInstruction,
                repairChapter?.version().orEmpty(), influence, currentPlan?.outline.orEmpty(),
                *worldBookContext.rules.flatMap { listOf(it.id, it.title, it.content) }.toTypedArray(),
            )
            val savedDraft = store.readDraft(theater, draftFingerprint)
            fun checkpointDraft(text: String) {
                manager.commitIfCurrent(theater, requestId) {
                    worldBookContext.requireUnchanged(selectedIds, LuluRepositories.worldBook.snapshot())
                    store.saveDraft(theater, draftFingerprint, text, expected)
                }
            }

            var rawChapter = savedDraft.ifBlank { repairChapter?.content.orEmpty() }
            var lastFinishReason: String? = null
            if (rawChapter.isBlank()) {
                var lastGenerationError: Throwable? = null
                for (attempt in 1..2) {
                    val result = LuluAiServices.gateway.generate(
                        characterId = ISOLATED_CHARACTER_ID,
                        facts = chapterFacts,
                        instruction = chapterInstruction,
                        source = "剧场",
                        title = "$theater · 第${chapterNumber}章",
                        // Let the selected provider/model decide its natural output size.
                        // No app-imposed 4,600-token cap on long-form prose.
                        maxTokens = null,
                        connectionOverride = connection,
                        contextMode = CompanionContextMode.Isolated,
                        readTimeoutMillis = 540_000,
                    )
                    result.onSuccess { generated ->
                        rawChapter = generated.text.trim()
                        lastFinishReason = generated.finishReason
                    }
                    result.onFailure { error -> lastGenerationError = error }
                    if (rawChapter.isNotBlank()) break
                    val retryableEmpty = lastGenerationError?.message?.contains("没有返回可读取", ignoreCase = true) == true ||
                        lastGenerationError?.message?.contains("空章节", ignoreCase = true) == true
                    if (!retryableEmpty) break
                }
                if (rawChapter.isBlank()) throw lastGenerationError ?: IllegalStateException("模型没有返回章节正文")
                checkpointDraft(rawChapter)
            } else {
                manager.mark(theater, requestId, StarWishTheaterTaskStatus.RUNNING, "找到未完成的第 $chapterNumber 章草稿，正在从断点接着写")
            }

            var continuationCount = 0
            while (!TheaterChapterCompletion.isFinished(rawChapter, lastFinishReason)) {
                coroutineContext.ensureActive()
                check(!isStopped) { "续写已停止" }
                if (continuationCount >= TheaterChapterCompletion.MAX_CONTINUATIONS) {
                    error("第 $chapterNumber 章尚未完整结束，已保留草稿；重新点击生成会从断点继续，而不会覆盖成半章。")
                }
                continuationCount += 1
                val cutOff = TheaterChapterCompletion.cutOffByTokens(lastFinishReason)
                manager.mark(
                    theater, requestId, StarWishTheaterTaskStatus.RUNNING,
                    "第 $chapterNumber 章正在自动补全（第 $continuationCount 次）" +
                        if (cutOff) " · 服务商单次输出已达上限" else " · 结尾尚未确认",
                )
                val continuationFacts = buildString {
                    appendLine("作品：《$theater》，仍是第 $chapterNumber 章，不要开始下一章。")
                    appendLine("本章故事核心及用户创作要求：\n$guide")
                    if (theaterWorldBook.isNotBlank()) appendLine("本书已选世界书：\n$theaterWorldBook")
                    if (currentPlan != null) appendLine("本章原定执行规划：\n${currentPlan.outline}")
                    if (influence.isNotBlank()) appendLine("用户对本章的要求：$influence")
                    appendLine("本章已经写出的最后一段（这是正文，不许重复，必须接着最后一个字写）：")
                    appendLine(TheaterChapterCompletion.clean(rawChapter).takeLast(3_600))
                }
                val continuation = LuluAiServices.gateway.generate(
                    characterId = ISOLATED_CHARACTER_ID,
                    facts = continuationFacts,
                    instruction = """
                        你在补完同一章因输出长度限制而中断的小说正文，不是写新章。
                        从给出的【本章已经写出的最后一段】末尾准确继续，不能重复已写内容、重讲前情、重新开头、总结剧情、打印“续写”标题或另起全新情节。
                        如果上一段断在逗号或半句话，优先补全这一句话，然后自然完成本章原本应该有的场景和情绪。不要为了赶快停止而草草收尾，也不能越界写到下一章。
                        本章真正结束后，在末尾单独输出【本章正文结束】。该标记会自动隐藏。只输出续写正文及最终标记。
                    """.trimIndent(),
                    source = "剧场",
                    title = "$theater · 第${chapterNumber}章自动补全 $continuationCount",
                    // Continuations also must not inherit an arbitrary 3,600-token ceiling.
                    maxTokens = null,
                    connectionOverride = connection,
                    contextMode = CompanionContextMode.Isolated,
                    readTimeoutMillis = 540_000,
                ).getOrThrow()
                check(continuation.text.isNotBlank()) { "模型补全没有返回新正文，已保留原草稿" }
                val combined = TheaterChapterCompletion.append(rawChapter, continuation.text)
                check(combined != rawChapter) { "模型重复了已有正文，没有补全；草稿已保留" }
                rawChapter = combined
                lastFinishReason = continuation.finishReason
                checkpointDraft(rawChapter)
            }
            val reply = TheaterChapterCompletion.clean(rawChapter)
            check(reply.isNotBlank()) { "生成正文为空，草稿已保留" }

            val chapter = repairChapter?.copy(content = reply) ?: StarWishTheaterChapter(
                theater = theater,
                chapter = chapterNumber,
                title = currentPlan?.title?.trim().orEmpty().ifBlank { "第 $chapterNumber 章" },
                content = reply,
                userInfluence = influence,
            )
            coroutineContext.ensureActive()
            val result = chapter.copy(generationRequestId = requestId, generationReceipt = chapter.version(requestId))
            // A repair still has the same number. Include its new prose even when
            // the old ledger already reached that number.
            val previous = if (repairChapter == null) ledger else ledger.copy(updatedThroughChapter = chapterNumber - 1)
            val evidence = theaterLedgerFromEvidence(previous, listOf(result))
            saveProgress {
                store.commitGeneratedChapter(result, expected, repairChapter, evidence, draftFingerprint)
            }
            // Preserve the existing cadence. Re-entry skips both paid steps:
            // any interruption already has valid, locally committed evidence.
            val updateContinuityNow = repairChapter != null || chapterNumber % 2 == 0
            val updated = if (updateContinuityNow) updateLedger(theater, guide, plans, ledger, result) else null
            coroutineContext.ensureActive()
            if (updated != null) saveProgress { store.setLedger(theater, updated) }
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.SUCCEEDED,
                if (repairChapter != null) "第 $chapterNumber 章已补全并保存"
                else if (updated == null || updated.evidenceOnly) "第 $chapterNumber 章已生成；正文证据已保存"
                else "第 $chapterNumber 章已生成")
            Result.success()
        } catch (cancelled: CancellationException) {
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.QUEUED, "任务暂时中断，等待系统继续")
            throw cancelled
        } catch (error: Throwable) {
            manager.mark(theater, requestId, StarWishTheaterTaskStatus.FAILED, error.message ?: "章节生成失败")
            Result.failure()
        }
    }

    private fun hasFullStoryMap(guide: String): Boolean {
        if (guide.isBlank()) return false
        val newMarkers = listOf("【故事核心】", "【核心看点】", "【世界前提】", "【关系底色】")
        if (newMarkers.count(guide::contains) >= 2) return true
        val legacyMarkers = listOf("【故事总纲】", "【关系主线】", "【明线】", "【暗线】", "【伏笔系统】")
        return legacyMarkers.count(guide::contains) >= 3
    }

    private suspend fun recoverStoryMap(
        theater: String,
        currentGuide: String,
        chapters: List<StarWishTheaterChapter>,
    ): String? = runCatching {
        val seedPrompt = (
            StarWishCustomTheaterLibrary.get(applicationContext).all() + StarWishRules.theaters
        ).firstOrNull { it.title == theater }?.prompt.orEmpty()
        val evidence = chapters.takeLast(4).joinToString("\n\n") { chapter ->
            "第${chapter.chapter}章 ${chapter.title}\n${chapter.content.takeLast(2_800)}"
        }
        LuluAiServices.gateway.generate(
            characterId = ISOLATED_CHARACTER_ID,
            facts = buildString {
                appendLine("独立剧场故事：《$theater》")
                if (currentGuide.isNotBlank()) appendLine("旧总地图/残留设定：\n$currentGuide")
                if (seedPrompt.isNotBlank() && seedPrompt != currentGuide) appendLine("故事最初设定：\n$seedPrompt")
                if (evidence.isNotBlank()) appendLine("已经真实写出的章节证据：\n$evidence")
            },
            instruction = """
                为这部已经开始写作的小说补回一份简洁“故事地图”。已写正文是最高事实，不得改写、否定或让人物倒退。
                故事地图只负责用户原始创作意图和核心体验；是否需要人物卡、主线、伏笔和细纲由故事类型决定，幕后规划不得强制添加。
                优先整理：【故事核心】【核心看点】【世界前提】【基调与文风】；有必要时再写关系底色和钩子，不要编造。
                对尚未揭晓的部分只做最保守的补全，不要凭空换题材、换人物关系或推翻前文。只输出故事地图正文，不要解释。
            """.trimIndent(),
            source = "剧场",
            title = "$theater · 补回故事总地图",
            maxTokens = 3_400,
            connectionOverride = ScopedModelSelections.resolveConnection(ScopedModelSelections.THEATER),
            contextMode = CompanionContextMode.Isolated,
            readTimeoutMillis = 240_000,
        ).getOrThrow().text.trim().takeIf(String::isNotBlank)
    }.getOrNull()

    private suspend fun updateLedger(
        theater: String,
        guide: String,
        plans: List<StarWishChapterPlan>,
        previous: StarWishStoryLedger,
        chapter: StarWishTheaterChapter,
    ): StarWishStoryLedger? = runCatching {
        val raw = LuluAiServices.gateway.generate(
            characterId = ISOLATED_CHARACTER_ID,
            facts = buildString {
                appendLine("小说：《$theater》；刚完成第${chapter.chapter}章。")
                appendLine("总地图：\n$guide")
                if (plans.isNotEmpty()) appendLine("后续规划：\n${plans.filter { it.number > chapter.chapter }.joinToString("\n") { "第${it.number}章 ${it.title}：${it.outline}" }}")
                if (previous.updatedThroughChapter > 0) appendLine("旧连续性档案：\n${previous.promptText()}")
                appendLine("新章节正文：\n${chapter.content}")
            },
            instruction = """
                更新这部独立小说的连续性档案。只记录正文已经确认的事实，不得猜测，不得引用任何聊天或角色资料。
                只输出一个JSON对象，不要Markdown：
                {"summary":"截至本章已经发生的内容","characters":"实际出现的人物状态","worldState":"当前时间地点和确立的规则","relationships":"正文确实发生的关系变化","openThreads":"仅正文确立且尚未解决的线索","foreshadows":"仅已出现的伏笔","keyItems":"正文真实出现的关键物品","hardFacts":"正文已确认且不可无解释违背的事实","chronology":"以第1章为第0天，列出已发生事件的相对日序，严格区分三年前与三日前等旧事","physicalStates":"关键人物伤势、器官缺损、死亡或治愈，写状态及确认章节","itemTransitions":"道具获得、使用、损坏、销毁、易主及确认章节","updatedThroughChapter":${chapter.chapter}}
                chronology 按事件在故事中真实发生的时间记录：古代旧案的“三年前”不能被误写成主线行动发生于三年前；记录相对日序与昼夜，不清楚时写“待定”而不是瞎算。physicalStates 与 itemTransitions 只允许经明确正文证据变更，已拔的舌头不可突然恢复说话，已燃尽的道具不可无因重现。
                hardFacts 必须继承旧档案中仍成立的硬事实，只有新正文写明具体恢复或转变的经过才能更新；遇到新旧矛盾时保留早先的明确状态，并在摘要标记“疑似矛盾”，不允许偷偷把错误变成新设定。
                若作品本来没有主线、感情变化、暗线或伏笔，对应字段留空，绝不可因模板而虚构；只保存正文证据和后续真正需要的状态，整份控制在3000字以内。
            """.trimIndent(),
            source = "剧场",
            title = "$theater · 连续性档案",
            maxTokens = 3_200,
            connectionOverride = ScopedModelSelections.resolveConnection(ScopedModelSelections.THEATER),
            contextMode = CompanionContextMode.Isolated,
            readTimeoutMillis = 180_000,
        ).getOrThrow().text
        parseTheaterLedger(raw, chapter.chapter, previous)
    }.getOrElse { if (it is CancellationException) throw it else null }

    private suspend fun rebuildLedger(
        theater: String,
        guide: String,
        plans: List<StarWishChapterPlan>,
        chapters: List<StarWishTheaterChapter>,
        previous: StarWishStoryLedger,
    ): StarWishStoryLedger? = runCatching {
        val selected = (chapters.take(3) + chapters.takeLast(12)).distinctBy { it.id }
        val raw = LuluAiServices.gateway.generate(
            characterId = ISOLATED_CHARACTER_ID,
            facts = buildString {
                appendLine("独立小说：《$theater》；当前保留到第${chapters.size}章。")
                appendLine("故事总地图：\n$guide")
                if (plans.isNotEmpty()) {
                    val relevantPlans = (plans.take(3) + plans.filter { it.number in (chapters.size - 2).coerceAtLeast(1)..(chapters.size + 8) }).distinctBy { it.id }
                    appendLine("相关逐章规划：\n${relevantPlans.joinToString("\n") { "第${it.number}章 ${it.title}：${it.outline}" }}")
                }
                if (previous.hardFacts.isNotBlank()) appendLine("此前已整理的硬事实（更晚正文可明确修正）：${previous.hardFacts}")
                appendLine("保留章节摘录：")
                selected.forEach { chapter -> appendLine("\n${chapter.title}\n${chapter.content.take(1_800)}\n【本章结尾】\n${chapter.content.takeLast(1_800)}") }
            },
            instruction = """
                重新建立这部小说截至当前章节的连续性档案。故事地图与逐章规划只是未来意图，不能把尚未发生的规划当作事实；已保存正文才是事实证据。只能依据提供的故事内容，不得调用聊天、角色资料或其他世界信息。
                只输出JSON：{"summary":"","characters":"","worldState":"","relationships":"","openThreads":"","foreshadows":"","keyItems":"","hardFacts":"","chronology":"","physicalStates":"","itemTransitions":"","updatedThroughChapter":${chapters.size}}
                重点保留正文确认的人物、地点、状态、关系和关键物品；未完明暗线与伏笔只在作品实际存在时记录，不允许凭空补全。hardFacts 专门整理生死、身份、关系及不可逆事件。chronology 要以第一章为第0天建立内部时间轴，区分遥远往事与近几天；physicalStates 跟踪伤势/器官缺损/治愈；itemTransitions 跟踪物品取得/消耗/销毁，注明来源章节。后文不同说法不能无解释覆盖前面已确认的事实。整份控制在3000字以内。
            """.trimIndent(),
            source = "剧场",
            title = "$theater · 重建连续性档案",
            maxTokens = 3_200,
            connectionOverride = ScopedModelSelections.resolveConnection(ScopedModelSelections.THEATER),
            contextMode = CompanionContextMode.Isolated,
            readTimeoutMillis = 180_000,
        ).getOrThrow().text
        parseTheaterLedger(raw, chapters.size, previous)
    }.getOrElse { if (it is CancellationException) throw it else null }

    private companion object {
        const val ISOLATED_CHARACTER_ID = "__starwish_theater_isolated__"
    }
}

internal fun StarWishStoryLedger.promptText(): String = buildString {
    if (chronology.isNotBlank()) appendLine("【固定时间轴；后续不可随意挪动】$chronology")
    if (physicalStates.isNotBlank()) appendLine("【身体/伤势状态；变化须有正文证据】$physicalStates")
    if (itemTransitions.isNotBlank()) appendLine("【物品取得/销毁/归属；不可凭空重现】$itemTransitions")
    if (hardFacts.isNotBlank()) appendLine("【不可无解释推翻的硬事实】$hardFacts")
    if (summary.isNotBlank()) appendLine("剧情摘要：$summary")
    if (characters.isNotBlank()) appendLine("人物状态：$characters")
    if (worldState.isNotBlank()) appendLine("世界状态：$worldState")
    if (relationships.isNotBlank()) appendLine("关系变化：$relationships")
    if (openThreads.isNotBlank()) appendLine("未完线索：$openThreads")
    if (foreshadows.isNotBlank()) appendLine("伏笔：$foreshadows")
    if (keyItems.isNotBlank()) appendLine("关键物品：$keyItems")
    if (hardFacts.isNotBlank()) appendLine("硬事实（绝对不能无解释违背）：$hardFacts")
}.trim()
