package com.jiacimu.lulu.system

import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import org.json.JSONObject
import org.json.JSONArray
import java.net.URLEncoder
import com.jiacimu.lulu.data.PersonalPlacesStore
import com.jiacimu.lulu.data.LocationReadPermit
import kotlin.coroutines.resume

/** A real AMap Android SDK source. No initialization before explicit consent.
 * Only unshifted WGS84 fixes enter the shared device/home/weather pipeline. */
internal object LuluAmapLocation {
    private const val PREFS = "lulu_amap_location_v1"
    const val PROVIDER = "高德"
    private val mutex = Mutex()
    private val updates = MutableStateFlow(0L)
    val revisions = updates.asStateFlow()
    private val diagnostic = MutableStateFlow("尚未配置高德定位")
    val status = diagnostic.asStateFlow()
    private data class Sample(val location: Location, val area: String, val street: String, val address: String)
    internal data class Inspection(val location: Location, val area: String, val street: String, val address: String, val fresh: Boolean)
    // In-memory only; owner can inspect the last SDK result even after its freshness expires.
    // Never expose it when device permission or provider consent has been revoked.
    fun inspection(context: Context): Inspection? {
        if (!enabled(context) || !LuluLocationProvider.preciseAllowed(context) ||
            !LuluLocationProvider.systemEnabled(context)) return null
        val sample = last ?: return null
        return Inspection(Location(sample.location), sample.area, sample.street, sample.address,
            LuluLocationProvider.valid(sample.location, 120_000L))
    }
    @Volatile private var last: Sample? = null
    private var activeClient: AMapLocationClient? = null
    private var abort: (() -> Unit)? = null

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun sourceVersion(context: Context): Long = prefs(context).getLong("location_source_epoch_v1", 0L)
    fun enabled(context: Context): Boolean = prefs(context).getBoolean("consent", false) && key(context).isNotBlank()
    private fun key(context: Context): String = prefs(context).getString("key", "").orEmpty()
    fun hasKey(context: Context) = key(context).isNotBlank()
    fun webMode(context: Context): Boolean = prefs(context).getString("mode", "sdk") == "web"
    fun navigationEnabled(context: Context): Boolean =
        enabled(context) && webMode(context) && prefs(context).getBoolean("navigation", false)
    fun setNavigationEnabled(context: Context, allow: Boolean) {
        check(!allow || (enabled(context) && webMode(context))) { "请先启用高德 Web 服务" }
        check(LocationReadPermit.changeSource(prefs(context), prefs(context).edit().putBoolean("navigation", allow)))
        updates.value += 1
    }

    /** Called from the visible, explicitly accepted settings dialog. */
    fun configure(context: Context, key: String, web: Boolean = false) {
        require(key.trim().matches(Regex("[A-Za-z0-9]{16,128}"))) { "请输入高德 Key" }
        val previousSdk = enabled(context) && !webMode(context)
        check(LocationReadPermit.changeSource(prefs(context), prefs(context).edit().putString("key", key.trim())
            .putString("mode", if (web) "web" else "sdk").remove("navigation").putBoolean("consent", true)))
        if (previousSdk && web) {
            activeClient?.let { runCatching { it.stopLocation() } }
            runCatching { AMapLocationClient.updatePrivacyAgree(context.applicationContext, false) }
        }
        abort?.invoke()
        last = null
        diagnostic.value = "高德已配置，等待测试实际定位"
        updates.value += 1
    }

    fun disable(context: Context) {
        val wasEnabled = enabled(context) && !webMode(context)
        check(LocationReadPermit.changeSource(prefs(context),
            prefs(context).edit().remove("key").remove("mode").remove("navigation").putBoolean("consent", false)))
        abort?.invoke()
        last = null
        if (wasEnabled) {
            activeClient?.let { client -> runCatching { client.stopLocation() } }
            runCatching { AMapLocationClient.updatePrivacyAgree(context.applicationContext, false) }
        }
        diagnostic.value = "高德已关闭；使用系统定位"
        updates.value += 1
    }

