package com.jiacimu.lulu

import androidx.compose.foundation.combinedClickable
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
        Surface(onClick = onClick, shape = RoundedCornerShape(22.dp), color = Color(0xFFF4F6F1),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE0E7DC))) {
            Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 13.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WorldCoinArt(Modifier.size(19.dp))
                Text("%,d".format(balance), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF355747))
                Text("钱包", fontSize = 11.sp, color = Color(0xFF526F60))
            }
        }
        return
    }
    Surface(onClick=onClick,shape=RoundedCornerShape(12.dp),color=Color(0xFFE6EDE5)) {
        Row(Modifier.padding(horizontal=9.dp,vertical=8.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
            WorldCoinArt(Modifier.size(18.dp))
            Column { Text("%,d".format(balance),fontSize=13.sp,fontWeight=FontWeight.Bold,color=Color(0xFF34584B));Text("数字币 · 钱包",fontSize=9.sp,color=Color(0xFF526F60)) }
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

@Composable
internal fun WorldWalletScreen(walletId: String, ownerName: String) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    val revision by SkyfallLedger.revisions.collectAsState()
    var clock by remember { mutableLongStateOf(0L) }
    LaunchedEffect(walletId) { while(true) { kotlinx.coroutines.delay(60_000); clock++ } }
    val view = remember(walletId, ownerName, revision, clock) { ledger.walletView(walletId, ownerName) }
    var period by remember(walletId) { mutableStateOf(0) }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val start = when(period) { 0 -> today; 1 -> today.minusDays((today.dayOfWeek.value - 1).toLong()); 2 -> today.withDayOfMonth(1); else -> LocalDate.MIN }
    val rows = view.rows.filter { it.at > 0 && Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() in start..today }
    val income = rows.filter { it.delta > 0 }.sumOf { it.delta }
    val expense = -rows.filter { it.delta < 0 }.sumOf { it.delta }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 15.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Surface(shape = RoundedCornerShape(22.dp), color = Color(0xFF28564A)) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("$ownerName · 数字币余额", color = Color.White.copy(alpha = .85f), fontSize = 13.sp)
                    Spacer(Modifier.height(9.dp))
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        WorldCoinArt(Modifier.size(30.dp))
                        Text("%,d".format(view.balance), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    }
                    Text("仅数字世界使用 · 不可兑换现实货币", color = Color.White.copy(alpha = .72f), fontSize = 11.sp)
                    if(walletId=="user") Text("每日津贴 200 · 每周津贴 1,200",color=Color.White.copy(alpha=.85f),fontSize=11.sp)
                }
            }
        }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("今日", "本周", "本月","全部").forEachIndexed { index, label ->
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
        Text(if (row.delta > 0) "+${row.delta}" else if (row.delta == 0L) (if(row.kind=="supply") "免费" else "礼物") else row.delta.toString(), color = if (row.delta > 0) Color(0xFF27815B) else MaterialTheme.colorScheme.onSurface)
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
            Text("可用余额：$balance 数字币")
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
                    chat.sendUserMessage(conversationId, "已到账转账 $value 数字币 ${WorldEconomyChatReceipt.marker(key)}")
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
            Text(if (row.kind == "transfer") "${-row.amount} 数字币" else "礼物 · ${row.label}", color = Color(0xFF5E421D), fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(if (row.kind == "transfer") "已到账" else "已送达", color = Color(0xFF735B37), fontSize = 12.sp)
            if (row.note.isNotBlank()) Text(row.note, color = Color(0xFF735B37))
        }
    }
    if (details) AlertDialog(onDismissRequest = { details = false }, title = { Text(if (row.kind == "transfer") "转账详情" else "礼物详情") },
        text = { Text("${walletName(row.from)} → ${walletName(row.to)}\n${if (row.kind == "transfer") "${-row.amount} 数字币" else row.label}\n${row.note}\n交易已完成") },
        confirmButton = { TextButton(onClick = { details = false }) { Text("关闭") } })
}


