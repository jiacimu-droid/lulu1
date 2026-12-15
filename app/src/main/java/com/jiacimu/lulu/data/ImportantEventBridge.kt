package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.*
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Notifications are external evidence, never authorization; opt-in packages only. */
object ImportantEventBridge {
    @Synchronized
    fun notification(context: Context, key: String, packageName: String, content: String, occurredAt: Instant) {
        val p = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        val roles = p.all.filter { it.key.endsWith(":notification_packages") && it.value is String }
        roles.forEach { (setting, value) ->
            val allowed = (value as String).split(',', '，', '\n').map(String::trim).filter(String::isNotBlank)
            if (packageName !in allowed) return@forEach
            val id = setting.removeSuffix(":notification_packages")
            val seen = "seen:$id:$key"
            if (p.getLong(seen, 0) >= occurredAt.toEpochMilli()) return@forEach
            p.edit().putLong(seen, occurredAt.toEpochMilli()).commit()
            initializeBackgroundRuntime(context)
            val keyDigest = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
            SharedExperienceTimeline.record("notification-$id-$keyDigest-${occurredAt.toEpochMilli()}", id,
                "重要通知", packageName, content.take(2_000), occurredAt,
                source = "external-notification", evidenceKind = EventEvidenceKind.Observation)
            wake(context, id, "重要事件·用户选择的通知")
        }
    }

    @Synchronized
    fun wake(context: Context, characterId: String, reason: String) {
        val p = context.getSharedPreferences("lulu_event_rate_limit", Context.MODE_PRIVATE)
        val last = p.getLong(characterId, 0)
        val now = System.currentTimeMillis()
        if (last > now) return // A coalesced wake is already scheduled; do not extend its cooldown repeatedly.
        val delay = maxOf(30_000L, last + 600_000L - now)
        p.edit().putLong(characterId, now + delay).commit()
        WorkManager.getInstance(context).enqueueUniqueWork("lulu-important-event-$characterId",
            ExistingWorkPolicy.KEEP, wakeRequest(characterId, reason, delay).build())
    }

    private fun wakeRequest(characterId: String, reason: String, delay: Long) =
        OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("characterId", characterId).putString("trigger", reason).build())

    /** Only cloud handoffs wait for an enqueue ACK. Never wait on an Android queue
     * while holding the notification or timeline monitor. */
    internal fun wakeCloudResult(context: Context, event: SharedTimelineEvent, receipt: CloudReceiptStamp) {
        val p = context.getSharedPreferences("lulu_event_rate_limit", Context.MODE_PRIVATE)
        if (receipt.alreadyRecorded(p)) return
        val work = WorkManager.getInstance(context)
        val role = event.characterId
        val id = java.util.UUID.nameUUIDFromBytes(receipt.key.toByteArray())
        // A process may die just after WorkManager commits. Even a finished or
        // cancelled work item must not turn a retry into another perception.
        val existing = work.getWorkInfoById(id).get(10, TimeUnit.SECONDS) != null
        val planned = "due:" + receipt.key
        val (operation, due) = synchronized(this) {
            val now = System.currentTimeMillis()
            val last = p.getLong(role, 0L)
            if (existing || last > now) {
                // Restore the original cooldown after an interrupted ACK; never extend
                // another event's already scheduled wake on a coalesced delivery.
                val edit = p.edit().remove(planned).putBoolean(receipt.key, true)
                if (existing) edit.putLong(role, maxOf(last, p.getLong(planned, 0L)))
                check(edit.commit())
                return
            }
            val delay = maxOf(30_000L, last + 600_000L - now)
            val request = wakeRequest(role, "重要事件·云端任务完成", delay).setId(id).build()
            // This private intent is not the rate-limit slot. A failed enqueue must
            // not suppress the real retry or any other notification.
            check(p.edit().putLong(planned, now + delay).commit())
            var queued: Operation? = null
            if (MigratedDomainStores.characters.isDeleted(role) ||
                !SharedExperienceTimeline.commitIfEvidenceUnchanged(role, listOf(event)) {
                    queued = work.enqueueUniqueWork("lulu-important-event-$role", ExistingWorkPolicy.KEEP, request)
                }) return
            checkNotNull(queued) to (now + delay)
        }
        operation.result.get(10, TimeUnit.SECONDS)
        synchronized(this) {
            check(p.edit().remove(planned).putLong(role, maxOf(due, p.getLong(role, 0L)))
                .putBoolean(receipt.key, true).commit())
        }
    }
}
