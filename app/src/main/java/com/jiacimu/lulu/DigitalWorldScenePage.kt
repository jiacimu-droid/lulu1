package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Chair
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.CharacterSettings
import com.jiacimu.lulu.data.DigitalWorldState
import com.jiacimu.lulu.data.WorldFirstExplorationMemory
import kotlinx.coroutines.delay

/** Full-screen explorer used when the player enters a digital-world location outside a meeting. */
@Composable
internal fun DigitalWorldScenePage(
    modifier: Modifier,
    sceneCode: String,
    sceneLabel: String,
    homeCharacterId: String?,
    characters: List<CharacterSettings>,
    world: DigitalWorldState,
    onBackToMap: () -> Unit,
    onCharacterClick: (String) -> Unit,
    onOpenCatalog: () -> Unit,
) {
    val context = LocalContext.current
    val visibleResidents = remember(sceneCode, characters, world.characterLocations) {
        worldCompanionsAt(characters, world, sceneCode)
            .map(CharacterSettings::characterId).distinct()
    }
    val witnessedResidents = if (homeCharacterId == null) visibleResidents
        else visibleResidents.filter { it == homeCharacterId }
    val observedResidents = remember(sceneCode) { mutableSetOf<String>() }
    var transitioningToMeeting by remember(sceneCode) { mutableStateOf(false) }
    val latestTransition by rememberUpdatedState(transitioningToMeeting)
    LaunchedEffect(sceneCode, sceneLabel, witnessedResidents) {
        val current = witnessedResidents.toSet()
        DigitalWorldVisitorAwareness.observe(context, sceneLabel,
            (current - observedResidents).toList(), entering = true)
        observedResidents.clear()
        observedResidents.addAll(current)
    }
    DisposableEffect(sceneCode, sceneLabel) {
        DigitalWorldVisitorAwareness.locationArrival(context, sceneCode, sceneLabel,
            witnessedResidents, entering = true, includeLocals = false)
        onDispose {
            if (!latestTransition) {
                DigitalWorldVisitorAwareness.locationArrival(context, sceneCode, sceneLabel,
                    observedResidents.toList(), entering = false, includeLocals = false)
                DigitalWorldVisitorAwareness.observe(context, sceneLabel,
                    observedResidents.toList(), entering = false)
            }
        }
    }
    var rememberedAction by remember(sceneCode) { mutableStateOf("") }
    var showWallet by remember(sceneCode) { mutableStateOf(false) }
    if(showWallet) WorldOwnerWalletDialog(onDismiss={showWallet=false})

    LaunchedEffect(rememberedAction) {
        if (rememberedAction.isBlank()) return@LaunchedEffect
        delay(2_500)
        rememberedAction = ""
    }

    Column(modifier.fillMaxSize().statusBarsPadding().clipToBounds()) {
        LuluCssTopAppBar(
            modifier = Modifier.zIndex(20f).fillMaxWidth(),
            title = { Text(sceneLabel, fontWeight = FontWeight.SemiBold) },
            navigationIcon = {
                IconButton(onClick = onBackToMap) { Icon(Icons.Outlined.ArrowBack, "返回地图") }
            },
            actions = {
                WorldBalanceButton(onClick={showWallet=true})
                if (homeCharacterId != null) {
                    MeetingToolButton(
                        icon = Icons.Outlined.Chair,
                        contentDescription = "家具城",
                        onClick = onOpenCatalog,
                    )
                }
            },
            windowInsets = WindowInsets(0, 0, 0, 0),
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = Color(0xFF0A1512),
                titleContentColor = Color.White,
                navigationIconContentColor = Color.White,
                actionIconContentColor = Color.White,
            ),
        )
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            DigitalWorldSceneCanvas(
                modifier = Modifier.fillMaxSize(),
                sceneCode = sceneCode,
                homeCharacterId = homeCharacterId,
                characters = characters,
                world = world,
                onCharacterClick = { id ->
                    transitioningToMeeting = true
                    onCharacterClick(id)
                },
                onObservedBehavior = { action ->
                    DigitalWorldVisitorAwareness.observeAction(context, sceneLabel,
                        observedResidents.toList(), action)
                },
                onPhysicalInteraction = { characterId, action ->
                    DigitalWorldVisitorAwareness.observePhysicalInteraction(
                        context, sceneLabel, characterId, action,
                    )
                },
                onWorldAction = { action ->
                    WorldFirstExplorationMemory.record(
                        context = context,
                        worldId = "digital-world",
                        locationId = sceneCode,
                        locationLabel = sceneLabel,
                        action = action,
                    )
                    rememberedAction = action
                },
                controlsBottomPadding = 24.dp,
                controlsEnabled = true,
                showExplorationHud = true,
            )

            if (rememberedAction.isNotBlank()) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).padding(horizontal = 18.dp, vertical = 12.dp),
                    color = Color(0xEB10201C),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFB7FFE8).copy(alpha = .32f)),
                    shadowElevation = 10.dp,
                ) {
                    Column(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text("世界记住了这件事", color = Color(0xFFBFFFEA), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(rememberedAction, color = Color.White, fontSize = 11.5.sp, lineHeight = 16.sp, maxLines = 3)
                    }
                }
            }
        }
    }
}

/**
 * Shared renderer for map exploration and meeting scenes.
 *
 * Exploration controls stay active during a live digital meeting, including story and voice. Public
 * venue actions now live at physical hotspots inside [DigitalWorldGameScene], so there is no global
 * “这里可以做什么” menu floating above the map anymore: walk to the visible bar, window seat,
 * arcade machine, reading island or bench, then interact there.
 */
@Composable
internal fun DigitalWorldSceneCanvas(
    modifier: Modifier,
    sceneCode: String,
    homeCharacterId: String?,
    characters: List<CharacterSettings>,
    world: DigitalWorldState,
    onCharacterClick: (String) -> Unit,
    onWorldAction: ((String) -> Unit)? = null,
    onPhysicalInteraction: ((String, String) -> Unit)? = null,
    onObservedBehavior: ((String) -> Unit)? = null,
    controlsBottomPadding: androidx.compose.ui.unit.Dp = 18.dp,
    controlsEnabled: Boolean = true,
    showExplorationHud: Boolean = true,
    followerIds: Set<String> = emptySet(),
    initiatedHandHoldingId: String? = null,
    sceneDestinations: Map<String, String> = emptyMap(),
    onReachedSceneItem: ((characterId: String, itemId: String) -> Unit)? = null,
    onExitToStreet: (() -> Unit)? = null,
) {
    DigitalWorldGameScene(
        modifier = modifier,
        sceneCode = sceneCode,
        homeCharacterId = homeCharacterId,
        characters = characters,
        world = world,
        onCharacterClick = onCharacterClick,
        onWorldAction = onWorldAction,
        onPhysicalInteraction = onPhysicalInteraction,
        onObservedBehavior = onObservedBehavior,
        controlsBottomPadding = controlsBottomPadding,
        controlsEnabled = controlsEnabled,
        showExplorationHud = showExplorationHud,
        followerIds = followerIds,
        initiatedHandHoldingId = initiatedHandHoldingId,
        sceneDestinations = sceneDestinations,
        onReachedSceneItem = onReachedSceneItem,
        onExitToStreet = onExitToStreet,
    )
}
