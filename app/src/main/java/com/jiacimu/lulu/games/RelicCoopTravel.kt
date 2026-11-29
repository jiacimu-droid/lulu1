package com.jiacimu.lulu.games

import org.json.JSONObject

/** A saved, character-chosen route, not an automated choice of what to do next. */
internal data class RelicCoopPlan(
    val kind:String,val targetId:Int=-1,val lastStepTurn:Int=-1,
    /** Stable physical inventory ID, only for an explicit partner-selected delivery. */
    val itemId:String=""
) {
    fun json():JSONObject=JSONObject().put("kind",kind).put("targetId",targetId)
        .put("lastStepTurn",lastStepTurn).put("itemId",itemId)
}

internal object RelicCoopTravel {
    fun restore(raw:JSONObject?,s:RelicRun):Map<String,RelicCoopPlan> {
        if(raw==null)return emptyMap()
        return s.allies.mapNotNull { actor ->
            val j=raw.optJSONObject(actor.id) ?:return@mapNotNull null
            val plan=runCatching {
                RelicCoopPlan(j.getString("kind"),j.optInt("targetId",-1),
                    j.optInt("lastStepTurn",-1),j.optString("itemId"))
            }.getOrNull() ?:return@mapNotNull null
            if(plan.kind !in setOf("support","regroup","chest","rescue","deliver","exit","cover") ||
                plan.lastStepTurn !in -1..s.logicalStep ||
                (plan.kind in setOf("support","chest") && plan.targetId<0) ||
                (plan.kind=="deliver" &&
                    (plan.itemId.isBlank() || actor.bag.none { it.id==plan.itemId })))null
            else actor.id to plan
        }.toMap()
    }
    fun target(s:RelicRun,p:RelicCoopPlan):Pair<Int,Int>? = when(p.kind) {
        "support"->s.mobs.firstOrNull { it.id==p.targetId && it.hp>0 }
            ?.let { it.x to it.y }
        "chest"->s.chests.firstOrNull { it.id==p.targetId && !it.opened &&
            it.id !in s.playerChestMarks }?.let { it.x to it.y }
        "regroup","cover"->s.hero.takeIf { it.hp>0 && !s.playerEscaped }?.let { it.x to it.y }
        "deliver"->s.hero.takeIf { it.hp>0 && !s.playerEscaped &&
            s.allies.any { a -> a.hp>0 && a.bag.any { it.id==p.itemId } }
        }?.let { it.x to it.y }
        "rescue"->s.hero.takeIf { it.hp<=0 }?.let { it.x to it.y }
        "exit"->RelicObjectiveGuide.visibleExit(s)?.let { it.x to it.y }
        else->null
    }

    fun canPlanExit(s: RelicRun, actor: RelicActor): Boolean {
        val exit = RelicObjectiveGuide.visibleExit(s) ?: return false
        return s.hero.hp > 0 && actor.hp > 0 &&
            !RelicEscapeRules.allyReadyToExtract(s, actor) &&
            routeStep(s, actor, exit.x to exit.y, RelicEscapeRules.ALLY_EXIT_RADIUS, knownOnly = true) != null
    }

