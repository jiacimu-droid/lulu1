package com.jiacimu.lulu.data

import java.time.Instant
import org.json.JSONObject

/** Read-only trace. A plan, a claim and a verifiable execution are not the same thing. */
internal data class CharacterLifeVisible(
    val at: Instant,
    val category: String,
    val title: String,
    val detail: String,
    val evidenceId: String = "",
    val learningGoalId: String = "",
    val sourceKind: String = "",
    val sourceId: String = "",
)

internal object CharacterLifeVisibility {
    private fun parse(raw: String): Instant? = runCatching { Instant.parse(raw) }.getOrNull()
    private fun source(role: String, id: String) =
        if (id.isBlank()) null else SharedExperienceTimeline.eventsByIds(role, listOf(id)).firstOrNull()
    private fun stage(raw: String) = when (raw) {
        "considering" -> "考虑中"
        "decided" -> "已经决定"
        "executing" -> "执行中"
        "blocked" -> "遇到阻碍"
        "following_up" -> "行动有结果，等待后续"
        "paused" -> "暂缓"
        "released" -> "已放下"
        else -> "考虑中"
    }
    private fun jsonEntries(array: org.json.JSONArray?): List<JSONObject> =
        (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }

    /** Avatar is current inner life, never the entire historic audit. */
    fun current(role: String, now: Instant = Instant.now()): List<CharacterLifeVisible> = buildList {
        // 此刻 is a snapshot of active mental changes, not a task inbox.
        // Persisted goals remain available to the planner and their original
        // stores; do not duplicate a stale "想继续做" on every avatar open.
        val mind = CharacterInnerLifeStore.snapshot(role)
        CharacterOpenConcernRuntime.active(mind.optJSONArray("openConcerns"), now)
            .lastOrNull { source(role, it.optString("evidenceId")) != null }
            ?.let { concern ->
                val t = parse(concern.optString("updatedAt")) ?:
                    parse(concern.optString("createdAt"))
                if (t != null && !t.isAfter(now) && concern.optString("focus").isNotBlank()) {
                    add(CharacterLifeVisible(t, "当前", "还在挂心",
                        concern.optString("focus").take(170) +
                            if (concern.optString("whyItMatters").isNotBlank())
                                "\n缘由：" + concern.optString("whyItMatters").take(140)
                            else ""))
                }
            }
        val curiosity = CharacterCuriosityRuntime.snapshot(role)
        jsonEntries(curiosity.optJSONArray("questions"))
            .filter { source(role, it.optString("observedId")) != null }
            .takeLast(2).forEach { q ->
                val t = parse(q.optString("at")) ?: return@forEach
                if (!t.isAfter(now)) add(CharacterLifeVisible(t, "当前",
                    "尚未实践的好奇 · " + q.optString("topic").take(65),
                    q.optString("question").take(175)))
            }
        jsonEntries(curiosity.optJSONArray("threads")).filter { it.optString("status") == "exploring" }
            .takeLast(1).forEach { thread ->
                val step = jsonEntries(thread.optJSONArray("steps"))
                    .lastOrNull { source(role, it.optString("evidenceId")) != null }
                    ?: return@forEach
                val t = parse(step.optString("at")) ?: return@forEach
                if (!t.isAfter(now)) add(CharacterLifeVisible(t, "当前",
                    "想继续探索 · " + thread.optString("topic").take(70),
                    thread.optString("question").take(150) +
                        "\n上次行动：" + step.optString("receipt").take(140)))
            }
        // Held shares are past possibilities, not perpetual *current* feelings.
        // They remain in their original follow-through store and may be reconsidered
        // through the shared decision runtime without being pinned to 此刻.
    }


