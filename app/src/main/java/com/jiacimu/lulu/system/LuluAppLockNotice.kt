package com.jiacimu.lulu.system

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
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
    private var card: LinearLayout? = null
    private var cover: View? = null
    private val remove = Runnable { dismiss() }

    private fun appearance(): com.jiacimu.lulu.data.LuluAppearance {
        LuluAppearanceStore.initialize(service)
        LuluCssStore.initialize(service)
        return LuluCssSheet.parse(LuluCssStore.css.value)
            .profile("Home", LuluAppearanceStore.state.value.active("Home"))
    }

    fun show(pkg: String, endsAt: Long, reason: String) {
        dismiss()
        val label = runCatching {
            service.packageManager.getApplicationInfo(pkg, 0).loadLabel(service.packageManager).toString()
        }.getOrDefault(pkg)
        val until = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(endsAt))
        val detail = "$label · $until 解锁"
        val displayReason = LuluStrictMode.displayGoal(reason)
        val windowManager = manager ?: return
        val profile = appearance()
        val palette = profile.palette
        val view = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                setColor(palette.card.toInt() or 0xFF000000.toInt())
                cornerRadius = dp(profile.corner.coerceIn(16, 24)).toFloat()
                setStroke(dp(1), palette.border.toInt() or 0xFF000000.toInt())
            }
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
            addView(line("关闭", 16f, palette.ink.toInt(), true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = "关闭提示，不解除应用锁"
                setOnClickListener { dismiss() }
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), palette.border.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(18) }
            })
        }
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
            handler.postDelayed(remove, 6500L)
        }.onFailure {
            Toast.makeText(service, "应用已锁定 · $detail", Toast.LENGTH_LONG).show()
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
        val profile = appearance()
        val view = line("应用已锁定", 16f, profile.palette.ink.toInt(), true).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(profile.palette.card.toInt() or 0xFF000000.toInt())
            setOnTouchListener { _, _ -> true }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.OPAQUE,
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
