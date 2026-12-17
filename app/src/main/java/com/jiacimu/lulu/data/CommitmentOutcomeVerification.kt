package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant

/** Transient references to the same immutable rows used to assemble ONE model
 * decision. Never populated from model JSON or retained as a second store. */
class CommitmentProofView internal constructor(
    internal val tasks: List<CommitmentTask>,
    evidence: List<SharedTimelineEvent>,
    unavailable: Set<String> = emptySet(),
    originalUserEvidence: List<SharedTimelineEvent> = emptyList(),
) {
    internal val unavailable = unavailable.toSet()
    // Filter once per decision, before ranking or limiting any duty. Direct
    // user evidence may be older than the recent window; keep it for the
    // version check without duplicating it in the prompt.
    internal val candidates = CommitmentOutcomeVerification.visibleEvidence(evidence, this.unavailable)
    internal val evidence = if (originalUserEvidence.isEmpty()) candidates else
        CommitmentOutcomeVerification.visibleEvidence(originalUserEvidence, this.unavailable) + candidates
}

internal fun CommitmentTask.requiresWakeFeedback(): Boolean =
    verificationMode != "delivery" && verificationMode != "link_delivery" && isWakeResponsibility()

/**
 * Shared end-state gate for a role's commitments. The role supplies a reasoned
 * judgement and real source IDs; the executor checks provenance, chronology,
 * status and evidence kind. A recorded sentence proves speech, not reality.
 */
internal object CommitmentOutcomeVerification {
    data class Result(val accepted: Boolean, val reason: String, val evidenceIds: List<String> = emptyList())

    // standingDutyGuide: once means no fixed alarm here, not "finish after
    // one morning". Look up a legacy typed entry only at the live boundaries,
    // not per event in a candidate scan or inside the pure shadow projection.
    private fun CommitmentTask.standingWake(resolveLegacy: Boolean = false): Boolean =
        dueAt == null && repeat == "once" && !startNow && requiresWakeFeedback() &&
            (promiseKind == "long_term_supervision" || (resolveLegacy && hasLegacyStandingEntry()))

    internal fun visibleEvidence(
        events: List<SharedTimelineEvent>, unavailable: Set<String>,
    ): List<SharedTimelineEvent> = SharedExperienceTimeline.withoutRecalledGroupSpeech(
        if (unavailable.isEmpty()) events else events.filterNot { event ->
            event.id in unavailable || (event.evidenceKind == EventEvidenceKind.ToolResult &&
                event.source == "tool-router" && workshopResult(event)?.let { receipt ->
                    val ids = receipt.optJSONArray("deliveredMessageIds")
                    ids != null && (0 until ids.length()).any { ids.optString(it) in unavailable }
                } == true)
        }
    )

