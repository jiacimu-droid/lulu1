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
    private const val QUOTED_MARKER = "<!-- lulu-persona-doc:v2 -->"
    private val groupHeaders = (CharacterProfileSchema.groupOrder + "人物内核")
        .map { "## $it" }.toSet()
    private val PLACEHOLDER_VALUES = setOf("未设定", "尚未形成", "（未设定）", "(未设定)", "无", "暂无")

    private val basicLabels = mapOf(
        "displayName" to "角色名称",
        "identity" to "身份与背景事实",
        "persona" to "人物核心简介",
    )

    private val validProfileKeys: Set<String> = CharacterProfileSchema.fields.map { it.key }.toSet()

    private val headingTagRegex = Regex("""\[([a-zA-Z0-9_]+)]\s*$""")

    // Only v2 decodes quotes; a leading backslash in older files is literal.
    private fun needsQuote(line: String): Boolean = line.startsWith("\\") ||
        line.startsWith("## ") || line.startsWith("### ") || startsFence(line.trimStart())

    private fun startsFence(text: String): Boolean = text.startsWith("```") || text.startsWith("~~~")

    fun exportMarkdown(
        displayName: String,
        identity: String,
        persona: String,
        profile: JSONObject,
    ): String = buildString {
        val safeName = displayName.trim().ifBlank { "未命名角色" }
        appendLine("# 角色人设档案：${safeName.lineSequence().first()}")
        appendLine()
        val markerOffset = length
        appendLine(DOC_MARKER)
        appendLine("> 说明：可直接发给 AI 或手动修改各小节正文，保留带 `[字段名]` 的标题行；改完后在角色「人格」页点「导入人设文档」即可一键覆盖。")
        appendLine()
        var quoted = false
        fun writeField(key: String, label: String, raw: String) {
            appendLine("### $label [$key]")
            val value = raw.trim()
            if (value.isNotEmpty()) value.lineSequence().forEach { line ->
                if (needsQuote(line)) {
                    append('\\')
                    quoted = true
                }
                appendLine(line)
            }
            appendLine()
        }

        appendLine("## 基本资料")
        appendLine()
        writeField("displayName", basicLabels.getValue("displayName"), safeName)
        writeField("identity", basicLabels.getValue("identity"), identity)
        writeField("persona", basicLabels.getValue("persona"), persona)
        CharacterProfileSchema.groupedFields().forEach { (group, fields) ->
            appendLine("## $group")
            appendLine()
            fields.forEach { field ->
                writeField(field.key, field.label, profile.textField(field.key).orEmpty())
            }
        }
        // Preserve the original format unless a body actually needs quoting.
        if (quoted) replace(markerOffset, markerOffset + DOC_MARKER.length, QUOTED_MARKER)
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

    private fun JSONObject.textField(key: String): String? {
        if (isNull(key)) return null
        val value = opt(key)
        require(value is String) { "字段 [$key] 必须是文本" }
        return value
    }

    private fun parseJson(text: String): CharacterPersonaImportDraft {
        val json = JSONObject(text)
        val displayName = json.textField("displayName")?.trim()?.takeIf { it.isNotBlank() }
        val identity = json.textField("identity")?.let(::normalizeValue)
        val persona = json.textField("persona")?.let(::normalizeValue)
        val profileMap = linkedMapOf<String, String>()
        val nested = json.optJSONObject("profile")
        require(nested != null || json.isNull("profile")) { "字段 [profile] 必须是对象" }
        validProfileKeys.forEach { key ->
            val source = if (nested != null && nested.has(key)) nested else json
            source.textField(key)?.let(::normalizeValue)?.let { profileMap[key] = it }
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

        var quoted = false
        var fence: String? = null
        val seen = mutableSetOf<String>()

        fun flushSection(nextKey: String? = null) {
            val key = currentKey ?: return
            // Strip the divider between basic and profile fields, never a quoted body line.
            if (key in basicLabels && nextKey != null && nextKey in validProfileKeys) {
                val last = buffer.indexOfLast { it.isNotBlank() }
                if (last >= 0 && buffer[last].trimEnd() in groupHeaders) buffer.removeAt(last)
            }
            val rawValue = buffer.joinToString("\n") { line ->
                if (quoted && line.startsWith("\\") && needsQuote(line.drop(1))) line.drop(1) else line
            }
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
            val open = fence
            if (open != null || startsFence(trimmed)) {
                if (open == null) fence = trimmed.takeWhile { it == trimmed.first() }
                else if (trimmed.startsWith(open) && trimmed.all { it == open.first() }) fence = null
                if (currentKey != null) buffer.add(line)
                return@forEach
            }
            if (currentKey == null && trimmed == QUOTED_MARKER) quoted = true
            val resolved = if (line.startsWith("### ") || line.startsWith("## ")) {
                resolveHeadingKey(trimmed.substringAfter(' ').trim())
            } else null
            if (resolved != null) {
                require(seen.add(resolved)) { "字段 [$resolved] 出现多个标题，请先区分正文与字段" }
                flushSection(resolved)
                currentKey = resolved
            } else if (currentKey != null) {
                buffer.add(line)
            }
        }
        require(fence == null) { "文档中的代码块未闭合" }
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
