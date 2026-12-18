package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RoleDayPlan(
    val id: String,
    val characterId: String,
    val title: String,
    val intent: String,
    val dueAt: Instant,
    val createdAt: Instant,
    val status: String = "planned",
    val activityAction: String = "",
    val resolvedAt: Instant? = null,
    val resultEvidenceId: String = "",
    val resultSummary: String = "",
    val rescheduleCount: Int = 0,
    val repeat: String = "once",
    /** Reference into innerLife.motives, never another goal record. */
    val motiveId: String = "",
    val targetCharacterId: String = "",
    val targetResidentId: String = "",
    val locationCode: String = "",
    /** Requires a fresh decision. Explicit world activity/object IDs identify the planned outcome;
     * wording and other nonidentity arguments remain suggestions. */
    val activityArgs: String = "",
    /** Accepted long-term promise that motivated this specific time slot. */
    val commitmentTaskId: String = "",
    /** Assigned by the real autonomous entry point, never by model-authored args. */
    val selfInitiated: Boolean = false,
    /** Original unresolved concern; this is not another goal ledger. */
    val concernId: String = "",
    /** Exact model decision that created this plan; never inferred from matching prose or time. */
    val originEvidenceId: String = "",
    val originEvidenceRevision: Long = 0L,
    /** Calendar-atomic provenance of a resident due mutation, never model-supplied. */
    val lastMutationRequestId: String = "",
    /** The schedule worker handed the due item to the role; NOT evidence of execution. */
    val lastWakeHandoffAt: Instant? = null,
    val quickConcernCheck: Boolean = false,
    val recoveryConcernCheck: Boolean = false,
)

internal fun RoleDayPlan.isConcernCheck(): Boolean =
    concernId.isNotBlank() && activityAction.isBlank() && (selfInitiated || recoveryConcernCheck)

private val quickConcernInterval = Duration.ofMinutes(1)
private val quickConcernWindow = Duration.ofMinutes(10)
private val quickConcernDeliveryGrace = Duration.ofMinutes(3)

internal fun RoleDayPlan.concernStillOpen(now: Instant): Boolean {
    if (!isConcernCheck()) return true
    // Retired automatic sleep recovery is not a role-authored appointment.
    if (recoveryConcernCheck) return false
    if (quickConcernCheck && now.isAfter(dueAt.plus(quickConcernDeliveryGrace))) return false
    return CharacterOpenConcernRuntime.active(
        CharacterInnerLifeStore.snapshot(characterId).optJSONArray("openConcerns"), now,
    ).any { it.optString("id") == concernId }
}

