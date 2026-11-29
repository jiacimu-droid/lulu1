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
import android.widget.EditText
import android.widget.AdapterView
import android.view.View
import android.app.DatePickerDialog
import java.time.LocalDate

/** Each launcher instance has its own explicit role/content/skin selection. */
class LuluSystemWidgetConfigActivity : Activity() {
    private var photoUri = ""
    private var photoButton: Button? = null
    private var targetDate = ""
    private var titleInputRef: EditText? = null
    private var kindPickerRef: Spinner? = null
    private var skinPickerRef: Spinner? = null
    private var rolePickerRef: Spinner? = null
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 71 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val ok = runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
        if (!ok) { Toast.makeText(this, "无法保存照片访问权限，请换一张", Toast.LENGTH_SHORT).show(); return }
        photoUri = uri.toString()
        photoButton?.text = "已选择照片 · 更换"
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (!LuluSystemWidgetRuntime.owns(this, id)) { finish(); return }
        LuluSystemWidgetRuntime.install(this)
        val previous = LuluSystemWidgetRuntime.config(this, id)
        val roles = LuluSystemWidgetRuntime.roles(this)
        photoUri = savedInstanceState?.getString("photoUri") ?: previous?.photoUri.orEmpty()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(28), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#FAF7F0"))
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
        fun text(value: String, size: Float, muted: Boolean = false): TextView {
            return TextView(this).apply {
                this.text = value
                textSize = size
                setTextColor(Color.parseColor(if (muted) "#67676D" else "#1D1D1F"))
                if (!muted) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(14), 0, dp(8))
            }.also { body.addView(it) }
        }
        fun picker(values: List<String>, selection: Int): Spinner = Spinner(this).also { view ->
            view.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, values)
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            view.setSelection(selection.coerceIn(0, values.lastIndex))
            body.addView(view, LinearLayout.LayoutParams(-1, dp(52)))
        }
        text("桌面 · 小组件", 27f)
        text("选择一种喜欢的日常陪伴方式", 14f, true)
        text("展示内容", 15f)
        val kinds = SystemWidgetKind.values().toList()
        val kindPicker = picker(kinds.map { it.label }, kinds.indexOf(previous?.kind ?: SystemWidgetKind.CALENDAR))
        kindPickerRef = kindPicker
        savedInstanceState?.let { kindPicker.setSelection(it.getInt("kindSelection", kindPicker.selectedItemPosition)) }
        val roleLabel = text("陪伴角色", 15f)
        val rolePicker = picker(if (roles.isEmpty()) listOf("尚未创建角色") else roles.map { it.name },
            roles.indexOfFirst { it.id == previous?.characterId }.coerceAtLeast(0))
        rolePickerRef = rolePicker
        savedInstanceState?.let { rolePicker.setSelection(it.getInt("roleSelection", rolePicker.selectedItemPosition)) }
        val titleLabel = text("纪念日名称", 15f)
        val titleInput = EditText(this).apply {
            hint = "例如：考试、旅行、相识纪念日"
            setSingleLine()
            setText(savedInstanceState?.getString("title") ?: previous?.title.orEmpty())
        }
        body.addView(titleInput)
        titleInputRef = titleInput
        targetDate = savedInstanceState?.getString("targetDate") ?: previous?.targetDate.orEmpty()
        val dateButton = Button(this).apply {
            this.text = targetDate.ifBlank { "选择日期" }; isAllCaps = false
            setOnClickListener {
                val date = runCatching { LocalDate.parse(targetDate) }.getOrDefault(LocalDate.now())
                DatePickerDialog(this@LuluSystemWidgetConfigActivity, { _, y, m, d ->
                    targetDate = LocalDate.of(y, m + 1, d).toString()
                    this.text = targetDate
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }
        }
        body.addView(dateButton)
        val photoLabel = text("相框照片", 15f)
        val choosePhoto = Button(this).apply {
            this.text = if (photoUri.isBlank()) "选择手机照片" else "已选择照片 · 更换"
            isAllCaps = false
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "image/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }, 71)
            }
        }
        photoButton = choosePhoto
        body.addView(choosePhoto)
        fun showFields() {
            val kind = kinds[kindPicker.selectedItemPosition.coerceAtLeast(0)]
            val roleVisibility = if (kind.needsRole) View.VISIBLE else View.GONE
            roleLabel.visibility = roleVisibility; rolePicker.visibility = roleVisibility
            val dateVisibility = if (kind == SystemWidgetKind.COUNTDOWN) View.VISIBLE else View.GONE
            titleLabel.visibility = dateVisibility; titleInput.visibility = dateVisibility; dateButton.visibility = dateVisibility
            val photoVisibility = if (kind == SystemWidgetKind.PHOTO) View.VISIBLE else View.GONE
            photoLabel.visibility = photoVisibility; choosePhoto.visibility = photoVisibility
        }
        kindPicker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = showFields()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        showFields()
        text("卡片配色", 15f)
        val skins = SystemWidgetSkin.values().toList()
        val skinPicker = picker(skins.map { it.label }, skins.indexOf(previous?.skin ?: SystemWidgetSkin.LIGHT))
        skinPickerRef = skinPicker
        savedInstanceState?.let { skinPicker.setSelection(it.getInt("skinSelection", skinPicker.selectedItemPosition)) }
        text("手机桌面可被旁人看到，请仅选择愿意公开展示的内容。桌面打卡会同步到自序。", 13f, true)
        val save = Button(this).apply { this.text = "保存小组件"; isAllCaps = false }
        body.addView(save, LinearLayout.LayoutParams(-1, dp(52)))
        val cancel = Button(this).apply { this.text = "取消"; isAllCaps = false }
        body.addView(cancel, LinearLayout.LayoutParams(-1, dp(48)))
        cancel.setOnClickListener { finish() }
        save.setOnClickListener {
            val kind = kinds[kindPicker.selectedItemPosition.coerceAtLeast(0)]
            val role = roles.getOrNull(rolePicker.selectedItemPosition)
            if (kind.needsRole && role == null) {
                Toast.makeText(this, "请先在露露机创建角色，再添加陪伴组件", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (kind == SystemWidgetKind.COUNTDOWN && (titleInput.text.isBlank() || runCatching { LocalDate.parse(targetDate) }.isFailure)) {
                Toast.makeText(this, "请填写纪念日名称和日期", Toast.LENGTH_SHORT).show(); return@setOnClickListener
            }
            if (kind == SystemWidgetKind.PHOTO && photoUri.isBlank()) {
                Toast.makeText(this, "请先选择照片", Toast.LENGTH_SHORT).show(); return@setOnClickListener
            }
            val config = SystemWidgetConfig(if (kind.needsRole) role!!.id else "", kind,
                skins[skinPicker.selectedItemPosition.coerceAtLeast(0)], titleInput.text.toString().trim().take(40), targetDate, photoUri)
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
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("photoUri", photoUri)
        outState.putString("targetDate", targetDate)
        outState.putString("title", titleInputRef?.text?.toString())
        kindPickerRef?.let { outState.putInt("kindSelection", it.selectedItemPosition) }
        skinPickerRef?.let { outState.putInt("skinSelection", it.selectedItemPosition) }
        rolePickerRef?.let { outState.putInt("roleSelection", it.selectedItemPosition) }
        super.onSaveInstanceState(outState)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
