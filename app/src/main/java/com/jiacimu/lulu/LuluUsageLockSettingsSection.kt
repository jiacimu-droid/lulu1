package com.jiacimu.lulu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.jiacimu.lulu.system.LuluUsageLock
@Composable
fun LuluUsageLockSettingsSection(onOpenCapabilities: () -> Unit) {
    val context = LocalContext.current
    if (LuluUsageLock.enabled(context)) {
        val error = LuluUsageLock.prerequisite(context)
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = { LuluUsageLock.temporaryAllow(context) }) { Text("暂时放行 5 分钟") }
    }
}
