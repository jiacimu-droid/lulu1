package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A scheduling projection of innerLife.motives, never another goal ledger. */
internal data class CharacterMotiveReview(val id: String, val dueAt: Instant, val token: String,
                                        val fallback: Boolean = false, val attention: Boolean = false,
                                        val sleepRecovery: Boolean = false) {
    fun attentionEligible(state: JSONObject, now: Instant): Boolean =
        !attention || CharacterMotiveState.active(state.optJSONArray("motives"))
            .firstOrNull { it.optString("id") == id }?.let {
                CharacterMotiveProgress.attentionUntil(it)?.let { until -> !now.isAfter(until) } == true
            } == true

    companion object {
        /**
         * WorkManager/OEM battery restrictions often delay a review well past
         * half an hour. A delayed review only asks the SAME character to assess
         * fresh evidence; it does not execute the originally imagined contact.
         * Retain the bounded window for genuine overnight stale appointments.
         */
        fun tooLateForDedicatedReview(dueAt: Instant, now: Instant): Boolean =
            Duration.between(dueAt, now) > Duration.ofHours(3)

        fun from(motive: JSONObject): CharacterMotiveReview? {
            if (!CharacterMotiveState.isActive(motive)) return null
            val id = motive.optString("id").takeIf(String::isNotBlank) ?: return null
            fun candidate(field: String): CharacterMotiveReview? {
                val at = (if (field == "attentionReviewAt") CharacterMotiveProgress.attentionDueAt(motive)
                    else runCatching { Instant.parse(motive.optString(field)) }.getOrNull()) ?: return null
                val fields = mutableListOf(id, at.toString(), motive.optString("planEvidenceId"),
                    motive.optString("nextStep"), motive.optString("waitingFor"))
                // Keep fingerprints of old, criteria-free plans compatible on upgrade.
                if (motive.optString("successCondition").isNotBlank() || motive.optString("stopCondition").isNotBlank())
                    fields.addAll(listOf(motive.optString("successCondition"), motive.optString("stopCondition")))
                if (motive.optString("completionKind") == "execution") fields.add("execution")
                // A deadline and a repeated-attention slot are actual times,
                // not a copy of mutable strategy prose. Renewing the same slot
                // must not invalidate the still-pending worker or replay a deadline.
                val identity = when (field) {
                    "targetAt", "sleepReviewAt" -> listOf(id, at.toString(), field)
                    "attentionReviewAt" -> listOf(id, at.toString(), field,
                        CharacterMotiveProgress.attentionInterval(motive).toString())
                    else -> fields
                }
                val content = identity.joinToString("\u0000")
                val token = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
                    .let { bytes -> buildString(bytes.size * 2) {
                        val hex = "0123456789abcdef"
                        for (byte in bytes) {
                            val value = byte.toInt() and 0xff
                            append(hex[value ushr 4])
                            append(hex[value and 15])
                        }
                    } }
                return CharacterMotiveReview(id, at, token, field == "fallbackReviewAt",
                    field == "attentionReviewAt", field == "sleepReviewAt")
            }
            val reviewedAt = runCatching { Instant.parse(motive.optString("reviewedAt")) }.getOrNull()
            fun unreviewed(plan: CharacterMotiveReview): Boolean =
                motive.optString("reviewedPlan") != plan.token &&
                    motive.optString("skippedReviewPlan") != plan.token &&
                    (reviewedAt == null || plan.dueAt.isAfter(reviewedAt))
            val attention = candidate("attentionReviewAt")?.takeIf { plan ->
                CharacterMotiveProgress.attentionInterval(motive) != null &&
                    CharacterMotiveProgress.attentionUntil(motive)?.let { !plan.dueAt.isAfter(it) } == true
            }
            return listOfNotNull(candidate("reviewAfter"), candidate("targetAt"), attention)
                .filter(::unreviewed).minByOrNull { it.dueAt } ?: candidate("fallbackReviewAt")
        }

        fun pending(state: JSONObject): List<CharacterMotiveReview> =
            CharacterMotiveState.active(state.optJSONArray("motives")).mapNotNull(::from).sortedBy { it.dueAt }

        /** Same pending slot for native wake and WorkManager; ordinary fallback is not a new alarm. */
        fun nativeCandidate(state: JSONObject, now: Instant): CharacterMotiveReview? =
            pending(state).firstOrNull { !it.fallback && it.attentionEligible(state, now) }

        /** Quiet hours move a review opportunity, without authorizing a social action. */
        fun eligibleAt(due: Instant, policy: ProactivePerceptionPolicy, zone: ZoneId): Instant {
            if (!policy.enforcesQuietHours) return due
            fun quiet(minutes: Int): Boolean {
                val start = policy.quietStartMinutesOfDay
                val end = policy.quietEndMinutesOfDay
                return if (start == end) false else if (start < end) minutes in start until end
                    else minutes >= start || minutes < end
            }
            var at = due.atZone(zone)
            if (!quiet(at.hour * 60 + at.minute)) return due
            at = at.withSecond(0).withNano(0)
            repeat(1_441) {
                at = at.plusMinutes(1)
                if (!quiet(at.hour * 60 + at.minute)) return at.toInstant()
            }
            return due
        }
    }
}

