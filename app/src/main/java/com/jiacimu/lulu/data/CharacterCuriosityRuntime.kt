package com.jiacimu.lulu.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Questions are subjective; experiences are executor receipts. Neither creates a
 * permanent character trait without the existing evidence-driven development system.
 * Per-character state survives restarts, can be revised, and retracts deleted sources.
 */
internal object CharacterCuriosityRuntime {
    private const val PREFS = "lulu_curiosity_threads_v1"
    private var prefs: SharedPreferences? = null
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions: kotlinx.coroutines.flow.StateFlow<Long> = changes

    @Synchronized fun initialize(context: Context) {
        // Preferences belong to the current application context. Robolectric
        // creates a fresh app sandbox for each test, whereas this singleton
        // survives across tests; keeping the first preferences instance makes
        // later reads miss the current app's dormant questions and invent IDs.
        // Rebinding is harmless in production (same app/shared preferences).
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    @Synchronized fun clear(characterId: String) {
        if (characterId.isNotBlank() && prefs?.edit()?.remove(characterId)?.commit() == true) changes.value += 1
    }

    @Synchronized fun snapshot(characterId: String): JSONObject = runCatching {
        JSONObject(prefs?.getString(characterId, "{}") ?: "{}")
    }.getOrDefault(JSONObject())

    private fun save(characterId: String, state: JSONObject) {
        check(prefs?.edit()?.putString(characterId, state.toString())?.commit() == true) { "探索线索未能保存" }
        changes.value += 1
    }

    private fun normalized(value: String) = value.lowercase().filter(Char::isLetterOrDigit)


    private fun entries(array: JSONArray?): List<JSONObject> =
        (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }

    private fun sameQuestion(a: JSONObject, b: JSONObject): Boolean =
        normalized(a.optString("topic")) == normalized(b.optString("topic")) &&
            normalized(a.optString("question")) == normalized(b.optString("question"))

    private fun matching(existing: List<JSONObject>, proposal: JSONObject?): JSONObject? {
        val p = proposal ?: return null
        val requested = p.optString("threadId").trim()
        if (requested.isNotBlank()) return existing.firstOrNull { it.optString("threadId") == requested }
        return existing.firstOrNull { sameQuestion(it, p) }
    }

    /** Old records without an ID retain a stable identity based on their original source. */
    internal fun identity(record: JSONObject): String =
        record.optString("threadId").ifBlank {
            "legacy-" + listOf(record.optString("topic"), record.optString("question"),
                record.optString("observedId")).joinToString(":").hashCode().toUInt().toString(16)
        }

    private fun sameIdentity(a: JSONObject, b: JSONObject): Boolean =
        identity(a) == identity(b) || (
            a.optString("threadId").isBlank() && b.optString("threadId").isBlank() &&
                sameQuestion(a, b))

    private fun proposalFields(proposal: JSONObject?): List<String>? {
        val p = proposal ?: return null
        val topic = p.optString("topic").replace(Regex("\\s+"), " ").trim().take(90)
        val question = p.optString("question").replace(Regex("\\s+"), " ").trim().take(180)
        if (normalized(topic).length < 2 || question.length < 3) return null
        return listOf(topic, question, p.optString("why").trim().take(180),
            p.optString("nextStep").trim().take(180))
    }

    private fun linkedMotiveId(characterId: String, proposal: JSONObject?): String {
        val id = proposal?.optString("motiveId").orEmpty().trim()
        if (id.isBlank()) return ""
        return id.takeIf { requested ->
            CharacterMotiveState.active(
                CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives")
            ).any { it.optString("id") == requested }
        }.orEmpty()
    }

    private fun validQuestion(q: JSONObject, sources: Map<String, SharedTimelineEvent>): Boolean {
        val event = sources[q.optString("observedId")] ?: return false
        if (!CharacterExplorationContinuity.canGroundQuestion(event)) return false
        if (event.revision != q.optLong("observedRevision", event.revision)) return false
        val parentId = q.optString("parentEvidenceId")
        if (parentId.isBlank()) return true
        val parent = sources[parentId] ?: return false
        return parent.revision == q.optLong("parentRevision", parent.revision)
    }

    private fun pendingQuestions(role: String, root: JSONObject): List<JSONObject> {
        val q = root.optJSONArray("questions") ?: JSONArray()
        val entries = (0 until q.length()).mapNotNull(q::optJSONObject)
        val sources = SharedExperienceTimeline.eventsByIds(role, entries.flatMap {
            listOf(it.optString("observedId"), it.optString("parentEvidenceId"))
        }).associateBy { it.id }
        return entries.filter { validQuestion(it, sources) }
    }

    fun visibleQuestions(role: String): List<JSONObject> = pendingQuestions(role, snapshot(role))
        .distinctBy(::identity)

    fun activeThreads(role: String, root: JSONObject = snapshot(role)): List<JSONObject> {
        val pending = pendingQuestions(role, root)
        val threads = root.optJSONArray("threads") ?: return emptyList()
        return entries(threads).mapNotNull { thread ->
            // Only a pending revision of THIS thread supersedes its previous
            // verified result. Independent inquiries may use identical words
            // and still have different owners, sources and progress.
            if (thread.optString("status") != "exploring" ||
                pending.any { sameIdentity(it, thread) }) return@mapNotNull null
            val verified = lastRealStep(role, thread) ?: return@mapNotNull null
            val steps = thread.optJSONArray("steps")
            // A newer receipt may be edited or revoked while an older one
            // remains valid. Only the verified step may inform the next choice.
            // Keep the full stored history for source-level diagnostics.
            if (steps?.optJSONObject(steps.length() - 1) === verified) thread
            else JSONObject(thread.toString()).apply {
                listOf("question", "why", "nextStep").forEach { field ->
                    put(field, verified.optString(field))
                }
                put("updatedAt", verified.optString("at"))
            }
        }.distinctBy(::identity)
    }

    // Revalidate persisted legacy steps with the same material gate as recordOutcome.
    // A successful schedule/metadata edit is still not explored material after restart.
    internal fun lastRealStep(role: String, thread: JSONObject): JSONObject? {
        val steps = thread.optJSONArray("steps") ?: return null
        for (i in steps.length() - 1 downTo 0) {
            val step = steps.optJSONObject(i) ?: continue
            val event = CharacterActionEvidence.resolve(role, step.optString("evidenceId")) ?: continue
            if (event.revision == step.optLong("revision", event.revision) &&
                CharacterActionEvidence.supportsExploration(event, step.optString("action"))) return step
        }
        return null
    }


    /**
     * An explicitly selected old thread may fall outside the small rotating prompt
     * window. Recover ONLY that person's still-valid source, never a source ID
     * supplied by the model or a different character. This is evidence lookup,
     * not a new choice to continue or settle an interest.
     */
    internal fun ownedContinuityEvidenceId(role: String, threadId: String): String? {
        if (threadId.isBlank()) return null
        val root = snapshot(role)
        pendingQuestions(role, root).firstOrNull { identity(it) == threadId }?.let {
            return it.optString("observedId").takeIf(String::isNotBlank)
        }
        val active = activeThreads(role, root).firstOrNull { identity(it) == threadId }
            ?: return null
        return lastRealStep(role, active)?.optString("evidenceId")?.takeIf(String::isNotBlank)
    }

    /** IDs already visible in the shared brief context, not an unrestricted history search. */
    fun continuityEvidenceIds(role: String): List<String> {
        val root = snapshot(role)
        // Select from the same verified, still-active projection used by the
        // conversation and autonomous context. Raw persisted entries can include
        // older unverified records; selecting them first would waste both source
        // slots and silently block a valid older interest from being revised.
        return pendingQuestions(role, root).takeLast(3).map { it.optString("observedId") } +
            activeThreads(role, root).takeLast(2)
                .mapNotNull { lastRealStep(role, it)?.optString("evidenceId") }
    }

    private fun previousResult(role: String, root: JSONObject, question: JSONObject): String {
        val threads = entries(root.optJSONArray("threads"))
        val exact = matching(threads, question)
        // Topic is only a shelf. An independent question with its own ID
        // cannot inherit a different thread's verified result merely because
        // that happens to be the sole explored thread on the same topic.
        // Keep the old topic-only fallback for genuinely ID-less legacy data.
        val legacy = if (question.optString("threadId").isBlank()) threads.filter {
            normalized(it.optString("topic")) ==
                normalized(question.optString("topic"))
        }.singleOrNull() else null
        return (exact ?: legacy)?.let { lastRealStep(role, it)?.optString("receipt") }.orEmpty()
    }

    /** A genuine observed situation may make the character wonder; it is NOT progress. */
    @Synchronized fun recordInquiry(
        characterId: String, proposal: JSONObject?, observedId: String,
        observedText: String, now: Instant = Instant.now(),
    ): Boolean {
        if (prefs == null || characterId.isBlank() || observedId.isBlank() || observedText.isBlank()) return false
        val observed = SharedExperienceTimeline.eventsByIds(characterId, listOf(observedId)).firstOrNull() ?: return false
        if (observed.occurredAt.isAfter(now) || !CharacterExplorationContinuity.canGroundQuestion(observed)) return false
        val fields = proposalFields(proposal) ?: return false
        val root = snapshot(characterId)
        val old = entries(root.optJSONArray("questions"))
        val existingThreads = entries(root.optJSONArray("threads"))
        val past = entries(root.optJSONArray("dormantQuestions"))
        val resumed = matching(past, proposal)
        val all = old + existingThreads
        val parentId = proposal?.optString("parentThreadId").orEmpty().trim()
        val parentTopic = proposal?.optString("parentTopic").orEmpty().trim()
        val parent = when {
            parentId.isNotBlank() -> all.firstOrNull { identity(it) == parentId } ?: return false
            parentTopic.isNotBlank() -> all.filter {
                normalized(it.optString("topic")) == normalized(parentTopic)
            }.distinctBy(::identity).singleOrNull() ?: return false
            else -> null
        }
        val existing = matching(old, proposal)
        val continuingThread = matching(existingThreads, proposal)
        // Legacy result callbacks do not carry threadId. If a new question
        // directly follows the sole verified step for a topic, revise that
        // question's identity rather than spawning a phantom sibling.
        val continuedFromResult = if (existing == null && continuingThread == null &&
            proposal?.optString("threadId").isNullOrBlank()) {
            existingThreads.filter { thread ->
                normalized(thread.optString("topic")) == normalized(fields[0]) &&
                    lastRealStep(characterId, thread)?.optString("evidenceId") == observedId
            }.singleOrNull()
        } else null
        val assignedId = existing?.let(::identity) ?: continuingThread?.let(::identity)
            ?: continuedFromResult?.let(::identity) ?: resumed?.let(::identity)
            ?: UUID.randomUUID().toString()
        if (parent != null) {
            var ancestor: JSONObject? = parent
            val visited = mutableSetOf(assignedId)
            while (ancestor != null) {
                if (!visited.add(identity(ancestor))) return false
                val ancestorId = ancestor.optString("parentThreadId")
                ancestor = if (ancestorId.isNotBlank()) all.firstOrNull { identity(it) == ancestorId }
                    else ancestor.optString("parentTopic").takeIf(String::isNotBlank)?.let { legacy ->
                        all.filter { normalized(it.optString("topic")) == normalized(legacy) }
                            .distinctBy(::identity).singleOrNull()
                    }
            }
        }
        val personalWhy = fields[2].ifBlank {
            existing?.takeIf { it.optString("question") == fields[1] }?.optString("why").orEmpty()
        }
        if (existing?.optString("observedId") == observedId &&
            existing.optLong("observedRevision", observed.revision) == observed.revision &&
            existing.optString("question") == fields[1] && existing.optString("nextStep") == fields[3] &&
            existing.optString("why") == personalWhy &&
            existing.optString("hypothesis") == proposal?.optString("hypothesis").orEmpty()) return false
        // Topic is a shelf, never an identity. Distinct questions can share it.
        val item = JSONObject().put("threadId", assignedId)
            .put("topic", fields[0]).put("question", fields[1])
            .put("why", personalWhy).put("nextStep", fields[3])
            .put("motiveId", linkedMotiveId(characterId, proposal))
            .put("hypothesis", proposal?.optString("hypothesis").orEmpty())
            .put("parentTopic", parentTopic)
            .put("observedId", observedId).put("observedRevision", observed.revision)
            .put("observed", observedText.take(220)).put("at", now.toString())
        if (parent != null) {
            item.put("parentThreadId", identity(parent))
            val id = parent.optString("observedId").ifBlank {
                val steps = parent.optJSONArray("steps")
                steps?.optJSONObject(steps.length() - 1)?.optString("evidenceId").orEmpty()
            }
            val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(id)).firstOrNull() ?: return false
            item.put("parentEvidenceId", id).put("parentRevision", event.revision)
        }
        root.put("questions", JSONArray().apply {
            old.filterNot { existing != null && identity(it) == identity(existing) }.forEach(::put)
            put(item)
        })
        if (resumed != null) root.put("dormantQuestions", JSONArray().apply {
            past.filterNot { identity(it) == identity(resumed) }.forEach(::put)
        })
        save(characterId, root)
        return true
    }

