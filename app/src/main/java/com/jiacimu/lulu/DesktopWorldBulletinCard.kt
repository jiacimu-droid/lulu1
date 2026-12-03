package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FiberNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.design.LocalLuluAppearance
import com.jiacimu.lulu.data.CharacterFriendRequests
import com.jiacimu.lulu.data.DigitalWorldBulletin
import com.jiacimu.lulu.data.DigitalWorldExpansionStore
import com.jiacimu.lulu.data.DigitalWorldNotice
import com.jiacimu.lulu.data.DigitalWorldStore
import com.jiacimu.lulu.games.LuluGames
import com.jiacimu.lulu.games.LuluGameRecord
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect

/**
 * Home's centre area is a real world bulletin, not a decorative quote.
 * The badge is per-device acknowledgement; never marks a fictional event as real.
 */
@Composable
internal fun DesktopWorldBulletinCard(
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
    foreground: Color? = null,
    interactionSource: MutableInteractionSource? = null,
    startupReady: Boolean = true,
) {
    val context = LocalContext.current
    val world by DigitalWorldStore.state.collectAsState()
    // Game records are the single persisted authority for public solo play.
    // Initialize/observe them off the Compose frame, never by polling the model.
    val gameRecords by produceState<List<LuluGameRecord>>(emptyList(), context, startupReady) {
        if (!startupReady) return@produceState
        val games = withContext(Dispatchers.IO) {
            LuluGames.initialize(context)
            LuluGames.store
        }
        games.state.collect { value = it.records }
    }
    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences("lulu_world_bulletin_read_v1", android.content.Context.MODE_PRIVATE)
    }
    var refresh by remember { mutableIntStateOf(0) }
    var seen by remember { mutableStateOf(prefs.getStringSet("seen", emptySet()).orEmpty().toSet()) }
    var opened by remember { mutableStateOf(false) }

    LaunchedEffect(context, startupReady) {
        if (!startupReady) return@LaunchedEffect
        // Prefs parsing and expansion initialization do not belong on the UI
        // thread. Keep the bulletin accurate on first load and afterwards.
        withContext(Dispatchers.IO) {
            DigitalWorldStore.initialize(context)
            DigitalWorldExpansionStore.initialize(context)
            CharacterFriendRequests.initialize(context)
        }
        while (true) {
            refresh++
            delay(20_000L)
        }
    }
    val notices by produceState(emptyList<DigitalWorldNotice>(), world, refresh, gameRecords, startupReady) {
        if (!startupReady) return@produceState
        // Persisted world events can grow for years. Do not sort/filter the
        // complete event ledger on the frame that also handles pager gestures.
        value = withContext(Dispatchers.Default) {
            DigitalWorldBulletin.collect(
                world, DigitalWorldExpansionStore.residents(), DigitalWorldExpansionStore.places(),
                gameRecords = gameRecords,
            )
        }
    }
    val unread = notices.count { it.id !in seen }
    val latest = notices.firstOrNull()
    val editorial = embedded && LocalLuluAppearance.current.id == "paper"
    val ink = foreground ?: MaterialTheme.colorScheme.onSurface
    val mutedInk = foreground?.copy(alpha = 0.78f) ?: MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = if (embedded) modifier.fillMaxSize() else modifier.fillMaxWidth().height(110.dp),
        color = if (embedded) Color.Transparent else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(24.dp),
        border = if (embedded) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = if (embedded) 0.dp else 1.dp,
        interactionSource = interactionSource,
        onClick = {
            if (!startupReady) return@Surface
            opened = true
            val updated = (seen + notices.map(DigitalWorldNotice::id)).toList().takeLast(500).toSet()
            seen = updated
            prefs.edit().putStringSet("seen", updated).apply()
        },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxWidth < 250.dp || maxHeight < 115.dp
            // Capture the BoxWithConstraints receiver before entering ColumnScope.
            val showCompactDetail = maxHeight >= 110.dp
            val showEditorialDetail = maxHeight >= 80.dp
            if (editorial && maxWidth >= 220.dp && maxHeight >= 52.dp) {
                Row(Modifier.fillMaxSize().padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.width(62.dp), verticalArrangement = Arrangement.Center) {
                        Text("世界公告", color = ink, fontFamily = FontFamily.Serif, fontSize = 14.sp, maxLines = 1)
                        Text(if (unread > 0) "+${unread.coerceAtMost(99)} 新动态" else "BULLETIN", color = mutedInk, fontSize = 9.sp, maxLines = 1)
                    }
                    Box(Modifier.height(30.dp).width(1.dp).background(ink.copy(alpha = .14f)))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f).padding(end = 24.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(latest?.title ?: "暂无新动态", color = ink, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (showEditorialDetail && latest != null) Text(latest.detail, color = mutedInk, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else if (compact) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(Modifier.padding(end = if (embedded) 32.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Campaign, null, modifier = Modifier.size(17.dp), tint = ink)
                        Spacer(Modifier.width(6.dp))
                        Text("世界公告", color = ink, fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (unread > 0) Text("+${unread.coerceAtMost(99)}", color = ink,
                            fontSize = 10.sp)
                    }
                    Text(latest?.title ?: "暂无新动态", color = ink, fontSize = 12.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (showCompactDetail) {
                        Text(latest?.detail ?: "重要动态会在这里出现。", color = mutedInk,
                            fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 15.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Campaign, null, Modifier.size(27.dp), tint = ink)
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.padding(end = if (embedded) 22.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("数字世界 · 公告栏", color = ink,
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        if (unread > 0) {
                            Spacer(Modifier.width(8.dp))
                            Surface(color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(99.dp)) {
                                Text("${unread.coerceAtMost(99)} 新动态",
                                    color = MaterialTheme.colorScheme.onPrimary, fontSize = 9.sp,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp))
                            }
                        }
                    }
                    Text(latest?.title ?: "世界暂时没有新公告",
                        color = ink, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(latest?.detail ?: "新居民、地点和重要建设会在这里出现。",
                        color = mutedInk, fontSize = 11.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Outlined.ChevronRight, "查看世界公告", Modifier.size(20.dp),
                    tint = mutedInk)
            }
            }
        }
    }
    if (opened) {
        AlertDialog(
            onDismissRequest = { opened = false },
            title = { Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Campaign, null, tint = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(9.dp))
                Text("数字世界公告", fontSize = 20.sp)
            } },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 490.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("以下动态均来自已保存的世界状态，尚未发生的提案不会被公布。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (notices.isEmpty()) {
                        Text("世界仍在慢慢生长，还没有值得公告的大事。",
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    notices.forEach { notice ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(notice.title, Modifier.weight(1f),
                                        fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    Text(notice.occurredAt.atZone(ZoneId.systemDefault())
                                        .format(DateTimeFormatter.ofPattern("M/d HH:mm")),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                                }
                                Text(notice.detail, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp, lineHeight = 18.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { opened = false }) { Text("知道啦") }
            },
            containerColor = Color.White,
        )
    }
}
