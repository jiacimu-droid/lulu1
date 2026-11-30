package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One chat app mirrors the owner's four-tab hub; other apps remain standalone. */
internal val RolePhoneChatTabs = listOf("消息", "好友", "朋友圈", "我的")

/** A launchable home, not a second system phone or an unverified virtual screen. */
private data class RolePhoneApp(
    val route: String, val label: String, val icon: ImageVector, val tint: Color,
)

private val RolePhoneApps = listOf(
    RolePhoneApp("wallet", "钱包", Icons.Outlined.AccountBalanceWallet, Color(0xFFB08746)),
    RolePhoneApp("album", "相册", Icons.Outlined.PhotoLibrary, Color(0xFF8D7193)),
    RolePhoneApp("observations", "屏幕记录", Icons.Outlined.Collections, Color(0xFF588E91)),
    RolePhoneApp("memos", "备忘录", Icons.Outlined.Description, Color(0xFFB08746)),
    RolePhoneApp("works", "创造工坊", Icons.Outlined.AutoStories, Color(0xFF8D7193)),
    RolePhoneApp("calendar", "日程", Icons.Outlined.EventNote, Color(0xFF6083AD)),
    RolePhoneApp("activity", "行动记录", Icons.Outlined.History, Color(0xFF69858F)),
)
private val RolePhoneDock = listOf(
    RolePhoneApp("messages", "消息", Icons.Outlined.ChatBubbleOutline, Color(0xFF598B76)),
    RolePhoneApp("browser", "浏览器", Icons.Outlined.TravelExplore, Color(0xFF637FAA)),
    RolePhoneApp("screen", "操作现场", Icons.Outlined.PhoneAndroid, Color(0xFF65727F)),
)

/** Routes exposed by the phone home; internal QQ tabs must never become desktop apps. */
internal val RolePhoneDesktopRoutes: Set<String>
    get() = (RolePhoneApps + RolePhoneDock).map { it.route }.toSet()

@Composable
internal fun RolePhoneDesktop(
    roleName: String,
    avatarUri: String?,
    momentUnread: Int,
    onOpen: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(colors.surface, colors.surfaceVariant.copy(alpha = .32f), colors.surface)))
            .padding(horizontal = 20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 26.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            LuluProfileAvatar(imageUri = avatarUri,
                fallback = roleName.take(1).ifBlank { "角" }, size = 64)
            Column(Modifier.weight(1f)) {
                Text(roleName, fontSize = 27.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("我的手机", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("应用", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text("${RolePhoneApps.size + RolePhoneDock.size} 个应用", fontSize = 12.sp, color = colors.onSurfaceVariant)
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(top = 20.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            items(RolePhoneApps, key = { it.route }) { app ->
                RolePhoneAppTile(app, 0, onOpen)
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            shape = RoundedCornerShape(30.dp),
            color = colors.surface.copy(alpha = .94f),
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .75f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 15.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                RolePhoneDock.forEach { app ->
                    RolePhoneAppTile(app, if (app.route == "messages") momentUnread else 0, onOpen)
                }
            }
        }
    }
}

@Composable
private fun RolePhoneAppTile(app: RolePhoneApp, badge: Int, onOpen: (String) -> Unit) {
    Column(
        modifier = Modifier.widthIn(min = 66.dp).clip(RoundedCornerShape(18.dp))
            .clickable { onOpen(app.route) }.padding(vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            Surface(
                modifier = Modifier.size(66.dp),
                shape = RoundedCornerShape(21.dp),
                color = app.tint.copy(alpha = .17f),
                border = BorderStroke(1.dp, app.tint.copy(alpha = .24f)),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = .15f), Color.Transparent))),
                        contentAlignment = Alignment.Center) {
                        Icon(app.icon, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = .82f),
                            modifier = Modifier.size(29.dp))
                    }
                }
            }
            if (badge > 0) {
                Surface(
                    shape = RoundedCornerShape(50), color = Color(0xFFB95D58),
                    modifier = Modifier.offset(x = 4.dp, y = (-4).dp),
                ) {
                    Text(badge.coerceAtMost(99).toString(),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontSize = 10.sp, color = Color.White)
                }
            }
        }
        Text(app.label, fontSize = 13.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onBackground)
    }
}

/** Shared typography only: apps keep their own visual structure and original state. */
@Composable
internal fun RolePhoneHeading(title: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, fontSize = 27.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface)
        Text(detail, fontSize = 13.sp, lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun RolePhoneEmpty(icon: ImageVector, title: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 34.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .6f)) {
            Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        Text(detail, fontSize = 13.sp, lineHeight = 20.sp, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
