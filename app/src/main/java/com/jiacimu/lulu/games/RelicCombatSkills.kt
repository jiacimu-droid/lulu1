package com.jiacimu.lulu.games

/**
 * Input contract for the real-time touch HUD: ordinary attacks NEVER read the
 * map-inspection cursor. D-pad facing is the only directional input.
 * Nothing here mutates the world or spends a model/API call.
 */
internal enum class RelicProfession(val label:String,val skill:String,val detail:String) {
    GUARDIAN("守护者","铁壁反震","回2血+格挡，震退并打断身边蓄力守卫"),
    SCOUT("探路者","星脉冲探","探明6格迷雾并标记范围内敌人（下击+2伤）"),
    MEDIC("医师","战地共振","回4血，并治疗3格内队友+3血/拉起倒地队友"),
}

internal object RelicCombatSkills {
    /**
     * Turning in place is not traversal. Companion scheduling must only
     * suppress per-tile paid decisions while actual movement is held.
     */
    fun isContinuousTravelGesture(held:Boolean,aimOnly:Boolean):Boolean = held && !aimOnly

    fun cardinal(facing:Pair<Int,Int>):Boolean =
        kotlin.math.abs(facing.first)+kotlin.math.abs(facing.second)==1

    private fun priority(s:RelicRun,targets:List<RelicMob>):RelicMob? =
        targets.sortedWith(compareByDescending<RelicMob>{it.windup}
            .thenBy{it.hp>RelicArsenal.damage(s,it)}
            .thenBy{RelicEscapeRules.distance(s.hero.x,s.hero.y,it.x,it.y)}
            .thenBy{it.id}).firstOrNull()

    /** One directional tile at a time; never shoots through undiscovered fog/walls. */
    fun line(s:RelicRun,facing:Pair<Int,Int>,range:Int):List<RelicMob> {
        if(!cardinal(facing))return emptyList()
        val found=mutableListOf<RelicMob>()
        for(step in 1..range) {
            val x=s.hero.x+facing.first*step
            val y=s.hero.y+facing.second*step
            if(!s.bounds(x,y)||!s.visible(x,y)||!s.walk(x,y))break
            s.mobs.firstOrNull {it.hp>0 && it.x==x && it.y==y}?.let{found+=it}
        }
        return found
    }

    /** Short sword: facing first, then any physically adjacent foe.
     * Spear and bow: ONLY the facing lane, so an arrow never turns a corner.
     */
    fun attackTarget(s:RelicRun,facing:Pair<Int,Int>):RelicMob? {
        if(s.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT) || !cardinal(facing))return null
        if(s.equipped=="blade") {
            val first=line(s,facing,1).firstOrNull()
            if(first!=null && RelicArsenal.canHit(s,first.x,first.y))return first
            return priority(s,s.mobs.filter { it.hp>0 && RelicArsenal.canHit(s,it.x,it.y) })
        }
        val range=if(s.equipped=="spear")2 else 4
        return line(s,facing,range).firstOrNull()?.takeIf{RelicArsenal.canHit(s,it.x,it.y)}
            ?: if(s.newExpedition)priority(s,s.mobs.filter{it.hp>0 && RelicArsenal.canHit(s,it.x,it.y)}) else null
    }

    fun weaponSkillName(s:RelicRun):String=when(s.equipped) {
        "spear"->"贯穿突刺"
        "bow"->"穿云箭"
        else->"回旋斩"
    }

    /** Blade surrounds; spear pierces up to 2 tiles; bow can pierce two
     * enemies in its visible four-tile lane for two actual bolts.
     */
    fun weaponSkillTargets(s:RelicRun,facing:Pair<Int,Int>):List<RelicMob> = when(s.equipped) {
        "blade"->RelicArsenal.sweepTargets(s)
        "spear"->line(s,facing,2).take(2)
        "bow"->line(s,facing,4).take(2)
        else->emptyList()
    }

    fun canWeaponSkill(s:RelicRun,facing:Pair<Int,Int>):Boolean =
        s.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT) &&
            s.turns>=s.sweepReadyTurn &&
            (s.equipped!="bow" || s.bolts>=2) &&
            weaponSkillTargets(s,facing).size >= if(s.equipped=="blade" && !s.newExpedition)2 else 1

    fun weaponSkillHint(s:RelicRun,facing:Pair<Int,Int>):String = when {
        s.turns<s.sweepReadyTurn->"武器技能冷却 ${s.sweepReadyTurn-s.turns} 回合"
        s.equipped=="bow" && s.bolts<2->"穿云箭需要2支弩箭"
        s.equipped=="blade"->if(s.newExpedition)"靠近敌人可用回旋斩" else "回旋斩需要身边至少两个敌人"
        else->"请用方向盘对准射程内的敌人"
    }

    fun professionAvailable(s:RelicRun):Boolean {
        if(s.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT) ||
            (!s.newExpedition && s.professionCharges<=0) || s.turns<s.professionReadyTurn)return false
        return when(s.profession) {
            RelicProfession.GUARDIAN->true
            RelicProfession.MEDIC->s.hero.hp<10 || (s.newExpedition && s.allies.any {
                it.hp<10 && RelicEscapeRules.distance(s.hero.x,s.hero.y,it.x,it.y)<=3
            })
            RelicProfession.SCOUT->RelicEscapeRules.canSurvey(s) || (s.newExpedition && s.mobs.any {
                it.hp>0 && s.visible(it.x,it.y) && !it.marked &&
                    RelicEscapeRules.distance(s.hero.x,s.hero.y,it.x,it.y)<=6
            })
        }
    }

    fun professionHint(s:RelicRun):String=when {
        !s.newExpedition && s.professionCharges<=0->"本局职业技能次数已用完"
        s.turns<s.professionReadyTurn->"职业技能冷却 ${s.professionReadyTurn-s.turns} 拍"
        s.profession==RelicProfession.MEDIC->"全队满血时无需战地共振"
        s.profession==RelicProfession.SCOUT->"附近迷雾已探明且无未标记敌人"
        else->"当前不能使用职业技能"
    }
}
