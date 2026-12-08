package com.jiacimu.lulu

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CardGiftcard
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jiacimu.lulu.design.LuluAlertDialog
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.DigitalWorldStore
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.data.DigitalFurnitureCatalog
import com.jiacimu.lulu.data.WorldEconomyChatReceipt
import com.jiacimu.lulu.games.SkyfallLedger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
internal fun WorldBalanceButton(compact: Boolean = false, onClick:()->Unit) {
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val revision by SkyfallLedger.revisions.collectAsState()
    var clock by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while(true) { kotlinx.coroutines.delay(60_000); clock++ } }
    val balance=remember(revision,clock){ledger.wallet("user","你")}
    if (compact) {
        Surface(onClick = onClick, shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceVariant,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 13.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WorldCoinArt(Modifier.size(19.dp))
                Text("%,d".format(balance), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Text("钱包", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    Surface(onClick=onClick,shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.padding(horizontal=9.dp,vertical=8.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
            WorldCoinArt(Modifier.size(18.dp))
            Column { Text("%,d".format(balance),fontSize=13.sp,fontWeight=FontWeight.Bold,color=MaterialTheme.colorScheme.onSurface);Text("数字币 · 钱包",fontSize=9.sp,color=MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
internal fun WorldCoinArt(modifier:Modifier=Modifier) {
    androidx.compose.foundation.Canvas(modifier) {
        val u=size.minDimension/16f
        fun p(c:Color,x:Int,y:Int,w:Int,h:Int){drawRect(c,androidx.compose.ui.geometry.Offset(x*u,y*u),androidx.compose.ui.geometry.Size(w*u,h*u))}
        val ink=Color(0xFF85603C);val gold=Color(0xFFE1AE62);val light=Color(0xFFFFE6A9)
        p(ink,4,1,8,14);p(ink,2,3,12,10);p(gold,4,2,8,12);p(gold,3,4,10,8)
        p(light,4,3,7,2);p(light,3,5,2,5);p(Color(0xFFC78C45),10,6,2,6)
        p(ink,7,5,2,6);p(ink,6,7,4,2);p(light,7,6,1,1)
    }
}

private fun walletName(id: String): String = when {
    id == "user" -> "我"
    id.startsWith("role:") -> runCatching{MigratedDomainStores.characters.get(id.removePrefix("role:")).displayName}.getOrDefault("已离开的居民")
    else -> ""
}

// Finance uses the active Lulu appearance, not a separate green or gold skin.
private val WalletInk: Color
    @Composable get() = MaterialTheme.colorScheme.onSurface
private val WalletNeutral: Color
    @Composable get() = MaterialTheme.colorScheme.surfaceVariant
private val WalletAccent: Color
    @Composable get() = MaterialTheme.colorScheme.primary
private val WalletOnAccent: Color
    @Composable get() = MaterialTheme.colorScheme.onPrimary

/** Restrained metallic paper: all tones are derived from the active appearance. */
@Composable
private fun WorldReceiptPaper(modifier: Modifier = Modifier, strong: Boolean = false, content: @Composable BoxScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    val base = if (strong) c.primary else c.surface
    val ink = if (strong) c.onPrimary else c.onSurface
    val shade = lerp(base, ink, if (strong) .13f else .065f)
    Box(modifier.background(Brush.linearGradient(listOf(base, shade, base)))) {
        Canvas(Modifier.matchParentSize()) {
            // A quiet engraved motif on the right, never a competing illustration.
            val radius = size.height * .8f
            for (i in 0..3) {
                val r = radius + i * 8.dp.toPx()
                drawCircle(ink.copy(alpha = if (strong) .065f else .045f), r,
                    Offset(size.width + radius * .18f, size.height * .10f), style = Stroke(1.dp.toPx()))
            }
        }
        content()
    }
}

@Composable
private fun WorldReceiptMark(transfer: Boolean, modifier: Modifier = Modifier, inverse: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val base = if (inverse) c.onPrimary else c.primary
    val ink = if (inverse) c.primary else c.onPrimary
    Box(modifier.clip(RoundedCornerShape(15.dp))
        .background(Brush.linearGradient(listOf(lerp(base, ink, .15f), base))),
        contentAlignment = Alignment.Center) {
        Icon(if (transfer) Icons.Outlined.CheckCircle else Icons.Outlined.CardGiftcard,
            null, tint = ink, modifier = Modifier.fillMaxSize(.57f))
    }
}

@Composable
internal fun WorldWalletScreen(walletId: String, ownerName: String) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val revision by SkyfallLedger.revisions.collectAsState()
    var clock by remember { mutableLongStateOf(0L) }
    LaunchedEffect(walletId) { while (true) { kotlinx.coroutines.delay(if (walletId == "user") 1_000 else 60_000); clock++ } }
    val view = remember(walletId, ownerName, revision, clock) { ledger.walletView(walletId, ownerName) }
    val quickWork = remember(walletId, revision, clock) { if (walletId == "user") ledger.ownerQuickWork() else null }
    var workError by remember { mutableStateOf("") }
    var period by remember(walletId) { mutableIntStateOf(3) }
    var category by remember(walletId) { mutableIntStateOf(0) }
    var selected by remember(walletId) { mutableStateOf<SkyfallLedger.WorldTransaction?>(null) }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val start = when (period) { 0 -> today; 1 -> today.minusDays((today.dayOfWeek.value - 1).toLong()); 2 -> today.withDayOfMonth(1); else -> LocalDate.MIN }
    val rows = view.rows.filter { it.at > 0 && Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() in start..today }
    val visible = rows.filter { category == 0 || category == 1 && it.kind == "transfer" || category == 2 && it.kind == "gift" }
    val income = rows.filter { it.delta > 0 }.sumOf { it.delta }
    val expense = -rows.filter { it.delta < 0 }.sumOf { it.delta }
    val roleWallet = walletId.startsWith("role:")
    val balanceColor = if (roleWallet) MaterialTheme.colorScheme.surface else WalletAccent
    val balanceInk = if (roleWallet) MaterialTheme.colorScheme.onSurface else WalletOnAccent
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Surface(shape = RoundedCornerShape(24.dp), color = balanceColor, contentColor = balanceInk,
                border = if (roleWallet) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
                WorldReceiptPaper(Modifier.fillMaxWidth(), strong = !roleWallet) {
                Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (roleWallet) "可用余额" else "$ownerName 的钱包", fontSize = 14.sp, color = balanceInk.copy(alpha = .85f))
                        Spacer(Modifier.weight(1f))
                        WorldCoinArt(Modifier.size(32.dp))
                    }
                    Text("%,d".format(view.balance), fontSize = if (roleWallet) 43.sp else 38.sp,
                        fontWeight = FontWeight.SemiBold, color = balanceInk)
                    Text("数字币 · 数字世界专用", fontSize = 13.sp, color = balanceInk.copy(alpha = .8f))
                    if (walletId == "user") Text("每日津贴 ${DigitalWorldEconomy.OWNER_DAILY} · 每周津贴 ${DigitalWorldEconomy.OWNER_WEEKLY}", fontSize = 11.sp, color = WalletOnAccent.copy(alpha = .8f))
                }
                }
            }
        }
        if (quickWork != null) item {
            Surface(shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("赚钱", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("自序专注每满30分钟 +${DigitalWorldEconomy.FOCUS_REWARD} 数字币", fontSize = 12.sp)
                    when {
                        quickWork.jobId.isNotBlank() -> {
                            val seconds = ((quickWork.endAt - System.currentTimeMillis()).coerceAtLeast(0L) + 999) / 1000
                            Text("${DigitalWorldEconomy.job(quickWork.jobId)?.name.orEmpty()} · ${seconds}秒后结算")
                            LinearProgressIndicator(progress = { (1f - seconds.toFloat() / 15f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                        quickWork.paidToday -> Text("今日兼职工资已到账", fontSize = 13.sp)
                        else -> {
                            Text("加速兼职 · 每日任选一份 · 15秒", fontSize = 12.sp)
                            DigitalWorldEconomy.jobs.forEach { job ->
                                OutlinedButton(onClick = {
                                    workError = runCatching { ledger.startOwnerQuickWork(job.id) }.exceptionOrNull()?.message.orEmpty()
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text("${job.name}  +${job.pay}")
                                }
                            }
                        }
                    }
                    if (workError.isNotBlank()) Text(workError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
        }
        if (roleWallet) item { Text("收支概览", fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 6.dp)) }
        item { WalletSegments(listOf("今日", "本周", "本月", "全部"), period) { period = it } }
        item {
            Surface(shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("收入", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("+%,d".format(income), fontSize = 23.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("支出", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("−%,d".format(expense), fontSize = 23.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        item {
            Text("交易记录", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(8.dp))
            WalletSegments(listOf("全部收支", "转账", "礼物"), category) { category = it }
        }
        val old = view.rows.filter { it.at <= 0 && (category == 0 || category == 1 && it.kind == "transfer" || category == 2 && it.kind == "gift") }
        if (visible.isEmpty() && old.isEmpty()) item {
            Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                Text("本时段暂无记录", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        visible.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }.forEach { (day, entries) ->
            item { Text(day.toString(), fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(entries, key = { it.id }) { row -> WalletTransactionRow(row, walletId) { selected = row } }
        }
        if (old.isNotEmpty()) {
            item { Text("历史结转与旧记录 · 日期未知，不计入本期收支", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(old, key = { it.id }) { WalletTransactionRow(it, walletId) { selected = it } }
        }
    }
    selected?.let { WorldTransactionDetail(it, onDismiss = { selected = null }) }
}

@Composable
private fun WalletSegments(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f)) {
        Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            labels.forEachIndexed { index, label ->
                Surface(onClick = { onSelect(index) }, modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(11.dp),
                    color = if (selected == index) MaterialTheme.colorScheme.surface else Color.Transparent,
                    contentColor = if (selected == index) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    border = if (selected == index) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
                    Box(Modifier.heightIn(min = 44.dp).padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 12.sp, textAlign = TextAlign.Center, fontWeight = if (selected == index) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

@Composable
private fun WalletTransactionRow(row: SkyfallLedger.WorldTransaction, walletId: String, onClick: () -> Unit) {
    val incoming = row.to == walletId && row.from != walletId
    val gift = row.kind == "gift"
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(shape = RoundedCornerShape(13.dp), color = WalletNeutral) {
                Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                    Icon(if (gift) Icons.Outlined.CardGiftcard else if (incoming || row.delta > 0) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward,
                        null, tint = WalletInk, modifier = Modifier.size(21.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(row.label, fontWeight = FontWeight.Medium, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val other = if (row.from == walletId) row.to else row.from
                val detail = listOf(if (row.kind == "historical_balance") "" else walletName(other), row.note, if (row.at > 0) Instant.ofEpochMilli(row.at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm")) else "").filter { it.isNotBlank() }.joinToString(" · ")
                if (detail.isNotBlank()) Text(detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(if (row.delta > 0) "+%,d".format(row.delta) else if (row.delta == 0L) (when (row.kind) { "supply" -> "免费"; "gift" -> "礼物"; else -> "0" }) else "%,d".format(row.delta),
                    fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                if (row.kind == "transfer" || gift) Text(if (gift) "已送达" else "已到账", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Custom transaction sheet, not a platform AlertDialog. Content owns its scrolling. */
@Composable
private fun WorldChatDialog(
    title: String,
    onDismiss: () -> Unit,
    headerAction: (@Composable () -> Unit)? = null,
    scrollBody: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true),
    ) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().clickable(onClick = onDismiss))
            // Measure the safe viewport first. Receipt actions stay in the
            // non-scrolling header, not near the system navigation gesture.
            BoxWithConstraints(
                Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                val sheetHeight = maxHeight * .88f
                Surface(
                    modifier = Modifier.widthIn(max = 500.dp).fillMaxWidth().heightIn(max = sheetHeight),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    tonalElevation = 0.dp,
                ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(title, Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            if (headerAction == null) IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "关闭") }
                            else headerAction()
                        }
                        if (scrollBody) {
                            Column(Modifier.fillMaxWidth().weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                content = content)
                        } else content()
                    }
                }
            }
        }
    }
}

@Composable
private fun WorldPrimaryButton(enabled: Boolean = true, onClick: () -> Unit, label: String) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = RoundedCornerShape(18.dp), elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp, pressedElevation = 0.dp), colors = ButtonDefaults.buttonColors(containerColor = WalletAccent, contentColor = WalletOnAccent)) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun WorldChatBalance(balance: Long) {
    Surface(shape = RoundedCornerShape(14.dp), color = WalletNeutral, contentColor = WalletInk) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorldCoinArt(Modifier.size(21.dp))
            Text("可用余额", fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text("%,d".format(balance) + " 数字币", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun WorldChatError(error: String) {
    if (error.isNotBlank()) Surface(
        shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) { Text(error, Modifier.fillMaxWidth().padding(12.dp), fontSize = 12.sp) }
}

@Composable
internal fun WorldTransferDialog(characterId: String, name: String, conversationId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val revision by SkyfallLedger.revisions.collectAsState()
    val balance = remember(revision) { ledger.wallet("user", "你") }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val request = remember { UUID.randomUUID().toString() }
    var committed by remember { mutableStateOf<String?>(null) }
    val value = amount.toLongOrNull() ?: 0L
    val insufficient = committed == null && value > balance
    WorldChatDialog("转账", onDismiss) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val avatarUri = remember(characterId) { runCatching { MigratedDomainStores.characters.get(characterId).avatarUri }.getOrNull() }
                QqAvatar(name.take(1).ifBlank { "角" }, 48, avatarUri)
                Column(Modifier.weight(1f)) {
                    Text("收款人", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            val c = MaterialTheme.colorScheme
            Surface(shape = RoundedCornerShape(22.dp), color = c.surface, border = BorderStroke(1.dp, c.outlineVariant)) {
                WorldReceiptPaper(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("转账金额", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.onSurfaceVariant)
                        TextField(
                            value = amount,
                            onValueChange = { amount = it.filter { ch -> ch in '0'..'9' }.take(12); error = "" },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("0", fontSize = 32.sp) },
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = if (amount.length > 8) 25.sp else 36.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.8).sp, fontFeatureSettings = "tnum"),
                            suffix = { Text("数字币", fontSize = 12.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            enabled = committed == null,
                            isError = insufficient,
                            shape = RoundedCornerShape(16.dp),
                            colors = TextFieldDefaults.colors(
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                                errorIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent, errorContainerColor = Color.Transparent,
                            ),
                        )
                        HorizontalDivider(color = c.outlineVariant)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            WorldCoinArt(Modifier.size(16.dp))
                            Text("可用余额", color = c.onSurfaceVariant, fontSize = 11.sp)
                            Spacer(Modifier.weight(1f))
                            Text("%,d".format(balance) + " 数字币", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.onSurface, textAlign = TextAlign.End)
                        }
                    }
                }
            }
            if (insufficient) WorldChatError("余额不足")
            OutlinedTextField(note, { note = it.take(100); error = "" },
                modifier = Modifier.fillMaxWidth(), placeholder = { Text("想对 TA 说的话（选填）", fontSize = 13.sp) },
                shape = RoundedCornerShape(15.dp), maxLines = 3, enabled = committed == null,
                colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant))
            WorldChatError(error)
        }
        WorldPrimaryButton(
            enabled = value > 0L && (!insufficient || committed != null),
            onClick = {
            runCatching {
                val value = requireNotNull(amount.toLongOrNull())
                val key = committed ?: ledger.transfer("user", "你", "role:$characterId", name, value, note, request).also { committed = it }
                val chat = MigratedDomainStores.chat
                if (chat.messages(conversationId).value.none { it.content.contains(WorldEconomyChatReceipt.marker(key)) })
                    chat.sendUserMessage(conversationId, "已到账转账 $value 数字币 ${WorldEconomyChatReceipt.marker(key)}")
            }.onSuccess { onDismiss() }.onFailure { error = if (committed != null) "已到账，聊天凭证未发送；可重试发送凭证，不会重复扣款。" else it.message.orEmpty() }
            }, label = if (committed == null) "确认转账" else "补发凭证")
        Text("转账成功后自动到账 · 无需领取", modifier = Modifier.align(Alignment.CenterHorizontally),
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WorldMoneyCard(row: SkyfallLedger.WorldTransaction, modifier: Modifier = Modifier, onLongClick: () -> Unit) {
    var details by remember(row.id) { mutableStateOf(false) }
    val transfer = row.kind == "transfer"
    val colors = MaterialTheme.colorScheme
    val artwork = remember(row) { worldGiftArtwork(row) }
    // A fixed preferred width, constrained by the actual chat column on narrow screens.
    // Keep notes to one preview line; the full note remains in the receipt.
    Surface(modifier.width(248.dp).combinedClickable(onClick = { details = true }, onLongClick = onLongClick),
        shape = RoundedCornerShape(14.dp), color = colors.surface, contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant), shadowElevation = 1.dp) {
        Column {
            WorldReceiptPaper(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (artwork != null) WorldReceiptGiftArt(artwork, 42.dp)
                    else WorldReceiptMark(transfer, Modifier.size(42.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (transfer) {
                            val total = "%,d".format(-row.amount)
                            if (total.length <= 8) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(total, modifier = Modifier.weight(1f, fill = false),
                                    fontSize = if (total.length > 5) 18.sp else 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.5).sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("数字币", fontSize = 10.sp, color = colors.onSurfaceVariant, maxLines = 1)
                            } else Text(total, fontSize = if (total.length > 12) 13.sp else 16.sp,
                                fontWeight = FontWeight.SemiBold, letterSpacing = (-.4).sp, maxLines = 2)
                        } else Text(row.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (row.note.isNotBlank()) row.note else if (transfer) "已自动入账" else "礼物已送达",
                            fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(Icons.Outlined.ChevronRight, "查看详情", tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = .8f))
            Row(Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (transfer) "数字币转账" else "家园礼物", fontSize = 10.sp, color = colors.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(5.dp).background(colors.primary, RoundedCornerShape(50)))
                Text(if (transfer) "已到账" else "已送达", fontSize = 10.sp, color = colors.onSurfaceVariant)
            }
        }
    }
    if (details) WorldTransactionDetail(row, onDismiss = { details = false })
}

@Composable
private fun WorldTransactionDetail(row: SkyfallLedger.WorldTransaction, onDismiss: () -> Unit) {
    val transfer = row.kind == "transfer"
    val gift = row.kind == "gift"
    val historical = row.kind == "historical_balance"
    val title = if (historical) "历史余额差额" else if (transfer) "转账详情" else if (gift) "礼物详情" else "交易详情"
    val colors = MaterialTheme.colorScheme
    val artwork = remember(row) { worldGiftArtwork(row) }
    WorldChatDialog(
        title, onDismiss, scrollBody = true,
        headerAction = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("完成", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
        },
    ) {
        if (gift) {
            Surface(shape = RoundedCornerShape(18.dp), color = colors.surfaceVariant.copy(alpha = .55f)) {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("家园礼物", Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant)
                        Text("已送达", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                    }
                    artwork?.let { WorldReceiptGiftArt(it, 112.dp, describe = true) }
                    Text(row.itemSku.ifBlank { row.label }, fontSize = 23.sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center)
                    if (artwork == null || artwork is WorldGiftArtwork.Photo) {
                        Text(if (artwork == null) "这件礼物暂无可核对的物品图" else "家园物品示意图",
                            fontSize = 11.sp, color = colors.onSurfaceVariant)
                    }
                }
            }
        } else {
            Surface(shape = RoundedCornerShape(18.dp), color = WalletAccent, contentColor = WalletOnAccent) {
                WorldReceiptPaper(Modifier.fillMaxWidth(), strong = true) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            WorldReceiptMark(true, Modifier.size(30.dp), inverse = true)
                            Text(if (historical) "旧账本核对" else if (transfer) "数字币转账" else "数字币交易",
                                modifier = Modifier.weight(1f), fontSize = 12.sp,
                                color = WalletOnAccent.copy(alpha = .9f))
                            Text(if (historical) "来源未知" else if (transfer) "已到账" else "已记录",
                                fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                        val total = "%,d".format(if (transfer) -row.amount else row.delta)
                        Text(total, fontSize = if (total.length > 10) 26.sp else 34.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = (-.6).sp,
                            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    }
                }
            }
        }
        val date = if (row.at > 0) Instant.ofEpochMilli(row.at).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) else "未知"
        val fields = if (historical) listOf("所属钱包" to walletName(row.from), "原始日期" to "未知")
        else listOf(
            (if (gift) "赠送方" else "付款方") to walletName(row.from),
            (if (gift) "收礼方" else "收款方") to walletName(row.to),
            (if (gift) "送达时间" else "交易时间") to date,
        ).filter { it.second.isNotBlank() }
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            fields.forEachIndexed { index, (label, value) ->
                if (index > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = .6f))
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, Modifier.width(64.dp), fontSize = 12.sp, color = colors.onSurfaceVariant)
                    Text(value, Modifier.weight(1f), fontSize = 13.sp, textAlign = TextAlign.End)
                }
            }
            if (row.note.isNotBlank()) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = .6f))
                Text("备注", Modifier.padding(top = 10.dp, bottom = 5.dp),
                    fontSize = 12.sp, color = colors.onSurfaceVariant)
                Text(row.note, Modifier.fillMaxWidth().padding(bottom = 5.dp),
                    fontSize = 14.sp, lineHeight = 20.sp)
            }
        }
    }
}

@Composable
internal fun WorldOwnerWalletDialog(onDismiss: () -> Unit) {
    WorldChatDialog("我的钱包", onDismiss) {
        Box(Modifier.fillMaxWidth().heightIn(max = 540.dp).weight(1f, fill = false)) { WorldWalletScreen("user", "我") }
    }
}

@Composable
internal fun WorldOwnerHomeItemsDialog(onDismiss: () -> Unit, initialMode:Int=0, onAction:(String)->Unit = {}) {
    if (initialMode == 2) {
        WorldEconomyShopDialog(onDismiss = onDismiss, initialTab = 4)
        return
    }
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val rev by SkyfallLedger.revisions.collectAsState()
    val world by DigitalWorldStore.state.collectAsState()
    val goods = remember(rev) { ledger.inventoryItems("user") }
    val bag = remember(rev) { ledger.bagItems("user") }
    val stored = remember(rev) { ledger.storedItems("user") }
    val outfit = remember(rev) { ledger.appearance("user") }
    val placed = remember(rev) { ledger.placedGifts("user") }
    val origins=remember(rev){ledger.giftOrigins("user")}
    val furniture = world.items.filter { it.ownerCharacterId == DigitalWorldStore.OWNER_HOME_ID }
    val shownFurniture=remember(furniture){buildDigitalRoomProps(furniture).map{it.item.id}.toSet()}
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var wardrobeFilter by remember { mutableIntStateOf(0) }
    val wardrobeGroups = listOf("全部" to emptySet<String>(), "上装" to setOf("top"), "下装" to setOf("bottom"), "裙装" to setOf("dress"), "鞋履" to setOf("shoes"), "配饰" to setOf("bag","neck","hat","hair","glasses"))
    val ownedClothes = DigitalWorldEconomy.wearables.filter { (goods[it.name] ?: 0) > 0 }
    val visibleClothes = ownedClothes.filter { wardrobeFilter == 0 || it.slot in wardrobeGroups[wardrobeFilter].second }
    var showBodyEditor by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var editId by remember { mutableStateOf<String?>(null) }
    var position by remember { mutableStateOf("") }
     LuluAlertDialog(onDismissRequest = onDismiss, title = { Text(if(mode == 3) "我的衣柜" else "我的家 · 物品") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "背包", 1 to "家具", 3 to "衣柜", 4 to "礼物记录", 5 to "收纳柜").forEach { (index, title) ->
                        FilterChip(selected = mode == index, onClick = { mode = index }, label = { Text(title) })
                    }
                }
                if (message.isNotBlank()) Text(message, fontSize = 12.sp)
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (mode) {
                        0 -> {
                            if (bag.none { DigitalWorldEconomy.byName(it.key)?.slot.isNullOrBlank() }) item { Text("背包空空的") }
                            items(bag.entries.filter { DigitalWorldEconomy.byName(it.key)?.slot.isNullOrBlank() }, key = { it.key }) { entry ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    val product = DigitalWorldEconomy.byName(entry.key)
                                    if(product!=null) WorldItemArt(product,edge=44.dp)
                                    Column(Modifier.weight(1f)){Text("${entry.key} ×${entry.value}");TextButton(onClick={runCatching{ledger.moveInventory("user",entry.key,1,true)}.onSuccess{message="已放进收纳柜"}.onFailure{message=it.message.orEmpty()}}){Text("收起一件")}}
                                    if (product?.id in setOf("flower","plush","book")) {
                                        TextButton(enabled = entry.value>0, onClick = { runCatching { ledger.placeGift("user",entry.key,fromStorage=false) }.onSuccess { message = "已放到房间，可自由布置" }.onFailure { message = it.message.orEmpty() } }) { Text("摆出") }
                                    }
                                    if (product != null && product.servings > 0) {
                                        Column { Text("${ledger.remainingServings("user",entry.key)}/${product.servings}份", fontSize = 11.sp)
                                            TextButton(onClick = { runCatching { ledger.useFood("user", entry.key) }.onSuccess { message = if(it == 0) "已享用完${entry.key}" else "剩余 $it 份" }.onFailure { message = it.message.orEmpty() } }) { Text("享用一口") }
                                        }
                                    }
                                }
                            }
                        }
                        1 -> {
                            if (furniture.isEmpty() && placed.isEmpty()) item { Text("还没有家具") }
                            items(placed, key = { it.id }) { gift -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f)) { Text(gift.sku); if(gift.giver.isNotBlank()) Text("来自 " + walletName(gift.giver), fontSize = 11.sp) }
                                TextButton(onClick = { ledger.storeGift("user",gift.id) }) { Text("收起") }
                            } }
                            items(furniture, key = { it.id }) { item ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    FurnitureSticker(item,DigitalFurnitureCatalog.resolve(item),preview=true)
                                    Column(Modifier.weight(1f)) { Text(item.name); Text(if(item.position.startsWith("stored:")) "仓库中" else if(item.id in shownFurniture) "房间中" else "空间不足 · 待布置", fontSize = 11.sp) }
                                    TextButton(onClick = { runCatching{DigitalWorldStore.setOwnerFurnitureStored(item.id,!item.position.startsWith("stored:"))}.onFailure{message=it.message.orEmpty()} }) { Text(if(item.position.startsWith("stored:")) "摆出" else "收起") }
                                }
                            }
                        }
                        3 -> {
                            item {
                                Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceVariant.copy(alpha=.55f)) {
                                    Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                        Box(Modifier.size(96.dp,136.dp),contentAlignment=androidx.compose.ui.Alignment.Center) {
                                            com.jiacimu.lulu.games.GameCharacterPawn(null,"我",false,1f,modifier=Modifier.fillMaxSize(),appearance=outfit,identity="user",coat=Color(0xFFBD8F9F))
                                        }
                                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                            Text("今日穿搭",fontWeight=FontWeight.Bold,fontSize=16.sp)
                                            Text(outfit.clothes.values.joinToString(" · ").ifBlank{"基础衣装"},fontSize=12.sp)
                                            Text("${ownedClothes.size} 款已拥有服饰",fontSize=11.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                            TextButton(onClick={showBodyEditor=true},contentPadding=PaddingValues(0.dp)){Text("调整发型与外观")}
                                        }
                                    }
                                }
                            }
                            item {
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    wardrobeGroups.forEachIndexed { index, group -> FilterChip(wardrobeFilter==index,{wardrobeFilter=index},{Text(group.first)}) }
                                }
                            }
                            if(visibleClothes.isEmpty()) item {
                                Text(if(ownedClothes.isEmpty()) "衣柜还是空的，去生活商店选一件喜欢的衣服吧。收到的服饰也会自动出现在这里。" else "这个分类还没有服饰。",fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            items(visibleClothes,key={it.id}) { product ->
                                val worn=outfit.clothes[product.slot]==product.name
                                Surface(shape=RoundedCornerShape(12.dp),color=if(worn)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha=.30f)) {
                                    Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        WorldItemArt(product,edge=48.dp)
                                        Column(Modifier.weight(1f)) {
                                            Text(product.name,fontWeight=FontWeight.Medium)
                                            Text(if(worn) "正在穿戴" else "拥有 ${goods[product.name] ?: 0} 件",fontSize=11.sp)
                                        }
                                        TextButton(onClick={
                                            runCatching{ledger.wear("user",product.name,!worn)}.onSuccess {
                                                message=if(worn) "已取下${product.name}" else "已换上${product.name}"
                                                runCatching{onAction(if(worn) "我取下了${product.name}。" else "我换上了${product.name}。")}
                                            }.onFailure { message=it.message.orEmpty() }
                                        }) { Text(if(worn) "取下" else "换上") }
                                    }
                                }
                            }
                        }
                        5 -> {
                            item { Text("家中的收纳 · 取出才会回到随身背包",fontSize=12.sp) }
                            if(stored.isEmpty())item{Text("收纳柜暂时是空的")}
                            items(stored.entries.toList(),key={it.key}){entry ->
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                                    DigitalWorldEconomy.byName(entry.key)?.let{WorldItemArt(it,edge=48.dp)}
                                    Column(Modifier.weight(1f)){Text(entry.key);Text("已收起 ${entry.value} 件",fontSize=11.sp)}
                                    TextButton(onClick={runCatching{ledger.moveInventory("user",entry.key,1,false)}.onSuccess{message="已取回背包"}.onFailure{message=it.message.orEmpty()}}){Text("取出")}
                                    if(DigitalWorldEconomy.byName(entry.key)?.id in setOf("flower","plush","book"))TextButton(onClick={runCatching{ledger.placeGift("user",entry.key,fromStorage=true)}.onSuccess{message="已摆到房间"}.onFailure{message=it.message.orEmpty()}}){Text("摆出")}
                                }
                            }
                        }
                        4 -> {
                            if(origins.isEmpty()) item {Text("还没有收到礼物")}
                            items(origins,key={it.receiptId}) { gift ->
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                    val product=DigitalWorldEconomy.byName(gift.sku)
                                    if(product!=null) WorldItemArt(product,edge=44.dp)
                                    Column(Modifier.weight(1f)){Text(gift.sku);Text("来自 "+walletName(gift.from),fontSize=11.sp);Text(Instant.ofEpochMilli(gift.at).atZone(ZoneId.systemDefault()).toLocalDate().toString(),fontSize=11.sp)}
                                    if(product?.id in setOf("flower","plush","book")) TextButton(enabled=!gift.placed && (goods[gift.sku]?:0)>placed.count{it.sku==gift.sku},onClick={runCatching{ledger.placeGift("user",gift.sku,gift.receiptId)}.onFailure{message=it.message.orEmpty()}}){Text(if(gift.placed)"已摆出" else "摆出")}
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
    if(showBodyEditor) WorldBodyEditorDialog("user",onDismiss={showBodyEditor=false})
    editId?.let { id ->
        LuluAlertDialog(onDismissRequest = { editId = null }, title = { Text("调整摆放位置") },
            text = { OutlinedTextField(position, { position = it.take(120) }, label = { Text("位置") }) },
            confirmButton = { TextButton(onClick = {
                runCatching { DigitalWorldStore.arrangeOwnerFurniture(id, position) }.onSuccess { message = "已保存摆放位置"; editId = null }.onFailure { message = it.message.orEmpty() }
            }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editId = null }) { Text("取消") } })
    }

}


@Composable
internal fun WorldSceneBagDialog(onDismiss: () -> Unit, onAction:(String)->Unit = {}) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val rev by SkyfallLedger.revisions.collectAsState()
    val goods = remember(rev) { ledger.bagItems("user") }
    val outfit = remember(rev) { ledger.appearance("user") }
    var error by remember { mutableStateOf("") }
    LuluAlertDialog(onDismissRequest = onDismiss, title = { Text("随身物品") }, text = {
        Column {
            if(error.isNotBlank()) Text(error, color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.heightIn(max=350.dp)) {
                val available = goods.entries.filter { entry -> DigitalWorldEconomy.byName(entry.key)?.let { it.servings>0 || it.slot.isNotBlank() } == true }
                if(available.isEmpty()) item { Text("暂时没有饮食或服饰，可去生活商店购买") }
                items(available,key={it.key}) { entry ->
                    val product = requireNotNull(DigitalWorldEconomy.byName(entry.key))
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        WorldItemArt(product,edge=44.dp)
                        Column(Modifier.weight(1f)) {
                            Text("${entry.key} ×${entry.value}")
                            if(product.servings>0) Text("当前这份剩余 ${ledger.remainingServings("user",entry.key)}/${product.servings}",fontSize=11.sp)
                        }
                        TextButton(onClick = {
                            runCatching {
                                if(product.servings>0) {
                                    val remaining=ledger.useFood("user",entry.key)
                                    if(remaining==0) "我享用完了${entry.key}。" else "我享用了一口${entry.key}，这份还剩 $remaining 口。"
                                } else {
                                    val equip=entry.key !in outfit.clothes.values
                                    ledger.wear("user",entry.key,equip)
                                    if(equip) "我换上了${entry.key}。" else "我取下了${entry.key}。"
                                }
                            }.onSuccess { receipt -> onDismiss();runCatching{onAction(receipt)} }.onFailure { error=it.message.orEmpty() }
                        }) { Text(if(product.servings>0) "享用一口" else if(entry.key in outfit.clothes.values) "取下" else "穿戴") }
                    }
                }
            }
        }
    }, confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
}


@Composable
internal fun WorldGiftDialog(characterId:String,name:String,conversationId:String,onDismiss:()->Unit){
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val rev by SkyfallLedger.revisions.collectAsState()
    val balance=remember(rev){ledger.wallet("user","你")}
    var furniture by remember{mutableStateOf(false)}
    var selected by remember{mutableStateOf<String?>(null)}
    var committed by remember{mutableStateOf<String?>(null)}
    var error by remember{mutableStateOf("")}
    val request=remember{UUID.randomUUID().toString()}
    val product=DigitalWorldEconomy.products.firstOrNull{it.id==selected && !furniture}
    val style=DigitalFurnitureCatalog.styles.firstOrNull{it.id==selected && furniture}
    val label=product?.name ?: style?.displayName.orEmpty()
    val price=product?.price ?: style?.let{DigitalWorldEconomy.furniturePrice(it.kind)} ?: 0L
    WorldChatDialog("送礼", onDismiss) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val avatarUri = remember(characterId) { runCatching { MigratedDomainStores.characters.get(characterId).avatarUri }.getOrNull() }
                QqAvatar(name.take(1).ifBlank { "角" }, 40, avatarUri)
                Column(Modifier.weight(1f)) {
                    Text("送给 $name", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("挑一件心意", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            WorldChatBalance(balance)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("生活礼物", "家园家具").forEachIndexed { index, title ->
                    val active = furniture == (index == 1)
                    Surface(
                        onClick = { furniture = index == 1; selected = null; error = "" },
                        enabled = committed == null, modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .5f),
                        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    ) { Box(Modifier.heightIn(min = 44.dp), contentAlignment = Alignment.Center) { Text(title, fontSize = 13.sp) } }
                }
            }
            WorldChatError(error)
            LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (!furniture) items(DigitalWorldEconomy.products, key = { it.id }) { p ->
                    WorldGiftOption(p.name, p.price, selected == p.id, balance >= p.price, committed == null,
                        onClick = { selected = p.id; error = "" }) { WorldItemArt(p, edge = 52.dp) }
                } else items(DigitalFurnitureCatalog.styles, key = { it.id }) { s ->
                    val cost = DigitalWorldEconomy.furniturePrice(s.kind)
                    WorldGiftOption(s.displayName, cost, selected == s.id, balance >= cost, committed == null,
                        onClick = { selected = s.id; error = "" }) {
                        FurnitureSticker(com.jiacimu.lulu.data.DigitalWorldItem("preview", characterId, s.id, s.displayName, s.displayName, "", Instant.EPOCH, Instant.EPOCH), s, preview = true)
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (label.isBlank()) "请选择礼物" else label, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                if (label.isNotBlank()) Text("%,d".format(price) + " 数字币", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            WorldPrimaryButton(enabled = label.isNotBlank() && (committed != null || balance >= price), onClick = {
            runCatching{
                val key=committed ?: (if(style!=null) DigitalWorldStore.giftFurnitureToCharacter(characterId,style.id,request) else ledger.buy("user","你","role:$characterId",label,price,request)).also{committed=it}
                val chat=MigratedDomainStores.chat
                if(chat.messages(conversationId).value.none{it.content.contains(WorldEconomyChatReceipt.marker(key))})chat.sendUserMessage(conversationId,"送给你的礼物：$label ${WorldEconomyChatReceipt.marker(key)}")
            }.onSuccess{onDismiss()}.onFailure{error=if(committed!=null)"礼物已到账，可重试补发凭证，不重复扣款" else it.message.orEmpty()}
                }, label = if (committed == null) "确认赠送" else "补发凭证")
        }
    }
}

@Composable
private fun WorldGiftOption(label: String, price: Long, selected: Boolean, affordable: Boolean, enabled: Boolean,
    onClick: () -> Unit, art: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, enabled = enabled && affordable,
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
        color = if (selected) WalletNeutral else colors.surface,
        contentColor = if (selected) WalletInk else colors.onSurface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) WalletInk else colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Surface(shape = RoundedCornerShape(13.dp), color = if (selected) MaterialTheme.colorScheme.surface.copy(alpha = .7f) else colors.surfaceVariant.copy(alpha = .45f)) {
                Box(Modifier.fillMaxWidth().height(76.dp), contentAlignment = Alignment.Center) {
                    art()
                    if (selected) Icon(Icons.Outlined.CheckCircle, "已选择", Modifier.align(Alignment.TopEnd).padding(5.dp).size(19.dp), tint = WalletInk)
                }
            }
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(if (!affordable && enabled) "余额不足 · $price 币" else "%,d 数字币".format(price), fontSize = 12.sp,
                color = if (!affordable && enabled) colors.error else if (selected) WalletInk else colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun WorldBodyEditorDialog(walletId:String,onDismiss:()->Unit) {
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val initial=remember(walletId){ledger.appearance(walletId)}
    val seed=walletId.hashCode() and Int.MAX_VALUE
    var hair by remember(walletId){mutableStateOf(initial.hairStyle.takeIf{it in 0..7} ?: (seed/3)%4)}
    var color by remember(walletId){mutableStateOf(initial.hairColor.takeIf{it in 0..4} ?: seed%5)}
    var skin by remember(walletId){mutableStateOf(initial.skinTone.takeIf{it in 0..3} ?: (seed/7)%4)}
    var face by remember(walletId){mutableStateOf(initial.faceStyle.takeIf{it in 0..4} ?: 0)}
    var previewDirection by remember(walletId) { mutableStateOf(com.jiacimu.lulu.games.WorldFacing.FRONT) }
    LuluAlertDialog(onDismissRequest=onDismiss,title={Text("我的数字身体")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Box(Modifier.fillMaxWidth(),contentAlignment=androidx.compose.ui.Alignment.Center){
                com.jiacimu.lulu.games.GameCharacterPawn(null,"我",false,1f,modifier=Modifier.size(104.dp,154.dp),appearance=initial.copy(hairStyle=hair,hairColor=color,skinTone=skin,faceStyle=face),identity=walletId,coat=Color(0xFFBD8F9F),direction=previewDirection)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                listOf("正面" to com.jiacimu.lulu.games.WorldFacing.FRONT, "左斜侧" to com.jiacimu.lulu.games.WorldFacing.LEFT, "右斜侧" to com.jiacimu.lulu.games.WorldFacing.RIGHT, "背面" to com.jiacimu.lulu.games.WorldFacing.BACK).forEach { (label, direction) ->
                    FilterChip(selected=previewDirection==direction, onClick={previewDirection=direction}, label={Text(label)}, modifier=Modifier.padding(horizontal=3.dp))
                }
            }
            Text("脸型")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){listOf("温柔","甜美圆脸","清冷窄脸","元气","少年感").forEachIndexed{i,label->FilterChip(face==i,{face=i},{Text(label)})}}
            Text("发型")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){listOf("短发","齐刘海","长发","侧马尾","偏分短发","双马尾","丸子头","中分长发").forEachIndexed{i,label->FilterChip(hair==i,{hair=i},{Text(label)})}}
            Text("发色")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){listOf("深棕","栗棕","浅棕","蓝黑","金棕").forEachIndexed{i,label->FilterChip(color==i,{color=i},{Text(label)})}}
            Text("肤色")
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){(0..3).forEach{i->FilterChip(skin==i,{skin=i},{Text("${i+1}")})}}
        }
    },confirmButton={TextButton(onClick={ledger.customizeBody(walletId,hair,color,skin,face);onDismiss()}){Text("保存")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}
