package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.games.SkyfallLedger

@Composable
internal fun WorldEconomyShopDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { SkyfallLedger(context) }
    var balance by remember { mutableStateOf(ledger.wallet("user", "你")) }
    var inventory by remember { mutableStateOf(ledger.inventorySummary("user")) }
    var message by remember { mutableStateOf("") }
    var receipts by remember { mutableStateOf(ledger.transactionSummary("user")) }
    var history by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("生活商店 · $balance 世界币") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("我的家 · 物品：" + inventory.ifBlank { "暂无" })
                Text("完成单人快艇骰子或记忆配对，每种每日首次奖励50；多人胜者奖励150。", style = MaterialTheme.typography.bodySmall)
                if (message.isNotBlank()) Text(message)
                TextButton(onClick = { history = !history; receipts = ledger.transactionSummary("user") }) { Text(if (history) "返回商品" else "收支明细") }
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    if (history) {
                        if (receipts.isEmpty()) item { Text("暂无收支记录") }
                        items(receipts) { Text(it, modifier = Modifier.padding(vertical = 6.dp)) }
                    } else items(DigitalWorldEconomy.products, key = { it.id }) { product ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(product.name + " · " + product.price)
                            TextButton(enabled = balance >= product.price, onClick = {
                                runCatching { ledger.buy("user", "你", "user", product.name, product.price) }
                                    .onSuccess { message = "已购买" + product.name }
                                    .onFailure { message = it.message.orEmpty() }
                                balance = ledger.wallet("user", "你")
                                inventory = ledger.inventorySummary("user")
                            }) { Text("购买") }
                            if (product.servings > 0 && ledger.inventoryCount("user", product.name) > 0) {
                                TextButton(onClick = {
                                    runCatching { ledger.useFood("user", product.name, finish = true) }
                                        .onSuccess { message = "已享用" + product.name }
                                        .onFailure { message = it.message.orEmpty() }
                                    inventory = ledger.inventorySummary("user")
                                }) { Text("享用") }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}
