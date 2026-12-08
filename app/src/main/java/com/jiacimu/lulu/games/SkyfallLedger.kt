package com.jiacimu.lulu.games

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min

/**
 * No real-world currency, deposits, transfers, or cash-out.
 * Hidden crash multiplier is sampled ONCE before stakes are committed.
 */
internal object SkyfallRules {
    // Engineering guardrail only: not a visible cliff, ground, or advertised maximum.
    const val MAX_MULTIPLIER = 1_000_000.0
    // Opening at the actual 100m departure is a break-even exit, never a free profit.
    const val MIN_JUMP = 1.0
    const val LAUNCH_COUNTDOWN_MS = 1500L
    const val SERIES_ROUNDS = 10
    const val MAX_STAKE = 1_000_000L
    const val DAILY_GIFT = 10_000L
    const val HOURLY_GIFT = 2_000L

    /** Claim slots are LOCAL wall-clock hours, including half-hour/quarter-hour timezones. */
    fun currentHourSlot(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Long {
        val local = now.atZone(zone)
        return local.toLocalDate().toEpochDay() * 24L + local.hour
    }
    private val random = SecureRandom()

    fun drawCrash(unit: Double = random.nextDouble()): Double {
        require(unit >= 0.0 && unit < 1.0)
        // Sample a distance band, then interpolate inside it using the same uniform draw.
        // 5% at 95 m (before departure); the remaining 95% have a decreasing long tail.
        val distance = when {
            unit < 0.05 -> 95.0
            unit < 0.53 -> 100.0 + (unit - 0.05) / 0.48 * 100.0
            unit < 0.76 -> 200.0 + (unit - 0.53) / 0.23 * 100.0
            unit < 0.88 -> 300.0 + (unit - 0.76) / 0.12 * 100.0
            unit < 0.94 -> 400.0 + (unit - 0.88) / 0.06 * 100.0
            unit < 0.97 -> 500.0 + (unit - 0.94) / 0.03 * 200.0
            unit < 0.987 -> 700.0 + (unit - 0.97) / 0.017 * 300.0
            unit < 0.997 -> 1_000.0 + (unit - 0.987) / 0.01 * 500.0
            else -> 1_500.0 + (unit - 0.997) / 0.003 * 700.0
        }
        return exp((distance - 100.0) * 0.12 / 40.0)
    }

    fun multiplierAt(seconds: Double): Double =
        exp(seconds.coerceAtLeast(0.0) * 0.12).coerceAtMost(MAX_MULTIPLIER)

    // Give the player a usable reaction window in the first 20 metres,
    // then resume the original 40 m/s curve. Odds and distance/payout mapping stay unchanged.
    fun flightMultiplierAt(seconds: Double, paced: Boolean): Double {
        val elapsed = seconds.coerceAtLeast(0.0)
        val equivalent = if (!paced) elapsed else if (elapsed <= 5.0) elapsed / 10.0
            else .5 + elapsed - 5.0
        return multiplierAt(equivalent)
    }

    fun flightSecondsAt(multiplier: Double, paced: Boolean): Double {
        val equivalent = ln(multiplier.coerceAtLeast(1.0)) / .12
        return if (!paced) equivalent else if (equivalent <= .5) equivalent * 10.0
            else equivalent + 4.5
    }

    /** Descended distance starts at 100 m; the 95 m draw crashes before any legal exit.
     * No visible terrain/landing height exists: the secretly sampled crash point ends the run.
     * Continuous progression is derived from the SAME time-to-multiplier curve.
     * Existing stored crash multipliers (including 1.00x) keep their original meaning.
     */
    fun distanceAt(multiplier: Double): Int =
        if (multiplier < 1.0) 95
        else (100.0 + 40.0 * ln(multiplier.coerceIn(1.0, MAX_MULTIPLIER)) / 0.12 + 1e-9).toInt()

    fun payout(stake: Long, target: Double, crash: Double): Long =
        if (target >= MIN_JUMP && target < crash && target <= MAX_MULTIPLIER)
            floor(stake * target).toLong()
        else 0L

    fun validStake(stake: Long, wallet: Long) =
        stake in 100L..MAX_STAKE && stake <= wallet
}

internal data class SkyfallWallet(
    val id: String,
    val name: String,
    val coins: Long,
    val lastDaily: String,
    val lastHour: Long,
)

internal data class SkyfallBet(val id: String, val name: String, val stake: Long, val target: Double? = null)
internal data class SkyfallRound(
    val id: String, val openedAt: Long, val crash: Double,
    val bets: List<SkyfallBet>, val userJump: Double? = null,
    val endingSince: Long = 0L, val ended: Boolean = false,
    val userJumpAt: Long = 0L,
    val paced: Boolean = false,
)
internal data class SkyfallOutcome(val id: String, val name: String, val stake: Long, val payout: Long, val jump: Double?)
/** The outcome stays invisible until the pictured skydiver actually reaches terrain.
 * The pull timestamp survives screen recreation; a crash starts at the first real impact signal.
 */
internal object SkyfallRevealClock {
    const val SAFE_LANDING_MS = 4_200L
    const val FAILED_LANDING_MS = 2_200L

    fun startAt(round: SkyfallRound): Long =
        if (round.userJump != null) round.userJumpAt.takeIf { it > 0L }
            ?: round.endingSince else round.endingSince

    fun duration(round: SkyfallRound): Long =
        if (round.userJump != null) SAFE_LANDING_MS else FAILED_LANDING_MS

    fun progress(round: SkyfallRound, now: Long): Float {
        val start = startAt(round)
        if (start <= 0L) return 0f
        return ((now - start).coerceAtLeast(0L).toFloat() / duration(round))
            .coerceIn(0f, 1f)
    }

    fun earliestResultAt(round: SkyfallRound): Long =
        maxOf(round.endingSince + 1_500L, startAt(round) + duration(round))
}

internal data class SkyfallHistory(
    val id: String, val at: Long, val crash: Double, val results: List<SkyfallOutcome>,
)
internal data class SkyfallSeriesSeat(
    val id: String, val name: String, val opening: Long, val net: Long = 0L,
) {
    val returnPercent: Double get() = if (opening > 0L) net.toDouble() * 100.0 / opening else 0.0
}

internal data class SkyfallSeries(
    val id: String, val startedAt: Long, val rounds: Int, val seats: List<SkyfallSeriesSeat>,
) {
    val complete: Boolean get() = rounds >= SkyfallRules.SERIES_ROUNDS
    /** Exact rational comparison prevents rich entrants winning on absolute bankroll. */
    val standings: List<SkyfallSeriesSeat>
        get() = seats.sortedWith { a, b ->
            val left = java.math.BigInteger.valueOf(a.net)
                .multiply(java.math.BigInteger.valueOf(b.opening.coerceAtLeast(1L)))
            val right = java.math.BigInteger.valueOf(b.net)
                .multiply(java.math.BigInteger.valueOf(a.opening.coerceAtLeast(1L)))
            right.compareTo(left)
        }
}

internal data class SkyfallSnapshot(
    val wallets: List<SkyfallWallet>, val round: SkyfallRound?, val history: List<SkyfallHistory>,
    val series: SkyfallSeries? = null,
)

internal data class SkyfallInterrupted(val round: SkyfallRound?, val series: SkyfallSeries?)

/**
 * Single-device authoritative ledger. Writes are committed synchronously, so a killed process
 * cannot undo a reserved stake. Every action is keyed by an actual round or claim slot.
 * Never represented as a shared, cross-installation/global ranking.
 */
internal class SkyfallLedger(context: Context, private val clock: () -> java.time.Instant = { java.time.Instant.now() }) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
    private val lock = companionLock

