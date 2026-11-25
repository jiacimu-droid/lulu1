package com.jiacimu.lulu

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.system.LuluStrictMode
import com.jiacimu.lulu.system.LuluUsageLock
import org.json.JSONArray
import kotlinx.coroutines.delay

/** The owner nominates a companion, NOT a list of "bad" apps. */
@Composable
fun LuluUsageLockSettingsSection(onOpenCapabilities: () -> Unit) {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) { delay(1_000); revision++ }
    }
    @Suppress("UNUSED_VARIABLE") val update = revision
    val characters by MigratedDomainStores.characters.settings.collectAsState()
    val roles = characters.values.filterNot { it.characterId.startsWith("resident:") }
        .sortedBy { it.displayName }
    val saved = LuluUsageLock.supervisor(context)
    val chosenRole = saved.takeIf { id -> roles.any { it.characterId == id } }
        ?: roles.singleOrNull()?.characterId.orEmpty()
    val roleName = roles.firstOrNull { it.characterId == chosenRole }?.displayName ?: "请选择监督角色"
    val enabled = LuluUsageLock.enabled(context)
    val ready = LuluUsageLock.prerequisite(context)
    val strict = LuluStrictMode.active(context)?.takeIf {
        it.optString("origin") == "usage_guard"
    }
    val blocked = strict?.optJSONArray("blockedPackages") ?: JSONArray()

    Text("角色自主应用监管", style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
    Text("不用自己选择哪些 App 不能玩。系统只提供真实使用情况，角色结合你们的约定、作息和自己的判断，决定是否提醒、限制哪个应用，以及限制多久。",
        style = MaterialTheme.typography.bodyMedium)

    Box {
        OutlinedButton(onClick = { menuOpen = true }, enabled = roles.isNotEmpty()) {
            Text("监督角色：" + roleName)
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            roles.forEach { role ->
                DropdownMenuItem(text = { Text(role.displayName) }, onClick = {
                    LuluUsageLock.configureSupervisor(context, role.characterId)
                    revision++
                    menuOpen = false
                })
            }
        }
    }
    if (roles.isEmpty()) Text("请先创建一个角色，才能让角色自主负责监督。",
        color = MaterialTheme.colorScheme.error)

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("允许角色自主监管应用", fontWeight = FontWeight.Medium)
            Text(if (enabled) "授权中 · 角色决定要不要锁、锁什么" else "关闭中 · 不会自动锁机",
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = enabled, onCheckedChange = {
            if (!LuluUsageLock.setEnabled(context, it, chosenRole))
                error = "请选择角色并完成屏幕感知、无障碍、切回及通知授权"
            else error = ""
            revision++
        })
    }

    if (ready != null) {
        Text("权限尚未就绪：" + ready, color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = onOpenCapabilities) { Text("检查屏幕感知与权限") }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)

    Text("真实观察：" + if (!enabled) "未启用"
        else LuluUsageLock.observedPackage(context).ifBlank { "尚无持续使用证据" } +
            " · 已连续约 " + LuluUsageLock.observedMinutes(context) + " 分钟")
    Text("20/40 分钟只是向角色提供复议的证据节点，不会自动锁定。角色也能依据其他真实情况主动使用现有强制模式。",
        style = MaterialTheme.typography.bodySmall)
    if (strict != null) {
        val list = (0 until blocked.length()).joinToString("、") { blocked.optString(it) }
        Text("角色已登记限制：" + when (strict.optString("mode")) {
            "lockdown" -> "全面限制普通应用"
            "home" -> list.ifBlank { "指定应用" }
            "return" -> "切回露露机"
            else -> "仅观察"
        })
        if (LuluStrictMode.usesFastEnforcer(strict.optString("mode")))
            Text("本机执行：" + LuluStrictMode.enforcementStatus(context))
        Text("理由：" + strict.optString("goal"))
    } else {
        Text("角色发起的本次应用限制：暂无")
    }
    if (enabled) {
        OutlinedButton(onClick = {
            LuluUsageLock.temporaryAllow(context, 5)
            revision++
        }) { Text("暂时放行 5 分钟") }
    }
    Text("需要完全解除时，关闭上方开关，或在持续通知中点「关闭监管」。这不是 Android 系统级防卸载/强停锁；无障碍关闭时无法执行，系统与紧急通话保留。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    HorizontalDivider()
}