    /** Shared writer for structured decisions, tools and legacy call feedback.
     * Compare the decision-time versions, then close under timeline -> task
     * lock order. An obsolete verdict must not cancel a newer alarm. */
    internal fun settle(
        task: CommitmentTask, ids: List<String>, explanation: String,
        view: CommitmentProofView?, dueAt: Instant? = null,
        unavailable: Set<String> = emptySet(),
    ): Result {
        val stale = Result(false, "原约定、轮次或核验证据已变更，保留现有安排待重新核实")
        if ((dueAt != null && dueAt != task.dueAt) ||
            (view != null && task !in view.tasks)) return stale
        if (task.standingWake(resolveLegacy = true)) return Result(false,
            "本次反馈不能结清未定时的长期叫醒责任；请核对当次目标或轮次，确需结束整项时明确取消")
        val requested = ids.map(String::trim).filter(String::isNotBlank).distinct()
        if (requested.any { it in unavailable || view?.unavailable?.contains(it) == true }) return stale
        val events = visibleEvidence(SharedExperienceTimeline.eventsByIds(task.characterId, requested),
            unavailable + view?.unavailable.orEmpty())
        if (view != null && events.any { event ->
                val seen = view.evidence.firstOrNull { it.id == event.id }
                if (seen != null) seen != event else task.requiresWakeFeedback()
            }) return stale
        val proof = evaluate(task, requested, explanation, events)
        if (!proof.accepted) {
            CommitmentTaskStore.updateIfUnchanged(task) {
                it.copy(lastVerificationReason = proof.reason,
                    lastActionResult = "尝试结案未通过证据核验：${proof.reason}；目标仍未完成")
            }
            return proof
        }
        var applied = false
        SharedExperienceTimeline.commitIfEvidenceUnchanged(task.characterId, events) {
            if (task.standingWake(resolveLegacy = true)) return@commitIfEvidenceUnchanged
            // Recheck the exact card under the same timeline lock as edits and deletes.
            if ((task.workshopTarget?.bound == true || task.verificationMode == "outcome") &&
                events.none { eligibleEvidence(task, it) })
                return@commitIfEvidenceUnchanged
            // Older direct timeline rows have no session foreign key. For new
            // rows verify the sent original, not just its projected speaker.
            if (task.requiresWakeFeedback() && events.none { event ->
                    eligibleEvidence(task, event) &&
                        (if (event.sessionId.isBlank()) event.channel == "私聊"
                         else TimelineStatementOwnership.involvesUser(event))
                }) return@commitIfEvidenceUnchanged
            applied = CommitmentTaskStore.updateIfUnchanged(task) {
                it.copy(status = CommitmentTaskStatus.Completed, nextCheckAt = null,
                    linkedAlarmId = null, followUpKind = "",
                    completionEvidenceIds = proof.evidenceIds,
                    lastVerificationReason = explanation.take(240),
                    lastActionResult = "目标根据实际证据完成核验：${proof.evidenceIds.joinToString()}；${explanation.take(140)}")
            } != null
        }
        if (!applied) return stale
        task.linkedAlarmId?.let(com.jiacimu.lulu.system.LuluAlarmSystem::cancel)
        com.jiacimu.lulu.system.LuluAudibleWakeRinger.stop(task.id)
        return proof
    }

    internal fun evaluate(
        task: CommitmentTask,
        ids: List<String>,
        explanation: String,
        events: List<SharedTimelineEvent>,
    ): Result {
        val requested = ids.map(String::trim).filter(String::isNotBlank).distinct()
        if (requested.isEmpty()) return Result(false, "未提供核实用的真实事件ID")
        if (explanation.trim().length < 8) return Result(false, "没有解释证据如何满足完成条件")
        val resolved = events.associateBy(SharedTimelineEvent::id)
        if (requested.any { id -> resolved[id] == null }) return Result(false, "至少一条引用证据不存在或已经撤回")
        val witnesses = requested.mapNotNull(resolved::get)
        if (witnesses.any { it.characterId != task.characterId ||
                it.occurredAt.isBefore(proofFloor(task)) })
            return Result(false, "证据不属于当前角色或早于原约定")
        val credible = witnesses.firstOrNull { eligibleEvidence(task, it) }
        if (credible == null) return Result(false, "尚无对应类型的可靠证据：普通行动成功不能替代目标结果；实际到账等最终结果须引用原执行凭证；声明与推测不能单独结案")
        // A later card recall/edit must reopen only this bound promise. Keep the
        // original action receipt for audit; never derive acceptance from a title.
        val carrier = if (task.verificationMode == "delivery" && task.workshopTarget?.bound == true)
            workshopResult(credible)?.optJSONArray("deliveredMessageIds")?.optString(0)
            else if (task.verificationMode == "outcome") actualWorkshopOutcome(task, credible)?.id else null
        return Result(true, "已核对来源和时序，角色仍须对证据相关性负责",
            if (carrier.isNullOrBlank()) witnesses.filterNot(::isStudyWatchLifecycle).map { it.id }
            else listOf(credible.id, carrier))
    }

