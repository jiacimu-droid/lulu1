package com.jiacimu.lulu.data

import android.app.AlarmManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.jiacimu.lulu.MigrationActivity
import com.jiacimu.lulu.study.PomodoroCompanionSessions
import com.jiacimu.lulu.system.CommitmentAlarmWorker
import com.jiacimu.lulu.system.LuluAlarmSystem
import com.jiacimu.lulu.system.LuluBootReceiver
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

/** A real validated synthetic ZIP, stopped after parking one old preference. */
internal class BlockedRestore(private val app: Context, private val prepare: (File) -> Unit = {}) {
    private val staging = LuluDataBackup.stagingDir(app)
    private val target = "shared_prefs/obstructed.xml"
    private val prior = File(staging, "sidecars-v1/old/$target")
    private val undo = File(staging, "sidecars-v1/installing")
    private val obstacle = File(app.applicationInfo.dataDir, target)
    val pending = File(staging, LuluDataBackup.STAGING_ZIP_NAME)
    val applied = File(app.applicationInfo.dataDir, "restore-sample")
    val source = sample("original")

    fun sample(value: String): ByteArray {
        val root = File(app.cacheDir, "synthetic-$value").apply { mkdirs() }
        File(root, "restore-sample").writeText(value)
        prepare(root)
        return ByteArrayOutputStream().also { LuluDataBackup.exportZip(root, it) }.toByteArray()
    }

