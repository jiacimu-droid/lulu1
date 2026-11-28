package com.jiacimu.lulu

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * AIRI-style discovery of expression and motion resources missing from model3.json.
 * Supplies a virtual manifest to the renderer without modifying the user's imported original.
 */
internal object Live2DModelManifestAdapter {
    /** Optional, data-only per-skin settings. No executable code or remote URLs. */
    fun readRigProfiles(settings: File, manifest: JSONObject): JSONObject? {
        if (!manifest.has("LuluRigProfile")) return null
        val descriptor = manifest.getJSONObject("LuluRigProfile")
        require(descriptor.getInt("version") == 1) { "不支持的皮套调校配置版本" }
        val base = requireNotNull(settings.parentFile).canonicalFile
        val result = JSONObject()
        for (key in listOf("rig", "interaction")) {
            if (!descriptor.has(key)) continue
            val relative = descriptor.getString(key)
            require(relative.isNotBlank() && relative.endsWith(".json", true) &&
                !relative.contains('\\') && !relative.contains(':') &&
                !relative.startsWith("/") && relative.split('/').none { it == ".." || it == "." }) {
                "皮套调校配置路径不安全"
            }
            val file = File(base, relative).canonicalFile
            require(file.path.startsWith(base.path + File.separator) &&
                file.isFile && file.length() in 1L..262144L) { "皮套调校配置文件缺失或过大" }
            val profile = JSONObject(file.readText())
            require(profile.getInt("schemaVersion") == 1) { "不支持的皮套调校配置版本" }
            result.put(key, profile)
        }
        require(result.has("rig")) { "缺少皮套骨架调校配置" }
        return result
    }

    fun normalizedSettings(settings: File): JSONObject {
        require(settings.isFile && settings.name.endsWith(".model3.json", true))
        val json = JSONObject(settings.readText())
        val refs = json.getJSONObject("FileReferences")
        // Renderer receives the current skin configuration, not a shared global profile.
        json.remove("luluResolvedRigProfiles")
        readRigProfiles(settings, json)?.let { json.put("luluResolvedRigProfiles", it) }
        for (key in listOf("Physics", "Pose", "DisplayInfo", "UserData")) {
            if (refs.isNull(key)) refs.remove(key)
        }
        val base = settings.parentFile ?: return json
        val expressions = refs.optJSONArray("Expressions") ?: JSONArray()
        val existingExpressions = (0 until expressions.length()).mapNotNull {
            expressions.optJSONObject(it)?.optString("File")
                ?.takeIf(String::isNotBlank)?.let { name -> File(base, name).canonicalPath }
        }.toMutableSet()
        val existingNames = (0 until expressions.length()).mapNotNull {
            expressions.optJSONObject(it)?.optString("Name")?.takeIf(String::isNotBlank)
        }.toMutableSet()
        base.walkTopDown().filter { it.isFile && it.name.endsWith(".exp3.json", true) }.forEach { file ->
            if (existingExpressions.add(file.canonicalPath)) {
                val filename = file.relativeTo(base).invariantSeparatorsPath
                val name = file.name.substringBeforeLast(".exp3.json")
                var safeName = name
                if (safeName in existingNames) safeName = filename.removeSuffix(".exp3.json")
                existingNames.add(safeName)
                expressions.put(JSONObject().put("Name", safeName).put("File", filename))
            }
        }
        if (expressions.length() > 0) refs.put("Expressions", expressions)

        val motions = refs.optJSONObject("Motions") ?: JSONObject()
        val existing = mutableSetOf<String>()
        val keys = motions.keys()
        while (keys.hasNext()) {
            val group = keys.next()
            val items = motions.optJSONArray(group) ?: continue
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.optString("File")?.takeIf(String::isNotBlank)
                    ?.let { existing.add(File(base, it).canonicalPath) }
            }
        }
        // Stable group/index identity is part of the character's motion
        // selection contract. Keep the generated wolf clips apart from any
        // authored/imported animation and enumerate both deterministically.
        val discovered = motions.optJSONArray("Lulu") ?: JSONArray()
        val wolf = motions.optJSONArray("LuluWolf") ?: JSONArray()
        base.walkTopDown().filter { it.isFile && it.name.endsWith(".motion3.json", true) }
            .sortedBy { it.relativeTo(base).invariantSeparatorsPath }
            .forEach { file ->
                if (existing.add(file.canonicalPath)) {
                    val entry = JSONObject().put("File", file.relativeTo(base).invariantSeparatorsPath)
                    if (file.parentFile?.name == "__lulu_wolf_motions") wolf.put(entry)
                    else discovered.put(entry)
                }
            }
        if (discovered.length() > 0) motions.put("Lulu", discovered)
        if (wolf.length() > 0) motions.put("LuluWolf", wolf)
        if (motions.length() > 0) refs.put("Motions", motions)
        return json
    }
}
