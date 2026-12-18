package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

enum class MeetingReality { DIGITAL_WORLD, REALISTIC_SIMULATION }

data class DigitalWorldItem(
    val id: String,
    val ownerCharacterId: String,
    val type: String,
    val name: String,
    val appearance: String,
    val position: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class DigitalHome(
    val characterId: String,
    val name: String,
    val createdAt: Instant,
)

data class DigitalWorldEvent(
    val id: String,
    val characterId: String,
    val kind: String,
    val summary: String,
    val occurredAt: Instant,
)

enum class MeetingSegmentType { ACTION, DIALOGUE }

data class MeetingSegment(
    val type: MeetingSegmentType,
    val text: String,
    val speechText: String = "",
)

data class MeetingTurn(
    val id: String,
    val speakerId: String?,
    val speakerName: String,
    val sceneText: String,
    val dialogue: String,
    val occurredAt: Instant,
    val segments: List<MeetingSegment> = emptyList(),
    val exchangeId: String? = null,
)

data class MeetingSession(
    val id: String,
    val participantIds: List<String>,
    val reality: MeetingReality,
    val location: String,
    val startedAt: Instant,
    val initiatedByCharacterId: String? = null,
    val invitationText: String = "",
    val endedAt: Instant? = null,
    val turns: List<MeetingTurn> = emptyList(),
    /** Actual immutable venue identity, captured by the world executor; legacy saves have none. */
    val locationCode: String = "",
)

data class DigitalWorldState(
    val homes: Map<String, DigitalHome> = emptyMap(),
    val items: List<DigitalWorldItem> = emptyList(),
    val characterLocations: Map<String, String> = emptyMap(),
    val events: List<DigitalWorldEvent> = emptyList(),
    val meetings: List<MeetingSession> = emptyList(),
)

data class DigitalWorldActionResult(val success: Boolean, val summary: String, val evidenceId: String = "")

/**
 * Authoritative state for the persistent digital world. Model prose never mutates this state:
 * every home, object, movement and visit must pass through one of the validated actions below.
 */
object DigitalWorldStore {
    const val ARRIVAL = "shared:arrival"
    const val CLOUD_MEADOW = "shared:cloud_meadow"
    private const val PREFS_NAME = "lulu_digital_world"
    private const val KEY_STATE = "world_v1"
    private const val MAX_HOME_ITEMS = 80
    private const val STARTER_SHELF_MARKER = "starter_shelf_provisioned_v1:"

    private val mutable = MutableStateFlow(DigitalWorldState())
    val state: StateFlow<DigitalWorldState> = mutable.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null
    private val lock = Any()
    private lateinit var economy: com.jiacimu.lulu.games.SkyfallLedger

    /** Read the original committed owner-directed purchase, not a replay's tool timestamp. */
    internal fun commitmentGiftReceipt(role: String, key: String): com.jiacimu.lulu.games.SkyfallLedger.WorldTransaction? {
        if (!::economy.isInitialized || !key.startsWith("purchase-role:$role-")) return null
        return economy.receiptCard(key, "role:$role", "user")?.takeIf {
            it.kind == "gift" && it.amount < 0 && it.itemSku.isNotBlank() && it.at > 0
        }
    }

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutable.value = decode(prefs?.getString(KEY_STATE, null))
        economy = com.jiacimu.lulu.games.SkyfallLedger(context)
        synchronized(lock) { ensureOwnerHomeLocked(); recoverFurnitureLocked() }
        economy.wallet("user","你")
        DigitalWorldLifeEventStore.initialize(context.applicationContext)
        DigitalWorldActivityStateStore.initialize(context.applicationContext)
        WorldLifeEpisodeStore.initialize(context.applicationContext)
        DigitalWorldResidentEpisodeStore.initialize(context.applicationContext)
    }

    const val OWNER_HOME_ID = "__world_owner__"
    const val OWNER_HOME_CODE = "home:__world_owner__"
    private fun ensureOwnerHomeLocked() {
        if (mutable.value.homes.containsKey(OWNER_HOME_ID)) { ensureStarterStorageLocked(OWNER_HOME_ID,Instant.now());return }
        val home = DigitalHome(OWNER_HOME_ID, "我的家", Instant.now())
        val prior = mutable.value
        mutable.value = prior.copy(homes = prior.homes + (OWNER_HOME_ID to home))
        try { persistLocked(synchronous = true) } catch (e: Exception) { mutable.value = prior; throw e }
        ensureStarterStorageLocked(OWNER_HOME_ID,home.createdAt)
    }

    private fun ensureStarterStorageLocked(id:String,now:Instant) {
        val p=prefs ?: return
        val key="starter_storage_v2:$id"
        if(p.getBoolean(key,false))return
        val prior=mutable.value
        val items=prior.items.filter{it.ownerCharacterId==id}
        val desired=listOf("cabinet_tall" to "原木高柜衣橱","cabinet_wood" to "木质收纳柜")
        val add=desired.filterNot{(type,_)->items.any{DigitalFurnitureCatalog.resolve(it).id==type}}.take((MAX_HOME_ITEMS-items.size).coerceAtLeast(0)).map{(type,name)->
            DigitalWorldItem("starter-$type-$id",id,type,name,name,"待布置",now,now)
        }
        if(add.isNotEmpty()){
            mutable.value=prior.copy(items=prior.items+add)
            try{persistLocked(synchronous=true)}catch(e:Exception){mutable.value=prior;throw e}
        }
        check(p.edit().putBoolean(key,true).commit()){ "基础收纳标记保存失败" }
    }

    fun arrangeOwnerFurniture(itemId: String, position: String) = synchronized(lock) {
        val place = position.trim().take(120)
        require(place.isNotBlank()) { "摆放位置不能为空" }
        require(mutable.value.items.any { it.id == itemId && it.ownerCharacterId == OWNER_HOME_ID }) { "这不是主人家中的物品" }
        val prior = mutable.value
        mutable.value = prior.copy(items = prior.items.map {
            if (it.id == itemId) it.copy(position = place, updatedAt = Instant.now()) else it
        })
        try { persistLocked(synchronous = true) } catch (e: Exception) { mutable.value = prior; throw e }
    }

    fun setOwnerFurnitureStored(itemId:String,stored:Boolean) = synchronized(lock) {
        val item=mutable.value.items.firstOrNull{it.id==itemId && it.ownerCharacterId==OWNER_HOME_ID} ?: error("不是主人拥有的家具")
        val position=if(stored) "stored:"+item.position.removePrefix("stored:") else item.position.removePrefix("stored:")
        arrangeOwnerFurniture(itemId,position.take(120))
    }
    fun giftFurnitureToCharacter(characterId:String,styleId:String,requestId:String):String = synchronized(lock) {
        require(DigitalLifeProfileStore.isEnabled(characterId)) { "对方还没有数字家园" }
        require(requestId.isNotBlank() && requestId.length<=160)
        val style=DigitalFurnitureCatalog.styles.firstOrNull{it.id==styleId} ?: error("家具不存在")
        ensureHome(characterId,MigratedDomainStores.characters.get(characterId).displayName);recoverFurnitureLocked()
        val id=UUID.nameUUIDFromBytes("user-furniture:$characterId:$requestId".toByteArray(Charsets.UTF_8)).toString()
        val key="furniture-$id"
        economy.receiptCard(key,"user","role:$characterId")?.let { require(it.label==style.displayName);return@synchronized key }
        require(itemsAtHome(characterId).size<MAX_HOME_ITEMS) { "对方家园已满" }
        economy.reserveFurniture("user","你",DigitalWorldEconomy.furniturePrice(style.kind),JSONObject().put("id",id).put("owner",characterId).put("recipientWallet","role:$characterId").put("type",style.id).put("name",style.displayName).put("appearance",style.displayName).put("position","待布置").put("at",Instant.now().toString()))
        recoverFurnitureLocked();key
    }

    fun buyOwnerFurniture(styleId: String, requestId: String): String = synchronized(lock) {
        val style = DigitalFurnitureCatalog.styles.firstOrNull { it.id == styleId } ?: error("没有这件家具")
        ensureOwnerHomeLocked(); recoverFurnitureLocked()
        val id = UUID.nameUUIDFromBytes("owner-buy:$requestId".toByteArray(Charsets.UTF_8)).toString()
        mutable.value.items.firstOrNull { it.id==id && it.ownerCharacterId==OWNER_HOME_ID }?.let { require(it.type==style.id || it.name==style.displayName) { "交易编号已用于其他家具" };return@synchronized id }
        require(itemsAtHome(OWNER_HOME_ID).size < MAX_HOME_ITEMS) { "家中家具已满" }
        economy.reserveFurniture("user", "你", DigitalWorldEconomy.furniturePrice(style.kind),
            JSONObject().put("id", id).put("owner", OWNER_HOME_ID).put("recipientWallet", "user")
                .put("type", style.id).put("name", style.displayName)
                .put("appearance", style.displayName).put("position", "待布置").put("at", Instant.now().toString()))
        recoverFurnitureLocked()
        id
    }

    fun giftFurnitureToOwner(characterId: String, styleId: String, now: Instant, requestId: String): String = synchronized(lock) {
        require(DigitalLifeProfileStore.isEnabled(characterId)) { "只有数字生命可以购买家具礼物" }
        require(requestId.isNotBlank() && requestId.length <= 160) { "请提供唯一交易编号" }
        val style = DigitalFurnitureCatalog.styles.firstOrNull { it.id == styleId } ?: error("家具目录没有这个商品")
        ensureOwnerHomeLocked()
        recoverFurnitureLocked()
        val id = UUID.nameUUIDFromBytes("owner-furniture:$characterId:$requestId".toByteArray(Charsets.UTF_8)).toString()
        val key = "furniture-$id"
        economy.receiptCard(key, "role:$characterId", "user")?.let {
            require(it.label == style.displayName) { "此编号已用于另一件礼物" }
            return@synchronized key
        }
        require(itemsAtHome(OWNER_HOME_ID).size < MAX_HOME_ITEMS) { "主人家中已没有家具空位" }
        val name = MigratedDomainStores.characters.get(characterId).displayName
        economy.reserveFurniture("role:$characterId", name, DigitalWorldEconomy.furniturePrice(style.kind),
            JSONObject().put("id", id).put("owner", OWNER_HOME_ID).put("recipientWallet", "user")
                .put("type", style.id).put("name", style.displayName)
                .put("appearance", style.displayName).put("position", "待主人布置").put("at", now.toString()))
        recoverFurnitureLocked()
        key
    }

    private fun recoverFurnitureLocked() {
        for (raw in economy.pendingFurniture()) {
            val id = raw.getString("id")
            val owner = raw.getString("owner")
            if (mutable.value.items.none { it.id == id }) {
                val at = Instant.parse(raw.getString("at"))
                val item = DigitalWorldItem(id, owner, raw.getString("type"), raw.getString("name"),
                    raw.getString("appearance"), raw.getString("position"), at, at)
                val previous = mutable.value
                mutable.value = previous.copy(items = previous.items + item)
                try { persistLocked(synchronous = true) } catch (e: Exception) { mutable.value = previous; throw e }
            }
            economy.acknowledgeFurniture(id)
        }
    }

    fun homeLocation(characterId: String): String =
        if (characterId.startsWith("resident:")) "resident-home:${characterId.removePrefix("resident:")}"
        else "home:$characterId"

    fun ensureHome(characterId: String, displayName: String, now: Instant = Instant.now()): DigitalHome {
        require(DigitalLifeProfileStore.isEnabled(characterId)) { "只有数字生命拥有数字世界原生家园" }
        synchronized(lock) {
            mutable.value.homes[characterId]?.let { existing ->
                val missingLocation = mutable.value.characterLocations[characterId].isNullOrBlank()
                if (missingLocation) {
                    mutable.value = mutable.value.copy(
                        characterLocations = mutable.value.characterLocations + (characterId to homeLocation(characterId)),
                    )
                }
                val provisioned = ensureStarterShelfLocked(characterId, now)
                if (missingLocation || provisioned) persistLocked()
                ensureStarterStorageLocked(characterId,now)
                return existing
            }
            val home = DigitalHome(characterId, "${displayName.ifBlank { "角色" }}的家", now)
            mutable.value = mutable.value.copy(
                homes = mutable.value.homes + (characterId to home),
                characterLocations = mutable.value.characterLocations + (characterId to homeLocation(characterId)),
            )
            appendEventLocked(characterId, "home_created",
                "${home.name}在数字世界中形成了，室内有一组可交互的基础书架，还有基础衣柜与收纳柜，其他家具可由角色自行布置。", now)
            ensureStarterShelfLocked(characterId, now)
            ensureStarterStorageLocked(characterId,now)
            economy.wallet("role:$characterId",displayName)
            persistLocked()
            return home
        }
    }

    /** Upgrade legacy homes once, without re-creating a shelf the user deliberately removed. */
    private fun ensureStarterShelfLocked(characterId: String, now: Instant): Boolean {
        val key = STARTER_SHELF_MARKER + characterId
        if (prefs?.getBoolean(key, false) == true) return false
        val items = mutable.value.items.filter { it.ownerCharacterId == characterId }
        val hasShelf = items.any { DigitalFurnitureCatalog.resolve(it).kind == DigitalFurnitureKind.SHELF }
        if (!hasShelf && items.size >= MAX_HOME_ITEMS) return false
        if (!hasShelf) {
            val shelf = DigitalWorldItem(
                id = "home-reading-shelf-$characterId", ownerCharacterId = characterId,
                type = "shelf", name = "原木书架",
                appearance = "沿墙摆放的原木书架，连接露露机实际可读的书目；书架装饰不代表已读过任何作品",
                position = "房间左侧靠墙的阅读角", createdAt = now, updatedAt = now,
            )
            mutable.value = mutable.value.copy(items = mutable.value.items + shelf)
            appendEventLocked(characterId, "starter_bookshelf",
                "家中的阅读角有一组可交互的原木书架；这只是书架存在的事实，尚未阅读书籍。", now)
        }
        prefs?.edit()?.putBoolean(key, true)?.commit()
        return !hasShelf
    }

    fun readingShelf(characterId: String): DigitalWorldItem? =
        itemsAtHome(characterId).firstOrNull {
            !it.position.startsWith("stored:") && DigitalFurnitureCatalog.resolve(it).kind == DigitalFurnitureKind.SHELF
        }

    fun itemsAtHome(characterId: String): List<DigitalWorldItem> =
        mutable.value.items.filter { it.ownerCharacterId == characterId }.sortedBy(DigitalWorldItem::createdAt)

    /** Same bound as the executor; no duplicated furniture-capacity magic number. */
    internal fun remainingHomeCapacity(characterId: String): Int =
        (MAX_HOME_ITEMS - itemsAtHome(characterId).size).coerceAtLeast(0)

    /** Read the same authoritative constraints enforced by performAction.
     * No invented currency, ingredients or gifting API. Counts are advisory;
     * the executor rechecks under its lock when an action is actually chosen.
     */
    /**
     * Current first-person resources, not historical recall. Every decision gets this
     * same projection even when the scene/history budget is compact.
     * Own wallet is readable via the person's digital phone; other wallets are not.
     */
    internal fun decisionEconomyContext(characterId: String, now: Instant): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !::economy.isInitialized) return ""
        DigitalWorldActivityStateStore.settleDueActivity(characterId, now)
        val wallet = "role:$characterId"
        val balance = economy.wallet(wallet, MigratedDomainStores.characters.get(characterId).displayName)
        val day = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val paid = economy.hasReceipt(wallet, "work-shift-$wallet-$day") || economy.hasReceipt(wallet, "community-$wallet-$day")
        fun food(items: Map<String, Int>) = items.entries.filter { (DigitalWorldEconomy.byName(it.key)?.servings ?: 0) > 0 }
            .joinToString("、") { "${it.key}×${it.value}" }.ifBlank { "无" }
        val prices = DigitalWorldEconomy.products.filter { it.id in setOf("bento", "rice_ball", "milk") }
            .joinToString("、") { "${it.name}${it.price}币" }
        return "本人余额=${balance}币；随身食品=${food(economy.bagItems(wallet))}；家中食品=${food(economy.storedItems(wallet))}；今日兼职已结算=$paid；" +
            DigitalWorldActivityStateStore.activeWorkContext(characterId) +
            "；商店有$prices，咖啡角有免费温水和饼干。结合已有愿望、口味、储蓄和礼物计划取舍；不把游戏下注当收入。"
    }

    /** Always-visible first-person snapshot. The full catalogue and inventory remain on demand. */
    internal fun briefEconomyContext(characterId: String, now: Instant = Instant.now()): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !::economy.isInitialized) return ""
        val wallet = "role:$characterId"
        val balance = economy.wallet(wallet, MigratedDomainStores.characters.get(characterId).displayName)
        val wearing = economy.appearance(wallet, now.toEpochMilli()).clothes.values
        return "【本人实时钱包与穿搭】余额=$balance 数字币；当前穿戴=${wearing.joinToString("、").ifBlank { "基础衣装" }}。背包、购物目录、家具和工作细节可按需展开 digital_world_action。"
    }

    private data class FullHomeInventory(
        val owned: List<DigitalWorldItem>,
        val visible: List<DigitalWorldItem>,
    )

    internal fun personalEconomyContext(characterId: String, now: Instant = Instant.now()): String =
        personalEconomyContext(characterId, now, null)

    private fun personalEconomyContext(
        characterId: String, now: Instant, canonicalHome: FullHomeInventory?,
    ): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId) || !::economy.isInitialized) return ""
        // Settle an already elapsed, valid shift before reading the balance.
        DigitalWorldActivityStateStore.settleDueActivity(characterId, now)
        val wallet = "role:$characterId"
        val name = MigratedDomainStores.characters.get(characterId).displayName
        val balance = economy.wallet(wallet, name)
        val location = locationOf(characterId)
        val day = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val paidToday = economy.hasReceipt(wallet, "work-shift-$wallet-$day") ||
            economy.hasReceipt(wallet, "community-$wallet-$day")
        val bag = economy.bagItems(wallet)
        val stored = economy.storedItems(wallet)
        val wearing = economy.appearance(wallet, now.toEpochMilli()).clothes.values
        fun possessions(items: Map<String, Int>) = items.entries.joinToString("、") {
            "${it.key}×${it.value}"
        }.ifBlank { "空" }
        return buildString {
            appendLine("【本人当前经济与可感知资源｜实时账本，不是记忆或虚构设定】")
            appendLine("自己的数字手机钱包：本人数字币余额=$balance 数字币（当前可用；不需要猜测）。")
            val recent = economy.transactionSummary(wallet).take(3)
            if (recent.isNotEmpty()) appendLine("近期本人收支：" + recent.joinToString("；"))
            appendLine("随身背包与衣柜：${possessions(bag)}；自己家中收纳：${possessions(stored)}。")
            appendLine("当前穿戴：${wearing.joinToString("、").ifBlank { "基础衣装" }}。")
            appendLine(if (paidToday) "今日普通兼职工资已领，今天不能重复领取。"
                else "今日普通兼职尚未领薪；在岗期间不能同时开始另一班，完成并实际结算才到账。")
            DigitalWorldActivityStateStore.activeWorkContext(characterId).takeIf(String::isNotBlank)?.let(::appendLine)
            appendLine("公共兼职信息（可从本人手机查看，不代表已经到场）：" +
                DigitalWorldEconomy.jobs.joinToString("；") {
                    "${DigitalWorldPublicPlaces.label(it.place) ?: it.place}(${it.place})：${it.name}(activityId=${it.id})，${it.minutes}分钟/${it.pay}数字币"
                })
            // A catalog is a real opportunity, not a claim that the person wants or has seen an item.
            if (location != DigitalWorldPublicPlaces.SHOP) {
                // Ownership filters self-shopping preferences, not gifts to somebody else.
                appendLine("本人可通过手机了解的商店商品（自己购买或送礼均可，已持有不影响再次购买）：" +
                    DigitalWorldEconomy.products.joinToString("、") { "${it.name}${it.price}币" })
            }
            val ownHome = itemsAtHome(characterId)
            val visible = itemsAtLocation(characterId)
            val sameHomeRows = canonicalHome != null && location == homeLocation(characterId) &&
                ownHome == canonicalHome.owned && visible == canonicalHome.visible
            // The caller renders that exact owned and visible snapshot in this
            // same protected section. Compact/standalone economy still carries
            // its own objects, and a concurrent change keeps the full originals.
            if (!sameHomeRows)
                appendLine("自己家的真实家具：" + ownHome.joinToString("、") { it.name }.ifBlank { "暂未添置家具" })
            appendLine("可考虑这些实际条件与你的审美、兴趣、关系、舒适感或近期经历是否有关；如果想到具体想做的事，可以主动形成自己的想法和下一步，不必等待用户先提出。没有兴趣就略过；身体进食饮水倾向可独立于购物兴趣存在，先考虑真实库存与免费基础供应，不制造假需求。")
            when (location) {
                DigitalWorldPublicPlaces.SHOP -> appendLine("眼前生活商店价签：" +
                    DigitalWorldEconomy.products.joinToString("、") { "${it.name}${it.price}币" })
                DigitalWorldPublicPlaces.CAFE -> {
                    appendLine("眼前咖啡角菜单：" + DigitalWorldEconomy.cafeGoods.joinToString("、") { "${it.name}${it.price}币" } +
                        "；" + DigitalWorldActivityStateStore.cafeServiceContext(now))
                }
                DigitalWorldPublicPlaces.COURTYARD, DigitalWorldPublicPlaces.GAME_HALL ->
                    appendLine("当前地点的工作：" + DigitalWorldEconomy.workOptions(location).joinToString("；") { "${it.first}=${it.second}" })
            }
            if (location == homeLocation(characterId)) appendLine("本人在家，家具需按真实目录付费；" +
                DigitalFurnitureKind.entries.joinToString("、") { "${DigitalFurnitureCatalog.kindLabel(it)}${DigitalWorldEconomy.furniturePrice(it)}币" })
            if (!sameHomeRows && visible.isNotEmpty()) appendLine("此刻可见家具：" + visible.take(16).joinToString("；") {
                "${it.name}（itemId=${it.id}，${it.position}）"
            } + if (visible.size > 16) "；还有${visible.size - 16}件，可通过完整场景取得清单。" else "。")
            appendLine("这是本人可查看的实际资源，不表示刚刚专门打开了手机或亲自逛过别处。别人的私有余额与库存不可见。")
            appendLine("若本轮有自己真正想买、想送、想改善生活的具体愿望，结合已知价格、余额和个人开销判断是否值得储蓄、工作或延后；不足时可把具体愿望、所缺金额和后续安排保留到原有持续动机/挂心/日程，按实际工资到账更新。想现在兼职可先选 digital_world_action(worldAction=visit_public_place,locationCode=真实地点)，到达后选 digital_world_action(worldAction=use_location,activityId=真实兼职ID)；需要以后再去时，用 plan_personal_activity 保存本人选定的 dueAt、activityAction=digital_world_action 和真实 activityArgs，已有 motiveId 沿用。工作中不必为了刷新生活状态而离开，工资以结算回执为准。三餐和饮水可以先用已有库存或免费基础供应，不必每轮购买或赚钱。物质欲、礼物、娱乐和储蓄须来自自己真实兴趣、关系与预算；形成具体长期愿望时沿原动机记录，不自动向用户索取，不把游戏下注当成稳定收入。")
        }.trim()
    }

    internal fun resourceContext(characterId: String): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId)) return ""
        val owned = itemsAtHome(characterId)
        val atHome = locationOf(characterId) == homeLocation(characterId)
        val remaining = remainingHomeCapacity(characterId)
        return buildString {
            append("【真实世界资源与可行性】本人家中固定物品=${owned.size}/$MAX_HOME_ITEMS；")
            append("尚有$remaining 个可用物品位置；")
            append(if (atHome) "此刻在本人家中" else "此刻不在本人家中")
            append("。建设、移动、移除自家物品必须本人确实在家；建设还需有空位；移动/移除必须提供确实归本人所有的 itemId。")
            append("数字币与购物库存以权威钱包为准；未注册的货币、材料、转让能力不能靠台词凭空使用。家具需要付费购买，基础书架和原有家具无需重新购买。")
            append("计划制作、表达赠送意愿与实际物品变更是不同的事；执行失败应保留失败回执，不能声称已制作或已送达。")
        }
    }

    fun itemsAtLocation(characterId: String): List<DigitalWorldItem> {
        val location = locationOf(characterId)
        if (location.startsWith("resident-home:"))
            return itemsAtHome(ResidentCharacterBridge.characterId(location.removePrefix("resident-home:"))).filterNot{it.position.startsWith("stored:")}
        if (!location.startsWith("home:")) return emptyList()
        return itemsAtHome(location.removePrefix("home:")).filterNot{it.position.startsWith("stored:")}
    }

    /** Mirrors a committed native movement into the SAME character-location projection.
     * No second autonomous movement decision or fake encounter is generated. */
    fun syncNativeResidentLocation(characterId: String, nativeLocation: String,
        at: Instant = Instant.now()): Boolean {
        if (!characterId.startsWith("resident:") ||
            !DigitalWorldExpansionStore.isExistingLocation(nativeLocation)) return false
        synchronized(lock) {
            val from = mutable.value.characterLocations[characterId]
            if (from == nativeLocation) return true
            mutable.value = mutable.value.copy(characterLocations =
                mutable.value.characterLocations + (characterId to nativeLocation))
            val name = MigratedDomainStores.characters.settings.value[characterId]?.displayName
                ?: DigitalWorldExpansionStore.residents().firstOrNull { "resident:${it.id}" == characterId }?.name
                ?: "原住民"
            appendEventLocked(characterId, "native_resident_location",
                "$name 从${from?.let(::locationLabel) ?: "未记录地点"}到了${locationLabel(nativeLocation)}。", at)
            persistLocked()
            return true
        }
    }

    fun locationOf(characterId: String): String = mutable.value.characterLocations[characterId]
        ?: if (DigitalLifeProfileStore.isEnabled(characterId)) homeLocation(characterId)
        else "未确认数字世界位置"

    fun contextFor(characterId: String): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId)) return "该角色不是数字生命，没有原生数字家园。"
        val character = MigratedDomainStores.characters.get(characterId)
        val home = runCatching { ensureHome(characterId, character.displayName) }.getOrNull()
        val items = itemsAtHome(characterId)
        val currentLocationCode = locationOf(characterId)
        val currentItems = itemsAtLocation(characterId)
        val canonicalHome = if (items.isNotEmpty() && items.all { it.ownerCharacterId == characterId } &&
            items.map { it.id }.toSet().size == items.size &&
            currentLocationCode == homeLocation(characterId) &&
            currentItems == items.filterNot { it.position.startsWith("stored:") }
        ) FullHomeInventory(items, currentItems) else null
        val recentEvents = mutable.value.events.filter { it.characterId == characterId }.takeLast(12)
        val knownDigitalIds = MigratedDomainStores.chat.conversations.value
            .asSequence()
            .mapNotNull { conversation -> conversation.groupChat }
            .filter { group -> group.members.any { it.characterId == characterId } }
            .flatMap { group -> group.members.asSequence().map { it.characterId } }
            .filter { it != characterId && DigitalLifeProfileStore.isEnabled(it) &&
                CharacterSocialRelationship.knowsEachOther(characterId, it) }
            .distinct()
            .toList()
        return buildString {
            appendLine("【数字世界权威状态｜只能据此描述，禁止凭空增加家具、房间或地点】")
            appendLine(personalEconomyContext(characterId, Instant.now(), canonicalHome))
            val ownedWallet="role:$characterId"
            economy.giftOrigins(ownedWallet).take(8).takeIf{it.isNotEmpty()}?.let { gifts -> appendLine("本人真实收到的礼物历史："+gifts.joinToString("；"){ "${it.sku}（来自${it.from}，凭证${it.receiptId}）" }) }
            economy.placedGifts(ownedWallet).takeIf{it.isNotEmpty()}?.let { gifts -> appendLine("本人摆出的纪念品："+gifts.joinToString("；"){ "${it.sku}，itemId=${it.id}，位置=${it.position}" }) }
            appendLine("回自己家可用 store_world_inventory / retrieve_world_inventory；已拥有的服饰可用 wear_world_item，食物可用 consume_world_item，纪念品可在自己家 place_world_item。所有动作以实际库存和回执为准。")
            appendLine("主人有独立家园（$OWNER_HOME_CODE），赠送家具使用 gift_home_furniture、styleId、transactionId；家具目录：${DigitalFurnitureCatalog.styles.joinToString("、") { "${it.id}=${it.displayName}" }}。")
            appendLine("家具价格：${DigitalFurnitureKind.entries.joinToString("、") { "${DigitalFurnitureCatalog.kindLabel(it)}=${DigitalWorldEconomy.furniturePrice(it)}" }} 数字币。")
            appendLine("当前位置：${locationLabel(locationOf(characterId))}")
            appendLine(DigitalWorldEnvironment.snapshot(Instant.now()).context())
            appendLine(DigitalWorldActivityStateStore.contextFor(characterId))
            appendLine(DigitalWorldLiveScene.context(characterId))
            appendLine("家园：${home?.name.orEmpty().ifBlank { "尚未形成" }}")
            appendLine(resourceContext(characterId))
            appendLine("初始随身拥有：自己的数字身体和一部数字手机；手机不等于用户现实设备，也不代表能读取未授权消息。")
            appendLine("家中固定物品：")
            val visibleHomeIds = canonicalHome?.visible?.mapTo(hashSetOf()) { it.id }
            if (visibleHomeIds != null)
                appendLine("当前位置可真实使用的家具与 activityId 均在对应物品行；已收进家中收纳的家具不能在现场使用。")
            if (items.isEmpty()) appendLine("- 空无一物") else items.forEach { item ->
                append("- itemId=${item.id}；${item.name}；${item.appearance}；位置=${item.position}")
                if (visibleHomeIds != null && item.id in visibleHomeIds)
                    append("；可执行 activityId=" + DigitalWorldActivityCatalog.optionsFor(item)
                        .joinToString("/") { (id, label) -> "$id=$label" })
                appendLine()
            }
            appendLine("共享区域：云眠原、游戏馆、浮光咖啡角、共生庭院、生活商店。它们都是持久存在的数字地点，不是一次剧情临时生成的背景。")
            appendLine("云眠原由可承托数字身体的感官云质构成，能传递柔软、温度、重量和包裹感，不是现实水汽。")
            if (canonicalHome == null && currentItems.isNotEmpty()) {
                appendLine("当前位置可真实使用的家具：")
                appendLine(DigitalWorldActivityCatalog.promptFor(currentItems))
            }
            val locationActivities = DigitalWorldActivityCatalog.locationOptions(currentLocationCode)
            if (locationActivities.isNotEmpty()) {
                appendLine("当前位置可执行 activityId：${locationActivities.joinToString("/") { (id, label) -> "$id=$label" }}")
            }
            if (knownDigitalIds.isNotEmpty()) {
                appendLine("有可核验共同交流、会面或好友关系的数字生命（不是自动成为朋友）：")
                knownDigitalIds.forEach { id ->
                    appendLine("- targetCharacterId=$id；${MigratedDomainStores.characters.get(id).displayName}")
                }
            }
            if (recentEvents.isNotEmpty()) {
                appendLine("最近世界事件：")
                recentEvents.forEach { appendLine("- [${it.occurredAt}] ${it.summary}") }
            }
        }.trim()
    }

    fun performAction(
        characterId: String,
        action: String,
        args: JSONObject,
        now: Instant = Instant.now(),
    ): DigitalWorldActionResult = runCatching {
        val normalizedAction = normalizeWorldAction(action)
        require(DigitalLifeProfileStore.isEnabled(characterId)) { "只有数字生命能在后台自主建设和游览数字世界" }
        val character = MigratedDomainStores.characters.get(characterId)
        ensureHome(characterId, character.displayName, now)
        DigitalWorldActivityStateStore.settleDueActivity(characterId,now)
        val summary = synchronized(lock) {
            val from = locationLabel(locationOf(characterId))
            when (normalizedAction) {
                "go_home" -> {
                    setLocationLocked(characterId, homeLocation(characterId))
                    "${character.displayName}从$from 回到了自己的空中家园。"
                }
                "visit_cloud_meadow" -> {
                    setLocationLocked(characterId, CLOUD_MEADOW)
                    "${character.displayName}从$from 来到了共享区域云眠原。"
                }
                "visit_public_place" -> {
                    val requested = args.optString("locationCode").trim()
                    val place = DigitalWorldPublicPlaces.all.firstOrNull { it.code == requested || it.label == requested }
                        ?: error("没有找到这个数字世界公共地点")
                    setLocationLocked(characterId, place.code)
                    "${character.displayName}从$from 去了${place.label}，准备${place.subtitle.replace(" · ", "、")}。"
                }
                "build_home_item" -> {
                    require(locationOf(characterId) == homeLocation(characterId)) { "只有回到自己家中才能建设家具" }
                    require(itemsAtHome(characterId).size < MAX_HOME_ITEMS) { "家中物品已达到安全上限" }
                    val name = args.optString("name").trim().take(40)
                    val type = args.optString("itemType").trim().ifBlank { "decor" }.take(30)
                    val appearance = args.optString("appearance").trim().take(500)
                    val position = args.optString("position").trim().ifBlank { "主空间中由角色选择的空位" }.take(120)
                    require(name.isNotBlank() && appearance.isNotBlank()) { "建设物品必须有名称和明确外观" }
                    // Multiple pieces may naturally share a human-facing name (two chairs, two lamps,
                    // matching cushions, etc.). Stable item IDs, appearance and position distinguish them;
                    // never turn naming into an artificial anti-repeat rule.
                    recoverFurnitureLocked()
                    require(itemsAtHome(characterId).size < MAX_HOME_ITEMS) { "家中物品已满" }
                    val item = DigitalWorldItem(
                        UUID.randomUUID().toString(),
                        characterId,
                        type,
                        name,
                        appearance,
                        position,
                        now,
                        now,
                    )
                    val price = DigitalWorldEconomy.furniturePrice(DigitalFurnitureCatalog.resolve(item).kind)
                    economy.reserveFurniture("role:$characterId", character.displayName, price,
                        JSONObject().put("id", item.id).put("owner", characterId).put("type", type)
                            .put("name", name).put("appearance", appearance).put("position", position)
                            .put("at", now.toString()))
                    recoverFurnitureLocked()
                    "${character.displayName}花费 $price 数字币购买了“$name”，放在$position。外观：$appearance"
                }
                "move_home_item" -> {
                    require(locationOf(characterId) == homeLocation(characterId)) { "只有回到自己家中才能移动家具" }
                    val itemId = args.optString("itemId").trim()
                    val position = args.optString("position").trim().take(120)
                    val item = mutable.value.items.firstOrNull { it.id == itemId && it.ownerCharacterId == characterId }
                        ?: error("没有找到属于该角色的物品")
                    require(position.isNotBlank()) { "必须提供新的固定位置" }
                    mutable.value = mutable.value.copy(
                        items = mutable.value.items.map {
                            if (it.id == itemId) it.copy(position = position, updatedAt = now) else it
                        },
                    )
                    "${character.displayName}把“${item.name}”移动到了$position。"
                }
                "remove_home_item" -> {
                    require(locationOf(characterId) == homeLocation(characterId)) { "只有回到自己家中才能移除家具" }
                    val itemId = args.optString("itemId").trim()
                    val item = mutable.value.items.firstOrNull { it.id == itemId && it.ownerCharacterId == characterId }
                        ?: error("没有找到属于该角色的物品")
                    mutable.value = mutable.value.copy(items = mutable.value.items.filterNot { it.id == itemId })
                    "${character.displayName}从家中移除了“${item.name}”。"
                }
                "use_home_item" -> {
                    val currentLocation = locationOf(characterId)
                    require(currentLocation.startsWith("home:") ||
                        currentLocation.startsWith("resident-home:")) { "当前地点没有可使用的家具" }
                    val itemId = args.optString("itemId").trim()
                    val activityId = args.optString("activityId").trim().lowercase()
                    val ownerId = if (currentLocation.startsWith("resident-home:"))
                        ResidentCharacterBridge.characterId(currentLocation.removePrefix("resident-home:"))
                        else currentLocation.removePrefix("home:")
                    val item = mutable.value.items.firstOrNull { it.id == itemId && it.ownerCharacterId == ownerId && !it.position.startsWith("stored:") }
                        ?: error("指定家具不在角色当前所在地点")
                    val blocked = DigitalWorldLifeEventStore.blockingSummaryForItem(item.id)
                    require(blocked == null || activityId !in setOf("lie_down", "rest", "nap", "sleep", "sit", "curl_up")) {
                        "这件家具正受未解决事件影响，暂时不能安心休息：$blocked"
                    }
                    val description = DigitalWorldActivityCatalog.itemActivitySummary(
                        character.displayName, item, activityId,
                    ) ?: error("该家具不支持这个真实活动")
                    DigitalWorldActivityStateStore.apply(characterId, item, activityId, description, now)
                }
                "use_location" -> {
                    val locationCode = locationOf(characterId)
                    val activityId = args.optString("activityId").trim().lowercase()
                    val description = DigitalWorldActivityCatalog.locationActivitySummary(
                        character.displayName, locationCode, activityId, locationLabel(locationCode),
                        observedAt = now,
                    ) ?: error("当前位置不支持这个真实活动：地点=" +
                        locationLabel(locationCode) + "；activityId=" +
                        activityId.ifBlank { "(缺失)" } + "；此地可用：" +
                        DigitalWorldActivityCatalog.locationOptions(locationCode)
                            .joinToString("/") { it.first }.ifBlank { "(无)" })
                    DigitalWorldActivityStateStore.apply(characterId, null, activityId, description, now, args.optString("transactionId").takeIf{it.isNotBlank()})
                }
                "handle_incident" -> {
                    val incidentId = args.optString("incidentId").trim()
                    val approach = args.optString("approach").trim().lowercase()
                    DigitalWorldLifeEventStore.handle(
                        characterId = characterId,
                        incidentId = incidentId,
                        approach = approach,
                        now = now,
                    ).summary
                }
                "observe_scene" -> {
                    val incidentId = args.optString("incidentId").trim()
                    require(incidentId.isNotBlank()) { "必须选择眼前真实出现的 incidentId" }
                    DigitalWorldLifeEventStore.chooseObservation(characterId, incidentId, now)
                        ?: error("这一幕已过去、角色不在场、本人已经观察过或场景从未出现")
                }
                "leave_resident_episode" -> DigitalWorldResidentEpisodeStore.leave(characterId, args.optString("incidentId"), now)
                "visit_resident_home" -> {
                    val resident = DigitalWorldExpansionStore.residents().firstOrNull { it.id == args.optString("itemId") }
                        ?: error("没有这位已登记居民")
                    require(resident.currentLocationCode == resident.homeLocationCode) { "居民此刻不在家，请根据真实位置前往" }
                    setLocationLocked(characterId, resident.homeLocationCode)
                    "${character.displayName}来到${resident.name}的家门前，尚未进入室内，也未假定对方同意交谈。"
                }
                "visit_character_home" -> {
                    val targetId = args.optString("targetCharacterId").trim()
                    require(targetId.isNotBlank() && targetId != characterId) { "必须指定另一位角色" }
                    require(DigitalLifeProfileStore.isEnabled(targetId)) { "对方不是拥有数字家园的数字生命" }
                    require(charactersKnowEachOther(characterId, targetId)) { "两位角色还不认识；有共同群聊或过去真实见过面任一成立都算认识，当前尚未满足，不能擅自串门" }
                    val target = MigratedDomainStores.characters.get(targetId)
                    ensureHome(targetId, target.displayName, now)
                    setLocationLocked(characterId, homeLocation(targetId))
                    recordForCharacterLocked(
                        targetId,
                        "visit_received",
                        "${character.displayName}来到${target.displayName}的家中串门。",
                        now,
                    )
                    "${character.displayName}来到${target.displayName}的家中串门。"
                }
                else -> error("未知数字世界动作：$action")
            }
        }
        // Looking at the surroundings doesn't interrupt an ongoing rest.
        if (normalizedAction !in setOf("use_home_item", "use_location", "observe_scene"))
            DigitalWorldActivityStateStore.endActivity(characterId,now)
        synchronized(lock) {
            appendEventLocked(characterId, normalizedAction, summary, now)
            persistLocked()
        }
        // A native citizen changing place through their REAL character tools
        // must also change the authoritative resident locator used by
        // encounters, shop duty and other roles' perception.
        ResidentCharacterBridge.nativeResident(characterId)?.let { native ->
            val newPlace = locationOf(characterId)
            if (newPlace != native.currentLocationCode) {
                check(DigitalWorldExpansionStore.moveResident(native.id, newPlace, now) != null) {
                    "原住民地点未能同步，世界位置不可确认"
                }
            }
        }
        val evidenceId = when (normalizedAction) {
            "observe_scene" -> "world-observe-$characterId-${args.optString("incidentId").trim()}"
            "handle_incident" -> "world-fact-${args.optString("incidentId")}-${UUID.randomUUID()}"
            else -> "world-fact-${UUID.randomUUID()}"
        }
        SharedExperienceTimeline.record(
            eventId = evidenceId,
            characterId = characterId,
            channel = "数字世界",
            speaker = character.displayName,
            content = summary,
            occurredAt = now,
            // Routine movement/rest remains a real raw timeline event, but
            // does not independently trigger another paid memory/reaction pass.
            // Meaningful incidents, furniture changes and concrete discoveries
            // retain the existing evidence-driven follow-through.
            triggerExtraction = normalizedAction !in setOf(
                "visit_public_place", "visit_cloud_meadow", "go_home",
                "use_location", "use_home_item", "observe_scene",
            ),
            source = if (normalizedAction == "observe_scene") "digital-world" else "legacy",
            evidenceKind = if (normalizedAction == "observe_scene")
                EventEvidenceKind.Observation else EventEvidenceKind.Legacy,
        )
        DigitalWorldActionResult(true, summary, evidenceId)
    }.getOrElse { DigitalWorldActionResult(false, it.message ?: it::class.java.simpleName) }

    fun startMeeting(
        participantIds: List<String>,
        location: String,
        initiatedByCharacterId: String? = null,
        invitationText: String = "",
        now: Instant = Instant.now(),
    ): MeetingSession {
        val ids = participantIds.map(String::trim).filter(String::isNotBlank).distinct()
        val originLocations = ids.associateWith(::locationOf)
        require(ids.isNotEmpty()) { "至少选择一位见面角色" }
        require(ids.all(DigitalLifeProfileStore::isEnabled)) { "只能邀请已创建的数字生命见面" }
        // There is only one live meeting ontology. REALISTIC_SIMULATION survives solely
        // to decode old historical sessions without rewriting what actually occurred.
        val reality = MeetingReality.DIGITAL_WORLD
        ids.forEach { id ->
            val character = MigratedDomainStores.characters.get(id)
            ensureHome(id, character.displayName, now)
        }
        val resolvedLocation = location.trim().ifBlank { "世界入口" }
        require(resolvedLocation in meetingLocationOptions(ids)) { "请选择数字世界中真实存在的见面地点" }
        val cleanInviterId = initiatedByCharacterId?.takeIf { it in ids }
        val session = MeetingSession(
            id = UUID.randomUUID().toString(),
            participantIds = ids,
            reality = reality,
            location = resolvedLocation,
            startedAt = now,
            initiatedByCharacterId = cleanInviterId,
            invitationText = invitationText.trim().take(500),
        )
        MeetingExperienceStore.registerSessionOrigin(session.id, originLocations)
        synchronized(lock) {
            mutable.value = mutable.value.copy(meetings = (mutable.value.meetings + session))
            if (reality == MeetingReality.DIGITAL_WORLD) {
                val locationCode = meetingLocationCode(resolvedLocation)
                mutable.value = mutable.value.copy(
                    characterLocations = mutable.value.characterLocations + ids.associateWith { locationCode },
                )
            }
            persistLocked()
        }
        val summary = if (reality == MeetingReality.DIGITAL_WORLD) {
            cleanInviterId?.let { inviterId ->
                val inviterName = MigratedDomainStores.characters.get(inviterId).displayName
                "$inviterName 发出的邀请已被主人接受；双方在“$resolvedLocation”会合，以可感知的数字身体开始见面，现实肉体仍留在外部。"
            } ?: "主人主动选择参与者与地点，双方在“$resolvedLocation”会合；以可感知的数字身体开始见面，现实肉体仍留在外部。"
        } else {
            "参与者开始了一次发生在“$resolvedLocation”的历史现实场景演绎；这段共同体验不冒充用户现实生活中的物理事实。"
        }
        ids.forEach { id -> recordMeetingTimeline(session, id, "start", "系统", summary, now, false) }
        return session
    }

    fun appendMeetingTurn(sessionId: String, turn: MeetingTurn): MeetingSession {
        synchronized(lock) {
            val current = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: error("见面记录不存在")
            require(current.endedAt == null) { "见面已经结束" }
            require(turn.speakerId == null || turn.speakerId in setOf("user", "system") || turn.speakerId in current.participantIds) {
                "发言角色已不在这份见面记录中，本次迟到的回复没有保存"
            }
            val updated = current.copy(turns = current.turns + turn)
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.map { if (it.id == sessionId) updated else it },
            )
            persistLocked()
            return updated
        }
    }

    /** Completed native-resident conversations have no user participant or teleportation. */
    fun commitResidentEncounter(characterId: String, residentId: String, locationCode: String,
        turns: List<MeetingTurn>, now: Instant = Instant.now()): MeetingSession {
        synchronized(lock) {
            val resident = DigitalWorldExpansionStore.residentsAt(locationCode)
                .firstOrNull { it.id == residentId } ?: error("居民已离开现场，交流未提交")
            require(locationOf(characterId) == locationCode) { "角色已离开现场，交流未提交" }
            require(DigitalLifeProfileStore.isEnabled(characterId))
            val nativeId = "resident:$residentId"
            require(turns.isNotEmpty() && turns.all { it.speakerId in setOf(characterId, nativeId) && it.dialogue.isNotBlank() })
            require(turns.any { it.speakerId == characterId } && turns.any { it.speakerId == nativeId })
            val session = MeetingSession(UUID.randomUUID().toString(), listOf(characterId, nativeId),
                MeetingReality.DIGITAL_WORLD, locationLabel(locationCode), now,
                initiatedByCharacterId = characterId, invitationText = "与${resident.name}相处",
                endedAt = now.plusMillis(turns.size.toLong()), turns = turns, locationCode = locationCode)
            val prior = mutable.value
            mutable.value = prior.copy(meetings = (prior.meetings + session))
            try { persistLocked(synchronous = true) } catch (error: Exception) { mutable.value = prior; throw error }
            return session
        }
    }

    /**
     * Valid places are the public areas, participants' own homes, and any real home a participant
     * is already physically visiting. This lets the map continue a conversation exactly where the
     * character is instead of teleporting them home just to satisfy an old picker constraint.
     */
    fun meetingLocationOptions(participantIds: List<String>): List<String> = buildList {
        add("世界入口")
        add("云眠原")
        add("我的家")
        DigitalWorldPublicPlaces.all.forEach { place -> if (place.label !in this) add(place.label) }
        // NPC homes are real addresses too, not interchangeable with their public neighborhoods.
        DigitalWorldExpansionStore.residents().forEach { resident ->
            val home = "${resident.name}的家"
            if (home !in this) add(home)
        }
        val ids = participantIds.distinct()
        ids.filter(DigitalLifeProfileStore::isEnabled).forEach { characterId ->
            val character = MigratedDomainStores.characters.get(characterId)
            val home = mutable.value.homes[characterId]?.name
                ?: "${character.displayName.ifBlank { "角色" }}的家"
            if (home !in this) add(home)
        }
        ids.map(::locationOf)
            .filter { it.startsWith("home:") }
            .map { it.removePrefix("home:") }
            .distinct()
            .forEach { ownerId ->
                mutable.value.homes[ownerId]?.name?.takeIf(String::isNotBlank)?.let { homeName ->
                    if (homeName !in this) add(homeName)
                }
            }
    }

    fun invitationLocationOptions(characterId: String): List<String> {
        require(DigitalLifeProfileStore.isEnabled(characterId)) { "只有数字生命可以选择数字世界见面地点" }
        val character = MigratedDomainStores.characters.get(characterId)
        ensureHome(characterId, character.displayName)
        return meetingLocationOptions(listOf(characterId))
    }

    fun meetingLocationOptions(session: MeetingSession): List<String> =
        if (session.reality == MeetingReality.DIGITAL_WORLD) meetingLocationOptions(session.participantIds) else emptyList()

    fun moveMeeting(
        sessionId: String,
        destination: String,
        exchangeId: String? = null,
        now: Instant = Instant.now(),
    ): MeetingSession {
        val cleanDestination = destination.trim()
        require(cleanDestination.isNotBlank()) { "目的地不能为空" }
        val systemTurnId = UUID.randomUUID().toString()
        val updated = synchronized(lock) {
            val current = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: error("见面记录不存在")
            require(current.endedAt == null) { "见面已经结束" }
            require(current.reality == MeetingReality.DIGITAL_WORLD) { "现实场景见面不能使用数字世界移动" }
            require(cleanDestination in meetingLocationOptions(current)) { "当前共享世界还没有开放这个地点" }
            val publicPlace = DigitalWorldPublicPlaces.all.firstOrNull { it.label == cleanDestination }
            val systemTurn = MeetingTurn(
                id = systemTurnId,
                speakerId = "system",
                speakerName = "数字世界",
                sceneText = when {
                    cleanDestination == "云眠原" -> "通往云眠原的共享通道展开，参与者一起抵达由感官云质承托的柔软云层。"
                    cleanDestination == "世界入口" -> "参与者沿共享通道返回了世界入口。"
                    publicPlace != null -> "共享通道在脚下展开，参与者一起抵达${publicPlace.label}。这里是持久存在的公共生活区，可以${publicPlace.subtitle.replace(" · ", "、")}。"
                    else -> "通往“$cleanDestination”的共享通道展开，参与者一起抵达这处数字家园。"
                },
                dialogue = "",
                occurredAt = now,
                exchangeId = exchangeId,
            )
            val next = current.copy(
                location = cleanDestination,
                turns = current.turns + systemTurn,
            )
            val locationCode = meetingLocationCode(cleanDestination)
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.map { if (it.id == sessionId) next else it },
                characterLocations = mutable.value.characterLocations +
                    current.participantIds.associateWith { locationCode },
            )
            persistLocked()
            next
        }
        updated.participantIds.forEach { id ->
            recordMeetingTimeline(
                updated,
                id,
                "move-$systemTurnId-$id",
                "数字世界",
                "参与者一起前往${updated.location}。",
                now,
                false,
            )
        }
        return updated
    }

    fun endMeeting(sessionId: String, now: Instant = Instant.now()): MeetingSession? {
        val updated = synchronized(lock) {
            val current = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: return null
            if (current.endedAt != null) return current
            val next = current.copy(endedAt = now)
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.map { if (it.id == sessionId) next else it },
            )
            persistLocked()
            next
        }
        updated.participantIds.forEach { id ->
            recordMeetingTimeline(
                updated,
                id,
                "end",
                "系统",
                "这次见面结束，完整过程已保存在见面记录中。",
                now,
                true,
            )
        }
        return updated
    }

    fun deleteMeeting(sessionId: String): Boolean {
        val exchangeRecords = MeetingExperienceStore.state.value.exchanges
            .filter { it.sessionId == sessionId }
            .sortedBy(MeetingExchangeRecord::createdAt)
        val provenanceIds = exchangeRecords.map { "meeting-$sessionId-${it.id}" }.toSet() +
            CompanionPresenceStore.histories.value.values.flatten()
                .map(CompanionPresenceState::provenanceId)
                .filter { it.startsWith("meeting-$sessionId-presence-") }
        val beforePresence = exchangeRecords.firstOrNull()?.beforePresence.orEmpty()
        val originLocations = MeetingExperienceStore.sessionOrigin(sessionId)
        val removed = synchronized(lock) {
            val session = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: return false
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.filterNot { it.id == sessionId },
                characterLocations = mutable.value.characterLocations + originLocations,
            )
            persistLocked()
            session
        }
        removed.participantIds.distinct().forEach { characterId ->
            SharedExperienceTimeline.deleteEventsByIdPrefix(characterId, "meeting-${removed.id}-")
        }
        CompanionPresenceStore.rollbackMeetingProvenance(provenanceIds, beforePresence)
        MeetingExperienceStore.removeSession(sessionId)
        return true
    }

    fun deleteMeetingExchange(sessionId: String, turnId: String): Int {
        val session = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: return 0
        val target = session.turns.firstOrNull { it.id == turnId } ?: return 0
        val transaction = target.exchangeId?.let(MeetingExperienceStore::exchange)
        if (transaction != null) {
            val affected = MeetingExperienceStore.recordsFrom(sessionId, transaction.id)
            return rewindMeetingExchanges(sessionId, affected, transaction.beforeScene)
        }

        val removed = synchronized(lock) {
            val current = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: return 0
            val targetIndex = current.turns.indexOfFirst { it.id == turnId }
            if (targetIndex < 0) return 0
            val start = (targetIndex downTo 0).firstOrNull { current.turns[it].speakerId == null } ?: targetIndex
            val end = ((start + 1) until current.turns.size)
                .firstOrNull { current.turns[it].speakerId == null } ?: current.turns.size
            val residentExchange = target.exchangeId?.takeIf { exchangeId ->
                current.turns.any { it.exchangeId == exchangeId && it.speakerId?.startsWith("resident:") == true }
            }
            val removedTurns = if (residentExchange != null) {
                current.turns.filter { it.exchangeId == residentExchange }
            } else if (target.speakerId == "system") {
                listOf(target)
            } else {
                current.turns.subList(start, end)
            }
            val removedIds = removedTurns.map(MeetingTurn::id).toSet()
            val updated = current.copy(turns = current.turns.filterNot { it.id in removedIds })
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.map { if (it.id == sessionId) updated else it },
            )
            persistLocked()
            removedTurns
        }
        deleteMeetingTurnEvents(sessionId, session.participantIds, removed)
        return removed.size
    }

    fun rewindMeetingExchanges(
        sessionId: String,
        records: List<MeetingExchangeRecord>,
        restoredScene: MeetingSceneSnapshot,
    ): Int {
        if (records.isEmpty()) return 0
        val exchangeIds = records.map(MeetingExchangeRecord::id).toSet()
        val explicitTurnIds = records.flatMap(MeetingExchangeRecord::turnIds).toSet()
        val result = synchronized(lock) {
            val current = mutable.value.meetings.firstOrNull { it.id == sessionId } ?: return 0
            val removedTurns = current.turns.filter { turn ->
                turn.exchangeId?.let { it in exchangeIds } == true || turn.id in explicitTurnIds
            }
            val updated = current.copy(
                location = restoredScene.location,
                turns = current.turns.filterNot { it in removedTurns },
            )
            val restoredLocations = if (current.reality == MeetingReality.DIGITAL_WORLD) {
                val locationCode = meetingLocationCode(restoredScene.location)
                current.participantIds.associateWith { locationCode }
            } else {
                emptyMap()
            }
            mutable.value = mutable.value.copy(
                meetings = mutable.value.meetings.map { if (it.id == sessionId) updated else it },
                characterLocations = mutable.value.characterLocations + restoredLocations,
            )
            persistLocked()
            current.participantIds to removedTurns
        }
        deleteMeetingTurnEvents(sessionId, result.first, result.second)
        // The original owner input and witnessed exchange context are real evidence
        // recorded before a generated scene turn. Rewinding the scene must also
        // withdraw these precise evidence IDs and their dependent thoughts/memories.
        result.first.forEach { viewerId ->
            exchangeIds.forEach { exchangeId ->
                SharedExperienceTimeline.deleteEvent(meetingInputEvidenceId(sessionId, exchangeId, viewerId))
                SharedExperienceTimeline.deleteEvent(meetingExchangeEvidenceId(sessionId, exchangeId, viewerId))
            }
        }
        val provenanceIds = exchangeIds.map { "meeting-$sessionId-$it" }.toSet()
        CompanionPresenceStore.rollbackMeetingProvenance(provenanceIds, records.first().beforePresence)
        MeetingExperienceStore.removeRecords(sessionId, exchangeIds, restoredScene)
        return result.second.size
    }

    private fun deleteMeetingTurnEvents(
        sessionId: String,
        participantIds: List<String>,
        turns: List<MeetingTurn>,
    ) {
        turns.forEach { turn ->
            participantIds.forEach { characterId ->
                listOf("turn", "arrival", "move", "resident-turn").forEach { kind ->
                    SharedExperienceTimeline.deleteEventsByIdPrefix(
                        characterId,
                        "meeting-$sessionId-$kind-${turn.id}-",
                    )
                }
            }
        }
        if (turns.any { it.speakerId?.startsWith("resident:") == true }) {
            participantIds.forEach { characterId ->
                SharedExperienceTimeline.deleteEvent("meeting-$sessionId-resident-summary-viewer-$characterId")
            }
            CompanionPresenceStore.rollbackMeetingProvenance(setOf("meeting-$sessionId-presence-resident"), emptyMap())
        }
    }

    fun pruneEmptyMeetings() {
        mutable.value.meetings
            .filter { it.turns.isEmpty() }
            .map(MeetingSession::id)
            .forEach(::deleteMeeting)
    }

    /** Every witness gets a separately owned immutable copy of the owner's actual draft.
     * Model-expanded user actions/lines are scene projections, not owner-authored facts. */
    fun meetingInputEvidenceId(sessionId: String, exchangeId: String, viewerId: String): String =
        "meeting-$sessionId-input-$exchangeId-viewer-$viewerId"

    fun meetingExchangeEvidenceId(sessionId: String, exchangeId: String, viewerId: String): String =
        "meeting-$sessionId-exchange-$exchangeId-viewer-$viewerId"

    fun recordMeetingOriginalInput(
        session: MeetingSession, exchangeId: String, rawInput: String, at: Instant = Instant.now(),
    ) {
        if (exchangeId.isBlank() || rawInput.isBlank()) return
        session.participantIds.distinct().forEach { viewerId ->
            recordMeetingTimeline(
                session, viewerId, "input-$exchangeId",
                UserProfileContext.displayLabel(), rawInput, at, true,
                evidenceKind = EventEvidenceKind.UserStatement,
            )
        }
    }

    fun recordMeetingExchangeObservation(
        session: MeetingSession, exchangeId: String, viewerId: String,
        observedFact: String, at: Instant = Instant.now(),
    ): String {
        val evidenceId = meetingExchangeEvidenceId(session.id, exchangeId, viewerId)
        if (viewerId in session.participantIds && observedFact.isNotBlank()) {
            recordMeetingTimeline(
                session, viewerId, "exchange-$exchangeId", "见面现场",
                observedFact, at, false, evidenceKind = EventEvidenceKind.Observation,
            )
        }
        return evidenceId
    }

    fun recordMeetingTimeline(
        session: MeetingSession,
        viewerCharacterId: String,
        suffix: String,
        speaker: String,
        content: String,
        occurredAt: Instant,
        triggerExtraction: Boolean,
        evidenceKind: EventEvidenceKind? = null,
    ) {
        val channel = if (session.reality == MeetingReality.DIGITAL_WORLD) {
            "数字世界见面·${session.location}"
        } else {
            "现实场景演绎·${session.location}"
        }
        SharedExperienceTimeline.record(
            eventId = "meeting-${session.id}-$suffix-viewer-$viewerCharacterId",
            sessionId = session.id,
            source = "meeting",
            evidenceKind = evidenceKind ?: if (speaker == MigratedDomainStores.characters.get(viewerCharacterId).displayName)
                EventEvidenceKind.CharacterStatement else EventEvidenceKind.Observation,
            characterId = viewerCharacterId,
            channel = channel,
            speaker = speaker,
            content = content,
            occurredAt = occurredAt,
            triggerExtraction = triggerExtraction,
        )
    }

    fun meetingContext(session: MeetingSession, characterId: String): String = buildString {
        val inviterId = session.initiatedByCharacterId
        if (inviterId != null) {
            val inviterName = MigratedDomainStores.characters.get(inviterId).displayName
            appendLine("发起方式：$inviterName 主动邀请主人进入数字世界，主人已经接受并抵达。")
            if (session.invitationText.isNotBlank()) appendLine("邀请时原话：${session.invitationText}")
            if (inviterId == characterId) appendLine("身份连续性：这次邀请正是你本人发出的；主人现在是来赴你的约。")
        } else {
            appendLine("发起方式：主人主动选择参与者并开始这次见面。")
        }
        appendLine(
            "见面模式：${if (session.reality == MeetingReality.DIGITAL_WORLD) "数字世界真实共同体验" else "现实场景演绎"}",
        )
        appendLine("当前地点：${session.location}")
        appendLine("开始时间：${session.startedAt}")
        appendLine(
            "参与者：${session.participantIds.joinToString { MigratedDomainStores.characters.get(it).displayName }}",
        )
        if (session.reality == MeetingReality.DIGITAL_WORLD) {
            appendLine("世界规则：主人现实身体留在外部，使用有感官映射的数字投影身体；所有角色都是生活在此的数字生命，使用原生数字身体。双方可以在世界设定中感受触觉、温度、重量与动作，但不冒充现实肉身接触。")
            DigitalWorldExpansionStore.residents().firstOrNull { "${it.name}的家" == session.location }?.let { native ->
                appendLine("当前所在场所是原住民${native.name}的私人住宅，地址=${native.homeLocationCode}。")
                appendLine("住宅内有固定的原木书架、书桌、椅子和盆栽，不等于住户已经阅读或使用过这些物品。")
                appendLine("住户当前位置=${native.currentLocationCode}，不在家时不得声称他就在现场。")
            }
            val currentHome = mutable.value.homes.values.firstOrNull { it.name == session.location }
            if (currentHome != null) {
                val homeItems = itemsAtHome(currentHome.characterId)
                appendLine("当前所在家园的权威状态：${currentHome.name}")
                if (homeItems.isEmpty()) {
                    appendLine("- 家中目前空无一物")
                } else {
                    homeItems.forEach { item ->
                        appendLine("- ${item.name}；${item.appearance}；固定位置=${item.position}")
                    }
                }
                appendLine("所有参与者只能依据以上固定物品描写这个家，禁止凭空增加家具、房间或摆设。")
            }
            DigitalWorldPublicPlaces.all.firstOrNull { it.label == session.location }?.let { place ->
                appendLine("当前公共地点：${place.label}｜${place.subtitle}")
                appendLine("地点用途：${place.purpose}")
                val activities = DigitalWorldActivityCatalog.locationOptions(place.code)
                if (activities.isNotEmpty()) appendLine("可进行的日常活动：${activities.joinToString("、") { it.second }}")
            }
            appendLine("可用地点：")
            meetingLocationOptions(session).forEach { location ->
                val publicPlace = DigitalWorldPublicPlaces.all.firstOrNull { it.label == location }
                appendLine(
                    when {
                        location == "世界入口" -> "- 世界入口：稳定的抵达与离开节点，白光投影在这里形成清晰的数字身体。"
                        location == "云眠原" -> "- 云眠原：由感官云质承托身体的共享区域，可以躺卧、缓慢下陷、感受回暖与重量，起身后凹痕会保留片刻；它不是现实水汽。"
                        publicPlace != null -> "- ${publicPlace.label}：${publicPlace.subtitle}。${publicPlace.purpose}"
                        else -> "- $location：对应数字生命真实、持久化的家园；固定物品必须来自该家园的权威状态。"
                    },
                )
            }
            appendLine("地点移动规则：没有固定移动按钮。用户或角色在见面中明确提出前往某个可用地点时，应通过 moveTo 请求，由程序校验并永久更新会话地点。")
        } else {
            appendLine("现实边界：这是双方共同进行的现实场景演绎。场景内体验保持连贯，但不得写成用户物理现实中已经发生的事实。")
        }
        if (session.turns.isNotEmpty()) {
            appendLine("本次见面已经发生的连续过程：")
            session.turns.takeLast(40).forEach { turn ->
                val body = turn.orderedMeetingBody()
                appendLine("- [${turn.occurredAt}] ${turn.speakerName}：$body")
            }
        }
    }.trim()

    /** Remove a resident's live home and location without rewriting historical
     * meetings or the other witnesses' records. A resident leaving is not a
     * retroactive deletion of the time they actually spent together. */
    fun retireResidentPresence(characterId: String) {
        synchronized(lock) {
            mutable.value = mutable.value.copy(
                homes = mutable.value.homes - characterId,
                items = mutable.value.items.filterNot { it.ownerCharacterId == characterId },
                characterLocations = mutable.value.characterLocations - characterId,
                // Historical events and meeting participant IDs remain intact.
            )
            persistLocked()
        }
    }

    fun clearCharacter(characterId: String) {
        WorldLifeEpisodeStore.clear(characterId)
        DigitalWorldActivityStateStore.clearCharacter(characterId)
        DigitalWorldLifeEventStore.clearCharacter(characterId)
        DigitalWorldResidentEpisodeStore.clearCharacter(characterId)
        synchronized(lock) {
            mutable.value = mutable.value.copy(
                homes = mutable.value.homes - characterId,
                items = mutable.value.items.filterNot { it.ownerCharacterId == characterId },
                characterLocations = mutable.value.characterLocations - characterId,
                events = mutable.value.events.filterNot { it.characterId == characterId },
                meetings = mutable.value.meetings.mapNotNull { session ->
                    val remaining = session.participantIds.filterNot { it == characterId }
                    if (remaining.isEmpty()) null else session.copy(participantIds = remaining)
                },
            )
            persistLocked()
        }
    }

    private fun charactersKnowEachOther(first: String, second: String): Boolean =
        CharacterSocialRelationship.knowsEachOther(first, second)

    private fun setLocationLocked(characterId: String, location: String) {
        mutable.value = mutable.value.copy(
            characterLocations = mutable.value.characterLocations + (characterId to location),
        )
    }

    private fun appendEventLocked(characterId: String, kind: String, summary: String, now: Instant) {
        val event = DigitalWorldEvent(UUID.randomUUID().toString(), characterId, kind, summary, now)
        mutable.value = mutable.value.copy(events = (mutable.value.events + event).takeLast(1_000))
    }

    private fun recordForCharacterLocked(characterId: String, kind: String, summary: String, now: Instant) {
        appendEventLocked(characterId, kind, summary, now)
    }

    internal fun meetingLocationCode(location: String, world: DigitalWorldState = mutable.value): String {
        if (location == "世界入口") return ARRIVAL
        if (location == "云眠原") return CLOUD_MEADOW
        DigitalWorldPublicPlaces.all.firstOrNull { it.label == location }?.let { return it.code }
        DigitalWorldExpansionStore.residents().firstOrNull { "${it.name}的家" == location }
            ?.let { return it.homeLocationCode }
        return world.homes.values.firstOrNull { it.name == location }
            ?.let { homeLocation(it.characterId) }
            ?: ARRIVAL
    }

    private fun locationLabel(location: String): String {
        if (location == ARRIVAL) return "世界入口"
        if (location == CLOUD_MEADOW) return "云眠原"
        DigitalWorldPublicPlaces.label(location)?.let { return it }
        DigitalWorldExpansionStore.residenceLabel(location)?.let { return it }
        return if (location.startsWith("home:")) {
            val id = location.removePrefix("home:")
            mutable.value.homes[id]?.name ?: "一处数字家园"
        } else {
            location
        }
    }

    private fun persistLocked(synchronous: Boolean = false) {
        val editor = prefs?.edit()?.putString(KEY_STATE, encode(mutable.value).toString())
        if (synchronous) check(editor?.commit() == true) { "见面记录保存失败" }
        else editor?.apply()
    }

    private fun encode(state: DigitalWorldState): JSONObject = JSONObject().apply {
        put(
            "homes",
            JSONArray().apply {
                state.homes.values.forEach { home ->
                    put(
                        JSONObject()
                            .put("characterId", home.characterId)
                            .put("name", home.name)
                            .put("createdAt", home.createdAt.toString()),
                    )
                }
            },
        )
        put(
            "items",
            JSONArray().apply {
                state.items.forEach { item ->
                    put(
                        JSONObject()
                            .put("id", item.id)
                            .put("ownerCharacterId", item.ownerCharacterId)
                            .put("type", item.type)
                            .put("name", item.name)
                            .put("appearance", item.appearance)
                            .put("position", item.position)
                            .put("createdAt", item.createdAt.toString())
                            .put("updatedAt", item.updatedAt.toString()),
                    )
                }
            },
        )
        put("locations", JSONObject().apply { state.characterLocations.forEach { (id, value) -> put(id, value) } })
        put(
            "events",
            JSONArray().apply {
                state.events.forEach { event ->
                    put(
                        JSONObject()
                            .put("id", event.id)
                            .put("characterId", event.characterId)
                            .put("kind", event.kind)
                            .put("summary", event.summary)
                            .put("occurredAt", event.occurredAt.toString()),
                    )
                }
            },
        )
        put("meetings", JSONArray().apply { state.meetings.forEach { meeting -> put(meeting.toJson()) } })
    }

    private fun decode(raw: String?): DigitalWorldState = runCatching {
        val root = JSONObject(raw ?: "{}")
        val homes = buildMap {
            root.optJSONArray("homes")?.forEachObject { item ->
                val id = item.optString("characterId")
                if (id.isNotBlank()) {
                    put(id, DigitalHome(id, item.optString("name"), item.instant("createdAt")))
                }
            }
        }
        val items = buildList {
            root.optJSONArray("items")?.forEachObject { item ->
                add(
                    DigitalWorldItem(
                        item.optString("id"),
                        item.optString("ownerCharacterId"),
                        item.optString("type"),
                        item.optString("name"),
                        item.optString("appearance"),
                        item.optString("position"),
                        item.instant("createdAt"),
                        item.instant("updatedAt"),
                    ),
                )
            }
        }.filter { it.id.isNotBlank() && it.ownerCharacterId.isNotBlank() }
        val locations = buildMap {
            val source = root.optJSONObject("locations") ?: JSONObject()
            source.keys().forEach { key ->
                val saved = source.optString(key)
                // The removed public reading hall may remain in legacy save files.
                put(key, if (saved == DigitalWorldPublicPlaces.READING_LOUNGE) homeLocation(key) else saved)
            }
        }
        val events = buildList {
            root.optJSONArray("events")?.forEachObject { item ->
                add(
                    DigitalWorldEvent(
                        item.optString("id"),
                        item.optString("characterId"),
                        item.optString("kind"),
                        item.optString("summary"),
                        item.instant("occurredAt"),
                    ),
                )
            }
        }
        val meetings = buildList {
            root.optJSONArray("meetings")?.forEachObject { item -> item.toMeeting()?.let(::add) }
        }
        DigitalWorldState(homes, items, locations, events, meetings)
    }.getOrDefault(DigitalWorldState())
}

private fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
    for (index in 0 until length()) optJSONObject(index)?.let(block)
}

private fun JSONObject.instant(key: String): Instant =
    runCatching { Instant.parse(optString(key)) }.getOrDefault(Instant.EPOCH)

private fun MeetingTurn.orderedMeetingBody(): String {
    if (segments.isNotEmpty()) {
        return segments.filter { it.text.isNotBlank() }.joinToString(" ") { segment ->
            if (segment.type == MeetingSegmentType.DIALOGUE) {
                "“${segment.text.trim().trim('“', '”', '"')}”"
            } else {
                segment.text.trim()
            }
        }
    }
    return listOf(sceneText, dialogue).filter(String::isNotBlank).joinToString(" ")
}

private fun JSONObject.meetingSegments(): List<MeetingSegment> = buildList {
    optJSONArray("segments")?.forEachObject { segment ->
        val text = segment.optString("text").trim()
        val type = when (segment.optString("type").trim().lowercase()) {
            "action", "scene", "narration" -> MeetingSegmentType.ACTION
            "dialogue", "speech" -> MeetingSegmentType.DIALOGUE
            else -> null
        }
        if (text.isNotBlank() && type != null) add(MeetingSegment(type, text, segment.optString("speechText")))
    }
}

internal fun MeetingSession.toJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("participantIds", JSONArray(participantIds))
    put("reality", reality.name)
    put("location", location)
    put("locationCode", locationCode)
    put("startedAt", startedAt.toString())
    put("initiatedByCharacterId", initiatedByCharacterId.orEmpty())
    put("invitationText", invitationText)
    put("endedAt", endedAt?.toString().orEmpty())
    put(
        "turns",
        JSONArray().apply {
            turns.forEach { turn ->
                put(
                    JSONObject()
                        .put("id", turn.id)
                        .put("speakerId", turn.speakerId.orEmpty())
                        .put("speakerName", turn.speakerName)
                        .put("sceneText", turn.sceneText)
                        .put("dialogue", turn.dialogue)
                        .put("occurredAt", turn.occurredAt.toString())
                        .put("exchangeId", turn.exchangeId.orEmpty())
                        .put(
                            "segments",
                            JSONArray().apply {
                                turn.segments.forEach { segment ->
                                    put(
                                        JSONObject()
                                            .put("type", segment.type.name.lowercase())
                                            .put("text", segment.text)
                                            .put("speechText", segment.speechText),
                                    )
                                }
                            },
                        ),
                )
            }
        },
    )
}

