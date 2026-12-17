package com.jiacimu.lulu

import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.time.YearMonth

internal enum class LedgerKind(val label: String) { Expense("支出"), Income("收入"), Transfer("转账"), Opening("期初余额") }
internal data class LedgerEntry(val id: String, val date: LocalDate, val kind: LedgerKind, val cents: Long,
    val category: String, val account: String, val target: String = "", val note: String = "",
    val occurredAt: OffsetDateTime? = null, val autoReview: String = "")
internal data class LedgerPlan(val month: YearMonth, val name: String, val cents: Long, val allocation: Boolean)
internal data class LedgerData(val entries: List<LedgerEntry> = emptyList(), val plans: List<LedgerPlan> = emptyList())
internal data class LedgerTotals(val income: Long, val expense: Long) { val net get() = income - expense }
internal fun ledgerCents(raw: String): Long? = runCatching {
    BigDecimal(raw.trim()).movePointRight(2).longValueExact().takeIf { it in 1..100_000_000_000L }
}.getOrNull()
internal fun ledgerMoney(cents: Long) = "¥" + BigDecimal.valueOf(cents, 2).toPlainString()
internal fun LedgerData.inMonth(month: YearMonth) = entries.filter { YearMonth.from(it.date) == month }
internal fun Iterable<LedgerEntry>.totals() = LedgerTotals(filter { it.kind == LedgerKind.Income }.sumOf { it.cents },
    filter { it.kind == LedgerKind.Expense }.sumOf { it.cents })
internal fun Iterable<LedgerEntry>.categories(kind: LedgerKind) = filter { it.kind == kind }.groupBy { it.category }
    .map { (k,v) -> k to v.sumOf { it.cents } }.sortedByDescending { it.second }
internal fun LedgerData.balances(): List<Pair<String, Long>> {
    val result = sortedMapOf<String, Long>()
    fun add(name: String, delta: Long) { result[name] = (result[name] ?: 0L) + delta }
    entries.forEach {
        when (it.kind) {
            LedgerKind.Income, LedgerKind.Opening -> add(it.account, it.cents)
            LedgerKind.Expense -> add(it.account, -it.cents)
            LedgerKind.Transfer -> { add(it.account, -it.cents); add(it.target, it.cents) }
        }
    }
    return result.toList()
}
// Preserve the insertion slot on edits and receipt enrichment. Reverse that
// slot only as a tie-breaker; old date-only records have no invented clock.
internal fun List<LedgerEntry>.withLedgerChanges(changes: List<LedgerEntry>, removed: Set<String> = emptySet()): List<LedgerEntry> {
    val pending = changes.associateByTo(linkedMapOf()) { it.id }
    return mapNotNull { if (it.id in removed) null else pending.remove(it.id) ?: it } + pending.values
}
internal fun LedgerData.upsert(entry: LedgerEntry) = copy(entries = entries.withLedgerChanges(listOf(entry)))
internal fun List<LedgerEntry>.ledgerTimeline() = asReversed().sortedWith(
    compareByDescending<LedgerEntry> { it.date }.thenByDescending { it.occurredAt?.toInstant() }
)

private val ledgerClock = DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
internal fun LedgerEntry.dateLabel(): String {
    val time = occurredAt?.format(ledgerClock) ?: return date.toString()
    return if (id.startsWith("auto-") && note.startsWith("自动记账 · ") && time in note.split(" · "))
        date.toString() else "$date  $time"
}

internal enum class LedgerSpan(val label: String) { Day("日"), Week("周"), Month("月") }

// Null follows the device calendar. A chosen past window stays put at midnight.
internal data class LedgerPeriod(val span: LedgerSpan = LedgerSpan.Month, val anchor: LocalDate? = null) {
    fun dates(today: LocalDate): ClosedRange<LocalDate> {
        val day = anchor ?: today
        return when (span) {
            LedgerSpan.Day -> day..day
            LedgerSpan.Week -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { it..it.plusDays(6) }
            LedgerSpan.Month -> day.withDayOfMonth(1)..day.with(TemporalAdjusters.lastDayOfMonth())
        }
    }

    fun shift(today: LocalDate, by: Long): LedgerPeriod {
        val day = anchor ?: today
        val next = copy(anchor = when (span) {
            LedgerSpan.Day -> day.plusDays(by)
            LedgerSpan.Week -> day.plusWeeks(by)
            LedgerSpan.Month -> day.plusMonths(by)
        })
        return if (today in next.dates(today)) LedgerPeriod(span) else next
    }
}

internal fun LedgerData.upsert(plan: LedgerPlan, previous: LedgerPlan? = null) = copy(plans = plans.filterNot {
    it == previous || (it.month == plan.month && it.name == plan.name && it.allocation == plan.allocation)
} + plan)
internal fun LedgerData.csv(): String {
    fun field(value: String): String {
        val safe = if (value.trimStart().firstOrNull() in listOf('=', '+', '-', '@', '\t', '\r', '\n')) "'" + value else value
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
    return (listOf("日期,类型,金额,分类,账户,目标账户,备注") + entries.ledgerTimeline().map {
        listOf(it.date.toString(), it.kind.label, BigDecimal.valueOf(it.cents, 2).toPlainString(),
            it.category, it.account, it.target, it.note).joinToString(",") { v -> field(v) }
    }).joinToString("\r\n")
}