/** Use device-local calendar dates for context, but retain the exact instant for tool revision guards. */
internal fun RoleDayPlan.localDueTime(zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
    dueAt.atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX"))

internal fun RoleDayPlan.overdueLabel(now: Instant,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
    if (!dueAt.isBefore(now)) return ""
    val elapsed = Duration.between(dueAt, now)
    val hours = elapsed.toHours()
    val age = if (hours > 0) "${hours}小时" else if (elapsed.toMinutes() > 0)
        "${elapsed.toMinutes()}分钟" else "不足1分钟"
    val days = java.time.temporal.ChronoUnit.DAYS.between(
        dueAt.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())
    return when {
        days == 1L -> "【已过期$age｜昨日旧日程】"
        days > 1L -> "【已过期$age｜${days}天前旧日程】"
        else -> "【已过原定时间$age】"
    }
}

internal const val STALE_PLAN_REVIEW_GUIDANCE =
    "像真人回看旧备忘录一样，看到已经过时（如昨天的买午饭、场景已过的回看）、已经办完或不再需要的旧日程，请在本轮 steps 中顺手调用 cancel_personal_activity(planId,expectedDueAt,reason) 清理，或用 reschedule_personal_activity(planId,expectedDueAt,dueAt,reason) 改到新的合理时间；不要一直堆在待处理里。仍有意义的事由本人决定继续，不能把取消、改期或时间流逝当成已执行，也不能因此取消独立的长期责任。"

/**
 * An executed personal plan has a durable action receipt, not a verdict on
 * the owner's real-life goal. A next-day rollover must not hide a late-night
 * action when the owner comes back after midnight and reports it didn't help.
 */
internal fun RoleDayPlan.recentExecutionReceiptContext(now: Instant): String {
    val at = resolvedAt ?: return ""
    if (status == "expired" || resultEvidenceId.isBlank() || at.isAfter(now) ||
        Duration.between(at, now) > Duration.ofHours(16)) return ""
    return "上一次已执行的日程动作=${at}；真实动作证据ID=${resultEvidenceId}；" +
        "动作回执=${resultSummary.take(160)}。这只证明该日程指定动作已执行；" +
        "若主人原本还托付了某个后续生活目标，不能据此推断已经达成。" 
}

/** Intentions chosen by each role, never reconstructed from outgoing chat messages. */
object RoleDayScheduleStore {
    private const val PREFS = "lulu_role_day_plans_v1"
    private const val KEY = "plans"
    private val revisions = MutableStateFlow(0L)
    val changes = revisions

    private fun store(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun plans(context: Context, characterId: String, now: Instant = Instant.now()): List<RoleDayPlan> {
        archiveStalePlans(context, characterId, now)
        return storedPlans(context, characterId)
    }

    // Only the cold worker's preliminary lookup may read before runtime initialization.
    internal fun storedPlans(context: Context, characterId: String): List<RoleDayPlan> =
        all(context).filter { it.characterId == characterId }.sortedBy { it.dueAt }

    internal fun staleDuePlans(records: List<RoleDayPlan>, now: Instant): List<RoleDayPlan> =
        records.filter { it.status == "due" && Duration.between(it.dueAt, now) > Duration.ofHours(2) }
            .sortedBy { it.dueAt }

    /** Hygiene only: retain the original record and never claim execution or settle a commitment. */
    @Synchronized
    fun archiveStalePlans(context: Context, characterId: String, now: Instant = Instant.now()) {
        val previous = all(context)
        val active = previous.filter { it.characterId == characterId && it.status in setOf("planned", "due") }
        if (active.isEmpty()) return
        // A cold read must not interpret an uninitialized concern store as an empty mind.
        if (active.any { it.isConcernCheck() }) CharacterInnerLifeStore.initialize(context)
        val changes = active.mapNotNull { plan ->
            val age = Duration.between(plan.dueAt, now)
            val revised = when {
                plan.isConcernCheck() && !plan.concernStillOpen(now) ->
                    plan.copy(status = "expired", resolvedAt = now,
                        resultSummary = if (plan.recoveryConcernCheck) "旧自动休眠补查已并入普通感知；原挂心保留" else "原挂心已结束或超时，自动归档")
                plan.repeat == "daily" && age > Duration.ofHours(12) ->
                    // Preserve the preceding real receipt (if any); rolling a missed
                    // occurrence is not a new execution and must not create one.
                    plan.copy(dueAt = nextDailyDue(plan.dueAt, now), status = "planned",
                        lastWakeHandoffAt = null)
                plan.repeat == "once" && plan.status == "due" &&
                    plan.lastWakeHandoffAt != null && age > Duration.ofHours(24) ->
                    plan.copy(status = "expired", resolvedAt = now,
                        resultSummary = "已过期超过24小时，自动归档以免堆积")
                else -> null
            }
            revised?.let { plan.id to it }
        }.toMap()
        if (changes.isEmpty()) return
        persist(context, previous.map { if (it.characterId == characterId) changes[it.id] ?: it else it })
        changes.values.forEach { plan ->
            runCatching {
                if (plan.status == "expired") {
                    WorkManager.getInstance(context.applicationContext)
                        .cancelUniqueWork("role-own-plan-${plan.id}")
                } else {
                    // REPLACE invalidates the obsolete slot; the worker also checks dueAt.
                    scheduleWake(context, plan, now)
                }
            }.onFailure { android.util.Log.w("LuluSchedule", "Stale plan wake refresh failed", it) }
        }
        // Scheduling failure leaves the durable new slot eligible for restorePending.
        refreshAutonomousWake(context)
    }

    private fun all(context: Context): List<RoleDayPlan> = runCatching {
        val raw = JSONArray(store(context).getString(KEY, "[]"))
        (0 until raw.length()).mapNotNull { index ->
            val o = raw.optJSONObject(index) ?: return@mapNotNull null
            runCatching {
                RoleDayPlan(o.getString("id"), o.getString("characterId"),
                    o.getString("title"), o.optString("intent"),
                    Instant.parse(o.getString("dueAt")), Instant.parse(o.getString("createdAt")),
                    o.optString("status", "planned"),
                    o.optString("activityAction"),
                    o.optString("resolvedAt").takeIf(String::isNotBlank)?.let(Instant::parse),
                    o.optString("resultEvidenceId"), o.optString("resultSummary"),
                    o.optInt("rescheduleCount", 0),
                    o.optString("repeat", "once"), o.optString("motiveId"),
                    o.optString("targetCharacterId"), o.optString("targetResidentId"),
                    o.optString("locationCode"), o.optString("activityArgs"),
                    o.optString("commitmentTaskId"), o.optBoolean("selfInitiated", false),
                    o.optString("concernId"), o.optString("originEvidenceId"),
                    o.optLong("originEvidenceRevision", 0L),
                    o.optString("lastMutationRequestId"),
                    o.optString("lastWakeHandoffAt").takeIf(String::isNotBlank)?.let(Instant::parse),
                    o.optBoolean("quickConcernCheck"), o.optBoolean("recoveryConcernCheck"))
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun persist(context: Context, records: List<RoleDayPlan>) {
        val json = JSONArray()
        records.forEach { p ->
            json.put(JSONObject().put("id", p.id).put("characterId", p.characterId)
                .put("title", p.title).put("intent", p.intent)
                .put("dueAt", p.dueAt.toString()).put("createdAt", p.createdAt.toString())
                .put("status", p.status)
                .put("activityAction", p.activityAction)
                .put("resolvedAt", p.resolvedAt?.toString().orEmpty())
                .put("resultEvidenceId", p.resultEvidenceId)
                .put("resultSummary", p.resultSummary)
                .put("rescheduleCount", p.rescheduleCount)
                .put("repeat", p.repeat).put("motiveId", p.motiveId)
                .put("targetCharacterId", p.targetCharacterId)
                .put("targetResidentId", p.targetResidentId)
                .put("locationCode", p.locationCode)
                .put("activityArgs", p.activityArgs)
                .put("commitmentTaskId", p.commitmentTaskId)
                .put("selfInitiated", p.selfInitiated).put("concernId", p.concernId)
                .put("originEvidenceId", p.originEvidenceId)
                .put("originEvidenceRevision", p.originEvidenceRevision)
                .put("lastMutationRequestId", p.lastMutationRequestId)
                .put("lastWakeHandoffAt", p.lastWakeHandoffAt?.toString().orEmpty())
                .put("quickConcernCheck", p.quickConcernCheck)
                .put("recoveryConcernCheck", p.recoveryConcernCheck))
        }
        check(store(context).edit().putString(KEY, json.toString()).commit()) {
            "个人日程未能保存"
        }
        revisions.value += 1
    }

    /** Only real, independently verifiable actions can settle a plan. */
    val verifiableActions = setOf(
        "read_book", "play_solo_game", "digital_world_action", "write_journal", "publish_moment",
        "send_private_message", "send_character_message",
    )

    /** Every registered real tool can be planned; the live executor still checks actual permission.
     * Exclude lifecycle and planning operations rather than inventing a second tool registry. */
    private val scheduleControlTools = setOf(
        "plan_personal_activity", "reschedule_personal_activity", "cancel_personal_activity",
        "go_offline", "ring_in_call_wake", "cloud_task",
    )

    internal fun canSchedule(action: String): Boolean {
        val registered = CapabilityRegistry.scheduledActionName(action)
        return registered.isNotBlank() && registered !in scheduleControlTools &&
            CapabilityRegistry.canChoose(registered)
    }

    /** A saved decision can be serialized again with different object key order.
     * Compare only structured values: no argument removal, sorting arrays or rewriting old rows. */
    internal fun sameActivityArgs(left: String, right: String): Boolean {
        if (left == right) return true
        fun parse(raw: String): JSONObject {
            val tokens = JSONTokener(raw)
            val value = tokens.nextValue() as JSONObject
            require(tokens.nextClean() == '\u0000')
            return value
        }
        fun same(a: Any?, b: Any?): Boolean = when (a) {
            is JSONObject -> b is JSONObject && a.length() == b.length() &&
                a.keys().asSequence().all { key -> b.has(key) && same(a.opt(key), b.opt(key)) }
            is JSONArray -> b is JSONArray && a.length() == b.length() &&
                (0 until a.length()).all { same(a.opt(it), b.opt(it)) }
            else -> a == b
        }
        // Empty legacy values or unreadable arguments must not alias a different choice.
        return runCatching { same(parse(left), parse(right)) }.getOrDefault(false)
    }

    /** A repeated model action must not create another alarm for the same slot.
     * Different topics, times or activities remain independent choices. */
    internal fun duplicateOwnPlan(existing: RoleDayPlan, proposed: RoleDayPlan): Boolean {
        if (existing.characterId != proposed.characterId ||
            existing.status !in setOf("planned", "due") ||
            CapabilityRegistry.scheduledActionName(existing.activityAction) !=
                CapabilityRegistry.scheduledActionName(proposed.activityAction) ||
            existing.repeat != proposed.repeat ||
            existing.motiveId != proposed.motiveId ||
            existing.concernId != proposed.concernId ||
            existing.quickConcernCheck != proposed.quickConcernCheck ||
            (proposed.quickConcernCheck && existing.originEvidenceId != proposed.originEvidenceId) ||
            existing.commitmentTaskId != proposed.commitmentTaskId ||
            existing.targetCharacterId != proposed.targetCharacterId ||
            existing.targetResidentId != proposed.targetResidentId ||
            existing.locationCode != proposed.locationCode ||
            kotlin.math.abs(java.time.Duration.between(existing.dueAt, proposed.dueAt).seconds) > 60L ||
            !sameActivityArgs(existing.activityArgs, proposed.activityArgs)
        ) return false
        val sameGoal = proposed.motiveId.isNotBlank() || proposed.concernId.isNotBlank() ||
            runCatching { JSONObject(proposed.activityArgs).optString("goalId") }.getOrDefault("").isNotBlank()
        return sameGoal || (existing.title.trim() == proposed.title.trim() &&
            existing.intent.trim() == proposed.intent.trim())
    }

    /** Preserve the role's selected wall-clock slot in UTC calendar days.
     * Skipped occurrences never create a backlog of automatic messages. */
    internal fun nextDailyDue(originalDue: Instant, now: Instant): Instant {
        val seconds = Duration.between(originalDue, now.plusSeconds(60)).seconds
        val days = (seconds / Duration.ofDays(1).seconds + 1L).coerceAtLeast(1L)
        return originalDue.plus(Duration.ofDays(days))
    }

    /** A lasting responsibility stays reviewable after one child step was planned.
     * Different study/rest/meal checks may be independently scheduled. */
    fun undatedCommitmentsToPlan(context: Context, characterId: String): List<CommitmentTask> =
        CommitmentTaskStore.active(characterId).filter(CommitmentTask::needsUndatedActionReview)


    /**
     * A single bridge from existing subjective motives and real opportunities to
     * executable self-selected time slots. Never generate a fixed day template:
     * the same personality decision that can act now can also decide later.
     */
    fun planningOpportunityContext(context: Context, characterId: String, now: Instant = Instant.now(),
                                   canonicalResponsibilitiesPresent: Boolean = false): String {
        val tasks = undatedCommitmentsToPlan(context, characterId)
        val pendingPlans = plans(context, characterId, now).filter {
            !it.isConcernCheck() && it.status in setOf("planned", "due")
        }
        val linkedPlans = pendingPlans.filter { it.commitmentTaskId.isNotBlank() }
            .groupBy(RoleDayPlan::commitmentTaskId)
        val own = pendingPlans.filter { it.selfInitiated }.take(5)
        val motives = CharacterMotiveState.active(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
        ).take(4)
        return buildString {
            appendLine("【自己的生活计划｜请与主人交办事项严格分开】")
            appendLine("主人要求的提醒、监督和约定属于对主人的责任；即使今天安排了几项，也不能代表你自己已经有想过的生活。自主生活从本人的长期心愿、真正在意的兴趣、真实经历、现实情绪、好奇或真实社交中生长，不以主人发布任务为前提。")
            if (motives.isNotEmpty()) {
                appendLine("现在仍在意的本人心愿（只提供候选，不是当天必须执行的任务）：")
                motives.forEach { m ->
                    appendLine("- motiveId=${m.optString("id")}；想做=${m.optString("aim").take(110)}；因为=${m.optString("why").take(100)}；下一步=${m.optString("nextStep").take(100)}")
                }
            }
            if (own.isNotEmpty()) {
                appendLine("已经由本人自主选择、仍待兑现的个人活动：")
                own.forEach {
                    appendLine("- planId=${it.id}；${it.title}；时间=${it.dueAt}；原因=${it.intent.take(100)}")
                }
                appendLine("可以继续过自己的生活、提早做别的事，或依据新想法改期/取消。不要每次唤醒都把已有计划复制一遍。")
            } else {
                appendLine("目前没有本人自主选择且待兑现的生活活动（用户提醒不计）。想做的事如果只停在念头里，之后不会到点发生；可在此轮本人决策中主动选择安排，或者确实决定独处与休息。")
            }
            appendLine("若真想稍后读书、社交、探索或游戏，由本人根据真实动机、时间与有效能力自己选择未来时刻，通过 plan_personal_activity 保存；已有 motiveId 可关联。")
            appendLine("同轮 steps 可以安排多件独立活动，也可以安静独处；已有近期个人日程会到点唤醒，不必另开定时打卡。")
            if (tasks.isNotEmpty()) {
                appendLine("【仍未安排下一步的主人责任｜需要本人主动复议，不是已设置的闹钟】")
                appendLine("现在本地时间=${now.atZone(java.time.ZoneId.systemDefault())}；这类约定没有实际系统闹钟，不可假称已安排。")
                tasks.take(6).forEach { task ->
                    if (canonicalResponsibilitiesPresent)
                        appendLine("- commitmentTaskId=${task.id}；待安排（目标、状态、条件见未完成责任栏）")
                    else
                        appendLine("- commitmentTaskId=${task.id}；状态=${task.status}；约定=${task.goal}；创建=${task.createdAt}；完成条件=${task.completionCondition.take(130)}")
                    linkedPlans[task.id].orEmpty().take(4).forEach { plan ->
                        appendLine("  已安排 planId=${plan.id}；${plan.title.take(80)}；时间=${plan.dueAt}；动作=${plan.activityAction.ifBlank { "到时本人决定" }}；状态=${plan.status}")
                    }
                    val extra = linkedPlans[task.id].orEmpty().size - 4
                    if (extra > 0) appendLine("  同一责任还有${extra}项待执行安排，详见日程；不要重复建立。")
                }
                appendLine("你可以自己选下一步，不要把待确认一律理解为只能等用户：先判断确实缺少用户必须决定的条件，还是缺少你自己可决定的执行办法。前者选择合适时机询问或安排一次确认，绝不代用户编造答案；后者可自己选择未来时间，plan_personal_activity 关联 commitmentTaskId、title、intent、dueAt 与真实 activityAction，也可现在直接使用有权限的工具。一项长期责任可以分出学习、睡觉、吃饭等不同时刻的多项行动，每项独立回执；已经安排的相同步骤不要再建。行动成功不等于整个责任完成，还须观察实际结果。")
            }
            appendLine("现在可以执行、留到日后、改变心意或者暂时什么都不做；只有程序的实际工具和回执证明完成，不得用想象中的行动填日记或制造假经历。")
        }.trim()
    }

    fun plannedContext(context: Context, characterId: String, now: Instant = Instant.now()): String =
        plannedContext(plans(context, characterId, now), now)

    internal fun plannedContext(records: List<RoleDayPlan>, now: Instant): String {
        // Real completed actions are shown briefly, whether this was a
        // one-shot plan or an already-rolled daily plan. No second planner,
        // wake-up or inferred sleep result is created here.
        val recent = records.filter { it.recentExecutionReceiptContext(now).isNotBlank() }
            .sortedByDescending { it.resolvedAt }.take(3)
        val recentIds = recent.map(RoleDayPlan::id).toSet()
        val future = records.filter {
            !it.isConcernCheck() && it.id !in recentIds && it.status in setOf("planned", "due")
        }.sortedBy { it.dueAt }
        return (recent + future).joinToString("\n") { plan ->
            buildList {
                add("planId=${plan.id}")
                add(plan.title)
                add("原定本地时间=${plan.localDueTime()}${plan.overdueLabel(now)}")
                plan.intent.takeIf(String::isNotBlank)?.let { add("动机=$it") }
                if (plan.repeat != "once") add("重复=${plan.repeat}")
                add("状态=${plan.status}")
                plan.activityAction.takeIf(String::isNotBlank)?.let { add("动作=$it") }
                plan.targetCharacterId.ifBlank { plan.targetResidentId }.takeIf(String::isNotBlank)?.let { add("对象=$it") }
                plan.locationCode.takeIf(String::isNotBlank)?.let { add("地点=$it") }
                plan.motiveId.takeIf(String::isNotBlank)?.let { add("关联意愿=$it") }
                plan.concernId.takeIf(String::isNotBlank)?.let { add("关联挂心=$it") }
                plan.commitmentTaskId.takeIf(String::isNotBlank)?.let { add("关联约定=$it") }
                plan.activityArgs.takeIf { it.isNotBlank() && it != "{}" }?.let { add("预选参数=${it.take(240)}") }
                plan.resultSummary.takeIf(String::isNotBlank)?.let { add("上次记录=$it") }
                add("expectedDueAt=${plan.dueAt}")
                plan.recentExecutionReceiptContext(now).takeIf(String::isNotBlank)?.let(::add)
            }.joinToString("，")
        }
    }

    /**
     * A character can choose another short review while this conversation is
     * recent. Each wake is a one-off appointment in the same calendar. Only one
     * short appointment may be pending for this role, regardless of topic count.
     */
    @Synchronized
    internal fun arrangeQuickConcernCheck(
        context: Context, characterId: String, appraisal: JSONObject?, decisionEvidenceId: String,
        observedAt: Instant, now: Instant = Instant.now(),
    ) {
        if (decisionEvidenceId.isBlank() || !ProactivePerceptionPolicyStore.get(characterId).enabled) return
        val choices = CharacterOpenConcernRuntime.proposals(appraisal).filter {
            it.opt("reviewSoon") == true &&
                it.optString("status", "open").trim().lowercase() in setOf("open", "revise", "resume")
        }
        if (choices.isEmpty()) return
        val dueAt = now.plus(quickConcernInterval)
        // A role can choose a short concern check in any scene, not just private
        // chat. Only actual user statements or observed device events extend
        // the bounded evidence window; synthetic periodic reviews cannot.
        val anchor = SharedExperienceTimeline.latestQuickConcernAnchor(characterId, now) ?: return
        if (dueAt.isAfter(anchor.plus(quickConcernWindow))) return

        val decisionEvent = SharedExperienceTimeline.eventsByIds(characterId, listOf(decisionEvidenceId))
            .singleOrNull() ?: return
        val existing = plans(context, characterId, now).filter(RoleDayPlan::quickConcernCheck)
        if (existing.any {
                (it.originEvidenceId == decisionEvent.id && it.originEvidenceRevision == decisionEvent.revision) ||
                    (it.status == "planned" && it.dueAt.isAfter(observedAt) && it.concernStillOpen(now))
            }) return
        val active = CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("openConcerns"), now,
        )
        val grounded = CharacterPerceptionContext.liveEvidenceIds(characterId, active.map { it.optString("evidenceId") })
        val concern = choices.firstNotNullOfOrNull { choice ->
            val threadId = choice.optString("threadId").trim()
            val topicKey = choice.optString("topicKey").trim().lowercase()
                .replace(Regex("[^a-z0-9_-]"), "").take(70)
            val focus = choice.optString("focus").trim()
            active.singleOrNull {
                it.optString("evidenceId") in grounded && when {
                    threadId.isNotBlank() -> it.optString("id") == threadId
                    topicKey.isNotBlank() -> it.optString("topicKey") == topicKey
                    focus.isNotBlank() -> it.optString("focus") == focus && it.optString("evidenceId") == decisionEvidenceId
                    else -> false
                }
            }
        } ?: return
        arrange(
            context, characterId, "主动关心 · " + concern.optString("focus").take(80),
            "本人选择约一分钟后回看当前情况", dueAt, now, selfInitiated = true,
            concernId = concern.getString("id"), originEvidenceId = decisionEvent.id,
            originEvidenceRevision = decisionEvent.revision, quickConcernCheck = true,
        )
    }

    internal fun hasImminentQuickConcernCheck(context: Context, characterId: String,
        now: Instant, horizonMillis: Long): Boolean = plans(context, characterId, now).any {
        it.quickConcernCheck && it.status in setOf("planned", "due") &&
            it.lastWakeHandoffAt == null && it.concernStillOpen(now) &&
            !it.dueAt.isAfter(now.plusMillis(horizonMillis)) &&
            !it.dueAt.isBefore(now.minusMillis(horizonMillis))
    }

    internal fun futureConcernChecks(context: Context, characterId: String, now: Instant): Map<String, Instant> =
        futureConcernChecks(plans(context, characterId, now), now)

    internal fun futureConcernChecks(records: List<RoleDayPlan>, now: Instant): Map<String, Instant> =
        records.filter {
            it.concernId.isNotBlank() && it.status == "planned" && it.dueAt.isAfter(now)
        }.groupBy(RoleDayPlan::concernId).mapValues { (_, plans) -> plans.minOf(RoleDayPlan::dueAt) }

    internal fun ownConcernChecksCoverActive(context: Context, characterId: String, now: Instant): Boolean {
        val active = CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("openConcerns"), now)
        val planned = futureConcernChecks(context, characterId, now)
        return active.isNotEmpty() && active.all { it.optString("id") in planned }
    }

    /** Already persisted personal commitments outrank a generic periodic sleep timer.
     * Overdue plans are owned by their existing worker; don't replay them every sweep. */
    fun nextPlannedWakeAt(context: Context, characterId: String, now: Instant): Instant? =
        plans(context, characterId, now).asSequence()
            .filter { it.status == "planned" && it.dueAt.isAfter(now) }
            .minOfOrNull { it.dueAt }

    /** A self-chosen ACTIVITY is an independent wake owner, not a user reminder.
     * An isolated far-future plan cannot indefinitely disable everyday awareness. */
    fun nextSelfDirectedWakeAt(context: Context, characterId: String, now: Instant): Instant? =
        plans(context, characterId, now).asSequence()
            .filter { it.selfInitiated && it.commitmentTaskId.isBlank() &&
                // Only executable intentions can replace fallback attention;
                // a vague calendar note alone cannot account for the day.
                it.activityAction.isNotBlank() &&
                it.status == "planned" && it.dueAt.isAfter(now) &&
                it.dueAt <= now.plus(Duration.ofDays(1)) }
            .minOfOrNull { it.dueAt }

    private fun refreshAutonomousWake(context: Context) {
        ProactivePerceptionScheduler.scheduleNextDue(context.applicationContext)
    }

    private fun scheduleWake(context: Context, plan: RoleDayPlan, now: Instant,
        replace: Boolean = true, appendToCurrentWork: Boolean = false,
    ) {
        val wakeAt = plan.dueAt
        val delay = Duration.between(now, wakeAt).toMillis().coerceAtLeast(1_000L)
        val request = OneTimeWorkRequestBuilder<RoleScheduleWakeWorker>()
            .setInputData(Data.Builder().putString("roleId", plan.characterId)
                .putString("planId", plan.id)
                .putString("dueAt", plan.dueAt.toString()).build())
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            // The role decision requires a model connection. Keep one durable
            // due worker pending offline rather than consuming it as a failed
            // no-network model attempt.
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "role-own-plan-${plan.id}",
            when {
                appendToCurrentWork -> ExistingWorkPolicy.APPEND_OR_REPLACE
                replace -> ExistingWorkPolicy.REPLACE
                else -> ExistingWorkPolicy.KEEP
            }, request)
    }

    /** A missed WorkManager delivery must remain a real due opportunity after process
     * death or a date rollover. Request one missing handoff, never replay the old
     * action or silently declare the promise fulfilled. The existing role decision
     * then chooses whether to act, defer, or cancel. */
    internal fun needsWakeRestoration(plan: RoleDayPlan, now: Instant): Boolean =
        if (plan.characterId.startsWith("resident:")) {
            plan.status == "planned" && plan.dueAt.isAfter(now)
        } else {
            plan.status == "planned" ||
                (plan.status == "due" && plan.lastWakeHandoffAt == null && !plan.dueAt.isAfter(now))
        }

    fun restorePending(context: Context, now: Instant = Instant.now()) {
        all(context).map(RoleDayPlan::characterId).distinct().forEach {
            archiveStalePlans(context, it, now)
        }
        all(context).filter { plan ->
            needsWakeRestoration(plan, now) ||
                (plan.characterId.startsWith("resident:") &&
                    ResidentDailyPolicy.activityEnabled(context, plan.characterId) &&
                    plan.status == "planned" && !plan.dueAt.isAfter(now)) ||
                (plan.status in setOf("due", "completed") &&
                    plan.characterId.startsWith("resident:") &&
                    (ResidentDailyDecision.hasSavedDueToResume(context, plan) ||
                        ResidentDailyDecision.hasSafeDueRequestToRetry(context, plan)))
        }.forEach { plan ->
            runCatching { scheduleWake(context, plan, now, replace = false) }
                .onFailure { android.util.Log.w("LuluSchedule", "Role wake restoration failed", it) }
        }
    }

    @Synchronized
    fun arrange(context: Context, characterId: String, title: String, intent: String,
        dueAt: Instant, now: Instant = Instant.now(), activityAction: String = "",
        repeat: String = "once", motiveId: String = "",
        targetCharacterId: String = "", targetResidentId: String = "",
        locationCode: String = "", activityArgs: JSONObject = JSONObject(),
        commitmentTaskId: String = "", selfInitiated: Boolean = false,
        concernId: String = "", originEvidenceId: String = "",
        originEvidenceRevision: Long = 0L, quickConcernCheck: Boolean = false,
        recoveryConcernCheck: Boolean = false, allowNearFuture: Boolean = false): RoleDayPlan {
        require(characterId.isNotBlank()) { "角色不能为空" }
        require(originEvidenceRevision >= 0L &&
            (originEvidenceId.isNotBlank() || originEvidenceRevision == 0L)) {
            "日程来源版本必须对应明确的原始证据"
        }
        require(title.trim().length in 2..100 && intent.trim().length in 3..300) {
            "日程需要具体想做的事与本人的动机"
        }
        require(dueAt.isAfter(now.plusSeconds(60)) || (allowNearFuture && dueAt.isAfter(now)) ||
            (quickConcernCheck && dueAt == now.plus(quickConcernInterval))) { "日程需要明确的未来时间" }
        val action = CapabilityRegistry.scheduledActionName(activityAction)
        require(action.isBlank() || canSchedule(action)) { "日程动作不是已注册的可执行工具" }
        require(action.isNotBlank() || activityArgs.length() == 0) { "预选参数必须对应一个真实工具" }
        require(activityArgs.keys().asSequence().none { it == "planId" || it.startsWith("_") }) {
            "预选参数不能提前携带任务回执或执行身份"
        }
        require(repeat in setOf("once", "daily")) { "只支持单次或每日重复" }
        require(repeat != "daily" || action.isNotBlank()) { "每日计划需要明确真实执行动作" }
        val linkedCommitment = commitmentTaskId.trim()
        if (linkedCommitment.isNotBlank()) {
            require(CommitmentTaskStore.active(characterId).any {
                it.id == linkedCommitment && it.needsUndatedActionReview()
            }) { "只能关联本人已接受、没有定时器的持续约定" }
        }
        val linkedId = motiveId.trim()
        val linkedConcern = concernId.trim()
        if (linkedConcern.isNotBlank()) {
            require(CharacterOpenConcernRuntime.active(
                CharacterInnerLifeStore.snapshot(characterId).optJSONArray("openConcerns"), now,
            ).any { it.optString("id") == linkedConcern }) {
                "关联心事必须是本人真实仍在关注的原挂心ID"
            }
        }
        val targetRole = targetCharacterId.trim()
        val targetNative = targetResidentId.trim()
        val place = locationCode.trim()
        if (targetRole.isNotBlank() || targetNative.isNotBlank() || place.isNotBlank()) {
            require(DigitalLifeProfileStore.isEnabled(characterId)) {
                "人物或地点日程需要真实的数字生活"
            }
        }
        if (targetRole.isNotBlank()) {
            require(targetRole != characterId &&
                MigratedDomainStores.characters.settings.value[targetRole] != null) {
                "日程关联的数字人物必须真实存在"
            }
        }
        if (targetNative.isNotBlank()) {
            require(DigitalWorldExpansionStore.residents().any { it.id == targetNative }) {
                "日程关联的居民必须真实存在"
            }
        }
        if (place.isNotBlank()) {
            require(DigitalWorldPublicPlaces.all.any { it.code == place }) {
                "日程地点必须是已登记的公共地点"
            }
        }
        if (action == "send_character_message") {
            require(targetRole.isNotBlank()) { "安排给数字人物发信时需指定真实收件人" }
        }
        if (linkedId.isNotBlank()) {
            require(CharacterMotiveProgress.resolveMotiveId(
                CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
                linkedId, "", "") == linkedId) { "关联意愿必须属于本人且尚未暂停或放下" }
        }
        val existing = all(context)
        // A user-facing promise with an alarm is the ONE executable schedule.
        // Do not also queue a WorkManager self-plan for the same commitment.
        // This applies to one-off study prompts as well as daily bedtime calls.
        val proposed = RoleDayPlan(
            id = "", characterId = characterId, title = title.trim(), intent = intent.trim(),
            dueAt = dueAt, createdAt = now, activityAction = action, repeat = repeat,
            motiveId = linkedId, activityArgs = activityArgs.toString(),
            targetCharacterId = targetRole, targetResidentId = targetNative,
            locationCode = place, commitmentTaskId = linkedCommitment,
            concernId = linkedConcern,
            originEvidenceId = originEvidenceId, originEvidenceRevision = originEvidenceRevision,
            quickConcernCheck = quickConcernCheck, recoveryConcernCheck = recoveryConcernCheck,
        )
        require(CommitmentTaskStore.snapshot(characterId).none { task ->
            task.status in setOf(CommitmentTaskStatus.Scheduled, CommitmentTaskStatus.Running,
                CommitmentTaskStatus.WaitingForFeedback) &&
                duplicatesScheduledReminder(proposed, task)
        }) { "同一件定时提醒已有约定，已保留原任务；无需重复安排个人日程" }
        // Replayed identical choice keeps its original persistent work/alarm.
        existing.firstOrNull { duplicateOwnPlan(it, proposed) }?.let { return it }
        // Encounter-authored resident follow-ups use this same calendar and
        // existing native due worker. They must not bypass the owner's daily
        // agenda budget, or create a new recurring paid wake lane.
        // Persisted daily agenda recovery has its own accepted budget/source.
        if (characterId.startsWith("resident:") && originEvidenceId.isBlank()) {
            require(repeat == "once") { "居民自主追加日程只支持单次安排" }
            val tool = CapabilityRegistry.find(action)
            require(tool != null && CapabilityRegistry.allows(context, characterId, tool, false)) {
                "居民日程只能选择本人已开放的数字世界能力"
            }
            val day = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val createdToday = existing.count {
                it.characterId == characterId &&
                    it.createdAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate() == day
            }
            require(createdToday < ResidentDailyPolicy.maxAgendaItems(context)) {
                "居民今日新增日程额度已用完；意愿保留，未创建日程"
            }
        }
        // Do not lock a long-term commitment after one future step. Identical
        // decisions are deduplicated above; different slots/actions are valid.
        // No arbitrary per-person plan quota: an ongoing life may have many distinct intentions.
        val plan = RoleDayPlan(UUID.randomUUID().toString(), characterId,
            title.trim(), intent.trim(), dueAt, now, activityAction = action,
            repeat = repeat, motiveId = linkedId, targetCharacterId = targetRole,
            targetResidentId = targetNative, locationCode = place,
            activityArgs = activityArgs.toString(),
            commitmentTaskId = linkedCommitment, concernId = linkedConcern,
            selfInitiated = selfInitiated && linkedCommitment.isBlank(),
            originEvidenceId = originEvidenceId, originEvidenceRevision = originEvidenceRevision,
            quickConcernCheck = quickConcernCheck, recoveryConcernCheck = recoveryConcernCheck)
        persist(context, existing + plan)
        try {
            scheduleWake(context, plan, now)
        } catch (failure: Exception) {
            persist(context, existing)
            throw failure
        }
        refreshAutonomousWake(context)
        return plan
    }

    @Synchronized
    fun cancel(context: Context, characterId: String, planId: String, reason: String = "",
        now: Instant = Instant.now(), retainRunningWake: Boolean = false,
        expectedDueAt: Instant? = null, mutationRequestId: String = ""): Boolean {
        val records = all(context)
        val target = records.firstOrNull { it.characterId == characterId && it.id == planId &&
            it.status in setOf("planned", "due") } ?: return false
        // A model answer from an earlier wake cannot cancel a later user edit.
        if (expectedDueAt != null && target.dueAt != expectedDueAt) return false
        persist(context, records.map {
            if (it.id == target.id) it.copy(status = "cancelled", resolvedAt = now,
                resultSummary = reason.trim().take(180),
                lastMutationRequestId = mutationRequestId) else it
        })
        // The resident's own due worker must be allowed to finish persisting
        // the SAME model decision and independent receipts. Normal user-driven
        // cancellation still revokes its pending worker as before.
        if (!retainRunningWake) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork("role-own-plan-$planId")
        }
        refreshAutonomousWake(context)
        return true
    }

    /** Resolve a role's exact request under the same lock as expiry and schedule edits. */
    @Synchronized
    internal fun cancelFromDecision(context: Context, characterId: String, planId: String,
        reason: String, now: Instant, expectedDueAt: Instant?): String {
        require(planId.isNotBlank()) { "取消日程缺少 planId，请使用本人日程栏中的原 ID" }
        val current = storedPlans(context, characterId).firstOrNull { it.id == planId }
            ?: error("当前角色没有这条本人日程，未改动。请核对本轮本人日程中的 planId")
        return when (current.status) {
            "cancelled" -> "「${current.title}」已取消，原记录保留"
            "expired" -> "「${current.title}」已过期归档，原记录保留"
            "completed" -> "「${current.title}」已结束并有原执行记录，无需再取消"
            else -> {
                require(expectedDueAt == null || current.dueAt == expectedDueAt) {
                    "「${current.title}」的时间已变更（expectedDueAt=${current.dueAt}），本次未取消，请重新决定"
                }
                check(cancel(context, characterId, planId, reason, now, expectedDueAt = expectedDueAt)) {
                    "本人日程当前状态为 ${current.status}，未执行取消"
                }
                "已取消「${current.title}」：${reason.take(100)}"
            }
        }
    }

    /** Revoke unfulfilled child plans when their parent responsibility is
     * cancelled, completed or amended. Historical actions and receipts survive. */
    @Synchronized
    fun cancelPendingLinkedCommitmentPlans(context: Context, characterId: String,
        commitmentTaskId: String, reason: String, now: Instant = Instant.now(),
        from: Instant? = null, until: Instant? = null,
    ) {
        if (commitmentTaskId.isBlank()) return
        val records = all(context)
        val pendingIds = records.filter { plan ->
            plan.characterId == characterId && plan.commitmentTaskId == commitmentTaskId &&
                plan.status in setOf("planned", "due") &&
                (from == null || !plan.dueAt.isBefore(from)) &&
                (until == null || plan.dueAt.isBefore(until))
        }.map(RoleDayPlan::id).toSet()
        if (pendingIds.isEmpty()) return
        persist(context, records.map { plan ->
            if (plan.id in pendingIds) plan.copy(
                status = "cancelled", resolvedAt = now, resultSummary = reason.take(180),
            ) else plan
        })
        pendingIds.forEach { planId ->
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork("role-own-plan-$planId")
        }
        refreshAutonomousWake(context)
    }

    /** Delete only the plan and its wake. Raw conversation and tool evidence remain intact. */
    @Synchronized
    fun remove(context: Context, characterId: String, planId: String): Boolean {
        val old = all(context)
        if (old.none { it.id == planId && it.characterId == characterId }) return false
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork("role-own-plan-$planId")
        persist(context, old.filterNot { it.id == planId && it.characterId == characterId })
        refreshAutonomousWake(context)
        return true
    }

    @Synchronized
    fun removeLinkedCommitmentPlans(context: Context, characterId: String, commitmentTaskId: String) {
        if (commitmentTaskId.isBlank()) return
        val linked = all(context).filter { it.characterId == characterId &&
            it.commitmentTaskId == commitmentTaskId }
        if (linked.isEmpty()) return
        linked.forEach { WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork("role-own-plan-${it.id}") }
        persist(context, all(context).filterNot { it.characterId == characterId &&
            it.commitmentTaskId == commitmentTaskId })
        refreshAutonomousWake(context)
    }

    /**
     * Upgrade from older versions: user-facing reminders used to be written to
     * BOTH the promise alarm store and the personal-plan WorkManager store.
     * Keep the already armed promise and remove only the duplicate worker.
     * Never remove the character's own reading/social/life plans.
     */
    fun mergeMatchingDailyCallPlans(context: Context) {
        val retired = mutableListOf<RoleDayPlan>()
        try {
            collectCoveredPlans(context, retired)
        } finally {
            finishCoveredPlans(context, retired)
        }
    }

    private fun bestOwner(plan: RoleDayPlan): CommitmentTask? =
        CommitmentTaskStore.snapshot(plan.characterId)
            .map { it to nativePlanCoverage(plan, it) }
            .filterNot { it.second == NativePlanCoverage.None }
            .maxByOrNull { it.second.ordinal }?.first

    /** Snapshot Plan on its own; never retain that monitor while acquiring Task. */
    internal fun collectCoveredPlans(context: Context, retired: MutableList<RoleDayPlan>) {
        val candidates = synchronized(this) { all(context).filter { it.status in setOf("planned", "due") } }
        for (plan in candidates) {
            val owner = bestOwner(plan) ?: continue
            if (transferCurrentPlan(context, plan, owner, null)) retired.add(plan)
        }
    }

    /** No scheduler calls under either store monitor, even for restart reconciliation. */
    internal fun finishCoveredPlans(context: Context, retired: List<RoleDayPlan>) {
        if (retired.isEmpty()) return
        for (plan in retired) {
            // A restored/replaced row with this work name is not ours to cancel.
            if (synchronized(this) { all(context).any { it.id == plan.id } }) continue
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork("role-own-plan-${plan.id}")
            }.onFailure { android.util.Log.w("LuluSchedule", "Retired plan wake cleanup failed", it) }
        }
        refreshAutonomousWake(context)
    }

    /** A stale comparison is a true no-op in BOTH stores, including task revision.
     * Only the due worker may advance one calendar slot; the recovery pass can
     * retire a whole plan only after the responsibility owns the whole series. */
    internal fun transferCurrentPlan(context: Context, plan: RoleDayPlan, owner: CommitmentTask,
        advanceAt: Instant?): Boolean {
        val coverage = nativePlanCoverage(plan, owner)
        if (coverage == NativePlanCoverage.None || (advanceAt != null) != (coverage == NativePlanCoverage.CurrentOnly) ||
            (advanceAt != null && advanceAt.isBefore(plan.dueAt))) return false
        val adopt = coverage == NativePlanCoverage.InheritDaily
        synchronized(CommitmentTaskStore) {
            synchronized(this) {
                var records = all(context)
                if (records.singleOrNull { it.id == plan.id } != plan) return false
                if (!CommitmentTaskStore.confirmPlanOwnerLocked(owner, adopt)) return false
                if (adopt) {
                    // A same-thread preference observer can have changed the plan
                    // while the task was being published. Never overwrite that edit.
                    records = all(context)
                    if (records.singleOrNull { it.id == plan.id } != plan) return false
                }
                val updated = if (advanceAt == null) records.filterNot { it == plan } else
                    records.map { if (it != plan) it else nextUnclaimedSlot(plan, advanceAt) }
                persist(context, updated)
                val live = all(context).filter { it.id == plan.id }
                return live == updated.filter { it.id == plan.id }
            }
        }
    }

    private fun nextUnclaimedSlot(plan: RoleDayPlan, now: Instant) = plan.copy(
        dueAt = nextDailyDue(plan.dueAt, now), status = "planned", lastWakeHandoffAt = null)

    internal enum class ReminderWake { Independent, Handled, Recheck }

    /** Resolve only this worker's exact slot. A one-off that is already running
     * owns today, not tomorrow. Appending leaves this worker alive until it exits. */
    internal fun handleNativeWake(context: Context, plan: RoleDayPlan, now: Instant,
        enqueue: (RoleDayPlan) -> Unit = { scheduleWake(context, it, now, appendToCurrentWork = true) },
    ): ReminderWake {
        if (now.isBefore(plan.dueAt)) return ReminderWake.Recheck
        val owner = bestOwner(plan) ?: return ReminderWake.Independent
        val currentOnly = nativePlanCoverage(plan, owner) == NativePlanCoverage.CurrentOnly
        if (!transferCurrentPlan(context, plan, owner, if (currentOnly) now else null)) return ReminderWake.Recheck
        if (currentOnly) {
            val next = nextUnclaimedSlot(plan, now)
            if (synchronized(this) { all(context).singleOrNull { it.id == next.id } == next }) {
                try {
                    enqueue(next)
                } catch (failure: Exception) {
                    // Reopen this slot for technical retry only if nobody edited,
                    // cancelled or removed its successor. Never roll back other rows.
                    synchronized(this) {
                        val records = all(context)
                        if (records.singleOrNull { it.id == next.id } == next)
                            persist(context, records.map { if (it == next) plan else it })
                    }
                    throw failure
                }
            }
        }
        // This worker is the duplicate itself: let it exit normally rather than
        // cancel its own unique chain (possibly containing tomorrow's successor).
        refreshAutonomousWake(context)
        return ReminderWake.Handled
    }

    @Synchronized
    fun reschedule(context: Context, characterId: String, planId: String,
        dueAt: Instant, reason: String, now: Instant = Instant.now(),
        appendToCurrentWork: Boolean = false,
        expectedDueAt: Instant? = null, mutationRequestId: String = "",
        allowNearFuture: Boolean = false): RoleDayPlan {
        require(dueAt.isAfter(now.plusSeconds(60)) || (allowNearFuture && dueAt.isAfter(now))) { "改期必须是未来时间" }
        val previous = all(context)
        val original = previous.firstOrNull { it.characterId == characterId && it.id == planId &&
            it.status in setOf("planned", "due") } ?: error("没有可改期的本人日程")
        require(expectedDueAt == null || original.dueAt == expectedDueAt) {
            "原日程已被其他决定修改，禁止旧模型结果覆盖新时间"
        }
        val revised = original.copy(dueAt = dueAt, status = "planned", quickConcernCheck = false,
            resultSummary = reason.trim().take(180), rescheduleCount = original.rescheduleCount + 1,
            lastMutationRequestId = mutationRequestId, lastWakeHandoffAt = null)
        persist(context, previous.map { if (it.id == planId) revised else it })
        try {
            scheduleWake(context, revised, now, appendToCurrentWork = appendToCurrentWork)
        } catch (failure: Exception) {
            persist(context, previous)
            runCatching { scheduleWake(context, original, now) }
            throw failure
        }
        refreshAutonomousWake(context)
        return revised
    }

    /** Pure eligibility gate: a plan cannot be 'completed' by prose, another role,
     * the wrong action, or a tool result before its scheduled time. */
    internal fun canComplete(plan: RoleDayPlan, characterId: String, action: String,
        evidenceId: String, now: Instant, args: JSONObject? = null): Boolean {
        val plannedAction = CapabilityRegistry.scheduledActionName(plan.activityAction)
        val actionName = CapabilityRegistry.scheduledActionName(action)
        return !plan.isConcernCheck() && plan.characterId == characterId && evidenceId.isNotBlank() &&
            (actionName in verifiableActions ||
                (plannedAction == actionName && canSchedule(actionName))) &&
            (plannedAction.isBlank() || plannedAction == actionName) &&
            plan.status in setOf("due", "planned") && !plan.dueAt.isAfter(now) &&
            matchesChosenWorldActivity(plan, actionName, args) &&
            (plan.targetCharacterId.isBlank() || when (actionName) {
                "send_character_message", "digital_world_action" ->
                    args?.optString("targetCharacterId") == plan.targetCharacterId
                else -> false
            }) &&
            (plan.targetResidentId.isBlank() || (actionName == "digital_world_action" &&
                args?.optString("worldAction") == "interact_resident" &&
                args?.optString("itemId") == plan.targetResidentId)) &&
            (plan.locationCode.isBlank() || actionName != "digital_world_action" ||
                args?.optString("worldAction") != "visit_public_place" ||
                (args?.optString("locationCode").orEmpty()
                    .ifBlank { args?.optString("location").orEmpty() } == plan.locationCode))
    }

    /** A due concern check wakes a decision. A plain observation may use that
     * wake as context, but it cannot settle or inherit an executable plan. */
    internal fun screenObservationPlanId(context: Context, characterId: String, planId: String,
        args: JSONObject, now: Instant = Instant.now()): String {
        if (planId.isBlank() || args.optBoolean("sendToChat") || args.optBoolean("saveToAlbum")) return planId
        val wake = plans(context, characterId, now).firstOrNull { it.id == planId } ?: return planId
        return if (wake.isConcernCheck() && wake.status in setOf("planned", "due") &&
            !wake.dueAt.isAfter(now) && wake.concernStillOpen(now)) "" else planId
    }

    /** Compare only explicit structured activity identities, never infer a goal from its title.
     * A scheduled discussion/continuation cannot be completed by greeting the same person. */
    private fun matchesChosenWorldActivity(plan: RoleDayPlan, action: String, args: JSONObject?): Boolean {
        if (action != "digital_world_action" || plan.activityArgs.isBlank()) return true
        val selected = runCatching { JSONObject(plan.activityArgs) }.getOrNull() ?: return false
        return listOf("worldAction", "activityId", "incidentId", "itemId", "targetCharacterId")
            .all { key -> !selected.has(key) || selected.optString(key).isBlank() ||
                args?.optString(key) == selected.optString(key) }
    }

    /** A chosen encounter venue is an execution fact, not prose in the title.
     * Preflight uses the live world. Receipt recovery uses the actual committed
     * meeting, so walking away afterward cannot invalidate a successful visit.
     */
    private fun matchesEncounterVenue(plan: RoleDayPlan, action: String, args: JSONObject?,
        evidenceId: String? = null, now: Instant): Boolean {
        if (plan.locationCode.isBlank() || action != "digital_world_action" ||
            normalizeWorldAction(args?.optString("worldAction").orEmpty()) != "interact_resident") return true
        if (evidenceId == null) return DigitalWorldStore.locationOf(plan.characterId) == plan.locationCode
        val event = SharedExperienceTimeline.eventsByIds(plan.characterId, listOf(evidenceId))
            .singleOrNull() ?: return false
        if (event.source != "meeting" || event.evidenceKind != EventEvidenceKind.ToolResult ||
            event.revision != 1L || event.sessionId.isBlank() ||
            event.id != "meeting-${event.sessionId}-resident-summary-viewer-${plan.characterId}" ||
            event.occurredAt.isBefore(plan.dueAt) || event.occurredAt.isAfter(now)) return false
        val meeting = DigitalWorldStore.state.value.meetings.firstOrNull {
            it.id == event.sessionId && it.reality == MeetingReality.DIGITAL_WORLD && it.endedAt != null
        } ?: return false
        if (plan.targetCharacterId.isNotBlank() && plan.targetCharacterId !in meeting.participantIds) return false
        val nativeId = "resident:${args?.optString("itemId").orEmpty()}"
        if (listOf(plan.characterId, nativeId).any { participant ->
                participant !in meeting.participantIds || meeting.turns.none { it.speakerId == participant }
            }) return false
        // A display name/current registry cannot reconstruct a historical
        // venue identity. Legacy records without the executor's code remain
        // readable but cannot newly prove this explicit appointment completed.
        return meeting.locationCode.isNotBlank() && meeting.locationCode == plan.locationCode
    }

    /** Do not perform an action for a revoked wish, wrong target or old appointment. */
    fun canBegin(context: Context, characterId: String, planId: String, action: String,
        args: JSONObject, now: Instant = Instant.now(),
        expectedDueAt: Instant? = null): Boolean =
        planForExecution(context, characterId, planId, action, args, now, expectedDueAt) != null

    /** Keep the very slot that passed preflight. Re-reading by ID after a slow action
     * could implicitly transfer an old result to a later appointment. */
    internal fun planForExecution(context: Context, characterId: String, planId: String, action: String,
        args: JSONObject, now: Instant = Instant.now(),
        expectedDueAt: Instant? = null, previousExecution: JSONObject? = null): RoleDayPlan? {
        val plan = plans(context, characterId, now).firstOrNull { it.id == planId } ?: return null
        if (expectedDueAt != null && plan.dueAt != expectedDueAt) return null
        if (previousExecution != null && !plan.matchesExecution(previousExecution)) return null
        if (!canComplete(plan, characterId, action, "pending-action", now, args) ||
            !matchesEncounterVenue(plan, action, args, now = now)) return null
        if (plan.commitmentTaskId.isNotBlank() && CommitmentTaskStore.active(characterId).none {
                it.id == plan.commitmentTaskId &&
                    it.needsUndatedActionReview()
            }) return null
        return plan.takeIf { it.motiveId.isBlank() || CharacterMotiveProgress.resolveMotiveId(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
            it.motiveId, "", "") == it.motiveId }
    }

    /** The executor owns this receipt metadata. Never take it from model-authored arguments. */
    internal fun stampOccurrence(execution: JSONObject, plan: RoleDayPlan) {
        execution.put("planOccurrence", JSONObject().put("dueAt", plan.dueAt.toString())
            .put("rescheduleCount", plan.rescheduleCount))
    }

    private fun RoleDayPlan.matchesExecution(execution: JSONObject): Boolean {
        if (execution.optString("planId") != id ||
            (execution.has("characterId") && execution.optString("characterId") != characterId)) return false
        val expected = execution.optString("expectedPlanDueAt")
        if (expected.isNotEmpty() && expected != dueAt.toString()) return false
        if (execution.has("planOccurrence")) {
            val slot = execution.optJSONObject("planOccurrence") ?: return false
            return slot.optString("dueAt") == dueAt.toString() &&
                slot.opt("rescheduleCount") == rescheduleCount
        }
        // Old rows have no edit counter. An unmodified, single appointment is
        // unambiguous; a daily one needs its explicit original slot. Keep the
        // history of unbound edits (including A -> B -> A), not a new completion.
        if (rescheduleCount != 0 || (repeat != "once" && expected.isEmpty())) return false
        if (!execution.has("startedAt")) return true
        val started = runCatching { Instant.parse(execution.getString("startedAt")) }.getOrNull()
        return started != null && !started.isBefore(dueAt)
    }

    fun completeFromReceipt(context: Context, characterId: String, planId: String,
        action: String, evidenceId: String, summary: String, now: Instant = Instant.now(),
        args: JSONObject? = null): Boolean =
        completeFromReceipt(context, characterId, planId, action, evidenceId, summary, now, args, null)

    /** Status projection only; the execution evidence remains in the canonical raw timeline. */
    @Synchronized
    internal fun completeFromReceipt(context: Context, characterId: String, planId: String,
        action: String, evidenceId: String, summary: String, now: Instant,
        args: JSONObject?, execution: JSONObject?): Boolean {
        // canComplete is the single authoritative action/owner/time/target gate.
        // Do not silently discard verified receipts from newly schedulable tools.
        if (planId.isBlank() || evidenceId.isBlank()) return false
        val previous = all(context)
        val plan = previous.firstOrNull { it.id == planId &&
            (execution == null || it.matchesExecution(execution)) &&
            canComplete(it, characterId, action, evidenceId, now, args) &&
                matchesEncounterVenue(it, action, args, evidenceId, now) &&
                (it.commitmentTaskId.isBlank() || CommitmentTaskStore.active(characterId).any { task ->
                    task.id == it.commitmentTaskId && task.needsUndatedActionReview()
                }) &&
                (it.motiveId.isBlank() || CharacterMotiveProgress.resolveMotiveId(
                    CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
                    it.motiveId, "", "") == it.motiveId) } ?: return false
        // A daily plan is a single durable intention, not a new duplicate every morning.
        // Evidence always remains in the authoritative timeline; the next occurrence
        // cannot be completed using the previous day's receipt.
        val follow = if (plan.repeat == "daily") {
            val nextAt = nextDailyDue(plan.dueAt, now)
            plan.copy(status = "planned", dueAt = nextAt, resolvedAt = now,
                resultEvidenceId = evidenceId, resultSummary = summary.take(180),
                lastWakeHandoffAt = null)
        } else plan.copy(status = "completed",
            resolvedAt = now, resultEvidenceId = evidenceId, resultSummary = summary.take(180))
        persist(context, previous.map { if (it.id == plan.id) follow else it })
        if (plan.repeat == "daily") {
            try {
                // The current worker may still be sending the role's chosen follow-up.
                // Replacing it here would cancel that action and the rest of this decision.
                scheduleWake(context, follow, now, appendToCurrentWork = true)
            } catch (failure: Exception) {
                // Never falsely count a due reminder as scheduled if the OS rejects it.
                persist(context, previous)
                throw failure
            }
        } else if (action != "read_self_todo" &&
            !(plan.characterId.startsWith("resident:") &&
                ResidentDailyDecision.hasSavedDueToResume(context, follow))) {
            // A resident's already-saved execute decision may still have side
            // steps after this primary receipt. Cancelling the unique work here
            // cancels its own Worker before those receipts can be committed.
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork("role-own-plan-$planId")
        }
        refreshAutonomousWake(context)
        return true
    }

    @Synchronized
    fun markDue(context: Context, characterId: String, planId: String,
        expectedDueAt: Instant? = null): RoleDayPlan? {
        val existing = all(context)
        val target = existing.firstOrNull {
            it.characterId == characterId && it.id == planId && it.status in setOf("planned", "due") &&
                (expectedDueAt == null || it.dueAt == expectedDueAt)
        } ?: return null
        if (target.status == "planned") {
            // The planned worker now owns this event. Do not enqueue a second
            // ordinary due tick before its autonomous decision is processed.
            persist(context, existing.map { if (it.id == planId) it.copy(status = "due") else it })
        }
        return target.copy(status = "due")
    }

    /** Record only a successful dispatch into the existing character wake pipeline.
     * Kept on the same plan so reopening the app cannot repeatedly create paid
     * reconsiderations. A later action still requires its own verified receipt. */
    @Synchronized
    internal fun recordWakeHandoff(context: Context, characterId: String, planId: String,
        expectedDueAt: Instant, at: Instant = Instant.now()): Boolean {
        val records = all(context)
        val original = records.firstOrNull {
            it.characterId == characterId && it.id == planId &&
                it.status == "due" && it.dueAt == expectedDueAt
        } ?: return false
        if (original.lastWakeHandoffAt != null) return true
        persist(context, records.map { item ->
            if (item.id == planId && item.characterId == characterId)
                item.copy(lastWakeHandoffAt = at,
                    status = if (item.isConcernCheck()) "completed" else item.status,
                    resolvedAt = if (item.isConcernCheck()) at else item.resolvedAt,
                    resultSummary = when {
                        item.isConcernCheck() -> "本人已重新考虑这件事；挂心状态依实际选择保留"
                        item.resultSummary.startsWith("日程唤醒未完成：") -> ""
                        else -> item.resultSummary
                    }) else item
        })
        return true
    }

    /** Make dispatch failures visible on the existing schedule card, without
     * claiming the role tried a tool or automatically buying a retry. */
    @Synchronized
    internal fun recordUnfinishedWake(context: Context, characterId: String,
        planId: String, expectedDueAt: Instant, message: String): Boolean {
        val records = all(context)
        val plan = records.firstOrNull { it.id == planId &&
            it.characterId == characterId && it.dueAt == expectedDueAt &&
            it.status == "due" && it.lastWakeHandoffAt == null } ?: return false
        persist(context, records.map { item ->
            if (item.id == plan.id && item.characterId == characterId) {
                item.copy(resultSummary = "日程唤醒未完成：${message.take(130)}")
            } else item
        })
        return true
    }

    /** Revalidate a scheduled decision after acquiring the character mutex.
     * A simultaneous private chat may have already handled this exact time slot
     * while a delayed WorkManager task was waiting behind its model request. */
    internal fun awaitingDueDecision(
        context: Context, characterId: String, planId: String,
        expectedDueAt: Instant, now: Instant = Instant.now(),
    ): Boolean = plans(context, characterId, now).any { plan ->
        plan.id == planId && plan.dueAt == expectedDueAt &&
            plan.status in setOf("planned", "due") &&
            !plan.dueAt.isAfter(now) && plan.lastWakeHandoffAt == null && plan.concernStillOpen(now)
    }

    /** An enqueued WorkManager/online wake is not a model decision. Only a real
     * completed character appraisal can acknowledge the due appointment. The
     * plan remains due until a separately verified tool receipt resolves it. */
    @Synchronized
    internal fun acknowledgeDueDecisions(context: Context, characterId: String,
        at: Instant = Instant.now(), observedAt: Instant = at) {
        plans(context, characterId, at).filter {
            it.status in setOf("planned", "due") &&
                !it.dueAt.isAfter(observedAt) && !it.createdAt.isAfter(observedAt) &&
                it.lastWakeHandoffAt == null && it.concernStillOpen(at)
        }.forEach { plan ->
            if (plan.status == "planned") {
                markDue(context, characterId, plan.id, expectedDueAt = plan.dueAt)
            }
            recordWakeHandoff(context, characterId, plan.id, plan.dueAt, at)
        }
    }

    /** A competing incoming message or connected call owns the next model
     * decision. A short WorkManager retry checks the SAME due plan only when no
     * extra model request was made; ambiguous provider failures are recovered by
     * AutonomousPerceptionAttempts instead, not retried from this worker. */
    internal fun retryDeferredDueWake(
        ownerMessagePending: Boolean, ownerInputBusy: Boolean, inCall: Boolean,
        workAttemptCount: Int,
    ): Boolean = workAttemptCount < 3 &&
        (ownerMessagePending || ownerInputBusy || inCall)

    // Shared only among normal due plans. Per-plan identity, arguments, wake
    // handoff, unresolved results and special world/concern rules stay on their own rows.
    private const val DUE_PLAN_SHARED_GUIDANCE =
        "仅执行原日程的最终动作时，在动作 args 填入该 planId；只有成功回执才算完成。" +
        "为判断下一步临时查证时使用独立工具参数，例如获准后单独调用 capture_screen(args={}) 获取当前主屏。" +
        "主动消息是正常沟通；横幅和提示音由用户的通知设置控制。学习、忙碌、未回复本身不表示拒绝联系，也不自动取消已接受的监督提醒；不要靠脑补“怕扫兴/怕打扰/破坏气氛”就硬憋着或随手延后。真实阻碍、原场景已过、已经办完或不再需要都是复议原日程的依据。" +
        STALE_PLAN_REVIEW_GUIDANCE +
        "仅想一想、聊天、失败、没有证据都不能冒充完成。"

    /** A due plan is not a completed activity. Only wake the original role's decision loop. */
    fun dueContext(context: Context, characterId: String, now: Instant = Instant.now()): String {
        val due = plans(context, characterId, now).filter { it.concernStillOpen(now) &&
            (it.status == "due" || it.status == "planned" && !it.dueAt.isAfter(now)) }
        val shareGuidance = due.count { !it.isConcernCheck() } > 1
        val rows = due
            .joinToString("\n") {
                if (it.isConcernCheck()) {
                    val focus = it.title.substringAfter(" · ")
                    return@joinToString "到点回看挂心 threadId=${it.concernId}；planId=${it.id}；expectedDueAt=${it.dueAt}；原定本地时间=${it.localDueTime()}${it.overdueLabel(now)}；在意的是：$focus。" +
                        "根据当前事实决定是否继续关注；想先看一眼主屏可按授权调用 capture_screen(args={})。" +
                        "若选择的动作是为了跟进这份挂心，用 concernId 引用上面的 threadId。" + STALE_PLAN_REVIEW_GUIDANCE
                }
                "待处理的本人日程 planId=${it.id}；原定活动：${it.title}；本人缘由：${it.intent}；原定本地时间：${it.localDueTime()}${it.overdueLabel(now)}；expectedDueAt=${it.dueAt}；" +
                    "关联意愿：${it.motiveId.ifBlank { "独立日程" }}；关联挂心：${it.concernId.ifBlank { "无" }}；" +
                    "关联约定：${it.commitmentTaskId.ifBlank { "无" }}；" +
                    "相关人物：${it.targetCharacterId.ifBlank { it.targetResidentId.ifBlank { "无" } }}；" +
                    "相关地点：${it.locationCode.ifBlank { "未指定" }}；" +
                    (if (it.motiveId.isNotBlank() &&
                        CharacterMotiveProgress.resolveMotiveId(
                            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
                            it.motiveId, "", "") != it.motiveId)
                        "关联意愿已暂停或放下：先重新考虑是否执行、改期或取消；" else "") +
                    "对应动作：${it.activityAction.ifBlank { "按具体活动选择真实执行工具" }}；" +
                    "上次选定的参数：${it.activityArgs.ifBlank { "{}" }.take(1200)}。" +
                    (if (it.rescheduleCount > 0)
                        "【拖延记录】本项此前已被自己推迟${it.rescheduleCount}次（上次理由=${it.resultSummary.ifBlank { "未说明" }}）；不要再靠脑补顾虑继续往后拖。"
                    else "") +
                    "唤醒交接：${it.lastWakeHandoffAt?.let { at -> "已于$at 请求本人决策；尚不代表实际执行" } ?: "尚无成功交接回执"}。" +
                    "这是你自己定下且此刻已到点的事——若现在仍有意义、没有明确真实阻碍，就直接顺势执行（顺嘴提一句、顺手办掉即可），参数可按当下自然调整。" +
                    (if (it.activityAction == "digital_world_action")
                        "原参数明确给出的 worldAction/activityId/incidentId/itemId/targetCharacterId 标识本项活动，" +
                            "不能用打招呼或另一件事的回执完成它。若决定换活动，取消原项并另行安排；" +
                            "文字内容等非身份参数可由本人调整。出发、到场等准备动作不附本项 planId。" else "") +
                    (if (it.locationCode.isNotBlank() && it.activityAction == "digital_world_action")
                        "与居民当面交流须先在约定地点；回执按真实会面地点核验，不能以参数声称到场。若决定换地点，取消原项并另行安排。" else "") +
                    (if (shareGuidance) "" else DUE_PLAN_SHARED_GUIDANCE)
            }
        // Prefix the same protected section; no row limit, moved deadline or
        // second opportunity to invoke a model. A concern check keeps its own protocol.
        return if (shareGuidance)
            "下列普通到期日程共用以下执行与核验规则（到点回看挂心另按各行说明）：$DUE_PLAN_SHARED_GUIDANCE\n$rows"
        else rows
    }

    @Synchronized
    fun clearCharacter(context: Context, characterId: String) {
        val targets = all(context).filter { it.characterId == characterId }
        targets.forEach { WorkManager.getInstance(context).cancelUniqueWork("role-own-plan-${it.id}") }
        persist(context, all(context).filterNot { it.characterId == characterId })
        refreshAutonomousWake(context)
    }
}

class RoleScheduleWakeWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val role = inputData.getString("roleId").orEmpty()
        val planId = inputData.getString("planId").orEmpty()
        if (role.isBlank() || planId.isBlank()) return Result.failure()
        if (MigratedDomainStores.characters.isDeleted(role)) return Result.success()
        // Older installed workers have no dueAt field. New workers carry the
        // exact appointment version so an obsolete wake never claims its replacement.
        val encodedDueAt = inputData.getString("dueAt").orEmpty()
        val expectedDueAt = encodedDueAt.takeIf { it.isNotBlank() }?.let {
            runCatching { Instant.parse(it) }.getOrNull()
        }
        if (encodedDueAt.isNotBlank() && expectedDueAt == null) return Result.failure()
        val current = RoleDayScheduleStore.storedPlans(applicationContext, role).firstOrNull { it.id == planId }
            ?: return Result.success()
        fun canResume(p: RoleDayPlan): Boolean =
            p.status in setOf("planned", "due") ||
                (role.startsWith("resident:") && p.status == "completed" &&
                    ResidentDailyDecision.hasSavedDueToResume(applicationContext, p))
        if (!canResume(current) || (expectedDueAt != null && current.dueAt != expectedDueAt))
            return Result.success()
        // A cold WorkManager process has not loaded CommitmentTaskStore yet.
        // Read the durable alarm authority BEFORE deciding to wake the role.
        if (runCatching {
                initializeBackgroundRuntime(applicationContext)
                ProactivePerceptionRuntime.initialize(applicationContext)
            }.isFailure) return Result.retry()
        val latest = RoleDayScheduleStore.plans(applicationContext, role)
            .firstOrNull { it.id == planId } ?: return Result.success()
        if (!canResume(latest) || (expectedDueAt != null && latest.dueAt != expectedDueAt))
            return Result.success()
        // A stale WorkManager job may survive cancellation, backup restore or
        // racing parent edits. Never wake a role for a revoked child action.
        if (latest.commitmentTaskId.isNotBlank() &&
            CommitmentTaskStore.active(role).none {
                it.id == latest.commitmentTaskId && it.needsUndatedActionReview()
            }) {
            RoleDayScheduleStore.cancel(applicationContext, role, planId,
                "原约定已撤销或改为定时任务")
            return Result.success()
        }
        if (!latest.concernStillOpen(Instant.now())) {
            RoleDayScheduleStore.archiveStalePlans(applicationContext, role)
            return Result.success()
        }
        val now = Instant.now()
        if (now.isBefore(latest.dueAt)) return Result.retry()
        val handoff = try {
            RoleDayScheduleStore.handleNativeWake(applicationContext, latest, now)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            android.util.Log.w("LuluSchedule", "Reminder handoff not committed; recheck this slot", failure)
            return Result.retry()
        }
        when (handoff) {
            RoleDayScheduleStore.ReminderWake.Handled -> return Result.success()
            RoleDayScheduleStore.ReminderWake.Recheck -> return Result.retry()
            RoleDayScheduleStore.ReminderWake.Independent -> Unit
        }
        // Leave a paused appointment unclaimed. On resume or app startup,
        // restorePending can hand off the original slot without inventing a result.
        if (role.startsWith("resident:") &&
            !ResidentDailyDecision.hasSavedDueToResume(applicationContext, latest) &&
            !ResidentDailyPolicy.activityEnabled(applicationContext, role)) return Result.success()
        // Another ordinary perception may already have consulted and decided
        // about this exact due plan. Never bill a second appraisal for a stale job.
        if (!role.startsWith("resident:") && latest.lastWakeHandoffAt != null)
            return Result.success()
        val plan = if (latest.status == "completed") latest
            else RoleDayScheduleStore.markDue(applicationContext, role, planId,
                expectedDueAt = expectedDueAt)
                ?: return Result.success()
        if (role.startsWith("resident:")) {
            // A native resident has no ordinary user-facing private chat. Route its
            // appointment directly to the resident's inexpensive model decision,
            // rather than waking a non-existent chat conversation.
            val completed = try {
                ResidentDailyDecision.runDuePlan(applicationContext, plan)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界居民日程", title = "居民行程到点执行失败",
                    message = failure.message.orEmpty().take(180))
                false
            }
            // Only an already-saved model choice is safe for a bounded retry.
            // A lost/uncertain response must never cause another paid request.
            if (!completed && (ResidentDailyDecision.hasSavedDueToResume(applicationContext, plan) ||
                    ResidentDailyDecision.hasSafeDueRequestToRetry(applicationContext, plan)))
                return Result.retry()
            return Result.success()
        }
        // Do not just enqueue an online-chat batch and immediately claim a
        // successful handoff: that second worker can be skipped or delayed while
        // the appointment appears "due" with no model request at all.
        val trigger = if (plan.recoveryConcernCheck)
            "回看休眠前仍在挂心的事 threadId=${plan.concernId}；根据新的反馈决定下一步。"
        else if (plan.quickConcernCheck)
            "本人主动关心到点：回看挂心 threadId=${plan.concernId}，结合对方原话、真实关系和上一轮反馈，再决定是否主动联系、观察或稍后回来。"
        else if (plan.isConcernCheck())
            "到了回看挂心的时候 threadId=${plan.concernId}；看新的原话、状态与行动回执，自己选择是否继续"
        else "本人日程到点：${plan.title.take(80)}；已到约定时刻，仍有意义且无真实阻碍就执行，过时则复议原日程"
        return try {
            // A user chat/call already owns this role's next decision. Check
            // BEFORE entering the model pipeline: testing only after it returns
            // zero could retry a request that became ambiguous or billable while
            // the owner started typing, causing duplicate paid generations.
            val ownerPending = CompanionOnlineStore.unreadChatSnapshot(role).text.isNotBlank()
            val ownerBusy = OnlineChatBatchStore.shouldDeferBackgroundWake(
                applicationContext, role)
            val inCall = CompanionPresenceStore.isInCall(role)
            if (ownerPending || ownerBusy || inCall) {
                val reason = "主人当前对话或电话占用角色决策，等待该回合后复核"
                RoleDayScheduleStore.recordUnfinishedWake(
                    applicationContext, role, plan.id, plan.dueAt, reason)
                CompanionPresenceStore.recordPerceptionAttempt(role,
                    "日程未开始独立模型请求 · $reason")
                if (RoleDayScheduleStore.retryDeferredDueWake(
                        ownerPending, ownerBusy, inCall, runAttemptCount)) {
                    return Result.retry()
                }
                return Result.success()
            }
            // runDueCycle wakes an offline role only when this appraisal
            // actually starts; no extra online-expiry worker is invented.
            val decisions = ProactivePerceptionRuntime.runDueCycle(
                applicationContext, trigger, targetCharacterId = role, force = true,
                preserveOffline = plan.quickConcernCheck,
                requiredDuePlanId = plan.id, requiredDuePlanAt = plan.dueAt)
            if (decisions == 0 &&
                !RoleDayScheduleStore.awaitingDueDecision(
                    applicationContext, role, plan.id, plan.dueAt)) {
                // The competing decision already handled, canceled or
                // rescheduled this exact appointment. Do not overwrite its
                // receipt with a stale "wake failed" status.
                return Result.success()
            }
            if (decisions == 0) {
                // An HTTP response could be lost after the provider charged.
                // Never retry this potentially attempted turn from the due
                // worker; AutonomousPerceptionAttempts owns bounded recovery.
                val reason = "未取得有效模型决策（可能是模型配置、网络响应或角色自主感知被停用）"
                RoleDayScheduleStore.recordUnfinishedWake(
                    applicationContext, role, plan.id, plan.dueAt, reason)
                CompanionPresenceStore.recordPerceptionAttempt(role,
                    "日程已到但未完成模型决策 · $reason")
            }
            Result.success()
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            val stillPending = RoleDayScheduleStore.recordUnfinishedWake(
                applicationContext, role, plan.id, plan.dueAt,
                "调度异常：${failure.message.orEmpty().take(100)}；原日程保留")
            // A completed occurrence can already own tomorrow's queued wake.
            // An unrelated later step failure must not fail that continuation.
            if (!stillPending) return Result.success()
            CompanionPresenceStore.recordPerceptionAttempt(role,
                "日程唤醒失败；原日程保留：${failure.message.orEmpty().take(100)}")
            // Do not automatically bill again when the request's outcome is uncertain.
            Result.failure()
        }
    }
}

