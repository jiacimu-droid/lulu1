package com.jiacimu.lulu.data

import org.json.JSONObject

/**
 * The public "心情" field is prose, not a JSON transport for affect scores.
 * Decode accidental model JSON before clipping it; old snapshots may already
 * contain a clipped object, so support the leading label in those as well.
 * Never show raw internal scores or malformed transport syntax to the user.
 */
internal object CompanionPresenceMood {
    private val clippedLabel = Regex("""^\s*\{\s*["']label["']\s*:\s*["']([^"']*)""")

    private val separators = Regex("[\\s，。！？!?、；;：:·‘’“”]+")

    private fun label(raw: String): String = text(raw).replace(separators, "").lowercase()

    /**
     * An omitted mood isn't a report. A newly accepted causal emotion can
     * supply the label when the same decision didn't duplicate it in mood.
     * A repeated label or a rejected/uncommitted proposal doesn't create
     * a fresh message mood. No sentiment is inferred from the spoken text.
     */
    fun forTurn(
        explicit: String,
        proposedFeeling: String,
        acceptedFeeling: String,
        previousFeeling: String,
        lastReported: String,
    ): String {
        val candidate = text(explicit).ifBlank {
            text(acceptedFeeling).takeIf {
                val proposed = label(proposedFeeling)
                proposed.isNotBlank() && label(it) == proposed && proposed != label(previousFeeling)
            }.orEmpty()
        }
        val previous = if (explicit.isBlank()) previousFeeling else lastReported.ifBlank { previousFeeling }
        return candidate.takeIf { label(it).isNotBlank() && label(it) != label(previous) }.orEmpty()
    }

    fun text(raw: String): String {
        val input = raw.trim()
        if (input.isEmpty()) return ""
        val readable = if (input.startsWith("{") || input.startsWith("[")) {
            runCatching { JSONObject(input).optString("label") }.getOrDefault("")
                .ifBlank { clippedLabel.find(input)?.groupValues?.get(1).orEmpty() }
        } else input
        return readable.trim().replace(Regex("\\s+"), " ").take(80)
    }
}