    /**
     * This is a provenance/type check, NOT a semantic completion verdict.
     * Use the exact same gate when showing evidence candidates to the role.
     * Otherwise the prompt can offer event IDs that the executor will reject.
     */
    internal fun eligibleEvidence(task: CommitmentTask, e: SharedTimelineEvent): Boolean {
        // @LOCKED-LOGIC [L-05] A focus/consent receipt records the device
        // session lifecycle, not the outcome of the underlying commitment.
        if (isStudyWatchLifecycle(e)) return false
        // The occurrence owns its LOCAL calendar day, not just the alarm
        // minute. Finishing early on the same day may be genuine; yesterday's
        // observation cannot fulfill today's recurring goal.
        val dailyDayStart = if (task.repeat == "daily") task.dueAt?.let { due ->
            val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: java.time.ZoneId.systemDefault()
            due.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
        } else null
        if (e.characterId != task.characterId ||
            e.occurredAt.isBefore(proofFloor(task)) ||
            (dailyDayStart != null && e.occurredAt.isBefore(dailyDayStart))) return false
        // A later observation can establish the current state, not that a
        // time-sensitive wake/bedtime goal succeeded within its original window.
        if ((task.isWakeResponsibility() || task.isBedtimeResponsibility()) &&
            task.resultWindowEnd()?.let { !e.occurredAt.isBefore(it) } == true) return false
        // A connection, a ringtone, a spoken line or a generic observation
        // is not a user's report. Actual delivery-only promises keep their gate.
        if (task.requiresWakeFeedback()) return !task.standingWake() &&
            e.evidenceKind == EventEvidenceKind.UserStatement &&
            e.source == "message" && (e.taskId.isBlank() || e.taskId == task.id) &&
            task.dueAt?.let { !e.occurredAt.isBefore(it) } != false
        return when (task.verificationMode) {
            "subjective_report" -> e.evidenceKind == EventEvidenceKind.UserStatement ||
                isObservedOutcome(e)
            "delivery" -> deliveredProof(task, e) != null
            "link_delivery" -> deliveredProof(task, e)?.optBoolean("linkSent") == true
            else -> isObservedOutcome(e) || actualGiftOutcome(task, e) || actualWorkshopOutcome(task, e) != null
        }
    }

    private fun candidates(task: CommitmentTask, events: List<SharedTimelineEvent>) =
        if (task.standingWake(resolveLegacy = true)) emptySequence()
        else events.asSequence().filter { eligibleEvidence(task, it) }

    /**
     * Same-role, chronological candidates grouped per actual commitment and its
     * verification mode. Inclusion only means the provenance gate could accept
     * the event; the model must still decide if its contents satisfy the goal.
     * Avoid advertising generic recent dialogue/action receipts as valid proof.
     */
    internal fun candidateContext(task: CommitmentTask, recentEvents: List<SharedTimelineEvent>,
        maxItems: Int = 5): String =
        candidateContext(task, CommitmentProofView(listOf(task), recentEvents), maxItems)

    internal fun candidateContext(task: CommitmentTask, view: CommitmentProofView,
        maxItems: Int): String = buildString {
        val possible = candidates(task, view.candidates)
            .sortedByDescending(SharedTimelineEvent::occurredAt)
            .take(maxItems.coerceAtLeast(0)).toList()
        // The model owns the semantic verdict. A prefix can omit the final
        // exception or negation while the executor below checks only source
        // and type. Keep the selected condition and evidence complete here;
        // the original timeline remains the authority.
        appendLine("任务ID=${task.id}；完成条件=${task.completionCondition.ifBlank { task.goal }}；证据模式=${task.verificationMode}")
        if (possible.isEmpty()) {
            appendLine("当前检索窗口没有类型合格的结案候选；不能把其他行动、声明或推测当作成功证据。可以先观察、求证、继续履行或安排后续复查，不需要空试验收工具。")
        } else {
            appendLine("以下只是来源/时序/类型通过初筛的候选，仍需你判断是否真的证明上述目标；不相关就不要结案：")
            possible.forEach { event ->
                appendLine("id=${event.id}; at=${event.occurredAt}; type=${event.evidenceKind}; source=${event.source}; content=${event.content.replace('\n', ' ')}")
            }
        }
    }.trim()

