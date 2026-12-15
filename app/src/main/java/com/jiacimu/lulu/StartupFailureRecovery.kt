package com.jiacimu.lulu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.PrintWriter
import java.io.StringWriter
import java.util.UUID

// Retain permission for this Activity's recreation, never through process death.
internal class StartupRetrySession : androidx.lifecycle.ViewModel() {
    var ticket: String? = null
}

internal data class StartupIncident(
    val trace: String,
    val version: Int,
    val id: String?,
    val attemptedVersion: Int = 0,
    val ticket: String? = null,
)

/**
 * Records early Android startup crashes without resetting any user's character,
 * timeline, memory or credentials. An exception can occur after Kotlin
 * compilation and a successful APK build; the phone needs an actionable trace.
 */
internal object StartupFailureRecovery {
    private const val PREFS = "lulu_startup_failure_diagnostic"
    private const val REPORT = "last_report"
    private const val REPORT_VERSION = "report_version"
    private const val REPORT_ID = "report_id"
    private const val ATTEMPT_VERSION = "attempt_version"
    private const val TICKET = "attempt_ticket"
    private const val HISTORY = "history_ids"
    private const val ARCHIVE = "past_report:"
    private const val RUNTIME_REPORT = "last_runtime_report"
    private const val RUNTIME_ACK = "acknowledged_runtime_report"
    private var installed = false
    @Volatile private var currentStage = "Activity launching"
    @Volatile private var startupUntil = 0L

