package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Instant

internal data class CharacterStateHistoryRow(
    val key: String, val at: Instant, val title: String, val detail: String,
    val moment: CompanionPresenceState? = null,
    val decisions: List<CharacterRecordProjection.DecisionMoment> = emptyList(),
    val evidenceIds: List<String> = emptyList(),
    val deletionKind: String = "", val deletionKey: String = "",
    val extraDeletions: List<Pair<String, String>> = emptyList(),
    val mergedMomentTimes: List<Instant> = emptyList(),
    /** Display-only: a previously displayed authored voice, not a deleted event. */
    val suppressRepeatedVoice: Boolean = false,
    val suppressRepeatedIdeas: Boolean = false,
    /** Exact source-authored text for causal history, never inferred from UI labels. */
    val authoredVoice: String = "",
    val historyTurnId: String = "",
)

/** One chronological view of the original snapshots, thoughts and decisions. No new persistence. */
internal object CharacterStateHistory {
    const val RECENT_LIMIT = 30
    private const val RECENT_FIELD_LIMIT = 60

    private fun turnOf(row: CharacterStateHistoryRow): String = row.historyTurnId
        .ifBlank { row.moment?.historyTurnId.orEmpty() }
        .ifBlank { row.decisions.map { it.historyTurnId }.filter(String::isNotBlank).distinct().singleOrNull().orEmpty() }

    /** The ordinary history tab is a bounded recent view. No archived data is deleted. */
    fun recentEntries(characterId: String, history: List<CompanionPresenceState>, cutoff: Instant): List<CharacterStateHistoryRow> =
        entries(characterId, history, cutoff,
            mind = CharacterInnerLifeStore.historySnapshot(characterId, RECENT_FIELD_LIMIT),
            maxEntries = RECENT_LIMIT, oldestAt = cutoff.minusSeconds(7L * 24 * 60 * 60))

