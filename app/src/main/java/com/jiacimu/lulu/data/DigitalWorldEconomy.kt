package com.jiacimu.lulu.data

/** All prices are program-owned; model prose cannot choose a price or mint money. */
internal object DigitalWorldEconomy {
    const val CURRENCY = "数字币"
    const val OWNER_START = 2000L
    const val ROLE_START = 400L
    const val RESIDENT_START = 300L
    const val OWNER_DAILY = 300L
    const val OWNER_WEEKLY = 1500L
    const val OWNER_QUICK_WORK_MS = 15_000L
    const val FOCUS_REWARD = 200L
    const val FOCUS_REWARD_SECONDS = 30 * 60
    const val LEGACY_START = 1500L
    const val CAFE_PRICE = 24L
    const val DUEL_REWARD=150L
    data class Work(val id:String,val place:String,val name:String,val minutes:Long,val pay:Long)
    val jobs=listOf(Work("community_work",DigitalWorldPublicPlaces.COURTYARD,"庭院整理",30,120),Work("shop_shift",DigitalWorldPublicPlaces.SHOP,"商店理货",30,150),Work("arcade_shift",DigitalWorldPublicPlaces.GAME_HALL,"游戏馆维护",40,180))
    val workIds=jobs.map{it.id}.toSet()
    fun job(id:String)=jobs.firstOrNull{it.id==id}
    fun workOptions(place:String)=jobs.filter{it.place==place}.map{it.id to "${it.name}（${it.minutes}分钟，完成后${it.pay}数字币）"}
    fun starter(id:String):Long = when {
        id=="user" -> OWNER_START
        id.startsWith("role:resident:") -> RESIDENT_START
        else -> ROLE_START
    }
    data class Product(val id: String, val name: String, val price: Long, val slot: String = "", val servings: Int = 0, val tint: Long = 0xFFD6A57EL)
    val products = listOf(
        Product("tea", "果茶", 20, servings = 4, tint = 0xFFF5AD73), Product("cake", "小蛋糕", 35, servings = 3, tint = 0xFFF1B2C2),
        Product("milk_tea", "珍珠奶茶", 25, servings = 5, tint = 0xFFC99870), Product("coffee", "拿铁", 28, servings = 4, tint = 0xFFAE7957),
        Product("bread", "可颂", 18, servings = 3, tint = 0xFFD9974F),
        Product("bento", "便当", 30, servings = 4, tint = 0xFFD6A57E),
        Product("rice_ball", "饭团", 16, servings = 3, tint = 0xFFF1E6D6),
        Product("milk", "牛奶", 12, servings = 4, tint = 0xFFF1E9DA),
        Product("flower", "鲜花", 65), Product("book", "纪念手账", 90),
        Product("bag", "帆布包", 180, "bag", tint = 0xFFE9D7B4), Product("handbag", "精致手提包", 480, "bag", tint = 0xFF98694F),
        Product("scarf", "围巾", 220, "neck", tint = 0xFFBD7888), Product("plush", "毛绒玩偶", 150),
        Product("coat","栗色短外套",260,"top",tint=0xFFB28777), Product("slippers","软绒家居鞋",75,"shoes",tint=0xFFD5A5AE),
        Product("shirt", "奶油衬衫", 150, "top", tint = 0xFFEFE4CE), Product("sweater", "鼠尾草针织衫", 220, "top", tint = 0xFF91AF91),
        Product("hoodie", "雾蓝连帽衫", 240, "top", tint = 0xFF8CAAC7), Product("skirt", "樱花百褶裙", 210, "bottom", tint = 0xFFD891A7),
        Product("pants", "深蓝长裤", 160, "bottom", tint = 0xFF536883), Product("dress", "奶油碎花连衣裙", 340, "dress", tint = 0xFFEFC8AE),
        Product("shoes", "小白鞋", 120, "shoes", tint = 0xFFF5EDE2), Product("boots", "焦糖短靴", 200, "shoes", tint = 0xFF9B6954),
        Product("hat", "杏色贝雷帽", 145, "hat", tint = 0xFFCEAB83), Product("bow", "樱粉蝴蝶结", 70, "hair", tint = 0xFFE28FA7),
        Product("clip", "星星发夹", 55, "hair", tint = 0xFFF4D274), Product("glasses", "圆框眼镜", 110, "glasses", tint = 0xFF79584D),
    )
    val shopOptions = products.flatMap {
        listOf("shop_buy_${it.id}" to "购买${it.name}（${it.price}数字币）",
            "shop_gift_${it.id}" to "送给主人${it.name}（${it.price}数字币）")
    }
    val shopActions = shopOptions.map { it.first }.toSet()
    val consumeOptions = products.filter { it.servings > 0 }.map {
        "shop_consume_${it.id}" to "食用随身${it.name}（需要已购买）"
    }
    val consumeActions = consumeOptions.map { it.first }.toSet()
    // Venue-only goods use the same inventory and portion/held-item rendering,
    // but are not silently added to the retail shop's product list.
    val cafeGoods = listOf(
        Product("hot_coffee","热咖啡",CAFE_PRICE,servings=4,tint=0xFFAE7957),
        Product("flower_tea","花茶",CAFE_PRICE,servings=4,tint=0xFFE3AF93),
        Product("cocoa","热可可",CAFE_PRICE,servings=4,tint=0xFF98694F),
        Product("sandwich","三明治",CAFE_PRICE,servings=3,tint=0xFFD9BD86),
        Product("water","温水",0,servings=4,tint=0xFFBDD7DB),
        Product("biscuit","原味饼干",0,servings=3,tint=0xFFD6A57E),
    )
    val freeCafeSupplies = cafeGoods.filter { it.price == 0L }.map { it.name }.toSet()
    fun byName(name: String): Product? = products.firstOrNull { it.name == name } ?: cafeGoods.firstOrNull { it.name == name }
    val wearables = products.filter { it.slot.isNotBlank() }
    fun productFor(action: String): Product = products.first { it.id == action.removePrefix("shop_buy_").removePrefix("shop_gift_").removePrefix("shop_consume_") }

    fun furniturePrice(kind: DigitalFurnitureKind): Long = when (kind) {
        DigitalFurnitureKind.BED, DigitalFurnitureKind.SOFA, DigitalFurnitureKind.TV -> 600
        DigitalFurnitureKind.CABINET, DigitalFurnitureKind.DESK, DigitalFurnitureKind.SHELF -> 320
        DigitalFurnitureKind.TABLE, DigitalFurnitureKind.COFFEE_TABLE, DigitalFurnitureKind.CHAIR -> 180
        DigitalFurnitureKind.RUG, DigitalFurnitureKind.FLOOR_LAMP, DigitalFurnitureKind.NIGHTSTAND -> 130
        else -> 65
    }
}
