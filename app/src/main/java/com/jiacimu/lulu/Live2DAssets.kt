package com.jiacimu.lulu

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry as RarArchiveEntry
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

internal data class Live2DModelControls(
    val expressions: List<String> = emptyList(),
    val motions: List<Pair<String, Int>> = emptyList(),
    val catalog: Live2DMotionCatalog.ModelCatalog = Live2DMotionCatalog.ModelCatalog(),
)

/** Only owns the renderer assets; character identity, memories and calls remain in their stores. */
internal object Live2DAssets {
    private const val STORAGE = "lulu_live2d"
    private const val PREFS = "lulu_live2d_models_v1"
    private val revisionState = MutableStateFlow(0L)
    val revisions = revisionState.asStateFlow()
    /**
     * Reserved owner of the character-independent model library. Imports
     * made from the library page are registered under this id, and the
     * playground stage is hosted by it, so managing models never requires
     * picking a character first. It is never a real character.
     */
    const val LIBRARY_OWNER_ID = "__library__"
    /** An installed official Core is shared by every role; this refreshes all open previews. */
    fun notifyCoreChanged() { revisionState.value++ }
    fun base(context: Context) = File(context.applicationContext.filesDir, STORAGE).apply { mkdirs() }
    fun coreFile(context: Context) = File(base(context), "core/live2dcubismcore.min.js")
    fun hasCore(context: Context) = coreFile(context).let { it.isFile && it.length() > 1024 }
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The renderer and calibration must use the identical WebView asset URL. */
    internal fun modelUrlForSettings(context: Context, settings: File): String? {
        val root = base(context)
        if (!settings.isFile || !inside(root, settings)) return null
        val relative = settings.relativeTo(root).invariantSeparatorsPath
        if (!relative.startsWith("models/")) return null
        return "https://appassets.androidplatform.net/private/" +
            relative.split('/').joinToString("/") { Uri.encode(it) }
    }

    fun modelUrl(context: Context, characterId: String): String? {
        val relative = prefs(context).getString("model:$characterId", null).orEmpty()
        if (!relative.startsWith("models/") || relative.contains("..")) return null
        return modelUrlForSettings(context, File(base(context), relative))
    }
    fun modelLabel(context: Context, characterId: String) =
        prefs(context).getString("label:$characterId", null).orEmpty()
    /**
     * A creator portrait is not an atlas. The previous "largest unreferenced PNG"
     * heuristic mistakenly selected our generated 4096px atlas cache, particularly
     * when the texture directory was named 小狼.8192 instead of exactly /8192/.
     * Only a declared same-directory image matching the model stem may be shown.
     */
    private fun genuinePortrait(modelFile: File): File? {
        val directory = modelFile.parentFile ?: return null
        val refs = runCatching {
            JSONObject(modelFile.readText()).getJSONObject("FileReferences")
                .getJSONArray("Textures")
        }.getOrNull() ?: return null
        val referenced = (0 until refs.length()).map { i ->
            File(directory, refs.getString(i)).canonicalPath
        }.toSet()
        val stem = modelFile.name.removeSuffix(".model3.json")
        if (stem == modelFile.name || stem.isBlank()) return null
        val filenames = listOf(stem, stem + "_preview", stem + "_立绘")
        for (name in filenames) {
            for (extension in listOf("png", "jpg", "jpeg", "webp")) {
                val candidate = File(directory, name + "." + extension)
                if (candidate.isFile && candidate.canonicalPath !in referenced &&
                    !candidate.name.contains(".lulu-mobile-", ignoreCase = true) &&
                    candidate.canonicalFile.parentFile == directory.canonicalFile) {
                    return candidate
                }
            }
        }
        return null
    }

    /** Returns only an explicit creator portrait, never a model texture or derived atlas. */
    fun previewFile(context: Context, characterId: String): File? {
        val root = base(context)
        val relative = prefs(context).getString("model:" + characterId, null).orEmpty()
        if (!relative.startsWith("models/") || relative.contains("..")) return null
        val modelFile = File(root, relative)
        if (!inside(root, modelFile) || !modelFile.isFile) return null
        // Re-evaluate every old saved preview path to protect existing installs.
        return runCatching { genuinePortrait(modelFile) }.getOrNull()
    }

