package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import com.jiacimu.lulu.design.LuluCssPageScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.jiacimu.lulu.design.LuluColors
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * An owner's inspection window into an existing person's phone.
 * This is a projection, not another chat store or a second character runtime.
 * Only actual delivered private mail, owner↔character chats and member group
 * chats appear. The owner never writes invented messages into a person's inbox.
 */
internal data class InspectedThread(
    val key: String,
    val title: String,
    val lastText: String,
    val updatedAt: Instant,
    val conversationId: String? = null,
    val peerId: String? = null,
    val isGroup: Boolean = false,
)

internal fun inspectedThreads(
    roleId: String,
    conversations: List<LuluConversation>,
    mail: List<ResidentDirectMessage>,
    names: Map<String, String>,
    ownerContactName: String = "主人",
    activeCharacterIds: Set<String>? = null,
): List<InspectedThread> {
    if (roleId.isBlank()) return emptyList()
    val existing = conversations.mapNotNull { chat ->
        val group = chat.groupChat
        if (group != null && group.members.none { it.characterId == roleId }) return@mapNotNull null
        if (group == null && chat.characterId != roleId) return@mapNotNull null
        InspectedThread(
            key = "chat:${chat.id}",
            title = group?.name ?: ownerContactName,
            lastText = chat.lastMessage,
            updatedAt = chat.updatedAt,
            conversationId = chat.id,
            isGroup = group != null,
        )
    }
    val native = mail.asSequence()
        .filter { it.fromId == roleId || it.toId == roleId }
        .groupBy { if (it.fromId == roleId) it.toId else it.fromId }
        .mapNotNull { (peer, messages) ->
            if (activeCharacterIds != null && peer.startsWith("resident:") && peer !in activeCharacterIds) return@mapNotNull null
            val last = messages.maxByOrNull(ResidentDirectMessage::createdAt) ?: return@mapNotNull null
            InspectedThread(
                key = "mail:$peer",
                title = names[peer] ?: peer,
                lastText = last.displayContent,
                updatedAt = last.createdAt,
                peerId = peer,
            )
        }
    return (existing + native).sortedByDescending(InspectedThread::updatedAt)
}

/** Keep a role's independent private remark without hiding a change to the
 * owner's real profile name. Both message and contact lists use this projection. */
internal fun inspectedOwnerContactName(privateRemark: String, ownerProfileName: String): String {
    val profile = ownerProfileName.trim().ifBlank { "主人" }
    val remark = privateRemark.trim()
    return when {
        remark.isBlank() || remark == profile -> profile
        else -> "$remark（$profile）"
    }
}

/** A one-to-one chat in this hub is with the OWNER, not a peer in the
 * digital-character registry. Group and native mail have separate sources. */
internal fun inspectedThreadAvatarUri(
    thread: InspectedThread,
    ownerAvatarUri: String?,
    peerAvatarUri: String?,
    groupAvatarUri: String?,
): String? = when {
    thread.isGroup -> groupAvatarUri
    thread.conversationId != null -> ownerAvatarUri
    else -> peerAvatarUri
}

internal fun inspectedChatMessageIsMine(
    roleId: String,
    conversation: LuluConversation,
    message: LuluChatMessage,
): Boolean = message.sender == LuluChatMessage.Sender.Character &&
    (message.authorCharacterId ?: conversation.characterId.takeIf { conversation.groupChat == null }) == roleId

private val InspectedDate = DateTimeFormatter.ofPattern("M/d HH:mm")
private fun inspectedTime(time: Instant): String =
    InspectedDate.format(time.atZone(ZoneId.systemDefault()))

