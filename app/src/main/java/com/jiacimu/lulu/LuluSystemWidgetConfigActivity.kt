package com.jiacimu.lulu

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** Each launcher instance has its own explicit role/content/skin selection. */
class LuluSystemWidgetConfigActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (!LuluSystemWidgetRuntime.owns(this, id)) { finish(); return }
        LuluSystemWidgetRuntime.install(this)
        val previous = LuluSystemWidgetRuntime.config(this, id)
        val roles = LuluSystemWidgetRuntime.roles(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(28), dp(24), dp(24))
            setBackgroundColor(Color.WHITE)
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(body) }
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            scroll.requestApplyInsets()
        }
        fun text(value: String, size: Float, muted: Boolean = false) {
            body.addView(TextView(this).apply {
                this.text = value
                textSize = size
                setTextColor(Color.parseColor(if (muted) "#67676D" else "#1D1D1F"))
                if (!muted) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(14), 0, dp(8))
            })
        }
        fun picker(values: List<String>, selection: Int): Spinner = Spinner(this).also { view ->
            view.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, values)
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            view.setSelection(selection.coerceIn(0, values.lastIndex))
            body.addView(view, LinearLayout.LayoutParams(-1, dp(52)))
        }
        text("手机桌面小组件", 25f)
        text("展示内容", 15f)
        val kinds = SystemWidgetKind.values().toList()
        val kindPicker = picker(kinds.map { it.label }, kinds.indexOf(previous?.kind ?: SystemWidgetKind.STATUS))
        text("陪伴角色", 15f)
        val rolePicker = picker(if (roles.isEmpty()) listOf("尚未创建角色") else roles.map { it.name },
            roles.indexOfFirst { it.id == previous?.characterId }.coerceAtLeast(0))
        text("卡片配色", 15f)
        val skins = SystemWidgetSkin.values().toList()
        val skinPicker = picker(skins.map { it.label }, skins.indexOf(previous?.skin ?: SystemWidgetSkin.LIGHT))
        text("手机桌面可能被他人看到。选择消息、心声或朋友圈即允许该卡展示相应内容。状态也是历史记录，不代表角色此刻一定在做这件事。专注计时不绑定角色。", 13f, true)
        val save = Button(this).apply { this.text = "保存小组件"; isAllCaps = false }
        body.addView(save, LinearLayout.LayoutParams(-1, dp(52)))
        val cancel = Button(this).apply { this.text = "取消"; isAllCaps = false }
        body.addView(cancel, LinearLayout.LayoutParams(-1, dp(48)))
        cancel.setOnClickListener { finish() }
        save.setOnClickListener {
            val kind = kinds[kindPicker.selectedItemPosition.coerceAtLeast(0)]
            val role = roles.getOrNull(rolePicker.selectedItemPosition)
            if (kind != SystemWidgetKind.FOCUS && role == null) {
                Toast.makeText(this, "请先在露露机创建角色，再添加陪伴组件", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val config = SystemWidgetConfig(if (kind == SystemWidgetKind.FOCUS) "" else role!!.id, kind,
                skins[skinPicker.selectedItemPosition.coerceAtLeast(0)])
            if (!LuluSystemWidgetRuntime.save(this, id, config)) {
                Toast.makeText(this, "组件设置未保存", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            save.isEnabled = false
            LuluSystemWidgetRuntime.updateAsync(this, intArrayOf(id)) { success ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (success) {
                        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                        finish()
                    } else {
                        save.isEnabled = true
                        Toast.makeText(this, "桌面刷新失败，请重试", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
