package com.jiacimu.lulu

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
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

private fun walletName(id: String): String = when {
    id == "user" -> "我"
    id.startsWith("role:") -> MigratedDomainStores.characters.get(id.removePrefix("role:")).displayName
    else -> ""
}

@Composable
internal fun WorldWalletScreen(walletId: String, ownerName: String) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val revision by SkyfallLedger.revisions.collectAsState()
    val view = remember(walletId, ownerName, revision) { ledger.walletView(walletId, ownerName) }
    var period by remember(walletId) { mutableStateOf(0) }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val start = when(period) { 0 -> today; 1 -> today.minusDays((today.dayOfWeek.value - 1).toLong()); else -> today.withDayOfMonth(1) }
    val rows = view.rows.filter { it.at > 0 && Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() in start..today }
    val income = rows.filter { it.delta > 0 }.sumOf { it.delta }
    val expense = -rows.filter { it.delta < 0 }.sumOf { it.delta }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 15.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Surface(shape = RoundedCornerShape(22.dp), color = Color(0xFF28564A)) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("$ownerName · 世界币余额", color = Color.White.copy(alpha = .85f), fontSize = 13.sp)
                    Spacer(Modifier.height(9.dp))
                    Text("%,d".format(view.balance), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text("仅数字世界使用 · 不可兑换现实货币", color = Color.White.copy(alpha = .72f), fontSize = 11.sp)
                }
            }
        }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("今日", "本周", "本月").forEachIndexed { index, label ->
                FilterChip(selected = period == index, onClick = { period = index }, label = { Text(label) })
            }
        } }
        item { Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(Modifier.weight(1f), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.padding(14.dp)) { Text("收入"); Text("+$income", fontSize = 22.sp, color = Color(0xFF27815B)) }
            }
            Surface(Modifier.weight(1f), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.padding(14.dp)) { Text("支出"); Text("-$expense", fontSize = 22.sp) }
            }
        } }
        item { Text("交易明细", fontWeight = FontWeight.Bold, fontSize = 17.sp) }
        if (rows.isEmpty()) item { Text("本时段暂无交易") }
        rows.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }.forEach { (day, entries) ->
            item { Text("$day   收入 +${entries.filter { it.delta > 0 }.sumOf { it.delta }}  支出 -${-entries.filter { it.delta < 0 }.sumOf { it.delta }}", fontSize = 12.sp) }
            items(entries, key = { it.id }) { row ->
                WalletTransactionRow(row, walletId)
                HorizontalDivider()
            }
        }
        val old = view.rows.filter { it.at <= 0 }
        if (old.isNotEmpty()) {
            item { Text("旧记录（无可靠日期，不计入统计）") }
            items(old, key = { it.id }) { WalletTransactionRow(it, walletId) }
        }
    }
}

