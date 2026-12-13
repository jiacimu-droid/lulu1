package com.jiacimu.lulu

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic receipts only. No device, SMS provider, notification listener or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AutoLedgerContinuityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val book get() = LedgerStore(context)
    private val prefs get() = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
    private val at = 1_796_234_392_000L
    private val pkg = "com.sankuai.meituan"

    @Before fun reset() {
        prefs.edit().clear().commit()
        assertEquals(AutoLedger.ScreenRead.Retry, AutoLedger.screen(context, pkg, "", at))
        book.setAutoEnabled(true)
    }

    private fun frame(shop: String = "甲商店", id: String = "") =
        "订单支付成功\n实付金额\n￥18.00\n" +
            (if (shop.isEmpty()) "" else "商户名称\n$shop\n") +
            "支付方式\n工商银行储蓄卡(1234)\n" + (if (id.isEmpty()) "" else "订单号：$id\n") + "完成"

    private fun screen(text: String, time: Long) {
        assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, pkg, text, time))
    }

    /** A distinct, last receipt in the real FIFO makes the assertions independent of IO speed. */
    private fun drain(): List<LedgerEntry> {
        screen(frame("队列哨兵").replace("18.00", "43.21"), at + 900_000)
        runBlocking { withTimeout(5000) {
            LedgerStore.revision.first { book.load().entries.any { it.cents == 4321L } }
        } }
        return book.load().entries.filterNot { it.cents == 4321L }
    }

    private fun bank(shop: String = "甲商店", id: String = "", sms: Boolean = true) =
        requireNotNull(BankLedgerParser.parse(if (sms) "com.android.mms" else "com.icbc",
            if (sms) "95588" else "交易提醒", "【工商银行】尾号1234卡美团快捷支付消费人民币18.00元" +
                (if (shop.isEmpty()) "" else "，商户名称：$shop") +
                (if (id.isEmpty()) "" else "，本行交易流水号：$id")))

    private fun notify(shop: String) = requireNotNull(AutoLedgerParser.parse(pkg, "美团支付",
        "订单支付成功，实付18.00元，商户名称：$shop", true))

    @Test fun actualDepartureNotLastReceiptStartsTwoSecondGrace() {
        screen(frame(), at)
        screen(frame(), at + 300_000)
        assertTrue(AutoLedger.repeatScreen(false, at + 600_000))
        assertTrue(AutoLedger.repeatScreen(true, at + 602_000))
        screen(frame(), at + 604_000)
        assertEquals(1, drain().size)
    }

    @Test fun repeatedOffPageFramesCannotExtendGraceOrFastPathASecondSale() {
        screen(frame(), at)
        assertEquals(AutoLedger.ScreenRead.Incomplete, AutoLedger.screen(context, pkg, "首页", at + 100))
        assertTrue(AutoLedger.repeatScreen(false, at + 2000))
        assertFalse(AutoLedger.repeatScreen(true, at + 2101))
        screen(frame(), at + 2101)
        assertEquals(3600L, drain().sumOf { it.cents })
    }

    @Test fun newTransactionOnSamePageDoesNotRequireAnObservedDeparture() {
        screen(frame(id = "DEMO0001"), at)
        screen(frame(id = "DEMO0002"), at + 300)
        AutoLedger.repeatScreen(false, at + 500)
        screen(frame(id = "DEMO0002"), at + 600_000)
        assertEquals(2, drain().size)
    }

    @Test fun merchantAndDerivedCategoryCanArriveAfterFirstFrame() {
        screen(frame(""), at)
        screen(frame("甲咖啡"), at + 200)
        screen(frame("甲咖啡"), at + 230)
        assertEquals(1, drain().size)
    }

    @Test fun differentMerchantsAreNotTheSameEvenWithoutNumbersAndWithReversedTimes() {
        assertTrue(book.recordAuto(bank("乙商店", sms = false), "bank_app", "b", at + 88_000))
        assertTrue(book.recordAuto(bank("甲商店"), "bank_sms_direct", "a", at))
        assertFalse(book.recordAuto(notify("甲商店"), "notification", "n", at + 200))
        assertEquals(2, book.load().entries.size)
        assertTrue(book.load().entries.any { "甲商店" in it.note })
        assertTrue(book.load().entries.any { "乙商店" in it.note })
    }

    @Test fun exactBankIdWinsOverDifferentAliasOrAnAmbiguousNeighbour() {
        assertTrue(book.recordAuto(bank(id = "FICTION0001"), "bank_sms", "a", at))
        assertTrue(book.recordAuto(bank(id = "FICTION0002", sms = false), "bank_app", "b", at + 12_000))
        assertFalse(book.recordAuto(bank("甲商店（分店）", "FICTION0001", false), "bank_app", "c", at + 1200))
        assertFalse(book.recordAuto(bank("甲商店", "FICTION0002"), "bank_sms_direct", "d", at + 15_000))
        assertEquals(2, book.load().entries.size)
    }

    @Test fun stableBankIdSurvivesReopenDeletionAndDelayedNotification() {
        assertTrue(book.recordAuto(bank(id = "FICTION0001"), "bank_sms_direct", "a", at))
        val original = book.load()
        book.save(original, original.copy(entries = emptyList()))
        assertFalse(book.recordAuto(bank("另一种显示名", "FICTION0001", false), "bank_app", "b", at + 600_000))
        assertFalse(book.recordAuto(bank(id = "FICTION0001"), "bank_sms_direct", "new-key", at + 600_001))
        assertTrue(book.load().entries.isEmpty())
        assertTrue(book.recordAuto(bank(id = "FICTION0002"), "bank_sms_direct", "c", at + 20_000))
        assertEquals(1, book.load().entries.size)
    }

    @Test fun walletAndBankIdsAreNotComparedOrSavedInPlaintext() {
        val wallet = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0002"), false))
        val sms = bank("美团支付-甲商店", "FICTION0001")
        assertTrue(book.recordAuto(wallet, "screen", "s", at))
        assertFalse(book.recordAuto(sms, "bank_sms_direct", "a", at + 900))
        assertFalse(book.recordAuto(bank("", "FICTION0001", false), "bank_app", "b", at + 20_000))
        assertFalse(book.recordAuto(notify("甲商店"), "notification", "n", at + 1000))
        assertEquals(1, book.load().entries.size)
        assertEquals(4, JSONArray(prefs.getString("auto_receipts", "[]")).length())
        val saved = prefs.all.toString()
        for (raw in listOf("DEMO0002", "FICTION0001", "快捷支付消费人民币")) assertFalse(raw in saved)
    }

    @Test fun sameBankIdRequiresSameIssuerAndCannotOverrideDifferentCard() {
        val left = bank(id = "FICTION0001")
        assertTrue(book.recordAuto(left, "bank_sms_direct", "a", at))
        assertTrue(book.recordAuto(left.copy(app = "招商银行"), "bank_sms", "b", at + 1000))
        assertTrue(book.recordAuto(left.copy(cardLast4 = "5678"), "bank_app", "c", at + 2000))
        assertEquals(3, book.load().entries.size)
    }

    @Test fun weakOrConflictingIdentifiersAreNotTakenAsStrongProof() {
        assertEquals("", bank(id = "******11").reference)
        assertEquals("", bank(id = "1234").reference)
        assertEquals("", bank(id = "FICTION0001，本行交易流水号：FICTION0002").reference)
        val noise = "【工商银行】尾号1234卡消费人民币18.00元，商户订单号：FICTION0002"
        assertEquals("", BankLedgerParser.parse("com.android.mms", "95588", noise)?.reference)
        val hidden = bank("甲商店 本行交易流水号：FICTION0001")
        assertEquals("甲商店", hidden.merchant)
        assertEquals("", bank("6222999900008888").merchant)
        assertNull(BankLedgerParser.parse("com.android.mms", "95588", "【工商银行】本行交易流水号：FICTION0001"))
    }

    @Test fun legacyAmbiguousStrongIdNeverCreatesAnotherEntryOrRewritesEitherRow() {
        val confirmed = bank(id = "FICTION0001", sms = false)
        assertTrue(book.recordAuto(confirmed, "bank_app", "first", at))
        assertTrue(book.recordAuto(confirmed.copy(reference = ""), "bank_app", "second", at + 50))
        // Simulate an older installation that already filled the second ID in place.
        val receipts = JSONArray(prefs.getString("auto_receipts", "[]"))
        receipts.getJSONObject(1).put("reference", confirmed.reference)
        prefs.edit().putString("auto_receipts", receipts.toString()).commit()
        val before = prefs.all.toMap()
        repeat(3) { assertFalse(LedgerStore(context).recordAuto(confirmed, "bank_app", "new-$it", at + 600_000 + it)) }
        assertEquals(before, prefs.all)
        assertEquals(2, book.load().entries.size)
        assertTrue(book.recordAuto(confirmed.copy(cardLast4 = "5678"), "bank_app", "different", at + 610_000))
    }

    @Test fun lateIdMustNotCollapseConflictingOrIncomparableReceipts() {
        val a = bank(id = "FICTION0001", sms = false)
        val order = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001"), false))
        for ((first, second) in listOf(
            a to a.copy(app = "招商银行"), a to a.copy(kind = LedgerKind.Income),
            a to a.copy(cents = 1801L), a to a.copy(cardLast4 = "5678"),
            a to a.copy(walletHint = "微信支付"), a to a.copy(merchant = "另一家店"), order to order,
        )) {
            reset()
            val source = if (first == order) "notification" else "bank_app"
            assertTrue(book.recordAuto(first, source, "a", at, "one"))
            assertTrue(book.recordAuto(second.copy(reference = ""), source, "b", at + 10, "two"))
            val before = book.load()
            assertFalse(book.recordAuto(second, source, "b2", at + 15, "two"))
            assertEquals(before, LedgerStore(context).load())
        }
    }

    @Test fun aLinkedProvisionalGroupOrAnUnknownLegacyClockCannotBeRedirected() {
        val paid = bank(id = "FICTION0001", sms = false)
        for (linked in listOf(false, true)) {
            reset()
            assertTrue(book.recordAuto(paid, "bank_app", "first", at, "one"))
            assertTrue(book.recordAuto(paid.copy(reference = ""), "bank_app", "second", at + 300_000, "two"))
            if (linked) {
                assertFalse(book.recordAuto(notify("甲商店"), "notification", "third", at + 300_020))
            } else {
                val raw = JSONObject(prefs.getString("snapshot", null)!!)
                raw.getJSONArray("entries").getJSONObject(1).remove("occurredAt")
                prefs.edit().putString("snapshot", raw.toString()).commit()
            }
            val before = book.load()
            assertFalse(book.recordAuto(paid, "bank_app", "expanded", at + 300_030, "two"))
            assertFalse(book.recordAuto(paid, "bank_app", "later", at + 700_000, "three"))
            assertEquals(before, LedgerStore(context).load())
        }
    }

    @Test fun neitherSideOfALateIdentityMayEraseAnOwnerEditOrReviveADeletion() {
        val paid = bank(id = "FICTION0001", sms = false)
        for (index in 0..1) for (change in listOf("delete", "category", "note", "amount")) {
            reset()
            assertTrue(book.recordAuto(paid, "bank_app", "a", at, "one"))
            assertTrue(book.recordAuto(paid.copy(reference = ""), "bank_app", "b", at + 100, "two"))
            val old = book.load()
            val entry = old.entries[index]
            val next = when (change) {
                "delete" -> old.copy(entries = old.entries - entry)
                "category" -> old.upsert(entry.copy(category = "手选分类"))
                "amount" -> old.upsert(entry.copy(cents = 1717L))
                else -> old.upsert(entry.copy(note = entry.note + " · 我的备注"))
            }
            val saved = book.save(old, next)
            assertFalse(book.recordAuto(paid, "bank_app", "updated", at + 110, "two"))
            assertFalse(book.recordAuto(paid, "bank_app", "reposted", at + 400_000, "three"))
            assertEquals("$index $change", saved, LedgerStore(context).load())
        }
    }

    @Test fun oldRowsAndManualChangesRemainAuthoritative() {
        assertTrue(book.recordAuto(bank(), "bank_sms_direct", "a", at))
        val receipts = JSONArray(prefs.getString("auto_receipts", "[]"))
        val first = receipts.getJSONObject(0)
        for (name in listOf("reference", "merchant", "walletHint", "payment", "cardLast4")) first.remove(name)
        prefs.edit().putString("auto_receipts", receipts.toString()).commit()
        val old = book.load()
        val custom = old.entries.single().copy(note = "自定义备注", cents = 1525L)
        book.save(old, old.copy(entries = listOf(custom)))
        assertFalse(book.recordAuto(bank("甲商店", "FICTION0001", false), "bank_app", "b", at + 800))
        assertEquals(custom, book.load().entries.single())
        assertFalse(book.recordAuto(bank(), "bank_sms_direct", "a", at + 2000))
        assertEquals(custom, book.load().entries.single())
    }

    @Test fun orderTitleOrIntermediaryIsNotAContraryMerchant() {
        val wallet = requireNotNull(AutoLedgerParser.parse(pkg, "", frame("拿铁咖啡").replace("商户名称", "订单名称"), false))
        assertTrue(book.recordAuto(wallet, "screen", "s", at))
        assertFalse(book.recordAuto(bank("美团支付"), "bank_app", "a", at + 1000))
        assertFalse(book.recordAuto(bank("甲商店"), "bank_sms", "b", at + 2300))
        assertEquals(1, book.load().entries.size)
    }

    @Test fun lateShopEvidenceSeparatesOtherShopButStillMergesSameSale() {
        screen(frame(""), at)
        screen(frame("甲商店", "DEMO0001"), at + 200)
        screen(frame("甲商店", "DEMO0001"), at + 400)
        assertEquals(1, drain().size)
        val first = JSONArray(prefs.getString("auto_receipts", "[]")).getJSONObject(0)
        assertEquals("甲商店", first.getString("merchant"))
        assertTrue(first.getString("reference").startsWith("order1:"))
        assertTrue(book.recordAuto(bank("乙商店"), "bank_sms_direct", "other", at + 800))
        assertFalse(book.recordAuto(bank("甲商店", sms = false), "bank_app", "same", at + 1200))
        assertEquals(2, book.load().entries.count { it.cents == 1800L })
    }

    @Test fun staleSupplementsCannotCreateEditOrResurrectRows() {
        val first = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(""), false))
        val better = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001"), false))
        val key = "s:retained"
        book.completeScreenEvidence(better, key, at)
        assertTrue(book.load().entries.isEmpty())
        assertTrue(book.recordAuto(first, "screen", key, at))
        val before = prefs.all.toMap()
        book.completeScreenEvidence(better, key, at + 1)
        book.completeScreenEvidence(better.copy(app = "支付宝"), key, at)
        book.completeScreenEvidence(better.copy(cents = 100L), key, at)
        book.completeScreenEvidence(better, "s:missing", at)
        assertEquals(before, prefs.all)
        val original = book.load()
        val updated = book.save(original, original.copy(entries = listOf(original.entries.single().copy(note = "手填"))))
        book.completeScreenEvidence(better, key, at)
        assertEquals(updated, book.load())
        assertEquals(before["auto_receipts"], prefs.getString("auto_receipts", null))
        book.save(updated, updated.copy(entries = emptyList()))
        book.completeScreenEvidence(better, key, at)
        assertTrue(book.load().entries.isEmpty())
        assertEquals(before["auto_receipts"], prefs.getString("auto_receipts", null))
    }

    @Test fun supplementsDoNotMutateOtherSourcesOrRewriteTheEntry() {
        val amount = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(""), false))
        val paid = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001"), false))
        assertTrue(book.recordAuto(amount, "notification", "s:not-screen", at))
        val before = prefs.all.toMap()
        book.completeScreenEvidence(paid, "s:not-screen", at)
        assertEquals(before, prefs.all)
        assertTrue(book.recordAuto(amount, "screen", "s:test", at + 160_000))
        val snapshot = prefs.getString("snapshot", null)
        book.completeScreenEvidence(paid, "s:test", at + 160_000)
        val evidence = prefs.getString("auto_receipts", null)
        assertEquals(snapshot, prefs.getString("snapshot", null))
        book.completeScreenEvidence(paid.copy(merchant = "乙商店"), "s:test", at + 160_000)
        assertEquals(evidence, prefs.getString("auto_receipts", null))
        assertEquals(snapshot, prefs.getString("snapshot", null))
    }

    @Test fun disabledOrExpiredSupplementsAreNotInsertedAsNewReceipts() {
        val paid = requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001"), false))
        val bare = paid.copy(reference = "", merchant = "")
        assertTrue(book.recordAuto(bare, "screen", "s:test", at))
        book.setAutoEnabled(false)
        val before = prefs.all.toMap()
        book.completeScreenEvidence(paid, "s:test", at)
        assertEquals(before, prefs.all)
        book.setAutoEnabled(true)
        prefs.edit().putString("auto_receipts", "[]").commit()
        book.completeScreenEvidence(paid, "s:test", at)
        assertEquals("[]", prefs.getString("auto_receipts", null))
        assertEquals(1, book.load().entries.size)
    }

    @Test fun fourChannelsWithDisplayAliasesStillMatchInAllTwentyFourOrders() {
        val readings = listOf(
            "notification" to notify("甲商店（分店）"),
            "bank_sms_direct" to bank("美团支付-甲商店（分店）", "FICTION0001"),
            "bank_app" to bank("", "FICTION0001", false),
            "screen" to requireNotNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001"), false))
        )
        var count = 0
        for (i in 0..3) for (j in 0..3) if (i != j) for (k in 0..3) if (k != i && k != j) {
            reset()
            for (idx in listOf(i, j, k, 6 - i - j - k)) {
                val (source, receipt) = readings[idx]
                book.recordAuto(receipt, source, "channel-$idx", at + 1000L * idx)
            }
            assertEquals(1800L, book.load().entries.single().cents)
            assertEquals(4, JSONArray(prefs.getString("auto_receipts", "[]")).length())
            count++
        }
        assertEquals(24, count)
    }

    @Test fun walletOrderCannotOverrideDifferentNamedShopsOrConflictWithTradeId() {
        val order = requireNotNull(AutoLedgerParser.parse(pkg, "", frame("甲商店（南店）", "DEMO0001"), false))
        val trade = requireNotNull(AutoLedgerParser.parse(pkg, "美团支付",
            "订单支付成功，实付18.00元，商户名称：甲商店（南店），交易单号：DEMO0002", true))
        assertTrue(order.reference.startsWith("order1:"))
        assertTrue(trade.reference.startsWith("trade1:"))
        assertTrue(book.recordAuto(order, "screen", "1", at))
        assertFalse(book.recordAuto(trade, "notification", "2", at + 1200))
        assertTrue(book.recordAuto(order.copy(merchant = "甲商店（北店）"), "screen", "3", at + 2000))
        assertEquals(2, book.load().entries.size)
    }

    @Test fun explicitReferenceBeatsAnUnlabelledCandidateButAConflictCannotOverridePaymentGate() {
        val labeled = bank("甲商店", "FICTION0001")
        assertTrue(book.recordAuto(bank(""), "bank_sms", "a", at))
        assertTrue(book.recordAuto(labeled, "bank_sms", "b", at + 200))
        assertFalse(book.recordAuto(bank("甲商店", "FICTION0001", false), "bank_app", "c", at + 1100))
        val records = JSONArray(prefs.getString("auto_receipts", "[]"))
        assertEquals(records.getJSONObject(1).getString("entryId"), records.getJSONObject(2).getString("entryId"))
        assertEquals(2, book.load().entries.size)
        assertNull(AutoLedgerParser.parse(pkg, "", frame(id = "DEMO0001").replace("订单支付成功", "待支付"), false))
        assertNull(AutoLedgerParser.parse("com.tencent.mm", "朋友", frame(id = "DEMO0001"), true))
        assertNull(BankLedgerParser.parse("com.icbc", "交易提醒", "交易失败，消费人民币18.00元，本行交易流水号：FICTION0001"))
        assertEquals("", bank("6222 9999 0000 8888").merchant)
    }

    @Test fun manualSaveNowWinsOverOutOfOrderReceiptsAndEditsKeepTheirSlot() {
        val now = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toOffsetDateTime()
            .withHour(12).withMinute(15).withSecond(45)
        val manual = LedgerEntry("one", now.toLocalDate(), LedgerKind.Expense, 100L, "学习", "现金")
        val first = book.save(LedgerData(), LedgerData().upsert(manual), now.minusSeconds(4))
        assertTrue(book.recordAuto(notify("甲商店"), "notification", "early", now.minusSeconds(15).toInstant().toEpochMilli()))
        val second = manual.copy(id = "two", kind = LedgerKind.Income)
        book.save(first, first.upsert(second), now)
        val stored = book.load()
        val rows = stored.entries.ledgerTimeline()
        assertEquals(listOf("two", "one"), rows.take(2).map { it.id })
        assertEquals(now.minusSeconds(15), rows.last().occurredAt)
        assertEquals(now, rows.first().occurredAt)
        assertEquals(now.toLocalDate().toString(), rows.last().dateLabel())
        val third = second.copy(id = "three")
        val tied = book.save(stored, stored.upsert(third), now)
        val edited = tied.entries.single { it.id == second.id }.copy(note = "更正")
        book.save(tied, tied.upsert(edited), now.plusHours(1))
        val after = book.load()
        assertEquals(listOf("three", "two", "one"), after.entries.ledgerTimeline().take(3).map { it.id })
        assertEquals(now, after.entries.single { it.id == second.id }.occurredAt)
        val backfill = manual.copy(id = "old", date = manual.date.minusDays(1))
        val back = book.save(after, after.upsert(backfill), now)
        assertEquals(backfill, back.entries.ledgerTimeline().last())
        book.save(back, back.upsert(edited.copy(date = manual.date.minusDays(2))), now)
        assertNull(book.load().entries.ledgerTimeline().last().occurredAt)
    }

    @Test fun legacyDatesKeepUnknownTimesAndReceiptEvidenceUntouched() {
        val now = OffsetDateTime.parse("2026-12-01T00:00:00+08:00")
        val legacy = JSONArray()
        for (name in listOf("first", "second")) legacy.put(JSONObject()
            .put("id", name).put("date", "2026-12-01").put("kind", "Income").put("cents", 101)
            .put("category", "收入").put("account", "总余额").put("target", "").put("note", "备注 23:59"))
        val raw = JSONObject().put("entries", legacy).put("plans", JSONArray()).toString()
        prefs.edit().putString("snapshot", raw).putString("auto_receipts", "[]").commit()
        val base = book.load()
        assertEquals(raw, prefs.getString("snapshot", null))
        val added = base.entries.first().copy(id = "new", note = "")
        val saved = book.save(base, base.upsert(added), now)
        assertEquals(listOf("new", "second", "first"), book.load().entries.ledgerTimeline().map { it.id })
        assertEquals(now, saved.entries.last().occurredAt)
        assertEquals(base.entries, saved.entries.take(2))
        assertEquals("[]", prefs.getString("auto_receipts", null))
    }
}