    fun install(context: Context) {
        currentStage = "MigrationActivity.onCreate"
        startupUntil = android.os.SystemClock.elapsedRealtime() + 20_000L
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (startupUntil > 0L) {
                record(app, currentStage, error)
            } else {
                recordRuntime(app, thread, error)
            }
            previous?.uncaughtException(thread, error)
                ?: run { android.os.Process.killProcess(android.os.Process.myPid()) }
        }
    }

    fun stage(stage: String) { currentStage = stage }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun incident(context: Context): StartupIncident? {
        val store = prefs(context)
        if (!store.contains(REPORT)) return null
        val saved = store.all
        val trace = (saved[REPORT] as? String)?.takeIf { it.isNotBlank() } ?: return null
        // A bare last_report is the old schema; malformed metadata must not grant a retry.
        fun version(key: String): Int = if (key !in saved) 0 else
            (saved[key] as? Int)?.takeIf { it > 0 } ?: Int.MAX_VALUE
        return StartupIncident(trace, version(REPORT_VERSION), saved[REPORT_ID] as? String,
            version(ATTEMPT_VERSION), saved[TICKET] as? String)
    }

    fun latest(context: Context): String? = incident(context)?.trace

    fun archived(context: Context): List<String> {
        val saved = prefs(context)
        return saved.getString(HISTORY, null)?.split(',')?.mapNotNull { saved.getString(ARCHIVE + it, null) }.orEmpty()
    }

    // Only archive a given failure once, even across interrupted attempts and later upgrades.
    private fun archive(saved: SharedPreferences, edit: SharedPreferences.Editor, report: StartupIncident) {
        val id = report.id ?: UUID.nameUUIDFromBytes(report.trace.toByteArray()).toString()
        if (saved.contains(ARCHIVE + id)) return
        val previous = saved.getString(HISTORY, null)
        edit.putString(ARCHIVE + id, report.trace)
            .putString(HISTORY, if (previous.isNullOrBlank()) id else "$id,$previous")
    }

    /** A higher installed version gets one automatic trial, not one per launch. */
    @Synchronized
    fun blocker(context: Context, session: StartupRetrySession,
        version: Int = BuildConfig.VERSION_CODE): StartupIncident? {
        val report = incident(context) ?: return null
        if (report.ticket != null && report.ticket == session.ticket && report.attemptedVersion == version) return null
        if ((report.version == 0) != (report.id == null) ||
            (report.attemptedVersion == 0) != (report.ticket == null) ||
            version <= maxOf(report.version, report.attemptedVersion)) return report
        return if (claim(context, session, report, version)) null else report
    }

    @Synchronized
    fun retry(context: Context, session: StartupRetrySession, shown: StartupIncident): Boolean =
        incident(context) == shown && claim(context, session, shown, BuildConfig.VERSION_CODE)

    private fun claim(context: Context, session: StartupRetrySession, report: StartupIncident, version: Int): Boolean {
        val token = UUID.randomUUID().toString()
        // Commit the archive and fence before running any startup work. Keep the
        // blocking report intact until this precise trial reaches the existing ready gate.
        val saved = prefs(context)
        val edit = saved.edit().putInt(ATTEMPT_VERSION, version).putString(TICKET, token)
        archive(saved, edit, report)
        if (!edit.commit()) return false
        session.ticket = token
        return true
    }

    @Synchronized
    fun ready(context: Context, ticket: String?) {
        val pending = incident(context)
        if (pending != null) {
            if (ticket == null || pending.ticket != ticket) return
            prefs(context).edit().remove(REPORT).remove(REPORT_VERSION).remove(REPORT_ID)
                .remove(ATTEMPT_VERSION).remove(TICKET).commit()
        }
        currentStage = "App ready"
        startupUntil = 0L
    }

    fun recordCurrent(context: Context, error: Throwable) = record(context, currentStage, error)

    fun latestRuntime(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(RUNTIME_REPORT, null)?.takeIf { it.isNotBlank() }

    /** Keep the diagnostic itself, but only surface reports not yet handled by the owner. */
    fun pendingRuntime(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val report = prefs.getString(RUNTIME_REPORT, null)?.takeIf { it.isNotBlank() } ?: return null
        return report.takeUnless { it == prefs.getString(RUNTIME_ACK, null) }
    }

    /** Acknowledge the exact displayed report, not a newer crash that might have arrived. */
    fun acknowledgeRuntime(context: Context, report: String): Boolean {
        if (report.isBlank()) return false
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(RUNTIME_ACK, report).commit()
    }

    // Runtime crashes must not send every subsequent launch into startup recovery.
    // No messages, model prompts or credentials are added to this diagnostic.
    private fun recordRuntime(context: Context, thread: Thread, error: Throwable) {
        runCatching {
            val runtime = Runtime.getRuntime()
            val writer = StringWriter()
            error.printStackTrace(PrintWriter(writer))
            val report = "运行期崩溃 · ${java.time.Instant.now()}\n线程：${thread.name}\n" +
                "Java 堆已用：${(runtime.totalMemory() - runtime.freeMemory()) / 1048576} MB / ${runtime.maxMemory() / 1048576} MB\n" +
                writer.toString().take(6500)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(RUNTIME_REPORT, report).commit()
        }
    }

    /** A noncritical peripheral failure must not become a fatal-recovery loop. */
    fun recordWarning(context: Context, stage: String, error: Throwable) {
        runCatching {
            val writer = StringWriter()
            error.printStackTrace(PrintWriter(writer))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("last_warning", "模块：$stage\n" + writer.toString().take(3000))
                .apply()
        }
    }

    @Synchronized
    fun record(context: Context, stage: String, error: Throwable): StartupIncident {
        val message = runCatching {
            val writer = StringWriter()
            error.printStackTrace(PrintWriter(writer))
            "启动阶段：$stage\n异常类型：${error.javaClass.name}\n安装版本号：${BuildConfig.VERSION_CODE}\n" +
                writer.toString().take(6_500)
        }.getOrElse { error.javaClass.name }
        val report = StartupIncident(message, BuildConfig.VERSION_CODE, UUID.randomUUID().toString())
        runCatching {
            val saved = prefs(context)
            val edit = saved.edit().putString(REPORT, message).putInt(REPORT_VERSION, report.version)
                .putString(REPORT_ID, report.id).remove(ATTEMPT_VERSION).remove(TICKET)
            // Even a crash before the Activity gate must not overwrite an older trace.
            incident(context)?.let { archive(saved, edit, it) }
            edit.commit()
        }
        return report
    }

    fun display(activity: ComponentActivity, session: StartupRetrySession, report: StartupIncident) {
        activity.setContent { RecoveryScreen(report, onRetry = {
            if (retry(activity, session, report)) activity.recreate()
            else android.widget.Toast.makeText(activity, "无法继续本次重试，请重新打开应用", android.widget.Toast.LENGTH_SHORT).show()
        }, onCopy = {
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Lulu startup crash", report.trace))
        }) }
    }

    @Composable internal fun RestoreBlockedScreen(onRetry: () -> Unit) {
        RecoveryPage(onRetry) {
            Text("备份恢复暂停", style = MaterialTheme.typography.headlineMedium)
            Text("部分原文件暂时无法复原，已暂停载入数据。请保留原 ZIP，检查可用空间后重试。")
            Text("请不要卸载或清除应用数据。")
        }
    }

    @Composable internal fun RecoveryScreen(report: StartupIncident, onRetry: () -> Unit, onCopy: () -> Unit) {
        RecoveryPage(onRetry) {
            Text("露露机启动诊断", style = MaterialTheme.typography.headlineMedium)
            Button(onClick = onCopy) { Text("复制完整崩溃记录") }
            if (report.ticket != null) Text("上次尝试尚未确认启动成功，以下为此前保存的诊断。")
            else Text("启动过程遇到了运行时异常。")
            Text("角色数据、聊天记录、记忆和设置没有被本页面清除。请不要卸载或清除应用数据。")
            Text(report.trace, style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable private fun RecoveryPage(onRetry: () -> Unit, details: @Composable () -> Unit) {
        MaterialTheme {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("重新尝试正常启动") }
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    details()
                }
            }
        }
    }
}