@Composable
private fun WalletTransactionRow(row: SkyfallLedger.WorldTransaction, walletId: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            Text(row.label, fontWeight = FontWeight.Medium)
            val other = if (row.from == walletId) row.to else row.from
            val detail = listOf(walletName(other), row.note, if (row.at > 0) Instant.ofEpochMilli(row.at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm")) else "").filter { it.isNotBlank() }.joinToString(" · ")
            if (detail.isNotBlank()) Text(detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(if (row.delta > 0) "+${row.delta}" else if (row.delta == 0L) "礼物" else row.delta.toString(), color = if (row.delta > 0) Color(0xFF27815B) else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun WorldTransferDialog(characterId: String, name: String, conversationId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val balance = remember { ledger.wallet("user", "你") }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val request = remember { UUID.randomUUID().toString() }
    var committed by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("转账给$name") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("可用余额：$balance 世界币")
            OutlinedTextField(amount, { amount = it.filter(Char::isDigit).take(12) }, label = { Text("金额") }, singleLine = true, enabled = committed == null)
            OutlinedTextField(note, { note = it.take(100) }, label = { Text("备注（选填）") }, enabled = committed == null)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(enabled = (amount.toLongOrNull() ?: 0L) > 0L, onClick = {
            runCatching {
                val value = requireNotNull(amount.toLongOrNull())
                val key = committed ?: ledger.transfer("user", "你", "role:$characterId", name, value, note, request).also { committed = it }
                val chat = MigratedDomainStores.chat
                if (chat.messages(conversationId).value.none { it.content.contains(WorldEconomyChatReceipt.marker(key)) })
                    chat.sendUserMessage(conversationId, "已到账转账 $value 世界币 ${WorldEconomyChatReceipt.marker(key)}")
            }.onSuccess { onDismiss() }.onFailure { error = if (committed != null) "已到账，聊天凭证未发送；可重试发送凭证，不会重复扣款。" else it.message.orEmpty() }
        }) { Text(if (committed == null) "确认转账" else "补发凭证") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WorldMoneyCard(row: SkyfallLedger.WorldTransaction, modifier: Modifier = Modifier, onLongClick: () -> Unit) {
    var details by remember { mutableStateOf(false) }
    Surface(modifier.widthIn(min = 180.dp).combinedClickable(onClick = { details = true }, onLongClick = onLongClick),
        shape = RoundedCornerShape(15.dp), color = Color(0xFFFAE4B9)) {
        Column(Modifier.padding(14.dp)) {
            Text(if (row.kind == "transfer") "${-row.amount} 世界币" else "礼物 · ${row.label}", color = Color(0xFF5E421D), fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(if (row.kind == "transfer") "已到账" else "已送达", color = Color(0xFF735B37), fontSize = 12.sp)
            if (row.note.isNotBlank()) Text(row.note, color = Color(0xFF735B37))
        }
    }
    if (details) AlertDialog(onDismissRequest = { details = false }, title = { Text(if (row.kind == "transfer") "转账详情" else "礼物详情") },
        text = { Text("${walletName(row.from)} → ${walletName(row.to)}\n${if (row.kind == "transfer") "${-row.amount} 世界币" else row.label}\n${row.note}\n交易已完成") },
        confirmButton = { TextButton(onClick = { details = false }) { Text("关闭") } })
}


@Composable
internal fun WorldOwnerWalletDialog(onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("我的钱包") },
        text = { Box(Modifier.heightIn(max = 460.dp)) { WorldWalletScreen("user", "我") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}

@Composable
internal fun WorldOwnerHomeItemsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val rev by SkyfallLedger.revisions.collectAsState()
    val world by DigitalWorldStore.state.collectAsState()
    val goods = remember(rev) { ledger.inventoryItems("user") }
    val outfit = remember(rev) { ledger.appearance("user") }
    val placed = remember(rev) { ledger.placedGifts("user") }
    val furniture = world.items.filter { it.ownerCharacterId == DigitalWorldStore.OWNER_HOME_ID }
    var mode by remember { mutableStateOf(0) }
    var showBodyEditor by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var editId by remember { mutableStateOf<String?>(null) }
    var position by remember { mutableStateOf("") }
    var buying by remember { mutableStateOf<String?>(null) }
    val balance = remember(rev) { ledger.wallet("user", "你") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("我的家 · 物品") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("物品", "家具", "买家具", "衣柜").forEachIndexed { index, title ->
                        FilterChip(selected = mode == index, onClick = { mode = index }, label = { Text(title) })
                    }
                }
                if (message.isNotBlank()) Text(message, fontSize = 12.sp)
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (mode) {
                        0 -> {
                            if (goods.isEmpty()) item { Text("还没有礼物或商品") }
                            items(goods.entries.filter { DigitalWorldEconomy.byName(it.key)?.slot.isNullOrBlank() }, key = { it.key }) { entry ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${entry.key} ×${entry.value}")
                                    val product = DigitalWorldEconomy.byName(entry.key)
                                    if (product?.id in setOf("flower","plush","book")) {
                                        TextButton(enabled = placed.count { it.sku == entry.key } < entry.value, onClick = { runCatching { ledger.placeGift("user",entry.key) }.onSuccess { message = "已放到房间，可自由布置" }.onFailure { message = it.message.orEmpty() } }) { Text("摆出") }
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
                                    Column(Modifier.weight(1f)) { Text(item.name); Text(item.position, fontSize = 11.sp) }
                                    TextButton(onClick = { editId = item.id; position = item.position }) { Text("摆放") }
                                }
                            }
                        }
                        3 -> {
                            item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                com.jiacimu.lulu.games.GameCharacterPawn(null, "我", false, 1f, appearance = outfit, identity = "user", coat = Color(0xFFBD8F9F))
                                Column { Text("已穿戴：\n" + outfit.clothes.values.joinToString("、").ifBlank { "基础衣装" });TextButton(onClick={showBodyEditor=true}){Text("自定义外观")} }
                            } }
                            items(goods.entries.filter { !DigitalWorldEconomy.byName(it.key)?.slot.isNullOrBlank() }, key = { it.key }) { entry ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(entry.key)
                                    TextButton(onClick = { runCatching { ledger.wear("user", entry.key) }.onFailure { message = it.message.orEmpty() } }) { Text(if(entry.key in outfit.clothes.values) "取下" else "穿戴") }
                                }
                            }
                        }
                        else -> {
                            item { Text("可用余额 $balance 世界币") }
                            items(DigitalFurnitureCatalog.styles, key = { it.id }) { style ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(Modifier.weight(1f)) { Text(style.displayName); Text("${DigitalWorldEconomy.furniturePrice(style.kind)} 世界币", fontSize = 11.sp) }
                                    TextButton(enabled = balance >= DigitalWorldEconomy.furniturePrice(style.kind), onClick = { buying = style.id }) { Text("购买") }
                                }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
    if(showBodyEditor) WorldBodyEditorDialog("user",onDismiss={showBodyEditor=false})
    editId?.let { id ->
        AlertDialog(onDismissRequest = { editId = null }, title = { Text("调整摆放位置") },
            text = { OutlinedTextField(position, { position = it.take(120) }, label = { Text("位置") }) },
            confirmButton = { TextButton(onClick = {
                runCatching { DigitalWorldStore.arrangeOwnerFurniture(id, position) }.onSuccess { message = "已保存摆放位置"; editId = null }.onFailure { message = it.message.orEmpty() }
            }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editId = null }) { Text("取消") } })
    }
    buying?.let { id ->
        val style = DigitalFurnitureCatalog.styles.first { it.id == id }
        val request = remember(id) { UUID.randomUUID().toString() }
        AlertDialog(onDismissRequest = { buying = null }, title = { Text("购买${style.displayName}") },
            text = { Text("支付 ${DigitalWorldEconomy.furniturePrice(style.kind)} 世界币并送到我的家？") },
            confirmButton = { TextButton(onClick = {
                runCatching { DigitalWorldStore.buyOwnerFurniture(id, request) }.onSuccess { message = "家具已送到家"; buying = null }.onFailure { message = it.message.orEmpty() }
            }) { Text("确认购买") } }, dismissButton = { TextButton(onClick = { buying = null }) { Text("取消") } })
    }
}


@Composable
internal fun WorldSceneBagDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val rev by SkyfallLedger.revisions.collectAsState()
    val goods = remember(rev) { ledger.inventoryItems("user") }
    val outfit = remember(rev) { ledger.appearance("user") }
    var error by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("随身物品") }, text = {
        Column {
            if(error.isNotBlank()) Text(error, color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.heightIn(max=350.dp)) {
                val available = goods.entries.filter { entry -> DigitalWorldEconomy.byName(entry.key)?.let { it.servings>0 || it.slot.isNotBlank() } == true }
                if(available.isEmpty()) item { Text("暂时没有饮食或服饰，可去生活商店购买") }
                items(available,key={it.key}) { entry ->
                    val product = requireNotNull(DigitalWorldEconomy.byName(entry.key))
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("${entry.key} ×${entry.value}")
                            if(product.servings>0) Text("当前这份剩余 ${ledger.remainingServings("user",entry.key)}/${product.servings}",fontSize=11.sp)
                        }
                        TextButton(onClick = {
                            runCatching {
                                if(product.servings>0) ledger.useFood("user",entry.key) else ledger.wear("user",entry.key)
                            }.onSuccess { onDismiss() }.onFailure { error=it.message.orEmpty() }
                        }) { Text(if(product.servings>0) "享用一口" else if(entry.key in outfit.clothes.values) "取下" else "穿戴") }
                    }
                }
            }
        }
    }, confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
}


@Composable
internal fun WorldGiftDialog(characterId: String, name: String, conversationId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val rev by SkyfallLedger.revisions.collectAsState()
    val balance = remember(rev) { ledger.wallet("user", "你") }
    var selected by remember { mutableStateOf<DigitalWorldEconomy.Product?>(null) }
    var error by remember { mutableStateOf("") }
    var committed by remember { mutableStateOf<String?>(null) }
    val request = remember { UUID.randomUUID().toString() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("送给$name 的礼物") }, text = {
        Column {
            Text("我的余额：$balance 世界币")
            if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.heightIn(max=360.dp)) {
                items(DigitalWorldEconomy.products,key={it.id}) { product ->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Text(product.name,Modifier.weight(1f))
                        TextButton(enabled=committed==null && balance>=product.price,onClick={selected=product}) {
                            Text(if(selected==product) "已选 · ${product.price}" else "${product.price} 币")
                        }
                    }
                }
            }
            selected?.let { Text("确认将「${it.name}」送给$name？") }
        }
    }, confirmButton={
        TextButton(enabled=selected!=null,onClick={
            val product=selected ?: return@TextButton
            runCatching {
                val key=committed ?: ledger.buy("user","你","role:$characterId",product.name,product.price,request).also { committed=it }
                val chat=MigratedDomainStores.chat
                if(chat.messages(conversationId).value.none{it.content.contains(WorldEconomyChatReceipt.marker(key))})
                    chat.sendUserMessage(conversationId,"送给你的礼物：${product.name} ${WorldEconomyChatReceipt.marker(key)}")
            }.onSuccess { onDismiss() }.onFailure { error=if(committed!=null) "礼物已到账，可重试发送凭证，不重复扣款" else it.message.orEmpty() }
        }){Text(if(committed==null) "确认送礼" else "补发凭证")}
    }, dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}


