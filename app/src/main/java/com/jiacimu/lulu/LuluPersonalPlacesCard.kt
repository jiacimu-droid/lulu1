package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.PersonalPlace
import com.jiacimu.lulu.data.PersonalPlacesStore
import com.jiacimu.lulu.design.LuluAlertDialog
import com.jiacimu.lulu.system.LuluLocationProvider
import com.jiacimu.lulu.system.LuluAmapLocation
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LuluPersonalPlacesCard() {
    val context = LocalContext.current
    val revision by PersonalPlacesStore.revisions.collectAsState()
    val places = remember(context, revision) { PersonalPlacesStore.places(context) }
    val scope = rememberCoroutineScope()
    val amapRevision by LuluAmapLocation.revisions.collectAsState()
    val canResolve = remember(amapRevision) { LuluAmapLocation.enabled(context) && LuluAmapLocation.webMode(context) }
    var filling by remember { mutableStateOf(false) }
    var fillNotice by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<PersonalPlace?>(null) }
    var current by remember(revision) { mutableStateOf<PersonalPlace.Observation?>(null) }
    LaunchedEffect(context, revision) {
        while (places.isNotEmpty()) {
            current = withContext(Dispatchers.IO) {
                PersonalPlacesStore.observe(places, LuluLocationProvider.bestSystemLocation(context), System.currentTimeMillis())
            }
            delay(5_000L)
        }
    }
    Surface(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("常用地点", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(enabled = places.size < PersonalPlace.MAX_PLACES, onClick = {
                    selected = null
                    editing = true
                }) { Text("添加") }
            }
            Text("到家或寝室时保存一次当前位置。获得位置授权的角色可读取地点名称、保存地址和参考坐标，并结合实时定位推理。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (canResolve && places.any { it.address.isBlank() }) {
                TextButton(enabled = !filling, onClick = {
                    filling = true
                    fillNotice = ""
                    scope.launch {
                        try {
                            val updated = withContext(Dispatchers.IO) {
                                places.filter { it.address.isBlank() }.count { place ->
                                    val address = LuluAmapLocation.resolveSavedAddress(context, place.latitude, place.longitude)
                                    PersonalPlacesStore.fillAddress(context, place, address)
                                }
                            }
                            fillNotice = if (updated > 0) "已补全 $updated 个地点地址" else "暂未取得地址，可编辑手动填写"
                        } finally { filling = false }
                    }
                }) { Text(if (filling) "正在补全…" else "用高德补全已保存地点地址") }
            }
            if (fillNotice.isNotBlank()) Text(fillNotice, style = MaterialTheme.typography.bodySmall)
            current?.let { observation ->
                val time = observation.capturedAt?.let {
                    Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                }
                Text(observation.summary() + (time?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
            }
            places.forEach { place ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable {
                    selected = place
                    editing = true
                }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(place.name)
                        Text(place.address.ifBlank { "地址未补全 · 已保存参考坐标" }, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("编辑", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
    if (editing) PersonalPlaceEditor(selected) { editing = false }
}

@Composable
private fun PersonalPlaceEditor(place: PersonalPlace?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(place) { mutableStateOf(place?.name.orEmpty()) }
    var address by remember(place) { mutableStateOf(place?.address.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val validName = PersonalPlace.validName(name.trim())

    fun save(useCurrentLocation: Boolean) {
        val draft = name
        val addressDraft = address
        busy = true
        error = null
        scope.launch {
            try {
                error = withContext(Dispatchers.IO) {
                    val fix = if (useCurrentLocation) {
                        if (!LuluLocationProvider.preciseAllowed(context)) return@withContext "请先允许精确位置"
                        if (!LuluLocationProvider.systemEnabled(context)) return@withContext "请先打开手机定位"
                        LuluLocationProvider.freshLocation(context) ?: return@withContext "暂时无法获取当前位置，请重试"
                    } else null
                    PersonalPlacesStore.save(context, place?.id, draft, fix,
                        if (useCurrentLocation && place != null && addressDraft == place.address) null
                        else if (!useCurrentLocation && addressDraft == place?.address) null else addressDraft)
                }
                if (error == null) close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "地点保存失败，请重试"
            } finally {
                busy = false
            }
        }
    }

    LuluAlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (removing) "删除「${place?.name}」？" else if (place == null) "添加常用地点" else "编辑常用地点") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!removing) {
                    OutlinedTextField(name, { name = it.take(PersonalPlace.MAX_NAME_LENGTH) }, enabled = !busy,
                        singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("地点名称") },
                        placeholder = { Text("家、寝室、图书馆") })
                    OutlinedTextField(address, { address = it.take(PersonalPlace.MAX_ADDRESS_LENGTH) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth(), label = { Text("真实地址（可选，保存定位时自动填充）") })
                    Text("识别范围约 ${PersonalPlace.RADIUS_METERS} 米，请在地点中心附近保存。")
                    if (place != null) {
                        TextButton(enabled = !busy && validName, onClick = { save(true) }) { Text("用当前位置更新") }
                        TextButton(enabled = !busy, onClick = { error = null; removing = true }) { Text("删除地点") }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { if (removing) { removing = false; error = null } else close() }) { Text("取消") }
        },
        confirmButton = {
            TextButton(enabled = !busy && (removing || validName), onClick = {
                if (removing && place != null) {
                    busy = true
                    scope.launch {
                        try {
                            if (withContext(Dispatchers.IO) { PersonalPlacesStore.remove(context, place.id) }) close()
                            else error = "删除失败，请重试"
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "删除失败，请重试"
                        } finally {
                            busy = false
                        }
                    }
                } else save(place == null)
            }) { Text(if (busy) "处理中…" else if (removing) "删除" else if (place == null) "保存当前位置" else "保存修改") }
        },
    )
}
