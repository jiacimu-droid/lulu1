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
    AlertDialog(onDismissRequest = onDismiss, title = { Text("生活商店 · $balance 世界币") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("随身物品：" + inventory.ifBlank { "暂无" })
                if (message.isNotBlank()) Text(message)
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(DigitalWorldEconomy.products, key = { it.id }) { product ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(product.name + " · " + product.price)
                            TextButton(enabled = balance >= product.price, onClick = {
                                runCatching { ledger.buy("user", "你", "user", product.name, product.price) }
                                    .onSuccess { message = "已购买" + product.name }
                                    .onFailure { message = it.message.orEmpty() }
                                balance = ledger.wallet("user", "你")
                                inventory = ledger.inventorySummary("user")
                            }) { Text("购买") }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}