/** A chat-scoped inspection never falls back to a different phone, even after deletion. */
internal fun inspectedPhoneRole(initialRoleId: String?, selectedRoleId: String,
                               availableRoleIds: List<String>): String =
    if (initialRoleId != null) initialRoleId.takeIf { it in availableRoleIds }.orEmpty()
    else selectedRoleId.takeIf { it in availableRoleIds } ?: availableRoleIds.firstOrNull().orEmpty()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneInspectionScreen(initialRoleId: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val people by MigratedDomainStores.characters.settings.collectAsState()
    val allChats by MigratedDomainStores.chat.conversations.collectAsState()
    val posts by MomentsStore.posts.collectAsState()
    val lifeStates by CharacterLifeStore.states.collectAsState()
    val friendsRevision by MomentFriendAccess.revisions.collectAsState()
    val names = remember(people) { people.mapValues { it.value.displayName } }
    val roleOptions = remember(people) {
        people.values.sortedWith(
            compareBy<CharacterSettings> { it.characterId.startsWith("resident:") }
                .thenBy(CharacterSettings::displayName)
        )
    }
    var roleId by rememberSaveable(initialRoleId) { mutableStateOf(initialRoleId.orEmpty()) }
    val actualRole = inspectedPhoneRole(initialRoleId, roleId, roleOptions.map { it.characterId })
    val identity = people[actualRole]
    val ownPhoneLife = remember(actualRole, lifeStates) { CharacterLifeStore.state(actualRole) }
    val appearance = ownPhoneLife.optJSONObject("phoneAppearance")
    val coverPreset = appearance?.optString("momentsCover", "night").orEmpty().ifBlank { "night" }
    val coverPhotoPostId = appearance?.optString("momentsPhotoPostId").orEmpty()
    val coverPhoto = if (coverPreset == "photo") posts.firstOrNull {
        it.id == coverPhotoPostId && it.authorCharacterId == actualRole
    }?.imageUri else null
    var phoneApp by rememberSaveable(initialRoleId) { mutableStateOf("home") }
    var phoneTab by rememberSaveable(initialRoleId) { mutableIntStateOf(0) }
    var showMessageFavorites by rememberSaveable(initialRoleId) { mutableStateOf(false) }
    // Preserve state restored from the earlier desktop where QQ tabs were
    // mistakenly separate apps. Navigate to the same content inside chat.
    LaunchedEffect(phoneApp) {
        when (phoneApp) {
            "moments" -> { phoneTab = 2; phoneApp = "messages" }
            "favorites" -> {
                phoneTab = 3
                showMessageFavorites = true
                phoneApp = "messages"
            }
            "profile" -> { phoneTab = 3; phoneApp = "messages" }
        }
    }
    var selectedThreadKey by rememberSaveable(initialRoleId) { mutableStateOf<String?>(null) }
    var rolesExpanded by remember { mutableStateOf(false) }
    var pinRevision by remember { mutableIntStateOf(0) }
    var menuThreadKey by remember { mutableStateOf<String?>(null) }
    val prefs = remember(context) {
        context.getSharedPreferences("lulu_phone_inspection_ui_v1", Context.MODE_PRIVATE)
    }
    val pinned = remember(actualRole, pinRevision) {
        prefs.getStringSet("pins:$actualRole", emptySet()).orEmpty().toSet()
    }
    val mailRevision by ResidentSocialMailbox.revisions.collectAsState()
    var mailReady by remember { mutableStateOf(false) }
    val roleMomentUnread by produceState(initialValue = 0, actualRole, posts, friendsRevision, mailReady) {
        value = if (mailReady && actualRole.isNotBlank()) withContext(Dispatchers.IO) {
            CharacterPhoneInbox.unreadCount(actualRole)
        } else 0
    }
    val mail by produceState<List<ResidentDirectMessage>>(
        initialValue = emptyList(), actualRole, mailRevision, mailReady,
    ) {
        value = if (mailReady && actualRole.isNotBlank()) withContext(Dispatchers.IO) {
            ResidentSocialMailbox.historyForInspection(actualRole)
        } else emptyList()
    }
    val ownerProfilePrefs = remember(context) {
        context.getSharedPreferences("lulu_user_profile", Context.MODE_PRIVATE)
    }
    // Profile editing lives on the owner's chat page. A role's phone must
    // refresh from that SAME saved profile even when the inspection UI stays open.
    val ownerProfileRevision = remember { mutableIntStateOf(0) }
    DisposableEffect(ownerProfilePrefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf("display_name", "avatar_text", "avatar_uri")) {
                ownerProfileRevision.intValue += 1
            }
        }
        ownerProfilePrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { ownerProfilePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val userName = remember(ownerProfileRevision.intValue) {
        ownerProfilePrefs.getString("display_name", "我").orEmpty().ifBlank { "我" }
    }
    val userAvatar = remember(ownerProfileRevision.intValue) {
        ownerProfilePrefs.getString("avatar_text", "我").orEmpty().ifBlank { "我" }.take(2)
    }
    val userAvatarUri = remember(ownerProfileRevision.intValue) {
        ownerProfilePrefs.getString("avatar_uri", null)
    }
    val privateRemark = ownPhoneLife.optJSONObject("socialNames")?.optString("userRemark").orEmpty()
    val ownerContactName = inspectedOwnerContactName(privateRemark, userName)
    val threads = remember(phoneApp, actualRole, allChats, mail, names, people, pinned, ownerContactName) {
        if (phoneApp != "messages") emptyList()
        else inspectedThreads(actualRole, allChats, mail, names, ownerContactName, activeCharacterIds = people.keys)
            .sortedWith(compareByDescending<InspectedThread> { it.key in pinned }
                .thenByDescending(InspectedThread::updatedAt))
    }
    val selectedThread = threads.firstOrNull { it.key == selectedThreadKey }
        ?: selectedThreadKey?.takeIf { it.startsWith("mail:") }
            ?.removePrefix("mail:")?.takeIf { peer ->
                peer in people && ResidentSocialMailbox.canContact(actualRole, peer)
            }?.let { peer ->
                InspectedThread(
                    key = "mail:$peer", title = names[peer] ?: "好友",
                    lastText = "", updatedAt = Instant.EPOCH, peerId = peer,
                )
            }
    val visiblePosts = remember(phoneApp, phoneTab, posts, actualRole, friendsRevision, mailReady) {
        if (phoneApp != "messages" || phoneTab != 2 || !mailReady) emptyList()
        else MomentFriendAccess.visiblePosts(actualRole, posts).sortedByDescending { it.createdAt }
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val availableFriends = remember(phoneApp, phoneTab, actualRole, friendsRevision, people, mailReady) {
        if (phoneApp != "messages" || phoneTab != 1 || !mailReady) emptyList()
        else people.values.filter { it.characterId != actualRole &&
            MomentFriendAccess.areFriends(actualRole, it.characterId)
        }.sortedBy(CharacterSettings::displayName)
    }


    fun goBack() {
        when {
            phoneApp == "messages" && showMessageFavorites -> showMessageFavorites = false
            selectedThreadKey != null && phoneApp == "messages" -> selectedThreadKey = null
            phoneApp != "home" -> phoneApp = "home"
            else -> onBack()
        }
    }
    BackHandler { goBack() }

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            ResidentSocialMailbox.initialize(context)
            CharacterPhoneInbox.initialize(context)
            MomentFriendAccess.initialize(context)
        }
        mailReady = true
    }

    // Inspecting a character's phone is read-only navigation. No page-opening
    // or tab-switching event is sent to the character's psychological intake:
    // browsing a list does not prove a feeling, relationship intention or need
    // for an extra model wake. Real messages, social actions, profile edits and
    // user-avatar changes retain their own authoritative event routes.

    if (actualRole.isBlank()) {
        LuluCssScaffold(
            cssPage = "PhoneInspection",
            topBar = { MigratedChatTopBar(title = "查手机", onBack = onBack) },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("该角色的手机暂不可查看", color = QqMuted)
            }
        }
        return
    }

    if (phoneApp == "messages" && showMessageFavorites) {
        LexiconFeatureScreenV2(
            onBack = { showMessageFavorites = false },
            initialCharacterId = actualRole,
            personal = true,
            favoritesOnly = true,
        )
        return
    }

    if (phoneApp == "screen") {
        RolePhoneLiveScreen(
            roleId = actualRole,
            roleName = identity?.displayName ?: "角色",
            onBack = { phoneApp = "home" },
        )
        return
    }

    if (phoneApp == "calendar") {
        ScheduleFeatureScreen(
            onBack = { phoneApp = "home" },
            initialCharacterId = actualRole,
            personal = true,
        )
        return
    }

    LuluCssScaffold(
        cssPage = "PhoneInspection",
        containerColor = if (phoneApp == "messages") QqPage else MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (phoneApp == "messages" && selectedThread != null && !showMessageFavorites) {
                LuluCssTopAppBar(
                    centered = true,
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!selectedThread.isGroup) {
                                LuluProfileAvatar(
                                    imageUri = if (selectedThread.peerId != null) people[selectedThread.peerId]?.avatarUri
                                        else userAvatarUri,
                                    fallback = selectedThread.title.take(1), size = 42,
                                )
                                Spacer(Modifier.width(9.dp))
                            }
                            Text(selectedThread.title, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold)
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = ::goBack) { Icon(Icons.Outlined.ArrowBack, "返回") }
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = QqHeader),
                )
            } else {
                MigratedChatTopBar(
                    title = when (phoneApp) {
                        "home" -> "查手机"
                        "messages" -> if (showMessageFavorites) "我的收藏" else "聊天"
                        "album" -> "相册"
                        "observations" -> "屏幕记录"
                        "browser" -> "浏览器"
                        "memos" -> "备忘录"
                        "works" -> "创造工坊"
                        "wallet" -> "钱包"
                        "activity" -> "行动记录"
                        else -> "查手机"
                    },
                    onBack = ::goBack,
                    actions = {
                        if (phoneApp == "home" && initialRoleId == null) Box {
                            TextButton(onClick = { rolesExpanded = true },
                                enabled = roleOptions.isNotEmpty()) {
                                Text(names[actualRole] ?: "选择手机", maxLines = 1)
                                Icon(Icons.Outlined.ExpandMore, null)
                            }
                            DropdownMenu(expanded = rolesExpanded,
                                onDismissRequest = { rolesExpanded = false }) {
                                roleOptions.forEach { person ->
                                    DropdownMenuItem(
                                        text = { Text(person.displayName +
                                            if (person.characterId.startsWith("resident:")) " · 居民" else "") },
                                        onClick = {
                                            roleId = person.characterId
                                            phoneTab = 0
                                            selectedThreadKey = null
                                            rolesExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (phoneApp == "messages" && selectedThread != null && !showMessageFavorites) {
                RolePhoneOnBehalfComposer(
                    roleName = identity?.displayName ?: "角色",
                    roleId = actualRole, thread = selectedThread,
                    onSend = { text ->
                        runCatching {
                            rolePhoneSendOnBehalf(actualRole, selectedThread, text, allChats)
                        }.onFailure { error ->
                            scope.launch { snackbar.showSnackbar(error.message ?: "发送失败") }
                        }.isSuccess
                    },
                )
            } else if (phoneApp == "messages" && selectedThread == null && !showMessageFavorites) {
                ChatHubV2Navigation(
                    selectedTab = phoneTab.coerceIn(0, 3),
                    labels = RolePhoneChatTabs,
                    badgeCounts = mapOf(2 to roleMomentUnread),
                    onSelect = { phoneTab = it },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (actualRole.isBlank()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("还没有可以查看手机的数字人物", color = QqMuted)
                }
            } else if (phoneApp == "home") {
                RolePhoneDesktop(
                    roleName = identity?.displayName ?: "角色",
                    avatarUri = identity?.avatarUri,
                    momentUnread = roleMomentUnread,
                    onOpen = { app ->
                        selectedThreadKey = null
                        showMessageFavorites = false
                        phoneTab = 0
                        phoneApp = app
                    },
                )
            } else if (phoneApp == "wallet") {
                WorldWalletScreen("role:$actualRole", identity?.displayName ?: "角色")
            } else if (phoneApp == "album") {
                RolePhoneAlbum(actualRole)
            } else if (phoneApp == "observations") {
                RolePhoneAlbum(actualRole, observationsOnly = true)
            } else if (phoneApp == "browser") {
                RolePhoneBrowserHistory(actualRole)
            } else if (phoneApp == "works") {
                RoleWorkshopWorks(actualRole, publishedOnly = false)
            } else if (phoneApp == "memos") {
                RolePhoneMemoScreen(actualRole)
            } else if (phoneApp == "activity") {
                Column(Modifier.fillMaxSize()
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())
                    .padding(horizontal = 16.dp)) {
                    RolePhoneActivitySection(actualRole)
                }
            } else if (phoneApp == "messages" && selectedThread != null) {
                if (selectedThread.conversationId != null) {
                    val original = allChats.firstOrNull { it.id == selectedThread.conversationId }
                    if (original != null) {
                        val history by MigratedDomainStores.chat.messages(original.id).collectAsState()
                        InspectedOriginalChat(
                            roleId = actualRole,
                            conversation = original,
                            messages = history.filter { it.status == LuluChatMessage.Status.Sent },
                            names = names,
                            userName = UserProfileContext.displayLabel(),
                            ownerAvatarUri = userAvatarUri,
                            avatars = people.mapValues { it.value.avatarUri },
                        )
                    }
                } else {
                    InspectedNativeChat(
                        roleId = actualRole,
                        messages = mail.filter {
                            (it.fromId == actualRole && it.toId == selectedThread.peerId) ||
                                (it.toId == actualRole && it.fromId == selectedThread.peerId)
                        },
                        names = names,
                        avatars = people.mapValues { it.value.avatarUri },
                    )
                }
            } else if (phoneApp == "messages" && phoneTab == 0) {
                LazyColumn(
                    contentPadding = PaddingValues(top = 12.dp, bottom = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    item("phone-heading") {
                        RolePhoneHeading("消息", "${threads.size} 个会话", Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                    }
                    if (threads.isEmpty()) item("phone-empty") {
                        RolePhoneEmpty(Icons.Outlined.ChatBubbleOutline, "还没有聊天", "实际送达的会话会出现在这里。")
                    }
                    items(threads, key = InspectedThread::key) { thread ->
                        val chat = allChats.firstOrNull { it.id == thread.conversationId }
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)) {
                            ChatHubV2ConversationRow(
                                title = thread.title,
                                preview = thread.lastText,
                                updatedAt = thread.updatedAt,
                                avatarText = thread.title.take(1).ifBlank { "聊" },
                                avatarUri = inspectedThreadAvatarUri(
                                    thread, userAvatarUri, people[thread.peerId]?.avatarUri,
                                    chat?.groupChat?.avatarUri,
                                ),
                                isGroup = thread.isGroup,
                                pinned = thread.key in pinned,
                                unreadCount = 0,
                                statusText = when {
                                    chat?.groupChat?.ownerIncluded == false &&
                                        chat.groupChat?.creatorCharacterId == actualRole -> "我建的群"
                                    chat?.groupChat?.ownerIncluded == false -> "好友邀请"
                                    thread.isGroup -> "群聊"
                                    else -> ""
                                },
                                statusOnline = false,
                                onOpen = { selectedThreadKey = thread.key },
                                onMore = { menuThreadKey = thread.key },
                            )
                            DropdownMenu(expanded = menuThreadKey == thread.key,
                                onDismissRequest = { menuThreadKey = null }) {
                                DropdownMenuItem(
                                    text = { Text(if (thread.key in pinned) "取消置顶" else "置顶") },
                                    leadingIcon = { Icon(Icons.Outlined.PushPin, null) },
                                    onClick = {
                                        val next = pinned.toMutableSet().apply {
                                            if (!add(thread.key)) remove(thread.key)
                                        }
                                        if (prefs.edit().putStringSet("pins:$actualRole", next).commit())
                                            pinRevision++
                                        menuThreadKey = null
                                    },
                                )
                            }
                        }
                    }
                }
            } else if (phoneApp == "messages" && phoneTab == 1) {
                LazyColumn(contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item("friends-heading") {
                        RolePhoneHeading("联系人", "${availableFriends.size + if (MomentFriendAccess.areFriends(actualRole, MomentFriendAccess.OWNER)) 1 else 0} 位好友",
                            Modifier.padding(bottom = 6.dp))
                    }
                    if (MomentFriendAccess.areFriends(actualRole, MomentFriendAccess.OWNER)) {
                        item("owner-friend") {
                            Box(Modifier.clickable {
                                allChats.firstOrNull { it.groupChat == null && it.characterId == actualRole }
                                    ?.let { selectedThreadKey = "chat:${it.id}" }
                            }) {
                            ChatHubV2Card {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    ChatHubV2Avatar(userAvatar, 50, userAvatarUri)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(ownerContactName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Text("好友", fontSize = 12.sp, color = QqMuted)
                                    }
                                }
                            }
                            }
                        }
                    }
                    items(availableFriends, key = CharacterSettings::characterId) { friend ->
                        Box(Modifier.clickable {
                            selectedThreadKey = "mail:${friend.characterId}"
                        }) {
                            ChatHubV2Card {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                ChatHubV2Avatar(friend.displayName.take(1), 50, friend.avatarUri)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(friend.displayName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                    Text("好友", fontSize = 12.sp, color = QqMuted)
                                }
                            }
                            }
                        }
                    }
                    if (availableFriends.isEmpty() &&
                        !MomentFriendAccess.areFriends(actualRole, MomentFriendAccess.OWNER)) {
                        item { RolePhoneEmpty(Icons.Outlined.Person, "还没有确认的好友", "已确认的好友会出现在联系人列表。") }
                    }
                }
            } else if (phoneApp == "messages" && phoneTab == 2) {
                LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                    item("moments-header") {
                        MomentsHeader(
                            userName = identity?.displayName ?: "角色",
                            userAvatar = identity?.displayName?.take(1).orEmpty().ifBlank { "角" },
                            userAvatarUri = identity?.avatarUri,
                            coverUri = coverPhoto,
                            signature = ownPhoneLife.optJSONObject("socialNames")
                                ?.optString("selfNickname").orEmpty().ifBlank { "生活正在发生" },
                            coverPalette = rolePhoneCoverPalette(coverPreset),
                            onCoverClick = {}, onSignatureClick = {},
                            editable = false,
                        )
                    }
                    if (visiblePosts.isEmpty()) {
                        item("moments-empty") {
                            RolePhoneEmpty(Icons.Outlined.Collections, "还没有好友动态", "新的可见动态会出现在这里。")
                        }
                    } else {
                        items(visiblePosts, key = MomentPost::id) { post ->
                            MomentPostCard(
                                post = post,
                                userName = userName, userAvatar = userAvatar,
                                userAvatarUri = userAvatarUri,
                                characterNames = names,
                                viewerId = actualRole,
                                allowDelete = false, allowComment = false,
                                onLike = {
                                    if (!MomentsStore.toggleInspectedCharacterLike(post.id, actualRole)) {
                                        scope.launch {
                                            snackbar.showSnackbar("操作未成功：可能已不是好友")
                                        }
                                    }
                                },
                                onComment = {}, onCallCharacters = {},
                                onReply = { _, _ -> }, onRetryImageUnderstanding = {},
                                onDelete = {},
                            )
                        }
                    }
                }
            } else if (phoneApp == "messages" && phoneTab == 3) {
                RolePhoneMyPage(
                    roleId = actualRole,
                    roleName = identity?.displayName ?: "角色",
                    roleAvatarUri = identity?.avatarUri,
                    onFavorites = { showMessageFavorites = true },
                )
            }
        }
    }
}

/** A user-triggered real send, attributed in the original evidence timeline to
 * the owner's intervention. Never route a forged action through the character's
 * autonomy planner or claim that the person decided to send it. */
internal fun rolePhoneSendOnBehalf(
    roleId: String, thread: InspectedThread, raw: String,
    conversations: List<LuluConversation>,
): String {
    require(roleId.isNotBlank()) { "先选择角色的手机" }
    val words = raw.trim()
    require(words.isNotBlank()) { "请填写消息" }
    if (thread.conversationId == null) {
        val recipient = thread.peerId.orEmpty()
        val sent = ResidentSocialMailbox.send(
            roleId, recipient, words, author = "owner-on-behalf",
        )
        return sent.id
    }
    val conversation = conversations.firstOrNull { it.id == thread.conversationId }
        ?: error("原会话已不存在")
    val members = conversation.groupChat?.members?.map { it.characterId }
    if (members == null) require(conversation.characterId == roleId) {
        "这不是当前角色的私聊"
    } else require(roleId in members) { "这位角色并未加入这个群" }
    val sent = MigratedDomainStores.chat.appendCharacterMessage(
        conversation.id, words, roleId, onBehalfByOwner = true,
    )
    // The message itself persists the origin and projects one single actual
    // timeline event for all participants. No duplicate synthetic audit event.
    return sent.id
}

@Composable
private fun RolePhoneOnBehalfComposer(
    roleName: String, roleId: String, thread: InspectedThread,
    onSend: (String) -> Boolean,
) {
    var draft by rememberSaveable(roleId, thread.key) { mutableStateOf("") }
    Surface(color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.AutoAwesome, null, tint = LuluColors.Muted,
                    modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text("主人代${roleName}发送", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("发送消息…") }, maxLines = 4,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(20.dp),
                )
                Button(
                    onClick = { if (onSend(draft)) draft = "" },
                    enabled = draft.isNotBlank(),
                ) { Text("发送") }
            }
        }
    }
}

