package com.jiacimu.lulu

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.CharacterMessageNotifications
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.jiacimu.lulu.data.LuluAppPreferencesStore
import com.jiacimu.lulu.data.LuluAppearanceStore
import com.jiacimu.lulu.design.LuluAppearanceTheme
import com.jiacimu.lulu.design.LuluCssBackground
import com.jiacimu.lulu.data.LuluAppearanceCatalog
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.CharacterRecordDestination
import com.jiacimu.lulu.design.LuluColors
import com.jiacimu.lulu.design.LuluLightColorScheme
import com.jiacimu.lulu.design.LuluTypography
import com.jiacimu.lulu.games.ApocalypseSurvivalAppV5
import com.jiacimu.lulu.games.LuluGames
import com.jiacimu.lulu.games.LuluGamesAppV2
import com.jiacimu.lulu.health.HealthFeatureScreen
import com.jiacimu.lulu.study.PomodoroCompanionSessions
import com.jiacimu.lulu.study.PomodoroMicroRestChime
import com.jiacimu.lulu.study.PomodoroMiniWindow
import com.jiacimu.lulu.study.PomodoroTimerMode
import com.jiacimu.lulu.study.StarWishScrollApp
import com.jiacimu.lulu.study.StarWishTheaterApp
import kotlinx.coroutines.delay

internal val MigrationRoute.opensDuringStartup: Boolean
    get() = this == MigrationRoute.Settings || this == MigrationRoute.Performance

