package com.jiacimu.lulu.games

import kotlin.math.abs

/**
 * Deterministic, persisted roguelike weapon rules. No weapon can hit through walls,
 * unexplored fog or another living monster. Switching equipment is not a combat turn.
 */
internal object RelicArsenal {
    val weapons = setOf("blade", "spear", "bow")
    fun label(id: String): String = when(id) {
        "spear" -> "长矛"; "bow" -> "弩弓"; else -> "短剑"
    }
    fun description(id: String): String = when(id) {
        "spear" -> "直线2格 · 稳定输出"
        "bow" -> "直线4格 · 每箭耗1弹"
        else -> "近战1格 · 可打断蓄力 · 贴身包围时可回旋斩"
    }
    fun chestUnlock(chest: RelicChest): String? = when {
        chest.id==0 -> "spear"
        chest.id==2 || chest.tier==RelicTier.PRECIOUS -> "bow"
        chest.tier==RelicTier.RARE -> "spear"
        else -> null
    }
    fun canHit(s: RelicRun, x: Int, y: Int): Boolean {
        if(!s.visible(x,y) || s.mobs.none { it.hp>0 && it.x==x && it.y==y })return false
        val h=s.hero
        val dx=x-h.x
        val dy=y-h.y
        val d=abs(dx)+abs(dy)
        if(d==0)return false
        if(s.equipped=="blade")return d==1 || (s.newExpedition && abs(dx)==1 && abs(dy)==1 && s.walk(h.x,y) && s.walk(x,h.y))
        if(dx!=0 && dy!=0)return false
        if(s.equipped=="spear" && d>2)return false
        if(s.equipped=="bow" && (d>4 || s.bolts<=0))return false
        val sx=dx.compareTo(0)
        val sy=dy.compareTo(0)
        for(step in 1 until d) {
            val px=h.x+sx*step
            val py=h.y+sy*step
            if(!s.walk(px,py) ||
                s.mobs.any { it.hp>0 && it.x==px && it.y==py })return false
        }
        return true
    }
    /** A short blade's defensive crowd skill: only physically adjacent, revealed
     * living targets. This is not an automatic attack and never extends its range.
     */
    fun sweepTargets(s: RelicRun): List<RelicMob> {
        if(s.equipped!="blade") return emptyList()
        return s.mobs.filter {
            it.hp>0 && canHit(s,it.x,it.y)
        }.sortedBy { it.id }
    }

    fun canSweep(s: RelicRun): Boolean =
        s.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT) &&
            s.turns>=s.sweepReadyTurn && sweepTargets(s).size>=2

    /** Lower per-target damage than ordinary short-blade attacks. */
    fun sweepDamage(s: RelicRun, target: RelicMob): Int {
        if(s.newExpedition)return (damage(s,target)+1).coerceAtLeast(3)
        val base=if(s.weapon>=2)2 else 1
        return (base - if(target.kind==1 || target.kind==3) 1 else 0).coerceAtLeast(1)
    }

    fun damage(s: RelicRun, target: RelicMob): Int {
        val base=when(s.equipped) {
            "spear"->if(s.weapon>=2)4 else 3
            "bow"->if(s.weapon>=2)5 else 4
            else->if(s.weapon>=2)4 else 2
        }
        // Armor punishes the starter blade; polearms can keep distance and crossbows
        // penetrate armor but spend a scarce bolt. An upgrade remains worthwhile.
        if(s.newExpedition) {
            val bonus=if(s.weapon>=2)1 else 0
            return when(s.equipped) {
                "spear"->4+bonus
                "bow"->5+bonus
                else->(4+bonus-if(target.kind==1 || target.kind==3)1 else 0)
            }
        }
        val armored=target.kind==1 || target.kind==3
        val armorPenalty=if(!armored)0 else when(s.equipped) {
            "blade"->2
            "spear"->1
            else->0
        }
        return (base-armorPenalty).coerceAtLeast(1)
    }
    fun monsterName(kind: Int): String = when(kind) {
        0->"洞穴徘徊者"; 1->"铠甲守卫"; 2->"狂热祭司"; else->"遗迹哨兵"
    }
    fun monsterDrop(s: RelicRun, mob: RelicMob): RelicLoot =
        RelicLoot(s.id+":mob:"+mob.id,when(mob.kind) {
            0->"暗影碎片";1->"锻铁徽片";2->"祭司秘纹";else->"哨兵之核"
        },if(mob.kind>=2)RelicTier.RARE else RelicTier.COMMON,
            // Every physical rarity tier has a non-overlapping appraised value;
            // battle loot must not contradict the museum grade legend.
            if(mob.kind>=2) (185+(mob.kind-2)*28+s.level*8).coerceAtMost(247)
            else (70+mob.kind*20+s.level*8).coerceAtMost(132))
}
