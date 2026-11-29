package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.SharedExperienceTimeline
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.random.Random

internal data class RelicSnapshot(
    val run:RelicRun?=null,
    val vault:List<RelicLoot> = emptyList(),
    val coins:Int=0,
    val kits:Int=3,
    val weapon:Int=1,
    val successes:Int=0,
    val awarded:Set<String> = emptySet(),
    // 只在成功撤离结算后解锁，卖掉仓库实物不会抹除收藏记录。
    val discovered:Set<String> = emptySet(),
    /** 0=8 slots; 1=10; 2=12. Purchased only at camp, equipped next expedition. */
    val satchelLevel:Int=0,
    /** First-time entries from the last settled run; the UI cannot guess this later. */
    val newDiscoveries:Set<String> = emptySet(),
    /** Only purchased weapons travel between runs; in-run chest unlocks do not. */
    val purchasedWeapons:Set<String> = setOf("blade"),
    /** One actual owned trophy displayed on the museum pedestal; no phantom item. */
    val featuredLootId:String?=null,
    val featuredLootIndex:Int?=null,
    val starFragments:Int=0,
) {
    fun json()=JSONObject().put("v",1).put("run",run?.json()?:JSONObject.NULL)
        .put("vault",JSONArray(vault.map{it.json()})).put("coins",coins).put("kits",kits)
        .put("weapon",weapon).put("successes",successes).put("awarded",JSONArray(awarded.sorted()))
        .put("discovered",JSONArray(discovered.sorted()))
        .put("satchelLevel",satchelLevel)
        .put("newDiscoveries",JSONArray(newDiscoveries.sorted())).put("starFragments",starFragments)
        .put("purchasedWeapons",JSONArray(purchasedWeapons.sorted()))
        .put("featuredLootId",featuredLootId?:JSONObject.NULL)
        .put("featuredLootIndex",featuredLootIndex?:JSONObject.NULL)
    companion object {
        fun read(raw:String?):RelicSnapshot=runCatching {
            if(raw.isNullOrBlank())return@runCatching RelicSnapshot()
            val j=JSONObject(raw)
            if(j.getInt("v")!=1)return@runCatching RelicSnapshot()
            val ids=j.getJSONArray("awarded").let{a->(0 until a.length()).map{a.getString(it)}.toSet()}
            RelicSnapshot(
                run=j.optJSONObject("run")?.let{RelicRun.read(it)},
                vault=j.getJSONArray("vault").lootList(),
                coins=j.optInt("coins"),kits=j.optInt("kits",3),weapon=j.optInt("weapon",1),
                successes=j.optInt("successes"),awarded=ids,
                discovered=j.optJSONArray("discovered")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        a.optString(i).takeIf { it in RelicCollectibles.names }
                    }.toSet()
                } ?: j.getJSONArray("vault").lootList()
                    .map { it.name }.filter { it in RelicCollectibles.names }.toSet(),
                satchelLevel=j.optInt("satchelLevel",0).coerceIn(0,2),
                starFragments=j.optInt("starFragments").coerceAtLeast(0),
                newDiscoveries=j.optJSONArray("newDiscoveries")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        a.optString(i).takeIf { it in RelicCollectibles.names }
                    }.toSet()
                } ?: emptySet(),
                featuredLootIndex=j.optInt("featuredLootIndex",-1).takeIf { index ->
                    index>=0 && index<j.getJSONArray("vault").length() &&
                        j.getJSONArray("vault").lootList()[index].id==j.optString("featuredLootId")
                },
                featuredLootId=j.optString("featuredLootId").takeIf { id ->
                    id.isNotBlank() && id!="null" &&
                        j.getJSONArray("vault").lootList().any { it.id==id }
                },
                purchasedWeapons=(j.optJSONArray("purchasedWeapons")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        a.optString(i).takeIf { it in RelicArsenal.weapons }
                    }.toSet()
                } ?: emptySet()) + "blade" + if(j.optInt("weapon",1)>=2) setOf("spear") else emptySet())
        }.getOrDefault(RelicSnapshot())
    }
}

/**
 * One JSON document and one synchronous SharedPreferences commit for the run, permanent
 * vault and settlement tombstones. No independently awarded "score" can mint another item.
 * Unknown/interrupted old v1 Expedition saves remain untouched and cannot be auto-awarded.
 */
