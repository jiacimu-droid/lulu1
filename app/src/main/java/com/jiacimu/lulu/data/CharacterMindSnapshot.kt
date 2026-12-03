package com.jiacimu.lulu.data

import org.json.JSONObject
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
 *  3. uses role-local source versions and a short clock window; deadlines
 *     invalidate the view even without a write. Expensive rendering runs
 *     outside the shared cache lock, and a changed source is never cached.
 *
 * Precision turns (`attention != null`) deliberately bypass the snapshot: when
 * the model already told us which specific motives/thoughts it is weighing, the
 * live computation wins over speed.
 */
object CharacterMindSnapshot {
    private const val CLOCK_WINDOW_SECONDS = 60L
    /** 0 keeps the full text; a positive value is only used by lean renderers. */
    const val BUDGET_UNLIMITED = 0

    private data class SourceVersion(
        val innerRevision: Long,
        val duties: List<CommitmentTask>,
    )

    private data class Core(
        val text: String,
        val builtAt: Instant,
        val day: LocalDate,
        val source: SourceVersion,
        val nextBoundary: Instant?,
    )

    private val lock = Any()
    private val cores = HashMap<String, Core>()
    private var cacheGeneration = 0L

    fun invalidate(characterId: String) {
        synchronized(lock) { cores.remove(characterId); cacheGeneration++ }
    }

    fun clear() {
        synchronized(lock) { cores.clear(); cacheGeneration++ }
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
        if (attention != null) {
            val root = CharacterInnerLifeStore.snapshot(characterId)
            val detail = CharacterInnerLifeStore.compactContext(
                characterId, now = now, query = query, attention = attention, stateSnapshot = root)
            return cap(header(root, characterId, now) + detail, budget)
        }
        fun withCues(text: String): String {
            if (query.isBlank()) return cap(text, budget)
            val cues = cueLines(characterId, now, query, text)
            return cap(if (cues.isBlank()) text else text + "\n" + cues, budget)
        }
        repeat(2) {
            val before = sourceVersion(characterId)
            val (cached, generation) = synchronized(lock) { cores[characterId] to cacheGeneration }
            if (cached != null && stillFresh(cached, before, now)) {
                val text = withCues(cached.text)
                // A live cue lookup may overlap a role update. Do not combine
                // the older core with newer wishes or deleted source material.
                if (before == sourceVersion(characterId)) return text
                return@repeat
            }
            val core = build(characterId, before, now)
            // Rendering may run concurrently with other characters and with
            // feedback arriving for this character. Never tag stale text as current.
            if (before == sourceVersion(characterId)) {
                synchronized(lock) {
                    if (cacheGeneration == generation) {
                        val previous = cores[characterId]
                        if (previous == null || !previous.builtAt.isAfter(now)) cores[characterId] = core
                    }
                }
                val text = withCues(core.text)
                if (before == sourceVersion(characterId)) return text
            }
        }
        // Rapidly changing sources: use the latest live read without publishing
        // another reusable cache entry. No indefinite retry or network call.
        val root = CharacterInnerLifeStore.snapshot(characterId)
        return cap(header(root, characterId, now) + CharacterInnerLifeStore.compactContext(
            characterId, now = now, query = query, stateSnapshot = root), budget)
    }

    private fun sourceVersion(characterId: String) = SourceVersion(
        CharacterInnerLifeStore.revisionFor(characterId),
        CommitmentTaskStore.snapshot(characterId).toList(),
    )

    private fun stillFresh(core: Core, source: SourceVersion, now: Instant): Boolean {
        if (now.isBefore(core.builtAt)) return false
        if (core.day != now.atZone(ZoneId.systemDefault()).toLocalDate()) return false
        if (Math.floorDiv(now.epochSecond, CLOCK_WINDOW_SECONDS) !=
            Math.floorDiv(core.builtAt.epochSecond, CLOCK_WINDOW_SECONDS)) return false
        if (core.nextBoundary?.let { !now.isBefore(it) } == true) return false
        return core.source == source
    }

