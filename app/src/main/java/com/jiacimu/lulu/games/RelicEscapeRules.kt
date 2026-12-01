package com.jiacimu.lulu.games

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal enum class RelicPhase { PREPARE, EXPLORE, DOWNED, EXTRACT, SUCCESS, FAILURE, SETTLEMENT }
/** The lobby selection is persisted in the same authoritative run as all combat facts. */
internal enum class RelicDifficulty(val label:String,val extraMobs:Int,val monsterHp:Int,val incomingDamage:Int) {
    EASY("轻松", -1, -1, -1),
    BASIC("简单", 0, -1, 0),
    NORMAL("普通", 0, 0, 0),
    HARD("困难", 3, 5, 2),
    NIGHTMARE("噩梦", 4, 3, 1),
    HELL("地狱", 5, 4, 2),
}
internal enum class RelicTier(val label:String,val base:Int,val weight:Int) {
    COMMON("普通",70,1), RARE("稀有",185,2), PRECIOUS("珍贵",430,3)
}

/** Seven visible appraised grades. The original three physical weight/save tiers remain readable. */
internal enum class RelicQuality(val label:String,val minimum:Int,val spread:Int,val tier:RelicTier) {
    COMMON("普通",12,37,RelicTier.COMMON),
    FINE("精良",85,112,RelicTier.COMMON),
    RARE("稀有",380,420,RelicTier.RARE),
    VIOLET("珍贵",1700,2700,RelicTier.RARE),
    GOLD("史诗",7200,12800,RelicTier.PRECIOUS),
    CRIMSON("传说",36000,53000,RelicTier.PRECIOUS),
    PRISM("传世秘宝",180000,820001,RelicTier.PRECIOUS);
    companion object {
        fun at(rank:Int):RelicQuality = entries[rank.coerceIn(0,entries.lastIndex)]
    }
}
/** 永久收集图鉴与战利品掉落共用一个目录，避免 UI 列出实际无法获得的宝物。 */
internal object RelicCollectibles {
    const val CROWN_JEWEL = "晨星之核"
    private val ordinary = linkedMapOf(
        RelicTier.COMMON to listOf(
            "旧王银币", "石刻铭牌", "锈蚀铜杯", "铜制罗盘", "旅人哨笛",
            "旧日怀表", "破损星图", "石雕徽记", "银线书签",
        ),
        RelicTier.RARE to listOf(
            "月银胸针", "幽蓝宝石", "古老法印", "月蚀吊坠", "猫眼胸章",
            "琥珀音匣", "暮光戒指", "秘仪短杖", "深海珍珠",
        ),
        RelicTier.PRECIOUS to listOf(
            "星穹冠冕", "永夜结晶", "遗迹王印", "黄金天球仪",
            "王室密匣", "冰魄竖琴", "星河沙漏", "黎明权杖",
        ),
    )
    /** Defeated-enemy relics are real physical finds, not unrecorded filler. */
    val names: List<String> = ordinary.values.flatten() +
        listOf("暗影碎片","锻铁徽片","祭司秘纹","哨兵之核","封印之心", CROWN_JEWEL)
    fun namesFor(tier: RelicTier): List<String> = ordinary.getValue(tier)
    fun isCrownJewel(name: String): Boolean = name == CROWN_JEWEL
    /** Display-only fourth rung for the seeded special drop. Preserve the three
     * persisted RelicTier enum values so existing saves remain readable. */
    fun displayGrade(loot: RelicLoot): Int = when {
        loot.grade in 0..6 -> loot.grade
        isCrownJewel(loot.name) -> 6
        loot.name == "封印之心" -> 5
        loot.tier == RelicTier.PRECIOUS && loot.value >= 460 -> 4
        loot.tier == RelicTier.PRECIOUS -> 3
        loot.tier == RelicTier.RARE -> 2
        loot.value >= 100 -> 1
        else -> 0
    }

    fun displayRank(loot: RelicLoot): String = RelicQuality.at(displayGrade(loot)).label

}

internal data class RelicLoot(val id:String,val name:String,val tier:RelicTier,val value:Int,
    val grade:Int=-1) {
    val weight get()=tier.weight
    fun json()=JSONObject().put("id",id).put("name",name).put("tier",tier.name).put("value",value)
        .put("grade",grade)
    companion object { fun read(j:JSONObject)=RelicLoot(j.getString("id"),j.getString("name"),
        RelicTier.valueOf(j.getString("tier")),j.getInt("value"),
        j.optInt("grade",-1).takeIf{it in 0..6} ?: -1) }
}
internal data class RelicActor(val id:String,val x:Int,val y:Int,val hp:Int=10,val kits:Int=0,
    val bag:List<RelicLoot> = emptyList(), val rescues:Int=0,val downs:Int=0) {
    val load get()=bag.sumOf{it.weight}
    fun json()=JSONObject().put("id",id).put("x",x).put("y",y).put("hp",hp).put("kits",kits)
        .put("bag",JSONArray(bag.map{it.json()})).put("rescues",rescues).put("downs",downs)
    companion object { fun read(j:JSONObject)=RelicActor(j.getString("id"),j.getInt("x"),j.getInt("y"),
        j.getInt("hp"),j.getInt("kits"),j.getJSONArray("bag").lootList(),
        j.optInt("rescues"),j.optInt("downs")) }
}
internal data class RelicChest(val id:Int,val x:Int,val y:Int,val tier:RelicTier,
    val opened:Boolean=false,val grade:Int=-1) {
    val visibleGrade:Int get()=grade.takeIf{it in 0..6} ?: when(tier) {
        RelicTier.COMMON->0;RelicTier.RARE->2;RelicTier.PRECIOUS->4
    }
    fun json()=JSONObject().put("id",id).put("x",x).put("y",y).put("tier",tier.name)
        .put("opened",opened).put("grade",grade)
    companion object { fun read(j:JSONObject)=RelicChest(j.getInt("id"),j.getInt("x"),j.getInt("y"),
        RelicTier.valueOf(j.getString("tier")),j.getBoolean("opened"),
        j.optInt("grade",-1).takeIf{it in 0..6} ?: -1) }
}
internal data class RelicMob(val id:Int,val x:Int,val y:Int,val hp:Int,val kind:Int,
    val alert:Int=0,val windup:Boolean=false,val staggered:Boolean=false,val marked:Boolean=false) {
    fun json()=JSONObject().put("id",id).put("x",x).put("y",y).put("hp",hp).put("kind",kind)
        .put("alert",alert).put("windup",windup).put("staggered",staggered).put("marked",marked)
    companion object { fun read(j:JSONObject)=RelicMob(j.getInt("id"),j.getInt("x"),j.getInt("y"),
        j.getInt("hp"),j.getInt("kind"),j.getInt("alert"),j.getBoolean("windup"),
        j.optBoolean("staggered",false),j.optBoolean("marked",false)) }
}
internal data class RelicDrop(val x:Int,val y:Int,val loot:RelicLoot) {
    fun json()=JSONObject().put("x",x).put("y",y).put("loot",loot.json())
    companion object { fun read(j:JSONObject)=RelicDrop(j.getInt("x"),j.getInt("y"),RelicLoot.read(j.getJSONObject("loot"))) }
}
internal data class RelicSite(val id:Int,val x:Int,val y:Int,val kind:String,
    val spent:Boolean=false,
    /** Optional paired-site ID: an ancient switch opens exactly its matching gate. */
    val linkId:Int=-1) {
    fun json()=JSONObject().put("id",id).put("x",x).put("y",y).put("kind",kind)
        .put("spent",spent).put("linkId",linkId)
    companion object { fun read(j:JSONObject)=RelicSite(j.getInt("id"),j.getInt("x"),
        j.getInt("y"),j.getString("kind"),j.optBoolean("spent"),j.optInt("linkId",-1)) }
}
/** Exact resolved contacts for the current action's renderer. Never stored in saves. */
internal data class RelicImpact(
    val target: String, val sourceX: Int, val sourceY: Int, val x: Int, val y: Int,
    val damage: Int, val style: String, val defeated: Boolean,
) {
    fun json(sourceVisible: Boolean) = JSONObject().put("target", target)
        .put("x", x).put("y", y).put("damage", damage).put("style", style).put("defeated", defeated)
        .apply { if (sourceVisible) put("sourceX", sourceX).put("sourceY", sourceY) }

    companion object {
        fun onMob(source: RelicActor, target: RelicMob, damage: Int, style: String) =
            RelicImpact("mob:${target.id}", source.x, source.y, target.x, target.y,
                damage.coerceAtMost(target.hp), style, damage >= target.hp)

        fun onActor(source: RelicMob, target: RelicActor, damage: Int) =
            RelicImpact(target.id, source.x, source.y, target.x, target.y,
                damage.coerceAtMost(target.hp), if (damage == 0) "block" else "enemy", damage >= target.hp)
    }
}
internal data class RelicEvent(val who:String,val action:String,val text:String,val turn:Int,
    val teamStep:Int=0) {
    fun json()=JSONObject().put("who",who).put("action",action).put("text",text).put("turn",turn)
        .put("teamStep",teamStep)
    companion object { fun read(j:JSONObject)=RelicEvent(j.getString("who"),j.getString("action"),
        j.getString("text"),j.getInt("turn"),j.optInt("teamStep",0)) }
}
internal fun JSONArray.lootList()=(0 until length()).map{RelicLoot.read(getJSONObject(it))}
private fun JSONArray.actors()=(0 until length()).map{RelicActor.read(getJSONObject(it))}
private fun JSONArray.chests()=(0 until length()).map{RelicChest.read(getJSONObject(it))}
private fun JSONArray.mobs()=(0 until length()).map{RelicMob.read(getJSONObject(it))}
private fun JSONArray.drops()=(0 until length()).map{RelicDrop.read(getJSONObject(it))}
private fun JSONArray.events()=(0 until length()).map{RelicEvent.read(getJSONObject(it))}
private fun JSONArray.sites()=(0 until length()).map{RelicSite.read(getJSONObject(it))}

