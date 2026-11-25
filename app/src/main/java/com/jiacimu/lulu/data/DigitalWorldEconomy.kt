package com.jiacimu.lulu.data

/** All prices are program-owned; model prose cannot choose a price or mint money. */
internal object DigitalWorldEconomy {
    const val CAFE_PRICE = 24L
    data class Product(val id: String, val name: String, val price: Long)
    val products = listOf(
        Product("tea", "果茶", 20), Product("cake", "小蛋糕", 35),
        Product("flower", "鲜花", 65), Product("book", "纪念手账", 90),
        Product("bag", "帆布包", 180), Product("handbag", "精致手提包", 480),
        Product("scarf", "围巾", 220), Product("plush", "毛绒玩偶", 150),
    )
    val shopOptions = products.flatMap {
        listOf("shop_buy_${it.id}" to "购买${it.name}（${it.price}世界币）",
            "shop_gift_${it.id}" to "送给主人${it.name}（${it.price}世界币）")
    }
    val shopActions = shopOptions.map { it.first }.toSet()
    val consumeOptions = products.filter { it.id in setOf("tea", "cake") }.map {
        "shop_consume_${it.id}" to "食用随身${it.name}（需要已购买）"
    }
    val consumeActions = consumeOptions.map { it.first }.toSet()
    fun productFor(action: String): Product = products.first { it.id == action.removePrefix("shop_buy_").removePrefix("shop_gift_").removePrefix("shop_consume_") }

    fun furniturePrice(kind: DigitalFurnitureKind): Long = when (kind) {
        DigitalFurnitureKind.BED, DigitalFurnitureKind.SOFA, DigitalFurnitureKind.TV -> 600
        DigitalFurnitureKind.CABINET, DigitalFurnitureKind.DESK, DigitalFurnitureKind.SHELF -> 320
        DigitalFurnitureKind.TABLE, DigitalFurnitureKind.COFFEE_TABLE, DigitalFurnitureKind.CHAIR -> 180
        DigitalFurnitureKind.RUG, DigitalFurnitureKind.FLOOR_LAMP, DigitalFurnitureKind.NIGHTSTAND -> 130
        else -> 65
    }
}
