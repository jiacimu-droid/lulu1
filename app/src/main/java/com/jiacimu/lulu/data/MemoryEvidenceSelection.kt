package com.jiacimu.lulu.data

internal data class RenderedMemorySection(val text: String = "", val ids: List<String> = emptyList(),
                                         val truncatedIds: List<String> = emptyList())

/** Ranked hits first, then exact adjacent evidence, finally chronological display. */
internal object MemoryEvidenceSelection {
    private val receiptSources = setOf("tool-router", "screen-consent")
    internal val routinePerceptionSources = setOf("online-awareness", "background-awareness")

    internal fun isRoutinePerceptionReceipt(event: SharedTimelineEvent): Boolean =
        event.evidenceKind == EventEvidenceKind.Observation && event.source in routinePerceptionSources

    /** Compress bulky tool/web/accessibility receipts while keeping real human/character dialogue intact. */
    internal fun compactContent(event: SharedTimelineEvent, toolCap: Int = 160): String {
        val original = event.evidenceContent
        if (event.evidenceKind != EventEvidenceKind.ToolResult && event.source !in receiptSources) return original
        val raw = original.replace(Regex("\\s+"), " ").trim()
        val obj = runCatching { org.json.JSONObject(event.content) }.getOrNull()
        if (obj != null) {
            val tool = obj.optString("tool").trim()
            val res = obj.optJSONObject("result") ?: runCatching { org.json.JSONObject(obj.optString("result")) }.getOrNull()
            val status = obj.optString("status").trim()
            val summary = listOf(
                res?.optString("summary").orEmpty(),
                res?.optString("error").orEmpty(),
                obj.optString("summary"),
                obj.optString("text"),
                obj.optString("reason"),
            ).firstOrNull(String::isNotBlank)?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            val compact = if (summary.isBlank()) raw else listOfNotNull(
                tool.takeIf(String::isNotBlank)?.let { "[$it]" },
                status.takeIf(String::isNotBlank)?.let { "($it)" },
                summary,
            ).joinToString(" ")
            return if (compact.length <= toolCap) compact else compact.take(toolCap - 1) + "…"
        }
        return if (raw.length <= toolCap) raw else raw.take(toolCap - 1) + "…"
    }

    /** Ordinary recent recall needs the actual action/result, not a serialized
     * request fingerprint. Only recognized, settled executor receipts qualify;
     * unknown/legacy or pending records retain their original projection.
     * This is not complete evidence: callers must not mark the original sent. */
    internal fun recentReceiptProjection(event: SharedTimelineEvent): String? {
        if (event.source != "tool-router" || event.evidenceKind != EventEvidenceKind.ToolResult) return null
        val receipt = CharacterExperienceLearning.receipt(event) ?: return null
        val root = runCatching { org.json.JSONObject(event.content) }.getOrNull() ?: return null
        val owner = root.optString("characterId")
        if (owner.isNotBlank() && owner != event.characterId) return null
        val result = root.optJSONObject("result") ?: runCatching {
            org.json.JSONObject(root.optString("result"))
        }.getOrNull() ?: return null
        fun line(value: String) = value.replace(Regex("\\s+"), " ").trim()
        return buildString {
            append("【执行回执摘要】工具=${receipt.tool}；执行=${receipt.status}；实际结果=${line(receipt.summary).take(220)}")
            if (receipt.operation.isNotBlank()) append("；操作=${line(receipt.operation)}")
            if (receipt.causeId.isNotBlank()) append("；原始输入ID=${receipt.causeId}")
            if (receipt.backingEvidenceId.isNotBlank()) append("；关联证据ID=${receipt.backingEvidenceId}")
            for (key in listOf("planId", "motiveId", "concernId", "commitmentTaskId")) {
                root.optString(key).takeIf(String::isNotBlank)?.let { append("；$key=$it") }
            }
            result.optString("evidenceId").takeIf { it.isNotBlank() && it != receipt.backingEvidenceId }
                ?.let { append("；结果ID=$it") }
            if (receipt.reason.isNotBlank()) append("；当时理由=${line(receipt.reason).take(100)}")
            append("；原件可按eventId核查")
        }.takeIf { it.length < event.evidenceContent.length }
    }

