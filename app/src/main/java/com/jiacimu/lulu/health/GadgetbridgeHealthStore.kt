package com.jiacimu.lulu.health

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal data class GadgetbridgeDaySummary(
    val date: LocalDate,
    val steps: Int = 0,
    val averageHeartRate: Int? = null,
    val minimumHeartRate: Int? = null,
    val maximumHeartRate: Int? = null,
    val restingHeartRate: Int? = null,
    val sleepMinutes: Int? = null,
    val sleepStartEpochSeconds: Long? = null,
    val sleepEndEpochSeconds: Long? = null,
    val deepSleepMinutes: Int? = null,
    val lightSleepMinutes: Int? = null,
    val remSleepMinutes: Int? = null,
    val awakeSleepMinutes: Int? = null,
    val sleepScore: Int? = null,
    val spo2: Int? = null,
    val stress: Int? = null,
    val hrvMillis: Int? = null,
    val respiratoryRate: Float? = null,
    val skinTemperatureCelsius: Float? = null,
    val bodyEnergy: Int? = null,
    val systolicBloodPressure: Int? = null,
    val diastolicBloodPressure: Int? = null,
    val calories: Int? = null,
    val distanceMeters: Int? = null,
    val activeMinutes: Int? = null,
    val floorsClimbed: Int? = null,
)

internal data class GadgetbridgeActivitySample(val epochSeconds: Long, val heartRate: Int?, val steps: Int?)

internal data class GadgetbridgeHealthState(
    val sourceUri: String = "",
    val sourceName: String = "",
    val tableName: String = "",
    val lastImportedAt: Instant? = null,
    val days: List<GadgetbridgeDaySummary> = emptyList(),
    val activitySamples: List<GadgetbridgeActivitySample> = emptyList(),
    val importing: Boolean = false,
    val error: String = "",
) {
    val connected: Boolean get() = sourceUri.isNotBlank() || tableName == "MCP"
    val latest: GadgetbridgeDaySummary? get() = days.maxByOrNull { it.date }
}

internal object GadgetbridgeHealthStore {
    private const val PREFS_NAME = "lulu_gadgetbridge_health"
    private const val KEY_STATE = "state_v1"
    private const val OWNED_READ_AT = "source_read_acquired_at"
    private const val NO_LEASE = -1L
    // A pending read is not a durable source. A new selection or disconnect
    // invalidates an in-flight refresh without waiting for its provider.
    private var importing: Any? = null
    private var ownedReadAt = NO_LEASE
    private const val MAX_SUPPLEMENTAL_ROWS = 50_000
    private const val MAX_HUAWEI_SLEEP_ROWS = 20_000

