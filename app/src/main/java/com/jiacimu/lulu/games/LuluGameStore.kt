package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.EventEvidenceKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

/** Stable main excludes the two unfinished worlds; game keeps both.
 * Preserve world save parsers on main so switching APK editions never loses data. */
internal object LuluGameEdition {
    const val worldGamesEnabled = true
    fun available(gameId: String): Boolean =
        // Retired games stay readable as historical records, never relaunchable.
        gameId !in setOf("deep_sea", "deep_sea_journey", "perfect_man", "rapport_quiz", "rankings", "block_island") &&
            (worldGamesEnabled || gameId !in setOf("relic_escape", "star_bridge"))
}

/** Product-parity game identifiers from lulu/master plus Lulu1 additions. */
enum class LuluGameType {
    PerfectMan,
    RoleplayAdventure,
    TurtleSoup,
    RapportQuiz,
    RockPaperScissors,
    YachtDice,
    Gomoku,
    MemoryMatch,
    DeepSeaJourney, // Legacy record decoder: keep old game history readable.
    MoodGuess,
    RelicEscape,
}

/** A single validated invitation catalogue for the autonomous brain and actual chat executor.
 * All actually implemented interactive routes are inviteable via the SAME owner-chat action;
 * off-screen resident-vs-resident settlement depends on a separate rule-engine catalogue. */
object GameInvitationCatalog {
    val titles: Map<String, String> = linkedMapOf(

        "relic_escape" to "迷雾摸金",
        "star_bridge" to "星桥旅伴",
        "turtle_soup" to "海龟汤",
        "yacht_dice" to "快艇骰子",
        "skyfall" to "极限跳伞",
        "memory_match" to "记忆配对",
        "gomoku" to "五子棋",
        "roleplay" to "跑团",
    ).filterKeys(LuluGameEdition::available)
    fun title(gameId: String): String? = titles[gameId.trim().lowercase()]
}

/** Games whose real solo execution is connected to the character action runtime. */
object AutonomousGameCatalog {
    const val MEMORY_MATCH = "memory_match"
    const val YACHT_DICE = "yacht_dice"
    const val RELIC_ESCAPE = "relic_escape"
    val gameNames: Map<String, String> = linkedMapOf(
        MEMORY_MATCH to "记忆配对",
        YACHT_DICE to "快艇骰子",

        RELIC_ESCAPE to "迷雾摸金",
    ).filterKeys(LuluGameEdition::available)
    fun title(gameId: String): String? = gameNames[gameId.trim().lowercase()]
}

data class LuluGameRecord(
    val id: String = UUID.randomUUID().toString(),
    val type: LuluGameType,
    val title: String,
    val score: Int,
    val rewardCoins: Int,
    val characterId: String,
    val playedWithCharacter: Boolean,
    /** True only for real character-owned autonomous runs, not owner-only games. */
    val characterSolo: Boolean = false,
    val summary: String,
    val detailsJson: String = "{}",
    val characterReply: String = "",
    val activityMessageId: String? = null,
    val createdAt: Instant = Instant.now(),
)

data class AutonomousGameResult(
    val recordId: String,
    val gameId: String,
    val title: String,
    val score: Int,
    val summary: String,
    val detailsJson: String,
)

data class MemoryMatchState(
    // A room owns its opponent; selecting someone in another game cannot hijack this turn.
    val opponentId: String? = null,
    val id: String = UUID.randomUUID().toString(),
    val cards: List<String> = listOf("🌙", "🍰", "🎧", "🌸", "🧸", "☕", "🌙", "🍰", "🎧", "🌸", "🧸", "☕").shuffled(),
    val opened: Set<Int> = emptySet(),
    val matched: Set<Int> = emptySet(),
    // Only cards actually flipped during this match may inform the opponent.
    val observed: Map<Int, String> = emptyMap(),
    val moves: Int = 0,
    // Each duel participant gets the same shuffled deck, but owns independent progress.
    // The opponent must never inherit positions only the owner has turned over.
    val characterOpened: Set<Int> = emptySet(),
    val characterMatched: Set<Int> = emptySet(),
    val characterObserved: Map<Int, String> = emptyMap(),
    val characterMoves: Int = 0,
    val userPairs: Int = 0,
    val characterPairs: Int = 0,
    val turn: MemoryTurn = MemoryTurn.User,
    val lastEvent: String = "轮到你翻牌",
    val finished: Boolean = false,
)

enum class MemoryTurn { User, Character }

/** Both players complete their OWN identical deck; skip someone already finished. */
internal fun nextMemoryTurn(game: MemoryMatchState): MemoryTurn = when {
    game.opponentId == null -> MemoryTurn.User
    game.turn == MemoryTurn.User && game.characterMatched.size == game.cards.size -> MemoryTurn.User
    game.turn == MemoryTurn.Character && game.matched.size == game.cards.size -> MemoryTurn.Character
    game.turn == MemoryTurn.User -> MemoryTurn.Character
    else -> MemoryTurn.User
}

/**
 * The companion may remember cards that were actually exposed to either player,
 * but must never inspect the still-hidden deck to choose a match.
 * A random unknown card is a legitimate exploratory move.
 */
