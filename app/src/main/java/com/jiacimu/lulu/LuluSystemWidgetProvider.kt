package com.jiacimu.lulu

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.RemoteViews
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.util.SizeF
import android.util.TypedValue
import com.jiacimu.lulu.data.ChatRowStorage
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.DigitalWorldExpansionStore
import com.jiacimu.lulu.data.MomentFriendAccess
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.LuluChatMessage
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import android.widget.Toast
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

internal enum class SystemWidgetKind(val label: String, val needsRole: Boolean = false) {
    CLOCK("极简时钟"), CALENDAR("今日日期"), COUNTDOWN("纪念日 / 倒数日"),
    TODO("今日待办 · 桌面打卡"), TIMETABLE("下一项时间安排"), PHOTO("照片相框"),
    SHORTCUT("一键聊天", true), FOCUS("专注计时"),
    STATUS("最近状态", true), MESSAGE("角色留言", true), THOUGHT("最近心声", true), MOMENT("朋友圈", true)
}
internal enum class SystemWidgetSkin(val label: String, val background: Int, val ink: Int, val muted: Int) {
    LIGHT("暖奶油", R.drawable.lulu_system_widget_light, 0xFF3B332E.toInt(), 0xFF75665D.toInt()),
    DARK("深灰", R.drawable.lulu_system_widget_dark, 0xFFF7F7F9.toInt(), 0xFFC6C6D0.toInt()),
    LAVENDER("浅紫", R.drawable.lulu_system_widget_lavender, 0xFF30283E.toInt(), 0xFF6F627F.toInt()),
    SAGE("鼠尾草绿", R.drawable.lulu_system_widget_sage, 0xFF293B32.toInt(), 0xFF52675A.toInt()),
    ROSE("烟粉", R.drawable.lulu_system_widget_rose, 0xFF493139.toInt(), 0xFF805D65.toInt()),
    INK("墨色", R.drawable.lulu_system_widget_ink, 0xFFF5F1E8.toInt(), 0xFFCDC8BC.toInt())
}
internal data class SystemWidgetConfig(val characterId: String, val kind: SystemWidgetKind, val skin: SystemWidgetSkin,
    val title: String = "", val targetDate: String = "", val photoUri: String = "")
internal data class SystemWidgetRole(val id: String, val name: String, val avatar: String?)
internal data class SystemWidgetText(val text: String, val at: Instant? = null)
internal data class SystemWidgetChat(val conversationId: String, val latest: SystemWidgetText?)

/** Read-only projections of the authoritative persisted stores. No model calls,
 * synthetic messages, extra memory or background-companion wake-ups. */
