package com.jiacimu.lulu.system

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

/** Only user-selected notification packages can schedule a coalesced perception event. */
class LuluNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        connected.value = true
    }

    override fun onListenerDisconnected() {
        connected.value = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        if (item.packageName == packageName) return
        val extras = item.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (com.jiacimu.lulu.AutoLedgerParser.app(item.packageName) != null ||
            com.jiacimu.lulu.BankLedgerParser.mayRead(item.packageName)) {
            val expanded = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
            // The summary and expanded fields can be placeholders. Parse each
            // independently, and only inspect the last row of an inbox.
            val inbox = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            val latest = inbox?.lastOrNull()?.toString().orEmpty()
            if (com.jiacimu.lulu.AutoLedger.notification(applicationContext, item.packageName,
                    title, text, item.key, item.postTime, expanded, latest, item.notification.`when`,
                    summary = item.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                    multiple = (inbox?.size ?: 0) > 1)) return
        }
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
