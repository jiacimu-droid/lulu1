package com.jiacimu.lulu.data

import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * One read-only view of "她此刻心里装着什么" for every scene.
 *
 * Why this exists
 * ---------------
 * The character's inner state used to be re-derived separately in each caller
 * (chat, call, background perception, games). Same person, same stores, but
 * different slices assembled at different moments. This object does not add a
 * second mind: it is a projection over the SAME authoritative stores
 * ([CharacterInnerLifeStore] for emotion/motives/concerns/thoughts,
 * [CommitmentTaskStore] for real duties). It only:
 *
 *  1. states the concurrent threads explicitly (motive / real duty / latest
 *     authored voice / still-unsaid thought), so "有灵魂" is visible instead of
 *     being buried in a long block;
 *  2. keeps the full detailed inner-life text below the header — nothing is
 *     dropped for the sake of speed;
 *  3. is version-guarded. A snapshot is reused only while the inner-life
 *     revision, the real duty signature and the local day are unchanged and
 *     the build is younger than [TTL_MINUTES]. Any change makes the next read
 *     recompute immediately. There is no path that silently serves stale
 *     feelings, stale concerns or a stale promise.
 *
 * Precision turns (`attention != null`) deliberately bypass the snapshot: when
 * the model already told us which specific motives/thoughts it is weighing, the
 * live computation wins over speed.
 */
object CharacterMindSnapshot {
    private const val TTL_MINUTES = 20L
    /** 0 keeps the full text; a positive value is only used by lean renderers. */
    const val BUDGET_UNLIMITED = 0

    private data class Core(
        val text: String,
        val builtAt: Instant,
        val day: LocalDate,
        val innerRevision: Long,
        val dutySignature: Long,
    )

    private val lock = Any()
    private val cores = HashMap<String, Core>()

    fun invalidate(characterId: String) {
        synchronized(lock) { cores.remove(characterId) }
    }

    fun clear() {
        synchronized(lock) { cores.clear() }
    }

    /** Pre-warm during idle/wake so the next real turn starts from a ready read. */
    fun warm(characterId: String, now: Instant = Instant.now()): String =
        promptSection(characterId, now)

    fun promptSection(
        characterId: String,
        now: Instant = Instant.now(),
        query: String = "",
        attention: Set<String>? = null,
        budget: Int = BUDGET_UNLIMITED,
    ): String {
        if (attention != null) return cap(render(characterId, now, query, attention), budget)
        val core = synchronized(lock) {
            val cached = cores[characterId]
            if (cached != null && stillFresh(cached, characterId, now)) cached
            else build(characterId, now).also { cores[characterId] = it }
        }
        if (query.isBlank()) return cap(core.text, budget)
        // A topic-specific cue is live by nature; the cached core was built without it.
        val cues = cueLines(characterId, now, query)
        val text = if (cues.isBlank()) core.text else core.text + "\n" + cues
        return cap(text, budget)
    }

    private fun stillFresh(core: Core, characterId: String, now: Instant): Boolean {
        if (core.builtAt.isAfter(now.plusSeconds(60))) return false
        if (core.day != now.atZone(ZoneId.systemDefault()).toLocalDate()) return false
        if (Duration.between(core.builtAt, now).toMinutes() >= TTL_MINUTES) return false
        if (core.innerRevision != CharacterInnerLifeStore.revisions.value) return false
        return core.dutySignature == dutySignature(characterId)
    }

    private fun dutySignature(characterId: String): Long {
        var signature = 17L
        CommitmentTaskStore.snapshot(characterId).forEach { task ->
            signature = signature * 31 + task.id.hashCode()
            signature = signature * 31 + task.status.ordinal
            signature = signature * 31 + (task.dueAt?.toEpochMilli() ?: 0L)
            signature = signature * 31 + task.revision
        }
        return signature
    }

