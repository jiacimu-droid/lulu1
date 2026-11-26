package com.jiacimu.lulu.games
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max

private val night = Color(0xFF132A3D)
private val textSoft = Color(0xFF7A8A96)
private val sea = Color(0xFF176D65)

private fun xText(x: Double) = String.format(Locale.US, "%.2f×", x)
private fun scoreText(coins: Long) = String.format(Locale.US, "%,d", coins)

private data class SkyfallRoleChoice(
    val bet: SkyfallBet?, val speech: String = "", val reply: com.jiacimu.lulu.ai.ModelReply? = null,
)

/** Role makes its own complete decision before this round, without its hidden crash result. */
private suspend fun skyfallRoleDecision(
    id: String, name: String, wallet: Long, ownerStake: Long,
    history: List<SkyfallHistory>, series: SkyfallSeries?, ownerSpeech: String,
): Result<SkyfallRoleChoice> {
    if (wallet < 100L) return Result.success(SkyfallRoleChoice(null))
    val facts = buildString {
        appendLine("【极限跳伞·真实对局】你是$name，自己的虚拟数字币余额$wallet。主人这次下注$ownerStake。")
        appendLine("本游戏没有真实金钱与兑换。你的投入、是否加入、开伞目标必须由你自己决定。")
        if (series != null) {
            val self = series.seats.firstOrNull { it.id == "role:$id" }
            appendLine("当前十轮赛第${series.rounds + 1}轮。胜负看本场净收益／开赛财富，而不是谁原来更有钱；赛外收入不计分。")
            if (self != null) appendLine("你的开赛资金${self.opening}，本场已净赚${self.net}（${self.returnPercent}%）。")
            appendLine("当前赛场排名：" + series.standings.joinToString("、") {
                it.name + " " + String.format(Locale.US, "%+.1f%%", it.returnPercent)
            })
        }
        appendLine("本局隐秘危险线完全未知、不会提前告诉任何玩家；95米直接坠毁（开局前），正常距离从100米起不断增加，没有可见地面与终点，倍率也会持续增长。")
        appendLine("开伞成功拿回投入乘倍率；到达或超过危险线则失败。每局独立抽取：95米5%，100–199米48%，200–299米23%，300–399米12%，400–499米6%，500–699米3%，700–999米1.7%，1000–1499米1%，1500–2199米0.3%。")
        appendLine("此前公开的几局危险线（无法推断未来）：")
        history.take(5).forEach { appendLine(xText(it.crash)) }
        appendLine("主人最近说的话：$ownerSpeech")
    }
    val instruction = "请根据你本人的人格、关系、竞技心态和风险喜好选择。只能返回JSON：" +
        "{\"action\":\"play\",\"stake\":500,\"exit\":2.5,\"say\":\"这把试试。\"}" +
        "或{\"action\":\"skip\",\"say\":\"我先观战。\"}。" +
        "这些数字只是格式例子，不能机械照抄。play的stake必须是100至" +
        minOf(SkyfallRules.MAX_STAKE, wallet) + "的整数；exit是1.00至" + SkyfallRules.MAX_MULTIPLIER.toLong() + "的数字（仅技术计算限制，玩家看不到终点）。不要预言隐藏线或假装已经玩完。say是做出决定后真正想说的话，可为空，不必公布私下开伞目标。"
    return LuluAiServices.gateway.generate(
        characterId = id, facts = facts, instruction = instruction,
        source = "游戏·极限跳伞本人策略", title = "跳伞下注与开伞目标",
        capturePrivateMoment = true, maxTokens = 6_144,
        usage = ModelUsage.Game, contextMode = CompanionContextMode.Full,
    ).mapCatching { reply ->
        val json = JSONObject(reply.text.trim().removePrefix("```json")
            .removePrefix("```").removeSuffix("```").trim())
        val bet = when (json.optString("action")) {
            "skip" -> null
            "play" -> {
                val stake = json.getLong("stake")
                val exit = json.getDouble("exit")
                require(SkyfallRules.validStake(stake, wallet) &&
                    exit in SkyfallRules.MIN_JUMP..SkyfallRules.MAX_MULTIPLIER) {
                    "模型下注不合法，不能替角色自动决定"
                }
                SkyfallBet("role:$id", name, stake, exit)
            }
            else -> error("角色未返回有效选择")
        }
        SkyfallRoleChoice(bet, json.optString("say").trim().take(180), reply)
    }
}