    private fun read() = JSONObject(prefs.getString("ledger", "{}") ?: "{}")
    private fun save(json: JSONObject) {
        check(prefs.edit().putString("ledger", json.toString()).commit()) { "数字币存档失败，未继续操作" }
        changes.value += 1L
    }

    private fun wallets(db: JSONObject): JSONObject = db.optJSONObject("wallets")
        ?: JSONObject().also { db.put("wallets", it) }

    private fun getWallet(db: JSONObject, id: String, name: String): JSONObject {
        val all = wallets(db)
        val now = clock()
        val day = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val week = day.minusDays((day.dayOfWeek.value-1).toLong())
        val policy = com.jiacimu.lulu.data.DigitalWorldEconomy
        val previous = all.optJSONObject(id)
        val account = previous ?: JSONObject().put("coins",policy.starter(id))
            .put("name",name).put("day","").put("hour",-1L).also {
                all.put(id,it)
                addReceipt(db,"world-starter-$id",id,policy.starter(id),"初始安家金",now.toEpochMilli())
            }
        if (id=="user") {
            if (!account.optBoolean("ownerEconomyV2")) {
                if (previous != null) {
                    val bonus = policy.OWNER_START-policy.LEGACY_START
                    account.put("coins",Math.addExact(account.getLong("coins"),bonus))
                    addReceipt(db,"owner-starter-upgrade-v2",id,bonus,"主人安家金补发",now.toEpochMilli())
                }
                account.put("ownerEconomyV2",true).put("ownerAllowanceDay",day.toString()).put("ownerAllowanceWeek",week.toString())
            } else {
                fun grant(slot:String,stamp:java.time.LocalDate,amount:Long,label:String) {
                    val old = runCatching { java.time.LocalDate.parse(account.optString(slot)) }.getOrNull()
                    if (old == null || !stamp.isAfter(old)) return
                    val key = "$id-$slot-$stamp"
                    if (!receipts(db).has(key)) {
                        account.put("coins",Math.addExact(account.getLong("coins"),amount))
                        addReceipt(db,key,id,amount,label,now.toEpochMilli())
                    }
                    account.put(slot,stamp.toString())
                }
                grant("ownerAllowanceDay",day,policy.OWNER_DAILY,"每日生活津贴")
                grant("ownerAllowanceWeek",week,policy.OWNER_WEEKLY,"每周生活津贴")
            }
        }
        if (id == "user") {
            val shift = account.optJSONObject("ownerQuickWork")
            if (shift != null && now.toEpochMilli() >= shift.optLong("endAt")) {
                val job = policy.job(shift.optString("jobId"))
                val key = "owner-quick-work-${shift.optString("day")}"
                if (job != null && !receipts(db).has(key)) {
                    account.put("coins", Math.addExact(account.getLong("coins"), job.pay))
                    addReceipt(db, key, id, job.pay, "${job.name}（加速兼职）工资", shift.optLong("endAt"))
                }
                account.remove("ownerQuickWork")
            }
        }
        return account
    }

    internal data class OwnerQuickWork(val jobId: String, val endAt: Long, val paidToday: Boolean)

    fun ownerQuickWork(): OwnerQuickWork = synchronized(lock) {
        wallet("user", "你")
        val db = read()
        val shift = wallets(db).getJSONObject("user").optJSONObject("ownerQuickWork")
        val day = clock().atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        OwnerQuickWork(shift?.optString("jobId").orEmpty(), shift?.optLong("endAt") ?: 0L,
            receipts(db).has("owner-quick-work-$day"))
    }

    fun startOwnerQuickWork(jobId: String) = synchronized(lock) {
        val policy = com.jiacimu.lulu.data.DigitalWorldEconomy
        val job = requireNotNull(policy.job(jobId)) { "未知兼职" }
        wallet("user", "你")
        val db = read()
        val account = wallets(db).getJSONObject("user")
        val now = clock()
        val day = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        require(!account.has("ownerQuickWork")) { "已有兼职进行中" }
        require(!receipts(db).has("owner-quick-work-$day")) { "今天的兼职工资已领取" }
        account.put("ownerQuickWork", JSONObject().put("jobId", job.id).put("day", day.toString())
            .put("endAt", now.toEpochMilli() + policy.OWNER_QUICK_WORK_MS))
        save(db)
    }

    // Retain the old storage file and lock: all world spending and jump settlement
    // share the same authoritative wallet and survive process death.
    fun wallet(id: String, name: String): Long = synchronized(lock) {
        val db = read()
        val existing = wallets(db).optJSONObject(id)?.toString()
        val account = getWallet(db, id, name)
        if (existing != account.toString()) save(db)
        account.getLong("coins")
    }

    private fun receipts(db: JSONObject): JSONObject = db.optJSONObject("worldReceipts")
        ?: JSONObject().also { db.put("worldReceipts", it) }

    private fun creditLocked(db: JSONObject, id: String, name: String, amount: Long, receipt: String): Boolean {
        require(amount > 0 && receipt.isNotBlank())
        val rs = receipts(db)
        if (rs.has(receipt)) return false
        val a = getWallet(db, id, name)
        a.put("coins", Math.addExact(a.getLong("coins"), amount))
        rs.put(receipt, JSONObject().put("owner", id).put("amount", amount).put("at", System.currentTimeMillis()))
        return true
    }

    fun hasReceipt(id:String,key:String):Boolean=synchronized(lock){ receipts(read()).optJSONObject(key)?.optString("owner")==id }

    fun credit(id: String, name: String, amount: Long, receipt: String, label:String="", at:Long=System.currentTimeMillis()): Boolean = synchronized(lock) {
        val db = read()
        val added = creditLocked(db, id, name, amount, receipt)
        if (added) { if(label.isNotBlank())receipts(db).optJSONObject(receipt)?.put("label",label)?.put("at",at);save(db) }
        added
    }

    private fun inventory(db: JSONObject, id: String): JSONObject {
        val all = db.optJSONObject("worldInventory") ?: JSONObject().also { db.put("worldInventory", it) }
        return all.optJSONObject(id) ?: JSONObject().also { all.put(id, it) }
    }

