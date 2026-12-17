package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * A character's subjective, revisable inner life. World facts and action results remain
 * with the authoritative stores; model prose alone never means an action succeeded.
 */
object CharacterInnerLifeStore {
    private var prefs: android.content.SharedPreferences? = null
    private var dispatchContext: Context? = null
    private val revisionState = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions: kotlinx.coroutines.flow.StateFlow<Long> = revisionState
    // Runtime-only role versions; existing aggregate flow remains for UI observers.
    private val roleRevisions = mutableMapOf<String, Long>()

    private class BatchContext(
        val characterId: String,
        var baseRevision: Long,
        var draft: JSONObject? = null,
        var dirty: Boolean = false,
        val retired: MutableMap<String, MutableList<JSONObject>> = linkedMapOf(),
        val removeArchives: MutableList<(String, JSONObject) -> Boolean> = mutableListOf(),
    )
    private val activeBatch = ThreadLocal<BatchContext?>()

    @PublishedApi @Synchronized internal fun beginBatch(characterId: String): Any? {
        if (characterId.isBlank() || activeBatch.get() != null) return null
        val ctx = BatchContext(characterId, revisionFor(characterId))
        activeBatch.set(ctx)
        return ctx
    }

    @PublishedApi @Synchronized internal fun endBatch(token: Any?) {
        val ctx = token as? BatchContext ?: return
        if (activeBatch.get() === ctx) activeBatch.remove()
        val draft = ctx.draft
        if (ctx.dirty && draft != null) {
            val combinedRemove: ((String, JSONObject) -> Boolean)? = if (ctx.removeArchives.isEmpty()) {
                null
            } else {
                val predicates = ctx.removeArchives.toList()
                val matcher: (String, JSONObject) -> Boolean = { field, entry ->
                    predicates.any { predicate -> predicate(field, entry) }
                }
                matcher
            }
            saveWithRetiredDirect(ctx.characterId, draft, combinedRemove, ctx.retired)
        }
    }

    /** Coalesce multiple same-thread inner-life mutations in a single turn into one SharedPreferences commit + schedule. */
    internal inline fun <T> withBatchCommit(characterId: String, block: () -> T): T {
        val token = beginBatch(characterId)
        return try {
            block()
        } finally {
            endBatch(token)
        }
    }

    @Synchronized internal fun revisionFor(characterId: String): Long = roleRevisions[characterId] ?: 0L

    private fun bumpRevision(characterId: String) {
        val next = revisionState.value + 1L
        roleRevisions[characterId] = next
        revisionState.value = next
    }

