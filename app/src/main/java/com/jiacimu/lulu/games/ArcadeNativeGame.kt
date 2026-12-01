package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.MigratedDomainStores
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val arcadeIslandSave = "lulu_block_island_game_v1"
internal const val arcadeRelicSave = "lulu_relic_game_v1"

/** The renderer submits actions. Kotlin owns the game edition's state and local saves. */
internal class ArcadeNativeGame(
    context: Context,
    private val store: LuluGameStore,
    val kind: String,
    initialParty: List<String>,
) {
    private val app = context.applicationContext
    private val islandPrefs = app.getSharedPreferences(arcadeIslandSave, Context.MODE_PRIVATE)
    private val islandVisits = ArcadeIslandVisitLedger(app)
    private val ledger = RelicEscapeLedger(app, arcadeRelicSave)
    private val partySession = UUID.randomUUID().toString()
    private val firstParty = initialParty
    private val party = linkedSetOf<String>()
    private var prepared = false
    private var pendingRelicImpacts: Pair<String, List<RelicImpact>>? = null

    private fun queueRelicImpacts(run: RelicRun?) {
        if (run == null || run.impacts.isEmpty()) return
        val existing = pendingRelicImpacts?.takeIf { it.first == run.id }?.second.orEmpty()
        pendingRelicImpacts = run.id to (existing + run.impacts).takeLast(12)
    }
    var islandAutonomous = true
        @Synchronized get
        @Synchronized set

    private val gameId = if (kind == "island") "block_island" else "relic_escape"

    @Synchronized fun island(): BlockIslandState? =
        BlockIslandState.fromJson(islandPrefs.getString("world", "").orEmpty())

    private fun islandSession(island: BlockIslandState) = with(island.world) { "$seed:$width:$height" }

    @Synchronized fun relic(): RelicRun? = ledger.read().run

    @Synchronized fun saveIsland(next: BlockIslandState) {
        check(islandPrefs.edit().putString("world", next.toJson()).commit()) {
            "无法保存岛屿，本次操作未确认。"
        }
    }

    @Synchronized fun relicCompanion(runId: String, id: String, choice: IslandActorChoice): Boolean =
        runCatching { ledger.companion(runId, id, choice).also { syncRelic(it); queueRelicImpacts(it.run) } }.isSuccess

    @Synchronized fun pulseRelic(runId: String): RelicRun? {
        val before = relic()?.takeIf { it.id == runId } ?: return null
        val actors = GameCoopPacing.relicTickActors(before)
        if (actors.isEmpty()) return null
        val result = ledger.perform("companion_tick", autonomousIds = actors, expectedRunId = runId)
        syncRelic(result)
        queueRelicImpacts(result.run)
        return result.run?.takeIf { it.id == runId && it.teamSteps > before.teamSteps }
    }

    private fun syncRelic(snapshot: RelicSnapshot) {
        ledger.syncExperiences(snapshot, store)
    }

    private fun profiles() = MigratedDomainStores.characters.settings.value
    private fun validId(id: String): Boolean = id.isNotBlank() && profiles().containsKey(id)

    private fun initialRoster() {
        if (prepared) return
        val lockedIsland = if (kind == "island") islandVisits.active() else null
        val liveRelic = if (kind == "relic") relic()?.takeIf {
            it.phase in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)
        } else null
        val locked = lockedIsland?.companions ?: liveRelic?.allies?.map { it.id }
        party.addAll((locked ?: firstParty).filter(::validId).distinct().take(2))
        prepared = true
    }

    /** Authoritative end before the WebView is released, never an ordinary result. */
    @Synchronized fun interrupt(): GameInterruptionReceipt? = if (kind == "island") {
        islandVisits.interrupt()?.let { GameInterruptionReceipt("block_island", it.id, it.companions) }
    } else {
        ledger.interruptActiveRun()?.let { run ->
            GameInterruptionReceipt("relic_escape", run.id, run.allies.map { it.id })
        }
    }

    @Synchronized private fun bootstrap(): JSONObject {
        initialRoster()
        val snapshot = if (kind == "relic") ledger.read() else null
        val run = snapshot?.run
        val weapons = snapshot?.purchasedWeapons.orEmpty()
        val saved = if (kind == "island") islandVisits.active()?.id else run?.id
        return JSONObject().put("party", JSONArray(party.toList()))
            .put("roles", JSONArray(profiles().values.sortedBy { it.displayName }.map { character ->
                JSONObject().put("id", character.characterId).put("name", character.displayName)
            }))
            .put("session", saved ?: JSONObject.NULL)
            .put("activeRun", if (kind == "island") islandVisits.active() != null
                else run?.phase in listOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED))
            .put("lockedParty", if (kind == "island") islandVisits.active() != null
                else run?.phase in listOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED))
            .put("weapons", JSONArray(weapons.sorted()))
            .apply {
                if (snapshot != null) {
                    put("collection", relicCollection(snapshot))
                    put("shop", relicShop(snapshot))
                }
            }
    }

    private fun relicShop(snapshot: RelicSnapshot): JSONObject = JSONObject()
        .put("coins", snapshot.coins)
        .put("kits", snapshot.kits)
        .put("weapon", snapshot.weapon)
        .put("satchelLevel", snapshot.satchelLevel)
        .put("satchelCapacity", RelicEscapeRules.CAPACITY + snapshot.satchelLevel * 2)
        .put("satchelCost", RelicCampUpgrades.satchelCost(snapshot.satchelLevel) ?: JSONObject.NULL)
        .put("purchasedWeapons", JSONArray(snapshot.purchasedWeapons.sorted()))
        .put("kitPrice", 70)
        .put("weaponUpgradePrice", 350)
        .put("bowPrice", 650)

    private fun relicCollection(snapshot: RelicSnapshot): JSONObject = JSONObject()
        .put("owned", JSONArray(snapshot.vault.map { it.json().put("displayGrade", RelicCollectibles.displayGrade(it).coerceAtLeast(2)) }))
        .put("discovered", JSONArray(snapshot.discovered.sorted()))
        .put("groups", JSONArray(RelicExpedition.namesByGrade.mapIndexed { index,names ->
            JSONObject().put("grade",index+2).put("label",RelicQuality.at(index+2).label)
                .put("items",JSONArray(names.map { name ->
                    JSONObject().put("name",name).put("grade",index+2)
                        .put("power",RelicExpedition.powers[name]?.second.orEmpty())
                }))
        }))
        .put("featured",snapshot.featuredLootId.orEmpty())
        .put("fragments",snapshot.starFragments)
        .put("adventureLevel",1+snapshot.successes/5)
        .put("successes",snapshot.successes)

    /** Only a reply from the existing game invitation path adds the real character. */
    suspend fun invite(id: String): JSONObject {
        val current = synchronized(this) {
            initialRoster()
            check(if (kind == "island") islandVisits.active() == null
                else relic()?.phase !in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)) {
                "本局已经开始，参与者已锁定；结束本局后才能重新组队。"
            }
            check(validId(id) && id !in party && party.size < 2) { "这个角色现在无法入队。" }
            party.toList()
        }
        val (accepted, speech) = if (kind == "island") {
            IslandInvitation.ask(id, current).getOrThrow().let { it.accepted to it.speech }
        } else {
            RelicLobbyInvitation.ask(id, current).getOrThrow().let { it.accepted to it.speech }
        }
        return synchronized(this) {
            // An invitation can finish its model call after the owner started a
            // round. Revalidate against the persisted run, not the old lobby.
            val stillPending = if (kind == "island") islandVisits.active() == null
                else relic()?.phase !in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)
            val joined = stillPending && accepted && validId(id) && party.size < 2 && party.add(id)
            if (joined) GameInvitationContinuity.recordPartyJoined(app, id, gameId, partySession)
            JSONObject().put("party", JSONArray(party.toList()))
                .put("message", if (!stillPending) "本局已经开始，邀请不会再改变参与者。"
                    else speech.ifBlank { if (joined) "接受邀请，已入队。" else "这次先不加入。" })
        }
    }

    @Synchronized fun request(q: JSONObject): JSONObject {
        val verb = q.optString("verb")
        if (verb == "lobby") return bootstrap()
        if (kind == "relic" && verb in setOf("feature", "redeem_star")) {
            val updated=if(verb=="feature") ledger.featureLoot(q.optString("id")) else ledger.redeemStar()
            return relicCollection(updated).put("shop", relicShop(updated))
        }
        if (kind == "relic" && verb in setOf("buy_kit", "upgrade_weapon", "buy_bow", "upgrade_satchel", "sell_loot")) {
            val updated = when (verb) {
                "buy_kit" -> ledger.buyKit()
                "upgrade_weapon" -> ledger.upgradeWeapon()
                "buy_bow" -> ledger.buyBow()
                "upgrade_satchel" -> ledger.upgradeSatchel()
                else -> ledger.sellLoot(q.optString("id"))
            }
            return bootstrap().put("collection", relicCollection(updated)).put("shop", relicShop(updated))
        }
        if (verb == "remove") {
            check(if (kind == "island") islandVisits.active() == null
                else relic()?.phase !in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)) {
                "本局已经开始，不能中途更换队友。"
            }
            val id = q.optString("actor")
            if (party.remove(id)) GameInvitationContinuity.recordPartyLeft(app, id, gameId, partySession)
            return JSONObject().put("party", JSONArray(party.toList()))
        }
        check(verb in setOf("view", "act", "start", "resume")) { "未知游戏指令。" }
        val input = ArcadeInput.read(q)
        val selected = input.selected.takeUnless { verb == "act" && input.action == "move" }
        return if (kind == "island") {
            val before = island()
            val current = when (verb) {
                "start" -> {
                    val ongoing = islandVisits.active()
                    if (ongoing != null) {
                        store.selectCharacters(ongoing.companions)
                        checkNotNull(before) { "本次岛屿探索的存档缺失，请先核实存档。" }
                    } else {
                        initialRoster()
                        val ids = party.filter(::validId)
                        val next = if (before == null) ArcadeMaps.coast(4317, ids)
                            else with(BlockIslandRules) { before.withPartners(ids) }
                        val visit = islandVisits.begin(next, ids)
                        store.selectCharacters(visit.companions)
                        visit.companions.forEach {
                            GameInvitationContinuity.recordPartyStarted(app, it, gameId, visit.id)
                        }
                        next
                    }
                }
                else -> {
                    val saved = checkNotNull(before) { "暂无岛屿存档。" }
                    val visit = checkNotNull(islandVisits.active()) {
                        "本次探索已经结束；请回大厅重新开始。"
                    }
                    check(q.optString("session") == visit.id) { "本次探索已更换，请重新进场。" }
                    if (verb == "act") {
                        val ids = if (islandAutonomous) saved.world.friends.map { it.id }.toSet() else emptySet()
                        arcadeIslandAct(saved, input, ids).also { if (it != saved) saveIsland(it) }
                    } else saved
                }
            }
            val placed = verb == "act" && input.action == input.build && current.world.turns > (before?.world?.turns ?: 0)
            arcadeIslandView(current, selected, input.facing, if (placed) "" else input.build)
                .put("session", checkNotNull(islandVisits.active()) { "岛屿探索已经结束" }.id)
        } else {
            var step: ArcadeRelicStep? = null
            val before = ledger.read()
            val snapshot = when (verb) {
                "start" -> {
                    initialRoster()
                    val ids = party.filter(::validId)
                    val difficulty = RelicDifficulty.entries.firstOrNull { it.name == q.optString("difficulty") }
                        ?: RelicDifficulty.NORMAL
                    val profession = RelicProfession.entries.firstOrNull { it.name == q.optString("profession") }
                        ?: RelicProfession.SCOUT
                    val selectedPower = before.vault.firstOrNull { it.id==q.optString("relic") }?.name
                        ?.takeIf { it in RelicExpedition.powers }.orEmpty()
                    val requestedKits = if (q.has("kits")) q.optInt("kits", 1).coerceIn(0, minOf(3, before.kits))
                        else minOf(1, before.kits)
                    val started = ledger.begin(ids, requestedKits, difficulty,
                        q.optString("weapon", "blade"), RelicContract.FIRST_HAUL, profession) {
                        when(q.optString("map")) {
                            "cloister" -> ArcadeMaps.cloister(it,false)
                            "ambush" -> ArcadeMaps.cloister(it,true)
                            else -> RelicExpedition.create(it).copy(relicPower=selectedPower)
                        }
                    }
                    if (started.run?.id != before.run?.id) {
                        store.selectCharacters(ids)
                        ids.forEach { GameInvitationContinuity.recordPartyStarted(app, it, gameId, partySession) }
                    }
                    started
                }
                "act" -> ledger.playArcade(q.optString("session"), input).let { (updated, receipt) ->
                    step = receipt
                    updated
                }
                else -> before.also {
                    check(it.run?.id == q.optString("session")) { "对局已切换，请重新进场。" }
                }
            }
            if (verb != "view") syncRelic(snapshot)
            val current = checkNotNull(snapshot.run) { "暂无遗迹存档。" }
            val view = arcadeRelicView(current, selected, input.facing).put("session", current.id)
            val pending = pendingRelicImpacts?.takeIf { it.first == current.id }?.second.orEmpty()
            pendingRelicImpacts = null
            step?.annotate(view, pending) ?: view.addRelicImpacts(current, pending)
        }
    }
}
