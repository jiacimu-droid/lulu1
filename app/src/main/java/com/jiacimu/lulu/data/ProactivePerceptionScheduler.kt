package com.jiacimu.lulu.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.health.GadgetbridgeHealthStore
import com.jiacimu.lulu.study.StarWishStores
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Durable scheduler for proactive perception.
 *
 * Long-lived background work follows each role's interval. Short online sessions enqueue an
 * independent per-role perception when a relevant unread chat event arrives. Device signals remain
 * context only and never wake a role by themselves.
 */
object ProactivePerceptionScheduler {
    private const val WATCHDOG_WORK = "lulu-perception-watchdog-v2"
    private const val NEXT_DUE_WORK = "lulu-perception-next-due-v2"
    private const val ONLINE_WORK = "lulu-perception-online-v1"
    private const val DUE_TAG = "lulu-perception-due-v3"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduleMutex = Mutex()
    private val bootstrappedReceiptRecovery = AtomicBoolean(false)
    private var foregroundChecks: Job? = null
    @Volatile private var foreground = false
    // A queued WorkManager job is not proof that a user bubble was perceived.
    // Keep a short-lived foreground reader per batch revision, even when a
    // durable job was already marked enqueued in the preferences.
    private val liveChatJobs = mutableMapOf<Pair<String, Long>, Job>()

    @Synchronized fun startForegroundChecks(context: Context) {
        foreground = true
        val app = context.applicationContext
        if (foregroundChecks?.isActive == true) return
        foregroundChecks = scope.launch {
            for (ticket in OnlineChatBatchStore.pendingChats(app)) {
                if (!foreground) break
                val role = ticket.characterId
                if (CompanionPresenceStore.isInCall(role) ||
                    (role.startsWith("resident:") && !CompanionOnlineStore.isOnline(role)) ||
                    (!ticket.manual && !CompanionOnlineStore.hasUnreadPrivateOwnerMessage(role))) continue
                val trigger = if (ticket.manual) "用户手动唤醒 · 恢复未完成的感知"
                    else "在线期间收到私聊新消息"
                ensureForegroundChatReader(app, role, ticket.revision, trigger, !ticket.manual)
            }
            // Force-stop and some OEM cleaners remove alarms but leave the saved due time.
            PerceptionNativeWake.invalidate(app)
            while (true) {
                scheduleNextDue(app)
                delay(30_000L)
            }
        }
    }

    @Synchronized fun stopForegroundChecks() {
        foreground = false
        foregroundChecks?.cancel()
        foregroundChecks = null
    }

    private fun goalWorkName(characterId: String) = "lulu-goal-review-$characterId"