    /** Never credit a model's claimed action without a real, time-lined receipt. */
    @Synchronized fun recordOutcome(
        characterId: String, proposal: JSONObject?, action: String, succeeded: Boolean,
        receipt: String, evidenceId: String, now: Instant = Instant.now(),
    ) {
        if (!succeeded || !CharacterExplorationContinuity.informativeAction(action) || characterId.isBlank() ||
            receipt.isBlank() || evidenceId.isBlank() || prefs == null) return
        val verified = CharacterActionEvidence.resolve(characterId, evidenceId) ?: return
        if (!CharacterActionEvidence.supportsExploration(verified, action)) return
        // A slow model or a long-running real-world action may finish well
        // after the perception cycle started; only distant future IDs are suspect.
        if (verified.occurredAt.isAfter(now.plusSeconds(3600))) return
        val origin = proposal?.optString("sourceEvidenceId").orEmpty()
        if (origin.isNotBlank() &&
            SharedExperienceTimeline.eventsByIds(characterId, listOf(origin)).isEmpty()) return
        val fields = proposalFields(proposal) ?: return
        val root = snapshot(characterId)
        val threadRecords = entries(root.optJSONArray("threads")).map { JSONObject(it.toString()) }.toMutableList()
        val pending = entries(root.optJSONArray("questions"))
        val selectedQuestion = matching(pending, proposal)
        // A revised question can have different wording but the same stable
        // identity as an earlier explored thread. Keep all its real receipts.
        val match = matching(threadRecords, proposal) ?: selectedQuestion?.let { pendingQuestion ->
            threadRecords.firstOrNull { identity(it) == identity(pendingQuestion) }
        }
        // A caller naming a specific old/foreign thread cannot create a new
        // interest merely because its tool really executed. Its receipt remains
        // in the original timeline, but no owned inquiry authorizes this ID.
        if (proposal?.optString("threadId")?.isNotBlank() == true &&
            selectedQuestion == null && match == null) return
        // Legacy callers that have no ID can continue a uniquely named prior topic,
        // but must never steal the history of one of several same-topic branches.
        val legacyThread = if (proposal?.optString("threadId").isNullOrBlank() &&
            selectedQuestion == null && match == null) threadRecords.filter {
                normalized(it.optString("topic")) == normalized(fields[0])
            }.singleOrNull() else null
        val selected = match ?: legacyThread
        val assignedId = selectedQuestion?.let(::identity) ?: selected?.let(::identity)
            ?: UUID.randomUUID().toString()
        val current = selected?.let { JSONObject(it.toString()) } ?: JSONObject()
        // A delayed tool callback is a real experience, but not a new decision
        // to reopen an interest the character already settled or dropped.
        // Only a later, separately observed inquiry with the same owned ID
        // authorizes continuation; old pending questions cannot do so.
        val closed = current.optString("status").takeIf { it == "dropped" || it == "satisfied" }
        val closedAt = runCatching {
            Instant.parse(current.optString(if (closed == "dropped") "releasedAt" else "settledAt"))
        }.getOrNull()
        val inquiryAt = selectedQuestion?.let {
            runCatching { Instant.parse(it.optString("at")) }.getOrNull()
        }
        // A stale callback can arrive after a NEW inquiry was saved with
        // the same threadId. It must not steal that inquiry's right to resume:
        // the action must name that exact, still-valid observed source.
        val freshOwnedInquiry = selectedQuestion != null &&
            origin.isNotBlank() && selectedQuestion.optString("observedId") == origin &&
            normalized(selectedQuestion.optString("question")) == normalized(fields[1]) &&
            pendingQuestions(characterId, root).any {
                identity(it) == identity(selectedQuestion)
            }
        val resumedAfterClosure = closed != null && closedAt != null &&
            inquiryAt != null && inquiryAt.isAfter(closedAt) && freshOwnedInquiry
        // Even the FIRST tool result for a question needs source ownership.
        // There is no explored thread yet for the later selected != null guard
        // to catch a stale callback from a different observation.
        // Without a source ID, an old callback could consume a newer pending
        // inquiry just by repeating its threadId and wording. Legacy unlinked
        // actions remain supported when there is no owned pending inquiry.
        if (selectedQuestion != null && !freshOwnedInquiry) return
        val preserveClosure = closed != null && !resumedAfterClosure
        // A newer, still-pending question owns its own source. An old tool
        // callback must not consume it or rewrite an already exploring thread.
        // The real tool receipt stays in SharedExperienceTimeline even when it
        // cannot be attributed to this newer subjective inquiry.
        val latestInquiryAt = runCatching { Instant.parse(current.optString("at")) }.getOrNull()
        val olderOrigin = if (origin.isNotBlank() &&
            current.optString("observedId").isNotBlank() &&
            origin != current.optString("observedId")) {
            SharedExperienceTimeline.eventsByIds(characterId, listOf(origin))
                .firstOrNull()?.occurredAt
        } else null
        if (closed == null && selected != null &&
            ((selectedQuestion != null && !freshOwnedInquiry) ||
                (selectedQuestion == null && latestInquiryAt != null &&
                    olderOrigin?.isBefore(latestInquiryAt) == true))) return
        val steps = current.optJSONArray("steps") ?: JSONArray()
        if ((0 until steps.length()).any { steps.optJSONObject(it)?.optString("evidenceId") == evidenceId }) return
        val kept = JSONArray()
        for (i in 0 until steps.length()) kept.put(steps.opt(i))
        // This choice was authored BEFORE the tool returned. A successful
        // execution proves only that a real step occurred, not that the
        // character has now understood, shared, or settled the question.
        // A later model decision grounded in the receipt can call settleInterest.
        val status = "exploring"
        val personalWhy = fields[2].ifBlank {
            selectedQuestion?.takeIf { it.optString("question") == fields[1] }?.optString("why").orEmpty()
                .ifBlank { current.takeIf { it.optString("question") == fields[1] }?.optString("why").orEmpty() }
        }
        kept.put(JSONObject().put("evidenceId", evidenceId)
            .put("sourceEvidenceId", proposal?.optString("sourceEvidenceId").orEmpty().take(180))
            .put("revision", verified.revision)
            .put("at", now.toString())
            .put("action", action.take(60)).put("receipt", receipt.take(240))
            .put("question", fields[1]).put("why", personalWhy)
            .put("nextStep", fields[3]).put("status", status))
        current.put("threadId", assignedId).put("steps", kept)
            .put("updatedAt", now.toString())
        if (!preserveClosure) {
            current.put("topic", fields[0])
                .put("motiveId", linkedMotiveId(characterId, proposal)
                    .ifBlank { current.optString("motiveId") })
                .put("question", fields[1]).put("why", personalWhy)
                .put("nextStep", fields[3]).put("status", status)
                .put("parentThreadId", selectedQuestion?.optString("parentThreadId").orEmpty()
                    .ifBlank { current.optString("parentThreadId") })
                .put("parentTopic", proposal?.optString("parentTopic").orEmpty()
                    .ifBlank { current.optString("parentTopic") })
            // Persist the inquiry that this verified action actually served.
            // Later callbacks can then reject older sources even after the
            // pending question has been consumed by the successful result.
            if (selectedQuestion != null && (freshOwnedInquiry || selected == null)) {
                current.put("observedId", selectedQuestion.optString("observedId"))
                    .put("observedRevision", selectedQuestion.optLong("observedRevision"))
                    .put("at", selectedQuestion.optString("at"))
            }
            if (resumedAfterClosure) {
                listOf("releaseReason", "releasedAt", "settleReason", "settledAt", "ownerDeleted")
                    .forEach(current::remove)
            }
        }
        if (selected != null) threadRecords.removeAll { identity(it) == identity(selected) }
        threadRecords.add(current)
        root.put("threads", JSONArray().apply { threadRecords.forEach(::put) })
        // Only resolve the exact inquiry that produced this action, not sibling
        // questions under the same topic.
        val questions = root.optJSONArray("questions") ?: JSONArray()
        root.put("questions", JSONArray().apply {
            for (i in 0 until questions.length()) {
                val q = questions.optJSONObject(i) ?: continue
                val at = runCatching { Instant.parse(q.optString("at")) }.getOrNull()
                if (preserveClosure || selectedQuestion == null ||
                    identity(q) != identity(selectedQuestion) ||
                    q.optString("observedId") == evidenceId || at?.isAfter(now) == true) put(q)
            }
        })
        val failed = root.optJSONArray("failures") ?: JSONArray()
        root.put("failures", JSONArray().apply {
            for (i in 0 until failed.length()) {
                val failure = failed.optJSONObject(i) ?: continue
                // A failed attempt made before an inquiry existed has no ID.
                // Resolve that legacy/unlinked failure by the exact question, not
                // its broad topic: other same-topic branches keep their feedback.
                val sameThread = failure.optString("threadId").isNotBlank() &&
                    failure.optString("threadId") == assignedId
                val sameUnlinkedQuestion = failure.optString("threadId").isBlank() &&
                    normalized(failure.optString("topic")) == normalized(fields[0]) &&
                    normalized(failure.optString("question")) == normalized(fields[1])
                if (preserveClosure || !sameThread && !sameUnlinkedQuestion) put(failure)
            }
        })
        save(characterId, root)
    }