@Composable
internal fun SkyfallGameScreen(store: LuluGameStore, soundEnabled: Boolean = true) {
    val context = LocalContext.current
    val book = remember(context) { SkyfallLedger(context) }
    val game by store.state.collectAsState()
    val allRoles by MigratedDomainStores.characters.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var saved by remember { book.wallet("user", "你"); mutableStateOf(book.snapshot()) }
    var bet by remember { mutableStateOf(500L) }
    var altitudeX by remember { mutableDoubleStateOf(1.0) }
    var seconds by remember { mutableFloatStateOf(0f) }
    var thinking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf<SkyfallHistory?>(null) }
    var wealthVisible by remember { mutableStateOf(false) }
    LaunchedEffect(saved.round?.id) { wealthVisible = false }
    var animationNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val audio = remember { SkyfallSoundEngine() }
    DisposableEffect(audio) { onDispose { audio.release() } }
    val actor = saved.wallets.firstOrNull { it.id == "user" }
        ?: SkyfallWallet("user", "你", 0L, "", -1L)
    fun refresh() { saved = book.snapshot() }
    val playing = saved.round
    val series = saved.series
    val lobbyId = remember { java.util.UUID.randomUUID().toString() }
    val roomId = series?.id ?: lobbyId
    val roleIds = (series?.seats?.filter { it.id.startsWith("role:") }
        ?.map { it.id.removePrefix("role:") }
        ?: game.selectedCharacterIds.filter { it in allRoles.keys }.distinct().take(3))
    val live = rememberGameLiveSession("skyfall", roomId, roleIds)
    val matchBudget = series?.seats?.firstOrNull { it.id == "user" }?.let {
        Math.addExact(it.opening, it.net).coerceAtLeast(0L)
    } ?: actor.coins
    val spendable = minOf(actor.coins, matchBudget)
    val awaiting = playing?.endingSince?.let { it > 0L } == true
    val prepared = playing != null && playing.openedAt == 0L
    val countingDown = playing != null && playing.openedAt > animationNow
    val mine = finished?.results?.firstOrNull { it.id == "user" }
    val failedLanding = (playing != null && awaiting && playing.userJump == null) ||
        (finished != null && mine?.payout == 0L)
    val landingProgress = when {
        playing != null -> SkyfallRevealClock.progress(playing, animationNow)
        finished != null -> 1f
        else -> 0f
    }
    // Only a finished and persisted settlement may announce success or a crash.
    val crashed = finished != null && mine?.payout == 0L
    val opened = playing?.userJump != null || ((mine?.payout ?: 0L) > 0L)
    val isLanding = playing != null && SkyfallRevealClock.startAt(playing) > 0L
    GameLiveOwnerConversation("skyfall", "极限跳伞", roomId, live) {
        buildString {
            appendLine("极限跳伞真实公开现场，全部是虚拟数字币。")
            appendLine("当前状态：" + when {
                finished != null -> "已实际结算"
                awaiting || isLanding -> "结果尚未揭晓"
                prepared || countingDown -> "下注已完成，准备起跳"
                playing != null -> "正在自由落体"
                else -> "准备下一跳"
            })
            if (playing != null && !prepared && !countingDown && !awaiting && !isLanding) appendLine("当前公开距离：" + SkyfallRules.distanceAt(altitudeX).toLong() + "米")
            appendLine("公开投入：" + (playing?.bets?.joinToString("、") { it.name + " " + it.stake } ?: "主人准备投入 $bet"))
            appendLine("本场比分：" + (series?.standings?.joinToString("、") { it.name + " " + it.net } ?: "尚未开始"))
            finished?.let { result ->
                appendLine("已结算的危险线：" + xText(result.crash))
                appendLine(result.results.joinToString("、") { it.name + " 拿回 " + it.payout })
            }
            appendLine("未揭晓危险线及其他玩家私下开伞目标不可知。")
        }
    }
    SideEffect {
        audio.update(soundEnabled, playing != null && !prepared && !countingDown, opened, crashed, altitudeX,
            waiting = isLanding && landingProgress < 1f)
    }

    LaunchedEffect(playing?.id, playing?.openedAt, playing?.endingSince, playing?.userJump, playing?.userJumpAt) {
        val round = playing ?: return@LaunchedEffect
        if (round.openedAt <= 0L) return@LaunchedEffect
        while (System.currentTimeMillis() < round.openedAt) {
            animationNow = System.currentTimeMillis()
            delay(25)
        }
        if (round.endingSince > 0L) {
            // Ledger is authoritative; visual suspense cannot settle early and cannot
            // be bypassed by rotating the screen or reopening the Android process.
            val revealAt = SkyfallRevealClock.earliestResultAt(round)
            while (System.currentTimeMillis() < revealAt) {
                animationNow = System.currentTimeMillis()
                delay(32)
            }
            animationNow = revealAt
            runCatching { book.settle(round.id) }.onSuccess { result ->
                finished = result
                result.results.filter { it.id.startsWith("role:") }.forEach { role ->
                    val roleId = role.id.removePrefix("role:")
                    SharedExperienceTimeline.record(
                        eventId = "skyfall-" + result.id + "-" + roleId,
                        characterId = roleId, channel = "共同游戏《极限跳伞》",
                        speaker = "游戏馆结算",
                        content = "跳伞真实结算：危险线" + xText(result.crash) +
                            "；" + role.name + "投入" + role.stake + "，拿回" + role.payout +
                            "；主人拿回" + (result.results.firstOrNull { it.id == "user" }?.payout ?: 0) + "枚。",
                        occurredAt = Instant.ofEpochMilli(result.at),
                        source = "skyfall-match", evidenceKind = EventEvidenceKind.Observation,
                        triggerExtraction = false,
                    )
                }
                refresh()
            }.onFailure { error = it.message ?: "结算失败；重新进入可继续" }
        } else {
            while (true) {
                val elapsed = (System.currentTimeMillis() - round.openedAt).coerceAtLeast(0) / 1000.0
                val x = SkyfallRules.flightMultiplierAt(elapsed, round.paced)
                altitudeX = x.coerceAtMost(round.crash)
                seconds = elapsed.toFloat()
                animationNow = System.currentTimeMillis()
                val peersFinished = round.userJump != null &&
                    round.bets.filterNot { it.id == "user" }
                        .all { (it.target ?: SkyfallRules.MAX_MULTIPLIER) <= x }
                if (x >= round.crash || x >= SkyfallRules.MAX_MULTIPLIER || peersFinished) {
                    // Engine can conclude a round, but NEVER open the user's parachute.
                    runCatching { book.requestEnd(round.id, null) }
                        .onSuccess { refresh() }
                        .onFailure { error = it.message ?: "无法保存坠毁状态" }
                    break
                }
                delay(40)
            }
        }
    }

    Column(Modifier.fillMaxSize().imePadding().background(Color(0xFF081826))) {
    if (playing != null) {
        // Flight has its own measured stage: neither standings nor conversation
        // can cover a parachute, and opening the chute does not resize the stage.
        val flightTime = if (prepared || countingDown) 0.0 else ((animationNow - playing.openedAt).coerceAtLeast(0L) / 1000.0)
        val publicTime = if (playing.endingSince > 0L)
            minOf(flightTime, (playing.endingSince - playing.openedAt).coerceAtLeast(0L) / 1000.0)
            else flightTime
        val flightX = if (prepared || countingDown) 1.0 else SkyfallRules.flightMultiplierAt(publicTime, playing.paced).coerceAtMost(playing.crash)
        val flightSeats = playing.bets.map { seat ->
            val exit = if (seat.id == "user") playing.userJump else seat.target?.takeIf {
                it <= flightX && it < playing.crash
            }
            SkyfallVisualSeat(seat.id, seat.name, exit,
                if (seat.id == "user" && playing.userJumpAt > 0L)
                    (playing.userJumpAt - playing.openedAt).coerceAtLeast(0L) / 1000f
                else exit?.let { SkyfallRules.flightSecondsAt(it, playing.paced).toFloat() })
        }
        Column(Modifier.weight(1f).fillMaxWidth().padding(top = 52.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(when {
                        prepared -> "双方已下注 · 等待起跳"
                        countingDown -> "准备起跳"
                        awaiting && playing.userJump == null -> "急速下坠"
                        opened -> "已开伞 · 降落中"
                        else -> "自由落体"
                    }, color = Color(0xFFE2F5F6), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("第 ${(series?.rounds ?: 0) + 1} / 10 轮  ·  ↓ ${SkyfallRules.distanceAt(flightX)} m",
                        color = Color.White.copy(alpha = .8f), fontSize = 11.sp)
                }
                Text(xText(playing.userJump ?: flightX), color = Color.White,
                    fontSize = 30.sp, fontWeight = FontWeight.Black)
            }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                SkyfallScene(multiplier = flightX, time = flightTime.toFloat(),
                    seats = if (prepared || countingDown) emptyList() else flightSeats, failedLanding = failedLanding,
                    landingProgress = landingProgress,
                    modifier = Modifier.fillMaxSize().padding(start = 43.dp).clipToBounds())
                SkyfallDepthRail(distanceMeters = SkyfallRules.distanceAt(flightX),
                    landingProgress = if (isLanding) landingProgress else null,
                    modifier = Modifier.align(Alignment.CenterStart)
                        .width(43.dp).fillMaxHeight(.88f))
                if (countingDown) Text(((playing.openedAt - animationNow + 999L) / 1000L).coerceAtLeast(1L).toString(),
                    modifier = Modifier.align(Alignment.Center), color = Color.White, fontSize = 64.sp, fontWeight = FontWeight.Black)
            }
            // Reserve the same small control strip in every flight phase. No
            // disabled giant button or repeated explanation after deployment.
            Box(Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 16.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center) {
                if (prepared) {
                    Button(onClick = { runCatching { book.launch(playing.id) }.onSuccess {
                        animationNow = System.currentTimeMillis(); refresh()
                    }.onFailure { error = it.message ?: "起跳失败" } }, enabled = !thinking,
                        modifier = Modifier.fillMaxWidth().fillMaxHeight(), shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFE6AC), contentColor = night)) {
                        Text(if (thinking) "同伴正在准备…" else "起跳", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                } else if (countingDown) {
                    Text("准备 · 请看开伞键", color = Color.White, fontSize = 13.sp)
                } else if (!awaiting && playing.userJump == null) {
                    Button(onClick = {
                        runCatching { book.requestEnd(playing.id, flightX) }
                            .onSuccess { refresh() }.onFailure { error = it.message ?: "开伞失败" }
                    }, enabled = flightX >= SkyfallRules.MIN_JUMP,
                        modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFE6AC),
                            contentColor = night)) {
                        Text("立即开伞  " + xText(flightX), fontSize = 17.sp,
                            fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text(if (playing.userJump == null) "急速下坠 · 等待着陆"
                        else "伞已展开 · 落地后揭晓",
                        color = Color(0xFFD7FCEF), fontSize = 13.sp)
                }
            }
            if (error.isNotBlank()) Text(error, color = Color(0xFFFFD0C4), fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp), maxLines = 1)
        }
        GameTalkBar(live, darkScene = true)
    } else {
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF081826))) {
        val visualSeats = finished?.results?.map { seat ->
            SkyfallVisualSeat(seat.id, seat.name, exit = seat.jump?.takeIf { seat.payout > 0L })
        }.orEmpty()
        SkyfallScene(multiplier = finished?.crash ?: 1.0,
            time = seconds, seats = visualSeats, failedLanding = failedLanding,
            landingProgress = landingProgress, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxWidth().fillMaxHeight(.34f).align(Alignment.TopCenter)
            .background(Brush.verticalGradient(listOf(Color(0xBE071525), Color.Transparent))))
        Box(Modifier.fillMaxWidth().fillMaxHeight(.58f).align(Alignment.BottomCenter)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF0081524)))))
        SkyfallDepthRail(
            distanceMeters = SkyfallRules.distanceAt(altitudeX),
            landingProgress = if (isLanding || finished != null) landingProgress else null,
            modifier = Modifier.align(Alignment.CenterStart)
                .padding(start = 4.dp).width(48.dp).fillMaxHeight(.59f),
        )

        Column(Modifier.align(Alignment.TopStart).fillMaxWidth()
            .padding(start = 23.dp, end = 23.dp, top = 64.dp)) {
            Text(when {
                crashed -> "IMPACT  /  撞击地面"
                opened -> "PARACHUTE  /  已开伞"
                else -> "SKYFALL  /  准备起跳"
            }, color = if (crashed) Color(0xFFFFBEAA) else Color(0xFFE2F5F6),
                fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.7.sp)
            if (series != null && series.seats.size > 1) {
                Spacer(Modifier.height(4.dp))
                Text("第 " + (if (series.complete) 10 else series.rounds + 1) +
                    " / 10 轮    ·    按本场收益率决胜",
                    color = Color.White.copy(alpha = .86f), fontSize = 12.sp)
            }
            Spacer(Modifier.height(4.dp))
            Text(xText(when {
                finished != null -> mine?.jump ?: finished!!.crash
                else -> 1.0
            }), color = Color.White, fontSize = 53.sp,
                fontWeight = FontWeight.Black, lineHeight = 58.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("↓  " + scoreText(SkyfallRules.distanceAt(
                    finished?.crash ?: 1.0
                ).toLong()) + " m", color = Color.White, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)

            }
        }

        if (crashed) {
            Text("坠  毁", color = Color(0xFFFFD0B9), fontSize = 36.sp,
                fontWeight = FontWeight.Black, letterSpacing = 5.sp,
                modifier = Modifier.align(Alignment.Center).padding(top = 100.dp))

        }

        Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)
            .heightIn(max = maxHeight * .76f).verticalScroll(rememberScrollState())
            .padding(horizontal = 21.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (finished != null) {
                Text("第 ${series?.rounds ?: 1} 跳 · 本轮结算", color = Color.White,
                    fontSize = 19.sp, fontWeight = FontWeight.Bold)
                finished!!.results.forEach { seat ->
                    val net = seat.payout - seat.stake
                    Row(Modifier.fillMaxWidth().background(Color(0xB51A3848), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(seat.name + " · " + when { net > 0 -> "盈利"; net < 0 -> "亏损"; else -> "持平" },
                                color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text("投入 " + scoreText(seat.stake) + " · 拿回 " + scoreText(seat.payout) +
                                if (seat.payout > 0L) " · " + xText(seat.jump ?: 1.0) else " · 坠毁",
                                color = Color.White.copy(alpha = .8f), fontSize = 11.sp)
                        }
                        Text((if (net > 0L) "+" else "") + scoreText(net),
                            color = if (net >= 0) Color(0xFFBCFFE2) else Color(0xFFFFBEAA),
                            fontSize = 21.sp, fontWeight = FontWeight.Black)
                    }
                }
                series?.seats?.filter { seat -> finished!!.results.none { it.id == seat.id } }?.forEach { seat ->
                    Text(seat.name + " · 本轮观战", color = Color.White.copy(alpha = .76f), fontSize = 12.sp)
                }
                Text("本轮危险点 " + SkyfallRules.distanceAt(finished!!.crash) + " m",
                    color = Color.White.copy(alpha = .8f), fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (series != null && series.seats.size > 1) "十轮赛累计收益" else "极限跳伞",
                    modifier = Modifier.weight(1f),
                    color = Color.White.copy(alpha = .76f), fontSize = 11.sp)
                TextButton(onClick = { wealthVisible = true },
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp)) {
                    Text("数字币财富总榜", color = Color(0xFFFFE6AC), fontSize = 12.sp)
                }
            }
            if (series != null && series.seats.size > 1) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    series.standings.forEachIndexed { index, seat ->
                        Column(Modifier.weight(1f)
                            .background(Color(0x79304B5C), RoundedCornerShape(11.dp))
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text((index + 1).toString() + " · " + seat.name,
                                color = Color.White.copy(alpha = .87f), fontSize = 11.sp,
                                maxLines = 1)
                            Text(String.format(Locale.US, "%+.1f%%", seat.returnPercent),
                                color = if (seat.net >= 0L) Color(0xFFFFE6AC)
                                    else Color(0xFFFFC5AF),
                                fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text((if (seat.net > 0L) "+" else "") + scoreText(seat.net) + " 数字币",
                                color = Color.White.copy(alpha = .73f), fontSize = 10.sp)
                        }
                    }
                }
            }
            if (error.isNotBlank()) Text(error, color = Color(0xFFFFD0C4), fontSize = 12.sp)
            when {
                finished != null -> {
                    Button(
                        onClick = { finished = null; error = "" },
                        modifier = Modifier.fillMaxWidth().height(58.dp),
                        shape = RoundedCornerShape(17.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White, contentColor = night),
                    ) { Text(if (series?.complete == true) "查看十轮赛总成绩" else "下一回合", fontWeight = FontWeight.Bold, fontSize = 17.sp) }
                }
                else -> {
                    if (series == null || series.complete) {
                        if (series?.complete == true) {
                            val standings = series.standings
                            if (standings.size == 1) {
                                Text("单人挑战 · 十跳完成", color = Color(0xFFFFE6AC),
                                    fontSize = 23.sp, fontWeight = FontWeight.Black)
                                Text("累计净盈亏 " +
                                    (if (standings.first().net > 0L) "+" else "") +
                                    scoreText(standings.first().net) + " 数字币",
                                    color = Color.White, fontSize = 14.sp)
                            } else {
                                val tied = java.math.BigInteger.valueOf(standings[0].net).multiply(
                                    java.math.BigInteger.valueOf(standings[1].opening)) ==
                                    java.math.BigInteger.valueOf(standings[1].net).multiply(
                                        java.math.BigInteger.valueOf(standings[0].opening))
                                Text(if (tied) "十轮赛 · 并列第一" else
                                    "十轮赛冠军 · " + standings.first().name,
                                    color = Color(0xFFFFE6AC), fontSize = 22.sp,
                                    fontWeight = FontWeight.Black)
                                if (!tied) Text("冠军奖励 +150 数字币", color = Color.White, fontSize = 12.sp)
                                Text(standings.joinToString("    ") {
                                    it.name + " " + String.format(Locale.US, "%+.1f%%", it.returnPercent)
                                }, color = Color.White, fontSize = 12.sp)
                            }
                        } else {
                            val multiplayer = game.selectedCharacterIds.any { it in allRoles.keys }
                            Text(if (multiplayer) "十轮跳伞竞技" else "单人自由落体",
                                color = Color.White, fontSize = 23.sp,
                                fontWeight = FontWeight.Black)
                            Text(if (multiplayer)
                                "不同本金按本场收益率公平竞赛"
                                else "只有你、飞机和未知的危险点 · 安稳落地才算赢",
                                color = Color.White.copy(alpha = .82f), fontSize = 12.sp)
                        }
                        Text("我的数字币 " + scoreText(actor.coins) +
                            "  ·  参赛 " + (1 + game.selectedCharacterIds.filter { it in allRoles.keys }.distinct().take(3).size) + " 人",
                            color = Color(0xFFDAF0EF), fontSize = 13.sp)

                        Button(
                            onClick = {
                                runCatching {
                                    val roster = listOf("user" to "你") +
                                        game.selectedCharacterIds.filter { it in allRoles.keys }
                                            .distinct().take(3).mapNotNull { id ->
                                                val name = allRoles[id]?.displayName ?: return@mapNotNull null
                                                book.wallet("role:$id", name)
                                                "role:$id" to name
                                            }
                                    book.beginSeries(roster)
                                }.onSuccess { finished = null; refresh() }
                                    .onFailure { error = it.message ?: "十轮赛未能开始" }
                            },
                            modifier = Modifier.fillMaxWidth().height(59.dp),
                            shape = RoundedCornerShape(17.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFFE6AC), contentColor = night),
                        ) { Text(if (series?.complete == true) "开始下一场十轮赛" else
                            "开启十轮赛", fontSize = 17.sp, fontWeight = FontWeight.Black) }
                    } else {
                    Text("地面在哪里？谁也不知道。", color = Color.White,
                        fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("当前数字币 " + scoreText(actor.coins) +
                        "  ·  本场可押 " + scoreText(spendable),
                        color = Color(0xFFE0F0F2), fontSize = 14.sp)

                    Text("投入数字币", color = Color.White.copy(alpha = .85f), fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        listOf(
                            100L, 1_000L, 10_000L,
                            (spendable / 2).coerceAtMost(SkyfallRules.MAX_STAKE),
                            spendable.coerceAtMost(SkyfallRules.MAX_STAKE),
                        ).forEachIndexed { index, raw ->
                            val amount = if (raw < 100L) 0L else raw
                            Surface(
                                onClick = { bet = amount }, enabled = !thinking,
                                modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp),
                                color = if (bet == amount) Color(0xFFFFE6AC)
                                    else Color(0x99384D5F),
                            ) {
                                Text(when (index) {
                                        3 -> "半仓"
                                        4 -> "全押"
                                        else -> if (amount >= 1_000) (amount / 1_000).toString() + "k"
                                            else amount.toString()
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                    color = if (bet == amount) night else Color.White,
                                    textAlign = TextAlign.Center, fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp)
                            }
                        }
                    }
                    Button(
                        enabled = !thinking && SkyfallRules.validStake(bet, spendable),
                        modifier = Modifier.fillMaxWidth().height(62.dp),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFE6AC), contentColor = night),
                        onClick = {
                            scope.launch {
                                thinking = true
                                error = ""
                                try {
                                    val participants = mutableListOf(SkyfallBet("user", "你", bet))
                                    val decisions = mutableListOf<Pair<String, SkyfallRoleChoice>>()
                                    for (seat in series.seats.filter { it.id.startsWith("role:") }) {
                                        val id = seat.id.removePrefix("role:")
                                        val name = seat.name
                                        val actorId = seat.id
                                        book.wallet(actorId, name)
                                        val wallet = minOf(
                                            book.snapshot().wallets.first { it.id == actorId }.coins,
                                            Math.addExact(seat.opening, seat.net).coerceAtLeast(0L))
                                        val decision = skyfallRoleDecision(
                                            id, name, wallet, bet, book.snapshot().history, series, live.lastOwnerLine
                                        ).getOrThrow()
                                        decision.bet?.let { participants += it }
                                        decisions += id to decision
                                    }
                                    val round = book.begin(participants, prepare = true)
                                    altitudeX = 1.0
                                    seconds = 0f
                                    animationNow = System.currentTimeMillis()
                                    refresh()
                                    // Announce only the accepted choice, never an uncommitted bet or future result.
                                    for ((id, choice) in decisions) {
                                        choice.reply?.let { reply ->
                                            com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(
                                                id, reply, "极限跳伞", roomId, "round-${round.id}",
                                                if (choice.bet == null) "本轮本人选择观战" else "本轮本人实际投入${choice.bet.stake}数字币，结果尚未揭晓",
                                                outward = choice.speech,
                                            )
                                        }
                                        live.companionSaid(id, choice.speech, "round-${round.id}-$id")
                                    }
                                } catch (ex: Exception) {
                                    refresh()
                                    error = ex.message ?: "下注处理异常，请核对本轮状态"
                                } finally { thinking = false }
                            }
                        },
                    ) { Text(if (thinking) "同伴正在决定下注…" else
                        "第 " + (series.rounds + 1) + " 轮 · 投入 " + scoreText(bet),
                        fontSize = 17.sp, fontWeight = FontWeight.Black) }
                    Text("纯虚拟数字币  ·  起跳即可开伞 · 1.00× 保本",
                        color = Color.White.copy(alpha = .75f), fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    }
                }
            }
        }
        if (wealthVisible) {
            AlertDialog(
                onDismissRequest = { wealthVisible = false },
                title = { Text("数字币 · 财富总榜") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("按每人当前真实数字币余额排名 · 本设备已有玩家与角色",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LazyColumn(Modifier.heightIn(max = 355.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(saved.wallets) { wallet ->
                                Row(Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text((saved.wallets.indexOf(wallet) + 1).toString() +
                                        "  " + wallet.name, fontWeight = FontWeight.Bold)
                                    Text(scoreText(wallet.coins), fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { wealthVisible = false }) { Text("返回") }
                },
            )
        }
    }
    GameTalkBar(live, darkScene = true)
    }
    }
}

/** Left edge rolling depth ruler. The marker advances while the ticks scroll;
 * its lower end is NOT an advertised ground, nor the hidden crash multiplier.
 */
@Composable
private fun SkyfallDepthRail(
    distanceMeters: Int, landingProgress: Float?, modifier: Modifier = Modifier,
) {
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val x = size.width * .48f
            val top = 25.dp.toPx()
            val bottom = size.height - 35.dp.toPx()
            if (bottom <= top) return@Canvas
            drawLine(Brush.verticalGradient(listOf(
                Color(0x00EAF6F4), Color(0x88EAF6F4),
                Color(0xB0EAF6F4), Color(0x00EAF6F4))),
                Offset(x, top), Offset(x, bottom), strokeWidth = 2.dp.toPx())
            val tickStep = 41.dp.toPx()
            val offset = ((distanceMeters - 100).coerceAtLeast(0) % 100) / 100f * tickStep
            for (i in -1..17) {
                val y = bottom - i * tickStep + offset
                if (y < top || y > bottom) continue
                val major = i % 3 == 0
                drawLine(Color.White.copy(alpha = if (major) .58f else .23f),
                    Offset(x - (if (major) 10.dp.toPx() else 6.dp.toPx()), y),
                    Offset(x + 2.dp.toPx(), y),
                    strokeWidth = if (major) 1.8.dp.toPx() else 1.dp.toPx())
            }
            val normalized = if (landingProgress != null)
                (.16f + .80f * landingProgress).coerceIn(.16f, .96f)
            else {
                val passed = (distanceMeters - 100).coerceAtLeast(0).toDouble()
                0.16f + 0.70f * (1f - kotlin.math.exp(-passed / 420.0).toFloat())
            }
            val markerY = top + (bottom - top) * normalized
            drawCircle(Color(0x55FFE2A5), radius = 9.dp.toPx(),
                center = Offset(x, markerY))
            drawCircle(Color(0xFFFFE4AE), radius = 4.5.dp.toPx(),
                center = Offset(x, markerY))
            drawLine(Color(0xBFFFF1CE), Offset(x + 8.dp.toPx(), markerY),
                Offset(x + 20.dp.toPx(), markerY), strokeWidth = 1.2.dp.toPx())
        }
        Text("下降", modifier = Modifier.align(Alignment.TopCenter),
            color = Color(0xE8E2F3F4), fontSize = 10.sp)
        Text("$distanceMeters m", modifier = Modifier.align(Alignment.BottomCenter),
            color = Color.White.copy(alpha = .88f), fontSize = 9.sp,
            maxLines = 1)
    }
}