    /**
     * Life Records -> 心事 is a read-only window into the existing character's
     * subjective state. Neither a new diary nor an alternative goal/task store.
     * Mental entries require role-scoped evidence; schedules use the original persisted plan.
     */
    fun matters(role: String, now: Instant = Instant.now(),
        @Suppress("UNUSED_PARAMETER") historyLimit: Int = 160,
        plans: List<RoleDayPlan> = emptyList(),
        commitments: List<CommitmentTask> = emptyList()): List<CharacterLifeVisible> = buildList {
        addAll(scheduledMatters(role, plans, now))
        addAll(commitmentMatters(role, commitments, now))
        val mind = CharacterInnerLifeStore.snapshot(role)
        fun include(at: Instant?, category: String, title: String, detail: String, id: String,
                    sourceKind: String = "", sourceId: String = "") {
            if (at == null || at.isAfter(now) || id.isBlank() ||
                detail.isBlank() || source(role, id) == null) return
            add(CharacterLifeVisible(at, category, title, detail.trim(), id,
                sourceKind = sourceKind, sourceId = sourceId))
        }
        val motives = mind.optJSONArray("motives")
        CharacterMotiveState.active(motives)
            .distinctBy { it.optString("id") }.forEach { motive ->
                val state = when (motive.optString("status")) {
                    "paused" -> "暂缓"
                    "waiting_feedback" -> "已经尝试，等待反馈"
                    else -> "仍想做"
                }
                val last = jsonEntries(motive.optJSONArray("outcomes")).lastOrNull()
                val attempt = last?.takeIf { outcome ->
                    outcome.optString("id").isNotBlank() &&
                        CharacterActionEvidence.resolve(role, outcome.optString("id"))?.let {
                            CharacterActionEvidence.supports(it, outcome.optString("action"))
                        } == true
                }?.let { outcome ->
                    "\n最近尝试：" + outcome.optString("summary").take(180)
                }.orEmpty()
                include(parse(motive.optString("updatedAt")) ?: parse(motive.optString("createdAt")),
                    "持续意愿", motive.optString("aim").take(180),
                    state + "\n" + motive.optString("why").take(180) +
                        CharacterMotiveProgress.brief(motive).takeIf(String::isNotBlank)
                            ?.let { "\n$it" }.orEmpty() + attempt,
                    motive.optString("evidenceId"), "motive", motive.optString("id"))
            }


        // Only actively carried concerns belong in 心事. Paused/legacy-dormant
        // rows remain in the same historical store, not this current list.
        val nextConcernChecks = plans.asSequence().filter {
            it.characterId == role && it.concernId.isNotBlank() && it.status == "planned" && it.dueAt.isAfter(now)
        }.groupBy(RoleDayPlan::concernId).mapValues { (_, group) -> group.minOf(RoleDayPlan::dueAt) }
        CharacterOpenConcernRuntime.active(mind.optJSONArray("openConcerns"), now).forEach { concern ->
            val nextCheck = nextConcernChecks[concern.optString("id")]
            val detail = listOf(concern.optString("whyItMatters"),
                nextCheck?.atZone(java.time.ZoneId.systemDefault())?.let {
                    "已安排回看：" + it.format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm"))
                },
                concern.optString("hesitation").takeIf(String::isNotBlank)?.let { "还在权衡：$it" },
                concern.optString("possibleNextStep").takeIf(String::isNotBlank)?.let { "曾考虑：$it" },
                concern.optJSONObject("lastOutcome")?.optString("summary")?.takeIf(String::isNotBlank)?.let { "最近尝试：$it" })
                .filterNotNull().filter(String::isNotBlank).joinToString("\n")
            include(parse(concern.optString("updatedAt")) ?: parse(concern.optString("createdAt")),
                "挂心", concern.optString("focus").take(180),
                "仍在挂心" + if (detail.isBlank()) "" else "\n$detail",
                concern.optString("evidenceId"), "concern", concern.optString("id"))
        }


        val learningGoals = CharacterLearningAgenda.goals(role, now).filter {
            it.optString("status") !in setOf("dropped", "paused")
        }
        learningGoals.forEach { goal ->
            val origin = goal.optString("originId")
            if (source(role, origin) == null) return@forEach
            val time = parse(goal.optString("failedAt")) ?: parse(goal.optString("startedAt")) ?:
                parse(goal.optString("createdAt")) ?: return@forEach
            if (time.isAfter(now)) return@forEach
            val status = when (goal.optString("status")) {
                "failed" -> "遇到阻碍，尚未完成"
                "running" -> "正在探索"
                "paused" -> "已暂缓"
                "research" -> "已有材料，等待理解"
                "practice" -> CharacterLearningAgenda.understandingLabel(goal)
                else -> "准备继续了解"
            }
            val detail = listOf(status, goal.optString("question"),
                goal.optString("error").takeIf(String::isNotBlank)?.let { "上次失败：$it" },
                goal.optString("nextStep").takeIf(String::isNotBlank)?.let { "曾考虑：$it" })
                .filterNotNull().filter(String::isNotBlank).joinToString("\n")
            add(CharacterLifeVisible(time, "正在琢磨", goal.optString("topic"), detail,
                origin, goal.optString("id"), "learning", goal.optString("id")))
        }
        fun duplicatesLearning(topic: String, question: String): Boolean {
            fun compact(text: String) = text.lowercase().filter(Char::isLetterOrDigit)
            return learningGoals.any { g ->
                compact(g.optString("topic")) == compact(topic) &&
                    compact(g.optString("question")) == compact(question)
            }
        }
        CharacterCuriosityRuntime.visibleQuestions(role).forEach { q ->
            if (duplicatesLearning(q.optString("topic"), q.optString("question"))) return@forEach
            include(parse(q.optString("at")), "正在琢磨", q.optString("topic").take(90),
                listOf(q.optString("question"),
                    q.optString("hypothesis").takeIf(String::isNotBlank)?.let { "待验证：$it" },
                    q.optString("nextStep").takeIf(String::isNotBlank)?.let { "可能下一步：$it" })
                    .filterNotNull().filter(String::isNotBlank).joinToString("\n"),
                q.optString("observedId"), "curiosity", CharacterCuriosityRuntime.identity(q))
        }
        CharacterCuriosityRuntime.activeThreads(role).forEach { thread ->
            if (duplicatesLearning(thread.optString("topic"), thread.optString("question"))) return@forEach
            val step = jsonEntries(thread.optJSONArray("steps")).lastOrNull { entry ->
                val evidence = CharacterActionEvidence.resolve(role, entry.optString("evidenceId"))
                evidence != null && evidence.revision == entry.optLong("revision", evidence.revision) &&
                    CharacterActionEvidence.supports(evidence, entry.optString("action"))
            } ?: return@forEach
            include(parse(step.optString("at")), "正在琢磨", thread.optString("topic").take(90),
                listOf(thread.optString("question"),
                    step.optString("receipt").takeIf(String::isNotBlank)?.let { "上次实际结果：$it" },
                    thread.optString("nextStep").takeIf(String::isNotBlank)?.let { "可能下一步：$it" })
                    .filterNotNull().filter(String::isNotBlank).joinToString("\n"),
                step.optString("evidenceId"), "curiosity", CharacterCuriosityRuntime.identity(thread))
        }


    }.distinctBy { listOf(it.category, it.title, it.detail, it.evidenceId).joinToString("|") }
        .sortedWith(compareBy<CharacterLifeVisible> { when (it.category) { "挂心" -> 0; "长期责任" -> 1; "持续意愿" -> 2; "日程" -> 4; else -> 3 } }
            .thenComparator { a, b -> if (a.category == "日程") a.at.compareTo(b.at) else b.at.compareTo(a.at) }
            .thenBy { it.title })

