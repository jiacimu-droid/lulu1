package com.jiacimu.lulu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.data.*

internal data class AtlasDestination(val code: String, val label: String)

/** Only real, navigable addresses. No firstOrNull truncation and no duplicate destinations. */
internal fun atlasDestinations(
    publicPlaces: List<Pair<String, String>>,
    characterHomes: List<Pair<String, String>>,
    residentHomes: List<Pair<String, String>>,
    includeArrival: Boolean,
): List<AtlasDestination> = buildList {
    add(AtlasDestination(DigitalWorldStore.OWNER_HOME_CODE, "我的家"))
    add(AtlasDestination(DigitalWorldStore.CLOUD_MEADOW, "云眠原"))
    publicPlaces.forEach { (code, label) -> add(AtlasDestination(code, label)) }
    characterHomes.forEach { (code, label) -> add(AtlasDestination(code, label)) }
    residentHomes.forEach { (code, label) -> add(AtlasDestination(code, label)) }
    if (includeArrival) add(AtlasDestination(DigitalWorldStore.ARRIVAL, "世界入口"))
}.distinctBy { it.code }

private data class AtlasPerson(val id: String, val name: String, val avatar: String?, val resident: DigitalWorldResident? = null)

@Composable
internal fun DigitalWorldAtlas(
    characters: List<CharacterSettings>,
    nativeResidents: List<DigitalWorldResident>,
    publicPlaces: List<Pair<String, String>>,
    world: DigitalWorldState,
    onOpenScene: (String) -> Unit,
    modifier: Modifier = Modifier,
    residentAvatars: Map<String, String?> = emptyMap(),
    allowedCodes: Set<String>? = null,
) {
    val destinations = atlasDestinations(
        publicPlaces,
        characters.map { DigitalWorldStore.homeLocation(it.characterId) to
            (world.homes[it.characterId]?.name ?: "${it.displayName}的家") },
        nativeResidents.map { it.homeLocationCode to "${it.name}的家" },
        characters.any { world.characterLocations[it.characterId] == DigitalWorldStore.ARRIVAL } ||
            nativeResidents.any { it.currentLocationCode == DigitalWorldStore.ARRIVAL },
    ).filter { allowedCodes == null || it.code in allowedCodes }
    // Position comes from committed scene state, never home ownership or a guessed location.
    val people = destinations.associate { stop ->
        stop.code to (worldCompanionsAt(characters, world, stop.code)
            .map { AtlasPerson(it.characterId, it.displayName, it.avatarUri) } +
            nativeResidents.filter { it.currentLocationCode == stop.code }
                .map { AtlasPerson("resident:${it.id}", it.name, residentAvatars[it.id], it) }).distinctBy { it.id }
    }
    val rows = destinations.chunked(2)
    val rowHeights = rows.map { row ->
        val count = row.maxOf { people.getValue(it.code).size }
        (148 + ((count + 2) / 3).coerceAtLeast(1) * 37).dp
    }
    BoxWithConstraints(modifier.clip(RoundedCornerShape(26.dp)).background(Color(0xFFEAF4DC))) {
        val mapHeight = maxOf(maxHeight, rowHeights.fold(58.dp) { total, height -> total + height })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Box(Modifier.fillMaxWidth().height(mapHeight)) {
                Canvas(Modifier.matchParentSize()) {
                    val w = size.width
                    val h = size.height
                    drawRect(Brush.verticalGradient(listOf(Color(0xFFF0F7DE), Color(0xFFDDEFCB), Color(0xFFD1E8BE))))
                    // One continuous landscape: no cards, divisions or per-location backplates.
                    drawOval(Color(0xFFC3DFAA), Offset(-w * .25f, h * .10f), Size(w * .8f, h * .28f))
                    drawOval(Color(0xFFD5EBC1), Offset(w * .51f, h * .49f), Size(w * .75f, h * .35f))
                    val river = Path().apply {
                        moveTo(w * .92f, -12f)
                        cubicTo(w * .68f, h * .27f, w * 1.10f, h * .56f, w * .86f, h * .72f)
                        cubicTo(w * .76f, h * .82f, w * .98f, h * .94f, w * .91f, h + 15f)
                    }
                    drawPath(river, Color(0xFF9CCFC8), style = Stroke(23.dp.toPx(), cap = StrokeCap.Round))
                    drawPath(river, Color(0xFFCBE8DB), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
                    val road = Path().apply {
                        moveTo(w * .5f, 42.dp.toPx())
                        var top = 48.dp.toPx()
                        rowHeights.forEachIndexed { index, rowHeight ->
                            val y = top + rowHeight.toPx() * .53f
                            val x = w * if (index % 2 == 0) .47f else .53f
                            lineTo(x, y)
                            top += rowHeight.toPx()
                        }
                        lineTo(w * .5f, h)
                    }
                    drawPath(road, Color(0xFFB6C99B), style = Stroke(14.dp.toPx(), cap = StrokeCap.Round))
                    drawPath(road, Color(0xFFF9F0D6), style = Stroke(10.dp.toPx(), cap = StrokeCap.Round))
                    var top = 48.dp.toPx()
                    rows.forEachIndexed { index, row ->
                        val y = top + rowHeights[index].toPx() * .53f
                        val mid = Offset(w * if (index % 2 == 0) .47f else .53f, y)
                        row.forEachIndexed { col, _ ->
                            val x = w * if (col == 0) .25f else .75f
                            drawLine(Color(0xFFF9F0D6), mid, Offset(x, y), 8.dp.toPx(), StrokeCap.Round)
                        }
                        listOf(.055f, .45f, .95f).forEachIndexed { tree, x ->
                            atlasTree(Offset(w * x, top + (20 + tree * 19).dp.toPx()), (9 + tree * 2).dp.toPx())
                        }
                        top += rowHeights[index].toPx()
                    }
                }
                Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
                    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("云上家园", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF254E38))
                        Text("${destinations.size} 个地点 · 点击前往", fontSize = 11.sp, color = Color(0xFF41674C))
                    }
                    rows.forEachIndexed { index, row ->
                        Row(Modifier.fillMaxWidth().height(rowHeights[index]), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { destination ->
                                AtlasLandmark(destination, people.getValue(destination.code), Modifier.weight(1f).fillMaxHeight()) {
                                    onOpenScene(destination.code)
                                }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AtlasLandmark(stop: AtlasDestination, people: List<AtlasPerson>, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clickable(onClick = onClick).padding(horizontal = 2.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.fillMaxWidth().height(91.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.width(118.dp).height(85.dp)) { atlasBuilding(stop.code) }
        }
        people.chunked(3).forEach { group ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                group.forEach { person ->
                    Surface(shape = CircleShape, color = Color.White,
                        border = BorderStroke(2.dp, Color(0xFFFEFFF9)), shadowElevation = 2.dp,
                        modifier = Modifier.size(34.dp).semantics { contentDescription = "${person.name}在${stop.label}" }) {
                        if (person.resident != null && person.avatar.isNullOrBlank()) {
                            Box(Modifier.fillMaxSize().clip(CircleShape).background(Color(0xFFE0EED6)), contentAlignment = Alignment.Center) {
                                NativeResidentMiniature(person.resident, Modifier.size(24.dp, 33.dp))
                            }
                        } else {
                            LuluProfileAvatar(person.avatar, person.name.take(1).ifBlank { "角" }, 30,
                                Modifier.clip(CircleShape))
                        }
                    }
                }
            }
            Spacer(Modifier.height(3.dp))
        }
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFFFDFCF2),
            border = BorderStroke(1.dp, Color(0xFFD6E4C4)), shadowElevation = 1.dp) {
            Text(stop.label, Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                fontSize = 12.sp, color = Color(0xFF294B37), fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun DrawScope.atlasTree(at: Offset, r: Float) {
    drawOval(Color(0xFF7B9B66).copy(alpha = .27f), at + Offset(-r, r * .6f), Size(r * 2, r * .7f))
    drawRoundRect(Color(0xFFA1815B), at + Offset(-r * .12f, 0f), Size(r * .24f, r * 1.1f), CornerRadius(2f))
    drawCircle(Color(0xFF72AD70), r, at)
    drawCircle(Color(0xFFA7CF7D), r * .72f, at + Offset(-r * .22f, -r * .22f))
}

private fun DrawScope.atlasBuilding(code: String) {
    val w = size.width
    val h = size.height
    val home = code.startsWith("home:") || code.startsWith("resident-home:")
    val garden = code == DigitalWorldPublicPlaces.COURTYARD || code.startsWith("shared:discovered:")
    drawOval(Color(0xFF91B27B).copy(alpha = .38f), Offset(w * .08f, h * .68f), Size(w * .84f, h * .24f))
    if (code == DigitalWorldStore.CLOUD_MEADOW) {
        repeat(5) { i -> drawCircle(Color(0xFFF9FCF0), h * (.15f + (i % 2) * .07f), Offset(w * (.23f + i * .13f), h * (.55f - (i % 2) * .12f))) }
        atlasTree(Offset(w * .18f, h * .43f), h * .10f)
        return
    }
    if (garden) {
        drawOval(Color(0xFF78C1BB), Offset(w * .22f, h * .40f), Size(w * .58f, h * .35f))
        drawOval(Color(0xFFB6E4D2), Offset(w * .28f, h * .44f), Size(w * .46f, h * .24f))
        atlasTree(Offset(w * .18f, h * .36f), h * .15f)
        atlasTree(Offset(w * .80f, h * .26f), h * .17f)
        return
    }
    val roof = when (code) {
        DigitalWorldStore.OWNER_HOME_CODE -> Color(0xFFD88D71)
        DigitalWorldPublicPlaces.CAFE -> Color(0xFFB97D52)
        DigitalWorldPublicPlaces.GAME_HALL -> Color(0xFF708FB2)
        DigitalWorldPublicPlaces.SHOP -> Color(0xFFD7A452)
        else -> Color(0xFF75A68A)
    }
    val body = if (home) Color(0xFFF8E9C9) else Color(0xFFFFF3D9)
    drawRoundRect(body, Offset(w * .19f, h * .36f), Size(w * .62f, h * .43f), CornerRadius(3.dp.toPx()))
    drawRoundRect(Color(0xFFCDBB97), Offset(w * .19f, h * .72f), Size(w * .62f, h * .07f), CornerRadius(2f))
    val shape = Path().apply {
        moveTo(w * .10f, h * .39f); lineTo(w * .48f, h * .06f)
        lineTo(w * .89f, h * .39f); close()
    }
    drawPath(shape, roof)
    drawLine(Color.White.copy(alpha = .34f), Offset(w * .26f, h * .27f), Offset(w * .65f, h * .27f), 2.dp.toPx(), StrokeCap.Round)
    drawRoundRect(Color(0xFF8D8269), Offset(w * .45f, h * .52f), Size(w * .13f, h * .27f), CornerRadius(2f))
    listOf(.26f, .65f).forEach { x ->
        drawRoundRect(Color(0xFF9AC8C5), Offset(w * x, h * .49f), Size(w * .10f, h * .14f), CornerRadius(2f))
        drawLine(Color(0xFFF8F7E7), Offset(w * (x + .05f), h * .49f), Offset(w * (x + .05f), h * .63f), 1.dp.toPx())
    }
    if (!home) {
        drawRoundRect(roof, Offset(w * .27f, h * .35f), Size(w * .46f, h * .10f), CornerRadius(2f))
        repeat(5) { i -> drawRect(Color(0xFFFDF1D9).copy(alpha = .8f), Offset(w * (.28f + i * .09f), h * .35f), Size(w * .038f, h * .10f)) }
    }
    atlasTree(Offset(w * .11f, h * .66f), h * .10f)
    atlasTree(Offset(w * .90f, h * .65f), h * .12f)
}
