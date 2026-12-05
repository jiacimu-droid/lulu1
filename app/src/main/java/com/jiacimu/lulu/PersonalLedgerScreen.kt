package com.jiacimu.lulu

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import com.jiacimu.lulu.design.LuluAlertDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

private class LedgerStore(context: Context) {
    private val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
    fun load(): LedgerData {
        val raw = prefs.getString("snapshot", null) ?: return LedgerData()
        val root = JSONObject(raw)
        val entries = root.getJSONArray("entries")
        val plans = root.getJSONArray("plans")
        return LedgerData(List(entries.length()) { i ->
            val o = entries.getJSONObject(i)
            LedgerEntry(o.getString("id"), LocalDate.parse(o.getString("date")), LedgerKind.valueOf(o.getString("kind")),
                o.getLong("cents"), o.getString("category"), o.getString("account"), o.getString("target"), o.getString("note"))
        }, List(plans.length()) { i ->
            val o = plans.getJSONObject(i)
            LedgerPlan(YearMonth.parse(o.getString("month")), o.getString("name"), o.getLong("cents"), o.getBoolean("allocation"))
        })
    }
    fun save(data: LedgerData) {
        val entries = JSONArray()
        data.entries.forEach { entries.put(JSONObject().put("id", it.id).put("date", it.date.toString())
            .put("kind", it.kind.name).put("cents", it.cents).put("category", it.category)
            .put("account", it.account).put("target", it.target).put("note", it.note)) }
        val plans = JSONArray()
        data.plans.forEach { plans.put(JSONObject().put("month", it.month.toString()).put("name", it.name)
            .put("cents", it.cents).put("allocation", it.allocation)) }
        check(prefs.edit().putString("snapshot", JSONObject().put("entries", entries).put("plans", plans).toString()).commit())
    }
}
private val ledgerColors = listOf(Color(0xFF597C72), Color(0xFFBA8472), Color(0xFF8795B2), Color(0xFFB3A06C), Color(0xFF9B83A8))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PersonalLedgerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { LedgerStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<LedgerData?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var tab by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<LedgerEntry?>(null) }
    var plan by remember { mutableStateOf<LedgerPlan?>(null) }
    var deleting by remember { mutableStateOf<LedgerEntry?>(null) }
    var deletingPlan by remember { mutableStateOf<LedgerPlan?>(null) }
    LaunchedEffect(store) {
        runCatching { withContext(Dispatchers.IO) { store.load() } }
            .onSuccess { data = it }.onFailure { message = "账本读取失败，原数据未覆盖。" }
    }
    fun save(next: LedgerData) {
        if (busy || data == null) return
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { store.save(next) } }
                .onSuccess { data = next; message = ""; editing = null; plan = null; deleting = null; deletingPlan = null }
                .onFailure { message = "保存失败，请重试。" }
            busy = false
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val snapshot = data
        if (uri != null && snapshot != null) scope.launch {
            runCatching { withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(("\uFEFF" + snapshot.csv()).toByteArray(Charsets.UTF_8)) }
                    ?: error("无法写入文件")
            } }.onSuccess { message = "CSV 已导出" }.onFailure { message = "导出失败" }
        }
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.surface, topBar = { TopAppBar(title = { Text("小账本") }, navigationIcon = {
        IconButton(onClick = onBack, enabled = !busy) { Icon(Icons.Outlined.ArrowBack, "返回") }
    }, actions = { TextButton(enabled = data != null && !busy, onClick = { export.launch("小账本.csv") }) { Text("导出") } }) },
        floatingActionButton = { if (data != null) ExtendedFloatingActionButton(onClick = {
            if (!busy) editing = LedgerEntry(UUID.randomUUID().toString(),
                if (month == YearMonth.now()) LocalDate.now() else month.atDay(1), LedgerKind.Expense, 0, "餐饮", "现金")
        }) { Text("＋ 记一笔") } }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { month = month.minusMonths(1) }) { Text("‹ 上月") }
                Text(month.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { month = month.plusMonths(1) }) { Text("下月 ›") }
            }
            TabRow(selectedTabIndex = tab) {
                listOf("概览", "明细", "预算", "分配", "账户").forEachIndexed { i, name ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(name) })
                }
            }
            if (message.isNotBlank()) Text(message, Modifier.padding(12.dp))
            val snapshot = data
            if (snapshot == null) {
                if (message.isBlank()) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(20.dp))
            } else {
                val monthly = remember(snapshot, month) { snapshot.inMonth(month) }
                val totals = remember(monthly) { monthly.totals() }
                val expenses = remember(monthly) { monthly.categories(LedgerKind.Expense) }
                val incomes = remember(monthly) { monthly.categories(LedgerKind.Income) }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 100.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (tab) {
                        0 -> {
                            item { LedgerPanel {
                                Text("本月结余", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(ledgerMoney(totals.net), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column { Text("收入"); Text(ledgerMoney(totals.income), color = ledgerColors[0]) }
                                    Column { Text("支出"); Text(ledgerMoney(totals.expense), color = MaterialTheme.colorScheme.error) }
                                }
                            } }
                            item { LedgerPanel { Text("支出分类", style = MaterialTheme.typography.titleMedium); LedgerBreakdown(expenses) } }
                            item { LedgerPanel { Text("收入来源", style = MaterialTheme.typography.titleMedium); LedgerBreakdown(incomes) } }
                            item { LedgerPanel {
                                Text("近六个月收支", style = MaterialTheme.typography.titleMedium)
                                val trend = (5 downTo 0).map { month.minusMonths(it.toLong()) }.map { it to snapshot.inMonth(it).totals() }
                                val max = trend.maxOf { maxOf(it.second.income, it.second.expense) }.coerceAtLeast(1)
                                trend.forEach { (m,t) ->
                                    Text(m.toString())
                                    LedgerBar(t.income, max, ledgerColors[0]); LedgerBar(t.expense, max, ledgerColors[1])
                                    Text("收入 " + ledgerMoney(t.income) + "  ·  支出 " + ledgerMoney(t.expense), style = MaterialTheme.typography.bodySmall)
                                }
                            } }
                        }
                        1 -> {
                            item { OutlinedTextField(filter, { filter = it }, label = { Text("搜索分类、账户、备注或金额") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                            val rows = monthly.filter { e -> listOf(e.category,e.account,e.target,e.note,e.kind.label,ledgerMoney(e.cents)).any { it.contains(filter, true) } }
                                .sortedByDescending { it.date }
                            if (rows.isEmpty()) item { Text("没有符合条件的账单") }
                            items(rows, key = { it.id }) { e ->
                                LedgerPanel {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Column(Modifier.weight(1f)) {
                                            Text(e.kind.label + " · " + e.category, fontWeight = FontWeight.Medium)
                                            Text(e.date.toString() + " · " + e.account + (if (e.target.isBlank()) "" else " → " + e.target),
                                                style = MaterialTheme.typography.bodySmall)
                                            if (e.note.isNotBlank()) Text(e.note, style = MaterialTheme.typography.bodySmall)
                                        }
                                        Text((when(e.kind) { LedgerKind.Expense -> "−"; LedgerKind.Income -> "+"; else -> "" }) + ledgerMoney(e.cents))
                                    }
                                    Row {
                                        TextButton(enabled = !busy, onClick = { editing = e }) { Text("编辑") }
                                        TextButton(enabled = !busy, onClick = { deleting = e }) { Text("删除") }
                                    }
                                }
                            }
                        }
                        2, 3 -> {
                            val allocation = tab == 3
                            val plans = snapshot.plans.filter { it.month == month && it.allocation == allocation }
                            item { LedgerPanel {
                                val total = plans.sumOf { it.cents }
                                Text(if (allocation) "收入分配" else "分类预算", style = MaterialTheme.typography.titleLarge)
                                Text(if (allocation) "待分配" else "预算合计", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(ledgerMoney(if (allocation) totals.income-total else total), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                                Text(if (allocation) "收入 " + ledgerMoney(totals.income) + " · 已分配 " + ledgerMoney(total)
                                    else "本月总支出 " + ledgerMoney(totals.expense), style = MaterialTheme.typography.bodySmall)
                                LedgerBar(if (allocation) total else totals.expense, if (allocation) totals.income else total, ledgerColors[0])
                                if (allocation && total > totals.income) Text("分配超过收入", color = MaterialTheme.colorScheme.error)
                                Button(enabled = !busy, onClick = { message = ""; plan = LedgerPlan(month, "", 0, allocation) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text(if (allocation) "＋ 新增分配" else "＋ 新增预算") }
                            } }
                            items(plans, key = { it.name }) { entry ->
                                val spent = expenses.firstOrNull { it.first == entry.name }?.second ?: 0
                                LedgerPanel {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(entry.name, fontWeight = FontWeight.SemiBold); Text(ledgerMoney(entry.cents))
                                    }
                                    if (allocation) {
                                        LedgerBar(entry.cents, totals.income.coerceAtLeast(1), ledgerColors[0])
                                        if (totals.income > 0) Text(String.format(java.util.Locale.ROOT, "%.1f%%", entry.cents * 100.0 / totals.income))
                                    } else {
                                        LedgerBar(spent, entry.cents, if (spent > entry.cents) MaterialTheme.colorScheme.error else ledgerColors[0])
                                        Text("已用 " + ledgerMoney(spent) + " · 剩余 " + ledgerMoney(entry.cents-spent))
                                    }
                                    Row { TextButton(enabled = !busy, onClick = { plan = entry }) { Text("编辑") }
                                        TextButton(enabled = !busy, onClick = { deletingPlan = entry }) { Text("删除") } }
                                }
                            }
                        }
                        4 -> {
                            val balances = snapshot.balances()
                            item { LedgerPanel {
                                Text("账户净额（全部已记账）")
                                Text(ledgerMoney(balances.sumOf { it.second }), style = MaterialTheme.typography.headlineMedium)
                                Text("通过记一笔登记期初余额或账户间转账。转账不计入收支。", style = MaterialTheme.typography.bodySmall)
                            } }
                            items(balances, key = { it.first }) { (name, balance) ->
                                LedgerPanel { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(name); Text(ledgerMoney(balance)) } }
                            }
                        }
                    }
                }
                editing?.let { entry -> LedgerEntryDialog(entry, snapshot.balances().map { it.first }, busy, message, { editing = null }) { save(snapshot.upsert(it)) } }
                plan?.let { entry -> LedgerPlanDialog(entry, totals.income - snapshot.plans.filter { it.month == month && it.allocation && it != entry }.sumOf { it.cents }, busy, message, { plan = null }) { save(snapshot.upsert(it, entry)) } }
                deleting?.let { entry -> LuluAlertDialog(onDismissRequest = { if (!busy) deleting = null }, title = { Text("删除这笔账单？") },
                    text = { Text(entry.category + " " + ledgerMoney(entry.cents)) },
                    confirmButton = { TextButton(enabled = !busy, onClick = { save(snapshot.copy(entries = snapshot.entries.filterNot { it.id == entry.id })) }) { Text("删除") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { deleting = null }) { Text("取消") } }) }
                deletingPlan?.let { entry -> LuluAlertDialog(onDismissRequest = { if (!busy) deletingPlan = null }, title = { Text("删除此计划？") },
                    text = { Text(entry.name + " " + ledgerMoney(entry.cents)) },
                    confirmButton = { TextButton(enabled = !busy, onClick = { save(snapshot.copy(plans = snapshot.plans - entry)) }) { Text("删除") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { deletingPlan = null }) { Text("取消") } }) }
            }
        }
    }
}