internal fun chooseObservedMemoryCard(
    game: MemoryMatchState,
    random: kotlin.random.Random = kotlin.random.Random.Default,
): Int? {
    val available = game.cards.indices.filter { it !in game.matched && it !in game.opened }
    if (available.isEmpty()) return null
    val known = available.filter { it in game.observed }
    val choice = if (game.opened.isNotEmpty()) {
        val firstValue = game.observed[game.opened.first()]
        known.firstOrNull { game.observed[it] == firstValue }
    } else {
        known.firstNotNullOfOrNull { first ->
            known.firstOrNull { it != first && game.observed[it] == game.observed[first] }?.let { first }
        }
    }
    return choice ?: available.random(random)
}



data class MoodGuessRound(
    val clue: String,
    val options: List<String>,
    val answer: String,
)

data class LuluGameState(
    val coins: Int = 0,
    val selectedCharacterId: String = "lulu",
    val selectedCharacterIds: List<String> = listOf("lulu"),
    val playWithCharacter: Boolean = true,
    val memoryMatch: MemoryMatchState = MemoryMatchState(),
    val moodRound: MoodGuessRound = defaultMoodRounds().first(),
    val moodAnswered: String? = null,
    val records: List<LuluGameRecord> = emptyList(),
)

class LuluGameStore internal constructor(context: Context) {
    private val applicationContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(loadState())
    val state: StateFlow<LuluGameState> = mutableState.asStateFlow()

    init {
        // Preserve the existing currency migration, without reading/writing the
        // shared wallet on every process start once its idempotent receipt exists.
        if (!prefs.getBoolean("legacy-arcade-balance-checked-v1", false)) {
            val legacy = mutableState.value.coins.toLong()
            if (legacy > 0) SkyfallLedger(applicationContext).credit("user", "你", legacy, "legacy-arcade-balance-v1")
            prefs.edit().putBoolean("legacy-arcade-balance-checked-v1", true).apply()
        }
    }