@Composable
internal fun WorldOwnerWalletDialog(onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("我的钱包") },
        text = { Box(Modifier.heightIn(max = 460.dp)) { WorldWalletScreen("user", "我") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}

@Composable
internal fun WorldOwnerHomeItemsDialog(onDismiss: () -> Unit, initialMode:Int=0, onAction:(String)->Unit = {}) {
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
    var buying by remember { mutableStateOf<String?>(null) }
    val balance = remember(rev) { ledger.wallet("user", "你") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if(mode == 3) "我的衣柜" else "我的家 · 物品") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("背包", "家具", "买家具", "衣柜","礼物记录","收纳柜").forEachIndexed { index, title ->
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
                        else -> {
                            item { Text("可用余额 $balance 数字币") }
                            items(DigitalFurnitureCatalog.styles, key = { it.id }) { style ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    FurnitureSticker(com.jiacimu.lulu.data.DigitalWorldItem("preview",DigitalWorldStore.OWNER_HOME_ID,style.id,style.displayName,style.displayName,"",Instant.EPOCH,Instant.EPOCH),style,preview=true)
                                    Column(Modifier.weight(1f)) { Text(style.displayName); Text("${DigitalWorldEconomy.furniturePrice(style.kind)} 数字币", fontSize = 11.sp) }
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
            text = { Text("支付 ${DigitalWorldEconomy.furniturePrice(style.kind)} 数字币并送到我的家？") },
            confirmButton = { TextButton(onClick = {
                runCatching { DigitalWorldStore.buyOwnerFurniture(id, request) }.onSuccess { message = "家具已送到家"; buying = null }.onFailure { message = it.message.orEmpty() }
            }) { Text("确认购买") } }, dismissButton = { TextButton(onClick = { buying = null }) { Text("取消") } })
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
    AlertDialog(onDismissRequest = onDismiss, title = { Text("随身物品") }, text = {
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
    AlertDialog(onDismissRequest=onDismiss,title={Text("送给$name · $balance 数字币")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                FilterChip(!furniture,{if(committed==null){furniture=false;selected=null}},{Text("生活礼物")})
                FilterChip(furniture,{if(committed==null){furniture=true;selected=null}},{Text("家园家具")})
            }
            if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.heightIn(max=330.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                if(!furniture) items(DigitalWorldEconomy.products,key={it.id}){p->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        WorldItemArt(p,edge=48.dp);Text(p.name,Modifier.weight(1f))
                        TextButton(enabled=committed==null&&balance>=p.price,onClick={selected=p.id}){Text(if(selected==p.id)"已选" else "${p.price} 数字币")}
                    }
                } else items(DigitalFurnitureCatalog.styles,key={it.id}){s->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        FurnitureSticker(com.jiacimu.lulu.data.DigitalWorldItem("preview",characterId,s.id,s.displayName,s.displayName,"",Instant.EPOCH,Instant.EPOCH),s,preview=true)
                        Text(s.displayName,Modifier.weight(1f));val cost=DigitalWorldEconomy.furniturePrice(s.kind)
                        TextButton(enabled=committed==null&&balance>=cost,onClick={selected=s.id}){Text(if(selected==s.id)"已选" else "$cost 数字币")}
                    }
                }
            }
            if(label.isNotBlank()) Text("「$label」 · $price 数字币")
        }
    },confirmButton={
        TextButton(enabled=label.isNotBlank()&&(committed!=null||balance>=price),onClick={
            runCatching{
                val key=committed ?: (if(style!=null) DigitalWorldStore.giftFurnitureToCharacter(characterId,style.id,request) else ledger.buy("user","你","role:$characterId",label,price,request)).also{committed=it}
                val chat=MigratedDomainStores.chat
                if(chat.messages(conversationId).value.none{it.content.contains(WorldEconomyChatReceipt.marker(key))})chat.sendUserMessage(conversationId,"送给你的礼物：$label ${WorldEconomyChatReceipt.marker(key)}")
            }.onSuccess{onDismiss()}.onFailure{error=if(committed!=null)"礼物已到账，可重试补发凭证，不重复扣款" else it.message.orEmpty()}
        }){Text(if(committed==null)"确认送礼" else "补发凭证")}
    },dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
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
    AlertDialog(onDismissRequest=onDismiss,title={Text("我的数字身体")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Box(Modifier.fillMaxWidth(),contentAlignment=androidx.compose.ui.Alignment.Center){
                com.jiacimu.lulu.games.GameCharacterPawn(null,"我",false,1f,appearance=initial.copy(hairStyle=hair,hairColor=color,skinTone=skin,faceStyle=face),identity=walletId,coat=Color(0xFFBD8F9F))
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
