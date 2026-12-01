package com.jiacimu.lulu.data

/** Narrow source-backed surface repair, never inventing an affectionate action. */
internal object RelationshipExpressionGuard {
    fun requiresBufferedSpeech(characterId: String): Boolean {
        val state = CharacterRelationshipPreferences.snapshot(characterId)
        return state.rejectedAddresses.isNotEmpty()
    }
    fun apply(characterId: String, text: String, allowNames: Boolean = true): String {
        if (text.isBlank() || text.startsWith("[图片|") || text.startsWith("[游戏邀约|") ||
            text.startsWith("[小红书分享]")) return text
        CharacterAddressPreference.refresh(characterId)
        val names = CharacterLifeStore.state(characterId).optJSONObject("socialNames")
        return repair(text, CharacterRelationshipPreferences.snapshot(characterId),
            names?.optString("preferredAddress").orEmpty(), allowNames)
    }

    internal fun repair(text: String, state: RelationshipPreferenceSnapshot, preferred: String = "", allowNames: Boolean = true): String {
        var result = text
        if (allowNames) state.rejectedAddresses.forEach { name ->
            val escaped = Regex.escape(name)
            // Clear direct vocatives only. Quoted names and third-person mentions stay unchanged.
            val vocative = Regex("(^|[。！？!?\\n]|⟪BUBBLE⟫)([ \\t]*)(?:哎[，, ]*)?$escaped(?=[，,：:！!？?~～]|[啊呀哦]?[，,。！!？?]|[，, ]*你|$)")
            result = result.replace(vocative) { match -> match.groupValues[1] + match.groupValues[2] +
                preferred.takeIf { it.isNotBlank() && it !in state.rejectedAddresses }.orEmpty().ifBlank { "你" } }
        }
        // Avoid mechanically splicing requiredForms onto sentence endings; natural phrasing belongs in prompt guidance.
        return result
    }
}
