package com.jiacimu.lulu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.jiacimu.lulu.data.CharacterLifeStore
import com.jiacimu.lulu.data.CharacterUnfinishedActionContext
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.CharacterInnerLifeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val MemoDate = DateTimeFormatter.ofPattern("M月d日 HH:mm")
private fun memoTime(raw: String): String =
    runCatching { MemoDate.format(Instant.parse(raw).atZone(ZoneId.systemDefault())) }
        .getOrDefault("")

/** Read-only owner inspection of what the person actually saved themselves. */
@Composable
internal fun RolePhoneMemoScreen(roleId: String) {
    val context = LocalContext.current
    val lifeRevision by CharacterLifeStore.states.collectAsState()
    val timelineRevision by SharedExperienceTimeline.revisions.collectAsState()
    val mindRevision by CharacterInnerLifeStore.revisions.collectAsState()
    val memos = remember(roleId, lifeRevision) {
        CharacterLifeStore.phoneMemos(roleId).sortedByDescending { it.optString("updatedAt") }
    }
    val pending by produceState(
        initialValue = emptyList<CharacterUnfinishedActionContext.Cue>(),
        roleId, timelineRevision, mindRevision,
    ) {
        value = if (roleId.isBlank()) emptyList() else withContext(Dispatchers.IO) {
            runCatching { CharacterUnfinishedActionContext.candidates(context, roleId) }
                .getOrDefault(emptyList())
        }
    }
    var openedMemo by rememberSaveable(roleId) { mutableStateOf("") }
    var query by rememberSaveable(roleId) { mutableStateOf("") }
    val visible = memos.filter { note ->
        query.isBlank() || note.optString("title").contains(query.trim(), ignoreCase = true) ||
            note.optString("content").contains(query.trim(), ignoreCase = true)
    }
    val focused = memos.firstOrNull { it.optString("id") == openedMemo }
    BackHandler(enabled = focused != null) { openedMemo = "" }

    if (focused != null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            item {
                TextButton(onClick = { openedMemo = "" }, contentPadding = PaddingValues(0.dp)) {
                    Icon(Icons.Outlined.ArrowBack, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("全部笔记")
                }
                Text(memoKind(focused), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(focused.optString("title"), fontSize = 29.sp, lineHeight = 38.sp,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(10.dp))
                Text("更新于 ${memoTime(focused.optString("updatedAt"))}", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            item {
                Text(focused.optString("content"), fontSize = 17.sp, lineHeight = 29.sp,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(32.dp))
            }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item("notes-title") {
            RolePhoneHeading("私人笔记", "${memos.size} 则备忘录 · 最近更新在前")
        }
        item("notes-search") {
            OutlinedTextField(value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, "搜索备忘录") },
                placeholder = { Text("搜索标题或正文") }, shape = RoundedCornerShape(16.dp))
        }
        if (visible.isEmpty()) item("notes-empty") {
            RolePhoneEmpty(Icons.Outlined.Description,
                if (query.isBlank()) "还没有笔记" else "没有匹配的笔记",
                if (query.isBlank()) "角色自己写下的备忘录会出现在这里。" else "试试其他关键词。")
        }
        items(visible, key = { it.optString("id") }) { note ->
            Surface(onClick = { openedMemo = note.optString("id") },
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(17.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(memoKind(note), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.weight(1f))
                        Text(memoTime(note.optString("updatedAt")), fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(note.optString("title"), Modifier.weight(1f), fontSize = 19.sp,
                            lineHeight = 25.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(note.optString("content"), maxLines = 3, overflow = TextOverflow.Ellipsis,
                        fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (pending.isNotEmpty() && query.isBlank()) {
            item("pending-title") {
                Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(Modifier.height(8.dp))
                    Text("心里记挂的事", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Text("来自已有目标和责任，尚不代表已完成", fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(pending.take(12), key = { "cue:${it.kind}:${it.id}" }) { cue ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Schedule, null, Modifier.size(20.dp))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(cue.title, fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium)
                        Text(cue.kind, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun memoKind(note: JSONObject): String = when (note.optString("kind")) {
    "life" -> "生活"
    "responsibility" -> "记挂"
    else -> "备忘"
}
