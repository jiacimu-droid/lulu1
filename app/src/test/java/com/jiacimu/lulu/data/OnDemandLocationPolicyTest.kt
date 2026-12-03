package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.system.LuluLocationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32])
class OnDemandLocationPolicyTest {
    @Test fun automaticEntryPointsNeverAcquireLocationEvenWithAnAllowedCaller() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertNull(LuluLocationProvider.automaticLocation(context) { error("automatic location must not evaluate acquisition permission") })
        assertNull(LuluLocationProvider.automaticLocation(context, precise = true) { error("automatic high accuracy must not run") })
        LuluLocationProvider.requestAutomaticRefresh(context) { error("automatic refresh must not start") }
    }

    @Test fun previouslyEnabledHomeZoneDoesNotRestartOnUpgrade() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("lulu_home_location_awareness_v1", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", true).commit()
        assertFalse(HomeLocationAwareness.settings(context).enabled)
        assertFalse(HomeLocationAwareness.shouldMonitor(context))
        assertFalse(HomeLocationAwareness.setEnabled(context, true))
    }
}
