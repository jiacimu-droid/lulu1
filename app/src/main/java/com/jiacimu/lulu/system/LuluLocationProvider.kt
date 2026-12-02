package com.jiacimu.lulu.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Granularity
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

object LuluLocationProvider {
    @Volatile private var recent: Location? = null
    private val acquisition = Mutex()
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastAttemptElapsed: Long? = null
    internal const val CURRENT_AGE_MS = 120_000L
    internal const val OBSERVATION_AGE_MS = 10 * 60_000L
    internal const val AUTOMATIC_INTERVAL_MS = 5 * 60_000L
    internal const val ZONE_CONFIRM_INTERVAL_MS = 2 * 60_000L

    internal fun automaticDue(last: Long?, now: Long, interval: Long): Boolean =
        last == null || now < last || now - last >= interval

    /** Shared hardware budget: callers may reuse a real fix, never restamp it.
     * Ordinary context assembly never waits for this work. Explicit requests bypass
     * the automatic cooldown while serializing hardware access with background work. */
    internal suspend fun automaticLocation(
        context: Context, precise: Boolean = false, allowed: () -> Boolean,
    ): Location? {
        val app = context.applicationContext
        if (!allowed() || !preciseAllowed(app) || !systemEnabled(app)) return null
        fun cached() = bestSystemLocation(app)?.takeIf { !precise || it.accuracy <= 100f }
        cached()?.let { return it }
        if (!acquisition.tryLock()) return null
        try {
            if (!allowed()) return null
            cached()?.let { return it }
            val now = SystemClock.elapsedRealtime()
            val interval = if (precise) ZONE_CONFIRM_INTERVAL_MS else AUTOMATIC_INTERVAL_MS
            if (!automaticDue(lastAttemptElapsed, now, interval)) return null
            lastAttemptElapsed = now
            val result = withTimeoutOrNull(if (precise) 25_000L else 18_000L) {
                acquireFresh(app, precise)
            }
            return if (allowed()) result else null
        } finally { acquisition.unlock() }
    }

