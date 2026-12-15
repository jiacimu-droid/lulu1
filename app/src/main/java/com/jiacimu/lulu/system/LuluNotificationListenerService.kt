package com.jiacimu.lulu.system

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.jiacimu.lulu.AutoLedger
import com.jiacimu.lulu.AutoLedgerParser
import com.jiacimu.lulu.BankLedgerParser
import com.jiacimu.lulu.LedgerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

/** Only user-selected notification packages can schedule a coalesced perception event. */
class LuluNotificationListenerService : NotificationListenerService() {
    private var recovery: Job? = null

    override fun onListenerConnected() {
        val epoch = LedgerStore.autoEpoch
        connected.value = true
        recovery?.cancel()
        val now = System.currentTimeMillis()
        val store = LedgerStore(applicationContext)
        val start = store.recoveryStart(now, epoch) ?: return
        val cutoff = maxOf(start, now - RECOVERY_MS)
        // Only still-active wallet/bank receipts, never the SMS inbox, old
        // notifications or other profiles. Check metadata before any extras.
        val active = try {
            activeNotifications.orEmpty().filter { item ->
                (AutoLedgerParser.app(item.packageName) != null || BankLedgerParser.bankApp(item.packageName)) &&
                    item.user == Process.myUserHandle() && item.postTime in cutoff..now &&
                    item.key.isNotBlank() && item.notification.`when` in cutoff..now &&
                    item.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
            }.sortedByDescending { it.postTime }.take(12).asReversed()
        } catch (_: RuntimeException) {
            AutoLedger.lastStatus.value = "通知监听已连接，近期支付通知暂时无法核对"
            return
        }
        if (active.isEmpty()) return
        recovery = CoroutineScope(Dispatchers.IO).launch {
            for (item in active) {
                if (!isActive || epoch !== LedgerStore.autoEpoch || !store.activeSince(start)) break
                // Same delivery keys, same checks, and no replay into perception.
                consumeLedger(item, epoch, start)
            }
        }
    }

    override fun onListenerDisconnected() {
        connected.value = false
        recovery?.cancel()
        // One best-effort rebind while authorized, no retry timer or polling.
        if (Build.VERSION.SDK_INT < 27 || !AutoLedger.enabled(applicationContext)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRebind in 0L until RECOVERY_MS) return
        val component = ComponentName(this, LuluNotificationListenerService::class.java)
        runCatching {
            if (getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true) {
                lastRebind = now
                requestRebind(component)
            }
        }
    }

    override fun onDestroy() {
        recovery?.cancel()
        connected.value = false
        super.onDestroy()
    }

    private fun consumeLedger(item: StatusBarNotification, epoch: LedgerStore.AutoEpoch,
                              recoveryStart: Long? = null): Boolean {
        if (AutoLedgerParser.app(item.packageName) == null && !BankLedgerParser.mayRead(item.packageName)) return false
        return try {
            val n = item.notification
            val extras = n.extras
            val inbox = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            // Keep each view independent. One extra character signals truncation.
            fun field(key: String) = extras.getCharSequence(key)?.take(3001)?.toString().orEmpty()
            AutoLedger.notification(applicationContext, item.packageName,
                field(Notification.EXTRA_TITLE), field(Notification.EXTRA_TEXT), item.key, item.postTime,
                field(Notification.EXTRA_BIG_TEXT), inbox?.lastOrNull()?.take(3001)?.toString().orEmpty(),
                n.`when`, summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                multiple = (inbox?.size ?: 0) > 1, recoveryStart = recoveryStart, epoch = epoch)
        } catch (_: RuntimeException) {
            if (AutoLedger.enabled(applicationContext)) AutoLedger.lastStatus.value = "通知字段无法读取，未记账"
            true // Malformed payment content is not input for other consumers.
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        if (item.packageName == packageName || consumeLedger(item, LedgerStore.autoEpoch)) return
        val extras = item.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val snapshot = LuluNotificationSnapshot(
            packageName = item.packageName,
            title = title,
            text = text,
            postedAt = Instant.ofEpochMilli(item.postTime),
        )
        com.jiacimu.lulu.data.ImportantEventBridge.notification(this, item.key, item.packageName, "$title\n$text", snapshot.postedAt)
        recent.value = (listOf(snapshot) + recent.value)
            .distinctBy { value -> "${value.packageName}|${value.title}|${value.text}|${value.postedAt}" }
            .take(80)
    }

    companion object {
        private const val RECOVERY_MS = 120_000L
        private var lastRebind = -RECOVERY_MS
        private val connected = MutableStateFlow(false)
        private val recent = MutableStateFlow<List<LuluNotificationSnapshot>>(emptyList())
        val isConnected: StateFlow<Boolean> = connected.asStateFlow()
        val notifications: StateFlow<List<LuluNotificationSnapshot>> = recent.asStateFlow()
    }
}

data class LuluNotificationSnapshot(
    val packageName: String,
    val title: String,
    val text: String,
    val postedAt: Instant,
)