    private fun addReceipt(db: JSONObject, key: String, owner: String, amount: Long, label: String, at: Long) {
        receipts(db).put(key, JSONObject().put("owner", owner).put("amount", amount)
            .put("label", label).put("at", at))
    }

    fun transactionSummary(id: String): List<String> = synchronized(lock) {
        val db = read()
        val rows = transactionRows(db, id)
        val balance = wallets(db).optJSONObject(id)?.optLong("coins")
        val gap = balance?.let { historicalBalanceGap(id, it, rows) }
        // Unknown historical provenance is not today's earnings or a verified jump reward.
        val historyNote = gap?.let { listOf(it.label + "：" + it.delta + " 数字币，来源与日期未知") }.orEmpty()
        (historyNote + rows.map { row ->
            val amount = if (row.delta > 0) "  +${row.delta}" else if (row.delta < 0) "  ${row.delta}" else ""
            row.label + amount
        }).take(12)
    }

    data class WorldTransaction(val id: String, val from: String, val to: String, val label: String,
        val delta: Long, val at: Long, val note: String, val kind: String, val amount: Long, val itemSku: String = "")
    data class WorldWalletView(val balance: Long, val rows: List<WorldTransaction>)

    fun walletView(id: String, name: String): WorldWalletView = synchronized(lock) {
        val balance = wallet(id, name)
        val rows = transactionRows(read(), id)
        val gap = historicalBalanceGap(id, balance, rows)
        WorldWalletView(balance, if (gap == null) rows else rows + gap)
    }

    /** A read-only reconciliation, never a minted credit or fabricated past receipt. */
    private fun historicalBalanceGap(id: String, balance: Long, rows: List<WorldTransaction>): WorldTransaction? {
        val recorded = rows.fold(java.math.BigInteger.ZERO) { total, row ->
            total.add(java.math.BigInteger.valueOf(row.delta))
        }
        val difference = java.math.BigInteger.valueOf(balance).subtract(recorded)
        if (difference.signum() == 0) return null
        if (difference.bitLength() > 63) return null
        val delta = difference.toLong()
        return WorldTransaction("historical-balance-gap:$id", id, "", "历史余额差额", delta, 0L,
            "现有余额与可核对流水的差额；旧流水缺失或账本不完整，来源和日期未知，不是新增收入或支出。",
            "historical_balance", delta)
    }

    private fun transactionRows(db: JSONObject, id: String): List<WorldTransaction> {
        val rs = receipts(db)
        return rs.keys().asSequence().mapNotNull { key ->
            val row = rs.optJSONObject(key) ?: return@mapNotNull null
            if(row.optString("kind")=="storage")return@mapNotNull null
            val from = row.optString("owner")
            val to = row.optString("recipient")
            if (from != id && to != id) return@mapNotNull null
            val amount = row.optLong("amount")
            val kind = row.optString("kind")
            val received = to == id && from != id
            val delta = if (received) { if (kind == "transfer") -amount else 0L } else amount
            val label = when {
                kind == "transfer" -> if (received) "收到转账" else "转出"
                kind == "supply" -> "自助领取 · " + row.optString("sku")
                received -> "收到礼物 · " + row.optString("sku", row.optString("label"))
                row.has("sku") -> "购买 · " + row.optString("sku")
                else -> row.optString("label").ifBlank {
                    when {
                        key.startsWith("duty-") -> "工作工资"
                        key.startsWith("community-") -> "庭院工作"
                        key.startsWith("world-win-") -> "竞技奖励"
                        key.startsWith("world-solo-") -> "单人挑战"
                        key.startsWith("legacy-") -> "旧资产迁移"
                        else -> "账户变动"
                    }
                }
            }
            WorldTransaction(key, from, to, label, delta, row.optLong("at"), row.optString("note"), kind, amount, row.optString("sku"))
        }.sortedByDescending { it.at }.toList()
    }

    fun transfer(from: String, fromName: String, to: String, toName: String, amount: Long,
        note: String, requestId: String): String = synchronized(lock) {
        require(from != to && from.isNotBlank() && to.isNotBlank() && amount > 0)
        require(requestId.isNotBlank() && requestId.length <= 160)
        val key = "transfer-$from-$requestId"
        val db = read()
        val rs = receipts(db)
        rs.optJSONObject(key)?.let { existing ->
            require(existing.optString("recipient") == to && existing.optLong("amount") == -amount) { "转账编号已用于其他交易" }
            return@synchronized key
        }
        val payer = getWallet(db, from, fromName)
        require(payer.getLong("coins") >= amount) { "数字币余额不足" }
        val receiver = getWallet(db, to, toName)
        val next = Math.addExact(receiver.getLong("coins"), amount)
        payer.put("coins", payer.getLong("coins") - amount)
        receiver.put("coins", next)
        rs.put(key, JSONObject().put("kind", "transfer").put("owner", from).put("recipient", to)
            .put("amount", -amount).put("note", note.take(100)).put("at", System.currentTimeMillis()))
        save(db)
        key
    }

    fun receiptCard(key: String, from: String, to: String): WorldTransaction? = synchronized(lock) {
        val row = receipts(read()).optJSONObject(key) ?: return@synchronized null
        if (row.optString("owner") != from || row.optString("recipient") != to || from == to) return@synchronized null
        val kind = row.optString("kind")
        if (kind !in setOf("transfer", "gift")) return@synchronized null
        WorldTransaction(key, from, to, if (kind == "transfer") "数字币转账" else row.optString("sku"),
            row.optLong("amount"), row.optLong("at"), row.optString("note"), kind, row.optLong("amount"), row.optString("sku"))
    }

