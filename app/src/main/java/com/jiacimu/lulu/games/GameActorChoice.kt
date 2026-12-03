package com.jiacimu.lulu.games

import org.json.JSONObject

/** The model chooses among real options; existing game state remains authoritative. */
internal data class IslandActorOption(val id: String, val name: String, val kind: String, val x: Int = -1, val y: Int = -1)
internal data class IslandActorChoice(
    val actionId: String,
    val speech: String,
    /** One character-owned intention, not a completed action or persistent task. */
    val intent: String = "",
    val modelReply: com.jiacimu.lulu.ai.ModelReply? = null,
    /** Relic-only independent tactical turn; never advances the player's clock. */
    val autonomousRelicStep: Boolean = false,
)

internal object GameActorChoiceCodec {
    fun parse(raw: String): IslandActorChoice? = runCatching {
        // Common JSON code fences are presentation, not additional semantic decisions.
        val input = raw.trim()
        val fence = 96.toChar().toString().repeat(3)
        val json = if (input.startsWith(fence))
            input.substringAfter('\n').substringBeforeLast(fence).trim() else input
        val j = JSONObject(json)
        if (!j.has("speech") || j.get("speech") !is String) return@runCatching null
        val action = j.getString("actionId")
        if (action.isBlank()) return@runCatching null
        if (j.has("intent") && j.get("intent") !is String) return@runCatching null
        IslandActorChoice(action, j.getString("speech").trim(), j.optString("intent", "").trim())
    }.getOrNull()

}