    fun interrupt() {
        LuluDataBackup.stageForRestore(app, source.inputStream())
        assertFalse(LuluDataBackup.switchUnresolved(app))
        prior.apply { parentFile!!.mkdirs(); writeText("parked") }
        obstacle.apply { mkdirs(); File(this, "sentinel").writeText("untouched") }
        DataOutputStream(undo.outputStream()).use { data ->
            data.writeInt(1)
            data.writeUTF(target)
            data.writeBoolean(true)
        }
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Failed)
        assertTrue(LuluDataBackup.readRestoreResult(app)!!.startsWith("失败"))
        assertTrue(LuluDataBackup.hasPendingRestore(app) && LuluDataBackup.switchUnresolved(app))
        assertFalse(applied.exists())
    }

    fun unblock() {
        assertArrayEquals(source, pending.readBytes())
        assertEquals("parked", prior.readText())
        assertTrue(obstacle.renameTo(File(app.cacheDir, "preserved-obstacle")))
        assertEquals("untouched", File(app.cacheDir, "preserved-obstacle/sentinel").readText())
    }

    fun recover() {
        unblock()
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Applied)
        assertEquals("parked", obstacle.readText())
        assertEquals("original", applied.readText())
        assertFalse(LuluDataBackup.hasPendingRestore(app) || LuluDataBackup.switchUnresolved(app))
        applied.writeText("later")
        assertEquals(LuluDataBackup.RestoreOutcome.None, LuluDataBackup.applyPendingRestoreIfNeeded(app))
        assertEquals("later", applied.readText())
    }

    fun parameters(): WorkerParameters {
        val direct = Executor { it.run() }
        val data = Data.Builder().putString("alarm_id", "alarm").build()
        return WorkerParameters(
            UUID.randomUUID(), data, emptyList(), WorkerParameters.RuntimeExtras(), 0, 0, direct, Dispatchers.IO,
            WorkManagerTaskExecutor(direct), object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String,
                    workerParameters: WorkerParameters): ListenableWorker? = null
            }, ProgressUpdater { _, _, _ -> error("unexpected progress") },
            ForegroundUpdater { _, _, _ -> error("unexpected foreground") },
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class LuluRestoreBoundaryTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val chat = "lulu_chat_store"

    @Test fun blockedImportCannotBeReplacedAndRunsOnlyOnceOnRetry() {
        val restore = BlockedRestore(app)
        restore.interrupt()
        val error = runCatching { LuluDataBackup.stageForRestore(app, restore.sample("other").inputStream()) }.exceptionOrNull()
        assertTrue(error is LuluDataBackup.SwitchPending)
        restore.recover()
    }

    @Test fun losingTheMarkerAllowsRollbackOnlyNotANewImport() {
        val restore = BlockedRestore(app)
        restore.interrupt()
        val flag = File(LuluDataBackup.stagingDir(app), LuluDataBackup.PENDING_FLAG_NAME)
        assertTrue(flag.renameTo(File(app.cacheDir, "misplaced-marker")))
        restore.unblock()
        assertTrue(LuluDataBackup.applyPendingRestoreIfNeeded(app) is LuluDataBackup.RestoreOutcome.Failed)
        assertFalse(LuluDataBackup.switchUnresolved(app))
        assertFalse(restore.applied.exists())
        assertArrayEquals(restore.source, restore.pending.readBytes())
    }

    private fun launchBlocked(): Boolean {
        val controller = Robolectric.buildActivity(MigrationActivity::class.java).create()
        try {
            return MigrationActivity::class.java.getDeclaredField("startupBlocked")
                .apply { isAccessible = true }.getBoolean(controller.get())
        } finally {
            controller.destroy()
        }
    }

    @Test fun startupRetryStaysBeforePreferencesAndConsentWithoutRegisteringACrash() {
        val restore = BlockedRestore(app)
        val diagnostic = File(app.applicationInfo.dataDir, "shared_prefs/lulu_startup_failure_diagnostic.xml")
        restore.interrupt()
        assertTrue(launchBlocked())
        assertTrue(launchBlocked())
        assertFalse(diagnostic.exists())
        restore.unblock()
        assertFalse(launchBlocked())
        assertEquals("original", restore.applied.readText())
        assertFalse(LuluDataBackup.switchUnresolved(app))
        restore.applied.writeText("later")
        assertFalse(launchBlocked())
        assertEquals("later", restore.applied.readText())
    }

    @Test fun normalOpenAndOrdinaryBrokenZipDoNotTriggerTheSwitchFence() {
        assertFalse(launchBlocked())
        val restore = BlockedRestore(app)
        LuluDataBackup.stageForRestore(app, restore.source.inputStream())
        restore.pending.writeText("corrupt")
        assertFalse(launchBlocked())
        assertTrue(LuluDataBackup.readRestoreResult(app)!!.startsWith("失败"))
        assertFalse(LuluDataBackup.switchUnresolved(app))
        assertFalse(restore.applied.exists())
    }

    @Test fun noStoreOrAlarmCanConsumeTheHalfSwitchedGeneration() = runBlocking {
        val restore = BlockedRestore(app)
        restore.interrupt()
        val reads = mutableListOf<String>()
        val caller = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                reads += name
                error("Unexpected preference read")
            }
        }
        val failure = runCatching { initializeBackgroundRuntime(caller) }.exceptionOrNull()
        assertTrue(failure is LuluDataBackup.SwitchPending)
        assertEquals(ListenableWorker.Result.retry(), CommitmentAlarmWorker(caller, restore.parameters()).doWork())
        assertEquals(ListenableWorker.Result.retry(), ProactivePerceptionWorker(caller, restore.parameters()).doWork())
        assertTrue(reads.isEmpty())
        restore.recover()
    }

    @Test fun aMixedLegacyFileCannotReplaceThreeChatRowsWhileRollbackIsBlocked() {
        val at = "2026-01-01T00:00:00Z"
        fun seed(name: String, id: String, count: Int) {
            val row = JSONObject().put("id", id).put("characterId", "role-$id").put("title", id).put("updatedAt", at)
            val history = JSONArray().apply {
                repeat(count) { n -> put(JSONObject().put("id", "$id-$n").put("conversationId", id)
                    .put("sender", "User").put("content", "synthetic$n").put("status", "Sent").put("createdAt", at)) }
            }
            val data = JSONObject().put("conversations", JSONArray().put(row)).put("messages", JSONObject().put(id, history))
            assertTrue(app.getSharedPreferences(name, 0).edit().putString("state_v1", data.toString()).commit())
        }
        fun count() = SQLiteDatabase.openDatabase(app.getDatabasePath(ChatRowStorage.FILE_NAME).path,
            null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM messages", null).use { check(it.moveToFirst()); it.getInt(0) }
        }
        seed("source_$chat", "zip", 3)
        val separate = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("source_$name", mode)
        }
        InMemoryLuluChatStore(true).initialize(separate)
        assertEquals(3, count())
        seed("old_$chat", "before", 1)
        val prefs = File(app.applicationInfo.dataDir, "shared_prefs")
        File(prefs, "old_$chat.xml").copyTo(File(prefs, "$chat.xml"))
        BlockedRestore(app).interrupt()
        assertTrue(runCatching { LegacyConversationMigration.migrateSavedState(app) }
            .exceptionOrNull() is LuluDataBackup.SwitchPending)
        assertTrue(runCatching { InMemoryLuluChatStore(true).initialize(app) }
            .exceptionOrNull() is LuluDataBackup.SwitchPending)
        assertEquals(3, count())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class LuluBootRestoreTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val due = Instant.ofEpochMilli(System.currentTimeMillis() + 3600_000L)
    private val usage = app.getSharedPreferences("lulu_usage_lock_v1", 0)
    private val calls = mutableListOf<String>()
    private val caller = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name == "lulu_alarm_store" || name == "lulu_commitment_tasks") calls += name
            return super.getSharedPreferences(name, mode)
        }
    }

    @Before @After fun detach() {
        fun clear(target: Any, name: String) {
            target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, null)
        }
        clear(CommitmentTaskStore, "prefs")
        clear(CommitmentTaskStore, "appContext")
        clear(LuluAlarmSystem, "context")
        clear(PomodoroCompanionSessions, "internal")
        clear(PomodoroCompanionSessions, "soundContext")
    }

    private fun seed(root: File, id: String) {
        val task = CommitmentTask(id = "task-$id", characterId = "role", goal = "合成提醒",
            dueAt = due, nextCheckAt = due, linkedAlarmId = id, status = CommitmentTaskStatus.Scheduled)
        val alarm = JSONObject().put("id", id).put("characterId", task.characterId)
            .put("triggerAt", due.toString()).put("commitmentTaskId", task.id)
        fun copy(name: String, key: String, value: String) {
            val seed = "seed_${name}_$id"
            assertTrue(app.getSharedPreferences(seed, 0).edit().putString(key, value).commit())
            File(app.applicationInfo.dataDir, "shared_prefs/$seed.xml")
                .copyTo(File(root, "shared_prefs/$name.xml"))
        }
        copy("lulu_alarm_store", "alarms_v1", JSONArray().put(alarm).toString())
        copy("lulu_commitment_tasks", "tasks_v1", encodeCommitmentTasks(listOf(task)))
    }

    private fun receive(action: String) = LuluBootReceiver().onReceive(caller, Intent(action))

    private fun registered(key: String) = shadowOf(app.getSystemService(AlarmManager::class.java))
        .scheduledAlarms.mapNotNull { alarm ->
            val intent = shadowOf(alarm.operation ?: return@mapNotNull null).savedIntent
            intent.getStringExtra(key)
        }

    @Test fun bootAndClockChangesNeverRegisterAnUnsettledGenerationButKeepFocusAndUsage() {
        seed(File(app.applicationInfo.dataDir), "before")
        val restore = BlockedRestore(app) { seed(it, "zip") }
        restore.interrupt()
        assertTrue(app.getSharedPreferences("lulu_study_focus", 0).edit()
            .putString("active_session_id", "focus").putBoolean("countdown_running", true)
            .putLong("countdown_end", due.toEpochMilli()).commit())
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            assertTrue(usage.edit().putString("observed", "sample").commit())
            receive(action)
            assertFalse(usage.contains("observed"))
            assertEquals(listOf("focus"), registered("focus_session_id"))
        }
        assertEquals(emptyList<String>(), registered("alarm_id"))
        assertTrue(calls.isEmpty())

        restore.recover()
        // The Activity's existing recovery, not a new boot-time timer or replay.
        LuluAlarmSystem.initialize(app)
        CommitmentTaskStore.initialize(app)
        CommitmentTaskStore.reconcileAfterRestart()
        assertEquals(listOf("zip"), registered("alarm_id"))
        receive(Intent.ACTION_TIME_CHANGED)
        assertEquals(listOf("zip"), registered("alarm_id"))
        val restored = CommitmentTaskStore.snapshot().single()
        assertEquals("task-zip", restored.id)
        assertEquals("zip", restored.linkedAlarmId)
        assertEquals(due, restored.nextCheckAt)
        assertEquals(CommitmentTaskStatus.Scheduled, restored.status)
    }

    @Test fun stagingAloneDoesNotDeferCurrentAlarms() {
        seed(File(app.applicationInfo.dataDir), "before")
        val restore = BlockedRestore(app) { seed(it, "zip") }
        receive(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(listOf("before"), registered("alarm_id"))
        LuluDataBackup.stageForRestore(app, restore.source.inputStream())
        calls.clear()
        receive(Intent.ACTION_TIMEZONE_CHANGED)
        assertTrue("lulu_alarm_store" in calls)
        assertEquals(listOf("before"), registered("alarm_id"))
        assertEquals("task-before", CommitmentTaskStore.snapshot().single().id)
    }
}