internal data class RelicRun(
    val id:String,val seed:Int,val level:Int,val w:Int,val h:Int,val tiles:List<Int>,
    val phase:RelicPhase,val hero:RelicActor,val allies:List<RelicActor>,val chests:List<RelicChest>,
    val mobs:List<RelicMob>,val drops:List<RelicDrop>,val exitX:Int,val exitY:Int,
    val seen:Set<Int> = emptySet(),val weapon:Int=1,val turns:Int=0,val extraction:Int=0,
    val downTurns:Int=0,val notice:String="探索遗迹，寻找宝物",val events:List<RelicEvent> = emptyList(),
    val secured:List<RelicLoot> = emptyList(),val lost:List<RelicLoot> = emptyList(),
    val completedAtMs:Long=0L,
    val sites:List<RelicSite> = emptyList(),
    val flares:Int=2,val lures:Int=1,val tools:Int=2,
    val flareX:Int=-1,val flareY:Int=-1,val flareTurns:Int=0,
    val lureX:Int=-1,val lureY:Int=-1,val lureTurns:Int=0,
    val weapons:Set<String> = setOf("blade"),val equipped:String="blade",
    val bolts:Int=5,val guarding:Boolean=false,
    val playerChestMarks:Set<Int> = emptySet(),
    val guardedBy:String = "",
    val coopPlans:Map<String,RelicCoopPlan> = emptyMap(),
    /** Permanent expedition satchel tier is captured at departure. Allies keep 8 slots. */
    val satchelLevel:Int = 0,
    val difficulty:RelicDifficulty = RelicDifficulty.NORMAL,
    val contract:RelicContract = RelicContract.NONE,
    /** Real, persisted manual-opening effort; each press advances the enemy world turn. */
    val chestProgress:Map<Int,Int> = emptyMap(),
    /** Earliest committed world turn when the short-blade sweep may be used again. */
    val sweepReadyTurn:Int = 0,
    /** Player's chosen camp profession; old save defaults to a scouting explorer. */
    val profession:RelicProfession = RelicProfession.SCOUT,
    val professionReadyTurn:Int = 0,
    /** Three class ability charges per real expedition; prevents limitless free healing. */
    val professionCharges:Int = 3,
    /** Teammates' autonomous physical steps, independent of the owner's combat turns. */
    val teamSteps:Int = 0,
    val impacts: List<RelicImpact> = emptyList(),
    val newExpedition:Boolean = false,
    val relicPower:String = "",
    val relicPowerUsed:Boolean = false,
    val dodgeReadyTurn:Int = 0,
    val offsetX:Int = 0, val offsetY:Int = 0,
    val lootRulesVersion:Int = 0,
    val playerEscaped:Boolean = false,
    val escapedAllies:Set<String> = emptySet(),
) {
    val logicalStep:Int get()=turns+teamSteps
    fun index(x:Int,y:Int)=y*w+x
    fun bounds(x:Int,y:Int)=x in 0 until w && y in 0 until h
    fun tile(x:Int,y:Int)=if(bounds(x,y))tiles[index(x,y)] else 1
    fun walk(x:Int,y:Int)=tile(x,y)!=1
    fun visible(x:Int,y:Int)=bounds(x,y) && index(x,y) in seen
    val carried get()=hero.bag+allies.flatMap{it.bag}
    val value get()=carried.sumOf{it.value}
    fun log(who:String,action:String,text:String)=copy(notice=text,
        events=(events+RelicEvent(who,action,text,turns,teamSteps)).takeLast(300))
    fun json()=JSONObject().put("v",2).put("id",id).put("seed",seed).put("level",level)
        .put("w",w).put("h",h).put("tiles",JSONArray(tiles)).put("phase",phase.name)
        .put("hero",hero.json()).put("allies",JSONArray(allies.map{it.json()}))
        .put("chests",JSONArray(chests.map{it.json()})).put("mobs",JSONArray(mobs.map{it.json()}))
        .put("drops",JSONArray(drops.map{it.json()})).put("exitX",exitX).put("exitY",exitY)
        .put("seen",JSONArray(seen.sorted())).put("weapon",weapon).put("turns",turns)
        .put("extraction",extraction).put("downTurns",downTurns).put("notice",notice)
        .put("events",JSONArray(events.map{it.json()}))
        .put("secured",JSONArray(secured.map{it.json()})).put("lost",JSONArray(lost.map{it.json()}))
        .put("completedAtMs",completedAtMs)
        .put("sites",JSONArray(sites.map{it.json()}))
        .put("flares",flares).put("lures",lures).put("tools",tools)
        .put("flareX",flareX).put("flareY",flareY).put("flareTurns",flareTurns)
        .put("lureX",lureX).put("lureY",lureY).put("lureTurns",lureTurns)
        .put("weapons",JSONArray(weapons.sorted())).put("equipped",equipped)
        .put("bolts",bolts).put("guarding",guarding)
        .put("playerChestMarks",JSONArray(playerChestMarks.sorted()))
        .put("guardedBy",guardedBy)
        .put("satchelLevel",satchelLevel).put("difficulty",difficulty.name)
        .put("contract",contract.name).put("sweepReadyTurn",sweepReadyTurn)
        .put("profession",profession.name).put("professionReadyTurn",professionReadyTurn)
        .put("professionCharges",professionCharges)
        .put("playerEscaped",playerEscaped).put("escapedAllies",JSONArray(escapedAllies.sorted()))
        .put("teamSteps",teamSteps).put("newExpedition",newExpedition)
        .put("relicPower",relicPower).put("relicPowerUsed",relicPowerUsed).put("dodgeReadyTurn",dodgeReadyTurn)
        .put("offsetX",offsetX).put("offsetY",offsetY).put("lootRulesVersion",lootRulesVersion)
        .put("chestProgress",JSONObject().apply {
            chestProgress.forEach { (id,progress) -> put(id.toString(),progress) }
        })
        .put("coopPlans",JSONObject().apply { coopPlans.forEach { (id,p) -> put(id,p.json()) } })
    companion object {
        fun read(j:JSONObject):RelicRun?=runCatching {
            if(j.getInt("v")!=2)return@runCatching null
            val w=j.getInt("w");val h=j.getInt("h")
            if(w !in 12..32 || h !in 10..(if(j.optBoolean("newExpedition"))48 else 32))return@runCatching null
            val tiles=j.getJSONArray("tiles").let{a->(0 until a.length()).map{a.getInt(it)}}
            if(tiles.size!=w*h || tiles.any{it !in 0..3})return@runCatching null
            val result=RelicRun(j.getString("id"),j.getInt("seed"),j.getInt("level"),w,h,tiles,
                RelicPhase.valueOf(j.getString("phase")),RelicActor.read(j.getJSONObject("hero")),
                j.getJSONArray("allies").actors(),j.getJSONArray("chests").chests(),
                j.getJSONArray("mobs").mobs(),j.getJSONArray("drops").drops(),
                j.getInt("exitX"),j.getInt("exitY"),j.getJSONArray("seen").let{a->
                    (0 until a.length()).map{a.getInt(it)}.filter{it in tiles.indices}.toSet()},
                j.getInt("weapon"),j.getInt("turns"),j.getInt("extraction"),
                j.getInt("downTurns"),j.getString("notice"),j.getJSONArray("events").events(),
                j.getJSONArray("secured").lootList(),j.getJSONArray("lost").lootList(),j.optLong("completedAtMs"),
                j.optJSONArray("sites")?.sites()?:emptyList(),
                j.optInt("flares",2),j.optInt("lures",1),j.optInt("tools",2),
                j.optInt("flareX",-1),j.optInt("flareY",-1),j.optInt("flareTurns"),
                j.optInt("lureX",-1),j.optInt("lureY",-1),j.optInt("lureTurns"),
                j.optJSONArray("weapons")?.let { a -> 
                    (0 until a.length()).mapNotNull { i ->
                        a.optString(i).takeIf { it in RelicArsenal.weapons }
                    }.toSet() + "blade"
                } ?: setOf("blade"),
                j.optString("equipped","blade").takeIf { it in RelicArsenal.weapons &&
                    (j.optJSONArray("weapons")?.let { a ->
                        (0 until a.length()).any { i -> a.optString(i)==it }
                    } ?: (it=="blade")) } ?: "blade",
                j.optInt("bolts",5).coerceIn(0,12),j.optBoolean("guarding",false),
                j.optJSONArray("playerChestMarks")?.let { a ->
                    (0 until a.length()).mapNotNull { i -> a.optInt(i,-1).takeIf { it>=0 } }.toSet()
                } ?: emptySet(),
                j.optString("guardedBy","").takeIf { id ->
                    j.getJSONArray("allies").let { a ->
                        (0 until a.length()).any { a.getJSONObject(it).optString("id")==id }
                    }
                } ?: "")
            // A restored expedition must never strand a real participant inside solid stone.
            // Reject corrupt physical positions rather than teleporting actors or granting loot.
            if(!result.walk(result.hero.x,result.hero.y) ||
                result.allies.any { !result.walk(it.x,it.y) } ||
                !result.walk(result.exitX,result.exitY))return@runCatching null
            val persistedTeamSteps=j.optInt("teamSteps",0)
                .coerceIn(0,(Int.MAX_VALUE-result.turns).coerceAtLeast(0))
            val withClock=result.copy(teamSteps=persistedTeamSteps,
                playerEscaped=j.optBoolean("playerEscaped"),
                escapedAllies=j.optJSONArray("escapedAllies")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                        .filter { id -> result.allies.any { it.id==id && it.hp>0 } }.toSet()
                } ?: emptySet())
            withClock.copy(newExpedition=j.optBoolean("newExpedition"),
                lootRulesVersion=j.optInt("lootRulesVersion",0),
                relicPower=j.optString("relicPower").takeIf { it in RelicExpedition.powers }.orEmpty(),
                relicPowerUsed=j.optBoolean("relicPowerUsed"),dodgeReadyTurn=j.optInt("dodgeReadyTurn"),
                offsetX=j.optInt("offsetX").coerceIn(-49,49),offsetY=j.optInt("offsetY").coerceIn(-49,49),
                coopPlans=RelicCoopTravel.restore(j.optJSONObject("coopPlans"),withClock),
                satchelLevel=j.optInt("satchelLevel",0).coerceIn(0,2),
                difficulty=runCatching { RelicDifficulty.valueOf(j.optString("difficulty","NORMAL")) }
                    .getOrDefault(RelicDifficulty.NORMAL),
                contract=runCatching { RelicContract.valueOf(j.optString("contract","NONE")) }
                    .getOrDefault(RelicContract.NONE),
                sweepReadyTurn=j.optInt("sweepReadyTurn",0).coerceIn(0,result.turns+100),
                profession=runCatching { RelicProfession.valueOf(j.optString("profession","SCOUT")) }
                    .getOrDefault(RelicProfession.SCOUT),
                professionReadyTurn=j.optInt("professionReadyTurn",0).coerceIn(0,result.turns+100),
                professionCharges=j.optInt("professionCharges",3).coerceIn(0,3),
                chestProgress=j.optJSONObject("chestProgress")?.let { progress ->
                    val available=result.chests.filterNot { it.opened }.map { it.id }.toSet()
                    buildMap {
                        val keys=progress.keys()
                        while(keys.hasNext()) {
                            val id=keys.next().toIntOrNull() ?: continue
                            val turns=progress.optInt(id.toString(),0)
                            if(id in available && turns in 1..12)put(id,turns)
                        }
                    }
                } ?: emptyMap())
        }.getOrNull()
    }
}