    data class WorldAppearance(val clothes: Map<String, String> = emptyMap(), val held: String = "", val heldUntil: Long = 0L, val hairStyle: Int = -1, val hairColor: Int = -1, val skinTone: Int = -1, val faceStyle: Int = -1)
    private fun personalObject(db: JSONObject, key: String, id: String): JSONObject {
        val all = db.optJSONObject(key) ?: JSONObject().also { db.put(key, it) }
        return all.optJSONObject(id) ?: JSONObject().also { all.put(id, it) }
    }
    fun appearances(ids: Collection<String>, now: Long = System.currentTimeMillis()): Map<String, WorldAppearance> = synchronized(lock) {
        val db=read(); ids.distinct().associateWith { appearanceLocked(db,it,now) }
    }
    fun appearance(id: String, now: Long = System.currentTimeMillis()): WorldAppearance = synchronized(lock) { appearanceLocked(read(),id,now) }
    private fun appearanceLocked(db:JSONObject,id:String,now:Long): WorldAppearance {
        val worn = personalObject(db, "worldWear", id)
        val held = personalObject(db, "worldHeld", id)
        val body=personalObject(db,"worldBody",id)
        return WorldAppearance(worn.keys().asSequence().associateWith { worn.optString(it) },
            held.optString("sku").takeIf { held.optLong("until") > now }.orEmpty(), held.optLong("until"),body.optInt("hairStyle",-1),body.optInt("hairColor",-1),body.optInt("skinTone",-1),body.optInt("faceStyle",-1))
    }
    fun customizeBody(id:String,hairStyle:Int,hairColor:Int,skinTone:Int,faceStyle:Int?=null) = synchronized(lock) {
        require(hairStyle in 0..7 && hairColor in 0..4 && skinTone in 0..3 && (faceStyle==null || faceStyle in 0..4)) { "外观参数无效" }
        val db=read();val body=personalObject(db,"worldBody",id).put("hairStyle",hairStyle).put("hairColor",hairColor).put("skinTone",skinTone)
        if(faceStyle!=null)body.put("faceStyle",faceStyle)
        save(db)
    }
    fun wear(id: String, sku: String, equip: Boolean? = null) = synchronized(lock) {
        val product = com.jiacimu.lulu.data.DigitalWorldEconomy.byName(sku) ?: error("商品不存在")
        require(product.slot.isNotBlank()) { "不是服饰" }
        val db = read()
        require(inventory(db, id).optInt(sku) > 0) { "没有这件服饰" }
        val worn = personalObject(db, "worldWear", id)
        val wasWorn = worn.optString(product.slot) == sku
        val shouldWear = equip ?: !wasWorn
        if (!shouldWear) { if (wasWorn) worn.remove(product.slot) } else {
            if (product.slot == "dress") { worn.remove("top"); worn.remove("bottom") }
            if (product.slot in setOf("top", "bottom")) worn.remove("dress")
            worn.put(product.slot, sku)
        }
        save(db)
    }
    fun remainingServings(id: String, sku: String): Int = synchronized(lock) {
        val total = com.jiacimu.lulu.data.DigitalWorldEconomy.byName(sku)?.servings ?: 0
        val db = read()
        if (inventory(db, id).optInt(sku) <= 0) 0 else personalObject(db, "worldServings", id).optInt(sku, total)
    }
    /** One bite or sip consumes only one portion. The final portion removes exactly one owned unit. */
    fun useFood(id: String, sku: String, finish: Boolean = false): Int = synchronized(lock) {
        val product = com.jiacimu.lulu.data.DigitalWorldEconomy.byName(sku) ?: error("商品不存在")
        require(product.servings > 0) { "不是可食用物品" }
        val db = read()
        val inv = inventory(db, id)
        val count = inv.optInt(sku)
        require(bagCount(db,id,sku) > 0) { "随身没有这件食物；若在收纳柜里请先取出" }
        val parts = personalObject(db, "worldServings", id)
        val remaining = if (finish) 0 else (parts.optInt(sku, product.servings) - 1).coerceAtLeast(0)
        if (remaining == 0) {
            parts.remove(sku)
            if (count == 1) inv.remove(sku) else inv.put(sku, count - 1)
        } else parts.put(sku, remaining)
        val held = personalObject(db, "worldHeld", id)
        held.put("sku", sku).put("until", System.currentTimeMillis() + 3500L)
        save(db)
        remaining
    }

    data class PlacedGift(val id: String, val sku: String, val position: String, val giver: String, val at: Long)
    fun placedGifts(id: String): List<PlacedGift> = synchronized(lock) {
        val placed = personalObject(read(), "worldPlacedGifts", id)
        placed.keys().asSequence().mapNotNull { key -> placed.optJSONObject(key)?.let {
            PlacedGift(key, it.optString("sku"), it.optString("position"), it.optString("giver"), it.optLong("at"))
        } }.toList()
    }
    data class GiftOrigin(val receiptId:String,val sku:String,val from:String,val at:Long,val placed:Boolean)
    fun giftOrigins(id:String):List<GiftOrigin> = synchronized(lock) {
        val db=read(); val rs=receipts(db); val placed=personalObject(db,"worldPlacedGifts",id)
        rs.keys().asSequence().mapNotNull { key -> val row=rs.optJSONObject(key) ?: return@mapNotNull null
            if(row.optString("kind")!="gift" || row.optString("recipient")!=id) return@mapNotNull null
            GiftOrigin(key,row.optString("sku"),row.optString("owner"),row.optLong("at"),placed.has("gift:$key"))
        }.sortedByDescending { it.at }.toList()
    }
    fun placeGift(id: String, sku: String, originReceipt:String?=null,fromStorage:Boolean?=null): String = synchronized(lock) {
        val product = com.jiacimu.lulu.data.DigitalWorldEconomy.byName(sku) ?: error("未知物品")
        require(product.id in setOf("flower","plush","book")) { "这件物品不支持摆放" }
        val db = read()
        val placed = personalObject(db, "worldPlacedGifts", id)
        val used = placed.keys().asSequence().count { placed.optJSONObject(it)?.optString("sku") == sku }
        require(used < inventory(db,id).optInt(sku)) { "已把全部同款物品放在家中" }
        val rs = receipts(db)
        val candidates = rs.keys().asSequence().filter { key -> val row=rs.optJSONObject(key); row != null && row.optString("recipient") == id && row.optString("sku") == sku && row.optString("kind") in setOf("gift","purchase") && !placed.has("gift:$key") }.toList()
        if(originReceipt!=null) require(originReceipt in candidates) { "这份礼物不存在、归属错误或已经摆出" }
        val receipt = originReceipt ?: candidates.minByOrNull { rs.optJSONObject(it)?.optLong("at") ?: 0L }
        val key = if(receipt != null) "gift:$receipt" else "gift:" + UUID.randomUUID()
        val row = receipt?.let { rs.optJSONObject(it) }
        val stored=storedCount(db,id,sku)
        if(fromStorage==true) require(stored>0){"收纳柜里没有这件物品"}
        if(fromStorage==false) require(inventory(db,id).optInt(sku)-used-stored>0){"背包里没有这件物品"}
        if(stored>0 && fromStorage!=false){if(stored==1)storage(db,id).remove(sku) else storage(db,id).put(sku,stored-1)}
        placed.put(key, JSONObject().put("sku",sku).put("position","待布置").put("giver",row?.optString("owner").orEmpty()).put("at",row?.optLong("at") ?: 0L))
        save(db)
        key
    }
    fun moveGift(id: String, key: String, position: String) = synchronized(lock) {
        val db = read(); val placed = personalObject(db,"worldPlacedGifts",id)
        val gift = placed.optJSONObject(key) ?: error("物品不在这个家中")
        gift.put("position",position); save(db)
    }
    fun storeGift(id: String, key: String) = synchronized(lock) {
        val db = read(); val placed = personalObject(db,"worldPlacedGifts",id)
        val gift=placed.optJSONObject(key) ?: error("物品不在这个家中")
        val sku=gift.optString("sku");val old=storedCount(db,id,sku)
        placed.remove(key);storage(db,id).put(sku,old+1);save(db)
    }