    private val mutableState = MutableStateFlow(GadgetbridgeHealthState())
    val state: StateFlow<GadgetbridgeHealthState> = mutableState.asStateFlow()
    private var initialized = false

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutableState.value = decode(prefs.getString(KEY_STATE, null))
        ownedReadAt = prefs.getLong(OWNED_READ_AT, NO_LEASE)
        if (mutableState.value.sourceUri.isNotBlank()) schedule(context)
    }

    suspend fun connect(context: Context, uri: Uri): Result<Unit> = load(context.applicationContext, uri)

    suspend fun refresh(context: Context): Result<Unit> = load(context.applicationContext, null)

    private fun schedule(context: Context) {
        runCatching { GadgetbridgeHealthRefreshScheduler.schedule(context) }.onFailure {
            mutableState.value = mutableState.value.copy(error = "数据已导入，但未能安排自动刷新")
        }
    }

    private suspend fun load(context: Context, selection: Uri?): Result<Unit> = withContext(Dispatchers.IO) {
        val token = Any()
        val uri = synchronized(this@GadgetbridgeHealthStore) {
            initialize(context)
            val current = mutableState.value
            // Owner selections always win over a timer. Coalesce duplicate refreshes.
            if (selection == null && importing != null) return@withContext Result.success(Unit)
            val candidate = selection ?: current.sourceUri.takeIf(String::isNotBlank)?.let(Uri::parse)
                ?: return@withContext Result.failure(IllegalStateException("尚未选择 Gadgetbridge.db"))
            importing = token
            mutableState.value = current.copy(importing = true, error = "")
            candidate
        }
        try {
            if (selection == null && readGrant(context, uri) == null) {
                throw SecurityException("未取得文件的长期读取权限")
            }
            val parsed = importUri(context, uri)
            val next = GadgetbridgeHealthState(
                sourceUri = uri.toString(), sourceName = displayName(context, uri),
                tableName = parsed.tableName, lastImportedAt = Instant.now(),
                days = parsed.days, activitySamples = parsed.activitySamples,
            )
            val encoded = encode(next).toString()
            ensureActive()
            synchronized(this@GadgetbridgeHealthStore) {
                check(importing === token) { "已取消或改选其他健康来源" }
                publish(context, uri, next, encoded, selection != null)
                importing = null
                if (selection != null) schedule(context)
            }
            Result.success(Unit)
        } catch (error: Exception) {
            synchronized(this@GadgetbridgeHealthStore) {
                if (importing === token) {
                    importing = null
                    val message = when (error) {
                        is CancellationException -> ""
                        is SecurityException -> "没有取得文件的长期读取权限，请重新选择"
                        is IllegalArgumentException, is IllegalStateException -> error.message.orEmpty()
                        else -> "读取失败，请确认已选中完整的 Gadgetbridge 数据库"
                    }
                    // Failure is transient UI state, never part of the authorized snapshot.
                    mutableState.value = mutableState.value.copy(importing = false, error = message)
                }
            }
            if (error is CancellationException) throw error
            Result.failure(error)
        }
    }

    private fun readGrant(context: Context, uri: Uri) =
        context.contentResolver.persistedUriPermissions.singleOrNull { it.uri == uri && it.isReadPermission }

    /** Never release a pre-existing/shared grant or one another feature subsequently renewed. */
    private fun releaseOwned(context: Context, source: String, acquiredAt: Long) {
        if (source.isBlank() || acquiredAt <= 0L) return
        runCatching {
            val uri = Uri.parse(source)
            val current = readGrant(context, uri) ?: return
            if (!current.isWritePermission && current.persistedTime == acquiredAt) {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    // Only after a successful parse. Publish provenance and samples together;
    // never claim authorization on a malformed first import.
    private fun publish(context: Context, uri: Uri, next: GadgetbridgeHealthState, encoded: String, selected: Boolean) {
        val previous = mutableState.value.sourceUri
        val previousTime = ownedReadAt
        val existing = readGrant(context, uri)
        if (selected && existing == null)
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val grant = existing ?: readGrant(context, uri)
            ?: throw SecurityException("未取得文件的长期读取权限")
        val acquired = when {
            grant.isWritePermission -> NO_LEASE
            existing == null && selected -> grant.persistedTime
            previous == next.sourceUri && grant.persistedTime == previousTime -> previousTime
            else -> NO_LEASE
        }
        try {
            persist(context, next, encoded, acquired)
        } catch (error: Exception) {
            if (existing == null) releaseOwned(context, next.sourceUri, acquired)
            throw error
        }
        if (previous != next.sourceUri) releaseOwned(context, previous, previousTime)
    }

    private fun persist(context: Context, next: GadgetbridgeHealthState, encoded: String, acquired: Long) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_STATE, null)
        if (!prefs.edit().putString(KEY_STATE, encoded).putLong(OWNED_READ_AT, acquired).commit()) {
            // SharedPreferences updates process memory even when a disk commit fails.
            prefs.edit().putString(KEY_STATE, previous).putLong(OWNED_READ_AT, ownedReadAt).commit()
            error("健康数据保存失败，请检查可用空间")
        }
        ownedReadAt = acquired
        mutableState.value = next
    }

    /**
     * Merge the verified daily_summary schema from band-health-sync/health-mcp.
     * Does not invent clock times: this MCP only returns daily durations/stages.
     * Original Gadgetbridge records and their real sleep timestamps are preserved.
     */
    @Synchronized
    fun mergeHealthMcp(context: Context, payload: JSONObject): Int {
        initialize(context)
        require(payload.optBoolean("success")) { "健康 MCP 未确认返回成功" }
        val array = payload.optJSONArray("summaries") ?: error("健康 MCP 缺少每日记录")
        val existing = mutableState.value
        val merged = existing.days.associateByTo(linkedMapOf()) { it.date }
        var accepted = 0
        fun JSONObject.number(key: String, min: Int, max: Int): Int? =
            if (!has(key) || isNull(key)) null else optInt(key).takeIf { it in min..max }
        for (index in 0 until minOf(array.length(), 65)) {
            val obj = array.optJSONObject(index) ?: continue
            val date = runCatching { LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
            val prior = merged[date] ?: GadgetbridgeDaySummary(date)
            val sleep = obj.optJSONObject("sleep")
            val step = obj.number("steps", 0, 150_000)
            val next = prior.copy(
                steps = step ?: prior.steps,
                calories = obj.number("calories", 0, 50_000) ?: prior.calories,
                averageHeartRate = obj.number("hr_avg", 30, 240) ?: prior.averageHeartRate,
                minimumHeartRate = obj.number("hr_min", 30, 240) ?: prior.minimumHeartRate,
                maximumHeartRate = obj.number("hr_max", 30, 240) ?: prior.maximumHeartRate,
                restingHeartRate = obj.number("hr_resting", 30, 240) ?: prior.restingHeartRate,
                spo2 = obj.number("spo2_avg", 50, 100) ?: prior.spo2,
                stress = obj.number("stress_avg", 0, 100) ?: prior.stress,
                sleepMinutes = sleep?.number("duration_min", 1, 1_200) ?: prior.sleepMinutes,
                deepSleepMinutes = sleep?.number("deep_min", 0, 1_200) ?: prior.deepSleepMinutes,
                lightSleepMinutes = sleep?.number("light_min", 0, 1_200) ?: prior.lightSleepMinutes,
                remSleepMinutes = sleep?.number("rem_min", 0, 1_200) ?: prior.remSleepMinutes,
                awakeSleepMinutes = sleep?.number("awake_min", 0, 1_200) ?: prior.awakeSleepMinutes,
                sleepScore = sleep?.number("score", 0, 100) ?: prior.sleepScore,
            )
            if (next != prior) {
                merged[date] = next
                accepted++
            }
        }
        if (accepted > 0) setState(context, existing.copy(
            sourceName = if (existing.sourceUri.isBlank()) "华为手环 MCP" else existing.sourceName,
            tableName = if (existing.sourceUri.isBlank()) "MCP" else existing.tableName,
            lastImportedAt = Instant.now(),
            days = merged.values.sortedBy { it.date }.takeLast(80),
            importing = false,
            error = "",
        ))
        return accepted
    }

    @Synchronized
    fun disconnect(context: Context) {
        initialize(context)
        val previous = mutableState.value.sourceUri
        val previousTime = ownedReadAt
        val empty = GadgetbridgeHealthState()
        persist(context, empty, encode(empty).toString(), NO_LEASE)
        importing = null
        releaseOwned(context, previous, previousTime)
    }

    private fun importUri(context: Context, uri: Uri): ParsedDatabase {
        val cacheFile = File.createTempFile("gadgetbridge-health-", ".db", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                cacheFile.outputStream().use(input::copyTo)
            } ?: error("无法打开所选文件")
            require(cacheFile.length() > 100L) { "数据库文件为空或尚未完成导出" }
            val header = cacheFile.inputStream().use { stream ->
                ByteArray(16).also { stream.read(it) }.toString(Charsets.US_ASCII)
            }
            require(header.startsWith("SQLite format 3")) { "所选文件不是 Gadgetbridge SQLite 数据库" }

            val database = SQLiteDatabase.openDatabase(
                cacheFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            val parsed = database.use(::readDatabase)
            require(parsed.days.isNotEmpty()) {
                "数据库中没有识别到运动健康记录；请先在 Gadgetbridge 完成一次手环同步"
            }
            return parsed
        } finally {
            // Never share a mutable SQLite file between a timer and a picker.
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File(cacheFile.path + suffix).delete()
        }
    }

    private data class ParsedDatabase(
        val tableName: String,
        val days: List<GadgetbridgeDaySummary>,
        val activitySamples: List<GadgetbridgeActivitySample>,
    )

    private fun readDatabase(database: SQLiteDatabase): ParsedDatabase {
        val tables = buildList {
            database.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
                null,
            ).use { cursor -> while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        val tableColumns = tables.associateWith { table -> columns(database, table) }
        val preferred = tables.firstOrNull { it.equals("HUAWEI_ACTIVITY_SAMPLE", ignoreCase = true) }
        val activityTable = preferred ?: tables.firstOrNull { candidate ->
            val keys = tableColumns.getValue(candidate).keys
            "TIMESTAMP" in keys && keys.any {
                it in setOf("STEPS", "HEART_RATE", "SPO", "SPO2", "STRESS", "CALORIES", "DISTANCE")
            }
        }

        val days = linkedMapOf<LocalDate, GadgetbridgeDaySummary>()
        val usedTables = linkedSetOf<String>()
        if (activityTable != null) {
            usedTables += activityTable
            readActivitySummary(database, activityTable, tableColumns.getValue(activityTable)).forEach { day ->
                days[day.date] = day
            }
            readHuaweiSleepAggregates(database, activityTable, tableColumns.getValue(activityTable)).forEach { (date, sleep) ->
                val current = days[date] ?: GadgetbridgeDaySummary(date)
                days[date] = current.copy(
                    sleepMinutes = maxOf(current.sleepMinutes ?: 0, sleep.sleepMinutes).takeIf { it > 0 },
                    sleepStartEpochSeconds = sleep.primaryStartEpochSeconds ?: current.sleepStartEpochSeconds,
                    sleepEndEpochSeconds = sleep.primaryEndEpochSeconds ?: current.sleepEndEpochSeconds,
                    deepSleepMinutes = sleep.deepSleepMinutes.takeIf { it > 0 } ?: current.deepSleepMinutes,
                    lightSleepMinutes = sleep.lightSleepMinutes.takeIf { it > 0 } ?: current.lightSleepMinutes,
                )
            }
        }

        // Gadgetbridge has used dedicated sleep/stat tables on several device families, including Huawei.
        // Read those tables after the generic activity table so richer sleep stages/scores can win.
        val orderedSupplementalTables = tables
            .filterNot { it == activityTable }
            .sortedWith(compareByDescending<String> { name ->
                val upper = name.uppercase(Locale.ROOT)
                when {
                    "SLEEP" in upper && ("STATS" in upper || "SUMMARY" in upper) -> 4
                    "SLEEP" in upper -> 3
                    "HEALTH" in upper || "VITAL" in upper -> 2
                    "HUAWEI" in upper -> 1
                    else -> 0
                }
            }.thenBy { it })

        orderedSupplementalTables.forEach { table ->
            val cols = tableColumns.getValue(table)
            if (!couldContainHealthData(table, cols)) return@forEach
            val changed = readSupplementalTable(database, table, cols, days)
            if (changed) usedTables += table
        }

        val cutoff = LocalDate.now().minusDays(180)
        val normalized = days.values
            .filter { !it.date.isBefore(cutoff) && !it.date.isAfter(LocalDate.now().plusDays(1)) }
            .map(::normalizeDay)
            .filter(::hasMeaningfulData)
            .sortedBy(GadgetbridgeDaySummary::date)

        if (normalized.isEmpty()) error("没有找到可识别的 Gadgetbridge 健康数据表")
        return ParsedDatabase(
            tableName = usedTables.take(6).joinToString("、").ifBlank { activityTable ?: "健康数据" },
            days = normalized,
            activitySamples = activityTable?.let { table ->
                runCatching { readRecentActivitySamples(database, table, tableColumns.getValue(table)) }
                    .getOrDefault(emptyList())
            }.orEmpty(),
        )
    }

    // Cache only a bounded recent slice of the already authorized export. Import time is not sample time.
    private fun readRecentActivitySamples(
        database: SQLiteDatabase, table: String, columns: Map<String, String>,
    ): List<GadgetbridgeActivitySample> {
        val timestamp = columns["TIMESTAMP"] ?: return emptyList()
        val epoch = normalizedEpochSql(quote(timestamp))
        fun field(vararg names: String) = names.firstNotNullOfOrNull { columns[it]?.let(::quote) } ?: "NULL"
        val hr = field("HEART_RATE", "HEARTRATE", "BPM")
        val steps = field("STEPS", "STEP_COUNT")
        if (hr == "NULL" && steps == "NULL") return emptyList()
        val end = Instant.now().epochSecond
        val sql = "SELECT $epoch AS observed_at, $hr AS hr, $steps AS steps FROM ${quote(table)} " +
            "WHERE CAST($epoch AS INTEGER) BETWEEN CAST(? AS INTEGER) AND CAST(? AS INTEGER) ORDER BY CAST($epoch AS INTEGER) DESC LIMIT 2048"
        return database.rawQuery(sql, arrayOf((end - 7200).toString(), end.toString())).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val at = cursor.epochSeconds("observed_at") ?: continue
                    val heart = cursor.validInt("hr", 25, 240)
                    val count = cursor.validInt("steps", 0, 150_000)
                    if (heart != null || count != null) add(GadgetbridgeActivitySample(at, heart, count))
                }
            }
        }
    }

    private fun readActivitySummary(
        database: SQLiteDatabase,
        table: String,
        columns: Map<String, String>,
    ): List<GadgetbridgeDaySummary> {
        val timestamp = columns["TIMESTAMP"] ?: return emptyList()
        val quotedTable = quote(table)
        val timestampEpoch = normalizedEpochSql(quote(timestamp))

        fun picked(vararg names: String): String? = names.firstNotNullOfOrNull { columns[it]?.let(::quote) }
        fun sum(vararg names: String): String = picked(*names)?.let { value ->
            "CAST(SUM(CASE WHEN $value > 0 THEN $value ELSE 0 END) AS INTEGER)"
        } ?: "NULL"
        fun average(minimum: Double, maximum: Double, vararg names: String): String = picked(*names)?.let { value ->
            "ROUND(AVG(CASE WHEN $value BETWEEN $minimum AND $maximum THEN $value END), 2)"
        } ?: "NULL"
        fun minimum(minimum: Int, maximum: Int, vararg names: String): String = picked(*names)?.let { value ->
            "MIN(CASE WHEN $value BETWEEN $minimum AND $maximum THEN $value END)"
        } ?: "NULL"
        fun maximum(minimum: Int, maximum: Int, vararg names: String): String = picked(*names)?.let { value ->
            "MAX(CASE WHEN $value BETWEEN $minimum AND $maximum THEN $value END)"
        } ?: "NULL"

        val sql = """
            SELECT
                date($timestampEpoch, 'unixepoch', 'localtime') AS day,
                ${sum("STEPS", "STEP_COUNT")} AS steps,
                ${average(25.0, 240.0, "HEART_RATE", "HEARTRATE", "BPM")} AS average_hr,
                ${minimum(25, 240, "HEART_RATE", "HEARTRATE", "BPM")} AS minimum_hr,
                ${maximum(25, 240, "HEART_RATE", "HEARTRATE", "BPM")} AS maximum_hr,
                ${average(25.0, 180.0, "RESTING_HEART_RATE", "RESTING_HR", "RHR")} AS resting_hr,
                ${average(50.0, 100.0, "SPO", "SPO2", "OXYGEN_SATURATION")} AS spo2,
                ${average(1.0, 100.0, "STRESS", "STRESS_LEVEL")} AS stress,
                ${average(1.0, 350.0, "HRV", "HRV_MS", "RMSSD", "SDNN")} AS hrv,
                ${average(5.0, 60.0, "RESPIRATORY_RATE", "RESPIRATION_RATE", "BREATHING_RATE")} AS respiratory_rate,
                ${average(20.0, 45.0, "SKIN_TEMPERATURE", "SKIN_TEMP", "TEMPERATURE")} AS skin_temperature,
                ${average(0.0, 100.0, "BODY_ENERGY", "BODY_BATTERY", "ENERGY_LEVEL")} AS body_energy,
                ${average(60.0, 260.0, "SYSTOLIC", "SYSTOLIC_BP", "BLOOD_PRESSURE_SYSTOLIC")} AS systolic,
                ${average(30.0, 180.0, "DIASTOLIC", "DIASTOLIC_BP", "BLOOD_PRESSURE_DIASTOLIC")} AS diastolic,
                ${sum("CALORIES", "ACTIVE_CALORIES")} AS calories,
                ${sum("DISTANCE", "DISTANCE_METERS")} AS distance,
                ${sum("ACTIVE_MINUTES", "ACTIVE_TIME_MINUTES")} AS active_minutes,
                ${sum("FLOORS", "FLOORS_CLIMBED")} AS floors
            FROM $quotedTable
            WHERE $timestampEpoch >= CAST(strftime('%s', 'now', '-180 days') AS INTEGER)
            GROUP BY day
            HAVING day IS NOT NULL
            ORDER BY day ASC
        """.trimIndent()

        return database.rawQuery(sql, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val date = runCatching { LocalDate.parse(cursor.string("day")) }.getOrNull() ?: continue
                    add(
                        GadgetbridgeDaySummary(
                            date = date,
                            steps = cursor.intOrZero("steps"),
                            averageHeartRate = cursor.nullableInt("average_hr"),
                            minimumHeartRate = cursor.nullableInt("minimum_hr"),
                            maximumHeartRate = cursor.nullableInt("maximum_hr"),
                            restingHeartRate = cursor.nullableInt("resting_hr"),
                            spo2 = cursor.nullableInt("spo2"),
                            stress = cursor.nullableInt("stress"),
                            hrvMillis = cursor.nullableInt("hrv"),
                            respiratoryRate = cursor.nullableFloat("respiratory_rate"),
                            skinTemperatureCelsius = cursor.nullableFloat("skin_temperature"),
                            bodyEnergy = cursor.nullableInt("body_energy"),
                            systolicBloodPressure = cursor.nullableInt("systolic"),
                            diastolicBloodPressure = cursor.nullableInt("diastolic"),
                            calories = cursor.nullableInt("calories")?.takeIf { it > 0 },
                            distanceMeters = cursor.nullableInt("distance")?.takeIf { it > 0 },
                            activeMinutes = cursor.nullableInt("active_minutes")?.takeIf { it > 0 },
                            floorsClimbed = cursor.nullableInt("floors")?.takeIf { it > 0 },
                        ),
                    )
                }
            }
        }
    }

    private data class SleepInterval(val start: Long, val end: Long, val rawKind: Int) {
        val minutes: Int get() = ((end - start) / 60L).toInt().coerceAtLeast(0)
    }

    private data class SleepSession(
        val start: Long,
        val end: Long,
        val sleepMinutes: Int,
        val deepSleepMinutes: Int,
        val lightSleepMinutes: Int,
    )

    private data class HuaweiSleepAggregate(
        val sleepMinutes: Int,
        val primaryStartEpochSeconds: Long?,
        val primaryEndEpochSeconds: Long?,
        val deepSleepMinutes: Int,
        val lightSleepMinutes: Int,
    )

    /**
     * Gadgetbridge's Huawei provider stores paired interval markers with RAW_KIND=6 for light
     * sleep and RAW_KIND=7 for deep sleep. Both the start and end marker point at the other end,
     * so the pair must be de-duplicated before accumulating stage minutes.
     *
     * Huawei's legacy/simple TruSleep data is stored as multiple intervals in
     * HUAWEI_ACTIVITY_SAMPLE. Those rows are not one single sleep window: they need to be
     * accumulated and stitched into sessions. A long daytime gap starts a separate nap/session.
     */
    private fun readHuaweiSleepAggregates(
        database: SQLiteDatabase,
        table: String,
        columns: Map<String, String>,
    ): Map<LocalDate, HuaweiSleepAggregate> {
        val timestamp = columns["TIMESTAMP"] ?: return emptyMap()
        val other = columns["OTHER_TIMESTAMP"] ?: return emptyMap()
        val kind = columns["RAW_KIND"] ?: return emptyMap()
        val intervals = mutableListOf<SleepInterval>()
        val sql = "SELECT ${quote(timestamp)}, ${quote(other)}, ${quote(kind)} FROM ${quote(table)} " +
            "WHERE ${quote(kind)} IN (6, 7) ORDER BY ${quote(timestamp)} DESC LIMIT $MAX_HUAWEI_SLEEP_ROWS"
        database.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                val first = normalizeEpochSeconds(cursor.getLong(0)) ?: continue
                val second = normalizeEpochSeconds(cursor.getLong(1)) ?: continue
                val start = minOf(first, second)
                val end = maxOf(first, second)
                val minutes = ((end - start) / 60L).toInt()
                if (minutes !in 1..1_200) continue
                val rawKind = cursor.getInt(2)
                val date = Instant.ofEpochSecond(end).atZone(ZoneId.systemDefault()).toLocalDate()
                if (date.isBefore(LocalDate.now().minusDays(190)) || date.isAfter(LocalDate.now().plusDays(1))) continue
                intervals += SleepInterval(start, end, rawKind)
            }
        }
        if (intervals.isEmpty()) return emptyMap()

        val sorted = intervals.distinct().sortedBy(SleepInterval::start)
        val sessions = mutableListOf<SleepSession>()
        var currentStart = sorted.first().start
        var currentEnd = sorted.first().end
        var currentSleepMinutes = sorted.first().minutes
        var currentDeepMinutes = if (sorted.first().rawKind == 7) sorted.first().minutes else 0
        var currentLightMinutes = if (sorted.first().rawKind == 6) sorted.first().minutes else 0
        sorted.drop(1).forEach { interval ->
            val gapSeconds = interval.start - currentEnd
            if (gapSeconds <= 90 * 60L) {
                currentEnd = maxOf(currentEnd, interval.end)
                currentSleepMinutes += interval.minutes
                if (interval.rawKind == 7) currentDeepMinutes += interval.minutes else currentLightMinutes += interval.minutes
            } else {
                sessions += SleepSession(
                    currentStart,
                    currentEnd,
                    currentSleepMinutes.coerceAtMost(1_200),
                    currentDeepMinutes.coerceAtMost(1_000),
                    currentLightMinutes.coerceAtMost(1_000),
                )
                currentStart = interval.start
                currentEnd = interval.end
                currentSleepMinutes = interval.minutes
                currentDeepMinutes = if (interval.rawKind == 7) interval.minutes else 0
                currentLightMinutes = if (interval.rawKind == 6) interval.minutes else 0
            }
        }
        sessions += SleepSession(
            currentStart,
            currentEnd,
            currentSleepMinutes.coerceAtMost(1_200),
            currentDeepMinutes.coerceAtMost(1_000),
            currentLightMinutes.coerceAtMost(1_000),
        )

        return sessions
            .filter { session -> session.sleepMinutes > 0 && session.end > session.start }
            .groupBy { session -> Instant.ofEpochSecond(session.end).atZone(ZoneId.systemDefault()).toLocalDate() }
            .mapValues { (_, dateSessions) ->
                val primary = dateSessions.maxByOrNull { it.end - it.start }
                HuaweiSleepAggregate(
                    sleepMinutes = dateSessions.sumOf { it.sleepMinutes }.coerceIn(1, 1_200),
                    primaryStartEpochSeconds = primary?.start,
                    primaryEndEpochSeconds = primary?.end,
                    deepSleepMinutes = dateSessions.sumOf { it.deepSleepMinutes }.coerceIn(0, 1_000),
                    lightSleepMinutes = dateSessions.sumOf { it.lightSleepMinutes }.coerceIn(0, 1_000),
                )
            }
    }

    private fun couldContainHealthData(table: String, columns: Map<String, String>): Boolean {
        val tableName = table.uppercase(Locale.ROOT)
        if (
            "SLEEP" in tableName || "HEALTH" in tableName || "SUMMARY" in tableName ||
            "VITAL" in tableName || "TRUSLEEP" in tableName
        ) return true
        val recognized = setOf(
            "SLEEP", "BED", "WAKE", "STAGE", "DEEP", "LIGHT", "REM", "AWAKE",
            "RESTING_HEART_RATE", "HRV", "RMSSD", "RESPIRATORY_RATE", "SKIN_TEMPERATURE",
            "BODY_ENERGY", "BODY_BATTERY", "SYSTOLIC", "DIASTOLIC", "ACTIVE_MINUTES", "FLOORS",
        )
        return columns.keys.any { key -> recognized.any(key::contains) }
    }

    private fun readSupplementalTable(
        database: SQLiteDatabase,
        table: String,
        columns: Map<String, String>,
        days: MutableMap<LocalDate, GadgetbridgeDaySummary>,
    ): Boolean {
        fun find(vararg candidates: String): String? = candidates.firstNotNullOfOrNull { candidate ->
            columns[candidate] ?: columns.entries.firstOrNull { (upper, _) -> upper.contains(candidate) }?.value
        }

        val dateColumn = find("SLEEP_DATE", "LOCAL_DATE", "SUMMARY_DATE", "CALENDAR_DATE", "DATE", "DAY_START", "DAY")
        val timestampColumn = find("TIMESTAMP", "SLEEP_TIMESTAMP", "TIME")
        val startColumn = find(
            "SLEEP_START_TIMESTAMP", "SLEEP_START", "SLEEP_BEGIN_TIME", "SLEEP_BEGIN",
            "FALL_ASLEEP_TIME", "BEDTIME", "BED_TIME", "START_TIMESTAMP", "START_TIME", "BEGIN_TIME",
        ) ?: timestampColumn.takeIf { "SLEEP_TIME" in table.uppercase(Locale.ROOT) }
        val endColumn = find(
            "SLEEP_END_TIMESTAMP", "SLEEP_END", "SLEEP_FINISH", "WAKEUP_TIME", "WAKE_UP_TIME",
            "WAKE_TIME", "END_TIMESTAMP", "END_TIME", "OTHER_TIMESTAMP",
        )
        val durationColumn = find(
            "SLEEP_DURATION_MINUTES", "TOTAL_SLEEP_MINUTES", "TOTAL_SLEEP_TIME", "TOTAL_SLEEP",
            "SLEEP_DURATION", "SLEEP_MINUTES", "DURATION_MINUTES", "DURATION",
        )
        val stageColumn = find("SLEEP_STAGE", "SLEEP_LEVEL", "STAGE", "SLEEP_TYPE")
        val deepColumn = find("DEEP_SLEEP_MINUTES", "DEEP_SLEEP_DURATION", "DEEP_SLEEP_TIME", "DEEP_DURATION", "DEEP_TIME", "DEEP_SLEEP")
        val lightColumn = find("LIGHT_SLEEP_MINUTES", "LIGHT_SLEEP_DURATION", "LIGHT_SLEEP_TIME", "LIGHT_DURATION", "LIGHT_TIME", "LIGHT_SLEEP")
        val remColumn = find("REM_SLEEP_MINUTES", "REM_SLEEP_DURATION", "REM_SLEEP_TIME", "REM_DURATION", "REM_TIME", "REM_SLEEP")
        val awakeColumn = find("AWAKE_MINUTES", "AWAKE_DURATION", "AWAKE_TIME", "WAKE_DURATION", "AWAKE_SLEEP")
        val sleepScoreColumn = find("SLEEP_SCORE", "SLEEPSCORE", "SCORE")
        val restingHeartRateColumn = find("RESTING_HEART_RATE", "RESTING_HR", "RHR")
        val hrvColumn = find("HRV_MS", "HRV", "RMSSD", "SDNN")
        val respiratoryColumn = find("RESPIRATORY_RATE", "RESPIRATION_RATE", "BREATHING_RATE")
        val temperatureColumn = find("SKIN_TEMPERATURE", "SKIN_TEMP")
        val bodyEnergyColumn = find("BODY_ENERGY", "BODY_BATTERY", "ENERGY_LEVEL")
        val systolicColumn = find("SYSTOLIC_BP", "SYSTOLIC", "BLOOD_PRESSURE_SYSTOLIC")
        val diastolicColumn = find("DIASTOLIC_BP", "DIASTOLIC", "BLOOD_PRESSURE_DIASTOLIC")
        val activeMinutesColumn = find("ACTIVE_MINUTES", "ACTIVE_TIME_MINUTES")
        val floorsColumn = find("FLOORS_CLIMBED", "FLOORS")

        val usefulColumns = listOfNotNull(
            startColumn, endColumn, durationColumn, stageColumn, deepColumn, lightColumn, remColumn,
            awakeColumn, sleepScoreColumn, restingHeartRateColumn, hrvColumn, respiratoryColumn,
            temperatureColumn, bodyEnergyColumn, systolicColumn, diastolicColumn, activeMinutesColumn, floorsColumn,
        ).distinct()
        if (usefulColumns.isEmpty() || dateColumn == null && timestampColumn == null && startColumn == null && endColumn == null) {
            return false
        }

        // Important: do not read the first 10k physical rows. On long-running Gadgetbridge databases
        // those are often old records and the newest sleep rows are far beyond that range.
        val orderColumn = endColumn ?: startColumn ?: timestampColumn ?: dateColumn
        val sql = buildString {
            append("SELECT * FROM ${quote(table)}")
            if (orderColumn != null) append(" ORDER BY ${quote(orderColumn)} DESC")
            append(" LIMIT $MAX_SUPPLEMENTAL_ROWS")
        }
        val tableUpper = table.uppercase(Locale.ROOT)
        val summaryLike = "SUMMARY" in tableUpper || "STATS" in tableUpper || "SESSION" in tableUpper

        var changed = false
        database.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                val startEpoch = startColumn?.let { cursor.epochSeconds(it) }
                val endEpoch = endColumn?.let { cursor.epochSeconds(it) }
                val date = dateColumn?.let { cursor.localDate(it) }
                    ?: endEpoch?.let { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate() }
                    ?: startEpoch?.let { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate() }
                    ?: timestampColumn?.let { cursor.localDate(it) }
                    ?: continue
                if (date.isBefore(LocalDate.now().minusDays(180)) || date.isAfter(LocalDate.now().plusDays(1))) continue

                val current = days[date] ?: GadgetbridgeDaySummary(date)
                var next = current
                val explicitDuration = durationColumn?.let { column ->
                    cursor.number(column)?.let { durationToMinutes(it, column) }
                }
                val windowMinutes = if (startEpoch != null && endEpoch != null && endEpoch > startEpoch) {
                    ((endEpoch - startEpoch) / 60L).toInt().takeIf { it in 1..1_200 }
                } else null
                val sleepMinutes = explicitDuration?.takeIf { it in 1..1_200 } ?: windowMinutes
                if (sleepMinutes != null) {
                    next = next.copy(sleepMinutes = maxOf(next.sleepMinutes ?: 0, sleepMinutes))
                }
                if (summaryLike || stageColumn == null) {
                    if (startEpoch != null) next = next.copy(sleepStartEpochSeconds = earliest(next.sleepStartEpochSeconds, startEpoch))
                    if (endEpoch != null) next = next.copy(sleepEndEpochSeconds = latest(next.sleepEndEpochSeconds, endEpoch))
                }

                deepColumn?.let { column -> cursor.number(column)?.let { value ->
                    next = next.copy(deepSleepMinutes = mergeDuration(next.deepSleepMinutes, durationToMinutes(value, column)))
                } }
                lightColumn?.let { column -> cursor.number(column)?.let { value ->
                    next = next.copy(lightSleepMinutes = mergeDuration(next.lightSleepMinutes, durationToMinutes(value, column)))
                } }
                remColumn?.let { column -> cursor.number(column)?.let { value ->
                    next = next.copy(remSleepMinutes = mergeDuration(next.remSleepMinutes, durationToMinutes(value, column)))
                } }
                awakeColumn?.let { column -> cursor.number(column)?.let { value ->
                    next = next.copy(awakeSleepMinutes = mergeDuration(next.awakeSleepMinutes, durationToMinutes(value, column)))
                } }

                val stage = stageColumn?.let { cursor.text(it).uppercase(Locale.ROOT) }.orEmpty()
                if (stage.isNotBlank() && sleepMinutes != null) {
                    next = when {
                        "DEEP" in stage || "深睡" in stage -> next.copy(deepSleepMinutes = (next.deepSleepMinutes ?: 0) + sleepMinutes)
                        "LIGHT" in stage || "浅睡" in stage -> next.copy(lightSleepMinutes = (next.lightSleepMinutes ?: 0) + sleepMinutes)
                        "REM" in stage || "RAPID" in stage || "快速眼动" in stage -> next.copy(remSleepMinutes = (next.remSleepMinutes ?: 0) + sleepMinutes)
                        "AWAKE" in stage || "WAKE" in stage || "清醒" in stage -> next.copy(awakeSleepMinutes = (next.awakeSleepMinutes ?: 0) + sleepMinutes)
                        else -> next
                    }
                }

                sleepScoreColumn?.let { next = next.copy(sleepScore = cursor.validInt(it, 0, 100) ?: next.sleepScore) }
                restingHeartRateColumn?.let { next = next.copy(restingHeartRate = cursor.validInt(it, 25, 180) ?: next.restingHeartRate) }
                hrvColumn?.let { next = next.copy(hrvMillis = cursor.validInt(it, 1, 350) ?: next.hrvMillis) }
                respiratoryColumn?.let { next = next.copy(respiratoryRate = cursor.validFloat(it, 5f, 60f) ?: next.respiratoryRate) }
                temperatureColumn?.let { next = next.copy(skinTemperatureCelsius = cursor.validFloat(it, 20f, 45f) ?: next.skinTemperatureCelsius) }
                bodyEnergyColumn?.let { next = next.copy(bodyEnergy = cursor.validInt(it, 0, 100) ?: next.bodyEnergy) }
                systolicColumn?.let { next = next.copy(systolicBloodPressure = cursor.validInt(it, 60, 260) ?: next.systolicBloodPressure) }
                diastolicColumn?.let { next = next.copy(diastolicBloodPressure = cursor.validInt(it, 30, 180) ?: next.diastolicBloodPressure) }
                activeMinutesColumn?.let { next = next.copy(activeMinutes = cursor.validInt(it, 0, 1_440) ?: next.activeMinutes) }
                floorsColumn?.let { next = next.copy(floorsClimbed = cursor.validInt(it, 0, 1_000) ?: next.floorsClimbed) }

                if (next != current) {
                    days[date] = next
                    changed = true
                }
            }
        }
        return changed
    }

    private fun normalizeDay(day: GadgetbridgeDaySummary): GadgetbridgeDaySummary {
        val stageSleep = listOfNotNull(day.deepSleepMinutes, day.lightSleepMinutes, day.remSleepMinutes).sum()
        val windowSleep = if (
            day.sleepStartEpochSeconds != null && day.sleepEndEpochSeconds != null &&
            day.sleepEndEpochSeconds > day.sleepStartEpochSeconds
        ) {
            ((day.sleepEndEpochSeconds - day.sleepStartEpochSeconds) / 60L).toInt().takeIf { it in 1..1_200 }
        } else null

        // When Gadgetbridge has already decoded deep/light/REM, that sum is the closest equivalent to
        // the sleep total shown by its own UI (awake time is intentionally excluded).
        val total = stageSleep.takeIf { it > 0 } ?: day.sleepMinutes ?: windowSleep
        return day.copy(
            sleepMinutes = total?.coerceIn(1, 1_200),
            deepSleepMinutes = day.deepSleepMinutes?.coerceIn(0, 1_000),
            lightSleepMinutes = day.lightSleepMinutes?.coerceIn(0, 1_000),
            remSleepMinutes = day.remSleepMinutes?.coerceIn(0, 1_000),
            awakeSleepMinutes = day.awakeSleepMinutes?.coerceIn(0, 1_000),
        )
    }

    private fun hasMeaningfulData(day: GadgetbridgeDaySummary): Boolean =
        day.steps > 0 || listOfNotNull(
            day.averageHeartRate, day.sleepMinutes, day.spo2, day.stress, day.calories,
            day.deepSleepMinutes, day.lightSleepMinutes, day.remSleepMinutes, day.awakeSleepMinutes,
            day.hrvMillis, day.bodyEnergy, day.sleepScore,
        ).isNotEmpty() || day.distanceMeters != null || day.respiratoryRate != null || day.skinTemperatureCelsius != null

    private fun columns(database: SQLiteDatabase, table: String): Map<String, String> = buildMap {
        database.rawQuery("PRAGMA table_info(${quote(table)})", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIndex)
                put(name.uppercase(Locale.ROOT), name)
            }
        }
    }

    private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""

    private fun normalizedEpochSql(expression: String): String =
        "(CASE WHEN $expression > 10000000000000 THEN $expression / 1000000 " +
            "WHEN $expression > 10000000000 THEN $expression / 1000 ELSE $expression END)"

    private fun displayName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment ?: "Gadgetbridge.db" }
    }

    private fun setState(context: Context, next: GadgetbridgeHealthState) {
        mutableState.value = next
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, encode(next).toString())
            .apply()
    }

    private fun encode(state: GadgetbridgeHealthState): JSONObject = JSONObject().apply {
        put("sourceUri", state.sourceUri)
        put("sourceName", state.sourceName)
        put("tableName", state.tableName)
        put("lastImportedAt", state.lastImportedAt?.toString().orEmpty())
        put("activitySamples", JSONArray().apply {
            state.activitySamples.forEach { sample -> put(JSONObject().apply {
                put("at", sample.epochSeconds)
                putNullable("hr", sample.heartRate)
                putNullable("steps", sample.steps)
            }) }
        })
        put("days", JSONArray().apply {
            state.days.forEach { day ->
                put(JSONObject().apply {
                    put("date", day.date.toString())
                    put("steps", day.steps)
                    putNullable("averageHeartRate", day.averageHeartRate)
                    putNullable("minimumHeartRate", day.minimumHeartRate)
                    putNullable("maximumHeartRate", day.maximumHeartRate)
                    putNullable("restingHeartRate", day.restingHeartRate)
                    putNullable("sleepMinutes", day.sleepMinutes)
                    putNullable("sleepStartEpochSeconds", day.sleepStartEpochSeconds)
                    putNullable("sleepEndEpochSeconds", day.sleepEndEpochSeconds)
                    putNullable("deepSleepMinutes", day.deepSleepMinutes)
                    putNullable("lightSleepMinutes", day.lightSleepMinutes)
                    putNullable("remSleepMinutes", day.remSleepMinutes)
                    putNullable("awakeSleepMinutes", day.awakeSleepMinutes)
                    putNullable("sleepScore", day.sleepScore)
                    putNullable("spo2", day.spo2)
                    putNullable("stress", day.stress)
                    putNullable("hrvMillis", day.hrvMillis)
                    putNullable("respiratoryRate", day.respiratoryRate)
                    putNullable("skinTemperatureCelsius", day.skinTemperatureCelsius)
                    putNullable("bodyEnergy", day.bodyEnergy)
                    putNullable("systolicBloodPressure", day.systolicBloodPressure)
                    putNullable("diastolicBloodPressure", day.diastolicBloodPressure)
                    putNullable("calories", day.calories)
                    putNullable("distanceMeters", day.distanceMeters)
                    putNullable("activeMinutes", day.activeMinutes)
                    putNullable("floorsClimbed", day.floorsClimbed)
                })
            }
        })
    }

    private fun decode(raw: String?): GadgetbridgeHealthState = runCatching {
        val root = JSONObject(raw ?: "{}")
        val array = root.optJSONArray("days") ?: JSONArray()
        val days = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val date = runCatching { LocalDate.parse(item.optString("date")) }.getOrNull() ?: continue
                add(
                    GadgetbridgeDaySummary(
                        date = date,
                        steps = item.optInt("steps"),
                        averageHeartRate = item.nullableInt("averageHeartRate"),
                        minimumHeartRate = item.nullableInt("minimumHeartRate"),
                        maximumHeartRate = item.nullableInt("maximumHeartRate"),
                        restingHeartRate = item.nullableInt("restingHeartRate"),
                        sleepMinutes = item.nullableInt("sleepMinutes"),
                        sleepStartEpochSeconds = item.nullableLong("sleepStartEpochSeconds"),
                        sleepEndEpochSeconds = item.nullableLong("sleepEndEpochSeconds"),
                        deepSleepMinutes = item.nullableInt("deepSleepMinutes"),
                        lightSleepMinutes = item.nullableInt("lightSleepMinutes"),
                        remSleepMinutes = item.nullableInt("remSleepMinutes"),
                        awakeSleepMinutes = item.nullableInt("awakeSleepMinutes"),
                        sleepScore = item.nullableInt("sleepScore"),
                        spo2 = item.nullableInt("spo2"),
                        stress = item.nullableInt("stress"),
                        hrvMillis = item.nullableInt("hrvMillis"),
                        respiratoryRate = item.nullableFloat("respiratoryRate"),
                        skinTemperatureCelsius = item.nullableFloat("skinTemperatureCelsius"),
                        bodyEnergy = item.nullableInt("bodyEnergy"),
                        systolicBloodPressure = item.nullableInt("systolicBloodPressure"),
                        diastolicBloodPressure = item.nullableInt("diastolicBloodPressure"),
                        calories = item.nullableInt("calories"),
                        distanceMeters = item.nullableInt("distanceMeters"),
                        activeMinutes = item.nullableInt("activeMinutes"),
                        floorsClimbed = item.nullableInt("floorsClimbed"),
                    ),
                )
            }
        }.sortedBy { it.date }
        GadgetbridgeHealthState(
            sourceUri = root.optString("sourceUri"),
            sourceName = root.optString("sourceName"),
            tableName = root.optString("tableName"),
            lastImportedAt = root.optString("lastImportedAt").takeIf(String::isNotBlank)?.let(Instant::parse),
            days = days,
            activitySamples = buildList {
                val samples = root.optJSONArray("activitySamples") ?: JSONArray()
                for (i in 0 until minOf(samples.length(), 2048)) {
                    val item = samples.optJSONObject(i) ?: continue
                    val at = item.nullableLong("at")?.takeIf { it > 0 } ?: continue
                    val hr = item.nullableInt("hr")?.takeIf { it in 25..240 }
                    val steps = item.nullableInt("steps")?.takeIf { it in 0..150_000 }
                    if (hr != null || steps != null) add(GadgetbridgeActivitySample(at, hr, steps))
                }
            },
        )
    }.getOrDefault(GadgetbridgeHealthState())
}

