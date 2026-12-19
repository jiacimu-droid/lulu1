package com.jiacimu.lulu

import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import kotlinx.coroutines.Dispatchers
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** Each Robolectric activity gets its own lifecycle-bound frame clock. The
 * process-wide Compose dispatcher may still hold a previous Choreographer. */
@OptIn(ExperimentalComposeUiApi::class)
internal class RobolectricComposeFrames(activity: ComponentActivity) {
    private val clock = BroadcastFrameClock()
    val parent = activity.window.decorView.createLifecycleAwareWindowRecomposer(
        Dispatchers.Main.immediate + clock, activity.lifecycle)

    fun settle(layout: () -> Unit = {}) {
        repeat(12) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            clock.sendFrame(SystemClock.elapsedRealtimeNanos())
            layout()
        }
    }
}