    /**
     * A late model decision about an older question must not close a newer
     * inquiry merely because both carry the same stable threadId. The source
     * event is an executor-owned fact; the wording is used only as an inquiry
     * revision guard, never to infer whether the character wants to stop.
     *
     * Old direct callers without a source keep their existing contract.
     * The normal rememberVerified path always attaches a verified source.
     */
    private fun closureTargetsCurrentInquiry(
        characterId: String, proposal: JSONObject?,
        pending: JSONObject?, explored: JSONObject?,
    ): Boolean {
        val sourceId = proposal?.optString("sourceEvidenceId").orEmpty().trim()
        if (sourceId.isBlank()) return true
        val source = SharedExperienceTimeline.eventsByIds(characterId, listOf(sourceId))
            .firstOrNull() ?: return false
        if (!CharacterExplorationContinuity.canGroundQuestion(source)) return false
        val current = pending ?: explored ?: return false
        val lastReceiptId = if (pending == null && explored != null)
            lastRealStep(characterId, explored)?.optString("evidenceId").orEmpty()
            else ""
        val sameQuestion = normalized(current.optString("question")) ==
            normalized(proposal?.optString("question").orEmpty())
        val sameOwnedSource = sourceId == current.optString("observedId") ||
            sourceId == lastReceiptId
        if (sameQuestion && sameOwnedSource) return true
        val inquiryAt = runCatching { Instant.parse(current.optString("at")) }.getOrNull()
            ?: return false
        // A later real observation/result can legitimately make the person
        // reconsider an older question. An earlier source cannot decide the
        // fate of a newly revised question, even with the same threadId.
        return source.occurredAt.isAfter(inquiryAt)
    }