    /** Same eligible evidence, with each original text transmitted at most once. */
    internal fun sharedCandidateContext(
        tasks: List<CommitmentTask>,
        recentEvents: List<SharedTimelineEvent>,
        maxCharacters: Int = 6_000,
    ): String = sharedCandidateContext(tasks, CommitmentProofView(tasks, recentEvents), maxCharacters)

    internal fun sharedCandidateContext(
        tasks: List<CommitmentTask>, view: CommitmentProofView, maxCharacters: Int = 6_000,
    ): String {
        if (tasks.isEmpty()) return ""
        val newestFirst = view.candidates.sortedByDescending(SharedTimelineEvent::occurredAt)
        val byTask = tasks.associateWith { task ->
            candidates(task, newestFirst).take(5).toList()
        }
        val lines = linkedMapOf<String, String>()
        val observationBoundary = "【共享设备观察释义】以下各独立采样的时间与数值仍属于原记录。主屏窗口不等于本人正在操作；短时设备观测非连续监测；真实交互仅证明当时有设备操作，不能断言用户持续使用、已醒或入睡；事件次数不是使用分钟数，零或缺报不证明无活动；姿态、陀螺仪、加速度、光线和距离只描述手机，锁屏/后台/缺硬件可能无样本。"
        // Reserve the common explanation before using abbreviated evidence.
        // Never change the raw proof view or its eligibility/settlement rules.
        val canShareObservationBoundary = byTask.values.flatten().any { routineObservationBody(it) != null } &&
            maxCharacters > observationBoundary.length + 400
        var remaining = maxCharacters - if (canShareObservationBoundary) observationBoundary.length + 1 else 0
        // Spread the available room across duties before picking older records.
        for (rank in 0 until 5) {
            for (candidates in byTask.values) {
                val event = candidates.getOrNull(rank) ?: continue
                if (event.id in lines) continue
                val body = if (canShareObservationBoundary) routineObservationBody(event) ?: event.content
                    else event.content
                val line = "[id=${event.id}；${event.occurredAt}；${event.evidenceKind}；${event.source}] $body"
                if (line.length + 1 > remaining) continue
                lines[event.id] = line
                remaining -= line.length + 1
            }
        }
        return buildString {
            appendLine("【责任证据索引｜仅候选，完整条件见未完成责任】")
            // Only share identical ordered candidate-ID lists, never the proof
            // eligibility, task identity, verification mode or workshop target.
            val visibleByTask = byTask.mapValues { (_, candidates) ->
                candidates.map { it.id }.filter(lines::containsKey)
            }
            val sharedLists = visibleByTask.values.groupingBy { it }.eachCount()
                .filter { (ids, count) -> ids.isNotEmpty() && count > 1 &&
                    ids.joinToString("、").length * (count - 1) > 48 + count * 12 }
                .keys.withIndex().associate { (index, ids) -> ids to "E${index + 1}" }
            if (sharedLists.isNotEmpty()) {
                appendLine("候选组仅为本轮重复ID列表的引用；核验时必须填组内真实证据ID，不能填组名。")
                sharedLists.forEach { (ids, group) ->
                    appendLine("候选组=$group；候选ID=${ids.joinToString("、")}")
                }
            }
            visibleByTask.forEach { (task, visible) ->
                val group = sharedLists[visible]
                val ids = if (group != null) "引用候选组=$group"
                    else "候选ID=${visible.joinToString("、").ifBlank { "本轮未展示" }}"
                val target = task.workshopTarget?.hint().orEmpty()
                appendLine("taskId=${task.id}；模式=${task.verificationMode}；$ids" +
                    if (target.isBlank()) "" else "；$target")
            }
            if (byTask.values.flatten().any { it.id !in lines })
                appendLine("有较长或较旧原文未进入本轮，缺少证据时保留未知、另行核实。")
            if (canShareObservationBoundary) appendLine(observationBoundary)
            lines.values.forEach { appendLine(it) }
        }.trim()
    }

