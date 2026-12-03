package com.jiacimu.lulu

import android.content.Context
import android.net.Uri
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class LuluSticker(
    val id: String,
    val uri: String,
    val name: String,
    val favorite: Boolean = false,
    val pack: String = "我的添加",
    val visualDescription: String = "",
    val usageHint: String = "",
    val sourceUrl: String = "",
)

/**
 * Personal sticker shelf without preinstalled artwork. Imported images remain
 * available offline. Removing shelf entries preserves already-sent images.
 */
internal object StickerLibraryStore {
    private const val PREF_NAME = "lulu_sticker_library_v1"
    private const val PREF_KEY = "items"
    private const val MAX_ITEMS = 220
    private const val MAX_BYTES = 5 * 1024 * 1024
    private var appContext: Context? = null
    // Retire only exact historical built-in IDs, not user imports or pack names.
    internal val retiredDefaultStickerIds = setOf(
        "1F430", "1F407", "1F43C", "1F43B", "1F439", "1F42D", "1F436", "1F424",
        "1F63A", "1F638", "1F63B", "1F63D", "1F63C", "1F640", "1F63F", "1F63E", "1F639",
        "1F970", "1F979", "1F92D", "1F914", "1F92F", "1F440", "1F973", "1F97A", "1F60E", "1F633", "1F634", "1F44D",
    ).map { "openmoji-${it.lowercase()}" }.toSet()

    internal fun withoutRetiredDefaults(stickers: List<LuluSticker>): List<LuluSticker> =
        stickers.filterNot { it.id in retiredDefaultStickerIds }

    private val mutableItems = MutableStateFlow<List<LuluSticker>>(emptyList())
    val items = mutableItems.asStateFlow()

