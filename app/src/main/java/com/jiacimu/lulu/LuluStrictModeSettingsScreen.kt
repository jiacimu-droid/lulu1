package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluStrictMode
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The owner controls authorization here; goals and active session decisions
 * remain with the existing character tool, not another UI-driven planner.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuluStrictModeSettingsScreen(
    onBack: () -> Unit,
    onOpenCapabilities: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { LuluScreenAwareness.preferences(context) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            revision++
        }
    }
    @Suppress("UNUSED_VARIABLE") val updateKey = revision
    val consent = LuluScreenAwareness.consented(context)
    val track = LuluScreenAwareness.appTracking(context)
    val grant = LuluStrictMode.ownerGranted(context)
    val directReturn = LuluScreenAwareness.directReturnAllowed(context)
    val active = LuluStrictMode.active(context)
    val mode = when (active?.optString("mode")) {
        "home" -> "旧版指定应用锁定（仅保留至原到期）"
        "lockdown" -> "全面限制 · 普通应用一律切回桌面"
        "allowlist" -> "全面限制 · 白名单放行"
        "return" -> "旧版切回露露机（仅保留至原到期）"
        "observe" -> "仅观察"
        else -> "未启用"
    }
    val roleId = active?.optString("characterId").orEmpty()
    val roleName = if (roleId.isBlank()) "未指定" else runCatching {
        MigratedDomainStores.characters.get(roleId).displayName
    }.getOrNull()?.takeIf(String::isNotBlank) ?: roleId
    val endsAt = active?.optLong("endsAt")?.takeIf { it > 0L }?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    } ?: "—"
    val blocked = active?.optJSONArray("blockedPackages")
    val blockedLabels = blocked?.let { array ->
        (0 until array.length()).map { array.optString(it) }.joinToString("、")
    }.orEmpty()

    val allowed = active?.optJSONArray("exceptPackages")
    val allowedLabels = allowed?.let { array ->
        (0 until array.length()).map { index ->
            val pkg = array.optString(index)
            runCatching { context.packageManager.getApplicationInfo(pkg, 0).loadLabel(context.packageManager).toString() }.getOrDefault(pkg)
        }.joinToString("、")
    }.orEmpty()

    LuluCssScaffold(
        cssPage = "StrictMode",
        topBar = {
            LuluCssTopAppBar(
                title = { Text("强制模式", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, "返回") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("全局授权", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("强制模式", fontWeight = FontWeight.Medium)
                    Text("全面封锁，或仅放行指定应用", style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = grant,
                    enabled = consent,
                    onCheckedChange = { enabled ->
                        if (!enabled) LuluStrictMode.ownerStop(context, "主人在设置中关闭")
                        else com.jiacimu.lulu.system.LuluUsageLock.setEnabled(context, true)
                        revision++
                    },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("允许直接切回", fontWeight = FontWeight.Medium)
                }
                Switch(
                    checked = directReturn,
                    enabled = consent,
                    onCheckedChange = { enabled ->
                        if (!enabled && active?.optString("mode") != "observe")
                            LuluStrictMode.stop(context, reason = "主人关闭切回权限")
                        prefs.edit().putBoolean(LuluScreenAwareness.DIRECT_RETURN, enabled).commit()
                        revision++
                    },
                )
            }
            if (!consent || !track) {
                Text("权限未齐全",
                    color = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(onClick = onOpenCapabilities) { Text("检查屏幕感知与权限") }
            HorizontalDivider()
            LuluUsageLockSettingsSection(onOpenCapabilities = onOpenCapabilities)
            Text("当前监督", style = MaterialTheme.typography.titleMedium)
            Text("监督角色：$roleName")
            Text("状态：$mode")
            Text("目标：" + (active?.optString("goal")?.let(LuluStrictMode::displayGoal)?.ifBlank { "限时监督" } ?: "目前没有正在进行的监督"))
            Text("结束时间：$endsAt")
            if (active != null) Text("角色感知：" + LuluStrictMode.reviewStatus(context))
            if (active != null) {
                Text("限制应用：" + when (active.optString("mode")) {
                    "lockdown" -> "所有非保护普通应用"
                    "allowlist" -> "白名单以外的所有非保护普通应用"
                    "home" -> blockedLabels
                    "observe" -> "不限制应用"
                    else -> if (blockedLabels.isEmpty()) "除例外外的普通应用" else blockedLabels
                })
                if (active.optString("mode") == "allowlist") Text("允许使用：$allowedLabels")
                if (LuluStrictMode.usesFastEnforcer(active.optString("mode")))
                    Text("本机执行：" + LuluStrictMode.enforcementStatus(context))
                Button(onClick = {
                    LuluStrictMode.ownerStop(context, "主人主动结束并撤销自动重启授权")
                    revision++
                }) { Text("立即结束并禁止自动重启") }
            }
        }
    }
}