    fun hasPendingStep(s: RelicRun, actor: RelicActor): Boolean {
        val plan = s.coopPlans[actor.id] ?: return false
        return actor.hp > 0 && actor.id !in s.escapedAllies &&
            (plan.kind!="cover" || s.guardedBy!=actor.id ||
                RelicEscapeRules.distance(actor.x,actor.y,s.hero.x,s.hero.y)>2) &&
            (plan.kind != "exit" || s.hero.hp <= 0 || !RelicEscapeRules.allyReadyToExtract(s, actor))
    }
    fun afterChoice(before:RelicRun,after:RelicRun,id:String,option:IslandActorOption):RelicRun {
        val plan=when(option.kind) {
            "support"->before.mobs.firstOrNull { it.x==option.x && it.y==option.y && it.hp>0 }
                ?.let { RelicCoopPlan("support",it.id,after.logicalStep) }
            "approach_chest"->before.chests.firstOrNull {
                it.x==option.x && it.y==option.y && !it.opened
            }?.let { RelicCoopPlan("chest",it.id,after.logicalStep) }
            "guard_player"->if(after.newExpedition) RelicCoopPlan("cover",lastStepTurn=after.logicalStep) else null
            "regroup"->RelicCoopPlan("regroup",lastStepTurn=after.logicalStep)
            "rush_rescue"->RelicCoopPlan("rescue",lastStepTurn=after.logicalStep)
            "none","reserve"->return after
            else->null
        }
        val actor=after.allies.firstOrNull { it.id==id } ?:return after
        val place=plan?.let { target(after,it) }
        val keep=plan!=null && place!=null && actor.hp>0 &&
            (plan.kind in setOf("rescue","cover") || RelicEscapeRules.distance(actor.x,actor.y,place.first,place.second)>1)
        return after.copy(coopPlans=if(keep)after.coopPlans+(id to checkNotNull(plan))
            else after.coopPlans-id)
    }
    /** Change an existing plan after the actor already moved, without an extra action. */
    fun choose(s:RelicRun,id:String,action:String,speech:String):RelicRun? {
        val actor=s.allies.firstOrNull { it.id==id && it.hp>0 } ?:return null
        if(s.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))
            return null
        val parts=action.split(":")
        val plan=when(parts.firstOrNull()) {
            "plan_regroup" -> {
                if(parts.size!=1 || s.hero.hp<=0 ||
                    RelicEscapeRules.distance(actor.x,actor.y,s.hero.x,s.hero.y)<=1)
                    return null
                RelicCoopPlan("regroup",lastStepTurn=s.logicalStep)
            }
            "plan_support" -> {
                if(parts.size!=2)return null
                val enemy=parts[1].toIntOrNull()?.let { key ->
                    s.mobs.firstOrNull { it.id==key && it.hp>0 && s.visible(it.x,it.y) }
                } ?:return null
                RelicCoopPlan("support",enemy.id,s.logicalStep)
            }
            "plan_rescue" -> {
                if(parts.size!=1 || actor.kits<=0 || s.hero.hp>0 ||
                    RelicEscapeRules.distance(actor.x,actor.y,s.hero.x,s.hero.y)<=1)
                    return null
                RelicCoopPlan("rescue",lastStepTurn=s.logicalStep)
            }
            "plan_exit" -> {
                if(parts.size!=1 || !canPlanExit(s,actor))return null
                RelicCoopPlan("exit",lastStepTurn=s.logicalStep)
            }
            "plan_chest" -> {
                if(parts.size!=2)return null
                val chest=parts[1].toIntOrNull()?.let { key ->
                    s.chests.firstOrNull { it.id==key && !it.opened &&
                        it.id !in s.playerChestMarks && s.visible(it.x,it.y) }
                } ?:return null
                RelicCoopPlan("chest",chest.id,s.logicalStep)
            }
            "plan_deliver" -> {
                val itemId=action.removePrefix("plan_deliver:")
                if(!action.startsWith("plan_deliver:") ||
                    itemId.isBlank() || s.hero.hp<=0 ||
                    actor.bag.none { it.id==itemId })return null
                RelicCoopPlan("deliver",lastStepTurn=s.logicalStep,itemId=itemId)
            }
            else -> return null
        }
        val existing=s.coopPlans[id]
        if(existing!=null && existing.kind==plan.kind &&
            existing.targetId==plan.targetId && existing.itemId==plan.itemId)
            return null
        val label=when(plan.kind) {
            "support"->"支援战斗";"chest"->"探查宝箱"
            "rescue"->"赶来救你";"deliver"->"把找到的宝物送给你"
            "exit"->"前往撤离门集合";else->"与你集合"
        }
        return s.copy(coopPlans=s.coopPlans+(id to plan))
            .log(id,"travel","重新决定下一步目标："+label+
                if(speech.isBlank())"" else "；他说：「"+speech+"」")
    }
    fun cancel(s:RelicRun,id:String,speech:String=""):RelicRun? {
        if(id !in s.coopPlans)return null
        return s.copy(coopPlans=s.coopPlans-id).log(id,"travel",
            "停止自己选定的合作行程"+
                if(speech.isEmpty())"" else "；他说：「"+speech+"」")
    }
    /** One authoritative movement check for AI actor steps and continued routes. */
    fun moveStep(s:RelicRun,id:String,x:Int,y:Int,silent:Boolean=false):RelicRun? {
        val a=s.allies.firstOrNull { it.id==id && it.hp>0 } ?:return null
        if(!s.bounds(x,y) || !s.walk(x,y) ||
            (!RelicEscapeRules.canStep(s,a.x,a.y,x,y) &&
                RelicExpedition.linkTarget(s,a.x,a.y,stairsOnly=true)?.let { it.x==x && it.y==y }!=true) ||
            s.hero.x==x && s.hero.y==y ||
            s.allies.any { it.id!=id && it.hp>0 && it.x==x && it.y==y } ||
            s.mobs.any { it.hp>0 && it.x==x && it.y==y })return null
        val trap=s.sites.firstOrNull { it.kind=="trap" && !it.spent && it.x==x && it.y==y }
        val echo=s.sites.firstOrNull {
            it.kind=="echo" && !it.spent && it.x==x && it.y==y && !silent
        }
        val damage=(if(s.tile(x,y)==2)1 else 0)+(if(trap!=null)2 else 0)
        val moved=s.copy(allies=s.allies.map { if(it.id==id)it.copy(x=x,y=y,
            hp=(it.hp-damage).coerceAtLeast(0),
            downs=it.downs+if(it.hp>0 && it.hp<=damage)1 else 0)else it },
            sites=if(trap==null && echo==null)s.sites else s.sites.map {
                if(it.id==trap?.id || it.id==echo?.id)it.copy(spent=true)else it
            },
            mobs=if(echo==null)s.mobs else s.mobs.map { mob ->
                if(mob.hp>0 && RelicEscapeRules.distance(mob.x,mob.y,x,y)<=8)
                    mob.copy(alert=4)else mob
            })
        return if(echo==null)moved else moved.log(id,"echo",
            "同伴踏响共鸣石板，附近守卫已经察觉动静")
    }
    /**
     * Reach a free square beside the character's chosen target, recalculating
     * around other actors each turn. A terrain-only path can lead directly into
     * a stationary teammate and incorrectly cancel an otherwise valid delivery.
     */
    private fun routeStep(
        s: RelicRun,
        a: RelicActor,
        goal: Pair<Int, Int>,
        radius: Int,
        knownOnly: Boolean,
    ): Pair<Int,Int>? {
        if(!s.bounds(a.x,a.y) || !s.bounds(goal.first,goal.second))return null
        val start=s.index(a.x,a.y)
        val parent=IntArray(s.w*s.h){-1}
        val queue=java.util.ArrayDeque<Int>()
        queue.add(start)
        parent[start]=start
        var arrival=-1
        while(queue.isNotEmpty()) {
            val current=queue.removeFirst()
            val x=current%s.w
            val y=current/s.w
            if(RelicEscapeRules.distance(x,y,goal.first,goal.second)<=radius) {
                arrival=current
                break
            }
            val stairs=RelicExpedition.linkTarget(s,x,y,stairsOnly=true)
            val routes=RelicEscapeRules.adjacentSteps(s,x,y)+listOfNotNull(stairs?.let{it.x to it.y})
            for((nx,ny) in routes) {
                if(!s.bounds(nx,ny) || !s.walk(nx,ny) || knownOnly && !s.visible(nx,ny) ||
                    s.hero.x==nx && s.hero.y==ny ||
                    s.allies.any { it.id!=a.id && it.hp>0 && it.x==nx && it.y==ny } ||
                    s.mobs.any { it.hp>0 && it.x==nx && it.y==ny })continue
                val next=s.index(nx,ny)
                if(parent[next]!=-1)continue
                parent[next]=current
                queue.add(next)
            }
        }
        if(arrival<0 || arrival==start)return null
        var step=arrival
        while(parent[step]!=start)step=parent[step]
        return step%s.w to step/s.w
    }
    /** Advance once using the actual board, not a free teleport or new AI decision. */
    fun advance(original:RelicRun,autonomousIds:Set<String>,companionOnly:Boolean=false):RelicRun {
        var s=original
        for(id in original.coopPlans.keys) {
            val plan=s.coopPlans[id] ?:continue
            if(id !in autonomousIds || id in s.escapedAllies || s.phase !in
                setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED) ||
                plan.lastStepTurn>=s.logicalStep ||
                (!companionOnly && RelicActorPlay.acted(s,id)))continue
            val a=s.allies.firstOrNull { it.id==id && it.hp>0 }
            if(a==null) { s=s.copy(coopPlans=s.coopPlans-id);continue }
            // Downing the player invalidates an old scavenging/combat route.
            // Stop that physical continuation, but let the same actor choose rescue.
            if(s.hero.hp<=0 && plan.kind!="rescue") {
                s=s.copy(coopPlans=s.coopPlans-id)
                    .log(id,"travel","玩家倒地，旧路线暂停，等待本人重新考虑救援")
                continue
            }
            val goal=target(s,plan)
            if(goal==null) {
                s=s.copy(coopPlans=s.coopPlans-id)
                    .log(id,"travel","目标消失或已被打开，行程停止，下一轮由本人重新决定")
                continue
            }
            val exitPlan = plan.kind == "exit"
            val arrivalRadius = if (exitPlan || plan.kind=="cover") RelicEscapeRules.ALLY_EXIT_RADIUS else 1
            if(RelicEscapeRules.distance(a.x,a.y,goal.first,goal.second)<=arrivalRadius) {
                // Stay with this choice until the trip ends or the actor changes plans.
                // Waiting in range is not a recurring movement or a new model turn.
                if(exitPlan)continue
                if(plan.kind=="cover") {
                    if(s.guardedBy!=id)s=s.copy(guardedBy=id).log(id,"guard_player","抵达玩家身边，接手掩护")
                    continue
                }
                if(plan.kind=="rescue") {
                    s=RelicActorPlay.apply(s,id,IslandActorChoice("rescue",""))
                        ?: s.copy(coopPlans=s.coopPlans-id)
                            .log(id,"travel","已到玩家身边，但没有可用药剂，救援未完成")
                } else if(plan.kind=="deliver") {
                    val gift=a.bag.firstOrNull { it.id==plan.itemId }
                    s=when {
                        gift==null->s.copy(coopPlans=s.coopPlans-id)
                            .log(id,"travel","想送的宝物已不在背包，行程结束")
                        s.hero.load+gift.weight>RelicEscapeRules.heroCapacity(s)->
                            s.copy(coopPlans=s.coopPlans-id)
                                .log(id,"travel","带着"+gift.name+"来到你身旁，但你背包满了；宝物仍由我保管，等待下一次决定")
                        else->s.copy(
                            hero=s.hero.copy(bag=s.hero.bag+gift),
                            allies=s.allies.map { ally ->
                                if(ally.id==id)ally.copy(bag=ally.bag.filterNot { it.id==gift.id })
                                else ally
                            },
                            coopPlans=s.coopPlans-id,
                        ).log(id,"share","来到你身边，亲手把"+gift.name+"送进你的背包")
                    }
                } else {
                    s=s.copy(coopPlans=s.coopPlans-id)
                        .log(id,"travel","已到达自己选择的目标附近，下一步由本人判断")
                }
                continue
            }
            val step=routeStep(s,a,goal,arrivalRadius,knownOnly=exitPlan)
            if(step==null || !s.walk(step.first,step.second) ||
                s.hero.x==step.first && s.hero.y==step.second ||
                s.allies.any { it.id!=id && it.hp>0 &&
                    it.x==step.first && it.y==step.second } ||
                s.mobs.any { it.hp>0 && it.x==step.first && it.y==step.second }) {
                s=s.copy(coopPlans=s.coopPlans-id)
                    .log(id,"travel","路线受阻，停止原行程等待本人调整")
                continue
            }
            val stepState=moveStep(s,id,step.first,step.second)
            if(stepState==null) {
                s=s.copy(coopPlans=s.coopPlans-id)
                    .log(id,"travel","路线不可通行，停止旧目标等待本人重新决定")
                continue
            }
            val actor=stepState.allies.first { it.id==id }
            val hurt=(a.hp-actor.hp).coerceAtLeast(0)
            val arrived = RelicEscapeRules.distance(actor.x,actor.y,goal.first,goal.second)<=arrivalRadius
            val remaining=actor.hp>0 && (exitPlan || plan.kind in setOf("deliver","rescue","cover") ||
                !arrived)
            s=stepState.copy(coopPlans=if(remaining)stepState.coopPlans+
                (id to plan.copy(lastStepTurn=stepState.logicalStep))
                else stepState.coopPlans-id)
                .log(id,"decision","沿自己决定的"+when(plan.kind) {
                    "support"->"支援";"chest"->"找宝箱"
                    "rescue"->"救援";"deliver"->"送宝物给玩家"
                    "exit"->"撤离门集合";"cover"->"掩护";else->"集合"
                }+"目标前进一步，到("+actor.x+","+actor.y+")"+
                    (if(exitPlan && arrived && actor.hp>0)"；已抵达撤离范围" else "")+
                    if(hurt>0)"；碰到危险地形，受伤"+hurt else "")
        }
        return s
    }
}
