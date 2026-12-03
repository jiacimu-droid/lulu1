package com.jiacimu.lulu.games

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs
import kotlin.random.Random

/**
 * Execute a role's existing model-selected focus on the same legal world engine
 * as the owner uses. Each character has their OWN physical save, not a second
 * personality or an invented story. Interruption preserves unfinished progress.
 */
internal data class SoloWorldResult(
    val type: LuluGameType, val title: String, val score: Int,
    val summary: String, val details: String,
)

internal class CharacterSoloWorldPlay(context: Context) {
    companion object { private val sharedSaveLock = Any() }
    private val prefs = context.applicationContext.getSharedPreferences(
        "character_solo_world_v1", Context.MODE_PRIVATE)

    fun play(id: String, game: String, focus: String, turns: Int,
             now: Instant): SoloWorldResult = synchronized(sharedSaveLock) {
        require(id.isNotBlank())
        require(LuluGameEdition.available(game)) { "该游戏仅在 game 分支版本提供" }
        require(turns in 4..128) { "单次游戏须为4至128回合" }
        return when (game) {
            "relic_escape" -> relic(id, focus, turns, now)
            else -> error("独玩游戏尚未接通真实规则")
        }
    }

    fun readRelic(id: String): RelicSnapshot = synchronized(sharedSaveLock) {
        RelicSnapshot.read(prefs.getString("relic:"+id,null))
    }