    /**
     * One timed, evidence-gated reappraisal of an existing character desire.
     * Unique REPLACE work prevents duplicate paid calls for the same goal.
     */
    fun scheduleGoalReview(context: Context, characterId: String, intentionId: String,
        at: Instant) {
        if (characterId.isBlank() || intentionId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val delayMs = Duration.between(Instant.now(), at).toMillis().coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "持续目标定时复盘：只检查已保存的目标、真正行为回执和新证据；决定改进、联系、等待或休眠。")
                .putString("characterId", characterId)
                .putString("goalReviewId", intentionId)
                .putLong("goalReviewDueMillis", at.toEpochMilli())
                .putBoolean("force", true)
                .build())
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            goalWorkName(characterId), ExistingWorkPolicy.REPLACE, request)
    }

    fun cancelGoalReview(context: Context, characterId: String) {
        if (characterId.isBlank()) return
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(goalWorkName(characterId))
    }

    /** Restore still-valid intentions after process death or an APK upgrade. */
    private fun restoreGoalReviews(context: Context) {
        CharacterMotiveReviewScheduler.restore(context)
        CharacterLifeStore.states.value.keys.forEach { characterId ->
            val goal = CharacterLifeStore.state(characterId).optJSONObject("intention")
                ?: return@forEach
            val at = runCatching {
                Instant.parse(goal.optString("nextReviewAt"))
            }.getOrNull() ?: return@forEach
            if (goal.optString("stage") !in setOf("paused", "released", "completed")) {
                scheduleGoalReview(context, characterId, goal.optString("createdAt"), at)
            }
        }
    }

    fun schedule(context: Context, recoverReadReceipts: Boolean = true) {
        val appContext = context.applicationContext
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        // Cheap local due check, not a fifteen-minute paid model cadence.
        val watchdog = PeriodicWorkRequestBuilder<ProactivePerceptionWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(Data.Builder().putString("trigger", "后台调度守护").build())
            .build()
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            WATCHDOG_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            watchdog,
        )
        // Restore persisted future plans after boot/app upgrade. No action
        // is dispatched here, and an existing WorkManager job is kept.
        RoleDayScheduleStore.restorePending(appContext)
        scheduleNextDue(appContext)
        restoreGoalReviews(appContext)
        if (recoverReadReceipts && bootstrappedReceiptRecovery.compareAndSet(false, true)) scope.launch {
            restoreReadReceiptWakes(appContext)
        }
    }

    /** A process may stop after storing the real result but before enqueueing
     * its wake. Restore one read-result wake per enabled role, never the tool. */
    internal fun restoreReadReceiptWakes(context: Context) {
        bootstrappedReceiptRecovery.set(true)
        val manager = WorkManager.getInstance(context)
        for (role in MigratedDomainStores.characters.settings.value.keys) {
            if (!ProactivePerceptionPolicyStore.get(role).enabled) continue
            try {
                val inFlight = manager.getWorkInfosByTag(toolResultWakeTag(role))
                    .get(10, TimeUnit.SECONDS).any { !it.state.isFinished }
                if (inFlight) continue
                val pending = pendingToolResult(context, role, recoverableReadsOnly = true) ?: continue
                scheduleToolResultPerception(context, role, pending.id, recoveringWake = true)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                android.util.Log.w("LuluPerception", "读取回执恢复未能登记；普通感知仍可接续", failure)
            }
        }
    }

    /** Receivers hand off durable work before returning; no cold Activity/store assumptions. */
    internal fun enqueueWake(context: Context, restoreSchedule: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(Data.Builder().putString("trigger", "角色时间间隔")
                .putBoolean("restoreSchedule", restoreSchedule).build()).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            if (restoreSchedule) "lulu-perception-restore" else "lulu-perception-native-wake",
            ExistingWorkPolicy.KEEP, request).result.get(8, TimeUnit.SECONDS)
    }

    fun scheduleNextDue(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            try { scheduleMutex.withLock {
                // WorkManager queries run off the UI thread. Never replace a running perception.
                val manager = WorkManager.getInstance(appContext)
                val due = ProactivePerceptionRuntime.nextDueAt(appContext)
                val nativeError = runCatching { PerceptionNativeWake.schedule(appContext, due) }
                    .exceptionOrNull()?.let { "系统唤醒登记失败，保留任务队列：${it.message.orEmpty().take(80)}" }.orEmpty()
                if (due != null && UserInteractionPresenceStore.state.value.appVisible == true) {
                    BackgroundCompanionControl.refresh(appContext)
                }
                val jobs = manager.getWorkInfosByTag(DUE_TAG).get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }
                val legacy = manager.getWorkInfosForUniqueWork(NEXT_DUE_WORK).get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }
                val dueTag = due?.let { "wake-at-${it.toEpochMilli()}" }
                (jobs + legacy).filter { it.state != WorkInfo.State.RUNNING &&
                    (dueTag == null || dueTag !in it.tags) }.forEach { manager.cancelWorkById(it.id) }
                if (due == null || jobs.any { dueTag != null && dueTag in it.tags }) {
                    PerceptionWakePlanStore.recordSchedulingError(nativeError)
                    return@withLock
                }
                val delayMillis = Duration.between(Instant.now(), due).toMillis().coerceAtLeast(0L)
                val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
                    .addTag(DUE_TAG).addTag(checkNotNull(dueTag))
                    .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(Data.Builder().putString("trigger", "角色时间间隔").build())
                    .build()
                manager.enqueueUniqueWork("$NEXT_DUE_WORK-${due.toEpochMilli()}", ExistingWorkPolicy.KEEP, request).result.get(10, TimeUnit.SECONDS)
                PerceptionWakePlanStore.recordSchedulingError(nativeError)
            } } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                PerceptionWakePlanStore.recordSchedulingError("自动唤醒排程未完成：${error.message.orEmpty().take(100)}")
            }
        }
    }

    /**
     * Recover an autonomous *failed model/parse call*, not a legitimate silent
     * decision or a failed external action. The runtime owns the persistent
     * cooldown and will not re-enqueue this recovery if it also fails.
     */
    fun scheduleBackgroundFailureRecovery(
        context: Context, characterId: String, attemptAtMillis: Long, expiredWindowMillis: Long = 0L,
    ) {
        if (characterId.isBlank() || attemptAtMillis <= 0L) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(ProactivePerceptionRecoveryPolicy.RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", ProactivePerceptionRecoveryPolicy.RETRY_TRIGGER)
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putLong("recoverExpiredWindowMillis", expiredWindowMillis)
                .putLong("failedPerceptionAtMillis", attemptAtMillis)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-autonomy-failed-recovery-$characterId-$attemptAtMillis",
            ExistingWorkPolicy.KEEP, request,
        ).result.get(10, TimeUnit.SECONDS)
    }

    /**
     * Read the actual OS work queue (not just our in-memory desired plan).
     * This is a read-only diagnostic for "the character did nothing all afternoon".
     * It never starts a new model call or changes the role's chosen cadence.
     */
    suspend fun backgroundWakeStatus(context: Context): String =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val manager = WorkManager.getInstance(context.applicationContext)
                val dueWork = manager.getWorkInfosByTag(DUE_TAG).get(10, TimeUnit.SECONDS)
                    .filter { !it.state.isFinished }
                val watchdog = manager.getWorkInfosForUniqueWork(WATCHDOG_WORK).get(10, TimeUnit.SECONDS)
                    .filter { !it.state.isFinished }
                val next = ProactivePerceptionRuntime.nextDueAt(context.applicationContext)
                val nextText = next?.atZone(java.time.ZoneId.systemDefault())
                    ?.format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    ?: "当前没有符合条件的普通感知计划"
                val dueStatus = when {
                    dueWork.any { it.state == WorkInfo.State.RUNNING } -> "任务正在执行"
                    dueWork.any { it.state == WorkInfo.State.ENQUEUED } -> "已进入 Android 等待队列"
                    dueWork.any { it.state == WorkInfo.State.BLOCKED } -> "任务被依赖阻塞"
                    next == null -> "无需普通定时任务"
                    else -> "未发现已排队的定时任务（可能正在重排，建议刷新）"
                }
                val watchdogStatus = if (watchdog.isNotEmpty()) "守护任务已登记"
                    else "未发现后台守护任务"
                val resident = BackgroundCompanionControl.status.value.note
                "后台陪伴：$resident；下次预定：$nextText；系统排程：$dueStatus；$watchdogStatus。"
            }.getOrElse { "系统排程读取失败：${it.message.orEmpty().take(100)}" }
        }

    /** Only a confirmed opt-in zone transition can create this wake. */
    internal fun scheduleOwnerLocation(context: Context, characterId: String, evidenceId: String): Boolean {
        if (!HomeLocationAwareness.latestEventAllowed(context, characterId, evidenceId)) return false
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(5_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "现实位置变化：已确认设备出入自设参考范围。结合近期真实交流与原有约定判断是否已提及、是否值得关心；没有提及不等于故意隐瞒，不要求移动中的用户马上回复。")
                .putString("characterId", characterId).putString("interactionEvidenceId", evidenceId)
                .putBoolean("ownerLocationWake", true).putBoolean("force", true).build()).build()
        return runCatching {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "lulu-owner-zone-$characterId-$evidenceId", ExistingWorkPolicy.KEEP, request).result.get(8, TimeUnit.SECONDS)
            true
        }.getOrDefault(false)
    }

    /** One location arrival -> one targeted assessment, without requiring prior online status. */
    fun scheduleWorldArrival(context: Context, characterId: String, evidenceId: String) {
        if (characterId.isBlank() || evidenceId.isBlank()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(3_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "数字世界真实地图到访通知：可自主选择回应、前往、继续活动或安静")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putString("interactionEvidenceId", evidenceId)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-arrival-$characterId", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Preserve each new resident cue without cancelling an in-flight decision.
     * The per-resident runner consumes a snapshot and skips already-read cues. */
    fun scheduleResidentMail(context: Context, characterId: String, evidenceId: String) {
        if (characterId.isBlank() || evidenceId.isBlank()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(12_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "数字人物新私信：来自真实联系人；本人可回复、晚些联系或不回复")
                .putString("characterId", characterId)
                .putString("interactionEvidenceId", evidenceId)
                .putBoolean("force", true)
                .build())
            .build()
        val resident = characterId.startsWith("resident:")
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            if (resident) "lulu-native-mail-$characterId-$evidenceId" else "lulu-native-mail-$characterId",
            if (resident) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * An actual role-authored group bubble offers existing peers ONE bounded
     * independent decision opportunity. Group responses do not re-enqueue the
     * same kind of work, so there is no A→B→A automatic payment loop.
     * WorkManager keeps the cue through a normal background process restart.
     */
    fun scheduleGroupMessageReview(context: Context, senderId: String,
        groupId: String, messageId: String) {
        val app = context.applicationContext
        if (com.jiacimu.lulu.GroupChatRoundCoordinator.pendingGroup(app, groupId)) return
        val group = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == groupId && it.groupChat?.members
                ?.any { member -> member.characterId == senderId } == true
        } ?: return
        val sent = MigratedDomainStores.chat.messages(groupId).value.firstOrNull {
            it.id == messageId && it.sender == LuluChatMessage.Sender.Character &&
                it.authorCharacterId == senderId && it.status == LuluChatMessage.Status.Sent &&
                !it.onBehalfByOwner
        } ?: return
        val names = MigratedDomainStores.characters.settings.value.keys
        val members = GroupSocialOpportunity.recipients(
            group.groupChat ?: return, senderId, names, sent.id)
        val manager = WorkManager.getInstance(app)
        members.forEach { memberId ->
            if (!CharacterPhoneInbox.groupNotifies(app, memberId, groupId)) return@forEach
            val policy = ProactivePerceptionPolicyStore.get(memberId)
            if (!memberId.startsWith("resident:") && !policy.enabled) return@forEach
            val evidenceId = "${messageId}:group:$memberId"
            if (!GroupSocialOpportunity.witnessed(memberId, evidenceId)) return@forEach
            if (memberId.startsWith("resident:") &&
                !CompanionOnlineStore.renewResidentWindow(app, memberId, sent.createdAt)) return@forEach
            val work = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(12_000L, TimeUnit.MILLISECONDS)
                .setInputData(Data.Builder()
                    .putString("trigger", GroupSocialOpportunity.WAKE_TRIGGER)
                    .putString("phoneGroupId", groupId)
                    .putString("characterId", memberId)
                    .putString("interactionEvidenceId", evidenceId)
                    .putBoolean("force", true).build())
                .build()
            manager.enqueueUniqueWork("lulu-group-social-$groupId-$memberId",
                ExistingWorkPolicy.KEEP, work)
        }
    }

    fun scheduleMomentsNotice(context: Context, characterId: String, post: MomentPost) {
        if (!CharacterPhoneInbox.momentsNotify(context, characterId) ||
            !MomentFriendAccess.canView(post, characterId)) return
        val work = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(12_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "朋友圈新动态提醒")
                .putString("characterId", characterId)
                .putString("phoneMomentId", post.id)
                .putString("interactionEvidenceId", "resident-moment:${post.id}:${post.lastActivityAt}")
                .putBoolean("force", true).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-moment-notice-$characterId", ExistingWorkPolicy.KEEP, work)
    }

    fun scheduleOwnerGroup(context: Context, groupId: String) {
        if (!com.jiacimu.lulu.GroupChatRoundCoordinator.recordPending(context, groupId)) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(2_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString("ownerGroupId", groupId).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-owner-group-$groupId", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Legacy API kept only so old code can compile; it never creates an event-triggered model run. */
    fun scheduleSoon(context: Context, trigger: String) {
        scheduleNextDue(context.applicationContext)
    }

    fun scheduleConcernPromise(context: Context, characterId: String) {
        ProactivePerceptionRuntime.markConcernPromisePending(context.applicationContext, characterId)
    }

    fun scheduleManual(context: Context, characterId: String) {
        CompanionOnlineStore.wakeCharacter(
            characterId = characterId,
            reason = CompanionOnlineReason.BackgroundPerception,
            trigger = "用户手动唤醒",
        )
    }

    /** Restore a genuinely missed native promise through the existing role decision.
     * No old alarm is replayed and no automatic message/call is invented.
     * One pending work per role coalesces several missed obligations; the
     * authoritative CommitmentTaskStore supplies their IDs and real receipts. */
    fun scheduleMissedCommitmentReview(context: Context, characterId: String, missedAt: Instant) {
        // Explicit, previously accepted time-bound commitments are not the
        // optional periodic perception subscription. The runtime revalidates
        // actual persisted overdue evidence before making this one decision.
        if (characterId.isBlank()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            // Wait briefly for a just-saving chat turn to release the role
            // mutex, and retry locally rather than losing the duty to that
            // normal conversation's eight-second input quiet window.
            .setInitialDelay(8_000L, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10L, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("characterId", characterId)
                .putString("trigger", "重要事件：系统恢复时发现本人正式约定的执行或结果复查错过原定时刻（原时刻=$missedAt）。" +
                    "这是失败事实，不是新用户请求；读取现存任务ID和回执，自行决定补救、复查、改期或结束。" +
                    "不要直接重放旧闹钟、无证宣称主人已睡或重复创建原约定。")
                .putBoolean("force", true)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-missed-commitment-review-$characterId", ExistingWorkPolicy.KEEP, request)
    }

    /** A character's own appointment is NOT a manual wake initiated by the user. */
    fun scheduleSelfPlanned(context: Context, characterId: String, title: String) {
        CompanionOnlineStore.wakeCharacter(
            characterId = characterId,
            reason = CompanionOnlineReason.BackgroundPerception,
            trigger = "本人日程到点：${title.take(80)}；已到约定时刻，无明确真实阻碍就直接顺势执行",
        )
    }

    fun scheduleOnline(context: Context, characterId: String, trigger: String,
        collectMessages: Boolean = false, requiresUnread: Boolean = false,
        delayMillis: Long = 0L, manualWake: Boolean = false) {
        val batch = if (manualWake) OnlineChatBatchStore.manualWake(context, characterId)
            else OnlineChatBatchStore.next(context, characterId, collectMessages)
        val app = context.applicationContext
        // Submit the live reader before touching WorkManager. Both paths claim
        // the same durable revision under the existing per-role lock.
        if (requiresUnread || manualWake)
            ensureForegroundChatReader(app, characterId, batch.revision, trigger, requiresUnread)
        // This flag is only a scheduling hint, never an acknowledgement of
        // perception. A previously enqueued worker may have been stopped by
        // Android, or may have exited before a later bubble extended this turn.
        OnlineChatBatchStore.markEnqueued(context, characterId, batch.revision)
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10L, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder()
                    .putString("trigger", trigger)
                    .putString("characterId", characterId)
                    .putBoolean("force", true)
                    .putBoolean("requireOnline", true)
                    .putLong("onlineRevision", batch.revision)
                    .putBoolean("requiresUnread", requiresUnread)
                    .build(),
            )
            .addTag("$ONLINE_WORK-chat-$characterId")
            .build()
        try {
            // A newer revision does NOT wait for an old generation or a
            // five-minute life/expiry job to drain a WorkManager chain.
            WorkManager.getInstance(app)
                .enqueueUniqueWork(
                    onlineBatchWorkName(characterId, batch.revision),
                    ExistingWorkPolicy.KEEP, request,
                )
        } catch (error: Exception) {
            OnlineChatBatchStore.unmarkEnqueued(context, characterId, batch.revision)
            throw error
        }
    }

    @Synchronized private fun ensureForegroundChatReader(
        app: Context, characterId: String, revision: Long, trigger: String,
        requiresUnread: Boolean = true,
    ) {
        if (!foreground) return
        val key = characterId to revision
        if (liveChatJobs[key]?.isActive == true) return
        liveChatJobs[key] = scope.launch {
            var perceptionFailed = false
            try {
                // A durable owner-message batch survives an expired online
                // window. Background reflections still require an awake role.
                while ((requiresUnread || CompanionOnlineStore.isOnline(characterId)) &&
                    OnlineChatBatchStore.isCurrent(app, characterId, revision)) {
                    val due = OnlineChatBatchStore.dueAt(app, characterId, revision)
                        ?: return@launch
                    val remaining = due - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    // Composer may finish EARLIER than its 60-second idle
                    // fallback. Re-read the latest durable local deadline;
                    // never hold a paid reply until a stale long sleep ends.
                    delay(remaining.coerceAtMost(500L))
                }
                if ((requiresUnread || CompanionOnlineStore.isOnline(characterId)) &&
                    OnlineChatBatchStore.isCurrent(app, characterId, revision)) {
                    // The durable and foreground workers share the same
                    // atomic batch claim; only one is allowed to read.
                    runCatching {
                        ProactivePerceptionRuntime.runDueCycle(
                            context = app,
                            trigger = trigger,
                            targetCharacterId = characterId,
                            force = true,
                            onlineRevision = revision,
                            requiresUnread = requiresUnread,
                            chatDispatchSource = "应用内调度",
                        )
                    }.onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        perceptionFailed = true
                        if (OnlineChatBatchStore.isCurrent(app, characterId, revision)) {
                            // A provider-confirmed HTTP 400/403/422 cannot be
                            // repaired by replaying the same unread prompt 2s
                            // later. Leave actual user messages unread; the next
                            // new bubble can re-arm their durable window.
                            if (!requiresUnread || PrivateChatModelFailurePolicy.awaitNewUserInput(error)) {
                                OnlineChatBatchStore.parkFailedBatch(app, characterId, revision)
                                CompanionPresenceStore.recordPerceptionAttempt(characterId,
                                    "本轮模型请求失败或结果未知；未自动重发，未读消息保留，等待新消息或手动回复",
                                    Instant.now())
                            } else runCatching { scheduleFailedMessageRetry(app, characterId, revision) }
                                .onFailure { retryError ->
                                    CompanionPresenceStore.recordPerceptionAttempt(
                                        characterId,
                                        "新消息重试排程失败 · ${retryError.message.orEmpty().take(90)}",
                                        Instant.now(),
                                    )
                                }
                        }
                    }
                }
            } finally {
                synchronized(this@ProactivePerceptionScheduler) {
                    liveChatJobs.remove(key)
                    // A fresh user bubble can extend the deadline AFTER this
                    // worker passed its wait but BEFORE it claimed perception.
                    // Re-arm that same revision rather than leaving it waiting
                    // for an unrelated five-minute wake.
                    if (!perceptionFailed && foreground &&
                        (requiresUnread || CompanionOnlineStore.isOnline(characterId)) &&
                        OnlineChatBatchStore.dueAt(app, characterId, revision) != null) {
                        ensureForegroundChatReader(app, characterId, revision, trigger, requiresUnread)
                    }
                }
            }
        }
    }

    private fun onlineBatchWorkName(characterId: String, revision: Long): String =
        "$ONLINE_WORK-chat-$characterId-$revision"

    private fun scheduleFailedMessageRetry(
        app: Context, characterId: String, revision: Long,
    ) {
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(2_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "在线新消息 · 重新尝试上一轮未送达的回复")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putBoolean("requireOnline", true)
                .putLong("onlineRevision", revision)
                .putBoolean("requiresUnread", true)
                .build())
            .addTag("$ONLINE_WORK-chat-$characterId")
            .build()
        // A foreground failure can happen while the original durable worker
        // is already runnable or retrying. Put the fallback behind that worker:
        // success consumes the revision, and exhausted retries fail the chain.
        // If the worker had already exited without reading, the same pending
        // revision can still be picked up by this scheduled fallback.
        WorkManager.getInstance(app).enqueueUniqueWork(
            onlineBatchWorkName(characterId, revision),
            ExistingWorkPolicy.APPEND_OR_REPLACE, request,
        )
    }

    /**
     * A separate, evidence-triggered reflection opportunity. It cannot be swallowed
     * by the ordinary online batch revision being claimed by another worker.
     */
    fun scheduleOnlineReflection(
        context: Context, characterId: String, trigger: String, delayMillis: Long = 45_000L,
    ) {
        if (characterId.isBlank()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", trigger)
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putBoolean("requireOnline", true)
                .putBoolean("respectMessageBuffer", true)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("$ONLINE_WORK-reflection-$characterId", ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Low-urgency life/idea follow-through shares one budget window per role.
     * A real user message, verified new arrival or call event never comes here.
     * Identity includes the next eligible timestamp so a worker currently executing
     * cannot swallow a later deferred follow-through.
     */
    fun scheduleCoalescedLifeReview(
        context: Context, characterId: String, delayMillis: Long, onlineOnly: Boolean,
        eligibleAtMillis: Long, preserveOffline: Boolean = false,
    ) {
        if (characterId.isBlank() || eligibleAtMillis <= 0L) return
        val app = context.applicationContext
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(delayMillis.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", if (onlineOnly) "在线持续感知·合并回顾" else "合并后的自主生活回顾")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putBoolean("requireOnline", onlineOnly)
                .putBoolean("preserveOffline", preserveOffline)
                .putBoolean("respectMessageBuffer", true)
                .build())
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-coalesced-life-$characterId-$eligibleAtMillis", ExistingWorkPolicy.KEEP, request,
        )
    }

    /**
     * Durable fallback for an exact five-minute expiry boundary. The foreground
     * expiry job uses the same decision path; CompanionOnlineStore claims the
     * boundary once so these two paths never cause two paid calls.
     */
    fun scheduleOnlineExpiryDecision(context: Context, characterId: String, untilMillis: Long) {
        if (characterId.isBlank() || untilMillis <= System.currentTimeMillis()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay((untilMillis - System.currentTimeMillis() + 100L).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "五分钟在线到期，自主决定继续醒着或休眠")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putBoolean("preserveOffline", true)
                .putLong("onlineExpiryAtMillis", untilMillis)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-online-expiry-v1-$characterId-$untilMillis", ExistingWorkPolicy.KEEP, request,
        )
    }

    /**
     * Five minutes means leaving live chat, not forgetting a strong emotion.
     * Run at most one low-priority follow-up per 90 minutes; do not reopen the
     * online window or dictate which specific action a character should choose.
     */
    fun scheduleEmotionalAftercare(context: Context, characterId: String, delayMillis: Long = 90_000L) {
        if (characterId.isBlank() || !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        if (!CharacterInnerLifeStore.needsPostOnlineReflection(characterId)) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("lulu_post_online_aftercare_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("scheduled:$characterId", 0L) < 90 * 60_000L) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "强烈情绪的后续整理：从真实经历与未完成心愿里，自主决定反思、沟通、实际行动或安静消化；不要机械写日记或发朋友圈")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                .putBoolean("preserveOffline", true)
                .build())
            .build()
        prefs.edit().putLong("scheduled:$characterId", now).apply()
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-aftercare-$characterId", ExistingWorkPolicy.KEEP, request,
        )
    }

    /**
     * One deferred opportunity for spontaneous reaction to an actual lived
     * event. A queue can collect multiple events without creating a model call
     * per ambient sound, and the user is never auto-contacted by this scheduler.
     */
    fun scheduleResidentEpisodeReview(context: Context, characterId: String, episodeId: String, readyAt: Instant) {
        if (!ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val work = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay((readyAt.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("characterId", characterId)
                .putString("residentEpisodeId", episodeId)
                .putString("trigger", "居民小事到了可以再谈的时候，读取仍存在的真实进度，自主决定继续、暂缓或做别的；没有自动生成对方回复，也不强制联系用户。")
                .putBoolean("force", true).putBoolean("preserveOffline", true).build()).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-resident-episode-$characterId-$episodeId", ExistingWorkPolicy.REPLACE, work)
    }

    /** Durable contract for a verified experience: the callback must still
     * reach the role when its five-minute online lease has ended. The later
     * choice (including silence) remains entirely model-owned. */
    internal fun lifeFollowThroughInput(characterId: String): Data = Data.Builder()
        .putString("trigger", "真实生活后续回想：角色近期亲历事件，自己判断是否观察、阅读、私聊分享、发朋友圈或保持安静；不强制发消息。")
        .putString("characterId", characterId)
        .putBoolean("force", true)
        .putBoolean("preserveOffline", true)
        .build()

    fun scheduleLifeFollowThrough(context: Context, characterId: String) {
        if (characterId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("lulu_life_review_schedule_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last:$characterId", 0L) in 0L until (30L * 60_000L))
            return
        val work = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(75_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(lifeFollowThroughInput(characterId))
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-verified-life-review-$characterId", ExistingWorkPolicy.KEEP, work)
        prefs.edit().putLong("last:$characterId", now).apply()
    }

    /** A committed QQ friend notice enters the recipient's existing decision
     * loop; a pending application is never automatic consent. Multiple notices
     * coalesce, and all unhandled events remain in that role's own timeline.
     */
    /** Event-driven delivery to a resident's phone is NOT the optional
     * generic paid perception interval. Native citizens have periodic
     * perception off by default but must still receive real friend requests,
     * just like real incoming private mail. Non-native roles honor their
     * configured perception switch. */
    internal fun socialNoticeWakeAllowed(characterId: String, intervalEnabled: Boolean): Boolean =
        characterId.startsWith("resident:") || intervalEnabled

    fun scheduleSocialNoticeReview(context: Context, characterId: String, evidenceId: String) {
        if (characterId.isBlank() || evidenceId.isBlank() ||
            !socialNoticeWakeAllowed(characterId,
                ProactivePerceptionPolicyStore.get(characterId).enabled)) return
        val witnessed = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .singleOrNull() ?: return
        if (witnessed.source != "phone:friend" ||
            witnessed.evidenceKind != EventEvidenceKind.Observation) return
        if (characterId.startsWith("resident:") &&
            !CompanionOnlineStore.renewResidentWindow(context, characterId, witnessed.occurredAt)) return
        val work = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(12_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "数字社交真实通知：按本人收到的好友申请或结果，自主决定回应、继续来往或安静；不得替对方同意。")
                .putString("characterId", characterId)
                .putString("interactionEvidenceId", evidenceId)
                .putBoolean("force", true).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-social-notice-$characterId", ExistingWorkPolicy.REPLACE, work)
    }

    /**
     * A genuine undecided personal idea gets one later autonomous reconsideration,
     * not a forced action. All resulting choices still go through the ordinary
     * ProactivePerceptionRuntime decision and ToolRouter executor.
     */
    fun scheduleOwnIdeaFollowThrough(context: Context, characterId: String, requireOnline: Boolean = false) {
        if (characterId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("lulu_own_idea_review_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("scheduled:$characterId", 0L) in 0L until (60L * 60_000L)) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(90_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "角色自己先前有过一种尚未决定的生活念头，重新看看此刻还想不想做；可以执行真实动作、换想法或放下，不要机械照旧做。")
                .putBoolean("requireOnline", requireOnline)
                .putString("characterId", characterId).putBoolean("force", true).build())
            .build()
        prefs.edit().putLong("scheduled:$characterId", now).apply()
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-own-idea-review-$characterId", ExistingWorkPolicy.APPEND_OR_REPLACE, request,
        )
    }

    /**
     * Bounded recovery when a finished online lease left an accepted duty
     * without a durable successor. This also covers rejected continue/invalid
     * online decisions, not just an explicitly chosen sleep.
     * The worker asks the SAME character to decide; it does not fabricate a
     * deadline, message, call, or owner-selected sleep.
     */
    fun scheduleUnfinishedCommitmentRecovery(context: Context, characterId: String) {
        if (characterId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("lulu_sleep_handoff_recovery_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong("scheduled:$characterId", 0L)
        // One extra decision opportunity per hour at most, even if the model
        // or Android continues to reject the same malformed/offline plan.
        if (last > 0L && now - last in 0L until (60L * 60_000L)) return
        val task = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            // A silent autonomous turn may still have a live five-minute online
            // lease. A two-minute worker was skipped as "already online" and
            // never retried, stranding the uncovered responsibility.
            .setInitialDelay(6L, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger",
                    "未完成责任交接恢复：在线窗口结束后仍有未完成的本人承诺缺少真实后续复查。" +
                    "读取原任务ID、执行回执和当前在线状态，由本人选择现在采取实际行动，" +
                    "或用 schedule_commitment_review（也可选择休眠时提交 nextChecks）真实登记未来时刻。" +
                    "不要凭心声自动安排、重发原提醒或假定主人睡着。")
                .putString("characterId", characterId)
                .putBoolean("force", true)
                // This corrective worker must run for an offline role even
                // when it has no unrelated emotional-aftercare motive.
                .putBoolean("preserveOffline", false)
                .build())
            .build()
        if (!prefs.edit().putLong("scheduled:$characterId", now).commit()) return
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-sleep-handoff-recovery-$characterId", ExistingWorkPolicy.REPLACE, task)
    }

    /** One durable handoff to the same role if the original execution leaves a responsibility open. */
    internal fun scheduleImmediateCommitmentReview(context: Context, task: CommitmentTask) {
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(15L, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("characterId", task.characterId)
                .putString("immediateCommitmentId", task.id)
                .putString("trigger",
                    "当下承诺尚待履行或核实，原任务ID=${task.id}。读取原目标、完成条件与实际回执。" +
                    "有可行下一步就当轮行动；有实际完成证据就调用 verify_commitment 核实原任务。" +
                    "如需等待条件或用户协助，保留原责任并说明具体原因，可用 schedule_commitment_review 登记后续。" +
                    "不要复制旧操作、旧截图或重复可能已发出的消息。")
                .putBoolean("force", true)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-immediate-commitment-${task.id}", ExistingWorkPolicy.KEEP, request,
        )
    }

    private fun toolResultWakeTag(characterId: String) = "lulu-tool-result-perception-$characterId"

    /** Resolve the preferred exact receipt, then find the oldest remaining
     * result by its own timeline. Ordinary chats can't push receipts out. */
    internal fun pendingToolResult(context: Context, characterId: String,
        preferredId: String = "", recoverableReadsOnly: Boolean = false,
    ): SharedTimelineEvent? {
        val now = Instant.now()
        val freshnessBoundary = now.minus(Duration.ofHours(24))
        fun pending(events: List<SharedTimelineEvent>, explicit: Boolean): SharedTimelineEvent? {
            val candidates = events.filter { event ->
                event.characterId == characterId && !event.occurredAt.isAfter(now) &&
                    SearchReceiptFeedback.needsImmediatePerception(event) &&
                    (explicit || CharacterPerceptionContext.isPerceptible(event, now)) &&
                    // Historical web content stays historical. A current
                    // image lookup can resume from metadata, not pixels or
                    // a send. Don't bootstrap from old screen/control effects.
                    (!(recoverableReadsOnly || (!explicit && event.occurredAt.isBefore(freshnessBoundary))) ||
                        SearchReceiptFeedback.isStableWebReadReceipt(event) ||
                        (!event.occurredAt.isBefore(freshnessBoundary) &&
                            SearchReceiptFeedback.isStableImageLookupReceipt(event))) &&
                    !PerceptionStimulusLedger.hasSeen(context, characterId, event.id, event.revision) &&
                    !PerceptionStimulusLedger.hasInlineFeedbackDelivered(context, event)
            }
            val live = CharacterPerceptionContext.liveEvidenceIds(characterId, candidates.map { it.id })
            return candidates.filter { it.id in live }.minWithOrNull(
                compareBy<SharedTimelineEvent> { it.occurredAt }.thenBy { it.id })
        }
        if (preferredId.isNotBlank()) {
            pending(SharedExperienceTimeline.eventsByIds(characterId, listOf(preferredId)), true)
                ?.let { return it }
        }
        val pageSize = 128
        var after: SharedExperienceTimeline.ToolResultKey? = null
        while (true) {
            val page = SharedExperienceTimeline.toolResultKeyPage(characterId, now, after, pageSize)
            if (page.isEmpty()) return null
            val unseen = PerceptionStimulusLedger.pendingToolResultKeys(context, characterId, page)
            val revisions = unseen.associate { it.id to it.revision }
            val fresh = SharedExperienceTimeline.eventsByIds(characterId, revisions.keys)
                .filter { event -> event.revision == revisions[event.id] }
            pending(fresh, false)?.let { return it }
            if (page.size < pageSize) return null
            after = page.last()
        }
    }

    /** Inline consumption shares the durable wake budget and exact evidence
     * checkpoint; it does not grant a second budget or acknowledge a receipt. */
    internal fun inlineToolResultAllowed(context: Context, characterId: String,
        event: SharedTimelineEvent): Boolean {
        if (event.characterId != characterId || !ProactivePerceptionPolicyStore.get(characterId).enabled ||
            !SearchReceiptFeedback.needsImmediatePerception(event) ||
            PerceptionStimulusLedger.hasSeen(context, characterId, event.id, event.revision) ||
            PerceptionStimulusLedger.hasInlineFeedbackDelivered(context, event)) return false
        if (event.id !in CharacterPerceptionContext.liveEvidenceIds(characterId, listOf(event.id))) return false
        val store = context.applicationContext.getSharedPreferences("lulu_search_result_reperception_v1", Context.MODE_PRIVATE)
        val from = store.getLong("window:$characterId", 0L)
        val now = System.currentTimeMillis()
        return from > 0L && now >= from && now - from < 5 * 60_000L &&
            "${event.id}:${event.revision}" in store.getStringSet("receipts:$characterId", emptySet()).orEmpty()
    }

    /** Every completed result-bearing search re-enters the ONE ordinary character
     * perception/decision loop, irrespective of whether it began in chat, call or solo life.
     * The durable ToolRouter event is the input; this job is only a wake-up.
     * Bursts coalesce, while recursive searches have a bounded immediate budget.
     * Deferred receipts remain available to normal perception, never marked as seen here. */
    @Synchronized fun scheduleToolResultPerception(
        context: Context, characterId: String, evidenceId: String,
        appendAfterCurrent: Boolean = false,
        recoveringWake: Boolean = false,
    ) {
        if (characterId.isBlank() || evidenceId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .firstOrNull() ?: return
        if (!SearchReceiptFeedback.needsImmediatePerception(event)) return
        // Prioritize the exact new result, then fall back to any remaining
        // recent receipt if that result has already been understood.
        val earliestPending = pendingToolResult(app, characterId, evidenceId) ?: return
        val store = app.getSharedPreferences("lulu_search_result_reperception_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val from = store.getLong("window:$characterId", 0L)
        val inWindow = from > 0L && now >= from && now - from < 5 * 60_000L
        val count = if (inWindow) store.getInt("count:$characterId", 0) else 0
        // Charge the bounded wake budget for distinct evidence revisions, not repeated
        // scheduling of the very same durable receipt by multiple scene adapters.
        val booked = if (inWindow) store.getStringSet("receipts:$characterId", emptySet()).orEmpty() else emptySet()
        val receiptKey = "${earliestPending.id}:${earliestPending.revision}"
        val alreadyBooked = receiptKey in booked
        // Search-after-search may be personally chosen, but never an infinite paid loop.
        val overflow = count >= 3 && !alreadyBooked
        val eligibleAt = if (overflow) from + 5 * 60_000L else now
        // A completed observation is not an optional lifestyle tick. Keep the
        // same receipt-specific wake after the budget window, even if the
        // character has gone offline in the meantime.
        if (!overflow && !alreadyBooked && !store.edit().putLong("window:$characterId", if (inWindow) from else now)
                .putInt("count:$characterId", count + 1)
                .putStringSet("receipts:$characterId", booked + receiptKey).commit()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .addTag(toolResultWakeTag(characterId))
            .setInitialDelay(if (overflow) (eligibleAt - now).coerceAtLeast(100L) else 1_000L,
                TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "本人真实搜索/阅读刚得到执行回执：接续尚未处理的原回执，按原时间理解资料、屏幕观察、行动理由和疑问；历史结果不冒充刚发生，自主决定是否继续或开口，不重复执行旧工具，不把单帧当持续监看。")
                .putString("characterId", characterId)
                .putString("interactionEvidenceId", earliestPending.id)
                .putBoolean("force", true).build())
            .build()
        val operation = WorkManager.getInstance(app).enqueueUniqueWork(
            if (overflow) "lulu-tool-result-perception-$characterId-budget-$eligibleAt"
            else "lulu-tool-result-perception-$characterId",
            // A tool called from a result-perception worker must never
            // REPLACE (cancel) its own still-running parent decision.
            if (recoveringWake || (overflow && !appendAfterCurrent)) ExistingWorkPolicy.KEEP
            else ExistingWorkPolicy.APPEND_OR_REPLACE,
            request)
        // A restore worker must not report done before its replacement wake
        // is durably enqueued. Normal result callbacks stay non-blocking.
        if (recoveringWake) operation.result.get(10, TimeUnit.SECONDS)
    }
    /**
     * One bounded follow-through after a VERIFIED voluntary activity. Uses the
     * very same perception/decision pipeline as chat/world/background life,
     * never a second ad-hoc "cute thought generator". If automatic perception
     * is disabled, no extra AI call is made. 30-minute throttle avoids loops.
     */
    fun scheduleActionFollowThrough(context: Context, characterId: String, activityId: String) {
        if (characterId.isBlank() || activityId.isBlank() ||
            !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("lulu_self_action_reflection_v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("scheduled:$characterId", 0L) in 0L until (30L * 60_000L)) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setInitialDelay(40_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder()
                .putString("trigger", "角色自己刚完成了一次真实自主生活动作，查看已存执行回执和感受；可以继续、改变想法、分享或安静，不得编造新动作。")
                .putString("characterId", characterId)
                .putBoolean("force", true).build())
            .build()
        prefs.edit().putLong("scheduled:$characterId", now).apply()
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-self-action-reflection-$characterId", ExistingWorkPolicy.APPEND_OR_REPLACE, request,
        )
    }

    /**
     * A one-off chance to interpret a recently finished call. It is not an
     * automatic "why did you hang up?" message: the autonomy model may feel
     * something privately, choose another activity, contact the user or stay
     * silent. This must run *after* the call releases ownership of perception.
     */
    fun scheduleInteractionReflection(
        context: Context, characterId: String, evidenceId: String,
        delayMillis: Long = 20_000L,
    ) {
        if (characterId.isBlank() || evidenceId.isBlank()) return
        val app = context.applicationContext
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "新发生的互动体验：电话已结束。请根据已记录的事实与个人经历自行形成感受，并决定是否沟通、继续生活或安静等待；不预设用户动机。证据ID=$evidenceId")
                .putString("characterId", characterId)
                .putString("interactionEvidenceId", evidenceId)
                .putBoolean("force", true)
                .build())
            .build()
        // Coalesce repeated calls per role, keeping the most recent cue.
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lulu-interaction-reflection-$characterId", ExistingWorkPolicy.REPLACE, request,
        )
    }

    /**
     * One bounded recovery opportunity if the first appraisal model returned
     * invalid data. Separate work identity prevents self-cancel of the
     * currently running worker; its evidence is checked again at execution.
     */
    fun scheduleInteractionRetry(context: Context, characterId: String, evidenceId: String) {
        if (characterId.isBlank() || evidenceId.isBlank()) return
        val request = OneTimeWorkRequestBuilder<ProactivePerceptionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(90_000L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString("trigger", "互动事件二次重试：只处理未完成的真实感知，证据ID=$evidenceId")
                .putString("characterId", characterId)
                .putString("interactionEvidenceId", evidenceId)
                .putBoolean("force", true)
                .build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-interaction-retry-$characterId-${evidenceId.hashCode()}",
            ExistingWorkPolicy.KEEP, request,
        )
    }

    fun cancelOnline(context: Context, characterId: String) {
        OnlineChatBatchStore.cancel(context, characterId)
        // Include per-revision chat jobs as well as the legacy per-role chain.
        WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag("$ONLINE_WORK-chat-$characterId")
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork("$ONLINE_WORK-$characterId")
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork("$ONLINE_WORK-reflection-$characterId")
        synchronized(this) {
            liveChatJobs.filterKeys { it.first == characterId }.values.forEach { it.cancel() }
            liveChatJobs.keys.removeAll { it.first == characterId }
        }
        ChatGenerationActivity.clearCharacter(characterId)
    }
}

class ProactivePerceptionWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun getForegroundInfo() = BackgroundCompanionService.workerForegroundInfo(applicationContext)

    override suspend fun doWork(): Result = runCatching {
        initializeBackgroundRuntime(applicationContext)
        ProactivePerceptionRuntime.initialize(applicationContext)
        AutonomousPerceptionAttempts.recoverInterrupted(applicationContext)
        if (inputData.getBoolean("restoreSchedule", false)) {
            ProactivePerceptionScheduler.schedule(applicationContext, recoverReadReceipts = false)
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                ProactivePerceptionScheduler.restoreReadReceiptWakes(applicationContext)
            }
            return@runCatching Result.success()
        }
        val ownerGroupId = inputData.getString("ownerGroupId").orEmpty()
        if (ownerGroupId.isNotBlank()) {
            com.jiacimu.lulu.GroupChatRoundCoordinator.perceive(applicationContext, ownerGroupId)
            ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
            return@runCatching Result.success()
        }
        val trigger = inputData.getString("trigger").orEmpty().ifBlank { "角色时间间隔" }
        val characterId = inputData.getString("characterId")?.takeIf(String::isNotBlank)
        val force = inputData.getBoolean("force", false)
        val phoneMomentId = inputData.getString("phoneMomentId").orEmpty()
        if (phoneMomentId.isNotBlank() && characterId != null) {
            CharacterPhoneInbox.initialize(applicationContext)
            if (!CharacterPhoneInbox.momentsNotify(applicationContext, characterId) ||
                CharacterPhoneInbox.unreadMoments(characterId, 20).none { it.id == phoneMomentId }) {
                return@runCatching Result.success()
            }
            if (characterId.startsWith("resident:")) {
                ResidentDailyDecision.runSocialWake(applicationContext, characterId,
                    inputData.getString("interactionEvidenceId").orEmpty())
            } else {
                ProactivePerceptionRuntime.runDueCycle(applicationContext, "朋友圈新动态提醒",
                    targetCharacterId = characterId, force = true)
            }
            ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
            return@runCatching Result.success()
        }
        val phoneGroupId = inputData.getString("phoneGroupId").orEmpty()
        if (trigger == GroupSocialOpportunity.WAKE_TRIGGER &&
            (characterId == null || phoneGroupId.isBlank() ||
                !CharacterPhoneInbox.groupNotifies(applicationContext, characterId, phoneGroupId))) {
            return@runCatching Result.success()
        }

        if (trigger == "后台调度守护" && characterId == null) HomeLocationAwareness.sampleWhenDue(applicationContext)
        if (inputData.getBoolean("ownerLocationWake", false)) {
            val id = inputData.getString("interactionEvidenceId").orEmpty()
            if (characterId == null || !HomeLocationAwareness.latestEventAllowed(applicationContext, characterId, id)) return@runCatching Result.success()
            val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(id)).firstOrNull()
                ?: return@runCatching Result.success()
            if (PerceptionStimulusLedger.hasSeen(applicationContext, characterId, id, event.revision)) return@runCatching Result.success()
            if (CompanionPresenceStore.isInCall(characterId) ||
                CompanionOnlineStore.unreadChatSnapshot(characterId).text.isNotBlank() ||
                MigratedDomainStores.chat.conversations.value.any { it.characterId == characterId && ChatGenerationActivity.isRunning(it.id) })
                return@runCatching if (runAttemptCount < 2) Result.retry() else Result.success()
            if (!HomeLocationSentinel.shouldWake(applicationContext, characterId, event)) return@runCatching Result.success()
        }
        // An accepted missed alarm must not silently consume its only
        // recovery chance while the owner's primary chat/call is still busy.
        // No model request occurs on these bounded local retry attempts.
        if (characterId != null &&
            trigger.startsWith("重要事件：系统恢复时发现本人正式约定") &&
            (OnlineChatBatchStore.shouldDeferBackgroundWake(applicationContext, characterId) ||
                CompanionPresenceStore.isInCall(characterId))) {
            return@runCatching if (runAttemptCount < 3) Result.retry() else Result.success()
        }
        val requireOnline = inputData.getBoolean("requireOnline", false)
        val requiresUnread = inputData.getBoolean("requiresUnread", false)
        val ownerMessageBatch = requiresUnread && inputData.getLong("onlineRevision", -1L) >= 0L
        val failedExpiry = inputData.getLong("recoverExpiredWindowMillis", 0L)
        val preserveOffline = inputData.getBoolean("preserveOffline", false) || failedExpiry > 0L
        val onlineExpiryAtMillis = inputData.getLong("onlineExpiryAtMillis", 0L)
        val goalReviewId = inputData.getString("goalReviewId").orEmpty()
        val residentEpisodeId = inputData.getString("residentEpisodeId").orEmpty()
        if (residentEpisodeId.isNotBlank() && (characterId == null ||
                !DigitalWorldResidentEpisodeStore.isReady(characterId, residentEpisodeId, Instant.now()))) {
            return@runCatching Result.success()
        }
        if (goalReviewId.isNotBlank()) {
            if (characterId == null ||
                CompanionPresenceStore.isInCall(characterId) ||
                CompanionOnlineStore.unreadChatSnapshot(characterId).text.isNotBlank() ||
                !CharacterLifeStore.claimGoalReview(
                    characterId, goalReviewId, inputData.getLong("goalReviewDueMillis", 0L))) {
                return@runCatching Result.success()
            }
            // At the same five-minute boundary, the existing autonomous
            // online-expiry appraisal already reads this persisted intention.
            // Consume only the duplicate goal check, not another paid call.
            val expiry = CompanionOnlineStore.states.value[characterId]?.onlineUntil
            val dueAt = Instant.ofEpochMilli(inputData.getLong("goalReviewDueMillis", 0L))
            if (GoalFollowUpPolicy.isCoveredByOnlineExpiry(dueAt, expiry, Instant.now())) {
                return@runCatching Result.success()
            }
        }
        val retryEvidenceId = inputData.getString("retryEvidenceId").orEmpty()
        val retryRevision = if (characterId != null && retryEvidenceId.isNotBlank())
            SharedExperienceTimeline.eventsByIds(characterId, listOf(retryEvidenceId))
                .firstOrNull()?.revision ?: 1L else 1L
        if (characterId != null && retryEvidenceId.isNotBlank() &&
            PerceptionStimulusLedger.hasSeen(applicationContext, characterId, retryEvidenceId, retryRevision)) {
            return@runCatching Result.success()
        }
        if ((trigger.startsWith("休眠责任交接失败") ||
                trigger.startsWith("未完成责任交接恢复")) && characterId != null &&
            (CompanionOnlineStore.isOnline(characterId) ||
                CompanionSleepHandoff.uncovered(applicationContext, characterId, Instant.now()).isEmpty())) {
            // The original obligation has already been handed off or the role
            // is awake for a newer event. No duplicate paid decision.
            return@runCatching Result.success()
        }
        if (characterId != null && trigger.startsWith("强烈情绪的后续整理") &&
            RoleDayScheduleStore.ownConcernChecksCoverActive(applicationContext, characterId, Instant.now())) {
            // Follow the role's chosen dates instead of buying an earlier
            // generic aftercare appraisal for these same pending concerns.
            return@runCatching Result.success()
        }
        if (preserveOffline && onlineExpiryAtMillis == 0L &&
            (characterId == null || CompanionOnlineStore.isOnline(characterId) ||
                (failedExpiry == 0L && residentEpisodeId.isBlank() &&
                    !CharacterInnerLifeStore.needsPostOnlineReflection(characterId)) ||
                !ProactivePerceptionPolicyStore.get(characterId).enabled)) {
            return@runCatching Result.success()
        }
        if (requireOnline && (characterId == null ||
                (!ownerMessageBatch && !CompanionOnlineStore.isOnline(characterId)))) {
            ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
            return@runCatching Result.success()
        }
        // A queued call-end/world-interaction reflection is background work,
        // never a substitute for answering a fresh message. Drop this wake
        // when the user has spoken since it was queued; the original timeline
        // event remains available to future low-priority perception.
        val interactionId = inputData.getString("interactionEvidenceId").orEmpty()
        val isSearchWake = trigger.startsWith("本人真实搜索/阅读刚得到执行回执")
        if (isSearchWake && (characterId == null || !ProactivePerceptionPolicyStore.get(characterId).enabled))
            return@runCatching Result.success()
        val searchReceipt = if (isSearchWake && characterId != null) {
            // Multiple receipts may replace one scheduled wake, and its last
            // event might already have been handled by the primary chat. Pick
            // the oldest *remaining* relevant receipt from the canonical
            // timeline instead of silently dropping earlier pending results.
            ProactivePerceptionScheduler.pendingToolResult(applicationContext, characterId, interactionId)
        } else if (characterId != null && interactionId.isNotBlank()) {
            SharedExperienceTimeline.eventsByIds(characterId, listOf(interactionId))
                .firstOrNull(SearchReceiptFeedback::completedEvidence)
        } else null
        val searchReceiptPending = searchReceipt != null
        // Cancelled or withdrawn evidence must never wake a character as though
        // a still-valid search result existed. Normal time-based wake is separate.
        if (isSearchWake && !searchReceiptPending)
            return@runCatching Result.success()
        // Search results are durable stimuli, regardless of who requested them.
        // Do not run a second autonomous decision over a live chat or phone turn.
        if (searchReceiptPending && characterId != null) {
            if (!isSearchWake && PerceptionStimulusLedger.hasSeen(applicationContext,
                    characterId, searchReceipt.id, searchReceipt.revision))
                return@runCatching Result.success()
            val chatBusy = MigratedDomainStores.chat.conversations.value.any {
                it.characterId == characterId && ChatGenerationActivity.isRunning(it.id)
            }
            if (SearchReceiptFeedback.awaitsPrimaryConversation(
                // The previous decision may intentionally have left an owner
                // message unanswered while looking something up. Only a real
                // in-flight owner turn, not that unread message itself, can
                // block its result continuation.
                unread = com.jiacimu.lulu.GroupChatRoundCoordinator.pendingFor(applicationContext, characterId) ||
                    OnlineChatBatchStore.shouldDeferBackgroundWake(applicationContext, characterId),
                inCall = CompanionPresenceStore.isInCall(characterId),
                chatGenerating = chatBusy,
            )) {
                // The user's active conversation owns its response. Do not
                // turn a search wake into an expensive duplicate chat reply.
                // Unacknowledged evidence remains on the timeline.
                // Keep this durable wake pending without a model call; a long
                // conversation must not permanently consume an unseen result.
                return@runCatching Result.retry()
            }
        } else if (characterId != null && interactionId.isNotBlank() &&
            trigger != GroupSocialOpportunity.WAKE_TRIGGER &&
            CompanionOnlineStore.hasUnreadPrivateOwnerMessage(characterId)) {
            // Preserve the existing separate call/world interaction recovery.
            if (!CharacterCausalAppraisalStage.hasCompletedDecision(characterId, interactionId)) {
                ProactivePerceptionScheduler.scheduleInteractionRetry(
                    applicationContext, characterId, interactionId,
                )
            }
            return@runCatching Result.success()
        }
        val onlineRevision = inputData.getLong("onlineRevision", -1L).takeIf { requireOnline && it >= 0L }
        if (requireOnline && characterId != null && onlineRevision != null &&
            !OnlineChatBatchStore.isCurrent(applicationContext, characterId, onlineRevision)) {
            return@runCatching Result.success()
        }
        // Follow the latest deadline, not the first bubble's deadline. The
        // same pending revision may be extended while this worker is asleep.
        // A new typed bubble gets its full eight-second quiet window before perception.
        if (requireOnline && characterId != null && onlineRevision != null) {
            while (true) {
                if ((!ownerMessageBatch && !CompanionOnlineStore.isOnline(characterId)) ||
                    !OnlineChatBatchStore.isCurrent(applicationContext, characterId, onlineRevision ?: 0L)) {
                    return@runCatching Result.success()
                }
                val due = OnlineChatBatchStore.dueAt(applicationContext, characterId, onlineRevision ?: 0L)
                    ?: return@runCatching Result.success()
                val remaining = due - System.currentTimeMillis()
                if (remaining <= 0L) break
                // Pure local timer polling while typing, NEVER a model/API
                // request. Both foreground and OS worker see earlier release.
                kotlinx.coroutines.delay(remaining.coerceAtMost(500L))
            }
        }
        // A separate reflection should not race with the current chat batch:
        // wait until the primary user-message perception has finished, without
        // claiming or consuming that batch itself.
        if (requireOnline && characterId != null &&
            inputData.getBoolean("respectMessageBuffer", false)) {
            // Only the primary chat-batch worker may consume unread messages.
            // A free-running reflection worker must never trigger another
            // 30K-token recall for the same still-unanswered user message.
            if (CompanionOnlineStore.hasUnreadPrivateOwnerMessage(characterId)) {
                return@runCatching Result.success()
            }
            while (true) {
                if (!CompanionOnlineStore.isOnline(characterId)) return@runCatching Result.success()
                val pending = OnlineChatBatchStore.pendingDueAt(applicationContext, characterId)
                val busy = MigratedDomainStores.chat.conversations.value.any {
                    it.characterId == characterId && ChatGenerationActivity.isRunning(it.id)
                } || CompanionPresenceStore.isInCall(characterId)
                if (CompanionOnlineStore.hasUnreadPrivateOwnerMessage(characterId)) {
                    return@runCatching Result.success()
                }
                if (pending == null && !busy) break
                kotlinx.coroutines.delay(1_000L)
            }
        }
        // Only the recipient's own persisted group witness may buy this
        // one-hop opportunity. Recheck after process death/deletion, and never
        // treat an unverified group bubble as a new user private message.
        if (trigger == GroupSocialOpportunity.WAKE_TRIGGER) {
            if (characterId == null ||
                !GroupSocialOpportunity.witnessed(characterId, interactionId)) {
                return@runCatching Result.success()
            }
            if (characterId.startsWith("resident:")) {
                ResidentDailyDecision.runSocialWake(applicationContext, characterId, interactionId)
                ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
                return@runCatching Result.success()
            }
        }
        // A native resident has a real personal phone but no owner-private chat.
        // Its mail/friend event must use the resident's own inexpensive model and
        // shared tool receipts, not the protagonist conversation selector.
        if (characterId != null &&
            ResidentDailyDecision.handlesResidentSocialWake(characterId, trigger)) {
            ResidentDailyDecision.runSocialWake(
                applicationContext, characterId, interactionId)
            ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
            return@runCatching Result.success()
        }
        val immediateCommitmentId = inputData.getString("immediateCommitmentId").orEmpty()
        if (immediateCommitmentId.isNotBlank() && characterId == null)
            return@runCatching Result.success()
        val evaluated = ProactivePerceptionRuntime.runDueCycle(
            context = applicationContext,
            trigger = trigger,
            targetCharacterId = characterId,
            force = force,
            onlineRevision = onlineRevision,
            requiresUnread = requiresUnread,
            preserveOffline = preserveOffline,
            requiredInteractionEvidenceId = if (isSearchWake) searchReceipt?.id
                else inputData.getString("interactionEvidenceId"),
            onlineExpiryAtMillis = onlineExpiryAtMillis,
            immediateCommitmentId = immediateCommitmentId,
            recoverExpiredWindowMillis = failedExpiry,
            failedPerceptionAtMillis = inputData.getLong("failedPerceptionAtMillis", 0L),
            chatDispatchSource = "WorkManager · 第${runAttemptCount + 1}次",
        )
        if (immediateCommitmentId.isNotBlank() && characterId != null && evaluated == 0 &&
            runAttemptCount < 3 && CommitmentTaskStore.active(characterId).any {
                it.id == immediateCommitmentId &&
                    ImmediateCommitmentDecision.readyToReview(it, Instant.now())
            }) return@runCatching Result.retry()
        // One coalesced wake may represent several completed searches. The
        // model considered only the bounded pending input batch; if results
        // remain, reuse the existing budgeted scheduler instead of losing them
        // behind the last replaced wake ticket.
        if (isSearchWake && characterId != null) {
            val next = ProactivePerceptionScheduler.pendingToolResult(
                applicationContext, characterId, searchReceipt?.id.orEmpty())
            if (next != null && ProactivePerceptionPolicyStore.get(characterId).enabled) {
                // A group round, call or newer chat may win the runtime lock after
                // the worker's first check. Retry this ticket, not a new paid queue.
                if (evaluated == 0 || next.id == searchReceipt?.id)
                    return@runCatching Result.retry()
                ProactivePerceptionScheduler.scheduleToolResultPerception(
                    applicationContext, characterId, next.id, appendAfterCurrent = true)
            }
        }
        ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
        Result.success()
    }.getOrElse {
        if (it is kotlinx.coroutines.CancellationException) throw it
        if (PrivateChatModelFailurePolicy.awaitNewUserInput(it)) {
            // Transport may have transmitted a billable request even when the
            // provider returned no body. Never replay it through WorkManager's
            // outer retry layer. Keep the unread user facts, not a stale ticket.
            val failedRole = inputData.getString("characterId").orEmpty()
            if (failedRole.isNotBlank()) {
                inputData.getLong("onlineRevision", -1L).takeIf { revision -> revision >= 0L }
                    ?.let { revision ->
                        OnlineChatBatchStore.parkFailedBatch(applicationContext, failedRole, revision)
                    }
            }
            Result.failure()
        } else if (runAttemptCount < 2) Result.retry() else Result.failure()
    }.also {
        // Even a transient transport error must leave the next native/WorkManager wake intact.
        ProactivePerceptionScheduler.scheduleNextDue(applicationContext)
    }
}

/** The OS can enter here with no Activity and no initialized in-memory stores. */
class ProactivePerceptionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PerceptionNativeWake.invalidate(context.applicationContext)
        handOffPerceptionWake(context, goAsync(), restoreSchedule = false)
    }
}

/** Rebuild the durable watchdog and per-character timer after reboot or cover-install. */
class ProactivePerceptionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            PerceptionNativeWake.invalidate(context.applicationContext)
            if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                BackgroundCompanionControl.refresh(context.applicationContext)
            }
            handOffPerceptionWake(context, goAsync(), restoreSchedule = true)
        }
    }
}

