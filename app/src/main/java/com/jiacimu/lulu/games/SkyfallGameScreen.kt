package com.jiacimu.lulu.games

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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

/** Role makes its own complete decision before this round, without its hidden crash result. */
private suspend fun skyfallRoleDecision(
    id: String, name: String, wallet: Long, ownerStake: Long, history: List<SkyfallHistory>,
): Result<SkyfallBet?> {
    if (wallet < 100L) return Result.success(null)
    val facts = buildString {
        appendLine("【极限跳伞·真实对局】你是$name，自己的虚拟游戏币余额$wallet。主人这次下注$ownerStake。")
        appendLine("本游戏没有真实金钱与兑换。你的投入、是否加入、开伞目标必须由你自己决定。")
        appendLine("本局隐秘危险线完全未知、不会提前告诉任何玩家，最低1.00×直接坠毁；距离从100米起不断增加，没有可见地面与终点，倍率也会持续增长。")
        appendLine("开伞成功拿回投入乘倍率；到达或超过危险线血本无归。存活至倍率m概率约0.95/m。")
        appendLine("此前公开的几局危险线（无法推断未来）：")
        history.take(5).forEach { appendLine(xText(it.crash)) }
    }
    val instruction = "请根据你本人的人格、关系、竞技心态和风险喜好选择。只能返回JSON：" +
        "{\"action\":\"play\",\"stake\":500,\"exit\":2.5,\"say\":\"这把试试。\"}" +
        "或{\"action\":\"skip\",\"say\":\"我先观战。\"}。" +
        "这些数字只是格式例子，不能机械照抄。play的stake必须是100至" +
        minOf(10_000L, wallet) + "的整数；exit是1.05至" + SkyfallRules.MAX_MULTIPLIER.toLong() + "的数字（仅技术计算限制，玩家看不到终点）。不要预言隐藏线或假装已经玩完。"
    return LuluAiServices.gateway.generate(
        characterId = id, facts = facts, instruction = instruction,
        source = "游戏·极限跳伞本人策略", title = "跳伞下注与开伞目标",
        capturePrivateMoment = true, maxTokens = 6_144,
        usage = ModelUsage.Game, contextMode = CompanionContextMode.Full,
    ).mapCatching { reply ->
        val json = JSONObject(reply.text.trim().removePrefix("```json")
            .removePrefix("```").removeSuffix("```").trim())
        when (json.optString("action")) {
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
    }
}

@Composable
internal fun SkyfallGameScreen(store: LuluGameStore) {
    val context = LocalContext.current
    val book = remember(context) { SkyfallLedger(context) }
    val game by store.state.collectAsState()
    val allRoles by MigratedDomainStores.characters.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(book.snapshot()) }
    var bet by remember { mutableStateOf(500L) }
    var altitudeX by remember { mutableDoubleStateOf(1.0) }
    var thinking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf<SkyfallHistory?>(null) }
    val actor = saved.wallets.firstOrNull { it.id == "user" }
        ?: SkyfallWallet("user", "你", 0L, "", -1L)
    fun refresh() { saved = book.snapshot() }
    val playing = saved.round
    val awaiting = playing?.endingSince?.let { it > 0 } == true

    LaunchedEffect(playing?.id, playing?.endingSince, playing?.userJump) {
        val round = playing ?: return@LaunchedEffect
        if (round.endingSince > 0) {
            delay(max(0L, 1_700L - (System.currentTimeMillis() - round.endingSince)))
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
                val x = SkyfallRules.multiplierAt(
                    (System.currentTimeMillis() - round.openedAt).coerceAtLeast(0) / 1000.0)
                altitudeX = x.coerceAtMost(round.crash)
                val peersFinished = round.userJump != null && round.bets.filterNot { it.id == "user" }
                    .all { (it.target ?: SkyfallRules.MAX_MULTIPLIER) <= x }
                if (x >= round.crash || x >= SkyfallRules.MAX_MULTIPLIER || peersFinished) {
                    // Extremely rare engineering limit only; gameplay shows no bottom/visible finish.
                    val capJump = if (round.crash > SkyfallRules.MAX_MULTIPLIER) SkyfallRules.MAX_MULTIPLIER else null
                    runCatching { book.requestEnd(round.id, capJump) }
                        .onSuccess { refresh() }
                        .onFailure { error = it.message ?: "无法保存坠毁状态" }
                    break
                }
                delay(85)
            }
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().background(Color(0xFFF6F8F8)),
        contentPadding = PaddingValues(15.dp), verticalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("S K Y F A L L", color = sea, fontSize = 11.sp, letterSpacing = 1.sp)
                    Text("极限跳伞", color = night, fontWeight = FontWeight.Black, fontSize = 28.sp)
                }
                Text("纯虚拟游戏币", color = textSoft, fontSize = 11.sp)
            }
        }
        item {
            Surface(color = night, shape = RoundedCornerShape(23.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (awaiting) "正在确认降落…" else if (playing != null) "自由落体中"
                                else "等待起跳", color = Color(0xFFB1E8D8), fontSize = 12.sp)
                            Text(xText(if (playing == null) 1.0 else altitudeX),
                                color = Color.White, fontWeight = FontWeight.Black, fontSize = 40.sp)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("已下坠", color = Color(0xFFB8C8D5), fontSize = 11.sp)
                            Text(SkyfallRules.distanceAt(if (playing == null) 1.0 else altitudeX).toString() + " m",
                                color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    SkyfallScene(
                        multiplier = if (playing == null) 1.0 else altitudeX,
                        revealedCrash = if (playing == null) finished?.crash else null,
                        parachuteOpen = playing?.userJump != null,
                        modifier = Modifier.fillMaxWidth().height(175.dp),
                    )
                    if (playing != null) {
                        val myStake = playing.bets.firstOrNull { it.id == "user" }?.stake ?: 0L
                        val visibleX = playing.userJump ?: altitudeX
                        Text(
                            "若安全开伞 · 拿回 " + scoreText((myStake * visibleX).toLong()) + " 枚",
                            color = Color(0xFFEDE3B4), fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                        )
                    }
                    Text(if (awaiting) "本局落地判定中…" else if (playing?.userJump != null)
                        "你已开伞 · 同伴继续下坠，等待统一结算"
                        else if (playing != null) "从100米开始持续下坠 · 没有可见地面"
                        else if (finished != null) "上局危险点 " + SkyfallRules.distanceAt(finished!!.crash) + " 米 · " + xText(finished!!.crash)
                        else "越往下越值钱 · 危险点未知 · 没有稳赚高度",
                        color = Color(0xFFB8C8D5), fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            }
        }
        item {
            Surface(color = Color.White, shape = RoundedCornerShape(19.dp),
                border = BorderStroke(1.dp, Color(0xFFE5EAED))) {
                Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("当前游戏币", fontSize = 12.sp, color = textSoft)
                            Text(scoreText(actor.coins), color = night, fontSize = 25.sp,
                                fontWeight = FontWeight.Black)
                        }
                        TextButton(
                            onClick = {
                                runCatching { book.claim("user", "你", daily = true) }
                                    .onSuccess { refresh() }.onFailure { error = it.message.orEmpty() }
                            },
                            enabled = actor.lastDaily < LocalDate.now(ZoneId.systemDefault()).toString(),
                        ) { Text("每日 +10,000") }
                    }
                    OutlinedButton(
                        onClick = {
                            runCatching { book.claim("user", "你", daily = false) }
                                .onSuccess { refresh() }.onFailure { error = it.message.orEmpty() }
                        },
                        enabled = actor.lastHour < SkyfallRules.currentHourSlot(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("领取本整点 +2,000") }
                    Text("投入游戏币", color = night, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(100L, 500L, 1_000L, 3_000L, 10_000L).forEach { amount ->
                            Surface(onClick = { bet = amount },
                                enabled = playing == null && !thinking,
                                modifier = Modifier.weight(1f),
                                color = if (bet == amount) night else Color(0xFFF1F4F5),
                                shape = RoundedCornerShape(11.dp)) {
                                Text(if (amount >= 1_000) (amount / 1_000).toString() + "k"
                                    else amount.toString(),
                                    Modifier.padding(vertical = 10.dp), textAlign = TextAlign.Center,
                                    color = if (bet == amount) Color.White else night,
                                    fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                    if (playing != null) {
                        Button(
                            onClick = {
                                runCatching { book.requestEnd(playing.id, altitudeX) }
                                    .onSuccess { refresh() }.onFailure { error = it.message.orEmpty() }
                            },
                            enabled = !awaiting && playing.userJump == null && altitudeX >= SkyfallRules.MIN_JUMP,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = sea),
                        ) { Text(if (awaiting) "正在判定…" else if (playing.userJump != null)
                            "你已开伞 · 等待同伴降落" else "立即开伞 · " + xText(altitudeX),
                            fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    } else {
                        Button(
                            enabled = !thinking && SkyfallRules.validStake(bet, actor.coins),
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = night),
                            onClick = {
                                scope.launch {
                                    thinking = true
                                    finished = null
                                    error = ""
                                    try {
                                        val participants = mutableListOf(SkyfallBet("user", "你", bet))
                                        for (id in game.selectedCharacterIds.filter { it in allRoles.keys }.distinct().take(3)) {
                                            val name = allRoles[id]?.displayName ?: continue
                                            val actorId = "role:$id"
                                            book.claim(actorId, name, daily = true)
                                            val wallet = book.snapshot().wallets.first { it.id == actorId }.coins
                                            val decision = skyfallRoleDecision(id, name, wallet, bet,
                                                book.snapshot().history).getOrThrow()
                                            if (decision != null) participants += decision
                                        }
                                        book.begin(participants)
                                        altitudeX = 1.0
                                        refresh()
                                    } catch (ex: Exception) {
                                        error = ex.message ?: "角色下注失败，本局尚未扣币"
                                    } finally { thinking = false }
                                }
                            },
                        ) { Text(if (thinking) "角色正在决定下注和开伞目标…"
                            else "投入 " + scoreText(bet) + " · 开始跳伞",
                            fontWeight = FontWeight.Bold, fontSize = 15.sp) }
                    }
                    Text("开伞后延迟揭晓；危险点本局开始前已固定。最低开伞1.05×。",
                        color = textSoft, fontSize = 11.sp)
                }
            }
        }
        if (playing != null) {
            item {
                Text("本局同伴", color = night, fontWeight = FontWeight.Bold)
                playing.bets.filter { it.id != "user" }.forEach { seat ->
                    Text(seat.name + " 投入" + scoreText(seat.stake) +
                        " · 计划" + xText(seat.target ?: 1.0) + "开伞",
                        color = textSoft, fontSize = 12.sp)
                }
            }
        }
        if (finished != null && playing == null) {
            item {
                Surface(color = Color(0xFFEDF5F0), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.fillMaxWidth().padding(15.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("降落结果 · 危险点 " + SkyfallRules.distanceAt(finished!!.crash) + " 米 · " + xText(finished!!.crash),
                            color = night, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        finished!!.results.forEach { seat ->
                            Row(Modifier.fillMaxWidth()) {
                                Text(seat.name + " · 投入" + scoreText(seat.stake),
                                    modifier = Modifier.weight(1f), color = night)
                                Text(if (seat.payout == 0L) "坠毁 -" + scoreText(seat.stake)
                                    else "净赢 +" + scoreText(seat.payout - seat.stake),
                                    color = if (seat.payout == 0L) Color(0xFFA34B4B) else sea,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
        item {
            Text("本机世界 · 当前资产排行", color = night, fontWeight = FontWeight.Bold)
            Text("包含同一设备的玩家、角色、居民。跨设备全网榜仍需服务器。",
                color = textSoft, fontSize = 11.sp)
        }
        items(saved.wallets.take(15), key = { it.id }) { player ->
            Row(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp))
                .padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text((saved.wallets.indexOf(player) + 1).toString() + " · " + player.name,
                    color = night, modifier = Modifier.weight(1f))
                Text(scoreText(player.coins), color = sea, fontWeight = FontWeight.Bold)
            }
        }
        if (error.isNotBlank()) item {
            Text(error, color = Color(0xFFB34848), fontSize = 12.sp)
        }
    }
}

@Composable
private fun SkyfallScene(multiplier: Double, revealedCrash: Double?,
    parachuteOpen: Boolean, modifier: Modifier) {
    Canvas(modifier.background(
        Brush.verticalGradient(listOf(Color(0xFF153851), Color(0xFF367A95), Color(0xFFB6DDE0))),
        RoundedCornerShape(15.dp),
    )) {
        val unit = size.height / 175f
        // The flyer remains framed while distance guides scroll forever, with no ground.
        val traveled = SkyfallRules.distanceAt(multiplier)
        val shift = (traveled % 240) / 240f
        for (line in 0..6) {
            val guide = size.height * ((line - shift) / 5f)
            if (guide in 0f..size.height) {
                drawLine(Color.White.copy(alpha = .17f), Offset(12f * unit, guide),
                    Offset(size.width - 12f * unit, guide), strokeWidth = 1.5f * unit)
            }
        }
        val center = Offset(size.width * .55f, size.height * .51f)
        val trail = Path().apply {
            moveTo(center.x + 8f * unit, 0f)
            cubicTo(center.x + 45f * unit, size.height * .23f,
                center.x - 30f * unit, size.height * .53f, center.x, center.y)
        }
        drawPath(trail, Color.White.copy(alpha = .45f), style = Stroke(width = 2f * unit))
        if (parachuteOpen) {
            val top = center.y - 65f * unit
            val canopy = Path().apply {
                moveTo(center.x - 47f * unit, top + 25f * unit)
                quadraticBezierTo(center.x - 42f * unit, top - 13f * unit,
                    center.x, top - 15f * unit)
                quadraticBezierTo(center.x + 42f * unit, top - 13f * unit,
                    center.x + 47f * unit, top + 25f * unit)
                quadraticBezierTo(center.x, top + 7f * unit,
                    center.x - 47f * unit, top + 25f * unit)
                close()
            }
            drawPath(canopy, Color(0xFFB8E7D8))
            drawPath(canopy, Color.White.copy(alpha = .75f),
                style = Stroke(width = 1.5f * unit))
            drawLine(Color.White.copy(alpha = .85f),
                Offset(center.x - 47f * unit, top + 25f * unit),
                Offset(center.x, center.y + 7f * unit), strokeWidth = 1.5f * unit)
            drawLine(Color.White.copy(alpha = .85f),
                Offset(center.x + 47f * unit, top + 25f * unit),
                Offset(center.x, center.y + 7f * unit), strokeWidth = 1.5f * unit)
        }
        drawCircle(Color(0xFFF5CE93), 8f * unit, center)
        drawLine(night, Offset(center.x, center.y + 9f * unit),
            Offset(center.x, center.y + 27f * unit),
            strokeWidth = 5f * unit, cap = StrokeCap.Round)
        drawLine(night, Offset(center.x - 9f * unit, center.y + 18f * unit),
            Offset(center.x + 9f * unit, center.y + 18f * unit),
            strokeWidth = 4f * unit)
        revealedCrash?.let {
            // Only after settlement is the hidden crash indicator revealed.
            val crashY = size.height * .82f
            drawLine(Color(0xFFFFB6A3), Offset(0f, crashY),
                Offset(size.width, crashY), strokeWidth = 4f)
        }
    }
}

@Composable
internal fun GameAllTimeRankingsScreen(store: LuluGameStore) {
    val context = LocalContext.current
    val state by store.state.collectAsState()
    val yacht = remember(state.records) {
        YachtHighScores(context).also { high ->
            state.records.filter { it.type == LuluGameType.YachtDice }.forEach(high::ingest)
        }.ranking()
    }
    val sky = remember { SkyfallLedger(context).snapshot().wallets }
    var tab by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize().background(Color(0xFFF6F8F8)),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("荣誉榜", fontSize = 28.sp, fontWeight = FontWeight.Black, color = night)
            Text("真人、数字角色与居民共享同一设备的真实成绩", color = textSoft, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("跳伞 · 当前资产", "快艇 · 历史最高分").forEachIndexed { index, title ->
                    Surface(onClick = { tab = index }, shape = RoundedCornerShape(11.dp),
                        color = if (tab == index) night else Color.White) {
                        Text(title, Modifier.padding(11.dp),
                            color = if (tab == index) Color.White else night, fontSize = 12.sp)
                    }
                }
            }
            Text("跨设备总榜需要上线有身份认证与校验的共享服务。",
                color = textSoft, fontSize = 11.sp)
        }
        if (tab == 0) items(sky) { player ->
            RankingLine(sky.indexOf(player) + 1, player.name, scoreText(player.coins) + " 枚")
        } else items(yacht) { player ->
            RankingLine(yacht.indexOf(player) + 1, player.name, player.score.toString() + " 分")
        }
    }
}

@Composable
private fun RankingLine(rank: Int, name: String, value: String) {
    Surface(color = Color.White, shape = RoundedCornerShape(13.dp)) {
        Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(rank.toString(), Modifier.width(36.dp), color = sea, fontWeight = FontWeight.Black)
            Text(name, Modifier.weight(1f), color = night, fontWeight = FontWeight.SemiBold)
            Text(value, color = night, fontWeight = FontWeight.Bold)
        }
    }
}