internal object GadgetbridgeHealthRefreshScheduler {
    private const val WORK_NAME = "lulu-gadgetbridge-health-refresh"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<GadgetbridgeHealthRefreshWorker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }
}

internal class GadgetbridgeHealthRefreshWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        GadgetbridgeHealthStore.initialize(applicationContext)
        if (!GadgetbridgeHealthStore.state.value.connected) return Result.success()
        return GadgetbridgeHealthStore.refresh(applicationContext).fold(
            onSuccess = { Result.success() },
            onFailure = { if (runAttemptCount < 2) Result.retry() else Result.failure() },
        )
    }
}

private fun Cursor.string(name: String): String = getString(getColumnIndexOrThrow(name))
private fun Cursor.intOrZero(name: String): Int = nullableInt(name) ?: 0
private fun Cursor.nullableInt(name: String): Int? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getDouble(index).roundToInt()
}
private fun Cursor.nullableFloat(name: String): Float? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getDouble(index).toFloat()
}
private fun Cursor.number(column: String): Double? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    return runCatching { getDouble(index) }.getOrNull()
}
private fun Cursor.text(column: String): String {
    val index = getColumnIndex(column)
    return if (index < 0 || isNull(index)) "" else getString(index).orEmpty()
}
private fun Cursor.validInt(column: String, minimum: Int, maximum: Int): Int? =
    number(column)?.roundToInt()?.takeIf { it in minimum..maximum }