    fun entries(characterId: String, history: List<CompanionPresenceState>, cutoff: Instant,
        mind: JSONObject = CharacterInnerLifeStore.historySnapshot(characterId, 200),
        decisions: List<CharacterRecordProjection.DecisionMoment> = CharacterRecordProjection.decisions(characterId, cutoff),
        maxEntries: Int = Int.MAX_VALUE,
        oldestAt: Instant = Instant.MIN,
    ): List<CharacterStateHistoryRow> {
        fun inWindow(at: Instant) = !at.isAfter(cutoff) && !at.isBefore(oldestAt)
        // The "此刻" panel is a recent preview, not the source of truth.
        // Select candidates before the costly history/evidence joins rather
        // than building hundreds of cards and throwing them away afterward.
        val visibleHistory = if (maxEntries == Int.MAX_VALUE) history else history
            .asSequence().filter { inWindow(it.updatedAt) }
            .sortedByDescending { it.updatedAt }
            .take(maxEntries.coerceAtLeast(1) * 3).toList()
        val visibleDecisions = if (maxEntries == Int.MAX_VALUE) decisions else decisions
            .asSequence().filter { inWindow(it.at) }
            .sortedByDescending { it.at }
            .take(maxEntries.coerceAtLeast(1) * 3).toList()
        // Validate all candidate source IDs in batches before joining the cards.
        // eventsByIds retains the same character and withdrawal/privacy checks.
        val fields = listOf("causalTransitions" to "at", "thoughts" to "at",
            "emotionHistory" to "startedAt", "openConcerns" to "updatedAt",
            "closedConcerns" to "closedAt")
        val evidenceIds = buildSet<String> {
            for ((field, timeField) in fields) {
                val items = mind.optJSONArray(field) ?: continue
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val at = runCatching { Instant.parse(item.optString(timeField)) }.getOrNull() ?: continue
                    if (inWindow(at)) item.optString("evidenceId").takeIf(String::isNotBlank)?.let { add(it) }
                }
            }
        }
        val validEvidence = SharedExperienceTimeline.eventsByIds(characterId, evidenceIds).mapTo(hashSetOf()) { it.id }
        val rows = mutableListOf<CharacterStateHistoryRow>()
        val consumed = mutableSetOf<String>()
        PresenceHistoryPresentation.entries(visibleHistory.filter { inWindow(it.updatedAt) }).forEach { entry ->
            val moment = entry.state
            val linked = visibleDecisions.filter { decision ->
                decision.id !in consumed && when {
                    moment.historyTurnId.isNotBlank() && decision.historyTurnId.isNotBlank() ->
                        moment.historyTurnId == decision.historyTurnId
                    else -> decision.at == moment.updatedAt ||
                        (moment.provenanceId.isNotBlank() && decision.evidenceId == moment.provenanceId &&
                            kotlin.math.abs(java.time.Duration.between(decision.at, moment.updatedAt).toMillis()) <= 2_000)
                }
            }
            consumed += linked.map { it.id }
            val detail = listOfNotNull(
                moment.innerThought.takeIf(String::isNotBlank),
                // A/B labels are intentionally allowed to echo a full voice:
                // concise choices and their narrative are different functions.
                CharacterMomentSnapshot.visibleReflection(moment.momentReflection)
                    .takeIf(String::isNotBlank)?.lineSequence()?.joinToString("\n") { "想法：$it" },
                entry.status.takeIf(String::isNotBlank)?.let { "状态：$it" },
                entry.gesture.takeIf(String::isNotBlank)?.let { "动作：$it" },
            ).joinToString("\n")
            rows += CharacterStateHistoryRow("moment:${moment.updatedAt}", moment.updatedAt,
                entry.mood.ifBlank { "当时的心声与状态" }, detail, moment, linked,
                (linked.map { it.evidenceId } + moment.provenanceId)
                    .filter(String::isNotBlank).distinct(), "moment")
        }
        visibleDecisions.filter { inWindow(it.at) && it.id !in consumed }.forEach { decision ->
            rows += CharacterStateHistoryRow("decision:${decision.id}", decision.at, decision.action, "",
                decisions = listOf(decision), evidenceIds = listOf(decision.evidenceId).filter(String::isNotBlank),
                deletionKind = "decision", deletionKey = decision.id)
        }
        val transitions = mind.optJSONArray("causalTransitions")
        val transitionStart = if (maxEntries == Int.MAX_VALUE) 0 else
            ((transitions?.length() ?: 0) - maxEntries.coerceAtLeast(1) * 3).coerceAtLeast(0)
        for (index in transitionStart until (transitions?.length() ?: 0)) {
            val change = transitions?.optJSONObject(index) ?: continue
            val at = runCatching { Instant.parse(change.optString("at")) }.getOrNull() ?: continue
            if (!inWindow(at)) continue
            val evidenceId = change.optString("evidenceId")
            if (evidenceId.isBlank() || evidenceId !in validEvidence) continue
            val delta = change.optJSONObject("stateDelta")
            val concurrentIdeas = change.optJSONObject("appraisal")?.optJSONArray("privateIdeas")
            val ideaLines = (0 until (concurrentIdeas?.length() ?: 0))
                .mapNotNull { i -> CharacterMomentSnapshot.privateIdeaText(concurrentIdeas?.opt(i))
                    .takeIf(String::isNotBlank) }
                .distinct().map { "想法：$it" }
            val parts = listOfNotNull(
                change.optString("innerThought").takeIf(String::isNotBlank),
                delta?.optString("selfCorrection")?.takeIf(String::isNotBlank)?.let { "想调整：$it" },
                delta?.optJSONObject("social")?.optString("interpretation")?.takeIf(String::isNotBlank)
                    ?.let { "当时怎样理解这段关系：$it" },
                change.optJSONObject("appraisal")?.optString("tension")?.takeIf(String::isNotBlank)
                    ?.let { "仍在权衡：$it" },
            )
            val authoredParts = parts + ideaLines
            if (authoredParts.isEmpty()) continue
            // The reflection writer and the presence writer can persist
            // the SAME causal event a few seconds apart. Evidence identity,
            // not identical wall-clock timestamps, determines ownership.
            val incomingVoice = change.optString("innerThought").trim()
            val incomingTurn = change.optString("historyTurnId")
            val existing = rows.indices.filter { rowIndex ->
                val row = rows[rowIndex]
                val rowTurn = turnOf(row)
                if (incomingTurn.isNotBlank() && rowTurn.isNotBlank())
                    return@filter incomingTurn == rowTurn
                val elapsed = kotlin.math.abs(java.time.Duration.between(row.at, at).toMillis())
                val currentVoice = sourceVoice(row)
                val compatibleVoice = incomingVoice.isBlank() || currentVoice.isBlank() ||
                    incomingVoice == currentVoice || incomingVoice.startsWith(currentVoice) ||
                    currentVoice.startsWith(incomingVoice)
                // Same trigger is not the same authored turn. Never append a
                // later independently authored monologue as an earlier idea.
                compatibleVoice && (row.at == at ||
                    (evidenceId in row.evidenceIds || row.moment?.provenanceId == evidenceId) &&
                    elapsed <= 20_000)
            }.minByOrNull { kotlin.math.abs(java.time.Duration.between(rows[it].at, at).toMillis()) } ?: -1
            if (existing >= 0) {
                val row = rows[existing]
                val voice = row.moment?.innerThought.orEmpty()
                val added = authoredParts.filterNot { part ->
                    row.detail.contains(part) ||
                        (!part.startsWith("想法：") && voice.isNotBlank() &&
                            CharacterHeartVoicePolicy.sameMeaning(part, voice))
                }
                rows[existing] = row.copy(detail = (listOf(row.detail) + added)
                    .filter(String::isNotBlank).joinToString("\n"), evidenceIds = (row.evidenceIds + evidenceId).distinct(),
                    extraDeletions = (row.extraDeletions + ("transition" to "$evidenceId|$at")).distinct(),
                    authoredVoice = row.authoredVoice.ifBlank { change.optString("innerThought") },
                    historyTurnId = turnOf(row).ifBlank { incomingTurn })
            } else rows += CharacterStateHistoryRow("transition:$at:$index", at, "当时的感想与取舍",
                authoredParts.joinToString("\n"), evidenceIds = listOf(evidenceId),
                deletionKind = "transition", deletionKey = evidenceId,
                authoredVoice = change.optString("innerThought"), historyTurnId = incomingTurn)
        }
        fun collect(array: String, timeField: String, kind: String, keyField: String,
                    describe: (JSONObject) -> Pair<String, String>) {
            val items = mind.optJSONArray(array) ?: return
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val at = runCatching { Instant.parse(item.optString(timeField)) }.getOrNull() ?: continue
                // In particular, never show an old message today's revised concern text.
                if (!inWindow(at)) continue
                val evidence = item.optString("evidenceId")
                if (evidence.isNotBlank() && evidence !in validEvidence) continue
                val (title, detail) = describe(item)
                if (detail.isBlank()) continue
                val existing = rows.indexOfFirst { row ->
                    row.at == at || (evidence.isNotBlank() && evidence in row.evidenceIds &&
                        kotlin.math.abs(java.time.Duration.between(row.at, at).toMillis()) <= 60_000)
                }
                if (existing >= 0) {
                    val row = rows[existing]
                    val alreadyExpressed = row.detail.contains(detail) ||
                        CharacterHeartVoicePolicy.sameMeaning(detail, row.moment?.innerThought.orEmpty()) ||
                        (kind == "emotion" && (title == row.title ||
                            CharacterHeartVoicePolicy.sameMeaning(title, row.title)))
                    rows[existing] = row.copy(
                        detail = if (alreadyExpressed) row.detail
                            else listOf(row.detail, "$title：$detail").filter(String::isNotBlank).joinToString("\n"),
                        evidenceIds = (row.evidenceIds + evidence).filter(String::isNotBlank).distinct(),
                        extraDeletions = (row.extraDeletions + (kind to if (kind == "emotion")
                            "$at|${item.optString(keyField)}" else item.optString(keyField))).distinct())
                    continue
                }
                rows += CharacterStateHistoryRow("$kind:$at:$index", at, title, detail,
                    evidenceIds = listOf(evidence).filter(String::isNotBlank),
                    deletionKind = kind, deletionKey = item.optString(keyField))
            }
        }
        collect("thoughts", "at", "thought", "thought") { "当时的念头" to it.optString("thought") }
        collect("emotionHistory", "startedAt", "emotion", "feeling") {
            it.optString("feeling").ifBlank { "当时的感受" } to
                listOf(it.optString("feeling"), it.optString("cause")).filter(String::isNotBlank).joinToString(" · ")
        }
        collect("openConcerns", "updatedAt", "concern", "id") {
            "当时挂心的事" to listOf(it.optString("focus"), it.optString("whyItMatters"))
                .filter(String::isNotBlank).joinToString("\n")
        }
        collect("closedConcerns", "closedAt", "closure", "id") {
            "一段心事的结束" to listOf(it.optString("focus"), it.optString("resolution"))
                .filter(String::isNotBlank).joinToString("\n")
        }
        val visible = compactRepeatedMoments(rows.distinctBy { it.key })
            .sortedWith(compareByDescending<CharacterStateHistoryRow> { it.at }.thenBy { it.key })
        return suppressRepeatedNarration(visible.take(maxEntries.coerceAtLeast(0)))
    }


    /**
     * A single authored heart voice may have several projections: a presence
     * snapshot, a causal transition and a decision record. Older versions also
     * saved near-identical snapshots seconds apart. Collapse those *read-only*
     * projections, not their underlying evidence, and never collapse distinct
     * changes merely because they occurred in the same minute.
     */
    private val narrativeFactLabels = setOf("状态", "动作", "想法", "当时的念头",
        "仍在权衡", "想调整", "当时怎样理解这段关系", "当时挂心的事", "缘由", "结果")

    /** Extract the WHOLE original voice, not only its first paragraph. A full
     * transition can be multiline and later diverge from a shared opening.
     * Explicit source text wins over any legacy display-only inference. */
    private fun sourceVoice(row: CharacterStateHistoryRow): String {
        // A standalone structured "thought" is an impulse, NOT authored
        // private narration. Legacy rows stored its text without a "想法："
        // prefix; treating that as an inner voice creates a false heart voice
        // and can wrongly deduplicate a real causal transition nearby.
        if (row.deletionKind == "thought" && row.moment == null &&
            row.authoredVoice.isBlank()) return ""
        val snapshotVoice = row.moment?.innerThought?.trim().orEmpty()
        val causalVoice = row.authoredVoice.trim()
        // Old presence snapshots may store only a prefix of the same source
        // author's fuller voice. Prefer the full, explicitly owned version
        // ONLY when it is a verbatim extension of that snapshot.
        if (causalVoice.isNotBlank() && snapshotVoice.isNotBlank() &&
            causalVoice.length > snapshotVoice.length && causalVoice.startsWith(snapshotVoice)) {
            return causalVoice
        }
        if (snapshotVoice.isNotBlank()) return snapshotVoice
        if (causalVoice.isNotBlank()) return causalVoice
        val lines = row.detail.lines().map(String::trim).filter(String::isNotBlank)
        // A legacy pure thought/voice has no field labels. The first labelled
        // section ends the authored prose. Never promote an idea continuation
        // into a second voice when the row started with structured metadata.
        return lines.takeWhile { it.substringBefore('：') !in narrativeFactLabels }.joinToString("\n")
    }

    internal fun compactRepeatedMoments(input: List<CharacterStateHistoryRow>): List<CharacterStateHistoryRow> {
        val output = mutableListOf<CharacterStateHistoryRow>()
        fun voiceOf(row: CharacterStateHistoryRow): String = sourceVoice(row)
        fun equivalent(a: String, b: String) =
            a.isNotBlank() && b.isNotBlank() && CharacterHeartVoicePolicy.sameMeaning(a, b)
        fun supportingDeletion(row: CharacterStateHistoryRow): Pair<String, String>? =
            when (row.deletionKind) {
                "transition" -> "transition" to "${row.deletionKey}|${row.at}"
                "emotion" -> "emotion" to "${row.at}|${row.deletionKey}"
                "thought", "concern", "closure" -> row.deletionKind to row.deletionKey
                else -> null
            }
        // A "moment" is one authored psychological/decision event, not one
        // JSON record. Build ONE read-only card from its projections.
        for (row in input.sortedBy { it.at }) {
            val same = output.indexOfLast { old ->
                val oldTurn = turnOf(old)
                val newTurn = turnOf(row)
                if (oldTurn.isNotBlank() && newTurn.isNotBlank())
                    return@indexOfLast oldTurn == newTurn
                val elapsedMs = kotlin.math.abs(java.time.Duration.between(old.at, row.at).toMillis())
                val nearby = elapsedMs <= 120_000
                // A later independent decision can reference the SAME old
                // evidence. Do not swallow it just because the IDs match.
                val sameExecutionWindow = elapsedMs <= 20_000
                val overlap = old.evidenceIds.any { it.isNotBlank() && it in row.evidenceIds }
                val oldVoice = voiceOf(old)
                val nextVoice = voiceOf(row)
                // A broad semantic match is sufficient to attach another
                // projection of one authored event, but not to erase two
                // independently authored presence moments. Different thoughts
                // sharing a template or subject must remain separate.
                val independentMoments = old.moment != null && row.moment != null
                // Similar topics or a shared opening do not prove two
                // independent authored thoughts are the same. Semantic
                // overlap is only used to join a causal projection to a
                // presence snapshot from that SAME real event.
                val sameVoice = equivalent(oldVoice, nextVoice) &&
                    (oldVoice == nextVoice || (sameExecutionWindow && overlap &&
                        !independentMoments &&
                        (old.moment != null || row.moment != null)))
                val fingerprint = old.moment?.innerThoughtFingerprint.orEmpty()
                val sameFingerprint = fingerprint.isNotBlank() &&
                    fingerprint == row.moment?.innerThoughtFingerprint
                // A decision's supporting projection may share a source event
                // with the actual presence moment. Different actual voices
                // remain independent even when they are close together.
                val isSupportingProjection = sameExecutionWindow && overlap &&
                    (old.moment == null || row.moment == null) &&
                    // A separately authored causal voice is not a supporting
                    // thought, even when both turns refer to the same trigger.
                    (old.authoredVoice.isBlank() && row.authoredVoice.isBlank() ||
                        oldVoice.isBlank() || nextVoice.isBlank() ||
                        oldVoice == nextVoice || oldVoice.startsWith(nextVoice) ||
                        nextVoice.startsWith(oldVoice)) &&
                    // A tool receipt with no heart voice is a supporting
                    // projection. TWO independent authored causal voices are
                    // not, even if they reference the same triggering event.
                    (old.moment != null || row.moment != null ||
                        oldVoice.isBlank() || nextVoice.isBlank())
                // Two different inner voices about the same source are genuine
                // changes, not duplicates. Do not merge merely by clock minute.
                val sameIdeas = old.moment?.momentReflection.orEmpty() == row.moment?.momentReflection.orEmpty()
                // A causal fingerprint is shared provenance, not identity of
                // independent thoughts. Do not accumulate successive idea lists.
                val sameIndependentMoment = !independentMoments ||
                    (oldVoice == nextVoice && sameIdeas)
                nearby && sameIndependentMoment &&
                    (sameVoice || (sameFingerprint && oldVoice == nextVoice) || isSupportingProjection)
            }
            if (same < 0) {
                output += row
                continue
            }
            val old = output[same]
            val preferred = when {
                row.moment != null && old.moment == null -> row
                row.moment == null && old.moment != null -> old
                voiceOf(row).length > voiceOf(old).length -> row
                else -> old
            }
            val other = if (preferred === row) old else row
            val mergedText = preferred.detail.lines().filter(String::isNotBlank).toMutableList()
            for (part in other.detail.lines().filter(String::isNotBlank)) {
                val partValue = part.substringAfter('：', part).trim()
                val echo = mergedText.any { existing ->
                    existing == part || existing.contains(part) || part.contains(existing) ||
                        equivalent(existing.substringAfter('：', existing).trim(), partValue)
                }
                if (!echo) mergedText += part
            }
            val allMomentTimes = (listOfNotNull(old.moment?.updatedAt, row.moment?.updatedAt) +
                old.mergedMomentTimes + row.mergedMomentTimes).distinct()
            output[same] = preferred.copy(
                detail = mergedText.joinToString("\n"),
                decisions = (old.decisions + row.decisions).distinctBy { it.id },
                evidenceIds = (old.evidenceIds + row.evidenceIds).distinct(),
                extraDeletions = (old.extraDeletions + row.extraDeletions +
                    listOfNotNull(supportingDeletion(other))).distinct(),
                mergedMomentTimes = allMomentTimes.filter { it != preferred.moment?.updatedAt },
                // The preferred presence row might carry only the shortened
                // voice. Preserve the original causal author's full text for
                // the read-only projection even when this row wins the merge.
                historyTurnId = turnOf(preferred).ifBlank { turnOf(other) },
                authoredVoice = listOf(preferred.authoredVoice, other.authoredVoice)
                    .maxByOrNull(String::length).orEmpty(),
            )
        }
        return output
    }

    /**
     * Causal thoughts are saved before an external tool runs; presence and
     * decision snapshots can be saved minutes later. They are separate facts
     * carrying one authored voice. Preserve every record and action, and omit
     * only the already-shown narrative from the read-only history projection.
     */
    internal fun suppressRepeatedNarration(input: List<CharacterStateHistoryRow>): List<CharacterStateHistoryRow> {
        data class Seen(val at: Instant, val voice: String, val ideas: List<String>,
                        val evidenceIds: Set<String>)
        val seen = mutableListOf<Seen>()
        val output = mutableMapOf<String, CharacterStateHistoryRow>()
        fun normalize(text: String): String = text.lowercase().filter(Char::isLetterOrDigit)
        for (row in input.sortedWith(compareBy<CharacterStateHistoryRow> { it.at }.thenBy { it.key })) {
            val shown = display(row)
            val voice = normalize(shown.voice)
            if (voice.length < 48) {
                output[row.key] = row
                continue
            }
            val duplicate = seen.asReversed().firstOrNull { prior ->
                val minutes = java.time.Duration.between(prior.at, row.at).toMinutes()
                val commonEvidence = row.evidenceIds.any { it.isNotBlank() && it in prior.evidenceIds }
                // Presence projections can trim a 600-character authored voice
                // to 140 characters and lose the source ID. A long, verbatim
                // prefix of an earlier voice is still that SAME text, not a
                // newly authored inner life event. Suppress only the later
                // shorter copy; a later extended/new thought stays visible.
                val exactTruncatedCopy = voice.length >= 120 &&
                    prior.voice.length > voice.length && prior.voice.startsWith(voice)
                minutes in 0L..15L && (voice == prior.voice || exactTruncatedCopy ||
                    (commonEvidence && voice.length >= 80 &&
                        prior.voice.length >= voice.length && prior.voice.startsWith(voice)))
            }
            if (duplicate == null) {
                seen += Seen(row.at, voice, shown.otherThoughts.map { normalize(it.second) },
                    row.evidenceIds.toSet())
                output[row.key] = row
            } else {
                val ideas = shown.otherThoughts.map { normalize(it.second) }
                output[row.key] = row.copy(
                    suppressRepeatedVoice = true,
                    suppressRepeatedIdeas = ideas.isNotEmpty() && ideas == duplicate.ideas,
                )
            }
        }
        return input.map { output[it.key] ?: it }
    }

    /** A single read model for the "此刻" card; persisted data remains owned by
     * its original stores. Every section needs distinct information, not a
     * renamed copy of the same inner monologue. */
    internal data class MomentDisplay(
        val voice: String,
        val mood: String,
        val status: String,
        val gesture: String,
        val otherThoughts: List<Pair<String, String>>,
    )

    internal fun display(row: CharacterStateHistoryRow): MomentDisplay {
        val lines = row.detail.lines().map(String::trim).filter(String::isNotBlank)
        val labels = narrativeFactLabels
        val rawVoice = sourceVoice(row)
        val voice = if (row.suppressRepeatedVoice) "" else rawVoice
        val mood = row.moment?.mood.orEmpty()
            .split(Regex("\\s*[·•；;]+\\s*")).map(String::trim)
            .filter(String::isNotBlank).distinct().joinToString(" · ")
        val status = lines.firstOrNull { it.startsWith("状态：") }
            ?.removePrefix("状态：").orEmpty()
        val gesture = lines.firstOrNull { it.startsWith("动作：") }
            ?.removePrefix("动作：").orEmpty()
        // These are the A/B impulses the character entertained. Analysis,
        // execution reasons, uncertainties and audit results remain available
        // in their original causal/evidence records; they are not extra voices.
        val extras = mutableListOf<Pair<String, String>>()
        if (row.deletionKind == "thought" && row.moment == null &&
            row.authoredVoice.isBlank() && row.detail.isNotBlank()) {
            CharacterMomentSnapshot.privateIdeaText(row.detail).takeIf(String::isNotBlank)
                ?.let { extras += "想法" to it }
        }
        var readingLegacyIdea = false
        for (line in lines) {
            val label = line.substringBefore('：')
            if (label in setOf("想法", "当时的念头")) {
                readingLegacyIdea = true
            } else if (label in labels) {
                readingLegacyIdea = false
                continue
            } else if (rawVoice.lines().any { it.trim() == line } ||
                (rawVoice.isNotBlank() && line.length >= 24 && rawVoice.contains(line))) {
                // In older rows a short presence excerpt and its full causal
                // original were both appended to detail. The excerpt is not
                // an independent A/B idea. Never duplicate it below the
                // restored complete heart voice.
                readingLegacyIdea = false
                continue
            } else if (!line.contains('：') && row.moment != null) {
                // Old cards appended a second private thought as plain prose.
                // Preserve it as an idea, not as an invented second voice.
                readingLegacyIdea = true
            } else {
                readingLegacyIdea = false
                continue
            }
            if (!readingLegacyIdea) continue
            val content = CharacterMomentSnapshot.privateIdeaText(
                if (label in setOf("想法", "当时的念头"))
                    line.substringAfter('：').trim() else line)
            if (content.isBlank() || extras.any {
                    CharacterHeartVoicePolicy.sameMeaning(it.second, content)
                }) continue
            extras += "想法" to content
        }
        return MomentDisplay(voice, mood, status, gesture,
            if (row.suppressRepeatedIdeas) emptyList() else extras)
    }

    fun delete(characterId: String, row: CharacterStateHistoryRow) {
        row.mergedMomentTimes.forEach { CompanionPresenceStore.deleteMoment(characterId, it) }
        row.decisions.forEach { CharacterInnerLifeStore.forgetDecision(characterId, it.id) }
        fun remove(kind: String, key: String) { when (kind) {
            "moment" -> row.moment?.let { CompanionPresenceStore.deleteMoment(characterId, it.updatedAt) }
            "thought" -> CharacterInnerLifeStore.forgetExactThought(characterId, key)
            "emotion" -> {
                val stamped = key.substringBefore('|', "")
                val exactAt = runCatching { Instant.parse(stamped) }.getOrNull()
                CharacterInnerLifeStore.forgetPrivateEmotion(characterId,
                    (exactAt ?: row.at).toString(), if (exactAt == null) key else key.substringAfter('|'))
            }
            "concern" -> CharacterInnerLifeStore.deletePrivateConcern(characterId, key)
            "closure" -> CharacterInnerLifeStore.forgetClosedConcern(characterId, key)
            "transition" -> {
                val exactAt = runCatching { Instant.parse(key.substringAfterLast('|')) }.getOrNull()
                CharacterInnerLifeStore.forgetTransition(characterId,
                    if (exactAt == null) key else key.substringBeforeLast('|'), exactAt ?: row.at)
            }
        } }
        row.extraDeletions.forEach { (kind, key) -> remove(kind, key) }
        remove(row.deletionKind, row.deletionKey)
    }
}
