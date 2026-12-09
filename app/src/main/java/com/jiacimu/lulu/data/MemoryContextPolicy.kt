package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories

import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryTier
import java.time.Duration
import java.time.Instant

/** Core facts are a separate channel: ordinary retrieval quotas cannot evict them. */
internal fun MemoryEntry.isCoreMemory(): Boolean = pinned || tier == MemoryTier.Core

internal fun selectMemoryWithinBudget(
    ranked: List<MemoryEntry>,
    characterBudget: Int = 9_000,
    safetyLimit: Int = 128,
    projectedLengths: Map<String, Int> = emptyMap(),
): List<MemoryEntry> {
    var remaining = characterBudget.coerceAtLeast(0)
    return ranked.distinctBy(MemoryEntry::id).filter { memory ->
        val cost = (projectedLengths[memory.id] ?: memory.content.length) + 80
        if (cost <= remaining) { remaining -= cost; true } else false
    }.take(safetyLimit.coerceAtLeast(0))
}

internal fun shouldFlushMemoryTail(lastEventAt: Instant?, now: Instant = Instant.now()): Boolean =
    lastEventAt != null && Duration.between(lastEventAt, now).seconds >= 600

/** Preserve quick extraction for user's own words and actual action outcomes.
 * Routine character-only chatter/inner-life snapshots can accumulate into the
 * existing batch for one hour before a partial paid request. No raw record is
 * lost; full batches and explicit remember requests are unchanged. */
internal fun shouldFlushPendingMemoryTail(
    events: List<SharedTimelineEvent>, processedIds: Set<String>,
    now: Instant = Instant.now(),
): Boolean {
    val pending = events.filterNot { it.id in processedIds }
    if (pending.isEmpty()) return false
    val fast = pending.any { it.isUserMemoryStatement() ||
        it.evidenceKind == EventEvidenceKind.ToolResult }
    val seconds = if (fast) 600L else 3_600L
    val lastEventAt = events.lastOrNull()?.occurredAt ?: return false
    return !lastEventAt.isAfter(now) && Duration.between(lastEventAt, now).seconds >= seconds
}

/**
 * Generic tastes are remembered by the normal coalesced extractor, not a second
 * paid "urgent memory" call followed by the very same batch extractor.
 * Explicit remember/correction/safety/boundary requests still get priority.
 * These are scheduling hints only; the model judges meaning in full context.
 */
internal fun requestsImmediateMemory(text: String): Boolean = listOf(
    "记住", "记着", "记一下", "记一记", "记下来", "放在心上", "别忘", "不要忘", "很重要", "以后", "从今", "过敏",
    "不要再", "别再", "改成", "改了", "纠正", "其实我是",
    "叫我", "喊我", "称呼我", "这个称呼", "这种叫法",
).any(text::contains)

/**
 * A compact selection lens from THIS character's actual authored definition.
 * It is NOT a new personality, memory store or report of feelings.
 * Source events (and their revisions) remain the sole evidence for any memory.
 * Never send full character profiles into every inexpensive batch.
 */
internal fun memorySelectionPerspective(characterId: String): String {
    val persona = MigratedDomainStores.characters.get(characterId).persona
    val profile = com.jiacimu.lulu.data.CharacterDevelopmentStore.effectiveProfile(characterId)
    val fields = listOf(
        "values" to "珍视的事", "motives" to "长期关切",
        "perception" to "注意方式", "care" to "亲近方式",
        "respect" to "关系边界", "interests" to "兴趣",
    ).mapNotNull { (key, label) ->
        profile?.optString(key)?.trim()?.takeIf(String::isNotBlank)?.let { label to it }
    }
    val relationship = CharacterSocialRelationship.promptSection(characterId)
    return renderMemorySelectionPerspective(persona, fields, relationship)
}

internal fun renderMemorySelectionPerspective(
    persona: String, fields: List<Pair<String, String>>, relationship: String,
): String = buildString {
    appendLine("【当前角色的记忆注意视角｜仅用于判断小事的个人意义，不是事件证据】")
    if (persona.isNotBlank()) appendLine("身份：${persona.trim().take(320)}")
    fields.forEach { (label, value) ->
        if (value.isNotBlank()) appendLine("$label：${value.trim().take(180)}")
    }
    if (relationship.isNotBlank()) appendLine("已知关系：${relationship.trim().take(260)}")
    appendLine("仅以本人的真实可见事件为依据；不把上面的人设或关系描述当作某件事发生过，也不代替本人事后的主观选择。")
}

