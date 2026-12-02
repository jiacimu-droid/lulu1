package com.jiacimu.lulu.study

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object PomodoroCountdownCompletion {
    internal const val SESSION_ID = "focus_session_id"
    internal const val END_AT = "focus_countdown_end"

    fun schedule(context: Context, timer: PomodoroCompanionPreferences) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val operation = PendingIntent.getBroadcast(context, 0,
            Intent(context, PomodoroCountdownReceiver::class.java)
                .putExtra(SESSION_ID, timer.activeSessionId)
                .putExtra(END_AT, timer.countdownEndAtEpochMillis),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (!timer.countdownRunning || timer.activeSessionId.isBlank() ||
            timer.countdownEndAtEpochMillis <= 0L) {
            manager.cancel(operation)
            return
        }
        val at = timer.countdownEndAtEpochMillis
        if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                return
            } catch (failure: SecurityException) {
                Log.w("PomodoroCountdown", "Exact alarm permission changed", failure)
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    }

    fun restore(context: Context) = PomodoroCompanionSessions.restoreCountdownAlarm(context)
}

class PomodoroCountdownReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val sessionId = intent.getStringExtra(PomodoroCountdownCompletion.SESSION_ID).orEmpty()
        val endAt = intent.getLongExtra(PomodoroCountdownCompletion.END_AT, 0L)
        if (sessionId.isBlank() || endAt <= 0L) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                PomodoroCompanionSessions.initialize(app)
                if (PomodoroCompanionSessions.claimCountdownCompletion(sessionId, endAt))
                    PomodoroMicroRestChime.play(app, MicroRestCue.SessionFinished)
            } finally {
                pending.finish()
            }
        }
    }
}
