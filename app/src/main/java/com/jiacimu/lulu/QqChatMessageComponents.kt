package com.jiacimu.lulu

import com.jiacimu.lulu.design.luluCssStyle
import com.jiacimu.lulu.design.cssColor
import com.jiacimu.lulu.design.cssFontSize
import com.jiacimu.lulu.design.luluCssDecor
import com.jiacimu.lulu.design.LuluAlertDialog as AlertDialog

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Reply
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.design.LocalLuluAppearance
import com.jiacimu.lulu.design.isJournal
import com.jiacimu.lulu.data.LuluGroupChat
import com.jiacimu.lulu.data.ReadingChatReceiptFormatter
import com.jiacimu.lulu.data.MeetingExperienceStore
import com.jiacimu.lulu.data.MeetingInvitationStatus
import com.jiacimu.lulu.data.WorldLifeEpisodeStore
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import com.jiacimu.lulu.system.LuluSharedWebLinks
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QqMessageRow(
    message: LuluChatMessage,
    characterName: String,
    characterAvatarUri: String?,
    characterLabel: String,
    showCharacterName: Boolean,
    repliedMessageContent: String?,
    showAvatar: Boolean,
    showTime: Boolean,
    userAvatar: String,
    userAvatarUri: String?,
    onCharacterAvatarClick: () -> Unit,
    onLongClick: () -> Unit,
    onSwipeReply: () -> Unit,
    onAcceptGame: (String) -> Unit,
    walletPeerId: String? = null,
) {
    val context = LocalContext.current
    // The chat screen has already projected recalled messages out of its
    // visible list. Never scan the entire message history for every visible
    // bubble on each lazy-list measure/recomposition (quadratic while scrolling).
    if (message.sender == LuluChatMessage.Sender.System) {
        QqSystemReceiptRow(message)
        return
    }

    val mine = message.sender == LuluChatMessage.Sender.User
    val giftRef = remember(message.content, mine, walletPeerId, message.authorCharacterId) {
        if (!mine && walletPeerId != null && (message.authorCharacterId == null || message.authorCharacterId == walletPeerId))
            com.jiacimu.lulu.data.WorkshopHtmlWorks.giftRef(message.content) else null
    }
    val songFile = remember(message.content, message.sender, message.onBehalfByOwner) {
        RoleSongChatCard.messageFileName(message)
    }
    val walletCard = remember(message.id, message.content, walletPeerId) {
        walletPeerId?.let { peer -> com.jiacimu.lulu.data.WorldEconomyChatReceipt.resolve(context, message.content,
            if (mine) "user" else "role:$peer", if (mine) "role:$peer" else "user") }
    }
    val bubbleStyle = qqBubbleStyle(mine)
    val forwardBundle = remember(message.content) { decodeQqForwardedChat(message.content) }
    val xhsShare = remember(message.content) { decodeQqXhsSharedNote(message.content) }
    val shoppingLink = remember(message.content) { decodeQqShoppingProductLink(message.content) }
    var xhsOpen by remember(message.id) { mutableStateOf(false) }
    var forwardOpen by remember(message.id) { mutableStateOf(false) }
    val gameInvite = remember(message.content, mine, forwardBundle) {
        if (mine || forwardBundle != null || xhsShare != null || shoppingLink != null) null else parseGameInvite(message.content)
    }
    val worldInvite = remember(message.content, mine, forwardBundle) {
        if (mine || forwardBundle != null || xhsShare != null || shoppingLink != null) null else parseWorldInvite(message.content)
    }
    val visibleContent = remember(message.content, gameInvite, worldInvite, forwardBundle, xhsShare, shoppingLink, giftRef, songFile) {
        when {
            songFile != null || giftRef != null || forwardBundle != null || xhsShare != null || shoppingLink != null -> ""
            gameInvite != null -> gameInvite.message
            worldInvite != null -> worldInvite.message
            else -> stripCharacterReplyDirective(message.content)
        }
    }
    val sharedLinks = remember(visibleContent, message.voiceNote, gameInvite, worldInvite) {
        if (message.voiceNote || gameInvite != null || worldInvite != null || decodeQqChatImage(visibleContent) != null)
            LuluSharedWebLinks.Message(visibleContent, emptyList())
        else LuluSharedWebLinks.project(visibleContent)
    }
    val bubbles = remember(sharedLinks, mine, gameInvite, worldInvite, forwardBundle, xhsShare, shoppingLink) {
        when {
            forwardBundle != null || xhsShare != null || shoppingLink != null -> emptyList()
            // Old invitation records contain prose after the payload. Restore it as
            // a real, untruncated chat bubble ahead of the card.
            gameInvite != null -> splitCharacterBubbles(gameInvite.message)
            worldInvite != null -> emptyList()
            mine -> listOf(sharedLinks.text)
            message.voiceNote -> listOf(sharedLinks.text)
            else -> splitCharacterBubbles(sharedLinks.text)
        }
    }
    val density = LocalDensity.current
    val triggerPx = remember(density) { with(density) { 58.dp.toPx() } }
    val maxDragPx = remember(density) { with(density) { 92.dp.toPx() } }
    var swipeOffset by remember(message.id) { mutableFloatStateOf(0f) }
    val timeText = remember(message.createdAt) {
        message.createdAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    Box(Modifier.fillMaxWidth()) {
        if (swipeOffset < -6f) {
            Row(
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Outlined.Reply, null, Modifier.size(19.dp), tint = if (-swipeOffset >= triggerPx) QqInk else QqMuted)
                Text("引用", fontSize = 11.sp, color = if (-swipeOffset >= triggerPx) QqInk else QqMuted)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().offset { IntOffset(swipeOffset.roundToInt(), 0) }.pointerInput(message.id) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val shouldReply = -swipeOffset >= triggerPx
                        swipeOffset = 0f
                        if (shouldReply) onSwipeReply()
                    },
                    onDragCancel = { swipeOffset = 0f },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        swipeOffset = (swipeOffset + dragAmount).coerceIn(-maxDragPx, 0f)
                    },
                )
            },
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                Modifier.width(44.dp).padding(top = if (!mine && showCharacterName && showAvatar) 8.dp else 0.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (!mine && showAvatar) {
                    QqAvatar(
                        characterName.take(1).ifBlank { "露" },
                        44,
                        characterAvatarUri,
                        Modifier.combinedClickable(
                            onClick = onCharacterAvatarClick,
                            onDoubleClick = {
                                MigratedDomainStores.chat.appendSystemMessage(message.conversationId, "[戳一戳] 你戳了戳$characterLabel。")
                            },
                        ),
                    )
                }
            }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                if (!mine && showCharacterName && showAvatar) {
                    Text(characterLabel, color = QqMuted, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp, bottom = 3.dp))
                }
                if (worldInvite != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        WorldInviteMessageCard(
                            worldInvite,
                            onAccept = {
                                context.startActivity(
                                    Intent(context, MigrationActivity::class.java)
                                        .putExtra("open_route", MigrationRoute.Meeting.name)
                                        .putExtra("open_character_id", worldInvite.characterId)
                                        .putExtra("open_meeting_invitation_text", worldInvite.message)
                                        .putExtra("open_meeting_location", worldInvite.location)
                                        .putExtra("open_meeting_invitation_id", worldInvite.invitationId),
                                )
                            },
                            onReject = {
                                worldInvite.invitationId.takeIf(String::isNotBlank)?.let { MeetingExperienceStore.rejectInvitation(it) }
                            },
                            modifier = bubbleModifier,
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                }
                if (xhsShare != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        QqXhsSharedNoteCard(
                            note = xhsShare,
                            modifier = bubbleModifier,
                            onDetails = { xhsOpen = true },
                            onLongClick = onLongClick,
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                }
                if (shoppingLink != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        QqSharedWebLinkCard(shoppingLink.url, bubbleModifier, caption = shoppingLink.caption,
                            verifiedMerchant = shoppingLink.merchant, onLongClick = onLongClick)
                    }
                    Spacer(Modifier.height(5.dp))
                }
                if (forwardBundle != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        QqForwardedChatCard(
                            forwardBundle,
                            bubbleModifier.combinedClickable(onClick = { forwardOpen = true }, onLongClick = onLongClick),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                }
                if (giftRef != null && walletPeerId != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        WorkshopGiftCard(walletPeerId, giftRef, bubbleModifier, onLongClick)
                    }
                }
                if (songFile != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        RoleSongPlayCard(RoleSongChatPlayback.target(message, walletPeerId), bubbleModifier, onLongClick)
                    }
                }
                if (walletCard != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        WorldMoneyCard(walletCard, bubbleModifier, onLongClick)
                    }
                }
                (if (walletCard != null) emptyList() else bubbles).filter(String::isNotBlank).forEachIndexed { index, bubble ->
                    val isLastBubble = index == bubbles.lastIndex
                    MessageLineWithTime(
                        mine, showTime && isLastBubble && sharedLinks.links.isEmpty() && gameInvite == null,
                        timeText, qqBubbleAlignment(mine, bubbleStyle),
                    ) { bubbleModifier ->
                        val journal = LocalLuluAppearance.current.isJournal()
                        val bubbleContent: @Composable () -> Unit = {
                            Column {
                                repliedMessageContent?.let { quoted ->
                                    Surface(
                                        color = if (mine) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.78f),
                                        shape = RoundedCornerShape(8.dp),
                                    ) {
                                        Text(
                                            quoted,
                                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
                                            color = if (mine && !journal) QqMineInk.copy(alpha = 0.72f) else QqMuted,
                                            fontSize = 11.sp,
                                            maxLines = 2,
                                        )
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                                QqBubbleText(bubble, mine, bubbleStyle, voiceNote = message.voiceNote)
                                if (message.favorite && isLastBubble) {
                                    Spacer(Modifier.height(4.dp))
                                    Text("★ 已收藏", color = if (mine && !journal) Color.White.copy(alpha = 0.68f) else QqMuted, fontSize = 10.sp)
                                }
                            }
                        }
                        if (message.voiceNote) {
                            // Keep the voice control compact even when the automatic transcript is long.
                            // Both surfaces belong to this one message, retaining its reply/long-press/time.
                            Column(bubbleModifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                QqVoicePlaybackBar(message.id, mine, onLongClick)
                                QqTextBubble(mine, bubbleStyle, onLongClick = onLongClick, content = bubbleContent)
                            }
                        } else {
                            QqTextBubble(mine, bubbleStyle, bubbleModifier, onLongClick, bubbleContent)
                        }
                    }
                    if (!isLastBubble || sharedLinks.links.isNotEmpty()) Spacer(Modifier.height(3.dp))
                }
                if (gameInvite != null) {
                    MessageLineWithTime(mine, showTime, timeText) { bubbleModifier ->
                        GameInviteMessageCard(gameInvite, characterName, { onAcceptGame(gameInvite.gameId) }, bubbleModifier)
                    }
                    Spacer(Modifier.height(5.dp))
                }
                sharedLinks.links.forEachIndexed { index, link ->
                    val last = index == sharedLinks.links.lastIndex
                    MessageLineWithTime(mine, showTime && last, timeText) { bubbleModifier ->
                        QqSharedWebLinkCard(link.url, bubbleModifier, title = link.title, onLongClick = onLongClick)
                    }
                    if (!last) Spacer(Modifier.height(5.dp))
                }
            }
            Spacer(Modifier.width(9.dp))
            Box(Modifier.width(44.dp), contentAlignment = Alignment.TopCenter) {
                if (mine && showAvatar) QqAvatar(userAvatar, 44, userAvatarUri)
            }
        }
    }

    if (xhsOpen && xhsShare != null) {
        QqXhsSharedNoteDetail(xhsShare, onDismiss = { xhsOpen = false })
    }
    if (forwardOpen && forwardBundle != null) {
        AlertDialog(
            onDismissRequest = { forwardOpen = false },
            title = { Text(forwardBundle.title, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    forwardBundle.entries.forEach { entry ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.sender, color = QqInk, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Spacer(Modifier.weight(1f))
                                if (entry.timeLabel.isNotBlank()) Text(entry.timeLabel, color = QqMuted, fontSize = 10.sp)
                            }
                            val product = remember(entry.content) { decodeQqShoppingProductLink(entry.content) }
                            val shared = remember(entry.content) { LuluSharedWebLinks.project(entry.content) }
                            if (product != null) {
                                QqSharedWebLinkCard(product.url, caption = product.caption,
                                    verifiedMerchant = product.merchant, onLongClick = onLongClick)
                            } else {
                                if (shared.text.isNotBlank()) Text(shared.text, color = QqInk,
                                    fontSize = 13.sp, lineHeight = 19.sp)
                                shared.links.forEach { link ->
                                    QqSharedWebLinkCard(link.url, title = link.title, onLongClick = onLongClick)
                                }
                            }
                            HorizontalDivider(color = QqBorder)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { forwardOpen = false }) { Text("关闭", color = QqInk) } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QqVoicePlaybackBar(messageId: String, mine: Boolean, onLongClick: () -> Unit) {
    val context = LocalContext.current
    val duration = remember(messageId, mine) {
        if (!mine) null else ChatAutoVoicePlayback.cachedFile(messageId)?.let { file ->
            if (file.extension != "wav" || file.length() <= 44L) null
            else ((file.length() - 44L) / 32_000L).coerceAtLeast(1L)
        }
    }
    val style = luluCssStyle("bubble-voice")
    val ink = style.cssColor("color") ?: if (mine) QqMineInk else QqInk
    Box(
        Modifier.luluCssDecor(
            style, defaultShape = RoundedCornerShape(15.dp),
            defaultBackground = if (mine) QqMine else QqOther,
            defaultBorder = BorderStroke(1.dp, if (mine) QqMine else QqBorder),
        ).width(148.dp).heightIn(min = 44.dp).combinedClickable(
            onClick = {
                val cached = ChatAutoVoicePlayback.hasCached(messageId)
                val accepted = ChatAutoVoicePlayback.replayCached(messageId)
                val notice = when {
                    !accepted && mine -> "这条录音无法播放，原声音频可能已丢失"
                    !accepted -> "语音无法播放，请检查角色语音设置或重试"
                    !cached -> "正在准备语音，生成后自动播放"
                    else -> null
                }
                notice?.let {
                    android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
                }
            }, onLongClick = onLongClick,
        ),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                Icons.Outlined.PlayArrow,
                contentDescription = "播放语音",
                modifier = Modifier.size(23.dp),
                tint = ink,
            )
            Row(
                modifier = Modifier.height(23.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                // Slim vertical waveform bars, rather than a two-line placeholder label.
                listOf(7, 13, 19, 11, 23, 16, 9, 5).forEach { height ->
                    Box(
                        Modifier.width(2.dp).height(height.dp)
                            .background(ink.copy(alpha = 0.80f), RoundedCornerShape(2.dp)),
                    )
                }
            }
            duration?.let {
                Text("${it}s", color = ink.copy(alpha = 0.8f), fontSize = style.cssFontSize() ?: 11.sp)
            }
        }
    }
}

@Composable
internal fun MessageLineWithTime(
    mine: Boolean,
    showTime: Boolean,
    timeText: String,
    alignment: Alignment = if (mine) Alignment.BottomEnd else Alignment.BottomStart,
    content: @Composable (Modifier) -> Unit,
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
        Layout(
            modifier = Modifier.widthIn(max = 300.dp),
            content = {
                content(Modifier.widthIn(max = 300.dp))
                if (showTime) Text(timeText, Modifier.width(38.dp), color = QqMuted, fontSize = 10.sp, maxLines = 1, softWrap = false)
            },
        ) { measurables, constraints ->
            val bubble = measurables.first().measure(constraints.copy(minWidth = 0))
            val time = if (showTime && measurables.size > 1) measurables[1].measure(constraints.copy(minWidth = 0)) else null
            val gapPx = 6.dp.roundToPx()
            val height = maxOf(bubble.height, time?.height ?: 0)
            layout(bubble.width, height) {
                bubble.placeRelative(0, height - bubble.height)
                time?.let { it.placeRelative(if (mine) -it.width - gapPx else bubble.width + gapPx, height - it.height) }
            }
        }
    }
}

@Composable
private fun QqForwardedChatCard(bundle: QqForwardedChatBundle, modifier: Modifier = Modifier) {
    Surface(
        modifier,
        color = Color.White,
        shape = RoundedCornerShape(15.dp),
        border = BorderStroke(1.dp, QqBorder),
        shadowElevation = 0.dp,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(bundle.title, color = QqInk, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(8.dp))
            bundle.entries.take(3).forEach { entry ->
                Text(
                    "${entry.sender}：${entry.content.replace("\n", " ")}",
                    color = QqMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
            }
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = QqBorder)
            Spacer(Modifier.height(7.dp))
            Text("查看 ${bundle.entries.size} 条聊天记录", color = QqMuted, fontSize = 10.sp)
        }
    }
}

