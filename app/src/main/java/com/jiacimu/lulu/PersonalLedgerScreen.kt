package com.jiacimu.lulu

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import com.jiacimu.lulu.design.LuluAlertDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.YearMonth
import java.util.UUID

internal class LedgerStore(context: Context) {
    private val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
    fun load(): LedgerData = synchronized(lock) { read() }
    private fun read(): LedgerData {
        val raw = prefs.getString("snapshot", null) ?: return LedgerData()
        val root = JSONObject(raw)
        val entries = root.getJSONArray("entries")
        val plans = root.getJSONArray("plans")
        return LedgerData(List(entries.length()) { i ->
            val o = entries.getJSONObject(i)
            val day = LocalDate.parse(o.getString("date"))
            val occurredAt = o.optString("occurredAt").takeIf(String::isNotBlank)?.let { rawTime ->
                runCatching { OffsetDateTime.parse(rawTime) }.getOrNull()?.takeIf { it.toLocalDate() == day }
            }
            LedgerEntry(o.getString("id"), day, LedgerKind.valueOf(o.getString("kind")),
                o.getLong("cents"), o.getString("category"), o.getString("account"), o.getString("target"), o.getString("note"), occurredAt, o.optString("autoReview"))
        }, List(plans.length()) { i ->
            val o = plans.getJSONObject(i)
            LedgerPlan(YearMonth.parse(o.getString("month")), o.getString("name"), o.getLong("cents"), o.getBoolean("allocation"))
        })
    }
    private fun write(data: LedgerData, receipts: JSONArray? = null) {
        val entries = JSONArray()
        data.entries.forEach { entries.put(JSONObject().put("id", it.id).put("date", it.date.toString())
            .put("kind", it.kind.name).put("cents", it.cents).put("category", it.category)
            .put("account", it.account).put("target", it.target).put("note", it.note)
            .put("occurredAt", it.occurredAt?.toString()).put("autoReview", it.autoReview)) }
        val plans = JSONArray()
        data.plans.forEach { plans.put(JSONObject().put("month", it.month.toString()).put("name", it.name)
            .put("cents", it.cents).put("allocation", it.allocation)) }
        val edit = prefs.edit().putString("snapshot", JSONObject().put("entries", entries).put("plans", plans).toString())
        if (receipts != null) edit.putString("auto_receipts", receipts.toString())
        check(edit.commit())
        revision.value += 1
    }
    // Merge only the changes made by the UI against the freshest persisted snapshot.
    fun save(base: LedgerData, next: LedgerData, now: OffsetDateTime = OffsetDateTime.now()): LedgerData = synchronized(lock) {
        val latest = read()
        val originals = base.entries.associateBy { it.id }
        val removed = originals.keys - next.entries.map { it.id }.toSet()
        val changed = next.entries.mapNotNull { entry ->
            val old = originals[entry.id]
            when {
                entry == old -> null
                // Stamp only a new entry for today. Editing or backdating isn't a new payment.
                old == null && entry.date == now.toLocalDate() -> entry.copy(occurredAt = now)
                old != null && old.date != entry.date -> entry.copy(occurredAt = null)
                else -> entry
            }
        }
        val removedPlans = base.plans.filter { it !in next.plans }.toSet()
        val addedPlans = next.plans.filter { it !in base.plans }
        val merged = latest.copy(
            entries = latest.entries.withLedgerChanges(changed, removed),
            plans = latest.plans.filterNot { it in removedPlans || addedPlans.any { p -> p.month == it.month && p.name == it.name && p.allocation == it.allocation } } + addedPlans
        )
        write(merged)
        merged
    }
    fun pendingAutoReviews(): List<LedgerEntry> = synchronized(lock) {
        read().entries.filter { it.autoReview == "pending" }
    }
    fun confirmAutoReview(id: String, category: String): Boolean = synchronized(lock) {
        val data = read()
        val entry = data.entries.singleOrNull { it.id == id && it.autoReview == "pending" }
            ?: return@synchronized false
        if (category.isBlank()) return@synchronized false
        write(data.upsert(entry.copy(category = category, autoReview = "confirmed")))
        true
    }
    fun autoEnabled(): Boolean = prefs.getBoolean("auto_enabled", false)
    fun setAutoEnabled(enabled: Boolean, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        val before = autoEnabled()
        val edit = prefs.edit().putBoolean("auto_enabled", enabled)
        if (!enabled) edit.remove("auto_enabled_since")
        else if (!before || !prefs.contains("auto_enabled_since")) edit.putLong("auto_enabled_since", now)
        edit.apply()
        if (before != enabled) autoEpoch = AutoEpoch()
    }

    // Never infer an activation date for an existing installation. The first
    // connection starts its recovery window; it cannot import older notices.
    fun recoveryStart(now: Long, epoch: AutoEpoch = autoEpoch): Long? = synchronized(lock) {
        if (epoch !== autoEpoch || !autoEnabled()) return@synchronized null
        val start = prefs.getLong("auto_enabled_since", 0L)
        if (start in 1L..now) return@synchronized start
        prefs.edit().putLong("auto_enabled_since", now).apply()
        null
    }

    fun activeSince(start: Long) = autoEnabled() && prefs.getLong("auto_enabled_since", 0L) == start

    private fun readEvidence(row: JSONObject) = LedgerReceiptEvidence(row.optString("source"), row.optString("app"),
        row.optString("kind"), row.optLong("cents"), row.optLong("at"), row.optString("walletHint"),
        if (row.optBoolean("orderTitle")) "" else row.optString("merchant"),
        row.optString("payment"), row.optString("cardLast4"), LedgerIdentity.validated(row.optString("reference")),
        ledgerEventType(row.optString("category")).ifBlank { ledgerEventType(row.optString("eventType")) })

