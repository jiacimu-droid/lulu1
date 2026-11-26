package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import com.jiacimu.lulu.games.LuluGames
import java.time.Duration
import java.time.Instant

internal object DigitalWorldActivityStateStore {
    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null

    private val ongoingActivityIds = setOf(
        "sit", "sit_on_bed", "lie_down", "rest", "nap", "sleep", "curl_up", "sit_at_desk",
        "sit_by_table", "sit_on_rug", "lie_on_rug", "hug_cushion", "cloud_sit", "cloud_rest",
        "reading_session", "reading_rest", "cafe_sit", "window_cafe", "courtyard_sit", "sit_arcade", "home_quiet_rest",
    ) + DigitalWorldEconomy.workIds

    @Synchronized
    fun initialize(context: Context) {
        val application = context.applicationContext
        appContext = application
        if (prefs == null) {
            prefs = application.getSharedPreferences("digital_activity_state_v1", Context.MODE_PRIVATE)
            LuluGames.initialize(application)
        }
        DigitalWorldExpansionStore.initialize(application)
        DigitalWorldEvolutionRuntime.initialize(application)
        RealityWorldWindowRuntime.initialize(application)
    }

    private fun availableBarista(now: Instant, context: Context? = appContext): DigitalWorldResident? {
        context ?: return null
        return DigitalWorldExpansionStore.residentsAt(DigitalWorldPublicPlaces.CAFE).firstOrNull { resident ->
            resident.isCafeBarista &&
                CompanionOnlineStore.residentIsAwake(context, ResidentCharacterBridge.characterId(resident.id), now)
        }
    }

    @Synchronized
    internal fun activeWorkContext(characterId: String): String {
        val activity = runCatching { JSONObject(prefs?.getString("activity:$characterId", "{}").orEmpty()) }.getOrNull()
            ?: return ""
        val job = DigitalWorldEconomy.job(activity.optString("activityId")) ?: return ""
        if (activity.optString("status") != "active" || DigitalWorldStore.locationOf(characterId) != job.place) return ""
        return "正在${job.name}，计划结束=${activity.optString("plannedEndAt")}；预计工资${job.pay}数字币尚未到账。提前离开会中断工作；可以继续聊天。"
    }

    internal fun cafeServiceContext(now: Instant): String =
        availableBarista(now)?.let { "店员${it.name}当前清醒在岗，可以点单" }
            ?: "当前无可接待的店员，仅自助台温水和饼干可领取"

    /**
     * Foreground owner actions have the same authoritative ledger and barista
     * requirement as role actions. No synthetic character or body is created.
     */
    @Synchronized
    fun applyOwnerCafe(context: Context, sceneCode: String, activityId: String, now: Instant, requestId: String): String {
        require(sceneCode == DigitalWorldPublicPlaces.CAFE) { "请先到浮光咖啡角" }
        val book = com.jiacimu.lulu.games.SkyfallLedger(context)
        return when (activityId) {
            "order_drink", "order_snack" -> {
                val sku = if(activityId=="order_drink") "温水" else "原味饼干"
                book.takeCafeSupply("user",sku,requestId)
                "从自助台免费领取了$sku，已放入随身物品。"
            }
            in DigitalCafeMenu.orderActionIds -> {
                val item = checkNotNull(DigitalCafeMenu.byOrder(activityId))
                val server = availableBarista(now,context) ?: error("咖啡角店员暂时无法接待；可使用自助台")
                book.buy("user","你","user",item.name,DigitalWorldEconomy.CAFE_PRICE,requestId)
                "店员${server.name}实际准备了${item.name}，支付 ${DigitalWorldEconomy.CAFE_PRICE} 数字币，已放入随身物品。"
            }
            in DigitalCafeMenu.consumeActionIds, "slow_drink", "have_snack" -> {
                val sku = DigitalCafeMenu.byConsume(activityId)?.name ?: if(activityId=="slow_drink") "温水" else "原味饼干"
                book.useFood("user",sku,finish=true)
                "已实际享用完$sku。"
            }
            else -> error("不是咖啡角的实际饮食活动")
        }
    }