internal object SystemWidgetProjection {
    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
    private fun array(raw: String?): JSONArray? = runCatching { JSONArray(raw ?: "[]") }.getOrNull()
    private fun JSONObject.time(key: String): Instant? =
        runCatching { Instant.parse(getString(key)) }.getOrNull()?.takeUnless { it == Instant.EPOCH }
    private fun JSONObject.nonBlank(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf(String::isNotBlank)
    private fun String.cardText(): String = trim().replace(Regex("\\s+"), " ").take(600)

    fun roles(raw: String?): List<SystemWidgetRole> = array(raw).objects().mapNotNull { row ->
        val id = row.nonBlank("characterId") ?: return@mapNotNull null
        SystemWidgetRole(id, row.nonBlank("displayName") ?: "未命名角色", row.nonBlank("avatarUri"))
    }.distinctBy { it.id }

    fun presence(raw: String?, id: String, kind: SystemWidgetKind): SystemWidgetText? {
        val row = array(raw).objects().firstOrNull { it.optString("characterId") == id } ?: return null
        val time = row.time("updatedAt") ?: return null
        val text = when (kind) {
            SystemWidgetKind.THOUGHT -> if (row.optBoolean("showInHistory", true)) row.nonBlank("innerThought") else null
            SystemWidgetKind.STATUS -> listOfNotNull(row.nonBlank("mood"), row.nonBlank("statusText"))
                .distinct().joinToString(" · ").takeIf(String::isNotBlank)
            else -> null
        } ?: return null
        return SystemWidgetText(text.cardText(), time)
    }

    fun chats(raw: String?): Map<String, SystemWidgetChat> = chats(raw, null)

    fun chats(raw: String?, boundRoles: Set<String>?,
              previews: Set<String>? = boundRoles): Map<String, SystemWidgetChat> {
        val root = runCatching { JSONObject(raw ?: "{}") }.getOrNull() ?: return emptyMap()
        val messages = root.optJSONObject("messages") ?: return emptyMap()
        return root.optJSONArray("conversations").objects().asSequence()
            .filter { it.isNull("groupChat") && it.nonBlank("id") != null && it.nonBlank("characterId") != null }
            .filter { boundRoles == null || it.optString("characterId") in boundRoles }
            .sortedByDescending { it.time("updatedAt") ?: Instant.EPOCH }
            .distinctBy { it.optString("characterId") }
            .associate { conversation ->
                val id = conversation.optString("id")
                val role = conversation.optString("characterId")
                if (previews != null && role !in previews) return@associate role to SystemWidgetChat(id, null)
                val rows = messages.optJSONArray(id).objects()
                val hidden = rows.asSequence().filter {
                    it.optString("conversationId") == id && it.optString("sender") == "System"
                }.mapNotNull { recalledMessageIdFromReceipt(it.optString("content")) }.toSet()
                // Same-millisecond rows: stored order decides the latest, as in SQLite.
                val latest = rows.asReversed().asSequence().filter { row ->
                    row.optString("id") !in hidden &&
                        row.optString("conversationId") == id && row.optString("sender") == "Character" &&
                        row.optString("status") == "Sent" && !row.optBoolean("onBehalfByOwner") &&
                        (row.isNull("authorCharacterId") || row.optString("authorCharacterId") == role)
                }.mapNotNull { row ->
                    val content = row.nonBlank("content") ?: return@mapNotNull null
                    val time = row.time("createdAt") ?: return@mapNotNull null
                    // Do not put attachment payloads or encoded images on the launcher.
                    val text = if (content.startsWith("data:") || content.startsWith("{") ||
                        content.startsWith("[") || content.length > 4000) "一条消息 · 点击查看" else content.cardText()
                    SystemWidgetText(text, time)
                }.maxByOrNull { it.at?.toEpochMilli() ?: Long.MIN_VALUE }
                role to SystemWidgetChat(id, latest)
            }
    }

    fun moment(raw: String?, id: String): SystemWidgetText? = moment(raw, id, null)

    fun moment(raw: String?, id: String, owner: SystemWidgetAudience?): SystemWidgetText? {
        if (!(owner?.canViewMoment(id) ?: MomentFriendAccess.ownerCanViewIfReady(id))) return null
        return array(raw).objects().asSequence()
            .filter { it.optString("authorType") == "Character" && it.optString("authorCharacterId") == id }
            .mapNotNull { row ->
                val at = row.time("createdAt") ?: return@mapNotNull null
                val text = row.nonBlank("content")?.cardText()
                    ?: row.nonBlank("imageUri")?.let { "分享了一张照片" } ?: return@mapNotNull null
                SystemWidgetText(text, at)
            }.maxByOrNull { it.at ?: Instant.EPOCH }
    }

    fun focusSeconds(running: Boolean, countUp: Boolean, remaining: Int, anchor: Long, now: Long): Long {
        if (!running || anchor <= 0L) return remaining.coerceAtLeast(0).toLong()
        return if (countUp) remaining.coerceAtLeast(0).toLong() + ((now - anchor).coerceAtLeast(0L) / 1000L)
        else ((anchor - now).coerceAtLeast(0L) + 999L) / 1000L
    }

    // Keep the in-memory projection consistent for callers with no persisted rows.
    // The launcher itself uses committed rows to avoid briefly publishing failed writes.
    fun liveChats(): Map<String, SystemWidgetChat>? = liveChats(MigratedDomainStores.chat)

    fun liveChats(chat: com.jiacimu.lulu.data.InMemoryLuluChatStore): Map<String, SystemWidgetChat>? {
        val conversations = chat.conversations.value
        if (conversations.isEmpty()) return null
        return conversations.asSequence().filter { it.groupChat == null && it.characterId.isNotBlank() }
            .sortedByDescending { it.updatedAt }.distinctBy { it.characterId }
            .associate { conversation ->
                val history = chat.recordedMessages(conversation.id)
                val hidden = recalledMessageIds(history)
                val latest = history.asReversed().asSequence().filter { message ->
                    message.id !in hidden &&
                        message.conversationId == conversation.id && message.sender == LuluChatMessage.Sender.Character &&
                        message.status == LuluChatMessage.Status.Sent && !message.onBehalfByOwner &&
                        (message.authorCharacterId == null || message.authorCharacterId == conversation.characterId) &&
                        message.content.isNotBlank()
                }.maxByOrNull { it.createdAt.toEpochMilli() }?.let {
                    val content = it.content.trim()
                    val text = if (content.startsWith("data:") || content.startsWith("{") ||
                        content.startsWith("[") || content.length > 4000) "一条消息 · 点击查看" else content.cardText()
                    SystemWidgetText(text, it.createdAt)
                }
                conversation.characterId to SystemWidgetChat(conversation.id, latest)
            }
    }
}

internal object LuluSystemWidgetRuntime {
    private const val CONFIG = "lulu_system_widgets_v1"
    private const val CHARACTERS = SystemWidgetAudience.CHARACTERS
    private const val CHAT = SystemWidgetChatStamp.PREFS
    private const val PRESENCE = "lulu_companion_presence"
    private const val MOMENTS = "lulu_moments"
    private const val FOCUS = "lulu_study_focus"
    private const val TODO = "lulu_self_todo_v2"
    private const val LEGACY_TODO = "lulu_self_preface_v1"
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var application: Context? = null
    private val watched = mutableListOf<SharedPreferences>()
    private const val MESSAGE_REFRESH = 1
    private const val FEED_REFRESH = 2
    private const val AUDIENCE_REFRESH = 4
    private val pendingRefresh = AtomicInteger()
    private var projectedStamp: SystemWidgetChatStamp? = null
    private var projectedRoles: Set<String> = emptySet()
    private var projectedPreviews = emptySet<String>()
    private var projectedAudience: SystemWidgetAudience? = null
    private var chatProjection = emptyMap<String, SystemWidgetChat>()
    private val refresh = Runnable { application?.let { updateAsync(it) } }
    @Volatile private var timedIds = intArrayOf()
    private val timerRefresh = Runnable { application?.let { updateAsync(it, timedIds) } }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { pref, key ->
        val app = application ?: return@OnSharedPreferenceChangeListener
        val scope = when {
            key == null -> AUDIENCE_REFRESH
            key == ChatRowStorage.REVISION || key == ChatRowStorage.MARKER ||
                (key == ChatRowStorage.LEGACY_KEY && pref === prefs(app, CHAT)) -> MESSAGE_REFRESH
            key == "posts_v1" || key == MomentFriendAccess.LINKS ||
                key == MomentFriendAccess.OWNER_REMOVED -> FEED_REFRESH
            key == "state_v1" || key == SystemWidgetAudience.DELETED ||
                key == DigitalWorldExpansionStore.KEY_RESIDENTS || key == DigitalLifeProfileStore.KEY_STATE ||
                key == DigitalLifeProfileStore.LEGACY_KEY_STATE -> AUDIENCE_REFRESH
            else -> 0
        }
        if (scope != 0) requestPrivateRefresh(scope)
        if (key == null || key == "states_v1" ||
            pref == prefs(app, FOCUS) || pref == prefs(app, TODO) || pref == prefs(app, LEGACY_TODO)) {
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, 350L)
        }
    }
    private fun prefs(context: Context, name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun manager(context: Context) = AppWidgetManager.getInstance(context)
    private fun providers(context: Context) = listOf(
        LuluSystemWidgetProvider::class.java, LuluSystemWidgetWideProvider::class.java,
        LuluSystemWidgetMediumProvider::class.java, LuluSystemWidgetTallProvider::class.java,
        LuluSystemWidgetSquareProvider::class.java, LuluSystemWidgetLargeProvider::class.java
    ).map { ComponentName(context, it) }
    private fun ids(context: Context) = providers(context).flatMap {
        manager(context).getAppWidgetIds(it).asIterable()
    }.distinct().toIntArray()

    @Synchronized fun install(context: Context) {
        val app = context.applicationContext
        if (application === app || ids(app).isEmpty()) return
        application = app
        watched.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
        watched.clear()
        listOf(CHARACTERS, CHAT, PRESENCE, MOMENTS, FOCUS, TODO, LEGACY_TODO,
            MomentFriendAccess.PREFS, DigitalWorldExpansionStore.PREFS_NAME,
            DigitalLifeProfileStore.PREFS_NAME).forEach { name ->
            prefs(app, name).also { it.registerOnSharedPreferenceChangeListener(listener); watched.add(it) }
        }
        ChatRowStorage.onWidgetCommit = { requestPrivateRefresh(MESSAGE_REFRESH) }
        worker.execute { dropChats() }
        updateAsync(app)
    }

    @Synchronized fun uninstallIfUnused(context: Context) {
        if (ids(context).isNotEmpty()) return
        watched.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
        watched.clear()
        application = null
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(timerRefresh)
        ChatRowStorage.onWidgetCommit = null
        worker.execute { dropChats() }
    }

    fun owns(context: Context, id: Int): Boolean =
        id != AppWidgetManager.INVALID_APPWIDGET_ID && manager(context).getAppWidgetInfo(id)?.provider in providers(context)

    fun roles(context: Context): List<SystemWidgetRole> =
        runCatching { SystemWidgetAudience.read(context).roles.values.toList() }.getOrDefault(emptyList())

    fun config(context: Context, id: Int): SystemWidgetConfig? = runCatching {
        val row = JSONObject(prefs(context, CONFIG).getString(id.toString(), null) ?: return null)
        SystemWidgetConfig(row.getString("characterId"), SystemWidgetKind.valueOf(row.getString("kind")),
            SystemWidgetSkin.valueOf(row.getString("skin")), row.optString("title"),
            row.optString("targetDate"), row.optString("photoUri"))
    }.getOrNull()

    fun save(context: Context, id: Int, value: SystemWidgetConfig): Boolean =
        owns(context, id) && prefs(context, CONFIG).edit().putString(id.toString(),
            JSONObject().put("characterId", value.characterId).put("kind", value.kind.name)
                .put("skin", value.skin.name).put("title", value.title).put("targetDate", value.targetDate)
                .put("photoUri", value.photoUri).toString()).commit()

    fun forget(context: Context, ids: IntArray) {
        val editor = prefs(context, CONFIG).edit()
        ids.forEach { editor.remove(it.toString()) }
        editor.apply()
    }

    private fun dropChats() {
        projectedStamp = null
        projectedRoles = emptySet()
        projectedPreviews = emptySet()
        projectedAudience = null
        chatProjection = emptyMap()
    }

    // No debounce starvation on revocation; coalesce simultaneous store notifications.
    private fun requestPrivateRefresh(scope: Int) {
        if (application == null || pendingRefresh.getAndUpdate { it or scope } != 0) return
        worker.execute {
            val changes = pendingRefresh.getAndSet(0)
            val app = application ?: return@execute
            val selected = ids(app).filter { id ->
                val kind = config(app, id)?.kind ?: return@filter true
                when {
                    changes and AUDIENCE_REFRESH != 0 -> kind.needsRole
                    kind == SystemWidgetKind.MESSAGE -> changes and MESSAGE_REFRESH != 0
                    kind == SystemWidgetKind.MOMENT -> changes and FEED_REFRESH != 0
                    else -> false
                }
            }.toIntArray()
            if (selected.isNotEmpty()) renderSafely(app, selected, privateRefresh = true)
            else if (changes and AUDIENCE_REFRESH != 0) dropChats()
        }
    }

    fun updateAsync(context: Context, selected: IntArray? = null, done: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        worker.execute {
            val success = renderSafely(app, selected)
            done?.invoke(success)
        }
    }

    private fun clearCard(context: Context, id: Int) {
        if (!owns(context, id)) return
        val card = RemoteViews(context.packageName, R.layout.lulu_system_widget)
        card.setImageViewResource(R.id.system_widget_avatar, R.drawable.lulu_exact_icon)
        card.setTextViewText(R.id.system_widget_name, "露露机")
        card.setTextViewText(R.id.system_widget_kind, "")
        card.setTextViewText(R.id.system_widget_body, "暂无可见记录")
        card.setTextViewText(R.id.system_widget_footer, "")
        card.setOnClickPendingIntent(R.id.system_widget_root, editIntent(context, id))
        manager(context).updateAppWidget(id, card)
    }

    private fun renderSafely(context: Context, selected: IntArray?, privateRefresh: Boolean = false): Boolean =
        runCatching { render(context, selected, privateRefresh) }.onFailure { failure ->
            dropChats()
            runCatching { selected ?: ids(context) }.getOrNull()?.forEach { id ->
                runCatching { if (config(context, id)?.kind?.needsRole != false) clearCard(context, id) }
            }
            Log.w("LuluSystemWidget", "System widget update failed: " + failure.javaClass.simpleName)
        }.isSuccess

    private fun editIntent(context: Context, id: Int): PendingIntent = PendingIntent.getActivity(context, id,
        Intent(context, LuluSystemWidgetConfigActivity::class.java)
            .setData(Uri.parse("lulu-widget://configure/" + id))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun openIntent(context: Context, id: Int, role: SystemWidgetRole?, kind: SystemWidgetKind?,
        chat: SystemWidgetChat?): PendingIntent {
        val intent = Intent(context, MigrationActivity::class.java)
            .setData(Uri.parse("lulu-widget://open/" + id))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (kind == SystemWidgetKind.FOCUS) {
            intent.putExtra("open_route", "SelfPreface")
        } else if (kind == SystemWidgetKind.TODO || kind == SystemWidgetKind.TIMETABLE) {
            intent.putExtra("open_route", "Study")
        } else if (role != null) {
            intent.putExtra("open_character_id", role.id)
            if (chat == null) intent.putExtra("open_route", "Chat")
            else intent.putExtra("open_conversation_id", chat.conversationId)
        }
        return PendingIntent.getActivity(context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun format(at: Instant): String =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(at)

    private fun roundAvatar(source: Bitmap): Bitmap {
        val size = 112
        val scale = size.toFloat() / minOf(source.width, source.height)
        val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(Matrix().apply {
            setScale(scale, scale)
            postTranslate((size - source.width * scale) / 2f, (size - source.height * scale) / 2f)
        })
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawCircle(size / 2f, size / 2f, size / 2f,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader })
        }
    }

    private fun render(context: Context, selected: IntArray?, privateRefresh: Boolean) {
        val active = ids(context)
        if (active.isEmpty()) return
        val all = if (selected == null) active else selected.filter { it in active }.toIntArray()
        val settings = all.associateWith { config(context, it) }
        val requested = settings.values.filterNotNull().filter { it.kind.needsRole }
        val owner = if (requested.isEmpty()) null else {
            val current = SystemWidgetAudience.read(context)
            // The roster can include long personas. Decode only when its real inputs change.
            projectedAudience?.takeIf { it == current } ?: current.also { projectedAudience = it }
        }
        val roles = owner?.roles.orEmpty()
        // Keep existing direct chat links. Only a message card needs the actual message body.
        val bound = requested.asSequence().filter {
            it.kind != SystemWidgetKind.MOMENT || owner?.canViewMoment(it.characterId) == true
        }.map { it.characterId }.filter(roles::containsKey).toSet()
        val previews = requested.asSequence().filter { it.kind == SystemWidgetKind.MESSAGE }
            .map { it.characterId }.filter { it in bound }.toSet()
        val stamp = if (bound.isNotEmpty()) SystemWidgetChatStamp.read(context) else null
        if (stamp != null && (stamp != projectedStamp || bound != projectedRoles || previews != projectedPreviews)) {
            // Never show a hot pending write that may still roll back. For either warm or
            // cold process the committed row projection is indexed by conversation.
            chatProjection = if (stamp.rows) SystemWidgetProjection.chats(
                ChatRowStorage.widgetRoot(context, bound, previews).toString(), bound, previews)
            else SystemWidgetProjection.chats(stamp.legacy, bound, previews)
            projectedStamp = stamp
            projectedRoles = bound
            projectedPreviews = previews
        } else if (requested.isNotEmpty() && stamp == null) dropChats()
        val presence by lazy { prefs(context, PRESENCE).getString("states_v1", null) }
        val moments by lazy { prefs(context, MOMENTS).getString("posts_v1", null) }
        for (id in all) {
            val config = settings[id]
            val kind = config?.kind
            val role = config?.let { roles[it.characterId] }?.takeIf {
                kind != SystemWidgetKind.MOMENT || owner?.canViewMoment(it.id) == true
            }
            val skin = config?.skin ?: SystemWidgetSkin.LIGHT
            val options = manager(context).getAppWidgetOptions(id)
            val providerName = manager(context).getAppWidgetInfo(id)?.provider?.className.orEmpty()
            val fallback = SystemWidgetLayout.defaultSize(providerName)
            val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, fallback.first)
            val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, fallback.second)
            val avatar = if (role != null && kind?.needsRole == true)
                luluNotificationAvatarBitmap(context, role.avatar)?.let(::roundAvatar) else null
            val edit = editIntent(context, id)
            val open = if (config == null || role == null && kind?.needsRole == true) edit
                else openIntent(context, id, role, kind, role?.takeIf { it.id in bound }?.let { chatProjection[it.id] })
            val today = LocalDate.now()
            val tasks = if (kind == SystemWidgetKind.TODO || kind == SystemWidgetKind.TIMETABLE)
                SelfTodoStore.readForRole(context) else null
            val pendingTasks = tasks?.let { SystemWidgetExtras.todayPending(it, today) }.orEmpty()
            val photo = if (kind == SystemWidgetKind.PHOTO) SystemWidgetExtras.loadPhoto(context, config?.photoUri.orEmpty()) else null
            var footer = "点击打开露露机"
            val value = when {
                config == null -> "选择你想陪伴的角色"
                kind == SystemWidgetKind.CLOCK -> ""
                kind == SystemWidgetKind.CALENDAR -> today.dayOfMonth.toString()
                kind == SystemWidgetKind.COUNTDOWN -> SystemWidgetExtras.days(config.targetDate, today)?.let { kotlin.math.abs(it).toString() } ?: "—"
                kind == SystemWidgetKind.TODO -> pendingTasks.size.toString()
                kind == SystemWidgetKind.TIMETABLE -> selfPrefaceNextArrangement(tasks, LocalDateTime.now())
                kind == SystemWidgetKind.PHOTO -> if (photo == null) "轻触更换照片" else ""
                kind == SystemWidgetKind.SHORTCUT -> if (role == null) "请重新绑定角色" else "聊聊天"
                kind == SystemWidgetKind.FOCUS -> {
                    val p = prefs(context, FOCUS)
                    val countUp = p.getString("timer_mode", "Countdown") == "CountUp"
                    val running = p.getBoolean(if (countUp) "count_up_running" else "countdown_running", false)
                    val remaining = p.getInt(if (countUp) "count_up_elapsed" else "countdown_remaining",
                        if (countUp) 0 else p.getInt("selected_minutes", 25) * 60)
                    val anchor = p.getLong(if (countUp) "count_up_anchor" else "countdown_end", 0L)
                    val seconds = SystemWidgetProjection.focusSeconds(running, countUp, remaining, anchor, System.currentTimeMillis())
                    val task = p.getString("active_task", "").orEmpty().ifBlank { p.getString("task", "专注学习").orEmpty() }
                    val phase = when {
                        p.getString("active_session_id", "").isNullOrBlank() -> "未开始"
                        p.getBoolean("completion_handled", false) || (!countUp && seconds == 0L) -> "已结束"
                        running -> "计时中"
                        else -> "已暂停"
                    }
                    footer = phase + " · " + format(Instant.now()).substringAfter(" ")
                    String.format(java.util.Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60) + "\n" + task.take(30)
                }
                role == null && kind == SystemWidgetKind.MOMENT -> "暂无可见动态"
                role == null -> "原角色已不存在，请重新绑定"
                else -> {
                    val content = when (kind) {
                        SystemWidgetKind.MESSAGE -> chatProjection[role.id]?.latest
                        SystemWidgetKind.MOMENT -> SystemWidgetProjection.moment(moments, role.id, owner)
                        SystemWidgetKind.STATUS, SystemWidgetKind.THOUGHT -> SystemWidgetProjection.presence(presence, role.id, kind)
                        else -> null
                    }
                    content?.at?.let { footer = format(it) }
                    content?.text ?: "还没有相关记录"
                }
            }
            fun cardFor(w: Int, h: Int): RemoteViews {
                val layout = SystemWidgetLayout.forSize(w, h)
                if (config != null && kind != null && kind in SystemWidgetExtras.specialKinds) {
                    return SystemWidgetExtras.card(context, id, config, role, avatar, photo, today,
                        tasks, pendingTasks, value, edit, open, w, h)
                }
                val card = RemoteViews(context.packageName, layout.resource)
                card.setInt(R.id.system_widget_root, "setBackgroundResource", skin.background)
                listOf(R.id.system_widget_name, R.id.system_widget_body).forEach { card.setTextColor(it, skin.ink) }
                listOf(R.id.system_widget_kind, R.id.system_widget_footer).forEach { card.setTextColor(it, skin.muted) }
                card.setInt(R.id.system_widget_edit, "setColorFilter", skin.muted)
                card.setOnClickPendingIntent(R.id.system_widget_edit, edit)
                card.setOnClickPendingIntent(R.id.system_widget_root, open)
                card.setImageViewResource(R.id.system_widget_avatar, R.drawable.lulu_exact_icon)
                avatar?.let { card.setImageViewBitmap(R.id.system_widget_avatar, it) }
                card.setTextViewText(R.id.system_widget_name, if (kind == SystemWidgetKind.FOCUS) "露露机" else role?.name ?: "露露机")
                card.setTextViewText(R.id.system_widget_kind, kind?.label ?: "角色陪伴")
                card.setTextViewText(R.id.system_widget_body, value)
                card.setTextViewText(R.id.system_widget_footer, footer)
                if (kind == SystemWidgetKind.FOCUS) {
                    card.setTextViewTextSize(R.id.system_widget_body, TypedValue.COMPLEX_UNIT_SP,
                        if (layout == SystemWidgetLayout.LARGE || layout == SystemWidgetLayout.TALL) 22f else 16f)
                }
                return card
            }
            val card = if (Build.VERSION.SDK_INT >= 31) {
                @Suppress("DEPRECATION")
                val sizes = options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                    .orEmpty().filter { it.width > 0 && it.height > 0 }.distinct().take(16)
                if (sizes.isEmpty()) cardFor(width, height)
                else RemoteViews(sizes.associateWith { cardFor(it.width.toInt(), it.height.toInt()) })
            } else cardFor(width, height)
            if (!owns(context, id)) continue
            val sent = publishWidgetIfCurrent(current = {
                application === context && config == this.config(context, id) &&
                    (kind?.needsRole != true || (owner == SystemWidgetAudience.read(context) &&
                        (kind != SystemWidgetKind.MESSAGE || stamp == null || stamp == SystemWidgetChatStamp.read(context)) &&
                        (kind != SystemWidgetKind.MOMENT || moments == prefs(context, MOMENTS).getString("posts_v1", null))))
            }, publish = { manager(context).updateAppWidget(id, card) },
                clear = { clearCard(context, id) })
            if (!sent && application === context) updateAsync(context, intArrayOf(id))
        }
        // Incoming chats must not keep pushing an unrelated focus timer into the future.
        if (privateRefresh) return
        // Refresh only clock-dependent instances, not photo/chat widgets every 15 seconds.
        // No wake lock or alarm: the launcher TextClock itself owns actual clock display.
        val focus = prefs(context, FOCUS)
        val countUp = focus.getString("timer_mode", "Countdown") == "CountUp"
        val focusRunning = focus.getBoolean(if (countUp) "count_up_running" else "countdown_running", false) &&
            (countUp || focus.getLong("countdown_end", 0L) > System.currentTimeMillis())
        val timed = active.asIterable().mapNotNull { widgetId ->
            val kind = config(context, widgetId)?.kind ?: return@mapNotNull null
            if (kind in SystemWidgetExtras.dateKinds || (kind == SystemWidgetKind.FOCUS && focusRunning)) widgetId to kind else null
        }
        timedIds = timed.map { it.first }.toIntArray()
        handler.removeCallbacks(timerRefresh)
        if (timed.isNotEmpty()) {
            val delay = if (timed.any { it.second == SystemWidgetKind.FOCUS }) 15_000L else 60_000L
            handler.postDelayed(timerRefresh, delay)
        }
    }
}

