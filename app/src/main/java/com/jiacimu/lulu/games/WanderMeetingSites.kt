package com.jiacimu.lulu.games

/** Only labelled, physically paired destinations in Wander's shipped meetup manifest. */
internal object WanderMeetingSites {
    private val names = mapOf(
        "river" to "河畔步道",
        "street" to "老街的暖灯下",
        "newstreet" to "长街灯下",
        "metro" to "地铁西口外",
        "teahouse" to "西边茶间",
        "entry" to "旧鸟居前",
    )

    // Only for reading cards created before the 3D location catalogue.
    // Never reinterpret a different 2D home or public venue as a nearby 3D site.
    private val savedAliases = mapOf(
        "世界入口" to "entry",
        "旧鸟居" to "entry",
        "老街暖灯下" to "street",
        "地铁西口" to "metro",
    )

    fun invitationOptions(): List<String> = names.values.toList()

    fun nameForArrival(site: String): String? = names[site]

    fun siteForSavedCard(location: String): String? {
        val name = location.trim()
        return names.entries.firstOrNull { it.value == name }?.key ?: savedAliases[name]
    }
}