    /** Minimal truthful living state for non-world chat: no furniture/tool catalog
     * or reality-news feed. Active rest/reading and elapsed time still carry over.
     */
    @Synchronized
    fun briefContextFor(characterId: String): String {
        val p = prefs ?: return ""
        settleTimedActivity(characterId, Instant.now())
        val current = runCatching {
            JSONObject(p.getString("activity:$characterId", "{}").orEmpty())
        }.getOrDefault(JSONObject())
        val appearance = runCatching {
            JSONObject(p.getString("appearance:$characterId", "{}").orEmpty())
        }.getOrDefault(JSONObject())
        return buildString {
            if (current.has("summary")) {
                val status = current.optString("status").ifBlank { "active" }
                append("当前生活活动(${status})：${current.optString("summary").take(230)}")
                if (status == "active") append("；计划结束=${current.optString("plannedEndAt")}")
                else append("；结果=${current.optString("outcome").take(150)}")
                appendLine()
            }
            if (appearance.has("updatedAt")) {
                appendLine("目前仪容：${appearance.optString("summary").take(100)}")
            }
        }.trim()
    }

    @Synchronized
    fun contextFor(characterId: String): String {
        val p = prefs ?: return ""
        val now = Instant.now()
        settleTimedActivity(characterId, now)
        // World growth is tied to persisted real-time slots, not to prompt/model call count.
        DigitalWorldEvolutionRuntime.maybeEvolve(characterId)
        val current = runCatching { JSONObject(p.getString("activity:$characterId", "{}").orEmpty()) }.getOrDefault(JSONObject())
        val appearance = runCatching { JSONObject(p.getString("appearance:$characterId", "{}").orEmpty()) }.getOrDefault(JSONObject())
        val character = MigratedDomainStores.characters.get(characterId)
        return buildString {
            appendLine("随身物品：温水 ${p.getInt("drink:$characterId", 0)} 杯；原味饼干 ${p.getInt("snack:$characterId", 0)} 份。")
            if (current.has("summary")) {
                val status = current.optString("status").ifBlank { "active" }
                when (status) {
                    "active" -> appendLine(
                        "当前活动：${current.optString("summary")}；开始时间=${current.optString("startedAt")}；计划自然结束=${current.optString("plannedEndAt")}。在程序结算前只能说活动正在进行，不能擅自增加已经休息/睡眠的时长。",
                    )
                    "cancelled" -> appendLine("最近中断：${current.optString("summary")}；${current.optString("outcome")}。")
                    "paused" -> appendLine(
                        "暂停中的活动：${current.optString("summary")}；开始=${current.optString("startedAt")}；暂停=${current.optString("pausedAt")}；原因=${current.optString("outcome")}。暂停不等于已经完成。",
                    )
                    else -> appendLine(
                        "最近完成：${current.optString("summary")}；开始=${current.optString("startedAt")}；结束=${current.optString("endedAt")}；结果=${current.optString("outcome").ifBlank { "活动已结束" }}。",
                    )
                }
            }
            if (appearance.has("updatedAt")) {
                appendLine("当前仪容状态：${appearance.optString("summary").ifBlank { "刚整理过自己的仪容" }}；更新时间=${appearance.optString("updatedAt")}。")
            }
            DigitalWorldStore.itemsAtLocation(characterId).filter {
                DigitalFurnitureCatalog.resolve(it).kind in setOf(DigitalFurnitureKind.TV, DigitalFurnitureKind.TABLE_LAMP, DigitalFurnitureKind.FLOOR_LAMP)
            }.forEach { appendLine("${it.name}开关：${if (p.getBoolean("power:${it.id}", false)) "开" else "关"}；电视尚未接入节目源。") }
            val cafeInventory = DigitalCafeMenu.offerings.mapNotNull { item ->
                (p.getInt(item.inventoryPrefix + characterId, 0) + (appContext?.let { com.jiacimu.lulu.games.SkyfallLedger(it).inventoryCount("role:$characterId", item.name) } ?: 0)).takeIf { it > 0 }?.let {
                    "${item.name} ${it} 份"
                }
            }
            if (cafeInventory.isNotEmpty()) appendLine("咖啡角随身物品：${cafeInventory.joinToString("；")}。")
            if (DigitalWorldStore.locationOf(characterId) == DigitalWorldPublicPlaces.CAFE) {
                val server = availableBarista(now)
                if (server != null) appendLine("店员${server.name}在岗，可点=${DigitalCafeMenu.names()}，每份 ${DigitalWorldEconomy.CAFE_PRICE} 数字币。")
                else appendLine("店员暂时无法接待，自助台仍有温水和饼干。")
                appendLine("点单只入库；实际喝完或吃完才结算身体。")
            }
            val expansionContext = DigitalWorldExpansionStore.contextFor()
            if (expansionContext.isNotBlank()) {
                appendLine()
                appendLine(expansionContext)
            }
            val driveContext = DigitalLifeDriveContext.promptSection(characterId, character.displayName)
            if (driveContext.isNotBlank()) {
                appendLine()
                appendLine(driveContext)
            }
            val realityContext = RealityWorldWindowRuntime.contextFor(characterId)
            if (realityContext.isNotBlank()) {
                appendLine()
                appendLine(realityContext)
            }
        }.trim()
    }