    /**
     * Compact only the known program-generated bundled observation template.
     * All measured values and missing-data indicators survive. The shared
     * boundary above restates the omitted fixed explanations; unfamiliar
     * legacy layouts retain their raw contents.
     */
    internal fun routineObservationBody(event: SharedTimelineEvent): String? {
        if (event.evidenceKind != EventEvidenceKind.Observation ||
            event.source !in MemoryEvidenceSelection.routinePerceptionSources) return null
        val rows = event.content.lines()
        if (rows.firstOrNull() != "本次在线感知的手机观察" ||
            rows.size != 8 ||
            !rows[1].startsWith("采样开始=") ||
            !rows[2].startsWith("主屏=") ||
            !rows[3].startsWith("最近前台应用=") ||
            !rows[4].startsWith("应用交互=") ||
            !rows[5].startsWith("露露机实际触摸=") ||
            !rows[6].startsWith("手机传感器采样结束=") ||
            !rows[7].startsWith("有新聊天：")) return null
        val explanations = listOf(
            "；主屏窗口实际观察，不等于本人正在操作" to "；主屏窗口实际观察",
            "；这意味着上述时刻确有应用交互活动，不能把那一时刻描写成完全没有手机活动或已确认进入睡眠" to "",
            "；这些是设备事件，不等于持续使用、屏幕内容或用户睡眠状态；没有事件不代表主人睡了" to "",
            "（事件次数不是使用分钟数；零或缺报不证明无活动）" to "",
            "（短时客观设备观测；非连续监测）" to "",
            "（仅设备运动）" to "",
            "；只能描述手机，不能断言人正在躺着、运动或睡着；锁屏/后台/缺硬件可能无样本" to "",
        )
        return rows.drop(1).joinToString("；") { row ->
            explanations.fold(row) { value, (original, compact) -> value.replace(original, compact) }
        }.takeIf { it.length < event.content.length }
    }

    private fun proofFloor(task: CommitmentTask) =
        task.immediateRetryAt ?: if (task.startNow) task.createdAt else task.createdAt.minusSeconds(3)

    /** A committed ledger gift is the actual transfer of the item, not merely an
     * attempted action. Preserve the original transaction time on idempotent replay.
     * Relevance to the original goal remains the role's judgement, like observations. */
    private fun actualGiftOutcome(task: CommitmentTask, event: SharedTimelineEvent): Boolean {
        if (task.isWakeResponsibility() || task.isBedtimeResponsibility() ||
            task.workshopTarget?.declared == true ||
            task.promiseKind == "long_term_supervision") return false
        if (event.evidenceKind != EventEvidenceKind.ToolResult || event.source != "tool-router" ||
            event.revision != 1L || event.taskId.isBlank() ||
            event.id != "tool-${task.characterId}-${event.taskId}") return false
        val wrapper = runCatching { JSONObject(event.content) }.getOrNull() ?: return false
        if (wrapper.optString("tool") != "digital_world_action" ||
            wrapper.optString("characterId") != task.characterId ||
            wrapper.optString("requestId") != event.taskId ||
            wrapper.optString("status") !in setOf("succeeded", "completed")) return false
        val result = runCatching { JSONObject(wrapper.optString("result")) }.getOrNull() ?: return false
        if (!result.optBoolean("success")) return false
        val gift = DigitalWorldStore.commitmentGiftReceipt(task.characterId, result.optString("evidenceId"))
            ?: return false
        val purchasedAt = Instant.ofEpochMilli(gift.at)
        if (purchasedAt.isBefore(proofFloor(task)) || purchasedAt.isAfter(event.occurredAt)) return false
        if (task.repeat == "daily" && task.dueAt != null) {
            val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: java.time.ZoneId.systemDefault()
            if (purchasedAt.atZone(zone).toLocalDate() != task.dueAt.atZone(zone).toLocalDate()) return false
        }
        return true
    }