    // A retained frame is an update, not a second sale. Only a fresh, independently
    // parsed receipt with a hard conflict against ANOTHER linked source can prove
    // a distinct payment. Never split old evidence or revive a removed row.
    fun completeScreenEvidence(receipt: AutoLedgerReceipt, key: String, at: Long,
                               liveFrame: Boolean = false, epoch: AutoEpoch = autoEpoch): Boolean = synchronized(lock) {
        if (epoch !== autoEpoch || !autoEnabled() || !key.startsWith("s:")) return@synchronized false
        val rows = JSONArray(prefs.getString("auto_receipts", "[]") ?: "[]")
        val records = (0 until rows.length()).map { rows.getJSONObject(it) }
        val distinctKey = "$key:confirmed"
        val row = records.singleOrNull { it.optString("key") == distinctKey }
            ?: records.singleOrNull { it.optString("key") == key } ?: return@synchronized false
        val old = readEvidence(row)
        val entryId = row.optString("entryId")
        if (entryId.isBlank() || old.source != "screen" || old.at != at) return@synchronized false
        val next = receipt.evidence("screen", at)
        if (!AutoLedgerMergePolicy.compatible(listOf(old), next, sameNotice = true)) return@synchronized false
        val data = read()
        if (automaticEntry(data, entryId, receipt) == null) return@synchronized false
        val groups = records.groupBy { it.optString("entryId") }
        val linked = groups.getValue(entryId)
        if (liveFrame && row.optString("key") == key &&
            linked.any { AutoLedgerMergePolicy.distinctIdentity(readEvidence(it), next) }) {
            return@synchronized recordAuto(receipt, "screen", distinctKey, at, epoch = epoch)
        }
        completeEvidence(data, rows, groups, row, old, next)
        false
    }

    private fun AutoLedgerReceipt.evidence(source: String, at: Long) =
        LedgerReceiptEvidence(source, app, kind.name, cents, at, walletHint, if (orderTitle) "" else merchant,
            payment, cardLast4, LedgerIdentity.validated(reference), ledgerEventType(category))

    private fun automaticEntry(data: LedgerData, entryId: String, receipt: AutoLedgerReceipt): LedgerEntry? =
        data.entries.singleOrNull { it.id == entryId }?.takeIf { entry ->
            entry.kind == receipt.kind && entry.cents == receipt.cents && entry.account == "总余额" &&
                entry.note.startsWith("自动记账 · ")
        }