    @Synchronized
    fun apply(characterId: String, item: DigitalWorldItem?, activityId: String, summary: String, now: Instant, transactionId:String?=null): String {
        val p = checkNotNull(prefs) { "活动状态尚未初始化" }
        settleTimedActivity(characterId, now)
        // Validate/prepare the new action before replacing the ongoing activity.
        // A rejected food, media or location request did not interrupt real rest.
        // The existing body projection settles the previous activity at the
        // transition time only AFTER this replacement successfully commits.
        val prior=runCatching{JSONObject(p.getString("activity:$characterId","{}").orEmpty())}.getOrDefault(JSONObject())
        if(prior.optString("status")=="active" && prior.optString("activityId") in DigitalWorldEconomy.workIds) error("目前还在工作班次中；可继续聊天或离开地点中断，不能同时开始另一项生活活动")
        val editor = p.edit()
        val name = MigratedDomainStores.characters.get(characterId).displayName
        val economy = com.jiacimu.lulu.games.SkyfallLedger(checkNotNull(appContext))
        val wallet = "role:$characterId"
        val result = if (activityId.startsWith("reality_")) {
            RealityWorldWindowRuntime.executeActivity(characterId, activityId, now)
        } else when (activityId) {
            in DigitalWorldEconomy.workIds -> {
                val job=checkNotNull(DigitalWorldEconomy.job(activityId))
                require(DigitalWorldStore.locationOf(characterId)==job.place){"需先到${(DigitalWorldPublicPlaces.label(job.place) ?: job.place)}"}
                val day=now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                require(!economy.hasReceipt(wallet,"work-shift-$wallet-$day")&&!economy.hasReceipt(wallet,"community-$wallet-$day")){"今天的兼职报酬已经领取"}
                "${name}开始${job.name}，预计 ${job.minutes} 分钟后完成，可获得 ${job.pay} 数字币；目前尚未到账。"
            }
            in DigitalWorldEconomy.consumeActions -> {
                val product = DigitalWorldEconomy.productFor(activityId)
                economy.useFood(wallet, product.name, finish = true)
                "${name}实际享用完了随身的${product.name}。"
            }
            in DigitalWorldEconomy.shopActions -> {
                require(DigitalWorldStore.locationOf(characterId) == DigitalWorldPublicPlaces.SHOP) { "需到生活商店" }
                val product = DigitalWorldEconomy.productFor(activityId)
                val recipient = if (activityId.startsWith("shop_gift_")) "user" else wallet
                val receipt = economy.buy(wallet, name, recipient, product.name, product.price, transactionId)
                if (recipient == "user") WorldEconomyChatReceipt.deliverRoleToUser(checkNotNull(appContext), characterId, receipt)
                "${name}支付 ${product.price} 数字币购买${product.name}" +
                    if (recipient == "user") "，已送入主人家中的礼物物品栏。" else "，已放入本人随身物品。"
            }
            "watch_tv", "watch_tv_from_sofa", "change_channel" -> error("电视尚未接入节目源，不能记录观看了节目")
            "browse_games", "choose_arcade" -> "${name}查看了游戏馆的方块小岛、迷雾摸金及保留的经典游戏；尚未开始对局。"
            "check_scoreboard" -> {
                val records = LuluGames.store.state.value.records.filter { it.characterId == characterId }.takeLast(5)
                if (records.isEmpty()) "${name}查看了自己的游戏记录，目前还没有已完成的对局。"
                else "${name}查看了自己的游戏记录：" + records.joinToString("；") { "${it.title}，${it.score} 分，${it.createdAt}" }
            }
            "watch_game" -> error("没有可核验的现场游戏过程；可以去游戏馆开启真实的玩法")
            "play_table_game" -> error("请通过游戏馆的真实游戏开始对局")
            "read_at_desk", "quiet_read", "window_read", "reading_notes" -> error("阅读需要指定阅读 App 中的真实书目与正文")
            "order_drink", "order_snack" -> {
                require(DigitalWorldStore.locationOf(characterId) == DigitalWorldPublicPlaces.CAFE) { "需要先到咖啡角的自助供应台" }
                val drink = activityId == "order_drink"
                val key = "${if (drink) "drink" else "snack"}:$characterId"
                require(p.getInt(key, 0) < 100) { "随身同类物品已满" }
                editor.putInt(key, p.getInt(key, 0) + 1)
                "${name}从自助供应台领取了${if (drink) "一杯温水" else "一份原味饼干"}，放入随身物品。"
            }
            in DigitalCafeMenu.orderActionIds -> {
                require(DigitalWorldStore.locationOf(characterId) == DigitalWorldPublicPlaces.CAFE) { "需要先到浮光咖啡角点单" }
                val item = checkNotNull(DigitalCafeMenu.byOrder(activityId))
                val server = availableBarista(now)
                    ?: error("咖啡角店员暂时无法接待；可使用自助台")
                val price = DigitalWorldEconomy.CAFE_PRICE
                economy.buy(wallet, name, wallet, item.name, price, transactionId)
                "浮光咖啡角店员${server.name}实际为${name}准备了一份${item.name}；支付 $price 数字币，已入库，尚未食用。"
            }
            in DigitalCafeMenu.consumeActionIds -> {
                val item = checkNotNull(DigitalCafeMenu.byConsume(activityId))
                val key = item.inventoryPrefix + characterId
                val count = p.getInt(key, 0)
                if (count > 0) editor.putInt(key, count - 1)
                else economy.useFood(wallet, item.name, finish = true)
                "${name}${item.verb}了一份${item.name}。"
            }
            "slow_drink", "have_snack" -> {
                val drink = activityId == "slow_drink"
                val key = "${if (drink) "drink" else "snack"}:$characterId"
                val count = p.getInt(key, 0)
                require(count > 0) { "随身没有${if (drink) "饮品" else "食物"}，需要先领取" }
                editor.putInt(key, count - 1)
                "$name${if (drink) "喝完一杯随身温水" else "吃完一份随身原味饼干"}；还剩 ${count - 1} 份。"
            }
            "turn_on_tv", "toggle_lamp" -> {
                val target = requireNotNull(item) { "需要指定当前地点的物品" }
                val on = activityId == "turn_on_tv" || !p.getBoolean("power:${target.id}", false)
                editor.putBoolean("power:${target.id}", on)
                "$name${if (on) "打开" else "关闭"}了“${target.name}”${if (activityId == "turn_on_tv") "，目前没有接入节目" else ""}。"
            }
            "check_time" -> "${name}查看了当前时间：$now。"
            "water_plant", "tend_plant" -> {
                val target = requireNotNull(item)
                editor.putString("tended:${target.id}", now.toString())
                "${name}照料了“${target.name}”；照料时间已记录。"
            }
            "fix_appearance" -> {
                val target = requireNotNull(item) { "整理仪容需要当前地点存在可用的镜子" }
                require(DigitalFurnitureCatalog.resolve(target).kind == DigitalFurnitureKind.MIRROR) { "整理仪容需要站在真实存在的镜子前" }
                val appearanceSummary = summary.trim().ifBlank { "$name 对着“${target.name}”整理了头发和衣着。" }
                editor.putString(
                    "appearance:$characterId",
                    JSONObject().put("summary", appearanceSummary).put("mirrorItemId", target.id).put("updatedAt", now.toString()).toString(),
                )
                appearanceSummary
            }
            else -> summary
        }
        val ongoing = activityId in ongoingActivityIds
        val plannedEndAt = if (ongoing) now.plus(activityDuration(activityId)) else null
        editor.putString(
            "activity:$characterId",
            JSONObject()
                .put("activityId", activityId)
                .put("itemId", item?.id.orEmpty())
                .put("location", DigitalWorldStore.locationOf(characterId))
                .put("status", if (ongoing) "active" else "completed")
                .put("startedAt", now.toString())
                .put("plannedEndAt", plannedEndAt?.toString() ?: JSONObject.NULL)
                .put("pausedAt", JSONObject.NULL)
                .put("endedAt", if (ongoing) JSONObject.NULL else now.toString())
                .put("summary", result)
                .put("outcome", if (ongoing) "" else "动作已执行并保存结果")
                .toString(),
        )
        check(editor.commit()) { "活动状态保存失败" }
        // World activity is already committed: only now change simulated sensations.
        EmbodiedBodyRuntime.onWorldActivity(characterId, activityId, now, plannedEndAt)
        return result
    }

