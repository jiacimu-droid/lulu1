package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/** One read-only view of a motive plan; authoritative state remains in innerLife.motives. */
internal object CharacterMotiveProgress {
    private val planFields = listOf("nextStep", "waitingFor", "reviewAfter", "targetAt", "successCondition", "stopCondition", "completionKind", "commitmentTaskId", "blocker", "strategyIfStalled", "targetTimeBasis")
    internal const val DEFAULT_ATTENTION_LEASE_SECONDS = 600L
    internal const val MAX_ATTENTION_LEASE_SECONDS = 1800L

    /** One bounded recovery opportunity, not an invented personal decision. */
    internal fun ensureSleepHandoff(motive: JSONObject, now: Instant): Boolean {
        if (!CharacterMotiveState.isActive(motive) || motive.optBoolean("sleepRecoveryDeclined")) return false
        val outcomes = motive.optJSONArray("outcomes")
        if (motive.optString("nextStep").isBlank() && (outcomes?.length() ?: 0) == 0) return false
        val pending = CharacterMotiveReview.from(motive)
        if (pending != null && !pending.fallback) return false
        val last = outcomes?.let { it.optJSONObject(it.length() - 1) }
        val key = last?.optString("id").orEmpty().ifBlank { motive.optString("createdAt") }
        val evidenceAt = runCatching {
            Instant.parse(last?.optString("at").orEmpty().ifBlank { motive.optString("createdAt") })
        }.getOrNull() ?: return false
        if (key.isBlank() || key == motive.optString("sleepHandoffKey") ||
            evidenceAt.isAfter(now) || evidenceAt.isBefore(now.minusSeconds(1800))) return false
        motive.put("sleepHandoffKey", key).put("sleepReviewAt", now.plusSeconds(150).toString())
        return true
    }

    internal fun clearAttention(motive: JSONObject) {
        listOf("reviewEverySeconds", "reviewUntil", "attentionReviewAt").forEach { motive.remove(it) }
    }

    internal fun attentionInterval(motive: JSONObject): Long? =
        motive.optLong("reviewEverySeconds").takeIf { it in setOf(60L, 150L, 300L) }

    internal fun attentionUntil(motive: JSONObject): Instant? =
        runCatching { Instant.parse(motive.optString("reviewUntil")) }.getOrNull()

    /** No urgency is inferred from the wording or priority of the goal.
     * The same model explicitly chooses a bounded, renewable attention lease. */
    private fun applyAttention(target: JSONObject, proposal: JSONObject, now: Instant): Boolean {
        if (!proposal.has("reviewEverySeconds")) return false
        val raw = proposal.opt("reviewEverySeconds") as? Number ?: return false
        val seconds = raw.toLong()
        if (raw.toDouble() != seconds.toDouble() || seconds !in setOf(0L, 60L, 150L, 300L)) return false
        if (seconds == 0L) {
            val changed = attentionInterval(target) != null || !target.optBoolean("sleepRecoveryDeclined") ||
                target.has("sleepReviewAt")
            clearAttention(target)
            target.remove("sleepReviewAt")
            target.put("sleepRecoveryDeclined", true)
            return changed
        }
        val until = if (proposal.has("reviewUntil")) {
            runCatching { Instant.parse(proposal.optString("reviewUntil")) }.getOrNull()
                ?.takeIf { it.isAfter(now) } ?: return false
        } else now.plusSeconds(DEFAULT_ATTENTION_LEASE_SECONDS)
        val bounded = minOf(until, now.plusSeconds(MAX_ATTENTION_LEASE_SECONDS))
        val existing = runCatching { Instant.parse(target.optString("attentionReviewAt")) }.getOrNull()
        val next = if (attentionInterval(target) == seconds && existing != null && existing.isAfter(now))
            minOf(existing, now.plusSeconds(seconds)) else now.plusSeconds(seconds)
        val before = target.toString()
        target.remove("sleepRecoveryDeclined")
        target.remove("sleepReviewAt")
        target.put("reviewEverySeconds", seconds).put("reviewUntil", bounded.toString())
        if (!next.isAfter(bounded)) target.put("attentionReviewAt", next.toString())
        else target.remove("attentionReviewAt")
        return before != target.toString()
    }

