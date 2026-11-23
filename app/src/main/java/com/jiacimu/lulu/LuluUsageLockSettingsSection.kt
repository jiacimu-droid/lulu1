package com.jiacimu.lulu

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.system.LuluUsageLock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Owner-owned settings; no character authority is required to enable it. */
@Composable
fun LuluUsageLockSettingsSection(onOpenCapabilities: () -> Unit) {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    // Parent screen already polls every five seconds for external permission changes.
    @Suppress("UNUSED_VARIABLE") val update = revision
    val chosen = LuluUsageLock.targets(context)
    val enabled = LuluUsageLock.enabled(context)
    val ready = LuluUsageLock.prerequisite(context)
    val warn = LuluUsageLock.warningMinutes(context)
    val limit = LuluUsageLock.limitMinutes(context)
    val duration = LuluUsageLock.lockMinutes(context)
    val apps = remember(context) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        context.packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { entry ->
                val pkg = entry.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val name = runCatching {
                    entry.loadLabel(context.packageManager).toString()
                }.getOrDefault(pkg)
                pkg to name
            }.distinctBy { it.first }.sortedWith(
                compareBy<Pair<String, String>> { it.second.lowercase() }.thenBy { it.first })
    }
    val visible = apps.filter { (pkg, label) ->
        (search.isBlank() || label.contains(search, ignoreCase = true) ||
            pkg.contains(search, ignoreCase = true)) &&
            (!pkg.startsWith("com.android.") || pkg in chosen)
    }.sortedWith(compareByDescending<Pair<String,String>> { it.first in chosen }
        .thenBy { it.second.lowercase() }).take(24)
    val lockUntil = LuluUsageLock.lockedUntil(context)
    val lockTime = if (lockUntil > System.currentTimeMillis()) {
        Instant.ofEpochMilli(lockUntil).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm"))
    } else null

    Text("应用使用时长锁定", style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
    Text("选定容易刷过头的 App。连续使用到提醒节点会通知；达到锁定节点后，自动切回桌面并限制重新打开。全程本机检测，不产生模型费用。",
        style = MaterialTheme.typography.bodyMedium)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("启用超时自动锁定", fontWeight = FontWeight.Medium)
            Text(if (enabled) "监管已开启" else "默认关闭，由主人主动开启",
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = enabled, onCheckedChange = {
            if (!LuluUsageLock.setEnabled(context, it))
                error = "请选择受监管应用，并检查下方系统权限"
            else error = ""
            revision++
        })
    }
    if (ready != null) {
        Text("尚未就绪：" + ready, color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = onOpenCapabilities) { Text("前往授权与权限设置") }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    Text("当前状态：" + when {
        lockTime != null -> "锁定中，预计 " + lockTime + " 解除"
        LuluUsageLock.pauseUntil(context) > System.currentTimeMillis() -> "临时放行中"
        enabled -> LuluUsageLock.observedPackage(context).ifBlank { "等待使用记录" } +
            " · 连续 " + LuluUsageLock.observedMinutes(context) + " 分钟"
        else -> "未开启"
    }, style = MaterialTheme.typography.bodyMedium)
    if (enabled) {
        OutlinedButton(onClick = {
            LuluUsageLock.temporaryAllow(context, 5)
            revision++
        }) { Text("临时放行 5 分钟") }
    }
    HorizontalDivider()
    Text("连续使用提醒：" + warn + " 分钟")
    Slider(
        value = warn.toFloat(), valueRange = 5f..60f, steps = 10,
        onValueChange = {
            LuluUsageLock.configureTimes(context, it.toInt(), limit.coerceAtLeast(it.toInt() + 5), duration)
            revision++
        },
    )
    Text("达到后自动锁定：" + limit + " 分钟")
    Slider(
        value = limit.toFloat(), valueRange = 10f..120f, steps = 21,
        onValueChange = {
            LuluUsageLock.configureTimes(context, warn.coerceAtMost(it.toInt() - 5), it.toInt(), duration)
            revision++
        },
    )
    Text("每次锁定：" + duration + " 分钟")
    Slider(value = duration.toFloat(), valueRange = 15f..180f, steps = 10,
        onValueChange = {
            LuluUsageLock.configureTimes(context, warn, limit, it.toInt())
            revision++
        })
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("触发后限制全部普通 App", fontWeight = FontWeight.Medium)
            Text("关闭时只限制勾选的 App；系统、通话和默认桌面始终可以使用。",
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = LuluUsageLock.restrictAll(context), onCheckedChange = {
            LuluUsageLock.configureRestrictAll(context, it)
            revision++
        })
    }
    HorizontalDivider()
    Text("选择需要监管的 App（已选 " + chosen.size + " 个）",
        fontWeight = FontWeight.SemiBold)
    OutlinedTextField(
        value = search, onValueChange = { search = it },
        label = { Text("搜索已安装应用") }, singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (visible.isEmpty()) {
        Text("没有找到可选应用，请搜索名称或检查安装情况。")
    }
    visible.forEach { (pkg, name) ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = pkg in chosen, onCheckedChange = { checked ->
                LuluUsageLock.configurePackages(context,
                    if (checked) chosen + pkg else chosen - pkg)
                revision++
            })
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyMedium)
                Text(pkg, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Text("说明：这属于 Android 无障碍层面的应用限制，不会真正强停其他 App；若关闭无障碍、强制停止露露机或系统禁止后台运行，监管可能中断。重启后保存锁定状态并尝试恢复。通知栏保留关闭入口。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    HorizontalDivider()
}