    private fun storage(db:JSONObject,id:String) = personalObject(db,"worldStoredInventory",id)
    private fun placedCount(db:JSONObject,id:String,sku:String):Int {
        val placed=personalObject(db,"worldPlacedGifts",id)
        return placed.keys().asSequence().count { placed.optJSONObject(it)?.optString("sku")==sku }
    }
    private fun storedCount(db:JSONObject,id:String,sku:String):Int =
        storage(db,id).optInt(sku).coerceIn(0,(inventory(db,id).optInt(sku)-placedCount(db,id,sku)).coerceAtLeast(0))
    private fun bagCount(db:JSONObject,id:String,sku:String):Int =
        (inventory(db,id).optInt(sku)-placedCount(db,id,sku)-storedCount(db,id,sku)).coerceAtLeast(0)
    fun bagItems(id:String):Map<String,Int> = synchronized(lock){
        val db=read()
        inventory(db,id).keys().asSequence().associateWith{bagCount(db,id,it)}.filterValues{it>0}.toSortedMap()
    }
    fun storedItems(id:String):Map<String,Int> = synchronized(lock){
        val db=read()
        inventory(db,id).keys().asSequence().associateWith{storedCount(db,id,it)}.filterValues{it>0}.toSortedMap()
    }
    fun moveInventory(id:String,sku:String,amount:Int,store:Boolean,requestId:String?=null)=synchronized(lock){
        require(amount in 1..100 && sku.isNotBlank())
        val product=com.jiacimu.lulu.data.DigitalWorldEconomy.byName(sku) ?: error("未知物品")
        require(product.slot.isBlank()){"服饰已有独立衣柜，不需要重复收纳"}
        val db=read()
        val key=requestId?.let{
            require(it.isNotBlank() && it.length<=160)
            "storage-$id-$it"
        }
        val rs=receipts(db)
        if(key!=null)rs.optJSONObject(key)?.let{row->
            require(row.optString("owner")==id && row.optString("sku")==sku && row.optInt("count")==amount && row.optBoolean("store")==store){"收纳编号已用于其他动作"}
            return@synchronized
        }
        val old=storedCount(db,id,sku)
        if(store){
            val available=bagCount(db,id,sku)
            require(amount<=available){"背包里没有这么多可收起的物品"}
            require(!personalObject(db,"worldServings",id).has(sku)||amount<available){"已经打开的这一份请先享用完"}
        }else require(amount<=old){"收纳柜里没有这么多物品"}
        val value=old+if(store)amount else -amount
        if(value==0)storage(db,id).remove(sku) else storage(db,id).put(sku,value)
        if(key!=null)rs.put(key,JSONObject().put("owner",id).put("sku",sku).put("kind","storage").put("count",amount).put("store",store).put("at",System.currentTimeMillis()))
        save(db)
    }

    fun inventoryCount(id: String, sku: String): Int = synchronized(lock) {
        inventory(read(), id).optInt(sku)
    }

    fun inventoryItems(id: String): Map<String, Int> = synchronized(lock) {
        val inv = inventory(read(), id)
        inv.keys().asSequence().associateWith { inv.optInt(it) }.filterValues { it > 0 }.toSortedMap()
    }

    fun inventorySummary(id: String): String = synchronized(lock) {
        val inv = inventory(read(), id)
        inv.keys().asSequence().sorted().map { "${it} ×${inv.optInt(it)}" }.joinToString("、")
    }

    /** Self-service supplies have a fixed catalogue and no money movement. */
    fun takeCafeSupply(id: String, sku: String, requestId: String): String = synchronized(lock) {
        require(id.isNotBlank() && requestId.isNotBlank() && requestId.length <= 160)
        require(sku in com.jiacimu.lulu.data.DigitalWorldEconomy.freeCafeSupplies) { "不属于免费自助供应品" }
        val db = read()
        val key = "cafe-supply-$id-$requestId"
        val rs = receipts(db)
        rs.optJSONObject(key)?.let { existing ->
            require(existing.optString("owner")==id && existing.optString("sku")==sku && existing.optString("kind")=="supply") { "领取编号已用于其他物品" }
            return@synchronized key
        }
        val inv = inventory(db,id)
        require(inv.optInt(sku)<100) { "随身同类物品已满" }
        inv.put(sku,inv.optInt(sku)+1)
        rs.put(key,JSONObject().put("kind","supply").put("owner",id).put("recipient",id).put("sku",sku).put("amount",0L).put("label","自助领取 · $sku").put("at",System.currentTimeMillis()))
        save(db)
        key
    }

    fun buy(id: String, name: String, recipient: String, sku: String, price: Long, requestId: String? = null): String = synchronized(lock) {
        require(price > 0 && sku.isNotBlank() && recipient.isNotBlank())
        val db = read()
        val key = if(requestId == null) "purchase-" + UUID.randomUUID() else {
            require(requestId.isNotBlank() && requestId.length <= 160)
            "purchase-$id-$requestId"
        }
        receipts(db).optJSONObject(key)?.let { existing ->
            require(existing.optString("owner") == id && existing.optString("recipient") == recipient && existing.optString("sku") == sku && existing.optLong("amount") == -price) { "交易编号已用于其他购买" }
            return@synchronized key
        }
        val account = getWallet(db, id, name)
        require(account.getLong("coins") >= price) { "数字币不足，需要 $price 枚" }
        val inv = inventory(db, recipient)
        val count = inv.optInt(sku)
        require(count < 100) { "该物品库存已满" }
        account.put("coins", account.getLong("coins") - price)
        inv.put(sku, count + 1)
        receipts(db).put(key, JSONObject().put("kind", if (recipient != id) "gift" else "purchase")
            .put("owner", id).put("recipient", recipient).put("sku", sku).put("amount", -price).put("at", System.currentTimeMillis()))
        save(db)
        key
    }.also { receiptId ->
        // The purchase is already committed. Chat projection runs outside the ledger lock.
        // Owner-directed gifts have their own delivery card, not a redundant shopping notice.
        if (id.startsWith("role:") && recipient != "user") {
            com.jiacimu.lulu.data.PrivateLifeChatReceipt.purchase(appContext, id.removePrefix("role:"), receiptId)
        }
    }

    fun consume(id: String, sku: String) = synchronized(lock) {
        val db = read()
        val inv = inventory(db, id)
        val count = inv.optInt(sku)
        val placed=personalObject(db,"worldPlacedGifts",id)
        require(bagCount(db,id,sku)>0) { "没有未摆出且在背包里的这件物品" }
        if (count == 1) inv.remove(sku) else inv.put(sku, count - 1)
        personalObject(db, "worldServings", id).remove(sku)
        val worn = personalObject(db, "worldWear", id)
        if (count == 1) worn.keys().asSequence().filter { worn.optString(it) == sku }.toList().forEach { worn.remove(it) }
        save(db)
    }

