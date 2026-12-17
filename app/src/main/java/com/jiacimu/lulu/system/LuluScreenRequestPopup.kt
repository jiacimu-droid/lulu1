package com.jiacimu.lulu.system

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

/**
 * A small, user-operated overlay. Never captures the screen or opens the app
 * on its own. The already-persisted request and the system notification remain
 * authoritative if Android refuses overlays or this process is killed.
 */
internal object LuluScreenRequestPopup {
    private val main = Handler(Looper.getMainLooper())
    private var activeKey: String? = null
    private var activeView: View? = null
    private var activeManager: WindowManager? = null
    private var progressShownAt = 0L

    fun available(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(context)

    fun showCapture(context: Context, role: String, id: String,
        stillPending: () -> Boolean, onAllow: () -> Unit, onDeny: () -> Unit,
        onFailure: () -> Unit = {}): Boolean =
        show(context, "capture:$id", "$role 想看屏幕", "", "",
            listOf("拒绝" to onDeny, "允许一次" to onAllow),
            120_000L, stillPending, onFailure)

    /** A bounded session requires one explicit owner tap before any timer or frame. */
    fun showStudyWatch(context: Context, role: String, minutes: Int, id: String,
        stillPending: () -> Boolean, onAllow: () -> Unit, onDeny: () -> Unit,
        onFailure: () -> Unit = {}): Boolean =
        show(context, "study-watch:$id", "$role 想和你一起专注${minutes}分钟",
            "接受后才开始计时，并允许在本轮专注期间偶尔查看屏幕",
            "画面会交给角色直接感知，可在查手机里查看记录。暂停计时会暂停查看，也可通过通知停止。",
            listOf("拒绝" to onDeny, "接受邀请" to onAllow),
            120_000L, stillPending, onFailure)

    fun showReturn(context: Context, role: String,
        onReturn: () -> Unit, onLater: () -> Unit,
        onFailure: () -> Unit = {}): Boolean =
        show(context, "summon", "$role 邀请你回来", "", "",
            listOf("稍后" to onLater, "返回露露机" to onReturn), 25_000L,
            onFailure = onFailure)

    /** Explicitly scheduled owner reminder. The owner chooses whether to return. */
    fun showScheduledReminder(context: Context, role: String, title: String, id: String,
        onReturn: () -> Unit, onLater: () -> Unit, onFailure: () -> Unit = {}): Boolean =
        show(context, "scheduled-reminder:$id", "$role 来喊你啦",
            title.take(34), "", listOf("稍后" to onLater, "返回露露机" to onReturn),
            120_000L, onFailure = onFailure)

    /** A camera peek still needs the owner's own tap when the app is in the background. */
    fun showCamera(context: Context, role: String, id: String, lens: String, sendToChat: Boolean,
        stillPending: () -> Boolean, onOpen: () -> Unit, onLater: () -> Unit,
        onFailure: () -> Unit = {}): Boolean =
        show(context, "camera:$id", "$role 想看一眼${lens}摄像头",
            if (sendToChat) "拍一张发到你们的私聊" else "只拍一帧让角色看一眼，不发消息",
            "点开才会取景，拍完立刻关闭；不点、关闭或过期都不会拍到任何画面。",
            listOf("不用" to onLater, "打开取景" to onOpen),
            120_000L, stillPending, onFailure)

    fun showProgress(context: Context): Boolean =
        show(context, "screen-progress", "正在查看屏幕", "", "",
            emptyList(), 120_000L)

    fun dismissCapture(id: String) = dismiss("capture:$id")
    fun dismissCamera(id: String) = dismiss("camera:$id")
    fun dismissProgress() {
        main.post {
            if (activeKey != "screen-progress") return@post
            val view = activeView ?: return@post
            // The capture/analysis may already have returned a frame to the role.
            // Keep the UI readable without claiming a longer live capture.
            ((view as? LinearLayout)?.getChildAt(0) as? TextView)?.text = "屏幕查看已结束"
            val remaining = (3_000L - (android.os.SystemClock.elapsedRealtime() - progressShownAt)).coerceAtLeast(1_500L)
            main.postDelayed({ if (activeView === view) dismissNow() }, remaining)
        }
    }
    fun dismissReturn() = dismiss("summon")

    fun dismiss(key: String) {
        main.post { if (activeKey == key) dismissNow() }
    }

    private fun dismissNow() {
        val view = activeView
        val manager = activeManager
        activeKey = null
        activeView = null
        activeManager = null
        if (view != null && manager != null) {
            runCatching { manager.removeViewImmediate(view) }
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (context.resources.displayMetrics.density * value + 0.5f).toInt()

    private fun rounded(color: Int, corner: Float, borderColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = corner
            borderColor?.let { setStroke(1, it) }
        }

    private fun show(context: Context, key: String, title: String, subtitle: String,
        details: String, actions: List<Pair<String, () -> Unit>>, duration: Long,
        valid: () -> Boolean = { true },
        onFailure: () -> Unit = {}): Boolean {
        if (!available(context)) return false
        val app = context.applicationContext
        main.post {
            if (!available(app) || !valid()) return@post
            try {
                dismissNow()
                val window = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val card = LinearLayout(app).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(app, 18), dp(app, 15), dp(app, 18), dp(app, 15))
                    background = rounded(Color.WHITE, dp(app, 20).toFloat(), Color.rgb(226, 227, 231))
                    elevation = dp(app, 12).toFloat()
                }
                fun line(value: String, size: Float, color: Int, strong: Boolean,
                    top: Int): TextView = TextView(app).apply {
                    text = value
                    textSize = size
                    setTextColor(color)
                    if (strong) setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, dp(app, top), 0, 0)
                    gravity = Gravity.CENTER_VERTICAL
                }
                card.addView(line(title, 16f, Color.rgb(28, 30, 34), true, 0))
                if (subtitle.isNotBlank()) {
                    card.addView(line(subtitle, 14f, Color.rgb(44, 46, 52), false, 7))
                }
                if (details.isNotBlank()) {
                    card.addView(line(details, 12f, Color.rgb(110, 114, 123), false, 4))
                }
                if (actions.isNotEmpty()) {
                    val buttons = LinearLayout(app).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, dp(app, 14), 0, 0)
                    }
                    actions.forEachIndexed { index, action ->
                        val affirmative = index == actions.lastIndex
                        val button = TextView(app).apply {
                            text = action.first
                            textSize = 13.5f
                            gravity = Gravity.CENTER
                            setPadding(dp(app, 16), dp(app, 11), dp(app, 16), dp(app, 11))
                            setTextColor(if (affirmative) Color.WHITE else Color.rgb(43, 45, 49))
                            background = rounded(
                                if (affirmative) Color.rgb(43, 45, 49) else Color.rgb(241, 242, 244),
                                dp(app, 12).toFloat())
                            isClickable = true
                            setOnClickListener {
                                if (activeKey != key) return@setOnClickListener
                                try {
                                    // Keep the user-clicked overlay visible while Android
                                    // evaluates permission to open the requested Activity.
                                    action.second.invoke()
                                } finally {
                                    if (activeKey == key) dismissNow()
                                }
                            }
                        }
                        val margin = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT)
                        if (index > 0) margin.leftMargin = dp(app, 9)
                        buttons.addView(button, margin)
                    }
                    card.addView(buttons)
                }
                val width = (app.resources.displayMetrics.widthPixels - dp(app, 32))
                    .coerceAtLeast(dp(app, 250))
                val params = WindowManager.LayoutParams(
                    width, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_SECURE,
                    PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(app, 58)
                    // Only the card consumes touches. Other apps remain usable.
                    windowAnimations = android.R.style.Animation_Dialog
                }
                window.addView(card, params)
                activeView = card
                activeManager = window
                activeKey = key
                if (key == "screen-progress") progressShownAt = android.os.SystemClock.elapsedRealtime()
                main.postDelayed({ if (activeView === card) dismissNow() }, duration)
            } catch (error: Exception) {
                // System privacy screens and manufacturer ROMs may reject overlays.
                // Leave any notification as a fallback, and expose the failure to diagnostics.
                android.util.Log.w("LuluScreenPopup", "Overlay could not be displayed", error)
                dismissNow()
                onFailure()
            }
        }
        return true
    }
}