/** Separate the current callback from ownership of the rest of a series. */
internal enum class NativePlanCoverage { None, CurrentOnly, InheritDaily, Full }

internal fun nativePlanCoverage(plan: RoleDayPlan, task: CommitmentTask): NativePlanCoverage {
    if (plan.status !in setOf("planned", "due") || plan.repeat !in setOf("once", "daily") ||
        plan.commitmentTaskId.isNotBlank() || plan.concernId.isNotBlank() || plan.lastWakeHandoffAt != null ||
        !isAuthoritativeScheduledReminder(task) || !duplicatesScheduledReminder(plan, task))
        return NativePlanCoverage.None
    val due = task.dueAt ?: return NativePlanCoverage.None
    val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
        ?: java.time.ZoneId.systemDefault()
    val appointment = plan.dueAt.atZone(zone)
    val current = due.atZone(zone)
    val sameDate = appointment.toLocalDate() == current.toLocalDate()
    val hasReceipt = plan.resultEvidenceId.isNotBlank() || plan.resultSummary.isNotBlank() || plan.resolvedAt != null
    if (plan.repeat == "once") {
        if (hasReceipt) return NativePlanCoverage.None
        // A daily task beginning tomorrow cannot consume today's independent slot.
        return if (sameDate || (task.repeat == "daily" && plan.dueAt >= due &&
                task.scheduleOccurrenceAt(appointment.toLocalDate(), zone) == plan.dueAt))
            NativePlanCoverage.Full else NativePlanCoverage.None
    }
    // A temporary reschedule or an in-flight one-off cannot take over the whole
    // series. Keep real preceding action receipts on the original plan as well.
    val anchor = (task.dailyBaseDueAt ?: due).atZone(zone)
    if (!hasReceipt &&
        appointment.toLocalTime() == anchor.toLocalTime()) {
        if (task.repeat == "daily" && !appointment.toLocalDate().isBefore(current.toLocalDate()) &&
            task.scheduleOccurrenceAt(appointment.toLocalDate(), zone) == plan.dueAt)
            return NativePlanCoverage.Full
        // Existing legacy migration, only when the *already saved* daily plan
        // really delegates this slot or the very next day, never an intervening day.
        if (task.repeat == "once" && task.status == CommitmentTaskStatus.Scheduled &&
            task.followUpKind.isBlank() && task.executionToken.isNullOrBlank() &&
            task.dailyBaseDueAt == null && task.dailyNextDueAt == null && task.dailyNextAlarmId == null &&
            (sameDate || appointment.toLocalDate() == current.toLocalDate().plusDays(1)))
            return NativePlanCoverage.InheritDaily
    }
    return if (sameDate) NativePlanCoverage.CurrentOnly else NativePlanCoverage.None
}