    /**
     * Accepted recurring/undated user responsibilities appear in 心事 as a
     * read-only projection, without claiming they are the role's own emotion.
     * One canonical commitment ID = one card. Its executable alarm and status
     * stay exclusively in CommitmentTaskStore; completion is never inferred.
     */
    internal fun commitmentMatters(
        role: String, tasks: List<CommitmentTask>, now: Instant,
    ): List<CharacterLifeVisible> = tasks.filter { task ->
        task.characterId == role &&
            (task.isCurrentResponsibility(now) || (task.repeat == "daily" && task.dailyNextDueAt?.isAfter(now) == true && task.dailyNextAlarmId != null)) &&
            (task.dueAt == null || task.repeat == "daily") &&
            !task.createdAt.isAfter(now) && task.goal.isNotBlank()
    }.distinctBy(CommitmentTask::id).map { task ->
        val state = when (task.status) {
            CommitmentTaskStatus.NeedsClarification -> "等待确定执行条件"
            CommitmentTaskStatus.Scheduled -> "已安排下一次行动，尚未履行"
            CommitmentTaskStatus.Running -> "执行中，等待实际回执"
            CommitmentTaskStatus.Blocked -> "执行受阻，仍待处理"
            CommitmentTaskStatus.WaitingForFeedback -> "等待核实结果，责任仍在"
            CommitmentTaskStatus.Completed -> "本轮已核实，下一次仍已安排"
            else -> "仍待跟进"
        }
        val detail = buildList {
            add("已接受的长期责任 · $state")
            add(if (task.repeat == "daily") "每天重复" else "尚无固定执行时间")
            task.dueAt?.let { add("本轮原定行动：$it") }
            task.dailyNextDueAt?.let { add("下一次每日执行：$it") }
            task.nextCheckAt?.let { add("本轮结果复查：$it") }
            task.dailyAttempts.lastOrNull()?.let { previous ->
                add("之前的执行：${previous.dueAt} · ${if (previous.status == "Completed") "已核实" else "结果未确认"}")
            }
            task.completionCondition.takeIf(String::isNotBlank)?.let { add("完成条件：$it") }
            task.readableLastResult().takeIf(String::isNotBlank)?.let { add("最近回执：$it") }
            add("日程负责具体行动；这里不代表角色已产生同名心理挂心，也不等于已完成。")
        }.joinToString("\n")
        CharacterLifeVisible(task.createdAt, "长期责任", task.goal, detail,
            evidenceId = task.sourceEventIds.firstOrNull().orEmpty(),
            sourceKind = "commitment", sourceId = task.id)
    }