    /** The character may lose interest without inventing a completed exploration. */
    @Synchronized fun releaseInterest(
        characterId: String, proposal: JSONObject?, now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || proposal?.optString("status") != "dropped") return
        val fields = proposalFields(proposal) ?: return
        val root = snapshot(characterId)
        val threads = root.optJSONArray("threads") ?: JSONArray()
        val questions = root.optJSONArray("questions") ?: JSONArray()
        val threadEntries = entries(threads)
        val questionEntries = entries(questions)
        val matchQuestion = matching(questionEntries, proposal)
        val matchThread = matching(threadEntries, proposal) ?: matchQuestion?.let { pendingQuestion ->
            threadEntries.firstOrNull { identity(it) == identity(pendingQuestion) }
        } ?: if (proposal?.optString("threadId").isNullOrBlank() &&
            matchQuestion == null) threadEntries.filter {
                normalized(it.optString("topic")) == normalized(fields[0])
            }.singleOrNull() else null
        if (matchQuestion == null && matchThread == null) return
        if (!closureTargetsCurrentInquiry(characterId, proposal, matchQuestion, matchThread)) return
        if (matchQuestion == null && matchThread?.optString("status") == "dropped") return
        if (matchThread != null) {
            matchThread.put("status", "dropped")
                .put("releaseReason", fields[2]).put("releasedAt", now.toString())
            root.put("threads", threads)
        } else if (matchQuestion != null) {
            // A pending question can be closed before its first tool finishes.
            // Keep its terminal decision in this SAME store, not a second queue.
            threads.put(JSONObject(matchQuestion.toString()).put("status", "dropped")
                .put("releaseReason", fields[2]).put("releasedAt", now.toString()))
            root.put("threads", threads)
        }
        root.put("questions", JSONArray().apply {
            questionEntries.filterNot { matchQuestion != null &&
                identity(it) == identity(matchQuestion) }.forEach(::put)
        })
        save(characterId, root)
    }

    /** Record the same person's explicit judgement that the question is understood.
     * Real dialogue can supply an answer without a tool; sending a share alone cannot.
     * The model judges meaning, while existing ownership/revision guards validate its
     * source. No outgoing message is required, and past steps remain in this store. */
    @Synchronized fun settleInterest(
        characterId: String, proposal: JSONObject?, now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || proposal?.optString("status") != "satisfied") return
        val fields = proposalFields(proposal) ?: return
        val root = snapshot(characterId)
        val threads = root.optJSONArray("threads") ?: JSONArray()
        val questions = root.optJSONArray("questions") ?: JSONArray()
        val threadEntries = entries(threads)
        val questionEntries = entries(questions)
        val matchQuestion = matching(questionEntries, proposal)
        val matchThread = matching(threadEntries, proposal) ?: matchQuestion?.let { pendingQuestion ->
            threadEntries.firstOrNull { identity(it) == identity(pendingQuestion) }
        } ?: if (proposal?.optString("threadId").isNullOrBlank() &&
            matchQuestion == null) threadEntries.filter {
                normalized(it.optString("topic")) == normalized(fields[0])
            }.singleOrNull() else null
        if (matchQuestion == null && matchThread == null) return
        if (!closureTargetsCurrentInquiry(characterId, proposal, matchQuestion, matchThread)) return
        if (matchQuestion == null && matchThread?.optString("status") == "satisfied") return
        if (matchThread != null) {
            matchThread.put("status", "satisfied")
                .put("settleReason", fields[2]).put("settledAt", now.toString())
            root.put("threads", threads)
        } else if (matchQuestion != null) {
            threads.put(JSONObject(matchQuestion.toString()).put("status", "satisfied")
                .put("settleReason", fields[2]).put("settledAt", now.toString()))
            root.put("threads", threads)
        }
        root.put("questions", JSONArray().apply {
            questionEntries.filterNot { matchQuestion != null &&
                identity(it) == identity(matchQuestion) }.forEach(::put)
        })
        save(characterId, root)
    }

    /** Owner-controlled removal of one owned curiosity. A pending-only
     * deletion needs a terminal record: a delayed real tool receipt must not
     * silently recreate the question after the owner removed it. */
    @Synchronized fun deleteInterest(characterId: String, threadId: String): Boolean {
        if (prefs == null || characterId.isBlank() || threadId.isBlank()) return false
        val root = snapshot(characterId)
        val questions = entries(root.optJSONArray("questions"))
        val threads = entries(root.optJSONArray("threads"))
        fun matches(item: JSONObject) = identity(item) == threadId
        val pending = questions.firstOrNull(::matches)
        val existing = threads.firstOrNull(::matches)
        if (pending == null && (existing == null || existing.optBoolean("ownerDeleted"))) return false
        root.put("questions", JSONArray().apply {
            questions.filterNot(::matches).forEach(::put)
        })
        root.put("threads", JSONArray().apply {
            threads.forEach { thread ->
                if (matches(thread))
                    thread.put("status", "dropped").put("releaseReason", "主人已从心事删除")
                        .put("releasedAt", Instant.now().toString()).put("ownerDeleted", true)
                put(thread)
            }
            // Unlike a model-chosen release, owner deletion may happen before
            // any tool receipt. Preserve only the selected ID as a tombstone.
            if (existing == null && pending != null) put(JSONObject(pending.toString())
                .put("status", "dropped").put("releaseReason", "主人已从心事删除")
                .put("releasedAt", Instant.now().toString()).put("ownerDeleted", true))
        })
        root.put("failures", JSONArray().apply {
            entries(root.optJSONArray("failures")).filterNot {
                it.optString("threadId") == threadId
            }.forEach(::put)
        })
        save(characterId, root)
        return true
    }

    /** Failure is useful feedback for action selection, never evidence of exploration. */
    @Synchronized fun recordFailure(
        characterId: String, proposal: JSONObject?, action: String,
        reason: String, now: Instant = Instant.now(),
    ) {
        if (prefs == null || characterId.isBlank() || action == "silent" || reason.isBlank()) return
        val fields = proposalFields(proposal) ?: return
        val root = snapshot(characterId)
        val previous = root.optJSONArray("failures") ?: JSONArray()
        val pending = entries(root.optJSONArray("questions"))
        val threads = entries(root.optJSONArray("threads"))
        val linked = matching(pending + threads, proposal)
        // An explicit missing/foreign threadId is not a legacy unlinked
        // failure. The executor keeps its actual failure receipt; do not
        // turn it into a free-floating reason to retry this person's interest.
        if (proposal?.optString("threadId")?.isNotBlank() == true && linked == null) return
        val selectedId = linked?.let(::identity).orEmpty()
        val currentQuestion = pending.firstOrNull { identity(it) == selectedId }
        val currentThread = threads.firstOrNull { identity(it) == selectedId }
        val origin = proposal?.optString("sourceEvidenceId").orEmpty().trim()
        // Failure callbacks are executor facts, not a fresh decision to revive
        // an old interest or replace the feedback of a revised inquiry.
        // The successful receipt path already checks this same ownership.
        if (currentQuestion != null) {
            if (origin.isBlank() ||
                normalized(currentQuestion.optString("question")) != normalized(fields[1]) ||
                origin != currentQuestion.optString("observedId") ||
                pendingQuestions(characterId, root).none { identity(it) == selectedId }) return
        } else if (currentThread != null) {
            if (currentThread.optString("status") != "exploring" ||
                normalized(currentThread.optString("question")) != normalized(fields[1]) ||
                (currentThread.optString("observedId").isNotBlank() &&
                    origin != currentThread.optString("observedId"))) return
        }
        val same = entries(previous).firstOrNull {
            it.optString("threadId") == selectedId &&
                normalized(it.optString("topic")) == normalized(fields[0]) &&
                normalized(it.optString("question")) == normalized(fields[1]) &&
                it.optString("action") == action
        }
        val repeats = same?.optInt("repeats", 0)?.plus(1)?.coerceAtMost(5) ?: 1
        root.put("failures", JSONArray().apply {
            val retained = entries(previous)
                .filterNot { it.optString("threadId") == selectedId &&
                    normalized(it.optString("topic")) == normalized(fields[0]) &&
                    normalized(it.optString("question")) == normalized(fields[1]) &&
                    it.optString("action") == action }.takeLast(5)
            retained.forEach { put(it) }
            put(JSONObject().put("threadId", selectedId).put("topic", fields[0])
                .put("question", fields[1]).put("sourceEvidenceId", origin)
                .put("action", action.take(60))
                .put("reason", reason.take(200)).put("repeats", repeats).put("at", now.toString()))
        })
        save(characterId, root)
    }

    // Reuse the recorded first-person reason, never infer one from the topic.
    private fun motivationCue(record: JSONObject): String = record.optString("why").trim()
        .take(120).takeIf { it.isNotBlank() }?.let { "；本人在意的原因=" + it }.orEmpty()

    /** The character may choose a concrete next attempt or abandon the topic. */
    fun pendingDecisionCues(characterId: String): List<String> {
        val state = snapshot(characterId)
        val questions = pendingQuestions(characterId, state)
            .takeLast(2).map { q ->
                "自己仍好奇：" + q.optString("topic").take(60) +
                    "；真正的问题：" + q.optString("question").take(130) + motivationCue(q) +
                    "；threadId=" + identity(q) + "；源事件ID=" + q.optString("observedId") + "；父主题=" + q.optString("parentTopic") +
                    "；此前真实结果=" + previousResult(characterId, state, q).take(120) +
                    "；可以自选是否实践：" + q.optString("nextStep").take(110)
            }
        val ongoing = activeThreads(characterId, state).takeLast(1)
            .map { t ->
                "曾尝试的兴趣：" + t.optString("topic").take(60) +
                    "；仍想知道：" + t.optString("question").take(110) + motivationCue(t) +
                    "；可以选择继续/换办法/放下"
            }
        return (questions + ongoing).distinct().take(3)
    }

    /** Retract dependent subjective questions and objectively confirmed steps together. */
    @Synchronized fun invalidateEvidence(eventId: String) {
        if (eventId.isBlank()) return
        val store = prefs ?: return
        store.all.keys.forEach { characterId ->
            val root = snapshot(characterId)
            var changed = false
            val threads = root.optJSONArray("threads") ?: JSONArray()
            val keptThreads = JSONArray()
            for (i in 0 until threads.length()) {
                val t = threads.optJSONObject(i) ?: continue
                val steps = t.optJSONArray("steps") ?: JSONArray()
                if (steps.length() == 0) {
                    // Pending-only terminal decisions have no action receipt.
                    // Preserve unrelated closures while retracting their own
                    // withdrawn observation; never discard all such records
                    // merely because another thread's evidence was revoked.
                    if (t.optString("observedId") == eventId ||
                        t.optString("parentEvidenceId") == eventId) changed = true
                    else keptThreads.put(t)
                    continue
                }
                val kept = JSONArray()
                for (j in 0 until steps.length()) {
                    val step = steps.optJSONObject(j) ?: continue
                    if (step.optString("evidenceId") == eventId || step.optString("sourceEvidenceId") == eventId) changed = true
                    else kept.put(step)
                }
                // A later explicit dropped/satisfied decision is not the
                // status of the last tool step. Retracting a receipt may roll
                // back the factual progress, but must not turn the character's
                // own terminal choice into an unchosen "exploring" state.
                val terminal = t.optString("status") in setOf("dropped", "satisfied")
                if (kept.length() == 0) {
                    // Keep the terminal decision as a tombstone for delayed
                    // callbacks. An explicitly withdrawn original observation
                    // still retracts a source-only terminal record.
                    if (terminal && t.optString("observedId") != eventId &&
                        t.optString("parentEvidenceId") != eventId) {
                        t.put("steps", kept)
                        keptThreads.put(t)
                    }
                    continue
                }
                if (kept.length() != steps.length()) {
                    t.put("steps", kept)
                    if (!terminal) {
                        val last = kept.optJSONObject(kept.length() - 1) ?: continue
                        t.put("updatedAt", last.optString("at"))
                        listOf("question", "why", "nextStep", "status").forEach {
                            t.put(it, last.optString(it))
                        }
                    }
                }
                keptThreads.put(t)
            }
            val questions = root.optJSONArray("questions") ?: JSONArray()
            val keptQuestions = JSONArray()
            for (i in 0 until questions.length()) {
                val q = questions.optJSONObject(i) ?: continue
                if (q.optString("observedId") == eventId || q.optString("parentEvidenceId") == eventId) changed = true else keptQuestions.put(q)
            }
            val dormant = entries(root.optJSONArray("dormantQuestions"))
            val keptDormant = dormant.filterNot {
                it.optString("observedId") == eventId ||
                    it.optString("parentEvidenceId") == eventId
            }
            if (keptDormant.size != dormant.size) {
                root.put("dormantQuestions", JSONArray().apply { keptDormant.forEach(::put) })
                changed = true
            }
            // A failed attempt is still tied to the observation that inspired it.
            // Editing/deleting that source retracts its retry cue, even if no
            // question or verified step currently references the source.
            // Unlinked legacy failures without a source cannot be inferred away.
            val failures = entries(root.optJSONArray("failures"))
            val keptFailures = failures.filterNot {
                it.optString("sourceEvidenceId") == eventId
            }
            if (keptFailures.size != failures.size) {
                root.put("failures", JSONArray().apply { keptFailures.forEach(::put) })
                changed = true
            }
            if (changed) {
                root.put("threads", keptThreads).put("questions", keptQuestions)
                save(characterId, root)
            }
        }
    }

    /**
     * Cross-surface handoff for chat, phone and meetings. Transient questions are not
     * rewritten as facts or promoted to permanent traits merely by being discussed.
     */
    fun briefContext(characterId: String, now: Instant = Instant.now()): String {
        val root = snapshot(characterId)
        val threads = root.optJSONArray("threads") ?: JSONArray()
        val questions = root.optJSONArray("questions") ?: JSONArray()
        val active = attention(activeThreads(characterId, root), characterId, 2, now)
        val pending = attention(pendingQuestions(characterId, root), characterId, 2, now)
        if (active.isEmpty() && pending.isEmpty()) return ""
        return buildString {
            appendLine("【本人尚未结束的兴趣线索｜内部连续性，不要像报告一样念出来】")
            active.forEach { t ->
                val verified = lastRealStep(characterId, t) ?: return@forEach
                val receipt = verified.optString("receipt")
                appendLine("- 真正尝试过「" + t.optString("topic").take(70) + "」，最近结果=" +
                    receipt.take(120) + "；还想知道=" + t.optString("question").take(110) + motivationCue(t) +
                    "；threadId=" + identity(t) + "；源事件ID=" + verified.optString("evidenceId") +
                    "；可选下一步=" + t.optString("nextStep").take(120))
            }
            pending.forEach { q ->
                appendLine("- 之前看到「" + q.optString("observed").take(110) +
                    "」后对「" + q.optString("topic").take(70) +
                    "」感到好奇：" + q.optString("question").take(105) + motivationCue(q) +
                    "；父主题=" + q.optString("parentTopic") + "；待验证假设=" + q.optString("hypothesis") +
                    "；threadId=" + identity(q) + "；源事件ID=" + q.optString("observedId") + "；可选下一步=" + q.optString("nextStep") +
                    "；此前真实结果=" + previousResult(characterId, root, q).take(120) +
                    "（这个新问题尚未实践，不是客观结论）")
            }
            appendLine(CharacterExplorationContinuity.settlementGuidance)
            appendLine("兴趣影响注意、观点和话题选择，不要因此自动改变当前聊天主题；过去接触到的信息范围以真实记录为限。")
        }.trim()
    }

    private fun attention(items: List<JSONObject>, role: String, limit: Int, now: Instant) =
        CharacterAttentionWorkingSet.select(items, limit, now,
            ProactivePerceptionPolicyStore.get(role).onlinePulseSeconds.toLong(),
            identity = { identity(it) }, theme = { normalized(it.optString("topic")) })

    fun promptSection(
        characterId: String, displayName: String, recentActions: List<String>,
        now: Instant = Instant.now(),
    ): String {
        val profile = com.jiacimu.lulu.data.CharacterDevelopmentStore.effectiveProfile(characterId)
        val learned = CharacterAttentionWorkingSet.select(
            CharacterDevelopmentStore.active(characterId)
                .filter { it.personaField.isBlank() && (it.kind == DevelopmentKind.Interest || it.kind == DevelopmentKind.Preference) }
                .sortedBy { it.createdAt }, 4, now,
            ProactivePerceptionPolicyStore.get(characterId).onlinePulseSeconds.toLong(),
            identity = { it.id }, theme = { it.slot },
        )
        val root = snapshot(characterId)
        val threads = root.optJSONArray("threads") ?: JSONArray()
        val active = attention(activeThreads(characterId, root), characterId, 4, now)
        val questions = root.optJSONArray("questions") ?: JSONArray()
        val unanswered = attention(pendingQuestions(characterId, root), characterId, 3, now)
        val failures = root.optJSONArray("failures") ?: JSONArray()
        val liveQuestions = pendingQuestions(characterId, root)
        val liveThreads = activeThreads(characterId, root)
        val recentFailures = entries(failures).filter { failure ->
            val threadId = failure.optString("threadId")
            if (threadId.isBlank()) true // Legacy failures before an inquiry was saved.
            else (liveQuestions + liveThreads).any { owner ->
                identity(owner) == threadId &&
                    normalized(owner.optString("question")) == normalized(failure.optString("question")) &&
                    (failure.optString("sourceEvidenceId").isBlank() ||
                        owner.optString("observedId").isBlank() ||
                        owner.optString("observedId") == failure.optString("sourceEvidenceId"))
            }
        }.takeLast(3)
        val lived = SharedExperienceTimeline.all(characterId).asReversed().filter {
            it.speaker == displayName && (it.channel.startsWith("独自") ||
                it.channel.startsWith("数字世界") || it.channel.contains("朋友圈") ||
                it.channel.contains("日记") || it.channel.startsWith("现实世界窗口"))
        }.take(4)
        return buildString {
            appendLine("【持续好奇心｜允许新探索、深入、放弃或独处】")
            // The full authored profile is already provided by CharacterRuntime.
            // Repeating the first 230 chars here both wastes tokens and unfairly
            // favors whichever hobby happens to be written first.
            if (profile?.optString("interests")?.isNotBlank() == true)
                appendLine("当前人设中的兴趣与审美都是可以主动探索的起点；结合上方完整的本人设定，不只盯着最近一次用户发言。")
            if (learned.isNotEmpty()) appendLine("反复真实经历形成的兴趣：" +
                learned.joinToString("；") { it.content.take(110) })
            if (unanswered.isNotEmpty()) {
                appendLine("之前由真实观察引发、尚未采取行动的疑问（只是好奇，不等于经历）：")
                unanswered.forEach { q ->
                    appendLine("- threadId=" + identity(q) + "；" + q.optString("topic") + "：" + q.optString("question") + motivationCue(q) +
                        "；当时确实观察到：" + q.optString("observed").take(120) +
                        "；threadId=" + identity(q) + "；源事件ID=" + q.optString("observedId") + "；父主题=" + q.optString("parentTopic") +
                        "；待验证假设=" + q.optString("hypothesis") + "；可能下一步：" + q.optString("nextStep"))
                }
            }
            if (active.isNotEmpty()) {
                appendLine("已经真实行动过、仍可能继续探索的主题：")
                active.forEach { t ->
                    val last = lastRealStep(characterId, t) ?: return@forEach
                    val hours = runCatching {
                        Duration.between(Instant.parse(last.optString("at")), now).toHours()
                    }.getOrDefault(0L).coerceAtLeast(0L)
                    appendLine("- threadId=" + identity(t) + "；" + t.optString("topic") + "；问题=" + t.optString("question") + motivationCue(t) +
                        "；最近真实行动结果=" + last.optString("receipt").take(150) +
                        "；约" + hours + "小时前；可选下一步=" + t.optString("nextStep"))
                }
                appendLine(CharacterExplorationContinuity.settlementGuidance)
            }
            if (recentFailures.isNotEmpty()) {
                appendLine("最近实际尝试未成功的办法（只是失败回执，不代表主题不值得继续）：")
                recentFailures.forEach { f ->
                    appendLine("- " + f.optString("topic") + "：" + f.optString("action") +
                        "；原因=" + f.optString("reason") + "；同类尝试=" + f.optInt("repeats"))
                }
            }
            if (lived.isNotEmpty()) {
                appendLine("最近自己真实经历过的事情：")
                lived.forEach { appendLine("- " + it.channel + "：" +
                    it.evidenceContent.replace(Regex("\\s+"), " ").take(150)) }
            }
            if (recentActions.takeLast(5).count { it == "SILENT" } >= 3)
                appendLine("最近多次安静：若现在真有话想说、想分享或想关心，可以正常发消息，由对方自行决定何时查看和回复；若自己想独处、专注别的事，也可以继续安静，不强制活跃。")
            appendLine("把稳定人设的不同侧面当成可独立产生问题的来源：自己喜欢的知识领域可以在没有任何新用户消息时想到『最近有没有新进展、我哪里还不懂』；自己的幽默、温柔、社交倾向、审美也可能产生完全不同的念头。上次聊天只是一份线索，不是所有想法的唯一起点。")
            appendLine("若真想了解具体外部知识，并且能力提示明确显示已配置且已授权，可在本轮直接用 web_search(search_read) 真正搜读，或按真实手机权限选择 background_phone 在已安装的App内阅读不同经历与评论；需要合适图片素材时选 image_search，但检索结果标题不等于已看见图片。不要因为还没明确列出网址就不敢探索；也不要只说想去查却不提交工具动作。成功回执进入原时间线和学习系统后，再独立判断进一步探索、分享、排进个人日程或放下；未读正文不能声称掌握。")
            appendLine("从兴趣、疑问与真实环境作选择：继续、探索新知、体验、表达、休息都可以。单调感只是可能影响探索意愿的线索，不要求强制出门、搜索或联系；没有兴趣也允许安静。")
        }.trim()
    }
}
