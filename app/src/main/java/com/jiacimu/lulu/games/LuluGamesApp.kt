package com.jiacimu.lulu.games

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.ModelArchiveIconButton
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private sealed interface GameRoute {
    data object Home : GameRoute

    data object RelicEscape : GameRoute
    data object StarBridge : GameRoute
    data object Roleplay : GameRoute
    data object TurtleSoup : GameRoute
    data object YachtDice : GameRoute
    data object Skyfall : GameRoute
    data object Gomoku : GameRoute
    data object MemoryMatch : GameRoute
    data object Records : GameRoute
    data class Replay(val recordId: String) : GameRoute
}

/** Save the route as a String so configuration changes cannot send players to the lobby. */
private val savedGameRoute = Saver<GameRoute, String>(
    save = { it.savedGameId() },
    restore = { it.toGameRouteOrHome() },
)

private fun GameRoute.savedGameId(): String = when (this) {
    GameRoute.Home -> "home"
    GameRoute.RelicEscape -> "relic_escape"
    GameRoute.StarBridge -> "star_bridge"
    GameRoute.Roleplay -> "roleplay"
    GameRoute.TurtleSoup -> "turtle_soup"
    GameRoute.YachtDice -> "yacht_dice"
    GameRoute.Skyfall -> "skyfall"
    GameRoute.Gomoku -> "gomoku"
    GameRoute.MemoryMatch -> "memory_match"
    GameRoute.Records -> "records"
    is GameRoute.Replay -> "replay:" + recordId
}

