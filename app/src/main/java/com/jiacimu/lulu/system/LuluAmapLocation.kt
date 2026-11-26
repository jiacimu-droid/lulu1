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
    fun enabled(context: Context): Boolean = prefs(context).getBoolean("consent", false) && key(context).isNotBlank()
    private fun key(context: Context): String = prefs(context).getString("key", "").orEmpty()
    fun hasKey(context: Context) = key(context).isNotBlank()

    /** Called from the visible, explicitly accepted settings dialog. */
    fun configure(context: Context, key: String) {
        require(key.trim().matches(Regex("[A-Za-z0-9]{16,128}"))) { "请输入高德 Android SDK Key" }
        check(prefs(context).edit().putString("key", key.trim()).putBoolean("consent", true).commit())
        abort?.invoke()
        last = null
        diagnostic.value = "高德已配置，等待测试实际定位"
        updates.value += 1
    }

    fun disable(context: Context) {
        val wasEnabled = enabled(context)
        check(prefs(context).edit().remove("key").putBoolean("consent", false).commit())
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

    fun cached(context: Context): Location? {
        if (!enabled(context) || !LuluLocationProvider.preciseAllowed(context) ||
            !LuluLocationProvider.systemEnabled(context)) return null
        return last?.location?.takeIf { LuluLocationProvider.valid(it, 120_000L) }?.let { Location(it) }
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

    suspend fun fresh(context: Context): Location? = mutex.withLock {
        val app = context.applicationContext
        if (!enabled(app)) return@withLock null
        if (!LuluLocationProvider.preciseAllowed(app) || !LuluLocationProvider.systemEnabled(app)) {
            last = null
            diagnostic.value = "请开启系统位置并授权精确定位"
            return@withLock null
        }
        val requestedKey = key(app)
        withContext(Dispatchers.Main.immediate) {
            if (!enabled(app) || requestedKey != key(app)) return@withContext null
            diagnostic.value = "高德高精度定位中…"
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
                                setLocationMode(AMapLocationClientOption.AMapLocationMode.Hight_Accuracy)
                                setOnceLocation(true)
                                setOnceLocationLatest(true)
                                setLocationCacheEnable(false)
                                setMockEnable(false)
                                // SDK 6.4.9+: request the address explicitly after the fix.
                                setNeedAddress(false)
                                setOffset(false)
                                setHttpTimeOut(12_000L)
                            }
                            client.setLocationOption(options)
                            client.setLocationListener { raw ->
                                if (!continuation.isActive) return@setLocationListener
                                if (!enabled(app) || requestedKey != key(app)) {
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
                            client.startLocation()
                        } catch (_: Exception) {
                            diagnostic.value = "高德定位初始化失败，请检查 SDK Key 和定位权限"
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                }
                if (!enabled(app) || requestedKey != key(app)) return@withContext null
                if (located == null) {
                    last = null
                    if (diagnostic.value == "高德高精度定位中…") diagnostic.value = "高德定位超时，未使用旧位置"
                    return@withContext null
                }
                val permitted = { enabled(app) && requestedKey == key(app) &&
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