private fun handOffPerceptionWake(context: Context, pending: BroadcastReceiver.PendingResult?, restoreSchedule: Boolean) {
    val app = context.applicationContext
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        try { ProactivePerceptionScheduler.enqueueWake(app, restoreSchedule) }
        catch (error: Exception) { android.util.Log.w("LuluPerception", "Background wake handoff failed", error) }
        finally { pending?.finish() }
    }
}

@Synchronized
internal fun initializeBackgroundRuntime(context: Context) {
    UserDataUpgradeGuard.protectBeforeStoresInitialize(context)
    LuluAppPreferencesStore.initialize(context)
    UserProfileContext.initialize(context)
    UserInteractionPresenceStore.initialize(context)
    LuluRepositories.initialize(context)
    LuluRepositories.lexicon.initialize(context)
    LuluRepositories.worldBook.initialize(context)
    DigitalLifeProfileStore.initialize(context)
    SharedExperienceTimeline.initialize(context)
    MigratedDomainStores.initialize(context)
    // Install the real sticker shelf at app start rather than first model
    // prompt; the background bundled-image import then has time to finish.
    com.jiacimu.lulu.StickerLibraryStore.initialize(context)
    CharacterIdentityStore.initialize(context)
    CharacterInnerLifeStore.initialize(context)
    PerceptionStimulusLedger.initialize(context)
    DigitalWorldStore.initialize(context)
    MomentsStore.initialize(context)
    CompanionPresenceStore.initialize(context)
    CharacterDevelopmentStore.initialize(context)
        com.jiacimu.lulu.data.CharacterLifeStore.initialize(context)
    CharacterDevelopmentRuntime.initialize(context)
    CloudTaskBridge.initialize(context)
    com.jiacimu.lulu.system.LuluDeviceToolBridge.initialize(context)
    CompanionOnlineStore.initialize(context)
    LuluAiServices.initialize(context)
    MemoryModelRuntime.initialize(context)
    ProactivePerceptionPolicyStore.initialize(context)
    StarWishStores.initialize(context)
    GadgetbridgeHealthStore.initialize(context)
    LuluExternalMcp.scheduleHealth(context)
}
