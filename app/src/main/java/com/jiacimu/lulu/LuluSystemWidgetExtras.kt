package com.jiacimu.lulu

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** A system widget is a direct view of real local records; never requests model output. */
internal object SystemWidgetExtras {
    const val COMPLETE = "com.jiacimu.lulu.WIDGET_COMPLETE_TODO"
    val dateKinds = setOf(SystemWidgetKind.CALENDAR, SystemWidgetKind.COUNTDOWN, SystemWidgetKind.TODO, SystemWidgetKind.TIMETABLE)
    val specialKinds = dateKinds + setOf(SystemWidgetKind.CLOCK, SystemWidgetKind.PHOTO, SystemWidgetKind.SHORTCUT)
    fun days(target: String, today: LocalDate): Long? =
        runCatching { ChronoUnit.DAYS.between(today, LocalDate.parse(target)) }.getOrNull()
    fun todayPending(tasks: List<TodoTask>, today: LocalDate): List<TodoOccurrence> =
        SelfTodoCalendar.allPending(tasks.filterNot { it.isDailyRoutine }, today).filter { it.date == today }
    fun loadPhoto(context: Context, raw: String): Bitmap? = runCatching {
        val uri = Uri.parse(raw)
        if (uri.scheme != "content") return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > 640) sample *= 2
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }.getOrNull()

    private fun completeIntent(context: Context, id: Int, item: TodoOccurrence): PendingIntent {
        val provider = AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider
        val intent = Intent(COMPLETE).apply {
            component = provider
            data = Uri.Builder().scheme("lulu-widget").authority("complete").appendPath(id.toString())
                .appendPath(item.task.id).appendPath(item.date.toString()).build()
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            putExtra("task", item.task.id)
            putExtra("date", item.date.toString())
        }
        return PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun card(context: Context, id: Int, config: SystemWidgetConfig, role: SystemWidgetRole?, avatar: Bitmap?,
        photo: Bitmap?, today: LocalDate, tasks: List<TodoTask>?, pending: List<TodoOccurrence>, value: String,
        edit: PendingIntent, open: PendingIntent, w: Int, h: Int): RemoteViews {
        val kind = config.kind
        val skin = config.skin
        val layout = when (kind) {
            SystemWidgetKind.CLOCK -> R.layout.lulu_widget_clock
            SystemWidgetKind.PHOTO, SystemWidgetKind.SHORTCUT -> R.layout.lulu_widget_photo
            SystemWidgetKind.TODO, SystemWidgetKind.TIMETABLE -> R.layout.lulu_widget_agenda
            SystemWidgetKind.COUNTDOWN -> R.layout.lulu_widget_countdown
            else -> R.layout.lulu_widget_date
        }
        val card = RemoteViews(context.packageName, layout)
        card.setInt(R.id.special_root, "setBackgroundResource", skin.background)
        card.setOnClickPendingIntent(R.id.special_root, if (kind == SystemWidgetKind.PHOTO || kind == SystemWidgetKind.COUNTDOWN || kind == SystemWidgetKind.CLOCK || kind == SystemWidgetKind.CALENDAR) edit else open)
        card.setOnClickPendingIntent(R.id.special_edit, edit)
        card.setInt(R.id.special_edit, "setColorFilter", skin.muted)
        fun text(view: Int, value: String, color: Int) {
            card.setTextViewText(view, value); card.setTextColor(view, color)
        }
        val small = h < 155
        val day = today.format(DateTimeFormatter.ofPattern("M月d日 · EEEE", Locale.CHINA))
        when (kind) {
            SystemWidgetKind.CLOCK -> {
                card.setTextColor(R.id.special_clock, skin.ink)
                card.setTextViewTextSize(R.id.special_clock, TypedValue.COMPLEX_UNIT_SP, if (w < 140) 29f else if (w < 190) 36f else 48f)
                text(R.id.special_caption, "本地时间", skin.muted)
            }
            SystemWidgetKind.CALENDAR, SystemWidgetKind.COUNTDOWN -> {
                val date = kind == SystemWidgetKind.CALENDAR
                val delta = days(config.targetDate, today)
                text(R.id.special_title, if (date) today.format(DateTimeFormatter.ofPattern("yyyy / MM", Locale.ROOT)) else config.title, skin.muted)
                text(R.id.special_number, value, skin.ink)
                card.setTextViewTextSize(R.id.special_number, TypedValue.COMPLEX_UNIT_SP, if (small) 35f else 54f)
                text(R.id.special_caption, if (date) today.format(DateTimeFormatter.ofPattern("EEEE", Locale.CHINA))
                    else when { delta == null -> "请选择日期"; delta == 0L -> "就在今天"; delta > 0 -> "天后 · " + config.targetDate; else -> "天前 · " + config.targetDate }, skin.muted)
            }
            SystemWidgetKind.PHOTO, SystemWidgetKind.SHORTCUT -> {
                val image = if (kind == SystemWidgetKind.PHOTO) photo else avatar
                card.setViewVisibility(R.id.special_image, if (image != null) View.VISIBLE else View.GONE)
                image?.let { card.setImageViewBitmap(R.id.special_image, it) }
                text(R.id.special_title, if (kind == SystemWidgetKind.PHOTO) if (image == null) "添加照片" else "" else role?.name ?: "请重新绑定角色", skin.ink)
                text(R.id.special_caption, if (kind == SystemWidgetKind.PHOTO) if (image == null) "轻触选择" else "" else if (role == null) "点击设置" else "打开私聊  ›", skin.muted)
                card.setViewVisibility(R.id.special_title, if (kind == SystemWidgetKind.PHOTO && image != null) View.GONE else View.VISIBLE)
                card.setViewVisibility(R.id.special_caption, if (kind == SystemWidgetKind.PHOTO && image != null) View.GONE else View.VISIBLE)
            }
            SystemWidgetKind.TODO, SystemWidgetKind.TIMETABLE -> {
                val todo = kind == SystemWidgetKind.TODO
                text(R.id.special_title, if (todo) "今日待办" else "每日时间表", skin.ink)
                text(R.id.special_caption, if (tasks == null) "记录暂不可读" else if (todo) "${pending.size} 项待完成" else day, skin.muted)
                val labels = listOf(R.id.special_row1, R.id.special_row2, R.id.special_row3, R.id.special_row4)
                val lines = listOf(R.id.special_line1, R.id.special_line2, R.id.special_line3, R.id.special_line4)
                val checks = listOf(R.id.special_check1, R.id.special_check2, R.id.special_check3, R.id.special_check4)
                // Keep rows compact rather than stretching two tasks to fill the launcher cell.
                val max = ((h - 62) / 30).coerceIn(1, labels.size)
                val items = if (todo) pending else emptyList()
                card.setInt(R.id.special_rule, "setBackgroundColor", (skin.muted and 0x00FFFFFF) or 0x26000000)
                if (w < 150) {
                    card.setTextViewTextSize(R.id.special_title, TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                labels.forEachIndexed { i, view ->
                    val item = items.getOrNull(i)
                    val visible = i < max && (item != null || i == 0)
                    card.setViewVisibility(lines[i], if (visible) View.VISIBLE else View.GONE)
                    card.setViewVisibility(view, if (visible) View.VISIBLE else View.GONE)
                    if (visible) {
                        val label = item?.task?.title ?: if (todo)
                            if (tasks == null) "打开自序核对" else "今日没有待办" else value
                        val action = if (item != null) completeIntent(context, id, item) else open
                        text(view, label, if (item != null || !todo) skin.ink else skin.muted)
                        card.setTextViewTextSize(view, TypedValue.COMPLEX_UNIT_SP, if (w < 150) 12f else 14f)
                        card.setViewVisibility(checks[i], if (item != null) View.VISIBLE else View.GONE)
                        card.setTextColor(checks[i], skin.muted)
                        card.setOnClickPendingIntent(lines[i], action)
                        card.setOnClickPendingIntent(view, action)
                        card.setOnClickPendingIntent(checks[i], action)
                    }
                }
            }
            else -> Unit
        }
        return card
    }
}