@Composable
private fun LedgerPanel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}
@Composable
private fun LedgerBar(value: Long, total: Long, color: Color) {
    Box(Modifier.fillMaxWidth().height(8.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))) {
        Box(Modifier.fillMaxWidth((value.toDouble()/total.coerceAtLeast(1)).coerceIn(0.0,1.0).toFloat())
            .fillMaxHeight().background(color, RoundedCornerShape(8.dp)))
    }
}
@Composable
private fun LedgerBreakdown(rows: List<Pair<String, Long>>) {
    val total = rows.sumOf { it.second }
    if (total == 0L) { Text("暂无记录", color = MaterialTheme.colorScheme.onSurfaceVariant); return }
    Canvas(Modifier.fillMaxWidth().height(135.dp)) {
        val side = minOf(size.width, size.height)
        var start = -90f
        rows.forEachIndexed { i, row ->
            val sweep = (row.second.toDouble()/total*360).toFloat()
            drawArc(ledgerColors[i % ledgerColors.size], start, sweep, false,
                topLeft = Offset((size.width-side)/2+12.dp.toPx(),12.dp.toPx()),
                size = Size(side-24.dp.toPx(),side-24.dp.toPx()), style = Stroke(width = 20.dp.toPx()))
            start += sweep
        }
    }
    rows.forEachIndexed { i, (name, cents) ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("● " + name, Modifier.weight(1f), color = ledgerColors[i % ledgerColors.size])
            Text(ledgerMoney(cents) + " · " + String.format(java.util.Locale.ROOT, "%.1f%%", cents * 100.0 / total))
        }
    }
}
@Composable
private fun LedgerField(
    label: String, value: String, change: (String) -> Unit, placeholder: String = "",
    enabled: Boolean = true, error: Boolean = false, singleLine: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(value = value, onValueChange = change, modifier = Modifier.fillMaxWidth(),
            enabled = enabled, singleLine = singleLine, isError = error,
            placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyMedium) },
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface))
    }
}