/** Skin presets are purely presentation; saved selection is role-owned in CharacterLifeStore. */
internal fun rolePhoneCoverPalette(preset: String): List<Color> = when (preset) {
    "sky" -> listOf(Color(0xFF436A98), Color(0xFF7EA5C7), Color(0xFFCEE3ED))
    "forest" -> listOf(Color(0xFF264E40), Color(0xFF628E75), Color(0xFFC9DDCB))
    "rose" -> listOf(Color(0xFF784F68), Color(0xFFBD8FA7), Color(0xFFF5D5DE))
    "ocean" -> listOf(Color(0xFF133A56), Color(0xFF38748A), Color(0xFF8EBEC5))
    "sunset" -> listOf(Color(0xFF674660), Color(0xFFD18E80), Color(0xFFF6D6AC))
    else -> listOf(Color(0xFF1F2329), Color(0xFF59616C), Color(0xFFC9CED2))
}

@Composable
private fun RolePhoneMyPage(
    roleId: String, roleName: String, roleAvatarUri: String?,
    onFavorites: () -> Unit,
) {
    val lifeStates by CharacterLifeStore.states.collectAsState()
    val life = remember(roleId, lifeStates) { CharacterLifeStore.state(roleId) }
    val socialName = life.optJSONObject("socialNames")
        ?.optString("selfNickname").orEmpty().ifBlank { roleName }
    val personaRevision by com.jiacimu.lulu.data.CharacterDevelopmentStore.revisions.collectAsState()
    val personaEvidenceRevision by com.jiacimu.lulu.data.SharedExperienceTimeline.revisions.collectAsState()
    val profile = remember(roleId, lifeStates, personaRevision, personaEvidenceRevision) {
        com.jiacimu.lulu.data.CharacterDevelopmentStore.effectiveProfile(roleId)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item("identity") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    ChatHubV2Avatar(socialName.take(1).ifBlank { "角" }, 72, roleAvatarUri)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(socialName, fontSize = 25.sp, lineHeight = 31.sp, fontWeight = FontWeight.SemiBold)
                        Text("个人名片", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item("favorites") {
            Surface(
                onClick = onFavorites,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.StarOutline, null)
                    Spacer(Modifier.width(12.dp))
                    Text("我的收藏", fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    Icon(Icons.Outlined.ChevronRight, null)
                }
            }
        }
        val remark = life.optJSONObject("socialNames")?.optString("userRemark").orEmpty()
        if (remark.isNotBlank()) item("remark") {
            ChatHubV2Card {
                Text("给主人的备注", color = LuluColors.Muted, fontSize = 12.sp)
                Text(remark, fontSize = 16.sp)
            }
        }
        val bio = profile?.optString("summary").orEmpty()
        if (bio.isNotBlank()) item("bio") {
            ChatHubV2Card {
                Text("个人介绍", color = LuluColors.Muted, fontSize = 12.sp)
                Text(bio)
            }
        }
    }
}