    @Synchronized fun initialize(context: Context) {
        dispatchContext = context.applicationContext
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences("lulu_inner_life_v1", Context.MODE_PRIVATE)
        }
    }

    /** Never mistake a same-thread, uncommitted batch draft for a receipt. */
    @Synchronized internal fun committedForShadow(role: String): JSONObject? =
        if (activeBatch.get()?.characterId == role) null else snapshot(role)

    @Synchronized fun snapshot(characterId: String): JSONObject {
        val batch = activeBatch.get()
        if (batch != null && batch.characterId == characterId && batch.draft != null &&
            batch.baseRevision == revisionFor(characterId)) {
            return runCatching { JSONObject(batch.draft.toString()) }.getOrDefault(JSONObject())
        }
        return runCatching { JSONObject(prefs?.getString(characterId, "{}") ?: "{}") }.getOrDefault(JSONObject())
    }

    @Synchronized fun clear(characterId: String) {
        val batch = activeBatch.get()
        if (batch != null && batch.characterId == characterId) {
            batch.draft = null
            batch.dirty = false
            batch.retired.clear()
            batch.removeArchives.clear()
        }
        val store = prefs ?: return
        val edit = store.edit()
        CharacterInnerHistoryArchive.clear(characterId, snapshot(characterId), edit)
        if (edit.remove(characterId).commit()) bumpRevision(characterId)
    }

    @Synchronized fun hasOlderPrivateHistory(characterId: String, limit: Int): Boolean =
        CharacterInnerHistoryArchive.hasOlder(prefs, characterId, snapshot(characterId), limit)

    @Synchronized fun historySnapshot(characterId: String, lastPerField: Int = 160): JSONObject {
        val root = snapshot(characterId)
        for (field in CharacterInnerHistoryArchive.fields())
            root.put(field, CharacterInnerHistoryArchive.tail(
                prefs, characterId, root, field, lastPerField))
        return root
    }

    /** Exact, role-owned historical decision lookup for expanded evidence cards.
     * The archived pages are never injected into the model's regular prompt. */
    @Synchronized fun decisionsForEvidence(characterId: String, evidenceId: String,
        limit: Int = 6): List<JSONObject> {
        if (characterId.isBlank() || evidenceId.isBlank()) return emptyList()
        return CharacterInnerHistoryArchive.matching(prefs, characterId,
            snapshot(characterId), "decisions", limit) {
            it.optString("causalEvidenceId") == evidenceId
        }
    }

    /** Exact lookup across the existing hot and cold thought history.
     * A thought is an impulse, never proof that its suggested action ran.
     * A repeated impulse may have several genuine stimulus IDs. */
    @Synchronized fun thoughtsForEvidence(characterId: String, evidenceId: String,
        limit: Int = 4): List<JSONObject> {
        if (characterId.isBlank() || evidenceId.isBlank()) return emptyList()
        return CharacterInnerHistoryArchive.matching(prefs, characterId,
            snapshot(characterId), "thoughts", limit) { thought ->
            thought.optString("evidenceId") == evidenceId ||
                (0 until (thought.optJSONArray("stimuli")?.length() ?: 0)).any { index ->
                    thought.optJSONArray("stimuli")?.optString(index) == evidenceId
                }
        }
    }

    /**
     * Explicitly withdraw ONE character's subjective interpretation of ONE
     * person. The original conversation, verified encounters, relationship
     * agreements, and all other bonds remain intact. A matched current source
     * prevents a stale dialog from wiping a newer interpretation.
     *
     * This is not deleting the person's actions or retroactively rewriting
     * what was said: only the model-created opinion (including its cached
     * subjective encounter summaries) is withdrawn.
     */
    @Synchronized fun forgetRelationshipImpression(
        characterId: String,
        towardId: String,
        expectedEvidenceId: String,
        expectedInterpretation: String,
    ): Boolean {
        if (characterId.isBlank() || towardId.isBlank() || prefs == null) return false
        val raw = prefs?.getString(characterId, null) ?: return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val bonds = root.optJSONObject("bonds") ?: return false
        val current = bonds.optJSONObject(towardId) ?: return false
        if (current.optString("evidenceId") != expectedEvidenceId ||
            current.optString("interpretation") != expectedInterpretation) return false
        bonds.remove(towardId)
        save(characterId, root)
        return true
    }

    /** Target one thought only: do not erase unrelated motives, commitments,
     * messages or the source observation that prompted it. */
    /**
     * A user may delete a raw "presence" timeline event while retaining its
     * originating chat bubble. Remove only the private projections authored in
     * that SAME moment, not all later reflections on the same message.
     * Includes the cold archive; filtering a UI card alone would leave recall dirty.
     */
    @Synchronized fun forgetPresenceMomentProjections(
        characterId: String, evidenceId: String, at: Instant,
    ): Boolean {
        if (characterId.isBlank() || evidenceId.isBlank() || prefs == null) return false
        val root = snapshot(characterId)
        fun matches(field: String, entry: JSONObject): Boolean {
            if (field !in setOf("causalTransitions", "innerVoices", "thoughts")) return false
            if (entry.optString("evidenceId") != evidenceId) return false
            val stamped = when (field) {
                "innerVoices" -> entry.optString("occurredAt")
                else -> entry.optString("at")
            }
            val recordedAt = runCatching { Instant.parse(stamped) }.getOrNull() ?: return false
            val gap = kotlin.math.abs(Duration.between(recordedAt, at).toMillis())
            return gap <= 30_000L
        }
        var changed = false
        listOf("causalTransitions", "innerVoices", "thoughts").forEach { field ->
            val rows = root.optJSONArray(field) ?: return@forEach
            val remaining = JSONArray()
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                if (matches(field, item)) changed = true else remaining.put(item)
            }
            if (changed) root.put(field, remaining)
        }
        val archive = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root, ::matches)
        if (!changed && !archive) return false
        save(characterId, root, ::matches)
        return true
    }

    @Synchronized fun forgetExactThought(characterId: String, thought: String): Boolean {
        val target = thought.trim()
        if (target.isBlank() || prefs == null) return false
        val root = snapshot(characterId)
        val old = root.optJSONArray("thoughts") ?: JSONArray()
        val retained = JSONArray()
        var removed = false
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("thought").trim() == target) removed = true
            else retained.put(item)
        }
        val archived = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root) { field, item ->
            field == "thoughts" && item.optString("thought").trim() == target
        }
        if (removed || archived) {
            root.put("thoughts", retained)
            save(characterId, root) { field, item ->
                field == "thoughts" && item.optString("thought").trim() == target
            }
        }
        return removed || archived
    }

    @Synchronized fun forgetPrivateEmotion(characterId: String, startedAt: String, feeling: String): Boolean {
        if (prefs == null || startedAt.isBlank()) return false
        val root = snapshot(characterId)
        var changed = false
        val history = root.optJSONArray("emotionHistory") ?: JSONArray()
        val kept = JSONArray()
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            if (item.optString("startedAt") == startedAt && item.optString("feeling") == feeling) {
                changed = true
            } else kept.put(item)
        }
        if (changed) root.put("emotionHistory", kept)
        val current = root.optJSONObject("emotion")
        if (current?.optString("startedAt") == startedAt && current.optString("feeling") == feeling) {
            root.remove("emotion")
            changed = true
        }
        val archived = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root) { field, item ->
            field == "emotionHistory" && item.optString("startedAt") == startedAt &&
                item.optString("feeling") == feeling
        }
        if (changed || archived) save(characterId, root) { field, item ->
            field == "emotionHistory" && item.optString("startedAt") == startedAt &&
                item.optString("feeling") == feeling
        }
        return changed || archived
    }

    @Synchronized fun forgetClosedConcern(characterId: String, id: String): Boolean =
        deletePrivateArrayItem(characterId, "closedConcerns", id)

    @Synchronized fun deletePrivateMotive(characterId: String, id: String): Boolean =
        deletePrivateArrayItem(characterId, "motives", id)

    @Synchronized fun deletePrivateConcern(characterId: String, id: String): Boolean =
        deletePrivateArrayItem(characterId, "openConcerns", id)

    private fun deletePrivateArrayItem(characterId: String, key: String, id: String): Boolean {
        if (id.isBlank() || prefs == null) return false
        val root = snapshot(characterId)
        val old = root.optJSONArray(key) ?: JSONArray()
        val retained = JSONArray()
        var removed = false
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("id") == id) removed = true else retained.put(item)
        }
        val archived = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root) { field, item ->
            field == key && item.optString("id") == id
        }
        if (removed || archived) {
            root.put(key, retained)
            save(characterId, root) { field, item -> field == key && item.optString("id") == id }
        }
        return removed || archived
    }

    /**
     * A later, explicit USER reconciliation is a new fact, not an apology receipt.
     * Retire only active, user-directed repair concerns and matching repair motives;
     * keep the original dispute, independent wishes and self-corrections intact.
     * Calling twice for the same source evidence must be idempotent.
     */
    @Synchronized fun observeExplicitRepairSettlement(
        characterId: String, userEvidenceId: String, userText: String,
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || userEvidenceId.isBlank() ||
            !RelationshipRepairContinuity.userExplicitlySettled(userText)) return
        val root = snapshot(characterId)
        val open = root.optJSONArray("openConcerns") ?: JSONArray()
        val kept = JSONArray()
        val closed = root.optJSONArray("closedConcerns") ?: JSONArray()
        var changed = false
        for (i in 0 until open.length()) {
            val concern = open.optJSONObject(i) ?: continue
            val shouldClose = RelationshipRepairContinuity.isRepairConcern(
                concern.optString("focus")) &&
                RelationshipRepairContinuity.eligiblePriorState(
                    concern.optString("createdAt"), concern.optString("updatedAt"), now)
            if (!shouldClose) {
                kept.put(concern)
                continue
            }
            val alreadyClosed = (0 until closed.length()).any {
                closed.optJSONObject(it)?.optString("id") == concern.optString("id")
            }
            if (!alreadyClosed) {
                closed.put(JSONObject(concern.toString())
                    .put("closedAs", "settled")
                    .put("closedAt", now.toString())
                    .put("closureEvidenceId", userEvidenceId)
                    .put("resolution", "用户明确反馈本次争执已说开；保留经历与反思，不再以未和好为由追着道歉"))
            }
            changed = true
        }
        if (changed) {
            root.put("openConcerns", kept)
            root.put("closedConcerns", JSONArray().apply {
                for (i in 0 until closed.length()) put(closed.opt(i))
            })
        }
        val motives = root.optJSONArray("motives") ?: JSONArray()
        for (i in 0 until motives.length()) {
            val motive = motives.optJSONObject(i) ?: continue
            if (!CharacterMotiveState.isActive(motive) &&
                motive.optString("status") != "paused") continue
            if (!RelationshipRepairContinuity.isRepairGoal(motive.optString("aim")) ||
                !RelationshipRepairContinuity.eligiblePriorState(
                    motive.optString("createdAt"), motive.optString("updatedAt"), now)) continue
            motive.put("status", "achieved")
                .put("closedAt", now.toString())
                .put("closedBecause", "用户明确反馈关系争执已说开；后续以实际相处体现")
                .put("closureEvidenceId", userEvidenceId)
                .remove("waitingFor")
            changed = true
        }
        if (changed) save(characterId, root)
    }

    @Synchronized fun clearSubjectiveThoughts(characterId: String) {
        if (prefs == null) return
        val root = snapshot(characterId)
        listOf("thoughts", "emotion", "emotionHistory", "openConcerns", "decisions")
            .forEach(root::remove)
        save(characterId, root) { field, _ ->
            field in setOf("thoughts", "emotionHistory", "decisions")
        }
    }

    @Synchronized internal fun characterIds(): Set<String> =
        prefs?.all?.keys.orEmpty().filterNot(CharacterInnerHistoryArchive::isArchiveKey).toSet()

    @Synchronized internal fun restoreMotiveFollowUps(role: String, now: Instant = Instant.now()) {
        val root = snapshot(role)
        val before = root.toString()
        val next = nextMotiveReviewAt(role, root, now)
        CharacterMotiveState.active(root.optJSONArray("motives")).forEach {
            CharacterMotiveProgress.ensureFollowUp(it, next, now)
        }
        if (root.toString() != before) save(role, root)
    }

    @Synchronized internal fun ensureMotiveSleepHandoff(role: String, now: Instant) {
        val root = snapshot(role)
        var changed = false
        CharacterMotiveState.active(root.optJSONArray("motives")).forEach {
            if (CharacterMotiveProgress.ensureSleepHandoff(it, now)) changed = true
        }
        if (changed) save(role, root)
    }

    @Synchronized internal fun claimMotiveReview(role: String, id: String, token: String,
        now: Instant = Instant.now(), coalesceDue: Boolean = true): Boolean {
        val root = snapshot(role)
        val entries = root.optJSONArray("motives") ?: return false
        val motive = (0 until entries.length()).mapNotNull(entries::optJSONObject)
            .firstOrNull { it.optString("id") == id } ?: return false
        val plan = CharacterMotiveReview.from(motive) ?: return false
        if (plan.token != token || now.isBefore(plan.dueAt)) return false
        // One appraisal sees all currently due goals, not one paid call per goal.
        (0 until entries.length()).mapNotNull(entries::optJSONObject).forEach { item ->
            val pending = CharacterMotiveReview.from(item) ?: return@forEach
            if (pending.id == id || (coalesceDue && !pending.dueAt.isAfter(now))) {
                if (!pending.fallback) item.put("reviewedPlan", pending.token)
                item.put("reviewedAt", now.toString()).remove("fallbackReviewAt")
                CharacterMotiveProgress.consumeAttentionDue(item, now)
                CharacterMotiveProgress.ensureFollowUp(item, nextMotiveReviewAt(role, root, now), now)
            }
        }
        save(role, root)
        return true
    }

    /** Claim only the exact plan versions supplied to this perception. One
     * snapshot, one archive pass, one durable write, one wake reschedule. */
    @Synchronized internal fun claimMotiveReviews(
        role: String, reviews: List<CharacterMotiveReview>, now: Instant = Instant.now(),
    ) {
        if (reviews.isEmpty() || prefs == null) return
        val root = snapshot(role)
        if (applyMotiveReviews(role, root, reviews, now)) save(role, root)
    }

    private fun applyMotiveReviews(role: String, root: JSONObject,
        reviews: List<CharacterMotiveReview>, now: Instant): Boolean {
        if (reviews.isEmpty()) return false
        val entries = root.optJSONArray("motives") ?: return false
        val expected = reviews.map { it.id to it.token }.toSet()
        var changed = false
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i) ?: continue
            val pending = CharacterMotiveReview.from(item) ?: continue
            if ((pending.id to pending.token) !in expected || pending.dueAt.isAfter(now)) continue
            if (!pending.fallback) item.put("reviewedPlan", pending.token)
            item.put("reviewedAt", now.toString()).remove("fallbackReviewAt")
            CharacterMotiveProgress.consumeAttentionDue(item, now)
            CharacterMotiveProgress.ensureFollowUp(item, nextMotiveReviewAt(role, root, now), now)
            changed = true
        }
        return changed
    }

    /**
     * A delayed worker cannot imply that the role actually reconsidered a goal.
     * Remember only the skipped alarm fingerprint; keep the goal open and
     * revisit it during the already configured ordinary perception cadence.
     * A later model-authored plan has a new fingerprint and is eligible again.
     */
    @Synchronized internal fun deferStaleMotiveReview(
        role: String, id: String, token: String, now: Instant = Instant.now(),
    ): Boolean {
        val root = snapshot(role)
        val entries = root.optJSONArray("motives") ?: return false
        val motive = (0 until entries.length()).mapNotNull(entries::optJSONObject)
            .firstOrNull { it.optString("id") == id } ?: return false
        val plan = CharacterMotiveReview.from(motive) ?: return false
        if (plan.token != token || now.isBefore(plan.dueAt)) return false
        if (!plan.fallback) motive.put("skippedReviewPlan", plan.token)
        if (plan.attention) CharacterMotiveProgress.clearAttention(motive)
        if (plan.sleepRecovery) motive.remove("sleepReviewAt")
        motive.remove("fallbackReviewAt")
        CharacterMotiveProgress.ensureFollowUp(motive, nextMotiveReviewAt(role, root, now), now)
        save(role, root)
        return true
    }

    // Keep the original trailing-lambda contract: many existing callers use
    // save(role, state) { field, entry -> ... } for archive withdrawal.
    private fun save(id: String, state: JSONObject,
        removeArchive: ((String, JSONObject) -> Boolean)? = null) {
        saveWithRetired(id, state, removeArchive, emptyMap())
    }

    private fun saveWithRetired(id: String, state: JSONObject,
        removeArchive: ((String, JSONObject) -> Boolean)?,
        retiredHistory: Map<String, List<JSONObject>>) {
        val batch = activeBatch.get()
        if (batch != null && batch.characterId == id && batch.baseRevision == revisionFor(id)) {
            batch.draft = state
            batch.dirty = true
            removeArchive?.let { batch.removeArchives += it }
            retiredHistory.forEach { (field, rows) ->
                if (rows.isNotEmpty()) batch.retired.getOrPut(field) { mutableListOf() }.addAll(rows)
            }
            return
        }
        saveWithRetiredDirect(id, state, removeArchive, retiredHistory)
    }

    private fun saveWithRetiredDirect(id: String, state: JSONObject,
        removeArchive: ((String, JSONObject) -> Boolean)?,
        retiredHistory: Map<String, List<JSONObject>>) {
        val store = prefs ?: error("内在生活状态尚未初始化")
        val edit = store.edit()
        CharacterInnerHistoryArchive.prepare(store, id, state, edit, removeArchive, retiredHistory)
        check(edit.putString(id, state.toString()).commit()) {
            "内在生活状态尚未初始化或保存失败"
        }
        bumpRevision(id)
        dispatchContext?.let { context ->
            runCatching { CharacterMotiveReviewScheduler.schedule(context, id, state) }
        }
    }

    /** Coalesce recovery with this person's existing wake cadence, never one loop per wish. */
    private fun nextMotiveReviewAt(role: String, state: JSONObject, now: Instant): Instant {
        // @LOCKED-LOGIC [L-10] Fallback is coalesced with the ordinary clock, not a new loop.
        val ordinary = PerceptionWakePlanStore.plans.value[role]?.dueAt
            ?.takeIf { it.isAfter(now) }
            ?: now.plusSeconds(CharacterSceneCadence.PRIVATE_ONLINE_PULSE_SECONDS.toLong())
        val shared = CharacterMotiveState.active(state.optJSONArray("motives")).mapNotNull {
            runCatching { Instant.parse(it.optString("fallbackReviewAt")) }.getOrNull()
                ?.takeIf { at -> at.isAfter(now) }
        }.minOrNull()
        return listOfNotNull(ordinary, shared).minOrNull()!!
    }

    @Synchronized internal fun beginActivityExpectation(characterId: String, receiptId: String,
        tool: String, proposal: JSONObject?, now: Instant = Instant.now()) {
        if (prefs == null) return
        val root = snapshot(characterId)
        val next = CharacterActivityExpectation.begin(root.optJSONArray("activityExpectations"),
            receiptId, tool, proposal, now) ?: return
        root.put("activityExpectations", next)
        save(characterId, root)
    }

    @Synchronized internal fun resolveActivityExpectation(characterId: String, receiptId: String,
        evidenceId: String, success: Boolean, result: String, now: Instant = Instant.now()) {
        if (prefs == null || SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId)).isEmpty()) return
        val root = snapshot(characterId)
        if (CharacterActivityExpectation.resolve(root.optJSONArray("activityExpectations"), receiptId,
                evidenceId, success, result, now)) save(characterId, root)
    }

    @Synchronized internal fun beginSocialExpectation(characterId: String, anchorEvidenceId: String,
        channel: String, proposal: JSONObject?, now: Instant = Instant.now()) {
        if (prefs == null || anchorEvidenceId.isBlank() || proposal == null) return
        val root = snapshot(characterId)
        val next = CharacterActivityExpectation.beginSocial(
            root.optJSONArray("activityExpectations"), anchorEvidenceId, channel, proposal, now) ?: return
        root.put("activityExpectations", next)
        save(characterId, root)
    }

    @Synchronized internal fun resolveSocialExpectation(characterId: String, userEvidenceId: String,
        replyExcerpt: String, now: Instant = Instant.now()) {
        if (prefs == null || userEvidenceId.isBlank() || replyExcerpt.isBlank()) return
        val live = SharedExperienceTimeline.eventsByIds(characterId, listOf(userEvidenceId))
            .firstOrNull { it.evidenceKind == EventEvidenceKind.UserStatement } ?: return
        val root = snapshot(characterId)
        if (CharacterActivityExpectation.resolveSocialResponse(
                root.optJSONArray("activityExpectations"), live.id, replyExcerpt, now)) {
            save(characterId, root)
        }
    }

    /** Resolve the incoming response and register this turn's new social
     * expectation in order, using one snapshot and one durable write. */
    @Synchronized internal fun updateTurnSocialExpectations(characterId: String, evidenceId: String,
        anchorEvidenceId: String, channel: String, proposal: JSONObject?, now: Instant) {
        if (prefs == null || characterId.isBlank()) return
        val root = snapshot(characterId)
        var changed = false
        if ((root.optJSONArray("activityExpectations")?.length() ?: 0) > 0 && evidenceId.isNotBlank()) {
            val live = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
                .firstOrNull { it.evidenceKind == EventEvidenceKind.UserStatement }
            val excerpt = live?.content?.take(300).orEmpty()
            if (live != null && excerpt.isNotBlank() && CharacterActivityExpectation.resolveSocialResponse(
                    root.optJSONArray("activityExpectations"), live.id, excerpt, now)) changed = true
        }
        if (proposal != null && anchorEvidenceId.isNotBlank()) {
            CharacterActivityExpectation.beginSocial(root.optJSONArray("activityExpectations"),
                anchorEvidenceId, channel, proposal, now)?.let {
                root.put("activityExpectations", it)
                changed = true
            }
        }
        if (changed) save(characterId, root)
    }

    /** Legacy relational initiatives enter the one canonical motive collection. */
    @Synchronized fun integrateRelationalGoal(
        characterId: String, proposal: JSONObject, originId: String,
        persona: String, action: String = "silent", success: Boolean = false,
        verifiedReceiptId: String = "", summary: String = "",
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank()) return
        val root = snapshot(characterId)
        val before = root.optJSONArray("motives")
        val after = CharacterGoalConvergence.applyRelationship(
            before, proposal, originId, persona, action, success, verifiedReceiptId, summary, now)
        if (after.toString() != (before ?: JSONArray()).toString()) {
            root.put("motives", after)
            CharacterMotiveState.active(after).forEach {
                CharacterMotiveProgress.ensureFollowUp(it, nextMotiveReviewAt(characterId, root, now), now)
            }
            save(characterId, root)
        }
    }

    /** The user may stop a pending thought without erasing the role's other life threads. */
    @Synchronized fun stopMotive(characterId: String, motiveId: String) {
        if (prefs == null || motiveId.isBlank()) return
        val root = snapshot(characterId)
        val motives = root.optJSONArray("motives") ?: return
        val remaining = JSONArray()
        var removed = false
        for (i in 0 until motives.length()) {
            val item = motives.optJSONObject(i) ?: continue
            if (item.optString("id") == motiveId) removed = true else remaining.put(item)
        }
        if (removed) {
            root.put("motives", remaining)
            save(characterId, root)
        }
    }

    /**
     * A one-time aftercare decision is appropriate only after a recent intense feeling.
     * Silence is still a valid choice; this does not require a diary, post or apology.
     */
    fun needsPostOnlineReflection(characterId: String, now: Instant = Instant.now()): Boolean {
        val root = snapshot(characterId)
        // A just-changed inner concern can warrant one optional follow-through
        // after going offline, without equating it with a proven user crisis.
        if (CharacterOpenConcernRuntime.meritsOneFollowThrough(
                root.optJSONArray("openConcerns"), now)) return true
        val emotion = root.optJSONObject("emotion")
        if (emotion != null) {
            val at = runCatching { Instant.parse(emotion.optString("startedAt")) }.getOrNull()
            val recent = at != null && !at.isAfter(now) &&
                Duration.between(at, now).toMinutes() in 0..60
            val intense = emotion.optInt("strength", 2) >= 3 ||
                Regex("后悔|愧疚|自责|难过|委屈|心疼|吵架|伤心|生气|懊悔")
                    .containsMatchIn(emotion.optString("feeling"))
            if (recent && intense) return true
        }
        val afterglow = CharacterLifeStore.state(characterId).optJSONObject("afterglow") ?: return false
        val started = runCatching { Instant.parse(afterglow.optString("startedAt")) }.getOrNull() ?: return false
        return !started.isAfter(now) && Duration.between(started, now).toMinutes() in 0..60 &&
            Regex("后悔|愧疚|自责|难过|委屈|心疼|吵架|伤心|生气|懊悔")
                .containsMatchIn(afterglow.optString("feeling"))
    }

    /** A revision invalidates active projections, but the old thought/choice
     * remains read-only historical evidence. Actual withdrawal removes both
     * active and cold records. Never let edited wording revive an old choice. */
    fun invalidateEvidence(eventId: String,
        preserveHistoricalChoices: Boolean = false) {
        if (eventId.isBlank()) return
        PerceptionStimulusLedger.invalidate(eventId)
        CharacterCuriosityRuntime.invalidateEvidence(eventId)
        WorldLifeEpisodeStore.invalidateEvidence(eventId)
        CharacterRelationalInitiative.invalidateEvidence(eventId)
        CharacterLifeFollowThroughStore.invalidateEvidence(eventId)
        DigitalWorldResidentEpisodeStore.invalidateEvidence(eventId)
        // Cross-store invalidation must never run while holding the inner-life monitor:
        // relational initiative can acquire its own monitor before initializing inner life.
        val currentContext = synchronized(this) { dispatchContext }
        currentContext?.let { CharacterSelfActivityRuntime.invalidateEvidence(it, eventId) }
        synchronized(this) {
            val ids = characterIds()
            fun backedBy(value: String): Boolean =
                value == eventId || value.contains(":$eventId:")
            ids.forEach { characterId ->
                val root = snapshot(characterId)
                var changed = false
                val retired = mutableMapOf<String, MutableList<JSONObject>>()
                val oldSeen = root.optJSONArray("seen") ?: JSONArray()
                val seen = JSONArray()
                for (i in 0 until oldSeen.length()) {
                    val key = oldSeen.optString(i)
                    if (backedBy(key.substringBeforeLast(":"))) changed = true else seen.put(key)
                }
                root.put("seen", seen)
                listOf("emotion").forEach { key ->
                    val record = root.optJSONObject(key)
                    if (record != null && backedBy(record.optString("evidenceId"))) {
                        root.remove(key); changed = true
                    }
                }
                // A deleted event must not survive as an earlier emotional influence.
                root.optJSONArray("emotionHistory")?.let { history ->
                    val retained = JSONArray()
                    for (i in 0 until history.length()) {
                        val entry = history.optJSONObject(i) ?: continue
                        if (backedBy(entry.optString("evidenceId"))) changed = true
                        else retained.put(entry)
                    }
                    root.put("emotionHistory", retained)
                }
                listOf("activityExpectations", "motives", "corrections", "voice", "innerVoices", "thoughts", "causalTransitions", "groundingEvents", "openConcerns", "closedConcerns", "expressiveDeliveries", "decisions").forEach { key ->
                    val values = root.optJSONArray(key) ?: return@forEach
                    val next = JSONArray()
                    for (i in 0 until values.length()) {
                        val entry = values.optJSONObject(i) ?: continue
                        val linked = backedBy(entry.optString("evidenceId")) ||
                            (key == "activityExpectations" && backedBy(entry.optString("id"))) ||
                            (key in setOf("openConcerns", "closedConcerns") &&
                                CharacterOpenConcernRuntime.dependsOnEvidence(entry, eventId)) ||
                            (key in setOf("voice", "expressiveDeliveries") && backedBy(entry.optString("id"))) ||
                            (key == "decisions" && (backedBy(entry.optString("causalEvidenceId")) ||
                                backedBy(entry.optString("signature")) || backedBy(entry.optString("id")))) ||
                            (key == "thoughts" && (0 until (entry.optJSONArray("stimuli")?.length() ?: 0))
                                .any { stimulus -> entry.optJSONArray("stimuli")?.optString(stimulus) == eventId })
                        if (linked) {
                            changed = true
                            if (preserveHistoricalChoices && key in setOf("thoughts", "decisions"))
                                retired.getOrPut(key) { mutableListOf() }.add(JSONObject(entry.toString()))
                        } else {
                            if (key == "motives") {
                                if (CharacterMotiveProgress.invalidatePlanIfSourceDeleted(entry, eventId)) changed = true
                                if (CharacterMotiveDrive.invalidate(entry, eventId)) changed = true
                                if (entry.optString("closureEvidenceId") == eventId) {
                                    if (entry.optString("status") == "achieved") entry.put("status", "active")
                                    entry.remove("closureEvidenceId")
                                    entry.remove("closedAt")
                                    entry.remove("closedBecause")
                                    changed = true
                                }
                            }
                            next.put(entry)
                        }
                    }
                    root.put(key, next)
                }
                val bonds = root.optJSONObject("bonds")
                if (bonds != null) {
                    bonds.keys().asSequence().toList().forEach { target ->
                        val opinion = bonds.optJSONObject(target) ?: return@forEach
                        val history = opinion.optJSONArray("encounters") ?: JSONArray()
                        val retained = JSONArray()
                        for (i in 0 until history.length()) {
                            val encounter = history.optJSONObject(i) ?: continue
                            if (backedBy(encounter.optString("source"))) changed = true
                            else retained.put(encounter)
                        }
                        if (retained.length() == 0 && backedBy(opinion.optString("evidenceId"))) {
                            bonds.remove(target); changed = true
                        } else if (retained.length() > 0 && retained.length() != history.length()) {
                            val last = retained.optJSONObject(retained.length() - 1)
                            val previous = retained.optJSONObject(retained.length() - 2)
                            // The old priorThought field must not keep quoting a
                            // retracted encounter after source deletion. Rebuild
                            // both current and prior subjective impressions from
                            // the same surviving evidence, without inventing history.
                            opinion.put("encounters", retained)
                                .put("interpretation", last?.optString("thought"))
                                .put("reason", last?.optString("because"))
                                .put("priorThought", previous?.optString("thought").orEmpty())
                                .put("evidenceId", last?.optString("source"))
                                .put("trends", relationTrends(retained))
                            changed = true
                        }
                    }
                }
                val interactions = root.optJSONObject("interactions")
                if (interactions != null) {
                    interactions.keys().asSequence().toList().forEach { key ->
                        val state = interactions.optJSONObject(key) ?: return@forEach
                        val history = state.optJSONArray("history") ?: JSONArray()
                        val retained = JSONArray()
                        for (i in 0 until history.length()) {
                            val item = history.optJSONObject(i) ?: continue
                            if (backedBy(item.optString("source"))) changed = true
                            else retained.put(item)
                        }
                        if (retained.length() == 0 && history.length() > 0) {
                            interactions.remove(key)
                            changed = true
                        } else if (retained.length() != history.length()) {
                            val last = retained.optJSONObject(retained.length() - 1)
                            val rebuilt = JSONObject()
                                .put("history", retained)
                                .put("lastMeaning", last?.optString("meaning").orEmpty())
                                .put("lastAim", last?.optString("responseAim").orEmpty())
                                .put("lastCommonGroundUpdate", last?.optString("commonGroundUpdate").orEmpty())
                                .put("lastMove", last?.optString("interactionMove").orEmpty())
                                .put("evidenceId", last?.optString("source").orEmpty())
                                .put("updatedAt", last?.optString("at").orEmpty())
                            var restoredUncertainty = ""
                            for (i in retained.length() - 1 downTo 0) {
                                val item = retained.optJSONObject(i) ?: continue
                                if (item.has("uncertainty")) {
                                    restoredUncertainty = item.optString("uncertainty")
                                    break
                                }
                            }
                            rebuilt.put("uncertainty", restoredUncertainty)
                            interactions.put(key, rebuilt)
                            changed = true
                        }
                    }
                }
                val removeArchive: (String, JSONObject) -> Boolean = { field, entry ->
                    if (preserveHistoricalChoices && field in setOf("thoughts", "decisions")) false
                    else backedBy(entry.optString("evidenceId")) ||
                        backedBy(entry.optString("closureEvidenceId")) ||
                        (field == "decisions" && (
                            backedBy(entry.optString("causalEvidenceId")) ||
                            backedBy(entry.optString("signature")) ||
                            backedBy(entry.optString("id")))) ||
                        (field == "thoughts" && (0 until (entry.optJSONArray("stimuli")?.length() ?: 0))
                            .any { stimulus -> entry.optJSONArray("stimuli")?.optString(stimulus) == eventId })
                }
                if (changed || CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root, removeArchive))
                    saveWithRetired(characterId, root, removeArchive, retired)
            }
        }
    }

    /**
     * Existing afterglow already records truthful subjective reactions.
     * Feed it into continuous emotion as well, without paying for another LLM call or
     * assuming something actually happened just because the role imagined it.
     */
    internal fun withAfterglow(
        proposal: JSONObject?, afterglow: JSONObject?, witnessedInput: String,
    ): JSONObject? {
        if (proposal?.optJSONObject("emotion") != null) return proposal
        val feeling = afterglow?.optString("feeling")?.trim().orEmpty()
        if (feeling.isBlank() || witnessedInput.isBlank()) return proposal
        val merged = proposal?.let { JSONObject(it.toString()) } ?: JSONObject()
        val hours = afterglow?.optInt("holdHours", 2) ?: 2
        merged.put("emotion", JSONObject().put("feeling", feeling.take(120))
            .put("impulse", afterglow?.optString("impulse").orEmpty().take(150))
            .put("cause", witnessedInput.take(180))
            .put("halfLifeMinutes", (hours * 30).coerceIn(30, 1440)))
        return merged
    }

    /**
     * An observation must have a real event ID and source text.
     * Duplicate evidence does not repeatedly elevate feelings or relationships.
     */
    @Synchronized fun observe(
        characterId: String,
        evidenceId: String,
        evidenceText: String,
        proposal: JSONObject?,
        allowedSocialIds: Set<String> = emptySet(),
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || evidenceId.isBlank() ||
            evidenceText.isBlank() || proposal == null) return
        val root = snapshot(characterId)
        // The exact version observed is provenance, not an interpretation of
        // what the person meant. Legacy/synthetic sources remain unverified.
        val observedRevision = SharedExperienceTimeline.eventsByIds(
            characterId, listOf(evidenceId)).firstOrNull()?.revision ?: 0L
        val userJustConfirmedSettlement = SharedExperienceTimeline.eventsByIds(
            characterId, listOf(evidenceId)).any {
                it.evidenceKind == EventEvidenceKind.UserStatement &&
                    RelationshipRepairContinuity.userExplicitlySettled(it.content)
            }
        val evidenceKey = evidenceId + ":" + evidenceText.hashCode()
        val seen = root.optJSONArray("seen") ?: JSONArray()
        if ((0 until seen.length()).any { seen.optString(it) == evidenceKey }) return
        root.put("seen", JSONArray().apply {
            for (i in maxOf(0, seen.length() - 39) until seen.length()) put(seen.optString(i))
            put(evidenceKey)
        })
        proposal.optJSONObject("emotion")?.let { emotion ->
            val previous = root.optJSONObject("emotion")
            fun authoredReaction(source: JSONObject, onset: String): JSONObject? {
                val feeling = source.optString("feeling").trim().take(120)
                val cause = source.optString("cause").trim().take(180)
                if (feeling.isBlank() || cause.isBlank()) return null
                return JSONObject().put("feeling", feeling)
                    .put("cause", cause)
                    .put("otherFeeling", source.optString("otherFeeling").trim().take(100))
                    .put("impulse", source.optString("impulse").trim().take(150))
                    .put("restraint", source.optString("restraint").trim().take(150))
                    .put("physicalCue", source.optString("physicalCue").trim().take(120))
                    .put("outwardCue", source.optString("outwardCue").trim().take(120))
                    .put("strength", source.optInt("strength", 2).coerceIn(1, 4))
                    .apply {
                        for (axis in listOf("valence", "arousal")) {
                            if (!source.has(axis) || source.isNull(axis)) continue
                            val value = source.optDouble(axis, Double.NaN)
                            if (value.isFinite()) put(axis, value.coerceIn(-1.0, 1.0))
                        }
                    }
                    .put("startedAt", onset)
                    .put("halfLifeMinutes", source.optInt("halfLifeMinutes", 180).coerceIn(30, 1440))
                    .put("evidenceId", evidenceId)
            }
            val onset = if (previous?.optString("evidenceId") == evidenceId)
                previous.optString("startedAt", now.toString()) else now.toString()
            authoredReaction(emotion, onset)?.let { entry ->
                // Preserve the primary field for existing voice, memory, and UI
                // consumers. Independently authored concurrent reactions use
                // the original history, not a second emotion database.
                val history = root.optJSONArray("emotionHistory") ?: JSONArray()
                val nextHistory = JSONArray()
                for (i in 0 until history.length()) {
                    nextHistory.put(history.opt(i))
                }
                if (previous != null && previous.optString("evidenceId") != evidenceId) {
                    nextHistory.put(previous)
                }
                val seenFeelings = mutableSetOf(entry.optString("feeling").trim())
                val concurrent = emotion.optJSONArray("coexisting")
                if (concurrent != null) {
                    for (i in 0 until minOf(concurrent.length(), 2)) {
                        val source = concurrent.optJSONObject(i) ?: continue
                        val extra = authoredReaction(source, onset) ?: continue
                        if (!seenFeelings.add(extra.optString("feeling"))) continue
                        // Only exact same-event reactions are deduped. Same
                        // feeling from a different real event remains independent.
                        val duplicate = (0 until nextHistory.length()).any { index ->
                            val old = nextHistory.optJSONObject(index)
                            old != null && old.optString("evidenceId") == evidenceId &&
                                old.optString("feeling") == extra.optString("feeling")
                        }
                        if (!duplicate) nextHistory.put(extra.put("coexisting", true))
                    }
                }
                root.put("emotionHistory", nextHistory)
                root.put("emotion", entry)
            }
        }
        // Parallel, sometimes contradictory impulses are transient subjective
        // viewpoints, not tool requests or evidence that an action occurred.
        proposal.optJSONArray("thoughts")?.let { proposed ->
            val history = root.optJSONArray("thoughts") ?: JSONArray()
            val updated = mutableListOf<JSONObject>()
            for (index in 0 until history.length()) {
                history.optJSONObject(index)?.let(updated::add)
            }
            for (index in 0 until minOf(proposed.length(), 4)) {
                val item = proposed.optJSONObject(index) ?: continue
                val thought = item.optString("thought").replace(Regex("\\s+"), " ").trim().take(180)
                if (thought.isBlank()) continue
                val existing = updated.firstOrNull { it.optString("thought") == thought }
                if (existing != null) {
                    // The same worry came up again from a new fact. Count it
                    // (mentions is only a factual count, never a semantic
                    // score), remember the new trigger, refresh lastSeenAt.
                    // The original `at` stays so the age stays honest.
                    existing.put("mentions", existing.optInt("mentions", 1) + 1)
                    val stimuli = existing.optJSONArray("stimuli") ?: JSONArray()
                    if ((0 until stimuli.length()).none { stimuli.optString(it) == evidenceId }) {
                        stimuli.put(evidenceId)
                    }
                    if (stimuli.length() > 5) {
                        val trimmed = JSONArray()
                        for (i in stimuli.length() - 5 until stimuli.length()) trimmed.put(stimuli.optString(i))
                        existing.put("stimuli", trimmed)
                    } else {
                        existing.put("stimuli", stimuli)
                    }
                    val revisions = existing.optJSONObject("stimulusRevisions") ?: JSONObject()
                    if (observedRevision > 0L) revisions.put(evidenceId, observedRevision)
                    val retainedStimuli = existing.optJSONArray("stimuli") ?: JSONArray()
                    val retainedRevisions = JSONObject()
                    for (stimulusIndex in 0 until retainedStimuli.length()) {
                        val stimulusId = retainedStimuli.optString(stimulusIndex)
                        if (revisions.has(stimulusId)) {
                            retainedRevisions.put(stimulusId, revisions.optLong(stimulusId))
                        }
                    }
                    existing.put("stimulusRevisions", retainedRevisions)
                    val refreshedCue = item.optString("triggerWhen").replace(Regex("\\s+"), " ").trim().take(120)
                    if (refreshedCue.isNotBlank()) existing.put("triggerWhen", refreshedCue)
                    existing.put("lastSeenAt", now.toString())
                    continue
                }
                val triggerWhen = item.optString("triggerWhen").replace(Regex("\\s+"), " ").trim().take(120)
                updated += JSONObject()
                    .put("thought", thought)
                    .put("impulse", item.optString("impulse").trim().take(120))
                    .put("hesitation", item.optString("hesitation").trim().take(120))
                    .apply { if (triggerWhen.isNotBlank()) put("triggerWhen", triggerWhen) }
                    .put("evidenceId", evidenceId).put("at", now.toString())
                    .put("evidenceRevision", observedRevision)
                    .put("stimulusRevisions", JSONObject().apply {
                        if (observedRevision > 0L) put(evidenceId, observedRevision)
                    })
                    .put("status", "held")
                    .put("mentions", 1)
                    .put("stimuli", JSONArray().put(evidenceId))
            }
            root.put("thoughts", JSONArray().apply { updated.forEach { put(it) } })
        }
        // Reservoir lifecycle, decided by the role itself in its own
        // proposal, never by a program rule: thoughtUpdates entries match
        // an existing thought by its exact text. resolve/discard/evolve
        // settle it so it is never delivered as a candidate again; spoken
        // only stamps when it was said, the thought stays held and the
        // role judges whether to raise it again.
        proposal.optJSONArray("thoughtUpdates")?.let { updates ->
            val history = root.optJSONArray("thoughts") ?: JSONArray()
            val updated = (0 until history.length()).mapNotNull(history::optJSONObject).toMutableList()
            for (index in 0 until minOf(updates.length(), 4)) {
                val update = updates.optJSONObject(index) ?: continue
                val text = update.optString("thought").trim()
                if (text.isBlank()) continue
                val target = updated.firstOrNull { it.optString("thought") == text } ?: continue
                when (update.optString("op").lowercase()) {
                    "resolve" -> target.put("status", "resolved").put("resolvedAt", now.toString())
                    "discard" -> target.put("status", "discarded")
                    "spoken" -> target.put("spokenAt", now.toString())
                    "evolve" -> {
                        target.put("status", "evolved")
                        val next = update.optString("newThought").replace(Regex("\\s+"), " ").trim().take(180)
                        if (next.isNotBlank() && updated.none { it.optString("thought") == next }) {
                            val evolvedCue = update.optString("triggerWhen").replace(Regex("\\s+"), " ").trim().take(120)
                                .ifBlank { target.optString("triggerWhen").trim().take(120) }
                            updated += JSONObject()
                                .put("thought", next)
                                .put("impulse", update.optString("impulse").trim().take(120))
                                .put("hesitation", update.optString("hesitation").trim().take(120))
                                .apply { if (evolvedCue.isNotBlank()) put("triggerWhen", evolvedCue) }
                                .put("evidenceId", evidenceId).put("at", now.toString())
                                .put("evidenceRevision", observedRevision)
                                .put("stimulusRevisions", JSONObject().apply {
                                    if (observedRevision > 0L) put(evidenceId, observedRevision)
                                })
                                .put("status", "held")
                                .put("mentions", 1)
                                .put("stimuli", JSONArray().put(evidenceId))
                        }
                    }
                }
            }
            root.put("thoughts", JSONArray().apply { updated.forEach { put(it) } })
        }
        val motives = root.optJSONArray("motives") ?: JSONArray()
        val records = (0 until motives.length()).mapNotNull(motives::optJSONObject).toMutableList()
        proposal.optJSONArray("motives")?.let { changes ->
            for (index in 0 until minOf(3, changes.length())) {
                val change = changes.optJSONObject(index) ?: continue
                val op = change.optString("op").lowercase()
                val id = change.optString("id")
                val item = records.firstOrNull { it.optString("id") == id }
                val reason = change.optString("reason").trim().take(160)
                when (op) {
                    "start" -> {
                        val aim = change.optString("aim").trim().take(180)
                        val why = change.optString("why").trim().take(160)
                        val legacyAim = CharacterLifeStore.state(characterId)
                            .optJSONObject("intention")?.optString("aim").orEmpty()
                        if (aim.isBlank() || why.isBlank() ||
                            (userJustConfirmedSettlement &&
                                RelationshipRepairContinuity.isRepairGoal(aim)) ||
                            sameCharacterMotive(legacyAim, aim) ||
                            records.any { CharacterMotiveProgress.blocksNewOccurrence(it, change, evidenceId, now) }) continue
                        records += JSONObject().put("id", UUID.randomUUID().toString())
                            .put("aim", aim).put("why", why)
                            .put("priority", change.optInt("priority", 2).coerceIn(1, 3))
                            .put("status", "active").put("createdAt", now.toString())
                            .put("evidenceId", evidenceId).put("outcomes", JSONArray())
                            .put("creationRef", change.optString("ref").trim().take(60))
                            .also {
                                CharacterMotiveProgress.applyPlan(it, change, evidenceId, now)
                                CharacterMotiveDrive.apply(it, change, evidenceId, observedRevision, now)
                            }
                    }
                    "revise", "pause", "resume", "release", "achieve" -> {
                        if (item == null || reason.isBlank()) continue
                        if (op == "achieve") {
                            val proofId = change.optString("outcomeEvidenceId").trim()
                            val created = runCatching { Instant.parse(item.optString("createdAt")) }.getOrNull()
                            val outcomes = item.optJSONArray("outcomes") ?: JSONArray()
                            val attempt = (0 until outcomes.length()).mapNotNull(outcomes::optJSONObject)
                                .firstOrNull { it.optString("id") == proofId && it.optBoolean("success") }
                            val proof = SharedExperienceTimeline.eventsByIds(characterId, listOf(proofId))
                                .firstOrNull { it.id == proofId && !it.occurredAt.isAfter(now) &&
                                    (created == null || !it.occurredAt.isBefore(created)) &&
                                    it.source !in setOf("online-awareness", "background-awareness") &&
                                    (it.evidenceKind in setOf(EventEvidenceKind.UserStatement, EventEvidenceKind.Observation) ||
                                        (item.optString("completionKind") == "execution" &&
                                            item.optString("successCondition").isNotBlank() && attempt != null &&
                                            CharacterActionEvidence.supports(it, attempt.optString("action")))) }
                            if (proof == null || !CharacterMotiveState.isActive(item)) continue
                            item.put("status", "achieved").put("closedAt", now.toString())
                                .put("closedBecause", reason).put("closureEvidenceId", proofId)
                                .remove("waitingFor")
                            CharacterMotiveProgress.clearAttention(item)
                            item.remove("sleepReviewAt")
                            continue
                        }
                        if (op == "revise") {
                            val aim = change.optString("aim").trim().take(180)
                            val why = change.optString("why").trim().take(160)
                            // Revising just the next step or its wait condition must
                            // not require rewriting a perfectly valid aim and why.
                            // Reject half-updated identity fields instead of silently
                            // throwing away an otherwise explicit plan change.
                            if (aim.isNotBlank() != why.isNotBlank()) continue
                            if (aim.isNotBlank()) {
                                if (aim != item.optString("aim") || why != item.optString("why"))
                                    CharacterMotiveDrive.clear(item)
                                item.put("aim", aim).put("why", why)
                            }
                            val priority = change.opt("priority") as? Number
                            if (priority != null && priority.toInt() in 1..3 &&
                                priority.toDouble() == priority.toInt().toDouble())
                                item.put("priority", priority.toInt())
                        }
                        if (op == "release") {
                            item.put("status", "released").put("closedAt", now.toString())
                                .put("closedBecause", reason).put("closureEvidenceId", evidenceId)
                            CharacterMotiveProgress.clearAttention(item)
                            item.remove("sleepReviewAt")
                        } else {
                            if (op != "revise") item.put("status", if (op == "pause") "paused" else "active")
                            if (op == "revise") {
                                CharacterMotiveDrive.apply(item, change, evidenceId, observedRevision, now)
                            }
                            CharacterMotiveProgress.applyPlan(item, change, evidenceId, now)
                            item.put("changedBecause", reason).put("updatedAt", now.toString())
                        }
                    }
                }
            }
        }
        root.put("motives", JSONArray().apply { records.forEach { put(it) } })
        val followUpAt = nextMotiveReviewAt(characterId, root, now)
        records.forEach { CharacterMotiveProgress.ensureFollowUp(it, followUpAt, now) }
        val socialUpdates = proposal.optJSONArray("socialUpdates")
        val socialObservations = listOfNotNull(proposal.optJSONObject("social")) +
            (0 until (socialUpdates?.length() ?: 0)).mapNotNull { socialUpdates?.optJSONObject(it) }
        socialObservations.distinctBy { it.optString("targetId") }.forEach { observation ->
            val target = observation.optString("targetId")
            val thought = observation.optString("interpretation").trim().take(180)
            if (target in allowedSocialIds && target != characterId && thought.isNotBlank()) {
                val bonds = root.optJSONObject("bonds") ?: JSONObject()
                val old = bonds.optJSONObject(target)
                val events = old?.optJSONArray("encounters") ?: JSONArray()
                val recent = JSONArray()
                for (i in maxOf(0, events.length() - 7) until events.length()) recent.put(events.opt(i))
                val signals = normalizedRelationSignals(observation.optJSONObject("dimensions"))
                val encounter = JSONObject().put("thought", thought)
                    .put("because", observation.optString("reason").trim().take(180))
                    .put("source", evidenceId).put("at", now.toString())
                if (signals.length() > 0) encounter.put("signals", signals)
                recent.put(encounter)
                bonds.put(target, JSONObject().put("interpretation", thought)
                    .put("reason", observation.optString("reason").trim().take(180))
                    .put("priorThought", old?.optString("interpretation").orEmpty().take(120))
                    .put("observations", (old?.optInt("observations", 0) ?: 0).coerceAtMost(999) + 1)
                    .put("encounters", recent)
                    .put("trends", relationTrends(recent))
                    .put("evidenceId", evidenceId).put("updatedAt", now.toString()))
                root.put("bonds", bonds)
            }
        }
        proposal.optJSONObject("selfCorrection")?.let { correction ->
            val insight = correction.optString("realization").trim().take(180)
            val next = correction.optString("nextTime").trim().take(180)
            if (insight.isNotBlank() && next.isNotBlank()) {
                val old = root.optJSONArray("corrections") ?: JSONArray()
                root.put("corrections", JSONArray().apply {
                    val retained = (0 until old.length()).mapNotNull(old::optJSONObject)
                        .filterNot { it.optString("evidenceId") == evidenceId &&
                            it.optString("realization") == insight }
                    retained.takeLast(63).forEach { put(it) }
                    put(JSONObject().put("realization", insight).put("nextTime", next)
                        .put("evidenceId", evidenceId).put("evidenceRevision", observedRevision)
                        .put("at", now.toString()))
                })
            }
        }
        save(characterId, root)
    }

    /**
     * Conversation common ground is a short-lived, evidence-bound working state.
     * It is not a new memory system and never outranks the actual chat transcript.
     */
    @Synchronized fun recordInteractionAppraisal(
        characterId: String,
        conversationKey: String,
        evidenceId: String,
        appraisal: JSONObject?,
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || conversationKey.isBlank() ||
            evidenceId.isBlank() || appraisal == null) return
        val meaning = appraisal.optString("meaning").trim().take(240)
        val responseAim = appraisal.optString("responseAim").trim().take(180)
        val commonGround = appraisal.optString("commonGroundUpdate").trim().take(240)
        val uncertainty = appraisal.optString("uncertainty").trim().take(180)
        val requestedMove = appraisal.optString("interactionMove").trim().lowercase()
        val move = requestedMove.takeIf {
            it in setOf("acknowledge", "answer", "repair", "ask", "share", "tease", "decline", "shift", "silent")
        }.orEmpty()
        val uncertaintySpecified = appraisal.has("uncertainty")
        if (meaning.isBlank() && responseAim.isBlank() && commonGround.isBlank() &&
            !uncertaintySpecified && move.isBlank()) return

        val key = conversationKey.trim().take(120)
        val root = snapshot(characterId)
        val interactions = root.optJSONObject("interactions") ?: JSONObject()
        val old = interactions.optJSONObject(key)
        val history = old?.optJSONArray("history") ?: JSONArray()
        if ((0 until history.length()).any { history.optJSONObject(it)?.optString("source") == evidenceId }) return

        val entry = JSONObject()
            .put("meaning", meaning)
            .put("responseAim", responseAim)
            .put("commonGroundUpdate", commonGround)
            .put("interactionMove", move)
            .put("source", evidenceId)
            .put("at", now.toString())
        if (uncertaintySpecified) entry.put("uncertainty", uncertainty)

        val updated = JSONArray().apply {
            for (i in maxOf(0, history.length() - 10) until history.length()) put(history.opt(i))
            put(entry)
        }
        val next = JSONObject()
            .put("history", updated)
            .put("lastMeaning", meaning.ifBlank { old?.optString("lastMeaning").orEmpty() })
            .put("lastAim", responseAim.ifBlank { old?.optString("lastAim").orEmpty() })
            .put("lastCommonGroundUpdate", commonGround.ifBlank { old?.optString("lastCommonGroundUpdate").orEmpty() })
            .put("lastMove", move.ifBlank { old?.optString("lastMove").orEmpty() })
            .put("uncertainty", if (uncertaintySpecified) uncertainty else old?.optString("uncertainty").orEmpty())
            .put("evidenceId", evidenceId)
            .put("updatedAt", now.toString())
        interactions.put(key, next)
        root.put("interactions", interactions)
        save(characterId, root)
    }

    fun interactionContext(
        characterId: String,
        conversationKey: String,
        now: Instant = Instant.now(),
    ): String {
        val key = conversationKey.trim().take(120)
        if (key.isBlank()) return ""
        val state = snapshot(characterId).optJSONObject("interactions")?.optJSONObject(key) ?: return ""
        val history = state.optJSONArray("history") ?: JSONArray()
        if (history.length() == 0) return ""
        val updatedAt = runCatching { Instant.parse(state.optString("updatedAt")) }.getOrNull()
        val ageHours = updatedAt?.let { Duration.between(it, now).toHours().coerceAtLeast(0) }
        return buildString {
            appendLine("【当前互动共同语境｜主观会话工作记忆，不是长期人格或客观事实】")
            val start = maxOf(0, history.length() - 4)
            for (i in start until history.length()) {
                val item = history.optJSONObject(i) ?: continue
                val pieces = buildList {
                    item.optString("commonGroundUpdate").takeIf(String::isNotBlank)
                        ?.let { add("共同语境更新=${it.take(180)}") }
                    item.optString("interactionMove").takeIf(String::isNotBlank)
                        ?.let { add("互动动作=$it") }
                    item.optString("meaning").takeIf(String::isNotBlank)
                        ?.let { add("当时理解=${it.take(150)}") }
                }
                if (pieces.isNotEmpty()) appendLine("· ${pieces.joinToString("；")}")
            }
            state.optString("uncertainty").takeIf(String::isNotBlank)?.let {
                appendLine("仍未确认的点：${it.take(180)}。没有新证据时保持不确定，不自行补全。")
            }
            if (ageHours != null && ageHours >= 72) {
                appendLine("这段共同语境距今约${ageHours}小时；只有当前话题确实延续时才沿用，新的明确说法优先。")
            }
            appendLine("若对方刚刚纠正、否认或澄清，以最新修复覆盖旧推断；不要为了维持旧理解而和新消息对抗。")
        }.trim()
    }

    @Synchronized fun recordGroundingCandidate(
        characterId: String,
        conversationKey: String,
        evidenceId: String,
        content: String,
        confidence: Double,
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || conversationKey.isBlank() ||
            evidenceId.isBlank() || content.isBlank()) return
        val root = snapshot(characterId)
        val events = root.optJSONArray("groundingEvents") ?: JSONArray()
        val cleanContent = content.replace(Regex("\\s+"), " ").trim().take(260)
        val propositionId = "p:" + conversationKey.hashCode().toUInt().toString(16) + ":" +
            cleanContent.hashCode().toUInt().toString(16)

        val latestById = linkedMapOf<String, JSONObject>()
        for (i in 0 until events.length()) {
            val item = events.optJSONObject(i) ?: continue
            if (item.optString("conversationKey") != conversationKey) continue
            latestById[item.optString("propositionId")] = item
        }
        val duplicate = latestById[propositionId]
        if (duplicate?.optString("action") == "candidate" &&
            duplicate.optString("evidenceId") == evidenceId) return

        // A new candidate replaces older unconfirmed guesses instead of letting several
        // incompatible interpretations remain active at the same time.
        val superseded = latestById.values.filter {
            it.optString("action") == "candidate" &&
                it.optString("propositionId") != propositionId
        }.takeLast(4)

        val next = JSONArray().apply {
            for (i in maxOf(0, events.length() - 24) until events.length()) put(events.opt(i))
            superseded.forEach { candidate ->
                put(JSONObject()
                    .put("conversationKey", conversationKey.take(120))
                    .put("propositionId", candidate.optString("propositionId"))
                    .put("action", "superseded")
                    .put("content", candidate.optString("content").take(260))
                    .put("reason", "出现了更新的候选理解")
                    .put("evidenceId", evidenceId)
                    .put("at", now.toString()))
            }
            put(JSONObject()
                .put("conversationKey", conversationKey.take(120))
                .put("propositionId", propositionId)
                .put("action", "candidate")
                .put("content", cleanContent)
                .put("confidence", confidence.coerceIn(0.0, 1.0))
                .put("evidenceId", evidenceId)
                .put("at", now.toString()))
        }
        root.put("groundingEvents", next)
        save(characterId, root)
    }

    @Synchronized fun acceptLatestGroundingCandidate(
        characterId: String,
        conversationKey: String,
        evidenceId: String,
        reason: String = "用户明确确认了上一轮候选理解",
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || conversationKey.isBlank() || evidenceId.isBlank()) return
        val root = snapshot(characterId)
        val events = root.optJSONArray("groundingEvents") ?: return
        val latestById = linkedMapOf<String, JSONObject>()
        for (i in 0 until events.length()) {
            val item = events.optJSONObject(i) ?: continue
            if (item.optString("conversationKey") != conversationKey) continue
            latestById[item.optString("propositionId")] = item
        }
        val candidate = latestById.values.lastOrNull { it.optString("action") == "candidate" } ?: return
        val next = JSONArray().apply {
            for (i in maxOf(0, events.length() - 28) until events.length()) put(events.opt(i))
            put(JSONObject()
                .put("conversationKey", conversationKey.take(120))
                .put("propositionId", candidate.optString("propositionId"))
                .put("action", "grounded")
                .put("content", candidate.optString("content").take(260))
                .put("confidence", 1.0)
                .put("reason", reason.take(180))
                .put("evidenceId", evidenceId)
                .put("at", now.toString()))
        }
        root.put("groundingEvents", next)
        save(characterId, root)
    }

    @Synchronized fun rejectGroundingCandidates(
        characterId: String,
        conversationKey: String,
        evidenceId: String,
        reason: String,
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || conversationKey.isBlank() || evidenceId.isBlank()) return
        val root = snapshot(characterId)
        val events = root.optJSONArray("groundingEvents") ?: return
        val latestById = linkedMapOf<String, JSONObject>()
        for (i in 0 until events.length()) {
            val item = events.optJSONObject(i) ?: continue
            if (item.optString("conversationKey") != conversationKey) continue
            latestById[item.optString("propositionId")] = item
        }
        val active = latestById.values.filter { it.optString("action") == "candidate" }
        if (active.isEmpty()) return
        val next = JSONArray().apply {
            for (i in maxOf(0, events.length() - 25) until events.length()) put(events.opt(i))
            active.takeLast(4).forEach { candidate ->
                put(JSONObject()
                    .put("conversationKey", conversationKey.take(120))
                    .put("propositionId", candidate.optString("propositionId"))
                    .put("action", "rejected")
                    .put("content", candidate.optString("content").take(260))
                    .put("reason", reason.take(180))
                    .put("evidenceId", evidenceId)
                    .put("at", now.toString()))
            }
        }
        root.put("groundingEvents", next)
        save(characterId, root)
    }

    fun groundingContext(characterId: String, conversationKey: String): String {
        val events = snapshot(characterId).optJSONArray("groundingEvents") ?: return ""
        val latestById = linkedMapOf<String, JSONObject>()
        for (i in 0 until events.length()) {
            val item = events.optJSONObject(i) ?: continue
            if (item.optString("conversationKey") != conversationKey) continue
            latestById[item.optString("propositionId")] = item
        }
        if (latestById.isEmpty()) return ""
        val active = latestById.values.filter { it.optString("action") == "candidate" }
        val grounded = latestById.values.filter { it.optString("action") == "grounded" }.takeLast(2)
        val rejected = latestById.values.filter { it.optString("action") == "rejected" }.takeLast(3)
        return buildString {
            appendLine("【程序化共同理解状态】")
            grounded.forEach { item ->
                appendLine(
                    "双方已经明确确认的理解：" + item.optString("content").take(220) +
                        "。除非后续出现纠正，否则可以把它作为当前共同语境。"
                )
            }
            active.takeLast(3).forEach { item ->
                appendLine(
                    "候选理解（尚未确认，不能当事实）：" + item.optString("content").take(220) +
                        "；confidence=" + "%.2f".format(item.optDouble("confidence", 0.0))
                )
            }
            rejected.forEach { item ->
                appendLine(
                    "已被用户否定的旧理解：" + item.optString("content").take(220) +
                        "。后续不得沿用或围绕它继续发挥。"
                )
            }
        }.trim()
    }

    private val relationAxes = listOf("trust", "warmth", "ease", "friction", "boundarySafety")

    private fun normalizedRelationSignals(raw: JSONObject?): JSONObject {
        val result = JSONObject()
        relationAxes.forEach { axis ->
            val value = raw?.optString(axis)?.trim()?.lowercase().orEmpty()
            if (value in setOf("up", "down", "same")) result.put(axis, value)
        }
        return result
    }

    private fun relationTrends(encounters: JSONArray): JSONObject {
        val trends = JSONObject()
        relationAxes.forEach { axis ->
            var score = 0
            var count = 0
            for (i in maxOf(0, encounters.length() - 8) until encounters.length()) {
                val signal = encounters.optJSONObject(i)?.optJSONObject("signals")
                    ?.optString(axis).orEmpty()
                when (signal) {
                    "up" -> { score += 1; count += 1 }
                    "down" -> { score -= 1; count += 1 }
                    "same" -> count += 1
                }
            }
            val label = when {
                count < 2 -> "证据不足"
                score >= 2 -> "上升"
                score <= -2 -> "下降"
                else -> "大致稳定"
            }
            trends.put(axis, label)
        }
        return trends
    }

    private fun relationshipTrendText(bond: JSONObject): String {
        val trends = bond.optJSONObject("trends") ?: return ""
        val labels = listOf(
            "trust" to "信任",
            "warmth" to "亲近/温度",
            "ease" to "相处自在度",
            "friction" to "未解摩擦",
            "boundarySafety" to "边界安全感",
        )
        return labels.joinToString("；") { (key, label) ->
            "$label=${trends.optString(key, "证据不足")}"
        }
    }

    /** Never acknowledge an attempted action as completed without an executor receipt. */
    @Synchronized fun recordActionResult(
        characterId: String, motiveId: String, receiptId: String,
        action: String, success: Boolean, summary: String, now: Instant = Instant.now(),
    ) {
        if (prefs == null || motiveId.isBlank() || receiptId.isBlank()) return
        // A role/model-generated string is not proof of an executed action.
        // Failed attempts are retained; success requires this role's actual
        // action evidence, matched to the action's real tool/message type.
        if (success && CharacterActionEvidence.resolve(characterId, receiptId)?.let {
                CharacterActionEvidence.supports(it, action)
            } != true) return
        val root = snapshot(characterId)
        val motives = root.optJSONArray("motives") ?: return
        val motive = (0 until motives.length()).mapNotNull(motives::optJSONObject)
            .firstOrNull { it.optString("id") == motiveId } ?: return
        val previous = motive.optJSONArray("outcomes") ?: JSONArray()
        if ((0 until previous.length()).any { previous.optJSONObject(it)?.optString("id") == receiptId }) return
        // An executor receipt is not a new model perception and cannot
        // consume a due goal review. Preserve it for the owner's next decision.
        motive.put("lastAttemptOutcome", if (success) "delivered_waiting_feedback" else "needs_review")
        motive.put("lastAttemptAt", now.toString())
        if (success && CharacterMotiveState.isActive(motive)) {
            motive.put("status", "waiting_feedback")
            if (motive.optString("waitingFor").isBlank() ||
                motive.optString("waitingFor") == "上次行动未成功，重新考虑下一步")
                motive.put("waitingFor", "动作已送达，等待实际效果或后续反馈")
        } else if (!success && CharacterMotiveState.isActive(motive)) {
            // Failure of one execution cannot satisfy or discard a continuing goal.
            // Review via the existing motive scheduler, never blindly replay tools.
            motive.put("status", "active")
            motive.put("waitingFor", "上次行动未成功，重新考虑下一步")
        }
        // Successful delivery still needs an effect assessment. Reuse the
        // configured perception cadence; never blindly repeat the old action.
        CharacterMotiveProgress.ensureFollowUp(motive, nextMotiveReviewAt(characterId, root, now), now)
        motive.put("outcomes", JSONArray().apply {
            for (i in maxOf(0, previous.length() - 7) until previous.length()) put(previous.opt(i))
            put(JSONObject().put("id", receiptId).put("action", action).put("success", success)
                .put("summary", summary.take(250)).put("at", now.toString()))
        })
        save(characterId, root)
    }

    /**
     * This is role-authored fictional inner speech, not objective evidence.
     * A thought remains part of the personal mental timeline even if it is never spoken.
     */
    @Synchronized fun recordInnerVoice(
        characterId: String,
        evidenceId: String,
        thought: String,
        now: Instant = Instant.now(),
        causeFingerprint: String = "",
    ) {
        if (prefs == null || characterId.isBlank() || evidenceId.isBlank()) return
        val root = snapshot(characterId)
        if (appendInnerVoice(root, evidenceId, thought, now, causeFingerprint)) save(characterId, root)
    }

    private fun appendInnerVoice(root: JSONObject, evidenceId: String, thought: String,
        now: Instant, causeFingerprint: String): Boolean {
        if (evidenceId.isBlank()) return false
        val clean = thought.replace(Regex("[ \\t]+"), " ").trim().take(1_200)
        if (clean.isBlank()) return false
        val old = root.optJSONArray("innerVoices") ?: JSONArray()
        if ((0 until old.length()).any { old.optJSONObject(it)?.optString("evidenceId") == evidenceId }) return false
        val latest = old.optJSONObject(old.length() - 1)
        val latestAt = latest?.optString("occurredAt")?.takeIf(String::isNotBlank)
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val recentMinutes = latestAt?.let { runCatching { Duration.between(it, now).toMinutes() }.getOrNull() }
        val cleanFingerprint = causeFingerprint.trim().take(120)
        // A cause fingerprint describes the surrounding appraisal, not the
        // identity of a thought. The same situation can produce a different
        // wish, qualification or negation. Keep it as provenance; only an
        // identical authored sentence may be coalesced below.
        if (recentMinutes != null && recentMinutes in 0..10 &&
            sameInnerVoiceMeaning(latest?.optString("thought").orEmpty(), clean)) return false
        root.put("innerVoices", JSONArray().apply {
            for (i in 0 until old.length()) put(old.opt(i))
            put(JSONObject().put("evidenceId", evidenceId).put("thought", clean)
                .put("causeFingerprint", cleanFingerprint)
                .put("occurredAt", now.toString()))
        })
        return true
    }

    /** The turn's final private additions share one durable snapshot. No
     * source is acknowledged until this write succeeds. */
    @Synchronized internal fun finishPrivateTurn(
        role: String, evidenceId: String, thought: String, recordVoice: Boolean,
        voiceFingerprint: String, now: Instant, reviews: List<CharacterMotiveReview>,
    ) {
        if (prefs == null || role.isBlank() ||
            (!recordVoice || thought.isBlank() || evidenceId.isBlank()) && reviews.isEmpty()) return
        val root = snapshot(role)
        val voiceChanged = recordVoice && appendInnerVoice(root, evidenceId, thought, now, voiceFingerprint)
        val reviewsChanged = applyMotiveReviews(role, root, reviews, Instant.now())
        if (voiceChanged || reviewsChanged) save(role, root)
    }

    /**
     * Auditable causal bridge from a real source event to the role's private interpretation,
     * state delta and selected action. This is not extra memory for the model to embellish;
     * it is a bounded provenance trail used to explain why a heart voice/state change existed.
     */
    @Synchronized fun recordCausalTransition(
        characterId: String,
        evidenceId: String,
        appraisal: JSONObject?,
        innerLife: JSONObject?,
        innerThoughtBasis: JSONObject?,
        selectedAction: String,
        innerThought: String,
        reason: String,
        now: Instant = Instant.now(),
        alternatives: JSONArray? = null,
        observationId: String = "",
        historyTurnId: String = "",
    ) {
        if (prefs == null || characterId.isBlank() || evidenceId.isBlank()) return
        val action = selectedAction.trim().lowercase().take(80)
        val actionBasis = CharacterBehaviorMotivation.resolve(action, reason, appraisal, innerLife)
        val effectiveReason = actionBasis?.reason.orEmpty()
        val thought = innerThought.replace(Regex("[ \\t]+"), " ").trim()
        val focus = innerThoughtBasis?.optString("focus").orEmpty().trim()
        val change = innerThoughtBasis?.optString("change").orEmpty().trim()
        val conflict = innerThoughtBasis?.optString("conflict").orEmpty().trim()
        val unsaidWhy = innerThoughtBasis?.optString("unsaidWhy").orEmpty().trim()
        val spontaneousTurn = innerThoughtBasis?.optString("spontaneousTurn").orEmpty().trim()
        val hasStateDelta = CharacterHeartVoicePolicy.hasStructuredDelta(innerLife)
        val meaning = appraisal?.optString("meaning").orEmpty().trim()
        val responseAim = appraisal?.optString("responseAim").orEmpty().trim()
        val move = appraisal?.optString("interactionMove").orEmpty().trim().lowercase().take(80)
        val uncertainty = appraisal?.optString("uncertainty").orEmpty().trim()
        val commonGround = appraisal?.optString("commonGroundUpdate").orEmpty().trim()
        val concernAssessment = (appraisal?.opt("concernAssessment") as? String).orEmpty().trim().take(240)
        val interpreted = CharacterDeliberationContext.conciseAppraisal(appraisal)
        val momentDrives = CharacterMotiveDrive.normalizeMoment(appraisal?.optJSONArray("drives"))
        val expression = appraisal?.optJSONObject("expression")
        val hasExpression = listOf("stance", "subtext", "device", "restraint")
            .any { expression?.optString(it)?.isNotBlank() == true }

        if (!hasStateDelta && thought.isBlank() && focus.isBlank() && meaning.isBlank() &&
            responseAim.isBlank() && move.isBlank() && effectiveReason.isBlank() &&
            interpreted == null && !hasExpression && concernAssessment.isBlank() &&
            !CharacterOpenConcernRuntime.hasProposals(appraisal) && momentDrives.length() == 0 &&
            appraisal?.optJSONObject("ownActivity") == null &&
            appraisal?.optJSONObject("shareWish") == null &&
            (appraisal?.optJSONArray("privateIdeas")?.length() ?: 0) == 0) return

        val root = snapshot(characterId)
        val past = root.optJSONArray("causalTransitions") ?: JSONArray()
        // A new appraisal may legitimately reconsider an old source and
        // choose the same outward action. A repeat of the same turn still dedupes.
        val currentObservation = observationId.takeIf { it.isNotBlank() && it != evidenceId }
            ?.takeIf { SharedExperienceTimeline.eventsByIds(characterId, listOf(it)).isNotEmpty() }.orEmpty()
        val id = "$evidenceId:$action" + currentObservation.takeIf(String::isNotBlank)?.let { ":$it" }.orEmpty()
        if ((0 until past.length()).any { past.optJSONObject(it)?.optString("id") == id }) return

        val entry = JSONObject()
            .put("id", id)
            .put("evidenceId", evidenceId)
            .put("selectedAction", action)
            .put("reason", effectiveReason)
            .put("innerThought", thought)
            .put("historyTurnId", historyTurnId)
            .put("at", now.toString())

        actionBasis?.let { entry.put("actionBasis", it.trace()) }
        val appraisalTrace = JSONObject()
        expression?.takeIf { hasExpression }?.let { expression ->
            appraisalTrace.put("expression", JSONObject()
                .put("stance", expression.optString("stance").take(160))
                .put("subtext", expression.optString("subtext").take(180))
                .put("device", expression.optString("device").take(60))
                .put("restraint", expression.optString("restraint").take(160)))
        }
        if (meaning.isNotBlank()) appraisalTrace.put("meaning", meaning)
        if (responseAim.isNotBlank()) appraisalTrace.put("responseAim", responseAim)
        if (move.isNotBlank()) appraisalTrace.put("interactionMove", move)
        if (uncertainty.isNotBlank()) appraisalTrace.put("uncertainty", uncertainty)
        if (commonGround.isNotBlank()) appraisalTrace.put("commonGroundUpdate", commonGround)
        if (concernAssessment.isNotBlank()) appraisalTrace.put("concernAssessment", concernAssessment)
        // Short, explicit subjective hypotheses: not hidden model reasoning,
        // not a factual assertion about the user.
        interpreted?.optString("tension")?.takeIf(String::isNotBlank)?.let {
            appraisalTrace.put("tension", it)
        }
        interpreted?.optJSONArray("possibleReadings")?.let {
            appraisalTrace.put("possibleReadings", it)
        }
        // Unlike action reason, these are concurrent transient mental wishes.
        // Keep them on the original causal event, not in a second desire Store.
        interpreted?.optJSONArray("privateIdeas")?.let {
            appraisalTrace.put("privateIdeas", it)
        }
        if (momentDrives.length() > 0) {
            val source = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
                .firstOrNull { it.id == evidenceId && !it.occurredAt.isAfter(now) && it.revision > 0 }
            if (source != null) {
                appraisalTrace.put("drives", momentDrives)
                entry.put("driveEvidenceRevision", source.revision)
            }
        }
        if (appraisalTrace.length() > 0) entry.put("appraisal", appraisalTrace)
        val options = JSONArray()
        alternatives?.let { proposed ->
            for (i in 0 until minOf(proposed.length(), 3)) {
                val item = proposed.optJSONObject(i) ?: continue
                val idea = item.optString("idea").trim().take(140)
                val whyNot = item.optString("whyNot").trim().take(160)
                if (idea.isNotBlank() && whyNot.isNotBlank()) {
                    options.put(JSONObject().put("idea", idea).put("whyNot", whyNot))
                }
            }
        }
        if (options.length() > 0) entry.put("consideredAlternatives", options)

        val basis = JSONObject()
        if (focus.isNotBlank()) basis.put("focus", focus)
        if (change.isNotBlank()) basis.put("change", change)
        if (conflict.isNotBlank()) basis.put("conflict", conflict)
        if (unsaidWhy.isNotBlank()) basis.put("unsaidWhy", unsaidWhy)
        if (spontaneousTurn.isNotBlank()) basis.put("spontaneousTurn", spontaneousTurn)
        if (basis.length() > 0) entry.put("innerThoughtBasis", basis)

        val delta = JSONObject()
        innerLife?.optJSONObject("emotion")?.let { emotion ->
            val feeling = emotion.optString("feeling").trim().take(120)
            val cause = emotion.optString("cause").trim().take(180)
            if (feeling.isNotBlank() || cause.isNotBlank()) {
                delta.put("emotion", JSONObject().put("feeling", feeling).put("cause", cause))
            }
        }
        val motiveCount = innerLife?.optJSONArray("motives")?.length() ?: 0
        val thoughtCount = innerLife?.optJSONArray("thoughts")?.length() ?: 0
        if (motiveCount > 0) delta.put("motiveChanges", motiveCount)
        if (thoughtCount > 0) delta.put("thoughtChanges", thoughtCount)
        innerLife?.optJSONObject("social")?.let { social ->
            val target = social.optString("targetId").trim()
            val interpretation = social.optString("interpretation").trim().take(180)
            if (target.isNotBlank() || interpretation.isNotBlank()) {
                delta.put("social", JSONObject()
                    .put("targetId", target.take(100))
                    .put("interpretation", interpretation))
            }
        }
        innerLife?.optJSONObject("selfCorrection")?.let { correction ->
            val realization = correction.optString("realization").trim().take(180)
            if (realization.isNotBlank()) delta.put("selfCorrection", realization)
        }
        if (delta.length() > 0) entry.put("stateDelta", delta)

        // Keep a bounded but genuinely useful history of authored decisions.
        // The old last-20 cap could hide a serious relationship turning point
        // after only a short, busy day. Prompt recall still reads only a small
        // recent selection, so this does not inflate every later API call.
        root.put("causalTransitions", JSONArray().apply {
            for (i in 0 until past.length()) put(past.opt(i))
            put(entry)
        })
        val userConfirmedSettlement = SharedExperienceTimeline.eventsByIds(
            characterId, listOf(evidenceId)).firstOrNull {
                it.evidenceKind == EventEvidenceKind.UserStatement &&
                    RelationshipRepairContinuity.userExplicitlySettled(it.content)
            }?.content.orEmpty()
        val concernAppraisal = RelationshipRepairContinuity.reconcileConcernProposals(
            appraisal, userConfirmedSettlement)
        if (CharacterOpenConcernRuntime.hasProposals(concernAppraisal)) {
            val open = root.optJSONArray("openConcerns")
            val closures = CharacterOpenConcernRuntime.closures(open, concernAppraisal, evidenceId, now)
            if (closures.isNotEmpty()) {
                val pastClosures = root.optJSONArray("closedConcerns") ?: JSONArray()
                root.put("closedConcerns", JSONArray().apply {
                    for (i in 0 until pastClosures.length()) put(pastClosures.opt(i))
                    closures.take(4).forEach(::put)
                })
            }
            // All authored changes from one decision are applied atomically to the
            // SAME state snapshot; separate thoughts never overwrite each other.
            val goals = root.optJSONArray("motives")
            val validGoalIds = (CharacterMotiveState.active(goals) +
                CharacterMotiveState.paused(goals)).mapTo(hashSetOf()) {
                    it.optString("id")
                }
            // Resolve an explicitly chosen same-turn motiveRef only after
            // the canonical goal exists. Never infer a link from similar prose.
            val linkedAppraisal = JSONObject(concernAppraisal?.toString() ?: "{}")
            val linkedProposals = JSONArray()
            CharacterOpenConcernRuntime.proposals(concernAppraisal).forEach { source ->
                val proposal = JSONObject(source.toString())
                if (proposal.optString("motiveId").isBlank()) {
                    val linked = CharacterMotiveProgress.resolveMotiveId(
                        goals, "", proposal.optString("motiveRef"), evidenceId)
                    if (linked.isNotBlank()) proposal.put("motiveId", linked)
                }
                linkedProposals.put(proposal)
            }
            linkedAppraisal.remove("pendingConcern")
            linkedAppraisal.put("pendingConcerns", linkedProposals)
            root.put("openConcerns", CharacterOpenConcernRuntime.update(
                open, linkedAppraisal, evidenceId, now, validGoalIds, currentObservation,
            ))
        }
        save(characterId, root)
        // A wish to share later is subjective and revocable. It MUST NOT
        // deliver a message or publish a moment by itself.
        CharacterLifeFollowThroughStore.recordShareWish(
            characterId, appraisal?.optJSONObject("shareWish"),
        )
        // Unified intention -> execution bridge. This shared recorder receives
        // chat, group, voice and autonomous decisions. A standalone first-stage
        // appraisal or an already-selected physical tool cannot schedule again.
        val canDispatchOwnActivity = action in setOf(
            "reply", "silent", "message", "group_message", "moment",
            "sticker", "group_sticker", "kaomoji", "group_kaomoji",
        ) || action.startsWith("group_reply")
        if (canDispatchOwnActivity && appraisal?.optJSONObject("ownActivity") != null) {
            dispatchContext?.let { ctx ->
                // Failure to enqueue a personal-life task must never erase the
                // conversation or its already-committed psychological record.
                runCatching {
                    CharacterSelfActivityRuntime.offer(ctx, characterId, appraisal, evidenceId)
                }
            }
        }
    }

    /**
     * Auditable choices. Deliberating is not an external event: outcome is supplied by the
     * action executor only, and skipped choices are never recorded as actions.
     */
    @Synchronized fun forgetDecision(characterId: String, decisionId: String): Boolean {
        if (prefs == null || decisionId.isBlank()) return false
        val root = snapshot(characterId)
        val prior = root.optJSONArray("decisions") ?: JSONArray()
        val kept = JSONArray()
        for (i in 0 until prior.length()) {
            val item = prior.optJSONObject(i) ?: continue
            if (item.optString("id") != decisionId) kept.put(item)
        }
        val archived = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root) { field, item ->
            field == "decisions" && item.optString("id") == decisionId
        }
        if (prior.length() == kept.length() && !archived) return false
        root.put("decisions", kept)
        save(characterId, root) { field, item ->
            field == "decisions" && item.optString("id") == decisionId
        }
        return true
    }

    @Synchronized fun forgetTransition(characterId: String, evidenceId: String, at: Instant): Boolean {
        if (prefs == null || evidenceId.isBlank()) return false
        val root = snapshot(characterId)
        val previous = root.optJSONArray("causalTransitions") ?: JSONArray()
        val kept = JSONArray()
        for (i in 0 until previous.length()) {
            val item = previous.optJSONObject(i) ?: continue
            if (item.optString("evidenceId") != evidenceId || item.optString("at") != at.toString()) kept.put(item)
        }
        val archived = CharacterInnerHistoryArchive.hasMatch(prefs, characterId, root) { field, item ->
            field == "causalTransitions" && item.optString("evidenceId") == evidenceId &&
                item.optString("at") == at.toString()
        }
        if (previous.length() == kept.length() && !archived) return false
        root.put("causalTransitions", kept)
        save(characterId, root) { field, item ->
            field == "causalTransitions" && item.optString("evidenceId") == evidenceId &&
                item.optString("at") == at.toString()
        }
        return true
    }

    @Synchronized fun recordDecision(
        characterId: String,
        decisionId: String,
        selectedAction: String,
        reason: String,
        chosenMotiveId: String,
        alternatives: JSONArray?,
        outcome: String,
        succeeded: Boolean,
        now: Instant = Instant.now(),
        actionSignature: String = "",
        causalEvidenceId: String = "",
        attentionOffered: List<String> = emptyList(),
        // Only the executor request ID, never the model's action prose, links
        // a saved choice to its independent ToolRouter effects.
        executionRequestId: String = "",
        executionStepCount: Int = 0,
        executionHasPrimary: Boolean = true,
        executionState: String = "reported",
        // Some scene adapters have stable legacy step IDs that do not use
        // "$executionRequestId:step:N". Save those exact executor identities.
        executionStepRequestIds: List<String> = emptyList(),
        historyTurnId: String = "",
    ) {
        if (prefs == null || characterId.isBlank() || decisionId.isBlank()) return
        if (selectedAction == "silent" && reason.isBlank()) return
        val root = snapshot(characterId)
        val past = root.optJSONArray("decisions") ?: JSONArray()
        if ((0 until past.length()).any { past.optJSONObject(it)?.optString("id") == decisionId } ||
            CharacterInnerHistoryArchive.hasDecisionId(prefs, characterId, root, decisionId)) return
        val skipped = JSONArray()
        if (alternatives != null) {
            for (i in 0 until minOf(3, alternatives.length())) {
                val item = alternatives.optJSONObject(i) ?: continue
                val thought = item.optString("idea").trim().take(140)
                val whyNot = item.optString("whyNot").trim().take(160)
                if (thought.isNotBlank() && whyNot.isNotBlank()) {
                    skipped.put(JSONObject().put("idea", thought).put("whyNot", whyNot))
                }
            }
        }
        // Preserve every decision: the existing archive pages rotate the hot
        // 60-item window without deleting old source-linked choices.
        val updated = JSONArray()
        for (i in 0 until past.length()) updated.put(past.opt(i))
        val sourceRevision = causalEvidenceId.takeIf(String::isNotBlank)?.let { source ->
            SharedExperienceTimeline.eventsByIds(characterId, listOf(source))
                .firstOrNull()?.revision
        } ?: 0L
        updated.put(JSONObject()
            .put("id", decisionId).put("at", now.toString())
            .put("selected", selectedAction.take(90))
            .put("signature", actionSignature.take(180))
            .put("reason", reason.trim().take(240))
            .put("motiveId", chosenMotiveId.take(80))
            .put("causalEvidenceId", causalEvidenceId.trim().take(220))
            .put("causalEvidenceRevision", sourceRevision)
            .put("executionRequestId", executionRequestId.trim().take(180))
            .put("historyTurnId", historyTurnId.ifBlank { executionRequestId }.trim().take(180))
            .put("executionStepCount", executionStepCount.coerceIn(0, 24))
            .put("executionHasPrimary", executionHasPrimary)
            .put("executionStepRequestIds", JSONArray().apply {
                executionStepRequestIds.take(24).forEach { put(it.trim().take(180)) }
            })
            .put("executionState", executionState)
            // These are IDs actually OFFERED by the common read-only working
            // set, not claims that the model understood or rejected each one.
            // Do not copy private topic text or create another attention store.
            .put("attentionOffered", JSONArray().apply {
                attentionOffered.map(String::trim).filter(String::isNotBlank)
                    .distinct().take(6).forEach { put(it) }
            })
            .put("alternatives", skipped)
            .put("succeeded", succeeded)
            .put("outcome", outcome.take(230)))
        root.put("decisions", updated)
        save(characterId, root)
    }

    /** A model's chosen action is durably recorded BEFORE the executor starts.
     * The later outcome only fills the same decision; it cannot rewrite the
     * model's selection or claim a result for a newer source revision. A crash
     * leaves the honest pending record and the ToolRouter request/receipt can
     * be inspected independently. Cold-page completion uses the same archive,
     * not a second decision store. */
    @Synchronized fun completeDecision(
        characterId: String, decisionId: String, executionRequestId: String,
        outcome: String, succeeded: Boolean,
    ): Boolean {
        val store = prefs ?: return false
        if (characterId.isBlank() || decisionId.isBlank() || executionRequestId.isBlank()) return false
        val root = snapshot(characterId)
        fun eligible(item: JSONObject): Boolean {
            if (item.optString("id") != decisionId ||
                item.optString("executionRequestId") != executionRequestId ||
                item.optString("executionState") != "pending") return false
            val cause = item.optString("causalEvidenceId")
            if (cause.isBlank()) return true
            val revision = item.optLong("causalEvidenceRevision", 0L)
            return revision > 0L && SharedExperienceTimeline.eventsByIds(
                characterId, listOf(cause)).firstOrNull()?.revision == revision
        }
        fun completed(item: JSONObject) = item.put("executionState", "reported")
            .put("outcome", outcome.take(230)).put("succeeded", succeeded)
        val hot = root.optJSONArray("decisions") ?: JSONArray()
        for (index in 0 until hot.length()) {
            val item = hot.optJSONObject(index) ?: continue
            if (!eligible(item)) continue
            hot.put(index, completed(item))
            root.put("decisions", hot)
            save(characterId, root)
            return true
        }
        val edit = store.edit()
        if (!CharacterInnerHistoryArchive.revise(store, characterId, root,
                "decisions", edit, ::eligible, ::completed)) return false
        check(edit.commit()) { "历史决定的执行结果保存失败" }
        bumpRevision(characterId)
        return true
    }

    /**
     * A reaction becomes part of the role's expressive identity only after the
     * actual message has been appended to the real conversation timeline.
     * The expression metadata is character-private; it never leaks another
     * group member's or another character's recent sticker habits.
     */
    @Synchronized fun recordExpressiveDelivery(
        characterId: String, messageId: String, kind: String, label: String,
        now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || messageId.isBlank()) return
        val root = snapshot(characterId)
        val previous = root.optJSONArray("expressiveDeliveries")
        val updated = CharacterExpressionContinuity.record(previous, messageId, kind, label, now)
        if (updated.toString() != (previous?.toString() ?: "[]")) {
            root.put("expressiveDeliveries", updated)
            save(characterId, root)
        }
    }

    @Synchronized fun recordConcernOutcome(
        characterId: String, concernId: String, receiptId: String,
        action: String, success: Boolean, outcome: String, now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || concernId.isBlank() || receiptId.isBlank()) return
        val root = snapshot(characterId)
        val before = root.optJSONArray("openConcerns") ?: return
        val updated = CharacterOpenConcernRuntime.recordOutcome(
            before, concernId, receiptId, action, success, outcome, now,
            receiptOccurredAt = { id ->
                CharacterActionEvidence.resolve(characterId, id)?.let { event ->
                    // ToolRouter can restore its timeline row later from the
                    // original persisted result. Its completion time wins.
                    val finishedAt = if (event.source == "tool-router") runCatching {
                        Instant.parse(JSONObject(event.content).getString("finishedAt"))
                    }.getOrNull() else null
                    finishedAt ?: event.occurredAt
                }
            },
        )
        if (updated.toString() != before.toString()) {
            root.put("openConcerns", updated)
            save(characterId, root)
            val linked = CharacterOpenConcernRuntime.active(updated, now).firstOrNull {
                it.optString("id") == concernId &&
                    it.optJSONObject("lastOutcome")?.optString("id") == receiptId
            }?.optString("motiveId").orEmpty()
            if (linked.isNotBlank() && CharacterMotiveProgress.resolveMotiveId(
                    root.optJSONArray("motives"), linked, "", "") == linked &&
                CharacterActionEvidence.resolve(characterId, receiptId) != null) {
                // The same real receipt can inform its explicitly linked goal.
                // Goal store de-duplicates receiptId and validates success.
                recordActionResult(characterId, linked, receiptId, action, success, outcome, now)
            }
        }
    }

    /** Only call from an observed, persisted character message, never a speculative draft. */
    @Synchronized fun recordSpokenText(characterId: String, eventId: String, text: String) {
        if (prefs == null || eventId.isBlank()) return
        val sample = text.replace(Regex("\\s+"), " ").trim().take(140)
        if (sample.length < 3 || sample.startsWith("{")) return
        val root = snapshot(characterId)
        val old = root.optJSONArray("voice") ?: JSONArray()
        if ((0 until old.length()).any { old.optJSONObject(it)?.optString("id") == eventId }) return
        root.put("voice", JSONArray().apply {
            for (i in maxOf(0, old.length() - 9) until old.length()) put(old.opt(i))
            put(JSONObject().put("id", eventId).put("text", sample))
        })
        save(characterId, root)
    }


    private fun sameInnerVoiceMeaning(left: String, right: String): Boolean =
        CharacterHeartVoicePolicy.sameMeaning(left, right)

    /** Durable but focused subjective state. Full introspection stays available to
     * background deliberation, world scenes and exact continuity/reconciliation turns.
     */
    /** Focus the model on the user and recently evidenced personal bonds, not JSON insertion order. */
    private fun relevantBondIds(bonds: JSONObject?): List<String> =
        bonds?.keys()?.asSequence()?.toList().orEmpty()
            .sortedWith(compareByDescending<String> { it == "user" }
                .thenByDescending { bonds?.optJSONObject(it)?.optString("updatedAt").orEmpty() })

    /**
     * A single, read-only projection of the emotion already saved by observe().
     * Both compact (chat) and full (calls / meetings / autonomous life) contexts
     * must use identical time math. This is NOT a second source of mental truth.
     * Elapsed time by itself is neither a new experience nor permission to contact.
     */
    internal data class EmotionInfluence(
        val elapsedMinutes: Long,
        val halfLifeMinutes: Int,
        val initialStrength: Int,
        val remainingStrength: Double,
        val valence: Double?,
        val arousal: Double?,
    ) {
        val impact: String get() = when {
            remainingStrength >= 3.0 -> "强"
            remainingStrength >= 1.5 -> "中等"
            remainingStrength >= 0.7 -> "较弱"
            else -> "很淡"
        }

        /** Optional dimensions describe this event, never an immutable personality. */
        val dimensionContext: String get() = listOfNotNull(
            valence?.takeIf { Math.abs(it) >= 0.2 }?.let {
                if (it > 0) "愉悦体验偏正向" else "愉悦体验偏负向"
            },
            arousal?.takeIf { Math.abs(it) >= 0.2 }?.let {
                if (it > 0) "情绪激活偏高" else "情绪激活偏低"
            },
        ).joinToString("；")
    }

    internal fun emotionInfluence(emotion: JSONObject?, now: Instant): EmotionInfluence? {
        if (emotion == null || emotion.optString("feeling").isBlank()) return null
        val started = runCatching { Instant.parse(emotion.optString("startedAt")) }.getOrNull()
            ?: return null
        // A future-dated entry cannot affect an earlier moment (including replay/testing).
        if (started.isAfter(now)) return null
        val elapsed = Duration.between(started, now).toMinutes().coerceAtLeast(0L)
        val halfLife = emotion.optInt("halfLifeMinutes", 180).coerceIn(30, 1440)
        val strength = emotion.optInt("strength", 2).coerceIn(1, 4)
        val attenuation = Math.pow(0.5, elapsed.toDouble() / halfLife.toDouble())
        val remaining = strength * attenuation
        if (elapsed > halfLife * 4L || remaining < 0.35) return null

        fun axis(name: String): Double? {
            if (!emotion.has(name) || emotion.isNull(name)) return null
            val value = emotion.optDouble(name, Double.NaN)
            return value.takeIf(Double::isFinite)?.coerceIn(-1.0, 1.0)
                ?.times(attenuation)
        }
        return EmotionInfluence(elapsed, halfLife, strength, remaining,
            axis("valence"), axis("arousal"))
    }

    /** Still-influential preceding reactions, from the existing emotion history only.
     * The latest reaction remains the legacy primary emotion. Each prior reaction
     * keeps its own onset, cause, impulse, restraint and decay; no new store or call.
     * A repeated feeling for the same source is one reaction, not extra weight.
     */
    internal fun concurrentEmotionHistory(root: JSONObject, now: Instant, limit: Int = 4): List<Pair<JSONObject, EmotionInfluence>> {
        if (limit <= 0) return emptyList()
        val history = root.optJSONArray("emotionHistory") ?: return emptyList()
        val current = root.optJSONObject("emotion")
        fun key(item: JSONObject): String = item.optString("evidenceId") + ":" +
            item.optString("feeling").trim() + ":" + item.optString("cause").trim()
        val seen = mutableSetOf<String>()
        current?.let { seen.add(key(it)) }
        return (history.length() - 1 downTo maxOf(0, history.length() - 24)).asSequence()
            .mapNotNull(history::optJSONObject)
            .filter { seen.add(key(it)) }
            .mapNotNull { item -> emotionInfluence(item, now)?.let { item to it } }
            .take(limit).toList()
    }

    private fun concurrentEmotionContext(root: JSONObject, now: Instant): String =
        concurrentEmotionHistory(root, now).joinToString("\n") { (prior, influence) ->
            buildString {
                val isCoexisting = prior.optBoolean("coexisting") &&
                    prior.optString("evidenceId") == root.optJSONObject("emotion")?.optString("evidenceId")
                val label = if (isCoexisting) "同一情境的并存感受" else "此前仍可能有余波"
                append("$label：${prior.optString("feeling")}；由=${prior.optString("cause").take(120)}；已过${influence.elapsedMinutes}分钟；当前影响=${influence.impact}。")
                prior.optString("otherFeeling").takeIf(String::isNotBlank)?.let { append(" 并存=$it。") }
                if (isCoexisting) {
                    prior.optString("impulse").takeIf(String::isNotBlank)?.let { append(" 冲动=${it.take(100)}。") }
                    prior.optString("restraint").takeIf(String::isNotBlank)?.let { append(" 当时的犹豫=${it.take(100)}。") }
                }
            }
        }

    /** Slow tonic mood baseline projected read-only from multiple recent live emotion records.
     * Never a second emotion store, personality score, or automatic action trigger. */
    internal data class MoodBaseline(
        val valence: Double,
        val arousal: Double,
        val sampleCount: Int,
        val recentFeelings: List<String>,
        val evidenceIds: List<String>,
    ) {
        val summary: String get() {
            val tone = when {
                valence >= 0.35 -> "整体偏暖、较轻松明朗"
                valence >= 0.18 -> "略偏舒展正向"
                valence <= -0.35 -> "整体偏低落或有些沉重"
                valence <= -0.18 -> "略带一点闷闷的余韵"
                else -> "总体较平稳"
            }
            val energy = when {
                arousal >= 0.35 -> "，情绪唤醒偏活跃"
                arousal <= -0.35 -> "，整体偏安静收着"
                else -> ""
            }
            return "$tone$energy"
        }
    }

    internal fun moodBaseline(
        characterId: String,
        root: JSONObject,
        now: Instant = Instant.now(),
        windowHours: Long = 72L,
    ): MoodBaseline? {
        val raw = mutableListOf<JSONObject>()
        val history = root.optJSONArray("emotionHistory")
        if (history != null) {
            for (i in maxOf(0, history.length() - 24) until history.length()) {
                history.optJSONObject(i)?.let(raw::add)
            }
        }
        root.optJSONObject("emotion")?.let(raw::add)
        if (raw.size < 2) return null

        val candidateIds = raw.map { it.optString("evidenceId").trim() }
            .filter(String::isNotBlank).distinct()
        if (candidateIds.size < 2) return null
        val liveIds = SharedExperienceTimeline.eventsByIds(characterId, candidateIds)
            .mapTo(hashSetOf()) { it.id }

        val dedupedByEvidence = linkedMapOf<String, Pair<Double, JSONObject>>()
        for (item in raw) {
            val evId = item.optString("evidenceId").trim()
            if (evId.isBlank() || evId !in liveIds) continue
            val started = runCatching { Instant.parse(item.optString("startedAt")) }.getOrNull() ?: continue
            val elapsedHours = Duration.between(started, now).toMinutes() / 60.0
            if (elapsedHours < 0.0 || elapsedHours > windowHours.toDouble()) continue
            val valence = item.optDouble("valence", Double.NaN).takeIf(Double::isFinite)?.coerceIn(-1.0, 1.0)
                ?: continue
            dedupedByEvidence[evId] = elapsedHours to item
        }
        if (dedupedByEvidence.size < 2) return null

        var weightSum = 0.0
        var valenceSum = 0.0
        var arousalSum = 0.0
        var arousalWeight = 0.0
        val feelings = mutableListOf<String>()
        val usedIds = mutableListOf<String>()
        for ((evId, pair) in dedupedByEvidence) {
            val (elapsedHours, item) = pair
            val strength = item.optInt("strength", 2).coerceIn(1, 4).toDouble()
            val w = strength * kotlin.math.exp(-elapsedHours / 36.0)
            val v = item.optDouble("valence", 0.0).coerceIn(-1.0, 1.0)
            weightSum += w
            valenceSum += w * v
            item.optDouble("arousal", Double.NaN).takeIf(Double::isFinite)?.coerceIn(-1.0, 1.0)?.let { a ->
                arousalSum += w * a
                arousalWeight += w
            }
            item.optString("feeling").trim().take(24).takeIf(String::isNotBlank)?.let { f ->
                if (f !in feelings) feelings += f
            }
            usedIds += evId
        }
        if (weightSum <= 0.0) return null
        val avgValence = (valenceSum / weightSum).coerceIn(-1.0, 1.0)
        val avgArousal = if (arousalWeight > 0.0) (arousalSum / arousalWeight).coerceIn(-1.0, 1.0) else 0.0
        if (kotlin.math.abs(avgValence) < 0.18 && kotlin.math.abs(avgArousal) < 0.22) return null
        return MoodBaseline(avgValence, avgArousal, dedupedByEvidence.size, feelings.takeLast(3), usedIds)
    }

    internal fun moodBaselineContext(characterId: String, root: JSONObject, now: Instant = Instant.now()): String {
        val baseline = moodBaseline(characterId, root, now) ?: return ""
        val feelingsText = baseline.recentFeelings.takeIf { it.isNotEmpty() }
            ?.joinToString("、")?.let { "；近几段真实感受=$it" }.orEmpty()
        return "近期慢心境底色（近72小时由${baseline.sampleCount}条真实经历自然累积，非性格或关系分）：${baseline.summary}$feelingsText。瞬时情绪可叠在这层底色之上，新经历也能扭转它。"
    }

    /** Read-only map of live-recorded emotional valence per evidenceId for mood-congruent recall tie-breaking. */
    internal fun emotionValenceByEvidence(root: JSONObject): Map<String, Double> {
        val out = linkedMapOf<String, Double>()
        val history = root.optJSONArray("emotionHistory")
        if (history != null) {
            for (i in 0 until history.length()) {
                val item = history.optJSONObject(i) ?: continue
                val id = item.optString("evidenceId").trim()
                val v = item.optDouble("valence", Double.NaN)
                if (id.isNotBlank() && v.isFinite()) out[id] = v.coerceIn(-1.0, 1.0)
            }
        }
        root.optJSONObject("emotion")?.let { item ->
            val id = item.optString("evidenceId").trim()
            val v = item.optDouble("valence", Double.NaN)
            if (id.isNotBlank() && v.isFinite()) out[id] = v.coerceIn(-1.0, 1.0)
        }
        return out
    }

    /** Local diagnostic for a missing/attenuated emotional cue, without new LLM work. */
    internal fun emotionInfluenceTrace(characterId: String, now: Instant): String {
        val emotion = snapshot(characterId).optJSONObject("emotion")
            ?: return "没有已记录的当前情绪"
        val influence = emotionInfluence(emotion, now)
            ?: return "现有情绪不在当前时间范围内或影响已自然淡化；不据此产生行动"
        return "情绪来源=${emotion.optString("evidenceId")}；距今=${influence.elapsedMinutes}分钟；" +
            "剩余影响=${"%.3f".format(java.util.Locale.ROOT, influence.remainingStrength)}；" +
            "强度=${influence.impact}；只供角色自主判断"
    }

    private const val USER_GUESS_EVIDENCE_BOUNDARY = "旧心声、私人看法和上轮行动理由都是本人当时的主观解释，不是后来新增的用户事实。按用户最新原话、有时间来源的真实记录和获准观察理解当下。忙碌、入睡、是否接受联系各有独立证据，未知就保留未知。由本人根据关系和当前意愿安排交流。"

    /**
     * Reservoir rule: only still-held thoughts are delivered as topic
     * candidates. A thought with no stored status (written before this
     * batch) counts as held. Resolved, discarded and evolved thoughts are
     * settled and never delivered again; spoken ones stay held but carry
     * their spoken time so the role can judge whether to raise them
     * again. No time limit: age is shown, never used as a gate.
     */
    internal fun openThoughts(thoughts: JSONArray, now: Instant): List<JSONObject> =
        (0 until thoughts.length()).mapNotNull(thoughts::optJSONObject)
            .filter { item ->
                item.optString("status").ifBlank { "held" } == "held" &&
                    runCatching { Instant.parse(item.optString("at")) }.getOrNull()
                        ?.let { !it.isAfter(now) } == true
            }.takeLast(6)

    /**
     * Event-based spontaneous prospective retrieval (Einstein & McDaniel):
     * scans ALL still-held thoughts (including older ones beyond the latest 6)
     * whose self-authored `triggerWhen` cue matches the current context/query.
     * Zero continuous monitoring cost; deleted source events are already removed.
     */
    private val cueBranchSplit = Regex("""[、，,；;。/|]+|或者|还是|或|\bor\b""", RegexOption.IGNORE_CASE)
    private val cuePrefixNoise = Regex("""^(?:当|如果|要是|下次|以后|再次)?(?:聊到|提到|说到|谈到|看到|遇到|碰到|想起|发现|听见|听到)""")
    private val cueSuffixNoise = Regex("""(?:的时候|时|之际|的话)$""")

    internal fun cueTriggeredThoughts(
        thoughts: JSONArray,
        query: String,
        now: Instant,
        excludedTexts: Set<String> = emptySet(),
        limit: Int = 3,
    ): List<JSONObject> {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isBlank() || limit <= 0) return emptyList()
        val queryTerms = memorySearchTerms(trimmedQuery.take(3000))
        val normalizedQuery = trimmedQuery.lowercase().filter(Char::isLetterOrDigit)
        if (queryTerms.isEmpty() && normalizedQuery.length < 2) return emptyList()
        val scored = mutableListOf<Pair<Double, JSONObject>>()
        for (i in 0 until thoughts.length()) {
            val item = thoughts.optJSONObject(i) ?: continue
            if (item.optString("status").ifBlank { "held" } != "held") continue
            val text = item.optString("thought").trim()
            if (text.isBlank() || text in excludedTexts) continue
            val at = runCatching { Instant.parse(item.optString("at")) }.getOrNull() ?: continue
            if (at.isAfter(now)) continue
            val cue = item.optString("triggerWhen").trim()
            if (cue.length < 2) continue
            val branches = cueBranchSplit.split(cue)
                .map { raw ->
                    raw.trim()
                        .replace(cuePrefixNoise, "")
                        .replace(cueSuffixNoise, "")
                        .trim()
                }
                .filter { it.length >= 2 }
            val cueTerms = memorySearchTerms(cue)
            val normalizedCue = cue.lowercase().filter(Char::isLetterOrDigit)
            val branchExact = branches.any { branch ->
                val norm = branch.lowercase().filter(Char::isLetterOrDigit)
                norm.length >= 2 && normalizedQuery.contains(norm)
            }
            val exact = (normalizedCue.length >= 2 && normalizedQuery.contains(normalizedCue)) || branchExact
            val overlap = if (cueTerms.isEmpty() || queryTerms.isEmpty()) 0 else queryTerms.intersect(cueTerms).size
            val ratio = if (cueTerms.isEmpty()) 0.0 else overlap.toDouble() / cueTerms.size.toDouble()
            val branchMatched = branches.any { branch ->
                val bt = memorySearchTerms(branch)
                val bo = if (bt.isEmpty() || queryTerms.isEmpty()) 0 else queryTerms.intersect(bt).size
                val br = if (bt.isEmpty()) 0.0 else bo.toDouble() / bt.size.toDouble()
                bo >= 2 || (bo >= 1 && br >= 0.45)
            }
            if (!exact && !branchMatched && overlap < 2 && !(overlap >= 1 && ratio >= 0.45)) continue
            val score = if (exact) 2.0 + ratio else ratio + overlap * 0.15 + if (branchMatched) 0.5 else 0.0
            scored += score to item
        }
        return scored.sortedByDescending { it.first }.map { it.second }.take(limit)
    }

    private fun renderCueTriggeredThoughts(items: List<JSONObject>): String {
        if (items.isEmpty()) return ""
        return buildString {
            appendLine("【被眼前情境自然勾起的旧念头｜前瞻记忆自发浮现，非强制任务】")
            items.forEach { item ->
                val cue = item.optString("triggerWhen").trim().take(80)
                val absoluteText = runCatching { Instant.parse(item.optString("at")) }.getOrNull()?.let { at ->
                    java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                        .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                }.orEmpty()
                val impulse = item.optString("impulse").trim().take(90)
                append("· （触发情境=$cue")
                if (absoluteText.isNotBlank()) append("；留念于 $absoluteText")
                append("）${item.optString("thought").take(170)}")
                if (impulse.isNotBlank()) append("；当时冲动=$impulse")
                appendLine()
            }
            append("这些是你以前自己留在心底、刚好被眼前这一幕勾起来的轻念头；可以顺势提起、心里一笑而过、推进，或沿 thoughtUpdates 演进/放下，全由本人决定。")
        }.trim()
    }


    /** Contacts for the network section: bond ids plus explicit-agreement
     * targets, minus the focal character and the user. Pair relations
     * between contacts are what the network section reports. */
    private fun networkContactIds(characterId: String, bonds: JSONObject?): List<String> {
        val ids = relevantBondIds(bonds).toMutableList()
        CharacterLifeStore.state(characterId).optJSONObject("relationshipAgreements")
            ?.keys()?.asSequence()?.toList().orEmpty().forEach { id ->
                if (id !in ids) ids.add(id)
            }
        return ids.filter { it != characterId && it != "user" }
    }

    /** Select existing self-authored corrections, never infer a new preference or an action.
     * Keep the newest adjustment plus relevant older ones; only live, role-owned evidence
     * may affect later decisions. No additional store or model request. */
    internal fun correctionContext(characterId: String, root: JSONObject, query: String,
                                   now: Instant = Instant.now(), limit: Int = 3): String {
        if (limit <= 0) return ""
        val corrections = root.optJSONArray("corrections") ?: return ""
        val rows = (0 until corrections.length()).mapNotNull(corrections::optJSONObject)
        val evidence = SharedExperienceTimeline.eventsByIds(characterId,
            rows.map { it.optString("evidenceId") }.filter(String::isNotBlank).distinct()).associateBy { it.id }
        val valid = rows.mapNotNull { row ->
            val source = evidence[row.optString("evidenceId")] ?: return@mapNotNull null
            val at = runCatching { Instant.parse(row.optString("at")) }.getOrNull() ?: return@mapNotNull null
            if (at.isAfter(now) || source.occurredAt.isAfter(now) ||
                row.optString("realization").isBlank() || row.optString("nextTime").isBlank() ||
                (row.has("evidenceRevision") && row.optLong("evidenceRevision") != source.revision))
                return@mapNotNull null
            row to at
        }.sortedByDescending { it.second }.distinctBy {
            it.first.optString("realization").trim()
        }
        if (valid.isEmpty()) return ""
        val terms = memorySearchTerms(query.take(4000))
        val chosen = (valid.take(1) + valid.drop(1).sortedByDescending { (row, _) ->
            memorySearchTerms(row.optString("realization") + " " + row.optString("nextTime"))
                .intersect(terms).size
        }.take(limit - 1))
        return chosen.joinToString("\n", prefix = "【本人曾决定调整的做法｜尚待实践，不是命令或已成长证明】\n") { (row, _) ->
            "- 认识=${row.optString("realization").take(180)}；下次尝试=${row.optString("nextTime").take(180)}"
        }
    }

    /**
     * Short-term working-memory trace of recent unspoken expression warmth
     * (restraint, subtext, tension) from the last ~35 minutes. Read-only
     * projection over existing causalTransitions; deleted or foreign evidence
     * vanishes automatically. Never creates a todo or forces disclosure.
     */
    internal fun recentUnspokenTrace(
        characterId: String,
        root: JSONObject,
        now: Instant = Instant.now(),
        windowMinutes: Long = 35L,
    ): String {
        val transitions = root.optJSONArray("causalTransitions") ?: return ""
        if (transitions.length() == 0) return ""
        val candidates = mutableListOf<Pair<Long, JSONObject>>()
        for (i in maxOf(0, transitions.length() - 8) until transitions.length()) {
            val entry = transitions.optJSONObject(i) ?: continue
            val at = runCatching { Instant.parse(entry.optString("at")) }.getOrNull() ?: continue
            val elapsed = Duration.between(at, now).toMinutes()
            if (elapsed !in 0..windowMinutes) continue
            val appraisal = entry.optJSONObject("appraisal") ?: continue
            val expr = appraisal.optJSONObject("expression")
            val restraint = expr?.optString("restraint")?.trim().orEmpty()
            val subtext = expr?.optString("subtext")?.trim().orEmpty()
            val tension = appraisal.optString("tension").trim()
            if (restraint.isBlank() && subtext.isBlank() && tension.isBlank()) continue
            candidates += elapsed to entry
        }
        if (candidates.isEmpty()) return ""
        val liveIds = SharedExperienceTimeline.eventsByIds(
            characterId,
            candidates.map { it.second.optString("evidenceId") }.filter(String::isNotBlank).distinct(),
        ).mapTo(hashSetOf()) { it.id }
        val seen = hashSetOf<String>()
        val lines = candidates.asReversed().mapNotNull { (elapsed, entry) ->
            val evidenceId = entry.optString("evidenceId").trim()
            if (evidenceId.isBlank() || evidenceId !in liveIds) return@mapNotNull null
            val appraisal = entry.optJSONObject("appraisal") ?: return@mapNotNull null
            val expr = appraisal.optJSONObject("expression")
            val restraint = expr?.optString("restraint")?.trim().orEmpty().take(120)
            val subtext = expr?.optString("subtext")?.trim().orEmpty().take(120)
            val tension = appraisal.optString("tension").trim().take(120)
            val key = "$restraint|$subtext|$tension"
            if (!seen.add(key)) return@mapNotNull null
            val parts = buildList {
                if (restraint.isNotBlank()) add("有意留白/没说透=$restraint")
                if (subtext.isNotBlank()) add("话外余味=$subtext")
                if (tension.isNotBlank()) add("心里拉扯=$tension")
            }
            val age = if (elapsed <= 0L) "刚刚" else "约${elapsed}分钟前"
            "- $age：${parts.joinToString("；")}"
        }.take(1).asReversed()
        if (lines.isEmpty()) return ""
        return buildString {
            appendLine("【刚才心里还留着的一点余温｜近几十分钟内，非必须补说】")
            lines.forEach(::appendLine)
            append("这只是上一拍的余味，不代表这一轮还要继续端着或收着；若此刻情绪更重或对方已经敞开心扉，完全可以顺势打破克制直接流露。")
        }.trim()
    }

    fun compactContext(characterId: String, now: Instant = Instant.now(), query: String = "",
                       attention: Set<String>? = null, stateSnapshot: JSONObject? = null): String {
        val root = stateSnapshot ?: snapshot(characterId)
        val motives = root.optJSONArray("motives") ?: JSONArray()
        val active = CharacterMotiveState.active(motives)
            .sortedByDescending { it.optInt("priority", 2) }
        val paused = CharacterMotiveState.paused(motives)
        val emotion = root.optJSONObject("emotion")
        val bonds = root.optJSONObject("bonds")
        val thoughts = root.optJSONArray("thoughts") ?: JSONArray()
        val decisions = root.optJSONArray("decisions") ?: JSONArray()
        val recentInnerVoices = root.optJSONArray("innerVoices") ?: JSONArray()
        return buildString {
            appendLine(USER_GUESS_EVIDENCE_BOUNDARY)
            appendLine(CharacterActivityExpectation.context(root.optJSONArray("activityExpectations"), now))
            emotionInfluence(emotion, now)?.let { influence ->
                appendLine("现在感受=${emotion?.optString("feeling")}；并存=${emotion?.optString("otherFeeling")}；由=${emotion?.optString("cause")?.take(160)}；距今${influence.elapsedMinutes}分钟；当前影响=${influence.impact}（随时间自然衰减；旧事被想起不等于重新受刺激）")
                influence.dimensionContext.takeIf(String::isNotBlank)?.let {
                    appendLine("当下情绪倾向：$it（可随时间变化，不是性格或关系分数）")
                }
                emotion?.optString("impulse")?.takeIf(String::isNotBlank)
                    ?.let { appendLine("本能想做：${it.take(130)}") }
                emotion?.optString("physicalCue")?.takeIf(String::isNotBlank)
                    ?.let { appendLine("自身身体反应：${it.take(120)}") }
                emotion?.optString("outwardCue")?.takeIf(String::isNotBlank)
                    ?.let { appendLine("可能被旁人察觉的变化：${it.take(120)}") }
                emotion?.optString("restraint")?.takeIf(String::isNotBlank)
                    ?.let { appendLine("当时的犹豫（随此刻新消息可随时放下）：${it.take(130)}") }
            }
            moodBaselineContext(characterId, root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            recentUnspokenTrace(characterId, root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            concurrentEmotionContext(root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            if (active.isNotEmpty()) {
                appendLine("【仍在意的事｜可以权衡而非必须行动】")
                val focused = if (attention == null) CharacterMotiveState.workingSet(motives, now, query = query)
                else active.filter {
                    "持续目标:${it.optString("id")}" in attention ||
                        CharacterMotiveReview.from(it)?.dueAt?.isAfter(now) == false
                }
                focused.forEach { m ->
                    append("- id=${m.optString("id")}；状态=${m.optString("status")}；目标=${m.optString("aim").take(170)}；缘由=${m.optString("why").take(120)}")
                    CharacterMotiveProgress.brief(m, now).takeIf(String::isNotBlank)?.let { append("；$it") }
                    val outcomes = m.optJSONArray("outcomes")
                    if (outcomes != null && outcomes.length() > 0) {
                        val last = outcomes.optJSONObject(outcomes.length() - 1)
                        append("；最近行动=${last?.optString("summary")?.take(150)}")
                    }
                    if (m.optString("status") == "waiting_feedback")
                        append("；目标仍待真实效果确认")
                    appendLine()
                }
                appendOtherActiveMotives(active, focused)
            }
            if (paused.isNotEmpty()) appendLine("暂缓：${paused.takeLast(2).joinToString("、") { it.optString("aim").take(90) }}")
            relevantBondIds(bonds).take(4).forEach { id ->
                val bond = bonds.optJSONObject(id) ?: return@forEach
                appendLine("对${if (id == "user") "用户" else id}的主观看法：${bond.optString("interpretation").take(140)}；依据=${bond.optString("reason").take(110)}；来源边界=${CharacterSocialRelationship.evidenceBoundary(characterId, bond.optString("evidenceId"))}")
                bond.optString("priorThought").trim().takeIf {
                    it.isNotBlank() && it != bond.optString("interpretation").trim()
                }?.let { previous ->
                    appendLine("以前曾这样理解，现已调整：${previous.take(110)}（旧印象不是当前事实）")
                }
                relationshipTrendText(bond).takeIf(String::isNotBlank)?.let {
                    appendLine("关系近期趋势：$it（趋势不是好感分，也不能由单次互动定型）")
                }
            }
            // Network section: how my own contacts relate to each other.
            // Silent when nothing is connected, so it never dumps
            // "尚未认识" lines into private chat.
            CharacterSocialRelationship.networkContext(characterId, networkContactIds(characterId, bonds))
                .takeIf(String::isNotBlank)?.let(::appendLine)
            correctionContext(characterId, root, query, now).takeIf(String::isNotBlank)?.let(::appendLine)
            // Reservoir rule (see openThoughts): only still-held thoughts,
            // newest 6, no time limit. Resolved/discarded/evolved thoughts
            // are settled by the role's own thoughtUpdates and never appear
            // here again; the role still judges the held ones against the
            // active motives, still-open concerns and closed-concern
            // closures delivered in this same context. The only
            // future-date guard is a clock-skew guard, not a TTL.
            val recentThoughts = openThoughts(thoughts, now).filter { item ->
                attention == null || "私人念头:thought:${item.optString("at")}:${item.optString("thought").hashCode()}" in attention
            }
            val cueHits = cueTriggeredThoughts(thoughts, query, now,
                excludedTexts = recentThoughts.mapTo(hashSetOf()) { it.optString("thought").trim() })
            renderCueTriggeredThoughts(cueHits).takeIf(String::isNotBlank)?.let(::appendLine)
            if (recentThoughts.isNotEmpty()) {
                appendLine("【轻留念｜还没说出口的琢磨事（没有时间限制，不设闹钟，也不自动成目标）】自己找话题时可从中挑一件聊，勿原样念清单；标注了上次说过的自行判断是否再提。想通、放下或转变时在 thoughtUpdates 按原话标 resolve/discard/spoken/evolve（evolve 可带 newThought）；真要推向具体结果再立 innerLife.motives 并选真实动作/日程，以真实回执为准。")
                recentThoughts.forEach { item ->
                    val parsedAt = runCatching { Instant.parse(item.optString("at")) }.getOrNull()
                    val ageText = parsedAt?.let { at ->
                        val hours = Duration.between(at, now).toHours().coerceAtLeast(0)
                        if (hours < 24) "约${hours}小时前" else "约${hours / 24}天前"
                    }.orEmpty()
                    // Relative age alone cannot anchor a night-to-morning
                    // judgment; add the absolute local time as well.
                    val absoluteText = parsedAt?.let { at ->
                        java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                            .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                    }.orEmpty()
                    val mentions = item.optInt("mentions", 1)
                    val spokenText = runCatching { Instant.parse(item.optString("spokenAt")) }.getOrNull()
                        ?.let { at ->
                            java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                                .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                        }.orEmpty()
                    val cueText = item.optString("triggerWhen").trim().take(80)
                    appendLine("· ${item.optString("thought").take(170)}；犹豫=${item.optString("hesitation").take(120)}" +
                        (if (cueText.isNotBlank()) "；触发情境=$cueText" else "") +
                        (if (absoluteText.isNotBlank()) "；（$absoluteText）" else "") +
                        (if (ageText.isNotBlank()) "；$ageText" else "") +
                        (if (mentions > 1) "；被想起过${mentions}次" else "") +
                        (if (spokenText.isNotBlank()) "；上次说过$spokenText" else ""))
                }
            }
            // Read actual executor receipts even when no motiveId was supplied.
            CharacterActionFeedback.recent(decisions, now).takeIf(String::isNotBlank)
                ?.let(::appendLine)
            CharacterOpenConcernRuntime.contextForRole(characterId, root.optJSONArray("openConcerns"), now,
                singleLiveProjection = true)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            CharacterOpenConcernRuntime.closureContext(root.optJSONArray("closedConcerns"), now, compact = true)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            CharacterExpressionContinuity.context(root.optJSONArray("expressiveDeliveries"), now)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // The compact scene must see the most recent authored heart voice even
            // after later quiet decisions crowd it out of the causal summary.
            if (recentInnerVoices.length() > 0) {
                appendLine("【最近真实心声｜用于对照心理变化，不代表当下事实】")
                appendLine("这是本人过去的感受，不是对方拒绝联系的证据；当前是否联系仍按新事实、已接受的约定及明确边界判断。")
                for (i in maxOf(0, recentInnerVoices.length() - 2) until recentInnerVoices.length()) {
                    val voiceMoment = recentInnerVoices.optJSONObject(i) ?: continue
                    appendLine("· " + voiceMoment.optString("thought").take(180) + "（" +
                        voiceMoment.optString("occurredAt").take(30) + "）" +
                        voiceMoment.optString("evidenceId").takeIf(String::isNotBlank)
                            ?.let { "；原始事件=$it" }.orEmpty())
                }
            }
            // Put the referenced originals first: prefix-only pressure
            // projection cannot keep a reference while dropping its source.
            CharacterDeliberationContext.summary(root.optJSONArray("causalTransitions"), now,
                visibleVoices = CharacterDeliberationContext.visibleVoiceReferences(recentInnerVoices, 2, 180))
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // Self-organize batch 2 (revised), prompt only: tidy from already-delivered
            // motives, still-open concerns and thoughts, not only when thoughts exist.
            // No new model call, no new store, no hard rule; unpicked items stay in
            // mind and do not become todos or schedules by themselves.
            if (active.isNotEmpty() || (root.optJSONArray("openConcerns")?.length() ?: 0) > 0 || recentThoughts.isNotEmpty()) {
                appendLine("【自我整理｜只用本轮已递内容】闲聊或自选话题时，可从本轮已递目标、挂心与轻留念里挑一件推进一步或理清；没挑中的继续留存，不自动变成待办或日程；真正落地与排期以已有执行器的真实回执为准。")
            }
        }.trim()
    }

    private fun StringBuilder.appendOtherActiveMotives(
        active: List<JSONObject>,
        focused: List<JSONObject>,
        compactIndex: Boolean = false,
    ) {
        val focusedIds = focused.mapTo(mutableSetOf()) { it.optString("id") }
        val otherActive = active.filterNot { it.optString("id") in focusedIds }
        if (otherActive.isEmpty()) return
        appendLine("【其余仍有效的本人动机｜完整状态索引，非本轮强制行动清单】")
        otherActive.forEach { motive ->
            if (compactIndex) {
                append("· 持续动机 id=${motive.optString("id")}；状态=${motive.optString("status")}" +
                    "；目标=${motive.optString("aim").take(70)}")
                motive.optString("commitmentTaskId").takeIf(String::isNotBlank)?.let { append("；taskId=$it") }
                motive.optString("targetAt").takeIf(String::isNotBlank)?.let { append("；targetAt=$it") }
                if (motive.optString("status") == "waiting_feedback") append("；待核实效果")
                appendLine()
            } else {
                append("· 持续动机 id=${motive.optString("id")}；状态=${motive.optString("status")}" +
                    "；优先级=${motive.optInt("priority")}；目标=${motive.optString("aim")}" +
                    "；缘由=${motive.optString("why")}")
                for (field in listOf("commitmentTaskId", "successCondition", "stopCondition", "completionKind", "targetAt",
                    "waitingFor", "nextStep", "blocker", "strategyIfStalled", "targetTimeBasis", "lastAttemptOutcome", "reviewAfter")) {
                    motive.optString(field).takeIf(String::isNotBlank)?.let { value ->
                        append("；$field=$value")
                    }
                }
                if (motive.optString("status") == "waiting_feedback") append("；目标仍待真实效果确认")
                appendLine()
            }
        }
    }

    fun context(characterId: String, now: Instant = Instant.now(), query: String = "",
                includeHistoricalDetail: Boolean = true, attention: Set<String>? = null): String {
        val root = snapshot(characterId)
        val motives = root.optJSONArray("motives") ?: JSONArray()
        val emotion = root.optJSONObject("emotion")
        val bonds = root.optJSONObject("bonds")
        val voice = root.optJSONArray("voice") ?: JSONArray()
        val innerVoices = root.optJSONArray("innerVoices") ?: JSONArray()
        val thoughts = root.optJSONArray("thoughts") ?: JSONArray()
        val decisions = root.optJSONArray("decisions") ?: JSONArray()
        // A single character-owned projection for this prompt. Calling the
        // same selector with a different limit produced incompatible subsets
        // in "three contrasting wishes" and the detailed motive list.
        val visibleMotives = if (attention == null) CharacterMotiveState.workingSet(motives, now, query = query)
        else CharacterMotiveState.active(motives).filter {
            "持续目标:${it.optString("id")}" in attention ||
                CharacterMotiveReview.from(it)?.dueAt?.isAfter(now) == false
        }
        val routedFocus = attention != null
        return buildString {
            appendLine("【角色持续内在生活｜主观状态而非客观事实】")
            if (!routedFocus) appendLine(USER_GUESS_EVIDENCE_BOUNDARY)
            CharacterActivityExpectation.context(root.optJSONArray("activityExpectations"), now)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            val active = CharacterMotiveState.active(motives)
            val paused = CharacterMotiveState.paused(motives)
            if (active.size > 1 && (attention == null || visibleMotives.isNotEmpty())) {
                appendLine("现在并行牵挂${active.size}件事。不要每回合只按固定优先级执行；考虑此刻状态、执行条件、上次行动后果及角色本人的冲突。")
                val contrasting = visibleMotives.take(3)
                appendLine("当下可权衡的心愿：${contrasting.joinToString("／") { it.optString("aim") }}。")
            }
            if (paused.isNotEmpty()) appendLine("另外有${paused.size}件事被暂时搁置，若没有新的理由不要硬恢复。")
            if (!routedFocus) {
                appendLine("心理状态只自然影响措辞、停顿与取舍，不要照列表念给用户；情绪和反应须符合本人设定与真实触发。")
            }
            if (active.isEmpty()) appendLine("当前没有需要推进的长期小目标，不能为了填满生活编造。")
            // Finished and released goals remain archived, but may not consume
            // the character's limited present-tense deliberation context.
            for (m in (visibleMotives + paused)
                .distinctBy { it.optString("id") }.take(6)) {
                appendLine("· 动机 id=${m.optString("id")}；${m.optString("status")}；优先级${m.optInt("priority")}；目标${m.optString("aim")}；缘由${m.optString("why")}")
                CharacterMotiveProgress.brief(m, now).takeIf(String::isNotBlank)
                    ?.let { appendLine("  $it（仅是本人可调整的计划，不是自动执行命令）") }
                if (m.optString("lastAttemptOutcome") == "needs_review")
                    appendLine("  此愿望上次行动没做成：应按真实失败原因决定复试、暂停、求助或放弃，不得装成已经成功。")
                if (m.optString("status") == "waiting_feedback")
                    appendLine("  上次动作已有回执，愿望尚未验证达成；依据后续真实反馈再调整或决定结束。")
                val history = m.optJSONArray("outcomes") ?: JSONArray()
                if (history.length() > 0) {
                    val last = history.optJSONObject(history.length() - 1)
                    appendLine("  最近实际执行：${last?.optString("action")}；成功=${last?.optBoolean("success")}；结果=${last?.optString("summary")}")
                }
            }
            // A six-goal rotating focus is useful for detailed attention,
            // but it must never erase the existence, real status or next
            // conditions of OTHER still-active intentions from the model's
            // present-tense awareness. Routed turns use a lean one-line index
            // for unfocused background motives so inactive goals don't bloat chat.
            appendOtherActiveMotives(active, visibleMotives, compactIndex = routedFocus)
            emotionInfluence(emotion, now)?.let { influence ->
                appendLine("当前情绪：${emotion?.optString("feeling")}；另一层感受：${emotion?.optString("otherFeeling")}；触发原因：${emotion?.optString("cause")}；已经过去${influence.elapsedMinutes}分钟；当前影响=${influence.impact}。")
                influence.dimensionContext.takeIf(String::isNotBlank)?.let {
                    appendLine("当下情绪倾向：$it（可随时间变化，不是性格或关系分数）")
                }
                emotion?.optString("impulse")?.takeIf(String::isNotBlank)?.let { appendLine("本能想做：$it") }
                emotion?.optString("restraint")?.takeIf(String::isNotBlank)?.let { appendLine("当时的犹豫（随此刻新消息可随时放下）：$it") }
                emotion?.optString("physicalCue")?.takeIf(String::isNotBlank)?.let { appendLine("自身可感知的身体反应：$it") }
                emotion?.optString("outwardCue")?.takeIf(String::isNotBlank)?.let { appendLine("可能被旁人察觉的变化：$it") }
                appendLine("情绪会自然淡化、叠加或因新话语彻底涌上来，按本人性格真实流露在语气与行动里。")
            }
            moodBaselineContext(characterId, root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            recentUnspokenTrace(characterId, root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            concurrentEmotionContext(root, now).takeIf(String::isNotBlank)?.let(::appendLine)
            val shownBonds = relevantBondIds(bonds).take(8)
            shownBonds.forEach { id ->
                val bond = bonds?.optJSONObject(id) ?: return@forEach
                appendLine("· 对${if (id == "user") "用户" else "角色$id"}的当前私人看法：${bond.optString("interpretation")}；因为${bond.optString("reason")}；来源边界：${CharacterSocialRelationship.evidenceBoundary(characterId, bond.optString("evidenceId"))}；此前想法：${bond.optString("priorThought")}；累计${bond.optInt("observations")}次主观更新。")
                relationshipTrendText(bond).takeIf(String::isNotBlank)?.let {
                    appendLine("  关系近期趋势：$it。")
                }
            }
            if (shownBonds.isNotEmpty()) {
                appendLine("（以上看法可纠结变化，非绝对结论或好感度分数。）")
            }
            CharacterSocialRelationship.networkContext(characterId, networkContactIds(characterId, bonds))
                .takeIf(String::isNotBlank)?.let(::appendLine)
            correctionContext(characterId, root, query, now).takeIf(String::isNotBlank)?.let(::appendLine)
            // Reservoir rule: same as compactContext (see openThoughts).
            // Only still-held thoughts, newest 6, no time limit; settled
            // thoughts never appear here again. Future dates are excluded
            // only as a clock-skew guard, not as a TTL.
            val recentThoughts = openThoughts(thoughts, now).filter { item ->
                attention == null || "私人念头:thought:${item.optString("at")}:${item.optString("thought").hashCode()}" in attention
            }
            val cueHits = cueTriggeredThoughts(thoughts, query, now,
                excludedTexts = recentThoughts.mapTo(hashSetOf()) { it.optString("thought").trim() })
            renderCueTriggeredThoughts(cueHits).takeIf(String::isNotBlank)?.let(::appendLine)
            if (recentThoughts.isNotEmpty()) {
                appendLine("【轻留念｜主观念头，非已执行行动】可自然提起或继续沉淀，勿念清单；变化通过 thoughtUpdates 标 resolve/discard/spoken/evolve。")
                recentThoughts.forEach { item ->
                    val parsedAt = runCatching { Instant.parse(item.optString("at")) }.getOrNull()
                    val ageText = parsedAt?.let { at ->
                        val hours = Duration.between(at, now).toHours().coerceAtLeast(0)
                        if (hours < 24) "约${hours}小时前" else "约${hours / 24}天前"
                    }.orEmpty()
                    val absoluteText = parsedAt?.let { at ->
                        java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                            .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                    }.orEmpty()
                    val mentions = item.optInt("mentions", 1)
                    val spokenText = runCatching { Instant.parse(item.optString("spokenAt")) }.getOrNull()
                        ?.let { at ->
                            java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                                .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                        }.orEmpty()
                    val cueText = item.optString("triggerWhen").trim().take(80)
                    appendLine("· ${item.optString("thought")}；冲动：${item.optString("impulse")}；犹豫：${item.optString("hesitation")}" +
                        (if (cueText.isNotBlank()) "；触发情境：$cueText" else "") +
                        (if (absoluteText.isNotBlank()) "；（$absoluteText）" else "") +
                        (if (ageText.isNotBlank()) "；$ageText" else "") +
                        (if (mentions > 1) "；被想起过${mentions}次" else "") +
                        (if (spokenText.isNotBlank()) "；上次说过$spokenText" else ""))
                }
            }
            if (innerVoices.length() > 0) {
                appendLine("过往没说出口的真实主观心声（思绪可改变，不是已发生的事件）：")
                for (i in maxOf(0, innerVoices.length() - 3) until innerVoices.length()) {
                    val voiceMoment = innerVoices.optJSONObject(i) ?: continue
                    val voiceAt = runCatching { Instant.parse(voiceMoment.optString("occurredAt")) }.getOrNull()
                        ?.let { at ->
                            java.time.format.DateTimeFormatter.ofPattern("M月d日 H:mm")
                                .format(at.atZone(java.time.ZoneId.of("Asia/Shanghai")))
                        }.orEmpty()
                    appendLine("· ${voiceMoment.optString("thought")}" +
                        (if (voiceAt.isNotBlank()) "（$voiceAt）" else "") +
                        voiceMoment.optString("evidenceId").takeIf(String::isNotBlank)
                            ?.let { "；原始事件=$it" }.orEmpty())
                }
                appendLine("旧念头可继续、碰撞或自然改变，不逐字复读；它们不能替代对方当下明确的联系边界，也不自动决定本轮是否发送消息。")
            }
            if (decisions.length() > 0) {
                appendLine("最近有依据的取舍与真实结果（仅供以后规划参考）：")
                for (i in maxOf(0, decisions.length() - 2) until decisions.length()) {
                    val chosen = decisions.optJSONObject(i) ?: continue
                    if (chosen.optString("selected") == "silent") {
                        appendLine("· 选择暂时沉默：${chosen.optString("reason")}；无外部动作，不属于执行失败")
                    } else {
                        appendLine("· 做出选择：${chosen.optString("selected")}；原因：${chosen.optString("reason")}；执行成功：${chosen.optBoolean("succeeded")}；实际结果：${chosen.optString("outcome")}")
                    }
                    val others = chosen.optJSONArray("alternatives") ?: JSONArray()
                    for (j in 0 until minOf(others.length(), 2)) {
                        val alternate = others.optJSONObject(j) ?: continue
                        appendLine("  暂时没做：${alternate.optString("idea")}；因为：${alternate.optString("whyNot")}")
                    }
                }
            }
            if (voice.length() > 0) {
                appendLine("角色近期实际说过的话（延续自己的语言节奏、称呼、话题与情绪表达习惯；不复制原话）：")
                for (i in maxOf(0, voice.length() - 3) until voice.length()) {
                    appendLine("· ${voice.optJSONObject(i)?.optString("text")}")
                }
            }
            CharacterOpenConcernRuntime.contextForRole(characterId, root.optJSONArray("openConcerns"), now,
                compact = false, singleLiveProjection = !includeHistoricalDetail)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // Closed concerns retain their latest resolution; old journeys are historical.
            CharacterOpenConcernRuntime.closureContext(root.optJSONArray("closedConcerns"), now,
                compact = !includeHistoricalDetail).takeIf(String::isNotBlank)?.let(::appendLine)
            // Full decision contexts must inherit the same authored interpretations
            // and competing ideas as compact chat, without a second mental store.
            CharacterDeliberationContext.summary(root.optJSONArray("causalTransitions"), now,
                maxEntries = if (includeHistoricalDetail) 4 else 1,
                visibleVoices = CharacterDeliberationContext.visibleVoiceReferences(innerVoices, 3))
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // Self-organize batch 2 (revised), prompt only: same rule as compact.
            if (active.isNotEmpty() || (root.optJSONArray("openConcerns")?.length() ?: 0) > 0 || recentThoughts.isNotEmpty()) {
                appendLine("【自我整理｜只用本轮已递内容】闲聊或自选话题时，可从本轮已递目标、挂心与轻留念里挑一件推进一步或理清；没挑中的继续留存，不自动变成待办或日程；真正落地与排期以已有执行器的真实回执为准。")
            }
            appendLine("愿望可以并存、冲突和暂停。选择前考虑性格、时间、用户边界与执行能力；只从工具回执确认成功，失败后可反省并改法。")
        }.trim()
    }
}