private enum class SystemActivityType { Diary, Reading, DigitalHome, MeetingRecord, LifeEpisode, Favorite }
private data class SystemActivityLink(val type: SystemActivityType, val targetTitle: String)
private data class SystemActivityNotice(
    val visibleText: String,
    val link: SystemActivityLink? = null,
    val linkStart: Int = -1,
    val linkEnd: Int = -1,
)

private fun parseSystemActivityNotice(content: String): SystemActivityNotice {
    // Legacy solo game receipts embedded the full battle report. Compact the
    // presentation only; retain their original persisted history.
    val legacyGame = content.trim().removePrefix("[共同活动]").trimStart()
        .removePrefix("[游戏记录]").trimStart()
    if (legacyGame.startsWith("[独自游戏]") ||
        legacyGame.startsWith("[游戏事件|solo-game-")) {
        return SystemActivityNotice("独自玩了游戏")
    }
    val rawVisible = stripRecallReceiptDirective(content)
        .removePrefix("[共同活动]")
        .replace(Regex("\\[世界事件\\|[A-Za-z0-9-]+\\]"), "")
        .replace("真实家具", "家具")
        .replace("程序复核后将这条持续事件标记为已解决", "这处情况已结束")
        .removePrefix("[群成员变更]")
        .removePrefix("[戳一戳]")
        .removePrefix("[撤回]")
        .trim()

    ReadingChatReceiptFormatter.preview(rawVisible)?.let { preview ->
        return SystemActivityNotice(
            visibleText = preview.text,
            link = SystemActivityLink(SystemActivityType.Reading, "reading-record:${preview.recordId}"),
            linkStart = preview.linkStart,
            linkEnd = preview.linkEnd,
        )
    }
    // Older versions posted a separate uncommitted "approached the shelf" bubble for
    // every chapter. Preserve those messages but avoid showing their internal action trace.
    if (rawVisible.contains("尚未读取正文") || rawVisible.contains("正在阅读正文，尚无读后感")) {
        if (rawVisible.contains("书架") && rawVisible.contains("阅读")) {
            return SystemActivityNotice("在书架旁挑选读物")
        }
    }

    Regex("^\\[独处片段\\|([^\\]]+)]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
        .find(rawVisible)
        ?.let { match ->
            val episodeId = match.groupValues[1].trim()
            val visible = match.groupValues[2].trim().ifBlank { "独处了一会儿 · 查看片段" }
            // Current worker says "查看生活小剧场"; older receipts say "查看片段".
            // Locate the actual caption so the clickable link receives its underline.
            val caption = listOf("查看生活小剧场", "查看片段")
                .firstOrNull { visible.contains(it) }
            val start = caption?.let(visible::indexOf) ?: -1
            return SystemActivityNotice(
                visibleText = visible,
                link = SystemActivityLink(SystemActivityType.LifeEpisode, episodeId),
                linkStart = start,
                linkEnd = if (start >= 0) start + (caption?.length ?: 0) else -1,
            )
        }

    Regex("^\\[角色见面\\|([^\\]]+)]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
        .find(rawVisible)
        ?.let { match ->
            val sessionId = match.groupValues[1].trim()
            val visible = match.groupValues[2].trim().ifBlank { "角色们见面了。" }
            val start = visible.indexOf("见面")
            return SystemActivityNotice(
                visibleText = visible,
                link = SystemActivityLink(SystemActivityType.MeetingRecord, sessionId),
                linkStart = start,
                linkEnd = if (start >= 0) start + 2 else -1,
            )
        }

    Regex("^\\[收藏记录\\|([^\\]]+)]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
        .find(rawVisible)?.let { match ->
            val entryId = match.groupValues[1].trim()
            val compact = match.groupValues[2].trim().ifBlank {
                "收藏了一条消息 · 查看收藏"
            }.take(90)
            val start = compact.indexOf("查看收藏")
            return SystemActivityNotice(
                compact, SystemActivityLink(SystemActivityType.Favorite, entryId),
                start, if (start >= 0) start + 4 else -1,
            )
        }
    if (rawVisible.contains("收藏了一条消息")) {
        val compact = "收藏了一条消息 · 查看收藏"
        val start = compact.indexOf("查看收藏")
        return SystemActivityNotice(
            compact, SystemActivityLink(SystemActivityType.Favorite, ""),
            start, start + 4,
        )
    }
    Regex("在自己的家中构建了[“\"]([^”\"]+)[”\"]").find(rawVisible)?.let { match ->
        val itemName = match.groupValues[1].trim()
        val compact = "创建了 $itemName"
        val start = compact.indexOf(itemName)
        return SystemActivityNotice(compact, SystemActivityLink(SystemActivityType.DigitalHome, ""), start, start + itemName.length)
    }
    Regex("把[“\"]([^”\"]+)[”\"]移动到了([^。]*)").find(rawVisible)?.let { match ->
        val itemName = match.groupValues[1].trim()
        val compact = "移动了 $itemName"
        val start = compact.indexOf(itemName)
        return SystemActivityNotice(compact, SystemActivityLink(SystemActivityType.DigitalHome, ""), start, start + itemName.length)
    }
    Regex("从家中移除了[“\"]([^”\"]+)[”\"]").find(rawVisible)?.let { match ->
        val itemName = match.groupValues[1].trim()
        val compact = "移除了 $itemName"
        val start = compact.indexOf(itemName)
        return SystemActivityNotice(compact, SystemActivityLink(SystemActivityType.DigitalHome, ""), start, start + itemName.length)
    }
    if (rawVisible.contains("回到了自己的空中家园")) {
        return SystemActivityNotice("回家了", SystemActivityLink(SystemActivityType.DigitalHome, ""), 0, 3)
    }
    Regex("来到(.+?)的家中串门").find(rawVisible)?.let { match ->
        val targetName = match.groupValues[1].trim()
        val targetId = MigratedDomainStores.characters.settings.value.values
            .firstOrNull { it.displayName == targetName }
            ?.characterId
            .orEmpty()
        val compact = "去了${targetName}的家"
        val start = compact.indexOf(targetName)
        return SystemActivityNotice(compact, SystemActivityLink(SystemActivityType.DigitalHome, targetId), start, compact.length)
    }
    // Old builds pasted full reading reflections in the chat timeline.
    Regex("""(?:读了|阅读了)《+([^》\\n]+)》""").find(rawVisible)?.let { matched ->
        val title = matched.groupValues[1].trim().take(36)
        val chapter = Regex("""第[0-9一二三四五六七八九十百]+章""").find(rawVisible)?.value.orEmpty()
        val compact = "读了《$title》" + (if (chapter.isNotBlank()) " · $chapter" else "") + " · 查看感想"
        val start = compact.indexOf("查看感想")
        return SystemActivityNotice(compact,
            SystemActivityLink(SystemActivityType.Reading, title), start, compact.length)
    }
    if (rawVisible.startsWith("阅读未完成") || rawVisible.startsWith("阅读暂未完成")) {
        val compact = "阅读暂未完成 · 查看书架"
        val start = compact.indexOf("查看书架")
        return SystemActivityNotice(compact,
            SystemActivityLink(SystemActivityType.Reading, ""), start, compact.length)
    }
    if (rawVisible.contains("共享区域云眠原")) {
        return SystemActivityNotice("去了云眠原")
    }

    val visible = if (
        rawVisible.startsWith("刚刚更新了自己的此刻") ||
        rawVisible.startsWith("更新了自己的此刻") ||
        rawVisible.startsWith("刚刚更新了此刻")
    ) {
        "更新了此刻"
    } else {
        rawVisible
    }
    Regex("刚刚写了一篇日记《([^》]+)》").find(visible)?.let { match ->
        val start = visible.indexOf("日记")
        return SystemActivityNotice(
            visible,
            SystemActivityLink(SystemActivityType.Diary, match.groupValues[1].trim()),
            start,
            start + 2,
        )
    }
    Regex("刚刚(?:读了|阅读)《([^》]+)》").find(visible)?.let { match ->
        val start = visible.indexOf('《')
        val end = visible.indexOf('》', start).let { if (it >= 0) it + 1 else -1 }
        return SystemActivityNotice(
            "刚刚读了《${match.groupValues[1].trim()}》",
            SystemActivityLink(SystemActivityType.Reading, match.groupValues[1].trim()),
            start,
            end,
        )
    }
    // Activity receipts are never a second transcript or a pasted executor log.
    // Keep historical raw messages intact; limit only their chat presentation.
    return SystemActivityNotice(compactSystemReceiptText(visible))
}

private fun openSystemActivity(context: Context, message: LuluChatMessage, link: SystemActivityLink) {
    val characterId = MigratedDomainStores.chat.conversations.value
        .firstOrNull { it.id == message.conversationId }
        ?.characterId
        .orEmpty()
    val intent = Intent(context, MigrationActivity::class.java).apply {
        // Keep the originating private conversation beneath the target page so
        // Android Back returns to the exact chat that displayed this receipt.
        if (message.conversationId.isNotBlank()) {
            putExtra("open_conversation_id", message.conversationId)
        }
        when (link.type) {
            SystemActivityType.Diary -> {
                putExtra("open_route", MigrationRoute.Lexicon.name)
                putExtra("open_character_id", characterId)
                putExtra("open_diary_title", link.targetTitle)
            }
            SystemActivityType.Reading -> {
                putExtra("open_route", MigrationRoute.Reading.name)
                putExtra("open_reading_title", link.targetTitle)
            }
            SystemActivityType.DigitalHome -> {
                val targetCharacterId = link.targetTitle.ifBlank { characterId }
                if (targetCharacterId.isNotBlank()) {
                    com.jiacimu.lulu.data.DigitalWorldNavigationStore.requestHome(context, targetCharacterId)
                }
                putExtra("open_route", MigrationRoute.Meeting.name)
            }
            SystemActivityType.MeetingRecord -> {
                com.jiacimu.lulu.data.DigitalWorldNavigationStore.requestMeeting(context, link.targetTitle)
                putExtra("open_route", MigrationRoute.Meeting.name)
            }
            SystemActivityType.LifeEpisode -> {
                com.jiacimu.lulu.data.DigitalWorldNavigationStore.requestEpisode(context, link.targetTitle)
                putExtra("open_route", MigrationRoute.Meeting.name)
            }
            SystemActivityType.Favorite -> {
                putExtra("open_route", MigrationRoute.Lexicon.name)
                putExtra("open_character_id", characterId)
                putExtra("open_lexicon_section", "Favorite")
                link.targetTitle.takeIf(String::isNotBlank)?.let {
                    putExtra("open_favorite_entry_id", it)
                }
            }
        }
    }
    context.startActivity(intent)
}

private data class WorldInviteMessage(
    val characterId: String,
    val location: String,
    val invitationId: String,
    val message: String,
)

private fun parseWorldInvite(content: String): WorldInviteMessage? {
    val match = Regex(
        "^\\[见面邀约\\|([^|\\]]+)(?:\\|([^|\\]]+))?(?:\\|([^\\]]+))?]\\s*(.*)$",
        RegexOption.DOT_MATCHES_ALL,
    ).find(content.trim()) ?: return null
    return WorldInviteMessage(
        match.groupValues[1].trim(),
        match.groupValues[2].trim().ifBlank { "世界入口" },
        match.groupValues[3].trim(),
        match.groupValues[4].trim(),
    ).takeIf { it.characterId.isNotBlank() }
}

@Composable
private fun WorldInviteMessageCard(
    invite: WorldInviteMessage,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val experience by MeetingExperienceStore.state.collectAsState()
    val invitationStatus = invite.invitationId.takeIf(String::isNotBlank)
        ?.let { id -> experience.invitations.firstOrNull { it.id == id }?.status }
    val invitationRecord = invite.invitationId.takeIf(String::isNotBlank)
        ?.let { id -> experience.invitations.firstOrNull { it.id == id } }
    val canRespond = invite.invitationId.isBlank() || invitationStatus == MeetingInvitationStatus.PENDING
    LaunchedEffect(invitationRecord?.id, invitationRecord?.status, invitationRecord?.expiresAt) {
        val record = invitationRecord?.takeIf { it.status == MeetingInvitationStatus.PENDING } ?: return@LaunchedEffect
        val waitMillis = Duration.between(Instant.now(), record.expiresAt).toMillis().coerceAtLeast(0L)
        if (waitMillis > 0L) delay(waitMillis + 100L)
        MeetingExperienceStore.expireInvitations()
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, QqBorder),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier.fillMaxWidth().height(86.dp).background(Color(0xFF8EA7B8)),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(14.dp), color = Color.White.copy(alpha = 0.18f), modifier = Modifier.size(50.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Cloud, null, tint = Color.White) }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("数字世界邀约", color = Color.White.copy(alpha = 0.78f), fontSize = 11.sp)
                        Text("在${invite.location}见面", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (invite.message.isNotBlank()) Text(invite.message, color = QqInk, lineHeight = 20.sp)
                if (canRespond) {
                    Button(
                        onAccept,
                        Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = QqMine, contentColor = Color.White),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(Icons.Outlined.Cloud, null, Modifier.size(19.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("接受邀请，进入世界")
                    }
                    if (invite.invitationId.isNotBlank()) {
                        TextButton(onReject, Modifier.fillMaxWidth()) { Text("这次先不去", color = QqMuted) }
                    }
                } else {
                    Text(
                        when (invitationStatus) {
                            MeetingInvitationStatus.ACCEPTED -> "已接受 · 见面已经开始"
                            MeetingInvitationStatus.REJECTED -> "已婉拒这次邀请"
                            MeetingInvitationStatus.EXPIRED -> "邀请已过期"
                            else -> "邀请已失效"
                        },
                        color = QqMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

internal data class GameInviteMessage(val gameId: String, val title: String, val message: String)

/** Only routes from the actual game hall may produce an actionable invitation. */
internal fun parseGameInvite(content: String): GameInviteMessage? {
    val match = Regex(
        "^\\[游戏邀约\\|([^|\\]]+)\\|([^\\]]+)]\\s*(.*)$",
        RegexOption.DOT_MATCHES_ALL,
    ).find(content.trim()) ?: return null
    val gameId = match.groupValues[1].trim().lowercase()
    // Do not let a stale or malformed message override the real catalogue's title,
    // and never turn an unknown game ID into a seemingly valid launch button.
    val title = com.jiacimu.lulu.games.GameInvitationCatalog.title(gameId) ?: return null
    return GameInviteMessage(gameId, title, match.groupValues[3].trim())
}

@Composable
private fun GameInviteMessageCard(
    invite: GameInviteMessage,
    inviterName: String,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = when (invite.gameId) {
        "block_island" -> Color(0xFF4A8367)
        "relic_escape" -> Color(0xFFAD8755)
        else -> QqMine
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, QqBorder.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = accent.copy(alpha = 0.13f),
                    modifier = Modifier.size(46.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.SportsEsports, null, tint = accent, modifier = Modifier.size(25.dp))
                    }
                }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "${inviterName}邀请你一起玩",
                        color = QqMuted, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        invite.title, color = QqInk, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Button(
                onClick = onAccept,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = QqMine, contentColor = QqMineInk),
                shape = RoundedCornerShape(13.dp),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text("接受并进入", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/**
 * Each persisted character message is already one model-selected bubble.
 * Newlines inside that message are only text layout, never another send event.
 * Splitting them here made a single TTS message appear as multiple chat bubbles.
 */
internal fun splitCharacterBubbles(text: String): List<String> =
    text.replace("\r\n", "\n").trim().takeIf(String::isNotBlank)?.let(::listOf).orEmpty()

@Composable
internal fun QqGroupAvatar(group: LuluGroupChat, size: Int) {
    if (!group.avatarUri.isNullOrBlank()) {
        QqAvatar(group.name.take(1).ifBlank { "群" }, size, group.avatarUri)
    } else {
        Surface(
            Modifier.size(size.dp),
            color = QqOther,
            shape = RoundedCornerShape((size * 0.28f).dp),
            border = BorderStroke(1.dp, QqBorder),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Groups, null, tint = QqInk, modifier = Modifier.size((size * 0.55f).dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QqAvatar(label: String, size: Int, imageUri: String? = null, modifier: Modifier = Modifier) {
    // Every ordinary chat bubble uses a 44dp avatar. It must not subscribe to
    // the character/presence history flows for a dialog which it cannot open.
    if (size != 42) {
        LuluProfileAvatar(imageUri = imageUri, fallback = label, size = size, modifier = modifier)
        return
    }
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val latestPresenceCharacter = remember(label, imageUri, characters) {
        characters.values.firstOrNull { !imageUri.isNullOrBlank() && it.avatarUri == imageUri }
            ?: characters.values.firstOrNull { it.displayName.take(1).ifBlank { "露" } == label }
    }
    var latestPresenceOpen by remember(latestPresenceCharacter?.characterId) { mutableStateOf(false) }
    val avatarModifier = if (latestPresenceCharacter == null) modifier else modifier.combinedClickable(
        onClick = {
            CompanionPresenceStore.clearMessageAnchor()
            latestPresenceOpen = true
        },
        onLongClick = {},
    )
    LuluProfileAvatar(imageUri = imageUri, fallback = label, size = size, modifier = avatarModifier)
    if (latestPresenceOpen && latestPresenceCharacter != null) {
        QqAvatarPresenceDialog(latestPresenceCharacter.characterId, latestPresenceCharacter.displayName) {
            latestPresenceOpen = false
        }
    }
}

/** Read the expensive history flows only while a presence dialog is visible. */
@Composable
internal fun QqAvatarPresenceDialog(
    characterId: String,
    characterName: String,
    messageAnchor: com.jiacimu.lulu.data.CompanionPresenceMessageAnchor? = null,
    onDismiss: () -> Unit,
) {
    val presenceStates by CompanionPresenceStore.states.collectAsState()
    val presenceHistories by CompanionPresenceStore.histories.collectAsState()
    CompanionPresenceDialog(
        characterName = characterName,
        state = presenceStates[characterId],
        history = presenceHistories[characterId].orEmpty(),
        onDismiss = onDismiss,
        characterIdOverride = characterId,
        messageAnchor = messageAnchor,
    )
}

@Composable
internal fun QqSystemReceiptRow(message: LuluChatMessage) {
    val context = LocalContext.current
        val incidentId = remember(message.content) {
            Regex("\\[世界事件\\|([A-Za-z0-9-]+)\\]").find(message.content)?.groupValues?.get(1)
        }
        var showEventHistory by remember(message.id) { mutableStateOf(false) }
        var showReceiptDetails by remember(message.id) { mutableStateOf(false) }
        var selectedLifeEpisodeId by remember(message.id) { mutableStateOf<String?>(null) }
        var episodeUnavailable by remember(message.id) { mutableStateOf(false) }
        val notice = remember(message.content) { parseSystemActivityNotice(message.content) }
        val hasDetails = notice.link == null && incidentId == null &&
            notice.visibleText != message.content.trim().removePrefix("[共同活动]").trim()
        if (showReceiptDetails) {
            AlertDialog(
                onDismissRequest = { showReceiptDetails = false },
                title = { Text("执行详情") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                        Text(message.content, fontSize = 13.sp, lineHeight = 20.sp)
                    }
                },
                confirmButton = { TextButton(onClick = { showReceiptDetails = false }) { Text("关闭") } },
            )
        }

        fun openReceiptLink(link: SystemActivityLink) {
            if (link.type == SystemActivityType.LifeEpisode) {
                // Opening a saved story is a local read, not another generated scene
                // or an Activity relaunch. This also works when Chat is already open.
                WorldLifeEpisodeStore.initialize(context)
                if (WorldLifeEpisodeStore.find(link.targetTitle) != null) {
                    selectedLifeEpisodeId = link.targetTitle
                } else {
                    episodeUnavailable = true
                }
            } else {
                openSystemActivity(context, message, link)
            }
        }
        selectedLifeEpisodeId?.let { id ->
            WorldLifeEpisodeStore.find(id)?.let { episode ->
                WorldLifeEpisodeFullscreenDialog(episode, onClose = { selectedLifeEpisodeId = null })
            }
        }
        if (episodeUnavailable) {
            AlertDialog(
                onDismissRequest = { episodeUnavailable = false },
                title = { Text("片段暂不可查看") },
                text = { Text("这条活动记录指向的原始片段已不存在，可能被删除或旧版未保存。活动通知本身不会自动生成新片段。") },
                confirmButton = {
                    TextButton(onClick = { episodeUnavailable = false }) { Text("知道了") }
                },
            )
        }
        if (showEventHistory && incidentId != null) {
            val history = SharedExperienceTimeline.all(message.authorCharacterId ?: MigratedDomainStores.chat.conversations.value.firstOrNull { it.id == message.conversationId }?.characterId.orEmpty())
                .filter { it.id.startsWith("world-fact-$incidentId-") }
            AlertDialog(
                onDismissRequest = { showEventHistory = false },
                title = { Text("生活记录") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        history.forEach { event ->
                            Text(event.occurredAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("M/d HH:mm")) + "  " + event.content)
                        }
                        if (history.isEmpty()) Text(notice.visibleText)
                    }
                },
                confirmButton = { TextButton(onClick = { showEventHistory = false }) { Text("收起") } },
            )
        }
        val receiptTime = remember(message.createdAt) {
            message.createdAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
        }
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                // Entire receipt is the hit target: the tiny green substring is
                // only a visual affordance and must not be the sole tap area.
                modifier = Modifier.fillMaxWidth(.86f).then(
                    when {
                        notice.link != null -> Modifier.clickable { openReceiptLink(notice.link) }
                        incidentId != null -> Modifier.clickable { showEventHistory = true }
                        hasDetails -> Modifier.clickable { showReceiptDetails = true }
                        else -> Modifier
                    }
                ),
                color = Color(0xFFF5F5F5),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.5.dp, Color(0xFFE2E2E2)),
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        receiptTime,
                        color = Color(0xFF777777),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text("·", color = Color(0xFF9A9A9A), fontSize = 10.sp)
                    if (notice.link == null) {
                        Text(
                            notice.visibleText + if (incidentId != null) "  · 查看经过" else "",
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color(0xFF3F3F3F),
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                        )
                        if (hasDetails) Text("›", fontSize = 12.sp, color = QqMuted)
                    } else {
                        val annotated = remember(notice) {
                            buildAnnotatedString {
                                append(notice.visibleText)
                                if (notice.linkStart in 0 until notice.visibleText.length && notice.linkEnd > notice.linkStart) {
                                    addStyle(
                                        SpanStyle(
                                            color = Color(0xFF437965),
                                            fontWeight = FontWeight.SemiBold,
                                            textDecoration = TextDecoration.Underline,
                                        ),
                                        notice.linkStart,
                                        notice.linkEnd.coerceAtMost(length),
                                    )
                                }
                            }
                        }
                        Text(
                            text = annotated,
                            modifier = Modifier.weight(1f),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(
                                color = Color(0xFF3F3F3F),
                                fontSize = 10.5.sp,
                                lineHeight = 15.sp,
                            ),
                        )
                    }
                }
            }
        }

}

/** One cheap probe per mounted card or open menu. The tap always checks again. */
@Composable
internal fun rememberRoleSongAudio(target: RoleSongChatPlayback.Target?): MutableState<Boolean?> {
    val context = LocalContext.current.applicationContext
    val available = remember(context, target) { mutableStateOf<Boolean?>(if (target == null) false else null) }
    LaunchedEffect(context, target) {
        if (target != null) available.value = RoleSongChatPlayback.available(context, target)
    }
    return available
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoleSongPlayCard(target: RoleSongChatPlayback.Target?, modifier: Modifier, onLongClick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val available = rememberRoleSongAudio(target)
    var preparing by remember(target) { mutableStateOf(false) }
    Surface(
        modifier = modifier.combinedClickable(enabled = !preparing, onLongClick = onLongClick, onClick = {
            if (target != null && available.value == true) {
                preparing = true
                scope.launch {
                    try {
                        val played = RoleSongChatPlayback.play(context, target)
                        available.value = played
                        if (!played) android.widget.Toast.makeText(context, RoleSongChatPlayback.Unavailable,
                            android.widget.Toast.LENGTH_SHORT).show()
                    } finally {
                        preparing = false
                    }
                }
            }
        }),
        shape = RoundedCornerShape(15.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val ready = available.value == true
            Icon(Icons.Outlined.PlayArrow, contentDescription = if (ready) "播放原创歌曲" else null,
                tint = if (ready) MaterialTheme.colorScheme.onSurfaceVariant else QqMuted)
            Column {
                Text("原创歌曲", style = MaterialTheme.typography.titleSmall)
                Text(when {
                    preparing -> "准备播放…"
                    ready -> "点击播放 · 可重听"
                    available.value == null -> "检查本机音频…"
                    else -> RoleSongChatPlayback.Unavailable
                }, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