    /** Real reading keeps a live world activity tied to a specific existing shelf. */
    @Synchronized
    fun beginReading(characterId: String, shelf: DigitalWorldItem?, title: String,
        now: Instant = Instant.now()) {
        val location = DigitalWorldStore.locationOf(characterId)
        val place = when {
            shelf != null -> "家中的“${shelf.name}”旁"
            else -> "实际阅读场所"
        }
        apply(characterId, shelf, "reading_session",
            "正在${place}阅读《${title.take(90)}》，本段结果尚未提交", now)
    }

    @Synchronized
    fun ongoingActivity(characterId: String): Pair<String, String>? {
        settleTimedActivity(characterId, Instant.now())
        val activity = runCatching { JSONObject(prefs?.getString("activity:$characterId", "{}").orEmpty()) }.getOrNull() ?: return null
        if (activity.optString("location") != DigitalWorldStore.locationOf(characterId)) return null
        if (activity.optString("status").ifBlank { "active" } != "active") return null
        val id = activity.optString("activityId")
        if (id !in ongoingActivityIds) return null
        return activity.optString("itemId") to id
    }

    @Synchronized
    fun pauseActivity(characterId: String, reason: String = "活动暂时停下", now: Instant = Instant.now()) {
        val p = prefs ?: return
        settleTimedActivity(characterId, now)
        val activity = runCatching { JSONObject(p.getString("activity:$characterId", "{}").orEmpty()) }.getOrNull() ?: return
        if (activity.optString("status") != "active") return
        activity.put("status", "paused")
            .put("pausedAt", now.toString())
            .put("outcome", reason.take(300))
        if (p.edit().putString("activity:$characterId", activity.toString()).commit()) {
            EmbodiedBodyRuntime.onWorldActivityEnded(characterId, now)
        }
    }