/**
 * A timeline belongs to a witness. It does NOT establish that every speaker
 * at a group meeting was the witness or that a private opinion was theirs.
 * Only verified own chat statements or own named self records may substantiate
 * a Subjective memory. Background summarization never invents that reaction.
 */
internal fun SharedTimelineEvent.isOwnSubjectiveMemorySource(): Boolean {
    val authoredName = MigratedDomainStores.characters.get(characterId).displayName
    val ownSpeaker = speaker == "角色" || speaker == "本人" || speaker == authoredName
    return when (evidenceKind) {
        EventEvidenceKind.CharacterStatement ->
            TimelineStatementOwnership.isOwnCharacterStatement(this) &&
                (source == "message" || ownSpeaker)
        EventEvidenceKind.Inference -> source == "presence" && ownSpeaker
        else -> false
    }
}

internal fun SharedTimelineEvent.isUserMemoryStatement(): Boolean =
    evidenceKind == EventEvidenceKind.UserStatement ||
        (evidenceKind == EventEvidenceKind.Legacy && speaker in setOf("主人", "用户", UserProfileContext.displayLabel()))

internal fun MemoryEntry.sourceIds(): List<String> = when {
    source.startsWith("timeline-events:") -> source.removePrefix("timeline-events:").split('|')
    source.startsWith("timeline-batch:") -> source.removePrefix("timeline-batch:").split('|')
    else -> emptyList()
}.filter(String::isNotBlank)

internal fun memoryHasLiveSources(memory: MemoryEntry, characterId: String): Boolean =
    memory.sourceIds().let { ids -> memory.matchesSourceRevisions(ids, memorySourceRows(characterId, ids)) }

internal fun memoriesWithLiveSources(memories: List<MemoryEntry>, characterId: String): List<MemoryEntry> {
    val candidates = memories.map { it to it.sourceIds() }
    val live = memorySourceRows(characterId, candidates.flatMap { it.second })
    return candidates.mapNotNull { (memory, ids) ->
        memory.takeIf { it.matchesSourceRevisions(ids, live) }
    }
}

private fun memorySourceRows(characterId: String, ids: List<String>): Map<String, SharedTimelineEvent> =
    SharedExperienceTimeline.withoutRecalledGroupSpeech(
        SharedExperienceTimeline.eventsByIds(characterId, ids),
    ).associateBy { it.id }

private fun MemoryEntry.matchesSourceRevisions(ids: List<String>, live: Map<String, SharedTimelineEvent>): Boolean =
    ids.all { id -> live[id]?.let { event -> sourceRevisions[id]?.let { it == event.revision } ?: true } == true }

/** Batch the canonical source lookup for a role instead of opening SQLite once
 * per memory for every five-minute perception. Revisions and recalled group
 * speech use the same checks as the single-entry path. */
internal fun liveMemoryIds(memories: List<MemoryEntry>, characterId: String): Set<String> {
    val owned = memories.filter { it.characterId == characterId }
    val sourceIds = owned.map(MemoryEntry::sourceIds)
    val sources = memorySourceRows(characterId, sourceIds.flatten())
    val periodicSources = owned.indices.asSequence().filter { owned[it].slot.startsWith("周期归纳:") }
        .flatMap { sourceIds[it].asSequence() }
        .distinct().mapNotNull(sources::get).toList()
    val visible = LuluRepositories.memory.filterRawRecall(periodicSources).mapTo(hashSetOf()) { it.id }
    return buildSet {
        owned.forEachIndexed { index, memory ->
            val ids = sourceIds[index]
            if ((!memory.slot.startsWith("周期归纳:") || ids.all(visible::contains)) &&
                memory.matchesSourceRevisions(ids, sources)) add(memory.id)
        }
    }
}

internal fun memoryLocalTime(at: Instant, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
    java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(at.atZone(zone))
