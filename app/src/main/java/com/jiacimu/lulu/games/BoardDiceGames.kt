package com.jiacimu.lulu.games

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.random.Random

internal enum class YachtCategory(val label: String) {
    Ones("一点"), Twos("二点"), Threes("三点"), Fours("四点"), Fives("五点"), Sixes("六点"),
    ThreeKind("三条"), FourKind("四条"), FullHouse("葫芦"), SmallStraight("小顺"),
    LargeStraight("大顺"), Yacht("快艇"), Chance("机会"),
}

private data class YachtPlayer(
    val id: String,
    val name: String,
    val characterId: String? = null,
)

@Composable
internal fun YachtDiceScreen(store: LuluGameStore) {
    val state by store.state.collectAsState()
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // The match identity and participants live in durable storage, never in the screen lifecycle.
    var session by remember { mutableStateOf(store.openYachtMatch()) }
    val players = remember(session.id, characters) {
        listOf(YachtPlayer("user", "你")) + session.companionIds.map { id ->
            val character = characters[id] ?: MigratedDomainStores.characters.get(id)
            YachtPlayer("role:$id", character.displayName, id)
        }
    }
    var scores by remember(session.id) { mutableStateOf(session.scores) }
    var currentPlayerIndex by remember(session.id) { mutableIntStateOf(session.currentPlayerIndex) }
    var dice by remember(session.id) { mutableStateOf(session.dice) }
    var held by remember(session.id) { mutableStateOf(session.held) }
    var rolls by remember(session.id) { mutableIntStateOf(session.rolls) }
    var fallbackScoreCategory by remember(session.id) { mutableStateOf(session.fallbackScoreCategory) }
    var rolling by remember(session.id) { mutableStateOf(false) }
    var lastResult by remember(session.id) { mutableStateOf(session.lastResult) }
    var turnLog by remember(session.id) { mutableStateOf(session.turnLog) }
    var matchLog by remember(session.id) { mutableStateOf(session.matchLog) }
    var roleResponse by remember(session.id) { mutableStateOf(GameRoleResponse()) }
    var responseSpeaker by remember(session.id) { mutableStateOf("") }
    val live = rememberGameLiveSession("yacht_dice", session.id, session.companionIds)
    var ownerSpeech by remember(session.id) { mutableStateOf("") }
    val spokenReplies = remember(session.id) { Channel<Pair<String, String>>(Channel.UNLIMITED) }
    var decisionError by remember(session.id) { mutableStateOf("") }
    var decisionRetry by remember(session.id) { mutableIntStateOf(0) }
    var deciding by remember(session.id) { mutableStateOf(false) }
    var scoreBoardExpanded by remember(session.id) { mutableStateOf(false) }
    val currentPlayer = players[currentPlayerIndex.coerceIn(players.indices)]
    val currentScores = scores[currentPlayer.id].orEmpty()
    val gameOver = players.all { scores[it.id].orEmpty().size == YachtCategory.entries.size }

    fun persistMatch(completed: Boolean = gameOver) {
        val next = session.copy(
            scores = scores,
            currentPlayerIndex = currentPlayerIndex,
            dice = dice,
            held = held,
            rolls = rolls,
            fallbackScoreCategory = fallbackScoreCategory,
            lastResult = lastResult,
            turnLog = turnLog,
            matchLog = matchLog,
            completed = completed,
        )
        store.saveYachtMatch(next)
        session = next
    }

    fun reset() {
        session = store.restartYachtMatch()
        // The remember(session.id) state resets automatically with the new match ID.
    }

    fun recordFinalResult(finalScores: Map<String, Map<YachtCategory, Int>>, finalLog: List<String>) {
        val ranked = players.sortedByDescending { finalScores[it.id].orEmpty().values.sum() }
        val highest = ranked.firstOrNull()?.let { finalScores[it.id].orEmpty().values.sum() } ?: 0
        val winners = ranked.filter { finalScores[it.id].orEmpty().values.sum() == highest }
        val outcome = when {
            players.size == 1 -> "单人模式，完整完成13轮，没有对抗胜负"
            winners.size == 1 -> "胜者：${winners.first().name}"
            else -> "平局：${winners.joinToString("、") { it.name }}"
        }
        val rankingSummary = ranked.joinToString("；") { "${it.name}${finalScores[it.id].orEmpty().values.sum()}分" }
        val sheet = JSONObject().apply {
            players.forEach { player ->
                put(player.id, JSONObject().apply {
                    put("name", player.name)
                    put("total", finalScores[player.id].orEmpty().values.sum())
                    put("categories", JSONObject().apply {
                        YachtCategory.entries.forEach { category ->
                            put(category.name, finalScores[player.id]?.get(category) ?: JSONObject.NULL)
                        }
                    })
                })
            }
        }
        val recordId = store.recordExternalGame(
            LuluGameType.YachtDice,
            "快艇骰子",
            finalScores["user"].orEmpty().values.sum(),
            0,
            "13轮完整结束：$rankingSummary；$outcome。",
            JSONObject()
                .put("game", "yacht_dice")
                .put("mode", if (session.companionIds.isEmpty()) "solo" else "competitive")
                .put("completed", true)
                .put("ranking", rankingSummary)
                .put("winner", if (players.size == 1) JSONObject.NULL else if (winners.size == 1) winners.first().name else "平局")
                .put("winnerIds", JSONArray(if (players.size == 1) emptyList() else winners.map { it.id }))
                .put("roundCountPerPlayer", YachtCategory.entries.size)
                .put("scoreSheets", sheet)
                .put("turns", JSONArray(finalLog))
                .toString(),
            characterIdOverride = session.companionIds.firstOrNull().orEmpty(),
            playedWithCharacterOverride = session.companionIds.isNotEmpty(),
            recordIdOverride = session.id,
        )
        // The canonical record belongs to the invited role; other participants must
        // receive their own truthful outcome observation rather than remain unaware.
        players.mapNotNull { it.characterId }.forEach { participantId ->
            com.jiacimu.lulu.data.SharedExperienceTimeline.record(
                eventId = "game-raw-$recordId-participant-$participantId",
                characterId = participantId,
                channel = "共同游戏《快艇骰子》",
                speaker = "游戏结算",
                content = "双方完成全部13轮：$rankingSummary；$outcome。最终计分表已保存于对局$recordId。",
                occurredAt = java.time.Instant.now(),
                triggerExtraction = false,
                source = "game-match-result",
                evidenceKind = com.jiacimu.lulu.data.EventEvidenceKind.Observation,
            )
        }
        if (session.companionIds.isNotEmpty()) saveGameAsSharedMemory(scope, store, recordId)
    }

    LaunchedEffect(session.id, session.completed) {
        // After a crash between saving the thirteenth round and recording the result,
        // the deterministic record ID makes settlement safe to retry.
        if (session.completed && gameOver && store.state.value.records.none { it.id == session.id }) {
            recordFinalResult(scores, matchLog)
        }
    }

    fun saveTurn(player: YachtPlayer, category: YachtCategory, scoredDice: List<Int>, points: Int) {
        if (category in scores[player.id].orEmpty()) return
        val nextPlayerScores = scores[player.id].orEmpty() + (category to points)
        val nextScores = scores + (player.id to nextPlayerScores)
        scores = nextScores
        lastResult = "${player.name}把 ${scoredDice.joinToString("、")} 填入${category.label}，得到${points}分。"
        val nextMatchLog = matchLog + "${player.name}第${nextPlayerScores.size}轮：$lastResult"
        matchLog = nextMatchLog

        val finished = players.all { nextScores[it.id].orEmpty().size == YachtCategory.entries.size }
        currentPlayerIndex = (currentPlayerIndex + 1) % players.size
        dice = emptyList()
        held = emptySet()
        rolls = 0
        fallbackScoreCategory = null
        turnLog = emptyList()
        // The committed turn exists before any model commentary, navigation or settlement.
        persistMatch(completed = finished)

        if (finished) recordFinalResult(nextScores, nextMatchLog)
    }

    fun rollForUser() {
        if (rolling || currentPlayer.id != "user" || rolls >= 3 || gameOver) return
        scope.launch {
            rolling = true
            repeat(9) {
                dice = List(5) { index -> if (index in held && dice.size == 5) dice[index] else Random.nextInt(1, 7) }
                kotlinx.coroutines.delay(55)
            }
            dice = List(5) { index -> if (index in held && dice.size == 5) dice[index] else Random.nextInt(1, 7) }
            rolls += 1
            turnLog = turnLog + "第${rolls}掷：${dice.joinToString("、")}${if (held.isEmpty()) "" else "（保留${held.size}颗）"}"
            rolling = false
            persistMatch(completed = false)
        }
    }

    SideEffect {
        live.onOwnerMessage = { text, fromSpeech ->
            ownerSpeech = text
            GameTeamConversationTimeline.recordOwner(
                context, "yacht_dice", session.id, session.companionIds, text, fromSpeech,
            )
            val actor = session.companionIds.firstOrNull()
            if (actor != null) {
                val facts = buildString {
                    appendLine("你正和主人连麦玩快艇骰子。主人刚才对你说：$text")
                    appendLine("此刻是${if (gameOver) "结束后交流" else currentPlayer.name + "的回合"}。")
                    appendLine("真实公开比分：${players.joinToString("；") { "${it.name} ${scores[it.id].orEmpty().values.sum()}分" }}")
                    appendLine("当前骰面：${dice.joinToString("、").ifBlank { "尚未掷骰" }}；已掷$rolls/3次。")
                    appendLine("最近计分：${lastResult.ifBlank { "暂无" }}")
                    appendLine(store.activeGameContext(actor))
                }
                spokenReplies.trySend(actor to facts)
                live.conversationStatus = "听到了，准备回应…"
            }
        }
    }

    LaunchedEffect(session.id) {
        // Speech is a separate, ordered interaction; it never waits for the player's turn.
        for ((actor, facts) in spokenReplies) {
            if (actor !in session.companionIds) continue
            live.conversationStatus = "${players.firstOrNull { it.characterId == actor }?.name ?: "角色"}正在回应…"
            val completed = CompletableDeferred<GameRoleResponse>()
            val currentRoom = session.id
            requestGameRoleResponse(
                scope, store, null, facts,
                "正在和主人实时连麦玩快艇骰子。先回应主人刚说的话，可以结合真实棋局交流。" +
                    "不要代替主人操作，不编造骰面与结算。用本人平时的口吻，简短自然。",
                "快艇骰子 · 连麦回应",
                onState = { answer ->
                    if (!answer.loading && !completed.isCompleted) completed.complete(answer)
                },
                maxTokens = 180, characterIdOverride = actor, liveRoomId = currentRoom,
                isLiveRoomCurrent = { session.id == currentRoom },
            )
            val answer = withTimeoutOrNull(60_000L) { completed.await() }
            when {
                answer == null -> live.conversationStatus = "回应超时，可以再说一次"
                answer.error.isNotBlank() -> live.conversationStatus = "回应失败：${answer.error}"
                answer.text.isNotBlank() -> {
                    live.companionSaid(actor, answer.text, "owner-reply-${System.nanoTime()}")
                    live.conversationStatus = ""
                }
                else -> live.conversationStatus = "${players.firstOrNull { it.characterId == actor }?.name ?: "角色"}这次没有说话"
            }
        }
    }

    // Speech can arrive during an animated roll. Do not cancel the real roll
    // halfway through or let a half-animated display become a decision input.
    val latestOwnerSpeech by rememberUpdatedState(ownerSpeech)
    // Resume from the persisted dice and score sheet. The engine rolls random
    // dice, while the role model makes the hold/score decision after EACH roll.
    // A malformed/failed decision stops the turn for an explicit retry.
    LaunchedEffect(session.id, currentPlayerIndex, rolls, decisionRetry) {
        if (gameOver || currentPlayer.characterId == null ||
            currentScores.size == YachtCategory.entries.size) return@LaunchedEffect
        decisionError = ""
        val actor = currentPlayer.characterId ?: return@LaunchedEffect
        if (rolls == 0) {
            rolling = true
            kotlinx.coroutines.delay(450)
            repeat(8) {
                dice = List(5) { Random.nextInt(1, 7) }
                kotlinx.coroutines.delay(55)
            }
            dice = List(5) { Random.nextInt(1, 7) }
            rolls = 1
            turnLog = listOf("第1掷：${dice.joinToString("、")}")
            rolling = false
            persistMatch(completed = false)
            return@LaunchedEffect
        }
        if (dice.size != 5 || rolls !in 1..3) {
            decisionError = "本轮掷骰数据不完整，未替角色填格"
            return@LaunchedEffect
        }
        // Give live speech transcription a moment to arrive before committing
        // a role choice; new utterances cancel and restart this decision.
        kotlinx.coroutines.delay(350)
        deciding = true
        val decision = requestYachtRoleDecision(
            characterId = actor, dice = dice, roll = rolls,
            scores = scores, playerNames = players.associate { it.id to it.name },
            ownerSpeech = latestOwnerSpeech,
        )
        deciding = false
        val choice = decision.getOrElse { failure ->
            // A failed final reply can still be billed. The role's previous
            // explicitly chosen backup avoids a blind paid retry or arbitrary
            // engine-selected category, without rerolling these five dice.
            val fallback = fallbackScoreCategory?.takeIf { it !in currentScores }
            if (rolls == 3 && fallback != null) {
                val scored = dice.toList()
                val points = scoreYacht(fallback, scored)
                turnLog = turnLog +
                    "第三掷决定失败（${failure.message ?: "接口无有效正文"}）；按${currentPlayer.name}第二掷预先指定的${fallback.label}计${points}分"
                saveTurn(currentPlayer, fallback, scored, points)
                return@LaunchedEffect
            }
            val diagnostic = failure.message.orEmpty()
            val readableFailure = if ("finish_reason=length" in diagnostic &&
                "正文字符=0" in diagnostic
            ) "模型的输出额度全部用在思考上，尚未生成骰子操作" else
                (failure.message ?: "${currentPlayer.name}暂时没有做出有效决定")
            decisionError = "$readableFailure；已保存当前骰面，重试不会再次掷骰"
            return@LaunchedEffect
        }
        choice.modelReply?.let { reply ->
            com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                actor, reply, "快艇骰子", session.id,
                turnKey = "${currentScores.size}:$rolls",
                observation = "本人已填${currentScores.size}格，本轮第${rolls}掷，当前骰面 ${dice.joinToString("、")}。",
                outward = choice.speech,
            )
        }
        if (choice.speech.isNotBlank()) {
            responseSpeaker = currentPlayer.name
            roleResponse = GameRoleResponse(text = choice.speech)
            live.companionSaid(actor, choice.speech,
                "turn-${currentScores.size}-roll-$rolls")
        }
        when (choice) {
            is YachtRoleDecision.Score -> {
                val scored = dice.toList()
                val points = scoreYacht(choice.category, scored)
                turnLog = turnLog + "自主选择${choice.category.label}，本轮${points}分"
                kotlinx.coroutines.delay(350)
                saveTurn(currentPlayer, choice.category, scored, points)
            }
            is YachtRoleDecision.Keep -> {
                if (rolls == 2) fallbackScoreCategory = choice.fallbackCategory
                held = choice.indices
                turnLog = turnLog + "保留${held.sorted().joinToString("、") { dice[it].toString() }}，自己决定再掷"
                val before = dice.toList()
                rolling = true
                kotlinx.coroutines.delay(400)
                repeat(8) {
                    dice = List(5) { index ->
                        if (index in held) before[index] else Random.nextInt(1, 7)
                    }
                    kotlinx.coroutines.delay(55)
                }
                dice = List(5) { index ->
                    if (index in held) before[index] else Random.nextInt(1, 7)
                }
                rolls += 1
                turnLog = turnLog + "第$rolls 掷：${dice.joinToString("、")}"
                rolling = false
                persistMatch(completed = false)
            }
        }
    }

    val ocean = Color(0xFF254D47)
    val mint = Color(0xFF43766C)
    val currentTurnLabel = if (gameOver) "对局结束" else if (currentPlayer.id == "user") "你的回合" else "${currentPlayer.name}的回合"
    val stageHint = when {
        gameOver -> "十三轮完成，可以继续聊天或再来一局"
        currentPlayer.id != "user" && decisionError.isNotBlank() -> "${currentPlayer.name}的选择暂未完成"
        currentPlayer.id != "user" -> "${currentPlayer.name}正在选择下一步"
        rolls == 0 -> "掷出五颗骰子，开始这一轮"
        rolls < 3 -> "轻触骰子保留，再掷剩余骰子"
        else -> "从下方选一项，记录本轮分数"
    }
    Column(
        Modifier.fillMaxSize().imePadding().background(
            Brush.verticalGradient(listOf(Color(0xFFF8F1E8), Color(0xFFE1EEE8), Color(0xFFEAF1ED))),
        ),
    ) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("第 ${(currentScores.size + 1).coerceAtMost(13)} / 13 轮",
                        modifier = Modifier.weight(1f),
                        color = mint, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(currentTurnLabel, color = GameDesign.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Text(stageHint, color = GameDesign.muted, fontSize = 12.sp, lineHeight = 17.sp)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    players.forEachIndexed { index, player ->
                        val active = index == currentPlayerIndex && !gameOver
                        Surface(
                            color = if (active) mint else Color(0xFFEAEFEC),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, if (active) mint else Color(0xFFD5DDD7)),
                        ) {
                            Text(
                                "${if (active) "● " else ""}${player.name}  ${scores[player.id].orEmpty().values.sum()}分",
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                                color = if (active) Color.White else GameDesign.ink,
                                fontWeight = FontWeight.Bold, fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(), color = Color(0xFFFFFDF9),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, Color(0xFFD5DDD7)),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("本轮骰面", color = GameDesign.ink, fontWeight = FontWeight.SemiBold,
                            fontSize = 18.sp, modifier = Modifier.weight(1f))
                        Text("已掷 ${rolls}/3 次", color = mint, fontSize = 12.sp)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        (0 until 5).forEach { index ->
                            val value = dice.getOrNull(index)
                            val locked = index in held
                            val selectable = currentPlayer.id == "user" && value != null && !rolling && rolls in 1..2
                            Surface(
                                onClick = {
                                    held = if (locked) held - index else held + index
                                    persistMatch(completed = false)
                                },
                                enabled = selectable,
                                modifier = Modifier.weight(1f).aspectRatio(.88f),
                                shape = RoundedCornerShape(15.dp),
                                color = when {
                                    locked -> mint
                                    value != null -> Color(0xFFF5F9FF)
                                    else -> Color(0xFFEAEFEC)
                                },
                                border = BorderStroke(2.dp, if (locked) Color.White else Color.Transparent),
                                shadowElevation = if (locked) 2.dp else 0.dp,
                            ) {
                                Column(
                                    Modifier.fillMaxSize().padding(vertical = 3.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    if (value == null) {
                                        Text("?", fontSize = 27.sp, color = GameDesign.ink.copy(alpha = .5f))
                                    } else {
                                        Text(
                                            value.toString(),
                                            fontSize = 30.sp,
                                            fontWeight = FontWeight.Black,
                                            color = if (locked) Color.White else ocean,
                                        )
                                    }
                                    Text(if (locked) "已留" else if (selectable) "轻触保留" else " ",
                                        color = if (locked) Color.White else Color(0xFF50637A),
                                        fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    if (currentPlayer.id == "user" && !gameOver) {
                        Button(
                            onClick = ::rollForUser,
                            enabled = !rolling && rolls < 3,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = mint, contentColor = Color.White),
                        ) {
                            Text(when {
                                rolling -> "骰子滚动中…"
                                rolls == 0 -> "开始掷骰"
                                else -> "重掷剩余 ${5 - held.size} 颗骰子"
                            }, fontWeight = FontWeight.Bold)
                        }
                        if (rolls in 1..2 && !rolling) {
                            Text("想直接计分？不用掷满三次，点击下方任意未填写的计分格即可。",
                                color = GameDesign.muted, fontSize = 11.sp, lineHeight = 17.sp)
                        }
                    }
                    if (currentPlayer.id != "user" && !gameOver) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = mint, trackColor = Color(0xFFD5DDD7),
                        )
                    }
                    if (lastResult.isNotBlank()) {
                        Text(lastResult, color = mint, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                    turnLog.takeLast(2).forEach { Text(it, color = GameDesign.muted, fontSize = 11.sp) }
                }
            }
        }
        item {
            TextButton(onClick = { scoreBoardExpanded = !scoreBoardExpanded }) {
                Text(if (scoreBoardExpanded) "收起计分详情" else "查看计分详情  ↓", color = mint, fontSize = 12.sp)
            }
            if (scoreBoardExpanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState()),
                ) {
                    Row(Modifier.padding(vertical = 6.dp)) {
                        Text("计分项目", Modifier.width(80.dp), color = mint, fontSize = 12.sp)
                        players.forEach { player ->
                            Text(player.name, Modifier.width(82.dp), color = mint, fontSize = 12.sp)
                        }
                    }
                    YachtCategory.entries.forEach { category ->
                        Row(Modifier.padding(vertical = 5.dp)) {
                            Text(category.label, Modifier.width(80.dp), color = GameDesign.ink, fontSize = 11.sp)
                            players.forEach { player ->
                                val points = scores[player.id]?.get(category)
                                Text(points?.toString() ?: "—", Modifier.width(82.dp),
                                    color = if (points == null) GameDesign.muted else GameDesign.ink,
                                    fontSize = 12.sp)
                            }
                        }
                    }
                    Row(Modifier.padding(top = 5.dp)) {
                        Text("当前总分", Modifier.width(80.dp), color = mint, fontSize = 12.sp)
                        players.forEach { player ->
                            Text(scores[player.id].orEmpty().values.sum().toString(),
                                Modifier.width(82.dp), color = mint, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        if (session.companionIds.isNotEmpty() && (deciding || decisionError.isNotBlank())) {
            item {
                if (deciding) Text("${currentPlayer.name}正在决定下一掷…", color = mint, fontSize = 12.sp)
                if (decisionError.isNotBlank()) {
                    Text(decisionError, color = GameDesign.error)
                    Text("原骰面不会重摇；再次请求模型可能收费。", color = mint, fontSize = 12.sp)
                    Button(onClick = { decisionRetry++ }) {
                        Text(if (rolls == 3) "按当前骰面重新请求选格" else "重新请求角色决定")
                    }
                }
            }
        }
        item {
            YachtScoreTable(
                player = currentPlayer,
                scores = currentScores,
                dice = dice,
                canScore = currentPlayer.id == "user" && dice.size == 5 && !rolling && !gameOver,
                onScore = { category -> saveTurn(currentPlayer, category, dice, scoreYacht(category, dice)) },
            )
        }
        // Captions already display actual speech; do not duplicate it in a large panel.
        if (roleResponse.error.isNotBlank()) {
            item { GameRolePanel(responseSpeaker.ifBlank { currentPlayer.name }, roleResponse) }
        }
        if (gameOver) {
            item {
                val ranking = players.sortedByDescending { scores[it.id].orEmpty().values.sum() }
                val highest = ranking.firstOrNull()?.let { scores[it.id].orEmpty().values.sum() } ?: 0
                val winners = ranking.filter { scores[it.id].orEmpty().values.sum() == highest }
                Surface(
                    color = Color(0xFFFFFDF9), shape = RoundedCornerShape(25.dp),
                    border = BorderStroke(1.dp, mint.copy(alpha = .48f)),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(13.dp),
                    ) {
                        Text("MATCH COMPLETE  ·  13 / 13", color = mint,
                            fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(if (players.size == 1) "✦ 13轮完成" else if (winners.size == 1) "✦ ${winners.first().name} 获胜" else "◇ 本局平局",
                            color = GameDesign.ink, fontSize = 28.sp, fontWeight = FontWeight.Black)
                        Text(if (players.size == 1) "最终获得 $highest 分" else if (winners.size == 1) "以 $highest 分赢下这一局" else "最高分同为 $highest 分",
                            color = GameDesign.muted, fontSize = 13.sp)
                        ranking.forEachIndexed { index, player ->
                            val total = scores[player.id].orEmpty().values.sum()
                            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("${index + 1}. ${player.name}", Modifier.weight(1f),
                                    color = if (total == highest) mint else GameDesign.ink,
                                    fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                Text("$total 分", color = GameDesign.ink,
                                    fontWeight = FontWeight.Black, fontSize = 17.sp)
                            }
                        }
                        HorizontalDivider(color = Color(0xFFD5DDD7))
                        Text("完整计分表", Modifier.align(Alignment.Start), color = mint,
                            fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Column(Modifier.fillMaxWidth().horizontalScroll(
                            androidx.compose.foundation.rememberScrollState()
                        )) {
                            Row(Modifier.background(Color(0xFFE2EBE3), RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp))
                                .padding(vertical = 9.dp)) {
                                Text("项目", Modifier.width(80.dp).padding(start = 10.dp),
                                    color = GameDesign.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                players.forEach { player ->
                                    Text(player.name, Modifier.width(80.dp),
                                        color = GameDesign.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            YachtCategory.entries.forEachIndexed { index, category ->
                                Row(Modifier.background(if (index % 2 == 0) Color(0xFFF8F7F3) else Color(0xFFEDF3EF))
                                    .padding(vertical = 8.dp)) {
                                    Text(category.label, Modifier.width(80.dp).padding(start = 10.dp),
                                        color = GameDesign.ink, fontSize = 11.sp)
                                    players.forEach { player ->
                                        Text("${scores[player.id]?.get(category) ?: 0}", Modifier.width(80.dp),
                                            color = GameDesign.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                            Row(Modifier.background(Color(0xFFE2EBE3), RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp))
                                .padding(vertical = 10.dp)) {
                                Text("总分", Modifier.width(80.dp).padding(start = 10.dp),
                                    color = mint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                players.forEach { player ->
                                    Text("${scores[player.id].orEmpty().values.sum()}", Modifier.width(80.dp),
                                        color = mint, fontSize = 14.sp, fontWeight = FontWeight.Black)
                                }
                            }
                        }
                        Text("13轮全部完成 · 本局战绩已保存",
                            color = GameDesign.muted, fontSize = 11.sp)
                        Button(
                            onClick = ::reset, modifier = Modifier.fillMaxWidth().height(50.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = mint, contentColor = Color.White),
                            shape = RoundedCornerShape(15.dp),
                        ) { Text("再玩一局", fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
        }
        if (session.companionIds.isNotEmpty()) {
            GameTalkBar(live)
        }
    }
}

@Composable
private fun YachtScoreTable(
    player: YachtPlayer,
    scores: Map<YachtCategory, Int>,
    dice: List<Int>,
    canScore: Boolean,
    onScore: (YachtCategory) -> Unit,
) {
    val mint = Color(0xFF326B5E)
    val titleInk = Color(0xFF263B34)
    val settledInk = Color(0xFF4B5F56)
    val detailInk = Color(0xFF64766D)
    Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFFFFFDF9),
        border = BorderStroke(1.dp, Color(0xFFD5DDD7))) {
        Column(Modifier.fillMaxWidth().padding(vertical = 13.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("计分板", color = titleInk, fontWeight = FontWeight.Black, fontSize = 20.sp)
                    Text("${scores.size}/13 项已填 · ${if (canScore) "选择一项计分" else "每项整局只使用一次"}",
                        color = detailInk, fontSize = 11.sp)
                }
                Text("${scores.values.sum()} 分", color = mint, fontWeight = FontWeight.Black, fontSize = 20.sp)
            }
            YachtCategory.entries.forEach { category ->
                val usedScore = scores[category]
                val preview = if (dice.size == 5) scoreYacht(category, dice) else 0
                val available = canScore && usedScore == null
                val description = when (category) {
                    YachtCategory.Ones, YachtCategory.Twos, YachtCategory.Threes,
                    YachtCategory.Fours, YachtCategory.Fives, YachtCategory.Sixes -> "只累加对应点数"
                    YachtCategory.ThreeKind -> "至少三颗同点 · 五颗点数总和"
                    YachtCategory.FourKind -> "至少四颗同点 · 五颗点数总和"
                    YachtCategory.FullHouse -> "三颗同点 + 两颗同点 · 25分"
                    YachtCategory.SmallStraight -> "连续四个点数 · 30分"
                    YachtCategory.LargeStraight -> "连续五个点数 · 40分"
                    YachtCategory.Yacht -> "五颗同点 · 50分"
                    YachtCategory.Chance -> "无条件累加五颗点数"
                }
                Row(
                    Modifier.fillMaxWidth()
                        .background(when {
                            usedScore != null -> Color(0xFFF1F4F0)
                            available -> Color(0xFFF0F7F2)
                            else -> Color(0xFFFFFDF9)
                        })
                        .clickable(enabled = available) { onScore(category) }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(category.label, color = if (usedScore != null) settledInk else titleInk,
                            fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(description, color = detailInk, fontSize = 11.sp, lineHeight = 16.sp)
                    }
                    Surface(color = when {
                        available -> mint
                        usedScore != null -> Color(0xFFDDE9E1)
                        else -> Color(0xFFECEFEB)
                    }, shape = RoundedCornerShape(12.dp)) {
                        Text(when {
                            usedScore != null -> "$usedScore  ✓"
                            available -> "+$preview  ›"
                            else -> "—"
                        }, modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            color = if (available) Color.White else settledInk,
                            fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                }
                if (category != YachtCategory.entries.last())
                    HorizontalDivider(color = GameDesign.ink.copy(alpha = .07f))
            }
        }
    }
}

internal fun chooseYachtHolds(dice: List<Int>): Set<Int> {
    val counts = dice.groupingBy { it }.eachCount()
    val bestValue = counts.maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })?.key ?: return emptySet()
    return dice.indices.filterTo(mutableSetOf()) { dice[it] == bestValue }
}

internal fun scoreYacht(category: YachtCategory, dice: List<Int>): Int {
    val counts = dice.groupingBy { it }.eachCount()
    val distinct = dice.distinct().sorted()
    return when (category) {
        YachtCategory.Ones -> dice.filter { it == 1 }.sum()
        YachtCategory.Twos -> dice.filter { it == 2 }.sum()
        YachtCategory.Threes -> dice.filter { it == 3 }.sum()
        YachtCategory.Fours -> dice.filter { it == 4 }.sum()
        YachtCategory.Fives -> dice.filter { it == 5 }.sum()
        YachtCategory.Sixes -> dice.filter { it == 6 }.sum()
        YachtCategory.ThreeKind -> if (counts.values.any { it >= 3 }) dice.sum() else 0
        YachtCategory.FourKind -> if (counts.values.any { it >= 4 }) dice.sum() else 0
        YachtCategory.FullHouse -> if (counts.values.sorted() == listOf(2, 3)) 25 else 0
        YachtCategory.SmallStraight -> if (
            listOf(1, 2, 3, 4).all { it in distinct } ||
            listOf(2, 3, 4, 5).all { it in distinct } ||
            listOf(3, 4, 5, 6).all { it in distinct }
        ) 30 else 0
        YachtCategory.LargeStraight -> if (distinct == listOf(1, 2, 3, 4, 5) || distinct == listOf(2, 3, 4, 5, 6)) 40 else 0
        YachtCategory.Yacht -> if (counts.values.any { it == 5 }) 50 else 0
        YachtCategory.Chance -> dice.sum()
    }
}

@Composable
internal fun GomokuScreen(store: LuluGameStore, runId: String, onRestart: () -> Unit) {
    val state by store.state.collectAsState()
    val characterId = state.selectedCharacterId
    val character = MigratedDomainStores.characters.get(characterId)
    val scope = rememberCoroutineScope()
    val live = rememberGameLiveSession("gomoku", runId, listOf(characterId).filter(String::isNotBlank))
    var board by remember { mutableStateOf(List(225) { 0 }) }
    var status by remember { mutableStateOf("轮到你了") }
    var finished by remember { mutableStateOf(false) }
    var moves by remember { mutableIntStateOf(0) }
    var roleTurn by remember { mutableStateOf(false) }
    var decisionError by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    GameLiveOwnerConversation("gomoku", "五子棋", runId, live) {
        "五子棋真实棋盘，主人执黑，你执白。状态：$status，共走$moves手。\n" + gomokuPublicBoard(board)
    }

    fun finish(outcome: String, finalBoard: List<Int>) {
        finished = true
        roleTurn = false
        status = outcome
        val recordId = store.recordExternalGame(
            LuluGameType.Gomoku,
            "五子棋",
            when (outcome) { "用户获胜" -> 100; "平局" -> 60; else -> 35 },
            if (outcome == "用户获胜") 20 else 5,
            "用户执黑、${character.displayName}执白，共走${moves}手，结果：$outcome。",
            JSONObject().put("outcome", outcome).put("moves", moves).put("board", JSONArray(finalBoard)).toString(),
            characterIdOverride = characterId,
            playedWithCharacterOverride = true,
            recordIdOverride = runId,
        )
        saveGameAsSharedMemory(scope, store, recordId)
        requestGameRoleResponse(
            scope, store, recordId, "五子棋结果：$outcome，共走${moves}手。",
            "根据真实棋局结果，以角色自己的语气回应1-3句，不得修改胜负。",
            "五子棋结算", { answer ->
                if (!answer.loading && answer.text.isNotBlank()) {
                    live.companionSaid(characterId, answer.text, "final-$recordId")
                }
            }, maxTokens = 6144, characterIdOverride = characterId,
        )
    }

    fun place(row: Int, col: Int) {
        if (finished || roleTurn) return
        val index = row * 15 + col
        if (board[index] != 0) return
        val next = board.toMutableList().also { it[index] = 1 }.toList()
        moves += 1
        board = next
        when {
            hasGomokuFive(next, 1) -> finish("用户获胜", next)
            next.none { it == 0 } -> finish("平局", next)
            else -> {
                roleTurn = true
                decisionError = ""
                status = "${character.displayName}正在思考"
            }
        }
    }

    LaunchedEffect(runId, roleTurn, retry) {
        if (!roleTurn || finished) return@LaunchedEffect
        val snapshot = board.toList()
        val decision = requestGomokuRoleChoice(characterId, snapshot, live.lastOwnerLine)
        if (board != snapshot || !roleTurn || finished) return@LaunchedEffect
        val choice = decision.getOrElse {
            decisionError = it.message ?: "角色尚未决定落子"
            status = "等待角色重新决定"
            return@LaunchedEffect
        }
        val next = snapshot.toMutableList().also { it[choice.index] = 2 }.toList()
        board = next
        moves += 1
        roleTurn = false
        status = "轮到你了"
        choice.reply?.let { reply ->
            com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                characterId, reply, "五子棋", runId, "move-$moves",
                "真实落子：第${choice.index / 15 + 1}行、第${choice.index % 15 + 1}列。\n" + gomokuPublicBoard(next),
                outward = choice.speech,
            )
        }
        live.companionSaid(characterId, choice.speech, "move-$moves")
        when {
            hasGomokuFive(next, 2) -> finish("角色获胜", next)
            next.none { it == 0 } -> finish("平局", next)
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f)) {
        GamePageList {
        item { Text(status, Modifier.padding(horizontal = 4.dp), fontWeight = FontWeight.SemiBold) }
        item {
            Canvas(
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).pointerInput(board, finished, roleTurn) {
                    detectTapGestures { offset ->
                        if (finished || roleTurn) return@detectTapGestures
                        val cell = size.width / 15f
                        val col = (offset.x / cell).toInt().coerceIn(0, 14)
                        val row = (offset.y / cell).toInt().coerceIn(0, 14)
                        place(row, col)
                    }
                },
            ) {
                drawRect(GameDesign.board)
                val cell = size.width / 15f
                for (index in 0 until 15) {
                    val p = cell * (index + 0.5f)
                    drawLine(Color(0xFF7A6335), Offset(cell / 2, p), Offset(size.width - cell / 2, p), strokeWidth = 1.3f)
                    drawLine(Color(0xFF7A6335), Offset(p, cell / 2), Offset(p, size.height - cell / 2), strokeWidth = 1.3f)
                }
                board.forEachIndexed { index, stone ->
                    if (stone == 0) return@forEachIndexed
                    val row = index / 15
                    val col = index % 15
                    drawCircle(
                        color = if (stone == 1) Color(0xFF292929) else Color(0xFFF8F5ED),
                        radius = cell * 0.38f,
                        center = Offset(cell * (col + 0.5f), cell * (row + 0.5f)),
                    )
                }
            }
        }
        if (decisionError.isNotBlank()) item {
            Text(decisionError, color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                decisionError = ""
                status = "${character.displayName}正在思考"
                retry += 1
            }) { Text("重试角色落子") }
        }
        item { Button(onClick = onRestart, modifier = Modifier.fillMaxWidth()) { Text("重新开局") } }
        }
        }
        GameTalkBar(live)
    }
}

private fun hasGomokuFive(board: List<Int>, player: Int): Boolean {
    for (row in 0..14) {
        for (col in 0..14) {
            if (board[row * 15 + col] != player) continue
            for ((dr, dc) in listOf(1 to 0, 0 to 1, 1 to 1, 1 to -1)) {
                if ((0..4).all { step ->
                        val r = row + dr * step
                        val c = col + dc * step
                        r in 0..14 && c in 0..14 && board[r * 15 + c] == player
                    }
                ) return true
            }
        }
    }
    return false
}
