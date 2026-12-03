package com.jiacimu.lulu.data

import org.json.JSONObject

/**
 * Editable character persona document export/import (Markdown & JSON).
 *
 * Designed so the user can export a character's complete persona & identity
 * profile as a single readable `.md` file, edit it directly or with AI, and
 * import it back cleanly without touching memories, chat history, or growth logs.
 */
internal data class CharacterPersonaImportDraft(
    val displayName: String? = null,
    val identity: String? = null,
    val persona: String? = null,
    val profileFields: Map<String, String> = emptyMap(),
    val sourceFormat: String = "Markdown",
) {
    fun fieldCount(allowIdentityEdit: Boolean = true): Int {
        var count = profileFields.size
        if (allowIdentityEdit && !displayName.isNullOrBlank()) count++
        if (allowIdentityEdit && identity != null) count++
        if (persona != null) count++
        return count
    }
}

internal object CharacterPersonaDocument {
    private const val DOC_MARKER = "<!-- lulu-persona-doc:v1 -->"
    private val PLACEHOLDER_VALUES = setOf("未设定", "尚未形成", "（未设定）", "(未设定)", "无", "暂无")

    private val basicLabels = mapOf(
        "displayName" to "角色名称",
        "identity" to "身份与背景事实",
        "persona" to "人物核心简介",
    )

    private val validProfileKeys: Set<String> = CharacterProfileSchema.fields.map { it.key }.toSet()

    private val headingTagRegex = Regex("""\[([a-zA-Z0-9_]+)]\s*$""")

    fun exportMarkdown(
        displayName: String,
        identity: String,
        persona: String,
        profile: JSONObject,
    ): String = buildString {
        val safeName = displayName.trim().ifBlank { "未命名角色" }
        appendLine("# 角色人设档案：$safeName")
        appendLine()
        appendLine(DOC_MARKER)
        appendLine("> 说明：可直接发给 AI 或手动修改各小节正文，保留带 `[字段名]` 的标题行；改完后在角色「人格」页点「导入人设文档」即可一键覆盖。")
        appendLine()
        appendLine("## 基本资料")
        appendLine()
        appendLine("### 角色名称 [displayName]")
        appendLine(safeName)
        appendLine()
        appendLine("### 身份与背景事实 [identity]")
        if (identity.trim().isNotEmpty()) appendLine(identity.trim())
        appendLine()
        appendLine("### 人物核心简介 [persona]")
        if (persona.trim().isNotEmpty()) appendLine(persona.trim())
        appendLine()

        CharacterProfileSchema.groupedFields().forEach { (group, fields) ->
            appendLine("## $group")
            appendLine()
            fields.forEach { field ->
                appendLine("### ${field.label} [${field.key}]")
                val value = profile.optString(field.key).trim()
                if (value.isNotEmpty()) appendLine(value)
                appendLine()
            }
        }

        val legacyTyping = profile.optString("typing").trim()
        if (legacyTyping.isNotEmpty()) {
            appendLine("## 兼容存档")
            appendLine()
            appendLine("### 旧人格类型参考 [typing]")
            appendLine(legacyTyping)
            appendLine()
        }
    }.trimEnd() + "\n"

    fun parse(rawText: String): Result<CharacterPersonaImportDraft> = runCatching {
        val cleaned = rawText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        require(cleaned.isNotBlank()) { "文件内容为空，无法导入" }

        if (cleaned.startsWith("{")) {
            return@runCatching parseJson(cleaned)
        }
        parseMarkdown(cleaned)
    }

    private fun parseJson(text: String): CharacterPersonaImportDraft {
        val json = JSONObject(text)
        val displayName = json.optString("displayName").trim().takeIf { json.has("displayName") && it.isNotBlank() }
        val identity = if (json.has("identity")) normalizeValue(json.optString("identity")) else null
        val persona = if (json.has("persona")) normalizeValue(json.optString("persona")) else null
        val profileMap = linkedMapOf<String, String>()
        val nested = json.optJSONObject("profile")
        validProfileKeys.forEach { key ->
            when {
                nested != null && nested.has(key) ->
                    normalizeValue(nested.optString(key))?.let { profileMap[key] = it }
                json.has(key) ->
                    normalizeValue(json.optString(key))?.let { profileMap[key] = it }
            }
        }
        val draft = CharacterPersonaImportDraft(
            displayName = displayName,
            identity = identity,
            persona = persona,
            profileFields = profileMap,
            sourceFormat = "JSON",
        )
        require(draft.fieldCount(allowIdentityEdit = true) > 0) {
            "未识别到可导入的角色人设字段，请确认 JSON 包含 persona、identity 或 profile 字段"
        }
        return draft
    }