    /** The original schedule is authoritative; future slots are intentionally visible. */
    internal fun scheduledMatters(role: String, plans: List<RoleDayPlan>,
        now: Instant): List<CharacterLifeVisible> = plans.filter {
        it.characterId == role && it.status in setOf("planned", "due") &&
            !it.createdAt.isAfter(now) && it.concernStillOpen(now)
    }.sortedBy { it.dueAt }.map { plan ->
        val time = plan.dueAt.atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm"))
        val concern = CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(role).optJSONArray("openConcerns"), now,
        ).firstOrNull { it.optString("id") == plan.concernId }
        val learningId = if (plan.activityAction == "learn_topic")
            runCatching { JSONObject(plan.activityArgs).optString("goalId") }.getOrDefault("") else ""
        CharacterLifeVisible(plan.dueAt, "日程", plan.title,
            listOf(if (plan.status == "due" || !plan.dueAt.isAfter(now)) "到期待处理" else "已安排",
                "时间：$time${plan.overdueLabel(now)}", plan.intent,
                plan.lastWakeHandoffAt?.let { "已进入角色决策，仍未取得结案回执" }.orEmpty(),
                plan.concernId.takeIf(String::isNotBlank)?.let {
                    "关联挂心：" + (concern?.optString("focus")?.takeIf(String::isNotBlank) ?: "原挂心已不在当前列表")
                }.orEmpty(),
                learningId.takeIf(String::isNotBlank)?.let {
                    "关联琢磨：" + (CharacterLearningAgenda.get(role, it)?.optString("topic")
                        ?.takeIf(String::isNotBlank) ?: "原研究目标已变更")
                }.orEmpty(),
                if (plan.repeat == "daily") "每天重复" else "",
                plan.resultSummary.takeIf(String::isNotBlank)?.let { "上次结果：$it" }.orEmpty())
                .filter(String::isNotBlank).joinToString("\n"), "own-plan-${plan.id}",
            sourceKind = "schedule", sourceId = plan.id)
    }

}
