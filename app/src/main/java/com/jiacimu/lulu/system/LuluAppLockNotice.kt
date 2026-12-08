package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.jiacimu.lulu.data.LuluAppearanceStore
import com.jiacimu.lulu.data.LuluCssSheet
import com.jiacimu.lulu.data.LuluCssStore
import java.text.DateFormat
import java.util.Date

internal class LuluAppLockNotice(private val service: AccessibilityService) {
    private val handler = Handler(Looper.getMainLooper())
    private val manager = service.getSystemService(WindowManager::class.java)
    private var card: View? = null
    private var cover: View? = null
    private data class NoticeKey(val pkg: String, val endsAt: Long, val reason: String)
    private var lastNotice: NoticeKey? = null
    private var lastNoticeAt = 0L
    private val remove = Runnable { dismiss() }

    private companion object {
        const val NOTICE_DURATION_MS = 2_000L
        const val REPEAT_SUPPRESSION_MS = 6_500L
    }

    private fun appearance(): com.jiacimu.lulu.data.LuluAppearance {
        LuluAppearanceStore.initialize(service)
        LuluCssStore.initialize(service)
        return LuluCssSheet.parse(LuluCssStore.css.value)
            .profile("Home", LuluAppearanceStore.state.value.active("Home"))
    }

    fun show(pkg: String, endsAt: Long, reason: String) {
        val key = NoticeKey(pkg, endsAt, LuluStrictMode.displayGoal(reason))
        val now = SystemClock.uptimeMillis()
        // Repeated BACK/HOME retries and overlay-generated window events
        // must not remove and recreate the very same card.
        if (lastNotice == key && (card != null || now - lastNoticeAt < REPEAT_SUPPRESSION_MS)) return
        dismiss()
        lastNotice = key
        lastNoticeAt = now
        val label = runCatching {
            service.packageManager.getApplicationInfo(pkg, 0).loadLabel(service.packageManager).toString()
        }.getOrDefault(pkg)
        val until = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(endsAt))
        val detail = "$label · $until 解锁"
        val displayReason = key.reason
        val windowManager = manager ?: return
        val profile = appearance()
        val palette = profile.palette
        val view = FrameLayout(service).apply {
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                setColor(palette.card.toInt() or 0xFF000000.toInt())
                cornerRadius = dp(profile.corner.coerceIn(16, 24)).toFloat()
                setStroke(dp(1), palette.border.toInt() or 0xFF000000.toInt())
            }
        }
        val body = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(38), dp(24), dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
            addView(line("强制模式 · 专注中", 13f, palette.muted.toInt()).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0.04f
            })
            addView(line("应用已锁定", 24f, palette.ink.toInt(), true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(6))
            })
            addView(line(label, 18f, palette.ink.toInt()).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(line("解锁时间：$until", 16f, palette.ink.toInt()).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            if (displayReason.isNotBlank()) {
                addView(View(service).apply {
                    setBackgroundColor(palette.border.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { topMargin = dp(16); bottomMargin = dp(12) }
                })
                addView(line(displayReason, 16f, palette.ink.toInt()).apply {
                    gravity = Gravity.CENTER
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
            }
        }
        view.addView(body, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        view.addView(line("×", 24f, palette.ink.toInt()).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            contentDescription = "关闭提示，不解除应用锁"
            setOnClickListener { dismiss() }
        }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.RIGHT).apply {
            topMargin = dp(2)
            rightMargin = dp(4)
        })
        val width = (service.resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(1).coerceAtMost(dp(380))
        val params = WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching { windowManager.addView(view, params) }.onSuccess {
            card = view
            handler.postDelayed(remove, NOTICE_DURATION_MS)
        }.onFailure {
            Toast.makeText(service, "应用已锁定 · $detail", Toast.LENGTH_SHORT).show()
        }
    }

    fun dismiss() {
        handler.removeCallbacks(remove)
        card?.let { runCatching { manager?.removeViewImmediate(it) } }
        card = null
    }

    fun showCover() {
        val windowManager = manager ?: return
        if (cover != null) return
        // Keep the short-lived touch shield, but never paint a second
        // opaque full-screen surface over the actual notice. A window
        // transition can otherwise flash between the cover and the app.
        val view = View(service).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnTouchListener { _, _ -> true }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        )
        runCatching { windowManager.addView(view, params) }.onSuccess { cover = view }
    }

    fun removeCover() {
        cover?.let { runCatching { manager?.removeViewImmediate(it) } }
        cover = null
    }

    private fun dp(size: Int): Int = (size * service.resources.displayMetrics.density + 0.5f).toInt()

    private fun line(text: String, size: Float, ink: Int, bold: Boolean = false) =
        TextView(service).apply {
            this.text = text
            textSize = size
            setTextColor(ink)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
}