internal object CharacterMotiveReviewScheduler {
    private val submitted = ConcurrentHashMap<String, String>()
    private val nativeAttention = ConcurrentHashMap<String, String>()

    fun schedule(context: Context, role: String, state: JSONObject, force: Boolean = false) {
        val policy = ProactivePerceptionPolicyStore.get(role)
        val now = Instant.now()
        val pending = CharacterMotiveReview.pending(state)
        val native = pending.firstOrNull { !it.fallback && it.attentionEligible(state, now) }
            .takeIf { policy.enabled }
        val nativeSignature = native?.let { it.token + ":" +
            CharacterMotiveReview.eligibleAt(it.dueAt, policy, ZoneId.systemDefault()).toEpochMilli() }
        val previousNative = if (nativeSignature == null) nativeAttention.remove(role)
            else nativeAttention.put(role, nativeSignature)
        // Rearm only when the actual slot changed (including cancellation),
        // not on every inner voice, tool receipt or unrelated state save.
        if (previousNative != nativeSignature) ProactivePerceptionScheduler.scheduleNextDue(context)
        // One earliest dedicated wake for this role, not one loop per goal.
        // Ordinary fallback still rides the existing ordinary perception pulse.
        val next = pending.firstOrNull { !it.fallback }
        if (!policy.enabled || next == null) { submitted.remove(role); return }
        val due = CharacterMotiveReview.eligibleAt(next.dueAt, policy, ZoneId.systemDefault())
        val signature = next.token + ":" + due.toEpochMilli()
        if (!force && submitted[role] == signature) return
        val request = OneTimeWorkRequestBuilder<CharacterMotiveReviewWorker>()
            .setInitialDelay(Duration.between(Instant.now(), due).toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("characterId", role).putString("motiveId", next.id)
                .putString("token", next.token).build()).build()
        // Do not REPLACE an in-flight worker: other goal changes can arrive
        // during a model/tool call and cancel a legitimate ongoing action.
        // Obsolete token-specific workers recheck the current plan before IO.
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-motive-review-$role-${next.token}-${due.toEpochMilli()}", ExistingWorkPolicy.KEEP, request)
        submitted[role] = signature
    }

    /** Native/foreground clock delivers deadlines, explicit reviews and attention
     * slots through the same persisted identity as the WorkManager worker. */
    internal fun nextDedicated(role: String, now: Instant): CharacterMotiveReview? {
        if (!ProactivePerceptionPolicyStore.get(role).enabled) return null
        return CharacterMotiveReview.nativeCandidate(CharacterInnerLifeStore.snapshot(role), now)
    }