    private fun automaticNote(app: String, merchant: String, payment: String, card: String, time: java.time.LocalTime) =
        listOf("自动记账", app, merchant, payment, if (card.isNotBlank()) "尾号" + card else "",
            time.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)))
            .filter { it.isNotBlank() }.joinToString(" · ")

    // Stronger than automaticEntry: a prefix alone does not prove the owner
    // left the note, category or date alone. Do not infer a missing old clock.
    private fun originalAuto(data: LedgerData, row: JSONObject): LedgerEntry? {
        val id = row.optString("entryId")
        if (!id.startsWith("auto-") || row.has("priorEntryId")) return null
        val entry = data.entries.singleOrNull { it.id == id } ?: return null
        val time = entry.occurredAt ?: return null
        return entry.takeIf {
            time.toInstant() == java.time.Instant.ofEpochMilli(row.optLong("at")) && it.kind.name == row.optString("kind") &&
                it.cents == row.optLong("cents") && it.category == row.optString("category") &&
                it.account == "总余额" && it.target.isEmpty() && it.note == automaticNote(row.optString("app"),
                    row.optString("merchant"), row.optString("payment"), row.optString("cardLast4"), time.toLocalTime())
        }
    }

    // Inputs already carry validated issuer-scoped digests. A shop's order
    // number is not proof of a single settlement.
    private fun LedgerReceiptEvidence.hasTransactionId(): Boolean {
        val wallet = source == "notification" || source == "screen"
        return when (reference.substringBefore(':')) {
            "alipay1" -> wallet && app == "支付宝"
            "wechat1" -> wallet && app == "微信支付"
            "trade1" -> wallet && app.isNotBlank()
            "bank1" -> app.isNotBlank() && source in setOf("bank_sms", "bank_sms_direct", "bank_app")
            else -> false
        }
    }

    // Only a newly identified, unlinked automatic receipt can be redirected.
    // Independent bank/screen links, edits, deleted rows and ambiguous groups
    // stay intact; no historical sweep or amount-only reconciliation.
    private fun confirmedTarget(data: LedgerData, groups: Map<String, List<JSONObject>>,
                                row: JSONObject, updated: LedgerReceiptEvidence): String? {
        val provisional = originalAuto(data, row) ?: return null
        val matches = groups.values.singleOrNull { group ->
            val known = group.map(::readEvidence)
            known.any { it.hasTransactionId() && AutoLedgerMergePolicy.exact(it, updated) } &&
                AutoLedgerMergePolicy.compatible(known, updated)
        } ?: return null
        // A redirect can precede the original when callbacks arrive out of order.
        val original = matches.firstOrNull { !it.has("priorEntryId") } ?: return null
        val confirmed = originalAuto(data, original) ?: return null
        val evidence = matches.map(::readEvidence) + updated
        if (evidence.map { LedgerIdentity.counterparty(it.merchant) }.filter(String::isNotBlank).distinct().size > 1 ||
            evidence.map { it.payment }.filter(String::isNotBlank).distinct().size > 1 ||
            evidence.map { it.walletHint }.filter(String::isNotBlank).distinct().size > 1 ||
            (provisional.category != confirmed.category && provisional.category !in setOf("其他", "其他收入", "银行卡支出", "银行卡收入")))
            return null
        return confirmed.id
    }

    // Only fill missing evidence on an existing, unedited auto entry. A later
    // representation must not create a second entry or change the user's data.
    private fun completeEvidence(data: LedgerData, rows: JSONArray, groups: Map<String, List<JSONObject>>,
                                 row: JSONObject, old: LedgerReceiptEvidence, incoming: LedgerReceiptEvidence) {
        val updated = old.copy(
            merchant = if (row.optString("merchant").isBlank()) incoming.merchant else old.merchant,
            reference = old.reference.ifBlank { incoming.reference },
            cardLast4 = old.cardLast4.ifBlank { incoming.cardLast4 },
            payment = old.payment.ifBlank { incoming.payment },
            walletHint = old.walletHint.ifBlank { incoming.walletHint },
            eventType = old.eventType.ifBlank { incoming.eventType })
        if (updated == old) return
        val others = groups.getValue(row.getString("entryId")).filter { it !== row }
        if (others.isNotEmpty() && !AutoLedgerMergePolicy.compatible(others.map(::readEvidence), updated)) return
        val target = if (others.isEmpty() && old.reference.isBlank() && updated.hasTransactionId())
            confirmedTarget(data, groups, row, updated) else null
        if (updated.merchant != old.merchant) row.put("merchant", updated.merchant)
        if (updated.reference != old.reference) row.put("reference", updated.reference)
        if (updated.cardLast4 != old.cardLast4) row.put("cardLast4", updated.cardLast4)
        if (updated.payment != old.payment) row.put("payment", updated.payment)
        if (updated.walletHint != old.walletHint) row.put("walletHint", updated.walletHint)
        // Preserve the original category used to detect user edits in originalAuto.
        if (updated.eventType != old.eventType) row.put("eventType", updated.eventType)
        if (target == null) {
            check(prefs.edit().putString("auto_receipts", rows.toString()).commit())
        } else {
            // Same atomic snapshot: keep every delivery key, notice ID and
            // original identity, but count this proven transaction only once.
            val prior = row.getString("entryId")
            row.put("priorEntryId", prior).put("entryId", target)
            write(data.copy(entries = data.entries.filterNot { it.id == prior }), rows)
        }
    }

    fun recordAuto(receipt: AutoLedgerReceipt, source: String, key: String, at: Long,
                   noticeId: String = "", recoveryStart: Long? = null, epoch: AutoEpoch = autoEpoch): Boolean = synchronized(lock) {
        if (epoch !== autoEpoch || !autoEnabled() || (recoveryStart != null && !activeSince(recoveryStart)))
            return@synchronized false
        val data = read()
        val old = JSONArray(prefs.getString("auto_receipts", "[]") ?: "[]")
        val records = (0 until old.length()).map { old.getJSONObject(it) }.toMutableList()
        val replay = records.firstOrNull { it.optString("key") == key }
        val next = receipt.evidence(source, at)
        // A reused Android post key is weaker than two independently verified,
        // different transaction IDs in the same issuer namespace. An order number,
        // timestamp, card or amount alone never earns this exception.
        val distinctTransaction = replay != null && key.startsWith("n:") && next.hasTransactionId() &&
            readEvidence(replay).let { prior ->
                prior.source == source && prior.app == next.app && prior.hasTransactionId() &&
                    LedgerIdentity.conflict(prior.reference, next.reference)
            }
        if (replay != null && !distinctTransaction && (noticeId.isBlank() || replay.optString("noticeId") != noticeId))
            return@synchronized false
        // Group by persisted entry identity, not pairwise flags: each channel
        // can contribute once, including a third or fourth arriving later.
        val groups = records.groupBy { it.optString("entryId").ifBlank { it.optString("key") } }
        // Keep the original post key for old rows and exact delivery replays.
        // An updated notification must still agree on direction, amount, shop,
        // card and any comparable transaction reference. No timing/amount heuristic.
        if (noticeId.isNotBlank()) {
            // A generic notice might already belong to a screen / bank receipt.
            // Check its whole group before declaring the update a duplicate. Only
            // positive contrary evidence can send it back to normal matching.
            val updates = records.filter { row ->
                if (row.optString("noticeId") != noticeId ||
                    !AutoLedgerMergePolicy.compatible(listOf(readEvidence(row)), next, sameNotice = true)) return@filter false
                val id = row.optString("entryId")
                id.isBlank() || groups[id].orEmpty().none { AutoLedgerMergePolicy.distinctIdentity(readEvidence(it), next) } ||
                    automaticEntry(data, id, receipt) == null
            }
            if (updates.isNotEmpty()) {
                updates.singleOrNull()?.let { row ->
                    val id = row.optString("entryId")
                    if (id.isNotBlank() && automaticEntry(data, id, receipt) != null)
                        completeEvidence(data, old, groups, row, readEvidence(row), next)
                }
                return@synchronized false
            }
        }
        // Android may retain both postTime and notification.when on replacement.
        // The delivery key alone cannot defeat a different verified transaction.
        val deliveryKey = if (replay == null) key else {
            val id = replay.optString("entryId")
            if (!distinctTransaction && (replay.optString("source") != source || replay.optString("app") != receipt.app ||
                id.isBlank() || automaticEntry(data, id, receipt) == null ||
                groups.getValue(id).none { AutoLedgerMergePolicy.distinctIdentity(readEvidence(it), next) }))
                return@synchronized false
            "$key:" + UUID.randomUUID()
        }
        val candidates = groups.values.filter { rows -> AutoLedgerMergePolicy.compatible(rows.map(::readEvidence), next) }
        // Prefer one proven match over ambiguous same-amount neighbours. Never let a
        // relay re-posting that same receipt evict earlier channels / deletion evidence.
        val exact = if (next.reference.isEmpty()) emptyList() else candidates.filter { rows ->
            rows.any { AutoLedgerMergePolicy.exact(readEvidence(it), next) }
        }
        // Older releases could leave several groups with the same verified
        // transaction. A replay proves no *new* payment, not which row to edit.
        if (exact.size > 1 && next.hasTransactionId()) return@synchronized false
        val match = exact.ifEmpty { candidates }.singleOrNull()
        if (match?.any { it.optString("source") == source && AutoLedgerMergePolicy.exact(readEvidence(it), next) } == true)
            return@synchronized false
        val entryId = match?.first()?.optString("entryId")?.takeIf { it.isNotBlank() }
            ?: ("auto-" + UUID.randomUUID())
        val row = JSONObject().put("key", deliveryKey).put("source", source).put("app", receipt.app)
            .put("kind", receipt.kind.name).put("cents", receipt.cents).put("at", at)
            .put("entryId", entryId).put("walletHint", receipt.walletHint)
            .put("merchant", receipt.merchant).put("category", receipt.category)
            .put("payment", receipt.payment).put("cardLast4", receipt.cardLast4)
        if (noticeId.isNotBlank()) row.put("noticeId", noticeId)
        if (next.reference.isNotEmpty()) row.put("reference", next.reference)
        if (receipt.orderTitle) row.put("orderTitle", true)
        records.add(row)
        val bounded = JSONArray()
        records.takeLast(256).forEach { bounded.put(it) }
        val evidence = (match.orEmpty() + row).sortedBy { it.optString("source").startsWith("bank_") }
        fun field(name: String) = evidence.firstNotNullOfOrNull { it.optString(name).takeIf(String::isNotBlank) }.orEmpty()
        val previous = automaticEntry(data, entryId, receipt)
        val category = evidence.map { it.optString("category") }.firstOrNull {
            it.isNotBlank() && it !in setOf("其他", "其他收入", "银行卡支出", "银行卡收入")
        } ?: previous?.category ?: receipt.category
        val timestamp = match?.minOfOrNull { it.optLong("at") }?.let { minOf(it, at) } ?: at
        val local = java.time.Instant.ofEpochMilli(timestamp).atZone(java.time.ZoneId.systemDefault())
        val app = field("app")
        val merchant = field("merchant")
        val card = field("cardLast4")
        val payment = field("payment")
        val note = automaticNote(app, merchant, payment, card, local.toLocalTime())
        val entry = LedgerEntry(entryId, local.toLocalDate(), receipt.kind, receipt.cents, category, "总余额",
            note = note, occurredAt = local.toOffsetDateTime(), autoReview = "pending")
        // Never recreate a deleted entry or overwrite user-edited amount/account.
        val updated = when {
            match == null -> data.upsert(entry)
            previous != null -> {
                val extra = listOf(app, merchant, payment, if (card.isNotBlank()) "尾号" + card else "")
                    .filter { it.isNotBlank() && it !in previous.note }
                data.upsert(previous.copy(
                    category = if (previous.autoReview != "confirmed" && previous.category in setOf("其他", "其他收入", "银行卡支出", "银行卡收入")) category else previous.category,
                    note = if (extra.isEmpty()) previous.note else previous.note + " · " + extra.joinToString(" · ")))
            }
            else -> data
        }
        write(updated, bounded)
        match == null
    }
    // Pending callbacks and screen state exist only in this process. A wall-clock
    // timestamp cannot distinguish two opt-ins in the same tick. Keep recovery
    // timestamps for their original purpose; never persist or infer a live epoch.
    class AutoEpoch
    companion object {
        private val lock = Any()
        @Volatile var autoEpoch = AutoEpoch()
            private set
        val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    }
}
internal val ledgerExpenseCategories = listOf("餐饮", "购物", "交通", "学习", "AI", "娱乐", "医疗", "住房", "订阅", "其他")
private fun LedgerEntry.displayCategory() = if (kind == LedgerKind.Expense && category.equals("AI", ignoreCase = true)) "AI" else category
private fun LedgerData.currentBalance(): Long = entries.filter { !it.date.isAfter(LocalDate.now()) }.let { copy(entries = it).balances().sumOf { pair -> pair.second } }
private val ledgerColors = listOf(Color(0xFF597C72), Color(0xFFBA8472), Color(0xFF8795B2), Color(0xFFB3A06C), Color(0xFF9B83A8))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PersonalLedgerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { LedgerStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<LedgerData?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var tab by remember { mutableIntStateOf(0) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    var overview by remember { mutableStateOf(LedgerPeriod()) }
    var details by remember { mutableStateOf(LedgerPeriod()) }
    var adjusting by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<LedgerEntry?>(null) }
    var plan by remember { mutableStateOf<LedgerPlan?>(null) }
    var deleting by remember { mutableStateOf<LedgerEntry?>(null) }
    var deletingPlan by remember { mutableStateOf<LedgerPlan?>(null) }
    val revision by LedgerStore.revision.collectAsState()
    var autoEnabled by remember(store) { mutableStateOf(store.autoEnabled()) }
    var autoSettings by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    val pendingReview = data?.entries?.firstOrNull { it.autoReview == "pending" }
    val accessibility by com.jiacimu.lulu.system.LuluAccessibilityService.state.collectAsState()
    val notificationConnected by com.jiacimu.lulu.system.LuluNotificationListenerService.isConnected.collectAsState()
    val lastAutoStatus by AutoLedger.lastStatus.collectAsState()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    fun listenerGranted() = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            val listener = android.content.ComponentName(context, com.jiacimu.lulu.system.LuluNotificationListenerService::class.java)
            context.getSystemService(android.app.NotificationManager::class.java)?.isNotificationListenerAccessGranted(listener)
        } else androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }.getOrNull()
    var notificationGranted by remember(context) { mutableStateOf(listenerGranted()) }
    val noticeState = when {
        notificationConnected -> "已连接"
        notificationGranted == true -> "已授权，未连接"
        notificationGranted == false -> "未授权"
        else -> "未连接"
    }
    var smsGranted by remember(context) { mutableStateOf(androidx.core.content.ContextCompat.checkSelfPermission(
        context, android.Manifest.permission.RECEIVE_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED) }
    val smsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> smsGranted = granted }
    DisposableEffect(lifecycle, context) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                today = LocalDate.now()
                notificationGranted = listenerGranted()
                smsGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.RECEIVE_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycle.addObserver(observer)
        val calendar = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) { today = LocalDate.now() }
        }
        val dates = android.content.IntentFilter(android.content.Intent.ACTION_DATE_CHANGED).apply {
            addAction(android.content.Intent.ACTION_TIME_CHANGED)
            addAction(android.content.Intent.ACTION_TIMEZONE_CHANGED)
        }
        androidx.core.content.ContextCompat.registerReceiver(context, calendar, dates,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(calendar)
        }
    }
    LaunchedEffect(store, revision) {
        runCatching { withContext(Dispatchers.IO) { store.load() } }
            .onSuccess { data = it }.onFailure { message = "账本读取失败，原数据未覆盖。" }
    }
    fun save(next: LedgerData) {
        val base = data ?: return
        if (busy) return
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { store.save(base, next) } }
                .onSuccess { data = it; message = ""; editing = null; plan = null; deleting = null; deletingPlan = null; adjusting = false }
                .onFailure { message = "保存失败，请重试。" }
            busy = false
        }
    }
    if (autoSettings) LuluAlertDialog(
        onDismissRequest = { autoSettings = false }, title = { Text("自动记账") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自动识别支付与收款", Modifier.weight(1f))
                Switch(checked = autoEnabled, onCheckedChange = { store.setAutoEnabled(it); autoEnabled = it })
            }
            Text("本机识别微信、支付宝、美团的消费、收款、红包、转账及退款，以及已适配银行的 App 和短信通知。成功后自动入账，并从底部弹出分类核对；暂不核对的账单仍会保留。未实际支付或到账、自有账户互转和方向不明的凭证不计入。不需要 AI。退款作为资金退回收入单独分类。")
            Text("前台支付结果页（无障碍）：" + if (accessibility.connected) "已连接" else "未连接")
            TextButton(onClick = { runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }) { Text("无障碍授权") }
            Text("后台通知：$noticeState")
            TextButton(onClick = { runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }) { Text("通知读取授权") }
            Text("短信接收：" + if (smsGranted) "已授权" else if (notificationConnected) "未授权（仍可读取短信通知）" else "未授权")
            if (!smsGranted) TextButton(onClick = { smsPermission.launch(android.Manifest.permission.RECEIVE_SMS) }) { Text("授权新短信接收") }
            Text("最近识别：$lastAutoStatus", style = MaterialTheme.typography.bodySmall)
            if (!android.provider.Settings.canDrawOverlays(context)) {
                Text("跨应用底部弹窗需要悬浮窗权限；未授权时可在这里核对。")
                TextButton(onClick = { runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + context.packageName))) } }) { Text("开启悬浮窗") }
            }
            TextButton(enabled = pendingReview != null, onClick = { autoSettings = false; reviewing = true }) {
                Text("待核对账单（" + (data?.entries?.count { it.autoReview == "pending" } ?: 0) + "）")
            }
            Text("通知监听与新短信接收可在后台运行；无障碍读取当前真实支付结果页。普通转账提醒不等于到账，确认收款后由支付凭证核实。短信不读取历史，关闭自动记账即停止入账。", style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { TextButton(onClick = { autoSettings = false }) { Text("完成") } })
    if (reviewing && pendingReview != null) {
        val review = pendingReview
        var category by remember(review.id) { mutableStateOf(review.category) }
        ModalBottomSheet(onDismissRequest = { reviewing = false }) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("核对自动记账", style = MaterialTheme.typography.titleLarge)
                Text(review.kind.label + "  " + ledgerMoney(review.cents), style = MaterialTheme.typography.headlineSmall)
                Text(review.note, style = MaterialTheme.typography.bodySmall)
                autoReviewCategories(review).chunked(3).forEach { choices ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        choices.forEach { name ->
                            FilterChip(selected = category == name, onClick = { category = name }, label = { Text(name) })
                        }
                    }
                }
                Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        val result = runCatching { withContext(Dispatchers.IO) { store.confirmAutoReview(review.id, category) } }
                        if (result.isSuccess) reviewing = false else message = "保存失败，请重试。"
                        busy = false
                    }
                }) { Text("确认分类") }
                TextButton(onClick = { reviewing = false }) { Text("稍后核对") }
                if (message.isNotBlank()) Text(message)
                Spacer(Modifier.height(16.dp))
            }
        }
    }
    val current = data
    val entry = editing
    if (current != null && entry != null) {
        BackHandler(enabled = true) { if (!busy) { editing = null; message = "" } }
        LedgerEntryScreen(entry, busy, message, { if (!busy) { editing = null; message = "" } }) { save(current.upsert(it)) }
        return
    }
    val period = when (tab) {
        0 -> overview
        1 -> details
        else -> LedgerPeriod(anchor = month.atDay(1))
    }
    fun selectPeriod(next: LedgerPeriod) {
        if (tab == 0) overview = next else if (tab == 1) details = next
        else month = YearMonth.from(next.anchor ?: today)
    }
    val window = period.dates(today)
    val periodStart = window.start
    val periodEnd = window.endInclusive
    val periodName = when (period.span) {
        LedgerSpan.Day -> if (today in window) "今日" else "当日"
        LedgerSpan.Week -> if (today in window) "本周" else "当周"
        LedgerSpan.Month -> if (today in window) "本月" else "当月"
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.surface) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, enabled = !busy) { Icon(Icons.Outlined.ArrowBack, "返回") }
                if (tab != 3) {
                    IconButton(onClick = { selectPeriod(period.shift(today, -1)) }) {
                        Icon(Icons.Outlined.ChevronLeft, "上一" + period.span.label)
                    }
                    val caption = when (period.span) {
                        LedgerSpan.Day -> periodStart.toString()
                        LedgerSpan.Week -> if (periodStart.year != periodEnd.year) "$periodStart\n至 $periodEnd"
                            else "${periodStart.year}年\n${periodStart.monthValue}/${periodStart.dayOfMonth} – ${periodEnd.monthValue}/${periodEnd.dayOfMonth}"
                        LedgerSpan.Month -> YearMonth.from(periodStart).toString()
                    }
                    Text(caption, Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { selectPeriod(period.shift(today, 1)) }) {
                        Icon(Icons.Outlined.ChevronRight, "下一" + period.span.label)
                    }
                } else Text("我的余额", style = MaterialTheme.typography.titleMedium)
                if (tab < 2) Button(
                    enabled = data != null && !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ledgerColors[0], contentColor = Color.White),
                    onClick = {
                        message = ""
                        editing = LedgerEntry(UUID.randomUUID().toString(), if (today in window) today else periodStart,
                            LedgerKind.Expense, 0, "餐饮", "总余额")
                    }
                ) { Text("记一笔") }
            }
            TabRow(selectedTabIndex = tab) {
                listOf("概览", "明细", "预算", "余额").forEachIndexed { i, name ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(name) })
                }
            }
            if (tab < 2) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LedgerSpan.entries.forEach { span ->
                    FilterChip(selected = period.span == span, onClick = {
                        selectPeriod(LedgerPeriod(span, if (today in window) null else period.anchor))
                    }, label = { Text(span.label, Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center) }, modifier = Modifier.weight(1f),
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ledgerColors[0],
                            selectedLabelColor = Color.White))
                }
                TextButton(onClick = { selectPeriod(LedgerPeriod(LedgerSpan.Day)) }) { Text("今天") }
            }
            if (tab == 0) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("自动记账", fontWeight = FontWeight.Medium)
                    Text(if (!autoEnabled) "未开启" else "后台通知$noticeState · 前台结果页" +
                        (if (accessibility.connected) "已连接" else "未连接") + if (smsGranted) " · 短信已授权" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { autoSettings = true }) { Text("设置") }
            }
            if (message.isNotBlank()) Text(message, Modifier.padding(12.dp))
            val snapshot = data
            if (snapshot == null) {
                if (message.isBlank()) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(20.dp))
            } else {
                val periodEntries = remember(snapshot, periodStart, periodEnd) { snapshot.entries.filter { it.date in periodStart..periodEnd }.map { it.copy(category = it.displayCategory()) } }
                val totals = remember(periodEntries) { periodEntries.totals() }
                val expenses = remember(periodEntries) { periodEntries.categories(LedgerKind.Expense) }
                val incomes = remember(periodEntries) { periodEntries.categories(LedgerKind.Income) }
                val rows = remember(periodEntries, filter, tab) {
                    if (tab != 1) emptyList() else periodEntries.filter { e ->
                        (e.kind == LedgerKind.Expense || e.kind == LedgerKind.Income) &&
                            (filter.isBlank() || listOf(e.category, e.note, e.kind.label, ledgerMoney(e.cents)).any { it.contains(filter, true) })
                    }.ledgerTimeline()
                }
                val listState = key(tab, periodStart, periodEnd) { rememberLazyListState() }
                LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (tab) {
                        0 -> {
                            item { LedgerPanel {
                                Text(periodName + "结余", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(ledgerMoney(totals.net), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                                LedgerIncomeExpense(totals)
                            } }
                            item { LedgerPanel { LedgerBreakdown("支出分类", expenses, ledgerColors[1]) } }
                            item { LedgerPanel { LedgerBreakdown("收入分类", incomes, ledgerColors[0]) } }
                        }
                        1 -> {
                            item { LedgerPanel { LedgerIncomeExpense(totals, periodName) } }
                            item { OutlinedTextField(filter, { filter = it }, label = { Text("搜索分类、备注或金额") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                            if (rows.isEmpty()) item { Text("没有符合条件的账单") }
                            items(rows, key = { it.id }) { e ->
                                LedgerPanel {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Column(Modifier.weight(1f)) {
                                            Text(e.kind.label + " · " + e.category, fontWeight = FontWeight.Medium)
                                            Text(e.dateLabel(),
                                                style = MaterialTheme.typography.bodySmall)
                                            if (e.note.isNotBlank()) Text(e.note, style = MaterialTheme.typography.bodySmall)
                                        }
                                        Text((when(e.kind) { LedgerKind.Expense -> "−"; LedgerKind.Income -> "+"; else -> "" }) + ledgerMoney(e.cents))
                                    }
                                    Row {
                                        TextButton(enabled = !busy, onClick = { editing = e }) { Text("编辑") }
                                        TextButton(enabled = !busy, onClick = { deleting = e }) { Text("删除") }
                                    }
                                }
                            }
                        }
                        2 -> {
                            for (allocation in listOf(false, true)) {
                            val plans = snapshot.plans.filter { it.month == month && it.allocation == allocation }
                            item { LedgerPanel {
                                val total = plans.sumOf { it.cents }
                                Text(if (allocation) "收入分配" else "分类预算", style = MaterialTheme.typography.titleLarge)
                                Text(if (allocation) "待分配" else "预算合计", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(ledgerMoney(if (allocation) totals.income-total else total), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                                Text(if (allocation) "收入 " + ledgerMoney(totals.income) + " · 已分配 " + ledgerMoney(total)
                                    else "本月总支出 " + ledgerMoney(totals.expense), style = MaterialTheme.typography.bodySmall)
                                LedgerBar(if (allocation) total else totals.expense, if (allocation) totals.income else total, ledgerColors[0])
                                if (allocation && total > totals.income) Text("分配超过收入", color = MaterialTheme.colorScheme.error)
                                Button(enabled = !busy, onClick = { message = ""; plan = LedgerPlan(month, "", 0, allocation) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text(if (allocation) "＋ 新增分配" else "＋ 新增预算") }
                            } }
                            items(plans, key = { "${it.allocation}:${it.name}" }) { entry ->
                                val spent = expenses.firstOrNull { it.first.equals(entry.name, ignoreCase = true) }?.second ?: 0
                                LedgerPanel {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(entry.name, fontWeight = FontWeight.SemiBold); Text(ledgerMoney(entry.cents))
                                    }
                                    if (allocation) {
                                        LedgerBar(entry.cents, totals.income.coerceAtLeast(1), ledgerColors[0])
                                        if (totals.income > 0) Text(String.format(java.util.Locale.ROOT, "%.1f%%", entry.cents * 100.0 / totals.income))
                                    } else {
                                        LedgerBar(spent, entry.cents, if (spent > entry.cents) MaterialTheme.colorScheme.error else ledgerColors[0])
                                        Text("已用 " + ledgerMoney(spent) + " · 剩余 " + ledgerMoney(entry.cents-spent))
                                    }
                                    Row { TextButton(enabled = !busy, onClick = { plan = entry }) { Text("编辑") }
                                        TextButton(enabled = !busy, onClick = { deletingPlan = entry }) { Text("删除") } }
                                }
                            }
                            }
                        }
                        3 -> {
                            item { LedgerPanel {
                                Text("当前总余额", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(ledgerMoney(snapshot.currentBalance()), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
                                Text("所有资金合在一起。每次收入自动增加，支出自动扣除。", style = MaterialTheme.typography.bodySmall)
                                Button(enabled = !busy, onClick = { message = ""; adjusting = true }, modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(containerColor = ledgerColors[0], contentColor = Color.White)) { Text("设置当前余额") }
                            } }
                        }
                    }
                }
                if (adjusting) LedgerBalanceDialog(snapshot.currentBalance(), busy, message, { adjusting = false }) { desired ->
                    val delta = desired - snapshot.currentBalance()
                    if (delta == 0L) adjusting = false
                    else save(snapshot.upsert(LedgerEntry(UUID.randomUUID().toString(), LocalDate.now(), LedgerKind.Opening,
                        delta, "余额调整", "总余额", note = "手动设置当前余额")))
                }
                plan?.let { entry -> LedgerPlanDialog(entry, snapshot.inMonth(month).totals().income - snapshot.plans.filter { it.month == month && it.allocation && it != entry }.sumOf { it.cents }, busy, message, { plan = null }) { save(snapshot.upsert(it, entry)) } }
                deleting?.let { entry -> LuluAlertDialog(onDismissRequest = { if (!busy) deleting = null }, title = { Text("删除这笔账单？") },
                    text = { Text(entry.category + " " + ledgerMoney(entry.cents)) },
                    confirmButton = { TextButton(enabled = !busy, onClick = { save(snapshot.copy(entries = snapshot.entries.filterNot { it.id == entry.id })) }) { Text("删除") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { deleting = null }) { Text("取消") } }) }
                deletingPlan?.let { entry -> LuluAlertDialog(onDismissRequest = { if (!busy) deletingPlan = null }, title = { Text("删除此计划？") },
                    text = { Text(entry.name + " " + ledgerMoney(entry.cents)) },
                    confirmButton = { TextButton(enabled = !busy, onClick = { save(snapshot.copy(plans = snapshot.plans - entry)) }) { Text("删除") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { deletingPlan = null }) { Text("取消") } }) }
            }
        }
    }
}

@Composable
private fun LedgerPanel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}
@Composable
private fun LedgerBar(value: Long, total: Long, color: Color) {
    Box(Modifier.fillMaxWidth().height(8.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))) {
        Box(Modifier.fillMaxWidth((value.toDouble()/total.coerceAtLeast(1)).coerceIn(0.0,1.0).toFloat())
            .fillMaxHeight().background(color, RoundedCornerShape(8.dp)))
    }
}
@Composable
private fun LedgerIncomeExpense(totals: LedgerTotals, prefix: String = "") {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(prefix + "收入", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(ledgerMoney(totals.income), style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.weight(1f)) {
            Text(prefix + "支出", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(ledgerMoney(totals.expense), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun LedgerBreakdown(title: String, rows: List<Pair<String, Long>>, color: Color) {
    val total = rows.sumOf { it.second }
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    if (total == 0L) { Text("暂无记录", color = MaterialTheme.colorScheme.onSurfaceVariant); return }
    rows.forEach { (name, cents) ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(ledgerMoney(cents), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(String.format(java.util.Locale.ROOT, "%.1f%%", cents * 100.0 / total),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LedgerBar(cents, total, color)
        }
    }
}

@Composable
private fun LedgerField(
    label: String, value: String, change: (String) -> Unit, placeholder: String = "",
    enabled: Boolean = true, error: Boolean = false, singleLine: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(value = value, onValueChange = change, modifier = Modifier.fillMaxWidth(),
            enabled = enabled, singleLine = singleLine, isError = error,
            placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyMedium) },
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface))
    }
}

@Composable
private fun LedgerAmountField(amount: String, change: (String) -> Unit, busy: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("金额（人民币）", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextField(value = amount, onValueChange = change, modifier = Modifier.fillMaxWidth(),
            enabled = !busy, singleLine = true, shape = RoundedCornerShape(16.dp),
            textStyle = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
            prefix = { Text("¥ ", style = MaterialTheme.typography.headlineMedium) },
            placeholder = { Text("0.00", style = MaterialTheme.typography.headlineMedium) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            isError = amount.isNotBlank() && ledgerCents(amount) == null,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f),
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent))
        if (amount.isNotBlank() && ledgerCents(amount) == null) {
            Text("请输入大于 0 且最多两位小数的金额", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LedgerChoices(values: List<String>, selected: String, busy: Boolean, choose: (String) -> Unit) {
    if (values.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.distinct().forEach { name ->
            FilterChip(selected = selected == name, onClick = { choose(name) }, enabled = !busy,
                label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) })
        }
    }
}

@Composable
private fun LedgerEntryScreen(entry: LedgerEntry, busy: Boolean, message: String,
                              close: () -> Unit, submit: (LedgerEntry) -> Unit) {
    var kind by remember(entry.id) { mutableStateOf(entry.kind) }
    var amount by remember(entry.id) { mutableStateOf(if (entry.cents == 0L) "" else java.math.BigDecimal.valueOf(entry.cents,2).toPlainString()) }
    var date by remember(entry.id) { mutableStateOf(entry.date.toString()) }
    var category by remember(entry.id) { mutableStateOf(entry.displayCategory()) }
    var custom by remember(entry.id) { mutableStateOf(entry.kind == LedgerKind.Expense && entry.displayCategory() !in ledgerExpenseCategories) }
    var note by remember(entry.id) { mutableStateOf(entry.note) }
    val cents = ledgerCents(amount)
    val day = runCatching { LocalDate.parse(date) }.getOrNull()
    val valid = cents != null && day != null && (kind == LedgerKind.Income || category.isNotBlank())
    fun commit() {
        if (!valid || busy) return
        submit(entry.copy(kind = kind, cents = cents ?: return, date = day ?: return,
            category = if (kind == LedgerKind.Income) (if (entry.kind == LedgerKind.Income) entry.category else "收入") else category.trim(),
            account = if (entry.cents == 0L) "总余额" else entry.account, target = "", note = note.trim(),
            autoReview = if (entry.autoReview == "pending") "confirmed" else entry.autoReview))
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.surface) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = close, enabled = !busy) { Icon(Icons.Outlined.ArrowBack, "返回") }
                Text(if (entry.cents == 0L) "记一笔" else "编辑账单", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Button(onClick = { commit() }, enabled = valid && !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = ledgerColors[0], contentColor = Color.White)) {
                    Text(if (busy) "保存中" else "保存")
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf(LedgerKind.Expense, LedgerKind.Income).forEach { choice ->
                        FilterChip(selected = kind == choice, onClick = {
                            if (kind != choice) { kind = choice; if (choice == LedgerKind.Expense) { category = "餐饮"; custom = false } }
                        }, modifier = Modifier.weight(1f), enabled = !busy, label = { Text(choice.label) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ledgerColors[0], selectedLabelColor = Color.White))
                    }
                }
                LedgerAmountField(amount, { amount = it }, busy)
                if (kind == LedgerKind.Expense) {
                    Text("分类", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    (ledgerExpenseCategories + "自定义").chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { name ->
                                FilterChip(selected = if (name == "自定义") custom else !custom && category == name,
                                    onClick = { custom = name == "自定义"; category = if (custom) "" else name },
                                    modifier = Modifier.weight(1f), enabled = !busy, label = { Text(name) },
                                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ledgerColors[0], selectedLabelColor = Color.White))
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    if (custom) LedgerField("自定义分类", category, { category = it }, "输入分类", !busy)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("日期", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { date = LocalDate.now().toString() }, enabled = !busy) { Text("今天") }
                    TextButton(onClick = { date = LocalDate.now().minusDays(1).toString() }, enabled = !busy) { Text("昨天") }
                }
                OutlinedTextField(date, { date = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !busy, isError = day == null, shape = RoundedCornerShape(12.dp))
                LedgerField("备注（选填）", note, { note = it }, "写点什么", !busy)
                if (message == "保存失败，请重试。") Text(message, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun LedgerBalanceDialog(balance: Long, busy: Boolean, message: String, close: () -> Unit, submit: (Long) -> Unit) {
    var amount by remember(balance) { mutableStateOf(java.math.BigDecimal.valueOf(balance, 2).toPlainString()) }
    val cents = runCatching { java.math.BigDecimal(amount.trim()).movePointRight(2).longValueExact()
        .takeIf { it in -100_000_000_000L..100_000_000_000L } }.getOrNull()
    LuluAlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("设置当前余额") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("填入你现在一共有多少钱。调整余额不会算作收入或支出。")
            OutlinedTextField(amount, { amount = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                enabled = !busy, isError = cents == null, prefix = { Text("¥ ") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            if (message == "保存失败，请重试。") Text(message, color = MaterialTheme.colorScheme.error)
        } }, confirmButton = {
            Button(enabled = cents != null && !busy, onClick = { cents?.let(submit) }) { Text(if (busy) "保存中" else "保存") }
        }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}

@Composable
private fun LedgerPlanDialog(entry: LedgerPlan, available: Long, busy: Boolean, message: String,
                             close: () -> Unit, submit: (LedgerPlan) -> Unit) {
    var name by remember(entry) { mutableStateOf(entry.name) }
    var amount by remember(entry) { mutableStateOf(if (entry.cents == 0L) "" else java.math.BigDecimal.valueOf(entry.cents,2).toPlainString()) }
    val cents = ledgerCents(amount)
    LuluAlertDialog(onDismissRequest = { if (!busy) close() }, title = {
        Text(if (entry.allocation) "收入分配" else "分类预算", fontWeight = FontWeight.SemiBold)
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (entry.allocation) {
                Text("可分配 " + ledgerMoney(available), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LedgerAmountField(amount, { amount = it }, busy)
            LedgerField(if (entry.allocation) "用途" else "支出分类", name, { name = it }, "选择或自定义", !busy)
            LedgerChoices(if (entry.allocation) listOf("储蓄", "生活费", "学习", "娱乐", "备用金")
                else ledgerExpenseCategories, name, busy) { name = it }
            if (entry.allocation && cents != null && cents > available) {
                Text("本次分配超过可分配收入", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (message == "保存失败，请重试。") Text(message, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        Button(enabled = name.isNotBlank() && cents != null && !busy, shape = RoundedCornerShape(12.dp), onClick = {
            submit(entry.copy(name = name.trim(), cents = cents ?: return@Button))
        }) { Text(if (busy) "保存中" else if (entry.allocation) "保存分配" else "保存预算") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}