internal data class InspectedChatRow(
    val message: LuluChatMessage,
    val speaker: String,
    val avatarUri: String?,
    val detail: String = "",
    val walletFrom: String = "",
    val walletTo: String = "",
)

@Composable
private fun InspectedOriginalChat(
    roleId: String,
    conversation: LuluConversation,
    messages: List<LuluChatMessage>,
    names: Map<String, String>,
    userName: String,
    ownerAvatarUri: String?,
    avatars: Map<String, String?>,
) {
    val rows = messages.map { message ->
        val senderId = message.authorCharacterId
            ?: conversation.characterId.takeIf { conversation.groupChat == null }
        val mine = inspectedChatMessageIsMine(roleId, conversation, message)
        val speaker = when (message.sender) {
            LuluChatMessage.Sender.User -> userName
            LuluChatMessage.Sender.System -> "系统"
            LuluChatMessage.Sender.Character -> senderId?.let(names::get) ?: "群成员"
        }
        InspectedChatRow(
            message.copy(sender = when {
                message.sender == LuluChatMessage.Sender.System -> LuluChatMessage.Sender.System
                mine -> LuluChatMessage.Sender.User
                else -> LuluChatMessage.Sender.Character
            }, authorCharacterId = if (message.sender == LuluChatMessage.Sender.User) null else senderId),
            speaker,
            if (message.sender == LuluChatMessage.Sender.User) ownerAvatarUri else senderId?.let(avatars::get),
            listOfNotNull("主人代发".takeIf { message.onBehalfByOwner },
                "语音消息 · 自动转写".takeIf { message.voiceNote }).joinToString(" · "),
            walletFrom = if (conversation.groupChat != null) "" else if (message.sender == LuluChatMessage.Sender.User) "user" else "role:$roleId",
            walletTo = if (conversation.groupChat != null) "" else if (message.sender == LuluChatMessage.Sender.User) "role:$roleId" else "user",
        )
    }
    InspectedChatRows(rows, conversation.groupChat?.showMemberNames == true)
}

