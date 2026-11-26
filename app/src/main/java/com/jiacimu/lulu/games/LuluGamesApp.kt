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
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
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
    data object BlockIsland : GameRoute
    data object RelicEscape : GameRoute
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
    GameRoute.BlockIsland -> "block_island"
    GameRoute.RelicEscape -> "relic_escape"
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

private data class GameLauncher(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val route: GameRoute,
    val minCharacters: Int = 1,
    val maxCharacters: Int = 1,
    val accent: Color = Color(0xFF64708C),
)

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

    fun stepBack() {
        if (route == GameRoute.Home || returnToCaller) onBack() else route = GameRoute.Home
    }

    // The game hall is portrait; only the two world-map games opt into landscape.
    // Save the player's per-game manual toggle across orientation configuration changes.
    val hostActivity = remember(context) { context.gameHostActivity() }
    val landscapeSupported = gameSupportsLandscape(route.savedGameId())
    var landscape by rememberSaveable(route.savedGameId()) { mutableStateOf(true) }
    val requestedGameOrientation = gameRequestedOrientation(
        replayLandscapeGameId ?: route.savedGameId(), selectionOpen = pendingRoute != null, preferLandscape = landscape,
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

    val darkChrome = route in setOf(GameRoute.BlockIsland, GameRoute.RelicEscape, GameRoute.Skyfall)
    val immersivePlay = fullscreenReplayId != null ||
        route in setOf(GameRoute.BlockIsland, GameRoute.RelicEscape, GameRoute.MemoryMatch, GameRoute.TurtleSoup, GameRoute.YachtDice, GameRoute.Skyfall)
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
        containerColor = if (darkChrome) Color(0xFF0B111B) else GameDesign.paper,
        topBar = {
            if (!immersivePlay) LuluCssTopAppBar(
                title = { Text(route.title(), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = ::stepBack) {
                        Icon(Icons.Outlined.ArrowBack, "返回")
                    }
                },
                actions = {
                    GameChromeAudioButtons(audioChrome.value, if (darkChrome) Color.White else GameDesign.ink)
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
                            Icon(Icons.Outlined.History, "游戏记录与回放", tint = Color.White)
                        }
                    }
                    ModelArchiveIconButton(
                        usage = ModelUsage.Game,
                        title = "游戏模型",
                        subtitle = "只切换“游戏”应用使用的模型存档；末世求生有自己的独立模型，不会跟着改变。",
                        icon = Icons.Outlined.Memory,
                        contentDescription = "选择游戏模型",
                        tint = if (darkChrome) Color.White else GameDesign.ink,
                        accent = if (darkChrome) Color.White else GameDesign.ink,
                        background = if (darkChrome) Color(0xFF111620) else GameDesign.paper,
                        ink = if (darkChrome) Color.White else GameDesign.ink,
                        muted = if (darkChrome) Color(0xFFB8C2D3) else GameDesign.muted,
                        border = if (darkChrome) Color.White.copy(alpha = .18f) else GameDesign.border,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = if (darkChrome) Color(0xFF0B111B) else GameDesign.paper,
                    titleContentColor = if (darkChrome) Color.White else GameDesign.ink,
                    navigationIconContentColor = if (darkChrome) Color.White else GameDesign.ink,
                ),
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (darkChrome) ArcadeAtmosphere(Modifier.matchParentSize())
            Box(Modifier.fillMaxSize().padding(top = if (immersivePlay && route !in setOf(GameRoute.BlockIsland, GameRoute.RelicEscape, GameRoute.Skyfall)) 54.dp else 0.dp)) {
            CompositionLocalProvider(LocalGameChromeAudio provides audioChrome,
                LocalGameTextInputFocused provides { focused -> gameTextFocused.value = focused }) {
            when (val current = route) {
                GameRoute.Home -> GameHome(onOpen = { target ->
                    // A notification/chat jump is never a concession: resume the exact same
                    // player roster and scores instead of opening a new participant picker.
                    val ongoing = when (target) {
                        GameRoute.BlockIsland, GameRoute.RelicEscape -> true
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
                GameRoute.BlockIsland -> if (LuluGameEdition.worldGamesEnabled) BlockIslandEntry(
                    store, initialParty = invitedCompanionsForGame(initialGameId, "block_island", state),
                ) else Text("本版本暂未提供该游戏")
                GameRoute.RelicEscape -> if (LuluGameEdition.worldGamesEnabled) RelicEscapeScreen(
                    store, initialParty = invitedCompanionsForGame(initialGameId, "relic_escape", state),
                ) else Text("本版本暂未提供该游戏")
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
            if (route == GameRoute.BlockIsland || route == GameRoute.RelicEscape || route == GameRoute.Skyfall) {
                // Both world games render edge-to-edge; their controls float over a tiny corner
                // instead of reserving the 54dp full-width bar on short landscape screens.
                Row(
                    modifier = Modifier.align(Alignment.TopEnd)
                        .height(40.dp)
                        .background(Color(0xA80A1521), androidx.compose.foundation.shape.RoundedCornerShape(bottomStart = 14.dp))
                        .padding(horizontal = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::stepBack, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Outlined.ArrowBack, "返回游戏馆", tint = Color.White)
                    }
                    if (route == GameRoute.Skyfall) {
                        TextButton(onClick = { endGameConfirmation = true },
                            contentPadding = PaddingValues(horizontal = 3.dp)) {
                            Text("结束", color = Color.White, fontSize = 11.sp)
                        }
                    }
                    if (landscapeSupported) {
                        TextButton(onClick = { landscape = !landscape },
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text(if (landscape) "竖屏" else "横屏",
                                color = if (route == GameRoute.RelicEscape) Color(0xFFFFD894) else Color(0xFFB9EBD6), fontSize = 11.sp)
                        }
                    }
                    if (route.savedGameId() in GameLocalRankings.supportedIds) {
                        IconButton(onClick = { rankingsVisible = true }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Outlined.EmojiEvents, "本游戏排行榜", tint = Color.White)
                        }
                    }
                    GameChromeAudioButtons(audioChrome.value, Color.White)
                    GameAmbientAudioButton(enabled = bgmEnabled, tint = Color.White)
                    ModelArchiveIconButton(
                        usage = ModelUsage.Game, title = "游戏模型",
                        subtitle = "仅影响游戏内的角色生成，不影响其他对话模型。",
                        icon = Icons.Outlined.Memory, contentDescription = "选择游戏模型",
                        tint = Color.White, accent = Color.White,
                        background = Color(0xFF111620), ink = Color.White,
                        muted = Color(0xFFB8C2D3), border = Color.White.copy(alpha = .18f),
                    )
                }
            } else if (immersivePlay) {
                val lightTable = route == GameRoute.TurtleSoup || route == GameRoute.MemoryMatch || route == GameRoute.YachtDice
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
    GameRoute.BlockIsland -> "方块小岛"
    GameRoute.RelicEscape -> "迷雾摸金"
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
    "block_island" -> GameRoute.BlockIsland
    "relic_escape" -> GameRoute.RelicEscape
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
    val featured = if (LuluGameEdition.worldGamesEnabled) listOf(
        GameLauncher("block_island", "方块小岛", "采集木石、搭房子、建基地；和角色一起打怪，家园退出后仍存在。", Icons.Outlined.Forest, GameRoute.BlockIsland, 0, 3, Color(0xFF8ED6A6)),
        GameLauncher("relic_escape", "迷雾摸金", "组队搜宝箱、对抗怪物，带战利品回撤离门；失败会失去本局宝物。", Icons.Outlined.Explore, GameRoute.RelicEscape, 0, 3, Color(0xFFF1C785)),
    ) else emptyList()
    val classics = listOf(
        GameLauncher("memory_match", "记忆配对", "单人挑战最少轮次，或选一位角色同桌对战。", Icons.Outlined.GridView, GameRoute.MemoryMatch, 0, 1, Color(0xFF75658C)),
        GameLauncher("turtle_soup", "海龟汤", "提问、推理，和角色一起破解谜题。", Icons.Outlined.HelpOutline, GameRoute.TurtleSoup, 1, 3, Color(0xFF526E86)),
        GameLauncher("yacht_dice", "快艇骰子", "五颗骰子掷三次，可单人也可多人同局。", Icons.Outlined.Casino, GameRoute.YachtDice, 0, 3, Color(0xFF667653)),
        GameLauncher("skyfall", "极限跳伞", "从100米持续下坠 · 没有可见地面 · 时刻增长的倍率。", Icons.Outlined.FlightTakeoff, GameRoute.Skyfall, 0, 3, Color(0xFF426984)),
        GameLauncher("gomoku", "五子棋", "和角色对弈五子连珠。", Icons.Outlined.GridView, GameRoute.Gomoku, 1, 1, Color(0xFF627D87)),
        GameLauncher("roleplay", "跑团", "和角色共同进入剧情冒险。", Icons.Outlined.AutoStories, GameRoute.Roleplay, 1, 4, Color(0xFF677D91)),
    )
    var showClassics by remember { mutableStateOf(true) }
    val unfinishedYacht = LuluGames.store.yachtMatch()?.takeUnless { it.completed }
    val suspendedYacht = LuluGames.store.suspendedYachtMatches()

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Color(0xFFF7F5F0)),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item { GameHallHero() }
        if (unfinishedYacht != null) {
            item {
                val played = unfinishedYacht.scores["user"].orEmpty().size
                val opponentCount = unfinishedYacht.companionIds.size
                Surface(
                    onClick = { onOpen(GameRoute.YachtDice) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFFE2F1EA),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, Color(0xFF315E4D).copy(alpha = .45f)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("未完待续 · 快艇骰子", color = Color(0xFF315E4D),
                                fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text("你已完成 $played/13 轮 · ${if (opponentCount == 0) "单人" else "与 $opponentCount 位角色对战"}",
                                color = GameDesign.ink, fontSize = 12.sp)
                        }
                        Text("继续对局 ›", color = Color(0xFF315E4D),
                            fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                }
            }
        }
        items(suspendedYacht, key = { "paused-yacht-" + it.id }) { paused ->
            ItemYachtResumeCard(paused, onResumeYacht)
        }
        if (LuluGameEdition.worldGamesEnabled) item {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("合作探索", color = GameDesign.ink, fontSize = 18.sp, fontWeight = FontWeight.Black)
                Text("持久世界 · 共同战斗 · 实际战利品", color = GameDesign.muted, fontSize = 10.sp)
            }
        }
        items(featured, key = { it.id }) { launcher -> GameEntry(launcher, onOpen) }
        item {
            Surface(
                onClick = { showClassics = !showClassics },
                modifier = Modifier.fillMaxWidth(),
                color = Color.White,
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, Color(0xFFDAD5CB)),
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.SportsEsports, null, tint = GameDesign.muted, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(9.dp))
                    Text("保留的小游戏 · ${classics.size}", color = GameDesign.ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Icon(if (showClassics) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = GameDesign.muted)
                }
            }
        }
        if (showClassics) {
            items(classics, key = { it.id }) { launcher -> GameEntry(launcher, onOpen) }
        }
    }
}

@Composable
private fun ItemYachtResumeCard(
    paused: YachtMatchSnapshot,
    onResumeYacht: (String) -> Unit,
) {
    val round = paused.scores["user"].orEmpty().size
    Surface(
        onClick = { onResumeYacht(paused.id) },
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFFFFFFF),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color(0xFFCBCBD4).copy(alpha = .45f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("保留的旧局 · 快艇骰子", color = GameDesign.ink, fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold)
                Text("你已完成 $round/13 轮 · ${paused.companionIds.size} 位同行角色",
                    color = GameDesign.muted, fontSize = 11.sp)
            }
            Text("恢复旧局 ›", color = Color(0xFF427A70), fontSize = 12.sp,
                fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun GameHallHero() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFFFF9EF),
        shape = RoundedCornerShape(28.dp),
        border = BorderStroke(1.dp, Color(0xFFE9DECA)),
        shadowElevation = 8.dp,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 154.dp)
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFFFFE9DB), Color(0xFFFFF5E7), Color(0xFFE7F1EC)),
                    ),
                ),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Surface(
                    color = Color.White.copy(alpha = .72f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(.7.dp, Color(0xFFD9C9B5)),
                ) {
                    Text(
                        "已开放 ${GameInvitationCatalog.titles.size} 款游戏 · 均可邀请伙伴",
                        color = Color(0xFF665D54),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    )
                }
                Text("今天想玩哪一局？", color = GameDesign.ink, fontSize = 24.sp, fontWeight = FontWeight.Black)
                Text(
                    if (LuluGameEdition.worldGamesEnabled) "主舞台拥有连续移动、碰撞、镜头、目标与空间音效；角色可加入，但不再强迫双人。" else "一个人挑战纪录，也能邀请喜欢的人一起玩。",
                    color = GameDesign.muted,
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                )
            }
        }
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
    GameRoute.BlockIsland, GameRoute.RelicEscape -> 0 to 3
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

