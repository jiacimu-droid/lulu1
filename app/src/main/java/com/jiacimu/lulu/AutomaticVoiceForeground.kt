package com.jiacimu.lulu

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.Display

/** Automatic chat and meeting speech must not be charged when the app is backgrounded. */
internal object AutomaticVoiceForeground {
    private var installed = false
    private val resumed = mutableSetOf<Activity>()
    private val started = mutableSetOf<Activity>()
    private val onLeaveCallbacks = mutableSetOf<() -> Unit>()

    @Synchronized fun install(context: Context) {
        if (installed) return
        val app = context.applicationContext as? Application ?: return
        installed = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                synchronized(this@AutomaticVoiceForeground) { started.add(activity) }
            }
            override fun onActivityResumed(activity: Activity) {
                synchronized(this@AutomaticVoiceForeground) { resumed.add(activity) }
            }
            override fun onActivityPaused(activity: Activity) {
                val callbacks = synchronized(this@AutomaticVoiceForeground) {
                    resumed.remove(activity)
                    if (resumed.isEmpty()) onLeaveCallbacks.toList() else emptyList()
                }
                callbacks.forEach { it() }
            }
            override fun onActivityStopped(activity: Activity) {
                synchronized(this@AutomaticVoiceForeground) { started.remove(activity) }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                synchronized(this@AutomaticVoiceForeground) {
                    resumed.remove(activity)
                    started.remove(activity)
                }
            }
        })
    }

    @Synchronized fun visible(): Boolean = resumed.isNotEmpty()

    /** Independent local escape guard. A visible owner Activity on display 0
     * must never be ejected by a stale accessibility window from another app. */
    @Synchronized fun ownerActivityVisible(): Boolean = started.any { activity ->
        !activity.isFinishing && !activity.isDestroyed &&
            activity.window.decorView.display?.displayId == Display.DEFAULT_DISPLAY &&
            (activity in resumed || activity.hasWindowFocus())
    }

    /** A really resumed owner Activity, for launches that must carry a foreground origin. */
    @Synchronized fun resumedActivity(): Activity? = resumed.firstOrNull {
        !it.isFinishing && !it.isDestroyed
    }

    @Synchronized fun onBackground(callback: () -> Unit) {
        onLeaveCallbacks.add(callback)
    }
}