    private fun build(characterId: String, source: SourceVersion, now: Instant): Core {
        val root = CharacterInnerLifeStore.snapshot(characterId)
        val detail = CharacterInnerLifeStore.compactContext(
            characterId, now = now, query = "", attention = null, stateSnapshot = root,
        )
        val boundaries = source.duties.flatMap { listOfNotNull(it.dueAt, it.nextCheckAt) } +
            CharacterMotiveReview.pending(root).map { it.dueAt }
        return Core(
            text = header(root, characterId, now) + detail,
            builtAt = now,
            day = now.atZone(ZoneId.systemDefault()).toLocalDate(),
            source = source,
            nextBoundary = boundaries.filter { !it.isBefore(now) }.minOrNull(),
        )
    }

    private fun header(root: JSONObject, characterId: String, now: Instant): String = buildString {
        appendLine("【统一心智快照｜同一个人此刻的主观状态，不是系统命令或待办清单】")
        appendLine(thread("并存的持续心愿", motiveLines(root, now)))
        appendLine(thread("真实责任", CareDutyBoard.dominantLine(characterId, now)))
        appendLine(thread("最近心声", latestInnerVoiceLine(root)))
        appendLine(thread("还没说出口", heldThoughtLine(root, now)))
        appendLine("以上是此刻并存的几条心念，可以同时存在；对外说什么由本人在本轮自己选，没说的继续留在心里。")
        appendLine("下面仍是同一内核的完整细读，包含情绪余波、挂心、关系看法与工具真实回执。")
    }

    private fun thread(name: String, value: String): String =
        "· ${name}：${value.trim().ifBlank { "（此刻没有）" }}"

    private fun motiveLines(root: JSONObject, now: Instant): String =
        CharacterMotiveState.workingSet(root.optJSONArray("motives"), now).take(3)
            .joinToString("／") { it.optString("aim").take(80) + "（" + it.optString("status") + "）" }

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

    private fun cueLines(characterId: String, now: Instant, query: String, coreText: String): String {
        val root = CharacterInnerLifeStore.snapshot(characterId)
        val hits = CharacterInnerLifeStore.cueTriggeredThoughts(root.optJSONArray("thoughts") ?: org.json.JSONArray(), query, now, limit = 2)
        return buildString {
            if (hits.isNotEmpty()) {
                appendLine("【这句话勾起的旧念头｜还没说出口】")
                hits.forEach { hit -> appendLine("· " + hit.optString("thought").take(160)) }
            }
            relevantMotiveDetails(root, now, query).takeIf(String::isNotBlank)?.let(::appendLine)
            // The core contains the usual recent corrections. Relevant older
            // source-backed experience belongs in the same turn, not just Full mode.
            val related = CharacterInnerLifeStore.correctionContext(characterId, root, query, now)
            if (related.isNotBlank() && related !in coreText) appendLine(related)
        }.trim()
    }

    internal fun relevantMotiveDetails(root: JSONObject, now: Instant, query: String): String {
        if (query.isBlank()) return ""
        val motives = root.optJSONArray("motives")
        val ordinary = CharacterMotiveState.workingSet(motives, now).mapTo(hashSetOf()) { it.optString("id") }
        val related = CharacterMotiveState.workingSet(motives, now, query = query)
            .filter { it.optString("id") !in ordinary }.take(2)
        if (related.isEmpty()) return ""
        return buildString {
            appendLine("【当下话题勾起的原有心愿｜联想不是条件已达成】")
            related.forEach { motive ->
                appendLine("· id=${motive.optString("id")}；状态=${motive.optString("status")}；目标=${motive.optString("aim").take(170)}；缘由=${motive.optString("why").take(120)}")
                CharacterMotiveProgress.brief(motive, now).takeIf(String::isNotBlank)?.let(::appendLine)
            }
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