open class LuluSystemWidgetProvider : AppWidgetProvider() {
    override fun onEnabled(context: Context) { LuluSystemWidgetRuntime.install(context) }
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        LuluSystemWidgetRuntime.install(context)
        LuluSystemWidgetRuntime.updateAsync(context, ids) { pending.finish() }
    }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: android.os.Bundle) {
        val pending = goAsync()
        LuluSystemWidgetRuntime.install(context)
        LuluSystemWidgetRuntime.updateAsync(context, intArrayOf(id)) { pending.finish() }
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == SystemWidgetExtras.COMPLETE) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val taskId = intent.getStringExtra("task").orEmpty()
            val date = runCatching { LocalDate.parse(intent.getStringExtra("date")) }.getOrNull()
            if (!LuluSystemWidgetRuntime.owns(context, id) ||
                LuluSystemWidgetRuntime.config(context, id)?.kind != SystemWidgetKind.TODO || date == null) return
            val pending = goAsync()
            Thread {
                val ok = runCatching { SelfTodoStore.completeFromWidget(context, taskId, date) }.getOrDefault(false)
                if (!ok) Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, "待办已变化，请核对后再勾选", Toast.LENGTH_SHORT).show()
                }
                LuluSystemWidgetRuntime.updateAsync(context) { pending.finish() }
            }.start()
            return
        }
        super.onReceive(context, intent)
    }
    override fun onDeleted(context: Context, ids: IntArray) { LuluSystemWidgetRuntime.forget(context, ids) }
    override fun onDisabled(context: Context) { LuluSystemWidgetRuntime.uninstallIfUnused(context) }
}