    @Synchronized
    fun endActivity(characterId: String,now:Instant=Instant.now()) {
        finishActivity(characterId, now, "活动自然结束或角色转入下一项行动")
    }

    @Synchronized
    fun settleDueActivity(characterId:String,now:Instant) { settleTimedActivity(characterId,now) }

    private fun finishActivity(characterId: String, now: Instant, outcome: String) {
        val p = prefs ?: return
        val activity = runCatching { JSONObject(p.getString("activity:$characterId", "{}").orEmpty()) }.getOrNull() ?: return
        if (!activity.has("activityId") || activity.optString("status") in setOf("completed","cancelled")) return
        if(activity.optString("activityId") in DigitalWorldEconomy.workIds){
            activity.put("status","cancelled").put("endedAt",now.toString()).put("outcome","工作提前中断，未达到结算条件，未领取工资")
            check(p.edit().putString("activity:$characterId",activity.toString()).commit()){ "工作中断状态保存失败" }
            EmbodiedBodyRuntime.onWorldActivityEnded(characterId,now)
            return
        }
        activity.put("status", "completed")
            .put("endedAt", now.toString())
            .put("outcome", outcome.take(300))
        if (p.edit().putString("activity:$characterId", activity.toString()).commit()) {
            EmbodiedBodyRuntime.onWorldActivityEnded(characterId, now)
        }
    }

