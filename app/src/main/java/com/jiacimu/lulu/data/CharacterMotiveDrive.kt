package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Optional self-assessment attached to the existing motive, never a second store.
 * Classification and strength belong to the actor; the program only verifies provenance.
 */
internal object CharacterMotiveDrive {
    private val kinds = linkedMapOf(
        "create" to DriveKind.CREATION, "give" to DriveKind.GIVING,
        "collect" to DriveKind.COLLECTION, "achieve" to DriveKind.ACHIEVEMENT,
        "express" to DriveKind.EXPRESSION,
    )

    const val guidance = "若本人确有跨轮目标，可在原 innerLife.motives 的 start/revise 中选填 driveKind=create|give|collect|achieve|express（创作、赠予、收藏、成就、表达），以及自己此刻的 driveStrength=0..100；不确定则省略数值，不必给每个目标分类或新建目标。回执改变愿望时沿原ID revise；实际完成/暂停/放下沿原协议，不因工具成功自动判定满足。"

    fun missingLabels(readings: List<DriveReading>): String = kinds.values
        .filter { kind -> readings.none { it.kind == kind } }.joinToString("、") { it.label }

    fun residentContext(role: String, now: Instant = Instant.now()): String = buildString {
        val readings = readings(role, CharacterInnerLifeStore.snapshot(role).optJSONArray("motives"), now)
        appendLine(DriveState.render(readings))
        appendLine(guidance)
    }.trim()

    private val fields = listOf("driveKind", "driveStrength", "driveEvidenceId", "driveEvidenceRevision", "driveAssessedAt")

    fun clear(target: JSONObject) { fields.forEach { target.remove(it) } }

    fun apply(target: JSONObject, proposal: JSONObject, evidenceId: String, revision: Long, now: Instant) {
        if (!proposal.has("driveKind") && !proposal.has("driveStrength")) return
        if (revision <= 0 || evidenceId.isBlank()) return
        val kind = if (proposal.has("driveKind")) proposal.opt("driveKind") as? String ?: return
            else target.optString("driveKind")
        if (kind.isEmpty() && proposal.has("driveKind")) {
            clear(target)
            return
        }
        if (kind !in kinds) return
        val strength = if (proposal.has("driveStrength") && !proposal.isNull("driveStrength")) {
            val value = (proposal.opt("driveStrength") as? Number)?.toDouble() ?: return
            if (!value.isFinite() || value !in 0.0..100.0) return
            value
        } else null
        // A new classification without a new strength never refreshes an old score.
        target.put("driveKind", kind).put("driveEvidenceId", evidenceId)
            .put("driveEvidenceRevision", revision).put("driveAssessedAt", now.toString())
        if (strength != null) target.put("driveStrength", strength) else target.remove("driveStrength")
    }

    fun invalidate(target: JSONObject, evidenceId: String): Boolean {
        if (target.optString("driveEvidenceId") != evidenceId) return false
        clear(target)
        return true
    }

    fun readings(role: String, motives: JSONArray?, now: Instant): List<DriveReading> {
        val active = CharacterMotiveState.active(motives).filter { it.optString("driveKind") in kinds }
        if (active.isEmpty()) return emptyList()
        val ids = active.map { it.optString("driveEvidenceId") }.filter(String::isNotBlank)
        val events = SharedExperienceTimeline.eventsByIds(role, ids).associateBy { it.id }
        val live = CharacterPerceptionContext.liveEvidenceIds(role, ids)
        return project(active, now) { id, revision ->
            id in live && events[id]?.let { event ->
                event.revision == revision && !event.occurredAt.isAfter(now) &&
                    (event.evidenceKind in setOf(EventEvidenceKind.UserStatement, EventEvidenceKind.Observation,
                        EventEvidenceKind.ToolResult) || TimelineStatementOwnership.isOwnCharacterStatement(event))
            } == true
        }
    }

    internal fun project(motives: List<JSONObject>, now: Instant,
                         sourceIsLive: (String, Long) -> Boolean): List<DriveReading> {
        val valid = motives.filter(CharacterMotiveState::isActive).mapNotNull { item ->
            val kind = kinds[item.optString("driveKind")] ?: return@mapNotNull null
            val id = item.optString("driveEvidenceId")
            val revision = item.optLong("driveEvidenceRevision")
            val at = runCatching { Instant.parse(item.optString("driveAssessedAt")) }.getOrNull()
                ?: return@mapNotNull null
            val value = (item.opt("driveStrength") as? Number)?.toDouble() ?: return@mapNotNull null
            if (id.isBlank() || revision <= 0 || at.isAfter(now) ||
                !value.isFinite() || value !in 0.0..100.0 || !sourceIsLive(id, revision)) return@mapNotNull null
            Triple(kind, at, DriveReading(kind, value / 100.0,
                "本人上次自评；${at.toString().take(16)}Z；目标=${item.optString("aim").take(70)}；状态=${item.optString("status")}；依据ID=${id.take(60)}；非实时测量"))
        }
        // The most recent self-assessment is shown, not the largest old score.
        return kinds.values.mapNotNull { kind ->
            valid.filter { it.first == kind }.maxByOrNull { it.second }?.third
        }
    }
}
