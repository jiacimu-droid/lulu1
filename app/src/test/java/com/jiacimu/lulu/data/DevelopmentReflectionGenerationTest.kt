package com.jiacimu.lulu.data

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DevelopmentReflectionGenerationTest {
    @Test fun olderReflectionCannotEraseNewWorkArrivingDuringItsModelCall() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("development-generation-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val characterId = "growth-race"
        DevelopmentReflectionGeneration.request(prefs, characterId)
        val started = DevelopmentReflectionGeneration.snapshot(prefs, characterId)
        DevelopmentReflectionGeneration.request(prefs, characterId)
        assertFalse(DevelopmentReflectionGeneration.acknowledge(prefs, characterId, started))
        assertTrue(prefs.getBoolean("pending:$characterId", false))
        val newer = DevelopmentReflectionGeneration.snapshot(prefs, characterId)
        assertTrue(DevelopmentReflectionGeneration.acknowledge(prefs, characterId, newer))
        assertFalse(prefs.getBoolean("pending:$characterId", true))
    }

    @Test fun wakingWithPendingWorkDoesNotInventAnotherExperienceGeneration() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("development-wake-version-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val role = "growth-wake"
        val original = DevelopmentReflectionGeneration.request(prefs, role)
        repeat(4) {
            assertEquals(original, DevelopmentReflectionGeneration.pendingGeneration(prefs, role))
            assertEquals(original, DevelopmentReflectionGeneration.snapshot(prefs, role))
        }
        assertTrue(DevelopmentReflectionGeneration.acknowledge(prefs, role, original))
        assertNull(DevelopmentReflectionGeneration.pendingGeneration(prefs, role))
    }

    @Test fun pendingGenerationSurvivesProcessPreferenceReopen() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("development-generation-restart-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val characterId = "growth-restart"
        val version = DevelopmentReflectionGeneration.request(prefs, characterId)
        val reopened = context.getSharedPreferences("development-generation-restart-test", Context.MODE_PRIVATE)
        assertEquals(version, DevelopmentReflectionGeneration.snapshot(reopened, characterId))
        assertTrue(reopened.getBoolean("pending:$characterId", false))
        assertTrue(DevelopmentReflectionGeneration.acknowledge(reopened, characterId, version))
    }

    @Test fun failedReflectionAllowsOnlyOneDelayedRecovery() {
        val now = 1_800_000_000_000L
        val first = now - 5 * 3_600_000L
        assertFalse(CharacterDevelopmentRuntime.reflectionRetryDue(first, 0, false, now))
        assertFalse(CharacterDevelopmentRuntime.reflectionRetryDue(first, now - 1000, false, now))
        assertTrue(CharacterDevelopmentRuntime.reflectionRetryDue(first, first + 1000, false, now))
        assertFalse(CharacterDevelopmentRuntime.reflectionRetryDue(first, first + 1000, true, now))
    }

    @Test fun paidLongTermReflectionUsesDailyIntervalWithoutBlockingNewEvidence() {
        val now = 1_800_000_000_000L
        assertTrue(CharacterDevelopmentRuntime.dailyReflectionDue(0L, now))
        assertFalse(CharacterDevelopmentRuntime.dailyReflectionDue(now - 3_600_000L, now))
        assertFalse(CharacterDevelopmentRuntime.dailyReflectionDue(now - 86_399_999L, now))
        assertTrue(CharacterDevelopmentRuntime.dailyReflectionDue(now - 86_400_000L, now))
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("development-daily-evidence-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val role = "growth-daily"
        val first = DevelopmentReflectionGeneration.request(prefs, role)
        assertFalse(CharacterDevelopmentRuntime.dailyReflectionDue(now - 1000L, now))
        val second = DevelopmentReflectionGeneration.request(prefs, role)
        assertTrue(second > first)
        assertEquals(second, DevelopmentReflectionGeneration.pendingGeneration(prefs, role))
    }

}
