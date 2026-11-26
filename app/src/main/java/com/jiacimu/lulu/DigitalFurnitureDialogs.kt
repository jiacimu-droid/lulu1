package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.jiacimu.lulu.data.DigitalFurnitureCatalog
import com.jiacimu.lulu.data.DigitalWorldItem

/** Compatibility entry point; furniture shopping now shares the unified shop. */
@Composable
internal fun StyledFurnitureCatalogDialog(onDismiss: () -> Unit) {
    WorldEconomyShopDialog(onDismiss = onDismiss, initialTab = 4)
}

@Composable
internal fun DigitalFurnitureDetailDialog(
    item: DigitalWorldItem,
    onDismiss: () -> Unit,
) {
    val style = DigitalFurnitureCatalog.resolve(item)
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFFFEFEFD),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, Color(0xFF2B2A28)),
            shadowElevation = 9.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(width = 76.dp, height = 64.dp), contentAlignment = Alignment.Center) {
                        FurnitureSticker(item, style, preview = true)
                    }
                    Spacer(Modifier.width(11.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(item.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF262421))
                        Text(
                            DigitalFurnitureCatalog.kindLabel(style.kind),
                            fontSize = 9.5.sp,
                            color = Color(0xFF807C76),
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Outlined.Close, "关闭", tint = Color(0xFF4B4945))
                    }
                }
                HorizontalDivider(color = Color(0xFFE8E5DF), thickness = .7.dp)
                if (item.appearance.isNotBlank()) {
                    Text(item.appearance, color = Color(0xFF3B3935), fontSize = 13.sp, lineHeight = 20.sp)
                }
                Surface(
                    color = Color(0xFFF4F2EE),
                    shape = RoundedCornerShape(11.dp),
                    border = BorderStroke(.7.dp, Color(0xFFE1DED7)),
                ) {
                    Text(
                        "摆放位置 · ${item.position}",
                        color = Color(0xFF716D67),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}
