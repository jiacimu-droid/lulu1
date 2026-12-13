package com.jiacimu.lulu
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.YearMonth
class PersonalLedgerTest {
    private fun entry(id: String, kind: LedgerKind, cents: Long, account: String = "现金", target: String = "", date: String = "2026-12-01") =
        LedgerEntry(id, LocalDate.parse(date), kind, cents, "餐饮", account, target)
    @Test fun exactMoney() {
        assertEquals(101L, ledgerCents("1.01"))
        assertNull(ledgerCents("1.001")); assertNull(ledgerCents("-1"))
        assertEquals("¥0.01", ledgerMoney(1))
    }
    @Test fun transfersAndOpeningAreNotIncomeOrExpense() {
        val data = LedgerData(listOf(entry("a",LedgerKind.Opening,500),entry("b",LedgerKind.Income,1000),
            entry("c",LedgerKind.Expense,200),entry("d",LedgerKind.Transfer,300,"现金","微信"),
            entry("e",LedgerKind.Expense,100,date="2026-11-01")))
        assertEquals(LedgerTotals(1000,200),data.inMonth(YearMonth.of(2026,12)).totals())
        assertEquals(mapOf("现金" to 900L,"微信" to 300L), data.balances().toMap())
    }
    @Test fun editDoesNotDuplicate() {
        val a = entry("a",LedgerKind.Expense,100)
        val data = LedgerData().upsert(a).upsert(a.copy(cents=200))
        assertEquals(1,data.entries.size); assertEquals(200L,data.entries.single().cents)
        val plan = LedgerPlan(YearMonth.of(2026,12),"餐饮",100,false)
        assertEquals(listOf("交通"),data.upsert(plan).upsert(plan.copy(name="交通"),plan).plans.map { it.name })
    }

    @Test fun timelineUsesDateThenTimeThenOriginalInsertionNotEditOrder() {
        val early = OffsetDateTime.parse("2026-12-01T12:05:02.001+08:00")
        fun row(id: String, whenAt: OffsetDateTime?) = entry(id, LedgerKind.Expense, 100).copy(occurredAt = whenAt)
        val a = row("a", early.plusSeconds(25))
        val b = row("b", early)
        val c = row("c", a.occurredAt)
        val yesterday = entry("backfill", LedgerKind.Expense, 200, date = "2026-11-30")
        val book = LedgerData(listOf(a, b, c, row("old1", null), row("old2", null), yesterday))
            .upsert(a.copy(note = "改备注")).upsert(row("old1", null).copy(note = "18:30"))
        assertEquals(listOf("c", "a", "b", "old2", "old1", "backfill"), book.entries.ledgerTimeline().map { it.id })
        assertEquals("2026-12-01  12:05", a.dateLabel())
        assertEquals("2026-11-30", yesterday.dateLabel())
    }

    @Test fun repeatedWallClockUsesActualInstantWithoutShiftingLocalDate() {
        val first = entry("before", LedgerKind.Income, 100, date = "2026-11-01")
            .copy(occurredAt = OffsetDateTime.parse("2026-11-01T01:50:00-04:00"))
        val second = first.copy(id = "after", occurredAt = OffsetDateTime.parse("2026-11-01T01:10:00-05:00"))
        assertEquals(listOf(second, first), listOf(second, first).ledgerTimeline())
        assertEquals("2026-11-01  01:10", second.dateLabel())
    }

    @Test fun deviceDayAndMondayWeekAreIndependentFromCalendarMonth() {
        fun day(value: String) = LocalDate.parse(value)
        val today = day("2027-01-01")
        val detail = LedgerPeriod(LedgerSpan.Day)
        val week = LedgerPeriod(LedgerSpan.Week)
        assertEquals(today..today, detail.dates(today))
        assertEquals(day("2026-12-28")..day("2027-01-03"), week.dates(today))
        assertEquals(day("2027-01-04")..day("2027-01-10"), week.shift(today, 1).dates(today))
        assertEquals(today..day("2027-01-31"), LedgerPeriod().dates(today))
        assertEquals(day("2024-02-01")..day("2024-02-29"), LedgerPeriod().shift(day("2024-03-31"), -1).dates(today))
        val tomorrow = today.plusDays(1)
        assertEquals(tomorrow..tomorrow, detail.dates(tomorrow))
        val yesterday = detail.shift(today, -1)
        assertEquals(day("2026-12-31")..day("2026-12-31"), yesterday.dates(tomorrow))
        assertEquals(detail, yesterday.shift(today, 1))
    }

    @Test fun separateIncomeAndExpenseCategoryTotalsExcludeTransfersAndOpening() {
        val today = LocalDate.parse("2026-12-01")
        val all = listOf(entry("a", LedgerKind.Expense, 70), entry("b", LedgerKind.Expense, 30),
            entry("c", LedgerKind.Expense, 55).copy(category = "学习"), entry("d", LedgerKind.Income, 160),
            entry("e", LedgerKind.Transfer, 80), entry("f", LedgerKind.Opening, 500),
            entry("g", LedgerKind.Expense, 12, date = "2026-11-30"))
        val rows = all.filter { it.date in LedgerPeriod(LedgerSpan.Day).dates(today) }
        assertEquals(LedgerTotals(160, 155), rows.totals())
        assertEquals(listOf("餐饮" to 100L, "学习" to 55L), rows.categories(LedgerKind.Expense))
        assertEquals(listOf("餐饮" to 160L), rows.categories(LedgerKind.Income))
        assertEquals(LedgerTotals(160,167), all.filter { it.date in LedgerPeriod(LedgerSpan.Week).dates(today) }.totals())
    }
}