/** Meaningful, finite post-extraction upgrades; no random paid loot boxes. */
internal object RelicCampUpgrades {
    fun satchelCost(level:Int):Int?=when(level){0->260;1->620;else->null}
}

internal class RelicEscapeLedger(context:Context, preferenceName:String="relic_escape_v2") {
    private val prefs=context.applicationContext.getSharedPreferences(preferenceName,Context.MODE_PRIVATE)
    @Synchronized fun read():RelicSnapshot=RelicSnapshot.read(prefs.getString("ledger",null))
    @Synchronized private fun write(snapshot:RelicSnapshot):RelicSnapshot {
        check(prefs.edit().putString("ledger",snapshot.json().toString()).commit()) {
            "无法保存摸金进度，本次操作未确认"
        }
        return snapshot
    }
    /**
     * Voluntary exit retires only this expedition. Carried (unextracted) loot is
     * not awarded, while permanent vault purchases remain untouched.
     * Do not classify the interruption as a normal battle defeat.
     */
    @Synchronized fun interruptActiveRun(): RelicRun? {
        val current = read()
        val run = current.run ?: return null
        if (run.playerEscaped || run.phase !in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)) return null
        val previous = JSONArray(prefs.getString("interrupted_runs", "[]") ?: "[]")
        previous.put(run.json())
        check(prefs.edit()
            .putString("interrupted_runs", previous.toString())
            .putString("ledger", current.copy(run = null).json().toString())
            .commit()) { "撤销摸金本局失败，原对局仍可继续" }
        return run
    }

    @Synchronized fun begin(participants:List<String>,medkits:Int,
        difficulty:RelicDifficulty=RelicDifficulty.NORMAL,
        startingWeapon:String="blade",contract:RelicContract=RelicContract.NONE,
        profession:RelicProfession=RelicProfession.SCOUT,
        prepare: (RelicRun) -> RelicRun = { it }):RelicSnapshot {
        val old=read()
        if(old.run?.phase in listOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))
            return old
        if(medkits !in 0..3 || old.kits<medkits)return old
        val level=(old.successes+1).coerceAtMost(5)
        val run=RelicEscapeWorld.create(Random.nextInt(),level,participants,medkits,old.weapon,old.satchelLevel,
            difficulty,old.purchasedWeapons,startingWeapon).copy(contract=contract,
                profession=profession)
        return write(old.copy(run=prepare(run),kits=old.kits-medkits))
    }
    @Synchronized fun buyKit():RelicSnapshot {
        val old=read()
        // Camp purchases must not mutate supplies while an expedition is live.
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        return if(old.coins>=70)write(old.copy(coins=old.coins-70,kits=old.kits+1))else old
    }
    @Synchronized fun upgradeWeapon():RelicSnapshot {
        val old=read()
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        return if(old.weapon==1 && old.coins>=350)
            write(old.copy(weapon=2,coins=old.coins-350,
                purchasedWeapons=old.purchasedWeapons+"spear"))else old
    }
    @Synchronized fun buyBow():RelicSnapshot {
        val old=read()
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))
            return old
        return if(old.coins>=650 && "bow" !in old.purchasedWeapons)
            write(old.copy(coins=old.coins-650,purchasedWeapons=old.purchasedWeapons+"bow")) else old
    }
    @Synchronized fun upgradeSatchel():RelicSnapshot {
        val old=read()
        // An ongoing expedition already captured its equipment; no mid-run capacity mint.
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        val price=RelicCampUpgrades.satchelCost(old.satchelLevel) ?: return old
        return if(old.coins>=price)write(old.copy(
            satchelLevel=old.satchelLevel+1,coins=old.coins-price)) else old
    }
    @Synchronized fun redeemStar():RelicSnapshot {
        val old=read()
        check(old.run?.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED)) {
            "结束本局后可以兑换"
        }
        check(old.starFragments>=5) { "需要五枚晨星碎片" }
        val name=RelicCollectibles.CROWN_JEWEL
        val item=RelicLoot("star:"+java.util.UUID.randomUUID(),name,RelicTier.PRECIOUS,180000,6)
        return write(old.copy(starFragments=old.starFragments-5,vault=old.vault+item,
            discovered=old.discovered+name))
    }

    @Synchronized fun featureLoot(id:String):RelicSnapshot {
        val old=read()
        // Museum curation belongs to camp, not to a live expedition. A delayed
        // pedestal tap must not mutate the permanent collection mid-run.
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        if(old.vault.none { it.id==id })return old
        return write(old.copy(featuredLootId=id,
            featuredLootIndex=old.vault.indexOfFirst { it.id==id }))
    }
    /** Select a physical museum item, not all items sharing its legacy ID. */
    @Synchronized fun featureLootAt(index:Int,expected:RelicLoot):RelicSnapshot {
        val old=read()
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        if(old.vault.getOrNull(index)!=expected)return old
        return write(old.copy(featuredLootId=expected.id,featuredLootIndex=index))
    }
    @Synchronized fun sellLoot(id:String):RelicSnapshot {
        val old=read()
        // A delayed museum confirmation cannot sell inventory after an expedition starts.
        // The camp UI also disables this action, but the ledger owns the authoritative guard.
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        val item=old.vault.firstOrNull{it.id==id}?:return old
        return write(old.copy(vault=old.vault.toMutableList().apply { removeAt(indexOfFirst { it.id==id }) },
            featuredLootId=old.featuredLootId?.takeUnless { it==id },
            featuredLootIndex=old.featuredLootIndex?.let { selected ->
                val removed=old.vault.indexOfFirst { it.id==id }
                if(selected==removed) null else if(selected>removed) selected-1 else selected
            },
            coins=old.coins+item.value))
    }
    /** Sell the exact museum row the player tapped, even for legacy duplicate IDs.
     * A stale UI callback must not sell a different item after the collection changes. */
    @Synchronized fun sellLootAt(index:Int,expected:RelicLoot):RelicSnapshot {
        val old=read()
        if(old.run?.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT,RelicPhase.DOWNED))return old
        if(old.vault.getOrNull(index)!=expected)return old
        val remaining=old.vault.toMutableList().apply { removeAt(index) }
        return write(old.copy(vault=remaining,
            featuredLootId=if(old.featuredLootIndex==index ||
                (old.featuredLootIndex==null && old.featuredLootId==expected.id)) null else old.featuredLootId,
            featuredLootIndex=old.featuredLootIndex?.let { selected ->
                if(selected==index) null else if(selected>index) selected-1 else selected
            },
            coins=old.coins+expected.value))
    }
    @Synchronized fun perform(action:String,x:Int=0,y:Int=0,itemId:String="",autonomousIds:Set<String> = emptySet(),
        expectedRunId:String?=null):RelicSnapshot {
        val old=read();val current=old.run?:return old
        // Reject callbacks from an earlier expedition at the authoritative write boundary.
        // A preflight UI check alone races with begin/settlement on another callback.
        if(expectedRunId!=null && current.id!=expectedRunId)return old
        val result=if(action=="abandon")RelicEscapeRules.abandon(current)
            else RelicEscapeRules.act(current,action,
                if(action in setOf("move","sneak","pry","open","channel","attack","weapon_skill","invoke","disarm","silence","lure","resupply","fountain"))x else current.hero.x,
                if(action in setOf("move","sneak","pry","open","channel","attack","weapon_skill","invoke","disarm","silence","lure","resupply","fountain"))y else current.hero.y,
                itemId,autonomousIds)
        return saveRun(old, current, result)
    }

    @Synchronized fun playArcade(expectedRunId: String, input: ArcadeInput): Pair<RelicSnapshot, ArcadeRelicStep> {
        val old = read()
        val current = checkNotNull(old.run) { "本局已经结束，请回营地。" }
        check(current.id == expectedRunId) { "对局已经更换，旧行动未执行。" }
        val step = arcadeRelicAct(current, input, current.allies.map { it.id }.toSet())
        return saveRun(old, current, step.run) to step
    }

    private fun saveRun(old: RelicSnapshot, current: RelicRun, result: RelicRun): RelicSnapshot {
        if(result==current)return old
        val next=if(result.phase in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE) && result.completedAtMs==0L)
            result.copy(completedAtMs=System.currentTimeMillis()) else result
        val terminal=next.phase in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE) && next.id !in old.awarded
        val award=if(terminal && next.phase==RelicPhase.SUCCESS)next.secured else emptyList()
        // Even if caller replays a stale action, each unique run can be settled only once.
        return write(old.copy(run=next,
            // A settled run owns physical loot, even when an old save reused an item ID.
            // Run-level awarded tombstones (not loot IDs) prevent duplicate settlement.
            vault=old.vault+award,
            starFragments=old.starFragments+if(terminal && next.phase==RelicPhase.SUCCESS &&
                next.newExpedition && next.difficulty.ordinal>=RelicDifficulty.HARD.ordinal &&
                award.any { it.grade>=4 })1 else 0,
            coins=old.coins+if(terminal)award.sumOf{it.value}/4 + RelicContractBoard.bonus(next) else 0,
            successes=old.successes+if(terminal && next.phase==RelicPhase.SUCCESS)1 else 0,
            awarded=if(terminal)old.awarded+next.id else old.awarded,
            discovered=if(terminal && next.phase==RelicPhase.SUCCESS)
                old.discovered + award.map { it.name }.filter { it in RelicCollectibles.names }
                else old.discovered,
            newDiscoveries=if(terminal && next.phase==RelicPhase.SUCCESS)
                award.map { it.name }.filter {
                    it in RelicCollectibles.names && it !in old.discovered
                }.toSet()
                else if(terminal) emptySet() else old.newDiscoveries))
    }

    /** A slow response may merge only into the same live run, never a new game/settlement. */
    @Synchronized fun companion(runId:String,id:String,choice:IslandActorChoice):RelicSnapshot {
        val old=read()
        val current=old.run?:error("本局已经关闭")
        check(current.id==runId) { "对局已经更换，旧行动未执行" }
        val next=RelicActorPlay.apply(current,id,choice)
            ?:error("局势已改变，伙伴选择的行动未执行")
        val settled = if(current.playerEscaped && !choice.autonomousRelicStep)
            RelicEscapeRules.advanceAfterPlayerEscape(next) else next
        return saveRun(old,current,settled)
    }

    /** Called on app re-entry too. Stable timeline IDs make interrupted replay harmless. */
    fun syncExperiences(snapshot:RelicSnapshot,store:LuluGameStore) {
        val run=snapshot.run?:return
        if(run.id !in snapshot.awarded || run.phase !in setOf(RelicPhase.SUCCESS,RelicPhase.FAILURE))return
        val at=if(run.completedAtMs>0L)Instant.ofEpochMilli(run.completedAtMs) else Instant.now()
        for(actor in run.allies) {
            val id=actor.id
            if(id.isBlank())continue
            runCatching {
                SharedExperienceTimeline.record(eventId="relic:"+run.id+":"+id+":join",
                    characterId=id,channel="共同游戏《迷雾摸金》",speaker="游戏实况",
                    content="实际进入遗迹；本局"+run.turns+"回合",
                    occurredAt=at,source="game-relic",evidenceKind=EventEvidenceKind.ToolResult,
                    triggerExtraction=false)
                run.events.forEachIndexed{index,event->
                    if(event.who!=id)return@forEachIndexed
                    SharedExperienceTimeline.record(
                        eventId="relic:"+run.id+":"+id+":"+index,
                        characterId=id,channel="共同游戏《迷雾摸金》",speaker="游戏实况",
                        content=event.action+"："+event.text,occurredAt=at,
                        source="game-relic",evidenceKind=EventEvidenceKind.ToolResult)
                }
                SharedExperienceTimeline.record(eventId="relic:"+run.id+":"+id+":result",
                    characterId=id,channel="共同游戏《迷雾摸金》",speaker="游戏结算",
                    content=(if(run.phase==RelicPhase.SUCCESS)"本局结算；" else "本局失败；")+
                        "救援"+actor.rescues+"次，倒地"+actor.downs+"次，"+
                        (if(run.events.any{it.who==id && it.action=="escape"})"成功撤离" else "未成功撤离"),
                    occurredAt=at,source="game-relic",evidenceKind=EventEvidenceKind.ToolResult,
                    triggerExtraction=false)
            }
        }
        // Keep a conventional game replay record. Detect it on recovery rather than rely on
        // an in-memory 'recorded' flag; vault minting is already committed independently.
        if(store.state.value.records.none{it.type==LuluGameType.RelicEscape &&
            it.detailsJson.contains(run.id)}) {
            store.recordExternalGame(type=LuluGameType.RelicEscape,title="迷雾摸金",
                score=run.secured.sumOf{it.value},reward=0,
                summary=(if(run.phase==RelicPhase.SUCCESS)"撤离成功" else "撤离失败")+
                    "，带回"+run.secured.size+"件，遗失"+run.lost.size+"件，行动"+run.turns+"回合",
                detailsJson=run.json().toString(),
                characterIdOverride=run.allies.firstOrNull()?.id.orEmpty(),
                playedWithCharacterOverride=run.allies.isNotEmpty())
        }
    }
}