class LuluSystemWidgetWideProvider : LuluSystemWidgetProvider()
class LuluSystemWidgetMediumProvider : LuluSystemWidgetProvider()
class LuluSystemWidgetTallProvider : LuluSystemWidgetProvider()
class LuluSystemWidgetSquareProvider : LuluSystemWidgetProvider()
class LuluSystemWidgetLargeProvider : LuluSystemWidgetProvider()

/** Launcher dimensions are dp, not a fixed grid: each host uses its own cell geometry. */
internal enum class SystemWidgetLayout(val resource: Int) {
    COMPACT(R.layout.lulu_system_widget),
    WIDE(R.layout.lulu_system_widget_wide),
    TALL(R.layout.lulu_system_widget_tall),
    LARGE(R.layout.lulu_system_widget_large);

    companion object {
        fun forSize(width: Int, height: Int): SystemWidgetLayout = when {
            height >= 205 && width >= 205 -> LARGE
            height >= 205 -> TALL
            width >= 190 -> WIDE
            else -> COMPACT
        }
        fun defaultSize(providerName: String): Pair<Int, Int> = when (providerName.substringAfterLast('.')) {
            "LuluSystemWidgetWideProvider" -> 250 to 120
            "LuluSystemWidgetMediumProvider" -> 195 to 120
            "LuluSystemWidgetTallProvider" -> 140 to 250
            "LuluSystemWidgetSquareProvider" -> 210 to 210
            "LuluSystemWidgetLargeProvider" -> 250 to 250
            else -> 140 to 120
        }
    }
}
