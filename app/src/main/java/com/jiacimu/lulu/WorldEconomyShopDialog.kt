package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.data.DigitalFurnitureCatalog
import com.jiacimu.lulu.data.DigitalFurnitureStyle
import com.jiacimu.lulu.data.DigitalWorldItem
import com.jiacimu.lulu.data.DigitalWorldStore
import java.time.Instant
import com.jiacimu.lulu.games.SkyfallLedger
import java.util.UUID

@Composable
internal fun WorldEconomyShopDialog(onDismiss: () -> Unit, initialTab: Int = 0) {
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val rev by SkyfallLedger.revisions.collectAsState()
    var clock by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit){while(true){kotlinx.coroutines.delay(60_000);clock++}}
    val balance=remember(rev,clock){ledger.wallet("user","你")}
    val inventory=remember(rev){ledger.inventoryItems("user")}
    var tab by remember(initialTab){mutableIntStateOf(initialTab.coerceIn(0, 4))}
    var selectedFurniture by remember{mutableStateOf<DigitalFurnitureStyle?>(null)}
    val world by DigitalWorldStore.state.collectAsState()
    var selected by remember{mutableStateOf<DigitalWorldEconomy.Product?>(null)}
    var message by remember{mutableStateOf("")}
    val catalog=remember(tab){DigitalWorldEconomy.products.filter { p->when(tab){1->p.servings>0;2->p.slot.isNotBlank();3->p.servings==0&&p.slot.isBlank();4->false;else->true} }}
    AlertDialog(onDismissRequest=onDismiss,title={Text("生活商店")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    WorldCoinArt(Modifier.size(30.dp))
                    Column(Modifier.weight(1f)) { Text("我的数字币",fontSize=11.sp);Text("%,d".format(balance),fontSize=23.sp,fontWeight=androidx.compose.ui.text.font.FontWeight.Bold) }
                    Text("生活余额",fontSize=11.sp)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)){
                listOf("全部","饮食","服饰","纪念品","家具").forEachIndexed{i,label->FilterChip(tab==i,{tab=i},{Text(label)})}
            }
            if(message.isNotBlank())Text(message,fontSize=12.sp)
            LazyColumn(Modifier.heightIn(max=380.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                if (tab == 0 || tab == 4) {
                    items(DigitalFurnitureCatalog.styles, key = { "furniture-${it.id}" }) { style ->
                        val price = DigitalWorldEconomy.furniturePrice(style.kind)
                        val owned = world.items.count { it.ownerCharacterId == DigitalWorldStore.OWNER_HOME_ID && it.type == style.id }
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f)) {
                            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                FurnitureSticker(DigitalWorldItem("preview-${style.id}", DigitalWorldStore.OWNER_HOME_ID,
                                    style.id, style.displayName, style.displayName, "预览", Instant.EPOCH, Instant.EPOCH),
                                    style, preview = true)
                                Column(Modifier.weight(1f)) {
                                    Text(style.displayName)
                                    Text(DigitalFurnitureCatalog.kindLabel(style.kind), fontSize = 11.sp)
                                    if (owned > 0) Text("已拥有 $owned 件", fontSize = 11.sp)
                                }
                                TextButton(enabled = balance >= price, onClick = { selectedFurniture = style }) {
                                    Text(if (balance >= price) "$price 币" else "余额不足")
                                }
                            }
                        }
                    }
                }
                items(catalog,key={it.id}){product->
                    Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant.copy(alpha=.45f)){
                        Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)){
                            WorldItemArt(product)
                            Column(Modifier.weight(1f)){Text(product.name);Text(if(product.servings>0)"可享用 ${product.servings} 次" else if(product.slot.isNotBlank())"可穿戴" else "可布置家园",fontSize=11.sp);inventory[product.name]?.let{Text("已拥有 $it 件",fontSize=11.sp)}}
                            TextButton(enabled=balance>=product.price,onClick={selected=product}){Text(if(balance>=product.price) "${product.price} 币" else "余额不足")}
                        }
                    }
                }
            }
        }
    },confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
    selectedFurniture?.let { style ->
        val request = remember(style.id) { UUID.randomUUID().toString() }
        val price = DigitalWorldEconomy.furniturePrice(style.kind)
        AlertDialog(onDismissRequest = { selectedFurniture = null },
            title = { Text("购买${style.displayName}") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("支付 $price 数字币")
                Text("购买后余额 ${balance - price}", fontSize = 12.sp)
                Text("家具将直接送到我的家，可在家中自由布置。", fontSize = 12.sp)
            } },
            confirmButton = { TextButton(enabled = balance >= price, onClick = {
                runCatching { DigitalWorldStore.buyOwnerFurniture(style.id, request) }
                    .onSuccess { message = "已购买${style.displayName} · 已送到家"; selectedFurniture = null }
                    .onFailure { message = it.message.orEmpty() }
            }) { Text("确认购买") } },
            dismissButton = { TextButton(onClick = { selectedFurniture = null }) { Text("取消") } })
    }
    selected?.let{product->
        val request=remember(product.id){UUID.randomUUID().toString()}
        AlertDialog(onDismissRequest={selected=null},title={Text("购买${product.name}")},text={
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){WorldItemArt(product,edge=84.dp);Column(verticalArrangement=Arrangement.spacedBy(4.dp)){Text("支付 ${product.price} 数字币");Text("购买后余额 ${balance-product.price}",fontSize=12.sp);Text(if(product.slot.isNotBlank()) "服饰将自动进入衣柜，回家即可换装。" else "商品将进入随身背包。",fontSize=12.sp)}}
        },confirmButton={TextButton(enabled=balance>=product.price,onClick={runCatching{ledger.buy("user","你","user",product.name,product.price,request)}.onSuccess{message=if(product.slot.isNotBlank()) "已购买${product.name} · 已放入衣柜" else "已购买${product.name} · 已放入背包";selected=null}.onFailure{message=it.message.orEmpty();selected=null}}){Text("确认购买")}},dismissButton={TextButton(onClick={selected=null}){Text("取消")}})
    }
}
