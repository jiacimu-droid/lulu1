package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class DevelopmentKind(val label: String) {
    Interest("兴趣"), Preference("偏好"), Habit("习惯"),
    UserPreference("用户的偏好"), UserHabit("用户的习惯"),
    UserFact("主人告诉我的事实"), UserImpression("对主人的待证实印象"),
    ExpressionHabit("表达习惯"), Judgment("判断"),
    SituationalPattern("情境反应倾向"), NarrativeMeaning("叙事意义"),
    RelationshipRoutine("相处方式"), VerifiedMethod("验证过的方法");

    internal val isOwnerKnowledge: Boolean
        get() = this == UserPreference || this == UserHabit || this == UserFact || this == UserImpression
}

data class DevelopmentRecord(
    val id: String,
    val characterId: String,
    val slot: String,
    val kind: DevelopmentKind,
    val content: String,
    val confidence: Double,
    val evidence: Map<String, Long>,
    val counterEvidence: Map<String, Long>,
    val version: Int,
    val createdAt: Instant,
    val active: Boolean = true,
    val personaSnapshot: String = "",
    val maturity: DevelopmentMaturity = DevelopmentMaturity.Emerging,
    val selfRevisionReason: String = "",
    val personaField: String = "",
    val fieldBase: String = "",
    val previousFieldValue: String = "",
)