internal fun inspectedNativeRows(
    roleId: String,
    messages: List<ResidentDirectMessage>,
    names: Map<String, String>,
    avatars: Map<String, String?>,
): List<InspectedChatRow> =
    messages.filter { it.fromId == roleId || it.toId == roleId }.map { letter ->
        InspectedChatRow(
            LuluChatMessage(id = letter.id, conversationId = "native-mail",
                sender = if (letter.fromId == roleId) LuluChatMessage.Sender.User else LuluChatMessage.Sender.Character,
                content = letter.content, createdAt = letter.createdAt,
                authorCharacterId = letter.fromId, replyBatchId = letter.batchId),
            names[letter.fromId] ?: letter.fromId, avatars[letter.fromId],
            if (letter.author == "owner-on-behalf") "主人代发" else "",
            walletFrom = "role:${letter.fromId}", walletTo = "role:${letter.toId}",
        )
    }

@Composable
private fun InspectedNativeChat(
    roleId: String,
    messages: List<ResidentDirectMessage>,
    names: Map<String, String>,
    avatars: Map<String, String?>,
) {
    InspectedChatRows(inspectedNativeRows(roleId, messages, names, avatars), false)
}

@Composable
private fun InspectedChatRows(rows: List<InspectedChatRow>, showNames: Boolean) {
    val walletContext = androidx.compose.ui.platform.LocalContext.current
    val preferences by LuluAppPreferencesStore.state.collectAsState()
    val visibleRows = remember(rows) { rows.filterNot { isPrivateWorldObservationNotice(it.message) } }
    if (visibleRows.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("暂无消息", color = QqMuted)
        }
        return
    }
    LuluCssPageScope(if (showNames) "GroupChat" else "ChatDetail") {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            reverseLayout = true,
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            itemsIndexed(visibleRows.asReversed(), key = { _, row -> row.message.id }) { index, row ->
                val message = row.message
                val originalIndex = visibleRows.lastIndex - index
                val previous = visibleRows.getOrNull(originalIndex - 1)?.message
                val next = visibleRows.getOrNull(originalIndex + 1)?.message
                if (previous == null || !sameChatDate(previous.createdAt, message.createdAt)) {
                    QqChatDateDivider(message.createdAt)
                }
                val groupStart = previous == null || !sameQqMessageGroup(previous, message)
                val groupEnd = next == null || !sameQqMessageGroup(message, next)
                val mine = message.sender == LuluChatMessage.Sender.User
                if (message.sender == LuluChatMessage.Sender.System) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(message.content, color = QqMuted, fontSize = 12.sp)
                    }
                } else {
                    val image = remember(message.content) { decodeQqChatImage(message.content) }
                    val timeText = remember(message.createdAt) {
                        message.createdAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
                    }
                    val moneyCard = remember(message.id, message.content, row.walletFrom, row.walletTo) {
                        if (row.walletFrom.isBlank() || row.walletTo.isBlank()) null else
                            com.jiacimu.lulu.data.WorldEconomyChatReceipt.resolve(walletContext, message.content, row.walletFrom, row.walletTo)
                    }
                    if (moneyCard != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                            WorldMoneyCard(moneyCard, onLongClick = {})
                        }
                    } else if (image != null) {
                        QqChatImageRow(image = image, mine = mine,
                            characterName = row.speaker, characterAvatarUri = row.avatarUri,
                            userAvatar = row.speaker.take(1), userAvatarUri = row.avatarUri,
                            showAvatar = groupStart, repliedMessageContent = null,
                            timeText = timeText.takeIf { preferences.showMessageTimestamps && groupEnd },
                            onCharacterAvatarClick = {}, onLongClick = {})
                    } else {
                        val style = qqBubbleStyle(mine)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                            Box(Modifier.width(44.dp), contentAlignment = Alignment.TopCenter) {
                                if (!mine && groupStart) QqAvatar(row.speaker.take(1), 44, row.avatarUri)
                            }
                            Spacer(Modifier.width(9.dp))
                            Column(Modifier.weight(1f),
                                horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                                if (!mine && showNames && groupStart) {
                                    Text(row.speaker, color = QqMuted, fontSize = 11.sp,
                                        modifier = Modifier.padding(start = 4.dp, bottom = 3.dp))
                                }
                                MessageLineWithTime(mine, preferences.showMessageTimestamps && groupEnd,
                                    timeText, qqBubbleAlignment(mine, style)) { modifier ->
                                    QqTextBubble(mine, style, modifier) {
                                        QqBubbleText(stripCharacterReplyDirective(message.content), mine, style, message.voiceNote)
                                    }
                                }
                            }
                            Spacer(Modifier.width(9.dp))
                            Box(Modifier.width(44.dp), contentAlignment = Alignment.TopCenter) {
                                if (mine && groupStart) QqAvatar(row.speaker.take(1), 44, row.avatarUri)
                            }
                        }
                    }
                    if (row.detail.isNotBlank()) Text(row.detail, color = QqMuted, fontSize = 10.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 54.dp),
                        textAlign = if (mine) androidx.compose.ui.text.style.TextAlign.End else androidx.compose.ui.text.style.TextAlign.Start)
                }
            }
        }
    }
}
