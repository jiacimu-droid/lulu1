package com.jiacimu.lulu.data

/** Initial constraints, not generated world facts or a diagnostic personality inventory. */
internal data class CharacterProfileField(val key: String, val label: String, val hint: String, val group: String)
internal object CharacterProfileSchema {
    // Streamlined 6-module persona architecture (1 clean field per module, no nested sub-categories).
    val fields = listOf(
        CharacterProfileField(
            "traits",
            "1. 核心底色与棱角",
            "主导气质、脾气棱角、核心执念与稳定倾向",
            "核心人格",
        ),
        CharacterProfileField(
            "contrastTriggers",
            "2. 底线与反差开关",
            "绝不退让的硬底线；用「如果…就…」写清主色调与反差面的切换条件、分歧态度",
            "核心人格",
        ),
        CharacterProfileField(
            "care",
            "3. 关系与社交分层",
            "亲密关系里的位置、张力与边界，以及面对朋友/外人的态度反差",
            "核心人格",
        ),
        CharacterProfileField(
            "speechHabits",
            "4. 说话味道与反 OOC 禁区",
            "句长节奏、用词癖好、幽默方式，以及绝不用的语气和绝不做的妥协",
            "核心人格",
        ),
        CharacterProfileField(
            "dialogueExamples",
            "5. 高张力对话样本",
            "3-4段虚构示范，覆盖日常松弛、踩底线硬刚、撒娇拉扯、难得心软等不同张力",
            "核心人格",
        ),
        CharacterProfileField(
            "interests",
            "6. 个人世界与品味",
            "真正沉迷的爱好、审美偏好与看事物的独特角度",
            "核心人格",
        ),
    )

    // Retired legacy keys: automatically merged into the main `persona` box once
    // so existing characters keep 100% of their authored text with zero clutter.
    val retiredLegacyLabels: Map<String, String> = linkedMapOf(
        "motives" to "核心驱动",
        "values" to "原则底线",
        "conflict" to "分歧与修复",
        "expression" to "外在气质",
        "antiOoc" to "反OOC禁区",
        "respect" to "关系态度",
        "attachment" to "依恋与修复",
        "social" to "面对其他人",
        "perception" to "理解方式",
        "cognitiveStyle" to "MBTI与荣格八维",
        "enneagram" to "九型人格",
        "typing" to "旧人格类型参考",
    )

    val allKnownKeys: Set<String> = fields.map { it.key }.toSet() + retiredLegacyLabels.keys

    val groupOrder = listOf("核心人格")
    val groupHints = emptyMap<String, String>()
    fun groupedFields(): List<Pair<String, List<CharacterProfileField>>> = groupOrder.mapNotNull { group ->
        fields.filter { it.group == group }.takeIf { it.isNotEmpty() }?.let { group to it }
    }

    // Personal characters are user-owned local data, never source-code presets.
}
