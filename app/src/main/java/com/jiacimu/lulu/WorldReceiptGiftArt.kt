package com.jiacimu.lulu

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.DigitalFurnitureCatalog
import com.jiacimu.lulu.data.DigitalFurnitureStyle
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.data.DigitalWorldItem
import com.jiacimu.lulu.games.SkyfallLedger
import java.time.Instant

internal sealed interface WorldGiftArtwork {
    data class Photo(val product: DigitalWorldEconomy.Product, val image: Int) : WorldGiftArtwork
    data class Item(val product: DigitalWorldEconomy.Product) : WorldGiftArtwork
    data class Furniture(val style: DigitalFurnitureStyle) : WorldGiftArtwork
}

// Only resolve from the actual receipt's catalogue SKU, never from free-text notes.
// Chat cards store a plain SKU as label in earlier versions; wallet labels can be decorated.
internal fun worldGiftArtwork(row: SkyfallLedger.WorldTransaction): WorldGiftArtwork? {
    if (row.kind != "gift") return null
    val sku = row.itemSku.ifBlank { row.label }.trim()
    val product = DigitalWorldEconomy.byName(sku)
    if (product != null) {
        return when (product.id) {
            "plush" -> WorldGiftArtwork.Photo(product, R.drawable.world_gift_photo_plush)
            "flower" -> WorldGiftArtwork.Photo(product, R.drawable.world_gift_photo_flowers)
            "book" -> WorldGiftArtwork.Photo(product, R.drawable.world_gift_photo_journal)
            "bento", "rice_ball", "milk" -> null // no item-specific art in the current renderer
            else -> WorldGiftArtwork.Item(product)
        }
    }
    return DigitalFurnitureCatalog.styles.singleOrNull { it.displayName == sku }?.let { WorldGiftArtwork.Furniture(it) }
}

@Composable
internal fun WorldReceiptGiftArt(art: WorldGiftArtwork, edge: Dp, describe: Boolean = false) {
    when (art) {
        is WorldGiftArtwork.Photo -> Image(
            painter = painterResource(art.image),
            contentDescription = if (describe) "${art.product.name}的物品示意图" else null,
            modifier = Modifier.size(edge).clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Fit,
        )
        is WorldGiftArtwork.Item -> WorldItemArt(
            art.product,
            modifier = if (describe) Modifier.semantics { contentDescription = "${art.product.name}的家园物品图" } else Modifier,
            edge = edge,
        )
        is WorldGiftArtwork.Furniture -> Box(
            modifier = Modifier.size(edge).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                .then(if (describe) Modifier.semantics { contentDescription = "${art.style.displayName}的家园物品图" } else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            val style = art.style
            FurnitureSticker(
                DigitalWorldItem("receipt-preview", "", style.id, style.displayName, style.displayName, "",
                    Instant.EPOCH, Instant.EPOCH),
                style,
                modifier = Modifier.size(edge - 8.dp),
                preview = true,
            )
        }
    }
}
