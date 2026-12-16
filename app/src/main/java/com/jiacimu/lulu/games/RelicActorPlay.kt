package com.jiacimu.lulu.games

import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import android.content.Context
import com.jiacimu.lulu.ai.ToolDecision
import com.jiacimu.lulu.data.CharacterDevelopmentStore
import com.jiacimu.lulu.data.CharacterProfileSchema
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.CharacterSocialRelationship
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Role-owned choices; no automatic following, combat preference or invented success. */
internal object RelicActorPlay {
    private val live = setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)
    fun acted(s: RelicRun, id: String) = s.events.any {
        it.who == id && it.action == "decision" &&
            it.turn == s.turns && it.teamStep == s.teamSteps
    }

    fun options(s: RelicRun, id: String): List<IslandActorOption> {
        val a = s.allies.firstOrNull { it.id == id && it.hp > 0 } ?: return emptyList()
        if (s.phase !in live || id in s.escapedAllies) return emptyList()
        val result = mutableListOf(IslandActorOption("none", "观察或交谈", "none"))
        if(id in s.coopPlans)
            result += IslandActorOption("stop_travel","主动停止自己之前选择的合作行程","stop_travel")
        // Marking a chest for the player is a conversation-level promise, not an
        // extra physical move. The player may ask even after this turn's move.
        for (chest in s.chests.filter { !it.opened && s.visible(it.x,it.y) &&
                it.id !in s.playerChestMarks }.take(8)) {
            result += IslandActorOption("reserve:"+chest.id,
                "把坐标("+chest.x+","+chest.y+")的"+chest.tier.label+"宝箱标记留给玩家亲自开启","reserve",
                chest.x,chest.y)
        }
        // Choosing a future goal is a conversation decision, not a second
        // physical move; the player may change plans even after this turn's action.
        if(s.hero.hp>0 && s.coopPlans[id]?.kind!="regroup" &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)>1)
            result += IslandActorOption("plan_regroup",
                "现在决定下回合起向玩家集合，停止原来的同行路线","plan_regroup")
        if(s.coopPlans[id]?.kind!="exit" && RelicCoopTravel.canPlanExit(s,a))
            result += IslandActorOption("plan_exit",
                "带着战利品沿已探明路线去撤离门，玩家已撤离时自己到门口即可成功撤离",
                "plan_exit",s.exitX,s.exitY)
        for(mob in s.mobs.filter { it.hp>0 && s.visible(it.x,it.y) &&
            !(s.coopPlans[id]?.kind=="support" && s.coopPlans[id]?.targetId==it.id) }.take(7)) {
            result += IslandActorOption("plan_support:"+mob.id,
                "现在改为追踪"+RelicArsenal.monsterName(mob.kind)+"，下一回合开始支援玩家",
                "plan_support",mob.x,mob.y)
        }
        for(chest in s.chests.filter { !it.opened && s.visible(it.x,it.y) &&
            it.id !in s.playerChestMarks &&
            !(s.coopPlans[id]?.kind=="chest" && s.coopPlans[id]?.targetId==it.id)
            }.take(7)) {
            result += IslandActorOption("plan_chest:"+chest.id,
                "现在决定去查看"+chest.tier.label+"宝箱，之后亲自判断是否开箱",
                "plan_chest",chest.x,chest.y)
        }
        if(s.hero.hp<=0 && a.kits>0 && s.coopPlans[id]?.kind!="rescue" &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)>1)
            result += IslandActorOption("plan_rescue",
                "玩家倒地，你决定下回合开始赶去救援，但本回合不会多移动","plan_rescue")
        // A single character-owned decision can specify a complete delivery goal.
        // Continuing it later uses legal game turns, not an AI call per tile.
        if(s.hero.hp>0)for(item in a.bag.take(6)) {
            if(s.coopPlans[id]?.kind!="deliver" ||
                s.coopPlans[id]?.itemId!=item.id) {
                result += IslandActorOption("plan_deliver:"+item.id,
                    "主动把自己背包的"+item.name+"带到玩家身边交给她；沿真实路线行动，玩家背包满了就暂时自己保管",
                    "plan_deliver")
            }
        }
        if (acted(s, id)) return if(s.playerEscaped) result.filterNot { it.kind in
            setOf("plan_regroup","plan_rescue","plan_deliver") } else result
        // The character may choose to help solve real mechanisms, never an
        // automatic script on the owner's behalf.
        for(site in s.sites.filter { !it.spent &&
            it.kind in setOf("lens","seal_switch") && s.visible(it.x,it.y) &&
            RelicEscapeRules.distance(a.x,a.y,it.x,it.y)<=1 }) {
            result+=when(site.kind) {
                "lens" -> IslandActorOption("lens:"+site.id,
                    "主动校准附近的观测镜，帮助队伍揭开真实迷雾","lens",site.x,site.y)
                else -> IslandActorOption("switch:"+site.id,
                    "主动转动已发现的机关，打开对应封门捷径","switch",site.x,site.y)
            }
        }
        if (s.hero.hp > 0) {
            s.drops.asSequence().filter { drop ->
                s.visible(drop.x, drop.y) &&
                    RelicEscapeRules.distance(a.x, a.y, drop.x, drop.y) <= 1 &&
                    a.load + drop.loot.weight <= RelicEscapeRules.CAPACITY
            }.take(6).forEach { drop ->
                result += IslandActorOption("pickup:${drop.loot.id}",
                    "捡起地上的${drop.loot.name}放进自己的背包，可负责带出或随后转交",
                    "pickup", drop.x, drop.y)
            }
        }
        if (s.hero.hp>0 && RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)<=(if(s.newExpedition)8 else 2)) {
            if(s.guardedBy!=id && s.coopPlans[id]?.kind!="cover")
                result += IslandActorOption("guard_player","到玩家身边掩护，代挡守卫的攻击","guard_player")
        }
        if(s.hero.hp<=0 && a.kits>0 &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y) in 2..10) {
            val step=RelicEscapeRules.path(s,a.x,a.y,s.hero.x,s.hero.y)
            if(step!=null && RelicCoopTravel.moveStep(s,id,step.first,step.second)!=null)
                result += IslandActorOption("rush_rescue",
                    "玩家倒地，主动赶去救援；到达附近后用掉自己的药剂",
                    "rush_rescue",s.hero.x,s.hero.y)
        }
        if (s.hero.hp>0 &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y) in 3..9) {
            val step=RelicEscapeRules.path(s,a.x,a.y,s.hero.x,s.hero.y)
            if(step!=null && !(step.first==s.hero.x && step.second==s.hero.y) &&
                s.mobs.none { it.hp>0 && it.x==step.first && it.y==step.second } &&
                s.allies.none { it.id!=id && it.hp>0 &&
                    it.x==step.first && it.y==step.second })
                result += IslandActorOption("regroup","自己决定向玩家集合，往后随游戏回合合法靠近","regroup",
                    s.hero.x,s.hero.y)
        }
        if (RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)<=1) {
            for (item in a.bag.filter { item ->
                s.hero.load+item.weight<=RelicEscapeRules.heroCapacity(s) }.take(4))
                result += IslandActorOption("share:"+item.id,
                    "将自己背包的"+item.name+"交给玩家，真实转移背包物品","share")
        }
        for(chest in s.chests.filter { !it.opened && it.id !in s.playerChestMarks &&
            s.visible(it.x,it.y) &&
            RelicEscapeRules.distance(a.x,a.y,it.x,it.y) in 2..10 }.take(5)) {
            val step=RelicEscapeRules.path(s,a.x,a.y,chest.x,chest.y)
            if(step!=null && !(step.first==s.hero.x && step.second==s.hero.y) &&
                s.mobs.none { it.hp>0 && it.x==step.first && it.y==step.second } &&
                s.allies.none { it.id!=id && it.hp>0 &&
                    it.x==step.first && it.y==step.second })
                result += IslandActorOption("approach_chest:"+chest.id,
                    "自己去找"+chest.tier.label+"宝箱；抵达后再自行决定开箱或留给玩家",
                    "approach_chest",chest.x,chest.y)
        }
        for(mob in s.mobs.filter { it.hp>0 && s.visible(it.x,it.y) &&
            RelicEscapeRules.distance(a.x,a.y,it.x,it.y) in 2..9 }.take(5)) {
            val step=RelicEscapeRules.path(s,a.x,a.y,mob.x,mob.y)
            if(step!=null && !(step.first==s.hero.x && step.second==s.hero.y) &&
                s.mobs.none { it.hp>0 && it.x==step.first && it.y==step.second } &&
                s.allies.none { it.id!=id && it.hp>0 && it.x==step.first && it.y==step.second })
                result += IslandActorOption("support:"+mob.id,
                    "赶去帮助玩家围攻"+RelicArsenal.monsterName(mob.kind)+"，仅走合法一步","support",
                    mob.x,mob.y)
        }
        for ((x, y) in listOf(a.x+1 to a.y, a.x-1 to a.y, a.x to a.y+1, a.x to a.y-1)) {
            if (!s.bounds(x, y)) continue
            val enemy=s.mobs.firstOrNull { it.hp>0 && it.x==x && it.y==y }
            if (enemy!=null) {
                result += IslandActorOption("attack:$x:$y", "攻击($x,$y)的守卫，造成2点伤害", "attack", x, y)
                if(enemy.windup) result += IslandActorOption("interrupt:$x:$y",
                    "牵制打断该守卫本回合的蓄力，造成1点伤害（放弃高伤害换队伍安全）",
                    "interrupt",x,y)
            } else if (s.walk(x, y) && !(s.hero.x == x && s.hero.y == y) &&
                s.allies.none { it.id != id && it.hp > 0 && it.x == x && it.y == y }) {
                result += IslandActorOption("move:$x:$y", "走到($x,$y)", "move", x, y)
                if(s.sites.any { it.kind=="echo" && !it.spent && it.x==x && it.y==y })
                    result += IslandActorOption("sneak:$x:$y",
                        "轻声越过共鸣石板，不惊动附近的巡逻者","sneak",x,y)
            }
        }
        s.chests.filter { !it.opened && it.id !in s.playerChestMarks && s.visible(it.x,it.y) &&
            RelicEscapeRules.distance(a.x,a.y,it.x,it.y) <= 1 &&
            a.load + it.tier.weight <= RelicEscapeRules.CAPACITY }.forEach {
            result += IslandActorOption("open:${it.x}:${it.y}", "打开${it.tier.label}宝箱(${it.x},${it.y})", "open", it.x, it.y)
        }
        if (a.kits > 0 && a.hp < 10)
            result += IslandActorOption("heal", "使用自己的药剂治疗自己", "heal")
        if (a.kits>0 && s.hero.hp in 1..5 &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)<=1)
            result += IslandActorOption("aid_player",
                "战地救护：消耗自己1瓶药剂，为附近受伤玩家恢复4点生命", "aid_player")
        if (a.kits > 0 && s.hero.hp <= 0 &&
            RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y) <= 1)
            result += IslandActorOption("rescue", "消耗自己的药剂救起玩家", "rescue")
        return if(s.playerEscaped) result.filterNot { it.kind in
            setOf("regroup","guard_player","share","aid_player","rescue","rush_rescue","plan_regroup","plan_rescue","plan_deliver") }
            else result
    }

    fun apply(s: RelicRun, id: String, choice: IslandActorChoice): RelicRun? {
        if (id in s.escapedAllies || s.phase !in live) return null
        if (choice.autonomousRelicStep) {
            if (s.phase !in live || choice.actionId == "none") return null
            // A committed independent action gets its own clock slot, not a
            // free player turn. Validate against the latest board atomically.
            val next=apply(s.copy(teamSteps = s.teamSteps + 1), id,
                choice.copy(autonomousRelicStep = false)) ?: return null
            return if(s.playerEscaped) RelicEscapeRules.advanceAfterPlayerEscape(next) else next
        }
        if (acted(s, id) && !choice.actionId.startsWith("reserve:") &&
            choice.actionId!="stop_travel" && !choice.actionId.startsWith("plan_")) return null
        if(s.playerEscaped && choice.actionId.startsWith("plan_") &&
            options(s,id).none { it.id==choice.actionId })return null
        if(choice.actionId=="stop_travel")return RelicCoopTravel.cancel(s,id,choice.speech)
        if(choice.actionId.startsWith("plan_"))
            return RelicCoopTravel.choose(s,id,choice.actionId,choice.speech)
        val a = s.allies.firstOrNull { it.id == id && it.hp > 0 } ?: return null
        val option = options(s,id).firstOrNull { it.id == choice.actionId } ?: return null
        var actor = a
        var next = s
        val outcome = when (option.kind) {
            "none" -> "观察现场"
            "lens" -> {
                next=RelicSiteInteractions.observeLens(s,id,option.x,option.y)
                    ?:return null
                "选择校准观测镜，已揭开可见地图"
            }
            "switch" -> {
                next=RelicSiteInteractions.unseal(s,id,option.x,option.y)
                    ?:return null
                "亲自启动封门机关，石门已真正打开"
            }
            "guard_player" -> {
                if(RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)<=2) {
                    next=s.copy(guardedBy=id)
                    "已在玩家身边掩护，准备代挡守卫"
                } else "决定向玩家靠近，抵达后接手掩护"
            }
            "reserve" -> {
                val chest=s.chests.firstOrNull { !it.opened && it.x==option.x && it.y==option.y }
                    ?:return null
                next=s.copy(playerChestMarks=s.playerChestMarks+chest.id)
                "将"+chest.tier.label+"宝箱留给玩家开启"
            }
            "pickup" -> {
                val drop = s.drops.firstOrNull { "pickup:${it.loot.id}" == option.id } ?: return null
                actor = a.copy(bag = a.bag + drop.loot)
                next = s.copy(drops = s.drops.filterNot { it.loot.id == drop.loot.id })
                "拾起${drop.loot.name}，放进自己的背包"
            }
            "share" -> {
                val item=a.bag.firstOrNull { "share:"+it.id==option.id } ?:return null
                if(RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)>1 ||
                    s.hero.load+item.weight>RelicEscapeRules.heroCapacity(s))return null
                actor=a.copy(bag=a.bag.filterNot { it.id==item.id })
                next=s.copy(hero=s.hero.copy(bag=s.hero.bag+item))
                "亲手将"+item.name+"交给玩家背包"
            }
            "rush_rescue" -> {
                if(a.kits<=0 || s.hero.hp>0)return null
                val step=RelicEscapeRules.path(s,a.x,a.y,s.hero.x,s.hero.y) ?:return null
                val moved=RelicCoopTravel.moveStep(s,id,step.first,step.second) ?:return null
                next=moved
                actor=moved.allies.first { it.id==id }
                "自己决定赶去救玩家，前进一步到("+actor.x+","+actor.y+")"
            }
            "regroup" -> {
                val step=RelicEscapeRules.path(s,a.x,a.y,s.hero.x,s.hero.y) ?:return null
                if(s.hero.x==step.first && s.hero.y==step.second ||
                    s.mobs.any { it.hp>0 && it.x==step.first && it.y==step.second } ||
                    s.allies.any { it.id!=id && it.hp>0 &&
                        it.x==step.first && it.y==step.second })return null
                val moved=RelicCoopTravel.moveStep(s,id,step.first,step.second) ?:return null
                next=moved
                actor=moved.allies.first { it.id==id }
                "自己走向玩家，前进一步到("+step.first+","+step.second+")"
            }
            "approach_chest" -> {
                val chest=s.chests.firstOrNull { !it.opened && it.x==option.x && it.y==option.y }
                    ?:return null
                val step=RelicEscapeRules.path(s,a.x,a.y,chest.x,chest.y) ?:return null
                if(s.hero.x==step.first && s.hero.y==step.second ||
                    s.mobs.any { it.hp>0 && it.x==step.first && it.y==step.second } ||
                    s.allies.any { it.id!=id && it.hp>0 &&
                        it.x==step.first && it.y==step.second })return null
                val moved=RelicCoopTravel.moveStep(s,id,step.first,step.second) ?:return null
                next=moved
                actor=moved.allies.first { it.id==id }
                "自己选择去找宝箱，前进到("+step.first+","+step.second+")"
            }
            "support" -> {
                val enemy=s.mobs.firstOrNull { it.hp>0 && it.x==option.x && it.y==option.y }
                    ?:return null
                val step=RelicEscapeRules.path(s,a.x,a.y,enemy.x,enemy.y) ?:return null
                if(s.mobs.any { it.hp>0 && it.x==step.first && it.y==step.second } ||
                    s.allies.any { it.id!=id && it.hp>0 && it.x==step.first && it.y==step.second } ||
                    s.hero.x==step.first && s.hero.y==step.second)return null
                val moved=RelicCoopTravel.moveStep(s,id,step.first,step.second) ?:return null
                next=moved
                actor=moved.allies.first { it.id==id }
                "主动去支援围攻"+RelicArsenal.monsterName(enemy.kind)+
                    "，前进到("+step.first+","+step.second+")"
            }
            "move", "sneak" -> {
                val quiet=option.kind=="sneak"
                val moved=RelicCoopTravel.moveStep(s,id,option.x,option.y,
                    silent=quiet) ?:return null
                actor=moved.allies.first { it.id==id }
                next=moved
                val damage=(a.hp-actor.hp).coerceAtLeast(0)
                (if(quiet)"轻声前进到(" else "前进到(")+option.x+","+option.y+")"+
                    if(damage>0)"，地形伤害"+damage else ""
            }
            "attack", "interrupt" -> {
                val enemy=s.mobs.firstOrNull { it.hp>0 && it.x==option.x && it.y==option.y }
                    ?:return null
                if(option.kind=="interrupt" && !enemy.windup)return null
                val nearHero=s.newExpedition && s.hero.hp>0 &&
                    RelicEscapeRules.distance(s.hero.x,s.hero.y,enemy.x,enemy.y)<=2
                val baseDmg=if(option.kind=="interrupt") (if(s.newExpedition) 2 else 1)
                    else if(s.newExpedition) (3 + if(s.weapon>=2) 1 else 0) else 2
                val comboBonus=if(nearHero) 2 else 0
                val markBonus=if(s.newExpedition && enemy.marked) 2 else 0
                val damage=baseDmg+comboBonus+markBonus
                val defeated=enemy.hp<=damage
                val interrupts=option.kind=="interrupt" || (nearHero && enemy.windup && enemy.kind<3)
                next=s.copy(
                    impacts=s.impacts+RelicImpact.onMob(a, enemy, damage, if(nearHero)"combo" else "blade"),
                    mobs=s.mobs.map { if(it.id==enemy.id)
                        it.copy(hp=(it.hp-damage).coerceAtLeast(0),
                            windup=if(interrupts)false else it.windup,
                            staggered=it.staggered || interrupts,
                            marked=false) else it },
                    drops=if(defeated) s.drops+RelicDrop(enemy.x,enemy.y,
                        RelicArsenal.monsterDrop(s,enemy)) else s.drops,
                )
                (if(nearHero)"✦ 与玩家触发双人合击" else if(option.kind=="interrupt")"牵制打断蓄力" else "攻击守卫")+
                    "，造成"+damage+"点伤害"+
                    if(defeated)"，敌人倒下，真实掉落一件战利品" else ""
            }
            "open" -> {
                val chest = s.chests.first { !it.opened && it.x == option.x && it.y == option.y }
                val loot = RelicEscapeRules.treasure(s,chest)
                actor = a.copy(bag=a.bag+loot)
                next = s.copy(chests=s.chests.map { if (it.id == chest.id) it.copy(opened=true) else it })
                "打开宝箱，${loot.name}放入自己的背包"
            }
            "heal" -> {
                actor = a.copy(hp=(a.hp+5).coerceAtMost(10),kits=a.kits-1)
                "使用药剂治疗自己"
            }
            "aid_player" -> {
                if(s.hero.hp<=0 || s.hero.hp>5 || a.kits<=0 ||
                    RelicEscapeRules.distance(a.x,a.y,s.hero.x,s.hero.y)>1)return null
                actor=a.copy(kits=a.kits-1)
                next=s.copy(hero=s.hero.copy(hp=(s.hero.hp+4).coerceAtMost(10)))
                "战地救护：消耗1瓶药剂，玩家生命恢复4点"
            }
            "rescue" -> {
                actor = a.copy(kits=a.kits-1,rescues=a.rescues+1)
                next = s.copy(hero=s.hero.copy(hp=4),phase=RelicPhase.EXPLORE,downTurns=0)
                "救起玩家"
            }
            else -> return null
        }
        val seen = next.seen.toMutableSet()
        for (dy in -3..3) for (dx in -3..3)
            if (kotlin.math.abs(dx)+kotlin.math.abs(dy) <= 3 && next.bounds(actor.x+dx,actor.y+dy))
                seen += next.index(actor.x+dx,actor.y+dy)
        next = next.copy(allies=next.allies.map { if (it.id == id) actor else it },seen=seen)
            .log(id, "decision", outcome)
        if (choice.speech.isNotBlank()) next = next.log(id, "speech", choice.speech)
        return RelicCoopTravel.afterChoice(s,next,id,option)
    }

    fun facts(s: RelicRun,id: String,heard: String): String = JSONObject()
        .put("game","迷雾摸金").put("turn",s.turns).put("phase",s.phase.name)
        .put("self",s.allies.first { it.id == id }.json())
        .put("player",s.hero.json()).put("playerEscaped",s.playerEscaped)
        .put("escapedAllies",JSONArray(s.escapedAllies.toList())).put("exit",
            RelicObjectiveGuide.visibleExit(s)?.let { JSONArray(listOf(it.x,it.y)) } ?: JSONObject.NULL)
        .put("playerGuardedBy",s.guardedBy)
        .put("playerChestMarks",JSONArray(s.playerChestMarks.sorted()))
        .put("currentCoopPlan",s.coopPlans[id]?.json() ?: JSONObject.NULL)
        .put("readyToExtract",RelicObjectiveGuide.visibleExit(s) != null &&
            RelicEscapeRules.allyReadyToExtract(s,s.allies.first { it.id == id }))
        .put("playerArsenal",JSONObject().put("equipped",s.equipped)
            .put("weapons",JSONArray(s.weapons.sorted())).put("bolts",s.bolts))
        .put("sites",JSONArray(s.sites.filter{s.visible(it.x,it.y) && !it.spent}.map{it.json()}))
        .put("map",JSONArray(s.seen.sorted().map { index ->
            JSONObject().put("x",index%s.w).put("y",index/s.w).put("tile",s.tiles[index]) }))
        .put("nearbyGroundLoot",JSONArray(s.drops.filter { drop ->
            val self = s.allies.first { it.id == id }
            s.visible(drop.x,drop.y) && RelicEscapeRules.distance(self.x,self.y,drop.x,drop.y) <= 3
        }.take(8).map { it.json() }))
        .put("chests",JSONArray(s.chests.filter { s.visible(it.x,it.y) }.map { it.json() }))
        .put("mobs",JSONArray(s.mobs.filter { it.hp > 0 && s.visible(it.x,it.y) }.map { it.json() }))
        .put("events",JSONArray(s.events.takeLast(10).map { it.json() }))
        .put("playerSpeech",heard)
        // Tactical facts are a cheap projection of the SAME authoritative
        // run, not a new personality or a scripted decision. The role still
        // chooses the action and can decline any proposed objective.
        .put("expeditionTactics", JSONObject()
            .put("winCondition", "宝物要随队在撤离门成功结算才会入馆；仅找到、开箱或把物品放进背包不算带回")
            .put("teamLootCount", s.carried.size)
            .put("teamLootValue", s.value)
            .put("exitDiscovered", RelicObjectiveGuide.visibleExit(s) != null)
            .put("playerDown", s.hero.hp <= 0)
            .put("selfLoad", s.allies.first { it.id == id }.load)
            .put("selfCapacity", RelicEscapeRules.CAPACITY)
            .put("visibleWindupCount", s.mobs.count { it.hp > 0 && it.windup &&
                s.visible(it.x, it.y) })
            .put("discoverableChestCount", s.chests.count { !it.opened &&
                s.visible(it.x, it.y) && it.id !in s.playerChestMarks }))
        .put("recentTeamTalk",JSONArray(GameTeamConversationTimeline.recentLines(
            id, "relic_escape", s.id)))
        .put("options",JSONArray(options(s,id).map { JSONObject().put("id",it.id).put("meaning",it.name) }))
        .toString()

    internal data class TacticalChoice(val action: IslandActorChoice, val speak: Boolean,
        val awaitArrival: Boolean = false)

    // The decision endpoint only supports independent probabilities. Offer
    // mutually exclusive legal actions and a genuine observe/none alternative.
    // Scores rank one chosen action, not a list of tools to execute.
    internal fun selectTactic(scores: Map<String, Double>, offered: List<String>): String {
        val best = offered.filter { it != "none" }.maxByOrNull { scores["action:$it"] ?: 0.0 }
            ?: return "none"
        val score = scores["action:$best"] ?: 0.0
        return if (score >= .5 && score > (scores["action:none"] ?: 0.0)) best else "none"
    }

    suspend fun decideTactics(context: Context, s: RelicRun, id: String, heard: String): TacticalChoice? =
        withContext(Dispatchers.IO) {
            if (!ToolDecision.enabled(context)) return@withContext null
            val config = ToolDecision.availableConfigurations(LuluAiServices.connectionStore.library.value)
                .firstOrNull { it.id == ToolDecision.configurationId(context) } ?: return@withContext null
            // Relic tactics retain the original Decision 1 wire contract.
            val decisionModelId = ToolDecision.DecisionModel.V1.id
            val started = System.nanoTime()
            val trace = java.util.UUID.randomUUID().toString()
            var bytes = 0L
            try {
                val tacticalState = s.copy(teamSteps = s.teamSteps + 1)
                val options = options(tacticalState, id)
                if (options.isEmpty()) return@withContext null
                val role = MigratedDomainStores.characters.get(id)
                val profile = CharacterDevelopmentStore.effectiveProfile(id)
                val prior = ToolDecision.actorPrior(role.persona,
                    CharacterProfileSchema.fields.filterNot { it.key in setOf("typing", "dialogueExamples") }
                        .map { it.label to profile.optString(it.key) },
                    CharacterSocialRelationship.promptSection(id),
                    com.jiacimu.lulu.data.CharacterIdentityStore.get(id))
                // Reuse evidence-checked core memories and actual recent dialogue;
                // no vector recall or full-world expansion on the tactical path.
                val core = com.jiacimu.lulu.data.CoreMemoryDelivery.active(id)
                prior.put("coreMemories",
                    com.jiacimu.lulu.data.CoreMemoryDelivery.render(core).take(12000))
                val presence = com.jiacimu.lulu.data.CompanionPresenceStore.current(id)
                prior.put("lastRecordedPresence", presence?.let {
                    "记录时刻=${it.updatedAt}；心情=${it.mood.take(100)}；状态=${it.statusText.take(120)}；当时心声=${it.innerThought.take(380)}"
                }.orEmpty())
                val scene = JSONObject(facts(tacticalState, id, heard))
                // Only the current expedition, actual recent conversation and
                // compact identity are needed; never run broad memory retrieval.
                scene.remove("map")
                val actor = s.allies.first { it.id == id }
                scene.put("localMap", JSONArray(s.seen.asSequence().filter { cell ->
                    RelicEscapeRules.distance(actor.x, actor.y, cell % s.w, cell / s.w) <= 5
                }.map { cell -> JSONObject().put("x",cell % s.w).put("y",cell / s.w)
                    .put("tile",s.tiles[cell]) }.toList()))
                val input = JSONObject().put("actor", prior).put("scene", scene)
                    .put("rule", "你是当前角色本人；从现有合法选项中选一个当下最想实际采取的战术行动。结合本人身份、关系、核心记忆、实际现场、近期对话、个人性格和当前计划判断。玩家刚说的话是优先观察，不是无条件命令；如果是协作请求，优先判断是否实际响应及适合的行动，若只是闲聊则无需因此改变路线。若玩家已经撤离，你仍可独立撤离，优先寻找安全出口并带出宝物；不要追逐已离场的玩家。有可探索的路线、可搜寻的宝箱或需要支援时，像正在玩的队友那样持续行动；可以主动走动、找路、打怪，不必等待玩家先动。只有确实想等候、留守、观察或保持原计划时才选择观察。避免无意义来回走。不能替玩家操作，也不能预言成功。")
                val questions = JSONObject()
                options.forEachIndexed { index, option ->
                    questions.put("action_$index", JSONObject().put("type", "noul")
                        .put("instructions", "在列出的所有互斥选项中，角色此刻是否最想选这一项：${option.name}？"))
                }
                questions.put("speak", JSONObject().put("type", "noul")
                    .put("instructions", "角色此刻是否有真正想主动对玩家说的话？不要仅仅因为完成一个动作就报幕；沉默很正常。"))
                questions.put("await_arrival", JSONObject().put("type", "noul")
                    .put("instructions", "仅就玩家刚才的话与本人选择的行动而言：是否应先实际完成正在选择或继续的靠近、集合、救援、交付等行程，再和玩家交流？普通闲聊或需要立刻说明危险时选否。没有玩家新话时选否。"))
                val body = JSONObject().put("model", decisionModelId)
                    .put("input", input.toString()).put("questions", questions).toString()
                bytes = body.toByteArray(Charsets.UTF_8).size.toLong()
                val requestStarted = System.nanoTime()
                val result = ToolDecision.exchange(config.apiKey, body)
                val received = System.nanoTime()
                val usage = result.optJSONObject("usage")
                if (!ToolDecision.enabled(context) || ToolDecision.configurationId(context) != config.id ||
                    config !in ToolDecision.availableConfigurations(LuluAiServices.connectionStore.library.value))
                    return@withContext null
                val scores = ToolDecision.probabilities(result, questions.keys().asSequence().toSet())
                val byAction = options.mapIndexed { index, option ->
                    "action:${option.id}" to scores.getValue("action_$index")
                }.toMap()
                val action = selectTactic(byAction, options.map { it.id })
                runCatching {
                    com.jiacimu.lulu.LuluRepositories.performance.recordGeneration(
                        source = "游戏 · 迷雾摸金战术 Decision", title = action,
                        model = decisionModelId, provider = "generativelanguage.googleapis.com",
                        reportedInputTokens = usage?.optInt("total_input_tokens") ?: 0,
                        reportedOutputTokens = usage?.optInt("total_output_tokens") ?: 0,
                        cachedTokens = usage?.optInt("total_cached_tokens") ?: 0,
                        estimatedInputTokens = (body.length / 1.8).toInt(), estimatedOutputTokens = 0,
                        breakdown = emptyList(),
                        promptMillis = (requestStarted - started) / 1_000_000,
                        modelMillis = (received - requestStarted) / 1_000_000,
                        totalMillis = (received - started) / 1_000_000,
                        requestBodyBytes = bytes, contextMode = "游戏轻量战术",
                        turnTraceId = trace, requestId = trace,
                    )
                }
                TacticalChoice(IslandActorChoice(action, "", autonomousRelicStep = true),
                    heard.isNotBlank() || scores.getValue("speak") >= .65,
                    heard.isNotBlank() && scores.getValue("await_arrival") >= .5)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                runCatching {
                    com.jiacimu.lulu.LuluRepositories.performance.recordFailedGeneration(
                        source = "游戏 · 迷雾摸金战术 Decision", title = "轻量决策失败 · 回退游戏模型",
                        model = decisionModelId, provider = "generativelanguage.googleapis.com",
                        durationMillis = (System.nanoTime() - started) / 1_000_000,
                        requestId = trace, traceId = trace, requestBodyBytes = bytes,
                    )
                }
                null // Preserve the existing full actor fallback when unavailable.
            }
        }

    suspend fun decide(s: RelicRun,id: String,heard: String, dialogueOnly: Boolean = false, tacticalOnly: Boolean = false,
                       actionHandoff: String = ""): Result<IslandActorChoice> =
        LuluAiServices.gateway.generate(characterId=id,facts=if (actionHandoff.isBlank())
            facts(s,id,heard) else JSONObject(facts(s,id,heard))
                .put("actualActionHandoff",actionHandoff).toString(),
            instruction=if(dialogueOnly) """你正在和玩家一起摸金。战术选择已由本人的轻量游戏决策独立处理；根据最新现场、actualActionHandoff 实际行动回执和玩家原话自然交流。行动与说话并行，现场是生成开始时的观察，不要把还未完成的行程说成已到达。若用户只是聊天，可以不谈战术；也不必每次说话。只输出 JSON：{"actionId":"none","speech":"想说的话，可为空"}。""" else if(tacticalOnly) """你和玩家合作摸金。根据真实局势和本人性格选择一个合法战术动作。你可以独立探索、开箱、打怪、支援或等待，不需要玩家先动。只输出 JSON：{"actionId":"options中的id","speech":""}。自然聊天由独立交流通道处理。""" else """你和玩家合作摸金。目标是发现宝物、带着实物汇合撤离。只根据已探索区域、队友近况、背包与风险决定分工，记住留给队友的箱子。currentCoopPlan 是自己选的持续计划，改计划即刻生效，行走、救援、交付和撤离要等实际回执。
从 options 的 id 和含义中选择。玩家安静时仍可主动行动；刚听见的话、先前打算或新的发现都可以让你改主意。想说话就用自己的口吻，可以沉默。
只输出JSON：{"actionId":"options中的id","speech":"愿意说出口的话；沉默则为空字符串"}。实际执行结果由游戏返回。""",
            source="游戏 · 迷雾摸金自主同行",title="摸金伙伴自主决策",usage=ModelUsage.Game,
            contextMode=CompanionContextMode.Full,maxTokens=260, capturePrivateMoment = true)
            .mapCatching { GameActorChoiceCodec.parse(it.text)?.copy(modelReply = it)
                ?: error("伙伴决定格式无效，未执行操作") }
}