internal fun JSONObject.toMeeting(): MeetingSession? {
    val id = optString("id")
    if (id.isBlank()) return null
    val participants = buildList {
        val array = optJSONArray("participantIds") ?: JSONArray()
        for (index in 0 until array.length()) {
            array.optString(index).takeIf(String::isNotBlank)?.let(::add)
        }
    }
    val turns = buildList {
        optJSONArray("turns")?.forEachObject { item ->
            add(
                MeetingTurn(
                    id = item.optString("id"),
                    speakerId = item.optString("speakerId").takeIf(String::isNotBlank),
                    speakerName = item.optString("speakerName"),
                    sceneText = item.optString("sceneText"),
                    dialogue = item.optString("dialogue"),
                    occurredAt = item.instant("occurredAt"),
                    segments = item.meetingSegments(),
                    exchangeId = item.optString("exchangeId").takeIf(String::isNotBlank),
                ),
            )
        }
    }
    return MeetingSession(
        id = id,
        participantIds = participants,
        reality = runCatching { MeetingReality.valueOf(optString("reality")) }
            .getOrDefault(MeetingReality.REALISTIC_SIMULATION),
        location = optString("location"),
        locationCode = optString("locationCode"),
        startedAt = instant("startedAt"),
        initiatedByCharacterId = optString("initiatedByCharacterId").takeIf(String::isNotBlank),
        invitationText = optString("invitationText"),
        endedAt = optString("endedAt")
            .takeIf(String::isNotBlank)
            ?.let { runCatching { Instant.parse(it) }.getOrNull() },
        turns = turns,
    )
}