/** One visual seat for each actual wager. A participant's deployment is never another's. */
private data class SkyfallVisualSeat(val id: String, val name: String, val exit: Double?,
    val deployedAtSeconds: Float? = null)

/** Cinematic aircraft departure, separate freefall lanes and compact parachutes.
 * Scene works for one through four actual jumpers; no fixed ground is rendered
 * before the hidden impact. Their own decisions determine who opens when.
 */
@Composable
private fun SkyfallScene(
    multiplier: Double, time: Float, seats: List<SkyfallVisualSeat>,
    failedLanding: Boolean, landingProgress: Float, modifier: Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val u = minOf(w / 400f, h / 840f)
        val windSpeed = 1.8f + kotlin.math.ln(multiplier.coerceAtLeast(1.0)).toFloat() * .9f
        drawRect(Brush.verticalGradient(listOf(
            Color(0xFF061725), Color(0xFF20475E), Color(0xFF427F9C),
            Color(0xFF96C7D2), Color(0xFFD4EBE7),
        )))
        val light = Offset(w * .82f, h * .20f)
        drawCircle(Brush.radialGradient(listOf(
            Color(0x97FFE4BB), Color(0x4BE5EDF2), Color.Transparent,
        ), center = light, radius = w * .66f), radius = w * .66f, center = light)

        // Three moving cloud depths; no repeating ground or static stripe backdrop.
        for (layer in 0..2) {
            val drift = -time * (72f + layer * 112f) * windSpeed * u
            for (i in 0..5) {
                val period = h + 260f * u
                val cy = (((i * h / 2.5f + drift + layer * 112f * u) % period + period) % period) - 130f * u
                val cx = w * (.06f + ((i * 43 + layer * 24) % 88) / 100f)
                val radius = (95f + layer * 35f + i % 3 * 22f) * u
                val tint = when (layer) {
                    0 -> Color(0x1AA9D7DB)
                    1 -> Color(0x45D7F0F0)
                    else -> Color(0x80F5F7ED)
                }
                drawOval(
                    brush = Brush.radialGradient(
                        listOf(tint, tint.copy(alpha = tint.alpha * .30f), Color.Transparent),
                        center = Offset(cx, cy), radius = radius * 1.7f),
                    topLeft = Offset(cx - radius * 1.4f, cy - radius * .46f),
                    size = androidx.compose.ui.geometry.Size(radius * 2.8f, radius * .92f),
                )
            }
        }

        if (landingProgress == 0f && seats.any { it.exit == null || multiplier < it.exit }) {
            for (i in 0..35) {
                val x = w * (((i * 61 + 9) % 101) / 101f)
                val period = h + 160f * u
                val y = ((i * 93f - time * (400f + i % 5 * 120f) * windSpeed * u) % period + period) % period
                val len = (22f + i % 5 * 12f) * windSpeed.coerceAtMost(3f) * u
                drawLine(Color.White.copy(alpha = .16f + i % 3 * .08f),
                    Offset(x, y - len), Offset(x + (x - w / 2f) * .08f, y + len),
                    strokeWidth = (1f + i % 2) * u, cap = StrokeCap.Round)
            }
        }

        // A genuine plane is visible before the jump and leaves the sky afterward.
        if (time < 1.75f || seats.isEmpty()) {
            val travel = (time / 1.75f).coerceIn(0f, 1f)
            val px = w * (.38f + .28f * travel)
            val py = h * (.27f - .055f * travel)
            val p = Path().apply {
                moveTo(px - 92f * u, py - 5f * u)
                lineTo(px - 49f * u, py - 13f * u)
                lineTo(px + 46f * u, py - 12f * u)
                quadraticBezierTo(px + 86f * u, py - 5f * u, px + 100f * u, py)
                quadraticBezierTo(px + 74f * u, py + 11f * u, px + 43f * u, py + 12f * u)
                lineTo(px - 15f * u, py + 14f * u)
                lineTo(px - 48f * u, py + 8f * u)
                close()
            }
            drawPath(p, Brush.verticalGradient(
                listOf(Color(0xFFD6E9E8), Color(0xFF738D9C)), py - 15f * u, py + 18f * u))
            val wing = Path().apply {
                moveTo(px - 28f * u, py - 4f * u)
                lineTo(px + 13f * u, py - 52f * u)
                lineTo(px + 37f * u, py - 48f * u)
                lineTo(px + 32f * u, py + 3f * u)
                lineTo(px + 10f * u, py + 52f * u)
                lineTo(px - 13f * u, py + 48f * u)
                close()
            }
            drawPath(wing, Color(0xFF9CB5BF))
            drawLine(Color(0xFF647E8A), Offset(px - 77f * u, py - 8f * u),
                Offset(px - 85f * u, py - 30f * u), strokeWidth = 9f * u)
            drawOval(Color(0xFF344D60), topLeft = Offset(px + 49f * u, py - 7f * u),
                size = androidx.compose.ui.geometry.Size(21f * u, 7f * u))
            for (i in 0..5) drawCircle(Color(0xFFC3DCE1), radius = 2.1f * u,
                center = Offset(px - 32f * u + i * 11f * u, py - 5f * u))
        }

        // Ground is invisible until the owner physically begins a descent.
        // Freefall has no predictable bottom; success and failure use different motion.
        val landingEase = if (failedLanding) landingProgress * landingProgress
            else landingProgress * (2f - landingProgress)
        val groundY = h * (1.19f - .39f * landingEase)
        if (landingProgress > 0f) {
            val terrain = Path().apply {
                moveTo(0f, groundY + 18f * u)
                lineTo(w * .17f, groundY - 12f * u)
                lineTo(w * .39f, groundY + 8f * u)
                lineTo(w * .67f, groundY - 19f * u)
                lineTo(w * .85f, groundY - 3f * u)
                lineTo(w, groundY + 9f * u)
                lineTo(w, h); lineTo(0f, h); close()
            }
            drawPath(terrain, Brush.verticalGradient(
                if (failedLanding) listOf(
                    Color(0xFFA87961), Color(0xFF5A4145), Color(0xFF14232F))
                else listOf(
                    Color(0xFFB6C7A9), Color(0xFF577C72), Color(0xFF1B4657)),
                startY = groundY, endY = h))
            if (!failedLanding && landingProgress > .73f) {
                val glow = ((landingProgress - .73f) / .27f).coerceIn(0f, 1f)
                drawOval(Color(0x69F6E6CC).copy(alpha = .22f * glow),
                    topLeft = Offset(w * .34f, groundY - 4f * u),
                    size = androidx.compose.ui.geometry.Size(w * .32f, 13f * u))
            }
        }

        val total = seats.size.coerceAtLeast(1)
        val scale = minOf(w / (total * 108f), h / 430f).coerceIn(.30f, 1.65f)
        val labelPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = (13.sp.toPx()).coerceAtMost(w / total / 5f)
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(3f, 0f, 1f, android.graphics.Color.BLACK)
        }
        val palettes = listOf(Color(0xFFFFDF9D), Color(0xFFABD8D5),
            Color(0xFFFFB9A8), Color(0xFFC7BCE9))
        seats.forEachIndexed { index, seat ->
            val exit = seat.exit
            val openAt = seat.deployedAtSeconds ?: exit?.let { (kotlin.math.ln(it) / .12).toFloat() }
            val opening = if (openAt == null || time < openAt) 0f
                else (.12f + (time - openAt) / .65f).coerceIn(.12f, 1f)
            val jump = if (time >= 1.75f) 1f else
                ((time + .10f - index * .035f) / .85f).coerceIn(.08f, 1f)
            val cx = w * ((index + .5f) / total)
            val drift = kotlin.math.sin(time * 2.2f + index) * 5f * scale
            val initialY = h * (.38f + .13f * jump) +
                (if (index % 2 == 0) -18f else 20f) * scale + drift
            val isOwner = seat.id == "user"
            val isDescendingToGround = isOwner && landingProgress > 0f
            val eased = landingEase.coerceIn(0f, 1f)
            val targetY = groundY - (if (failedLanding) 7f else 31f) * scale
            val cy = if (isDescendingToGround)
                initialY * (1f - eased) + targetY * eased else initialY
            val actualOpening = if (isDescendingToGround && !failedLanding)
                maxOf(opening, (landingProgress / .23f).coerceIn(0f, 1f))
                else opening
            if (isOwner && isDescendingToGround && failedLanding &&
                landingProgress >= .91f) {
                // No gore; a collapsing silhouette and radiating impact only.
                val impact = ((landingProgress - .91f) / .09f).coerceIn(0f, 1f)
                drawOval(Color(0xCE1A3544), topLeft = Offset(cx - 24f * scale,
                    groundY - 9f * scale),
                    size = androidx.compose.ui.geometry.Size(49f * scale, 12f * scale))
                drawCircle(Color(0xD5FFE3BF).copy(alpha = (1f - impact) * .8f),
                    radius = (15f + 63f * impact) * scale,
                    center = Offset(cx, groundY))
                for (ray in 0..11) {
                    val angle = ray * 6.283185f / 12f
                    drawLine(Color(0xC7E3B7A4).copy(alpha = (1f - impact) * .8f),
                        Offset(cx + kotlin.math.cos(angle) * 9f * scale,
                            groundY + kotlin.math.sin(angle) * 7f * scale),
                        Offset(cx + kotlin.math.cos(angle) * (22f + 72f * impact) * scale,
                            groundY + kotlin.math.sin(angle) * (12f + 40f * impact) * scale),
                        strokeWidth = 1.8f * scale)
                }
                return@forEachIndexed
            }
            val helmetY = cy + (1f - actualOpening) * 8f * scale -
                15f * actualOpening * scale
            val torsoY = cy + 2f * scale
            val accent = palettes[index % palettes.size]
            if (actualOpening > 0f) {
                val collapse = if (isDescendingToGround && !failedLanding &&
                    landingProgress > .88f) (1f - (landingProgress - .88f) / .12f)
                    .coerceIn(0f, 1f) else 1f
                val canopyY = cy - (38f + 20f * actualOpening) * scale
                val half = (8f + 24f * actualOpening * collapse) * scale
                val canopy = Path().apply {
                    moveTo(cx - half, canopyY + 14f * scale)
                    cubicTo(cx - half * .84f, canopyY - 34f * actualOpening * collapse * scale,
                        cx + half * .84f, canopyY - 34f * actualOpening * collapse * scale,
                        cx + half, canopyY + 14f * scale)
                    quadraticBezierTo(cx, canopyY + 5f * scale, cx - half, canopyY + 14f * scale)
                    close()
                }
                drawPath(canopy, Brush.horizontalGradient(listOf(
                    accent.copy(alpha = .90f), Color(0xFFFFF3D8), accent.copy(alpha = .88f))))
                for (line in -2..2) {
                    drawLine(Color.White.copy(alpha = .82f),
                        Offset(cx + line * half / 2.5f, canopyY + 12f * scale),
                        Offset(cx + line * 2f * scale, cy + 4f * scale),
                        strokeWidth = 1.15f * scale)
                }
            }
            // Solid colored jumpsuit reads even at phone-size four-player scale.
            drawLine(Color(0xFF102D40), Offset(cx, torsoY - 9f * scale),
                Offset(cx, torsoY + 14f * scale), strokeWidth = 10f * scale,
                cap = StrokeCap.Round)
            drawLine(accent, Offset(cx - 2f * scale, torsoY - 4f * scale),
                Offset(cx + 2f * scale, torsoY + 8f * scale),
                strokeWidth = 4.5f * scale, cap = StrokeCap.Round)
            val arms = if (actualOpening > 0f) 8f else 15f
            drawLine(Color(0xFF17384B), Offset(cx, torsoY - 6f * scale),
                Offset(cx - arms * scale, torsoY + (if (actualOpening > 0f) -6f else -17f) * scale),
                strokeWidth = 5.2f * scale, cap = StrokeCap.Round)
            drawLine(Color(0xFF17384B), Offset(cx, torsoY - 6f * scale),
                Offset(cx + arms * scale, torsoY + (if (actualOpening > 0f) -6f else -17f) * scale),
                strokeWidth = 5.2f * scale, cap = StrokeCap.Round)
            drawLine(Color(0xFF132B3C), Offset(cx - 2f * scale, torsoY + 11f * scale),
                Offset(cx - 9f * scale, torsoY + (if (actualOpening > 0f) 29f else -3f) * scale),
                strokeWidth = 5f * scale, cap = StrokeCap.Round)
            drawLine(Color(0xFF132B3C), Offset(cx + 2f * scale, torsoY + 11f * scale),
                Offset(cx + 9f * scale, torsoY + (if (actualOpening > 0f) 29f else -3f) * scale),
                strokeWidth = 5f * scale, cap = StrokeCap.Round)
            drawCircle(Color(0xFFFAD9A9), radius = 6.5f * scale,
                center = Offset(cx, helmetY))
            drawOval(Color(0xFF1A3C51), topLeft = Offset(cx - 6.5f * scale,
                helmetY - 5f * scale),
                size = androidx.compose.ui.geometry.Size(13f * scale, 5f * scale))
            val label = if (isOwner) "你" else seat.name.take(7)
            val labelY = (cy + 46f * scale).coerceAtMost(h - labelPaint.textSize - 5f)
            drawContext.canvas.nativeCanvas.drawText(label, cx, labelY, labelPaint)
            if (actualOpening > 0f && exit != null) {
                labelPaint.textSize *= .82f
                drawContext.canvas.nativeCanvas.drawText("开伞 · ${SkyfallRules.distanceAt(exit)}m",
                    cx, labelY + labelPaint.textSize + 3f, labelPaint)
                labelPaint.textSize /= .82f
            }
        }
    }
}
