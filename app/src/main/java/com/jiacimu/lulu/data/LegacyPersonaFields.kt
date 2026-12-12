package com.jiacimu.lulu.data

import org.json.JSONObject
import java.security.MessageDigest

/** A projection of only the retired keys, not a snapshot to write back. */
internal class LegacyPersonaFields private constructor(
    val characterId: String,
    val values: Map<String, String>,
) {
    // The single additional preference contains no names, text or asset references.
    val receiptKey by lazy { "legacy_profile_v2_" + digest(characterId) }
    val hashes by lazy { values.mapValues { (key, value) -> digest(characterId, key, value) } }

    fun confirmed(receipt: Set<String>): Set<String> = hashes.filterValues { it in receipt }.keys

    /** Preserve the original text verbatim. A pre-receipt backup is unambiguous
     * only when the exact whole old export is present, not a similar sentence. */
    fun appendTo(persona: String): String? {
        val lines = values.mapNotNull { (key, value) ->
            if (value.isBlank()) null else "【${CharacterProfileSchema.retiredLegacyLabels.getValue(key)}】$value"
        }
        if (lines.isEmpty()) return persona
        val block = HEADER + "\n" + lines.joinToString("\n")
        if (persona == block || persona.endsWith("\n\n$block")) return persona
        if (HEADER in persona) return null // partial or manually edited, do not infer
        return if (persona.isEmpty()) block else "$persona\n\n$block"
    }

    companion object {
        const val DONE = "legacyProfileMergedV2"
        private const val HEADER = "【已合并的原分类设定】"

        fun read(id: String, root: JSONObject): LegacyPersonaFields? {
            // Do not manufacture an empty profile from damaged or unknown data.
            if (root.has(DONE) && root.opt(DONE) != false) return null
            val profile = if (root.has("profile")) root.optJSONObject("profile") ?: return null else JSONObject()
            val fields = linkedMapOf<String, String>()
            for (key in CharacterProfileSchema.retiredLegacyLabels.keys) {
                if (profile.has(key)) fields[key] = profile.opt(key) as? String ?: return null
            }
            return LegacyPersonaFields(id, fields)
        }

        // Length framing keeps arbitrary Unicode values and field boundaries distinct.
        private fun digest(vararg values: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            values.forEach { value ->
                for (shift in 24 downTo 0 step 8) hash.update((value.length ushr shift).toByte())
                value.forEach { c ->
                    hash.update((c.code ushr 8).toByte())
                    hash.update(c.code.toByte())
                }
            }
            return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
    }
}