/** Version ledger for learned experience and the current authorized personality fields. */
object CharacterDevelopmentStore {
    private var prefs: android.content.SharedPreferences? = null
    private var records = emptyList<DevelopmentRecord>()
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions: kotlinx.coroutines.flow.StateFlow<Long> = changes

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("lulu_character_development", Context.MODE_PRIVATE)
        val array = runCatching { JSONArray(prefs?.getString("records", "[]")) }.getOrDefault(JSONArray())
        records = (0 until array.length()).mapNotNull { index ->
            runCatching {
                val item = array.getJSONObject(index)
                DevelopmentRecord(item.getString("id"), item.getString("characterId"), item.getString("slot"),
                    DevelopmentKind.valueOf(item.getString("kind")), item.getString("content"), item.getDouble("confidence"),
                    readEvidence(item.getJSONObject("evidence")), readEvidence(item.getJSONObject("counterEvidence")),
                    item.getInt("version"), Instant.parse(item.getString("createdAt")), item.optBoolean("active", true),
                    item.optString("personaSnapshot"),
                    runCatching { DevelopmentMaturity.valueOf(item.optString("maturity")) }.getOrElse {
                        if (item.optDouble("confidence", 0.0) >= 0.75) DevelopmentMaturity.Established
                        else DevelopmentMaturity.Emerging
                    }, item.optString("selfRevisionReason"), item.optString("personaField"),
                    item.optString("fieldBase"), item.optString("previousFieldValue"))
            }.getOrNull()
        }
    }

    @Synchronized
    fun history(characterId: String): List<DevelopmentRecord> = records.filter { it.characterId == characterId }

    internal fun authorizedPersonaSnapshots(characterId: String): Set<String> {
        val current = CharacterRuntime.personaConstraintSnapshot(characterId)
        val saved = CharacterLifeStore.state(characterId)
        val migrations = listOf(
            saved.optString("jiangDuLanguagePreviousConstraints") to
                saved.optString("jiangDuLanguageCurrentConstraints"),
            saved.optString("jiangDuUnifiedPreviousConstraints") to
                saved.optString("jiangDuUnifiedCurrentConstraints"),
            saved.optString("jiangDuV8PreviousConstraints") to
                saved.optString("jiangDuV8CurrentConstraints"),
        )
        val authorized = linkedSetOf(current)
        var changed: Boolean
        do {
            changed = false
            migrations.forEach { (from, into) ->
                if (from.isNotBlank() && into in authorized && authorized.add(from)) changed = true
            }
        } while (changed)
        return authorized
    }

    fun active(characterId: String): List<DevelopmentRecord> {
        val profile = CharacterLifeStore.state(characterId).optJSONObject("profile")
        val candidates = history(characterId).filter { record ->
            record.active && (record.personaField.isBlank() ||
                (record.personaField in revisableFields && profile?.optString(record.personaField).orEmpty() == record.fieldBase))
        }
        return withCurrentEvidence(characterId, candidates)
    }

    private fun withCurrentEvidence(
        characterId: String,
        records: List<DevelopmentRecord>,
        unavailable: Set<String> = emptySet(),
    ): List<DevelopmentRecord> {
        val candidates = records.map { it to (it.evidence + it.counterEvidence) }
        val ids = candidates.flatMap { it.second.keys }.filterNot(unavailable::contains)
        val events = SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.eventsByIds(characterId, ids),
        )
        val revisions = events.associate { it.id to it.revision }
        // Owner-knowledge recall shares the validity boundary of ordinary
        // memory. A corrected conversation cannot keep surfacing by way of
        // a previously consolidated impression of the user.
        val visible = if (records.none { it.kind.isOwnerKnowledge }) emptySet() else
            com.jiacimu.lulu.LuluRepositories.memory.filterRawRecall(events).mapTo(hashSetOf(), SharedTimelineEvent::id)
        return candidates.mapNotNull { (record, evidence) ->
            record.takeIf {
                evidence.all { (id, revision) ->
                    id !in unavailable && revisions[id.trim()] == revision &&
                        (!record.kind.isOwnerKnowledge || id.trim() in visible)
                }
            }
        }
    }

    /** Explicitly authored personality revisions share the same evidence and version ledger.
     * Owner-authored identity and profile are never overwritten. */
    val evolutionKinds = setOf(DevelopmentKind.Interest, DevelopmentKind.Preference,
        DevelopmentKind.Habit, DevelopmentKind.ExpressionHabit, DevelopmentKind.Judgment,
        DevelopmentKind.SituationalPattern, DevelopmentKind.RelationshipRoutine)

    fun evolutionAllowed(characterId: String, kind: DevelopmentKind): Boolean =
        kind in evolutionKinds && prefs?.getBoolean("evolution:$characterId:${kind.name}", true) == true

    @Synchronized
    fun setEvolutionAllowed(characterId: String, kind: DevelopmentKind, allowed: Boolean) {
        if (kind !in evolutionKinds) return
        check(prefs?.edit()?.putBoolean("evolution:$characterId:${kind.name}", allowed)?.commit() == true)
        changes.value += 1
    }

    // Authorization is per role, opt-in, and freezes future writes only.
    fun personaEditingAllowed(characterId: String): Boolean =
        prefs?.getBoolean("persona-edit:$characterId", false) == true

    @Synchronized
    fun setPersonaEditingAllowed(characterId: String, allowed: Boolean) {
        check(prefs?.edit()?.putBoolean("persona-edit:$characterId", allowed)?.commit() == true)
        changes.value += 1
    }

    internal val revisableFields = linkedMapOf(
        "interests" to DevelopmentKind.Interest, "speechHabits" to DevelopmentKind.ExpressionHabit,
        "expression" to DevelopmentKind.Preference, "perception" to DevelopmentKind.Judgment,
        "conflict" to DevelopmentKind.SituationalPattern,
        "contrastTriggers" to DevelopmentKind.SituationalPattern, "care" to DevelopmentKind.RelationshipRoutine,
        "respect" to DevelopmentKind.RelationshipRoutine, "social" to DevelopmentKind.RelationshipRoutine,
        "attachment" to DevelopmentKind.RelationshipRoutine, "traits" to DevelopmentKind.Judgment,
        "motives" to DevelopmentKind.Judgment, "cognitiveStyle" to DevelopmentKind.Judgment,
    )

    // Keep old revisions readable for audit; models may only revise fields
    // that the current profile editor and prompt actually consume.
    internal val writablePersonaFields = revisableFields.filterKeys { key ->
        CharacterProfileSchema.fields.any { it.key == key }
    }

    internal fun currentFieldRevisions(
        characterId: String,
        unavailable: Set<String> = emptySet(),
        profile: JSONObject? = CharacterLifeStore.state(characterId).optJSONObject("profile"),
    ): Map<String, DevelopmentRecord> {
        val candidates = history(characterId).filter { row ->
            row.active && row.personaField in revisableFields &&
                profile?.optString(row.personaField).orEmpty() == row.fieldBase
        }
        return withCurrentEvidence(characterId, candidates, unavailable)
            .groupBy { it.personaField }.mapValues { (_, rows) -> rows.maxByOrNull { it.version }!! }
    }

    internal fun effectiveProfile(
        characterId: String,
        unavailable: Set<String> = emptySet(),
        profile: JSONObject? = CharacterLifeStore.state(characterId).optJSONObject("profile"),
    ): JSONObject {
        val revisions = currentFieldRevisions(characterId, unavailable, profile)
        if (revisions.isEmpty()) return profile ?: JSONObject()
        val result = JSONObject()
        profile?.let { raw -> raw.keys().forEach { key -> result.put(key, raw.opt(key)) } }
        revisions.forEach { (field, row) -> result.put(field, row.content) }
        return result
    }

    /** User edits win even when restoring the exact original baseline. No other fields or memories are retired. */
    @Synchronized
    internal fun retireFieldForOwnerEdit(characterId: String, field: String) {
        // The owner may also replace an older, unstructured tendency of the
        // same kind. Leave unrelated learning and all original evidence intact.
        val legacyKind = when (field) {
            "speechHabits" -> DevelopmentKind.ExpressionHabit
            "interests" -> DevelopmentKind.Interest
            else -> null
        }
        fun superseded(record: DevelopmentRecord): Boolean =
            record.characterId == characterId && record.active &&
                (record.personaField == field ||
                    (record.personaField.isEmpty() && record.kind == legacyKind))
        if (records.any(::superseded)) {
            save(records.map { if (superseded(it)) it.copy(active = false) else it })
        }
    }

    /** One atomic field version in the existing ledger. No append-only prompt overlay.
     * The original editable baseline is preserved for withdrawal and source invalidation.
     */
    @Synchronized
    internal fun revisePersonaField(characterId: String, field: String, replacement: String,
        reason: String, evidenceIds: List<String>, counterIds: List<String>, expectedBefore: String,
        expectedPersona: String, expectedRevisions: Map<String, Long>): Boolean {
        val kind = writablePersonaFields[field] ?: return false
        if (!personaEditingAllowed(characterId) || !evolutionAllowed(characterId, kind) ||
            replacement.isBlank() || replacement.length > 1500 || reason.isBlank() || reason.length > 500 ||
            evidenceIds.isEmpty() || CharacterRuntime.personaConstraintSnapshot(characterId) != expectedPersona) return false
        val ids = (evidenceIds + counterIds).distinct()
        val events = SharedExperienceTimeline.eventsByIds(characterId, ids)
        if (events.size != ids.size || events.any { expectedRevisions[it.id] != it.revision }) return false
        val evidence = events.filter { it.id in evidenceIds }
        val independent = independentDevelopmentExposures(evidence)
        // One meaningful witnessed event can justify a deliberate practical correction.
        // Deeper personality changes require broader evidence, never an identity rewrite.
        val minimum = if (field in setOf("traits", "motives", "attachment", "cognitiveStyle", "interests")) 3 else 1
        if (independent.size < minimum) return false
        if (evidenceIds.any { it in counterIds }) return false
        val before = effectiveProfile(characterId).optString(field)
        if (before != expectedBefore || replacement.trim() == before.trim()) return false
        val raw = CharacterLifeStore.state(characterId).optJSONObject("profile")?.optString(field).orEmpty()
        val slot = "persona-field:$field"
        val prior = history(characterId).filter { it.personaField == field }
        val next = DevelopmentRecord(UUID.randomUUID().toString(), characterId, slot, kind,
            replacement.trim(), (0.35 + independent.size * 0.1).coerceAtMost(0.9), evidence.associate { it.id to it.revision },
            events.filter { it.id in counterIds }.associate { it.id to it.revision },
            (prior.maxOfOrNull { it.version } ?: 0) + 1, Instant.now(),
            personaSnapshot = expectedPersona, maturity = DevelopmentMaturity.Established,
            selfRevisionReason = reason.trim(), personaField = field, fieldBase = raw, previousFieldValue = before)
        save(records.map { if (it.characterId == characterId && it.personaField == field)
            it.copy(active = false) else it } + next)
        return true
    }

    fun personaRevisions(characterId: String): List<DevelopmentRecord> =
        active(characterId).filter { it.selfRevisionReason.isNotBlank() && it.kind in evolutionKinds }

    fun personaEvolutionContext(characterId: String, unavailable: Set<String> = emptySet()): String {
        val rows = personaRevisions(characterId).filter { row ->
            (row.evidence.keys + row.counterEvidence.keys).none { it in unavailable }
        }
        if (rows.isEmpty()) return ""
        return "【本人自主修订的现行人格｜与用户明确设定相容，取代同主题旧成长版本】\n" +
            rows.joinToString("\n") { "- ${it.kind.label}：${it.content}" }
    }

    fun applyProposal(characterId: String, slot: String, kind: DevelopmentKind, content: String,
        evidenceIds: List<String>, counterIds: List<String>, personaSnapshot: String,
        expectedRevisions: Map<String, Long>? = null, selfRevisionReason: String = ""): Boolean {
        if (prefs == null || slot.isBlank() || slot.startsWith("persona-field:") || slot.length > 80 || content.isBlank() || content.length > 500) return false
        if (CharacterRuntime.personaConstraintSnapshot(characterId) != personaSnapshot) return false
        val events = SharedExperienceTimeline.eventsByIds(characterId, evidenceIds)
        val counters = SharedExperienceTimeline.eventsByIds(characterId, counterIds)
        if (events.size != evidenceIds.distinct().size || counters.size != counterIds.distinct().size) return false
        if (expectedRevisions != null && (events + counters).any {
                expectedRevisions[it.id] != it.revision
            }) return false
        val factual = independentDevelopmentExposures(events)
        val revisionReason = selfRevisionReason.trim()
        if (revisionReason.isNotEmpty() && (revisionReason.length > 500 ||
                !evolutionAllowed(characterId, kind) || factual.size < 3)) return false
        val explicit = factual.any { it.evidenceKind == EventEvidenceKind.UserStatement &&
            Regex("以后|下次|记住|不要再|我喜欢|我不喜欢|我希望").containsMatchIn(it.content) }
        if (!DevelopmentPolicy.accepts(kind, factual.size, explicit, counters.size)) return false
        if (kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                DevelopmentKind.UserFact, DevelopmentKind.UserImpression)) {
            // Every character learns about the owner only from its own accessible
            // original events. A UserFact is a user-authored statement, never a
            // character's observation, guess, model output or an external article.
            val ownerChannels = { event: SharedTimelineEvent ->
                event.channel == "私聊" || event.channel.contains("电话") ||
                    event.channel.contains("见面")
            }
            val directOwnerEvidence = { event: SharedTimelineEvent ->
                event.evidenceKind == EventEvidenceKind.UserStatement && ownerChannels(event)
            }
            if (factual.isEmpty()) return false
            if (kind == DevelopmentKind.UserFact && factual.any { !directOwnerEvidence(it) }) return false
            if (kind == DevelopmentKind.UserImpression && (factual.size < 2 ||
                    factual.any { !ownerChannels(it) || it.evidenceKind !in setOf(
                        EventEvidenceKind.UserStatement, EventEvidenceKind.Observation) })) return false
            if (kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit) &&
                factual.any { event ->
                    !directOwnerEvidence(event) && !(kind == DevelopmentKind.UserHabit &&
                        UserRoutinePatterns.isStart(event))
                }) return false
            val direct = factual.any { event ->
                if (!directOwnerEvidence(event)) return@any false
                val text = event.content
                when (kind) {
                    DevelopmentKind.UserFact, DevelopmentKind.UserImpression -> true
                    DevelopmentKind.UserPreference ->
                        Regex("我.{0,8}(喜欢|不喜欢|更喜欢|偏爱|讨厌|希望|不希望|想要|不想)|别总|别再|不要再|下次.{0,14}(请|别|不要)|就这样")
                            .containsMatchIn(text)
                    DevelopmentKind.UserHabit -> Regex("我(一般|通常|经常|习惯|总是|平时|每次|基本)")
                        .containsMatchIn(text)
                    else -> false
                }
            }
            val day = { event: SharedTimelineEvent ->
                event.occurredAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            }
            val distinctDays = factual.map(day).toSet()
            if (kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit) && !direct) {
                if (factual.size < 3 || distinctDays.size < 3) return false
                // Three unrelated phone actions must not be treated as one habit.
                // A quoted user routine can still be established from separate days.
                val userStatementDays = factual.filter {
                    it.evidenceKind == EventEvidenceKind.UserStatement
                }.map(day).toSet().size
                val sameActivityDays = factual.filter(UserRoutinePatterns::isStart)
                    .groupBy { it.source }.values.maxOfOrNull { group -> group.map(day).toSet().size } ?: 0
                if (userStatementDays < 3 && sameActivityDays < 3) return false
            }
            // Later contrary USER evidence must not be silently ignored.
            if (counters.any { counter ->
                    factual.any { it.occurredAt < counter.occurredAt }
                }) return false
        }
        if (kind == DevelopmentKind.ExpressionHabit) {
            // A single situational joke is not a durable personal idiom. Require
            // at least two separately authored examples as well as three real
            // exposures, all attached to this role rather than a group bystander.
            val ownExpressions = events.filter { event ->
                TimelineStatementOwnership.isOwnCharacterStatement(event) && when {
                    event.source in setOf("journal:own", "moment:self") -> true
                    event.channel == "私聊" -> true
                    event.source == "message" && event.channel.startsWith("群聊") -> true
                    else -> false
                }
            }.distinctBy { it.id }
            if (ownExpressions.size < 2) return false
        }
        if (kind == DevelopmentKind.Interest) {
            // User-specified interests are stable anchors, not a prohibition on developing
            // new nuances, routines or adjacent interests through witnessed experience.
            // Generated growth remains a separate, reversible evidence-backed layer.
            // Interest belongs to the character, not to whichever subject the user likes.
            if (events.none { TimelineStatementOwnership.isOwnCharacterStatement(it) || it.channel.startsWith("独自阅读") }) return false
            if (counters.any { it.occurredAt > factual.maxOf { event -> event.occurredAt } }) return false
        }
        if (kind == DevelopmentKind.VerifiedMethod) {
            // A real sent message/gesture can be a tried method; tool execution
            // alone cannot establish interpersonal success. Validate the named
            // exchange against the original timeline, not the model's verdict.
            val claimedMessages = events.filter {
                TimelineStatementOwnership.isOwnCharacterStatement(it) &&
                    it.source == "message" &&
                    (it.channel == "私聊" || it.channel.contains("电话") || it.channel.contains("见面"))
            }
            val positiveFeedback = factual.filter { event ->
                event.evidenceKind == EventEvidenceKind.UserStatement &&
                    (event.channel == "私聊" || event.channel.contains("电话") || event.channel.contains("见面")) &&
                    Regex("我喜欢|喜欢你|好喜欢|被哄好|哄好了|好多了|舒服多了|有用|有效|这招可以|下次还|这样就好|就这样|开心了|笑出来了|你哄得|这次对了")
                        .containsMatchIn(event.content) &&
                    !Regex("不喜欢|不太喜欢|没用|没有用|没效果|没好|不开心|更烦|别这样|不要这样|反话").containsMatchIn(event.content)
            }
            if (claimedMessages.isEmpty() || positiveFeedback.isEmpty()) return false
            val timeline = SharedExperienceTimeline.all(characterId)
            val matched = positiveFeedback.any { feedback ->
                claimedMessages.any { action ->
                    val elapsed = Duration.between(action.occurredAt, feedback.occurredAt)
                    elapsed > Duration.ZERO && elapsed <= Duration.ofMinutes(30) && action.channel == feedback.channel &&
                        // One conversational scene: do not credit a distant message
                        // when another character reply came in between.
                        timeline.none { later ->
                            later.id != action.id && TimelineStatementOwnership.isOwnCharacterStatement(later) &&
                                later.source == "message" && later.channel == action.channel &&
                                later.occurredAt.isAfter(action.occurredAt) &&
                                later.occurredAt.isBefore(feedback.occurredAt)
                        }
                }
            }
            if (!matched) return false
        }
        synchronized(this) {
        if (CharacterRuntime.personaConstraintSnapshot(characterId) != personaSnapshot ||
            (events + counters).any { event -> SharedExperienceTimeline.eventsByIds(characterId, listOf(event.id))
                .firstOrNull()?.revision != event.revision }) return false
        val prior = history(characterId).filter { it.slot == slot }
        val effectivePrior = personaRevisions(characterId).firstOrNull { it.slot == slot }
        if (effectivePrior != null && (revisionReason.isBlank() || effectivePrior.kind != kind ||
                !evolutionAllowed(characterId, kind))) return false
        if (revisionReason.isNotBlank() && (!evolutionAllowed(characterId, kind) ||
                (effectivePrior == null && personaRevisions(characterId).size >= 12))) return false
        if (prior.any { it.kind.isOwnerKnowledge } && revisionReason.isNotBlank()) return false
        val normalizedContent = content.trim()
        val support = events.associate { it.id to it.revision }
        // Replaying the exact supporting revisions cannot restore a withdrawn
        // understanding. A new or revised source can support a fresh version.
        if (prior.any { it.content == normalizedContent && it.evidence == support }) return false
        val next = DevelopmentRecord(UUID.randomUUID().toString(), characterId, slot, kind, normalizedContent,
            (0.35 + factual.size * 0.1 - counters.size * 0.05).coerceIn(0.35, 0.9), support,
            counters.associate { it.id to it.revision }, (prior.maxOfOrNull { it.version } ?: 0) + 1,
            Instant.now(), personaSnapshot = personaSnapshot,
            maturity = DevelopmentPolicy.maturity(kind, factual.size), selfRevisionReason = revisionReason)
        save(records.map { if (it.characterId == characterId && it.slot == slot) it.copy(active = false) else it } + next)
        return true
        }
    }

    @Synchronized
    fun retire(characterId: String, id: String): Boolean {
        if (records.none { it.characterId == characterId && it.id == id && it.active }) return false
        save(records.map { if (it.characterId == characterId && it.id == id) it.copy(active = false) else it })
        return true
    }

    /** A character can retire its *own* outdated subjective learned habit,
     * not an owner-authored identity or factual user knowledge. Keep the original
     * version and evidence in history so the decision is reversible/auditable.
     * The tool layer records the chosen reason and separate execution receipt.
     */
    @Synchronized
    fun retireSelfAssessment(characterId: String, id: String,
        expectedVersion: Int): Boolean {
        if (prefs == null || characterId.isBlank() || id.isBlank() || expectedVersion < 1) return false
        val record = active(characterId).firstOrNull {
            it.id == id && it.version == expectedVersion &&
                it.kind !in setOf(DevelopmentKind.UserFact, DevelopmentKind.UserPreference,
                    DevelopmentKind.UserHabit)
        } ?: return false
        if (record.selfRevisionReason.isNotBlank() && (!evolutionAllowed(characterId, record.kind) ||
                (record.personaField.isNotBlank() && !personaEditingAllowed(characterId)))) return false
        save(records.map { if (it.id == record.id && it.characterId == characterId)
            it.copy(active = false) else it })
        return true
    }

    /**
     * A learned tendency may be withdrawn when repeated later events contradict it.
     * This never edits the user's stable persona; it only retires the derived adaptive layer.
     */
    @Synchronized
    fun retireSlotWithCounterEvidence(
        characterId: String,
        slot: String,
        counterIds: List<String>,
        personaSnapshot: String,
        expectedRevisions: Map<String, Long>? = null,
    ): Boolean {
        if (prefs == null || slot.isBlank() || counterIds.isEmpty()) return false
        if (CharacterRuntime.personaConstraintSnapshot(characterId) != personaSnapshot) return false
        val current = records.lastOrNull {
            it.characterId == characterId && it.slot == slot && it.active &&
                it.personaField.isBlank()
        } ?: return false
        if (current.selfRevisionReason.isNotBlank() && !evolutionAllowed(characterId, current.kind)) return false
        val counters = SharedExperienceTimeline.eventsByIds(characterId, counterIds.distinct())
        if (counters.size != counterIds.distinct().size) return false
        if (expectedRevisions != null && counters.any { expectedRevisions[it.id] != it.revision }) return false
        val factualCounters = independentDevelopmentExposures(counters)
        if (factualCounters.size < DevelopmentPolicy.counterExamplesToRetire(current.maturity)) return false
        val mergedCounters = current.counterEvidence + factualCounters.associate { it.id to it.revision }
        save(records.map { record ->
            if (record.id == current.id) record.copy(
                active = false,
                counterEvidence = mergedCounters,
                version = record.version + 1,
                createdAt = Instant.now(),
                maturity = DevelopmentMaturity.Contested,
            ) else record
        })
        return true
    }

    @Synchronized
    fun invalidateEvidence(characterId: String, eventId: String) {
        save(records.map { if (it.characterId == characterId && eventId in (it.evidence.keys + it.counterEvidence.keys)) it.copy(active = false) else it })
    }

    @Synchronized
    fun invalidateEvidenceForAll(eventId: String) {
        save(records.map { if (eventId in (it.evidence.keys + it.counterEvidence.keys)) it.copy(active = false) else it })
    }

    @Synchronized
    fun clearCharacter(characterId: String) {
        save(records.filterNot { it.characterId == characterId })
        val editor = prefs?.edit()
        evolutionKinds.forEach { editor?.remove("evolution:$characterId:${it.name}") }
        editor?.remove("persona-edit:$characterId")?.commit()
    }

    private fun save(next: List<DevelopmentRecord>) {
        if (prefs == null) return
        val array = JSONArray().apply {
            next.forEach { r -> put(JSONObject().put("id", r.id).put("characterId", r.characterId)
                .put("slot", r.slot).put("kind", r.kind.name).put("content", r.content).put("confidence", r.confidence)
                .put("evidence", JSONObject(r.evidence)).put("counterEvidence", JSONObject(r.counterEvidence))
                .put("version", r.version).put("createdAt", r.createdAt.toString()).put("active", r.active)
                .put("personaSnapshot", r.personaSnapshot).put("maturity", r.maturity.name)
                .put("selfRevisionReason", r.selfRevisionReason).put("personaField", r.personaField)
                .put("fieldBase", r.fieldBase).put("previousFieldValue", r.previousFieldValue)) }
        }
        check(prefs!!.edit().putString("records", array.toString()).commit()) { "成长记录保存失败" }
        records = next
        changes.value += 1
    }

    private fun readEvidence(root: JSONObject): Map<String, Long> = root.keys().asSequence().associateWith { root.getLong(it) }
}