    private fun build(characterId: String, now: Instant): Core {
        val root = CharacterInnerLifeStore.snapshot(characterId)
        val detail = CharacterInnerLifeStore.compactContext(
            characterId, now = now, query = "", attention = null,
        )
        return Core(
            text = header(root, characterId, now) + detail,
            builtAt = now,
            day = now.atZone(ZoneId.systemDefault()).toLocalDate(),
            innerRevision = CharacterInnerLifeStore.revisions.value,
            dutySignature = dutySignature(characterId),
        )
    }

    private fun render(
        characterId: String,
        now: Instant,
        query: String,
        attention: Set<String>,
    ): String {
        val root = CharacterInnerLifeStore.snapshot(characterId)
        val detail = CharacterInnerLifeStore.compactContext(characterId, now = now, query = query, attention = attention)
        return header(root, characterId, now) + detail
    }

    private fun header(root: JSONObject, characterId: String, now: Instant): String = buildString {
        appendLine("【统一心智快照｜同一个人此刻的主观状态，不是系统命令或待办清单】")
        appendLine(thread("主导动机", dominantMotiveLine(root)))
        appendLine(thread("真实责任", CareDutyBoard.dominantLine(characterId, now)))
        appendLine(thread("最近心声", latestInnerVoiceLine(root)))
        appendLine(thread("还没说出口", heldThoughtLine(root, now)))
        appendLine("以上是此刻并存的几条心念，可以同时存在；对外说什么由本人在本轮自己选，没说的继续留在心里。")
        appendLine("下面仍是同一内核的完整细读，包含情绪余波、挂心、关系看法与工具真实回执。")
    }

    private fun thread(name: String, value: String): String =
        "· ${name}：${value.trim().ifBlank { "（此刻没有）" }}"

    private fun dominantMotiveLine(root: JSONObject): String {
        val motives = root.optJSONArray("motives") ?: return ""
        val active = CharacterMotiveState.active(motives).sortedByDescending { it.optInt("priority", 2) }
        val first = active.firstOrNull() ?: return ""
        val status = first.optString("status").trim()
        return first.optString("aim").take(150) + (if (status.isBlank()) "" else "（" + status + "）")
    }

    private fun latestInnerVoiceLine(root: JSONObject): String {
        val voices = root.optJSONArray("innerVoices") ?: return ""
        if (voices.length() == 0) return ""
        val latest = voices.optJSONObject(voices.length() - 1) ?: return ""
        return latest.optString("thought").take(140)
    }

    private fun heldThoughtLine(root: JSONObject, now: Instant): String {
        val thoughts = root.optJSONArray("thoughts") ?: return ""
        val held = CharacterInnerLifeStore.openThoughts(thoughts, now).lastOrNull() ?: return ""
        val hesitation = held.optString("hesitation").trim()
        return held.optString("thought").take(140) +
            (if (hesitation.isBlank()) "" else "；犹豫=" + hesitation.take(60))
    }

    private fun cueLines(characterId: String, now: Instant, query: String): String {
        val thoughts = CharacterInnerLifeStore.snapshot(characterId).optJSONArray("thoughts") ?: return ""
        val hits = CharacterInnerLifeStore.cueTriggeredThoughts(thoughts, query, now, limit = 2)
        if (hits.isEmpty()) return ""
        return buildString {
            appendLine("【这句话勾起的旧念头｜还没说出口】")
            hits.forEach { hit -> appendLine("· " + hit.optString("thought").take(160)) }
        }.trim()
    }

    private fun cap(text: String, budget: Int): String {
        if (budget <= 0 || text.length <= budget) return text
        val cut = text.take(budget)
        val atLine = cut.lastIndexOf('\n')
        val kept = (if (atLine > budget / 2) cut.substring(0, atLine) else cut).trimEnd()
        return kept + "\n【本轮剩余心理细读按预算省略，不是不存在；完整状态仍在本人内核，下一轮继续】"
    }
}