@Composable
fun LuluMigrationRootAppV2(
    initialConversationId: String? = null,
    initialRouteName: String? = null,
    initialTargetCharacterId: String? = null,
    initialDiaryTitle: String? = null,
    initialLexiconSection: String? = null,
    initialFavoriteEntryId: String? = null,
    initialReadingTitle: String? = null,
    initialMeetingInvitationText: String? = null,
    initialMeetingLocation: String? = null,
    initialMeetingInvitationId: String? = null,
    navigationRequestId: Long = 0L,
    incomingSharedNote: String? = null,
    onSharedNoteHandled: () -> Unit = {},
    startupReady: Boolean = true,
    diagnosticsReady: Boolean = startupReady,
    chatDataReady: Boolean = startupReady,
) {
    val context = LocalContext.current
    val deepLinkRoute = remember(initialRouteName) {
        runCatching { MigrationRoute.valueOf(initialRouteName.orEmpty()) }.getOrNull()
            ?.takeIf { it == MigrationRoute.Lexicon || it == MigrationRoute.Reading || it == MigrationRoute.Meeting ||
                it == MigrationRoute.Chat || it == MigrationRoute.SelfPreface || it == MigrationRoute.Study }
    }
    val initialStack = remember(initialConversationId, deepLinkRoute) {
        when {
            deepLinkRoute != null && !initialConversationId.isNullOrBlank() -> listOf(
                MigrationRoute.Home.name,
                MigrationRoute.Chat.name,
                MigrationRoute.ChatDetail.name,
                deepLinkRoute.name,
            )
            deepLinkRoute != null -> listOf(MigrationRoute.Home.name, deepLinkRoute.name)
            initialConversationId.isNullOrBlank() -> listOf(MigrationRoute.Home.name)
            else -> listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name, MigrationRoute.ChatDetail.name)
        }
    }
    var routeStack by rememberSaveable(initialConversationId, initialRouteName) { mutableStateOf(initialStack) }
    // Draw the styled desktop while role/model stores finish warming.
    val requestedRoute = MigrationRoute.valueOf(routeStack.last())
    // Chat can show its own loading shell before the role runtime is ready.
    val route = if (startupReady || requestedRoute.opensDuringStartup || requestedRoute == MigrationRoute.Chat ||
        chatDataReady && requestedRoute == MigrationRoute.ChatDetail)
        requestedRoute else MigrationRoute.Home
    var pendingStartupRoute by remember { mutableStateOf<MigrationRoute?>(null) }
    var pendingStartupConversation by remember { mutableStateOf<String?>(null) }
    val navigationFocusManager = LocalFocusManager.current
    val navigationKeyboard = LocalSoftwareKeyboardController.current

    // Route changes close the old IME. Inactive chat is no longer composed
    // below every page; its saveable UI state is restored on return.
    LaunchedEffect(route) {
        navigationFocusManager.clearFocus(force = true)
        navigationKeyboard?.hide()
    }
    var selectedConversationId by rememberSaveable(initialConversationId) {
        mutableStateOf(initialConversationId?.takeIf(String::isNotBlank).orEmpty())
    }
    var chatSessionStarted by rememberSaveable(initialConversationId) {
        mutableStateOf(!initialConversationId.isNullOrBlank())
    }
    // Preserve each conversation's lazy-list position without keeping the
    // entire chat UI and its many Flow collectors alive behind other routes.
    val chatUiStateHolder = rememberSaveableStateHolder()
    // Keep a game's saveable route/UI state while the owner briefly opens chat.
    val gamesUiStateHolder = rememberSaveableStateHolder()
    val guideUiStateHolder = rememberSaveableStateHolder()
    var selectedCharacterId by rememberSaveable(initialTargetCharacterId) {
        mutableStateOf(initialTargetCharacterId?.takeIf(String::isNotBlank).orEmpty())
    }
    var personalMemory by rememberSaveable { mutableStateOf(false) }
    var lexiconInitialDiaryTitle by rememberSaveable(initialDiaryTitle) { mutableStateOf(initialDiaryTitle) }
    var lexiconInitialSection by rememberSaveable(initialLexiconSection) { mutableStateOf(initialLexiconSection) }
    var lexiconInitialFavoriteId by rememberSaveable(initialFavoriteEntryId) { mutableStateOf(initialFavoriteEntryId) }
    var readingInitialTitle by rememberSaveable(initialReadingTitle) { mutableStateOf(initialReadingTitle) }
    var initialGameId by rememberSaveable { mutableStateOf<String?>(null) }
    // A new invitation must not restore an old hall route from the previous game entry.
    // Keep one stable entry while visiting chat so its in-progress screen can resume.
    var gameLaunchGeneration by rememberSaveable { mutableIntStateOf(0) }
    var meetingInviteCharacterId by rememberSaveable(initialRouteName, initialTargetCharacterId) {
        mutableStateOf(
            initialTargetCharacterId?.takeIf {
                initialRouteName == MigrationRoute.Meeting.name && it.isNotBlank()
            },
        )
    }
    var meetingInvitationText by rememberSaveable(initialRouteName, initialMeetingInvitationText) {
        mutableStateOf(initialMeetingInvitationText?.takeIf { initialRouteName == MigrationRoute.Meeting.name })
    }
    var meetingInviteLocation by rememberSaveable(initialRouteName, initialMeetingLocation) {
        mutableStateOf(
            initialMeetingLocation
                ?.takeIf { initialRouteName == MigrationRoute.Meeting.name }
                ?.ifBlank { "世界入口" },
        )
    }
    var meetingInvitationId by rememberSaveable(initialRouteName, initialMeetingInvitationId) {
        mutableStateOf(initialMeetingInvitationId?.takeIf { initialRouteName == MigrationRoute.Meeting.name })
    }
    var pomodoroFocusVisible by rememberSaveable { mutableStateOf(false) }
    var openPomodoroRequest by rememberSaveable { mutableStateOf(0) }

    val preferences by LuluAppPreferencesStore.state.collectAsState()
    val density = LocalDensity.current
    val preferredDensity = remember(density, preferences.largerText) {
        Density(
            density = density.density,
            fontScale = density.fontScale * if (preferences.largerText) 1.12f else 1f,
        )
    }

    fun characterIdForConversation(conversationId: String): String =
        MigratedDomainStores.chat.conversations.value
            .firstOrNull { conversation -> conversation.id == conversationId }
            ?.characterId
            .orEmpty()

    fun selectConversationCharacter() {
        selectedCharacterId = characterIdForConversation(selectedConversationId)
    }

    fun pushRoute(target: MigrationRoute) {
        routeStack = routeStack + target.name
    }

    fun openConversation(conversationId: String) {
        val target = MigratedDomainStores.chat.conversations.value
            .firstOrNull { it.id == conversationId } ?: return
        if (target.groupChat == null && MigratedDomainStores.characters.isDeleted(target.characterId)) return
        pendingStartupConversation = null
        pendingStartupRoute = null
        selectedConversationId = conversationId
        selectedCharacterId = characterIdForConversation(conversationId)
        chatSessionStarted = true
        pushRoute(MigrationRoute.ChatDetail)
    }

    fun openDesktopTarget(target: MigrationRoute) {
        if (target == MigrationRoute.Meeting) {
            context.startActivity(Intent(context, com.jiacimu.lulu.games.PrivateWanderActivity::class.java))
        } else if (target == MigrationRoute.Playground) {
            context.startActivity(Intent(context, Live2DPreviewPlaygroundActivity::class.java))
        } else {
            if (target == MigrationRoute.WorldBook) selectedCharacterId = MigratedDomainStores.characters.settings.value.keys.firstOrNull().orEmpty()
            if (target == MigrationRoute.Memory) personalMemory = false
            if (target == MigrationRoute.Lexicon) {
                selectedCharacterId = "lulu"
                lexiconInitialDiaryTitle = null
                lexiconInitialSection = null
                lexiconInitialFavoriteId = null
            }
            if (target == MigrationRoute.Reading) readingInitialTitle = null
            pushRoute(target)
        }
    }

    fun popRoute() {
        if (!startupReady && (route.opensDuringStartup || route == MigrationRoute.Chat)) {
            pendingStartupConversation = null
            pendingStartupRoute = MigrationRoute.Home
        }
        if (routeStack.size > 1) routeStack = routeStack.dropLast(1)
    }

    fun closeChatDetail() {
        pendingStartupConversation = null
        pendingStartupRoute = null
        navigationFocusManager.clearFocus(force = true)
        navigationKeyboard?.hide()
        val parentChat = routeStack.indexOfLast { it == MigrationRoute.Chat.name }
        routeStack = if (parentChat >= 0) routeStack.take(parentChat + 1)
            else listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name)
    }

    fun replaceTop(target: MigrationRoute) {
        routeStack = routeStack.dropLast(1) + target.name
    }

    fun openActivePomodoro() {
        openPomodoroRequest += 1
        if (route != MigrationRoute.SelfPreface) pushRoute(MigrationRoute.SelfPreface)
    }

    if (startupReady) ChatUnreadVisibilityEffect(
        conversationId = selectedConversationId,
        routeVisible = chatSessionStarted && route == MigrationRoute.ChatDetail,
    )

    BackHandler(enabled = (startupReady || route.opensDuringStartup || route == MigrationRoute.Chat ||
        chatDataReady && route == MigrationRoute.ChatDetail) && routeStack.size > 1) {
        if (route == MigrationRoute.ChatDetail) closeChatDetail() else popRoute()
    }

    LaunchedEffect(
        startupReady,
        navigationRequestId,
        initialConversationId,
        initialRouteName,
        initialTargetCharacterId,
        initialDiaryTitle,
        initialLexiconSection,
        initialFavoriteEntryId,
        initialReadingTitle,
    ) {
        if (!startupReady) return@LaunchedEffect
        val requestedConversationId = initialConversationId?.takeIf(String::isNotBlank)
        if (requestedConversationId != null) {
            val target = MigratedDomainStores.chat.conversations.value.firstOrNull { it.id == requestedConversationId }
            if (target == null || target.groupChat == null && MigratedDomainStores.characters.isDeleted(target.characterId)) {
                selectedConversationId = ""
                chatSessionStarted = false
                routeStack = listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name)
                return@LaunchedEffect
            }
            selectedConversationId = requestedConversationId
            selectedCharacterId = initialTargetCharacterId?.takeIf(String::isNotBlank)
                ?: characterIdForConversation(requestedConversationId)
            chatSessionStarted = true
            routeStack = if (deepLinkRoute != null) {
                listOf(
                    MigrationRoute.Home.name,
                    MigrationRoute.Chat.name,
                    MigrationRoute.ChatDetail.name,
                    deepLinkRoute.name,
                )
            } else {
                listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name, MigrationRoute.ChatDetail.name)
            }
        } else if (deepLinkRoute != null) {
            selectedCharacterId = initialTargetCharacterId?.takeIf(String::isNotBlank).orEmpty()
            routeStack = listOf(MigrationRoute.Home.name, deepLinkRoute.name)
        }
        if (deepLinkRoute == MigrationRoute.SelfPreface) openPomodoroRequest += 1
        lexiconInitialDiaryTitle = initialDiaryTitle
        lexiconInitialSection = initialLexiconSection
        lexiconInitialFavoriteId = initialFavoriteEntryId
        readingInitialTitle = initialReadingTitle
        // Honour the last actual tap during warm-up.
        val pendingConversation = pendingStartupConversation
        val pendingRoute = pendingStartupRoute
        pendingStartupConversation = null
        pendingStartupRoute = null
        if (pendingConversation != null) {
            routeStack = listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name)
            openConversation(pendingConversation)
        } else if (pendingRoute != null && routeStack.lastOrNull() != pendingRoute.name) {
            routeStack = listOf(MigrationRoute.Home.name)
            if (pendingRoute != MigrationRoute.Home) openDesktopTarget(pendingRoute)
        }
    }


    // The Android share sheet delivers a link, not proof that a role has read
    // the article. A recipient is chosen explicitly and the payload enters the
    // ordinary persistent user-message timeline before navigating to chat.
    if (startupReady && !incomingSharedNote.isNullOrBlank()) {
        val sharedLinks = remember(incomingSharedNote) {
            com.jiacimu.lulu.system.LuluSharedWebLinks.project(incomingSharedNote).links
        }
        val note = remember(incomingSharedNote, sharedLinks) {
            if (sharedLinks.size == 1) externalXhsSharedNote(incomingSharedNote) else null
        }
        XhsShareToRoleDialog(
            preview = note?.title ?: incomingSharedNote,
            isXhs = note != null,
            onDismiss = onSharedNoteHandled,
            onSelect = { target ->
                MigratedDomainStores.chat.sendUserMessage(
                    target.id, note?.let(::encodeQqXhsSharedNote) ?: incomingSharedNote,
                )
                onSharedNoteHandled()
                openConversation(target.id)
            },
        )
    }

    val appearanceLibrary by LuluAppearanceStore.state.collectAsState()
    CompositionLocalProvider(LocalDensity provides preferredDensity) {
        MaterialTheme(
            colorScheme = LuluLightColorScheme,
            typography = LuluTypography,
        ) {
            LuluAppearanceTheme(LuluAppearanceCatalog.builtIns.first(), scope = route.name) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize()) {
                    if (route == MigrationRoute.Home) LuluCssBackground()
                    if (chatSessionStarted && route == MigrationRoute.ChatDetail) {
                        // Keep the navigator and global overlays at a stable size during IME animation.
                        // Only the chat Scaffold needs to avoid the keyboard; resizing this
                        // root Box also remeasured unrelated phone/timer/banner overlays.
                        Box(modifier = Modifier.fillMaxSize()) {
                            chatUiStateHolder.SaveableStateProvider(selectedConversationId) {
                                key(selectedConversationId) {
                                if (!startupReady) {
                                    WarmingChatHistory(selectedConversationId, ::closeChatDetail)
                                } else QqStyleChatDetailScreen(
                                    conversationId = selectedConversationId,
                                    routeVisible = route == MigrationRoute.ChatDetail,
                                    onBack = ::closeChatDetail,
                                    onSchedule = {
                                        selectConversationCharacter()
                                        pushRoute(MigrationRoute.Schedule)
                                    },
                                    onCharacterSettings = {
                                        selectConversationCharacter()
                                        pushRoute(MigrationRoute.CharacterSettings)
                                    },
                                    onWorldBook = {
                                        selectConversationCharacter()
                                        pushRoute(MigrationRoute.WorldBook)
                                    },
                                    onLexicon = {
                                        selectConversationCharacter()
                                        lexiconInitialDiaryTitle = null
                                        lexiconInitialSection = null
                                        lexiconInitialFavoriteId = null
                                        pushRoute(MigrationRoute.Lexicon)
                                    },
                                    onMemory = {
                                        selectConversationCharacter()
                                        personalMemory = true
                                        pushRoute(MigrationRoute.Memory)
                                    },
                                    onOpenGame = { gameId ->
                                        // A new explicit invitation supersedes the previous saved entry.
                                        gamesUiStateHolder.removeState("games-$gameLaunchGeneration")
                                        initialGameId = gameId
                                        gameLaunchGeneration += 1
                                        pushRoute(MigrationRoute.Games)
                                    },
                                )
                                }
                            }
                        }
                    }

                    if (route != MigrationRoute.ChatDetail) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            when (route) {
                                MigrationRoute.Home -> MigrationHomeV2(
                                    onOpen = { target ->
                                        if (startupReady) openDesktopTarget(target)
                                        else {
                                            pendingStartupConversation = null
                                            pendingStartupRoute = target
                                            if (target.opensDuringStartup || target == MigrationRoute.Chat) {
                                                routeStack = listOf(MigrationRoute.Home.name, target.name)
                                            }
                                        }
                                    },
                                    onOpenConversation = { id ->
                                        if (chatDataReady || startupReady) openConversation(id)
                                        else {
                                            pendingStartupRoute = null
                                            pendingStartupConversation = id
                                            routeStack = listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name)
                                        }
                                    },
                                    startupReady = startupReady,
                                )

                                MigrationRoute.Chat -> if (chatDataReady || startupReady) MigratedChatHubScreenV2(
                                    onBack = ::popRoute,
                                    runtimeReady = startupReady,
                                    onOpenConversation = { id ->
                                        // Chat metadata is already ready; never consume a tap
                                        // while unrelated model and peripheral stores warm.
                                        openConversation(id)
                                    },
                                    onCharacterSettings = { characterId ->
                                        selectedCharacterId = characterId
                                        pushRoute(MigrationRoute.CharacterSettings)
                                    },
                                    onCreateCharacter = { pushRoute(MigrationRoute.CharacterCreate) },
                                    onWorldBook = { characterId ->
                                        selectedCharacterId = characterId
                                        pushRoute(MigrationRoute.WorldBook)
                                    },
                                    onOpenSettings = { pushRoute(MigrationRoute.Settings) },
                                ) else StartupPageLoading("聊天", "正在读取本地会话", ::popRoute)

                                MigrationRoute.CharacterCreate -> CharacterCreateScreen(
                                    onBack = ::popRoute,
                                    onCreated = { characterId ->
                                        selectedCharacterId = characterId
                                        replaceTop(MigrationRoute.CharacterSettings)
                                    },
                                )

                                MigrationRoute.CharacterSettings -> CharacterSettingsScreenV2(
                                    characterId = selectedCharacterId,
                                    onBack = ::popRoute,
                                    onDeleted = {
                                        selectedCharacterId = ""
                                        selectedConversationId = ""
                                        chatSessionStarted = false
                                        routeStack = listOf(MigrationRoute.Home.name, MigrationRoute.Chat.name)
                                    },
                                )

                                MigrationRoute.Memory -> CharacterMemoryFeatureScreen(
                                    onBack = ::popRoute,
                                    personalCharacterId = selectedCharacterId.takeIf { personalMemory },
                                )
                                // Old saved navigation stacks may still contain CoreMemory.
                                // Keep routing it into the Memory page without a desktop icon.
                                MigrationRoute.CoreMemory -> CharacterMemoryFeatureScreen(
                                    onBack = ::popRoute,
                                    personalCharacterId = null,
                                    startInCore = true,
                                )
                                MigrationRoute.Lexicon -> when (CharacterRecordDestination.fromLegacy(
                                    lexiconInitialSection, lexiconInitialDiaryTitle, lexiconInitialFavoriteId)) {
                                    CharacterRecordDestination.Memory, CharacterRecordDestination.Timeline ->
                                        MemoryFeatureScreen(onBack = ::popRoute, personalCharacterId = selectedCharacterId,
                                            startInTimeline = CharacterRecordDestination.fromLegacy(lexiconInitialSection) ==
                                                CharacterRecordDestination.Timeline)
                                    CharacterRecordDestination.Schedule -> ScheduleFeatureScreen(
                                        onBack = ::popRoute, initialCharacterId = selectedCharacterId, personal = true)
                                    else -> LexiconFeatureScreenV2(
                                        onBack = ::popRoute, initialCharacterId = selectedCharacterId,
                                        initialDiaryTitle = lexiconInitialDiaryTitle,
                                        initialSectionName = lexiconInitialSection,
                                        initialFavoriteEntryId = lexiconInitialFavoriteId,
                                        personal = true)
                                }
                                MigrationRoute.WorldBook -> CharacterWorldBookScreenV2(
                                    initialCharacterId = selectedCharacterId,
                                    onBack = ::popRoute,
                                )
                                MigrationRoute.SelfPreface -> SelfPrefaceScreen(
                                    onBack = ::popRoute,
                                    openPomodoroRequest = openPomodoroRequest,
                                    onPomodoroVisibilityChanged = { pomodoroFocusVisible = it },
                                )
                                MigrationRoute.Performance -> if (diagnosticsReady) {
                                    OptimizedPerformanceFeatureScreen(::popRoute)
                                } else StartupPageLoading("性能监测", "正在读取本地日志", ::popRoute)
                                MigrationRoute.Health -> HealthFeatureScreen(::popRoute)
                                MigrationRoute.PersonalLedger -> PersonalLedgerScreen(::popRoute)
                                MigrationRoute.Reading -> StarWishTheaterApp(
                                    onBack = ::popRoute,
                                    initialReadingTarget = readingInitialTitle,
                                    characterId = selectedCharacterId,
                                )
                                MigrationRoute.Scroll -> StarWishScrollApp(onBack = ::popRoute, characterId = selectedCharacterId)
                                MigrationRoute.Theater -> StarWishTheaterApp(onBack = ::popRoute, characterId = selectedCharacterId)
                                MigrationRoute.Wishes -> StarWishTheaterApp(onBack = ::popRoute, characterId = selectedCharacterId)
                                MigrationRoute.Study -> SelfPrefaceScreen(onBack = ::popRoute)
                                MigrationRoute.Schedule -> ScheduleFeatureScreen(
                                    onBack = ::popRoute,
                                    initialCharacterId = selectedCharacterId,
                                    personal = routeStack.contains(MigrationRoute.ChatDetail.name),
                                )
                                MigrationRoute.Meeting -> {
                                    // Retire the duplicate meeting map. Legacy chat entry points
                                    // open the existing 3D world, not a second location database.
                                    LaunchedEffect(meetingInviteCharacterId, meetingInvitationId) {
                                        val intent = Intent(context, com.jiacimu.lulu.games.PrivateWanderActivity::class.java)
                                        if (!meetingInviteCharacterId.isNullOrBlank()) {
                                            intent.putExtra("wander_invite_role", meetingInviteCharacterId)
                                            intent.putExtra("wander_invite_id", meetingInvitationId.orEmpty())
                                        }
                                        context.startActivity(intent)
                                        // Clear only what was pending for this navigation. The actual
                                        // invitation stays pending until a verified 3D arrival.
                                        meetingInviteCharacterId = null
                                        meetingInvitationText = null
                                        meetingInviteLocation = null
                                        meetingInvitationId = null
                                        popRoute()
                                    }
                                }
                                MigrationRoute.Games -> gamesUiStateHolder.SaveableStateProvider("games-$gameLaunchGeneration") {
                                    LuluGamesAppV2(
                                        onBack = {
                                            gamesUiStateHolder.removeState("games-$gameLaunchGeneration")
                                            initialGameId = null
                                            gameLaunchGeneration += 1
                                            popRoute()
                                        },
                                        initialGameId = initialGameId,
                                    )
                                }
                                MigrationRoute.ApocalypseSurvival -> ApocalypseSurvivalAppV5(
                                    gameStore = LuluGames.store,
                                    onBack = ::popRoute,
                                )
                                MigrationRoute.Guide -> guideUiStateHolder.SaveableStateProvider("guide") {
                                    LuluOnboardingGuideScreen(onBack = ::popRoute, onOpen = ::pushRoute)
                                }
                                MigrationRoute.Music -> ListenTogetherMusicLibrary(::popRoute)
                                MigrationRoute.Settings -> LuluSettingsHomeScreen(::popRoute, startupReady)
                                MigrationRoute.Appearance -> LuluAppearanceScreen(::popRoute)
                                // Playground is opened as an Activity from the
                                // desktop and is never pushed as a screen, so
                                // it renders nothing here; the branch exists
                                // only to keep this when exhaustive.
                                MigrationRoute.ViduLab -> ViduLabScreen(::popRoute)
                                MigrationRoute.Playground -> Unit
                                MigrationRoute.ChatDetail -> Unit
                            }
                        }
                    }

                    if (startupReady) {
                    // Drawn above every route, including Theater, Games and Study.
                    LuluAppearanceTheme(LuluAppearanceCatalog.builtIns.first(), scope = "Phone") {
                        InAppCallRuntimeOverlay(onOpenSettings = {
                            LuluCallWindowController.minimize()
                            if (route != MigrationRoute.Settings) pushRoute(MigrationRoute.Settings)
                        })
                    }

                    // Frequent timer ticks are scoped to the overlay itself,
                    // not to the root navigator or every visible scrolling screen.
                    LuluAppearanceTheme(LuluAppearanceCatalog.builtIns.first(), scope = "Pomodoro") {
                        PomodoroRuntimeOverlay(
                            focusVisible = pomodoroFocusVisible,
                            onOpen = ::openActivePomodoro,
                        )
                    }

                    // The owner can keep this compact room while visiting Settings,
                    // Music, the desktop or another Lulu page. Its MediaPlayer is
                    // owned here, not by chat composition or route lifetime.
                    val activeMusicRoom = SharedMusicWindowController.room
                    if (activeMusicRoom != null) {
                        key(activeMusicRoom.conversationId) {
                            ListenTogetherRoom(
                                conversationId = activeMusicRoom.conversationId,
                                characterId = activeMusicRoom.characterId,
                                characterName = activeMusicRoom.characterName,
                                characterAvatarUri = activeMusicRoom.characterAvatarUri,
                                onOpenMusic = {
                                    if (route != MigrationRoute.Music) pushRoute(MigrationRoute.Music)
                                },
                                onClose = { SharedMusicWindowController.close() },
                            )
                        }
                    }

                    // Message previews must be the last overlay: phone and timer
                    // surfaces can otherwise cover the banner on other Lulu pages.
                    CharacterMessageHeadsUp { conversationId ->
                        openConversation(conversationId)
                    }
                    }
                }
            }
            }
        }
    }
}

