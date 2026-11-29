package com.jiacimu.lulu.data

import android.content.Context
import android.location.Location
import com.jiacimu.lulu.system.LuluLocationProvider
import com.jiacimu.lulu.system.LuluAmapLocation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Device-local reference points supplied by the user. Authorized roles receive saved location references and current matches. */
internal object PersonalPlacesStore {
    private const val PLACES = "places"
    private val updates = MutableStateFlow(0L)
    val revisions = updates.asStateFlow()

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences("lulu_personal_places", Context.MODE_PRIVATE)

    fun places(context: Context): List<PersonalPlace> {
        val raw = prefs(context).getString(PLACES, null) ?: return emptyList()
        return runCatching { JSONArray(raw) }.getOrNull()?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val name = item.optString("name")
                val latitude = item.optDouble("latitude")
                val longitude = item.optDouble("longitude")
                val accuracy = item.optDouble("accuracy")
                if (id.isBlank() || !PersonalPlace.validName(name) || !PersonalPlace.validCoordinates(latitude, longitude) ||
                    !accuracy.isFinite() || accuracy <= 0 || accuracy > PersonalPlace.MAX_ANCHOR_ERROR_METERS) return@mapNotNull null
                PersonalPlace(id, name, latitude, longitude, accuracy,
                    PersonalPlace.cleanAddress(item.optString("address")), item.optString("addressSource").takeIf { it == "user" || it == "map" }.orEmpty())
            }.take(PersonalPlace.MAX_PLACES)
        }.orEmpty()
    }

    @Synchronized fun save(context: Context, id: String?, name: String, fix: Location?, address: String? = null): String? {
        val clean = name.trim()
        if (!PersonalPlace.validName(clean)) return "请输入 1–${PersonalPlace.MAX_NAME_LENGTH} 个字的地点名称"
        val places = places(context)
        val previous = places.firstOrNull { it.id == id }
        if (id != null && previous == null) return "这个地点已删除"
        if (places.any { it.id != id && it.name.equals(clean, ignoreCase = true) }) return "已经有同名地点"
        if (previous == null && places.size >= PersonalPlace.MAX_PLACES) return "常用地点已满"
        val place = if (fix == null) {
            previous?.copy(name = clean, address = address?.let { PersonalPlace.cleanAddress(it) } ?: previous.address,
                addressSource = if (address == null) previous.addressSource else if (address.isBlank()) "" else "user") ?: return "还没有获取当前位置"
        } else {
            if (!LuluLocationProvider.preciseAllowed(context) || !LuluLocationProvider.systemEnabled(context) ||
                !LuluLocationProvider.valid(fix, 30_000L) || fix.accuracy > PersonalPlace.MAX_ANCHOR_ERROR_METERS) {
                return "定位还不够准，请在这个地点重新定位"
            }
            val detected = PersonalPlace.cleanAddress(LuluAmapLocation.readableAddress(fix))
            val entered = PersonalPlace.cleanAddress(address.orEmpty())
            PersonalPlace(id ?: UUID.randomUUID().toString(), clean, fix.latitude, fix.longitude, fix.accuracy.toDouble(),
                entered.ifBlank { detected }, if (entered.isNotBlank()) "user" else if (detected.isNotBlank()) "map" else "")
        }
        val updated = if (previous == null) places + place else places.map { if (it.id == id) place else it }
        return if (persist(context, updated)) null else "保存失败，请重试"
    }

    @Synchronized fun fillAddress(context: Context, original: PersonalPlace, address: String): Boolean {
        val list = places(context)
        val current = list.firstOrNull { it.id == original.id } ?: return false
        val clean = PersonalPlace.cleanAddress(address)
        if (clean.isBlank() || current.address.isNotBlank() || current.latitude != original.latitude ||
            current.longitude != original.longitude) return false
        return persist(context, list.map { if (it.id == original.id) it.copy(address = clean, addressSource = "map") else it })
    }

    @Synchronized fun remove(context: Context, id: String): Boolean =
        persist(context, places(context).filterNot { it.id == id })

    fun observe(places: List<PersonalPlace>, fix: Location?, now: Long): PersonalPlace.Observation =
        PersonalPlace.identify(places, fix?.takeIf { LuluLocationProvider.valid(it, PersonalPlace.MAX_FIX_AGE_MILLIS) }
            ?.let { DevicePositionObservation(it.time, it.latitude, it.longitude, it.accuracy.toDouble()) }, now)

    private fun persist(context: Context, places: List<PersonalPlace>): Boolean {
        val array = JSONArray()
        places.forEach { place ->
            array.put(JSONObject().put("id", place.id).put("name", place.name).put("latitude", place.latitude)
                .put("longitude", place.longitude).put("accuracy", place.accuracyMeters)
                .put("address", place.address).put("addressSource", place.addressSource))
        }
        if (!prefs(context).edit().putString(PLACES, array.toString()).commit()) return false
        updates.value += 1
        return true
    }
}
