package com.jiacimu.lulu

import com.jiacimu.lulu.games.SkyfallLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorldReceiptGiftArtTest {
    private val received = SkyfallLedger.WorldTransaction(
        "gift-1", "role:test", "user", "收到礼物 · 毛绒玩偶", 0, 1, "", "gift", -150, "毛绒玩偶",
    )

    @Test fun eachPhotoBelongsToItsExactCatalogueItem() {
        val expected = mapOf(
            "毛绒玩偶" to R.drawable.world_gift_photo_plush,
            "鲜花" to R.drawable.world_gift_photo_flowers,
            "纪念手账" to R.drawable.world_gift_photo_journal,
        )
        expected.forEach { (sku, resource) ->
            val art = worldGiftArtwork(received.copy(itemSku = sku)) as WorldGiftArtwork.Photo
            assertEquals(sku, art.product.name)
            assertEquals(resource, art.image)
        }
    }

    @Test fun unknownGiftsAndTransfersNeverBorrowAnotherPicture() {
        assertNull(worldGiftArtwork(received.copy(itemSku = "未知礼物", note = "毛绒玩偶")))
        assertNull(worldGiftArtwork(received.copy(kind = "transfer")))
        assertEquals(R.drawable.world_gift_photo_plush,
            (worldGiftArtwork(received.copy(itemSku = "", label = "毛绒玩偶")) as WorldGiftArtwork.Photo).image)
        assertEquals("tea",
            (worldGiftArtwork(received.copy(itemSku = "果茶")) as WorldGiftArtwork.Item).product.id)
        assertEquals("sofa_sage",
            (worldGiftArtwork(received.copy(itemSku = "鼠尾草沙发")) as WorldGiftArtwork.Furniture).style.id)
    }
}