private fun Cursor.validFloat(column: String, minimum: Float, maximum: Float): Float? =
    number(column)?.toFloat()?.takeIf { it in minimum..maximum }
private fun Cursor.epochSeconds(column: String): Long? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    return normalizeEpochSeconds(runCatching { getLong(index) }.getOrNull())
}
private fun Cursor.localDate(column: String): LocalDate? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    val text = runCatching { getString(index) }.getOrNull().orEmpty().trim()
    if (text.isNotBlank()) {
        runCatching { LocalDate.parse(text.take(10)) }.getOrNull()?.let { return it }
        runCatching { LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()?.let { return it }
    }
    val epoch = runCatching { getLong(index) }.getOrNull()?.let(::normalizeEpochSeconds) ?: return null
    return Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()).toLocalDate()
}
private fun normalizeEpochSeconds(value: Long?): Long? {
    val raw = value ?: return null
    if (raw <= 0L) return null
    return when {
        raw > 10_000_000_000_000L -> raw / 1_000_000L
        raw > 10_000_000_000L -> raw / 1_000L
        raw > 100_000_000L -> raw
        else -> null
    }
}
private fun durationToMinutes(value: Double, column: String): Int {
    val upper = column.uppercase(Locale.ROOT)
    val minutes = when {
        "MILLI" in upper -> value / 60_000.0
        "SECOND" in upper || "SEC" in upper -> value / 60.0
        "HOUR" in upper -> value * 60.0
        value > 100_000.0 -> value / 60_000.0
        value > 1_440.0 -> value / 60.0
        else -> value
    }
    return minutes.roundToInt().coerceAtLeast(0)
}
private fun mergeDuration(current: Int?, incoming: Int): Int? =
    incoming.takeIf { it in 0..1_200 }?.let { value -> maxOf(current ?: 0, value) } ?: current
private fun earliest(first: Long?, second: Long?): Long? = when {
    first == null -> second
    second == null -> first
    else -> minOf(first, second)
}
private fun latest(first: Long?, second: Long?): Long? = when {
    first == null -> second
    second == null -> first
    else -> maxOf(first, second)
}
private fun JSONObject.putNullable(name: String, value: Int?) { put(name, value ?: JSONObject.NULL) }
private fun JSONObject.putNullable(name: String, value: Long?) { put(name, value ?: JSONObject.NULL) }
private fun JSONObject.putNullable(name: String, value: Float?) { put(name, value ?: JSONObject.NULL) }
private fun JSONObject.nullableInt(name: String): Int? = if (!has(name) || isNull(name)) null else optInt(name)
private fun JSONObject.nullableLong(name: String): Long? = if (!has(name) || isNull(name)) null else optLong(name)
private fun JSONObject.nullableFloat(name: String): Float? = if (!has(name) || isNull(name)) null else optDouble(name).toFloat()