    private fun settleTimedActivity(characterId: String, now: Instant) {
        val p = prefs ?: return
        val activity = runCatching { JSONObject(p.getString("activity:$characterId", "{}").orEmpty()) }.getOrNull() ?: return
        if (activity.optString("status") != "active") return
        val planned = activity.optString("plannedEndAt")
            .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return
        if (planned.isAfter(now)) return
        val job=DigitalWorldEconomy.job(activity.optString("activityId"))
        if(job!=null){
            if(DigitalWorldStore.locationOf(characterId)!=job.place){
                finishActivity(characterId,now,"工作地点已改变")
                return
            }
            val started=runCatching{Instant.parse(activity.optString("startedAt"))}.getOrNull() ?: return
            val day=started.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val name=MigratedDomainStores.characters.get(characterId).displayName
            val wallet="role:$characterId";val receipt="work-shift-$wallet-$day"
            val economy=com.jiacimu.lulu.games.SkyfallLedger(checkNotNull(appContext))
            // The wage and idempotency key commit atomically in the same wallet.
            if(economy.hasReceipt(wallet,"community-$wallet-$day")){
                finishActivity(characterId,now,"今日工资已结算")
                return
            }
            economy.credit(wallet,name,job.pay,receipt,"${job.name}工资",planned.toEpochMilli())
            val result="${name}完成了${job.name}，工资 ${job.pay} 数字币已到账。"
            SharedExperienceTimeline.record(eventId=receipt,characterId=characterId,channel="数字世界",speaker=name,content=result,occurredAt=planned,triggerExtraction=false)
            activity.put("status","completed").put("endedAt",planned.toString()).put("outcome",result)
            check(p.edit().putString("activity:$characterId",activity.toString()).commit()){ "工资已到账，活动状态保存失败，可恢复" }
            EmbodiedBodyRuntime.onWorldActivityEnded(characterId,planned)
            return
        }
        activity.put("status", "completed")
            .put("endedAt", planned.toString())
            .put("outcome", "达到该活动的程序时长后自然结束；结束时间由世界状态结算，不由模型猜测")
        if (p.edit().putString("activity:$characterId", activity.toString()).commit()) {
            EmbodiedBodyRuntime.onWorldActivityEnded(characterId, planned)
        }
    }

    private fun activityDuration(activityId: String): Duration = when (activityId) {
        in DigitalWorldEconomy.workIds -> Duration.ofMinutes(checkNotNull(DigitalWorldEconomy.job(activityId)).minutes)
        "sleep" -> Duration.ofHours(2)
        "nap" -> Duration.ofMinutes(45)
        "rest", "cloud_rest", "reading_rest", "home_quiet_rest", "lie_down", "lie_on_rug", "curl_up" -> Duration.ofMinutes(30)
        else -> Duration.ofMinutes(20)
    }

    @Synchronized
    fun clearCharacter(characterId: String) {
        prefs?.edit()
            ?.remove("activity:$characterId")
            ?.remove("appearance:$characterId")
            ?.remove("drink:$characterId")
            ?.remove("snack:$characterId")
            ?.apply()
    }
}