/** Pure state transitions; invalid actions do not pass time or yield rewards. */
/** One physical mechanic for both owner and role actors, with shared authoritative receipts. */
internal object RelicSiteInteractions {
    private fun actor(s:RelicRun,id:String):RelicActor? =
        if(id=="player")s.hero else s.allies.firstOrNull { it.id==id && it.hp>0 }
    private fun canReach(s:RelicRun,id:String,x:Int,y:Int):Boolean {
        val a=actor(s,id) ?:return false
        return s.visible(x,y) && RelicEscapeRules.distance(a.x,a.y,x,y)<=1
    }
    fun observeLens(s:RelicRun,id:String,x:Int,y:Int):RelicRun? {
        val lens=s.sites.firstOrNull {
            it.kind=="lens" && !it.spent && it.x==x && it.y==y
        } ?:return null
        if(!canReach(s,id,x,y))return null
        val found=s.seen.toMutableSet()
        for(dy in -6..6)for(dx in -6..6) {
            val px=x+dx;val py=y+dy
            if(abs(dx)+abs(dy)<=6 && s.bounds(px,py))
                found+=s.index(px,py)
        }
        return s.copy(seen=found,sites=s.sites.map {
            if(it.id==lens.id)it.copy(spent=true) else it
        }).log(id,"observe_lens","校准古代观测镜，揭开了"+
            (found.size-s.seen.size)+"格真实迷雾")
    }
    fun unseal(s:RelicRun,id:String,x:Int,y:Int):RelicRun? {
        val control=s.sites.firstOrNull {
            it.kind=="seal_switch" && !it.spent && it.x==x && it.y==y
        } ?:return null
        if(!canReach(s,id,x,y))return null
        val gate=s.sites.firstOrNull {
            it.id==control.linkId && it.kind=="seal_gate" && !it.spent &&
                it.linkId==control.id && s.bounds(it.x,it.y) && s.tile(it.x,it.y)==1
        } ?:return null
        val opened=s.tiles.toMutableList()
        opened[s.index(gate.x,gate.y)]=0
        return s.copy(tiles=opened,sites=s.sites.map {
            if(it.id==control.id || it.id==gate.id)it.copy(spent=true) else it
        }).log(id,"unseal","转动古代机关，封门真实开启，新的通路可以通行")
    }
}