@Composable
internal fun WorldBodyEditorDialog(walletId:String,onDismiss:()->Unit) {
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val initial=remember(walletId){ledger.appearance(walletId)}
    val seed=walletId.hashCode() and Int.MAX_VALUE
    var hair by remember(walletId){mutableStateOf(initial.hairStyle.takeIf{it in 0..3} ?: (seed/3)%4)}
    var color by remember(walletId){mutableStateOf(initial.hairColor.takeIf{it in 0..4} ?: seed%5)}
    var skin by remember(walletId){mutableStateOf(initial.skinTone.takeIf{it in 0..3} ?: (seed/7)%4)}
    AlertDialog(onDismissRequest=onDismiss,title={Text("我的数字身体")},text={
        Column(verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Box(Modifier.fillMaxWidth(),contentAlignment=androidx.compose.ui.Alignment.Center){
                com.jiacimu.lulu.games.GameCharacterPawn(null,"我",false,1f,appearance=initial.copy(hairStyle=hair,hairColor=color,skinTone=skin),identity=walletId,coat=Color(0xFFBD8F9F))
            }
            Text("发型")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){listOf("短发","齐刘海","长发","侧马尾").forEachIndexed{i,label->FilterChip(hair==i,{hair=i},{Text(label)})}}
            Text("发色")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){listOf("深棕","栗棕","浅棕","蓝黑","金棕").forEachIndexed{i,label->FilterChip(color==i,{color=i},{Text(label)})}}
            Text("肤色")
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){(0..3).forEach{i->FilterChip(skin==i,{skin=i},{Text("${i+1}")})}}
        }
    },confirmButton={TextButton(onClick={ledger.customizeBody(walletId,hair,color,skin);onDismiss()}){Text("保存")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}