    /** Read-only wire projection of old executor envelopes. Keep ALL result
     * fields and nonempty causal links; unwrap nested JSON, omit only known
     * empty optional envelope fields. No arbitrary tool-result truncation.
     * Explicit historical/precise recall still receives original spans. */
    internal fun historicalReceiptProjection(event: SharedTimelineEvent): String? {
        if (event.source != "tool-router" || event.evidenceKind != EventEvidenceKind.ToolResult) return null
        val raw = runCatching { org.json.JSONObject(event.content) }.getOrNull() ?: return null
        val requestId = raw.optString("requestId")
        val tool = raw.optString("tool")
        if (requestId.isBlank() || tool.isBlank() ||
            raw.optString("characterId") != event.characterId ||
            event.id != "tool-${event.characterId}-$requestId") return null
        val result = raw.optJSONObject("result") ?: runCatching {
            org.json.JSONObject(raw.optString("result"))
        }.getOrNull() ?: return null
        val optionalEmpty = setOf("planId", "intentionId", "motiveId", "concernId",
            "experienceId", "causeEvidenceId", "expectedPlanDueAt", "reason")
        val out = org.json.JSONObject()
        for (key in raw.keys()) {
            val value = raw.get(key)
            if (key in optionalEmpty && value == "") continue
            if (key == "result") out.put(key, result)
            else if (key == "fingerprint" && value is String && value.startsWith("$tool:")) {
                // Decode the exact tool args, not a paraphrase of them.
                val args = runCatching { org.json.JSONObject(value.substringAfter(':')) }.getOrNull()
                if (args != null && !raw.has("args")) out.put("args", args) else out.put(key, value)
            } else out.put(key, value)
        }
        val projected = "【历史执行回执投影｜原始记录仍可追溯，非新的执行】$out"
        return projected.takeIf { it.length < event.evidenceContent.length }
    }

    fun expand(seeds: List<SharedTimelineEvent>, live: List<SharedTimelineEvent>, limit: Int = 32): List<SharedTimelineEvent> =
        NarrativeEvidenceChain.expand(seeds, live, limit)

    fun render(events: List<SharedTimelineEvent>, characterBudget: Int,
               focus: String = "", zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): RenderedMemorySection {
        if (characterBudget <= 0) return RenderedMemorySection()
        var remaining = characterBudget
        val kept = mutableListOf<Pair<SharedTimelineEvent, String>>()
        val truncated = mutableListOf<String>()
        val evidence = events.filterNot(::isRoutinePerceptionReceipt)
        val episodeHints = NarrativeEvidenceChain.annotations(evidence)
        evidence.distinctBy { it.id }.forEach { event ->
            // Preserve the year and local UTC offset on historical evidence.
            // A fixed Shanghai zone and yearless "2:00" made yesterday's
            // night conversation look like the current local time elsewhere.
            val at = java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME
                .format(event.occurredAt.atZone(zone))
            val basePrefix = "[" + at + "] [" + event.channel + "] " + event.speaker + "："
            val note = episodeHints[event.id].orEmpty()
            val plainPrefix = if (remaining - basePrefix.length - note.length - 1 >= 48)
                basePrefix.dropLast(1) + note + "：" else basePrefix
            val compact = compactContent(event)
            val summarized = compact != event.evidenceContent
            val content = if (summarized) "【回执摘要】$compact" else compact
            // Rank original ranges by relevance, but render every range that
            // actually fits this request. Previously firstOrNull() silently
            // discarded distant conditions in the same long event, even when
            // the caller left enough evidence budget to include them.
            val spans = if (content.length <= 1_200)
                listOf(OriginalEvidenceSpan(0, content.length, content, 0))
            else OriginalEvidenceSpans.ranked(content, focus, maxSpans = 4)
            if (spans.isEmpty()) return@forEach
            val selectedLines = mutableListOf<Pair<Int, String>>()
            if (content.length <= 1_200) {
                val space = remaining - plainPrefix.length - 1
                if (space < 48) return@forEach
                val line = plainPrefix + if (content.length <= minOf(space, 1_200)) content
                    else content.take(minOf(space, 1_200) - 1) + "…"
                selectedLines += 0 to line
                if (summarized || line.endsWith("…")) truncated += event.id
            } else {
                val staticPrefix = basePrefix.dropLast(1) + " eventId=" +
                    event.id + "@" + event.revision + " "
                var used = 0
                for (span in spans) {
                    val available = remaining - used - staticPrefix.length - 72
                    if (available < 48) break
                    val excerpt = span.text.take(minOf(available, 900))
                    val range = "【原文字符" + (span.start + 1) + "-" +
                        (span.start + excerpt.length) + "/" + content.length +
                        "；其余未注入，勿视为连续】："
                    val line = staticPrefix + range + excerpt
                    if (used + line.length + 1 > remaining) break
                    selectedLines += span.start to line
                    used += line.length + 1
                }
                // Even after several exact excerpts the full original is
                // still authoritative; the omitted parts must not be inferred.
                if (selectedLines.isNotEmpty()) truncated += event.id
            }
            if (selectedLines.isEmpty()) return@forEach
            kept += event to selectedLines.sortedBy { it.first }
                .joinToString("\n") { it.second }
            remaining -= selectedLines.sumOf { it.second.length + 1 }
        }
        return RenderedMemorySection(kept.sortedBy { it.first.occurredAt }.joinToString("\n") { it.second },
            kept.map { it.first.id }, truncated)
    }
}