/** Only the explicit chat invitation seeds its own game room; browsing the hall never does. */
internal fun invitedCompanionsForGame(
    invitedGameId: String?, currentGameId: String, state: LuluGameState,
): List<String> = if (invitedGameId == currentGameId && state.playWithCharacter) {
    state.selectedCharacterIds.filter(String::isNotBlank).distinct().take(3)
} else emptyList()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuluGamesApp(
    onBack: () -> Unit,
    initialGameId: String? = null,
    returnToCaller: Boolean = false,
    onReplayCenter: (() -> Unit)? = null,
    replayLandscapeGameId: String? = null,
    fullscreenReplayId: String? = null,
    onFullscreenReplayExit: (() -> Unit)? = null,
) {
    val store = remember { LuluGames.store }
    val state by store.state.collectAsState()
    var route by rememberSaveable(initialGameId, stateSaver = savedGameRoute) {
        mutableStateOf(initialGameId.toGameRouteOrHome())
    }
    LaunchedEffect(route) {
        if (!LuluGameEdition.available(route.savedGameId())) route = GameRoute.Home
    }
    var rankingsVisible by remember(route) { mutableStateOf(false) }
    val bgmEnabled = GameAmbientSoundscape(GameSoundscape.Arcade)
    var pendingRoute by remember { mutableStateOf<GameRoute?>(null) }
    var endGameConfirmation by remember(route) { mutableStateOf(false) }
    var endGameError by remember(route) { mutableStateOf("") }
    var gomokuRunId by remember(route) { mutableStateOf(java.util.UUID.randomUUID().toString()) }
    val context = LocalContext.current
    LaunchedEffect(store) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                store.cleanRetiredGames()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "游戏迁移", title = "旧游戏存档整理失败",
                    message = error.message.orEmpty().take(180).ifBlank { "旧游戏数据保留，未影响聊天资料" })
            }
        }
    }

    fun stepBack() {
        if (route == GameRoute.Home || returnToCaller) onBack() else route = GameRoute.Home
    }

    // The game hall is portrait; only the two world-map games opt into landscape.
    // Save the player's per-game manual toggle across orientation configuration changes.
    val hostActivity = remember(context) { context.gameHostActivity() }
    val worldGame = worldGameOwnsSystemNavigation(route.savedGameId())
    val landscapeSupported = gameSupportsLandscape(route.savedGameId())
    var landscape by rememberSaveable(route.savedGameId()) { mutableStateOf(true) }
    val requestedGameOrientation = gameRequestedOrientation(
        replayLandscapeGameId ?: route.savedGameId(), selectionOpen = pendingRoute != null,
        preferLandscape = worldGame || landscape,
    )

    // One owner for the orientation request, covering game, picker and lobby routes.
    // Avoid restoring UNSPECIFIED while the physical phone is still horizontal.
    SideEffect {
        if (hostActivity?.requestedOrientation != requestedGameOrientation) {
            hostActivity?.requestedOrientation = requestedGameOrientation
        }
    }
    DisposableEffect(hostActivity) {
        onDispose {
            if (hostActivity?.isChangingConfigurations != true &&
                hostActivity?.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
                hostActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }
    }

    BackHandler { stepBack() }

    if (endGameConfirmation) {
        AlertDialog(
            onDismissRequest = { endGameConfirmation = false; endGameError = "" },
            title = { Text("确定结束本局？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text("这会真正中断本局，之后无法再继续原进度。只是返回游戏馆则不会中断。")
                    if (route == GameRoute.Skyfall) {
                        Text("跳伞已开始时，你投入本轮的游戏币将作废；未自愿离场的队友退回本轮投注。")
                    }
                    Text("已经参与本局的角色会收到「游戏中断」事实通知，不会算成获胜或通关。")
                    if (endGameError.isNotBlank()) Text(endGameError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    runCatching {
                        val receipt: GameInterruptionReceipt? = when (route) {
                            GameRoute.YachtDice -> store.interruptYachtMatch()?.let {
                                GameInterruptionReceipt("yacht_dice", it.id, it.companionIds)
                            }
                            GameRoute.TurtleSoup -> TurtleSoupRoomArchive(context).interrupt()?.let {
                                if (it.started && !it.revealed)
                                    GameInterruptionReceipt("turtle_soup", it.id, it.companions)
                                else null
                            }
                            GameRoute.Skyfall -> SkyfallLedger(context).interruptActiveSession()?.let {
                                val members = (
                                    it.round?.bets.orEmpty().mapNotNull { bet ->
                                        bet.id.removePrefix("role:").takeIf { id ->
                                            bet.id.startsWith("role:") && id.isNotBlank()
                                        }
                                    } + it.series?.seats.orEmpty().mapNotNull { seat ->
                                        seat.id.removePrefix("role:").takeIf { id ->
                                            seat.id.startsWith("role:") && id.isNotBlank()
                                        }
                                    }
                                ).distinct()
                                GameInterruptionReceipt("skyfall",
                                    it.round?.id ?: requireNotNull(it.series).id, members)
                            }
                            GameRoute.MemoryMatch -> store.interruptMemoryMatch()?.let { match ->
                                GameInterruptionReceipt("memory_match", match.id,
                                    listOfNotNull(match.opponentId))
                            }
                            GameRoute.Gomoku -> GameInterruptionReceipt("gomoku", gomokuRunId,
                                listOf(state.selectedCharacterId).filter { id ->
                                    id.isNotBlank() && id in MigratedDomainStores.characters.settings.value
                                })
                            else -> null
                        }
                        if (receipt != null) check(GameSessionInterruption.record(context, receipt)) {
                            "中断已经保存，但角色通知尚未确认写入"
                        }
                    }.onSuccess {
                        endGameConfirmation = false
                        route = GameRoute.Home
                    }.onFailure { failure ->
                        endGameError = failure.message ?: "保存中断状态失败，原对局暂未关闭"
                    }
                }) { Text("确认结束本局") }
            },
            dismissButton = {
                TextButton(onClick = { endGameConfirmation = false; endGameError = "" }) {
                    Text("继续玩")
                }
            },
        )
    }

    pendingRoute?.let { target ->
        GameParticipantPickerScreen(
            route = target,
            initiallySelected = state.selectedCharacterIds,
            onBack = { pendingRoute = null },
            onConfirm = { selected ->
                if (target == GameRoute.MemoryMatch) store.startMemoryMatch(selected.firstOrNull())
                else store.selectCharacters(selected)
                if (target == GameRoute.YachtDice) {
                    // Choosing a new roster explicitly starts a new match; incomplete
                    // matches bypass the picker above and always retain their data.
                    store.restartYachtMatch(selected)
                }
                pendingRoute = null
                route = target
            },
        )
        return
    }

    if (route == GameRoute.Roleplay) {
        Box(Modifier.fillMaxSize()) {
            FormalRoleplayCampaignScreen(
                store = store,
                onBack = { route = GameRoute.Home },
            )
            IconButton(onClick = { rankingsVisible = true },
                modifier = Modifier.align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 58.dp)) {
                Icon(Icons.Outlined.EmojiEvents, "跑团排行榜")
            }
            if (rankingsVisible) {
                GameLocalRankingsDialog(gameId = "roleplay", gameTitle = "跑团",
                    records = state.records, onDismiss = { rankingsVisible = false })
            }
        }
        return
    }

    val darkChrome = route in setOf(GameRoute.RelicEscape, GameRoute.Skyfall)
    val hallDark = route == GameRoute.Home && MaterialTheme.colorScheme.surface.luminance() < .38f
    val hallPaper = if (hallDark) Color(0xFF171717) else Color(0xFFFAFAFA)
    val chromePaper = when {
        route == GameRoute.Home -> hallPaper
        darkChrome -> Color(0xFF0B111B)
        else -> GameDesign.paper
    }
    val chromeInk = if (darkChrome || hallDark) Color.White else GameDesign.ink
    val immersivePlay = fullscreenReplayId != null ||
        route in setOf(GameRoute.StarBridge, GameRoute.RelicEscape, GameRoute.MemoryMatch, GameRoute.TurtleSoup, GameRoute.YachtDice, GameRoute.Skyfall)
    // Android ignores adjustResize on FLAG_FULLSCREEN windows. Temporarily
    // release fullscreen while a game text editor owns focus, then restore it.
    val gameTextFocused = remember(route) { mutableStateOf(false) }
    val audioChrome = remember(route) { mutableStateOf<GameChromeAudio?>(null) }
    val immersiveWorld = route == GameRoute.Skyfall ||
        worldGameOwnsSystemNavigation(route.savedGameId()) ||
        (fullscreenReplayId != null && replayLandscapeGameId == "relic_escape")

    // Full-screen is confined to active game sessions; orientation is managed above.
    DisposableEffect(hostActivity, immersivePlay, immersiveWorld, route, gameTextFocused.value) {
        val window = hostActivity?.window
        val flag = WindowManager.LayoutParams.FLAG_FULLSCREEN
        val wasFullscreen = window?.attributes?.flags?.and(flag) != 0
        val decor = window?.decorView
        val oldSystemUi = decor?.systemUiVisibility
        if (immersivePlay && !gameTextFocused.value) window?.addFlags(flag)
        else if (immersivePlay) window?.clearFlags(flag)
        // Both world-map games own the screen, including the navigation-pillar band.
        // Restore the host system UI when returning to the game hall or caller.
        if (immersiveWorld && decor != null) {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = (oldSystemUi ?: 0) or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        onDispose {
            if (immersivePlay && !wasFullscreen) window?.clearFlags(flag)
            if (immersiveWorld && decor != null && oldSystemUi != null) {
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = oldSystemUi
            }
        }
    }
    // History remains a sheet; watching a recorded world run is a separate full-screen scene.
    // Keep the hall's route/state mounted so exiting returns to the same selected record.
    if (fullscreenReplayId != null) {
        BackHandler { onFullscreenReplayExit?.invoke() }
        val recorded = state.records.firstOrNull { it.id == fullscreenReplayId }
        if (recorded != null) {
            UniversalGameReplay(recorded, onBack = { onFullscreenReplayExit?.invoke() })
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("这段回放已不存在", color = Color.White)
            }
        }
        return
    }

    LuluCssScaffold(
        cssPage = route.cssPage(),
        containerColor = chromePaper,
        topBar = {
            if (!immersivePlay) LuluCssTopAppBar(
                title = { Text(route.title(), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = ::stepBack) {
                        Icon(Icons.Outlined.ArrowBack, "返回")
                    }
                },
                actions = {
                    GameChromeAudioButtons(audioChrome.value, chromeInk)
                    if (route == GameRoute.Gomoku) {
                        TextButton(onClick = { endGameConfirmation = true }) {
                            Text("结束本局", color = GameDesign.ink)
                        }
                    }
                    if (route.savedGameId() in GameLocalRankings.supportedIds) {
                        IconButton(onClick = { rankingsVisible = true }) {
                            Icon(Icons.Outlined.EmojiEvents, "本游戏排行榜",
                                tint = if (darkChrome) Color.White else GameDesign.ink)
                        }
                    }
                    GameAmbientAudioButton(
                        enabled = bgmEnabled,
                        tint = if (darkChrome) Color.White else GameDesign.ink,
                    )
                    if (route == GameRoute.Home) {
                        IconButton(onClick = { onReplayCenter?.invoke() ?: run { route = GameRoute.Records } }) {
                            Icon(Icons.Outlined.History, "游戏记录与回放", tint = chromeInk)
                        }
                    }
                    ModelArchiveIconButton(
                        usage = ModelUsage.Game,
                        title = "游戏模型",
                        subtitle = "只切换“游戏”应用使用的模型存档；末世求生有自己的独立模型，不会跟着改变。",
                        icon = Icons.Outlined.Memory,
                        contentDescription = "选择游戏模型",
                        tint = chromeInk,
                        accent = chromeInk,
                        background = if (darkChrome) Color(0xFF111620) else GameDesign.paper,
                        ink = if (darkChrome) Color.White else GameDesign.ink,
                        muted = if (darkChrome) Color(0xFFB8C2D3) else GameDesign.muted,
                        border = if (darkChrome) Color.White.copy(alpha = .18f) else GameDesign.border,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = chromePaper,
                    titleContentColor = chromeInk,
                    navigationIconContentColor = chromeInk,
                ),
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (darkChrome) ArcadeAtmosphere(Modifier.matchParentSize())
            Box(Modifier.fillMaxSize().padding(top = if (immersivePlay && route !in setOf(GameRoute.StarBridge, GameRoute.RelicEscape, GameRoute.Skyfall)) 54.dp else 0.dp)) {
            CompositionLocalProvider(LocalGameChromeAudio provides audioChrome,
                LocalGameTextInputFocused provides { focused -> gameTextFocused.value = focused }) {
            when (val current = route) {
                GameRoute.Home -> GameHome(onOpen = { target ->
                    // A notification/chat jump is never a concession: resume the exact same
                    // player roster and scores instead of opening a new participant picker.
                    val ongoing = when (target) {
                        GameRoute.RelicEscape -> true
                        GameRoute.YachtDice -> store.yachtMatch()?.completed == false
                        GameRoute.TurtleSoup -> TurtleSoupRoomArchive(context).read()
                            ?.let { it.started && !it.revealed } == true
                        GameRoute.Skyfall -> SkyfallLedger(context).snapshot()
                            .let { it.round != null || it.series?.complete == false }
                        GameRoute.MemoryMatch -> GameSessionExitPolicy.memoryInProgress(state.memoryMatch)
                        else -> false
                    }
                    // A live round always retains its original roster.
                    // A different team requires explicit termination first.
                    if (ongoing) route = target else pendingRoute = target
                }, onResumeYacht = { matchId ->
                    if (store.resumeSuspendedYachtMatch(matchId)) route = GameRoute.YachtDice
                })
                GameRoute.RelicEscape -> {

                    val party = invitedCompanionsForGame(initialGameId, current.savedGameId(), state)
                    ArcadeAndroidScreen(store, "relic", party, onExit = ::stepBack)
                }
                GameRoute.StarBridge -> {
                    val id = state.selectedCharacterIds.firstOrNull().orEmpty()
                    if (id.isNotBlank() && id in MigratedDomainStores.characters.settings.value) {
                        key(id) { StarBridgeScreen(id, onExit = ::stepBack) }
                    } else {
                        Button(onClick = { pendingRoute = GameRoute.StarBridge }) { Text("选择同行角色") }
                    }
                }
                GameRoute.Roleplay -> Unit
                GameRoute.TurtleSoup -> TurtleSoupScreen(store)
                GameRoute.YachtDice -> YachtDiceScreen(store)
                GameRoute.Skyfall -> SkyfallGameScreen(store, soundEnabled = bgmEnabled)
                GameRoute.Gomoku -> key(gomokuRunId) {
                    GomokuScreen(store, gomokuRunId, onRestart = {
                        gomokuRunId = java.util.UUID.randomUUID().toString()
                    })
                }
                GameRoute.MemoryMatch -> ImmersiveMemoryMatchScreen(store)
                GameRoute.Records -> GameRecordsScreen(state, store, onReplay = { route = GameRoute.Replay(it) })
                is GameRoute.Replay -> GameReplayScreen(
                    record = state.records.firstOrNull { it.id == current.recordId },
                    onBack = { route = GameRoute.Records },
                )
            }
            } // Game text focus provider
            }
            if (immersivePlay && !worldGame) {
                val lightTable = route == GameRoute.TurtleSoup || route == GameRoute.MemoryMatch
                val chromeInk = if (lightTable) GameDesign.ink else Color.White
                Row(
                    modifier = Modifier.fillMaxWidth().height(54.dp)
                        .background(Brush.horizontalGradient(
                            if (lightTable) listOf(GameDesign.paper, GameDesign.card)
                            else listOf(Color(0xF00A1521), Color(0xC0182635))
                        ))
                        .padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::stepBack) {
                        Icon(Icons.Outlined.ArrowBack, "返回游戏馆", tint = chromeInk)
                    }
                    if (route in setOf(GameRoute.TurtleSoup, GameRoute.MemoryMatch, GameRoute.YachtDice)) {
                        TextButton(onClick = { endGameConfirmation = true },
                            contentPadding = PaddingValues(horizontal = 4.dp)) {
                            Text("结束本局", color = chromeInk, fontSize = 12.sp)
                        }
                    }
                    Text(route.title(), color = chromeInk, fontWeight = FontWeight.Bold,
                        fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    if (landscapeSupported) {
                        TextButton(onClick = { landscape = !landscape }) {
                            Text(if (landscape) "竖屏" else "横屏",
                                color = Color(0xFFB9EBD6), fontSize = 12.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    if (route.savedGameId() in GameLocalRankings.supportedIds) {
                        IconButton(onClick = { rankingsVisible = true }) {
                            Icon(Icons.Outlined.EmojiEvents, "本游戏排行榜", tint = chromeInk)
                        }
                    }
                    GameChromeAudioButtons(audioChrome.value, chromeInk)
                    GameAmbientAudioButton(enabled = bgmEnabled, tint = chromeInk)
                    ModelArchiveIconButton(
                        usage = ModelUsage.Game, title = "游戏模型",
                        subtitle = "仅影响游戏内的角色生成，不影响其他对话模型。",
                        icon = Icons.Outlined.Memory, contentDescription = "选择游戏模型",
                        tint = chromeInk, accent = chromeInk,
                        background = if (lightTable) GameDesign.card else Color(0xFF111620),
                        ink = chromeInk,
                        muted = if (lightTable) GameDesign.muted else Color(0xFFB8C2D3),
                        border = if (lightTable) GameDesign.border else Color.White.copy(alpha = .18f),
                    )
                }
            }
        }
    }
    if (rankingsVisible && route.savedGameId() in GameLocalRankings.supportedIds) {
        GameLocalRankingsDialog(gameId = route.savedGameId(),
            gameTitle = route.title(), records = state.records,
            onDismiss = { rankingsVisible = false })
    }
}

private fun GameRoute.cssPage(): String = when (this) {
    GameRoute.TurtleSoup -> "GameTurtleSoup"
    GameRoute.YachtDice -> "GameYachtDice"
    GameRoute.Skyfall -> "GameSkyfall"
    GameRoute.MemoryMatch -> "GameMemoryMatch"
    GameRoute.Gomoku -> "GameGomoku"
    GameRoute.Records -> "GameRecords"
    is GameRoute.Replay -> "GameReplay"
    else -> "Games"
}

private fun GameRoute.title(): String = when (this) {
    GameRoute.Home -> "游戏"
    GameRoute.RelicEscape -> "迷雾摸金"
    GameRoute.StarBridge -> "星桥旅伴"
    GameRoute.Roleplay -> "跑团"
    GameRoute.TurtleSoup -> "海龟汤"
    GameRoute.YachtDice -> "快艇骰子"
    GameRoute.Skyfall -> "极限跳伞"
    GameRoute.Gomoku -> "五子棋"
    GameRoute.MemoryMatch -> "记忆配对"
    GameRoute.Records -> "游戏记录"
    is GameRoute.Replay -> "游戏回放"
}

private fun String?.toGameRouteOrHome(): GameRoute = when (this?.trim()?.lowercase()?.takeIf(LuluGameEdition::available)) {
    "home" -> GameRoute.Home
    "relic_escape" -> GameRoute.RelicEscape
    "star_bridge" -> if (LuluGameEdition.worldGamesEnabled) GameRoute.StarBridge else GameRoute.Home
    "roleplay" -> GameRoute.Roleplay
    "turtle_soup" -> GameRoute.TurtleSoup
    "yacht_dice" -> GameRoute.YachtDice
    "skyfall" -> GameRoute.Skyfall
    "gomoku" -> GameRoute.Gomoku
    "memory_match" -> GameRoute.MemoryMatch
    "records" -> GameRoute.Records
    else -> this?.trim()?.takeIf { it.startsWith("replay:", ignoreCase = true) }
        ?.substringAfter(":")?.takeIf(String::isNotBlank)?.let(GameRoute::Replay)
        ?: GameRoute.Home
}

@Composable
private fun GameHome(
    onOpen: (GameRoute) -> Unit,
    onResumeYacht: (String) -> Unit,
) {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.surface.luminance() < .38f
    val background = if (dark) Color(0xFF171717) else Color(0xFFFAFAFA)
    val ink = if (dark) Color(0xFFF2F2F2) else Color(0xFF1B1B1B)
    val muted = if (dark) Color(0xFFB5B5B5) else Color(0xFF626262)
    val divider = if (dark) Color(0xFF3C3C3C) else Color(0xFFE1E1E1)
    val entries: List<Pair<String, GameRoute?>> = buildList {
        if (LuluGameEdition.worldGamesEnabled) {
            add("与你漫游" to null)
            add("星桥旅伴" to GameRoute.StarBridge)
            add("迷雾摸金" to GameRoute.RelicEscape)
        }
        add("记忆配对" to GameRoute.MemoryMatch)
        add("海龟汤" to GameRoute.TurtleSoup)
        add("快艇骰子" to GameRoute.YachtDice)
        add("极限跳伞" to GameRoute.Skyfall)
        add("五子棋" to GameRoute.Gomoku)
        add("跑团" to GameRoute.Roleplay)
    }
    val unfinishedYacht = LuluGames.store.yachtMatch()?.takeUnless { it.completed }
    val suspendedYacht = LuluGames.store.suspendedYachtMatches()
    var oldRounds by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(background),
        contentPadding = PaddingValues(top = 8.dp, bottom = 26.dp),
    ) {
        items(entries, key = { it.first }) { (title, route) ->
            val dice = route == GameRoute.YachtDice
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).heightIn(min = 60.dp).clickable {
                        if (route == null) {
                            context.startActivity(android.content.Intent(context, PrivateWanderActivity::class.java))
                        } else onOpen(route)
                    }.padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(title, color = ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (dice && unfinishedYacht != null) {
                        val played = unfinishedYacht.scores["user"].orEmpty().size
                        Text("继续 $played/13 轮", color = muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 9.dp))
                    }
                    Icon(Icons.Outlined.ChevronRight, null, tint = muted, modifier = Modifier.size(20.dp))
                }
                if (dice && suspendedYacht.isNotEmpty()) {
                    TextButton(onClick = { oldRounds = true }) {
                        Text("旧局 ${suspendedYacht.size}", color = muted, fontSize = 12.sp)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(1.dp).background(divider))
        }
    }
    if (oldRounds && suspendedYacht.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { oldRounds = false },
            title = { Text("快艇骰子 · 旧局") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(suspendedYacht, key = { it.id }) { paused ->
                        val round = paused.scores["user"].orEmpty().size
                        TextButton(onClick = { oldRounds = false; onResumeYacht(paused.id) }) {
                            Text("恢复 $round/13 轮 · ${paused.companionIds.size} 位同行角色", color = ink)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { oldRounds = false }) { Text("返回", color = ink) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GameParticipantPickerScreen(
    route: GameRoute,
    initiallySelected: List<String>,
    onBack: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val limits = route.playerLimits()
    val dark = false
    var selected by remember(route) {
        mutableStateOf(
            if (limits.first == 0) emptySet()
            else initiallySelected.filter { it in characters }.take(limits.second).toSet(),
        )
    }
    LaunchedEffect(characters.keys, route) {
        if (limits.first > 0 && selected.isEmpty() && characters.isNotEmpty()) selected = setOf(characters.keys.first())
    }
    LuluCssScaffold(
        cssPage = "GameParticipants",
        containerColor = if (dark) Color(0xFF071824) else GameDesign.paper,
        topBar = {
            LuluCssTopAppBar(
                title = { Text(if (route == GameRoute.MemoryMatch) "选择对手 · 或独自挑战" else "选择同行角色", fontWeight = FontWeight.SemiBold) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回") } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = if (dark) Color(0xFF071824) else GameDesign.paper,
                    titleContentColor = if (dark) Color.White else GameDesign.ink,
                    navigationIconContentColor = if (dark) Color.White else GameDesign.ink,
                ),
            )
        },
        bottomBar = {
            Surface(color = if (dark) Color(0xFF09202C) else GameDesign.card, shadowElevation = 8.dp) {
                Button(
                    onClick = { onConfirm(selected.toList()) },
                    enabled = selected.size in limits.first..limits.second,
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(52.dp),
                    colors = if (dark) ButtonDefaults.buttonColors(containerColor = Color(0xFF9EFFE9), contentColor = Color(0xFF09242D)) else ButtonDefaults.buttonColors(),
                ) { Text(if (selected.isEmpty()) "单人开始${route.title()}" else "和选中的角色开始") }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().background(if (dark) Color(0xFF071824) else GameDesign.paper).padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(
                    color = if (dark) Color(0xFF0B2A37) else GameDesign.card,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, if (dark) Color(0xFF9EFFE9).copy(alpha = .24f) else GameDesign.border),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(route.title(), color = if (dark) Color.White else GameDesign.ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text(
                        when {
                            route == GameRoute.MemoryMatch -> "单人以最少轮次为目标；选一个角色，就能一起翻牌对战。"
                            limits.first == 0 -> "可以单人游玩，也可以邀请最多 ${limits.second} 位角色同行"
                            limits.first == limits.second -> "请选择 ${limits.first} 位角色"
                            else -> "请选择 ${limits.first}—${limits.second} 位角色；加上你共可 ${limits.first + 1}—${limits.second + 1} 人游玩"
                        },
                        color = if (dark) Color(0xFF9FC6C1) else GameDesign.muted,
                    )
                    }
                }
            }
            items(characters.values.sortedBy { it.displayName }, key = { it.characterId }) { character ->
                val checked = character.characterId in selected
                Card(
                    onClick = {
                        selected = when {
                            checked -> selected - character.characterId
                            selected.size < limits.second -> selected + character.characterId
                            else -> selected
                        }
                    },
                    colors = CardDefaults.cardColors(
                        containerColor = if (dark) {
                            if (checked) Color(0xFF174A50) else Color(0xFF0A2430)
                        } else if (checked) GameDesign.wheatSoft else GameDesign.card,
                    ),
                    border = BorderStroke(
                        if (checked) 2.dp else 1.dp,
                        if (dark) {
                            if (checked) Color(0xFF9EFFE9) else Color.White.copy(alpha = .12f)
                        } else if (checked) GameDesign.ink else GameDesign.border,
                    ),
                    shape = RoundedCornerShape(22.dp),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        com.jiacimu.lulu.LuluProfileAvatar(character.avatarUri, character.displayName.take(1).ifBlank { "角" }, 52)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(character.displayName, color = if (dark) Color.White else GameDesign.ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(character.persona.take(70).ifBlank { "按照角色人设参与游戏" }, color = if (dark) Color(0xFF91B8B4) else GameDesign.muted, maxLines = 2)
                        }
                        Icon(if (checked) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, tint = if (dark) Color(0xFF9EFFE9) else GameDesign.ink)
                    }
                }
            }
        }
    }
}

private fun GameRoute.playerLimits(): Pair<Int, Int> = when (this) {
    GameRoute.RelicEscape -> 0 to 3
    GameRoute.Roleplay -> 1 to 4
    GameRoute.TurtleSoup -> 0 to 3
    GameRoute.YachtDice, GameRoute.Skyfall -> 0 to 3
    GameRoute.MemoryMatch -> 0 to 1
    GameRoute.Gomoku -> 1 to 1
    else -> 1 to 1
}

@Composable
private fun MemoryMatchScreen(store: LuluGameStore) {
    val state by store.state.collectAsState()
    val game = state.memoryMatch
    val character = MigratedDomainStores.characters.get(state.selectedCharacterId)
    LaunchedEffect(game.opened) {
        if (game.opened.size == 2 && game.opened.any { it !in game.matched }) {
            delay(900)
            store.closeUnmatchedCards()
        }
    }
    LaunchedEffect(game.turn, game.opened, game.matched, game.finished) {
        if (game.turn != MemoryTurn.Character || game.finished || game.opened.size >= 2) return@LaunchedEffect
        delay(550)
        // Both layouts use the same observed-only opponent policy.
        val choice = chooseObservedMemoryCard(game) ?: return@LaunchedEffect
        store.openCharacterMemoryCard(choice)
    }
    GamePageList {
        item {
            GameCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("你 ${game.userPairs} 对", fontWeight = FontWeight.Bold)
                    Text("${character.displayName} ${game.characterPairs} 对", fontWeight = FontWeight.Bold)
                }
                Text(game.lastEvent, color = GameDesign.muted)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                game.cards.indices.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        row.forEach { index ->
                            val visible = index in game.opened || index in game.matched
                            val rotation by androidx.compose.animation.core.animateFloatAsState(
                                targetValue = if (visible) 180f else 0f,
                                animationSpec = androidx.compose.animation.core.spring(
                                    dampingRatio = .72f,
                                    stiffness = 430f,
                                ),
                                label = "memory-card-flip",
                            )
                            Card(
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(0.82f)
                                    .graphicsLayer {
                                        rotationY = rotation
                                        cameraDistance = 12f * density
                                    }
                                    .clickable(
                                        enabled = !visible && !game.finished && game.turn == MemoryTurn.User && game.opened.size < 2,
                                    ) { store.openMemoryCard(index) },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (visible) GameDesign.wheat else GameDesign.card,
                                    contentColor = if (visible) GameDesign.onDark else GameDesign.ink,
                                ),
                                border = BorderStroke(1.dp, GameDesign.border),
                                shape = RoundedCornerShape(17.dp),
                            ) {
                                Box(
                                    Modifier.fillMaxSize().graphicsLayer {
                                        rotationY = if (rotation > 90f) 180f else 0f
                                    },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (visible) game.cards[index] else "✦",
                                        color = if (visible) GameDesign.onDark else GameDesign.ink,
                                        fontSize = 27.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (game.finished) item {
            GameCard {
                Text(
                    when {
                        game.userPairs > game.characterPairs -> "你赢啦"
                        game.userPairs < game.characterPairs -> "这局是 ${character.displayName} 赢"
                        else -> "这局平手"
                    },
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text("${game.moves} 轮翻完全部牌", color = GameDesign.muted)
                Button(onClick = store::resetMemoryMatch, modifier = Modifier.fillMaxWidth()) { Text("重新洗牌") }
            }
        }
    }
}

@Composable
private fun MoodGuessScreen(store: LuluGameStore) {
    val state by store.state.collectAsState()
    val round = state.moodRound
    val answered = state.moodAnswered
    GamePageList {
        item { GameCard { Text("判断情境中的情绪", fontSize = 21.sp, fontWeight = FontWeight.Bold); Text(round.clue); Text("这是额外小游戏，情境不自动写成角色真实经历。", color = GameDesign.muted, fontSize = 12.sp) } }
        items(round.options) { option ->
            OutlinedButton(onClick = { store.answerMood(option) }, enabled = answered == null, modifier = Modifier.fillMaxWidth()) { Text(option) }
        }
        if (answered != null) {
            item {
                GameCard {
                    val correct = answered == round.answer
                    Text(if (correct) "判断正确" else "更接近：${round.answer}", fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("你的选择：$answered", color = GameDesign.muted)
                    Button(onClick = store::resetMoodGuess, modifier = Modifier.fillMaxWidth()) { Text("下一题") }
                }
            }
        }
    }
}

@Composable
private fun GameRecordsScreen(
    state: LuluGameState,
    store: LuluGameStore,
    onReplay: (String) -> Unit,
) {
    val records = state.records
    GamePageList {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("共 ${records.size} 条记录", fontWeight = FontWeight.Bold)
                TextButton(onClick = store::clearRecords, enabled = records.isNotEmpty()) { Text("清空") }
            }
        }
        if (records.isEmpty()) {
            item { GameCard { Text("还没有游戏记录", fontSize = 20.sp, fontWeight = FontWeight.Bold); Text("完成任意游戏后，这里会保存事实、规则详情和角色回应。", color = GameDesign.muted) } }
        } else {
            items(records, key = { it.id }) { record ->
                GameCard(Modifier.clickable { onReplay(record.id) }) {
                    Row(Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text(record.title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text(record.summary, color = GameDesign.muted, maxLines = 3)
                            val character = MigratedDomainStores.characters.get(record.characterId)
                            Text(if (record.playedWithCharacter) "参与角色：${character.displayName}" else "单人模式", color = GameDesign.muted, fontSize = 12.sp)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("${record.score} 分", fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(record.createdAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm")), color = GameDesign.muted, fontSize = 12.sp)
                    Text(if (record.canWatchCharacterSoloProcess()) "查看结果 · 可看角色操作 ›"
                        else "查看结果 ›", color = GameDesign.muted)
                }
            }
        }
    }
}

@Composable
private fun GameReplayScreen(record: LuluGameRecord?, onBack: () -> Unit) {
    if (record == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("这条记录不存在或已被清除") }
    } else {
        var watchingCharacter by remember(record.id) { mutableStateOf(false) }
        if (watchingCharacter && record.canWatchCharacterSoloProcess()) {
            UniversalGameReplay(record, onBack = { watchingCharacter = false })
        } else {
            UniversalGameResult(record, onBack = onBack, onReplay = { watchingCharacter = true })
        }
    }
}

/** A full-viewport world scene must not leave the system navigation pill over its HUD. */
internal fun worldGameOwnsSystemNavigation(routeId: String): Boolean =
    routeId in setOf("relic_escape", "star_bridge")

/** Pure display contract: every non-world screen, including pickers, must be portrait. */
internal fun gameSupportsLandscape(routeId: String): Boolean =
    routeId in setOf("relic_escape", "star_bridge")

internal fun gameRequestedOrientation(
    routeId: String,
    selectionOpen: Boolean,
    preferLandscape: Boolean,
): Int = if (!selectionOpen && preferLandscape && gameSupportsLandscape(routeId)) {
    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
} else {
    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
}

/** Resolve themed/wrapped Compose contexts without assuming LocalContext is an Activity. */
private tailrec fun Context.gameHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.gameHostActivity()
    else -> null
}