    @Suppress("DEPRECATION")
    fun signingSha1(context: Context): String = runCatching {
        val manager = context.packageManager
        val info = manager.getPackageInfo(context.packageName, if (Build.VERSION.SDK_INT >= 28)
            PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        signatures.orEmpty().joinToString("\n") { signature ->
            MessageDigest.getInstance("SHA-1").digest(signature.toByteArray())
                .joinToString(":") { "%02X".format(it.toInt() and 0xff) }
        }
    }.getOrDefault("")

    fun cached(context: Context, maxAgeMillis: Long = 120_000L): Location? {
        if (!enabled(context) || !LuluLocationProvider.preciseAllowed(context) ||
            !LuluLocationProvider.systemEnabled(context)) return null
        return last?.location?.takeIf { LuluLocationProvider.valid(it, maxAgeMillis) }?.let { Location(it) }
    }

    private fun matchingSample(location: Location): Sample? = last?.takeIf {
        location.provider == PROVIDER && it.location.time == location.time &&
            it.location.latitude == location.latitude && it.location.longitude == location.longitude
    }

    fun area(location: Location): String = matchingSample(location)?.area.orEmpty()

    /** Use the SDK's actual address, not a fabricated POI or exact building claim.
     * A low-accuracy fix may only describe a broad administrative area. */
    internal fun roleAddress(area: String, street: String, address: String, accuracy: Float): String =
        if (accuracy.isFinite() && accuracy > 0f && accuracy <= 100f)
            address.ifBlank { listOf(area, street).filter(String::isNotBlank).distinct().joinToString("，") }
        else area

    fun readableAddress(location: Location): String = matchingSample(location)?.let {
        roleAddress(it.area, it.street, it.address, location.accuracy)
    }.orEmpty()

    fun addressGranularity(location: Location): String = matchingSample(location)?.let {
        if (location.accuracy in 0.01f..100f && (it.address.isNotBlank() || it.street.isNotBlank()))
            "sdk_approximate_address" else if (it.area.isNotBlank()) "administrative_area" else "unavailable"
    } ?: "unavailable"

    /** Accept only real GPS / Wi-Fi / cell / system network fixes, never SDK
     * previous/cache/coarse permission results as independent observations. */
    internal fun acceptsResult(type: Int, coordinateType: String): Boolean =
        type in setOf(1, 5, 6, 12) && coordinateType.equals("WGS84", ignoreCase = true)

    @Suppress("DEPRECATION")
    private fun convert(raw: AMapLocation): Location? {
        if (raw.errorCode != 0 || !acceptsResult(raw.locationType, raw.coordType.orEmpty())) return null
        if (if (Build.VERSION.SDK_INT >= 31) raw.isMock else raw.isFromMockProvider) return null
        val location = Location(PROVIDER).apply {
            latitude = raw.latitude
            longitude = raw.longitude
            accuracy = raw.accuracy
            time = raw.time
            // Preserve the measurement time. Do not restamp a cached coordinate.
            if (raw.elapsedRealtimeNanos > 0L) elapsedRealtimeNanos = raw.elapsedRealtimeNanos
        }
        return location.takeIf { LuluLocationProvider.valid(it, 30_000L) }
    }

    private fun sample(fix: Location, raw: AMapLocation): Sample {
        val area = listOf(raw.country, raw.province, raw.city, raw.district)
            .filterNotNull().map(String::trim).filter(String::isNotBlank).distinct().joinToString("，")
        val street = listOf(raw.street, raw.streetNum).filterNotNull()
            .map(String::trim).filter(String::isNotBlank).distinct().joinToString("")
        val address = raw.address.orEmpty().trim().take(300)
        return Sample(fix, area, street, address)
    }

    // One explicit reverse-geocoding request per fresh fix, on the same consented
    // SDK client. Its result describes the original fix; never replace its coordinates
    // or measurement time with a geocoder response.
    private suspend fun enrich(client: AMapLocationClient, raw: AMapLocation,
                               base: Sample, allowed: () -> Boolean): Sample {
        val result = withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine<Sample?> { c ->
                abort = { if (c.isActive) c.resume(null) }
                try {
                    client.setReGeoLocationCallback { reply ->
                        if (c.isActive) {
                            if (!allowed() || reply == null || reply.errorCode != 0) c.resume(null)
                            else {
                                val enriched = sample(base.location, reply)
                                c.resume(enriched.takeIf {
                                    it.address.isNotBlank() || it.street.isNotBlank() || it.area.isNotBlank()
                                })
                            }
                        }
                    }
                    if (allowed()) client.getReGeoLocation(raw) else if (c.isActive) c.resume(null)
                } catch (_: Exception) {
                    if (c.isActive) c.resume(null)
                }
            }
        }
        return result ?: base
    }