internal object RelicEscapeRules {
    const val extractionSteps = 3
    const val CAPACITY=8
    const val ALLY_EXIT_RADIUS = 2
    fun heroCapacity(s:RelicRun)=CAPACITY + 2*s.satchelLevel.coerceIn(0,2)
    fun distance(ax:Int,ay:Int,bx:Int,by:Int)=abs(ax-bx)+abs(ay-by)
    private fun near(a:RelicActor,x:Int,y:Int)=distance(a.x,a.y,x,y)<=1
    fun allyReadyToExtract(s: RelicRun, ally: RelicActor): Boolean =
        ally.hp > 0 && distance(ally.x, ally.y, s.exitX, s.exitY) <= ALLY_EXIT_RADIUS
    fun reveal(s:RelicRun):RelicRun {
        val seen=s.seen.toMutableSet()
        val radius=if(s.newExpedition && s.profession==RelicProfession.SCOUT)4 else 3
        for(dy in -radius..radius)for(dx in -radius..radius)
            if(abs(dx)+abs(dy)<=radius && s.bounds(s.hero.x+dx,s.hero.y+dy))
                seen+=s.index(s.hero.x+dx,s.hero.y+dy)
        if(s.flareTurns>0)for(dy in -6..6)for(dx in -6..6)
            if(abs(dx)+abs(dy)<=6 && s.bounds(s.flareX+dx,s.flareY+dy))
                seen+=s.index(s.flareX+dx,s.flareY+dy)
        return s.copy(seen=seen)
    }
    /** Reusable but costly reconnaissance: expands fog knowledge, spends a turn and makes noise. */
    fun canSurvey(s: RelicRun): Boolean =
        s.phase in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT) &&
            (-5..5).any { dy -> (-5..5).any { dx ->
                val x = s.hero.x + dx
                val y = s.hero.y + dy
                abs(dx)+abs(dy) in 4..5 && s.bounds(x,y) && !s.visible(x,y)
            } }

    /** Player opening takes multiple persisted, dangerous world turns. */
    fun openSteps(chest:RelicChest):Int = 4+(chest.visibleGrade/2)
    /** Only genuine saved pry turns may advance an exceptional violet→gold→red→prism reveal. */
    fun openingGlowGrade(run:RelicRun,chest:RelicChest):Int {
        val baseline=chest.visibleGrade
        val progress=run.chestProgress[chest.id] ?: 0
        val midpoint=openSteps(chest)/2
        if(progress<midpoint)return baseline
        val result=treasure(run,chest).grade
        if(result !in 0..6 || result<=baseline)return baseline
        return (baseline+progress-midpoint+1).coerceAtMost(result)
    }
    fun treasure(s:RelicRun,c:RelicChest):RelicLoot {
        if(s.newExpedition)return RelicExpedition.treasure(s,c)
        if(c.grade in 0..6) {
            // The grade rises only on a seeded exceptional draw, never rerolls on taps/restart.
            val appraisal = java.util.Random(s.seed.toLong()*1103515245L+c.id*7919L)
            val roll = appraisal.nextInt(1000)
            val lift=when {
                roll<4 -> 3  // A violet chest can flash all the way to prismatic.
                roll<18 -> 2
                roll<105 -> 1
                else -> 0
            }
            val quality=RelicQuality.at(c.grade+lift)
            val names=RelicCollectibles.namesFor(quality.tier)
            val name=if(quality==RelicQuality.PRISM)RelicCollectibles.CROWN_JEWEL
                else names[roll%names.size]
            val value=if(quality==RelicQuality.PRISM)180000 else quality.minimum+appraisal.nextInt(quality.spread)
            return RelicLoot(s.id+":chest:"+c.id,name,quality.tier,value,quality.ordinal)
        }
        // Pre-grade saves and manually constructed chests retain their original seeded odds.
        val roll=abs((s.seed.toLong()*31+c.id*97)%1000).toInt()
        // 真实的低概率秘宝，不增加货币付费抽取。由种子与宝箱 ID 唯一决定；
        // 重复读取同一箱子不会重新掷骰，也不能通过退出重进刷结果。
        val crownJewel = c.tier == RelicTier.PRECIOUS && roll < 5
        val names=RelicCollectibles.namesFor(c.tier)
        val name=if(crownJewel)RelicCollectibles.CROWN_JEWEL else names[roll%names.size]
        // The seven museum grades are not just a 50/50 recoloring of the
        // original three chest tiers. Fine and epic appraisal bands have a
        // distinct 15% seeded chance within their eligible chest tier.
        // Crown remains 0.5% of precious chest rolls. No additional API/RNG.
        val value=when {
            crownJewel -> 6000
            c.tier==RelicTier.COMMON && roll%100<15 -> 100+roll%33
            c.tier==RelicTier.COMMON -> 70+roll%30
            c.tier==RelicTier.PRECIOUS && roll%100<15 -> 460+roll%33
            c.tier==RelicTier.PRECIOUS -> 430+roll%30
            else -> c.tier.base+roll%63
        }
        return RelicLoot(s.id+":chest:"+c.id,name,c.tier,value)
    }
    fun act(s:RelicRun,action:String,x:Int=s.hero.x,y:Int=s.hero.y,lootId:String="", autonomousIds:Set<String> = emptySet(),
        advanceExtraction: Boolean = true, skipEnemyTurn: Boolean = false):RelicRun {
        if (s.impacts.isNotEmpty())
            return act(s.copy(impacts = emptyList()), action, x, y, lootId, autonomousIds, advanceExtraction, skipEnemyTurn)
        // A settled expedition is immutable. Late UI/role callbacks must not
        // overwrite a completed extraction or a saved terminal result.
        if (s.phase !in listOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED))
            return s
        if(s.playerEscaped && action!="companion_tick")return s
        if(s.phase==RelicPhase.DOWNED && action!="wait" && action!="companion_tick" && action!="realtime_tick")
            return s.copy(notice="倒地了，等待同伴救援")
        if(action=="weapon_skill" && s.equipped=="blade")
            return act(s,"sweep",autonomousIds=autonomousIds,advanceExtraction=advanceExtraction,skipEnemyTurn=skipEnemyTurn)
        if(action=="equip") {
            if(lootId !in s.weapons || lootId !in RelicArsenal.weapons)
                return s.copy(notice="尚未获得这把武器")
            return if(s.equipped==lootId)s else s.copy(equipped=lootId)
                .log("player","equip","切换为"+RelicArsenal.label(lootId)+
                    " · "+RelicArsenal.description(lootId))
        }
        var next=s;var noise=0
        val hero=s.hero
        val mob=s.mobs.firstOrNull{it.hp>0 && it.x==x && it.y==y}
        when(action) {
            "survey" -> {
                if (!canSurvey(s)) return s.copy(notice="附近迷雾已经探明，继续前进再侦察")
                val explored = s.seen.toMutableSet()
                for (dy in -5..5) for (dx in -5..5) {
                    val px = hero.x+dx
                    val py = hero.y+dy
                    if (abs(dx)+abs(dy)<=5 && s.bounds(px,py)) explored+=s.index(px,py)
                }
                val count = explored.size-s.seen.size
                next=s.copy(seen=explored).log("player","survey",
                    "侦察发现$count 格新地形，动静可能惊动附近守卫")
                noise=2
            }
            "move","sneak"->{
                if(!canStep(s,hero.x,hero.y,x,y) || mob!=null)
                    return s.copy(notice="只能向相邻的通路移动")
                next=s.copy(hero=hero.copy(x=x,y=y),offsetX=0,offsetY=0).log("player",action,if(action=="sneak")"潜行一步" else "前进一步")
                if(s.tile(x,y)==2)next=next.copy(hero=next.hero.copy(hp=(next.hero.hp-1).coerceAtLeast(0)))
                    .log("player","hurt","踏入腐蚀地面，生命 -1")
                val trap=s.sites.firstOrNull{it.x==x && it.y==y && it.kind=="trap" && !it.spent}
                if(trap!=null)next=next.copy(
                    hero=next.hero.copy(hp=(next.hero.hp-2).coerceAtLeast(0)),
                    sites=next.sites.map{if(it.id==trap.id)it.copy(spent=true) else it})
                    .log("player","hurt","踩中机关！生命 -2（可用拆解工具提前解除）")
                if(s.phase==RelicPhase.EXTRACT && distance(x,y,s.exitX,s.exitY)>1)
                    next=next.copy(phase=RelicPhase.EXPLORE,extraction=0)
                        .log("player","cancel","离开出口，撤离进度重置")
                noise=if(action=="sneak")0 else if(s.tile(x,y)==3)2
                    else if(s.newExpedition && s.profession==RelicProfession.SCOUT)0 else 1
                val echo=s.sites.firstOrNull {
                    !it.spent && it.kind=="echo" && it.x==x && it.y==y
                }
                if(echo!=null) {
                    if(action=="sneak") {
                        next=next.log("player","stealth",
                            "轻声绕过共鸣石板，机关未被触发")
                    } else {
                        // Distinct from a damage trap: it broadcasts a position
                        // to nearby guards. Sneaking is a real counterplay.
                        noise=5
                        next=next.copy(sites=next.sites.map {
                            if(it.id==echo.id)it.copy(spent=true) else it
                        }).log("world","echo",
                            "共鸣石板响彻遗迹！附近守卫听见脚步，后续可改走潜行路线")
                    }
                }
            }
            "channel"->{
                val chest=s.chests.firstOrNull{
                    it.x==x && it.y==y && !it.opened && it.tier==RelicTier.RARE
                } ?:return s.copy(notice="只有尚未打开的稀有宝箱可以破封")
                if(!near(hero,x,y) || !s.visible(x,y))
                    return s.copy(notice="需要靠近并确认这只稀有宝箱")
                if(s.tools<=0)return s.copy(notice="破封需要1套拆解工具，先寻找补给")
                // A real dangerous guardian must have a free reachable tile. Never grant
                // an upgrade with a fabricated threat when the scene cannot fit an enemy.
                val location=listOf(x+1 to y,x-1 to y,x to y+1,x to y-1)
                    .firstOrNull { (mx,my) ->
                        s.walk(mx,my) && (hero.x!=mx || hero.y!=my) &&
                            s.allies.none{it.hp>0 && it.x==mx && it.y==my} &&
                            s.mobs.none{it.hp>0 && it.x==mx && it.y==my} &&
                            s.chests.none{it.id!=chest.id && it.x==mx && it.y==my && !it.opened} &&
                            s.sites.none{!it.spent && it.x==mx && it.y==my} &&
                            (s.exitX!=mx || s.exitY!=my)
                    } ?:return s.copy(notice="周围没有能容纳守卫的空间，暂时无法破封")
                val guardian=RelicMob((s.mobs.maxOfOrNull{it.id}?:0)+1,
                    location.first,location.second,6+s.level,2,alert=3)
                next=s.copy(
                    tools=s.tools-1,
                    chests=s.chests.map {
                        if(it.id==chest.id)it.copy(tier=RelicTier.PRECIOUS,
                            grade=if(it.grade<0)-1 else (it.grade+1).coerceAtLeast(4).coerceAtMost(6))
                        else it
                    },
                    mobs=s.mobs+guardian,
                ).log("player","channel",
                    "破封成功！稀有箱已升为珍贵箱，但守卫被唤醒。工具-1 · 请自行决定开箱或撤离")
                noise=3
            }
            "pry"->{
                val chest=s.chests.firstOrNull{it.x==x && it.y==y && !it.opened}
                    ?:return s.copy(notice="宝箱已经打开，或这里没有宝箱")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="先接近宝箱")
                val progress=(s.chestProgress[chest.id] ?: 0)
                val required=openSteps(chest)
                if(progress>=required-1)return s.copy(notice="封印已经松动，再按一次开箱即可结算")
                val updated=progress+1
                val upgraded=updated>=required/2 &&
                    treasure(s,chest).grade>chest.visibleGrade
                next=s.copy(chestProgress=s.chestProgress+(chest.id to updated))
                    .log("player","pry","正在撬开"+RelicQuality.at(chest.visibleGrade).label+
                        "宝箱（$updated/$required）"+
                        if(upgraded)" · 光芒突然升阶！继续或撤离？" else " · 声响会引来守卫")
                noise=2
            }
            "open"->{
                val chest=s.chests.firstOrNull{it.x==x && it.y==y && !it.opened}
                    ?:return s.copy(notice="宝箱已经打开，或这里没有宝箱")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="先接近宝箱")
                val loot=treasure(s,chest);val fits=hero.load+loot.weight<=heroCapacity(s)
                val unlocked=RelicArsenal.chestUnlock(chest)?.takeUnless { it in s.weapons }
                val ammo=if(chest.tier==RelicTier.COMMON)1 else 2
                // Real map choice: spend a dismantling tool on the distant bell first,
                // or risk a pursuing guard after repeatedly raiding valuable rooms.
                val bellActive=s.sites.any{it.kind=="alarm" && !it.spent && (!s.newExpedition || it.y/RelicExpedition.floorHeight==y/RelicExpedition.floorHeight)}
                val summons=if(bellActive && s.chests.any{it.opened} && chest.visibleGrade>=2) {
                    val occupied=s.mobs.filter{it.hp>0}.map{it.x to it.y}.toSet()+
                        s.allies.filter{it.hp>0}.map{it.x to it.y}+
                        (hero.x to hero.y)
                    listOf(x+1 to y,x-1 to y,x to y+1,x to y-1,
                        x+2 to y,x-2 to y,x to y+2,x to y-2)
                        .firstOrNull{(mx,my)->
                            s.walk(mx,my) && (mx to my) !in occupied &&
                                s.chests.none{!it.opened && it.x==mx && it.y==my} &&
                                s.sites.none{!it.spent && it.x==mx && it.y==my} &&
                                (mx!=s.exitX || my!=s.exitY)
                        }?.let{(mx,my)->RelicMob((s.mobs.maxOfOrNull{it.id}?:0)+1,
                            mx,my,8+s.level*2+s.difficulty.monsterHp,2,alert=4)}
                } else null
                next=s.copy(chests=s.chests.map{if(it.id==chest.id)it.copy(opened=true) else it},
                    chestProgress=s.chestProgress-chest.id,
                    mobs=if(summons==null)s.mobs else s.mobs+summons,
                    hero=if(fits)hero.copy(bag=hero.bag+loot) else hero,
                    drops=if(fits)s.drops else s.drops+RelicDrop(x,y,loot),
                    weapons=if(unlocked==null)s.weapons else s.weapons+unlocked,
                    bolts=(s.bolts+ammo).coerceAtMost(12))
                    .log("player","open",chest.tier.label+"宝箱开启："+loot.name+
                        (if(fits)"（入包）" else "（背包已满，留在原地）")+
                        (if(unlocked!=null)" · 解锁"+RelicArsenal.label(unlocked) else "")+
                        " · 弩箭+$ammo")
                if(summons!=null)next=next.log("world","alarm",
                    "警戒钟楼响起！新的祭司追兵正在逼近。下次可先拆除钟楼再搜宝")
                noise=2
            }
            "invoke"->{
                val altar=s.sites.firstOrNull{it.x==x && it.y==y && it.kind=="altar" && !it.spent}
                    ?:return s.copy(notice="这里没有可唤醒的祭坛")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="需要走近祭坛")
                val loot=RelicLoot(s.id+":altar:"+altar.id,"封印之心",RelicTier.PRECIOUS,650+s.level*65)
                val fits=hero.load+loot.weight<=heroCapacity(s)
                val spawn=listOf(x+1 to y,x-1 to y,x to y+1,x to y-1)
                    .firstOrNull{(mx,my)->s.walk(mx,my) &&
                        s.mobs.none{it.hp>0 && it.x==mx && it.y==my} &&
                        s.allies.none{it.hp>0 && it.x==mx && it.y==my} &&
                        (hero.x!=mx || hero.y!=my)}
                next=s.copy(
                    sites=s.sites.map{if(it.id==altar.id)it.copy(spent=true)else it},
                    hero=if(fits)hero.copy(bag=hero.bag+loot) else hero,
                    drops=if(fits)s.drops else s.drops+RelicDrop(x,y,loot),
                    mobs=if(spawn==null)s.mobs else s.mobs+RelicMob(
                        (s.mobs.maxOfOrNull{it.id}?:0)+1,spawn.first,spawn.second,6+s.level,2,alert=4))
                    .log("player","invoke","祭坛苏醒！获得珍贵封印之心"+if(fits)"（已入包）" else "（掉落在地）")
                noise=3
            }
            "observe_lens" -> {
                next=RelicSiteInteractions.observeLens(s,"player",x,y)
                    ?:return s.copy(notice="需靠近尚未使用的观测镜")
                noise=0
            }
            "unseal" -> {
                next=RelicSiteInteractions.unseal(s,"player",x,y)
                    ?:return s.copy(notice="需要靠近可操作的石门控制台")
                noise=2
            }
            "silence"->{
                val bell=s.sites.firstOrNull{it.x==x && it.y==y &&
                    it.kind=="alarm" && !it.spent}
                    ?:return s.copy(notice="这里没有仍在警戒的遗迹钟楼")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="需要靠近钟楼机关")
                if(s.tools<=0)return s.copy(notice="拆除钟楼警报需要一套工具")
                next=s.copy(tools=s.tools-1,
                    sites=s.sites.map{if(it.id==bell.id)it.copy(spent=true) else it})
                    .log("player","silence","拆除了警戒钟楼！工具 -1，后续开箱不再召来钟楼追兵")
                noise=1
            }
            "resupply"->{
                val station=s.sites.firstOrNull{it.x==x && it.y==y && it.kind=="supply" && !it.spent}
                    ?:return s.copy(notice="这处补给站已搜刮")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="先靠近补给站")
                next=s.copy(hero=hero.copy(kits=(hero.kits+1).coerceAtMost(5)),
                    bolts=(s.bolts+3).coerceAtMost(12),
                    sites=s.sites.map { if(it.id==station.id)it.copy(spent=true) else it })
                    .log("player","resupply","找到战地补给：药剂+1，弩箭+3（有上限）")
                noise=1
            }
            "fountain"->{
                val spring=s.sites.firstOrNull{it.x==x && it.y==y && it.kind=="fountain" && !it.spent}
                    ?:return s.copy(notice="灵泉力量已经耗尽")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="靠近恢复灵泉")
                if(hero.hp>=10)return s.copy(notice="生命已满，先保留灵泉")
                next=s.copy(hero=hero.copy(hp=(hero.hp+4).coerceAtMost(10)),
                    sites=s.sites.map { if(it.id==spring.id)it.copy(spent=true) else it })
                    .log("player","fountain","灵泉治愈，生命恢复")
            }
            "disarm"->{
                val trap=s.sites.firstOrNull{it.x==x && it.y==y && it.kind=="trap" && !it.spent}
                    ?:return s.copy(notice="附近没有未解除的机关")
                if(!near(hero,x,y) || !s.visible(x,y))return s.copy(notice="需要靠近机关")
                if(s.tools<=0)return s.copy(notice="拆解工具已经用完")
                next=s.copy(sites=s.sites.map{if(it.id==trap.id)it.copy(spent=true) else it},
                    tools=s.tools-1).log("player","disarm","成功拆除地面陷阱")
            }
            "flare"->{
                if(s.flares<=0)return s.copy(notice="照明弹已经用完")
                next=s.copy(flares=s.flares-1,flareX=hero.x,flareY=hero.y,flareTurns=4)
                    .log("player","flare","照明弹照亮周围，但也会引来敌人注意")
                noise=3
            }
            "lure"->{
                if(s.lures<=0)return s.copy(notice="诱饵已经用完")
                if(!s.walk(x,y) || !s.visible(x,y) || distance(hero.x,hero.y,x,y)>4)
                    return s.copy(notice="选择四格内已探索的通路投放诱饵")
                next=s.copy(lures=s.lures-1,lureX=x,lureY=y,lureTurns=4)
                    .log("player","lure","诱饵落地，吸引附近的巡逻者")
            }
            "pickup"->{
                val drop=s.drops.firstOrNull {
                    it.loot.id==lootId && it.x==x && it.y==y && near(hero,it.x,it.y)
                } ?: s.drops.firstOrNull { it.loot.id==lootId && near(hero,it.x,it.y) }
                    ?:return s.copy(notice="找不到这件地面物品")
                if(hero.load+drop.loot.weight>heroCapacity(s))return s.copy(notice="背包容量不足，先舍弃其他物品")
                next=s.copy(hero=hero.copy(bag=hero.bag+drop.loot),drops=s.drops.filterIndexed{index, _ -> index!=s.drops.indexOf(drop)})
                    .log("player","pickup","拾起 "+drop.loot.name)
                noise=1
            }
            "drop"->{
                val item=hero.bag.firstOrNull{it.id==lootId}?:return s.copy(notice="背包里没有这件物品")
                next=s.copy(hero=hero.copy(bag=hero.bag.filterIndexed{index, _ -> index!=hero.bag.indexOf(item)}),
                    drops=s.drops+RelicDrop(hero.x,hero.y,item)).log("player","drop","丢下 "+item.name)
            }
            "swap_loot"->{
                // One-tap swap: drop an existing bag item and pick up a nearby ground treasure atomically.
                val parts=lootId.split("|")
                if(parts.size!=2)return s.copy(notice="无法替换该物品")
                val (pickId, dropId)=parts
                val drop=s.drops.firstOrNull{it.loot.id==pickId && near(hero,it.x,it.y)}
                    ?:return s.copy(notice="地上没有这件宝物")
                val bagIdx=hero.bag.indexOfFirst{it.id==dropId}
                if(bagIdx<0)return s.copy(notice="背包里找不到要替换的物品")
                val removed=hero.bag[bagIdx]
                val newBag=hero.bag.filterIndexed{i,_ -> i!=bagIdx}+drop.loot
                if(newBag.sumOf{it.weight}>heroCapacity(s))return s.copy(notice="替换后仍超过负重上限")
                val dropIdx=s.drops.indexOf(drop)
                val newDrops=s.drops.filterIndexed{i,_ -> i!=dropIdx}+RelicDrop(hero.x,hero.y,removed)
                return reveal(s.copy(hero=hero.copy(bag=newBag),drops=newDrops)
                    .log("player","pickup","换装入包：丢下${removed.name}，装入${drop.loot.name}"))
            }
            "attack"->{
                if(mob==null || !RelicArsenal.canHit(s,x,y))
                    return s.copy(notice="目标不在"+RelicArsenal.label(s.equipped)+"的有效射程，或被阻挡")
                val baseDamage=RelicArsenal.damage(s,mob)
                val markedBonus=if(s.newExpedition && mob.marked) 2 else 0
                val stealthBonus=if(s.newExpedition && (mob.alert==0 || mob.staggered)) 1 else 0
                val comboAlly=if(s.newExpedition) s.allies.firstOrNull { ally ->
                    ally.hp>0 && distance(ally.x,ally.y,mob.x,mob.y)<=2
                } else null
                val comboBonus=if(comboAlly!=null) 2 else 0
                val damage=baseDamage+markedBonus+stealthBonus+comboBonus
                val defeated=mob.hp<=damage
                // An unarmored wanderer can be staggered ONCE by a short blade; dual-strike combos also interrupt.
                val interrupted=(mob.windup && s.equipped=="blade" && mob.kind==0 && !mob.staggered && !defeated) ||
                    (comboAlly!=null && mob.windup && mob.kind<3 && !defeated)
                val style=when {
                    comboAlly!=null -> "combo"
                    markedBonus>0 || stealthBonus>0 -> "crit"
                    else -> s.equipped
                }
                val boltDelta=if(s.equipped=="bow") (if(s.newExpedition && defeated) 0 else -1) else 0
                next=s.copy(impacts=listOf(RelicImpact.onMob(hero, mob, damage, style)),
                    mobs=s.mobs.map{if(it.id==mob.id)it.copy(
                    hp=(it.hp-damage).coerceAtLeast(0),
                    windup=if(interrupted)false else it.windup,
                    staggered=it.staggered || interrupted,
                    marked=false) else it},
                    bolts=(s.bolts+boltDelta).coerceIn(0,12),
                    drops=if(defeated)s.drops+RelicDrop(x,y,RelicArsenal.monsterDrop(s,mob)) else s.drops)
                    .log("player","attack",
                        (if(comboAlly!=null)"✦ 双人合击！" else if(markedBonus>0)"✦ 弱点暴击！" else if(stealthBonus>0)"✦ 突袭暴击！" else "")+
                        RelicArsenal.label(s.equipped)+"造成"+damage+"伤害"+
                        if(defeated)" · 击败"+RelicArsenal.monsterName(mob.kind)+"，掉落战利品！"
                        else if(interrupted)" · 打断蓄力！" else if(mob.windup)" · 对手仍会反击！" else "")
                noise=if(s.equipped=="bow")3 else 2
            }
            "sweep"->{
                // A deliberate anti-surround attack, never an automatic fallback
                // for a failed normal strike. One physical world turn per sweep.
                val targets=RelicArsenal.sweepTargets(s)
                if(s.equipped!="blade")
                    return s.copy(notice="回旋斩仅适用于短剑")
                if(s.turns<s.sweepReadyTurn)
                    return s.copy(notice="回旋斩还需冷却${s.sweepReadyTurn-s.turns}拍")
                if(targets.isEmpty() || !s.newExpedition && targets.size<2)
                    return s.copy(notice="需要附近有守卫才能回旋斩")
                val damageById=targets.associate { it.id to (RelicArsenal.sweepDamage(s,it) + if(s.newExpedition && it.marked) 2 else 0) }
                val killed=targets.filter { it.hp<=damageById.getValue(it.id) }
                next=s.copy(
                    impacts=targets.map { RelicImpact.onMob(hero, it, damageById.getValue(it.id), "sweep") },
                    mobs=s.mobs.map { enemy ->
                        val amount=damageById[enemy.id] ?: 0
                        if(amount<=0) enemy else {
                            val hp=(enemy.hp-amount).coerceAtLeast(0)
                            val shove=s.newExpedition && enemy.kind<3 && hp>0
                            val px=enemy.x+(enemy.x-hero.x)
                            val py=enemy.y+(enemy.y-hero.y)
                            val pushed=shove && s.walk(px,py) &&
                                s.allies.none{it.hp>0 && it.x==px && it.y==py} &&
                                s.mobs.none{it.hp>0 && it.x==px && it.y==py}
                            enemy.copy(hp=hp,x=if(pushed)px else enemy.x,y=if(pushed)py else enemy.y,
                                windup=if(s.newExpedition && enemy.kind<3)false else enemy.windup,
                                staggered=enemy.staggered || s.newExpedition && enemy.windup && enemy.kind<3,
                                marked=false)
                        }
                    },
                    drops=s.drops+killed.map { enemy ->
                        RelicDrop(enemy.x,enemy.y,RelicArsenal.monsterDrop(s,enemy))
                    },
                    sweepReadyTurn=s.turns+3,
                    dodgeReadyTurn=if(s.newExpedition && killed.isNotEmpty()) s.turns else s.dodgeReadyTurn,
                    // A surrounded swordsman receives one guarded incoming strike
                    // during the same world turn, not a permanent shield.
                    guarding=true,
                ).log("player","sweep",
                    "影步回旋斩击中${targets.size}名守卫（伤害 ${damageById.values.joinToString("/")}）"+
                    (if(killed.isNotEmpty())" · 击败${killed.size}名并刷新闪避！" else " · 击退并格挡一次"))
                noise=3
            }
            "weapon_skill"->{
                // x/y carry facing direction (-1,0) etc, never a tapped map target.
                val direction=x to y
                if(s.newExpedition && s.equipped=="blade" && RelicCombatSkills.canWeaponSkill(s,direction))
                    return act(s,"sweep",advanceExtraction=advanceExtraction,autonomousIds=autonomousIds,skipEnemyTurn=skipEnemyTurn)
                if(!RelicCombatSkills.canWeaponSkill(s,direction))
                    return s.copy(notice=RelicCombatSkills.weaponSkillHint(s,direction))
                val targets=RelicCombatSkills.weaponSkillTargets(s,direction)
                val wallSlamIds=mutableSetOf<Int>()
                val damage=targets.associate { enemy ->
                    var dmg=RelicArsenal.damage(s,enemy) + (if(s.newExpedition) 1 else 0) + (if(s.newExpedition && enemy.marked) 2 else 0)
                    if(s.newExpedition && s.equipped=="spear" && enemy.kind<3) {
                        val px=enemy.x+direction.first; val py=enemy.y+direction.second
                        if(!s.walk(px,py)) { dmg+=2; wallSlamIds+=enemy.id }
                    }
                    enemy.id to dmg
                }
                val defeated=targets.filter{it.hp<=damage.getValue(it.id)}
                val boltCost=if(s.equipped=="bow") (if(s.newExpedition && defeated.isNotEmpty()) 1 else 2) else 0
                next=s.copy(
                    impacts=targets.map { RelicImpact.onMob(hero, it, damage.getValue(it.id), if(it.id in wallSlamIds)"crit" else s.equipped) },
                    mobs=s.mobs.map { enemy ->
                        val hit=damage[enemy.id] ?: 0
                        if(hit<=0) enemy else {
                            val hp=(enemy.hp-hit).coerceAtLeast(0)
                            val shove=s.newExpedition && s.equipped=="spear" && enemy.kind<3 && hp>0
                            val px=enemy.x+direction.first; val py=enemy.y+direction.second
                            val pushed=shove && s.walk(px,py) &&
                                s.allies.none{it.hp>0 && it.x==px && it.y==py} &&
                                s.mobs.none{it.hp>0 && it.x==px && it.y==py}
                            val stunned=s.newExpedition && (enemy.id in wallSlamIds || s.equipped=="bow")
                            enemy.copy(hp=hp,
                                x=if(pushed)px else enemy.x, y=if(pushed)py else enemy.y,
                                windup=if(stunned && enemy.kind<3) false else enemy.windup,
                                staggered=enemy.staggered || stunned,
                                marked=if(s.newExpedition && s.equipped=="bow" && hp>0) true else false)
                        }
                    },
                    bolts=(s.bolts-boltCost).coerceIn(0,12),
                    drops=s.drops+defeated.map { RelicDrop(it.x,it.y,RelicArsenal.monsterDrop(s,it)) },
                    sweepReadyTurn=s.turns+3,
                ).log("player","weapon_skill",
                    RelicCombatSkills.weaponSkillName(s)+"命中${targets.size}名敌人"+
                    (if(wallSlamIds.isNotEmpty())" · 撞墙重击眩晕！" else "")+
                    (if(defeated.isNotEmpty())" · 击败${defeated.size}名" else "")+
                    (if(s.equipped=="bow" && s.newExpedition && defeated.isNotEmpty())" · 击杀返还1箭" else if(s.equipped=="bow")" · 弩箭-2" else ""))
                noise=if(s.equipped=="bow")3 else 2
            }
            "profession_skill"->{
                if(!RelicCombatSkills.professionAvailable(s))
                    return s.copy(notice=RelicCombatSkills.professionHint(s))
                next=when(s.profession) {
                    RelicProfession.GUARDIAN->{
                        val adjacent=if(s.newExpedition) s.mobs.filter { it.hp>0 && distance(hero.x,hero.y,it.x,it.y)<=2 } else emptyList()
                        val shocked=if(s.newExpedition) s.mobs.map { enemy ->
                            if(enemy.hp>0 && distance(hero.x,hero.y,enemy.x,enemy.y)<=2) {
                                val hp=(enemy.hp-1).coerceAtLeast(0)
                                val dx=(enemy.x-hero.x).compareTo(0); val dy=(enemy.y-hero.y).compareTo(0)
                                val px=enemy.x+dx; val py=enemy.y+dy
                                val pushed=hp>0 && enemy.kind<3 && s.walk(px,py) &&
                                    s.allies.none{it.hp>0 && it.x==px && it.y==py} &&
                                    s.mobs.none{it.hp>0 && it.x==px && it.y==py}
                                enemy.copy(hp=hp,x=if(pushed)px else enemy.x,y=if(pushed)py else enemy.y,
                                    windup=false,staggered=true)
                            } else enemy
                        } else s.mobs
                        s.copy(
                            hero=hero.copy(hp=(hero.hp+2).coerceAtMost(10)),
                            guarding=true,
                            mobs=shocked,
                            impacts=adjacent.map { RelicImpact.onMob(hero, it, 1, "block") },
                        ).log("player","profession_skill",
                            if(adjacent.isNotEmpty())"守护者铁壁反震：回2血+格挡，震退打断${adjacent.size}名守卫！"
                            else "守护者铁壁反震：恢复2生命，并抵挡一次攻击")
                    }
                    RelicProfession.MEDIC->{
                        val healedAllies=if(s.newExpedition) s.allies.map { ally ->
                            val d=distance(hero.x,hero.y,ally.x,ally.y)
                            when {
                                ally.hp<=0 && d<=2 -> ally.copy(hp=5)
                                ally.hp>0 && d<=3 -> ally.copy(hp=(ally.hp+3).coerceAtMost(10))
                                else -> ally
                            }
                        } else s.allies
                        s.copy(
                            hero=hero.copy(hp=(hero.hp+4).coerceAtMost(10)),
                            allies=healedAllies,
                        ).log("player","profession_skill",
                            if(s.newExpedition && s.allies.isNotEmpty())"医师战地共振：自身+4血，附近队友同步治疗/救起！"
                            else "医师急救：恢复4生命，不消耗药剂")
                    }
                    RelicProfession.SCOUT->{
                        val radius=if(s.newExpedition) 6 else 5
                        val explored=s.seen.toMutableSet()
                        for(dy in -radius..radius)for(dx in -radius..radius) {
                            val px=hero.x+dx
                            val py=hero.y+dy
                            if(abs(dx)+abs(dy)<=radius && s.bounds(px,py))explored+=s.index(px,py)
                        }
                        var markedCount=0
                        val markedMobs=if(s.newExpedition) s.mobs.map { enemy ->
                            if(enemy.hp>0 && distance(hero.x,hero.y,enemy.x,enemy.y)<=radius) {
                                markedCount++
                                enemy.copy(marked=true)
                            } else enemy
                        } else s.mobs
                        s.copy(seen=explored,mobs=markedMobs).log("player","profession_skill",
                            "探路者星脉冲探：揭开${explored.size-s.seen.size}格迷雾"+
                            if(markedCount>0)" · 标记${markedCount}名敌人弱点（下击+2伤）！" else "")
                    }
                }.copy(professionReadyTurn=s.turns+4,
                    professionCharges=if(s.newExpedition) s.professionCharges.coerceAtLeast(1) else s.professionCharges-1)
                noise=if(s.profession==RelicProfession.SCOUT)1 else 0
            }
            "defend"->{
                next=s.copy(guarding=true).log("player","defend","举盾防御，抵消一次来自守卫的伤害")
                noise=0
            }
            "heal"->{
                if(hero.kits<=0 || hero.hp>=10)return s.copy(notice="没有可用的药剂，或生命已满")
                val healAmt=if(s.newExpedition && s.profession==RelicProfession.MEDIC) 7 else 5
                val alliesAfter=if(s.newExpedition && s.profession==RelicProfession.MEDIC) s.allies.map { ally ->
                    if(ally.hp>0 && distance(hero.x,hero.y,ally.x,ally.y)<=2) ally.copy(hp=(ally.hp+3).coerceAtMost(10)) else ally
                } else s.allies
                next=s.copy(hero=hero.copy(hp=(hero.hp+healAmt).coerceAtMost(10),kits=hero.kits-1),allies=alliesAfter)
                    .log("player","heal",if(s.newExpedition && s.profession==RelicProfession.MEDIC)"使用药剂，回复自身与身旁队友生命" else "使用药剂，恢复生命")
            }
            "revive"->{
                val ally=s.allies.firstOrNull{it.id==lootId && it.hp<=0 && near(hero,it.x,it.y)}
                    ?:return s.copy(notice="需要靠近倒地队友")
                if(hero.kits<=0)return s.copy(notice="救援需要一瓶药剂")
                next=s.copy(hero=hero.copy(kits=hero.kits-1,rescues=hero.rescues+1),
                    allies=s.allies.map{if(it.id==ally.id)it.copy(
                        hp=if(s.newExpedition && s.profession==RelicProfession.MEDIC)6 else 4
                    ) else it})
                    .log("player","rescue","成功救起队友 "+ally.id)
            }
            "extract"->{
                if(s.phase==RelicPhase.EXTRACT)return s.copy(notice=if(advanceExtraction)
                    "撤离已启动，继续行动或等待即可" else "撤离进行中 · 留在门边")
                if(!near(hero,s.exitX,s.exitY))return s.copy(notice="还没到撤离门")
                next=s.copy(phase=RelicPhase.EXTRACT,extraction=0)
                    .log("player","extract",if(advanceExtraction)
                        "撤离启动！守住出口${extractionSteps}回合" else "撤离启动 · 留在出口附近")
                noise=2
            }
            "companion_tick" -> {
                if(s.allies.none { it.id in autonomousIds &&
                        RelicCoopTravel.hasPendingStep(s, it) }) return s
                // Keep action ordering for a teammate already in motion, but a
                // local teammate step is not the player's combat/wait turn.
                val tick = s.copy(teamSteps = s.teamSteps + 1)
                val advanced = RelicCoopTravel.advance(tick, autonomousIds, companionOnly=true)
                    .takeUnless { it == tick } ?: s
                return if(s.playerEscaped && advanced!=s) advanceAfterPlayerEscape(advanced) else advanced
            }
            "realtime_tick" -> {
                next=s
                noise=0
            }
            "traverse" -> {
                if(!near(hero,x,y))return s.copy(notice="先靠近通道")
                val destination=RelicExpedition.linkTarget(s,x,y) ?: return s
                if(!s.walk(destination.x,destination.y) ||
                    s.mobs.any{it.hp>0 && it.x==destination.x && it.y==destination.y})return s.copy(notice="出口被守卫堵住了")
                val companions=s.allies.map { ally ->
                    if(ally.hp>0 && distance(hero.x,hero.y,ally.x,ally.y)<=3)
                        ally.copy(x=destination.x,y=destination.y) else ally
                }
                val sites=if(destination.kind=="portal_locked")
                    s.sites.map{if(it.id==destination.id)it.copy(kind="portal") else it} else s.sites
                next=s.copy(hero=hero.copy(x=destination.x,y=destination.y),allies=companions,offsetX=0,offsetY=0,
                    phase=RelicPhase.EXPLORE,extraction=0,sites=sites).log("player","traverse",
                        if(destination.kind=="stairs")"沿楼梯来到另一层" else "穿过传送门")
            }
            "breach" -> {
                val wall=s.sites.firstOrNull{it.kind=="breach" && !it.spent && it.x==x && it.y==y}
                    ?:return s
                if(!near(hero,x,y) || s.tools<=0)return s.copy(notice="靠近裂墙，并准备一份破拆工具")
                next=RelicExpedition.breach(s,wall).copy(tools=s.tools-1)
                    .log("player","breach","炸开了裂墙 · 动静惊动了附近守卫")
                noise=6
            }
            "relic_power" -> next=RelicExpedition.usePower(s) ?: return s.copy(notice="宝物能力当前无法使用")
            "dodge" -> {
                if(s.turns<s.dodgeReadyTurn)return s.copy(notice="闪避还在冷却")
                val dx=x; val dy=y
                val tx=hero.x+dx; val ty=hero.y+dy
                if(abs(dx)+abs(dy)!=1 || !s.walk(tx,ty) ||
                    s.mobs.any{it.hp>0 && it.x==tx && it.y==ty})return s.copy(notice="身前没有闪避空间")
                // Real-time dash can cover 2 clear tiles for crisp dodging out of telegraph zones.
                val tx2=tx+dx; val ty2=ty+dy
                val canTwo=s.newExpedition && s.walk(tx2,ty2) && s.tile(tx,ty)!=2 &&
                    s.mobs.none{it.hp>0 && it.x==tx2 && it.y==ty2} &&
                    s.sites.none{!it.spent && it.kind=="trap" && it.x==tx && it.y==ty}
                val (destX,destY)=if(canTwo) tx2 to ty2 else tx to ty
                val cd=if(s.newExpedition) 2 else 3
                val dashed=s.copy(
                    hero=hero.copy(x=destX,y=destY), offsetX=0, offsetY=0,
                    guarding=true, dodgeReadyTurn=s.turns+cd,
                ).log("player","dodge",if(canTwo)"疾步闪避！" else "侧身闪避！")
                if(skipEnemyTurn) return reveal(dashed)
                return act(s.copy(guarding=true,dodgeReadyTurn=s.turns+cd),"move",tx,ty,
                    autonomousIds=autonomousIds,advanceExtraction=advanceExtraction)
            }
            "wait"->next=s.log("player","wait",if(s.phase==RelicPhase.DOWNED)"倒地等待救援" else "原地观察")
            else->return s.copy(notice="无效行动")
        }
        if(skipEnemyTurn) {
            // Real-time action mode: player movement/attacks resolve immediately while enemyTurn ticks on realtime_tick.
            var immediate=reveal(next)
            if(noise>=3) {
                immediate=immediate.copy(mobs=immediate.mobs.map { m ->
                    if(m.hp>0 && distance(m.x,m.y,immediate.hero.x,immediate.hero.y)<=4+noise) m.copy(alert=4) else m
                })
            }
            if(immediate.hero.hp<=0 && immediate.phase!=RelicPhase.DOWNED) {
                immediate=immediate.copy(phase=RelicPhase.DOWNED,extraction=0,downTurns=0,
                    hero=immediate.hero.copy(downs=immediate.hero.downs+1))
                    .log("player","down","玩家倒地！等待队友救援")
            }
            return immediate
        }
        next=reveal(next.copy(turns=s.turns+1))
        next=alliesTurn(next,autonomousIds)
        next=RelicCoopTravel.advance(next,autonomousIds)
        next=enemyTurn(next,noise)
        next=next.copy(flareTurns=(next.flareTurns-1).coerceAtLeast(0),
            lureTurns=(next.lureTurns-1).coerceAtLeast(0),guarding=false)
        if(next.hero.hp<=0 && next.phase!=RelicPhase.DOWNED) {
            next=next.copy(phase=RelicPhase.DOWNED,extraction=0,downTurns=0,hero=next.hero.copy(downs=next.hero.downs+1))
                .log("player","down","玩家倒地！等待队友救援")
        }
        if(next.phase==RelicPhase.DOWNED) {
            if(next.hero.hp>0)next=next.copy(phase=RelicPhase.EXPLORE,downTurns=0)
                .log("player","revived","队友救援成功")
            else {
                next=next.copy(downTurns=next.downTurns+1)
                val maxDown=if(next.newExpedition) 6 else 4
                if(next.downTurns>=maxDown)return fail(next,"救援超时")
            }
        }
        if(advanceExtraction && next.phase==RelicPhase.EXTRACT && next.hero.hp>0 && action!="extract") {
            next=next.copy(extraction=next.extraction+1)
            if(next.extraction>=extractionSteps)return advanceAfterPlayerEscape(next.copy(playerEscaped=true)
                .log("player","escape","玩家已成功撤离，队友仍可独立撤离"), enemyActs=false)
        }
        return next
    }
    private fun alliesTurn(original:RelicRun,autonomousIds:Set<String>):RelicRun {
        var s=original
        val done=mutableListOf<RelicActor>()
        for(friend in s.allies) {
            var a=friend
            if(a.hp<=0 || a.id in autonomousIds){done+=a;continue}
            val nearThreat=s.mobs.firstOrNull{it.hp>0 && near(a,it.x,it.y)}
            when {
                s.hero.hp<=0 && a.kits>0 && near(a,s.hero.x,s.hero.y)->{
                    a=a.copy(kits=a.kits-1,rescues=a.rescues+1)
                    s=s.copy(hero=s.hero.copy(hp=4)).log(a.id,"rescue","队友 "+a.id+" 救起玩家")
                }
                a.hp<=3 && a.kits>0->{
                    a=a.copy(hp=(a.hp+5).coerceAtMost(10),kits=a.kits-1)
                    s=s.log(a.id,"heal","队友 "+a.id+" 使用治疗药剂")
                }
                nearThreat!=null->{
                    s=s.copy(impacts=s.impacts+RelicImpact.onMob(a, nearThreat, 2, "blade"),
                        mobs=s.mobs.map{if(it.id==nearThreat.id)
                        it.copy(hp=(it.hp-2).coerceAtLeast(0)) else it})
                        .log(a.id,"attack","队友 "+a.id+" 掩护攻击")
                }
                else -> {
                    // No plan means no chosen destination or chest-opening permission.
                    // RelicCoopTravel alone executes the character's explicit plan.
                    // Never mint loot or silently choose a route for an idle companion.
                }
            }
            done+=a
        }
        return s.copy(allies=done)
    }
    /** Priest and sentinel threaten a two-tile straight lane, never through walls.
     * Other enemies remain adjacent melee. The warning happens a full turn first. */
    fun enemyThreatRange(m:RelicMob):Int=if(m.kind>=2)2 else 1
    fun canEnemyStrike(s:RelicRun,m:RelicMob,actor:RelicActor):Boolean {
        val d=distance(m.x,m.y,actor.x,actor.y)
        if(d<1 || d>enemyThreatRange(m))return false
        if(d==1)return true
        if(m.x!=actor.x && m.y!=actor.y)return false
        val middleX=(m.x+actor.x)/2
        val middleY=(m.y+actor.y)/2
        return s.walk(middleX,middleY)
    }
    private fun enemyTurn(original:RelicRun,noise:Int):RelicRun {
        var s=original
        val alive=mutableListOf<RelicMob>()
        for(m in s.mobs) {
            if(m.hp<=0 || s.newExpedition && s.impacts.any {
                it.target=="mob:"+m.id && it.style=="sweep" && (it.x!=m.x || it.y!=m.y)
            }){alive+=m;continue}
            val targets=(listOfNotNull(s.hero.takeUnless { s.playerEscaped })+s.allies)
                .filter{it.hp>0 && it.id !in s.escapedAllies}
            val nearest=targets.minByOrNull{distance(m.x,m.y,it.x,it.y)}
            if(nearest==null){alive+=m;continue}
            val playerDistance=distance(m.x,m.y,nearest.x,nearest.y)
            val decoy=s.lureTurns>0 && s.lureX>=0 && s.lureY>=0 &&
                distance(m.x,m.y,s.lureX,s.lureY)<=7 && playerDistance>2
            val target=if(decoy)RelicActor("decoy",s.lureX,s.lureY)else nearest
            val d=distance(m.x,m.y,target.x,target.y)
            if(m.windup) {
                if(decoy) {
                    alive+=m.copy(windup=false,alert=4)
                    s=s.log("world","clue","怪物转而扑向诱饵，攻击落空")
                    continue
                }
                if(canEnemyStrike(s,m,target)) {
                    val rawDamage=if(s.newExpedition) {
                        val base=when(m.kind){0->1;1->2;2->2;else->3}
                        (base + when(s.difficulty){RelicDifficulty.EASY,RelicDifficulty.BASIC->-1;RelicDifficulty.NORMAL,RelicDifficulty.HARD->0;RelicDifficulty.NIGHTMARE->1;RelicDifficulty.HELL->2}).coerceAtLeast(1)
                    } else (m.kind+1+s.difficulty.incomingDamage).coerceAtLeast(1)
                    val protector=if(target.id=="player")s.allies.firstOrNull { ally ->
                        ally.id==s.guardedBy && ally.hp>0 &&
                            distance(ally.x,ally.y,s.hero.x,s.hero.y)<=2
                    } else null
                    val blocked=s.guarding || protector!=null
                    val damage=if(target.id=="player" && blocked)
                        (rawDamage-if(s.newExpedition && s.guarding)rawDamage else 3)
                            .coerceAtLeast(0) else rawDamage
                    if(target.id=="player") {
                        s=s.copy(hero=s.hero.copy(hp=(s.hero.hp-damage).coerceAtLeast(0)),
                            guarding=false,guardedBy="")
                        if(protector!=null)s=s.copy(allies=s.allies.map { ally ->
                            if(ally.id==protector.id)ally.copy(hp=(ally.hp-1).coerceAtLeast(0))
                            else ally
                        })
                    } else s=s.copy(allies=s.allies.map{if(it.id==target.id)
                        it.copy(hp=(it.hp-damage).coerceAtLeast(0),
                            downs=it.downs+if(it.hp>0 && it.hp<=damage)1 else 0) else it})
                    s=s.copy(impacts=s.impacts+RelicImpact.onActor(m, target, damage) +
                        listOfNotNull(protector?.let { RelicImpact.onActor(m, it, 1) }))
                        .log(target.id,if(damage==0)"block" else "hurt",
                        if(protector!=null)protector.id+"挡在玩家前面反震守卫，自己受伤1点，玩家受到"+damage+"点伤害"
                        else if(damage==0)"成功格挡"+RelicArsenal.monsterName(m.kind)+"的攻击"
                        else "敌人击中 "+target.id+"，伤害"+damage)
                    alive+=m.copy(windup=false,alert=3,staggered=m.staggered || (s.newExpedition && protector!=null))
                    continue
                }
                alive+=m.copy(windup=false,alert=3)
                continue
            }
            val alert=if(decoy || d<=3 || noise>0 && d<=4+noise)4 else (m.alert-1).coerceAtLeast(0)
            if(d in 3..5 && s.turns%4==0 && noise==0)
                s=s.log("world","clue","迷雾里传来拖曳脚步声")
            if(decoy && d<=1) {
                alive+=m.copy(alert=4,windup=false)
                continue
            }
            if(canEnemyStrike(s,m,target)) {
                alive+=m.copy(alert=4,windup=true)
                s=s.log("world","warning",RelicArsenal.monsterName(m.kind)+
                    "正在蓄力！"+(if(enemyThreatRange(m)==2)"直线两格内危险；" else "")+
                    "快闪避或格挡")
            } else if(alert>0) {
                val step=path(s,m.x,m.y,target.x,target.y)
                if(step!=null && (step.first!=target.x || step.second!=target.y) &&
                    alive.none{it.hp>0 && it.x==step.first && it.y==step.second}) {
                    // Kind 0 (Cave Stalker) lunges and readies a quick pounce immediately when closing in.
                    val movedMob=m.copy(x=step.first,y=step.second,alert=alert)
                    val lungeWindup=s.newExpedition && m.kind==0 && !decoy && canEnemyStrike(s,movedMob,target)
                    alive+=if(lungeWindup) movedMob.copy(windup=true) else movedMob
                } else alive+=m.copy(alert=alert)
            } else alive+=m
        }
        return s.copy(mobs=alive)
    }
    fun canStep(s:RelicRun,x:Int,y:Int,nx:Int,ny:Int):Boolean {
        val dx=abs(nx-x); val dy=abs(ny-y)
        return s.walk(nx,ny) && (dx+dy==1 ||
            s.newExpedition && dx==1 && dy==1 && s.walk(x,ny) && s.walk(nx,y))
    }
    fun adjacentSteps(s:RelicRun,x:Int,y:Int):List<Pair<Int,Int>> =
        if(!s.newExpedition)listOf(x+1 to y,x-1 to y,x to y+1,x to y-1)
        else (-1..1).flatMap { dy -> (-1..1).map { dx -> x+dx to y+dy } }
            .filter { (nx,ny) -> canStep(s,x,y,nx,ny) }

    /** Shortest passable step. No teleporting through terrain. */
    fun path(s:RelicRun,sx:Int,sy:Int,tx:Int,ty:Int):Pair<Int,Int>? {
        if(!s.bounds(sx,sy) || !s.bounds(tx,ty))return null
        val start=s.index(sx,sy);val parent=IntArray(s.w*s.h){-1}
        val queue=java.util.ArrayDeque<Int>();queue.add(start);parent[start]=start
        var end=-1
        while(queue.isNotEmpty()) {
            val p=queue.removeFirst();val x=p%s.w;val y=p/s.w
            if(distance(x,y,tx,ty)<=if(s.walk(tx,ty))0 else 1){end=p;break}
            for((nx,ny) in adjacentSteps(s,x,y)) {
                if(!s.bounds(nx,ny) || !s.walk(nx,ny))continue
                val ix=s.index(nx,ny)
                if(parent[ix]!=-1)continue
                parent[ix]=p;queue.add(ix)
            }
        }
        if(end<0 || end==start)return null
        var current=end
        while(parent[current]!=start && parent[current]!=current)current=parent[current]
        return current%s.w to current/s.w
    }
    /** The player's successful countdown opens a continuing teammate-only stage.
     * Only participants who actually reach the exit are marked safe, permanently.
     * Settlement happens once all companions have escaped or are downed. */
    fun advanceAfterPlayerEscape(s:RelicRun, enemyActs:Boolean=true):RelicRun {
        if(!s.playerEscaped || s.phase!=RelicPhase.EXTRACT)return s
        var next=s.copy(coopPlans=s.coopPlans.filterValues {
            it.kind !in setOf("regroup","cover","deliver","rescue")
        })
        fun markArrivals() {
            for(a in next.allies.filter { it.id !in next.escapedAllies && allyReadyToExtract(next,it) }) {
                next=next.copy(escapedAllies=next.escapedAllies+a.id,coopPlans=next.coopPlans-a.id)
                    .log(a.id,"escape",a.id+" 成功撤离")
            }
        }
        markArrivals()
        if(enemyActs && next.allies.any { it.hp>0 && it.id !in next.escapedAllies }) {
            next=enemyTurn(next,0)
            markArrivals()
        }
        if(next.allies.any { it.hp>0 && it.id !in next.escapedAllies })return next
        val escaped=next.allies.filter { it.id in next.escapedAllies }
        val abandoned=next.allies.filterNot { it.id in next.escapedAllies }
        val saved=next.hero.bag+escaped.flatMap { it.bag }
        val lost=abandoned.flatMap { it.bag }+next.drops.map { it.loot }
        next=next.copy(phase=RelicPhase.SUCCESS,secured=saved,lost=lost)
        for(a in abandoned)next=next.log(a.id,"left",a.id+" 未成功撤离")
        return next.log("world","settled","撤离结算：带回"+saved.size+"件宝物")
    }
    private fun fail(s:RelicRun,why:String):RelicRun {
        val lost=s.carried+s.drops.map{it.loot}
        return s.copy(phase=RelicPhase.FAILURE,secured=emptyList(),lost=lost)
            .log("player","failure",why+"，遗失"+lost.size+"件本局宝物")
    }
    fun abandon(s:RelicRun):RelicRun=if(s.phase in listOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))
        if(s.playerEscaped) s else fail(s,"中途放弃") else s
}
