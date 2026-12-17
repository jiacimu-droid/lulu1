package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class CompactDigitalWorldContractTest {
    @Test fun ordinaryDigitalRoleKeepsCanonicalWorldParametersEvenWhenDecisionSelectsNoTools() {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        val role = "compact-digital-world-contract"
        DigitalLifeProfileStore.registerNewLife(role, "合成数字角色", "合成用户",
            Instant.parse("2025-01-01T00:00:00Z"))

        fun context(route: Set<String>?) =
            CompanionActionRuntime.actorDecisionContext(app, role, route, userRequested = true)

        val prefix = "- digital_world_action，args="
        fun signature(input: String) = input.lineSequence().filter { it.startsWith(prefix) }.toList()
        val omitted = context(emptySet())
        val selected = context(setOf("digital_world_action"))
        val fallback = context(null)
        val expected = signature(selected).single()
        assertEquals(listOf(expected), signature(omitted))
        assertEquals(listOf(expected), signature(fallback))
        for (part in listOf("move_home_item", "\"itemId\"", "\"position\"", "当前地点实际列出的居民ID")) {
            assertTrue(part, expected.contains(part))
        }
        assertTrue(omitted.contains("locationCode=实际地点码"))
        assertFalse(omitted.contains("【可自主前往的公共地点】"))
        assertTrue(signature(CompanionActionRuntime.actorDecisionContext(
            app, "unresolved-role-fixture", emptySet(), userRequested = true)).isEmpty())
        assertTrue(signature(CompanionActionRuntime.actorDecisionContext(
            app, "resident:fixture", emptySet(), userRequested = true)).isEmpty())
    }
}