    /** Called only when the owner opens the hall, on IO. No chat/memory reset,
     * current saves, wallet or model request is part of this migration. */
    internal fun cleanRetiredGames() {
        if (prefs.getBoolean("retired-island-cleanup-v1", false)) return
        for (name in listOf("lulu_block_island_game_v1", "lulu_block_island_v2",
            "lulu_expedition_homestead_v1", "block_island_v2")) {
            if (applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).all.isNotEmpty()) {
                check(applicationContext.deleteSharedPreferences(name)) { "旧游戏存档清理失败：$name" }
            }
        }
        val solo = applicationContext.getSharedPreferences("character_solo_world_v1", Context.MODE_PRIVATE)
        val obsolete = solo.all.keys.filter { it.startsWith("island:") }
        if (obsolete.isNotEmpty()) {
            check(solo.edit().apply { obsolete.forEach { remove(it) } }.commit()) { "旧岛屿独玩存档清理失败" }
        }
        // Unsupported record types are ignored by loadState and omitted on
        // the next ordinary game save. Do not rewrite the live history here.
        check(prefs.edit().putBoolean("retired-island-cleanup-v1", true).commit())
    }

    /** Unfinished Yacht play survives chat navigation, activity recreation and process death. */
    @Synchronized
    internal fun yachtMatch(): YachtMatchSnapshot? =
        YachtMatchSnapshot.fromJson(prefs.getString(KEY_YACHT_MATCH, null))

    @Synchronized
    internal fun openYachtMatch(): YachtMatchSnapshot {
        yachtMatch()?.let { return it }
        val snapshot = mutableState.value
        val companions = if (snapshot.playWithCharacter) snapshot.selectedCharacterIds.distinct().take(3)
            else emptyList()
        val match = YachtMatchSnapshot(companionIds = companions)
        check(prefs.edit().putString(KEY_YACHT_MATCH, match.toJson()).commit()) {
            "无法保存快艇对局，已拒绝开始以避免丢失进度"
        }
        return match
    }

    @Synchronized
    internal fun saveYachtMatch(next: YachtMatchSnapshot) {
        if (yachtMatch()?.id != next.id) return
        check(prefs.edit().putString(KEY_YACHT_MATCH, next.toJson()).commit()) {
            "快艇对局保存失败，请勿退出当前游戏"
        }
    }

    @Synchronized
    internal fun restartYachtMatch(companionIds: List<String>? = null): YachtMatchSnapshot {
        val previous = yachtMatch()
        val match = YachtMatchSnapshot(
            companionIds = companionIds?.distinct()?.take(3) ?: previous?.companionIds
                ?: mutableState.value.selectedCharacterIds.takeIf { mutableState.value.playWithCharacter }.orEmpty(),
        )
        check(prefs.edit().putString(KEY_YACHT_MATCH, match.toJson()).commit()) {
            "新对局保存失败"
        }
        return match
    }

    /**
     * An accepted invitation is a new concrete room, not the previous unfinished
     * Yacht game with a different opponent. Keep the displaced match recoverable,
     * and write both snapshots in one SharedPreferences transaction.
     */
    @Synchronized
    internal fun enterInvitedYachtMatch(inviterId: String): YachtMatchSnapshot {
        require(inviterId.isNotBlank()) { "邀请者不能为空" }
        val roster = listOf(inviterId.trim())
        val existing = yachtMatch()
        if (existing != null && !existing.completed && existing.companionIds == roster) return existing
        val paused = suspendedYachtMatches() + listOfNotNull(existing?.takeUnless { it.completed })
        val fresh = YachtMatchSnapshot(companionIds = roster)
        check(prefs.edit()
            .putString(KEY_YACHT_MATCH, fresh.toJson())
            .putString(KEY_YACHT_SUSPENDED, JSONArray(paused.distinctBy { it.id }.map { JSONObject(it.toJson()) }).toString())
            .commit()) { "无法安全保存原快艇对局，新邀请尚未开始" }
        return fresh
    }

    /**
     * Explicit owner cancellation: retire the active unfinished room, but preserve
     * its original score sheet for audit. Never treat navigation as cancellation.
     */
    @Synchronized
    internal fun interruptYachtMatch(): YachtMatchSnapshot? {
        val current = yachtMatch() ?: return null
        if (current.completed) return null
        val archived = runCatching {
            JSONArray(prefs.getString(KEY_YACHT_INTERRUPTED, "[]") ?: "[]")
        }.getOrElse { error("旧中断存档损坏；不允许覆盖") }
        archived.put(JSONObject(current.toJson()))
        check(prefs.edit()
            .putString(KEY_YACHT_INTERRUPTED, archived.toString())
            .remove(KEY_YACHT_MATCH)
            .commit()) { "无法保存快艇中断记录，原对局仍可继续" }
        return current
    }

    /** Unfinished rooms displaced by other invitations, without losing their scores. */
    @Synchronized
    internal fun suspendedYachtMatches(): List<YachtMatchSnapshot> {
        val raw = prefs.getString(KEY_YACHT_SUSPENDED, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            YachtMatchSnapshot.fromJson(array.optJSONObject(i)?.toString())
        }.filterNot { it.completed }.distinctBy { it.id }
    }

    /** Swap a saved unfinished room back into play without discarding today's invite. */
    @Synchronized
    internal fun resumeSuspendedYachtMatch(matchId: String): Boolean {
        val paused = suspendedYachtMatches()
        val old = paused.firstOrNull { it.id == matchId } ?: return false
        val current = yachtMatch()
        val remaining = paused.filterNot { it.id == matchId } +
            listOfNotNull(current?.takeUnless { it.completed || it.id == matchId })
        check(prefs.edit()
            .putString(KEY_YACHT_MATCH, old.toJson())
            .putString(KEY_YACHT_SUSPENDED, JSONArray(remaining.distinctBy { it.id }.map { JSONObject(it.toJson()) }).toString())
            .commit()) { "无法恢复旧快艇对局，当前对局仍然保留" }
        selectCharacters(old.companionIds)
        return true
    }

    /** Read-only, participant-scoped live state; never invent a completed result. */
    fun activeGameContext(characterId: String): String =
        yachtMatch()?.contextFor(characterId).orEmpty()

    fun setPlayWithCharacter(enabled: Boolean) = mutate { it.copy(playWithCharacter = enabled) }

    fun selectCharacter(characterId: String) {
        if (characterId.isBlank()) return
        mutate { it.copy(selectedCharacterId = characterId, selectedCharacterIds = listOf(characterId)) }
    }

    fun selectCharacters(characterIds: List<String>) {
        val clean = characterIds.map(String::trim).filter(String::isNotBlank).distinct()
        mutate {
            if (clean.isEmpty()) {
                it.copy(selectedCharacterId = "", selectedCharacterIds = emptyList(), playWithCharacter = false)
            } else {
                it.copy(selectedCharacterId = clean.first(), selectedCharacterIds = clean, playWithCharacter = true)
            }
        }
    }

    /** Start a fresh room with one actual opponent or in solo practice. */
    fun startMemoryMatch(opponentId: String?) {
        val chosen = opponentId?.trim()?.takeIf(String::isNotBlank)
        // Chat invites and other entry points cannot silently replace a started
        // solo game with a character game. Explicit termination is required.
        val running = mutableState.value.memoryMatch
        if (GameSessionExitPolicy.memoryInProgress(running)) return
        mutate { it.withNewMemoryRoom(chosen) }
    }

    /** Enter exactly the inviter's room, or leave a different in-progress board untouched. */
    internal fun enterInvitedMemoryMatch(inviterId: String): Boolean {
        val chosen = inviterId.trim().takeIf(String::isNotEmpty) ?: return false
        while (true) {
            val current = mutableState.value
            val active = current.memoryMatch
            if (active.opponentId == chosen && !active.finished) return true
            if (GameSessionExitPolicy.memoryInProgress(active)) return false
            if (mutableState.compareAndSet(current, current.withNewMemoryRoom(chosen))) {
                persist(mutableState.value)
                return true
            }
        }
    }

    private fun LuluGameState.withNewMemoryRoom(opponentId: String?) = copy(
        selectedCharacterId = opponentId ?: selectedCharacterId,
        selectedCharacterIds = listOfNotNull(opponentId),
        playWithCharacter = opponentId != null,
        memoryMatch = MemoryMatchState(opponentId = opponentId),
    )

    /** Only an explicit owner action can retire a running memory board. */
    fun interruptMemoryMatch(): MemoryMatchState? {
        val previous = mutableState.value.memoryMatch
        if (previous.finished) return null
        mutate { it.copy(memoryMatch = MemoryMatchState()) }
        return previous.takeIf(GameSessionExitPolicy::memoryInProgress)
    }

    /** Fewest completed turns from the owner's own solo games, not character-only runs. */
    fun memorySoloBestMoves(): Int? = mutableState.value.records.asSequence()
        .filter { it.type == LuluGameType.MemoryMatch && !it.characterSolo && !it.playedWithCharacter }
        .mapNotNull { record ->
            runCatching {
                JSONObject(record.detailsJson).takeIf { it.optString("mode") == "solo" }
                    ?.optInt("moves", 0)?.takeIf { it > 0 }
            }.getOrNull()
        }.minOrNull()

    fun openMemoryCard(index: Int) {
        if (mutableState.value.memoryMatch.turn != MemoryTurn.User) return
        openMemoryCard(index, MemoryTurn.User)
    }

    fun openCharacterMemoryCard(index: Int) {
        if (mutableState.value.memoryMatch.opponentId == null || mutableState.value.memoryMatch.turn != MemoryTurn.Character) return
        openMemoryCard(index, MemoryTurn.Character)
    }

    private fun openMemoryCard(index: Int, player: MemoryTurn) {
        val current = mutableState.value.memoryMatch
        if (current.finished || current.turn != player || index !in current.cards.indices) return
        val opponentTurn = player == MemoryTurn.Character
        val oldOpened = if (opponentTurn) current.characterOpened else current.opened
        val oldMatched = if (opponentTurn) current.characterMatched else current.matched
        val oldObserved = if (opponentTurn) current.characterObserved else current.observed
        if (index in oldOpened || index in oldMatched) return
        if (player == MemoryTurn.User && current.opponentId != null) {
            com.jiacimu.lulu.data.CompanionOnlineStore.recordActivity(current.opponentId)
        }
        val opened = oldOpened + index
        val observed = oldObserved + (index to current.cards[index])
        if (opened.size < 2) {
            val partial = if (opponentTurn) current.copy(
                characterOpened = opened, characterObserved = observed,
            ) else current.copy(opened = opened, observed = observed)
            mutate { it.copy(memoryMatch = partial) }
            return
        }
        val pair = opened.toList()
        val foundPair = current.cards[pair[0]] == current.cards[pair[1]]
        val matched = if (foundPair) oldMatched + opened else oldMatched
        val ownerMatched = if (opponentTurn) current.matched else matched
        val opponentMatched = if (opponentTurn) matched else current.characterMatched
        val finished = ownerMatched.size == current.cards.size &&
            (current.opponentId == null || opponentMatched.size == current.cards.size)
        val updated = if (opponentTurn) current.copy(
            characterOpened = if (foundPair) emptySet() else opened,
            characterMatched = matched,
            characterObserved = observed,
            characterMoves = current.characterMoves + 1,
            characterPairs = matched.size / 2,
            finished = finished,
        ) else current.copy(
            opened = if (foundPair) emptySet() else opened,
            matched = matched,
            observed = observed,
            moves = current.moves + 1,
            userPairs = matched.size / 2,
            finished = finished,
        )
        val next = updated.copy(
            turn = if (foundPair && !finished) nextMemoryTurn(updated) else updated.turn,
            lastEvent = when {
                finished -> "两份牌都已配对完成，比较所用轮次"
                foundPair && opponentTurn -> "对手找到一对；用更少轮次完成全部配对"
                foundPair -> "你找到一对；用更少轮次完成全部配对"
                else -> "这两张不同，记住你自己翻过的牌位"
            },
        )
        mutate { it.copy(memoryMatch = next) }
        if (!finished) return

        val solo = next.opponentId == null
        val score = (1_200 - (next.moves - 6).coerceAtLeast(0) * 60).coerceAtLeast(120)
        val previousBest = if (solo) memorySoloBestMoves() else null
        val opponentName = next.opponentId?.let {
            com.jiacimu.lulu.data.MigratedDomainStores.characters.get(it).displayName
        }.orEmpty()
        recordExternalGame(
            type = LuluGameType.MemoryMatch,
            title = "记忆配对",
            score = score,
            reward = 0,
            summary = if (solo) {
                "单人挑战：${next.moves} 轮找齐 6 对。" +
                    (if (previousBest == null || next.moves < previousBest) " 创下个人最佳！"
                     else " 最佳纪录 ${previousBest} 轮。")
            } else {
                "各自完成同一副牌的六对挑战：你用 ${next.moves} 轮，${opponentName}用 ${next.characterMoves} 轮；" +
                    when {
                        next.moves < next.characterMoves -> "你获胜。"
                        next.moves > next.characterMoves -> "${opponentName}获胜。"
                        else -> "平局。"
                    }
            },
            detailsJson = JSONObject()
                .put("mode", if (solo) "solo" else "competitive")
                .put("moves", next.moves)
                .put("opponentMoves", if (solo) JSONObject.NULL else next.characterMoves)
                .put("userPairs", next.userPairs)
                .put("opponentPairs", next.characterPairs)
                .put("opponentId", next.opponentId ?: JSONObject.NULL)
                .toString(),
            playedWithCharacterOverride = !solo,
            characterIdOverride = next.opponentId ?: "",
            recordIdOverride = next.id,
        )
    }

    fun closeUnmatchedCards() {
        val current = mutableState.value.memoryMatch
        val opponentTurn = current.turn == MemoryTurn.Character && current.opponentId != null
        val opened = if (opponentTurn) current.characterOpened else current.opened
        val matched = if (opponentTurn) current.characterMatched else current.matched
        if (opened.size == 2 && opened.any { it !in matched }) {
            val nextTurn = nextMemoryTurn(current)
            val cleared = if (opponentTurn) current.copy(characterOpened = emptySet())
                else current.copy(opened = emptySet())
            mutate {
                it.copy(
                    memoryMatch = cleared.copy(
                        turn = nextTurn,
                        lastEvent = if (nextTurn == MemoryTurn.User) "轮到你完成自己的挑战"
                            else "轮到对手完成自己的挑战",
                    ),
                )
            }
        }
    }

    fun resetMemoryMatch() = mutate { it.copy(memoryMatch = MemoryMatchState(opponentId = it.memoryMatch.opponentId)) }

    fun answerMood(option: String) {
        if (mutableState.value.moodAnswered != null) return
        val round = mutableState.value.moodRound
        val correct = option == round.answer
        mutate { it.copy(moodAnswered = option) }
        recordExternalGame(
            LuluGameType.MoodGuess,
            "心情猜猜看",
            if (correct) 100 else 30,
            if (correct) 10 else 3,
            if (correct) "判断正确：${round.answer}" else "选择了 $option，正确答案是 ${round.answer}",
        )
    }

    fun resetMoodGuess() = mutate { it.copy(moodRound = defaultMoodRounds().random(), moodAnswered = null) }

    fun recordExternalGame(
        type: LuluGameType,
        title: String,
        score: Int,
        reward: Int,
        summary: String,
        detailsJson: String = "{}",
        characterIdOverride: String? = null,
        playedWithCharacterOverride: Boolean? = null,
        createdAtOverride: Instant? = null,
        recordIdOverride: String? = null,
        characterSoloOverride: Boolean = false,
    ): String {
        if (recordIdOverride != null) mutableState.value.records.firstOrNull { it.id == recordIdOverride }?.let {
            // Reconcile a retry without awarding the same match twice.
            awardWorldWinner(it)
            return recordIdOverride
        }
        val snapshot = mutableState.value
        val record = LuluGameRecord(
            id = recordIdOverride ?: UUID.randomUUID().toString(),
            type = type,
            title = title,
            score = score.coerceAtLeast(0),
            rewardCoins = reward.coerceAtLeast(0),
            characterId = characterIdOverride ?: snapshot.selectedCharacterId,
            playedWithCharacter = playedWithCharacterOverride ?: snapshot.playWithCharacter,
            characterSolo = characterSoloOverride,
            summary = summary,
            detailsJson = detailsJson,
            createdAt = createdAtOverride ?: Instant.now(),
        )
        mutate { state ->
            state.copy(
                coins = state.coins, // historical balance retained only for one-time migration
                records = (listOf(record) + state.records).take(MAX_RECORDS),
            )
        }
        awardWorldWinner(record)
        if (record.type == LuluGameType.YachtDice) {
            YachtHighScores(applicationContext).ingest(record)
        }
        if (record.playedWithCharacter) {
            SharedExperienceTimeline.record(
                eventId = "game-raw-${record.id}",
                characterId = record.characterId,
                channel = "共同游戏《${record.title}》",
                speaker = "游戏记录",
                content = buildString {
                    append("${record.summary}\n得分：${record.score}")
                    // The soup archive contains the locked truth even when a player merely
                    // switches puzzles. Only the post-reveal team receipt may publish it.
                    if (record.type != LuluGameType.TurtleSoup && record.detailsJson != "{}")
                        append("\n真实过程数据：${record.detailsJson}")
                },
                occurredAt = record.createdAt,
            )
            SharedExperienceTimeline.remember(
                memoryId = "game-${record.id}",
                characterId = record.characterId,
                label = "共同游戏《${record.title}》",
                detail = "${record.summary}；得分 ${record.score}。",
                occurredAt = record.createdAt,
                strength = 5,
                sourceEventIds = listOf("game-raw-${record.id}"),
            )
            val conversation = MigratedDomainStores.chat.conversations.value
                .filter { it.characterId == record.characterId && it.parentConversationId == null && !it.id.endsWith("-study-focus") }
                .maxByOrNull { it.updatedAt }
                ?: MigratedDomainStores.chat.ensureConversation(record.characterId, "共同聊天")
            val activityMessage = MigratedDomainStores.chat.appendSystemMessage(conversation.id, "[共同活动] 刚刚一起玩了《${record.title}》")
            mutate { state ->
                state.copy(records = state.records.map { item ->
                    if (item.id == record.id) item.copy(activityMessageId = activityMessage.id) else item
                })
            }
        } else if (record.characterSolo && record.characterId.isNotBlank()) {
            SharedExperienceTimeline.record(
                eventId = "game-solo-${record.id}",
                characterId = record.characterId,
                channel = "独自游戏《${record.title}》",
                speaker = "游戏馆记录",
                content = buildString {
                    append("${record.summary}\n得分：${record.score}")
                    if (record.detailsJson != "{}") append("\n真实过程数据：${record.detailsJson}")
                },
                occurredAt = record.createdAt,
                source = "solo-game",
                evidenceKind = EventEvidenceKind.ToolResult,
            )
        }
        return record.id
    }

    private fun awardWorldWinner(record: LuluGameRecord) {
        val details = runCatching { JSONObject(record.detailsJson) }.getOrNull() ?: return
        val challenge = details.optString("challengeId")
        if (!record.characterSolo && !record.playedWithCharacter && challenge.isBlank() &&
            record.type in setOf(LuluGameType.MemoryMatch, LuluGameType.YachtDice) && details.optString("mode") == "solo") {
            val date = record.createdAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            SkyfallLedger(applicationContext).credit("user", "你", 50, "world-solo-${record.type}-$date")
            return
        }
        val winners = details.optJSONArray("winnerIds")
        val winner = when {
            challenge.isNotBlank() && record.type in setOf(LuluGameType.YachtDice, LuluGameType.MemoryMatch) ->
                if (winners?.length() == 1) "role:" + winners.getString(0) else null
            record.type == LuluGameType.YachtDice && details.optBoolean("completed") &&
                details.optString("mode") == "competitive" ->
                if (winners?.length() == 1) winners.getString(0) else null
            record.type == LuluGameType.MemoryMatch && details.optString("mode") == "competitive" -> {
                val owner = details.optInt("moves", -1)
                val role = details.optInt("opponentMoves", -1)
                when {
                    owner < 0 || role < 0 || record.characterId.isBlank() -> null
                    owner < role -> "user"
                    role < owner -> "role:${record.characterId}"
                    else -> null
                }
            }
            record.type == LuluGameType.Gomoku && record.playedWithCharacter ->
                when (details.optString("outcome")) {
                    "用户获胜" -> "user"
                    "角色获胜" -> "role:${record.characterId}"
                    else -> null
                }
            else -> null
        } ?: return
        if (winner == "role:" || (winner != "user" && !winner.startsWith("role:"))) return
        val name = if (winner == "user") "你" else MigratedDomainStores.characters.get(winner.removePrefix("role:")).displayName
        SkyfallLedger(applicationContext).credit(winner, name, 150L,
            "world-win-" + (challenge.ifBlank { record.id }))
    }

    fun playAutonomousGame(
        characterId: String,
        gameId: String,
        now: Instant = Instant.now(),
        targetScore: Int? = null,
        focus: String = "explore",
        sessionTurns: Int? = null,
    ): AutonomousGameResult? {
        if (characterId.isBlank()) return null
        val normalized = gameId.trim().lowercase()
        if (!LuluGameEdition.available(normalized)) return null
        if (normalized in setOf(AutonomousGameCatalog.RELIC_ESCAPE)) {
            require(targetScore == null) { "此游戏不接受记忆配对目标分数" }
            val played = CharacterSoloWorldPlay(applicationContext).play(
                characterId, normalized, focus,
                sessionTurns ?: if (normalized == AutonomousGameCatalog.RELIC_ESCAPE) 96 else 18, now)
            val id = recordExternalGame(
                type = played.type, title = played.title, score = played.score,
                reward = 0, summary = played.summary, detailsJson = played.details,
                characterIdOverride = characterId, playedWithCharacterOverride = false,
                createdAtOverride = now, characterSoloOverride = true)
            return AutonomousGameResult(id, normalized, played.title, played.score,
                played.summary, played.details)
        }
        if (normalized == AutonomousGameCatalog.MEMORY_MATCH) {
            require(targetScore == null || targetScore in 120..1200) { "记忆配对目标分数必须在120至1200之间" }
        } else {
            require(targetScore == null) { "该游戏不支持记忆配对的目标分数，请不带targetScore重新选择" }
        }
        val previousBest = mutableState.value.records.filter {
            it.characterId == characterId && !it.playedWithCharacter &&
                (it.characterSolo || (
                    it.type in setOf(LuluGameType.MemoryMatch, LuluGameType.YachtDice) &&
                        it.summary.startsWith("独自完成一局")
                )) &&
                it.type == when (normalized) {
                    AutonomousGameCatalog.MEMORY_MATCH -> LuluGameType.MemoryMatch
                    AutonomousGameCatalog.YACHT_DICE -> LuluGameType.YachtDice
                    else -> return null
                }
        }.maxOfOrNull { it.score }
        val random = Random("$characterId:$normalized:${now.toEpochMilli()}".hashCode())
        val played = when (normalized) {
            "memory_match" -> {
                val cards = listOf("🌙", "🍰", "🎧", "🌸", "🧸", "☕", "🌙", "🍰", "🎧", "🌸", "🧸", "☕")
                    .shuffled(random)
                val unmatched = cards.indices.toMutableSet()
                val known = mutableMapOf<String, Int>()
                val turns = JSONArray()
                var moves = 0
                while (unmatched.isNotEmpty()) {
                    val first = unmatched.random(random)
                    val firstValue = cards[first]
                    val rememberedPair = known[firstValue]?.takeIf { it in unmatched && it != first }
                    val second = rememberedPair ?: unmatched.filterNot { it == first }.random(random)
                    val matched = cards[first] == cards[second]
                    turns.put(
                        JSONObject()
                            .put("first", first)
                            .put("second", second)
                            .put("firstValue", cards[first])
                            .put("secondValue", cards[second])
                            .put("matched", matched),
                    )
                    moves += 1
                    if (matched) {
                        unmatched.remove(first)
                        unmatched.remove(second)
                        known.remove(firstValue)
                    } else {
                        known[firstValue] = first
                        known[cards[second]] = second
                    }
                }
                val score = (1_200 - (moves - 6).coerceAtLeast(0) * 60).coerceAtLeast(120)
                AutonomousGameDraft(
                    gameId = normalized,
                    type = LuluGameType.MemoryMatch,
                    title = "记忆配对",
                    score = score,
                    summary = buildString {
                        append("独自完成一局记忆配对：用 $moves 轮找齐 6 对卡片，得分 $score。")
                        targetScore?.let { append("开局前目标 $it 分，${if (score >= it) "达到目标" else "未达到目标，还差${it - score}分"}。") }
                        previousBest?.let { append("此前留存记录中个人最高 $it 分，${if (score > it) "这次超过了它" else "这次没有超过"}。") }
                    },
                    detailsJson = JSONObject()
                        .put("game", "memory_match")
                        .put("cards", JSONArray(cards))
                        .put("turns", turns)
                        .put("targetScore", targetScore ?: JSONObject.NULL)
                        .put("targetReached", targetScore?.let { score >= it } ?: JSONObject.NULL)
                        .put("previousBest", previousBest ?: JSONObject.NULL)
                        .toString(),
                )
            }
            "yacht_dice" -> {
                // Same thirteen categories, three rolls and scoring function used by the
                // interactive Yacht Dice table. One round is not a separate activity.
                val scoreSheet = linkedMapOf<YachtCategory, Int>()
                val turns = JSONArray()
                for (round in 1..YachtCategory.entries.size) {
                    var dice = List(5) { random.nextInt(1, 7) }
                    val rolls = JSONArray().put(JSONArray(dice))
                    repeat(2) {
                        val held = chooseYachtHolds(dice)
                        dice = dice.mapIndexed { index, value ->
                            if (index in held) value else random.nextInt(1, 7)
                        }
                        rolls.put(JSONArray(dice))
                    }
                    val category = YachtCategory.entries
                        .filterNot { it in scoreSheet }
                        .maxByOrNull { scoreYacht(it, dice) } ?: error("没有可计分的骰子类别")
                    val points = scoreYacht(category, dice)
                    scoreSheet[category] = points
                    turns.put(JSONObject()
                        .put("round", round)
                        .put("rolls", rolls)
                        .put("category", category.name)
                        .put("categoryLabel", category.label)
                        .put("points", points)
                        .put("total", scoreSheet.values.sum()))
                }
                val score = scoreSheet.values.sum()
                AutonomousGameDraft(
                    gameId = normalized,
                    type = LuluGameType.YachtDice,
                    title = "快艇骰子",
                    score = score,
                    summary = buildString {
                        append("独自完成一局快艇骰子：13轮、每轮三掷，最终 $score 分。")
                        previousBest?.let { append("个人此前最高 $it 分，${if (score > it) "这次刷新了纪录" else "这次没有刷新纪录"}。") }
                    },
                    detailsJson = JSONObject()
                        .put("game", "yacht_dice")
                        .put("turns", turns)
                        .put("scoreSheet", JSONObject().apply {
                            scoreSheet.forEach { (category, points) -> put(category.name, points) }
                        })
                        .put("total", score)
                        .put("previousBest", previousBest ?: JSONObject.NULL)
                        .toString(),
                )
            }
            else -> return null
        }
        val recordId = recordExternalGame(
            type = played.type,
            title = played.title,
            score = played.score,
            reward = 0,
            summary = played.summary,
            detailsJson = played.detailsJson,
            characterIdOverride = characterId,
            playedWithCharacterOverride = false,
            createdAtOverride = now,
            characterSoloOverride = true,
        )
        return AutonomousGameResult(
            recordId = recordId,
            gameId = played.gameId,
            title = played.title,
            score = played.score,
            summary = played.summary,
            detailsJson = played.detailsJson,
        )
    }

    fun attachCharacterReply(recordId: String, reply: String) {
        if (reply.isBlank()) return
        val record = mutableState.value.records.firstOrNull { it.id == recordId } ?: return
        mutate { state ->
            state.copy(records = state.records.map { record ->
                if (record.id == recordId) record.copy(characterReply = reply.trim()) else record
            })
        }
        SharedExperienceTimeline.record(
            eventId = "game-reply-$recordId",
            characterId = record.characterId,
            channel = "共同游戏《${record.title}》",
            speaker = "角色",
            content = reply,
            occurredAt = Instant.now(),
        )
    }

    fun clearRecords() {
        val records = mutableState.value.records
        records.forEach { record ->
            SharedExperienceTimeline.deleteEvent("game-raw-${record.id}")
            SharedExperienceTimeline.deleteEvent("game-reply-${record.id}")
            record.activityMessageId?.let(MigratedDomainStores.chat::deleteMessage)
            scope.launch { LuluRepositories.memory.delete("game-${record.id}") }
        }
        mutate { it.copy(records = emptyList()) }
    }

    private fun mutate(transform: (LuluGameState) -> LuluGameState) {
        mutableState.update(transform)
        persist(mutableState.value)
    }

    private fun persist(state: LuluGameState) {
        val json = JSONObject()
            .put("coins", state.coins)
            .put("selectedCharacterId", state.selectedCharacterId)
            .put("selectedCharacterIds", JSONArray(state.selectedCharacterIds))
            .put("playWithCharacter", state.playWithCharacter)
            .put(
                "records",
                JSONArray().apply {
                    state.records.forEach { record ->
                        put(
                            JSONObject()
                                .put("id", record.id)
                                .put("type", record.type.name)
                                .put("title", record.title)
                                .put("score", record.score)
                                .put("rewardCoins", record.rewardCoins)
                                .put("characterId", record.characterId)
                                .put("playedWithCharacter", record.playedWithCharacter)
                                .put("characterSolo", record.characterSolo)
                                .put("summary", record.summary)
                                .put("detailsJson", record.detailsJson)
                                .put("characterReply", record.characterReply)
                                .put("activityMessageId", record.activityMessageId)
                                .put("createdAt", record.createdAt.toEpochMilli()),
                        )
                    }
                },
            )
        prefs.edit().putString(KEY_STATE, json.toString()).apply()
    }

    private fun loadState(): LuluGameState = runCatching {
        val raw = prefs.getString(KEY_STATE, null) ?: return@runCatching LuluGameState()
        val json = JSONObject(raw)
        val recordsJson = json.optJSONArray("records") ?: JSONArray()
        val records = buildList {
            for (index in 0 until recordsJson.length()) {
                val item = recordsJson.optJSONObject(index) ?: continue
                val type = runCatching { LuluGameType.valueOf(item.optString("type")) }.getOrNull() ?: continue
                add(
                    LuluGameRecord(
                        id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
                        type = type,
                        title = item.optString("title"),
                        score = item.optInt("score"),
                        rewardCoins = item.optInt("rewardCoins"),
                        characterId = item.optString("characterId", "lulu"),
                        playedWithCharacter = item.optBoolean("playedWithCharacter", true),
                        characterSolo = item.optBoolean("characterSolo", false),
                        summary = item.optString("summary"),
                        detailsJson = item.optString("detailsJson", "{}"),
                        characterReply = item.optString("characterReply"),
                        activityMessageId = item.optString("activityMessageId").takeIf(String::isNotBlank),
                        createdAt = Instant.ofEpochMilli(item.optLong("createdAt", System.currentTimeMillis())),
                    ),
                )
            }
        }
        val playWithCharacter = json.optBoolean("playWithCharacter", true)
        val storedCharacterIds = json.optJSONArray("selectedCharacterIds")?.let { array ->
            buildList { for (index in 0 until array.length()) add(array.optString(index)) }
                .filter(String::isNotBlank)
        }.orEmpty()
        LuluGameState(
            coins = json.optInt("coins"),
            selectedCharacterId = json.optString("selectedCharacterId", "lulu"),
            selectedCharacterIds = if (playWithCharacter) {
                storedCharacterIds.ifEmpty { listOf(json.optString("selectedCharacterId", "lulu")) }
            } else {
                emptyList()
            },
            playWithCharacter = playWithCharacter,
            records = records,
        )
    }.getOrElse { LuluGameState() }

    private data class AutonomousGameDraft(
        val gameId: String,
        val type: LuluGameType,
        val title: String,
        val score: Int,
        val summary: String,
        val detailsJson: String,
    )

    private companion object {
        const val PREFS_NAME = "lulu_games"
        const val KEY_YACHT_MATCH = "yacht_match_snapshot_v1"
        const val KEY_YACHT_SUSPENDED = "yacht_suspended_matches_v1"
        const val KEY_YACHT_INTERRUPTED = "yacht_interrupted_matches_v1"
        const val KEY_STATE = "state"
        const val MAX_RECORDS = 200
    }
}

private fun defaultMoodRounds(): List<MoodGuessRound> = listOf(
    MoodGuessRound(
        clue = "角色把一杯热茶放在桌边，安静等你学习结束。",
        options = listOf("安心", "生气", "慌张", "无聊"),
        answer = "安心",
    ),
    MoodGuessRound(
        clue = "你很久没有回复，角色看了几次时间，却没有连续催促。",
        options = listOf("担心", "愤怒", "轻松", "骄傲"),
        answer = "担心",
    ),
    MoodGuessRound(
        clue = "你完成今天最后一个番茄钟，角色马上记录了这个结果。",
        options = listOf("开心", "害怕", "失望", "困惑"),
        answer = "开心",
    ),
)

object LuluGames {
    private var storeInternal: LuluGameStore? = null
    val store: LuluGameStore
        get() = checkNotNull(storeInternal) { "LuluGames 尚未初始化" }

    @Synchronized
    fun initialize(context: Context) {
        if (storeInternal == null) storeInternal = LuluGameStore(context.applicationContext)
    }
}
