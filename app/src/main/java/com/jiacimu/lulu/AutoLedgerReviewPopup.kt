package com.jiacimu.lulu

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun autoReviewCategories(entry: LedgerEntry): List<String> =
    (listOf(entry.category) + if (entry.kind == LedgerKind.Income)
        listOf("工资", "红包", "转账收入", "退款/退回", "其他收入")
    else ledgerExpenseCategories).filter(String::isNotBlank).distinct()

/** A separate bottom overlay, never an approval gate for saving the original receipt.
 * Unconfirmed entries live in the ledger snapshot, including across process death.
 * No raw notification text or model request is used here.
 */
internal object AutoLedgerReviewPopup {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deferred = mutableSetOf<String>()
    private var active: View? = null
    private var manager: WindowManager? = null
    private var loading = false

    fun request(context: Context) {
        val app = context.applicationContext
        main.post { next(app) }
    }

    private fun next(app: Context) {
        if (active != null || loading || Build.VERSION.SDK_INT < 26 ||
            !Settings.canDrawOverlays(app) ||
            app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) return
        loading = true
        scope.launch {
            val rows = runCatching { LedgerStore(app).pendingAutoReviews() }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                loading = false
                val entry = rows.firstOrNull { it.id !in deferred } ?: return@withContext
                if (active == null && Settings.canDrawOverlays(app) &&
                    app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true) show(app, entry)
            }
        }
    }

    private fun close() {
        val view = active
        active = null
        if (view != null) runCatching { manager?.removeViewImmediate(view) }
        manager = null
    }

    private fun show(app: Context, entry: LedgerEntry) {
        fun dp(n: Int) = (app.resources.displayMetrics.density * n + 0.5f).toInt()
        fun bg(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat()
        }
        val ink = Color.rgb(38, 40, 44)
        val muted = Color.rgb(242, 243, 245)
        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = bg(Color.WHITE, 20)
            elevation = dp(10).toFloat()
        }
        fun text(value: String, size: Float, bold: Boolean = false) = TextView(app).apply {
            this.text = value
            textSize = size
            setTextColor(ink)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }
        card.addView(text("自动记账 · 核对账单", 15f, true))
        card.addView(text(entry.kind.label + "  " + ledgerMoney(entry.cents), 24f, true))
        card.addView(text(entry.note.take(120), 12f))
        var category = entry.category
        var saving = false
        val chips = mutableListOf<Pair<String, TextView>>()
        fun refresh() {
            chips.forEach { (name, chip) ->
                val selected = name == category
                chip.background = bg(if (selected) ink else muted, 10)
                chip.setTextColor(if (selected) Color.WHITE else ink)
            }
        }
        fun row() = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        fun addButton(parent: LinearLayout, label: String, onTap: () -> Unit): TextView {
            val button = text(label, 14f).apply {
                gravity = Gravity.CENTER
                minHeight = dp(44)
                background = bg(muted, 10)
                setOnClickListener { if (!saving) onTap() }
            }
            parent.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            })
            return button
        }
        autoReviewCategories(entry).chunked(3).forEach { names ->
            val line = row()
            names.forEach { name -> chips.add(name to addButton(line, name) { category = name; refresh() }) }
            card.addView(line)
        }
        refresh()
        val status = text("", 12f)
        card.addView(status)
        val actions = row()
        addButton(actions, "稍后核对") {
            deferred.add(entry.id)
            close()
            next(app)
        }
        addButton(actions, "确认分类") {
            saving = true
            val selected = category
            scope.launch {
                val result = runCatching { LedgerStore(app).confirmAutoReview(entry.id, selected) }
                withContext(Dispatchers.Main) {
                    saving = false
                    if (active !== card) return@withContext
                    if (result.isSuccess) {
                        close()
                        next(app)
                    } else status.text = "保存失败，请重试"
                }
            }
        }.apply { background = bg(ink, 10); setTextColor(Color.WHITE) }
        card.addView(actions)
        try {
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(
                (app.resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(240)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_SECURE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(20) }
            wm.addView(card, params)
            manager = wm
            active = card
        } catch (error: Exception) {
            // The persisted pending item is still available in the ledger settings.
            android.util.Log.w("AutoLedgerReview", "Review overlay unavailable", error)
        }
    }
}