    internal fun requestAutomaticRefresh(context: Context, allowed: () -> Boolean) {
        val app = context.applicationContext
        refreshScope.launch {
            try { automaticLocation(app, allowed = allowed) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* No fix is not evidence of a current location. */ }
        }
    }
    fun preciseAllowed(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun backgroundAllowed(context: Context): Boolean = preciseAllowed(context) &&
        (Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(context,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)
    fun systemEnabled(context: Context): Boolean {
        val manager = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= 28) manager.isLocationEnabled else
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }
    fun ageMillis(location: Location): Long {
        val elapsed = location.elapsedRealtimeNanos
        return if (elapsed > 0L) (SystemClock.elapsedRealtimeNanos() - elapsed) / 1_000_000L
            else System.currentTimeMillis() - location.time
    }
    @Suppress("DEPRECATION")
    fun valid(location: Location, maxAgeMillis: Long): Boolean =
        location.latitude.isFinite() && location.latitude in -90.0..90.0 &&
            location.longitude.isFinite() && location.longitude in -180.0..180.0 &&
            location.hasAccuracy() && location.accuracy.isFinite() && location.accuracy > 0f &&
            location.time > 0L && location.time <= System.currentTimeMillis() + 2_000L &&
            ageMillis(location) in 0L..maxAgeMillis &&
            !(if (Build.VERSION.SDK_INT >= 31) location.isMock else location.isFromMockProvider)
    private fun choose(items: List<Location>, maxAge: Long): Location? =
        items.filter { valid(it, maxAge) }.minByOrNull {
            it.accuracy.toDouble() + ageMillis(it) / 1000.0 * 1.5
        }
    private suspend fun fused(context: Context, precise: Boolean = true): Location? = suspendCancellableCoroutine { c ->
        val cancellation = CancellationTokenSource()
        c.invokeOnCancellation { cancellation.cancel() }
        try {
            val request = CurrentLocationRequest.Builder()
                .setPriority(if (precise) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                .setGranularity(Granularity.GRANULARITY_FINE)
                .setMaxUpdateAgeMillis(if (precise) 0L else 30_000L).setDurationMillis(if (precise) 12_000L else 5_000L).build()
            LocationServices.getFusedLocationProviderClient(context).getCurrentLocation(request, cancellation.token)
                .addOnSuccessListener { if (c.isActive) c.resume(it) }
                .addOnFailureListener { if (c.isActive) c.resume(null) }
                .addOnCanceledListener { if (c.isActive) c.resume(null) }
        } catch (_: Exception) { if (c.isActive) c.resume(null) }
    }
    /** Native GPS fallback for devices without working Google services. */
    private suspend fun nativeGps(context: Context, precise: Boolean = true): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val provider = if (precise) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
        if (Build.VERSION.SDK_INT < 30 || !manager.isProviderEnabled(provider)) return null
        return suspendCancellableCoroutine { c ->
            val cancellation = CancellationSignal()
            c.invokeOnCancellation { cancellation.cancel() }
            try {
                manager.getCurrentLocation(provider, cancellation, context.mainExecutor) {
                    if (c.isActive) c.resume(it)
                }
            } catch (_: Exception) { if (c.isActive) c.resume(null) }
        }
    }
    private suspend fun bounded(block: suspend () -> Location?): Location? =
        try { withTimeoutOrNull(13_000L) { block() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }

    /** Fresh device coordinates for explicitly selected Web geocoding; never recurse into AMap. */
    internal suspend fun freshDeviceFix(context: Context, precise: Boolean = true): Location? = coroutineScope {
        if (!preciseAllowed(context) || !systemEnabled(context)) return@coroutineScope null
        val app = context.applicationContext
        val google = async { bounded { fused(app, precise) } }
        val gps = async { bounded { nativeGps(app, precise) } }
        val primary = google.await()
        val native = if (primary != null && valid(primary, 15_000L) && primary.accuracy <= 25f) {
            gps.cancel()
            null
        } else gps.await()
        if (!preciseAllowed(app) || !systemEnabled(app)) return@coroutineScope null
        choose(listOfNotNull(primary, native), 30_000L)
    }

    suspend fun freshLocation(context: Context): Location? = acquisition.withLock {
        lastAttemptElapsed = SystemClock.elapsedRealtime()
        acquireFresh(context, precise = true)
    }

    private suspend fun acquireFresh(context: Context, precise: Boolean): Location? = coroutineScope {
        if (!preciseAllowed(context) || !systemEnabled(context)) { recent = null; return@coroutineScope null }
        val app = context.applicationContext
        // An explicitly selected AMap source never silently returns Google/native GPS.
        if (LuluAmapLocation.enabled(app)) return@coroutineScope LuluAmapLocation.fresh(app, precise)
        val google = async { bounded { fused(app, precise) } }
        val gps = async { bounded { nativeGps(app, precise) } }
        val primary = google.await()
        val native = if (primary != null && valid(primary, 15_000L) && primary.accuracy <= 25f) {
            gps.cancel()
            null
        } else gps.await()
        if (!preciseAllowed(context) || LuluAmapLocation.enabled(app) || !systemEnabled(context)) return@coroutineScope null
        val active = choose(listOfNotNull(primary, native), 30_000L)
        (active ?: choose(listOfNotNull(primary, native, bestSystemLocation(app)), 120_000L))?.also {
            recent = Location(it)
        }
    }

    fun bestSystemLocation(context: Context, maxAgeMillis: Long = CURRENT_AGE_MS): Location? {
        if (!preciseAllowed(context) || !systemEnabled(context)) { recent = null; return null }
        if (LuluAmapLocation.enabled(context)) return LuluAmapLocation.cached(context, maxAgeMillis)
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val samples = runCatching { manager.getProviders(true).mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        } }.getOrDefault(emptyList())
        return choose(samples + listOfNotNull(recent), maxAgeMillis)
    }
    fun label(location: Location): String =
        "位置：%.6f, %.6f · 精度约 %.0f 米 · %s · 采集于 %s".format(
            location.latitude, location.longitude, location.accuracy,
            location.provider, java.time.Instant.ofEpochMilli(location.time).atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")))
}