    // Payment and delivery intent commit together; the world store acknowledges
    // only after persisting the actual item and recovers pending delivery on restart.
    fun reserveFurniture(id: String, name: String, price: Long, item: JSONObject) = synchronized(lock) {
        require(price > 0)
        val db = read()
        val rs = receipts(db)
        val key = "furniture-" + item.getString("id")
        rs.optJSONObject(key)?.let { existing ->
            require(existing.optString("owner")==id && existing.optString("recipient")==item.optString("recipientWallet",id) && existing.optLong("amount")==-price && existing.optString("sku")==item.optString("name")) { "家具交易编号已用于其他商品" }
            return@synchronized
        }
        val account = getWallet(db, id, name)
        require(account.getLong("coins") >= price) { "数字币不足，需要 $price 枚" }
        account.put("coins", account.getLong("coins") - price)
        val recipient = item.optString("recipientWallet", id)
        rs.put(key, JSONObject().put("owner", id).put("recipient", recipient).put("kind", if (recipient == id) "purchase" else "gift")
            .put("sku", item.optString("name")).put("amount", -price).put("label", "购置家具 · " + item.optString("name")).put("at", System.currentTimeMillis()).put("pendingFurniture", item))
        save(db)
    }

    fun pendingFurniture(): List<JSONObject> = synchronized(lock) {
        val rs = receipts(read())
        rs.keys().asSequence().mapNotNull { rs.optJSONObject(it)?.optJSONObject("pendingFurniture") }.toList()
    }

    fun acknowledgeFurniture(itemId: String) = synchronized(lock) {
        val db = read()
        val receipt = receipts(db).optJSONObject("furniture-$itemId") ?: return@synchronized
        if (receipt.has("pendingFurniture")) {
            receipt.remove("pendingFurniture")
            save(db)
        }
    }

    fun snapshot(): SkyfallSnapshot = synchronized(lock) {
        val db = read()
        val ws = wallets(db)
        val players = ws.keys().asSequence().mapNotNull { id ->
            ws.optJSONObject(id)?.let {
                SkyfallWallet(id, it.optString("name", id), it.optLong("coins"),
                    it.optString("day"), it.optLong("hour", -1L))
            }
        }.sortedByDescending { it.coins }.toList()
        val current = db.optJSONObject("round")?.let(::parseRound)
        val history = db.optJSONArray("history") ?: JSONArray()
        SkyfallSnapshot(players, current, (0 until history.length()).mapNotNull { index ->
            history.optJSONObject(index)?.let { row ->
                val results = row.optJSONArray("results") ?: JSONArray()
                SkyfallHistory(row.optString("id"), row.optLong("at"), row.optDouble("crash"),
                    (0 until results.length()).mapNotNull { i ->
                        results.optJSONObject(i)?.let { result ->
                            SkyfallOutcome(result.optString("id"), result.optString("name"),
                                result.optLong("stake"), result.optLong("payout"),
                                result.optDouble("jump", 0.0).takeIf { it > 0.0 })
                        }
                    })
            }
        }, db.optJSONObject("series")?.let(::parseSeries))
    }

    @Deprecated("World currency is earned outside skyfall")
    fun claim(id: String, name: String, daily: Boolean, now: Instant = Instant.now()): Boolean {
        wallet(id, name)
        return false
    }

    /** Start a persistent ten-round match; all entrants' opening balances are snapshotted.
     * Wealth earned outside the match never affects the match result.
     */
    fun beginSeries(
        entrants: List<Pair<String, String>>, now: Long = System.currentTimeMillis(),
    ): SkyfallSeries = synchronized(lock) {
        require(entrants.size in 1..4 && entrants.first().first == "user" &&
            entrants.map { it.first }.distinct().size == entrants.size)
        val db = read()
        require(db.optJSONObject("round") == null) { "上一轮尚未结算" }
        val previous = db.optJSONObject("series")?.let(::parseSeries)
        require(previous == null || previous.complete) { "当前十轮赛尚未结束" }
        val series = SkyfallSeries(UUID.randomUUID().toString(), now, 0,
            entrants.map { (id, name) ->
                val account = getWallet(db, id, name)
                val opening = account.optLong("coins")
                require(opening >= 100L) { "$name 至少需要100枚数字币才能报名十轮赛，可通过工作或其他比赛赚取" }
                SkyfallSeriesSeat(id, name, opening)
            })
        db.put("series", writeSeries(series))
        save(db)
        series
    }

    fun begin(bets: List<SkyfallBet>, now: Long = System.currentTimeMillis(), prepare: Boolean = false): SkyfallRound = synchronized(lock) {
        require(bets.isNotEmpty() && bets.first().id == "user" && bets.map { it.id }.distinct().size == bets.size)
        val db = read()
        require(db.optJSONObject("round") == null) { "上一局尚未结算" }
        val series = db.optJSONObject("series")?.let(::parseSeries)
        require(series == null || !series.complete) { "十轮赛已结束，请先开启新比赛" }
        if (series != null) require(bets.all { bet -> series.seats.any { it.id == bet.id } }) {
            "本轮只能由本场登记的参赛者下注"
        }
        val ws = wallets(db)
        bets.forEach { bet ->
            val account = getWallet(db, bet.id, bet.name)
            require(SkyfallRules.validStake(bet.stake, account.optLong("coins"))) { bet.name + "的数字币不足" }
            if (series != null) {
                val seat = series.seats.first { it.id == bet.id }
                val matchBank = Math.addExact(seat.opening, seat.net).coerceAtLeast(0L)
                require(bet.stake <= matchBank) {
                    bet.name + "本场剩余可押 " + matchBank + " 枚；赛事外收入不能增大比赛本金"
                }
            }
            if (bet.id != "user") require(bet.target != null &&
                bet.target >= SkyfallRules.MIN_JUMP && bet.target <= SkyfallRules.MAX_MULTIPLIER)
        }
        // Reserve all stakes atomically; no outcome is revealed until cash-out animation.
        bets.forEach { bet ->
            val account = ws.getJSONObject(bet.id)
            account.put("coins", account.getLong("coins") - bet.stake)
            account.put("name", bet.name)
        }
        val round = SkyfallRound(UUID.randomUUID().toString(), if (prepare) 0L else now,
            SkyfallRules.drawCrash(), bets, paced = prepare)
        db.put("round", writeRound(round))
        bets.forEach { addReceipt(db, "stake-${round.id}-${it.id}", it.id, -it.stake, "极限跳伞投入", now) }
        save(db)
        round
    }