    /** An in-memory manifest for the renderer; the imported model3.json stays unmodified. */
    fun rendererManifest(context: Context, characterId: String): String? {
        val relative = prefs(context).getString("model:$characterId", null).orEmpty()
        if (!relative.startsWith("models/") || relative.contains("..")) return null
        val settings = File(base(context), relative)
        if (!inside(base(context), settings) || !settings.isFile) return null
        return runCatching {
            Live2DMobileTextureAdapter.prepare(
                settings, Live2DModelManifestAdapter.normalizedSettings(settings)
            ).toString()
        }.getOrElse { error ->
            // A missing or failed atlas cache must be a visible failure, not a silent
            // fallback to the original 8192px GPU texture that may crash WebView.
            org.json.JSONObject().put("luluMobileTextureError",
                error.message ?: "手机贴图优化失败").toString()
        }
    }

    /** Actual controls from the user's Cubism model, not invented universal emotion labels. */
    fun controls(context: Context, characterId: String): Live2DModelControls {
        val relative = prefs(context).getString("model:$characterId", null).orEmpty()
        val settings = File(base(context), relative)
        if (relative.isBlank() || !inside(base(context), settings) || !settings.isFile) return Live2DModelControls()
        return runCatching {
            val manifest = Live2DModelManifestAdapter.normalizedSettings(settings)
            val refs = manifest.getJSONObject("FileReferences")
            val expressions = refs.optJSONArray("Expressions")?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("Name")?.takeIf(String::isNotBlank) }
            }.orEmpty()
            val motions = mutableListOf<Pair<String, Int>>()
            refs.optJSONObject("Motions")?.let { groups ->
                val names = groups.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    val items = groups.getJSONArray(name)
                    repeat(items.length()) { index -> motions.add(name to index) }
                }
            }
            Live2DModelControls(expressions, motions, Live2DMotionCatalog.fromManifest(manifest, motions))
        }.getOrDefault(Live2DModelControls())
    }

    /** Facts about one library model, shown in the library and the call picker. */
    fun motionMetadata(context: Context, characterId: String, group: String, index: Int): Live2DMotionMetadata? {
        val relative = prefs(context).getString("model:$characterId", null).orEmpty()
        val settings = File(base(context), relative)
        if (relative.isBlank() || !inside(base(context), settings) || !settings.isFile || index < 0) return null
        return runCatching {
            val refs = Live2DModelManifestAdapter.normalizedSettings(settings).getJSONObject("FileReferences")
            val entry = refs.getJSONObject("Motions").getJSONArray(group).getJSONObject(index)
            val clip = File(settings.parentFile, entry.getString("File"))
            if (!inside(base(context), clip) || !clip.isFile) return null
            val data = JSONObject(clip.readText())
            if (entry.has("FadeInTime")) data.put("FadeInTime", entry.get("FadeInTime"))
            Live2DMotionMetadata.read(data)
        }.getOrNull()
    }

    /** Facts about one library model, shown in the library and the call picker. */
    data class LibraryModelHealth(
        val expressions: Int,
        val motions: Int,
        val hasRigProfile: Boolean,
        val touchCalibrated: Boolean,
        val portrait: File?,
    )

    /** Read-only imported model counts, optional rig profile and calibration. */
    fun libraryModelHealth(context: Context, settings: File): LibraryModelHealth {
        val empty = LibraryModelHealth(0, 0, false, false, null)
        if (!inside(base(context), settings) || !settings.isFile) return empty
        return runCatching {
            val manifest = Live2DModelManifestAdapter.normalizedSettings(settings)
            val refs = manifest.getJSONObject("FileReferences")
            val expressions = refs.optJSONArray("Expressions")?.length() ?: 0
            var motions = 0
            refs.optJSONObject("Motions")?.let { groups ->
                val names = groups.keys()
                while (names.hasNext()) motions += groups.getJSONArray(names.next()).length()
            }
            val hasProfile = manifest.optJSONObject("luluResolvedRigProfiles")?.optJSONObject("rig") != null
            // Live2DCallStage stores calibration by the HTTPS WebView URL,
            // not by a local file: URL. Empty/invalid JSON is not calibration.
            val calibrated = modelUrlForSettings(context, settings)?.let { url ->
                val raw = context.getSharedPreferences("lulu_live2d_touch_zones_v1", 0)
                    .getString(url, null)
                runCatching { JSONObject(raw ?: "{}").length() > 0 }.getOrDefault(false)
            } ?: false
            LibraryModelHealth(expressions, motions, hasProfile, calibrated,
                genuinePortrait(settings))
        }.getOrDefault(empty)
    }

    fun removeModel(context: Context, characterId: String) {
        val previous = prefs(context).getString("model:$characterId", null)
        check(prefs(context).edit().remove("model:$characterId").remove("label:$characterId")
            .remove("preview:$characterId").commit())
        previous?.let { deleteImportedFolder(context, it) }
        revisionState.value++
    }

    /** Core must come from the official, separately licensed Live2D Cubism Web SDK. */
    suspend fun importOfficialCore(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val target = coreFile(context)
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "core-import-" + UUID.randomUUID() + ".tmp")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temporary).use { output ->
                    val bytes = ByteArray(16 * 1024)
                    var size = 0L
                    while (true) {
                        val n = input.read(bytes)
                        if (n < 0) break
                        size += n
                        require(size <= 12L * 1024 * 1024) { "Cubism Core 文件过大" }
                        output.write(bytes, 0, n)
                    }
                }
            } ?: error("无法读取 SDK 文件")
            require(temporary.length() > 1024 &&
                temporary.readText().contains("Live2DCubismCore")) {
                "不是可识别的 Cubism Core JS；请从 Live2D 官方 SDK for Web 导入"
            }
            if (target.exists()) check(target.delete())
            check(temporary.renameTo(target)) { "无法保存 Cubism Core" }
            revisionState.value++
            "已导入官方 Cubism Core。"
        } finally { temporary.delete() }
    }

    suspend fun importModel(context: Context, characterId: String, uri: Uri): String = withContext(Dispatchers.IO) {
        require(characterId.isNotBlank()) { "请先选择角色" }
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use {
            if (it.length >= 0) require(it.length <= 180L * 1024 * 1024) { "模型压缩包过大" }
        }
        val root = base(context)
        val stamp = UUID.randomUUID().toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(characterId.toByteArray()).take(12)
            .joinToString("") { "%02x".format(it) }
        val staging = File(root, "stage-$stamp").apply { mkdirs() }
        val destination = File(root, "models/$hash/$stamp")
        try {
            context.contentResolver.openInputStream(uri)?.buffered()?.use { source ->
                source.mark(8)
                val header = ByteArray(8)
                var count = 0
                while (count < header.size) {
                    val n = source.read(header, count, header.size - count)
                    if (n <= 0) break
                    count += n
                }
                source.reset()
                when (archiveKind(header.copyOf(count))) {
                    "ZIP" -> extractZip(source, staging)
                    "RAR" -> {
                        // Native reader is loaded only when importing RAR. A bounded local
                        // copy also supports Android providers without seekable descriptors.
                        val archive = File(root, "rar-$stamp.tmp")
                        try {
                            FileOutputStream(archive).use { out ->
                                val buffer = ByteArray(16 * 1024)
                                var size = 0L
                                while (true) {
                                    val n = source.read(buffer)
                                    if (n < 0) break
                                    size += n
                                    require(size <= 180L * 1024 * 1024) { "RAR 压缩包过大" }
                                    out.write(buffer, 0, n)
                                }
                            }
                            extractRar(archive, staging)
                        } finally { archive.delete() }
                    }
                    else -> error("无法识别皮套压缩格式，请选择 ZIP 或 RAR 文件")
                }
            } ?: error("无法读取模型压缩包")
            // Some creator zips store entry names #U-encoded (e.g. #U5c0f#U72fc
            // for 小狼) while model3.json references the decoded Chinese names.
            // Decode names first so reference validation can find the files.
            decodeUFileNames(staging)
            val settingsFiles = staging.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".model3.json", ignoreCase = true) }.toList()
            require(settingsFiles.size == 1) {
                "模型压缩包应恰好包含一个 .model3.json，实际找到 ${settingsFiles.size} 个"
            }
            val settings = settingsFiles.single()
            val manifest = JSONObject(settings.readText())
            Live2DModelManifestAdapter.readRigProfiles(settings, manifest)
            val refs = manifest.getJSONObject("FileReferences")
            validateReference(staging, settings.parentFile!!, refs.getString("Moc"))
            val textures = refs.getJSONArray("Textures")
            require(textures.length() > 0) { "缺少纹理贴图" }
            for (i in 0 until textures.length()) validateReference(staging, settings.parentFile!!, textures.getString(i))
            for (name in listOf("Physics", "Pose", "UserData", "DisplayInfo")) {
                if (refs.has(name) && !refs.isNull(name) &&
                    refs.optString(name).isNotBlank()) {
                    validateReference(staging, settings.parentFile!!, refs.getString(name))
                }
            }
            refs.optJSONArray("Expressions")?.let { expressions ->
                for (i in 0 until expressions.length()) validateReference(staging,
                    settings.parentFile!!, expressions.getJSONObject(i).getString("File"))
            }
            refs.optJSONObject("Motions")?.let { motions ->
                val groups = motions.keys()
                while (groups.hasNext()) {
                    val motionsInGroup = motions.getJSONArray(groups.next())
                    for (i in 0 until motionsInGroup.length()) validateReference(staging,
                        settings.parentFile!!, motionsInGroup.getJSONObject(i).getString("File"))
                }
            }
            // Only select a creator portrait with the model's exact stem, never
            // a free-floating texture (or a generated .lulu-mobile atlas cache).
            val picture = genuinePortrait(settings)
            val previewRelative = picture?.relativeTo(staging)?.invariantSeparatorsPath
            val relativeSettings = settings.relativeTo(staging).invariantSeparatorsPath
            destination.parentFile?.mkdirs()
            check(staging.renameTo(destination)) { "无法存储 Live2D 模型" }
            val stored = "models/$hash/$stamp/$relativeSettings"
            val label = decodeUName(settings.nameWithoutExtension)
            val archives = readArchives(context, characterId).toMutableList()
            if (archives.none { it.settings == stored }) {
                archives.add(ArchiveEntry(stored, label))
            }
            val editor = prefs(context).edit().putString("model:$characterId", stored)
                .putString("label:$characterId", label)
                .putString("archives:$characterId", archivesJson(archives))
            if (previewRelative != null) editor.putString("preview:$characterId", "models/$hash/$stamp/$previewRelative")
            else editor.remove("preview:$characterId")
            check(editor.commit()) {
                "角色模型绑定保存失败"
            }
            // Previous skins stay as switchable archives instead of being deleted.
            revisionState.value++
            "已导入 ${settings.name}，打开视频画面即可预览。"
        } finally {
            staging.deleteRecursively()
            if (prefs(context).getString("model:$characterId", null)?.contains("/$stamp/") != true)
                destination.deleteRecursively()
        }
    }


    internal fun archiveKind(header: ByteArray): String? {
        fun starts(vararg bytes: Int) = header.size >= bytes.size &&
            bytes.indices.all { (header[it].toInt() and 0xff) == bytes[it] }
        return when {
            starts(0x50, 0x4b, 0x03, 0x04) || starts(0x50, 0x4b, 0x05, 0x06) -> "ZIP"
            starts(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00) ||
                starts(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00) -> "RAR"
            else -> null
        }
    }

    // Both readers share the exact same path, entry and expansion budget.
    private class ModelExtraction(private val staging: File) {
        private var entries = 0
        private var expanded = 0L
        fun entry(name: String, directory: Boolean, read: (ByteArray) -> Int) {
            require(++entries <= 3000) { "压缩包文件数量过多" }
            val relative = name.replace('\\', '/')
            require(relative.isNotBlank() && !relative.startsWith("/") &&
                !relative.contains('\u0000') && !relative.contains(':') &&
                relative.split('/').none { it == ".." || it == "." }) { "压缩包存在不安全路径" }
            val file = File(staging, relative)
            require(inside(staging, file)) { "压缩包路径越界" }
            val leaf = relative.substringAfterLast('/')
            val ignored = relative.startsWith("__MACOSX/") || leaf == ".DS_Store" || leaf.startsWith("._")
            if (directory) {
                if (!ignored) require(file.isDirectory || file.mkdirs()) { "无法创建模型目录" }
                return
            }
            val allowed = !ignored && relative.substringAfterLast('.', "").lowercase() in
                setOf("json", "moc3", "png", "jpg", "jpeg", "webp", "wav", "mp3", "ogg")
            val output: OutputStream? = if (allowed) {
                require(!file.exists()) { "压缩包存在重复文件路径" }
                file.parentFile?.let { require(it.isDirectory || it.mkdirs()) { "无法创建模型目录" } }
                FileOutputStream(file)
            } else null
            try {
                val buffer = ByteArray(16 * 1024)
                var entryBytes = 0L
                while (true) {
                    val n = read(buffer)
                    if (n <= 0) break
                    entryBytes += n
                    expanded += n
                    require(entryBytes <= 70L * 1024 * 1024 &&
                        expanded <= 320L * 1024 * 1024) { "解压资源超出安全预算" }
                    output?.write(buffer, 0, n)
                }
            } finally { output?.close() }
        }
    }

    private fun extractZip(source: InputStream, staging: File) {
        val extraction = ModelExtraction(staging)
        ZipInputStream(source).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                extraction.entry(entry.name, entry.isDirectory) { zip.read(it) }
                zip.closeEntry()
            }
        }
    }

    private fun extractRar(file: File, staging: File) {
        val extraction = ModelExtraction(staging)
        val archive = Archive.readNew()
        try {
            Archive.readSupportFilterNone(archive)
            Archive.readSupportFormatRar(archive)
            Archive.readSupportFormatRar5(archive)
            Archive.readOpenFileName(archive, file.absolutePath.toByteArray(Charsets.UTF_8), 16384L)
            while (true) {
                val entry = Archive.readNextHeader(archive)
                if (entry == 0L) break
                require(!RarArchiveEntry.isEncrypted(entry)) { "暂不支持加密 RAR，请先解密" }
                val type = RarArchiveEntry.filetype(entry)
                require((type == RarArchiveEntry.AE_IFREG || type == RarArchiveEntry.AE_IFDIR) &&
                    RarArchiveEntry.hardlink(entry) == null && RarArchiveEntry.symlink(entry) == null) {
                    "RAR 存在不支持的链接或特殊文件"
                }
                val name = RarArchiveEntry.pathnameUtf8(entry)
                    ?: RarArchiveEntry.pathname(entry)?.toString(Charsets.UTF_8)
                    ?: error("无法识别 RAR 文件名")
                extraction.entry(name, type == RarArchiveEntry.AE_IFDIR) { bytes ->
                    val buffer = ByteBuffer.wrap(bytes)
                    Archive.readData(archive, buffer)
                    buffer.position()
                }
            }
        } finally { Archive.readFree(archive) }
    }

    /** Import a ZIP or RAR model into the shared library, without binding it to any character. */
    suspend fun importModelToLibrary(context: Context, uri: Uri): String =
        importModel(context, LIBRARY_OWNER_ID, uri)

    data class ArchiveEntry(val settings: String, val label: String)

    internal fun decodeUName(name: String): String {
        val pattern = Regex("#U([0-9a-fA-F]{4,6})")
        if (!pattern.containsMatchIn(name)) return name
        return pattern.replace(name) { match ->
            val code = match.groupValues[1].toIntOrNull(16) ?: return@replace match.value
            if (code in 0..0x10FFFF) String(Character.toChars(code)) else match.value
        }
    }

    private fun decodeUFileNames(root: File) {
        root.walkTopDown().filter { it.isFile }.forEach { file ->
            val decoded = decodeUName(file.name)
            if (decoded != file.name) {
                val target = File(file.parentFile, decoded)
                if (!target.exists()) file.renameTo(target)
            }
        }
        root.walkTopDown().filter { it.isDirectory && it != root }
            .sortedByDescending { it.relativeTo(root).invariantSeparatorsPath.count { ch -> ch == '/' } }
            .forEach { dir ->
                val decoded = decodeUName(dir.name)
                if (decoded != dir.name) {
                    val target = File(dir.parentFile, decoded)
                    if (!target.exists()) dir.renameTo(target)
                }
            }
    }

    private fun archivesJson(entries: List<ArchiveEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().put("settings", entry.settings).put("label", entry.label))
        }
        return array.toString()
    }

    private fun readArchives(context: Context, characterId: String): List<ArchiveEntry> {
        val raw = prefs(context).getString("archives:$characterId", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val settings = obj.optString("settings").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ArchiveEntry(settings, obj.optString("label").takeIf { it.isNotBlank() } ?: settings)
            }
        }.getOrDefault(emptyList())
    }

    fun listArchives(context: Context, characterId: String): List<ArchiveEntry> {
        // Older installations sometimes have an active model but no archive
        // index. Always expose that exact file, including its calibrated URL,
        // rather than forcing a second import in the video call.
        val indexed = readArchives(context, characterId)
        val active = prefs(context).getString("model:$characterId", null)
        val entries = if (active != null && indexed.none { it.settings == active }) {
            indexed + ArchiveEntry(active, modelLabel(context, characterId).ifBlank { "已上传模型" })
        } else indexed
        return entries.distinctBy { it.settings }.filter { entry ->
            if (!entry.settings.startsWith("models/") || entry.settings.contains("..")) return@filter false
            val file = File(base(context), entry.settings)
            file.isFile && inside(base(context), file)
        }
    }

    /** All imported model files are reusable rigs, not character memories.
     * An existing ZIP is never re-imported just to use it for another role.
     */
    fun listAvailableModels(context: Context): List<ArchiveEntry> {
        val ids = prefs(context).all.keys.mapNotNull { key ->
            when {
                key.startsWith("archives:") -> key.removePrefix("archives:")
                key.startsWith("model:") -> key.removePrefix("model:")
                else -> null
            }
        }.filter(String::isNotBlank).distinct()
        return ids.flatMap { listArchives(context, it) }
            .distinctBy { it.settings }.sortedBy { it.label }
    }

    fun useExistingModel(context: Context, characterId: String, settings: String): Boolean {
        if (characterId.isBlank()) return false
        val selected = listAvailableModels(context).firstOrNull { it.settings == settings }
            ?: return false
        val file = File(base(context), settings)
        if (!inside(base(context), file) || !file.isFile) return false
        val archives = listArchives(context, characterId).toMutableList()
        if (archives.none { it.settings == settings }) archives.add(selected)
        val editor = prefs(context).edit()
            .putString("model:$characterId", settings)
            .putString("label:$characterId", selected.label)
            .putString("archives:$characterId", archivesJson(archives))
        val preview = runCatching { genuinePortrait(file) }.getOrNull()
            ?.relativeTo(base(context))?.invariantSeparatorsPath
        if (preview != null) editor.putString("preview:$characterId", preview)
        else editor.remove("preview:$characterId")
        if (!editor.commit()) return false
        revisionState.value++
        return true
    }

    fun currentModelSettings(context: Context, characterId: String): String? =
        prefs(context).getString("model:$characterId", null)

    fun listModeledCharacters(context: Context): List<Pair<String, String>> {
        val all = prefs(context).all
        return all.keys.filter { it.startsWith("model:") }.mapNotNull { key ->
            val id = key.removePrefix("model:")
            val relative = all[key] as? String ?: return@mapNotNull null
            if (id.isBlank() || id == LIBRARY_OWNER_ID || !relative.startsWith("models/") || relative.contains("..")) return@mapNotNull null
            id to (prefs(context).getString("label:$id", null).takeIf { !it.isNullOrBlank() } ?: id)
        }.sortedBy { it.second }
    }

    fun switchArchive(context: Context, characterId: String, settings: String): Boolean {
        val entry = listArchives(context, characterId).find { it.settings == settings } ?: return false
        val file = File(base(context), settings)
        if (!file.isFile || !inside(base(context), file)) return false
        val portrait = genuinePortrait(file)
        val editor = prefs(context).edit().putString("model:$characterId", settings)
            .putString("label:$characterId", entry.label)
        val preview = portrait?.relativeTo(base(context))?.invariantSeparatorsPath
        if (preview != null) editor.putString("preview:$characterId", preview)
        else editor.remove("preview:$characterId")
        if (!editor.commit()) return false
        revisionState.value++
        return true
    }

    /** Delete only a verified archive; never remove a sibling or another role's model. */
    fun deleteArchive(context: Context, characterId: String, settings: String): Boolean {
        val entries = listArchives(context, characterId)
        if (entries.none { it.settings == settings }) return false
        val remaining = entries.filterNot { it.settings == settings }
        val current = prefs(context).getString("model:$characterId", null)
        val fallback = remaining.firstOrNull()
        val editor = prefs(context).edit()
            .putString("archives:$characterId", archivesJson(remaining))
        if (current == settings) {
            if (fallback != null) {
                editor.putString("model:$characterId", fallback.settings)
                    .putString("label:$characterId", fallback.label)
                val fallbackFile = File(base(context), fallback.settings)
                val preview = runCatching { genuinePortrait(fallbackFile) }.getOrNull()
                    ?.relativeTo(base(context))?.invariantSeparatorsPath
                if (preview != null) editor.putString("preview:$characterId", preview)
                else editor.remove("preview:$characterId")
            } else {
                editor.remove("model:$characterId").remove("label:$characterId")
                    .remove("preview:$characterId")
            }
        }
        if (!editor.commit()) return false
        // One rig may now be selected by several characters. Unbinding a
        // role's archive is NOT permission to destroy another role's asset or
        // model-URL-keyed calibration. Collect only when the last reference is gone.
        val stillReferenced = listAvailableModels(context).any { it.settings == settings }
        if (!stillReferenced) {
            val oldUrl = "https://appassets.androidplatform.net/private/" +
                settings.split('/').joinToString("/") { Uri.encode(it) }
            context.getSharedPreferences("lulu_live2d_touch_zones_v1", Context.MODE_PRIVATE)
                .edit().remove(oldUrl).apply()
            deleteImportedFolder(context, settings)
        }
        revisionState.value++
        return true
    }

    private fun ownerIds(context: Context): List<String> =
        prefs(context).all.keys.mapNotNull { key ->
            when {
                key.startsWith("archives:") -> key.removePrefix("archives:")
                key.startsWith("model:") -> key.removePrefix("model:")
                else -> null
            }
        }.filter(String::isNotBlank).distinct()

    /**
     * Remove a model from the library entirely: unbind it from every
     * character (each falls back to its next archived model, as in
     * [deleteArchive]) and drop the library registration. The model folder
     * and its touch calibration are deleted by the last per-owner removal,
     * once no reference remains.
     */
    fun deleteFromLibrary(context: Context, settings: String): Boolean {
        var removed = false
        for (owner in ownerIds(context)) {
            if (listArchives(context, owner).any { it.settings == settings } &&
                deleteArchive(context, owner, settings)
            ) removed = true
        }
        return removed
    }

    private fun validateReference(root: File, directory: File, relative: String) {
        val target = File(directory, relative.replace('\\', '/'))
        require(inside(root, target) && target.isFile) { "模型资源缺失或越界：$relative" }
    }
    private fun deleteImportedFolder(context: Context, relative: String) {
        val parts = relative.split('/')
        if (parts.size < 4 || parts[0] != "models") return
        val folder = File(base(context), parts.take(3).joinToString("/"))
        if (inside(base(context), folder)) folder.deleteRecursively()
    }
    private fun inside(root: File, target: File) = runCatching {
        target.canonicalPath.startsWith(root.canonicalPath + File.separator)
    }.getOrDefault(false)
}