    internal fun consumeAttentionDue(motive: JSONObject, at: Instant) {
        val due = runCatching { Instant.parse(motive.optString("attentionReviewAt")) }.getOrNull()
        if (due != null && !due.isAfter(at)) motive.remove("attentionReviewAt")
        val sleepDue = runCatching { Instant.parse(motive.optString("sleepReviewAt")) }.getOrNull()
        if (sleepDue != null && !sleepDue.isAfter(at)) motive.remove("sleepReviewAt")
    }

    private fun maintainAttention(motive: JSONObject, now: Instant) {
        val seconds = attentionInterval(motive) ?: return
        val until = attentionUntil(motive)
        if (until == null || !until.isAfter(now)) {
            clearAttention(motive)
            return
        }
        val old = runCatching { Instant.parse(motive.optString("attentionReviewAt")) }.getOrNull()
        if (old != null && !old.isAfter(until)) return
        val next = now.plusSeconds(seconds)
        if (!next.isAfter(until)) motive.put("attentionReviewAt", next.toString())
        else motive.remove("attentionReviewAt")
    }

    fun applyPlan(target: JSONObject, proposal: JSONObject, evidenceId: String, now: Instant) {
        var changed = false
        for (key in planFields) {
            if (!proposal.has(key)) continue
            val value = proposal.optString(key).trim()
            val clean = when (key) {
                "reviewAfter" -> value.takeIf {
                    it.isBlank() || runCatching { !Instant.parse(it).isBefore(now) }.getOrDefault(false)
                }
                "targetAt" -> value.takeIf {
                    it.isBlank() || runCatching { Instant.parse(it) }.isSuccess
                }
                "completionKind" -> value.takeIf { it in setOf("", "effect", "execution") }
                "commitmentTaskId" -> value.replace(Regex("\\s+"), "").take(120)
                // These are authored semantic conditions, not display summaries.
                // Prefix clipping can delete a trailing refusal/exception and also
                // conceal a later revision that changes only the end of a condition.
                // Keep them intact in the original store; prompt working-set budgets
                // select context without rewriting the character's actual plan.
                else -> value
            } ?: continue
            if (target.optString(key) != clean) {
                target.put(key, clean)
                if (key == "reviewAfter" && clean.isNotBlank()) target.remove("sleepReviewAt")
                changed = true
            }
        }
        if (CharacterMotiveState.isActive(target)) {
            if (applyAttention(target, proposal, now)) changed = true
        } else {
            clearAttention(target)
            target.remove("sleepReviewAt")
        }
        if (changed) {
            target.put("planEvidenceId", evidenceId.take(220))
            // Revising a next step does not silently book the old past clock
            // time again. The new plan falls back to ordinary perception unless
            // the role actually chose another future review time.
            for (key in listOf("reviewAfter", "fallbackReviewAt")) {
                val at = runCatching { Instant.parse(target.optString(key)) }.getOrNull()
                if (at != null && !at.isAfter(now)) target.remove(key)
            }
        }
    }

    /** Waiting never orders a tool call. New evidence can still change the plan. */
    fun isDue(motive: JSONObject, now: Instant = Instant.now()): Boolean {
        if (!CharacterMotiveState.isActive(motive)) return false
        val pending = CharacterMotiveReview.from(motive)
        if (pending != null && !pending.fallback && !pending.dueAt.isAfter(now) &&
            (!pending.attention || attentionUntil(motive)?.let { !now.isAfter(it) } == true))
            return true
        val time = motive.optString("reviewAfter").trim()
        if (time.isNotBlank()) {
            val parsed = runCatching { Instant.parse(time) }.getOrNull() ?: return false
            if (now.isBefore(parsed)) return false
        }
        return time.isNotBlank() || motive.optString("waitingFor").isBlank()
    }