/**
 * Foreground companion-message heads-up. Outside Lulu, Android's HIGH channel
 * owns system banners; inside Lulu, the same durably delivered message briefly
 * appears above the current page without requesting draw-over-other-apps access.
 */
@Composable
private fun CharacterMessageHeadsUp(onOpen: (String) -> Unit) {
    val banner by CharacterMessageNotifications.inAppBanner.collectAsState()
    val current = banner
    LaunchedEffect(current?.messageId) {
        if (current != null) {
            delay(5_500)
            CharacterMessageNotifications.dismissInApp(current.messageId)
        }
    }
    if (current != null) {
        Surface(
            modifier = Modifier.fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clickable {
                    CharacterMessageNotifications.dismissInApp(current.messageId)
                    onOpen(current.conversationId)
                },
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFFF9FCFB),
            shadowElevation = 12.dp,
        ) {
            Row(
                modifier = Modifier.padding(start = 14.dp, top = 7.dp, bottom = 7.dp, end = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LuluProfileAvatar(
                    imageUri = current.avatarUri,
                    fallback = current.avatarText.ifBlank { current.title.take(1) },
                    size = 42,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(current.title,
                        color = Color(0xFF234A40), fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(current.text, color = Color(0xFF32433E),
                        fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = {
                    CharacterMessageNotifications.dismissInApp(current.messageId)
                }) {
                    Icon(Icons.Outlined.Close, contentDescription = "收起消息横幅",
                        tint = Color(0xFF657772))
                }
            }
        }
    }
}

/**
 * An active timer updates at 500–1000ms intervals. Collecting those rapidly
 * changing stores in LuluMigrationRootAppV2 invalidated the entire navigation
 * tree during a fling, including chat/worldbook LazyColumns.
 * Keep the same scheduler and mini-window; isolate only their composition.
 */
@Composable
private fun PomodoroRuntimeOverlay(
    focusVisible: Boolean,
    onOpen: () -> Unit,
) {
    val pomodoroCompanion by PomodoroCompanionSessions.store.state.collectAsState()
    val soundContext = LocalContext.current
    val background by CompanionSystemMiniWindows.background.collectAsState()
    LaunchedEffect(background, pomodoroCompanion.countdownRunning, pomodoroCompanion.countdownEndAtEpochMillis) {
        if (background) return@LaunchedEffect
        while (PomodoroCompanionSessions.store.state.value.countdownRunning) {
            delay(500)
            if (PomodoroCompanionSessions.syncCountdownClock()) break
            // Start AND end are distinct clock transitions; no counting required.
            PomodoroCompanionSessions.syncMicroRestClockEvent()?.let { cue ->
                PomodoroMicroRestChime.play(soundContext, cue)
            }
        }
    }
    LaunchedEffect(background, pomodoroCompanion.countUpRunning, pomodoroCompanion.countUpAnchorEpochMillis) {
        if (background) return@LaunchedEffect
        while (PomodoroCompanionSessions.store.state.value.countUpRunning) {
            delay(1_000)
            PomodoroCompanionSessions.syncCountUpClock()
        }
    }
    val active = pomodoroCompanion.activeSessionId.isNotBlank() &&
        !pomodoroCompanion.completionHandled
    if (active && !focusVisible && !background) {
        PomodoroMiniWindow(
            companion = pomodoroCompanion,
            onOpen = onOpen,
            onPauseResume = {
                if (pomodoroCompanion.timerMode == PomodoroTimerMode.CountUp)
                    PomodoroCompanionSessions.toggleCountUp()
                else PomodoroCompanionSessions.toggleCountdown()
            },
            onEnd = {
                PomodoroCompanionSessions.finishActiveSession()
            },
        )
    }
}

/** Live voice-session updates are presentation-local. Reading every voice
 * phase in the root used to recompose unrelated scrollable pages during calls.
 */
@Composable
private fun InAppCallRuntimeOverlay(onOpenSettings: () -> Unit) {
    val currentCall by LuluVoiceCallSession.state.collectAsState()
    val callExpanded by LuluCallWindowController.expanded.collectAsState()
    val background by CompanionSystemMiniWindows.background.collectAsState()
    if (background) return
    LuluCallFloatingWindow(modifier = Modifier.fillMaxSize())
    if (callExpanded && currentCall.hasSession && currentCall.phase != CallPhase.Ended) {
        LuluVoiceCallScreen(
            conversationId = currentCall.conversationId,
            characterId = currentCall.characterId,
            characterName = currentCall.characterName,
            onDismiss = LuluCallWindowController::minimize,
            onOpenSettings = onOpenSettings,
        )
    }
}


/** Read the actual local conversation immediately; do not invoke model/device
 * side effects until their essential stores are initialized. The same route
 * upgrades to the ordinary chat screen automatically, without a second tap. */
@Composable
private fun WarmingChatHistory(conversationId: String, onBack: () -> Unit) {
    val conversations by MigratedDomainStores.chat.conversations.collectAsState()
    val messages by MigratedDomainStores.chat.messages(conversationId).collectAsState()
    val recent = remember(messages) { messages.takeLast(30) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("返回", Modifier.clickable(onClick = onBack).padding(8.dp),
                color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Text(conversations.firstOrNull { it.id == conversationId }?.title.orEmpty(),
                style = MaterialTheme.typography.titleMedium)
        }
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(recent.size) { index ->
                val message = recent[recent.lastIndex - index]
                val owner = message.sender == com.jiacimu.lulu.data.LuluChatMessage.Sender.User
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (owner) Arrangement.End else Arrangement.Start) {
                    Surface(shape = RoundedCornerShape(14.dp),
                        color = if (owner) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.widthIn(max = 300.dp)) {
                        Text(qqForwardContextText(message.content), Modifier.padding(12.dp),
                            color = if (owner) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Text("聊天服务正在就绪，历史消息可先查看。",
            Modifier.fillMaxWidth().padding(16.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