    @Synchronized fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(PREF_KEY, "[]").orEmpty()
        val loaded = runCatching {
            val values = JSONArray(raw)
            (0 until values.length()).mapNotNull { i ->
                val json = values.optJSONObject(i) ?: return@mapNotNull null
                val id = json.optString("id")
                val uri = json.optString("uri")
                if (id.isBlank() || uri.isBlank()) null else LuluSticker(
                    id, uri, json.optString("name").take(90),
                    json.optBoolean("favorite"),
                    json.optString("pack").ifBlank { "我的添加" }.take(40),
                    json.optString("visualDescription").take(400),
                    json.optString("usageHint").take(160),
                    json.optString("sourceUrl"),
                )
            }.distinctBy(LuluSticker::id).take(MAX_ITEMS)
        }.getOrDefault(emptyList())
        val retained = withoutRetiredDefaults(loaded)
        mutableItems.value = retained
        // Preserve old image files referenced by chat, but persist the filtered shelf.
        if (retained.size != loaded.size) update { it }
    }

    @Synchronized private fun update(transform: (List<LuluSticker>) -> List<LuluSticker>) {
        val context = appContext ?: return
        val next = transform(mutableItems.value).take(MAX_ITEMS)
        val json = JSONArray()
        for (sticker in next) json.put(JSONObject()
            .put("id", sticker.id).put("uri", sticker.uri)
            .put("name", sticker.name).put("favorite", sticker.favorite)
            .put("pack", sticker.pack)
            .put("visualDescription", sticker.visualDescription)
            .put("usageHint", sticker.usageHint).put("sourceUrl", sticker.sourceUrl))
        if (context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putString(PREF_KEY, json.toString()).commit()) {
            mutableItems.value = next
        }
    }

    fun byId(context: Context, id: String): LuluSticker? {
        initialize(context)
        return items.value.firstOrNull { it.id == id }
    }

    /** A persisted sticker record is not proof that its backed-up image bytes
     * still exist. Missing images must fail before a chat message is saved. */
    internal fun canActuallySend(context: Context, sticker: LuluSticker): Boolean =
        runCatching {
            context.contentResolver.openInputStream(Uri.parse(sticker.uri))?.use { stream ->
                stream.read() >= 0
            } == true
        }.getOrDefault(false)

    /** Visual facts and possible usage remain separate for models without vision. */
    fun imageDescription(sticker: LuluSticker): String = buildString {
        append("表情包；")
        if (sticker.visualDescription.isNotBlank()) {
            append("画面：").append(sticker.visualDescription.take(400))
        } else {
            append("画面尚无识图描述")
        }
        append("；名字：").append(sticker.name)
        sticker.usageHint.takeIf(String::isNotBlank)?.let {
            append("；可表达的语气：").append(it.take(160))
        }
    }

    fun promptCandidates(
        context: Context, cues: String = "", recentConversation: String = "", actorMood: String = "",
        limit: Int = 8,
    ): List<LuluSticker> {
        initialize(context)
        return selectPromptStickers(items.value, limit.coerceIn(1, 8), StickerRetrievalContext(
            userMessage = cues, recentConversation = recentConversation, actorMood = actorMood,
        )) { canActuallySend(context, it) }
    }

    fun prompt(
        context: Context, cues: String = "", recentConversation: String = "", actorMood: String = "",
    ): String = prompt(promptCandidates(context, cues, recentConversation, actorMood))

    fun prompt(available: List<LuluSticker>, compact: Boolean = false): String {
        if (available.isEmpty()) return "角色支持图片表情包（与颜文字是两种不同功能），但本次真实可选图库为空（用户尚未导入或本轮没有合适候选）。此时不要捏造 stickerId、不要尝试发送不存在的图片；也不要说角色永远没有表情包功能。仍可用颜文字、emoji 和正常语言。"
        if (compact) return buildString {
            appendLine("【本轮可发送表情包候选｜只用下列真实 stickerId，未附图且无描述不猜画面】")
            // Reuse identical descriptions/hints across candidates instead of
            // discarding their meaning to meet the compact prompt budget.
            val descriptions = available.map { it.visualDescription.trim().take(90).ifBlank { "未识图" } }
            val usages = available.map { sticker ->
                sticker.usageHint.trim().take(40).takeIf { it.isNotBlank() && it != sticker.name }
            }
            val sharedDescriptions = descriptions.groupingBy { it }.eachCount()
                .filterValues { it > 1 }.keys.withIndex().associate { it.value to "D${it.index + 1}" }
            val sharedUsages = usages.filterNotNull().groupingBy { it }.eachCount()
                .filterValues { it > 1 }.keys.withIndex().associate { it.value to "U${it.index + 1}" }
            sharedDescriptions.forEach { (value, key) -> appendLine("画面$key=$value") }
            sharedUsages.forEach { (value, key) -> appendLine("语气$key=$value") }
            available.forEachIndexed { index, sticker ->
                val desc = descriptions[index]
                val usage = usages[index]
                append("- stickerId=${sticker.id}｜${sticker.name}｜画面=${sharedDescriptions[desc] ?: desc}")
                if (usage != null) append("｜语气=${sharedUsages[usage] ?: usage}")
                if (sticker.favorite) append("｜收藏")
                appendLine()
            }
        }
        return buildString {
            appendLine("【本轮社交语境检索的真实可发送表情包候选】")
            appendLine("这里的「实际画面」是已存的文字说明；若同一轮另附了候选原图，你可依据实际可见像素判断对应图片，未附图且无描述的表情不可猜画面。可能用法只是社交语气建议，不代表图片里真的有这些动作。")
            appendLine("根据本人想表达的态度与已设置的图片表情偏好，选贴切的真实 stickerId。合适的图可以独立成一拍，也可以跟在文字后面。")
            available.forEach { sticker ->
                appendLine("- stickerId=${sticker.id}；分组=${sticker.pack}；表情名=${sticker.name}；实际画面=${sticker.visualDescription.ifBlank { "未经识图，画面内容尚不确定" }}；可能用法=${sticker.usageHint.ifBlank { sticker.name }}；${if (sticker.favorite) "用户收藏" else "普通"}")
            }
        }
    }

    fun rename(id: String, name: String, description: String? = null, usage: String? = null) = update { list ->
        list.map { sticker ->
            if (sticker.id != id) sticker else sticker.copy(
                name = name.trim().take(90).ifBlank { "自选表情" },
                visualDescription = description?.trim()?.take(400) ?: sticker.visualDescription,
                usageHint = usage?.trim()?.take(160) ?: sticker.usageHint,
            )
        }
    }

    fun toggleFavorite(id: String) = update { list ->
        list.map { if (it.id == id) it.copy(favorite = !it.favorite) else it }
    }

    fun move(id: String, direction: Int) = update { old ->
        val from = old.indexOfFirst { it.id == id }
        val to = from + direction.coerceIn(-1, 1)
        if (from < 0 || to !in old.indices || old[from].pack != old[to].pack) old
        else old.toMutableList().apply { add(to, removeAt(from)) }
    }

    fun remove(id: String) = update { list ->
        list.filterNot { it.id == id }
    }

    /** Download and verify a user-selected HTTPS image; keep the copied bytes offline. */
    suspend fun importRemote(context: Context, entry: StickerImportEntry): Result<LuluSticker> =
        withContext(Dispatchers.IO) {
            runCatching {
                initialize(context)
                items.value.firstOrNull { it.sourceUrl == entry.url }?.let { return@runCatching it }
                check(items.value.size < MAX_ITEMS) { "表情包数量已达上限（$MAX_ITEMS）" }
                val url = URL(entry.url)
                require(url.protocol == "https" && url.userInfo == null) { "仅支持 HTTPS 图片直链" }
                val host = url.host.lowercase()
                require(host.isNotBlank() && host != "localhost" && !host.endsWith(".localhost")
                    && !host.endsWith(".local") && !host.endsWith(".internal")) {
                    "不能导入本地或内网地址"
                }
                val addresses = java.net.InetAddress.getAllByName(host)
                require(addresses.isNotEmpty() && addresses.all {
                    !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isSiteLocalAddress
                        && !it.isLinkLocalAddress && !it.isMulticastAddress
                }) { "不能导入本地或内网地址" }
                val connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 8_000
                connection.readTimeout = 10_000
                connection.instanceFollowRedirects = false
                try {
                    check(connection.responseCode == 200) { "图片请求失败：HTTP ${connection.responseCode}，请使用图片直链" }
                    val mime = connection.contentType.orEmpty().substringBefore(';').trim().lowercase()
                    val extension = when (mime) {
                        "image/png" -> "png"
                        "image/jpeg", "image/jpg" -> "jpg"
                        "image/gif" -> "gif"
                        "image/webp" -> "webp"
                        else -> error("链接不是 PNG/JPG/GIF/WebP 图片：$mime")
                    }
                    check(connection.contentLengthLong < 0 || connection.contentLengthLong <= MAX_BYTES) {
                        "单张图片不能超过 5MB"
                    }
                    val id = UUID.randomUUID().toString()
                    val folder = File(context.applicationContext.filesDir, "sticker-library").apply { mkdirs() }
                    val file = File(folder, "$id.$extension")
                    try {
                        connection.inputStream.use { input ->
                            file.outputStream().use { output ->
                                val bytes = ByteArray(16_384)
                                var total = 0
                                while (true) {
                                    val count = input.read(bytes)
                                    if (count < 0) break
                                    total += count
                                    check(total <= MAX_BYTES) { "单张图片不能超过 5MB" }
                                    output.write(bytes, 0, count)
                                }
                            }
                        }
                        check(file.length() > 0L) { "图片为空" }
                        val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, probe)
                        check(probe.outWidth in 1..10_000 && probe.outHeight in 1..10_000
                            && probe.outWidth.toLong() * probe.outHeight <= 25_000_000) {
                            "图片无法解码或分辨率过高"
                        }
                        val sticker = LuluSticker(
                            id, Uri.fromFile(file).toString(), entry.name,
                            pack = entry.pack, visualDescription = entry.visualDescription,
                            usageHint = entry.usageHint, sourceUrl = entry.url,
                        )
                        update { old -> if (old.any { it.sourceUrl == entry.url }) old else old + sticker }
                        check(items.value.any { it.id == id }) { "图片保存失败" }
                        sticker
                    } catch (failure: Throwable) {
                        file.delete()
                        throw failure
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }


    /** Import one local ZIP member with stable content-based ID (reimports deduplicate). */
    suspend fun importPackedImage(
        context: Context, source: File, extension: String,
        name: String, pack: String, description: String, usage: String,
    ): Result<LuluSticker> = withContext(Dispatchers.IO) {
        runCatching {
            initialize(context)
            require(extension in setOf("png", "jpg", "jpeg", "gif", "webp")) { "不支持的图片类型" }
            require(source.isFile && source.length() in 1..MAX_BYTES.toLong()) { "单张图片不能超过 5MB" }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            source.inputStream().use { stream ->
                val buffer = ByteArray(16_384)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            val id = "import-" + digest.digest().joinToString("") { "%02x".format(it) }.take(32)
            items.value.firstOrNull { it.id == id }?.let { return@runCatching it }
            check(items.value.size < MAX_ITEMS) { "表情包数量已达上限" }
            val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.absolutePath, probe)
            require(probe.outWidth in 1..10_000 && probe.outHeight in 1..10_000
                && probe.outWidth.toLong() * probe.outHeight <= 25_000_000) { "图片无效或分辨率过高" }
            val folder = File(context.applicationContext.filesDir, "sticker-library").apply { mkdirs() }
            val file = File(folder, "$id.$extension")
            try {
                source.copyTo(file, overwrite = true)
                val sticker = LuluSticker(
                    id, Uri.fromFile(file).toString(), name.trim().take(90).ifBlank { "自选表情" },
                    pack = pack.trim().take(40).ifBlank { "我的添加" },
                    visualDescription = description.trim().take(400),
                    usageHint = usage.trim().take(160),
                )
                update { old -> if (old.any { it.id == id }) old else old + sticker }
                check(items.value.any { it.id == id }) { "保存表情包失败" }
                sticker
            } catch (failure: Throwable) {
                file.delete()
                throw failure
            }
        }
    }

    suspend fun importImage(context: Context, selected: Uri, label: String = "", pack: String = "我的添加"): Result<LuluSticker> =
        withContext(Dispatchers.IO) {
            runCatching {
                initialize(context)
                check(items.value.size < MAX_ITEMS) { "表情包数量已达上限" }
                val type = context.contentResolver.getType(selected).orEmpty().lowercase()
                require(type.startsWith("image/")) { "请选择图片、GIF 或 WebP" }
                val extension = when (type) {
                    "image/png" -> "png"
                    "image/jpeg" -> "jpg"
                    "image/gif" -> "gif"
                    "image/webp" -> "webp"
                    else -> error("暂不支持此图片格式：$type")
                }
                val id = UUID.randomUUID().toString()
                val folder = File(context.applicationContext.filesDir, "sticker-library").apply { mkdirs() }
                val file = File(folder, "$id.$extension")
                try {
                    context.contentResolver.openInputStream(selected)?.use { input ->
                        file.outputStream().use { output ->
                            val bytes = ByteArray(16_384)
                            var total = 0
                            while (true) {
                                val count = input.read(bytes)
                                if (count < 0) break
                                total += count
                                check(total <= MAX_BYTES) { "图片太大了，请选 5MB 以内的表情包" }
                                output.write(bytes, 0, count)
                            }
                        }
                    } ?: error("无法读取选中的图片")
                    check(file.length() > 0L) { "图片内容为空" }
                    val sticker = LuluSticker(id, Uri.fromFile(file).toString(), label.ifBlank { "自选表情" }, pack = pack)
                    update { old -> old + sticker }
                    check(items.value.any { it.id == id }) { "保存到表情图库失败" }
                    sticker
                } catch (error: Throwable) {
                    file.delete()
                    throw error
                }
            }
        }
}
