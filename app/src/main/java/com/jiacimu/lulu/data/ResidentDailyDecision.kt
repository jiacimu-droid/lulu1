package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.ai.isDefinitelyRejectedModelRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Duration
import java.time.ZoneId
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Native people get a single bounded model decision per local day, not a
 * replica of the owner's device/screen/perception route. The model chooses
 * optional leisure, one social gesture and private mood; deterministic duty
 * slots continue to execute from confirmed local state with no API call.
 */
internal object ResidentDailyDecision {
    const val SCOPE = "resident_daily"
    private const val PREFS = "lulu_resident_daily_decisions_v1"
    private const val WORK_PERIODIC = "lulu-resident-daily-decision-v1"
    private const val WORK_NOW = "lulu-resident-daily-initial-v1"
    private const val WORK_FIXED = "lulu-resident-daily-at-local-time-v2"
    /** Shared local planning hour. WorkManager is durable but Android may defer its exact delivery. */
    internal val DAILY_PLANNING_TIME: LocalTime = LocalTime.of(8, 0)
    private val residentTurns = KeyedWorkMutex()

    /** Phone stimuli must not be routed through the owner's private-chat conversation list:
     * native residents have a real characterId and phone, but no owner chat thread. */
    internal fun handlesResidentSocialWake(characterId: String, trigger: String): Boolean =
        characterId.startsWith("resident:") &&
            (trigger.startsWith("数字人物新私信") || trigger.startsWith("数字社交真实通知"))

    data class DayRecovery(val day: String, val phase: String, val revision: Int) {
        val label: String get() = when (phase) {
            "uncertain", "requesting" -> "请求结果未知"
            "repair_requesting" -> "结构补正中断或仍在进行"
            "invalid_output" -> "返回内容未能形成有效决定"
            "definite_rejected" -> "请求已被接口拒绝"
            else -> phase
        }
    }

    fun dayRecovery(context: Context, nativeId: String, now: Instant = Instant.now()): DayRecovery? {
        val p = prefs(context)
        val day = date(now)
        if (p.getString("attempt:$nativeId", "") != day || p.contains(dayDecisionKey(nativeId, day))) return null
        val phase = p.getString(dayPhaseKey(nativeId, day), "").orEmpty()
        if (phase !in setOf("uncertain", "requesting", "repair_requesting", "invalid_output", "definite_rejected")) return null
        return DayRecovery(day, phase, p.getInt("manual-retry:$nativeId:$day", 0))
    }


    /** Read-only history of unfinished resident requests. A new local day
     * must not erase the explanation for yesterday's unknown-charge request.
     * This projection never changes a claim, schedules work or replays a tool. */
    data class HistoricalAttempt(
        val scope: String, val occurredAt: Instant, val phase: String,
        val savedDecision: Boolean, val malformedAnswerSaved: Boolean,
        val error: String,
    ) {
        val label: String get() = when (phase) {
            "uncertain", "requesting" -> "请求结果未知"
            "repair_requesting" -> "结构补正结果未知"
            "invalid_output" -> "结构化决定无效"
            "definite_rejected" -> "接口明确拒绝"
            "decided" -> "决定已保存，后续未确认"
            "needs_recovery" -> "执行尚未完成"
            "partial_side_steps", "waiting_partial" -> "独立行动未全部完成"
            "finished_with_agenda_rejections" -> "本人已决定，但部分日程未能排入"
            "finished_with_action_rejections" -> "决定已结算，部分即时行动遭拒绝"
            "source_unavailable" -> "原决定来源已撤回或版本失效，后续未执行"
            else -> "未完成：$phase"
        }
    }

    /** Look up original durable phase keys, not the mutable attempt:<resident>
     * pointer, which necessarily advances on the next day. A removed plan
     * cannot be attributed to a resident from its old key alone, so only
     * currently owned plan IDs may be included. No historical item is offered
     * as permission to retry a paid request or deliver an old message. */
    fun historicalAttempts(context: Context, nativeId: String,
        now: Instant = Instant.now(), maxResults: Int = 6): List<HistoricalAttempt> {
        if (nativeId.isBlank() || maxResults <= 0) return emptyList()
        val p = prefs(context)
        val today = now.atZone(ZoneId.systemDefault()).toLocalDate()
        val unresolved = setOf("requesting", "uncertain", "repair_requesting",
            "invalid_output", "definite_rejected", "decided", "needs_recovery",
            "partial_side_steps", "waiting_partial", "finished_with_agenda_rejections",
            "finished_with_action_rejections", "source_unavailable")
        // A revoked decision or rejected agenda has no same-day recovery
        // control. Show its settled outcome immediately rather than hiding
        // it until midnight; active/uncertain requests keep their existing
        // same-day recovery UI and enter history on following days.
        val sameDaySettled = setOf("source_unavailable", "finished_with_agenda_rejections",
            "finished_with_action_rejections")
        val keys = p.all.keys
        val dailyPrefix = "phase:$nativeId:"
        val daily = keys.asSequence().filter { it.startsWith(dailyPrefix) }
            .mapNotNull { phaseKey ->
                val day = runCatching { LocalDate.parse(phaseKey.removePrefix(dailyPrefix)) }
                    .getOrNull() ?: return@mapNotNull null
                val phase = p.getString(phaseKey, "").orEmpty()
                if (phase !in unresolved || day.isAfter(today) ||
                    (day == today && phase !in sameDaySettled)) return@mapNotNull null
                val suffix = "$nativeId:$day"
                HistoricalAttempt("每日规划",
                    day.atStartOfDay(ZoneId.systemDefault()).toInstant(), phase,
                    p.contains("decision:$suffix"),
                    !p.getString("invalid:$suffix", "").isNullOrBlank(),
                    p.getString("last-error:$suffix", "").orEmpty().take(160))
            }
        val actor = ResidentCharacterBridge.characterId(nativeId)
        val ownedPlans = RoleDayScheduleStore.plans(context, actor).map { it.id }.toSet()
        val duePrefix = "due-phase:execute:"
        val due = keys.asSequence().filter { it.startsWith(duePrefix) }
            .mapNotNull { phaseKey ->
                val key = phaseKey.removePrefix("due-phase:")
                val originKey = "due-origin:$key"
                // New requests retain their owner and original slot even after
                // the owner deletes the mutable calendar entry. Older requests
                // without provenance can only be attributed via a live plan.
                // Never infer ownership from a predictable request ID alone.
                val origin = if (p.contains(originKey)) {
                    val saved = p.getString(originKey, null)?.let {
                        runCatching { JSONObject(it) }.getOrNull()
                    }
                    val planId = saved?.optString("planId").orEmpty()
                    val dueAt = saved?.optString("dueAt")?.let {
                        runCatching { Instant.parse(it) }.getOrNull()
                    }
                    if (saved?.optString("characterId") == actor &&
                        planId.isNotBlank() && dueAt != null &&
                        key == "execute:$planId:$dueAt") planId to dueAt else null
                } else {
                    val body = phaseKey.removePrefix(duePrefix)
                    ownedPlans.asSequence().mapNotNull { planId ->
                        if (!body.startsWith("$planId:")) null
                        else runCatching { Instant.parse(body.removePrefix("$planId:")) }
                            .getOrNull()?.let { planId to it }
                    }.firstOrNull()
                } ?: return@mapNotNull null
                val dueAt = origin.second
                val phase = p.getString(phaseKey, "").orEmpty()
                val dueDay = dueAt.atZone(ZoneId.systemDefault()).toLocalDate()
                if (phase !in unresolved || dueDay.isAfter(today) ||
                    (dueDay == today && phase !in sameDaySettled)) return@mapNotNull null
                HistoricalAttempt("到点复议", dueAt, phase,
                    p.contains("due-decision:$key"),
                    !p.getString("due-invalid:$key", "").isNullOrBlank(),
                    p.getString("due-last-error:$key", "").orEmpty().take(160))
            }
        return (daily + due).sortedByDescending { it.occurredAt }
            .take(maxResults).toList()
    }

    /** Explicit owner action only. Old unknown requests are never auto-bought.
     * Same lock as the ordinary daily worker, so an in-flight response wins
     * before this exact displayed recovery snapshot is compared again. */
    suspend fun retryDayDecision(context: Context, nativeId: String, expected: DayRecovery,
        clock: () -> Instant = Instant::now): Boolean = residentTurns.withLock(ResidentCharacterBridge.characterId(nativeId)) {
        val now = clock() // Re-read after the lock: confirmation may have crossed midnight.
        if (date(now) != expected.day || dayRecovery(context, nativeId, now) != expected) return@withLock false
        val native = DigitalWorldExpansionStore.residents().firstOrNull { it.id == nativeId }
            ?: return@withLock false
        ScopedModelSelections.initialize(context.applicationContext)
        if (runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.isFailure) return@withLock false
        val p = prefs(context)
        val archive = JSONObject().put("day", expected.day).put("phase", expected.phase)
            .put("revision", expected.revision).put("authorizedAt", now.toString())
        for (key in listOf("invalid:$nativeId:${expected.day}", "invalid-reason:$nativeId:${expected.day}",
                "last-error:$nativeId:${expected.day}")) {
            p.getString(key, null)?.let { archive.put(key, it) }
        }
        // A received but malformed first answer is already paid for. An
        // explicitly authorized recovery should correct THAT answer, not buy
        // another initial daily decision. The repair claim remains locked
        // against ordinary workers if this attempt is interrupted again.
        val repairOnly = p.getString("invalid:$nativeId:${expected.day}", "").orEmpty().isNotBlank() &&
            p.getString("invalid-reason:$nativeId:${expected.day}", "").orEmpty().isNotBlank()
        val editor = p.edit()
            .putString("manual-retry-history:$nativeId:${expected.day}:${expected.revision}", archive.toString())
            .putInt("manual-retry:$nativeId:${expected.day}", expected.revision + 1)
        if (repairOnly) editor.putString(dayPhaseKey(nativeId, expected.day), "repair_requesting")
        else editor.remove("attempt:$nativeId")
        check(editor.commit()) { "原请求恢复依据未保存，未重新请求" }
        runOnceLocked(context, native, now, resumeInvalidOnly = repairOnly)
    }

    /** A saved daily decision may have succeeded in arranging the day while
     * one or more independent immediate actions did not complete. Only the
     * ORIGINAL saved choice may be replayed; never buy a second decision here.
     * A snapshot is bound to the local date and recovery counter so a stale
     * confirmation cannot resume another day's resident or an in-flight turn. */
    data class SavedDayRecovery(val nativeId: String, val day: String,
        val phase: String, val recoveries: Int)

    /** Read-only status for the existing resident card; no new task store. */
    fun hasPartialDayActions(context: Context, nativeId: String,
        now: Instant = Instant.now()): Boolean {
        val p = prefs(context)
        val day = date(now)
        return p.getString("attempt:$nativeId", "") == day &&
            p.contains(dayDecisionKey(nativeId, day)) &&
            p.getString(dayPhaseKey(nativeId, day), "") == "partial_side_steps"
    }

    fun savedDayRecovery(context: Context, nativeId: String,
        now: Instant = Instant.now()): SavedDayRecovery? {
        val p = prefs(context)
        val day = date(now)
        if (p.getString("attempt:$nativeId", "") != day ||
            !p.contains(dayDecisionKey(nativeId, day)) ||
            p.getString(dayPhaseKey(nativeId, day), "") != "partial_side_steps" ||
            p.getInt(dayRecoveriesKey(nativeId, day), 0) < MAX_SAVED_DECISION_RECOVERIES ||
            p.getInt("saved-day-manual-resume:$nativeId:$day", 0) > 0) return null
        return SavedDayRecovery(nativeId, day, "partial_side_steps",
            p.getInt(dayRecoveriesKey(nativeId, day), 0))
    }

    /** One explicit owner grant after bounded automatic recovery. Consume it
     * durably before replay, retaining every existing ToolRouter request ID.
     * An unknown-charge model request is never reissued by this route. */
    suspend fun resumeSavedDayDecision(context: Context, expected: SavedDayRecovery,
        clock: () -> Instant = Instant::now): Boolean =
        residentTurns.withLock(ResidentCharacterBridge.characterId(expected.nativeId)) {
            val now = clock()
            if (date(now) != expected.day ||
                savedDayRecovery(context, expected.nativeId, now) != expected)
                return@withLock false
            val native = DigitalWorldExpansionStore.residents()
                .firstOrNull { it.id == expected.nativeId } ?: return@withLock false
            val p = prefs(context)
            check(p.edit()
                .putInt("saved-day-manual-resume:${expected.nativeId}:${expected.day}", 1)
                .putInt(dayRecoveriesKey(expected.nativeId, expected.day),
                    MAX_SAVED_DECISION_RECOVERIES - 1).commit()) {
                "每日已保存决定的人工续接授权未持久化"
            }
            runOnceLocked(context, native, now)
        }

    data class DueRecovery(val planId: String, val characterId: String, val dueAt: Instant,
        val phase: String, val revision: Int)

    fun dueRecovery(context: Context, plan: RoleDayPlan): DueRecovery? {
        val live = RoleDayScheduleStore.plans(context, plan.characterId).firstOrNull {
            it.id == plan.id && it.dueAt == plan.dueAt && it.status in setOf("planned", "due")
        } ?: return null
        val p = prefs(context)
        val key = dueAttemptKey(live)
        if (!p.getBoolean(key, false) || p.contains("due-decision:$key")) return null
        val phase = p.getString("due-phase:$key", "").orEmpty()
        if (phase !in setOf("uncertain", "requesting", "repair_requesting", "invalid_output", "definite_rejected")) return null
        return DueRecovery(live.id, live.characterId, live.dueAt, phase, p.getInt("due-manual-retry:$key", 0))
    }


    /** Explicitly replay a durable choice, never buy a new model response. */
    data class SavedDueRecovery(val planId: String, val characterId: String,
        val dueAt: Instant, val phase: String, val recoveries: Int)

    fun savedDueRecovery(context: Context, plan: RoleDayPlan): SavedDueRecovery? {
        val live = RoleDayScheduleStore.plans(context, plan.characterId)
            .firstOrNull { it.id == plan.id && it.dueAt == plan.dueAt } ?: return null
        val p = prefs(context)
        val key = dueAttemptKey(live)
        val raw = p.getString("due-decision:$key", null) ?: return null
        val choice = runCatching { JSONObject(raw).optString("choice") }.getOrNull()
            ?: return null
        if (choice !in setOf("execute", "reschedule", "cancel", "wait")) return null
        if (live.status !in setOf("planned", "due", "completed") ||
            (live.status == "completed" && (live.repeat != "once" ||
                choice != "execute" || live.resultEvidenceId.isBlank() ||
                SharedExperienceTimeline.eventsByIds(live.characterId,
                    listOf(live.resultEvidenceId)).none { it.id == live.resultEvidenceId })))
            return null
        val phase = p.getString("due-phase:$key", "").orEmpty()
        val recoveries = p.getInt("due-recoveries:$key", 0)
        if (phase !in setOf("decided", "needs_recovery", "partial_side_steps") ||
            recoveries < MAX_SAVED_DECISION_RECOVERIES ||
            p.getInt("due-manual-resume:$key", 0) > 0) return null
        return SavedDueRecovery(live.id, live.characterId, live.dueAt, phase, recoveries)
    }

    suspend fun resumeSavedDueDecision(context: Context, expected: SavedDueRecovery,
        clock: () -> Instant = Instant::now): Boolean {
        val key = "execute:${expected.planId}:${expected.dueAt}"
        return residentTurns.withLock(expected.characterId) {
            val now = clock()
            val plan = RoleDayScheduleStore.plans(context, expected.characterId)
                .firstOrNull { it.id == expected.planId } ?: return@withLock false
            if (now.isBefore(plan.dueAt) || savedDueRecovery(context, plan) != expected ||
                ResidentCharacterBridge.nativeResident(plan.characterId) == null)
                return@withLock false
            val p = prefs(context)
            // Consume the single manual grant BEFORE any side effect. A crash
            // cannot create an unbounded replay loop.
            check(p.edit().putInt("due-manual-resume:$key", 1)
                .putInt("due-recoveries:$key", MAX_SAVED_DECISION_RECOVERIES - 1)
                .commit()) { "已保存决定的人工恢复授权未持久化" }
            runDuePlanLocked(context, plan, now)
        }
    }


    /** A successful cancel/reschedule/wait changes the calendar version.
     * Only its independent steps can be resumed, once, by explicit consent. */
    data class SavedIndependentSideRecovery(
        val planId: String, val characterId: String, val originalDueAt: Instant,
        val liveDueAt: Instant, val liveStatus: String,
        val liveRescheduleCount: Int, val phase: String,
    )