/** The promise actually owns a native alarm or one already claimed execution. */
internal fun isAuthoritativeScheduledReminder(task: CommitmentTask): Boolean = when (task.status) {
    CommitmentTaskStatus.Scheduled -> !task.linkedAlarmId.isNullOrBlank()
    CommitmentTaskStatus.Running -> !task.executionToken.isNullOrBlank()
    CommitmentTaskStatus.WaitingForFeedback -> task.lastAlarmReceivedAt != null
    else -> false
}

/**
 * The same owner-directed reminder must not create two independently waking
 * schedules. A self-directed activity or a different topic stays independent.
 * The promise is the executable authority; its calendar card is a projection.
 */
internal fun duplicatesScheduledReminder(plan: RoleDayPlan, task: CommitmentTask): Boolean {
    if (plan.characterId != task.characterId ||
        task.deliveryAction !in setOf("send_private_message", "alarm_only", "start_call")) return false
    // An owner-facing check is one appointment even when the role independently
    // chose screen observation (or left the future action open). The native
    // commitment wakes the SAME character decision, which can then choose
    // allowed observation and dialogue in that turn. A distinct life activity,
    // recipient or place must keep its own independent schedule.
    if (CapabilityRegistry.scheduledActionName(plan.activityAction) !in setOf(
            "", "send_private_message", "summon_lulu", "start_call", "capture_screen",
        ) || plan.motiveId.isNotBlank() ||
        plan.targetCharacterId.isNotBlank() || plan.targetResidentId.isNotBlank() ||
        plan.locationCode.isNotBlank()) return false
    val deadline = task.dueAt ?: return false
    val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
        ?: java.time.ZoneId.systemDefault()
    val a = plan.dueAt.atZone(zone)
    val b = deadline.atZone(zone)
    val timeMatches = kotlin.math.abs(java.time.Duration.between(
        a.toLocalTime(), b.toLocalTime()).seconds) <= 60L
    if (!timeMatches) return false
    // A repeated reminder owns the local wall-clock; otherwise require the
    // actual SAME calendar date, not just another week's 10:30.
    if (plan.repeat != "daily" && task.repeat != "daily" &&
        a.toLocalDate() != b.toLocalDate()) return false
    // A short personal-plan caption may omit the last words of the
    // identical owner-facing promise ("洗漱" vs "洗漱准备哄睡").
    // After role/action/time checks, prefer the one native commitment alarm.
    if (plan.title.nearlySameTaskText(task.goal)) return true
    val groups = listOf(
        listOf("学习", "复习", "背书", "背诵", "做题", "作业", "刷题"),
        listOf("睡觉", "睡前", "入睡", "哄睡", "晚安", "早睡", "休息"),
        listOf("起床", "叫醒", "喊醒", "晨起"),
        listOf("回来", "返回露露机", "叫回来"),
    )
    val planText = plan.title + plan.intent
    val taskText = task.goal + task.completionCondition
    return groups.any { words ->
        words.any(planText::contains) && words.any(taskText::contains)
    }
}