    internal fun nextAttention(role: String, now: Instant): CharacterMotiveReview? {
        val policy = ProactivePerceptionPolicyStore.get(role)
        if (!policy.enabled) return null
        val state = CharacterInnerLifeStore.snapshot(role)
        return CharacterMotiveReview.pending(state).firstOrNull {
            it.attention && it.attentionEligible(state, now)
        }
    }

    /** Strict-mode and voluntary attention can share a nearby actual decision. */
    internal fun hasImminentAttention(role: String, now: Instant, horizonMillis: Long): Boolean {
        val policy = ProactivePerceptionPolicyStore.get(role)
        if (!policy.enabled) return false
        val state = CharacterInnerLifeStore.snapshot(role)
        return CharacterMotiveReview.pending(state).any {
            it.attention && it.attentionEligible(state, now) &&
                !it.dueAt.isBefore(now.minusMillis(horizonMillis)) &&
                !it.dueAt.isAfter(now.plusMillis(horizonMillis)) &&
                !CharacterMotiveReview.eligibleAt(it.dueAt, policy, ZoneId.systemDefault())
                    .isAfter(now.plusMillis(horizonMillis))
        }
    }

    fun restore(context: Context) {
        CharacterInnerLifeStore.characterIds().forEach { role ->
            CharacterInnerLifeStore.restoreMotiveFollowUps(role)
            schedule(context, role, CharacterInnerLifeStore.snapshot(role), force = true)
        }
    }
}

class CharacterMotiveReviewWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        initializeBackgroundRuntime(applicationContext)
        val role = inputData.getString("characterId") ?: return Result.failure()
        val id = inputData.getString("motiveId") ?: return Result.failure()
        val token = inputData.getString("token") ?: return Result.failure()
        val policy = ProactivePerceptionPolicyStore.get(role)
        val pending = CharacterMotiveReview.pending(CharacterInnerLifeStore.snapshot(role))
            .firstOrNull { it.id == id && it.token == token } ?: return Result.success()
        if (!policy.enabled) return Result.success()
        val due = CharacterMotiveReview.eligibleAt(pending.dueAt, policy, ZoneId.systemDefault())
        val now = Instant.now()
        if (now.isBefore(due)) return Result.retry()
        val leaseEnded = !pending.attentionEligible(CharacterInnerLifeStore.snapshot(role), now)
        if (leaseEnded || CharacterMotiveReview.tooLateForDedicatedReview(due, now)) {
            // An hours-old check is not an order to contact someone. Retain
            // its still-open motive for ordinary perception, without marking
            // an appraisal that never happened.
            CharacterInnerLifeStore.deferStaleMotiveReview(role, id, token, now)
            return Result.success()
        }
        // The ordinary per-person owner claims the exact plan after checking
        // call/unread ownership. A busy conversation defers, never consumes it.
        ProactivePerceptionRuntime.runDueCycle(applicationContext,
            if (pending.sleepRecovery) "休眠交接补查：之前的目标仍未确认且没有独立复查安排；请依据真实效果、当前时效和等待代价决定可行行动或复查；没有回复不能代替结果"
            else if (pending.attention) "目标高频感知：检查本人目标的时限、实际反馈和上次行动效果，自主选择下一步、续期、降频或暂停；不重复旧动作"
            else "持续动机到期复查：检查本人已保存的下一步、真实结果和新证据，自行选择继续、等待或放下",
            // An authored future review is the role's own chosen wake. Cadence
            // recovery remains a quiet background assessment, not forced online life.
            targetCharacterId = role, force = true,
            preserveOffline = pending.fallback || pending.attention || pending.sleepRecovery,
            motiveReviewId = id, motiveReviewToken = token)
        val remains = CharacterMotiveReview.pending(CharacterInnerLifeStore.snapshot(role))
            .any { it.id == id && it.token == token }
        return if (remains) Result.retry() else Result.success()
    }
}