@Composable
private fun GameEntry(launcher: GameLauncher, onOpen: (GameRoute) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) .975f else 1f,
        animationSpec = tween(135),
        label = "game-card-press",
    )
    val tag = when (launcher.route) {
        GameRoute.BlockIsland -> "建造 · 生存"
        GameRoute.RelicEscape -> "探索 · 撤离"
        GameRoute.MemoryMatch -> "翻牌 · 单人 / 对战"
        GameRoute.TurtleSoup -> "提问 · 推理"
        GameRoute.YachtDice -> "掷骰 · 计分"
        else -> "一起玩"
    }
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 132.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(interactionSource = interaction, indication = null) { onOpen(launcher.route) },
        color = Color.White,
        shape = RoundedCornerShape(26.dp),
        border = BorderStroke(1.dp, launcher.accent.copy(alpha = .14f)),
        shadowElevation = if (pressed) 2.dp else 8.dp,
    ) {
        Box(
            Modifier.fillMaxWidth().background(
                Brush.horizontalGradient(listOf(
                    launcher.accent.copy(alpha = .15f),
                    Color(0xFFFFFDFB),
                    Color.White,
                )),
            ),
        ) {
            Box(
                Modifier.align(Alignment.TopEnd).offset(x = 28.dp, y = (-33).dp)
                    .size(168.dp).background(
                        Brush.radialGradient(listOf(launcher.accent.copy(alpha = .28f), Color.Transparent)),
                        CircleShape,
                    ),
            )
            Icon(
                launcher.icon, null,
                tint = launcher.accent.copy(alpha = .10f),
                modifier = Modifier.align(Alignment.CenterEnd).offset(x = 11.dp).size(128.dp),
            )
            Row(Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Surface(color = launcher.accent.copy(alpha = .18f),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, launcher.accent.copy(alpha = .4f)),
                    modifier = Modifier.size(66.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(launcher.icon, null, tint = launcher.accent, modifier = Modifier.size(34.dp))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tag, color = launcher.accent, fontWeight = FontWeight.Bold, fontSize = 10.sp)
                    Text(launcher.title, color = GameDesign.ink, fontSize = 21.sp,
                        fontWeight = FontWeight.Black)
                    Text(launcher.subtitle, color = GameDesign.muted, fontSize = 11.sp,
                        lineHeight = 17.sp, maxLines = 2)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (launcher.minCharacters == 0) "单人或同行"
                            else if (launcher.maxCharacters > 1) "多人一起玩"
                            else "双人游玩",
                            color = GameDesign.muted, fontSize = 10.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Text("开始玩", color = launcher.accent, fontSize = 12.sp,
                            fontWeight = FontWeight.Black)
                        Icon(Icons.Outlined.ChevronRight, null, tint = launcher.accent,
                            modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/** A full-viewport world scene must not leave the system navigation pill over its HUD. */
internal fun worldGameOwnsSystemNavigation(routeId: String): Boolean =
    routeId in setOf("block_island", "relic_escape")

/** Pure display contract: every non-world screen, including pickers, must be portrait. */
internal fun gameSupportsLandscape(routeId: String): Boolean =
    routeId in setOf("block_island", "relic_escape")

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
