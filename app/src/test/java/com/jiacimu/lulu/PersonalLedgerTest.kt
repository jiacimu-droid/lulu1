package com.jiacimu.lulu
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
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
}
