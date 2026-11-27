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
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.LuluChatMessage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

internal enum class SystemWidgetKind(val label: String) {
    STATUS("最近状态"), MESSAGE("角色留言"), THOUGHT("最近心声"), MOMENT("朋友圈"), FOCUS("专注计时")
}
internal enum class SystemWidgetSkin(val label: String, val background: Int, val ink: Int, val muted: Int) {
    LIGHT("浅白", R.drawable.lulu_system_widget_light, 0xFF1D1D1F.toInt(), 0xFF67676D.toInt()),
    DARK("深灰", R.drawable.lulu_system_widget_dark, 0xFFF7F7F9.toInt(), 0xFFC6C6D0.toInt()),
    LAVENDER("浅紫", R.drawable.lulu_system_widget_lavender, 0xFF30283E.toInt(), 0xFF6F627F.toInt())
}
internal data class SystemWidgetConfig(val characterId: String, val kind: SystemWidgetKind, val skin: SystemWidgetSkin)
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
    private fun String.cardText(): String = trim().replace(Regex("\\s+"), " ").take(180)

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

    fun chats(raw: String?): Map<String, SystemWidgetChat> {
        val root = runCatching { JSONObject(raw ?: "{}") }.getOrNull() ?: return emptyMap()
        val messages = root.optJSONObject("messages") ?: return emptyMap()
        return root.optJSONArray("conversations").objects().asSequence()
            .filter { it.isNull("groupChat") && it.nonBlank("id") != null && it.nonBlank("characterId") != null }
            .sortedByDescending { it.time("updatedAt") ?: Instant.EPOCH }
            .distinctBy { it.optString("characterId") }
            .associate { conversation ->
                val id = conversation.optString("id")
                val role = conversation.optString("characterId")
                val latest = messages.optJSONArray(id).objects().asSequence().filter { row ->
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
                }.maxByOrNull { it.at ?: Instant.EPOCH }
                role to SystemWidgetChat(id, latest)
            }
    }

    fun moment(raw: String?, id: String): SystemWidgetText? = array(raw).objects().asSequence()
        .filter { it.optString("authorType") == "Character" && it.optString("authorCharacterId") == id }
        .mapNotNull { row ->
            val at = row.time("createdAt") ?: return@mapNotNull null
            val text = row.nonBlank("content")?.cardText()
                ?: row.nonBlank("imageUri")?.let { "分享了一张照片" } ?: return@mapNotNull null
            SystemWidgetText(text, at)
        }.maxByOrNull { it.at ?: Instant.EPOCH }

    fun focusSeconds(running: Boolean, countUp: Boolean, remaining: Int, anchor: Long, now: Long): Long {
        if (!running || anchor <= 0L) return remaining.coerceAtLeast(0).toLong()
        return if (countUp) remaining.coerceAtLeast(0).toLong() + ((now - anchor).coerceAtLeast(0L) / 1000L)
        else ((anchor - now).coerceAtLeast(0L) + 999L) / 1000L
    }

    // The normal running app already holds typed conversations and messages.
    // Project directly from these rather than reparsing the owner's entire
    // serialized history for each update. Cold widget-only startup uses chats(raw).
    fun liveChats(): Map<String, SystemWidgetChat>? {
        val chat = MigratedDomainStores.chat
        val conversations = chat.conversations.value
        if (conversations.isEmpty()) return null
        return conversations.asSequence().filter { it.groupChat == null && it.characterId.isNotBlank() }
            .sortedByDescending { it.updatedAt }.distinctBy { it.characterId }
            .associate { conversation ->
                val latest = chat.messages(conversation.id).value.asSequence().filter { message ->
                    message.conversationId == conversation.id && message.sender == LuluChatMessage.Sender.Character &&
                        message.status == LuluChatMessage.Status.Sent && !message.onBehalfByOwner &&
                        (message.authorCharacterId == null || message.authorCharacterId == conversation.characterId) &&
                        message.content.isNotBlank()
                }.maxByOrNull { it.createdAt }?.let {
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
    private const val CHARACTERS = "lulu_character_store"
    private const val CHAT = "lulu_chat_store"
    private const val PRESENCE = "lulu_companion_presence"
    private const val MOMENTS = "lulu_moments"
    private const val FOCUS = "lulu_study_focus"
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var application: Context? = null
    private val watched = mutableListOf<SharedPreferences>()
    @Volatile private var chatDirty = true
    private var chatProjection = emptyMap<String, SystemWidgetChat>()
    private val refresh = Runnable { application?.let { updateAsync(it) } }
    private val timerRefresh = Runnable { application?.let { updateAsync(it) } }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { pref, key ->
        val app = application ?: return@OnSharedPreferenceChangeListener
        if (pref == prefs(app, CHAT)) chatDirty = true
        if (key == null || key == "state_v1" || key == "states_v1" || key == "posts_v1" ||
            pref == prefs(app, FOCUS)) {
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, 350L)
        }
    }
    private fun prefs(context: Context, name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun manager(context: Context) = AppWidgetManager.getInstance(context)
    private fun provider(context: Context) = ComponentName(context, LuluSystemWidgetProvider::class.java)
    private fun ids(context: Context) = manager(context).getAppWidgetIds(provider(context))

    @Synchronized fun install(context: Context) {
        val app = context.applicationContext
        if (application === app || ids(app).isEmpty()) return
        application = app
        listOf(CHARACTERS, CHAT, PRESENCE, MOMENTS, FOCUS).forEach { name ->
            prefs(app, name).also { it.registerOnSharedPreferenceChangeListener(listener); watched.add(it) }
        }
        chatDirty = true
        updateAsync(app)
    }

    @Synchronized fun uninstallIfUnused(context: Context) {
        if (ids(context).isNotEmpty()) return
        watched.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
        watched.clear()
        application = null
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(timerRefresh)
        worker.execute { chatProjection = emptyMap(); chatDirty = true }
    }

    fun owns(context: Context, id: Int): Boolean =
        id != AppWidgetManager.INVALID_APPWIDGET_ID && manager(context).getAppWidgetInfo(id)?.provider == provider(context)

    fun roles(context: Context): List<SystemWidgetRole> =
        SystemWidgetProjection.roles(prefs(context, CHARACTERS).getString("state_v1", null))

    fun config(context: Context, id: Int): SystemWidgetConfig? = runCatching {
        val row = JSONObject(prefs(context, CONFIG).getString(id.toString(), null) ?: return null)
        SystemWidgetConfig(row.getString("characterId"), SystemWidgetKind.valueOf(row.getString("kind")),
            SystemWidgetSkin.valueOf(row.getString("skin")))
    }.getOrNull()

    fun save(context: Context, id: Int, value: SystemWidgetConfig): Boolean =
        owns(context, id) && prefs(context, CONFIG).edit().putString(id.toString(),
            JSONObject().put("characterId", value.characterId).put("kind", value.kind.name)
                .put("skin", value.skin.name).toString()).commit()

    fun forget(context: Context, ids: IntArray) {
        val editor = prefs(context, CONFIG).edit()
        ids.forEach { editor.remove(it.toString()) }
        editor.apply()
    }

    fun updateAsync(context: Context, selected: IntArray? = null, done: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        worker.execute {
            val success = runCatching { render(app, selected) }.onFailure {
                Log.w("LuluSystemWidget", "System widget update failed", it)
            }.isSuccess
            done?.invoke(success)
        }
    }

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

    private fun render(context: Context, selected: IntArray?) {
        val active = ids(context)
        if (active.isEmpty()) return
        val all = if (selected == null) active else selected.filter { it in active }.toIntArray()
        val settings = all.associateWith { config(context, it) }
        val roles = roles(context).associateBy { it.id }
        val needsRole = settings.values.any { it != null && it.kind != SystemWidgetKind.FOCUS && it.characterId in roles }
        if (needsRole && chatDirty) {
            chatDirty = false
            chatProjection = SystemWidgetProjection.liveChats()
                ?: SystemWidgetProjection.chats(prefs(context, CHAT).getString("state_v1", null))
        }
        val presence by lazy { prefs(context, PRESENCE).getString("states_v1", null) }
        val moments by lazy { prefs(context, MOMENTS).getString("posts_v1", null) }
        var ticking = false
        for (id in all) {
            val config = settings[id]
            val role = config?.let { roles[it.characterId] }
            val kind = config?.kind
            val skin = config?.skin ?: SystemWidgetSkin.LIGHT
            val card = RemoteViews(context.packageName, R.layout.lulu_system_widget)
            card.setInt(R.id.system_widget_root, "setBackgroundResource", skin.background)
            listOf(R.id.system_widget_name, R.id.system_widget_body).forEach { card.setTextColor(it, skin.ink) }
            listOf(R.id.system_widget_kind, R.id.system_widget_footer, R.id.system_widget_edit).forEach { card.setTextColor(it, skin.muted) }
            card.setOnClickPendingIntent(R.id.system_widget_edit, editIntent(context, id))
            card.setOnClickPendingIntent(R.id.system_widget_root,
                if (config == null || role == null && kind != SystemWidgetKind.FOCUS) editIntent(context, id)
                else openIntent(context, id, role, kind, role?.let { chatProjection[it.id] }))
            card.setImageViewResource(R.id.system_widget_avatar, R.drawable.lulu_exact_icon)
            if (role != null && kind != SystemWidgetKind.FOCUS) {
                luluNotificationAvatarBitmap(context, role.avatar)?.let { card.setImageViewBitmap(R.id.system_widget_avatar, it) }
            }
            card.setTextViewText(R.id.system_widget_name, if (kind == SystemWidgetKind.FOCUS) "露露机" else role?.name ?: "露露机")
            card.setTextViewText(R.id.system_widget_kind, kind?.label ?: "角色陪伴")
            var footer = "点击打开露露机"
            val value = when {
                config == null -> "选择你想陪伴的角色"
                kind == SystemWidgetKind.FOCUS -> {
                    val p = prefs(context, FOCUS)
                    val countUp = p.getString("timer_mode", "Countdown") == "CountUp"
                    val running = p.getBoolean(if (countUp) "count_up_running" else "countdown_running", false)
                    val remaining = p.getInt(if (countUp) "count_up_elapsed" else "countdown_remaining",
                        if (countUp) 0 else p.getInt("selected_minutes", 25) * 60)
                    val anchor = p.getLong(if (countUp) "count_up_anchor" else "countdown_end", 0L)
                    val seconds = SystemWidgetProjection.focusSeconds(running, countUp, remaining, anchor, System.currentTimeMillis())
                    if (running && (countUp || seconds > 0)) ticking = true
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
                role == null -> "原角色已不存在，请重新绑定"
                else -> {
                    val content = when (kind) {
                        SystemWidgetKind.MESSAGE -> chatProjection[role.id]?.latest
                        SystemWidgetKind.MOMENT -> SystemWidgetProjection.moment(moments, role.id)
                        SystemWidgetKind.STATUS, SystemWidgetKind.THOUGHT -> SystemWidgetProjection.presence(presence, role.id, kind)
                        else -> null
                    }
                    content?.at?.let { footer = "记录于 " + format(it) }
                    content?.text ?: "还没有相关记录"
                }
            }
            card.setTextViewText(R.id.system_widget_body, value)
            card.setTextViewText(R.id.system_widget_footer, footer)
            if (owns(context, id)) manager(context).updateAppWidget(id, card)
        }
        // Only refresh the timer while the process is already alive. No wake lock
        // or exact alarm, and the displayed timestamp never claims real-time when suspended.
        if (selected == null) {
            handler.removeCallbacks(timerRefresh)
            if (ticking) handler.postDelayed(timerRefresh, 15_000L)
        } else if (ticking) {
            handler.removeCallbacks(timerRefresh)
            handler.postDelayed(timerRefresh, 15_000L)
        }
    }
}

class LuluSystemWidgetProvider : AppWidgetProvider() {
    override fun onEnabled(context: Context) { LuluSystemWidgetRuntime.install(context) }
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        LuluSystemWidgetRuntime.install(context)
        LuluSystemWidgetRuntime.updateAsync(context, ids) { pending.finish() }
    }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: android.os.Bundle) {
        LuluSystemWidgetRuntime.updateAsync(context, intArrayOf(id))
    }
    override fun onDeleted(context: Context, ids: IntArray) { LuluSystemWidgetRuntime.forget(context, ids) }
    override fun onDisabled(context: Context) { LuluSystemWidgetRuntime.uninstallIfUnused(context) }
}
