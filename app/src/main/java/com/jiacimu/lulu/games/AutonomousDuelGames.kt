package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.DigitalLifeProfileStore
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ResidentSocialMailbox
import com.jiacimu.lulu.data.SharedExperienceTimeline
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

/** Rules shared by protagonist↔protagonist, protagonist↔resident and resident↔resident.
 * Players only know exposed memory cards; no model call is purchased for every flip/roll. */
internal object AutonomousDuelRules {
    const val MEMORY_PAIRS = 12
    val games = mapOf("yacht_dice" to "快艇骰子", "memory_match" to "记忆配对", "skyfall" to "极限跳伞")
    data class Match(val gameId: String, val points: List<Int>, val turns: Int, val details: JSONObject) {
        init { require(points.size == 2) }
    }

    fun play(gameId: String, seed: Int): Match {
        require(gameId in setOf("yacht_dice", "memory_match")) { "该玩法由独立规则引擎负责结算" }
        val random = Random(seed)
        if (gameId == "yacht_dice") {
            val sheets = List(2) { linkedMapOf<YachtCategory, Int>() }
            val turns = JSONArray()
            for (round in 1..YachtCategory.entries.size) {
                for (player in 0..1) {
                    var dice = List(5) { random.nextInt(1, 7) }
                    val rolls = JSONArray().put(JSONArray(dice))
                    repeat(2) {
                        val held = chooseYachtHolds(dice)
                        dice = dice.mapIndexed { index, number ->
                            if (index in held) number else random.nextInt(1, 7)
                        }
                        rolls.put(JSONArray(dice))
                    }
                    val category = YachtCategory.entries.filterNot { it in sheets[player] }
                        .maxByOrNull { scoreYacht(it, dice) }
                        ?: error("快艇骰子类别不足")
                    val scored = scoreYacht(category, dice)
                    sheets[player][category] = scored
                    turns.put(JSONObject().put("round", round).put("player", player)
                        .put("rolls", rolls).put("category", category.name)
                        .put("points", scored).put("total", sheets[player].values.sum()))
                }
            }
            return Match(gameId, sheets.map { it.values.sum() }, turns.length(),
                JSONObject().put("game", gameId).put("mode", "ai_duel")
                    .put("completed", true).put("roundCountPerPlayer", YachtCategory.entries.size)
                    .put("scoreSheets", JSONObject().apply {
                        sheets.forEachIndexed { i, sheet ->
                            put("player$i", JSONObject().put("total", sheet.values.sum())
                                .put("categories", JSONObject().apply {
                                    YachtCategory.entries.forEach { put(it.name, sheet[it] ?: 0) }
                                }))
                        }
                    }).put("turns", turns))
        }
        val symbols = listOf("🌙", "🍰", "🎧", "🌸", "🧸", "☕",
            "⭐", "🐚", "🎲", "🦋", "🍀", "🍓")
        val cards = symbols.flatMap { listOf(it, it) }.shuffled(random)
        val observed = mutableMapOf<Int, String>()
        val matched = mutableSetOf<Int>()
        val pairs = intArrayOf(0, 0)
        val turns = JSONArray()
        var player = 0
        var moves = 0
        while (matched.size < cards.size) {
            // The same observed-card strategy as the interactive memory game:
            // unknown backs are never peeked at for either participant.
            val first = chooseObservedMemoryCard(
                MemoryMatchState(cards = cards, matched = matched, observed = observed), random)
                ?: error("记忆配对未能找到第一张牌")
            observed[first] = cards[first]
            val second = chooseObservedMemoryCard(
                MemoryMatchState(cards = cards, matched = matched, opened = setOf(first), observed = observed), random)
                ?: error("记忆配对未能找到第二张牌")
            observed[second] = cards[second]
            val success = cards[first] == cards[second]
            if (success) {
                matched.add(first)
                matched.add(second)
                pairs[player]++
            }
            moves++
            turns.put(JSONObject().put("player", player).put("first", first)
                .put("second", second).put("firstValue", cards[first])
                .put("secondValue", cards[second]).put("matched", success)
                .put("pairs", JSONArray(listOf(pairs[0], pairs[1]))))
            if (!success) player = 1 - player
        }
        return Match(gameId, pairs.toList(), moves,
            JSONObject().put("game", gameId).put("mode", "ai_duel")
                .put("completed", true).put("pairCount", MEMORY_PAIRS)
                .put("cards", JSONArray(cards)).put("turns", turns))
    }
}

/** A game-room invitation, NOT a second relationship or chat store.
 * Only the addressee's explicit accepted decision starts a match. */