    private fun relic(id:String, focus:String, turns:Int, now:Instant):SoloWorldResult {
        require(focus in setOf("explore","treasure","rare","safe","extract"))
        val key="relic:"+id
        val raw=prefs.getString(key,null)
        if (raw!=null) {
            val stored=requireNotNull(runCatching { JSONObject(raw) }.getOrNull()) {
                "摸金个人存档损坏，拒绝覆盖"
            }
            require(stored.optInt("v",-1)==1 && stored.optJSONArray("vault")!=null &&
                stored.optJSONArray("awarded")!=null) { "角色摸金记录版本异常，拒绝覆盖" }
        }
        val old=RelicSnapshot.read(raw)
        val resume=old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)
        var run=if(resume) checkNotNull(old.run) else RelicEscapeWorld.create(
            Random.nextInt(),(old.successes+1).coerceAtMost(5),emptyList(),
            old.kits.coerceAtMost(2),old.weapon,old.satchelLevel,
            purchasedWeapons=old.purchasedWeapons)
        val initial=run.turns
        val replayStart = RelicSoloReplay.start(run)
        val replayFrames = JSONArray()
        for (turn in 0 until turns) {
            if(run.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))
                break
            val cmd=chooseRelic(run,focus) ?: break
            val next=RelicEscapeRules.act(run,cmd.first,cmd.second.first,cmd.second.second)
            if(next.turns>run.turns || next.phase!=run.phase) {
                replayFrames.put(RelicSoloReplay.delta(run, next))
                run=next
            }
        }
        require(run.turns>initial || run.phase in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE)) {
            "没有合法的摸金行动发生，本段游戏不计为完成"
        }
        if(run.phase in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE) && run.completedAtMs==0L)
            run=run.copy(completedAtMs=now.toEpochMilli())
        val settled=run.phase in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE) &&
            run.id !in old.awarded
        val earned=if(settled && run.phase==RelicPhase.SUCCESS)run.secured else emptyList()
        val snapshot=old.copy(
            run=run,
            kits=if(resume)old.kits else old.kits-(old.kits.coerceAtMost(2)),
            awarded=if(settled)old.awarded+run.id else old.awarded,
            vault=old.vault+earned.filter {loot->old.vault.none{it.id==loot.id}},
            successes=old.successes+if(settled && run.phase==RelicPhase.SUCCESS)1 else 0,
            discovered=old.discovered+earned.map{it.name},
            newDiscoveries=earned.map{it.name}.filterNot{it in old.discovered}.toSet(),
            coins=old.coins+if(settled)earned.sumOf{it.value}/4+
                RelicContractBoard.bonus(run)else 0,
        )
        check(prefs.edit().putString(key,snapshot.json().toString()).commit()) {
            "独玩摸金未能写盘，结算不成立"
        }
        val text=when(run.phase){
            RelicPhase.SUCCESS->"成功撤离，带回${run.secured.size}件实物"
            RelicPhase.FAILURE->"探险失败，本局没有入馆战利品"
            else->"暂时结束本段游玩，背包战利品尚未撤离归仓"
        }
        val summary="独自玩《迷雾摸金》：${text}；本段真实行动${run.turns-initial}回合。" +
            " 个人藏宝馆共有${snapshot.vault.size}件实物；当前背包${run.hero.bag.size}件。" +
            if(earned.isNotEmpty())" 新入馆：${earned.joinToString("、"){it.name}}。"else""
        val details=JSONObject().put("game","relic_escape").put("runId",run.id)
            .put("phase",run.phase.name).put("focus",focus)
            .put("replayStart",replayStart).put("replayFrames",replayFrames)
            .put("sessionTurns",run.turns-initial).put("turns",run.turns)
            .put("secured",JSONArray(run.secured.map{it.json()}))
            .put("unsecured",JSONArray(if(run.phase==RelicPhase.SUCCESS)emptyList()else run.hero.bag.map{it.json()}))
            .put("vaultCount",snapshot.vault.size)
            .put("events",JSONArray(run.events.takeLast(12).map{it.json()})).toString()
        return SoloWorldResult(LuluGameType.RelicEscape,"迷雾摸金",
            if(run.phase==RelicPhase.SUCCESS)run.secured.sumOf{it.value}else 0,summary,details)
    }

    /**
     * The role's model chooses an expedition focus; this executor must carry
     * out its physical turns on real, observed, safe tiles. No fake replay.
     */
    internal fun chooseRelic(s: RelicRun, focus: String): Pair<String, Pair<Int, Int>>? {
        val hero = s.hero
        val here = hero.x to hero.y
        fun distance(x: Int, y: Int) =
            RelicEscapeRules.distance(hero.x, hero.y, x, y)
        if (s.phase == RelicPhase.DOWNED || s.phase == RelicPhase.EXTRACT)
            return "wait" to here
        if (hero.hp <= 5 && hero.kits > 0) return "heal" to here

        // Use the real reach of the currently equipped blade, spear or bow.
        // Do not keep wasting single-target attacks when a sweep is legal.
        if (RelicArsenal.canSweep(s)) return "sweep" to here
        s.mobs.asSequence().filter { it.hp > 0 && RelicArsenal.canHit(s, it.x, it.y) }
            .sortedWith(compareByDescending<RelicMob> { it.windup }
                .thenByDescending { it.hp <= RelicArsenal.damage(s, it) }
                .thenBy { distance(it.x, it.y) })
            .firstOrNull()?.let { return "attack" to (it.x to it.y) }

        val capacity = RelicEscapeRules.heroCapacity(s)
        // Only a successful extraction puts these treasures into the museum.
        val goingHome = hero.bag.isNotEmpty() &&
            (focus in setOf("safe", "extract") || hero.load >= capacity - 2 ||
                hero.hp <= 5 || s.turns >= 60)
        if (goingHome) {
            val exit = RelicObjectiveGuide.visibleExit(s)
            if (exit != null) {
                val path = RelicObjectiveGuide.knownRouteTiles(s, exit)
                if (path != null) {
                    if (path.size <= 1) return "extract" to here
                    return "sneak" to path[1]
                }
            }
        } else {
            // Rank accessible discovered chests. The path ends beside a chest,
            // and never crosses an unrevealed cell, live guard or visible trap.
            val candidates = s.chests.asSequence()
                .filter { !it.opened && s.visible(it.x, it.y) &&
                    hero.load + it.tier.weight <= capacity }
                .mapNotNull { chest ->
                    val route = RelicObjectiveGuide.knownRouteTiles(
                        s, RelicObjectiveTarget(chest.x, chest.y, "宝箱"))
                    if (route == null) null else chest to route
                }.toList()
            val best = candidates.minWithOrNull(
                compareBy<Pair<RelicChest, List<Pair<Int, Int>>>> {
                    if (focus == "rare") -it.first.tier.ordinal else 0
                }.thenBy { it.second.size }.thenBy { it.first.id }
            )
            if (best != null) {
                val (chest, route) = best
                if (route.size <= 1) {
                    return (if (focus == "rare" && chest.tier == RelicTier.RARE &&
                        s.tools > 0 && hero.hp >= 7) "channel" else "open") to
                        (chest.x to chest.y)
                }
                return "sneak" to route[1]
            }
        }

        s.sites.firstOrNull { !it.spent && it.kind == "supply" &&
            s.visible(it.x, it.y) && distance(it.x, it.y) <= 1 &&
            (hero.kits < 5 || s.bolts < 12) }?.let {
            return "resupply" to (it.x to it.y)
        }
        s.sites.firstOrNull { !it.spent && it.kind == "fountain" &&
            s.visible(it.x, it.y) && hero.hp <= 6 &&
            distance(it.x, it.y) <= 1 }?.let {
            return "fountain" to (it.x to it.y)
        }
        if (!goingHome && focus == "rare") {
            s.sites.firstOrNull { !it.spent && it.kind == "altar" &&
                s.visible(it.x, it.y) && hero.hp >= 7 &&
                distance(it.x, it.y) <= 1 }?.let {
                return "invoke" to (it.x to it.y)
            }
        }

        // Survey reveals radius 5 while ordinary walking only reveals 3.
        // When the nearby radius is already known and no live guard can hear
        // the noise, survey HERE instead of pacing several safe tiles to the
        // fog boundary only to survey there. Under nearby threat preserve
        // quiet physical movement and the normal safety-first BFS.
        val localFloorKnown = (-3..3).all { dy -> (-3..3).all { dx ->
            abs(dx) + abs(dy) > 3 || !s.bounds(hero.x + dx, hero.y + dy) ||
                s.visible(hero.x + dx, hero.y + dy)
        } }
        val guardsNearby = s.mobs.any { it.hp > 0 &&
            distance(it.x, it.y) <= 5 }
        if (focus == "explore" && localFloorKnown && !guardsNearby &&
            RelicEscapeRules.canSurvey(s)) return "survey" to here

        // The old shortest-path helper could choose unrevealed/acidic tiles
        // and stall forever. Scout on known safe floor with a real BFS.
        val start = s.index(hero.x, hero.y)
        val parents = IntArray(s.w * s.h) { -1 }
        val queue = java.util.ArrayDeque<Int>()
        queue.add(start)
        parents[start] = start
        val blocked = s.mobs.filter { it.hp > 0 }.map { s.index(it.x, it.y) }.toSet() +
            s.sites.filter { it.kind == "trap" && !it.spent }
                .map { s.index(it.x, it.y) }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val x = current % s.w
            val y = current / s.w
            val frontier = listOf(x + 1 to y, x - 1 to y, x to y + 1, x to y - 1)
                .any { (nx, ny) -> s.bounds(nx, ny) && !s.visible(nx, ny) }
            if (current == start && frontier && RelicEscapeRules.canSurvey(s))
                return "survey" to here
            if (current != start && frontier) {
                var cursor = current
                while (parents[cursor] != start) cursor = parents[cursor]
                return "sneak" to (cursor % s.w to cursor / s.w)
            }
            for ((nx, ny) in listOf(x + 1 to y, x - 1 to y, x to y + 1, x to y - 1)) {
                if (!s.bounds(nx, ny)) continue
                val cell = s.index(nx, ny)
                if (parents[cell] != -1 || !s.visible(nx, ny) ||
                    !s.walk(nx, ny) || s.tile(nx, ny) == 2 || cell in blocked) continue
                parents[cell] = current
                queue.add(cell)
            }
        }
        if (RelicEscapeRules.canSurvey(s)) return "survey" to here
        return null
    }

}