@Composable
private fun LedgerAmountField(amount: String, change: (String) -> Unit, busy: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("金额（人民币）", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextField(value = amount, onValueChange = change, modifier = Modifier.fillMaxWidth(),
            enabled = !busy, singleLine = true, shape = RoundedCornerShape(16.dp),
            textStyle = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
            prefix = { Text("¥ ", style = MaterialTheme.typography.headlineMedium) },
            placeholder = { Text("0.00", style = MaterialTheme.typography.headlineMedium) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            isError = amount.isNotBlank() && ledgerCents(amount) == null,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f),
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent))
        if (amount.isNotBlank() && ledgerCents(amount) == null) {
            Text("请输入大于 0 且最多两位小数的金额", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LedgerChoices(values: List<String>, selected: String, busy: Boolean, choose: (String) -> Unit) {
    if (values.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.distinct().forEach { name ->
            FilterChip(selected = selected == name, onClick = { choose(name) }, enabled = !busy,
                label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) })
        }
    }
}

@Composable
private fun LedgerEntryDialog(entry: LedgerEntry, accounts: List<String>, busy: Boolean, message: String,
                              close: () -> Unit, submit: (LedgerEntry) -> Unit) {
    var kind by remember(entry.id) { mutableStateOf(entry.kind) }
    var amount by remember(entry.id) { mutableStateOf(if (entry.cents == 0L) "" else java.math.BigDecimal.valueOf(entry.cents,2).toPlainString()) }
    var date by remember(entry.id) { mutableStateOf(entry.date.toString()) }
    var category by remember(entry.id) { mutableStateOf(entry.category) }
    var account by remember(entry.id) { mutableStateOf(entry.account) }
    var target by remember(entry.id) { mutableStateOf(entry.target) }
    var note by remember(entry.id) { mutableStateOf(entry.note) }
    val cents = ledgerCents(amount)
    val day = runCatching { LocalDate.parse(date) }.getOrNull()
    val valid = cents != null && day != null && account.isNotBlank() &&
        (kind == LedgerKind.Transfer && target.isNotBlank() && target.trim() != account.trim() ||
            kind != LedgerKind.Transfer && (kind == LedgerKind.Opening || category.isNotBlank()))
    val accountOptions = (accounts + listOf("微信", "支付宝", "银行卡", "现金")).distinct()
    LuluAlertDialog(onDismissRequest = { if (!busy) close() }, title = {
        Text(if (entry.cents != 0L) "编辑账单" else if (kind == LedgerKind.Transfer) "账户转账" else "记一笔",
            fontWeight = FontWeight.SemiBold)
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LedgerChoices(LedgerKind.entries.map { it.label }, kind.label, busy) { label ->
                val k = LedgerKind.entries.first { it.label == label }
                if (kind != k) {
                    kind = k
                    if (k == LedgerKind.Expense) category = "餐饮"
                    if (k == LedgerKind.Income) category = "工资"
                }
            }
            LedgerAmountField(amount, { amount = it }, busy)
            if (kind == LedgerKind.Transfer) {
                LedgerPanel {
                    LedgerField("转出账户", account, { account = it }, "选择或输入账户", !busy)
                    LedgerChoices(accountOptions, account, busy) { account = it }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        Text("↓", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.titleLarge)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    LedgerField("转入账户", target, { target = it }, "选择或输入账户", !busy,
                        error = target.isNotBlank() && target.trim() == account.trim())
                    LedgerChoices(accountOptions.filter { it != account.trim() }, target, busy) { target = it }
                }
                Text("仅记录账户之间的资金移动，不计入收入或支出。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (kind == LedgerKind.Income || kind == LedgerKind.Expense) {
                    val categories = if (kind == LedgerKind.Expense) listOf("餐饮","交通","购物","学习","住房","娱乐","订阅","医疗","其他")
                        else listOf("工资","生活费","兼职","奖金","礼金","其他")
                    LedgerField("分类", category, { category = it }, "选择或自定义", !busy)
                    categories.chunked(5).forEach { row -> LedgerChoices(row, category, busy) { category = it } }
                }
                LedgerField("账户", account, { account = it }, "选择或输入账户", !busy)
                LedgerChoices(accountOptions, account, busy) { account = it }
            }
            LedgerField("日期", date, { date = it }, "YYYY-MM-DD", !busy, error = day == null)
            LedgerField("备注（选填）", note, { note = it }, "写点什么", !busy, singleLine = false)
            if (message == "保存失败，请重试。") Text(message, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        Button(enabled = valid && !busy, shape = RoundedCornerShape(12.dp), onClick = {
            submit(entry.copy(kind = kind, cents = cents ?: return@Button, date = day ?: return@Button,
                category = if (kind == LedgerKind.Transfer || kind == LedgerKind.Opening) kind.label else category.trim(),
                account = account.trim(), target = if (kind == LedgerKind.Transfer) target.trim() else "", note = note.trim()))
        }) { Text(if (busy) "保存中" else if (kind == LedgerKind.Transfer) "记录转账" else "保存账单") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}

@Composable
private fun LedgerPlanDialog(entry: LedgerPlan, available: Long, busy: Boolean, message: String,
                             close: () -> Unit, submit: (LedgerPlan) -> Unit) {
    var name by remember(entry) { mutableStateOf(entry.name) }
    var amount by remember(entry) { mutableStateOf(if (entry.cents == 0L) "" else java.math.BigDecimal.valueOf(entry.cents,2).toPlainString()) }
    val cents = ledgerCents(amount)
    LuluAlertDialog(onDismissRequest = { if (!busy) close() }, title = {
        Text(if (entry.allocation) "收入分配" else "分类预算", fontWeight = FontWeight.SemiBold)
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (entry.allocation) {
                Text("可分配 " + ledgerMoney(available), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LedgerAmountField(amount, { amount = it }, busy)
            LedgerField(if (entry.allocation) "用途" else "支出分类", name, { name = it }, "选择或自定义", !busy)
            LedgerChoices(if (entry.allocation) listOf("储蓄", "生活费", "学习", "娱乐", "备用金")
                else listOf("餐饮", "交通", "购物", "学习", "订阅"), name, busy) { name = it }
            if (entry.allocation && cents != null && cents > available) {
                Text("本次分配超过可分配收入", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (message == "保存失败，请重试。") Text(message, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        Button(enabled = name.isNotBlank() && cents != null && !busy, shape = RoundedCornerShape(12.dp), onClick = {
            submit(entry.copy(name = name.trim(), cents = cents ?: return@Button))
        }) { Text(if (busy) "保存中" else if (entry.allocation) "保存分配" else "保存预算") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}