    /**
     * A new occurrence of a standing responsibility may have the same wording.
     * Keep the old history and reject replays or duplicates of an open goal.
     * Only an explicit later authored deadline for the same task distinguishes
     * a subsequent occurrence; the clock never creates goals by itself.
     */
    fun blocksNewOccurrence(old: JSONObject, proposal: JSONObject, evidenceId: String, now: Instant): Boolean {
        if (!sameCharacterMotive(old.optString("aim"), proposal.optString("aim"))) return false
        val task = proposal.optString("commitmentTaskId").trim()
        if (task.isBlank() || old.optString("commitmentTaskId") != task) return true
        if (old.optString("status") != "achieved" || old.optString("evidenceId") == evidenceId) return true
        val closedAt = runCatching { Instant.parse(old.optString("closedAt")) }.getOrNull() ?: return true
        val priorTarget = runCatching { Instant.parse(old.optString("targetAt")) }.getOrNull() ?: return true
        val target = runCatching { Instant.parse(proposal.optString("targetAt")) }.getOrNull() ?: return true
        return now.isBefore(closedAt) || !target.isAfter(maxOf(priorTarget, closedAt, now))
    }

    /** Read-only binding lookup: active session motives explicitly serving a standing commitment. */
    fun linkedToCommitment(motives: List<JSONObject>, taskId: String): List<JSONObject> {
        val cleanId = taskId.trim()
        if (cleanId.isBlank()) return emptyList()
        return motives.filter {
            CharacterMotiveState.isActive(it) && it.optString("commitmentTaskId").trim() == cleanId
        }
    }

    /**
     * Pure read-only stagnation fact over already-recorded motive outcomes.
     * Surfaces repeated same-action attempts without achieving the goal so the
     * character can autonomously decide whether to switch strategy within
     * authorized capabilities — never forces a tool or escalation threshold.
     */
    fun repeatedTacticSummary(motive: JSONObject): String {
        if (!CharacterMotiveState.isActive(motive)) return ""
        val outcomes = motive.optJSONArray("outcomes") ?: return ""
        if (outcomes.length() < 2) return ""
        val recentActions = mutableListOf<String>()
        for (i in maxOf(0, outcomes.length() - 4) until outcomes.length()) {
            val action = outcomes.optJSONObject(i)?.optString("action")?.trim()?.lowercase().orEmpty()
            if (action.isNotBlank()) recentActions += action
        }
        val latest = recentActions.lastOrNull() ?: return ""
        val consecutiveSame = recentActions.asReversed().takeWhile { it == latest }.size
        val sameInWindow = recentActions.count { it == latest }
        val repeatedCount = maxOf(consecutiveSame, sameInWindow)
        if (repeatedCount < 2) return ""
        return "近期已以同类方式($latest)尝试${repeatedCount}次且目标仍未证实达成（可评估换更有效且已授权的办法、调整时限或重新核实，不必原地重复）"
    }

    fun brief(motive: JSONObject, now: Instant? = null): String = buildList {
        motive.optString("commitmentTaskId").trim().takeIf(String::isNotBlank)?.let { add("承接长期责任taskId=$it") }
        motive.optString("successCondition").trim().takeIf(String::isNotBlank)?.let { add("完成依据：$it") }
        motive.optString("stopCondition").trim().takeIf(String::isNotBlank)?.let { add("停止/暂缓条件：$it") }
        motive.optString("blocker").trim().takeIf(String::isNotBlank)?.let { add("本人判断的当前阻碍（可修正）：$it") }
        motive.optString("strategyIfStalled").trim().takeIf(String::isNotBlank)?.let { add("效果不佳或到达时限时的备选办法（须重新判断）：$it") }
        motive.optString("targetTimeBasis").trim().takeIf(String::isNotBlank)?.let { add("目标时间依据：$it") }
        motive.optString("nextStep").trim().takeIf(String::isNotBlank)?.let { add("拟议下一步：$it") }
        motive.optString("waitingFor").trim().takeIf(String::isNotBlank)?.let { add("正在等待：$it") }
        motive.optString("targetAt").trim().takeIf(String::isNotBlank)?.let { rawTarget ->
            val margin = now?.let { current ->
                runCatching { Instant.parse(rawTarget) }.getOrNull()?.let { target ->
                    val minutes = Duration.between(current, target).toMinutes()
                    when {
                        minutes > 0 -> "，距期望时刻还有${minutes}分钟"
                        minutes < 0 -> "，已过期望时刻${-minutes}分钟"
                        else -> "，正值期望时刻"
                    }
                }
            }.orEmpty()
            add("本人希望达成的时间：$rawTarget$margin（不是完成证明）")
        }
        motive.optString("reviewAfter").trim().takeIf(String::isNotBlank)?.let { add("重新考虑时间：$it") }
        attentionInterval(motive)?.let { seconds ->
            add("本人选择的目标感知：每${seconds}秒；本段关注计划至${motive.optString("reviewUntil")}，可续、降频或停止")
        }
        motive.optString("attentionReviewAt").trim().takeIf(String::isNotBlank)?.let { add("下一次目标感知：$it") }
        motive.optString("sleepReviewAt").trim().takeIf(String::isNotBlank)?.let { add("休眠交接补查机会：$it（执行器保底，不是本人已选定的外部动作）") }
        repeatedTacticSummary(motive).takeIf(String::isNotBlank)?.let(::add)
    }.joinToString("；")