    private class WebFailure(val reason: String) : Exception()

    internal data class WebAddress(val area: String, val street: String, val address: String)

    private fun JSONObject.field(name: String): String =
        (opt(name) as? String)?.trim().orEmpty()

    internal fun parseWebAddress(root: JSONObject): WebAddress {
        val geo = root.optJSONObject("regeocode") ?: return WebAddress("", "", "")
        val parts = geo.optJSONObject("addressComponent") ?: JSONObject()
        val area = listOf("country", "province", "city", "district").map { parts.field(it) }
            .filter(String::isNotBlank).distinct().joinToString("，")
        val road = parts.optJSONObject("streetNumber") ?: JSONObject()
        val street = (road.field("street") + road.field("number")).take(150)
        return WebAddress(area.take(200), street, geo.field("formatted_address").take(300))
    }

    // Fixed HTTPS endpoint; never log the URL, user coordinates, or the key.
    private fun webRequest(path: String, query: String, key: String): JSONObject {
        val conn = URL("https://restapi.amap.com/v3/$path?$query&output=JSON&key=$key")
            .openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 5_000
            conn.readTimeout = 6_000
            val code = conn.responseCode
            if (code !in 200..299) throw WebFailure("HTTP $code")
            val root = conn.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (root.field("status") != "1") {
                val infoCode = root.field("infocode").takeIf { it.matches(Regex("[0-9]{1,10}")) }
                throw WebFailure("高德服务错误码 " + (infoCode ?: "未知"))
            }
            return root
        } finally { conn.disconnect() }
    }

    private fun gcjCoordinate(latitude: Double, longitude: Double, request: (String, String) -> JSONObject): String {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "无有效坐标" }
        val gps = String.format(Locale.US, "%.6f,%.6f", longitude, latitude)
        return validatedGcj(request("assistant/coordinate/convert", "locations=$gps&coordsys=gps").field("locations"))
    }

    private fun validatedGcj(raw: String): String {
        val coords = raw.split(",").map { it.toDoubleOrNull() }
        val lon = coords.getOrNull(0)
        val lat = coords.getOrNull(1)
        require(coords.size == 2 && lon != null && lat != null && lon in -180.0..180.0 && lat in -90.0..90.0) {
            "高德未返回有效坐标"
        }
        return String.format(Locale.US, "%.6f,%.6f", lon, lat)
    }

    /** Explicit settings action: reverse-geocode the saved anchor, never the current fix. */
    suspend fun resolveSavedAddress(context: Context, latitude: Double, longitude: Double): String =
        withContext(Dispatchers.IO) {
            val requestedKey = key(context)
            val revision = revisions.value
            fun permitted() = enabled(context) && webMode(context) && requestedKey == key(context) &&
                revisions.value == revision && LuluLocationProvider.preciseAllowed(context)
            if (!permitted()) return@withContext ""
            try {
                val request: (String, String) -> JSONObject = { path, query ->
                    check(permitted())
                    webRequest(path, query, requestedKey)
                }
                val point = gcjCoordinate(latitude, longitude, request)
                val result = parseWebAddress(request("geocode/regeo", "location=$point&extensions=base"))
                if (permitted()) result.address.ifBlank { listOf(result.area, result.street).filter(String::isNotBlank).joinToString("，") }
                else ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { "" }
        }

    private data class MapOrigin(val label: String, val latitude: Double, val longitude: Double, val sampleAt: Long?)
    private suspend fun mapOrigin(context: Context, name: String, allowed: () -> Boolean): MapOrigin {
        check(allowed()) { "位置权限已关闭" }
        if (name.isNotBlank() && name != "current") {
            val place = PersonalPlacesStore.places(context).singleOrNull { it.name == name }
                ?: error("未找到指定的已保存地点")
            return MapOrigin(place.name, place.latitude, place.longitude, null)
        }
        val fix = LuluLocationProvider.bestSystemLocation(context)?.takeIf {
            LuluLocationProvider.valid(it, 30_000L) && it.accuracy <= 100f
        } ?: LuluLocationProvider.freshLocation(context, allowed)
        check(allowed()) { "位置权限已关闭" }
        require(fix != null && LuluLocationProvider.valid(fix, 120_000L) && fix.accuracy <= 100f) {
            "当前位置不够新鲜或不够准确，不能据此推荐附近路线"
        }
        return MapOrigin("当前位置", fix.latitude, fix.longitude, fix.time)
    }

    /** One real query per chosen action. No key, raw URL or untrusted error returned to the model. */
    suspend fun mapTool(context: Context, tool: String, args: JSONObject, roleAllowed: () -> Boolean): String {
        val requestedKey = key(context)
        val revision = revisions.value
        fun permitted() = navigationEnabled(context) && requestedKey == key(context) &&
            revisions.value == revision && roleAllowed() && LuluLocationProvider.systemEnabled(context)
        return try {
            check(permitted()) { "未开启高德周边与路线或位置权限已关闭" }
            val origin = mapOrigin(context, args.optString("origin", "current").trim(), ::permitted)
            withContext(Dispatchers.IO) {
                val request: (String, String) -> JSONObject = { path, query ->
                    check(permitted()) { "地图授权已撤回" }
                    webRequest(path, query, requestedKey)
                }
                val start = gcjCoordinate(origin.latitude, origin.longitude, request)
                val output = when (tool) {
                    "search_nearby" -> {
                        val keyword = args.optString("keyword").trim().take(80)
                        require(keyword.isNotBlank()) { "请提供要搜索的地点关键词" }
                        val encoded = URLEncoder.encode(keyword, "UTF-8")
                        val radius = args.optInt("radiusMeters", 1500).coerceIn(100, 5000)
                        val response = request("place/around", "location=$start&keywords=$encoded&radius=$radius&offset=8&page=1&sortrule=distance&extensions=all")
                        val pois = response.optJSONArray("pois") ?: JSONArray()
                        val results = JSONArray()
                        for (i in 0 until minOf(pois.length(), 8)) {
                            val poi = pois.optJSONObject(i) ?: continue
                            val id = poi.field("id")
                            val name = poi.field("name")
                            if (id.isBlank() || name.isBlank()) continue
                            val item = JSONObject().put("poiId", id).put("name", name.take(120))
                                .put("address", poi.field("address").take(250)).put("type", poi.field("type").take(100))
                            poi.field("distance").toIntOrNull()?.takeIf { it >= 0 }?.let { item.put("straightDistanceMeters", it) }
                            val business = poi.optJSONObject("biz_ext")
                            business?.field("rating")?.toDoubleOrNull()?.takeIf { it in 0.0..5.0 }?.let { item.put("rating", it) }
                            business?.field("cost")?.toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { item.put("reportedCostCny", it) }
                            results.put(item)
                        }
                        JSONObject().put("success", true).put("places", results).put("radiusMeters", radius)
                            .put("note", "高德搜索结果，距离为周边搜索距离，不是步行路程；评分、价格若无返回则未知，不能保证营业或口味。用 poiId 查询步行路线。")
                    }
                    "walking_route" -> {
                        val destinationName = args.optString("destinationPlace").trim()
                        val poiId = args.optString("poiId").trim()
                        require((destinationName.isNotBlank()) != (poiId.isNotBlank())) { "请选择一个保存地点名或实际搜索返回的 poiId" }
                        val (destination, end) = if (destinationName.isNotBlank()) {
                            val place = PersonalPlacesStore.places(context).singleOrNull { it.name == destinationName }
                                ?: error("未找到目的地点")
                            place.name to gcjCoordinate(place.latitude, place.longitude, request)
                        } else {
                            require(poiId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "无效 poiId" }
                            val poi = request("place/detail", "id=$poiId").optJSONArray("pois")?.optJSONObject(0)
                                ?: error("高德未找到该地点")
                            poi.field("name") to validatedGcj(poi.field("location"))
                        }
                        val path = request("direction/walking", "origin=$start&destination=$end").optJSONObject("route")
                            ?.optJSONArray("paths")?.optJSONObject(0) ?: error("高德未返回步行路线")
                        val distance = path.field("distance").toIntOrNull()?.takeIf { it >= 0 } ?: error("高德未返回有效路程")
                        val duration = path.field("duration").toIntOrNull()?.takeIf { it >= 0 } ?: error("高德未返回有效耗时")
                        val steps = path.optJSONArray("steps") ?: JSONArray()
                        val instructions = JSONArray()
                        for (i in 0 until minOf(steps.length(), 60)) {
                            val step = steps.optJSONObject(i) ?: continue
                            val instruction = step.field("instruction")
                            if (instruction.isNotBlank()) instructions.put(instruction.take(250))
                        }
                        JSONObject().put("success", true).put("destination", destination)
                            .put("distanceMeters", distance).put("durationSeconds", duration)
                            .put("instructions", instructions).put("stepsTruncated", steps.length() > 60)
                            .put("note", "这是查询时的路线方案，不是实时转向导航；用户移动后需重新查询，注意现场道路与安全。")
                    }
                    else -> error("未知地图工具")
                }
                check(permitted()) { "地图授权已撤回" }
                output.put("source", "高德地图").put("origin", origin.label)
                    .put("originSampleAt", origin.sampleAt?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
                    .put("queriedAt", java.time.Instant.now().toString()).toString()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: WebFailure) { JSONObject().put("success", false).put("error", failure.reason).toString() }
        catch (_: Exception) { JSONObject().put("success", false)
            .put("error", "地图查询未完成，请检查授权、定位、地点参数、网络或高德服务权限；没有可确认结果").toString() }
    }

    private suspend fun freshWeb(app: Context, requestedKey: String, precise: Boolean, permitted: () -> Boolean): Location? {
        diagnostic.value = "设备定位中（高德 Web 地址模式）…"
        val device = LuluLocationProvider.freshDeviceFix(app, precise, permitted)
        if (!permitted()) return null
        if (device == null) {
            last = null
            diagnostic.value = "未获得新鲜设备坐标，未请求高德地址"
            return null
        }
        val fix = Location(device).apply { provider = PROVIDER }
        val base = Sample(fix, "", "", "")
        var failure = ""
        diagnostic.value = "设备坐标已获取 · 高德 Web 正在解析地址…"
        val answer = try {
            withContext(Dispatchers.IO) {
                if (!permitted()) return@withContext base
                val gps = String.format(Locale.US, "%.6f,%.6f", fix.longitude, fix.latitude)
                // Web geocoding expects GCJ-02; preserve the original WGS84 fix for perception.
                val converted = webRequest("assistant/coordinate/convert", "locations=$gps&coordsys=gps", requestedKey)
                    .field("locations")
                val coords = converted.split(",").map { it.toDoubleOrNull() }
                val lng = coords.getOrNull(0)
                val lat = coords.getOrNull(1)
                if (coords.size != 2 || lng == null || lat == null || lng !in -180.0..180.0 || lat !in -90.0..90.0)
                    throw WebFailure("坐标转换未返回有效结果")
                if (!permitted()) return@withContext base
                val gcj = String.format(Locale.US, "%.6f,%.6f", lng, lat)
                val result = parseWebAddress(webRequest("geocode/regeo", "location=$gcj&extensions=base", requestedKey))
                Sample(fix, result.area, result.street, result.address)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: WebFailure) { failure = e.reason; base }
        catch (_: java.net.SocketTimeoutException) { failure = "网络请求超时"; base }
        catch (_: java.io.IOException) { failure = "网络连接失败"; base }
        catch (_: Exception) { failure = "地址响应解析失败"; base }
        if (!permitted()) return null
        if (!LuluLocationProvider.valid(fix, 120_000L)) {
            last = null
            diagnostic.value = "本次设备坐标已过期，请重新定位"
            return null
        }
        last = answer
        diagnostic.value = "设备定位成功 · 高德 Web · " +
            (if (answer.address.isNotBlank() || answer.street.isNotBlank()) "已获取地址"
            else if (answer.area.isNotBlank()) "仅行政区"
            else failure.ifBlank { "高德未返回地址" }) +
            " · ${fix.accuracy.toInt()}米 · " +
            java.time.Instant.ofEpochMilli(fix.time).atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
        return Location(fix)
    }

    suspend fun fresh(context: Context, precise: Boolean = true, roleAllowed: () -> Boolean = { true }): Location? = mutex.withLock {
        val app = context.applicationContext
        if (!roleAllowed() || !enabled(app)) return@withLock null
        if (!LuluLocationProvider.preciseAllowed(app) || !LuluLocationProvider.systemEnabled(app)) {
            last = null
            diagnostic.value = "请开启系统位置并授权精确定位"
            return@withLock null
        }
        val requestedKey = key(app)
        val revision = revisions.value
        if (webMode(app)) return@withLock freshWeb(app, requestedKey, precise) {
            roleAllowed() && enabled(app) && webMode(app) && requestedKey == key(app) && revision == revisions.value &&
                LuluLocationProvider.preciseAllowed(app) && LuluLocationProvider.systemEnabled(app)
        }
        withContext(Dispatchers.Main.immediate) {
            if (!roleAllowed() || !enabled(app) || webMode(app) || requestedKey != key(app) || revision != revisions.value) return@withContext null
            diagnostic.value = if (precise) "高德高精度定位中…" else "高德低功耗定位中…"
            try {
                val located = withTimeoutOrNull(16_000L) {
                    suspendCancellableCoroutine<Pair<Sample, AMapLocation>?> { continuation ->
                        try {
                            AMapLocationClient.updatePrivacyShow(app, true, true)
                            AMapLocationClient.updatePrivacyAgree(app, true)
                            AMapLocationClient.setApiKey(requestedKey)
                            val client = AMapLocationClient(app)
                            activeClient = client
                            abort = { if (continuation.isActive) continuation.resume(null) }
                            val options = AMapLocationClientOption().apply {
                                setLocationMode(if (precise) AMapLocationClientOption.AMapLocationMode.Hight_Accuracy else AMapLocationClientOption.AMapLocationMode.Battery_Saving)
                                setOnceLocation(true)
                                setOnceLocationLatest(precise)
                                setLocationCacheEnable(false)
                                setMockEnable(false)
                                // Prefer the SDK's combined coordinate/address result; explicitly enrich GPS-only fixes.
                                setNeedAddress(true)
                                setOffset(false)
                                setHttpTimeOut(12_000L)
                            }
                            client.setLocationOption(options)
                            client.setLocationListener { raw ->
                                if (!continuation.isActive) return@setLocationListener
                                if (!roleAllowed() || !enabled(app) || webMode(app) || requestedKey != key(app) || revision != revisions.value) {
                                    continuation.resume(null)
                                    return@setLocationListener
                                }
                                val fix = raw?.let(::convert)
                                if (fix == null) {
                                    diagnostic.value = if (raw == null) "高德未返回定位"
                                        else if (raw.errorCode != 0) "高德定位失败，错误码 ${raw.errorCode}"
                                        else "高德返回缓存、坐标系不符或不可靠位置（类型 ${raw.locationType}），未用于出入判断"
                                    continuation.resume(null)
                                } else if (raw != null) {
                                    continuation.resume(sample(fix, raw) to raw)
                                } else continuation.resume(null)
                            }
                            if (roleAllowed()) client.startLocation() else if (continuation.isActive) continuation.resume(null)
                        } catch (_: Exception) {
                            diagnostic.value = "高德定位初始化失败，请检查 SDK Key 和定位权限"
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                }
                if (!roleAllowed() || !enabled(app) || webMode(app) || requestedKey != key(app) || revision != revisions.value) return@withContext null
                if (located == null) {
                    last = null
                    if (diagnostic.value.endsWith("定位中…")) diagnostic.value = "高德定位超时，未使用旧位置"
                    return@withContext null
                }
                val permitted = { roleAllowed() && enabled(app) && !webMode(app) && requestedKey == key(app) && revision == revisions.value &&
                    LuluLocationProvider.preciseAllowed(app) && LuluLocationProvider.systemEnabled(app) }
                if (!permitted()) return@withContext null
                val base = located.first
                val client = activeClient
                val answer = if (client != null && base.address.isBlank() && base.street.isBlank()) {
                    diagnostic.value = "高德坐标已获取 · 正在解析地址…"
                    enrich(client, located.second, base, permitted)
                } else base
                if (!permitted()) return@withContext null
                last = answer
                diagnostic.value = "高德定位成功 · " +
                    (if (answer.address.isNotBlank() || answer.street.isNotBlank()) "已获取地址" else if (answer.area.isNotBlank()) "仅行政区" else "逆地理编码未返回地址（或超时）") +
                    " · ${answer.location.accuracy.toInt()}米 · " +
                    java.time.Instant.ofEpochMilli(answer.location.time).atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
                Location(answer.location)
            } catch (cancelled: CancellationException) { throw cancelled }
            finally {
                abort = null
                activeClient?.let { client ->
                    runCatching { client.stopLocation() }
                    runCatching { client.onDestroy() }
                }
                activeClient = null
            }
        }
    }
}
