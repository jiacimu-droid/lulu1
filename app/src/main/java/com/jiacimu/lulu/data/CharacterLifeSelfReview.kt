package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId

/**
 * A daily opportunity for the SAME character to reconsider their existing life.
 * This is only a context projection. It neither changes a goal nor creates a
 * schedule: the normal decision/executor must explicitly do both.
 */
internal object CharacterLifeSelfReview {
    const val HEADING = "【本人心事与生活复盘】"

    /** Only the role's explicit review acknowledgement plus actual execution can consume today. */
    internal fun completed(appraisal: JSONObject?, executionSucceeded: Boolean): Boolean {
        val review = appraisal?.optJSONObject("lifeReview") ?: return false
        return executionSucceeded && review.optBoolean("reviewed") &&
            review.optString("reason").isNotBlank()
    }

    fun localDay(now: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        now.atZone(zone).toLocalDate().toString()

    fun isDue(lastReviewedDay: String, now: Instant, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        lastReviewedDay != localDay(now, zone)

    /** Rotate older, still-held thoughts through the existing daily review.
     * Age is a visibility cue, never a reason to automatically retire one.
     * Recent thoughts are also visible in the ordinary character context.
     */
    internal fun thoughtCandidates(mind: JSONObject, now: Instant,
        zone: ZoneId = ZoneId.systemDefault()): List<JSONObject> {
        val thoughts = mind.optJSONArray("thoughts") ?: JSONArray()
        val held = (0 until thoughts.length()).mapNotNull(thoughts::optJSONObject)
            .filter { item ->
                item.optString("status").ifBlank { "held" } == "held" &&
                    item.optString("thought").isNotBlank() &&
                    runCatching { Instant.parse(item.optString("at")) }.getOrNull()
                        ?.let { !it.isAfter(now) } == true
            }
        return rotatingReview(held, now, zone)
    }

    private fun <T> rotatingReview(entries: List<T>, now: Instant,
        zone: ZoneId = ZoneId.systemDefault()): List<T> {
        val recent = entries.takeLast(3)
        val older = entries.dropLast(recent.size)
        val pages = (older.size + 7) / 8
        val selected = if (pages == 0) emptyList() else {
            val day = now.atZone(zone).toLocalDate().toEpochDay()
            older.drop(Math.floorMod(day, pages.toLong()).toInt() * 8).take(8)
        }
        return selected + recent
    }

    private const val attentionGuidance = "结合本人的性格、关系和最近亲历，随手回看眼下还有哪件事想推进：可能是关心谁、整理打算，也可能从某次真实对话想起自己想学什么。没有新消息、没有被指出问题时也可以生出几个不同的念头。想聊得更好时，可以自己回想一次交流、准备一个她会感兴趣的话题，或用已授权的后台虚拟屏去小红书、抖音找灵感。看到真实内容再判断怎么用。"

    private const val dailyAcknowledgement = "若本轮确实做了今日复盘，可在 appraisal 写 lifeReview={reviewed:true,reason:根据真实经历为何保留或调整}。只有实际回顾才写，执行失败后仍可下次继续。"

    private fun attentionItems(current: List<CharacterLifeVisible>, now: Instant): List<CharacterLifeVisible> =
        current.groupBy(CharacterLifeVisible::category).values.flatMap { entries ->
            if (entries.first().sourceKind == "schedule") {
                // Appointments are obligations, not rotating curiosity. Every overdue
                // item must stay visible, even after a successful model handoff.
                entries
            } else {
                val day = now.atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
                listOf(entries[Math.floorMod(day, entries.size.toLong()).toInt()])
            }
        }

    internal fun staleScheduleReview(plans: List<RoleDayPlan>, now: Instant): String {
        val stale = RoleDayScheduleStore.staleDuePlans(plans, now)
        if (stale.isEmpty()) return ""
        return buildString {
            appendLine("【待顺手整理的过时日程】")
            stale.forEach { plan ->
                appendLine("- planId=${plan.id}；expectedDueAt=${plan.dueAt}；${plan.title}；原定本地时间=${plan.localDueTime()}${plan.overdueLabel(now)}；重复=${plan.repeat}；本人缘由=${plan.intent.take(120)}")
            }
            append(STALE_PLAN_REVIEW_GUIDANCE)
        }
    }

    private fun completedToday(plans: List<RoleDayPlan>, role: String, now: Instant): List<RoleDayPlan> {
        val today = localDay(now)
        val candidates = plans.filter { plan ->
            plan.status != "expired" && plan.resultEvidenceId.isNotBlank() && plan.resolvedAt?.let {
                !it.isAfter(now) && localDay(it) == today
            } == true
        }.sortedByDescending { it.resolvedAt }
        val liveIds = CharacterPerceptionContext.liveEvidenceIds(role, candidates.map(RoleDayPlan::resultEvidenceId))
        return candidates.filter { it.resultEvidenceId in liveIds }.take(2)
    }

    private fun recentResults(verified: List<RoleDayPlan>): String =
        verified.joinToString("\n") { plan ->
            "- 已执行：${plan.title.take(75)}，时间=${plan.resolvedAt}，" +
                "实际结果=${plan.resultSummary.take(120)}，回执ID=${plan.resultEvidenceId}。"
        }

    fun context(context: Context, characterId: String, now: Instant = Instant.now(),
        detailed: Boolean = true, dailyReview: Boolean = detailed): String {
        val plans = RoleDayScheduleStore.plans(context, characterId, now)
        val staleReview = staleScheduleReview(plans, now)
        val current = CharacterLifeVisibility.matters(
            characterId, now, plans = plans, commitments = CommitmentTaskStore.snapshot(characterId),
        )
        val verified = completedToday(plans, characterId, now)
        val mind = CharacterInnerLifeStore.snapshot(characterId)
        val heldThoughts = thoughtCandidates(mind, now)
        if (!detailed) return buildString {
            appendLine(HEADING)
            appendLine(attentionGuidance)
            attentionItems(current, now).forEach { item ->
                appendLine("- ${item.category}：${item.title.take(90)}；${item.sourceKind} ID=${item.sourceId}；" +
                    item.detail.lineSequence().joinToString("，").take(145))
            }
            heldThoughts.lastOrNull()?.let {
                appendLine("- 还在想：${it.optString("thought").take(110)}")
            }
            recentResults(verified).takeIf(String::isNotBlank)?.let(::appendLine)
            staleReview.takeIf(String::isNotBlank)?.let(::appendLine)
            append("先回应眼前需要。到期日程不是已完成的事：在本轮按原ID判断仍可执行、需要改期、取消过时安排或等待真实证据；不能只写心声就算处理。心事沿原ID修订。随手记可用本人手机备忘录，真正的安排用日程。")
        }.trim()
        // Learned, evidence-backed traits are not immutable persona text.
        // Project current examples for the role to reconsider; the original
        // evidence and retired versions remain in their authoritative stores.
        // Daily SELF-review should not page through the user\'s biography.
        // Owner facts/preferences live in memory recall and the "about owner" view.
        val learned = CharacterDevelopmentStore.active(characterId).filterNot {
            it.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                DevelopmentKind.UserFact, DevelopmentKind.UserImpression)
        }
        val pausedMotives = CharacterMotiveState.paused(mind.optJSONArray("motives"))
        val pausedConcerns = mind.optJSONArray("openConcerns").let { records ->
            (0 until (records?.length() ?: 0)).mapNotNull { records?.optJSONObject(it) }
                .filter { it.optString("lifecycleState") == "paused" }
        }
        val pausedLearning = CharacterLearningAgenda.goals(characterId, now)
            .filter { it.optString("status") == "paused" }
        // Earlier versions may already have hidden older unanswered curiosity.
        // Reviewing it is optional; this code never reopens it automatically.
        val dormant = CharacterCuriosityRuntime.snapshot(characterId).optJSONArray("dormantQuestions")
        val pastCuriosity = (0 until (dormant?.length() ?: 0)).mapNotNull { dormant?.optJSONObject(it) }

        if (current.isEmpty() && pausedMotives.isEmpty() && heldThoughts.isEmpty() &&
            pausedConcerns.isEmpty() && pausedLearning.isEmpty() && pastCuriosity.isEmpty() &&
            learned.isEmpty() && verified.isEmpty() && staleReview.isBlank()) return buildString {
            appendLine(HEADING)
            appendLine(attentionGuidance)
            appendLine("可以回想今日真实交流和亲历过的事，看看哪里值得继续、哪里下次想改一个做法。")
            append(dailyAcknowledgement)
        }

        return buildString {
            appendLine(HEADING)
            appendLine(attentionGuidance)
            recentResults(verified).takeIf(String::isNotBlank)?.let(::appendLine)
            staleReview.takeIf(String::isNotBlank)?.let(::appendLine)
            appendLine("先对照今日真实回执、未做的事与计划：有无重复、有没有哪次自己做得不合适、下次想具体改哪一点。若想到值得改善的地方，可以当场试一个办法，或沿已有意愿选时间继续。")
            appendLine("此刻本地日期=${localDay(now)}。请真正回顾下列已存档的心事与具体日程，以自己目前的兴趣、责任、情绪、经历、已有真实尝试和时间精力判断：哪些想继续、哪些可以放下、哪些突然想起来值得今天或以后做。可以不安排，也可以在同一轮安排几件不同的事，数量和日期由你选择；不是每日打卡或给用户交作业。")
            appendLine(dailyAcknowledgement)
            appendLine("长期责任是本人已接受、需要持续履行的外部约定；它们与自发挂心同在这个回顾视野，但不是角色自动产生的主观情绪。长期责任必须按各自 taskId 单独核对；本日某一步完成不表示整条长期责任结束，下一日仍要决定具体执行与核验安排。旧版一条混合责任如含可独立取消/执行的多个目标，应由本人根据最新原话在真实结构化承诺决策中拆分并原位取消旧混合约定，不能由程序按词硬拆，也不能只在心事页改标题就当已完成迁移。")
            appendLine("心事列表是尚未解决的本人想法，并非已做成的事。不要从过时的搜索标题臆造今日活动状态；不能仅靠经过七天或一次搜索就自动认定已解决。")
            heldThoughts.forEach { thought ->
                appendLine(JSONObject().put("category", "还没理清的私人念头")
                    .put("thought", thought.optString("thought"))
                    .put("at", thought.optString("at"))
                    .put("lastSeenAt", thought.optString("lastSeenAt"))
                    .put("hesitation", thought.optString("hesitation")).toString())
            }
            if (heldThoughts.isNotEmpty()) appendLine(
                "上面是本日轮到回看的仍持有念头。已放下可用 innerLife.thoughtUpdates=[{thought:原文,op:discard}]；已想通用resolve；变化后用evolve并写newThought。状态改变后旧念头留在历史，不再挤占当前视野；只是年头久不等于过期。每次最多调整四条。")
            current.forEach { item ->
                appendLine(JSONObject().put("category", item.category)
                    .put("id", item.sourceId).put("owner", item.sourceKind)
                    .put("title", item.title).put("state", item.detail.take(330))
                    .put("observedAt", item.at.toString()).toString())
            }
            pausedMotives.forEach { m ->
                appendLine(JSONObject().put("category", "暂缓的持续意愿")
                    .put("motiveId", m.optString("id"))
                    .put("title", m.optString("aim")).put("why", m.optString("why")).toString())
            }
            pausedConcerns.forEach { c ->
                appendLine(JSONObject().put("category", "已暂停的挂心")
                    .put("threadId", c.optString("id")).put("title", c.optString("focus"))
                    .put("why", c.optString("whyItMatters")).toString())
            }
            pausedLearning.forEach { g ->
                appendLine(JSONObject().put("category", "已暂缓的琢磨")
                    .put("goalId", g.optString("id")).put("title", g.optString("topic"))
                    .put("question", g.optString("question")).toString())
            }
            pastCuriosity.forEach { q ->
                appendLine(JSONObject().put("category", "从前搁置的好奇（不代表现在还想做）")
                    .put("threadId", CharacterCuriosityRuntime.identity(q))
                    .put("title", q.optString("topic"))
                    .put("question", q.optString("question")).toString())
            }
            if (learned.isNotEmpty()) {
                appendLine("【自己从经历中学到的倾向｜不是固定人设，保留真实来源】")
                rotatingReview(learned, now).forEach { record ->
                    appendLine(JSONObject().put("developmentId", record.id)
                        .put("version", record.version)
                        .put("kind", record.kind.label)
                        .put("content", record.content.take(240))
                        .put("evidenceCount", record.evidence.size)
                        .put("counterEvidenceCount", record.counterEvidence.size)
                        .toString())
                }
                appendLine("经历得出的临时认识可以随着新事实修正。若确实觉得某条个人学习形成的倾向已不适用，可决定调用retire_development_record指定developmentId、version和真实理由，原记录与证据仍保留；主人亲口告诉的事实与明确偏好不能由这一工具擅自撤销。也可保留等待新证据，不要求每天改成长。")
            }
            if (!characterId.startsWith("resident:")) appendLine("若本人发现某类问题反复发生，普通反思不足以改变行为，可以选择 self_workshop 的 rule_create，依据真实工具回执 sourceEvidenceId 建立未来同一具体操作的提醒；已有成长认识直接引用 learningEvidenceId，而不是再写一份经验；可用 revisesRuleId 修订，有误或不再认同可 rule_retire。也可研发、测试或修订个人小工具。不是每天必须进化，不必重复旧认识。")
            appendLine("【想法和执行如何真正联动】")
            appendLine("① 继续：沿用原ID修订，不要另开一个同义心事。放下已有持续意愿用innerLife.motives的release，恢复用resume；放下挂心用appraisal.pendingConcerns的dismissed，真有证据已解决才用settled，恢复用resume，均指定原threadId。学习事项可以在steps选learn_topic，args={op:pause|resume|drop,goalId:准确ID}；好奇可以用curiosity={threadId,topic,question,status:dropped}放下（topic和question须为原来的准确内容）。")
            appendLine("从前搁置的好奇如果现在重新想知道，可以用curiosity={threadId:原ID,topic:原主题,question:原问题,status:exploring,why:重新在意的原因}重新打开；必须绑定本轮真实观察，不能把过往推测伪造成新事实。仍不感兴趣就不操作。")
            appendLine("② 想做：立刻做就在action/steps选择已授权的实际工具；稍后做就在同一次steps中选择一个或多个plan_personal_activity，分别填写title、intent、未来dueAt(含时区)、activityAction、activityArgs。学习要沿用goalId放在activityArgs里，持续意愿可用已有motiveId，原挂心应传已有concernId；这几种关联都不另建一份目标。不是只写‘明天去做’或nextStep文字就算排好了。")
            appendLine("③ 已有日程：优先认原planId，不重复创建；仍想做就保留，时间不合适用reschedule_personal_activity，确实放下用cancel_personal_activity。若放下的目标已有关联未来安排，考虑是否同轮取消，别留下僵尸闹钟。" + STALE_PLAN_REVIEW_GUIDANCE)
            appendLine("【责任与日程整理｜让本人作判断，不是假删记录】长期督睡、叫起床、督学的目标可以跨天继续，但前天或昨天的一次性电话、临时推迟半小时、结果复查不能因此天天变成新闹钟。仔细对照原 taskId、repeat、dueAt、dailyBase、真实结果和最近对话，分清每日固定约定与某一天的临时动作。旧一次性动作即使未确认达成也属于原日期：保留证据，选择复查、改期或有依据地取消，不要悄悄重建相同内容。若本轮确认确有旧约定重复或不再有效，使用 commitmentChanges.cancel 指定真实 targetTaskId 清理多余的未来执行；仍应执行的日常责任则修改原 ID，不能将全部叫醒/哄睡责任一并删除。不要仅因时间过去而把主人是否睡着/醒来判定为已完成，也不能未经判断把临时推迟改为新的每日固定时间。")
            appendLine("④ 到期仍回到你的同一自主感知，由原执行器逐项核权限与回执；排好日程不等于已行动、查过不等于已读懂、发出消息不等于对方满意。整理进度留在自己的记录里；整理时若想起某个人，可以按你们的关系决定是否联系。")
        }.trim()
    }
}