    /** A recovery opportunity at the existing perception cadence, not an authored appointment. */
    fun ensureFollowUp(motive: JSONObject, fallbackAt: Instant, now: Instant) {
        if (!CharacterMotiveState.isActive(motive)) return
        maintainAttention(motive, now)
        val explicit = runCatching { Instant.parse(motive.optString("reviewAfter")) }.getOrNull()
        if (explicit != null && explicit.isAfter(now)) return
        val existing = runCatching { Instant.parse(motive.optString("fallbackReviewAt")) }.getOrNull()
        if (existing == null)
            motive.put("fallbackReviewAt", fallbackAt.toString())
    }

    /** No fuzzy match: explicit active ID, or an unambiguous same-event creation ref. */
    fun resolveMotiveId(motives: JSONArray?, proposedId: String, proposedRef: String,
                        evidenceId: String): String {
        val active = CharacterMotiveState.active(motives)
        val id = proposedId.trim()
        if (id.isNotBlank()) return active.firstOrNull { it.optString("id") == id }
            ?.optString("id").orEmpty()
        val ref = proposedRef.trim()
        if (ref.isBlank() || evidenceId.isBlank()) return ""
        val matches = active.filter { it.optString("creationRef") == ref &&
            it.optString("evidenceId") == evidenceId }
        return if (matches.size == 1) matches.single().optString("id") else ""
    }

    /**
     * Bind a same-turn creation reference only AFTER the role's motive was saved.
     * Explicit IDs retain their existing authority; ambiguous/foreign/old-input
     * references stay unbound rather than being guessed from aim text.
     */
    fun bindStepMotive(motives: JSONArray?, step: JSONObject, evidenceIds: Collection<String>): JSONObject {
        val bound = JSONObject(step.toString())
        if (bound.optString("motiveId").isBlank() && bound.optString("motiveRef").isNotBlank()) {
            val matches = evidenceIds.filter(String::isNotBlank).distinct().map {
                resolveMotiveId(motives, "", bound.optString("motiveRef"), it)
            }.filter(String::isNotBlank).distinct()
            matches.singleOrNull()?.let { bound.put("motiveId", it) }
        }
        // A future plan and its execution receipt must name the same owned goal.
        val id = bound.optString("motiveId")
        if (bound.optString("tool") == "plan_personal_activity" && id.isNotBlank()) {
            val args = bound.optJSONObject("args") ?: JSONObject().also { bound.put("args", it) }
            if (args.optString("motiveId").isBlank()) args.put("motiveId", id)
        }
        return bound
    }

    /** Revoked evidence cannot continue to supply a revised plan. */
    fun invalidatePlanIfSourceDeleted(motive: JSONObject, eventId: String): Boolean {
        if (motive.optString("planEvidenceId") != eventId) return false
        planFields.forEach { motive.remove(it) }
        clearAttention(motive)
        motive.remove("fallbackReviewAt")
        motive.remove("sleepReviewAt")
        motive.remove("sleepHandoffKey")
        motive.remove("sleepRecoveryDeclined")
        motive.remove("planEvidenceId")
        return true
    }
}
