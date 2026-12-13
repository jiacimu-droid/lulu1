package com.jiacimu.lulu

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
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

    @Test fun legacyReportIsRetriedOncePerHigherVersionAndRemainsAvailableAfterSuccess() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        val trace = "启动阶段：旧版本\njava.lang.VerifyError: BAD-v1"
        prefs.edit().putString("last_report", trace).putString("last_runtime_report", "other").commit()
        val session = StartupRetrySession()
        assertNull(StartupFailureRecovery.blocker(context, session))
        val first = checkNotNull(session.ticket)
        assertEquals(trace, StartupFailureRecovery.latest(context))
        assertEquals(listOf(trace), StartupFailureRecovery.archived(context))
        // Activity recreation keeps the token. A new task or a restarted process does not.
        assertNull(StartupFailureRecovery.blocker(context, session))
        assertEquals(first, session.ticket)
        val interrupted = checkNotNull(StartupFailureRecovery.blocker(context, StartupRetrySession()))
        assertEquals(first, interrupted.ticket)
        assertEquals(BuildConfig.VERSION_CODE, interrupted.attemptedVersion)
        val upgraded = StartupRetrySession()
        assertNull(StartupFailureRecovery.blocker(context, upgraded, BuildConfig.VERSION_CODE + 1))
        val second = checkNotNull(upgraded.ticket)
        assertNotEquals(first, second)
        StartupFailureRecovery.ready(context, first)
        assertEquals(trace, StartupFailureRecovery.latest(context))
        assertNotNull(StartupFailureRecovery.blocker(context, StartupRetrySession(), BuildConfig.VERSION_CODE + 1))
        StartupFailureRecovery.ready(context, second)
        assertNull(StartupFailureRecovery.latest(context))
        assertEquals(listOf(trace), StartupFailureRecovery.archived(context))
        assertEquals("other", StartupFailureRecovery.pendingRuntime(context))
        val next = StartupRetrySession()
        assertNull(StartupFailureRecovery.blocker(context, next))
        assertNull(next.ticket)
    }

    @Test fun currentCrashNeedsExplicitRetryAndSurvivesStaleCompletionOrClick() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        prefs.edit().putString("last_report", "prior diagnostic").commit()
        val initial = StartupRetrySession()
        assertNull(StartupFailureRecovery.blocker(context, initial))
        val error = VerifyError("new failure")
        val first = StartupFailureRecovery.record(context, "startup", error)
        StartupFailureRecovery.ready(context, initial.ticket)
        StartupFailureRecovery.ready(context, null)
        assertEquals(BuildConfig.VERSION_CODE, first.version)
        assertTrue(first.trace.contains("new failure"))
        assertEquals(first, StartupFailureRecovery.blocker(context, initial))
        assertEquals(first, StartupFailureRecovery.blocker(context, StartupRetrySession()))
        val replacement = StartupFailureRecovery.record(context, "startup", error)
        assertEquals(first.trace, replacement.trace)
        assertNotEquals(first.id, replacement.id)
        val explicit = StartupRetrySession()
        assertFalse(StartupFailureRecovery.retry(context, explicit, first))
        assertTrue(StartupFailureRecovery.retry(context, explicit, replacement))
        assertFalse(StartupFailureRecovery.retry(context, explicit, replacement))
        assertNull(StartupFailureRecovery.blocker(context, explicit))
        assertNotNull(StartupFailureRecovery.blocker(context, StartupRetrySession()))
        StartupFailureRecovery.ready(context, explicit.ticket)
        assertNull(StartupFailureRecovery.latest(context))
        // Identical text is still two independent failures; the old diagnostic remains available.
        assertEquals(listOf(replacement.trace, first.trace, "prior diagnostic"), StartupFailureRecovery.archived(context))
    }

    @Test fun stampedCrashAllowsOnlyAnUpgradeNotTheSameOrAnOlderBuild() {
        val context = RuntimeEnvironment.getApplication() as Context
        val failure = StartupFailureRecovery.recordCurrent(context, IllegalStateException("test"))
        val session = StartupRetrySession()
        assertEquals(failure, StartupFailureRecovery.blocker(context, session, BuildConfig.VERSION_CODE - 1))
        assertEquals(failure, StartupFailureRecovery.blocker(context, session))
        assertNull(session.ticket)
        assertNull(StartupFailureRecovery.blocker(context, session, BuildConfig.VERSION_CODE + 1))
        assertEquals(listOf(failure.trace), StartupFailureRecovery.archived(context))
        assertNotNull(StartupFailureRecovery.blocker(context, StartupRetrySession(), BuildConfig.VERSION_CODE + 1))
        StartupFailureRecovery.ready(context, session.ticket)
        assertNull(StartupFailureRecovery.latest(context))
    }

    @Test fun evenAFailureBeforeTheActivityGatePreservesAnOlderReportAcrossUpgrades() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        prefs.edit().putString("last_report", "legacy failure").commit()
        val failure = StartupFailureRecovery.record(context, "Application", VerifyError("this build"))
        assertEquals(failure, StartupFailureRecovery.blocker(context, StartupRetrySession()))
        assertEquals(listOf("legacy failure"), StartupFailureRecovery.archived(context))
        val session = StartupRetrySession()
        assertNull(StartupFailureRecovery.blocker(context, session, BuildConfig.VERSION_CODE + 1))
        assertNull(StartupFailureRecovery.blocker(context, StartupRetrySession(), BuildConfig.VERSION_CODE + 2))
        StartupFailureRecovery.ready(context, session.ticket)
        assertEquals(failure.trace, StartupFailureRecovery.latest(context))
        assertEquals(listOf(failure.trace, "legacy failure"), StartupFailureRecovery.archived(context))
    }

    @Test fun invalidMetadataIsNotInterpretedAsPermissionForAutomaticRetry() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("lulu_startup_failure_diagnostic", Context.MODE_PRIVATE)
        prefs.edit().putString("last_report", "bad metadata").putString("report_version", "unknown").commit()
        val session = StartupRetrySession()
        assertNotNull(StartupFailureRecovery.blocker(context, session))
        assertNull(session.ticket)
        assertEquals("bad metadata", StartupFailureRecovery.latest(context))
    }
}
