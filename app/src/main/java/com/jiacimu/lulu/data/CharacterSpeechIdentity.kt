package com.jiacimu.lulu.data

/**
 * Only user-defined speech traits and evidence-verified acquired habits belong
 * to the character's style identity. Raw model-generated chat text is already
 * present as conversational history; feeding it back as a style exemplar can
 * amplify accidental purple prose and turn one-off wording into a persona.
 */
internal object CharacterSpeechIdentity {
    fun promptSection(
        characterId: String,
        includeObserved: Boolean = true,
        includeConfigured: Boolean = true,
        includeRelationship: Boolean = true,
        includeCore: Boolean = false,
        query: String = "",
        includeDialogueExamples: Boolean = true,
    ): String {
        val initial = CharacterDevelopmentStore.effectiveProfile(characterId).optString("speechHabits").trim()
        val illustrativeDialogues = if (includeDialogueExamples) CharacterLifeStore.state(characterId)
            .optJSONObject("profile")?.optString("dialogueExamples").orEmpty().trim() else ""
        val acquired = if (includeObserved) CharacterDevelopmentRecall.select(
            CharacterDevelopmentStore.active(characterId).filter { it.kind == DevelopmentKind.ExpressionHabit },
            query, limit = 5) else emptyList()

        return buildString {
            appendLine("【本人的语言习惯｜随交流自然表现】")
            appendLine(CharacterExpressionPreferences.promptSection(characterId))
            if (includeRelationship) {
                appendLine(CharacterAddressPreference.promptSection(characterId))
                CharacterRelationshipPreferences.promptSection(characterId, includeCore)
                    .takeIf(String::isNotBlank)?.let(::appendLine)
            }
            // Full-context calls already include this setting in the character profile.
            if (includeConfigured && initial.isNotBlank()) appendLine("本人已设定、平时自然使用的语言习惯：$initial")
            if (illustrativeDialogues.isNotBlank()) {
                appendLine("【只属于本人的假设对话示范｜给表达层看节奏，不是过去真实发生的聊天】")
                // User-authored examples are complete exchanges. Cutting by character
                // count can remove the user's next turn and teach a monologue.
                appendLine(illustrativeDialogues)
                appendLine("以上仅作语感与节奏示范（非真实经历或逐字台词），按当下关系与真实情绪自由组织措辞。")
            }
            if (acquired.isNotEmpty()) {
                appendLine("已在真实交流中逐渐熟悉的个人表达习惯：")
                acquired.forEach { appendLine("- ${it.content}") }
            }
            appendLine("最近消息用来理解上下文，不是语言模仿范本；表达习惯已融入本人语感，情绪真正涌上来时让真实的波动、停顿与偏爱直接落在语气里。")
        }
    }
}