internal object AutonomousDuelGames {
    private const val PREFS = "lulu_autonomous_duel_v1"
    private const val KEY = "invites"
    data class Invite(val id: String, val from: String, val to: String,
        val gameId: String, val status: String, val text: String)
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun entries(context: Context): MutableList<JSONObject> = runCatching {
        val array = JSONArray(prefs(context).getString(KEY, "[]"))
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun commit(context: Context, list: List<JSONObject>) {
        check(prefs(context).edit().putString(KEY, JSONArray(list).toString()).commit()) {
            "双人邀约状态未能安全保存"
        }
    }
    private fun JSONObject.toInvite() = Invite(optString("id"), optString("from"),
        optString("to"), optString("gameId"), optString("status"), optString("text"))

    /** A withdrawn/edited mail can no longer authorize accepting its old invitation. */
    private fun hasLiveDelivery(row: JSONObject): Boolean {
        val target = row.optString("to")
        val mailId = row.optString("mailId")
        if (target.isBlank() || mailId.isBlank()) return false
        return SharedExperienceTimeline.eventsByIds(target,
            listOf("native-mail-$mailId-viewer-$target")).any { event ->
            event.revision == 1L && event.source == "character-message" &&
                event.channel == "数字人物私信"
        }
    }

    @Synchronized fun pendingFor(context: Context, role: String): List<Invite> =
        entries(context).filter { it.optString("to") == role &&
            it.optString("status") == "pending" && hasLiveDelivery(it) }.map { it.toInvite() }

    @Synchronized fun contextFor(context: Context, role: String): String {
        val pending = pendingFor(context, role)
        val outgoing = entries(context).filter { it.optString("from") == role &&
            it.optString("status") in setOf("preparing", "pending", "accepted") }
        // Only the participants' own non-withdrawn outcome evidence can make
        // a finished match part of their shared personal history.
        val settled = entries(context).asSequence().filter { row ->
            role in setOf(row.optString("from"), row.optString("to")) &&
                row.optString("status") in setOf("finished", "declined", "arranged")
        }.filter { row ->
            val kind = if (row.optString("status") == "finished") "duel-game" else "duel-invite"
            SharedExperienceTimeline.eventsByIds(role,
                listOf("${kind}-${row.optString("id")}-${role}")).any {
                it.source == kind && it.revision == 1L &&
                    it.evidenceKind == EventEvidenceKind.Observation
            }
        }.sortedByDescending { it.optString("resolvedAt").ifBlank {
            it.optString("createdAt") } }.take(4).toList()
        return buildString {
            appendLine("【游戏馆真人物对抗｜是否邀请、接受或拒绝完全由本人决定】")
            appendLine("可邀真正认识的数字人物：${ResidentSocialMailbox.visibleContacts(role).joinToString("、") { "$it=${MigratedDomainStores.characters.get(it).displayName}" }.ifBlank { "当前没有可邀请的熟人" }}")
            if (pending.isNotEmpty()) {
                appendLine("本人收到尚未回答的对局邀请：")
                pending.forEach { invite ->
                    appendLine("- challengeId=${invite.id}；游戏=${GameInvitationCatalog.title(invite.gameId)}；邀请者=${invite.from}；原话=${invite.text.take(120)}")
                }
            }
            if (outgoing.isNotEmpty()) {
                appendLine("本人提出、尚未结算的邀请（preparing 尚未确认送达）：")
                outgoing.takeLast(5).forEach {
                    appendLine("- challengeId=${it.optString("id")}；收件人=${it.optString("to")}；状态=${it.optString("status")}")
                }
            }
            if (settled.isNotEmpty()) {
                appendLine("【本人真正共同经历过的对局与邀约结果｜可以成为下次交往的话题】")
                settled.forEach { row ->
                    val peerId = if (row.optString("from") == role) row.optString("to")
                        else row.optString("from")
                    val peerName = MigratedDomainStores.characters.settings.value[peerId]?.displayName ?: peerId
                    val gameName = GameInvitationCatalog.title(row.optString("gameId")).orEmpty()
                    val outcome = when (row.optString("status")) {
                        "finished", "arranged" -> row.optString("result").take(240)
                        else -> "邀约被拒绝，未开局"
                    }
                    appendLine("- challengeId=${row.optString("id")}；伙伴=${peerName}($peerId)；${gameName}；${outcome}")
                }
                appendLine("这是双方已有的共同经历，不是今天自动发生的新一局；本人可选择谈论、再次邀请或暂时不联系。")
            }
            append("邀请送达不是应邀；对方明确接受后才开始同一局真实游戏，结束后双方各自得知胜负和成绩。")
        }
    }

    @Synchronized fun invite(context: Context, from: String, to: String,
        gameId: String, text: String, now: Instant = Instant.now(),
        stake: Long? = null, exit: Double? = null): Invite {
        ResidentSocialMailbox.initialize(context)
        require(gameId in GameInvitationCatalog.titles) { "该游戏尚未有真实可进入的游戏馆入口" }
        require(text.isNotBlank()) { "发出邀请须提供本人想说的话" }
        if (gameId == "skyfall") require(stake != null && stake in 100L..SkyfallRules.MAX_STAKE &&
            exit != null && exit in SkyfallRules.MIN_JUMP..SkyfallRules.MAX_MULTIPLIER) {
            "跳伞邀约必须由邀请者本人决定有效投入和开伞倍率"
        }
        require(ResidentSocialMailbox.canContact(from, to) &&
            DigitalLifeProfileStore.isEnabled(from) &&
            DigitalLifeProfileStore.isEnabled(to)) { "双方必须是真实可联系的数字人物" }
        require(DigitalLifeProfileStore.allowsTimestamp(from, now) &&
            DigitalLifeProfileStore.allowsTimestamp(to, now)) { "邀请时间早于人物诞生时间" }
        val all = entries(context)
        all.firstOrNull { it.optString("from") == from && it.optString("to") == to &&
            it.optString("gameId") == gameId && it.optString("status") == "pending" &&
            hasLiveDelivery(it) }
            ?.let { return it.toInvite() }
        val id = UUID.randomUUID().toString()
        val row = JSONObject().put("id", id).put("from", from).put("to", to)
            .put("gameId", gameId).put("text", text.trim().take(240))
            .put("status", "preparing").put("createdAt", now.toString())
        if (gameId == "skyfall") row.put("stakeFrom", stake).put("exitFrom", exit)
        all.add(row)
        commit(context, all)
        try {
            // Same durable character↔character QQ mailbox and its wake/observations.
            // Never create a fake owner-chat invitation or speak for the recipient.
            val delivered = ResidentSocialMailbox.send(from, to,
                "[游戏馆邀约|$id|$gameId] ${text.trim().take(240)}",
                at = now)
            row.put("mailId", delivered.id)
        } catch (error: Exception) {
            row.put("status", "delivery_failed")
            commit(context, all)
            throw error
        }
        row.put("status", "pending")
        commit(context, all)
        return row.toInvite()
    }

    /** A reply may be replayed after a crash; deterministic match IDs and record IDs
     * mean partial settlement cannot award/record a second game. */
    @Synchronized fun respond(context: Context, role: String, id: String,
        decision: String, now: Instant = Instant.now(),
        stake: Long? = null, exit: Double? = null): String {
        require(decision in setOf("accept", "decline")) { "只能由受邀者选择接受或拒绝" }
        val all = entries(context)
        val row = all.firstOrNull { it.optString("id") == id }
            ?: error("没有这份真实对局邀请")
        require(row.optString("to") == role) { "不能代其他人答复游戏邀约" }
        val status = row.optString("status")
        if (status == "declined") return "之前已拒绝这份游戏邀请"
        if (status == "finished" || status == "arranged") return row.optString("result")
        require(status == "pending" || (status == "accepted" && decision == "accept")) {
            "该邀请尚未送达、已取消或不再接受操作"
        }
        if (status == "pending") require(hasLiveDelivery(row)) {
            "原始游戏邀请已撤回或不再有效，不能据此替对方开局"
        }
        val from = row.getString("from")
        val gameId = row.getString("gameId")
        if (decision == "decline") {
            row.put("status", "declined").put("resolvedAt", now.toString())
            commit(context, all)
            val summary = "${MigratedDomainStores.characters.get(role).displayName}拒绝了《${GameInvitationCatalog.title(gameId)}》邀约；没有开局。"
            recordOutcome(id, listOf(from, role), summary, now, "duel-invite")
            return summary
        }
        if (gameId == "skyfall") {
            if (status == "pending") {
                require(stake != null && stake in 100L..SkyfallRules.MAX_STAKE &&
                    exit != null && exit in SkyfallRules.MIN_JUMP..SkyfallRules.MAX_MULTIPLIER) {
                    "跳伞受邀者必须自己决定有效投入和开伞倍率"
                }
                row.put("stakeTo", stake).put("exitTo", exit)
                row.put("status", "accepted")
                commit(context, all)
            }
            val actors = listOf(from, role)
            val names = actors.map { MigratedDomainStores.characters.get(it).displayName }
            val bets = listOf(
                SkyfallBet("role:$from", names[0], row.getLong("stakeFrom"), row.getDouble("exitFrom")),
                SkyfallBet("role:$role", names[1], row.getLong("stakeTo"), row.getDouble("exitTo")),
            )
            val ledger = SkyfallLedger(context)
            actors.forEachIndexed { index, actor ->
                ledger.claim("role:$actor", names[index], daily = true, now = now)
            }
            val outcome = ledger.settleRoleDuel("duel-$id", bets, now.toEpochMilli())
            val details = outcome.results.joinToString("；") { result ->
                val gain = result.payout - result.stake
                "${result.name}投入${result.stake}枚、计划${String.format(java.util.Locale.US, "%.2f", result.jump)}倍开伞，" +
                    if (result.payout == 0L) "坠毁损失${result.stake}枚" else "落地拿回${result.payout}枚（净收益${gain}）"
            }
            val summary = "《极限跳伞》双人局：$details；本局隐藏危险线" +
                String.format(java.util.Locale.US, "%.2f", outcome.crash) + "倍。"
            recordOutcome(id, actors, summary, now, "duel-game")
            row.put("status", "finished").put("result", summary)
                .put("resolvedAt", now.toString())
            commit(context, all)
            return summary
        }
        if (gameId !in AutonomousDuelRules.games) {
            // All actual interactive routes can be invited. A role-to-role autonomous
            // outcome only exists for games with a real shared rule engine.
            val title = requireNotNull(GameInvitationCatalog.title(gameId))
            val summary = MigratedDomainStores.characters.get(role).displayName +
                "接受了" + MigratedDomainStores.characters.get(from).displayName +
                "的《" + title + "》邀约；双方已约定可以一起进入游戏馆，但尚未" +
                "进入同一真实房间，也没有自动比赛结算、胜负或游戏币变化。"
            row.put("status", "arranged").put("result", summary)
                .put("resolvedAt", now.toString())
            commit(context, all)
            recordOutcome(id, listOf(from, role), summary, now, "duel-invite")
            return summary
        }
        if (status == "pending") {
            row.put("status", "accepted")
            commit(context, all)
        }
        val match = AutonomousDuelRules.play(gameId, id.hashCode())
        val actors = listOf(from, role)
        val names = actors.map { MigratedDomainStores.characters.get(it).displayName }
        val title = requireNotNull(GameInvitationCatalog.title(gameId))
        val outcome = when {
            match.points[0] > match.points[1] -> "胜者：${names[0]}"
            match.points[1] > match.points[0] -> "胜者：${names[1]}"
            else -> "平局"
        }
        val units = if (gameId == "memory_match") "对" else "分"
        val summary = "${names[0]} ${match.points[0]}$units，${names[1]} ${match.points[1]}$units；$outcome。" +
            if (gameId == "memory_match") "全场${match.turns}次翻牌回合，12对全部找齐。"
            else "双方各完成13轮计分。"
        LuluGames.initialize(context)
        actors.forEachIndexed { i, actor ->
            val details = JSONObject(match.details.toString())
                .put("challengeId", id)
                .put("participantIds", JSONArray(actors))
                .put("participantNames", JSONArray(names))
                .put("points", JSONArray(match.points))
                .put("winnerIds", JSONArray(actors.filterIndexed { index, _ ->
                    match.points[index] == match.points.maxOrNull()
                }))
                .put("playerIndex", i)
            if (gameId == "yacht_dice") {
                val sheets = details.getJSONObject("scoreSheets")
                names.forEachIndexed { index, name ->
                    sheets.getJSONObject("player$index").put("name", name)
                }
            }
            LuluGames.store.recordExternalGame(
                if (gameId == "memory_match") LuluGameType.MemoryMatch else LuluGameType.YachtDice,
                title, match.points[i], 0, summary, details.toString(),
                characterIdOverride = actor, playedWithCharacterOverride = false,
                recordIdOverride = "duel-$id-$actor")
        }
        recordOutcome(id, actors, summary, now, "duel-game")
        row.put("status", "finished").put("result", summary)
            .put("resolvedAt", now.toString())
        commit(context, all)
        return summary
    }

    private fun recordOutcome(id: String, actors: List<String>, summary: String,
        now: Instant, source: String) {
        actors.forEach { actor ->
            SharedExperienceTimeline.record(
                eventId = "$source-$id-$actor", characterId = actor,
                channel = "游戏馆人物对战", speaker = "游戏馆",
                content = summary, source = source,
                occurredAt = now, evidenceKind = EventEvidenceKind.Observation,
                triggerExtraction = false)
        }
    }
}