    /**
     * The owner can explicitly abandon an active jump / tournament.
     * Unlike page navigation, this is irreversible. The owner's reserved stake
     * is forfeited; nonconsenting teammates recover their unplayed stakes.
     * No normal history outcome, winner, ranking, or series round is fabricated.
     */
    fun interruptActiveSession(now: Long = System.currentTimeMillis()): SkyfallInterrupted? = synchronized(lock) {
        val db = read()
        val rawRound = db.optJSONObject("round")
        val rawSeries = db.optJSONObject("series")
        val current = rawRound?.let(::parseRound)
        val series = rawSeries?.let(::parseSeries)?.takeUnless { it.complete }
        if (current == null && series == null) return@synchronized null

        val accounts = wallets(db)
        current?.bets?.filterNot { it.id == "user" }?.forEach { teammate ->
            val wallet = accounts.getJSONObject(teammate.id)
            wallet.put("coins", Math.addExact(wallet.getLong("coins"), teammate.stake))
            addReceipt(db, "refund-${current?.id}-${teammate.id}", teammate.id, teammate.stake, "跳伞中断退回", now)
        }
        val abandoned = runCatching {
            JSONArray(db.optJSONArray("interrupted_sessions")?.toString() ?: "[]")
        }.getOrElse { error("旧跳伞中断记录损坏，不能覆盖") }
        abandoned.put(JSONObject()
            .put("at", now)
            .put("round", rawRound ?: JSONObject.NULL)
            .put("series", rawSeries ?: JSONObject.NULL))
        db.put("interrupted_sessions", abandoned)
        db.remove("round")
        db.remove("series")
        save(db)
        SkyfallInterrupted(current, series)
    }

    /** All bets are already reserved. Only an explicit player start arms the clock. */
    fun launch(id: String, now: Long = System.currentTimeMillis()): SkyfallRound = synchronized(lock) {
        val db = read()
        val round = db.optJSONObject("round")?.let(::parseRound) ?: error("没有待起跳的回合")
        require(round.id == id)
        if (round.openedAt > 0L) return@synchronized round
        val next = round.copy(openedAt = now + SkyfallRules.LAUNCH_COUNTDOWN_MS)
        db.put("round", writeRound(next))
        save(db)
        next
    }

    /** Cash-out clicks are facts, saved BEFORE the delayed reveal, not re-evaluated after it. */
    fun requestEnd(id: String, userJump: Double?, now: Long = System.currentTimeMillis()): SkyfallRound = synchronized(lock) {
        val db = read()
        val existing = db.optJSONObject("round")?.let(::parseRound) ?: error("这一局已经结算")
        require(existing.id == id)
        if (existing.endingSince > 0L || existing.openedAt <= 0L || now < existing.openedAt) return@synchronized existing
        // A player's click locks only that player's exit. Co-players must still reach
        // their precommitted altitude in REAL elapsed game time before payout.
        val currentX = SkyfallRules.flightMultiplierAt((now - existing.openedAt).coerceAtLeast(0L) / 1000.0, existing.paced)
        val crashReached = currentX >= existing.crash
        val chosen = userJump?.takeIf {
            existing.userJump == null && !crashReached &&
                it >= SkyfallRules.MIN_JUMP && it <= currentX &&
                it <= SkyfallRules.MAX_MULTIPLIER
        }
        val jump = existing.userJump ?: chosen
        val companionsFinished = existing.bets.filterNot { it.id == "user" }
            .all { (it.target ?: SkyfallRules.MAX_MULTIPLIER) <= currentX }
        val finish = crashReached || currentX >= SkyfallRules.MAX_MULTIPLIER ||
            (jump != null && companionsFinished)
        val next = existing.copy(userJump = jump, endingSince = if (finish) now else 0L,
            userJumpAt = if (chosen != null) now else existing.userJumpAt)
        db.put("round", writeRound(next))
        save(db)
        next
    }

    /** Idempotent settlement; a second click/process retry never pays twice. */
    fun settle(id: String, now: Long = System.currentTimeMillis()): SkyfallHistory = synchronized(lock) {
        val db = read()
        val current = db.optJSONObject("round")?.let(::parseRound)
            ?: return@synchronized snapshot().history.first { it.id == id }
        require(current.id == id && current.endingSince > 0L && now - current.endingSince >= 1_500L)
        val ws = wallets(db)
        val results = current.bets.map { bet ->
            val jump = if (bet.id == "user") current.userJump else bet.target
            val returned = if (jump == null) 0L else SkyfallRules.payout(bet.stake, jump, current.crash)
            val wallet = ws.getJSONObject(bet.id)
            wallet.put("coins", Math.addExact(wallet.getLong("coins"), returned))
            addReceipt(db, "payout-${current.id}-${bet.id}", bet.id, returned, "极限跳伞结算", now)
            SkyfallOutcome(bet.id, bet.name, bet.stake, returned, jump)
        }
        val result = SkyfallHistory(current.id, now, current.crash, results)
        val history = JSONArray().put(writeHistory(result))
        val old = db.optJSONArray("history") ?: JSONArray()
        for (i in 0 until min(49, old.length())) history.put(old.get(i))
        db.put("history", history).remove("round")
        val series = db.optJSONObject("series")?.let(::parseSeries)
        if (series != null && !series.complete) {
            val settled = results.associateBy { it.id }
            val next = series.copy(rounds = series.rounds + 1,
                seats = series.seats.map { seat ->
                    val r = settled[seat.id]
                    if (r == null) seat else seat.copy(
                        net = Math.addExact(seat.net, r.payout - r.stake))
                })
            db.put("series", writeSeries(next))
            if (next.complete && next.seats.size > 1) {
                val ranked = next.standings
                val a = ranked[0]; val b = ranked[1]
                val left = java.math.BigInteger.valueOf(a.net).multiply(java.math.BigInteger.valueOf(b.opening))
                val right = java.math.BigInteger.valueOf(b.net).multiply(java.math.BigInteger.valueOf(a.opening))
                if (left > right) creditLocked(db, a.id, a.name, 150, "world-win-skyfall-${next.id}")
            }
        }
        save(db)
        result
    }

