package com.jiacimu.lulu

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32])
class StartupFailureRecoveryTest {
    @Test fun recoverablePeripheralErrorDoesNotTurnIntoFatalStartupReport() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        prefs.edit().remove("last_report").commit()
        StartupFailureRecovery.recordWarning(context, "background service",
            SecurityException("foreground service restricted"))
        assertTrue(StartupFailureRecovery.latest(context) == null)
        assertTrue(prefs.getString("last_warning", "").orEmpty().contains("background service"))
    }

    @Test fun acknowledgedRuntimeReportStaysHiddenButNewCrashIsVisible() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        val first = "运行期崩溃 · 2026-12-04T17:18:38Z\nOOM"
        val second = "运行期崩溃 · 2026-12-05T01:00:00Z\nOOM"
        prefs.edit().remove("acknowledged_runtime_report").putString("last_runtime_report", first).commit()
        assertTrue(StartupFailureRecovery.pendingRuntime(context) == first)
        assertTrue(StartupFailureRecovery.acknowledgeRuntime(context, first))
        assertTrue(StartupFailureRecovery.pendingRuntime(context) == null)
        assertTrue(StartupFailureRecovery.latestRuntime(context) == first)
        prefs.edit().putString("last_runtime_report", second).commit()
        // A stale click acknowledging the first crash must not suppress a newer one.
        assertTrue(StartupFailureRecovery.acknowledgeRuntime(context, first))
        assertTrue(StartupFailureRecovery.pendingRuntime(context) == second)
        assertTrue(StartupFailureRecovery.acknowledgeRuntime(context, second))
        assertTrue(StartupFailureRecovery.pendingRuntime(context) == null)
    }

    @Test fun startupFailurePreservesTraceWithoutTouchingUserData() {
        val context = RuntimeEnvironment.getApplication() as Context
        val userPrefs = context.getSharedPreferences("existing_character_test", Context.MODE_PRIVATE)
        userPrefs.edit().putString("character", "still-present").commit()

        StartupFailureRecovery.record(context, "统一时间线初始化",
            IllegalStateException("sample startup exception"))
        val report = StartupFailureRecovery.latest(context)
        assertNotNull(report)
        assertTrue(report.orEmpty().contains("统一时间线初始化"))
        assertTrue(report.orEmpty().contains("java.lang.IllegalStateException"))
        assertTrue(report.orEmpty().contains("sample startup exception"))
        assertTrue(userPrefs.getString("character", "") == "still-present")
    }
}