    private fun parseMarkdown(text: String): CharacterPersonaImportDraft {
        var displayName: String? = null
        var identity: String? = null
        var persona: String? = null
        val profileMap = linkedMapOf<String, String>()

        var currentKey: String? = null
        val buffer = mutableListOf<String>()

        fun flushSection() {
            val key = currentKey ?: return
            val rawValue = buffer.joinToString("\n").trim()
            val value = normalizeValue(rawValue)
            if (value != null) {
                when (key) {
                    "displayName" -> if (value.isNotBlank()) displayName = value.lineSequence().first().trim()
                    "identity" -> identity = value
                    "persona" -> persona = value
                    else -> if (key in validProfileKeys) profileMap[key] = value
                }
            }
            buffer.clear()
        }

        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("### ") || trimmed.startsWith("## ")) {
                val headingText = trimmed.removePrefix("### ").removePrefix("## ").trim()
                val resolved = resolveHeadingKey(headingText)
                if (resolved != null) {
                    flushSection()
                    currentKey = resolved
                } else if (trimmed.startsWith("## ")) {
                    // Group separator heading (e.g., "## 人物内核"): close previous field section.
                    flushSection()
                    currentKey = null
                } else {
                    // Unrecognized ### subheading inside a field body: preserve as content.
                    if (currentKey != null) buffer.add(line)
                }
            } else if (currentKey != null) {
                if (trimmed == DOC_MARKER) return@forEach
                buffer.add(line)
            }
        }
        flushSection()

        val draft = CharacterPersonaImportDraft(
            displayName = displayName,
            identity = identity,
            persona = persona,
            profileFields = profileMap,
            sourceFormat = "Markdown",
        )
        require(draft.fieldCount(allowIdentityEdit = true) > 0) {
            "未识别到人设字段标题。请使用导出的 Markdown 人设文档（保留如 ### 人物核心简介 [persona] 的标题）或 JSON 文件。"
        }
        return draft
    }

    private fun resolveHeadingKey(headingText: String): String? {
        val tagMatch = headingTagRegex.find(headingText)
        if (tagMatch != null) {
            val tag = tagMatch.groupValues[1].trim()
            if (tag in basicLabels.keys || tag in validProfileKeys) return tag
        }
        val cleanTitle = headingText.replace(headingTagRegex, "").trim()
        basicLabels.entries.firstOrNull { (_, label) -> cleanTitle == label }?.let { return it.key }
        CharacterProfileSchema.fields.firstOrNull { field ->
            cleanTitle == field.label ||
                cleanTitle == field.key ||
                cleanTitle == field.label.substringBefore("·").trim()
        }?.let { return it.key }
        return null
    }

    private fun normalizeValue(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed in PLACEHOLDER_VALUES) return null
        return trimmed
    }

    fun summarizeFields(draft: CharacterPersonaImportDraft, allowIdentityEdit: Boolean = true): List<String> = buildList {
        if (allowIdentityEdit && !draft.displayName.isNullOrBlank()) add(basicLabels.getValue("displayName"))
        if (allowIdentityEdit && draft.identity != null) add(basicLabels.getValue("identity"))
        if (draft.persona != null) add(basicLabels.getValue("persona"))
        CharacterProfileSchema.fields.forEach { field ->
            if (field.key in draft.profileFields) add(field.label)
        }
    }

    fun applyImport(
        characterId: String,
        draft: CharacterPersonaImportDraft,
        allowIdentityEdit: Boolean = true,
    ): Int {
        var updated = 0
        val current = MigratedDomainStores.characters.get(characterId)
        val nextName = if (allowIdentityEdit && !draft.displayName.isNullOrBlank()) {
            updated++
            draft.displayName.trim()
        } else current.displayName
        val nextPersona = if (draft.persona != null) {
            updated++
            draft.persona.trim()
        } else current.persona
        if (nextName != current.displayName || nextPersona != current.persona) {
            MigratedDomainStores.characters.update(
                current.copy(displayName = nextName, persona = nextPersona),
            )
        }
        if (allowIdentityEdit && draft.identity != null) {
            CharacterIdentityStore.set(characterId, draft.identity.trim())
            updated++
        }
        draft.profileFields.forEach { (key, value) ->
            if (key in validProfileKeys) {
                CharacterLifeStore.setProfile(characterId, key, value.trim())
                updated++
            }
        }
        return updated
    }

    fun suggestedFilename(displayName: String): String {
        val clean = displayName.trim()
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .ifBlank { "character" }
        return "${clean}-人设.md"
    }
}