    /**
     * Off-screen resident↔resident match: both people chose their own stakes/exit levels
     * in their separate model-driven invite/accept turns. One hidden crash applies to both.
     * Atomic debit/credit/history commit makes re-delivery unable to award twice.
     */
    fun settleRoleDuel(
        matchId: String, players: List<SkyfallBet>, now: Long = System.currentTimeMillis(),
    ): SkyfallHistory = synchronized(lock) {
        require(players.size == 2 && players.map { it.id }.distinct().size == 2 &&
            players.all { it.id.startsWith("role:") && it.target != null &&
                it.target >= SkyfallRules.MIN_JUMP && it.target <= SkyfallRules.MAX_MULTIPLIER }) {
            "仅能结算两位真实选择了下注及开伞目标的数字角色"
        }
        val db = read()
        val past = db.optJSONArray("history") ?: JSONArray()
        val archived = receipts(db).optJSONObject("skyfall-duel-$matchId")?.optJSONObject("outcome")
        val lookup = if (archived != null) JSONArray().put(archived) else past
        for (i in 0 until lookup.length()) {
            val row = lookup.optJSONObject(i) ?: continue
            if (row.optString("id") == matchId) {
                val results = row.optJSONArray("results") ?: JSONArray()
                return@synchronized SkyfallHistory(matchId, row.optLong("at"),
                    row.optDouble("crash"), (0 until results.length()).map { k ->
                        val p = results.getJSONObject(k)
                        SkyfallOutcome(p.getString("id"), p.getString("name"),
                            p.getLong("stake"), p.getLong("payout"),
                            p.getDouble("jump"))
                    })
            }
        }
        require(db.optJSONObject("round")?.optString("id") != matchId) { "同一局已存在尚未完成的前台记录" }
        val accounts = wallets(db)
        players.forEach { bet ->
            val account = getWallet(db, bet.id, bet.name)
            require(SkyfallRules.validStake(bet.stake, account.optLong("coins"))) {
                bet.name + "本局数字币不足，仍未开始比赛"
            }
        }
        val crash = SkyfallRules.drawCrash()
        val results = players.map { bet ->
            val account = accounts.getJSONObject(bet.id)
            val prize = SkyfallRules.payout(bet.stake, bet.target!!, crash)
            account.put("coins", Math.addExact(account.getLong("coins") - bet.stake, prize))
            addReceipt(db, "duel-stake-$matchId-${bet.id}", bet.id, -bet.stake, "双人跳伞投入", now)
            addReceipt(db, "duel-payout-$matchId-${bet.id}", bet.id, prize, "双人跳伞结算", now)
            account.put("name", bet.name)
            SkyfallOutcome(bet.id, bet.name, bet.stake, prize, bet.target)
        }
        val final = SkyfallHistory(matchId, now, crash, results)
        val a = results[0]; val b = results[1]
        val left = java.math.BigInteger.valueOf(a.payout).multiply(java.math.BigInteger.valueOf(b.stake))
        val right = java.math.BigInteger.valueOf(b.payout).multiply(java.math.BigInteger.valueOf(a.stake))
        if (left != right) {
            val winner = if (left > right) a else b
            creditLocked(db, winner.id, winner.name, 150, "world-win-skyfall-$matchId")
        }
        receipts(db).put("skyfall-duel-$matchId", JSONObject().put("outcome", writeHistory(final)))
        val next = JSONArray().put(writeHistory(final))
        for (i in 0 until min(49, past.length())) next.put(past.get(i))
        db.put("history", next)
        save(db)
        final
    }

    private fun parseSeries(o: JSONObject): SkyfallSeries {
        val array = o.optJSONArray("seats") ?: JSONArray()
        return SkyfallSeries(o.getString("id"), o.getLong("startedAt"), o.optInt("rounds"),
            (0 until array.length()).map { i ->
                val row = array.getJSONObject(i)
                SkyfallSeriesSeat(row.getString("id"), row.optString("name"),
                    row.getLong("opening"), row.optLong("net"))
            })
    }

    private fun writeSeries(series: SkyfallSeries): JSONObject = JSONObject()
        .put("id", series.id).put("startedAt", series.startedAt)
        .put("rounds", series.rounds)
        .put("seats", JSONArray().apply {
            series.seats.forEach { seat ->
                put(JSONObject().put("id", seat.id).put("name", seat.name)
                    .put("opening", seat.opening).put("net", seat.net))
            }
        })

    private fun parseRound(o: JSONObject): SkyfallRound {
        val participants = o.optJSONArray("bets") ?: JSONArray()
        return SkyfallRound(o.getString("id"), o.getLong("at"), o.getDouble("crash"),
            (0 until participants.length()).map { i ->
                participants.getJSONObject(i).let {
                    SkyfallBet(it.getString("id"), it.optString("name"), it.getLong("stake"),
                        it.optDouble("target", 0.0).takeIf { t -> t >= SkyfallRules.MIN_JUMP })
                }
            },
            o.optDouble("userJump", 0.0).takeIf { it >= SkyfallRules.MIN_JUMP },
            o.optLong("endingSince"), userJumpAt = o.optLong("userJumpAt", 0L),
            paced = o.optBoolean("paced", false))
    }

    private fun writeRound(r: SkyfallRound) = JSONObject().put("id", r.id)
        .put("at", r.openedAt).put("crash", r.crash).put("userJump", r.userJump)
        .put("endingSince", r.endingSince).put("userJumpAt", r.userJumpAt).put("paced", r.paced)
        .put("bets", JSONArray().apply {
            r.bets.forEach { put(JSONObject().put("id", it.id).put("name", it.name)
                .put("stake", it.stake).put("target", it.target)) }
        })

    private fun writeHistory(h: SkyfallHistory) = JSONObject().put("id", h.id).put("at", h.at)
        .put("crash", h.crash).put("results", JSONArray().apply {
            h.results.forEach { put(JSONObject().put("id", it.id).put("name", it.name)
                .put("stake", it.stake).put("payout", it.payout).put("jump", it.jump)) }
        })

    companion object {
        private val companionLock = Any()
        private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val revisions: kotlinx.coroutines.flow.StateFlow<Long> = changes
    }
}

/** The same all-time score book for owner games, companions, and native-resident duels. */
internal class YachtHighScores(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("yacht_all_time_v1", Context.MODE_PRIVATE)
    data class Entry(val id: String, val name: String, val score: Int, val recordId: String)
    @Synchronized fun ingest(record: LuluGameRecord) {
        if (record.type != LuluGameType.YachtDice) return
        val details = runCatching { JSONObject(record.detailsJson) }.getOrNull() ?: return
        if (!details.optBoolean("completed", true)) return
        val sheets = details.optJSONObject("scoreSheets")
        val participants = details.optJSONArray("participantIds")
        val candidates = mutableListOf<Entry>()
        if (sheets != null) {
            val keys = sheets.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val row = sheets.optJSONObject(key) ?: continue
                val index = key.removePrefix("player").toIntOrNull()
                val actualId = if (index != null && participants != null)
                    "role:" + participants.optString(index)
                else key
                if (actualId.isBlank()) continue
                candidates += Entry(actualId, row.optString("name", actualId),
                    row.optInt("total"), record.id)
            }
        } else if (record.score > 0) {
            val id = if (record.characterSolo) "role:" + record.characterId else "user"
            candidates += Entry(id, if (record.characterSolo) record.characterId else "你", record.score, record.id)
        }
        val db = JSONObject(prefs.getString("scores", "{}") ?: "{}")
        for (entry in candidates) {
            val old = db.optJSONObject(entry.id)
            if (old != null && old.optInt("score") >= entry.score) continue
            db.put(entry.id, JSONObject().put("name", entry.name)
                .put("score", entry.score).put("recordId", entry.recordId))
        }
        check(prefs.edit().putString("scores", db.toString()).commit())
    }

    fun ranking(): List<Entry> {
        val db = JSONObject(prefs.getString("scores", "{}") ?: "{}")
        return db.keys().asSequence().mapNotNull { id -> db.optJSONObject(id)?.let {
            Entry(id, it.optString("name", id), it.optInt("score"), it.optString("recordId"))
        } }.sortedByDescending { it.score }.toList()
    }
}