    private fun actualWorkshopOutcome(task: CommitmentTask, event: SharedTimelineEvent): SharedTimelineEvent? {
        if (task.isWakeResponsibility() || task.isBedtimeResponsibility() ||
            task.workshopTarget != null || task.promiseKind == "long_term_supervision") return null
        val result = deliveredProof(task, event) ?: return null
        val wrapper = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
        val card = WorkshopDelivery.unboundOutcomeCard(task, event, wrapper, result) ?: return null
        if (card.occurredAt.isBefore(proofFloor(task)) || card.occurredAt.isAfter(event.occurredAt)) return null
        if (task.repeat == "daily" && task.dueAt != null) {
            val zone = task.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: java.time.ZoneId.systemDefault()
            if (card.occurredAt.atZone(zone).toLocalDate() != task.dueAt.atZone(zone).toLocalDate()) return null
        }
        return card
    }

    private fun deliveredProof(task: CommitmentTask, event: SharedTimelineEvent): JSONObject? {
        val result = executedResult(task, event) ?: return null
        if (task.dueAt == null && !task.startNow && task.promiseKind == "promise") {
            // The tool receipt for saying the promise may be a success.
            // It proves the promise was spoken, not that the future delivery
            // happened. Never accept a receipt replay of that opening message.
            val ids = result.optJSONArray("deliveredMessageIds")
            if (event.occurredAt.isBefore(task.createdAt) || event.id in task.sourceEventIds ||
                (ids != null && (0 until ids.length()).any { ids.optString(it) in task.sourceEventIds })) return null
        }
        return result
    }

    private fun executedResult(task: CommitmentTask, e: SharedTimelineEvent): JSONObject? {
        if (e.evidenceKind != EventEvidenceKind.ToolResult || e.source != "tool-router") return null
        val wrapper = runCatching { JSONObject(e.content) }.getOrNull() ?: return null
        if (wrapper.optString("status") in setOf("pending", "running", "failed", "waiting_user",
                "waiting_permission", "requested", "denied", "unverified")) return null
        val result = runCatching { JSONObject(wrapper.optString("result")) }.getOrNull()
            ?.takeIf { it.optBoolean("success") } ?: return null
        if (wrapper.optString("tool") == "self_workshop") {
            // Draft saves, directory reads and publication without a new
            // sent card can all succeed. Only ToolRouter's actual send
            // receipt for this exact published version proves delivery.
            val card = WorkshopHtmlWorks.giftRef(result.optString("chatCard")) ?: return null
            val ids = result.optJSONArray("deliveredMessageIds") ?: return null
            if (result.optString("deliveryStatus") != "delivered" ||
                card.id != result.optString("id") || card.version != result.optInt("version") ||
                card.version != result.optInt("publishedVersion") ||
                result.optString("conversationId").isBlank() ||
                (0 until ids.length()).none { ids.optString(it).isNotBlank() }) return null
        }
        return result.takeIf { WorkshopDelivery.permitted(task, e, wrapper, result) }
    }

    private fun workshopResult(event: SharedTimelineEvent): JSONObject? = runCatching {
        val wrapper = JSONObject(event.content)
        if (wrapper.optString("tool") == "self_workshop" || wrapper.has("workshopWitness"))
            JSONObject(wrapper.optString("result")) else null
    }.getOrNull()

    // Includes historical observations of stops and the authorization receipt
    // stamped UserStatement. Actual screen observations use "study-watch".
    private fun isStudyWatchLifecycle(event: SharedTimelineEvent): Boolean =
        event.source == "study-watch-consent"

    private fun isObservedOutcome(e: SharedTimelineEvent): Boolean {
        // A scheduled check supplies cues for a new choice, never a decisive
        // verdict. Observations from scenes or generated prose aren't reality.
        if (e.evidenceKind != EventEvidenceKind.Observation ||
            e.source in setOf("commitment-follow-up", "model", "character-inference") ||
            e.channel.contains("剧场") || e.channel.contains("演绎") ||
            e.channel.contains("梦境")) return false
        return true
    }
}
