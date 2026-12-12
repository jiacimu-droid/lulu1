package com.jiacimu.lulu.study

import android.content.Context
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import com.jiacimu.lulu.data.MemoryTestEnvironment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

/** Real worker, disk and isolated mode; the only provider is a local synthetic HTTP fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class TheaterChapterRecoveryTest {
    private val book = "回声：试写"
    private val guide = "【故事核心】归途\n【世界前提】河岸"
    private lateinit var app: Context
    private val store get() = StarWishStores.main
    private val disk get() = File(app.filesDir, "starwish/state_v2.json")
    private val drafts get() = app.getSharedPreferences("lulu_theater_chapter_drafts_v1", Context.MODE_PRIVATE)
    private val chapters get() = store.state.value.theaterChapters[book].orEmpty()
    private val ledger get() = store.state.value.theaterLedgers[book]
    private val server = MockWebServer()
    @Volatile private var response: (String) -> String = { "结尾。【本章正文结束】" }

    private fun discardProcessState() {
        StarWishStores::class.java.getDeclaredField("storeInternal").apply { isAccessible = true }.set(null, null)
        StarWishTheaterGenerationManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    @Before fun prepare() {
        app = RuntimeEnvironment.getApplication()
        discardProcessState()
        MemoryTestEnvironment.release()
        StarWishStores.initialize(app)
        LuluRepositories.initialize(app)
        LuluAiServices.initialize(app)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val text = response(request.body.clone().readUtf8())
                val choice = JSONObject().put("message", JSONObject().put("content", text)).put("finish_reason", "stop")
                return MockResponse().setHeader("Content-Type", "application/json")
                    .setBody(JSONObject().put("choices", JSONArray().put(choice)).toString())
            }
        }
        server.start()
        val connections = LuluAiServices.connectionStore
        val config = connections.saveConfiguration(null, "剧场合成测试", server.url("/").toString(), "test")
        ScopedModelSelections.select(ScopedModelSelections.THEATER, connections.addArchive(config.id, "test").id)
        store.setBible(book, StarWishStoryBible(overview = "两个人去渡口"))
        plan("进城")
    }

    @After fun close() {
        server.shutdown()
        discardProcessState()
        MemoryTestEnvironment.release()
    }

    private fun plan(first: String, distant: String = "远行") {
        store.setStoryPlan(book, guide, (1..6).map {
            val title = when (it) { 1 -> first; 6 -> distant; else -> "过场" }
            StarWishChapterPlan(number = it, title = title, outline = "两人$title")
        })
    }

    /** Simulate Android redelivering the same WorkRequest after process loss, not a new click. */
    private suspend fun runChapter(id: String, repairId: String = "", source: String = ""): StarWishTheaterTask {
        val task = JSONObject().put("theater", book).put("chapter", 1).put("status", "RUNNING")
            .put("requestId", id).put("repairChapterId", repairId).put("repairSource", source)
        app.getSharedPreferences("lulu_star_wish_theater_tasks", Context.MODE_PRIVATE)
            .edit().putString("tasks_v1", JSONArray().put(task).toString()).commit()
        discardProcessState()
        val direct = Executor { it.run() }
        val data = Data.Builder().putString("theater", book).putString("request_id", id)
            .putString("repair_chapter_id", repairId).build()
        val parameters = WorkerParameters(
            UUID.randomUUID(), data, emptyList(), WorkerParameters.RuntimeExtras(), 0, 0, direct, Dispatchers.IO,
            WorkManagerTaskExecutor(direct), object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? = null
            }, ProgressUpdater { _, _, _ -> error("unexpected progress") }, ForegroundUpdater { _, _, _ -> error("unexpected foreground") },
        )
        StarWishTheaterGenerationWorker(app, parameters).doWork()
        return StarWishTheaterGenerationManager.get(app).tasks.value.getValue(book)
    }

    private fun seedRepair() {
        store.addChapter(StarWishTheaterChapter("chapter-1", book, 1, "进城", "半章。", ""))
        store.setLedger(book, StarWishStoryLedger(summary = "半章。", updatedThroughChapter = 1))
        response = { if (it.contains("更新这部独立小说")) """{"summary":"新档案"}""" else "新结局。【本章正文结束】" }
    }

    @Test fun changedOutlineCannotPublishAnOldCompleteCheckpointUnderTheNewTitle() = runBlocking {
        response = { plan("不进城"); "两人进城。【本章正文结束】" }
        val failed = runChapter("first")
        assertEquals(failed.message, StarWishTheaterTaskStatus.FAILED, failed.status)
        assertTrue(chapters.isEmpty())
        assertTrue(drafts.all.values.any { "两人进城" in it.toString() })
        response = { "两人不进城。【本章正文结束】" }
        val next = runChapter("next")
        assertEquals(next.message, StarWishTheaterTaskStatus.SUCCEEDED, next.status)
        assertEquals("不进城", chapters.single().title)
        assertEquals("两人不进城。", chapters.single().content)
        assertEquals(2, server.requestCount)
        assertTrue(drafts.all.values.any { "两人进城" in it.toString() })
        store.deleteTheater(book)
        assertFalse(drafts.all.values.any { "两人进城" in it.toString() })
    }

    @Test fun samePromptReusesDraftDespiteNewRequestDifferentBookAndDistantPlan() = runBlocking {
        response = { plan("不同"); "两人进城。【本章正文结束】" }
        assertEquals(StarWishTheaterTaskStatus.FAILED, runChapter("first").status)
        plan("进城", "结局调整")
        store.setGuide("另一本", "改变")
        val task = runChapter("retry")
        assertEquals(task.message, StarWishTheaterTaskStatus.SUCCEEDED, task.status)
        assertEquals("两人进城。", chapters.single().content)
        assertEquals(1, server.requestCount)
    }

    @Test fun replayAfterLedgerSaveDoesNotAppendOrRequestAgain() = runBlocking {
        seedRepair()
        val first = runChapter("repair", "chapter-1")
        assertEquals(first.message, StarWishTheaterTaskStatus.SUCCEEDED, first.status)
        assertEquals(2, server.requestCount)
        val saved = chapters.single()
        assertEquals("新档案", ledger?.summary)
        val replay = runChapter("repair", "chapter-1")
        assertEquals(replay.message, StarWishTheaterTaskStatus.SUCCEEDED, replay.status)
        assertEquals(saved, chapters.single())
        assertEquals(2, server.requestCount)
    }

    @Test fun interruptionBeforeLedgerReplyKeepsRepairedProseAndEvidenceWithoutExtraRequests() = runBlocking {
        seedRepair()
        var committed = ""
        response = {
            if ("更新这部独立小说" in it) {
                committed = disk.readText()
                """{"summary":"新档案"}"""
            } else "新结局。【本章正文结束】"
        }
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("repair", "chapter-1").status)
        assertTrue(committed.contains("新结局"))
        disk.writeText(committed) // restore exactly the file durable when the auxiliary request started
        val replay = runChapter("repair", "chapter-1")
        assertEquals(replay.message, StarWishTheaterTaskStatus.SUCCEEDED, replay.status)
        assertEquals(2, server.requestCount)
        assertEquals("半章。\n\n新结局。", chapters.single().content)
        assertTrue(ledger?.evidenceOnly == true)
        assertTrue(ledger?.summary.orEmpty().contains("新结局"))
    }

    @Test fun manualEditDoesNotLetRedeliveryRewrite() = runBlocking {
        seedRepair()
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("repair", "chapter-1").status)
        store.updateChapter(book, "chapter-1", "手动", "手改的结局。")
        assertEquals(StarWishTheaterTaskStatus.FAILED, runChapter("repair", "chapter-1").status)
        assertEquals("手改的结局。", chapters.single().content)
        assertNull(ledger)
        assertEquals(2, server.requestCount)
    }

    @Test fun coldWorkerCanUseTheExistingModelWithoutOpeningAnActivity() = runBlocking {
        MemoryTestEnvironment.release()
        val result = runChapter("cold")
        assertEquals(result.message, StarWishTheaterTaskStatus.SUCCEEDED, result.status)
        assertEquals("结尾。", chapters.single().content)
        assertEquals(1, server.requestCount)
    }

    @Test fun removedTargetStopsRatherThanLeavingAnActiveTask() = runBlocking {
        assertEquals(StarWishTheaterTaskStatus.FAILED, runChapter("obsolete", "gone").status)
        assertEquals(0, server.requestCount)
    }

    @Test fun anExplicitNewRepairOfTheSameChapterMayStillAppend() = runBlocking {
        seedRepair()
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("repair", "chapter-1").status)
        response = { if ("更新这部独立小说" in it) """{"summary":"番外"}""" else "又过了一天。【本章正文结束】" }
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("new-click", "chapter-1").status)
        assertTrue(chapters.single().content.endsWith("又过了一天。"))
        assertEquals(4, server.requestCount)
    }

    @Test fun legacyDraftIsNotTrustedOrErasedAndDeletionOnlyPurgesOneBook() = runBlocking {
        val old = JSONObject().put("fingerprint", "old-key").put("text", "上个版本原始稿。").toString()
        drafts.edit().putString("chapter:$book", old).putString("chapter:$book:另一本", old).commit()
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("new").status)
        assertEquals("结尾。", chapters.single().content)
        assertEquals(old, drafts.getString("chapter:$book", null))
        store.deleteChaptersFrom(book, 1)
        assertFalse(drafts.contains("chapter:$book"))
        assertEquals(old, drafts.getString("chapter:$book:另一本", null))
    }

    @Test fun aLedgerChangedInFlightCannotBeOverwrittenOrReuseItsOldDraft() = runBlocking {
        seedRepair()
        response = {
            store.setLedger(book, StarWishStoryLedger(summary = "车已离站。", updatedThroughChapter = 1))
            "两人登车。【本章正文结束】"
        }
        assertEquals(StarWishTheaterTaskStatus.FAILED, runChapter("stale", "chapter-1").status)
        assertEquals("半章。", chapters.single().content)
        assertEquals("车已离站。", ledger?.summary)
        response = { if ("更新这部独立小说" in it) """{"summary":"新档案"}""" else "两人步行。【本章正文结束】" }
        assertEquals(StarWishTheaterTaskStatus.SUCCEEDED, runChapter("fresh", "chapter-1").status)
        assertTrue(chapters.single().content.endsWith("两人步行。"))
        assertEquals(3, server.requestCount)
    }

    @Test fun sourceEditedWhileQueuedIsNotExtendedByTheOldWork() = runBlocking {
        seedRepair()
        store.updateChapter(book, "chapter-1", "手改", "保留我。")
        val task = runChapter("queued", "chapter-1", source = "different-source-version")
        assertEquals(StarWishTheaterTaskStatus.FAILED, task.status)
        assertEquals("保留我。", chapters.single().content)
        assertEquals(0, server.requestCount)
    }
}
