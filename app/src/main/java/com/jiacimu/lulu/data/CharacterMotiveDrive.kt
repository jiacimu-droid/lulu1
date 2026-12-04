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

    // Momentary wishes are independent of long-lived goals. Keep assessments
    // on the existing causal transition, not a new motive or model request.
    private val momentKinds = DriveKind.entries.associateBy { it.name.lowercase(java.util.Locale.ROOT) }

    const val momentGuidance = "【本人欲求】结合原始人设、关系、成长经验、上次自评、此刻情绪及真实互动质量，自行理解想要什么；亲近不是爱意评分，也不是未交流倒计时：愉快相处可增强亲近，联系过不代表满足，不联系也不代表孤独。玩心、探索、交往、分享、关照等同理；挂心数量不代表关照强度，经历数量不代表想分享。食欲饮水有模拟身体线索，本人可结合口味和情境评价欲望。首次尚未自评或有实质变化时，在现有 appraisal.drives 中只写自己有把握的维度，例如 [{kind:'affiliation',strength:85,why:'简短本人缘由'}]（实际输出合法JSON）；kind可用 affiliation|peer_affiliation|curiosity|user_curiosity|care|play|growth|rest|autonomy|creation|giving|collection|achievement|expression|food|drink，strength为0..100。0表示本人确实没有这个当下愿望；不确定或未变化可省略，旧自评只作参考。无须为欲望新建目标，不按数值自动行动，不每轮逐项填表。"

    internal fun normalizeMoment(raw: JSONArray?): JSONArray = JSONArray().apply {
        val seen = mutableSetOf<String>()
        if (raw != null) for (i in 0 until minOf(raw.length(), 24)) {
            val item = raw.optJSONObject(i) ?: continue
            val kind = item.optString("kind")
            val strength = (item.opt("strength") as? Number)?.toDouble() ?: continue
            val why = (item.opt("why") as? String).orEmpty().trim().take(140)
            if (kind !in momentKinds || !strength.isFinite() || strength !in 0.0..100.0 ||
                why.isBlank() || !seen.add(kind)) continue
            put(JSONObject().put("kind", kind).put("strength", strength).put("why", why))
        }
    }

    internal fun projectMoment(transitions: JSONArray?, now: Instant,
                               sourceIsLive: (String, Long) -> Boolean): List<DriveReading> {
        val latest = linkedMapOf<DriveKind, Pair<Instant, DriveReading>>()
        if (transitions != null) for (i in transitions.length() - 1 downTo 0) {
            val entry = transitions.optJSONObject(i) ?: continue
            val raw = entry.optJSONObject("appraisal")?.optJSONArray("drives") ?: continue
            val at = runCatching { Instant.parse(entry.optString("at")) }.getOrNull() ?: continue
            val source = entry.optString("evidenceId")
            val revision = entry.optLong("driveEvidenceRevision")
            if (at.isAfter(now) || source.isBlank() || revision <= 0 || !sourceIsLive(source, revision)) continue
            val valid = normalizeMoment(raw)
            for (j in 0 until valid.length()) {
                val item = valid.optJSONObject(j) ?: continue
                val kind = momentKinds[item.optString("kind")] ?: continue
                if (latest[kind]?.first?.let { !at.isAfter(it) } == true) continue
                latest[kind] = at to DriveReading(kind, item.optDouble("strength") / 100.0,
                    "本人上次自评（${at.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDateTime().toString().take(16).replace('T', ' ')}）：${item.optString("why")}")
            }
        }
        return latest.values.map { it.second }
    }

    fun momentReadings(role: String, root: JSONObject?, now: Instant): List<DriveReading> {
        val transitions = root?.optJSONArray("causalTransitions") ?: return emptyList()
        val ids = (0 until transitions.length()).mapNotNull { i ->
            transitions.optJSONObject(i)?.takeIf { it.optJSONObject("appraisal")?.optJSONArray("drives") != null }
                ?.optString("evidenceId")?.takeIf(String::isNotBlank)
        }.distinct()
        if (ids.isEmpty()) return emptyList()
        val events = SharedExperienceTimeline.eventsByIds(role, ids).associateBy { it.id }
        val live = CharacterPerceptionContext.liveEvidenceIds(role, ids)
        return projectMoment(transitions, now) { id, revision ->
            id in live && events[id]?.let { it.revision == revision && !it.occurredAt.isAfter(now) } == true
        }
    }

    fun allReadings(role: String, root: JSONObject?, now: Instant): List<DriveReading> =
        (momentReadings(role, root, now) + readings(role, root?.optJSONArray("motives"), now))
            .distinctBy { it.kind }

    const val guidance = "若本人确有跨轮目标，可在原 innerLife.motives 的 start/revise 中选填 driveKind=create|give|collect|achieve|express（创作、赠予、收藏、成就、表达），以及自己此刻的 driveStrength=0..100；不确定则省略数值，不必给每个目标分类或新建目标。回执改变愿望时沿原ID revise；实际完成/暂停/放下沿原协议，不因工具成功自动判定满足。"

    fun missingLabels(readings: List<DriveReading>): String = kinds.values
        .filter { kind -> readings.none { it.kind == kind } }.joinToString("、") { it.label }

    fun residentContext(role: String, now: Instant = Instant.now()): String = buildString {
        val readings = allReadings(role, CharacterInnerLifeStore.snapshot(role), now)
        appendLine(DriveState.render(readings))
        appendLine(guidance)
        appendLine(momentGuidance)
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