    fun savedIndependentSideRecoveries(context: Context, plan: RoleDayPlan):
        List<SavedIndependentSideRecovery> {
        val live = RoleDayScheduleStore.plans(context, plan.characterId).firstOrNull {
            it.id == plan.id && it.dueAt == plan.dueAt &&
                it.status == plan.status && it.rescheduleCount == plan.rescheduleCount
        } ?: return emptyList()

        val p = prefs(context)
        val markerPrefix = "due-primary-applied:execute:${live.id}:"
        val requestPrefix = "execute:${live.id}:"
        // A process may die after the calendar commit but before the separate
        // phase/marker commit. The calendar's own durable mutation request ID
        // proves exactly which decision changed this slot. Legacy markers
        // remain readable; no model decision or external effect is guessed.
        val keys = (p.all.keys.asSequence().filter { it.startsWith(markerPrefix) }
            .map { it.removePrefix("due-primary-applied:") } +
            sequenceOf(live.lastMutationRequestId).filter { it.startsWith(requestPrefix) })
            .distinct()
        return keys.mapNotNull { key ->
            val originalDueAt = runCatching {
                Instant.parse(key.removePrefix(requestPrefix))
            }.getOrNull() ?: return@mapNotNull null
            if (key != "execute:${live.id}:$originalDueAt") return@mapNotNull null
            val marker = p.getString("due-primary-applied:$key", null)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            val provedByCalendar = live.lastMutationRequestId == key
            if (marker == null && !provedByCalendar) return@mapNotNull null
            if (live.lastMutationRequestId.isNotBlank() && !provedByCalendar)
                return@mapNotNull null
            if (marker != null && (
                marker.optString("characterId") != live.characterId ||
                marker.optString("originalDueAt") != originalDueAt.toString() ||
                marker.optString("liveDueAt") != live.dueAt.toString() ||
                marker.optString("liveStatus") != live.status ||
                marker.optInt("rescheduleCount", -1) != live.rescheduleCount))
                return@mapNotNull null
            if (p.getInt("due-side-manual-resume:$key", 0) != 0)
                return@mapNotNull null
            val choice = p.getString("due-decision:$key", null)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            } ?: return@mapNotNull null
            val wanted = choice.optString("choice")
            if (wanted !in setOf("cancel", "reschedule", "wait") ||
                (marker != null && marker.optString("choice") != wanted) ||
                (choice.optJSONArray("steps")?.length() ?: 0) < 1)
                return@mapNotNull null
            val mutationMatches = when (wanted) {
                "cancel" -> live.status == "cancelled" && live.dueAt == originalDueAt
                "reschedule", "wait" -> live.status == "planned" &&
                    live.dueAt != originalDueAt
                else -> false
            }
            if (!mutationMatches) return@mapNotNull null
            val phase = p.getString("due-phase:$key", "").orEmpty()
            val expectedPhase = if (wanted == "wait") "waiting_partial" else "partial_side_steps"
            // An unfinished "decided" phase is recoverable ONLY when the
            // calendar itself proves that this primary mutation committed.
            if (phase != expectedPhase && !(marker == null && provedByCalendar &&
                    phase == "decided")) return@mapNotNull null
            val evidenceId = "native-wake-${live.id}-${originalDueAt.epochSecond}"
            if (SharedExperienceTimeline.eventsByIds(live.characterId, listOf(evidenceId))
                    .none { it.id == evidenceId && it.source == "resident-due-decision" &&
                        it.revision == 1L }) return@mapNotNull null
            SavedIndependentSideRecovery(live.id, live.characterId, originalDueAt,
                live.dueAt, live.status, live.rescheduleCount, phase)
        }.sortedBy { it.originalDueAt }.toList()
    }

    suspend fun resumeSavedIndependentSideSteps(context: Context,
        expected: SavedIndependentSideRecovery): Boolean {
        val key = "execute:${expected.planId}:${expected.originalDueAt}"
        return residentTurns.withLock(expected.characterId) {
            val live = RoleDayScheduleStore.plans(context, expected.characterId)
                .firstOrNull { it.id == expected.planId } ?: return@withLock false
            if (savedIndependentSideRecoveries(context, live).none { it == expected })
                return@withLock false
            val p = prefs(context)
            val choice = p.getString("due-decision:$key", null)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            } ?: return@withLock false
            val turnId = "native-wake-${expected.planId}-${expected.originalDueAt.epochSecond}"
            // Persist the one-use grant before touching any external tool.
            val partialPhase = if (choice.optString("choice") == "wait")
                "waiting_partial" else "partial_side_steps"
            check(p.edit().putInt("due-side-manual-resume:$key", 1)
                .putString("due-phase:$key", partialPhase).commit()) {
                "旧决定独立步骤授权未保存"
            }
            val total = choice.optJSONArray("steps")?.length() ?: 0
            val complete = executeWakeSteps(context, expected.characterId, choice,
                turnId, initialCompleted = false, causeEvidenceId = turnId) == total
            if (complete) check(p.edit().putString("due-phase:$key",
                if (choice.optString("choice") == "wait") "waiting" else "finished")
                .commit()) { "旧决定独立步骤结果未保存" }
            complete
        }
    }

    suspend fun retryDueDecision(context: Context, expected: DueRecovery,
        clock: () -> Instant = Instant::now): Boolean {
        val key = "execute:${expected.planId}:${expected.dueAt}"
        return residentTurns.withLock(expected.characterId) {
            val now = clock()
            val plan = RoleDayScheduleStore.plans(context, expected.characterId)
                .firstOrNull { it.id == expected.planId } ?: return@withLock false
            if (now.isBefore(plan.dueAt) || dueRecovery(context, plan) != expected ||
                ResidentCharacterBridge.nativeResident(plan.characterId) == null) return@withLock false
            ScopedModelSelections.initialize(context.applicationContext)
            if (runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.isFailure) return@withLock false
            val p = prefs(context)
            val archive = JSONObject().put("phase", expected.phase).put("dueAt", expected.dueAt.toString())
                .put("authorizedAt", now.toString()).put("revision", expected.revision)
            for (field in listOf("due-invalid:$key", "due-invalid-reason:$key", "due-last-error:$key"))
                p.getString(field, null)?.let { archive.put(field, it) }
            val repairOnly = p.getString("due-invalid:$key", "").orEmpty().isNotBlank() &&
                p.getString("due-invalid-reason:$key", "").orEmpty().isNotBlank()
            val editor = p.edit().putString("due-manual-history:$key:${expected.revision}", archive.toString())
                .putInt("due-manual-retry:$key", expected.revision + 1)
            if (repairOnly) editor.putString("due-phase:$key", "repair_requesting")
            else editor.remove(key)
            check(editor.commit()) { "原到期请求恢复依据未保存，未重新请求" }
            runDuePlanLocked(context, plan, now, resumeInvalidOnly = repairOnly)
        }
    }

    private const val MAX_AGENDA_ITEMS = ResidentDailyPolicy.MAX_AGENDA_ITEMS
    private const val MAX_SAVED_DECISION_RECOVERIES = 2
    // A rejected, non-generated request may be retried ONCE only after the
    // configured connection changes. A timeout/5xx never gets this permission.
    private const val MAX_REJECTED_REQUEST_RETRIES = 1
    private fun dayDecisionKey(nativeId: String, day: String) = "decision:$nativeId:$day"
    private fun dayPhaseKey(nativeId: String, day: String) = "phase:$nativeId:$day"
    private fun dayRecoveriesKey(nativeId: String, day: String) = "recoveries:$nativeId:$day"

    private fun dueAttemptKey(plan: RoleDayPlan) = "execute:${plan.id}:${plan.dueAt}"

    /** A persisted choice is only authority for its ORIGINAL source version.
     * The first run may not have recorded its decision card yet; an edited,
     * foreign or withdrawn card must never authorize a later replay. This
     * checks the existing timeline/tombstone, not a second decision store. */
    private fun originalSourceAvailable(characterId: String, eventId: String,
        expectedSource: String): Boolean {
        val current = SharedExperienceTimeline.eventsByIds(characterId, listOf(eventId))
            .firstOrNull()
        if (current != null) return current.source == expectedSource && current.revision == 1L
        return !SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(eventId)
    }

    private fun markSourceUnavailable(p: android.content.SharedPreferences,
        phaseKey: String, errorKey: String) {
        check(p.edit().putString(phaseKey, "source_unavailable")
            .putString(errorKey,
                "原决定来源已编辑、撤回或无法核验；保留原选择与已有回执，未执行后续动作")
            .commit()) { "居民来源失效状态未持久化" }
    }

    /** Persist only a digest, never a credential, to detect an actual model
     * connection change after a definite HTTP rejection. */
    private fun connectionFingerprint(connection: ModelConnection): String {
        val bytes = listOf(connection.baseUrl, connection.model, connection.apiKey)
            .joinToString("\u0000").toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun canRetryRejected(p: android.content.SharedPreferences,
        phaseKey: String, retriesKey: String, fingerprintKey: String,
        fingerprint: String): Boolean =
        p.getString(phaseKey, "") == "definite_rejected" &&
            p.getInt(retriesKey, 0) < MAX_REJECTED_REQUEST_RETRIES &&
            p.getString(fingerprintKey, "")?.isNotBlank() == true &&
            p.getString(fingerprintKey, "") != fingerprint

    /** Claim, phase and immutable request ownership share one durable
     * transaction. Removing a calendar plan must not erase an old paid
     * request's owner or make another resident inherit its history. */
    @Synchronized
    private fun claimDueRequest(p: android.content.SharedPreferences, plan: RoleDayPlan,
        fingerprint: String): Boolean {
        val key = dueAttemptKey(plan)
        val phase = "due-phase:$key"
        val originKey = "due-origin:$key"
        val origin = JSONObject().put("characterId", plan.characterId)
            .put("planId", plan.id).put("dueAt", plan.dueAt.toString()).toString()
        // A corrupt or foreign owner marker must never be overwritten to
        // authorize another model call for the same request identity.
        if (p.contains(originKey) && p.getString(originKey, null) != origin) return false
        if (!p.getBoolean(key, false)) return p.edit()
            .putBoolean(key, true).putString(phase, "requesting")
            .putString(originKey, origin).commit()
        // A malformed first reply has already been received and paid for.
        // Even after a model change, the ordinary worker must not buy a new
        // first decision instead of resuming that reply's correction.
        if (!p.getString("due-invalid:$key", "").isNullOrBlank()) return false
        if (!canRetryRejected(p, phase, "due-rejected-retries:$key",
                "due-rejected-fingerprint:$key", fingerprint)) return false
        return p.edit().putInt("due-rejected-retries:$key",
            p.getInt("due-rejected-retries:$key", 0) + 1)
            .putString(phase, "requesting").putString(originKey, origin).commit()
    }

    @Synchronized
    private fun claimDayRequest(context: Context, nativeId: String, at: Instant,
        fingerprint: String): Boolean {
        val p = prefs(context)
        val today = date(at)
        val phase = dayPhaseKey(nativeId, today)
        val retries = "rejected-retries:$nativeId:$today"
        val rejectedFingerprint = "rejected-fingerprint:$nativeId:$today"
        if (p.getString("attempt:$nativeId", "") != today) return p.edit()
            .putString("attempt:$nativeId", today)
            .putString(phase, "requesting")
            .putInt(retries, 0).remove(rejectedFingerprint).commit()
        if (!p.getString("invalid:$nativeId:$today", "").isNullOrBlank()) return false
        if (!canRetryRejected(p, phase, retries, rejectedFingerprint, fingerprint)) return false
        return p.edit().putInt(retries, p.getInt(retries, 0) + 1)
            .putString(phase, "requesting").commit()
    }

    /** Read-only eligibility for the EXISTING wake and daily catch-up paths.
     * Changing a model does not revive an unknown-charge network request. */
    internal fun hasSafeDueRequestToRetry(context: Context, plan: RoleDayPlan): Boolean {
        if (plan.status !in setOf("planned", "due")) return false
        val p = prefs(context)
        val key = dueAttemptKey(plan)
        if (!p.getBoolean(key, false) || p.contains("due-decision:$key") ||
            !p.getString("due-invalid:$key", "").isNullOrBlank()) return false
        val selected = runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.getOrNull()
            ?: return false
        return canRetryRejected(p, "due-phase:$key", "due-rejected-retries:$key",
            "due-rejected-fingerprint:$key", connectionFingerprint(selected))
    }

    internal fun hasSafeDayRequestToRetry(context: Context, nativeId: String,
        at: Instant): Boolean {
        val p = prefs(context)
        val today = date(at)
        if (p.getString("attempt:$nativeId", "") != today ||
            p.contains(dayDecisionKey(nativeId, today)) ||
            !p.getString("invalid:$nativeId:$today", "").isNullOrBlank()) return false
        val selected = runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.getOrNull()
            ?: return false
        return canRetryRejected(p, dayPhaseKey(nativeId, today),
            "rejected-retries:$nativeId:$today",
            "rejected-fingerprint:$nativeId:$today", connectionFingerprint(selected))
    }

    /** A wait is a decision to RECONSIDER, not permission to run the original
     * action later. Explicit review times belong to the resident's model.
     * Older saved choices may omit one: revisit on the existing next daily
     * planning slot instead of letting a due item disappear permanently.
     * An invalid explicitly requested time must never be silently replaced. */
    internal fun waitReviewAt(choice: JSONObject, now: Instant,
        zone: ZoneId = ZoneId.systemDefault()): Instant? {
        val specified = choice.optString("reviewAt").trim()
        if (specified.isEmpty()) return nextPlanningTime(now.plusSeconds(61), zone)
        return runCatching { java.time.OffsetDateTime.parse(specified).toInstant() }
            .getOrNull()?.takeIf { it.isAfter(now.plusSeconds(60)) }
    }
    internal fun hasSavedDueToResume(context: Context, plan: RoleDayPlan): Boolean {
        // The caller may still hold the old RoleDayPlan object after a cancel
        // or reschedule. That old due-slot cannot be replayed after the owner
        // has changed its version, even when optional side steps failed.
        val live = RoleDayScheduleStore.plans(context, plan.characterId).firstOrNull {
            it.id == plan.id && it.dueAt == plan.dueAt &&
                it.status in setOf("planned", "due", "completed")
        } ?: return false
        val p = prefs(context)
        val key = dueAttemptKey(live)
        val raw = p.getString("due-decision:$key", null) ?: return false
        // A completed primary can still have unprocessed independent steps.
        // Only a settled one-shot execute choice is eligible; cancelled,
        // rescheduled and unrelated completed plans never regain authority.
        if (live.status == "completed" && (live.repeat != "once" ||
                live.resultEvidenceId.isBlank() ||
                runCatching { JSONObject(raw).optString("choice") }.getOrNull() != "execute"))
            return false
        return p.getString("due-phase:$key", "") in setOf("decided", "needs_recovery", "partial_side_steps") &&
            p.getInt("due-recoveries:$key", 0) < MAX_SAVED_DECISION_RECOVERIES
    }

    /** A saved model choice can be resumed after a process death without buying
     * another model response. An unanswered/uncertain request never implies
     * permission to re-issue the same chargeable call. */
    internal fun hasSavedDayToResume(context: Context, nativeId: String, at: Instant): Boolean {
        val p = prefs(context)
        val day = date(at)
        return p.contains(dayDecisionKey(nativeId, day)) &&
            p.getString(dayPhaseKey(nativeId, day), "") in setOf("decided", "partial_side_steps") &&
            p.getInt(dayRecoveriesKey(nativeId, day), 0) < MAX_SAVED_DECISION_RECOVERIES
    }

    @Volatile private var appContext: Context? = null

    fun planForApp(residentId: String, at: Instant): JSONObject? =
        appContext?.let { planFor(it, residentId, at) }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun date(at: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        at.atZone(zone).toLocalDate().toString()

    fun attemptedToday(context: Context, residentId: String, at: Instant = Instant.now()): Boolean =
        prefs(context).getString("attempt:$residentId", "") == date(at)

    fun planFor(context: Context, residentId: String, at: Instant): JSONObject? = runCatching {
        val root = JSONObject(prefs(context).getString("plan:$residentId", "{}").orEmpty())
        root.takeIf { it.optString("date") == date(at) }
    }.getOrNull()

    /** Planned actions use the same shared calendar / wake / receipt store as other characters. */
    internal fun agendaTime(at: Instant, clock: String, zone: ZoneId = ZoneId.systemDefault()): Instant? {
        val time = runCatching { LocalTime.parse(clock.trim()) }.getOrNull() ?: return null
        val target = at.atZone(zone).toLocalDate().atTime(time).atZone(zone).toInstant()
        return target.takeIf { it.isAfter(at.plusSeconds(90)) }
    }

    internal fun nextPlanningTime(now: Instant, zone: ZoneId = ZoneId.systemDefault()): Instant {
        var next = now.atZone(zone).toLocalDate().atTime(DAILY_PLANNING_TIME).atZone(zone)
        if (!next.toInstant().isAfter(now)) next = next.plusDays(1)
        return next.toInstant()
    }

    /** A running KEEP worker cannot enqueue itself under the same name.
     * Recovery generation is already bounded by MAX_SAVED_DECISION_RECOVERIES. */
    internal fun catchupWorkName(now: Instant, savedRecovery: Int?): String =
        "${WORK_FIXED}-catchup-${date(now)}" +
            (savedRecovery?.let { "-saved-$it" }.orEmpty())

    private val residentAgendaActions = setOf(
        "send_character_message", "send_friend_request", "respond_friend_request",
        "send_group_message", "publish_moment", "digital_world_action", "play_solo_game",
        "invite_duel_game", "respond_duel_invite",
    )

    /** Preserve model-selected targets and destinations in the SAME args checked at execution.
     * A top-level agenda target otherwise exists only in plan metadata, leaving the
     * scheduled ToolRouter call with no recipient or a mismatched location.
     * This never grants permission: canBegin and ToolRouter revalidate at due time.
     */
    internal fun agendaArgs(action: String, row: JSONObject): JSONObject {
        val args = row.optJSONObject("activityArgs")?.let { JSONObject(it.toString()) } ?: JSONObject()
        args.remove("planId")
        if (action in setOf("send_character_message", "send_friend_request", "invite_duel_game")) {
            val target = row.optString("targetCharacterId").trim()
                .ifBlank { args.optString("targetCharacterId").trim() }
            if (target.isNotBlank()) args.put("targetCharacterId", target)
        }
        if (action == "digital_world_action" &&
            args.optString("worldAction") == "visit_public_place") {
            val place = row.optString("locationCode").trim()
                .ifBlank { args.optString("locationCode").trim()
                    .ifBlank { args.optString("location").trim() } }
            if (place.isNotBlank()) args.put("locationCode", place)
        }
        return args
    }

    /** Model plans are proposed intentions, not actions. Registry and social facts own validity. */
    // The failure receipt uses a suspendable performance repository. Keep it
    // in the caller's Worker coroutine instead of launching detached logging.
    /** A structurally valid resident proposal may still be rejected by live
     * contact, world, or scheduling authority. Never silently discard that
     * choice: the original daily decision remains saved, while EACH rejected
     * agenda item receives its own stable, role-owned factual receipt.
     * Replaying a saved decision uses the same evidence ID, not a new event.
     * This does not automatically reinterpret the resident's intent or buy
     * another model response. */
    internal suspend fun saveAgenda(context: Context, native: DigitalWorldResident, proposal: JSONObject,
        at: Instant, decisionAt: Instant = at,
        sourceEvidence: SharedTimelineEvent? = null): List<RoleDayPlan> {
        val actor = ResidentCharacterBridge.characterId(native.id)
        val agenda = proposal.optJSONArray("agenda") ?: return emptyList()
        // visibleContacts is a bounded prompt/UI list, NOT the permission authority.
        // A real contact beyond its first 16 entries is still allowed to plan.
        // The executor will recheck live permission at the actual due time.
        // The owner may change the global budget after this day's paid
        // decision. Replay must use the budget accepted WITH that decision,
        // rather than reject a formerly valid saved row as a new violation.
        val decisionBudgetKey = "agenda-budget:${native.id}:${date(decisionAt)}"
        val agendaLimit = prefs(context)
            .getInt(decisionBudgetKey, ResidentDailyPolicy.maxAgendaItems(context))
            .coerceIn(0, MAX_AGENDA_ITEMS)
        val saved = mutableListOf<RoleDayPlan>()
        val decisionId = "native-daily-${native.id}-${date(at)}"
        fun reject(index: Int, row: JSONObject?, reason: String) {
            val rejectedId = "$decisionId-agenda-rejected-$index"
            // The first settled rejection owns this row's outcome. Replaying
            // the same paid choice cannot rewrite its timestamp/revision or
            // convert a withdrawn receipt into permission to schedule it.
            if (SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(rejectedId)) return
            val title = row?.optString("title").orEmpty().trim().take(95)
            val action = row?.optString("activityAction").orEmpty().trim().take(80)
            val recordRejection = {
                SharedExperienceTimeline.record(
                eventId = rejectedId,
                characterId = actor,
                channel = "原住民·每日自我安排",
                speaker = "日程执行器",
                content = "本人计划的第${index + 1}项未排入日程；活动=${title.ifBlank { "未提供" }}；预选动作=${action.ifBlank { "未提供" }}；原因=$reason。未执行原活动，不能当成居民主动取消或完成。",
                occurredAt = at,
                triggerExtraction = false,
                source = "resident-agenda-rejected",
                evidenceKind = EventEvidenceKind.Observation,
                taskId = decisionId,
                )
            }
            if (sourceEvidence == null) recordRejection()
            else SharedExperienceTimeline.commitIfEvidenceUnchanged(actor,
                listOf(sourceEvidence), recordRejection)
        }
        for (index in 0 until agenda.length()) {
            // Source edits and withdrawals are serialized with each calendar write.
            if (sourceEvidence != null && !SharedExperienceTimeline.commitIfEvidenceUnchanged(
                    actor, listOf(sourceEvidence)) {}) break
            // A live permission/resource rejection is a settled fact for the
            // original choice. If a later replay finds permission restored,
            // only a NEW resident decision may schedule that previously
            // rejected action. Withdrawal hides the evidence, not the fact
            // that the old request was already settled.
            if (SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(
                    "$decisionId-agenda-rejected-$index")) continue
            val row = agenda.optJSONObject(index)
            if (index >= agendaLimit) {
                reject(index, row, "超过主人设置的每位居民每日${agendaLimit}项排程上限")
                continue
            }
            if (row == null) {
                reject(index, null, "日程项不是对象")
                continue
            }
            val action = CapabilityRegistry.scheduledActionName(row.optString("activityAction"))
            if (action !in residentAgendaActions) {
                reject(index, row, "预选动作不是居民可排程的真实工具")
                continue
            }
            // A recovered decision keeps the time at which its HH:mm was chosen.
            // Never reinterpret a saved 09:00 slot relative to a 10:00 replay.
            val dueAt = agendaTime(decisionAt, row.optString("at"))
            if (dueAt == null) {
                reject(index, row, "预选时间无效或已经过去")
                continue
            }
            val title = row.optString("title").trim().take(95)
            val intent = row.optString("intent").trim().take(270)
            if (title.length < 2 || intent.length < 3) {
                reject(index, row, "活动名称或本人动机不完整")
                continue
            }
            // Keep target/location in the persisted tool arguments, not only in plan metadata.
            val params = agendaArgs(action, row)
            // The original calendar row is authoritative even if the resident
            // has since lost contact permission, the slot passed or the owner
            // cancelled it. Replaying the saved decision must not resurrect it
            // or invent a new rejection for an already recorded plan.
            val target = params.optString("targetCharacterId").trim()
            val previouslyArranged = RoleDayScheduleStore.plans(context, actor).firstOrNull {
                it.originEvidenceId == decisionId && it.originEvidenceRevision == 1L &&
                    it.dueAt == dueAt && it.activityAction == action &&
                    it.title == title && it.intent == intent &&
                    it.activityArgs == params.toString()
            }
            // A real friend request made after the morning decision supersedes
            // an unexecuted plan for the same pair. The original plan remains
            // in durable history as cancelled, never as a newly sent request.
            // A saved-day replay must not resurrect a stale application.
            val alreadyRequested = action == "send_friend_request" &&
                (MomentFriendAccess.areFriends(actor, target) ||
                    CharacterFriendRequests.historyFor(actor).any { request ->
                        request.status == "pending" &&
                            setOf(request.fromId, request.toId) == setOf(actor, target)
                    })
            if (alreadyRequested) {
                if (previouslyArranged != null &&
                    previouslyArranged.status in setOf("planned", "due")) {
                    val cancelStaleRequest: () -> Unit = {
                        RoleDayScheduleStore.cancel(
                            context, actor, previouslyArranged.id,
                            "双方已成为好友或已有真实好友申请，原定申请不再执行", at,
                            expectedDueAt = previouslyArranged.dueAt,
                        )
                    }
                    if (sourceEvidence == null) cancelStaleRequest()
                    else SharedExperienceTimeline.commitIfEvidenceUnchanged(actor,
                        listOf(sourceEvidence), cancelStaleRequest)
                } else if (previouslyArranged == null) {
                    reject(index, row, "双方已经是好友或已有待处理好友申请")
                }
                continue
            }
            if (previouslyArranged != null) {
                saved += previouslyArranged
                continue
            }
            // If the process died before this row was saved and its original
            // time has passed, do not quietly schedule a late external action.
            if (!dueAt.isAfter(at.plusSeconds(60))) {
                reject(index, row, "原决定的活动时刻已过去，未补发或擅自改期")
                continue
            }
            if (action in setOf("send_character_message", "send_friend_request", "invite_duel_game") &&
                (!ResidentSocialMailbox.canContact(actor, target) || target == actor)) {
                reject(index, row, "当前没有对目标角色的真实联系权限")
                continue
            }
            if (action == "respond_friend_request" &&
                CharacterFriendRequests.pendingFor(actor).none {
                    it.id == params.optString("requestId")
                }) {
                reject(index, row, "原好友申请已不再待处理")
                continue
            }
            if (action == "send_group_message") {
                val group = params.optString("groupId")
                if (group.isBlank() || MigratedDomainStores.chat.conversations.value.none {
                    it.id == group && it.groupChat?.members?.any { member -> member.characterId == actor } == true
                }) {
                    reject(index, row, "角色当前不是该群成员或群聊已失效")
                    continue
                }
            }
            val location = params.optString("locationCode").ifBlank {
                row.optString("locationCode").ifBlank { params.optString("location") }
            }.takeIf { requested -> DigitalWorldPublicPlaces.all.any { it.code == requested } }.orEmpty()
            val worldAction = params.optString("worldAction")
            if (action == "digital_world_action" && (worldAction !in setOf(
                "visit_public_place", "interact_resident", "visit_resident_home",
                "use_location", "observe_scene", "go_home", "build_home_item", "move_home_item",
                "remove_home_item"))) {
                reject(index, row, "世界动作不存在或不受支持")
                continue
            }
            if (action == "digital_world_action" && worldAction == "observe_scene" &&
                DigitalWorldLifeEventStore.observableScenes(actor, at)
                    .none { it.incidentId == params.optString("incidentId").trim() }) {
                reject(index, row, "观察对象不是本人当前位置刚出现的真实场景")
                continue
            }
            if (action == "digital_world_action" && worldAction == "build_home_item" &&
                (params.optString("name").isBlank() ||
                    params.optString("appearance").isBlank())) {
                reject(index, row, "家具名称或外观参数不完整")
                continue
            }
            if (action == "digital_world_action" && worldAction in setOf(
                    "move_home_item", "remove_home_item") &&
                DigitalWorldStore.itemsAtHome(actor).none { it.id == params.optString("itemId") }) {
                reject(index, row, "所选家具已不属于本人或已不存在")
                continue
            }
            if (action == "digital_world_action" && worldAction == "move_home_item" &&
                params.optString("position").isBlank()) {
                reject(index, row, "家具移动位置未提供")
                continue
            }
            if (action == "digital_world_action" && worldAction == "visit_public_place" &&
                location.isBlank()) {
                reject(index, row, "目标公共地点不存在")
                continue
            }
            if (action == "invite_duel_game" &&
                (com.jiacimu.lulu.games.GameInvitationCatalog.title(params.optString("gameId")) == null ||
                    params.optString("text").isBlank())) {
                reject(index, row, "人物对战的游戏ID或邀请正文无效")
                continue
            }
            if (action == "respond_duel_invite" &&
                (params.optString("challengeId").isBlank() ||
                    params.optString("decision") !in setOf("accept", "decline"))) {
                reject(index, row, "人物对战回应参数无效")
                continue
            }
            if ((action in setOf("send_group_message", "publish_moment") &&
                    params.optString("text").isBlank()) ||
                (action == "send_character_message" &&
                    ResidentMessageBubbles.contractError(params) != null)) {
                reject(index, row, "预选消息正文或气泡结构无效")
                continue
            }
            if (action == "digital_world_action" && worldAction == "interact_resident") {
                val invalidInteraction = DigitalWorldResidentInteractionRuntime.interactionContractError(params)
                if (invalidInteraction != null) {
                    reject(index, row, "预选居民互动参数无效：${invalidInteraction}")
                    continue
                }
                if (DigitalWorldExpansionStore.residents().none { it.id == params.optString("itemId") }) {
                    reject(index, row, "互动目标居民已不存在")
                    continue
                }
            }
            val targetResident = if (action == "digital_world_action" &&
                worldAction == "interact_resident") params.optString("itemId") else ""
            val result = runCatching {
                var arranged: RoleDayPlan? = null
                val arrangeOnce = {
                    arranged = RoleDayScheduleStore.arrange(context, actor, title, intent, dueAt, at,
                        activityAction = action, activityArgs = params,
                        targetCharacterId = if (action == "send_character_message") target else "",
                        targetResidentId = targetResident, locationCode = location,
                        selfInitiated = true, originEvidenceId = decisionId,
                        originEvidenceRevision = 1L)
                }
                if (sourceEvidence == null) arrangeOnce()
                else SharedExperienceTimeline.commitIfEvidenceUnchanged(actor,
                    listOf(sourceEvidence), arrangeOnce)
                arranged
            }.onFailure { error ->
                reject(index, row, "排程持久化或资源检查失败：${error.message.orEmpty().take(140)}")
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界居民日程", title = "${native.name}的活动没有排入日程",
                    message = error.message.orEmpty().take(180))
            }.getOrNull()
            if (result != null) saved += result
        }
        return saved
    }

    internal val wakeTools = setOf("set_social_notifications", "like_moment", "comment_moment", "send_friend_request",
        "respond_friend_request", "send_character_message", "publish_moment",
        "send_group_message", "create_group_chat", "play_solo_game", "digital_world_action",
        "invite_duel_game", "respond_duel_invite", "reschedule_personal_activity", "cancel_personal_activity")

    /** The existing native executor menu is intentionally the whole resident scope.\n     * One optional attention request per new personal decision, never on replay or repair. */
    private suspend fun decisionAttention(context: Context, role: String, scene: String, trace: String,
        hints: String): String {
        val route = com.jiacimu.lulu.ai.ToolDecision.route(context, role, scene, "", trace,
            opportunityHints = hints, sceneAllowedTools = wakeTools) ?: return ""
        // Native daily agendas and due choices retain their complete local catalogue.
        // Candidate scores are advisory, not authorization or a new action schema.
        return "\n【本人当前优先考虑的能力资料】" + route.tools.joinToString("、") + "\n" +
            route.motiveContext(canExpand = false)
    }

    /** Project the executable resident catalogue into BOTH regular and due decisions. */
    internal fun wakeToolContext(catalog: String): String = catalog.lineSequence().filter { line ->
        val name = line.trimStart().removePrefix("- ").substringBefore("，").substringBefore("：")
        name in wakeTools
    }.joinToString("\n")

    /** Side actions share the resident's wake decision and original model
     * connection. Real tools keep individual idempotent receipts. Side actions
     * are never allowed to inherit the due activity's planId.
     */
    private suspend fun executeWakeStepsReport(context: Context, role: String,
        decision: JSONObject, turnId: String, initialCompleted: Boolean = true,
        causeEvidenceId: String = "",
        groupNoticeFollowUp: Boolean = false): OrderedCharacterActionReport {
        val original = decision.optJSONArray("steps")
            ?: return OrderedCharacterActionReport(emptyList(), false)
        val steps = JSONArray()
        for (i in 0 until original.length()) {
            val row = original.optJSONObject(i)
            if (row == null) {
                steps.put(original.opt(i)) // preserve invalid position for the shared failure report
                continue
            }
            val step = AutonomousActionWireProtocol.normalizeStep(row)
            val args = step.optJSONObject("args") ?: JSONObject()
            // Ordinary side actions must not claim the current due activity.
            // Explicit management tools need their independently chosen target ID.
            if (step.optString("tool") !in setOf("reschedule_personal_activity", "cancel_personal_activity"))
                args.remove("planId")
            args.remove("_replyEvidenceIds")
            step.put("args", args)
            steps.put(step)
        }
        val report = OrderedCharacterActions.execute(context, role, steps,
            requestId = turnId, initialCompleted = initialCompleted,
            causeEvidenceId = causeEvidenceId,
            autonomousLifeTurn = true, sceneAllowedTools = wakeTools,
            groupNoticeFollowUp = groupNoticeFollowUp,
            // Existing releases used these IDs; replay must recover the same
            // receipts instead of performing a second post/message/like.
            requestIdForStep = { index -> "$turnId-extra-$index" })
        // Individual ToolRouter receipts already retain the original failure.
        // Resuming a saved choice must not log the same aggregate error again.
        return report
    }

    internal suspend fun executeWakeSteps(context: Context, role: String,
        decision: JSONObject, turnId: String, initialCompleted: Boolean = true,
        causeEvidenceId: String = ""): Int =
        executeWakeStepsReport(context, role, decision, turnId,
            initialCompleted, causeEvidenceId).completedCount

    /** Validate only NEW model responses: previously saved choices keep their
     * original request IDs and never trigger another charge on replay.
     * Validate the documented wire shape, never the resident's wishes.
     * Previously a malformed nested step or agenda row was silently skipped
     * AFTER the outer decision had been accepted and marked finished. Those
     * missing actions had neither a repair opportunity nor an execution receipt.
     * The bounded same-resident correction path can now fix them before ANY
     * effects. Real-world permissions remain the live executor's authority. */
    private fun residentStepsContractError(steps: JSONArray?): String? {
        if (steps == null) return null
        val authoredLetters = mutableSetOf<Pair<String, List<String>>>()
        for (index in 0 until steps.length()) {
            val row = steps.optJSONObject(index)
                ?: return "steps[${index}] 必须是动作对象"
            val normalized = AutonomousActionWireProtocol.normalizeStep(row)
            if (normalized.optString("tool") !in wakeTools)
                return "steps[${index}] 必须选择当前居民可用的工具"
            if (row.optJSONObject("args") == null)
                return "steps[${index}].args 必须是对象（无参数请填写 {}）"
            if (row.has("requiresPreviousSuccess") &&
                row.opt("requiresPreviousSuccess") !is Boolean)
                return "steps[${index}].requiresPreviousSuccess 必须是布尔值"
            val managesPlan = normalized.optString("tool") in
                setOf("reschedule_personal_activity", "cancel_personal_activity")
            if (!managesPlan && row.optJSONObject("args")?.has("planId") == true)
                return "steps[${index}] 不能代替原活动传入 planId"
            if (managesPlan) {
                val args = row.getJSONObject("args")
                if (args.optString("planId").isBlank() || args.optString("reason").isBlank())
                    return "steps[$index] 的日程管理须有 planId 和本人 reason"
                if (runCatching { Instant.parse(args.optString("expectedDueAt")) }.isFailure)
                    return "steps[$index].expectedDueAt 须为本人上下文中的原时间版本"
                if (normalized.optString("tool") == "reschedule_personal_activity" &&
                    runCatching { Instant.parse(args.optString("dueAt")) }.isFailure)
                    return "steps[$index].dueAt 须为新的 ISO8601 时间"
            }
            val args = normalized.optJSONObject("args") ?: JSONObject()
            val tool = normalized.optString("tool")
            if (tool == "send_character_message") {
                ResidentMessageBubbles.contractError(args)?.let {
                    return "steps[$index].args $it，须由本人补正"
                }
                val to = args.optString("targetCharacterId").trim()
                if (to.isNotBlank() && !authoredLetters.add(
                        to to ResidentMessageBubbles.texts(args)))
                    return "steps[$index] 与之前步骤重复发送同一条私信；请在同一动作里写好 bubbles"
            }
            // The model's explicit choice must not be silently converted into
            // a failed/no-op tool by supplying empty defaults for required data.
            val missing = when (tool) {
                "publish_moment" -> if (args.optString("text").isBlank()) "text" else ""
                "send_character_message" ->
                    if (args.optString("targetCharacterId").isBlank()) "targetCharacterId" else ""
                "send_group_message" -> when {
                    args.optString("groupId").isBlank() -> "groupId"
                    args.optString("text").isBlank() -> "text"
                    else -> ""
                }
                "like_moment" -> if (args.optString("postId").isBlank()) "postId" else ""
                "comment_moment" -> when {
                    args.optString("postId").isBlank() -> "postId"
                    args.optString("text").isBlank() -> "text"
                    else -> ""
                }
                "send_friend_request" ->
                    if (args.optString("targetCharacterId").isBlank()) "targetCharacterId" else ""
                "respond_friend_request" -> when {
                    args.optString("requestId").isBlank() -> "requestId"
                    args.optString("decision") !in setOf("accept", "decline") -> "decision"
                    else -> ""
                }
                "create_group_chat" -> when {
                    args.optString("groupName").isBlank() -> "groupName"
                    args.optJSONArray("memberIds") == null -> "memberIds"
                    else -> ""
                }
                "invite_duel_game" -> when {
                    com.jiacimu.lulu.games.GameInvitationCatalog.title(args.optString("gameId")) == null -> "gameId"
                    args.optString("targetCharacterId").isBlank() -> "targetCharacterId"
                    args.optString("text").isBlank() -> "text"
                    args.optString("gameId") == "skyfall" &&
                        (args.optLong("stake") !in 100L..com.jiacimu.lulu.games.SkyfallRules.MAX_STAKE ||
                            args.optDouble("exit") !in com.jiacimu.lulu.games.SkyfallRules.MIN_JUMP..com.jiacimu.lulu.games.SkyfallRules.MAX_MULTIPLIER) -> "stake/exit"
                    else -> ""
                }
                "respond_duel_invite" -> when {
                    args.optString("challengeId").isBlank() -> "challengeId"
                    args.optString("decision") !in setOf("accept", "decline") -> "decision"
                    else -> ""
                }
                "digital_world_action" ->
                    if (args.optString("worldAction").isBlank()) "worldAction" else ""
                else -> ""
            }
            if (missing.isNotBlank())
                return "steps[${index}].args 缺少 ${missing}，须由本人补正"
            if (tool == "digital_world_action" &&
                args.optString("worldAction") == "interact_resident") {
                DigitalWorldResidentInteractionRuntime.interactionContractError(args)?.let {
                    return "steps[${index}].args ${it}，须由本人补正"
                }
            }
        }
        return null
    }

    private fun agendaContractError(agenda: JSONArray?, at: Instant, maxAgendaItems: Int): String? {
        if (agenda == null) return null
        val limit = maxAgendaItems.coerceIn(0, MAX_AGENDA_ITEMS)
        if (agenda.length() > limit)
            return "agenda 最多包含 ${limit} 项（主人统一设置），不能悄悄截断本人选择"
        for (index in 0 until agenda.length()) {
            val row = agenda.optJSONObject(index)
                ?: return "agenda[${index}] 必须是日程对象"
            if (agendaTime(at, row.optString("at")) == null)
                return "agenda[${index}].at 必须是今天当地有效的未来 HH:mm 时刻"
            if (row.optString("title").trim().length < 2 ||
                row.optString("intent").trim().length < 3)
                return "agenda[${index}] 必须包含具体 title 和本人 intent"
            val action = CapabilityRegistry.scheduledActionName(row.optString("activityAction"))
            if (action !in residentAgendaActions)
                return "agenda[${index}].activityAction 不是允许的居民日程工具"
            val args = row.optJSONObject("activityArgs")
                ?: return "agenda[${index}].activityArgs 必须是对象"
            if (action in setOf("send_character_message", "send_friend_request", "invite_duel_game") &&
                row.optString("targetCharacterId").trim().isBlank() &&
                args.optString("targetCharacterId").trim().isBlank())
                return "agenda[${index}] 必须明确填写目标角色 ID"
            if (action == "send_character_message") {
                ResidentMessageBubbles.contractError(args)?.let {
                    return "agenda[$index].activityArgs $it"
                }
            }
            if (action in setOf("send_group_message", "publish_moment") &&
                args.optString("text").trim().isBlank())
                return "agenda[$index] 群消息或动态必须提供本人写好的 text"
            if (action == "send_group_message" && args.optString("groupId").isBlank())
                return "agenda[${index}] 群消息必须指定 groupId"
            if (action == "respond_friend_request" && args.optString("requestId").isBlank())
                return "agenda[${index}] 回应好友申请必须指定 requestId"
            if (action == "invite_duel_game" && (com.jiacimu.lulu.games.GameInvitationCatalog.title(args.optString("gameId")) == null ||
                    args.optString("text").isBlank()))
                return "agenda[${index}] 人物对战必须指定受支持的 gameId 和本人 text"
            if (action == "respond_duel_invite" &&
                (args.optString("challengeId").isBlank() ||
                    args.optString("decision") !in setOf("accept", "decline")))
                return "agenda[${index}] 回应人物对战必须指定 challengeId 和 accept/decline"
            if (action == "digital_world_action") {
                val worldAction = args.optString("worldAction")
                if (worldAction.isBlank())
                    return "agenda[${index}] 数字世界行动必须填写 worldAction"
                if (worldAction == "visit_public_place" &&
                    row.optString("locationCode").isBlank() &&
                    args.optString("locationCode").isBlank() &&
                    args.optString("location").isBlank())
                    return "agenda[${index}] 前往公共地点必须填写 locationCode"
                if (worldAction == "build_home_item" &&
                    (args.optString("name").isBlank() || args.optString("appearance").isBlank()))
                    return "agenda[${index}] 家具计划必须填写 name 和 appearance"
                if (worldAction in setOf("move_home_item", "remove_home_item") &&
                    args.optString("itemId").isBlank())
                    return "agenda[${index}] 移动或删除家具必须填写 itemId"
                if (worldAction == "interact_resident") {
                    DigitalWorldResidentInteractionRuntime.interactionContractError(args)?.let {
                        return "agenda[${index}].activityArgs ${it}，须由本人补正"
                    }
                }
            }
        }
        return null
    }

    internal fun dueContractError(choice: JSONObject?, now: Instant, protectedPlanId: String = ""): String? {
        if (choice == null) return "没有可解析的 JSON 对象"
        val action = choice.optString("choice")
        if (action !in setOf("execute", "reschedule", "cancel", "wait"))
            return "choice 不是 execute/reschedule/cancel/wait"
        if (choice.has("steps") && choice.optJSONArray("steps") == null)
            return "steps 不是数组"
        residentStepsContractError(choice.optJSONArray("steps"))?.let { return it }
        val side = choice.optJSONArray("steps")
        for (i in 0 until (side?.length() ?: 0)) {
            val row = side?.optJSONObject(i) ?: continue
            val step = AutonomousActionWireProtocol.normalizeStep(row)
            if (protectedPlanId.isNotBlank() && step.optString("tool") in
                setOf("reschedule_personal_activity", "cancel_personal_activity") &&
                step.optJSONObject("args")?.optString("planId") == protectedPlanId)
                return "当前到期计划须用主 choice 改期/取消/等待，不能通过 steps 修改同一计划"
        }
        if (action == "execute" && choice.has("args") && choice.optJSONObject("args") == null)
            return "执行参数 args 不是对象"
        if (action == "reschedule") {
            val due = runCatching {
                java.time.OffsetDateTime.parse(choice.getString("dueAt")).toInstant()
            }.getOrNull()
            if (due == null || !due.isAfter(now.plusSeconds(60)))
                return "改期必须提供有效的未来 ISO8601 时刻"
        }
        if (action == "wait" && waitReviewAt(choice, now) == null)
            return "等待复议时间无效"
        return null
    }

    internal fun dayContractError(choice: JSONObject?, at: Instant = Instant.now(),
        maxAgendaItems: Int = MAX_AGENDA_ITEMS): String? {
        if (choice == null) return "没有可解析的 JSON 对象"
        if (allowedLeisureLocation(choice.optString("lunch")) == null ||
            allowedLeisureLocation(choice.optString("evening")) == null)
            return "午间与晚间地点必须是本人明确选择的合法地点"
        // Food preference belongs to this resident's daily model decision,
        // not a hunger-threshold implicit purchase in the world-clock worker.
        for (field in listOf("cafeOrderLunch", "cafeOrderEvening")) {
            if (choice.has(field) && choice.opt(field) !is String)
                return "$field 必须是文本形式的真实菜单项 ID 或 none"
            if (choice.has(field) && choice.optString(field) != "none" &&
                DigitalCafeMenu.offerings.none { it.id == choice.optString(field) })
                return "$field 必须由本人选择 none 或现有咖啡角菜单项 ID"
        }
        // Optional direct actions must be complete before any side effects.
        // Otherwise the original message is silently skipped after the daily
        // decision is marked finished, with no bounded correction opportunity.
        for (field in listOf("post", "message", "messageTo")) {
            if (choice.has(field) && choice.opt(field) !is String)
                return "$field 必须是字符串（不用 JSON null；不发送时留空字符串）"
        }
        val message = choice.optString("message").trim()
        val messageTo = choice.optString("messageTo").trim()
        if (message.isNotBlank() != messageTo.isNotBlank())
            return "message 与 messageTo 必须同时提供正文和收件人，或同时留空"
        if (choice.has("agenda") && choice.optJSONArray("agenda") == null)
            return "agenda 不是数组"
        if (choice.has("steps") && choice.optJSONArray("steps") == null)
            return "steps 不是数组"
        // A historical direct message remains valid, but it must not also be
        // sent via the ordered steps of the same saved daily decision.
        if (message.isNotBlank() && messageTo.isNotBlank()) {
            val steps = choice.optJSONArray("steps")
            for (index in 0 until (steps?.length() ?: 0)) {
                val step = steps?.optJSONObject(index) ?: continue
                val normalized = AutonomousActionWireProtocol.normalizeStep(step)
                if (normalized.optString("tool") != "send_character_message") continue
                val args = normalized.optJSONObject("args") ?: continue
                if (args.optString("targetCharacterId").trim() == messageTo &&
                    runCatching { ResidentMessageBubbles.texts(args) }.getOrNull()
                        ?.joinToString("") == message)
                    return "同一条私信不能同时放在每日 message 与 steps；请只选择一次发送"
            }
        }
        agendaContractError(choice.optJSONArray("agenda"), at, maxAgendaItems)?.let { return it }
        residentStepsContractError(choice.optJSONArray("steps"))?.let { return it }
        return null
    }

    /** An accepted due-time choice is a real character decision, NOT a completed
     * activity. Give it a stable personal timeline source before any side effect.
     * Recovery never rewrites its original timestamp/revision; deletion remains
     * tombstoned, so withdrawn evidence cannot silently reappear. */
    private fun dueDecisionEvidence(plan: RoleDayPlan, choice: JSONObject, at: Instant): String {
        val id = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
        val existing = SharedExperienceTimeline.eventsByIds(plan.characterId, listOf(id)).firstOrNull()
        // If a user has edited the old decision text, its new revision
        // cannot explain an action chosen from the original saved JSON.
        // Continue the idempotent action, but leave provenance unknown.
        if (existing != null) return id.takeIf {
            existing.source == "resident-due-decision" && existing.revision == 1L
        }.orEmpty()
        val tools = choice.optJSONArray("steps")
        val selected = (0 until (tools?.length() ?: 0))
            .mapNotNull { tools?.optJSONObject(it)?.optString("tool")?.takeIf(String::isNotBlank) }
        SharedExperienceTimeline.record(
            eventId = id, characterId = plan.characterId,
            channel = "原住民·到点自主决定", speaker = "角色",
            source = "resident-due-decision", evidenceKind = EventEvidenceKind.CharacterStatement,
            taskId = plan.id, occurredAt = at, triggerExtraction = false,
            content = "原计划：${plan.title.take(100)}；本人选择：${choice.optString("choice")}；" +
                "本人理由：${choice.optString("reason").take(180)}；" +
                "独立步骤：${selected.joinToString("、").take(250).ifBlank { "无" }}。" +
                "这是本人已保存的决定，不能证明活动或附加动作已经执行。",
        )
        return SharedExperienceTimeline.eventsByIds(plan.characterId, listOf(id))
            .firstOrNull { it.source == "resident-due-decision" && it.revision == 1L }
            ?.id.orEmpty()
    }

    /** Each due item receives one role decision on the normal path.
     * Only a confirmed malformed reply permits one same-role correction. */
    suspend fun runDuePlan(context: Context, plan: RoleDayPlan, at: Instant = Instant.now()): Boolean =
        residentTurns.withLock(plan.characterId) { runDuePlanLocked(context, plan, at) }

    private suspend fun runDuePlanLocked(context: Context, plan: RoleDayPlan, at: Instant,
        resumeInvalidOnly: Boolean = false): Boolean {
        val app = context.applicationContext
        appContext = app
        val native = ResidentCharacterBridge.nativeResident(plan.characterId) ?: return false
        if (!ResidentDailyPolicy.activityEnabled(app, plan.characterId)) return false
        // Reject an obsolete scheduled snapshot, even when a caller still
        // passes the old "planned" object after cancel/reschedule/wait.
        val live = RoleDayScheduleStore.plans(app, plan.characterId).firstOrNull {
            it.id == plan.id && it.dueAt == plan.dueAt &&
                it.status in setOf("planned", "due", "completed")
        } ?: return false
        val resumeCompleted = live.status == "completed" && live.repeat == "once" &&
            hasSavedDueToResume(app, live)
        if ((live.status !in setOf("due", "planned") && !resumeCompleted) ||
            at.isBefore(live.dueAt)) return false
        initializeBackgroundRuntime(app)
        ResidentSocialMailbox.initialize(app)
        val key = dueAttemptKey(plan)
        val p = prefs(app)
        val decisionKey = "due-decision:$key"
        val phaseKey = "due-phase:$key"
        val recoveriesKey = "due-recoveries:$key"
        val savedChoice = p.getString(decisionKey, null)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        if (resumeCompleted && savedChoice?.optString("choice") != "execute") return false
        // Replaying a durable choice does not need the old model archive or
        // another chargeable request; only a fresh choice resolves a connection.
        val selected = if (savedChoice == null) {
            runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.getOrNull()
                ?: return false
        } else null
        if (savedChoice != null) {
            if (!hasSavedDueToResume(app, plan)) return false
            check(p.edit().putInt(recoveriesKey, p.getInt(recoveriesKey, 0) + 1).commit()) {
                "居民到点决定恢复计数未保存"
            }
        } else if (resumeInvalidOnly) {
            // Only an explicit owner recovery may enter this path. Keep the
            // original request claim and repair the persisted malformed reply.
            if (p.getString("due-invalid:$key", "").isNullOrBlank() ||
                p.getString("due-invalid-reason:$key", "").isNullOrBlank()) return false
        } else {
            if (!ResidentDailyPolicy.activityEnabled(app, plan.characterId)) return false
            // A crash/timeout before receiving an answer is uncertain: never
            // silently buy a second model request for this appointment.
            if (!claimDueRequest(p, live, connectionFingerprint(checkNotNull(selected)))) return false
            CompanionOnlineStore.openResidentWindow(app, plan.characterId, at)
            // Due-time life is another actual awake opportunity. Reuse the
            // world's persisted slot, not a resident-only random story roll.
            CharacterLifeFollowThroughStore.initialize(app)
            ResidentWorldLifeOpportunities.noticeOnWake(app, plan.characterId, at)
        }
        CharacterPhoneInbox.initialize(app)
        val pending = if (savedChoice == null) ResidentSocialMailbox.pendingIncoming(plan.characterId) else emptyList()
        val unread = if (savedChoice == null) CharacterPhoneInbox.unreadMoments(plan.characterId) else emptyList()
        val proposedArgs = runCatching { JSONObject(plan.activityArgs) }.getOrDefault(JSONObject())
        val now = Instant.now()
        val explorationInput = if (savedChoice == null) residentEvidence(plan.characterId, pending, now) else emptyList()
        val dueFacts = if (savedChoice == null) decisionFacts(native, now, pending, unread, explorationInput) + "\n" +
            "【确实已到期的个人日程】planId=${plan.id}；原想法=${plan.title}；动机=${plan.intent}；" +
            "时间=${plan.dueAt}；预选工具=${plan.activityAction}；预选参数=${proposedArgs}；" +
            "之前复议/等待记录=${plan.resultSummary.take(180)}。" +
            "这是当初的计划，并不是已执行。原定见面对象/联系人可能已经离开或不再可联系，请重新查证。" else ""
        val responseResult = if (savedChoice == null && !resumeInvalidOnly) LuluAiServices.gateway.generate(
            characterId = plan.characterId,
            facts = dueFacts + decisionAttention(app, plan.characterId, "居民到期日程",
                "resident-due:${plan.id}:${plan.dueAt}", "原计划=${plan.title.take(160)}；预选工具=${plan.activityAction}；真实未读私信=${pending.size}；未读动态=${unread.size}"),
            instruction = """
                你是${native.name}。此刻你从休眠中醒来，先感知自己的地点、身体、到期活动和手机里的未读动态、聊天消息、好友申请，再选择行为。
                $EXPLORATION_GUIDE
                当前到期计划只能通过主 choice 执行/改期/取消/等待，steps 的日程管理只可针对其他本人计划，不能改同一 planId。
                你本人预先安排的一项真实生活活动已经到点，它是当前优先要复议的原计划；看手机不等于完成、撤销或放弃它。
                根据本人意愿可以执行、改期、取消或等待，也可以在同一次决定额外选多个真实生活行动，形成独立回执。
                如果执行，只能选原定合法工具=${plan.activityAction}；从预选参数和当前事实给出真正可执行的 args。
                私信必须是真实认识的人，面对面互动必须实际同场；对方没有回答不算聊过，去过地点不等于已经见面。数字人物私信 args 可写 bubbles 数组（文字字符串或仅含 stickerId 的真实表情对象）：每个元素是本人真实按发送的一泡，分段看本人此刻想法和性格，不能按固定长度截断；一次多泡仍是一次工具决策，旧 text 只兼容一泡，不能和 bubbles 同时写。
                行动后由工具留下独立真实回执，禁止自行宣告结果或替另一人说话。
                一次决策可同时选择原计划和额外 steps，全部是你本人真实想做的，不必为活跃而点赞或加好友。
                最近真见过面但还未加好友的人，可考虑 send_friend_request；已有待处理申请就不要重复发，别人有权拒绝。也可用 digital_world_action 的 go_home/build_home_item 在家布置自己的家具，选择应来自本人此刻兴趣且必须满足世界实际位置与物品容量。
                若额外选择面对面 interact_resident，args 必须同时给 worldAction=interact_resident、现场真实居民 itemId、本人选择的 activityId=greet|chat|ask_place|sit_together|share_text|co_write|exchange_views|continue_episode；后三个新事件还需本人 text，continue_episode 还需真实 incidentId。缺少字段要先补正，不能拿空 activityId 去执行。
                原计划用 choice=execute|reschedule|cancel|wait，追加步骤用 steps=[{"tool":"like_moment|comment_moment|send_friend_request|respond_friend_request|send_character_message|publish_moment|send_group_message|set_social_notifications|create_group_chat|invite_duel_game|respond_duel_invite|play_solo_game|digital_world_action","args":{}}]，每项必须有真实 tool 和 args 对象。
                如对手机的真实postId点赞评论，必须提供 postId，评论还要 text；添加真实认识的人需 targetCharacterId，同意申请需实际收到的 requestId 和 decision=accept|decline。
                每步可填写 requiresPreviousSuccess=true|false；true 仅在前一步有实际成功回执后才执行，false 为独立行动。首个附加步骤若选true，需原计划本轮已执行成功；改期、取消、等待不算原活动执行成功。每步可带原有 motiveId/concernId/experienceId，分别关联真实结果。
                不能在附加步骤传 planId 或冒充执行原计划；对方未同意好友前不许称已添加成功。
                若选 wait，请按自己实际想等的条件选择可选 waitCondition（等待什么）和 reviewAt（明确复议时刻，含时区的ISO8601）；它只表示稍后再想一想，不能自动执行原活动。若暂时没有自己的复议时间，reviewAt 留空，系统会在既有下一次每日规划时段让你重新考虑；不是替你答应原活动。
                只输出JSON：{"choice":"execute|reschedule|cancel|wait","args":{},"dueAt":"改期时新的ISO8601时间","reason":"本人理由","waitCondition":"等待条件或空","reviewAt":"等待复议时的含时区ISO8601时间或空","steps":[]}。
                若有未出口的真实念头，可附 innerThought 和 innerThoughtBasis={focus:刚才的触发,change:新变化或unsaidWhy:缘由}；感受可另写 mood。
                "wait"不会标记原活动完成，之前真实执行的独立 steps 在复议时不能重新发送；原计划是否完成由其真实工具回执单独核验。
            """.trimIndent(),
            source = "原住民个人日程到点", title = "${native.name} · ${plan.title.take(48)}",
            connectionOverride = selected, contextMode = CompanionContextMode.Full,
            maxTokens = 1_300,
        ).onFailure { error ->
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "数字世界居民日程", title = "${native.name}的到点决策失败",
                message = error.message.orEmpty().take(180))
        } else null
        val response = responseResult?.getOrNull()
        val firstChoice = response?.text?.let(ModelStructuredOutput::objectOrNull)
        val originalInvalid = if (resumeInvalidOnly) p.getString("due-invalid:$key", null) else response?.text
        val firstError = if (resumeInvalidOnly) p.getString("due-invalid-reason:$key", null)
            else if (savedChoice == null && response != null)
                dueContractError(firstChoice, now, plan.id) else null
        val repairResult = if (firstError != null) {
            // The original malformed reply is already durable on an authorized
            // recovery. Do not overwrite its provenance or buy the first turn.
            if (!resumeInvalidOnly) {
                check(p.edit().putString("due-invalid:$key", checkNotNull(originalInvalid).take(8_000))
                    .putString("due-invalid-reason:$key", firstError)
                    .putString(phaseKey, "repair_requesting").commit()) {
                    "原始无效决定未保存，禁止补正请求"
                }
            }
            LuluAiServices.gateway.generate(
                characterId = plan.characterId,
                facts = dueFacts + "\n【上一条原始决定（未执行）】" + checkNotNull(originalInvalid).take(4_000) +
                    "\n【结构错误】" + firstError,
                instruction = "请你本人根据同一到期日程和真实事实补正刚才的结构错误。保留你真正的选择与独立 steps；不要因为格式错误就擅自取消活动。steps 中每项须有合法 tool、args 对象，requiresPreviousSuccess 若有须为布尔值；普通附加动作不能传 planId；reschedule_personal_activity/cancel_personal_activity 管理步骤须有 planId、expectedDueAt 和 reason，改期另须 dueAt。只输出符合原先 choice、args、dueAt、reason、waitCondition、reviewAt、steps 契约的 JSON 对象，不要附解释。",
                source = "原住民个人日程到点·结构补正",
                title = "${native.name} · 到点决定补正",
                connectionOverride = selected, contextMode = CompanionContextMode.Full,
                maxTokens = 1_300,
            ).onFailure { error ->
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界居民日程", title = "${native.name}到点决定补正失败",
                    message = error.message.orEmpty().take(180))
            }
        } else null
        val repaired = repairResult?.getOrNull()
        val choice = savedChoice ?: if (firstError == null) firstChoice
            else repaired?.text?.let(ModelStructuredOutput::objectOrNull)
        val remainingError = if (savedChoice == null && (response != null || resumeInvalidOnly))
            dueContractError(choice, now, plan.id) else null
        if (choice == null || remainingError != null) {
            // A correction request can also be definitively rejected. Do not
            // collapse its 4xx into an unknown-charge timeout, or hide the
            // actual provider error behind the first JSON validation error.
            val failedRequest = if (firstError != null) repairResult?.exceptionOrNull()
                else responseResult?.exceptionOrNull()
            val rejected = failedRequest?.let(::isDefinitelyRejectedModelRequest) == true
            val failurePhase = when {
                rejected -> "definite_rejected"
                (response == null && !resumeInvalidOnly) ||
                    (firstError != null && repaired == null) -> "uncertain"
                else -> "invalid_output"
            }
            val failure = p.edit().putString(phaseKey, failurePhase)
                .putString("due-last-error:$key", (failedRequest?.message
                    ?: remainingError ?: firstError ?: "").take(180))
            if (rejected) failure.putString("due-rejected-fingerprint:$key",
                connectionFingerprint(checkNotNull(selected)))
            check(failure.commit()) { "居民到点决定失败状态未保存" }
            return false
        }
        val wanted = choice.optString("choice")
        // A wait's review time is resolved ONCE when the original answer is
        // accepted. Replaying the same saved decision after a process death
        // must not move a missing reviewAt to tomorrow again. Old releases
        // have no stored review clock: derive it from the original due slot,
        // not the current replay time, and preserve that recovered value.
        val waitClockKey = "due-wait-review-at:$key"
        val chosenReviewAt = if (wanted == "wait") {
            if (savedChoice == null) waitReviewAt(choice, now)
            else p.getString(waitClockKey, null)?.let {
                runCatching { Instant.parse(it) }.getOrNull()
            } ?: waitReviewAt(choice, plan.dueAt)
        } else null
        // Persist the exact model-selected choice before any original or side
        // action. Replays recover the same request IDs, not a fresh decision.
        if (savedChoice == null) {
            attachExplorationInput(choice, explorationInput)
            val editor = p.edit().putString(decisionKey, choice.toString())
                .putString(phaseKey, "decided")
            if (chosenReviewAt != null) editor.putString(waitClockKey, chosenReviewAt.toString())
            check(editor.commit()) {
                "居民到点模型决定尚未保存，禁止开始执行"
            }
        } else if (chosenReviewAt != null && !p.contains(waitClockKey)) {
            check(p.edit().putString(waitClockKey, chosenReviewAt.toString()).commit()) {
                "旧版等待复议的原定时刻未保存，禁止继续改期"
            }
        }
        if (!ResidentDailyPolicy.activityEnabled(app, plan.characterId)) return false
        val turnId = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
        val decisionEvidenceId = dueDecisionEvidence(plan, choice, at)
        // A withdrawn/edited decision card cannot authorize remaining side
        // effects after a crash. A blank cause must not become an unscoped
        // ToolRouter request or a calendar mutation.
        if (decisionEvidenceId.isBlank()) {
            markSourceUnavailable(p, phaseKey, "due-last-error:$key")
            return false
        }
        val dueSource = SharedExperienceTimeline.eventsByIds(plan.characterId, listOf(decisionEvidenceId)).firstOrNull()
        if (dueSource != null) {
            // The plan receipt anchors only the decision; it is not an activity outcome.
            CharacterObservedMoment.recordAuthored(plan.characterId, choice, dueSource.id, "居民日程", now = now)
        }
        rememberExploration(app, plan.characterId, choice, now)
        // Reschedule, cancel and wait are NOT successes of the original
        // activity. Perform independently selected side actions while the
        // original due slot still exists, so an interruption can replay them
        // using the same per-step request IDs. Moving/cancelling the slot first
        // would make the remaining side steps unreachable on process death.
        val sideTotal = choice.optJSONArray("steps")?.length() ?: 0
        val preMutationSideComplete = if (wanted in setOf("reschedule", "cancel", "wait")) {
            executeWakeSteps(app, plan.characterId, choice, turnId,
                initialCompleted = false, causeEvidenceId = decisionEvidenceId) == sideTotal
        } else true
        var originalHandled = when (wanted) {
            "execute" -> if (resumeCompleted) {
                // The primary has a settled receipt already. Never call the
                // original tool again merely to resume dependent side actions.
                RoleDayScheduleStore.plans(app, plan.characterId).any {
                    it.id == plan.id && it.dueAt == plan.dueAt &&
                        it.status == "completed" && it.resultEvidenceId.isNotBlank()
                }
            } else {
                // When the model explicitly chooses to execute but leaves args
                // unchanged, reuse its own saved proposal; live ToolRouter still
                // rechecks location, recipient, authority and evidence.
                val args = choice.optJSONObject("args")?.takeIf { it.length() > 0 }
                    ?.let { JSONObject(it.toString()) } ?: JSONObject(proposedArgs.toString())
                args.remove("_replyEvidenceIds")
                args.put("planId", plan.id)
                // ToolRouter checks the SAME plan authority and records a durable
                // rejection. A failed primary must not discard independent steps.
                val receipt = JSONObject(ToolRouter.execute(app, plan.characterId,
                    plan.activityAction, args, requestId = "resident-plan-${plan.id}-${plan.dueAt.epochSecond}",
                    autonomousLifeTurn = true, expectedPlanDueAt = plan.dueAt,
                    causeEvidenceId = decisionEvidenceId))
                receipt.optBoolean("success") &&
                    RoleDayScheduleStore.plans(app, plan.characterId).any {
                        it.id == plan.id && it.status == "completed"
                    }
            }
            "reschedule" -> {
                val replacement = runCatching { java.time.OffsetDateTime.parse(
                    choice.getString("dueAt")).toInstant() }.getOrNull()
                if (replacement == null) {
                    // A malformed primary choice must not discard independent
                    // steps in the same saved decision or falsely mark it done.
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字世界居民日程", title = "${native.name}的改期时间无效",
                        message = "planId=${plan.id}；模型未给出有效的 ISO8601 改期时间；原日程仍未完成")
                    false
                } else runCatching {
                    RoleDayScheduleStore.reschedule(app, plan.characterId, plan.id,
                        replacement, choice.optString("reason"), Instant.now(),
                        appendToCurrentWork = true, expectedDueAt = plan.dueAt,
                        mutationRequestId = key)
                }.onFailure { error ->
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字世界居民日程", title = "${native.name}的改期未生效",
                        message = "planId=${plan.id}；${error.message.orEmpty().take(180)}")
                }.isSuccess
            }
            "cancel" -> RoleDayScheduleStore.cancel(app, plan.characterId, plan.id,
                choice.optString("reason"), Instant.now(), retainRunningWake = true,
                expectedDueAt = plan.dueAt, mutationRequestId = key)
            "wait" -> {
                if (chosenReviewAt == null) {
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字世界居民日程", title = "${native.name}的等待复议时间无效",
                        message = "planId=${plan.id}；原定复议时刻无法恢复；原活动未完成")
                    false
                } else true // only a valid intent; persist the new wake AFTER independent steps
            }
            else -> false
        }
        val sideStepsComplete = if (wanted == "execute") {
            executeWakeSteps(app, plan.characterId, choice, turnId,
                initialCompleted = originalHandled, causeEvidenceId = decisionEvidenceId) == sideTotal
        } else preMutationSideComplete
        if (wanted == "wait" && originalHandled) {
            // The original plan is still due after its independent side steps,
            // so a crash before rescheduling can resume the saved decision with
            // identical idempotent action request IDs.
            val reviewAt = checkNotNull(chosenReviewAt)
            originalHandled = runCatching {
                val condition = choice.optString("waitCondition").trim()
                val reason = choice.optString("reason").trim()
                // A phone may have been off beyond the ORIGINAL review time.
                // Wake for a new model decision soon; never execute the old
                // activity or buy another answer for this saved choice.
                val schedulingNow = Instant.now()
                val catchUp = !reviewAt.isAfter(schedulingNow.plusSeconds(90))
                val nextWake = if (catchUp) schedulingNow.plusSeconds(90) else reviewAt
                RoleDayScheduleStore.reschedule(app, plan.characterId, plan.id,
                    nextWake, ("等待复议：" + reason +
                        (if (condition.isNotBlank()) "；条件：" + condition else "") +
                        (if (catchUp) "；原定复议=${reviewAt}，中断后尽快复议" else "")),
                    schedulingNow, appendToCurrentWork = true, expectedDueAt = plan.dueAt,
                    mutationRequestId = key)
            }.onFailure { error ->
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界居民日程", title = "${native.name}的等待复议没有排期",
                    message = "planId=${plan.id}；${error.message.orEmpty().take(180)}")
            }.isSuccess
        }
        check(CharacterPhoneInbox.acknowledgeObserved(plan.characterId, unread)) {
            "手机动态已参与感知但未读状态未保存"
        }
        pending.lastOrNull()?.let {
            check(ResidentSocialMailbox.acknowledgeIncoming(plan.characterId, it.id))
        }
        // Waiting isn't an accomplished activity. Keep its state distinct;
        // failed effects remain visible and eligible for bounded replay.
        // A newer owner edit supersedes this saved old-version choice. Keep
        // independent receipts, but do not retry the old appointment forever.
        val latestSlot = RoleDayScheduleStore.plans(app, plan.characterId)
            .firstOrNull { it.id == plan.id }
        val superseded = !originalHandled && (latestSlot == null ||
            latestSlot.dueAt != plan.dueAt ||
            latestSlot.status !in setOf("planned", "due"))
        val phase = when {
            superseded -> "superseded"
            wanted == "wait" && originalHandled && sideStepsComplete -> "waiting"
            wanted == "wait" && originalHandled -> "waiting_partial"
            wanted == "wait" -> "needs_recovery"
            originalHandled && sideStepsComplete -> "finished"
            // An already-settled primary must not hide unsuccessful optional
            // steps. The phase is an outcome record, while the LIVE plan
            // version decides whether a bounded resume is permitted.
            originalHandled -> "partial_side_steps"
            else -> "needs_recovery"
        }
        // Capture the exact calendar version this non-execute choice actually
        // produced, atomically with its partial outcome. Never revive its old slot.
        val applied = RoleDayScheduleStore.plans(app, plan.characterId)
            .firstOrNull { it.id == plan.id }
        val appliedByChoice = originalHandled && !sideStepsComplete && applied != null &&
            when (wanted) {
                "cancel" -> applied.status == "cancelled" && applied.dueAt == plan.dueAt
                "reschedule", "wait" -> applied.status == "planned" &&
                    applied.dueAt != plan.dueAt
                else -> false
            }
        val phaseEditor = p.edit().putString(phaseKey, phase)
        if (appliedByChoice) {
            val slot = checkNotNull(applied)
            phaseEditor.putString("due-primary-applied:$key", JSONObject()
                .put("characterId", plan.characterId)
                .put("originalDueAt", plan.dueAt.toString())
                .put("liveDueAt", slot.dueAt.toString())
                .put("liveStatus", slot.status)
                .put("rescheduleCount", slot.rescheduleCount)
                .put("choice", wanted).put("stepCount", sideTotal).toString())
        }
        check(phaseEditor.commit()) {
            "居民到点回执的执行阶段尚未保存"
        }
        // An already-applied cancel/reschedule/wait must not be undone just
        // because an independent optional step failed. Its own ToolRouter
        // receipt remains the authority; the old appointment is NOT replayed
        // after its dueAt version changes. Never call that partial success
        // "finished", nor blindly retry a possibly delivered message.
        return originalHandled && sideStepsComplete
    }

    /** Only places already present in the saved world can be chosen.
     * Discovered public locations become real leisure options without
     * pretending that a story's invented location is traversable. */
    internal fun leisureLocationOptions(): List<String> =
        listOf("home", "cafe", "games", "courtyard", "shop") +
            DigitalWorldPublicPlaces.explorationPlaces().map { it.code }

    fun allowedLeisureLocation(value: String): String? =
        value.takeIf { it in leisureLocationOptions() }

    internal fun publicPlace(option: String, nativeHome: String): String = when (option) {
        "cafe" -> DigitalWorldPublicPlaces.CAFE
        "games" -> DigitalWorldPublicPlaces.GAME_HALL
        "courtyard" -> DigitalWorldPublicPlaces.COURTYARD
        "shop" -> DigitalWorldPublicPlaces.SHOP
        in DigitalWorldPublicPlaces.explorationPlaces().map { it.code } -> option
        else -> nativeHome
    }

    /** A paid request is claimed durably *before* network access. A crash,
     * timeout, or race cannot cause multiple chargeable calls in the day. */
    @Synchronized
    internal fun claim(context: Context, nativeId: String, at: Instant): Boolean {
        val key = "attempt:$nativeId"
        val p = prefs(context)
        val day = date(at)
        if (p.getString(key, "") == day) return false
        return p.edit().putString(key, day).commit()
    }

    /** A small real action still belongs to tomorrow's life. Only this resident's
     * own witnessed events or settled executor receipts can recur as evidence;
     * a plan / draft never becomes a completed experience.
     */
    internal fun ownLifeEvidence(characterId: String, history: List<SharedTimelineEvent>): List<SharedTimelineEvent> =
        history.asSequence()
            .filter { it.characterId == characterId }
            .filter { event ->
                when (event.source) {
                    "tool-router" -> event.evidenceKind == EventEvidenceKind.ToolResult &&
                        runCatching { JSONObject(event.content).optString("status") in
                            setOf("succeeded", "failed") }.getOrDefault(false)
                    "resident-duty", "meeting", "character-message", "owner-on-behalf",
                    "duel-game", "duel-invite",
                    "digital-world", "moment:self" -> true
                    else -> false // A daily plan, a hypothetical thought, or someone else's story isn't an outcome.
                }
            }
            .toList().takeLast(12)

    private fun recentOwnEvents(characterId: String): List<SharedTimelineEvent> =
        ownLifeEvidence(characterId, SharedExperienceTimeline.recentEvents(characterId, 120))

    internal fun lifeEvidenceLine(event: SharedTimelineEvent): String {
        if (event.source == "tool-router") {
            val receipt = runCatching { JSONObject(event.content) }.getOrNull()
                ?: return ""
            val result = runCatching { JSONObject(receipt.optString("result")) }.getOrNull()
            val detail = result?.let { value ->
                value.optString("summary").ifBlank { value.optString("error") }
            }.orEmpty().trim().take(180)
            return "${event.occurredAt} | 实际工具回执 | ${receipt.optString("tool")} " +
                "${receipt.optString("status")}：${detail.ifBlank { "未提供结果说明" }}"
        }
        return "${event.occurredAt} | ${event.channel} | ${event.speaker}：${event.content.take(180)}"
    }

    private const val EXPLORATION_INPUT = "_residentExplorationInput"
    private const val EXPLORATION_GUIDE =
        "如果本人真想延续一个具体问题，可以返回可选 curiosity 或 curiosities，字段为 " +
            "topic、question、why、nextStep、sourceEvidenceId、threadId、status。只选下文真实 evidenceId 或既有问题的 threadId；" +
            "观察、探索、参与游戏等仍由本人在现有工具中选择，也可以保留问题等待下次。排程、说起或发圈不等于已经探索。"

    private fun residentEvidence(role: String, pending: List<ResidentDirectMessage>,
        at: Instant): List<SharedTimelineEvent> =
        (recentOwnEvents(role) + SharedExperienceTimeline.eventsByIds(role,
            pending.map { ResidentSocialMailbox.evidenceId(it, role) }))
            .distinctBy { it.id }.filter { !it.occurredAt.isAfter(at) }

    /** Keep exact source revisions with the existing saved model choice. */
    private fun attachExplorationInput(choice: JSONObject, evidence: List<SharedTimelineEvent>) {
        val references = JSONObject()
        evidence.filter(CharacterExplorationContinuity::canGroundQuestion).forEach {
            references.put(it.id, it.revision)
        }
        choice.put(EXPLORATION_INPUT, references)
    }

    private fun rememberExploration(app: Context, role: String, choice: JSONObject, at: Instant) {
        val steps = choice.optJSONArray("steps")
        val questions = JSONArray().apply {
            val selected = choice.optJSONArray("curiosities")
            for (i in 0 until (selected?.length() ?: 0)) selected?.optJSONObject(i)?.let { put(it) }
            for (i in 0 until (steps?.length() ?: 0))
                steps?.optJSONObject(i)?.optJSONObject("curiosity")?.let { put(it) }
        }
        val question = choice.optJSONObject("curiosity")
        if (question == null && questions.length() == 0) return
        val references = choice.optJSONObject(EXPLORATION_INPUT)
        val events = references?.let { saved ->
            SharedExperienceTimeline.eventsByIds(role, saved.keys().asSequence().toList())
                .filter { saved.optLong(it.id, -1L) == it.revision }
        }.orEmpty()
        if (events.isEmpty()) {
            CharacterExplorationContinuity.remember(app, role, question, questions, emptyList(), at)
        } else {
            SharedExperienceTimeline.commitIfEvidenceUnchanged(role, events) {
                CharacterExplorationContinuity.remember(app, role, question, questions, events.map { it.id }, at)
            }
        }
    }

    private fun context(native: DigitalWorldResident, at: Instant,
        pending: List<ResidentDirectMessage>, evidence: List<SharedTimelineEvent>): String {
        val characterId = ResidentCharacterBridge.characterId(native.id)
        val body = EmbodiedBodyRuntime.context(characterId).take(750)
        val contacts = ResidentSocialMailbox.visibleContacts(characterId).map { target ->
            "$target=${MigratedDomainStores.characters.get(target).displayName}"
        }
        val groups = MigratedDomainStores.chat.conversations.value.filter {
            it.groupChat?.members?.any { member -> member.characterId == characterId } == true
        }.take(6).joinToString("、") { "${it.id}=${it.title}" }
        val relations = CharacterSocialRelationship.perspectivesFor(characterId,
            ResidentSocialMailbox.visibleContacts(characterId))
        val publicMoments = MomentFriendAccess.visiblePosts(characterId, MomentsStore.posts.value)
            .asSequence()
            .filter { it.authorType == MomentAuthorType.Character &&
                it.authorCharacterId != characterId &&
                it.authorCharacterId?.let(DigitalLifeProfileStore::isEnabled) == true }
            .sortedByDescending { it.lastActivityAt }
            .take(8)
            .joinToString("\n") {
                val author = it.authorCharacterId.orEmpty()
                "postId=${it.id}；${MigratedDomainStores.characters.get(author).displayName}：" +
                    "${it.content.take(200)}；本人已点赞=${characterId in it.likedCharacterIds}"
            }
        val mail = ResidentSocialMailbox.inbox(characterId, 8).joinToString("\n") {
            val speaker = MigratedDomainStores.characters.get(it.fromId).displayName
            val recipient = MigratedDomainStores.characters.get(it.toId).displayName
            "$speaker → $recipient: ${it.displayContent.take(220)}"
        }
        // The last-eight inbox tail can be dominated by one chatty contact,
        // making other real relationships disappear from the daily model's
        // view even though the mailbox still stores them. Reuse the existing
        // per-contact read projection; never invent unread/reply status.
        val lastByContact = ResidentSocialMailbox.latestByContact(characterId)
            .entries.sortedByDescending { it.value.createdAt }.take(12)
            .joinToString("\n") { (peerId, letter) ->
                val person = MigratedDomainStores.characters.get(peerId).displayName
                val side = if (letter.fromId == characterId) "我上次发给对方" else "对方上次发给我"
                "$person ($peerId)；${letter.createdAt}；$side：${letter.displayContent.take(130)}"
            }
        val witnesses = DigitalWorldExpansionStore.residentsAt(native.currentLocationCode)
            .filter { it.id != native.id }.take(8)
            .joinToString("、") { "${it.name} (resident:${it.id})" }
        val otherRoles = MigratedDomainStores.characters.settings.value.values.filter {
            it.characterId != characterId && !it.characterId.startsWith("resident:") &&
                DigitalLifeProfileStore.isEnabled(it.characterId) &&
                DigitalWorldStore.locationOf(it.characterId) == native.currentLocationCode
        }.take(6).joinToString("、") { "${it.displayName} (${it.characterId})" }
        return """
            【这是你本人所在的世界，而非用户手机】${native.name}，明确性别=${native.gender.ifBlank { "未说明" }}，身份=${native.identity}。
            今天=${date(at)}，现居=${native.homeLocationCode}，所在地点=${native.currentLocationCode}，当前职责=${native.dutyActivity}。
            原住民只亲自感知自己所在地点和过去真实接触的人；你看不到现实世界里的用户手机、屏幕、私聊，也不能推知其他角色的私人心声。
            实际在场的原住民：${witnesses.ifBlank { "未遇见" }}。
            实际在场的其他数字人物：${otherRoles.ifBlank { "无" }}。
            认识或真实相遇后才可私信的对象：${contacts.ifEmpty { listOf("暂无") }.joinToString("、")}。
            本人确实加入的群聊 groupId：${groups.ifBlank { "暂无" }}。
            数字世界好友动态（仅已确认好友可见；不代表本人已经与作者见面）：
            ${publicMoments.ifBlank { "暂无" }}
            只属于你本人的最近通信：
            ${mail.ifBlank { "无" }}
            和每位真实通信过的联系人最近一封信（不代表未读、需要回复或对方已看过）：
            ${lastByContact.ifBlank { "暂无通信" }}
            ${CharacterEverydaySocialContext.render(characterId, at, pending)}
            ${CharacterEverydaySocialContext.friendshipThreads(characterId, at)}
            自己确实经历过的事情与工具结果（失败也是真实经历；计划未执行不算）：
            ${evidence.joinToString("\n") { "evidenceId=${it.id}；${lifeEvidenceLine(it)}" }.ifBlank { "暂未积累" }}
            自己对熟人的真实个人印象（对方未必这么想）：
            ${relations.ifBlank { "暂无" }}
            自己的身体：
            $body
            ${DigitalWorldPublicBulletin.publicContext(at).ifBlank { "今天没有新的公共活动公告" }}
            这是有限世界信息，不是整个数字世界的直播。没有列在此处的隐私、谈话、住户和事件不能猜成亲眼所见。
        """.trimIndent()
    }

    /** Same role-owned state and local recall as other adapters. No extra
     * embedding, rerank or paid psychological request for a daily plan. */
    internal suspend fun decisionFacts(native: DigitalWorldResident, at: Instant,
        pending: List<ResidentDirectMessage> = ResidentSocialMailbox.pendingIncoming(
            ResidentCharacterBridge.characterId(native.id)),
        unread: List<MomentPost> = CharacterPhoneInbox.unreadMoments(
            ResidentCharacterBridge.characterId(native.id)),
        evidence: List<SharedTimelineEvent> = residentEvidence(
            ResidentCharacterBridge.characterId(native.id), pending, at)): String {
        val id = ResidentCharacterBridge.characterId(native.id)
        // These are real independent games in the existing ledger, not AI duel
        // records (which also have playedWithCharacter=false). Let the resident
        // recall their recent pastime when freely choosing today's game.
        val ownGameHistory = appContext?.let { app ->
            com.jiacimu.lulu.games.LuluGames.initialize(app)
            AutonomousAffordanceContext.recentSoloGames(
                com.jiacimu.lulu.games.LuluGames.store.state.value.records, id)
        }.orEmpty()
        val gameHistoryContext = if (ownGameHistory.isEmpty()) "" else buildString {
            appendLine("【本人最近真正独玩的游戏（新到旧，不是必须轮换）】")
            ownGameHistory.forEach { (name, score) -> appendLine("- $name：$score 分") }
            appendLine("可以凭自身兴趣重玩，也可以选择其他实体游戏或主动邀请熟人；人物间已结算的比赛另属共同经历。")
        }
        // The native resident location and the character's home-item ledger
        // are already shared authoritative world state. Surface the *current*
        // home capacity and object IDs in this same daily decision, rather
        // than mentioning furniture only in a rarely reached generic tool list.
        val housing = DigitalWorldStore.resourceContext(id)
        val possessions = DigitalWorldStore.itemsAtHome(id).take(12)
            .joinToString("\n") { "- itemId=${it.id}；${it.name}；位置=${it.position}" }
        val homeOptions = buildString {
            appendLine("【本人家中的真实陈设｜可自行考虑，但不是每日必须做】")
            appendLine(housing)
            if (possessions.isNotBlank()) appendLine(possessions)
            appendLine("想回家整理可选 digital_world_action，args.worldAction=go_home；确实在自己家且有空位时可选 worldAction=build_home_item，填写自己想要的 itemType/name/appearance/position。调整已有家具用 move_home_item 与真实 itemId/position；无法在咖啡厅凭空布置家中。执行结果才是家具已存在的依据。")
        }
        val facts = context(native, at, pending, evidence) + "\n" +
            ResidentWorldLifeOpportunities.contextFor(id, at) + "\n" + homeOptions + "\n" +
            gameHistoryContext + "\n" +
            CharacterPhoneInbox.modelContext(id, unread) + "\n" +
            CharacterPhoneInbox.requestContext(id) + "\n" +
            ResidentSocialMailbox.incomingThreadContext(id, pending) + "\n" +
            appContext?.let { wakeToolContext(CompanionActionRuntime.capabilityContext(it, id)) }.orEmpty() + "\n" +
            appContext?.let { com.jiacimu.lulu.games.AutonomousDuelGames.contextFor(it, id) }.orEmpty()
        // The character-owned Full gateway now owns memory retrieval,
        // private mental state and personality assembly. Never build a second
        // locally selected memory/psychology packet into these same daily facts:
        // that duplicates evidence and makes one resident appear to have two minds.
        return listOf(facts,
            appContext?.let { RoleDayScheduleStore.plannedContext(it, id, at) }.orEmpty(),
            "已有日程仍属于自己。结合本轮真实来信或现场事实，自己判断之前等待的条件是否有变化；程序不会替你认定对方已接受。" +
                "如果自己决定提前复议或改期，可在 steps 用 reschedule_personal_activity，args={planId,expectedDueAt:上文原时间版本,dueAt:本人新选的未来ISO时间,reason}；新时间须在当前时间60秒之后，到时仍由自己决定是否执行。" +
                "确实放下可用 cancel_personal_activity，args={planId,expectedDueAt,reason}。没有变化可保留原安排。普通社交/活动步骤仍不得携带 planId。",
            // Exploration candidates are factual open threads, not a second
            // personality or reconstructed chronological memory store.
            CharacterExplorationContinuity.context(id))
            .filter(String::isNotBlank).joinToString("\n\n")
    }

    /** Called by the scheduled worker; each citizen chooses using exactly one
     * invocation, from the shared inexpensive model archive selected in settings. */
    suspend fun runOnce(context: Context, native: DigitalWorldResident,
        now: Instant = Instant.now()): Boolean = residentTurns.withLock(ResidentCharacterBridge.characterId(native.id)) {
        runOnceLocked(context, native, now)
    }

    private suspend fun runOnceLocked(context: Context, native: DigitalWorldResident,
        now: Instant, resumeInvalidOnly: Boolean = false): Boolean {
        val app = context.applicationContext
        appContext = app
        ResidentCharacterBridge.sync(app, now)
        ResidentSocialMailbox.initialize(app)
        CharacterPhoneInbox.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        CharacterLifeFollowThroughStore.initialize(app)
        val id = ResidentCharacterBridge.characterId(native.id)
        // A daily worker can keep a snapshot after the owner removes a resident.
        // Never request another model decision for a retired native actor.
        if (ResidentCharacterBridge.nativeResident(id) == null ||
            !DigitalLifeProfileStore.isEnabled(id) ||
            !ResidentDailyPolicy.activityEnabled(app, id)) return false
        ScopedModelSelections.initialize(app)
        val today = date(now)
        val p = prefs(app)
        val agendaLimit = ResidentDailyPolicy.remainingAgendaSlots(app, id, now)
        val decisionKey = dayDecisionKey(native.id, today)
        val phaseKey = dayPhaseKey(native.id, today)
        val recoveriesKey = dayRecoveriesKey(native.id, today)
        val savedDecision = p.getString(decisionKey, null)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        val eventId = "native-daily-${native.id}-$today"
        // An old paid choice may survive a user's withdrawal or edit of its
        // visible source. Neither restoring the calendar nor sending its
        // unsent post/message is permitted under that revoked version.
        if (!originalSourceAvailable(id, eventId, "resident-daily")) {
            markSourceUnavailable(p, phaseKey, "last-error:${native.id}:$today")
            return false
        }
        val selected = if (savedDecision == null) {
            runCatching { ScopedModelSelections.resolveConnection(SCOPE) }.getOrNull()
                ?: return false
        } else null
        if (savedDecision != null) {
            if (p.getString(phaseKey, "") in setOf("finished",
                    "finished_with_agenda_rejections", "finished_with_action_rejections",
                    "source_unavailable") ||
                p.getInt(recoveriesKey, 0) >= MAX_SAVED_DECISION_RECOVERIES) return false
            check(p.edit().putInt(recoveriesKey, p.getInt(recoveriesKey, 0) + 1).commit()) {
                "原住民有效决定的恢复次数未保存"
            }
        } else if (resumeInvalidOnly) {
            if (p.getString("invalid:${native.id}:$today", "").isNullOrBlank() ||
                p.getString("invalid-reason:${native.id}:$today", "").isNullOrBlank() ||
                p.getString("attempt:${native.id}", "") != today) return false
        } else {
            if (!ResidentDailyPolicy.activityEnabled(app, id)) return false
            if (!claimDayRequest(app, native.id, now,
                    connectionFingerprint(checkNotNull(selected)))) return false
            CompanionOnlineStore.openResidentWindow(app, id, now)
            // Residents now encounter the same persisted world clock as other
            // digital people during an actual wake. A slot is claimed by the
            // world store; resuming a paid decision cannot reroll the scene.
            ResidentWorldLifeOpportunities.noticeOnWake(app, id, now)
        }
        val pending = if (savedDecision == null) ResidentSocialMailbox.pendingIncoming(id) else emptyList()
        val unread = if (savedDecision == null) CharacterPhoneInbox.unreadMoments(id) else emptyList()
        val explorationInput = if (savedDecision == null) residentEvidence(id, pending, now) else emptyList()
        val dailyFacts = if (savedDecision == null)
            decisionFacts(native, now, pending, unread, explorationInput) else ""
        val replyResult = if (savedDecision == null && !resumeInvalidOnly) LuluAiServices.gateway.generate(
            characterId = id,
            facts = dailyFacts + decisionAttention(app, id, "居民每日自主规划", eventId,
                "本人今日日程剩余槽位=$agendaLimit；真实未读私信=${pending.size}；未读动态=${unread.size}"),
            instruction = """
                你是生活在这个世界中的${native.name}。只根据自己的现状、个人性格、兴趣和已知交往自主安排今天。
                $EXPLORATION_GUIDE
                保留已有工作职责，自己选择午休和晚间的活动，允许无聊、独处、想玩、约人或突然有点小心思。
                你也可以选择当天真正已经开放的扩展公共地点，地点码必须是下面合法选项中存在的值。想去哪里是你的决定，营业和休息仍以现实执行结果为准。
                这也是每天规划时一次真实的手机感知：你知道这会儿哪些好友新发了朋友圈，有什么未读私信与好友申请。可以在同一轮模型决定日程，并自己选择处理或忽略它们。
                注意昨天和之前实际发生的小事：某次工具失败、没送出去的信、一次真实互动、一次具体的快乐或失落，都可能让你今天换个办法、继续关注或决定放下。但回执只能说明执行成功/失败，不能替别人确认喜欢、收到或原谅；已写计划不等于亲历，不为显得热闹而重复安排。
                想见熟人、与另一位居民聊共同话题、通过 invite_duel_game 邀请熟人比快艇骰子、记忆配对或极限跳伞、通过 respond_duel_invite 自己决定应邀或拒绝、回复真实来信、参与群聊、组织自己认识的好友建群或结识新朋友，都可以成为具体行程。
                今天若想玩游戏，先把自己真实的熟人、已有对局结果、未完成的聊天和当下邀约一起放进考虑范围：可以约朋友玩、聊一局之前的胜负、延续没聊完的事，也可以确实更想独玩或休息。朋友是活生生的独立人物，不是为了活跃率而必须陪玩的对象；由本人决定联系谁、何时联系和是否沉默，不默认每天只发一条社交消息。
                见过面但尚未成为好友的人，不等于已经发出了申请。今天若确实想继续来往，可以从上文真实认识且没有待处理申请的 targetCharacterId 自主选择 steps 中的 send_friend_request；对方仍可以拒绝，也可以彼此保持普通熟人。已收到申请则由你决定 respond_friend_request，不允许替对方同意。
                有真实已确认的好友时，可以选择当下 steps 工具 create_group_chat，args={"groupName":"自己想的名称","memberIds":["邀请的真实好友角色ID"]} 组建没有用户自动参与的朋友圈小群；创建并不代表群友回应。确认有合适共同话题再建，已有适合群时优先继续旧群。
                steps 按本人选择的先后执行；每步可填写 requiresPreviousSuccess=true|false，true 依赖前一步实际完成，false 可独立继续；没有前置动作的首步可直接执行。可带原有 motiveId/concernId/experienceId，让每个回执只关联自己的事项。
                你可以决定今天没有行程，也可根据生活需要自然安排多项。每项独立到点醒来、再判断是否执行；不要为了填满日程编造友谊或假设对方一定赴约。
                当单调感明显时，请将当前地点实际提供的生活活动、已发生的事件、熟人、独立兴趣与游戏放在同一轮真实比较；不把独玩当默认，选择不同生活行动也不是机械轮换。分享欲只能由本人经历的真实事件支撑，可先经历、再选择是否找朋友谈或发动态；不为分享而虚构新事件。
                今天每位居民最多安排${agendaLimit}项未来日程（主人在设置中统一调整，0表示今天不排未来日程）。这仅是可排程数量上限，并非必须做满；不限制本人主动选择的真实私信回应或应对突发事件。
                agenda 最多${agendaLimit}项，每项需包含 at=今天当地HH:mm未来时刻、title=短活动、intent=本人的真实动机、activityAction、activityArgs 对象。字段缺失、非法时间或无效工具会请你本人补正，不会被系统悄悄丢弃。
                给其他数字人物发私信时，activityArgs 写真实 targetCharacterId。${CharacterExpressionGuide.residentPrivateChatDelivery} 群聊和动态依各自体裁使用 text。访问公共地点时 activityArgs.worldAction=visit_public_place 且 locationCode 要与日程地点一致。日程写下不是对方收到消息，计划到点仍需你重新选择并得到工具回执。
                当前地点的真实日常活动也可以选择 steps 里的 digital_world_action，args={worldAction:"use_location",activityId:"现场列出的真实ID"}；在真实现场可观察 observe_scene 的候选或处理 handle_incident 的持续事件，后两者必须用本轮可见的 incidentId 和合法参数，不可发明事故。可用：invite_duel_game（可邀请所有真正存在的游戏馆玩法，需真实熟人targetCharacterId及本人text；skyfall必须自己给出stake与exit。发出不等于对方已经接受，非自动对局只形成约玩）；respond_duel_invite（需本人真实收到的challengeId和accept/decline；接受skyfall时自己决定stake和exit；非自动对局不能假造结果）；send_character_message（确实认识的真实ID）；send_friend_request（认识且双方无待处理申请）；respond_friend_request（本人收到的真实 requestId）；digital_world_action（visit_public_place 真实公共地点码；同场 interact_resident 必须指定现场居民 itemId 和 activityId=greet|chat|ask_place|sit_together|share_text|co_write|exchange_views|continue_episode，其中分享文字/共同创作/交换观点需本人 text，继续事件需真实 incidentId；go_home；在家且有空位时 build_home_item，args.itemType/name/appearance/position 由本人选择；move_home_item/remove_home_item 需真实本人家具 itemId）；publish_moment；play_solo_game（${if (com.jiacimu.lulu.games.LuluGameEdition.worldGamesEnabled) "可独玩 memory_match、yacht_dice、block_island 长期生存、relic_escape 探索撤离；后两款可选focus和turns" else "可独玩 memory_match、yacht_dice"}，按本人实际喜好选择）；本人实际入群才可 send_group_message。
                真实熟人不必都加好友，已经舒适的家也不必添家具。确有想做的事可以立刻在 steps 执行，也可在 agenda 约定未来一刻；到点仍由本人重新判断，实际执行结果单独留回执。
                各居民不是咖啡角的固定观众：家、庭院、游戏馆与已开放的真实公共地点都是平等选择；回家独处、在居所忙自己的事、和好友线上私聊也是真实生活。不因为模型知道有咖啡馆就反复选咖啡馆，不安排没有个人理由的集体聚会。
                五分钟在线窗口结束只暂停清醒注意力，不会瞬移或修改世界地点。晚上通常可以回自己的家，但如果确实想先发朋友圈、再回家、最后休眠，可在同一次模型决定的 steps 中选 publish_moment、digital_world_action(worldAction=go_home)，按实际回执先后执行；不必为每步额外付费。没有选或没有完成回家动作时，夜间时钟保留本人实际所在的位置，不得说自己已经回家。若确实受到朋友邀请并通过真实拜访行动留宿，也可在已经到达的住宅暂歇；不得因为朋友关系凭空进入别人的家。
                与熟人聊天并不要求去同一个地点：真实私信与群聊可以发生在本人当下所在的任何地方；只有实体偶遇和当面交谈才需要核实同场在场。遇到有意思的现实来信、此前没聊完的事、共同兴趣或者单纯想分享时，可以由本人考虑主动发一句；没有想说的也可以不发。不要把所有社交压缩成咖啡馆偶遇。
                如果计划中午/傍晚到咖啡角，你可以为这两个时段分别决定点现有咖啡角菜单中的什么，或不点。cafeOrderLunch/cafeOrderEvening 选择 none 或 ${DigitalCafeMenu.offerings.joinToString("|") { it.id }}。
                这只是本人预先选择的日常生活动作，只有届时真的身在咖啡角且有店员时才会尝试执行；不到店、没库存或执行失败不能伪造消费。
                点单只是自选的口味、休闲或社交活动。旧日程没有点单字段时不会自动购买。
                去公共地点是去找接触机会，不保证见到目标；要真正交流须执行当下可证实的互动或私信。人际对象可能后来改期或拒绝。
                仅输出 JSON，不能替别人发言：
                {"agenda":[{"at":"HH:mm","title":"计划中的一件具体活动","intent":"本人为什么想做","activityAction":"send_character_message|send_friend_request|respond_friend_request|invite_duel_game|respond_duel_invite|digital_world_action|publish_moment|play_solo_game|send_group_message","targetCharacterId":"真实认识的ID或留空","locationCode":"公共地点码或留空","activityArgs":{}}],
                 "lunch":"${leisureLocationOptions().joinToString("|")}",
                 "evening":"${leisureLocationOptions().joinToString("|")}",
                 "cafeOrderLunch":"none|${DigitalCafeMenu.offerings.joinToString("|") { it.id }}",
                 "cafeOrderEvening":"none|${DigitalCafeMenu.offerings.joinToString("|") { it.id }}",
                 "eveningActivity":"一件自己愿意做的短活动",
                 "mood":"今天本人真实的心情，可为空",
                 "thought":"自己内心一闪而过的念头，可为空",
                 "post":"如果今天真的想发朋友圈，填自己的短文；否则留空",
                 "messageTo":"",
                 "message":"",
                 "steps":[{"tool":"like_moment|comment_moment|send_friend_request|respond_friend_request|send_character_message|publish_moment|send_group_message|set_social_notifications|create_group_chat|invite_duel_game|respond_duel_invite|play_solo_game|digital_world_action|reschedule_personal_activity|cancel_personal_activity","args":{}}],
                 "innerLife":{"emotion":{"feeling":"确实发生变化时的情绪","cause":"本人真实经历的原因"},"social":{"targetId":"确实认识的对象ID","interpretation":"本人对其个人看法","reason":"双方实际来往的依据","dimensions":{"trust":"up|down|same","warmth":"up|down|same","ease":"up|down|same","friction":"up|down|same","boundarySafety":"up|down|same"}}}}}
                新的即时私信只在 steps 选择一次 send_character_message，在同一个 args 中填 targetCharacterId 和本人亲自分好的 bubbles 数组；不要把每泡复制成独立步骤，更不要把同一段话同时放进顶层 message。顶层 message/messageTo 只留空供旧版存档兼容。
                不能为了活跃指标强制发帖/发消息；不能凭空接触不在身边的人或替别人决定是否喜欢你。
                发布只是你的选择，不代表对方一定读过；关系随各自真实来往慢慢改变，不能宣告双方已相爱。
                用户只允许数字世界内社交与行动，禁止现实设备感知、联网、购买和自主联系现实用户。
            """.trimIndent(),
            source = "数字世界原住民每日规划",
            title = "${native.name}的一天",
            connectionOverride = selected,
            contextMode = CompanionContextMode.Full,
            maxTokens = 1_900,
        ).onFailure { error ->
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "数字世界居民日程", title = "${native.name}今天规划失败",
                message = error.message.orEmpty().take(180))
        } else null
        val reply = replyResult?.getOrNull()
        val firstPlan = reply?.text?.let(ModelStructuredOutput::objectOrNull)
        val originalInvalid = if (resumeInvalidOnly) p.getString("invalid:${native.id}:$today", null) else reply?.text
        val firstError = if (resumeInvalidOnly) p.getString("invalid-reason:${native.id}:$today", null)
            else if (savedDecision == null && reply != null) dayContractError(firstPlan, now, agendaLimit) else null
        val repairResult = if (firstError != null) {
            if (!resumeInvalidOnly) {
                check(p.edit().putString("invalid:${native.id}:$today", checkNotNull(originalInvalid).take(8_000))
                    .putString("invalid-reason:${native.id}:$today", firstError)
                    .putString(phaseKey, "repair_requesting").commit()) {
                    "原始无效每日决定未保存，禁止补正请求"
                }
            }
            LuluAiServices.gateway.generate(
                characterId = id,
                facts = dailyFacts + "\n【上一条原始决定（尚未执行）】" + checkNotNull(originalInvalid).take(4_000) +
                    "\n【结构错误】" + firstError,
                instruction = "请你本人根据同一事实修正上一条每日规划的 JSON 结构。保留你的兴趣、日程和社交选择，不要因格式错误被程序替你决定。lunch 和 evening 必须明确选 ${leisureLocationOptions().joinToString("/")} 中的实际地点；cafeOrderLunch 和 cafeOrderEvening 若提供必须是 none 或真实咖啡角菜单项 ID；agenda 最多${agendaLimit}项，每项须有未来 HH:mm、title、intent、合法 activityAction、activityArgs 对象和该动作需要的目标/正文；steps 中每项须有合法 tool、args 对象；新即时私信请走 steps 中一次 send_character_message，args 带真实 targetCharacterId 和本人自主决定的 bubbles 数组（文字字符串或仅含 stickerId 的真实表情对象）；顶层 message/messageTo 本轮留空（旧存档兼容），不要重复发送同一段话；post 若有必须是文本。只输出完整的每日规划 JSON 对象。",
                source = "数字世界原住民每日规划·结构补正",
                title = "${native.name} · 日计划补正",
                connectionOverride = selected, contextMode = CompanionContextMode.Full,
                maxTokens = 1_900,
            ).onFailure { error ->
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界居民日程", title = "${native.name}日计划补正失败",
                    message = error.message.orEmpty().take(180))
            }
        } else null
        val repaired = repairResult?.getOrNull()
        val json = savedDecision ?: if (firstError == null) firstPlan
            else repaired?.text?.let(ModelStructuredOutput::objectOrNull)
        val remainingError = if (savedDecision == null && (reply != null || resumeInvalidOnly))
            dayContractError(json, now, agendaLimit) else null
        if (json == null || remainingError != null) {
            // Only a provider's explicit rejection is provably non-generated.
            // A timeout or a failed correction may already have been charged.
            val failedRequest = if (firstError != null) repairResult?.exceptionOrNull()
                else replyResult?.exceptionOrNull()
            val rejected = failedRequest?.let(::isDefinitelyRejectedModelRequest) == true
            val failurePhase = when {
                rejected -> "definite_rejected"
                (reply == null && !resumeInvalidOnly) ||
                    (firstError != null && repaired == null) -> "uncertain"
                else -> "invalid_output"
            }
            val failure = p.edit().putString(phaseKey, failurePhase)
                .putString("last-error:${native.id}:$today", (failedRequest?.message
                    ?: remainingError ?: firstError ?: "").take(180))
            if (rejected) failure.putString("rejected-fingerprint:${native.id}:$today",
                connectionFingerprint(checkNotNull(selected)))
            check(failure.commit()) { "居民每日决定失败状态未保存" }
            return false
        }
        // The exact model decision is durable before any calendar, inner-life,
        // inbox or messaging side effects. Replays retain original request IDs.
        if (savedDecision == null) {
            attachExplorationInput(json, explorationInput)
            check(p.edit().putString(decisionKey, json.toString())
                .putString("decision-at:${native.id}:$today", now.toString())
                .putInt("agenda-budget:${native.id}:$today", agendaLimit)
                .putString(phaseKey, "decided").commit()) {
                "原住民有效模型决定尚未持久化，不能开始副作用"
            }
        }
        val lunch = allowedLeisureLocation(json.optString("lunch")) ?: "home"
        val evening = allowedLeisureLocation(json.optString("evening")) ?: "home"
        val decisionAt = p.getString("decision-at:${native.id}:$today", null)
            ?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: now
        // The source MUST exist before any calendar mutation. In older builds
        // agenda rows could be saved first, leaving an unowned side effect if
        // the process died or the owner withdrew the decision in between.
        if (!ResidentDailyPolicy.activityEnabled(app, id)) return false
        val decisionSource = synchronized(SharedExperienceTimeline) {
            val previous = SharedExperienceTimeline.eventsByIds(id, listOf(eventId)).firstOrNull()
            if (previous == null && !SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(eventId)) {
                SharedExperienceTimeline.record(
                    eventId = eventId, characterId = id, channel = "原住民·每日自我安排",
                    speaker = native.name, source = "resident-daily", occurredAt = decisionAt,
                    evidenceKind = EventEvidenceKind.CharacterStatement, triggerExtraction = false,
                    content = "本人选定的当天安排：午休=$lunch；晚间=$evening；" +
                        "咖啡角午餐意向：${json.optString("cafeOrderLunch", "none")}；晚间意向：${json.optString("cafeOrderEvening", "none")}；" +
                        "晚间想做：${json.optString("eveningActivity").take(95)}；" +
                        "待排程活动=${json.optJSONArray("agenda")?.length() ?: 0}项。" +
                        "这是已保存的本人选择，实际排程与执行以独立回执为准。"
                )
            }
            SharedExperienceTimeline.eventsByIds(id, listOf(eventId))
                .firstOrNull { it.source == "resident-daily" && it.revision == 1L }
        }
        if (decisionSource == null) {
            markSourceUnavailable(p, phaseKey, "last-error:${native.id}:$today")
            return false
        }
        val plan = JSONObject()
            .put("date", date(now))
            .put("lunch", lunch)
            .put("evening", evening)
            .put("cafeOrderLunch", json.optString("cafeOrderLunch", "none"))
            .put("cafeOrderEvening", json.optString("cafeOrderEvening", "none"))
            .put("eveningActivity", json.optString("eveningActivity").trim().take(95))
            .put("mood", json.optString("mood").trim().take(140))
            .put("thought", json.optString("thought").trim().take(250))
        check(prefs(app).edit().putString("plan:${native.id}", plan.toString()).commit()) {
            "原住民日程没有保存"
        }
        val agenda = saveAgenda(app, native, json, now, decisionAt, decisionSource)
        // The owner can edit or withdraw the source while the agenda is being
        // saved. Stop all remaining actions rather than silently treating
        // skipped rows as ordinary scheduling rejections.
        if (!SharedExperienceTimeline.commitIfEvidenceUnchanged(id, listOf(decisionSource)) {}) {
            markSourceUnavailable(p, phaseKey, "last-error:${native.id}:$today")
            return false
        }
        val agendaRejected = (json.optJSONArray("agenda")?.length() ?: 0) - agenda.size
        val decisionEvidenceId = decisionSource.id
        // The same private thought and social perspective channel used by
        // protagonists. An unsupported stranger's bond is never invented.
        // Do not use a 16-item visible-contacts projection as an ACL. A genuine
        // witnessed letter can come from a real contact outside that shortlist.
        val incomingEvents = SharedExperienceTimeline.eventsByIds(id,
            pending.map { ResidentSocialMailbox.evidenceId(it, id) })
        val scopedInnerLife = json.optJSONObject("innerLife")?.let { JSONObject(it.toString()) }
        var mentalEvidenceId = eventId
        scopedInnerLife?.let { scoped ->
            val target = scoped.optJSONObject("social")?.optString("targetId").orEmpty()
            val encounter = (incomingEvents + recentOwnEvents(id))
                .filter { it.evidenceKind == EventEvidenceKind.Observation && !it.occurredAt.isAfter(now) }
                .map(CharacterPerceptionContext::stimulus)
                .lastOrNull { target in it.socialIds }
            // Merely knowing a name is not a new encounter. Use an actual
            // supplied letter/meeting as provenance, so withdrawal works.
            if (!ResidentSocialMailbox.canContact(id, target) || encounter == null) scoped.remove("social")
            if (scoped.has("social") && encounter != null) mentalEvidenceId = encounter.evidenceId
            CharacterInnerLifeStore.observe(
                id, mentalEvidenceId,
                encounter?.description ?: "今天自己的真实处境与安排",
                scoped, encounter?.socialIds.orEmpty(), now,
            )
        }
        CharacterInnerLifeStore.recordInnerVoice(id, mentalEvidenceId, plan.optString("thought"), now)
        CharacterInnerLifeStore.recordCausalTransition(id, mentalEvidenceId,
            appraisal = null, innerLife = scopedInnerLife, innerThoughtBasis = null,
            selectedAction = "plan_day", innerThought = plan.optString("thought"),
            reason = "本人作出的当天安排；尚未执行的活动不能算亲历", now = now)
        val dailyThought = plan.optString("thought").takeIf(String::isNotBlank)
        val dailyMood = plan.optString("mood").takeIf(String::isNotBlank)
        if (dailyThought != null || dailyMood != null) {
            CompanionPresenceStore.update(
                id, statusText = null, gesture = null, innerThought = dailyThought, mood = dailyMood,
                source = "居民日程感知", now = now, provenanceId = mentalEvidenceId,
            )
        }
        rememberExploration(app, id, json, now)
        val post = json.optString("post").trim()
        val postComplete = if (post.isNotBlank()) {
            MomentsStore.initialize(app)
            ToolExecutionStatus.completed(JSONObject(ToolRouter.execute(app, id,
                "publish_moment", JSONObject().put("text", post),
                requestId = "$eventId-post", causeEvidenceId = decisionEvidenceId)))
        } else true
        val messageTo = json.optString("messageTo").trim()
        val message = json.optString("message").trim()
        val messageComplete = if (message.isNotBlank() && messageTo.isNotBlank()) {
            ToolExecutionStatus.completed(JSONObject(ToolRouter.execute(app, id,
                "send_character_message",
                JSONObject().put("targetCharacterId", messageTo).put("text", message),
                requestId = "$eventId-message", causeEvidenceId = decisionEvidenceId)))
        } else true
        val sideTotal = json.optJSONArray("steps")?.length() ?: 0
        val sideReport = executeWakeStepsReport(app, id, json, eventId,
            causeEvidenceId = decisionEvidenceId)
        val sideComplete = sideReport.completedCount == sideTotal
        val sideSettled = sideReport.settledCount == sideTotal
        check(CharacterPhoneInbox.acknowledgeObserved(id, unread)) {
            "已感知的手机未读动态尚未记录"
        }
        pending.lastOrNull()?.let { check(ResidentSocialMailbox.acknowledgeIncoming(id, it.id)) {
            "居民来信处理进度没有保存"
        } }
        // Saving the calendar is not the same as completing the immediate
        // independent actions. Never call a denied message or an unfinished
        // step 'finished'. Recovery uses the same durable decision and exact
        // ToolRouter IDs; settled posts are returned, not published again.
        val immediateComplete = postComplete && messageComplete && sideComplete
        val allComplete = immediateComplete && agendaRejected == 0
        // Live authority may reject a structurally valid agenda (contact
        // revoked, occupied resource, or an expired slot after a crash).
        // That is NOT a fully completed daily decision. It is a settled,
        // inspectable rejection, not permission to buy another model reply
        // or blindly reissue an expired scheduled action.
        val finalPhase = when {
            // Replaying an immutable, durably rejected step will only return
            // the same refusal. Preserve it for the next role decision.
            postComplete && messageComplete && sideSettled && !sideComplete ->
                "finished_with_action_rejections"
            !immediateComplete -> "partial_side_steps"
            agendaRejected > 0 -> "finished_with_agenda_rejections"
            else -> "finished"
        }
        val phaseEdit = p.edit().putString(phaseKey, finalPhase)
        val issueDetails = listOf(
            if (agendaRejected > 0) "有$agendaRejected 项日程未排入" else "",
            if (!sideComplete) sideReport.notes.joinToString("；") else "",
            if (!postComplete || !messageComplete) "即时发帖或私信尚未确认成功" else "",
        ).filter(String::isNotBlank).joinToString("；").take(700)
        if (issueDetails.isNotBlank())
            phaseEdit.putString("last-error:${native.id}:$today", issueDetails)
        check(phaseEdit.commit()) {
            "原住民本次决定的完成状态没有保存"
        }
        return allComplete
    }


    /**
     * One real delivered mail/friend notice -> one independent resident decision.
     * Reuse resident model, character context, shared tools and original timeline;
     * never create an owner's private conversation just to wake a citizen.
     * The paid claim precedes generation, and the exact model choice is saved
     * before tools so an interruption cannot buy or send the same turn twice.
     */
    internal suspend fun runSocialWake(context: Context, characterId: String,
        evidenceId: String, now: Instant = Instant.now()): Boolean {
        if (!characterId.startsWith("resident:") || evidenceId.isBlank()) return false
        return residentTurns.withLock(characterId) {
            val app = context.applicationContext
            initializeBackgroundRuntime(app)
            ResidentCharacterBridge.sync(app, now)
            ResidentSocialMailbox.initialize(app)
            CharacterPhoneInbox.initialize(app)
            CharacterInnerLifeStore.initialize(app)
            val native = ResidentCharacterBridge.nativeResident(characterId)
                ?: return@withLock false
            if (!ResidentDailyPolicy.activityEnabled(app, characterId)) return@withLock false
            val groupNotice = GroupSocialOpportunity.witnessed(characterId, evidenceId)
            val ownerGroup = GroupSocialOpportunity.ownerWitnessed(characterId, evidenceId)
            val momentRef = evidenceId.takeIf { it.startsWith("resident-moment:") }
                ?.removePrefix("resident-moment:")
            val visiblePost = momentRef?.let { ref ->
                val postId = ref.substringBefore(':')
                val observedAt = runCatching { Instant.parse(ref.substringAfter(':')) }.getOrNull()
                MomentsStore.posts.value.firstOrNull { post ->
                    post.id == postId && observedAt != null &&
                        !post.lastActivityAt.isBefore(observedAt) &&
                        MomentFriendAccess.canView(post, characterId)
                } ?: return@withLock false
            }
            val stimulus = if (visiblePost == null) {
                SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
                    .singleOrNull { event ->
                    event.revision == 1L &&
                        ((event.evidenceKind == EventEvidenceKind.Observation &&
                            event.source in setOf("character-message", "owner-on-behalf", "phone:friend")) ||
                            (groupNotice && event.source == "message" &&
                                event.evidenceKind == EventEvidenceKind.CharacterStatement) ||
                            (ownerGroup && event.source == "message" && event.evidenceKind == EventEvidenceKind.UserStatement))
                    } ?: return@withLock false
            } else null
            // Native digital-to-digital phone messages are not user-device
            // interruptions. Like existing private mail, a real group witness
            // is considered only within the same resident's open window.
            val p = prefs(app)
            val key = "resident-social:$characterId:$evidenceId"
            val choiceKey = "$key:choice"
            val phaseKey = "$key:phase"
            val phase = p.getString(phaseKey, "").orEmpty()
            if (phase in setOf("finished", "settled_with_rejections", "source_unavailable"))
                return@withLock false
            val saved = p.getString(choiceKey, null)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            // An interrupted charge may already have succeeded at the provider.
            // Leave unread mail/request available to the next real daily wake
            // instead of automatically buying a duplicate inference.
            if (saved == null && phase.isNotBlank()) return@withLock false
            if (saved == null &&
                !CompanionOnlineStore.residentIsAwake(app, characterId, maxOf(now, Instant.now())))
                return@withLock false
            // Only a fresh decision can acknowledge the particular snapshots it receives.
            val pending = if (saved == null) ResidentSocialMailbox.pendingIncoming(characterId) else emptyList()
            val unread = if (saved == null) CharacterPhoneInbox.unreadMoments(characterId) else emptyList()
            if (saved == null && evidenceId.startsWith("native-mail-") &&
                !ResidentSocialMailbox.hasPendingEvidence(characterId, evidenceId)) return@withLock false
            if (saved == null && visiblePost != null && unread.none { it.id == visiblePost.id })
                return@withLock false
            val chatUnread = if (saved == null) CompanionOnlineStore.unreadChatSnapshot(characterId) else null
            val decided = if (saved != null) saved else {
                val connection = runCatching {
                    ScopedModelSelections.residentSocialConnection()
                }.onFailure { error ->
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字人物社交", title = "${native.name}未能处理社交通知",
                        message = "居民社交模型不可用：${error.message.orEmpty().take(160)}")
                }.getOrNull() ?: return@withLock false
                check(p.edit().putString(phaseKey, "requesting").commit()) {
                    "居民社交通知的模型请求状态未保存"
                }
                val explorationInput = residentEvidence(characterId, pending, now)
                val facts = decisionFacts(native, now, pending, unread, explorationInput) +
                    "\n" + CharacterPhoneInbox.notificationContext(app, characterId) +
                    "\n【本人实际未读聊天】" + chatUnread?.text.orEmpty() +
                    "\n【本轮真实送达的社交通知】evidenceId=$evidenceId；" +
                    (stimulus?.let { "${it.occurredAt}；${it.content.take(400)}" }
                        ?: "本轮有一条可见的朋友圈更新，postId=${visiblePost?.id}，正文见本人未读。")
                val instruction = """
                    你是${native.name}，这是你本人数字手机新送达的真实社交通知。
                    $EXPLORATION_GUIDE
                    只根据你的性格、关系、最近真实经历、未读私信和好友申请决定怎么做。
                    你可以回信、继续旧话题、发朋友圈、回应好友申请、点赞评论、
                    与真实熟人群聊、安排活动，也可以选择暂时不做任何事。
                    若对方提到已经共同经历的游戏或约定，可以依据本人实际见证的记录继续交流，或自主提出下一次真实邀约；不能把自己的提议写成双方已经参与的活动。
                    不要替别人答应好友，不把已发的申请当成已成为好友。${CharacterExpressionGuide.residentPrivateChatDelivery} 不要把同一段话重复安排成两个发送动作。
                    可以一次选择多项独立动作，各自由工具核验；不要求凑数量，
                    也不因为收件就必须回复。所有收件人、帖子和申请必须用实际ID。
                    如果这条真实来信或好友确认令你产生了新的心情、想法或对对方的印象，
                    可以在同一份决定里附带 innerLife，例如 emotion(feeling,cause)、
                    social(targetId,interpretation,reason,dimensions)。只填写自己真实产生的感受，
                    social.targetId 必须是本轮确实见证的来信者或好友申请对方的ID；
                    没有变化时不必填写。不能替对方写心理或宣告双方关系升级。
                    只输出JSON：{"steps":[{"tool":"send_character_message|send_friend_request|respond_friend_request|publish_moment|like_moment|comment_moment|send_group_message|set_social_notifications|create_group_chat|invite_duel_game|respond_duel_invite|digital_world_action|play_solo_game|reschedule_personal_activity|cancel_personal_activity","args":{},"requiresPreviousSuccess":false}]}
                    可选同时附带 "innerLife":{"emotion":{"feeling":"本人感受","cause":"真实触发"},"social":{"targetId":"真实对方ID","interpretation":"自己的印象","reason":"亲眼见证的依据","dimensions":{"trust":"up|down|same","warmth":"up|down|same"}}}}。
                    没有要执行的动作时输出 {"steps":[]}；没有心理变化时省略 innerLife。工具参数按上方本人可用能力目录填写。
                    若有未出口的真实念头，可附 innerThought 和 innerThoughtBasis={focus:刚才的触发,change:新变化或unsaidWhy:缘由}；感受可另写 mood。
                    不得编造已见面、已发信、已发帖或对方已经回应。
                """.trimIndent()
                val initial = LuluAiServices.gateway.generate(
                    characterId = characterId, facts = facts + decisionAttention(app, characterId, "居民本人社交通知",
                        "resident-social:$evidenceId", "真实来信=${pending.size}；未读动态=${unread.size}；本轮通知=${stimulus?.content?.take(300).orEmpty()}"), instruction = instruction,
                    source = "数字人物社交通知", title = "${native.name} · 收到手机通知",
                    connectionOverride = connection,
                    contextMode = CompanionContextMode.Full,
                    memoryRequest = UnifiedMemoryRequest(
                        currentInput = ResidentSocialMailbox.incomingRecallText(characterId, pending),
                        sceneContext = "数字人物私聊与社交通知",
                        recentContext = ResidentSocialMailbox.incomingThreadContext(characterId, pending),
                        taskIntent = "以本人完整身份、关系与记忆理解真实来信，自主选择表达和动作",
                    ),
                    maxTokens = 1_400,
                ).onFailure { error ->
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字人物社交", title = "${native.name}社交决策未完成",
                        message = error.message.orEmpty().take(180))
                }.getOrNull()
                var choice = initial?.text?.let(ModelStructuredOutput::objectOrNull)
                fun errorOf(value: JSONObject?): String? = when {
                    value == null -> "未返回有效JSON对象"
                    value.optJSONArray("steps") == null -> "缺少steps数组"
                    else -> residentStepsContractError(value.optJSONArray("steps"))
                }
                var error = errorOf(choice)
                if (initial != null && error != null) {
                    // One bounded repair only for a genuine wire-contract error.
                    val repaired = LuluAiServices.gateway.generate(
                        characterId = characterId,
                        facts = facts + "\n【上轮结构错误】$error；仅补正结构，不改变真实事件与人物身份。",
                        instruction = instruction,
                        source = "数字人物社交通知·结构补正",
                        title = "${native.name} · 补正社交动作",
                        connectionOverride = connection,
                        contextMode = CompanionContextMode.Full,
                        memoryRequest = UnifiedMemoryRequest(
                            currentInput = ResidentSocialMailbox.incomingRecallText(characterId, pending),
                            sceneContext = "数字人物私聊与社交通知",
                            recentContext = ResidentSocialMailbox.incomingThreadContext(characterId, pending),
                        ),
                        maxTokens = 1_400,
                    ).getOrNull()
                    choice = repaired?.text?.let(ModelStructuredOutput::objectOrNull)
                    error = errorOf(choice)
                }
                if (error != null || choice == null) {
                    p.edit().putString(phaseKey,
                        if (initial == null) "uncertain" else "invalid_output")
                        .putString("$key:error", error ?: "模型请求未完成").commit()
                    return@withLock false
                }
                attachExplorationInput(choice, explorationInput)
                check(p.edit().putString(choiceKey, choice.toString())
                    .putString(phaseKey, "decided").commit()) {
                    "居民社交决定尚未保存，不得执行"
                }
                choice
            }
            if (!ResidentDailyPolicy.activityEnabled(app, characterId)) return@withLock false
            val decisionId = "resident-social-choice-$evidenceId"
            val decisionSource = synchronized(SharedExperienceTimeline) {
                val previous = SharedExperienceTimeline.eventsByIds(
                    characterId, listOf(decisionId)).firstOrNull()
                if (previous == null &&
                    !SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(decisionId)) {
                    val steps = decided.optJSONArray("steps") ?: JSONArray()
                    val selected = (0 until steps.length()).mapNotNull { index ->
                        steps.optJSONObject(index)?.optString("tool")?.takeIf(String::isNotBlank)
                    }
                    SharedExperienceTimeline.record(
                        eventId = decisionId, characterId = characterId,
                        channel = "原住民·社交通知自主决定", speaker = native.name,
                        source = "resident-social-decision",
                        evidenceKind = EventEvidenceKind.CharacterStatement,
                        occurredAt = now, triggerExtraction = false,
                        content = "收到通知=$evidenceId；本人选择的工具=${selected.joinToString("、").take(260).ifBlank { "无" }}。选择不等于执行成功。",
                    )
                }
                SharedExperienceTimeline.eventsByIds(characterId, listOf(decisionId))
                    .firstOrNull {
                        it.source == "resident-social-decision" && it.revision == 1L
                    }
            }
            if (decisionSource == null ||
                !SharedExperienceTimeline.commitIfEvidenceUnchanged(
                    characterId, listOfNotNull(stimulus, decisionSource)) {} ||
                (visiblePost != null && MomentsStore.posts.value.none {
                    it.id == visiblePost.id && MomentFriendAccess.canView(it, characterId)
                })) {
                p.edit().putString(phaseKey, "source_unavailable").commit()
                return@withLock false
            }
            // The phone stimulus is evidence of what this person really saw.
            // Reuse the exact inner-life authority used by daily decisions;
            // a social-notice decision must not become an action-only dead end.
            // Only a witnessed counterpart can own a new subjective impression.
            decided.optJSONObject("innerLife")?.takeIf { stimulus != null }?.let { innerLife ->
                val witnessed = CharacterPerceptionContext.stimulus(checkNotNull(stimulus))
                CharacterInnerLifeStore.observe(
                    characterId, checkNotNull(stimulus).id, witnessed.description, innerLife,
                    witnessed.socialIds, now)
            }
            if (stimulus != null) {
                CharacterExplorationContinuity.returned(app, characterId, decided, listOf(stimulus.id), now,
                    observeInnerLife = false)
            }
            rememberExploration(app, characterId, decided, now)
            val report = executeWakeStepsReport(app, characterId, decided, decisionId,
                causeEvidenceId = decisionSource.id, groupNoticeFollowUp = true)
            chatUnread?.let { CompanionOnlineStore.markSeen(characterId, it) }
            check(CharacterPhoneInbox.acknowledgeObserved(characterId, unread)) {
                "居民真实看过的朋友圈未读回执没有保存"
            }
            pending.lastOrNull()?.let {
                check(ResidentSocialMailbox.acknowledgeIncoming(characterId, it.id)) {
                    "居民收到的私信处理进度没有保存"
                }
            }
            val count = decided.optJSONArray("steps")?.length() ?: 0
            val finalPhase = when {
                report.completedCount == count -> "finished"
                report.settledCount == count -> "settled_with_rejections"
                else -> "partial_side_steps"
            }
            check(p.edit().putString(phaseKey, finalPhase).commit()) {
                "居民社交动作结果状态没有保存"
            }
            report.completedCount == count
        }
    }

    suspend fun tick(context: Context, now: Instant = Instant.now()): Int {
        val app = context.applicationContext
        // WorkManager can start a cold process without MigrationActivity.
        // Restore the same repositories and model archive before any claims.
        initializeBackgroundRuntime(app)
        appContext = app
        ResidentDailyRoutine.refresh(app, now)
        ResidentSocialMailbox.initialize(app)
        MomentsStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        ScopedModelSelections.initialize(app)
        // Every registered resident gets a chance; the old .take(24) left later
        // residents permanently unscheduled. Bound concurrent remote requests instead.
        val semaphore = Semaphore(3)
        val succeeded = coroutineScope {
            DigitalWorldExpansionStore.residents().map { native ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        try {
                            runOnce(app, native, now)
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                                source = "数字世界居民日程",
                                title = "${native.name}的每日安排未完成",
                                message = error.message.orEmpty().take(180))
                            false
                        }
                    }
                }
            }.awaitAll().count { it }
        }
        // A completed planning decision may change today's free time if it
        // wasn't already reached, without rewriting a finished duty receipt.
        ResidentDailyRoutine.refresh(app, now)
        return succeeded
    }

    fun refreshAfterActivityChange(context: Context) {
        CompanionOnlineStore.closePausedResidentWindows(context)
        RoleDayScheduleStore.restorePending(context)
        schedule(context)
    }

    fun schedule(context: Context) {
        val app = context.applicationContext
        appContext = app
        ScopedModelSelections.initialize(app)
        DigitalWorldExpansionStore.initialize(app)
        val manager = WorkManager.getInstance(app)
        // Migrate away from a rolling 24-hour period: local 08:00 is a stable calendar time.
        manager.cancelUniqueWork(WORK_PERIODIC)
        manager.cancelUniqueWork(WORK_NOW)
        val now = Instant.now()
        val next = nextPlanningTime(now)
        val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<ResidentDailyDecisionWorker>()
            .setConstraints(network)
            .setInitialDelay(Duration.between(now, next).toMillis().coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .build()
        manager.enqueueUniqueWork("${WORK_FIXED}-${date(next)}", ExistingWorkPolicy.KEEP, request)
        // If the app first opens after planning time, seed today's missing agendas once.
        // Claim() still owns each citizen's paid daily opportunity.
        if (now.atZone(ZoneId.systemDefault()).toLocalTime() >= DAILY_PLANNING_TIME &&
            runCatching { ScopedModelSelections.selectedArchiveId(SCOPE) }.getOrNull() != null) {
            val residents = DigitalWorldExpansionStore.residents()
            val savedRecovery = residents.asSequence().filter {
                hasSavedDayToResume(app, it.id, now)
            }.map {
                prefs(app).getInt(dayRecoveriesKey(it.id, date(now)), 0)
            }.minOrNull()
            val needsCatchup = savedRecovery != null || residents.any {
                val role = ResidentCharacterBridge.characterId(it.id)
                ResidentDailyPolicy.activityEnabled(app, role) &&
                    (prefs(app).getString("attempt:${it.id}", "") != date(now) ||
                        hasSafeDayRequestToRetry(app, it.id, now))
            }
            if (needsCatchup) {
                // KEEP on a single daily catch-up name cannot enqueue the next
                // recovery while that very Worker is running. Distinct bounded
                // saved-decision generations make both permitted replays
                // reachable without a new paid model request or an endless loop.
                manager.enqueueUniqueWork(catchupWorkName(now, savedRecovery),
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<ResidentDailyDecisionWorker>()
                        .setConstraints(network)
                        .setInitialDelay(if (savedRecovery != null) 120L else 0L,
                            TimeUnit.SECONDS).build())
            }
        }
    }
}

internal class ResidentDailyDecisionWorker(
    appContext: Context, params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = try {
        withContext(Dispatchers.IO) { ResidentDailyDecision.tick(applicationContext) }
        ResidentDailyDecision.schedule(applicationContext)
        Result.success()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        com.jiacimu.lulu.LuluRepositories.performance.recordError(
            source = "数字世界居民日程", title = "原住民每日计划未执行完毕",
            message = error.message.orEmpty().take(180))
        Result.failure()
    }
}
