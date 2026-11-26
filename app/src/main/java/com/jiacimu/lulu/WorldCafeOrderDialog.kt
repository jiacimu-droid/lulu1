package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.DigitalCafeMenu
import com.jiacimu.lulu.data.DigitalCafeOffering
import com.jiacimu.lulu.data.DigitalWorldActivityStateStore
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.games.SkyfallLedger
import java.time.Instant
import java.util.UUID

/** A real menu, never a fake completed activity. The same wallet and bag are used everywhere. */
@Composable
internal fun WorldCafeOrderDialog(sceneCode:String,onDismiss:()->Unit,onOrder:(String,String)->Unit) {
    val context=LocalContext.current
    val ledger=remember(context){SkyfallLedger(context)}
    val rev by SkyfallLedger.revisions.collectAsState()
    val balance=remember(rev){ledger.wallet("user","你")}
    val inventory=remember(rev){ledger.inventoryItems("user")}
    var selected by remember { mutableStateOf<DigitalCafeOffering?>(null) }
    var feedback by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest=onDismiss,title={Text("浮光咖啡角 · $balance 数字币")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("饮品与点心 · 每份 ${DigitalWorldEconomy.CAFE_PRICE} 数字币",fontSize=12.sp)
            if(feedback.isNotBlank()) Text(feedback,fontSize=12.sp)
            LazyColumn(Modifier.heightIn(max=320.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                items(DigitalCafeMenu.offerings,key={it.id}){item->
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        DigitalWorldEconomy.byName(item.name)?.let{WorldItemArt(it,edge=48.dp)}
                        Column(Modifier.weight(1f)){Text(item.name);Text("随身 ${inventory[item.name]?:0} 份",fontSize=11.sp)}
                        TextButton(enabled=balance>=DigitalWorldEconomy.CAFE_PRICE,onClick={selected=item}){Text("点单")}
                    }
                }
            }
            Text("点单后可在随身物品慢慢享用。店员不在岗时，自助台仍可领取温水与饼干。",fontSize=11.sp)
        }
    },confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
    selected?.let{item->
        val request=remember(item.id){UUID.randomUUID().toString()}
        AlertDialog(onDismissRequest={selected=null},title={Text("点一份${item.name}")},
            text={Text("支付 ${DigitalWorldEconomy.CAFE_PRICE} 数字币。")},
            confirmButton={TextButton(enabled=balance>=DigitalWorldEconomy.CAFE_PRICE,onClick={
                runCatching{DigitalWorldActivityStateStore.applyOwnerCafe(context,sceneCode,item.orderActivity,Instant.now(),request)}
                    .onSuccess{feedback=it;selected=null;runCatching{onOrder(item.orderActivity,it)}}
                    .onFailure{feedback=it.message.orEmpty();selected=null}
            }){Text("确认")}},dismissButton={TextButton(onClick={selected=null}){Text("取消")}})
    }
}
