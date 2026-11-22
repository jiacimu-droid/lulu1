package com.jiacimu.lulu.games
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
internal fun SkyfallGameScreen(store: LuluGameStore, soundEnabled: Boolean = true) {
    val context = LocalContext.current
    val book = remember(context) { SkyfallLedger(context) }
    val game by store.state.collectAsState()
    val allRoles by MigratedDomainStores.characters.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(book.snapshot()) }
    var bet by remember { mutableStateOf(500L) }
    var altitudeX by remember { mutableDoubleStateOf(1.0) }
    var seconds by remember { mutableFloatStateOf(0f) }
    var thinking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf<SkyfallHistory?>(null) }
    val audio = remember { SkyfallSoundEngine() }
    DisposableEffect(audio) { onDispose { audio.release() } }
    val actor = saved.wallets.firstOrNull { it.id == "user" }
        ?: SkyfallWallet("user", "你", 0L, "", -1L)
    fun refresh() { saved = book.snapshot() }
    val playing = saved.round
    val awaiting = playing?.endingSince?.let { it > 0L } == true
    val impactPending = playing != null && awaiting && playing.userJump == null &&
        SkyfallRules.multiplierAt(
            (System.currentTimeMillis() - playing.openedAt).coerceAtLeast(0) / 1000.0
        ) >= playing.crash
    val mine = finished?.results?.firstOrNull { it.id == "user" }
    val crashed = impactPending || (finished != null && mine?.payout == 0L)
    val impactProgress by animateFloatAsState(
        targetValue = if (crashed) 1f else 0f,
        animationSpec = tween(durationMillis = 560), label = "skyfall-impact")
    val opened = playing?.userJump != null || ((mine?.payout ?: 0L) > 0L)
    SideEffect { audio.update(soundEnabled, playing != null, opened, crashed, altitudeX) }

    LaunchedEffect(playing?.id, playing?.endingSince, playing?.userJump) {
        val round = playing ?: return@LaunchedEffect
        if (round.endingSince > 0L) {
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
                val elapsed = (System.currentTimeMillis() - round.openedAt).coerceAtLeast(0) / 1000.0
                val x = SkyfallRules.multiplierAt(elapsed)
                altitudeX = x.coerceAtMost(round.crash)
                seconds = elapsed.toFloat()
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

    Box(Modifier.fillMaxSize().background(Color(0xFF081826))) {
        SkyfallScene(
            multiplier = when {
                playing != null -> altitudeX
                finished != null -> finished!!.crash
                else -> 1.0
            },
            time = seconds, parachuteOpen = opened, crashed = crashed,
            impactProgress = impactProgress,
            modifier = Modifier.fillMaxSize(),
        )
        Box(Modifier.fillMaxWidth().fillMaxHeight(.34f).align(Alignment.TopCenter)
            .background(Brush.verticalGradient(listOf(Color(0xBE071525), Color.Transparent))))
        Box(Modifier.fillMaxWidth().fillMaxHeight(.58f).align(Alignment.BottomCenter)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF0081524)))))

        Column(Modifier.align(Alignment.TopStart).fillMaxWidth()
            .padding(start = 23.dp, end = 23.dp, top = 64.dp)) {
            Text(when {
                crashed -> "IMPACT  /  撞击地面"
                opened -> "PARACHUTE  /  已开伞"
                playing != null -> "FREEFALL  /  极速下坠"
                else -> "SKYFALL  /  准备起跳"
            }, color = if (crashed) Color(0xFFFFBEAA) else Color(0xFFE2F5F6),
                fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.7.sp)
            Spacer(Modifier.height(4.dp))
            Text(xText(when {
                playing?.userJump != null -> playing.userJump
                playing != null -> altitudeX
                finished != null -> mine?.jump ?: finished!!.crash
                else -> 1.0
            }), color = Color.White, fontSize = 53.sp,
                fontWeight = FontWeight.Black, lineHeight = 58.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("↓  " + scoreText(SkyfallRules.distanceAt(
                    if (playing != null) altitudeX else finished?.crash ?: 1.0
                ).toLong()) + " m", color = Color.White, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)
                if (playing != null && playing.userJump == null && !awaiting) {
                    val stake = playing.bets.firstOrNull { it.id == "user" }?.stake ?: 0L
                    Text("可拿回 " + scoreText((stake * altitudeX).toLong()),
                        color = Color(0xFFFFE7B2), fontSize = 13.sp)
                }
            }
        }

        if (crashed) {
            Column(Modifier.align(Alignment.Center).padding(bottom = 25.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("坠  毁", color = Color(0xFFFFD0B9), fontSize = 43.sp,
                    fontWeight = FontWeight.Black, letterSpacing = 6.sp)
                Text("GROUND IMPACT", color = Color.White.copy(alpha = .85f),
                    fontSize = 12.sp, letterSpacing = 3.sp)
            }
        } else if (opened && playing != null) {
            Text("成功开伞 · 等待同伴", color = Color(0xFFD7FCEF),
                modifier = Modifier.align(Alignment.Center).padding(top = 150.dp))
        }

        Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)
            .padding(horizontal = 21.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (error.isNotBlank()) Text(error, color = Color(0xFFFFD0C4), fontSize = 12.sp)
            when {
                playing != null -> {
                    if (playing.bets.size > 1) {
                        Text(playing.bets.filter { it.id != "user" }.joinToString("  ·  ") {
                            it.name + if ((it.target ?: Double.MAX_VALUE) <= altitudeX)
                                " 已开伞" else " 下坠中"
                        }, color = Color.White.copy(alpha = .8f), fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            runCatching { book.requestEnd(playing.id, altitudeX) }
                                .onSuccess { refresh() }.onFailure {
                                    error = it.message ?: "开伞失败"
                                }
                        },
                        enabled = !awaiting && playing.userJump == null &&
                            altitudeX >= SkyfallRules.MIN_JUMP,
                        modifier = Modifier.fillMaxWidth().height(65.dp),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFE6AC), contentColor = night,
                            disabledContainerColor = Color(0x99516A78),
                            disabledContentColor = Color.White,
                        ),
                    ) {
                        Text(when {
                            awaiting && playing.userJump == null -> "正在确认撞击…"
                            awaiting -> "正在确认结算…"
                            playing.userJump != null -> "已开伞 · 等待结算"
                            altitudeX < SkyfallRules.MIN_JUMP -> "自由落体加速中…"
                            else -> "立即开伞   " + xText(altitudeX)
                        }, fontSize = 18.sp, fontWeight = FontWeight.Black)
                    }
                    Text(if (playing.userJump == null)
                        "不按开伞就会继续下坠，直到撞上未知危险点。"
                        else "你按下时的倍率已锁定，同伴继续自己的跳伞。",
                        color = Color.White.copy(alpha = .8f), fontSize = 12.sp,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
                finished != null -> {
                    Text(if (mine?.payout == 0L)
                        "坠毁  −" + scoreText(mine.stake) + " 游戏币"
                        else "安全开伞  +" + scoreText((mine?.payout ?: 0L) - (mine?.stake ?: 0L)),
                        color = if (mine?.payout == 0L) Color(0xFFFFCDB6)
                            else Color(0xFFBCFFE2), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("危险点 " + xText(finished!!.crash) + "  ·  " +
                        scoreText(SkyfallRules.distanceAt(finished!!.crash).toLong()) + " m",
                        color = Color.White.copy(alpha = .82f), fontSize = 13.sp)
                    finished!!.results.filter { it.id != "user" }.forEach { seat ->
                        Text(seat.name + " · " + if (seat.payout == 0L) "坠毁"
                            else "拿回 " + scoreText(seat.payout),
                            color = Color.White.copy(alpha = .76f), fontSize = 12.sp)
                    }
                    Button(
                        onClick = { finished = null; error = "" },
                        modifier = Modifier.fillMaxWidth().height(58.dp),
                        shape = RoundedCornerShape(17.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White, contentColor = night),
                    ) { Text("再来一跳", fontWeight = FontWeight.Bold, fontSize = 17.sp) }
                }
                else -> {
                    Text("地面在哪里？谁也不知道。", color = Color.White,
                        fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("当前游戏币 " + scoreText(actor.coins), color = Color(0xFFE0F0F2),
                        fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        OutlinedButton(
                            onClick = {
                                runCatching { book.claim("user", "你", daily = true) }
                                    .onSuccess { refresh() }.onFailure {
                                        error = it.message.orEmpty()
                                    }
                            },
                            enabled = actor.lastDaily < LocalDate.now(ZoneId.systemDefault()).toString(),
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, Color(0x77FFFFFF)),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) { Text("每日 +10,000", color = Color.White, fontSize = 12.sp) }
                        OutlinedButton(
                            onClick = {
                                runCatching { book.claim("user", "你", daily = false) }
                                    .onSuccess { refresh() }.onFailure {
                                        error = it.message.orEmpty()
                                    }
                            },
                            enabled = actor.lastHour < SkyfallRules.currentHourSlot(),
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, Color(0x77FFFFFF)),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) { Text("整点 +2,000", color = Color.White, fontSize = 12.sp) }
                    }
                    Text("投入游戏币", color = Color.White.copy(alpha = .85f), fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        listOf(100L, 500L, 1_000L, 3_000L, 10_000L).forEach { amount ->
                            Surface(
                                onClick = { bet = amount }, enabled = !thinking,
                                modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp),
                                color = if (bet == amount) Color(0xFFFFE6AC)
                                    else Color(0x99384D5F),
                            ) {
                                Text(if (amount >= 1_000) (amount / 1_000).toString() + "k"
                                    else amount.toString(),
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                    color = if (bet == amount) night else Color.White,
                                    textAlign = TextAlign.Center, fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp)
                            }
                        }
                    }
                    Button(
                        enabled = !thinking && SkyfallRules.validStake(bet, actor.coins),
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
                                    for (id in game.selectedCharacterIds
                                        .filter { it in allRoles.keys }.distinct().take(3)) {
                                        val name = allRoles[id]?.displayName ?: continue
                                        val actorId = "role:$id"
                                        book.claim(actorId, name, daily = true)
                                        val wallet = book.snapshot().wallets.first { it.id == actorId }.coins
                                        val decision = skyfallRoleDecision(
                                            id, name, wallet, bet, book.snapshot().history
                                        ).getOrThrow()
                                        if (decision != null) participants += decision
                                    }
                                    book.begin(participants)
                                    altitudeX = 1.0
                                    seconds = 0f
                                    refresh()
                                } catch (ex: Exception) {
                                    error = ex.message ?: "本局未开始，游戏币未扣除"
                                } finally { thinking = false }
                            }
                        },
                    ) { Text(if (thinking) "同伴正在决定下注…" else
                        "投入 " + scoreText(bet) + "  ·  开始跳伞",
                        fontSize = 17.sp, fontWeight = FontWeight.Black) }
                    Text("纯虚拟游戏币  ·  最低开伞倍率 1.05×",
                        color = Color.White.copy(alpha = .75f), fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** No visible ground until collision; layered clouds and converging speed streaks
 * use the actual elapsed round time, not a fake loop with a fixed visual endpoint.
 */
@Composable
private fun SkyfallScene(multiplier: Double, time: Float, parachuteOpen: Boolean,
    crashed: Boolean, impactProgress: Float, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val u = minOf(w / 390f, h / 760f)
        val speed = if (parachuteOpen) .18f
            else (1f + kotlin.math.ln(multiplier).toFloat() * .50f)
        val t = time * speed
        drawRect(Brush.verticalGradient(listOf(
            Color(0xFF071625), Color(0xFF1C546D),
            Color(0xFF408CA5), Color(0xFFB1D9D7),
        )))
        val sunlight = Offset(w * .78f, h * .23f)
        drawCircle(Brush.radialGradient(
            listOf(Color(0x92FAECD8), Color(0x38C5EBF2), Color.Transparent),
            center = sunlight, radius = w * .65f),
            radius = w * .65f, center = sunlight)
        // Three parallax depth planes, never a stationary striped rectangle.
        for (layer in 0..2) {
            val scroll = t * (29f + layer * 85f) * u
            for (i in 0..5) {
                val cy = ((i * h / 2.2f + scroll + layer * 104f * u) %
                    (h + 430f * u)) - 185f * u
                val cx = w * (.09f + ((i * 47f + layer * 31f) % 81f) / 100f)
                val rx = (105f + layer * 35f + i % 3 * 23f) * u
                val tint = when (layer) {
                    0 -> Color(0x1A99C9D3)
                    1 -> Color(0x45DEEFF0)
                    else -> Color(0x79E9F4F2)
                }
                drawOval(brush = Brush.radialGradient(
                    listOf(tint, tint.copy(alpha = tint.alpha * .4f), Color.Transparent),
                    center = Offset(cx, cy), radius = rx * 1.6f),
                    topLeft = Offset(cx - rx * 1.4f, cy - rx * .45f),
                    size = androidx.compose.ui.geometry.Size(rx * 2.8f, rx * .9f))
            }
        }
        if (!parachuteOpen && !crashed) {
            for (i in 0..56) {
                val x = w * (((i * 41 + 13) % 101) / 101f)
                val y = ((i * 97f + t * (230f + i % 6 * 90f) * u) % (h + 180f * u))
                val len = (18f + i % 6 * 12f) * u * speed.coerceAtMost(3f)
                drawLine(Color.White.copy(alpha = .10f + i % 4 * .055f),
                    Offset(x, y - len), Offset(x + (x - w / 2f) * .06f, y + len),
                    strokeWidth = (1f + i % 3) * u, cap = StrokeCap.Round)
            }
        }
        val cx = w * .5f + kotlin.math.sin(time * 2f) * 7f * u
        val cy = h * .46f
        if (crashed) {
            // Reveal rock and shockwave only AFTER collision with the hidden threshold.
            val ground = h * (1f - .35f * impactProgress)
            val cliff = Path().apply {
                moveTo(0f, ground + 24f * u)
                lineTo(w * .2f, ground - 33f * u)
                lineTo(w * .43f, ground + 10f * u)
                lineTo(w * .66f, ground - 18f * u)
                lineTo(w, ground + 26f * u)
                lineTo(w, h); lineTo(0f, h); close()
            }
            drawPath(cliff, Brush.verticalGradient(
                listOf(Color(0xFFC08368), Color(0xFF5E4450), Color(0xFF1C2836)),
                startY = ground, endY = h))
            drawCircle(Color(0x79FCE5C3), (46f + impactProgress * 70f) * u,
                Offset(cx, ground + 6f * u))
            for (i in 0..23) {
                val angle = i * 6.283185f / 24f
                drawLine(Color(0xC8F8C5AE),
                    Offset(cx + kotlin.math.cos(angle) * 21f * u,
                        ground + kotlin.math.sin(angle) * 13f * u),
                    Offset(cx + kotlin.math.cos(angle) * 110f * u,
                        ground + kotlin.math.sin(angle) * 75f * u),
                    strokeWidth = 2f * u)
            }
            drawOval(Color(0xFF203344), Offset(cx - 26f * u, ground - 4f * u),
                size = androidx.compose.ui.geometry.Size(52f * u, 18f * u))
            drawCircle(Color(0xFF203344), 14f * u, Offset(cx + 22f * u, ground - 4f * u))
            drawRect(Color.White.copy(alpha = (1f - impactProgress) * .26f))
            return@Canvas
        }
        if (parachuteOpen) {
            val top = cy - 175f * u
            val canopy = Path().apply {
                moveTo(cx - 116f * u, top + 50f * u)
                cubicTo(cx - 96f * u, top - 67f * u, cx + 96f * u,
                    top - 67f * u, cx + 116f * u, top + 50f * u)
                quadraticBezierTo(cx, top + 19f * u, cx - 116f * u, top + 50f * u)
                close()
            }
            drawPath(canopy, Brush.horizontalGradient(listOf(
                Color(0xFF9DD7DA), Color(0xFFFFEBBD), Color(0xFF80C2CB))))
            for (k in -2..2) {
                drawLine(Color(0xDBFFFFFF),
                    Offset(cx + k * 48f * u, top + 32f * u),
                    Offset(cx + k * 3f * u, cy + 8f * u), 1.5f * u)
            }
        } else {
            for (i in -2..2) {
                drawLine(Color(0x66D5EFF4),
                    Offset(cx + i * 11f * u, cy - 41f * u),
                    Offset(cx + i * 39f * u, cy - 167f * u), 2f * u)
            }
        }
        // Original, readable wingsuit silhouette (not a stick figure).
        val top = cy - 23f * u
        val spread = if (parachuteOpen) 27f else 80f
        val figure = Path().apply {
            moveTo(cx - 17f * u, top)
            lineTo(cx - spread * u, top + (if (parachuteOpen) 39f else 1f) * u)
            lineTo(cx - (spread - 8f) * u, top + 23f * u)
            lineTo(cx - 19f * u, top + 30f * u)
            lineTo(cx - 18f * u, top + 88f * u)
            lineTo(cx - 6f * u, top + 92f * u)
            lineTo(cx, top + 54f * u)
            lineTo(cx + 6f * u, top + 92f * u)
            lineTo(cx + 18f * u, top + 88f * u)
            lineTo(cx + 19f * u, top + 30f * u)
            lineTo(cx + (spread - 8f) * u, top + 23f * u)
            lineTo(cx + spread * u, top + (if (parachuteOpen) 39f else 1f) * u)
            lineTo(cx + 17f * u, top)
            close()
        }
        drawPath(figure, Color(0xFF0F2639))
        drawLine(Color(0xFFFFD699), Offset(cx - 17f * u, top + 20f * u),
            Offset(cx + 17f * u, top + 20f * u), 4f * u)
        drawCircle(Color(0xFFFAD3A6), 15f * u, Offset(cx, top - 18f * u))
        drawOval(Color(0xFF1B4356), Offset(cx - 12f * u, top - 23f * u),
            size = androidx.compose.ui.geometry.Size(24f * u, 10f * u))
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
