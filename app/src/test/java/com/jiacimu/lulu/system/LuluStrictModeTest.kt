package com.jiacimu.lulu.system

import android.content.Context
import com.jiacimu.lulu.data.CapabilityRegistry
import com.jiacimu.lulu.data.ToolExecutionStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LuluStrictModeTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Test fun newLockScopeAllowsOnlyBlanketOrAllowlistAndNeverReinterpretsLegacyLists() {
        val empty = JSONObject()
        assertNull(LuluStrictMode.newScopeIssue("observe", empty))
        assertNull(LuluStrictMode.newScopeIssue("lockdown", empty))
        assertNull(LuluStrictMode.newScopeIssue("allowlist", JSONObject().put("exceptAppNames",
            org.json.JSONArray().put("抖音"))))
        assertNotNull(LuluStrictMode.newScopeIssue("home", empty))
        assertNotNull(LuluStrictMode.newScopeIssue("return", empty))
        assertNotNull(LuluStrictMode.newScopeIssue("lockdown", JSONObject().put("blockedPackages",
            org.json.JSONArray().put("game.app"))))
        assertNotNull(LuluStrictMode.newScopeIssue("lockdown", JSONObject().put("exceptPackages",
            org.json.JSONArray().put("game.app"))))
    }

    @Test fun modeIsRegisteredButNotAutomaticallyGranted() {
        val context = app
        val settings = LuluScreenAwareness.preferences(context)
        settings.edit().clear().commit()
        context.getSharedPreferences("lulu_strict_mode_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val cap = requireNotNull(CapabilityRegistry.find("strict_supervision"))
        assertFalse(cap.retrySafe)
        assertFalse(LuluStrictMode.ownerGranted(context))
        assertEquals("denied", JSONObject(LuluStrictMode.command(context, "role-a",
            JSONObject().put("action", "start").put("mode", "return")))
            .optString("status"))
        settings.edit().putBoolean(LuluScreenAwareness.CONSENT, true).commit()
        assertFalse("Screen vision consent does not grant ongoing interception",
            LuluStrictMode.ownerGranted(context))
        settings.edit().putBoolean(LuluStrictMode.GRANT, true).commit()
        assertTrue(LuluStrictMode.ownerGranted(context))
        settings.edit().putBoolean(LuluScreenAwareness.CONSENT, false).commit()
        assertFalse(LuluStrictMode.ownerGranted(context))
        settings.edit().clear().commit()
    }

    @Test fun policyRespectsModeLuluProtectedAppsAndRoleExceptions() {
        val lulu = "com.jiacimu.lulu"
        val other = "com.ss.android.ugc.aweme"
        val allowed = setOf("com.tencent.mm")
        assertFalse(LuluStrictMode.shouldReturn("observe", other, lulu, emptySet(), false))
        assertTrue(LuluStrictMode.shouldReturn("return", other, lulu, allowed, false))
        assertFalse(LuluStrictMode.shouldReturn("return", "com.tencent.mm", lulu, allowed, false))
        assertFalse(LuluStrictMode.shouldReturn("return", lulu, lulu, emptySet(), false))
        assertFalse(LuluStrictMode.shouldReturn("return", "com.android.settings", lulu,
            emptySet(), true))
        assertFalse(LuluStrictMode.shouldReturn("return", "", lulu, emptySet(), false))
    }

    @Test fun ownerCanRevokeAuthorizationEvenWithNoActiveSession() {
        val context = app
        val settings = LuluScreenAwareness.preferences(context)
        settings.edit().putBoolean(LuluScreenAwareness.CONSENT, true)
            .putBoolean(LuluStrictMode.GRANT, true).commit()
        assertTrue(LuluStrictMode.ownerGranted(context))
        LuluStrictMode.ownerStop(context)
        assertFalse(LuluStrictMode.ownerGranted(context))
        assertEquals("denied", JSONObject(LuluStrictMode.command(context, "role-a",
            JSONObject().put("action", "start").put("goal", "监督学习")))
            .optString("status"))
        settings.edit().clear().commit()
    }

    @Test fun highIntensityIsLocalAndBoundedBySeparatePaidReviewGap() {
        assertEquals(10_000L, LuluStrictMode.LOCAL_SAMPLE_GAP)
        assertEquals(60_000L, LuluStrictMode.REVIEW_GAP)
        assertTrue(LuluStrictMode.REVIEW_GAP > LuluStrictMode.LOCAL_SAMPLE_GAP)
    }

    @Test fun supervisionCadenceCanBeChosenWithoutChangingLockPolicy() {
        assertTrue(LuluStrictMode.highFrequency(JSONObject()))
        assertFalse(LuluStrictMode.highFrequency(JSONObject().put("highFrequency", false)))
        assertTrue(LuluStrictMode.highFrequency(JSONObject().put("highFrequency", true)))
        assertTrue(LuluStrictMode.shouldReturn("lockdown", "game.app", "app.lulu", emptySet(), false))
    }

    @Test fun newRestrictionsBeginHighThenRoleCanDowngradeWithoutUnlocking() {
        val now = 100_000L
        assertTrue(LuluStrictMode.startsHighFrequencyPhase(null, "lockdown", emptySet()))
        assertTrue(LuluStrictMode.chooseHighFrequency(null, true, false, now))
        val active = JSONObject().put("mode", "lockdown").put("startedAt", now)
            .put("highFrequency", true).put("highFrequencySince", now)
        assertFalse(LuluStrictMode.startsHighFrequencyPhase(active, "lockdown", emptySet()))
        assertTrue(LuluStrictMode.chooseHighFrequency(active, false, false, now + 59_999))
        assertFalse(LuluStrictMode.chooseHighFrequency(active, false, false, now + 60_000))
        val quiet = JSONObject(active.toString()).put("highFrequency", false)
        assertFalse(LuluStrictMode.chooseHighFrequency(quiet, false, null, now + 120_000))
        assertTrue(LuluStrictMode.chooseHighFrequency(quiet, false, true, now + 120_000))
        val targeted = JSONObject().put("mode", "home").put("highFrequency", false)
            .put("blockedPackages", org.json.JSONArray().put("game.app"))
        assertFalse(LuluStrictMode.startsHighFrequencyPhase(targeted, "home", setOf("game.app")))
        assertTrue(LuluStrictMode.startsHighFrequencyPhase(targeted, "home", setOf("game.app", "other.app")))
        assertTrue(LuluStrictMode.startsHighFrequencyPhase(targeted, "lockdown", emptySet()))
        assertTrue(LuluStrictMode.chooseHighFrequency(targeted, true, false, now))
        assertTrue(LuluStrictMode.shouldReturn("lockdown", "game.app", "app.lulu", emptySet(), false))
    }

    @Test fun supervisionReviewIsDueWithoutAppEventsAndNeverBeforeTheMinute() {
        assertFalse(LuluStrictMode.reviewDue(1_000L, 0L, 60_999L))
        assertTrue(LuluStrictMode.reviewDue(1_000L, 0L, 61_000L))
        assertFalse(LuluStrictMode.reviewDue(1_000L, 61_000L, 120_999L))
        assertTrue(LuluStrictMode.reviewDue(1_000L, 61_000L, 121_000L))
        assertFalse(LuluStrictMode.reviewDue(1_000L, 61_000L, 500L))
    }

    @Test fun blockedAppsAndHomeModeRespectExplicitExceptions() {
        val lulu = "com.jiacimu.lulu"
        val video = "com.ss.android.ugc.aweme"
        val study = "com.reader.books"
        val blocked = setOf(video)
        assertTrue(LuluStrictMode.shouldReturn("home", video, lulu,
            emptySet(), false, blocked))
        assertTrue(LuluStrictMode.shouldReturn("return", video, lulu,
            emptySet(), false, blocked))
        assertFalse(LuluStrictMode.shouldReturn("return", study, lulu,
            emptySet(), false, blocked))
        assertFalse(LuluStrictMode.shouldReturn("home", video, lulu,
            setOf(video), false, blocked))
        assertFalse("Explicit targeted-home mode must not become lockdown when empty",
            LuluStrictMode.shouldReturn("home", video, lulu,
                emptySet(), false, emptySet()))
        assertFalse(LuluStrictMode.shouldReturn("home", video, lulu,
            emptySet(), true, blocked))
        assertFalse(LuluStrictMode.shouldReturn("observe", video, lulu,
            emptySet(), false, blocked))
    }

    @Test fun ownInstalledPackageIsNeverBlockedEvenByExplicitRoleList() {
        for (mode in listOf("home", "lockdown", "return", "observe")) {
            for (pkg in listOf("app.lulu", "com.jiacimu.lulu", "custom.lulu.debug")) {
                assertFalse(LuluStrictMode.shouldReturn(mode, pkg, "custom.lulu.debug",
                    emptySet(), false, setOf(pkg)))
            }
        }
        assertTrue(LuluStrictMode.shouldReturn("lockdown", "app.lulu.other", "app.lulu",
            emptySet(), false))
    }

    @Test fun bothLockModesUseTheImmediateEnforcer() {
        assertTrue(LuluStrictMode.usesFastEnforcer("home"))
        assertTrue(LuluStrictMode.usesFastEnforcer("lockdown"))
        assertFalse(LuluStrictMode.usesFastEnforcer("return"))
        assertFalse(LuluStrictMode.usesFastEnforcer("observe"))
    }

    @Test fun allowlistOnlyPermitsSelectedAndProtectedApps() {
        val lulu = "app.lulu"
        val allowed = setOf("study.reader", "study.words")
        assertTrue(LuluStrictMode.usesFastEnforcer("allowlist"))
        assertTrue(LuluStrictMode.isBlanketMode("allowlist"))
        assertFalse(LuluStrictMode.shouldReturn("allowlist", "study.reader", lulu, allowed, false, allowed))
        assertFalse(LuluStrictMode.shouldReturn("allowlist", "study.words", lulu, allowed, false))
        assertTrue(LuluStrictMode.shouldReturn("allowlist", "video.app", lulu, allowed, false))
        assertFalse(LuluStrictMode.shouldReturn("allowlist", lulu, lulu, allowed, false))
        assertFalse(LuluStrictMode.shouldReturn("allowlist", "com.android.settings", lulu, allowed, true))
        assertTrue(LuluStrictMode.shouldReturn("lockdown", "study.reader", lulu, allowed, false))
    }

    @Test fun whitelistNamesResolveLocallyAndRejectIncompleteOrAmbiguousRequests() {
        val apps = listOf(
            LuluInstalledAppResolver.LaunchableApp("学习助手", "study.helper"),
            LuluInstalledAppResolver.LaunchableApp("同名", "example.one"),
            LuluInstalledAppResolver.LaunchableApp("同名", "example.two")
        )
        fun resolve(vararg names: String) = LuluStrictMode.resolveExceptionNames(
            JSONObject().put("exceptAppNames", org.json.JSONArray(names.toList()))
        ) { LuluInstalledAppResolver.exactPackage(it, apps) }
        val allowed = resolve("学习助手")
        assertEquals(1, allowed.length())
        assertEquals("study.helper", allowed.getString(0))
        assertFalse(LuluStrictMode.shouldReturn("allowlist", "study.helper", "app.lulu",
            setOf(allowed.getString(0)), false))
        assertTrue(LuluStrictMode.shouldReturn("allowlist", "unlisted.app", "app.lulu",
            setOf(allowed.getString(0)), false))
        assertTrue(runCatching { resolve("学习助手", "不存在") }.isFailure)
        assertTrue(runCatching { resolve("同名") }.isFailure)
        assertTrue(runCatching { resolve() }.isFailure)
        assertTrue(runCatching {
            LuluStrictMode.resolveExceptionNames(JSONObject()
                .put("exceptAppNames", org.json.JSONArray().put("学习助手"))
                .put("exceptPackages", org.json.JSONArray().put("other.app"))) { "study.helper" }
        }.isFailure)
    }

    @Test fun blockedNamesResolveWithoutGuessingAndRejectConflictingInputs() {
        val apps = listOf(
            LuluInstalledAppResolver.LaunchableApp("微信", "com.tencent.mm"),
            LuluInstalledAppResolver.LaunchableApp("同名", "example.one"),
            LuluInstalledAppResolver.LaunchableApp("同名", "example.two"))
        fun resolve(args: JSONObject) = LuluStrictMode.resolveBlockedNames(args) {
            LuluInstalledAppResolver.exactPackage(it, apps)
        }
        val names = JSONObject().put("blockedAppNames", org.json.JSONArray().put("微信"))
        val blocked = resolve(names)
        assertEquals("com.tencent.mm", blocked.getString(0))
        assertTrue(LuluStrictMode.shouldReturn("home", "com.tencent.mm", "app.lulu",
            emptySet(), false, setOf(blocked.getString(0))))
        assertTrue(runCatching { resolve(JSONObject().put("blockedAppNames",
            org.json.JSONArray().put("微信").put("同名"))) }.isFailure)
        assertTrue(runCatching { resolve(JSONObject(names.toString()).put("blockedPackages",
            org.json.JSONArray().put("example.one"))) }.isFailure)
    }

    @Test fun supervisionGoalIsOptionalAndReusesOnlyExplicitMetadata() {
        val previous = JSONObject().put("goal", "原监督目标")
        fun goal(args: JSONObject, old: JSONObject? = null, reason: String = "") =
            LuluStrictMode.supervisionGoal(args, old, reason) { id ->
                if (id == "owned") "既有约定" else null
            }
        assertEquals("专心复习", goal(JSONObject(), reason = "专心复习"))
        assertEquals("原监督目标", goal(JSONObject(), previous, "新理由"))
        assertEquals("既有约定", goal(JSONObject().put("goalTaskId", "owned")))
        assertEquals("本步理由", goal(JSONObject().put("goalTaskId", "unknown"), reason = "本步理由"))
        assertEquals("", goal(JSONObject().put("goal", "").put("goalTaskId", "unknown")))
        assertEquals("", goal(JSONObject()))
        assertEquals("", goal(JSONObject().put("action", "start").put("mode", "lockdown").put("minutes", 30)))
        assertEquals("原监督目标", goal(JSONObject().put("goal", "").put("goalTaskId", "unknown"), previous))
        assertEquals("明确目标", goal(JSONObject().put("goal", "明确目标").put("goalTaskId", "unknown")))
        assertEquals(160, goal(JSONObject().put("goal", "长".repeat(200))).length)
        assertEquals("明确目标", goal(JSONObject().put("goal", "明确目标"), previous))
    }

    @Test fun fullLockdownBlocksAllOrdinaryAppsButNotLuluOrProtectedSystem() {
        val lulu = "com.jiacimu.lulu"
        val ordinaryVideo = "com.ss.android.ugc.aweme"
        val ordinaryReader = "com.reader.books"
        // Explicit lockdown overrides ordinary per-app exceptions, but NEVER
        // overrides the Android/system/privacy protection boundary.
        assertTrue(LuluStrictMode.shouldReturn("lockdown", ordinaryVideo, lulu,
            setOf(ordinaryVideo), false, setOf(ordinaryReader)))
        assertTrue(LuluStrictMode.shouldReturn("lockdown", ordinaryReader, lulu,
            emptySet(), false, emptySet()))
        assertFalse(LuluStrictMode.shouldReturn("lockdown", lulu, lulu,
            emptySet(), false))
        assertFalse(LuluStrictMode.shouldReturn("lockdown", "com.android.settings", lulu,
            emptySet(), true))
        assertFalse(LuluStrictMode.shouldReturn("lockdown", "", lulu,
            emptySet(), false))
        assertFalse(LuluStrictMode.shouldReturn("invalid", ordinaryVideo, lulu,
            emptySet(), false))
    }

    @Test fun expiredRevokedAndOtherRolesCannotAdoptStoredSession() {
        val context = app
        val settings = LuluScreenAwareness.preferences(context)
        val sessionPrefs = context.getSharedPreferences("lulu_strict_mode_v1", Context.MODE_PRIVATE)
        settings.edit().clear().putBoolean(LuluScreenAwareness.CONSENT, true)
            .putBoolean(LuluStrictMode.GRANT, true).commit()
        sessionPrefs.edit().clear().commit()
        val now = System.currentTimeMillis()
        val session = JSONObject().put("id", "test-1").put("characterId", "role-a")
            .put("mode", "return").put("startedAt", now - 10_000L)
            .put("endsAt", now + 60_000L)
        sessionPrefs.edit().putString("active", session.toString()).commit()
        assertNull(LuluStrictMode.active(context, now))
        assertTrue(com.jiacimu.lulu.data.RoleDeviceGrants.set(context, "role-a", com.jiacimu.lulu.data.RoleDeviceGrants.STRICT, true))
        assertEquals("test-1", LuluStrictMode.active(context, now)?.optString("id"))
        assertEquals("inactive", JSONObject(LuluStrictMode.status(context, "role-b"))
            .optString("status"))
        assertEquals("active", JSONObject(LuluStrictMode.status(context, "role-a"))
            .optString("status"))
        assertNull(LuluStrictMode.active(context, now + 60_001L))
        assertFalse(LuluStrictMode.roleGranted(context, "role-b"))
        settings.edit().putBoolean(LuluStrictMode.GRANT, false).commit()
        assertNull(LuluStrictMode.active(context, now))
        settings.edit().clear().commit()
        sessionPrefs.edit().clear().commit()
    }

    @Test fun adjustingRemainingTimeUsesCurrentClockAndNeverSilentlyClips() {
        val start = 1_000_000L
        val now = start + 30 * 60_000L
        assertEquals(now + 10 * 60_000L, LuluStrictMode.resolveDeadline(now, start, 10))
        assertEquals(start + 120 * 60_000L, LuluStrictMode.resolveDeadline(now, start, 90))
        assertNull(LuluStrictMode.resolveDeadline(now, start, 91))
        assertNull(LuluStrictMode.resolveDeadline(now, start, 0))
    }

    @Test fun goalDisplayDoesNotCompeteWithAuthoritativeUnlockClock() {
        assertEquals("监督学习一个半小时", LuluStrictMode.displayGoal("监督学习一个半小时，21:35准时解锁"))
        assertEquals("完成21:35的学习安排", LuluStrictMode.displayGoal("完成21:35的学习安排"))
        assertEquals("继续复习", LuluStrictMode.displayGoal("十分钟后解锁；继续复习"))
        assertEquals("", LuluStrictMode.displayGoal("22：05准时解锁"))
    }

    @Test fun activeAndStoppedReceiptsCanSatisfyExplicitStepDependency() {
        assertTrue(ToolExecutionStatus.completed(
            JSONObject().put("success", true).put("status", "active")))
        assertTrue(ToolExecutionStatus.completed(
            JSONObject().put("success", true).put("status", "stopped")))
        assertFalse(ToolExecutionStatus.completed(
            JSONObject().put("success", false).put("status", "active")))
    }
}
