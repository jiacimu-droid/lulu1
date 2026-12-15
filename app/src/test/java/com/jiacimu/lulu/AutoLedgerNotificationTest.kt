package com.jiacimu.lulu

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityNodeInfo
import com.jiacimu.lulu.system.LuluAccessibilityService
import com.jiacimu.lulu.system.collectLedgerText
import com.jiacimu.lulu.system.syntheticEvent
import com.jiacimu.lulu.system.syntheticWindow
import com.jiacimu.lulu.system.LuluNotificationListenerService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowNotificationListenerService
import org.robolectric.shadows.ShadowNotificationManager

/** Synthetic Android callbacks, actual listener -> parser -> FIFO -> persisted ledger. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AutoLedgerNotificationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val book get() = LedgerStore(context)
    private val service by lazy { Robolectric.buildService(LuluNotificationListenerService::class.java).create().get() }
    private val alipay = "com.eg.android.AlipayGphone"
    private val at = 1_796_234_392_000L

    @Before fun reset() {
        context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(AutoLedger.ScreenRead.Retry, AutoLedger.screen(context, alipay, "", at))
        book.setAutoEnabled(true)
    }

    @Suppress("DEPRECATION")
    private fun post(title: String, text: String, big: String = "", lines: List<String> = emptyList(),
                     pkg: String = alipay, id: Int = 1, posted: Long = at, event: Long = posted,
                     summary: Boolean = false, activeOnly: Boolean = false) {
        val n = Notification().apply {
            this.`when` = event
            if (summary) flags = flags or Notification.FLAG_GROUP_SUMMARY
            extras.putCharSequence(Notification.EXTRA_TITLE, title)
            extras.putCharSequence(Notification.EXTRA_TEXT, text)
            extras.putCharSequence(Notification.EXTRA_BIG_TEXT, big)
            if (lines.isNotEmpty()) extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, lines.toTypedArray())
        }
        val item = StatusBarNotification(pkg, pkg, id, null, 12345, 0, 0, n, Process.myUserHandle(), posted)
        if (activeOnly) Shadow.extract<ShadowNotificationListenerService>(service).addActiveNotification(item)
        else service.onNotificationPosted(item)
    }

    private fun drain(): List<LedgerEntry> {
        // A distinct sentinel drains the real queue without a timing assumption.
        assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, "支付成功\n￥43.21", at + 900_000))
        runBlocking { withTimeout(5000) {
            LedgerStore.revision.first { book.load().entries.any { it.cents == 4321L } }
        } }
        return book.load().entries.filterNot { it.cents == 4321L }
    }

    @Test fun bankReversalsNeverBecomePurchasesIncomeOrGeneralEvents() {
        val before = LuluNotificationListenerService.notifications.value
        val bank = "com.icbc"
        book.setAutoEnabled(false)
        post("交易提醒", "尾号1234消费撤销人民币6.00元", pkg = bank, id = 4)
        post("交易提醒", "尾号1234消费人民币4.00元", big = "已冲正", pkg = bank, id = 8)
        book.setAutoEnabled(true)
        post("交易提醒", "尾号1234消费撤销人民币4.00元", big = "点击查看", pkg = bank, id = 9, summary = true)
        post("交易提醒", "尾号1234消费撤销人民币9.99元", pkg = bank)
        post("交易提醒", "尾号1234消费人民币27.40元，已冲正，本笔已撤销", pkg = bank, id = 2)
        post("交易提醒", "尾号1234消费人民币3.00元", big = "已冲正", pkg = bank, id = 3)
        post("95588", "【工商银行】尾号1234卡消费人民币5.00元，交易已撤销", pkg = "com.android.mms")
        post("交易提醒", "尾号1234消费退款到账人民币27.40元", pkg = bank, id = 5)
        post("交易提醒", "尾号1234消费人民币8.00元，如需撤销请联系商户", pkg = bank, id = 6)
        assertEquals(listOf(LedgerKind.Income to 2740L, LedgerKind.Expense to 800L),
            drain().map { it.kind to it.cents })
        assertTrue("No private receipt in general events", before == LuluNotificationListenerService.notifications.value)
        post("服务提醒", "了解消费冲正", big = "已冲正", pkg = bank, id = 10, summary = true)
        assertEquals("了解消费冲正", LuluNotificationListenerService.notifications.value.first().text)
        post("服务提醒", "已撤销预约", pkg = bank, id = 7)
        assertEquals("已撤销预约", LuluNotificationListenerService.notifications.value.first().text)
        post("普通联系人", "【工商银行】尾号1234消费撤销人民币8.00元", pkg = "com.android.mms")
        assertEquals("普通联系人", LuluNotificationListenerService.notifications.value.first().title)
    }

    @Test fun settledWalletKindsDistinguishEqualCreditsInBothOrders() {
        val facts = listOf(
            Triple("退款/退回", "退款到账0.01元", "退款成功\n退款金额：￥0.01"),
            Triple("转账收入", "转账收款到账0.01元", "转账\n已收款\n￥0.01\n已存入余额"),
            Triple("收到红包", "红包到账0.01元", "红包详情\n0.01元\n已存入余额"),
        )
        for ((noticeType, notice, _) in facts) for ((pageType, _, page) in facts) for (first in listOf(true, false)) {
            reset()
            if (first) post("支付宝", notice)
            assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, page, at + 1_000))
            if (!first) post("支付宝", notice, posted = at + 2_000)
            val entries = drain()
            assertEquals("$noticeType $pageType noticeFirst=$first",
                listOf(noticeType, pageType).distinct().sorted(), entries.map { it.category }.sorted())
            assertTrue(entries.all { it.kind == LedgerKind.Income && it.cents == 1L })
        }
    }

    @Test fun aReceiptCanGainItsOwnTypeWithoutGuessingFromMerchantOrReclassifyingTheEntry() {
        for (late in listOf(true, false)) {
            reset()
            if (late) {
                post("支付宝", "收款到账0.01元")
                post("支付宝", "退款到账0.01元", posted = at + 200, event = at)
            } else post("支付宝", "退款到账0.01元", big = "收款到账0.01元")
            AutoLedger.screen(context, alipay, "转账\n已收款\n￥0.01\n已存入余额", at + 1_000)
            val entries = drain()
            assertEquals(2, entries.size)
            assertEquals(if (late) "其他收入" else "退款/退回", entries.first().category)
            assertEquals("转账收入", entries.last().category)
        }
        reset()
        post("支付宝", "退款到账0.01元", big = "红包到账0.01元") // conflicting views
        post("支付宝", "支付成功￥2.12", id = 2)
        AutoLedger.screen(context, alipay, "支付成功\n￥2.12\n商户：蜜雪冰城", at + 100)
        assertEquals(listOf(212L), drain().map { it.cents })
    }

    @Test fun aReusedPostKeyDoesNotHideAnotherVerifiedTransactionEvenWhenEventTimeChangesOrIsZero() {
        for (zero in listOf(false, true)) {
            reset()
            for (n in listOf(1, 2, 1, 2, 3, 3)) {
                val amount = if (n == 3) "0.02" else "0.01"
                post("支付宝", "支付成功￥$amount，支付宝交易号：DEMO000$n", event = if (zero) 0 else at - 1_000L * n)
            }
            post("支付宝", "支付成功￥0.01", event = 0)
            assertEquals(listOf(1L, 1L, 2L), drain().map { it.cents })
            assertFalse("DEMO000" in context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE).all.toString())
        }
        reset()
        for (n in listOf(1, 2)) post("支付宝", "支付成功￥0.01，订单号：DEMO000$n", event = at - n)
        assertEquals(listOf(1L), drain().map { it.cents }) // order numbers are not transaction identities
    }

    @Test fun aSharedTransactionIdOutweighsDifferentWalletWordingButNotJustTheSameAmount() {
        for (sameTrade in listOf(false, true)) {
            reset()
            val ref = if (sameTrade) "支付宝交易号：DEMO0001" else ""
            post("支付宝", "转账成功，已扣款0.01元，$ref")
            assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay,
                "红包发送成功\n￥0.01\n$ref", at + 1_000))
            assertEquals(if (sameTrade) 1 else 2, drain().size)
        }
    }

    @Test fun aNewIdentifiedPurchaseCanReuseAPostWithoutRewritingTheEditedOrDeletedOne() {
        for (delete in listOf(true, false)) {
            reset()
            fun trade(n: Int) = post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO000$n", event = 0)
            trade(1)
            runBlocking { withTimeout(5_000) { LedgerStore.revision.first { book.load().entries.size == 1 } } }
            val prior = book.load()
            val edited = prior.entries.single().copy(cents = 13L, category = "手选", note = "我的备注")
            val retained = if (delete) emptyList() else listOf(edited)
            book.save(prior, prior.copy(entries = retained))
            trade(2); trade(1); trade(2)
            val entries = drain()
            assertEquals(retained, entries.filter { it.id == edited.id })
            assertEquals(listOf(1L), entries.filterNot { it.id == edited.id }.map { it.cents })
        }
    }

    @Test fun expandedSummaryDoesNotMaskCompactReceipt() {
        post("支付宝", "已成功付款0.01元", big = "点击查看详情")
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun summaryTextDoesNotHideCurrentReceiptLine() {
        post("支付宝", "你有一条新通知", lines = listOf("付款成功￥0.01"))
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun explicitAlipaySuccessTitleCarriesTheDirection() {
        post("支付宝支付成功", "付款金额：0.01元")
        assertEquals(listOf(LedgerKind.Expense to 1L), drain().map { it.kind to it.cents })
    }

    @Test fun directedPaymentAndNewTitleAreNotLooseSubstringMatches() {
        post("支付宝交易提醒", "您已向甲商店付款0.01元")
        post("朋友", "支付成功0.10元", id = 2)
        post("支付宝好友", "支付成功0.12元", id = 3)
        post("朋友", "付款成功￥0.25", pkg = "com.tencent.mm", id = 4)
        post("支付成功", "支付成功￥0.26", pkg = "other.app", id = 5)
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun pendingFailedPromotedAndConflictingViewsAreNotEvidence() {
        post("支付宝支付成功", "支付失败0.20元", id = 1)
        post("支付宝", "支付成功后可领取5元红包", id = 2)
        post("支付宝", "支付成功0.30元", big = "支付成功0.40元", id = 3)
        post("支付宝付款成功", "待支付0.50元", id = 4)
        post("支付宝", "支付成功￥0.60", big = "支付失败", id = 5)
        post("支付宝支付成功", "账户余额100.00元", id = 6)
        post("支付宝", "付款成功，优惠金额3.00元", id = 7)
        post("支付宝支付成功", "退款中0.80元", id = 8)
        post("支付宝交易提醒", "请向甲商店支付0.90元", id = 9)
        post("支付宝", "支付成功￥1.00", summary = true, id = 10)
        post("支付宝", "支付成功", lines = listOf("付款成功￥1.10", "1.20元"), id = 11)
        assertEquals(emptyList<Long>(), drain().map { it.cents })
    }

    @Test fun updatedNotificationAndIndependentSamePriceSaleStayDistinct() {
        post("支付宝", "支付成功￥0.01")
        post("支付宝", "支付成功￥0.01", posted = at + 300, event = at)
        post("支付宝", "支付成功￥0.01", posted = at + 1_000)
        assertEquals(listOf(1L, 1L), drain().map { it.cents })
    }

    @Test fun equivalentCompactPriceDoesNotVetoAnExpandedReceipt() {
        post("支付宝", "￥0.01", big = "支付成功￥0.01，商户：甲店")
        post("支付宝·付款成功通知", "实付金额：0.02元，已优惠1.00元，账户余额99.00元", id = 2)
        assertEquals(listOf(1L, 2L), drain().map { it.cents })
    }

    @Test fun viewOrderCannotHideConflictingShopsOrReferences() {
        post("支付宝", "支付成功￥0.01，商户：甲店", big = "支付成功￥0.01",
            lines = listOf("支付成功￥0.01，商户：乙店"))
        post("支付宝", "付款成功0.02元，支付宝交易号：DEMO0001", big = "付款成功0.02元",
            lines = listOf("付款成功0.02元，支付宝交易号：DEMO0002"), id = 2)
        post("支付宝", "支付成功0.03元", big = "退款到账0.03元", id = 3)
        post("支付宝", "交易成功", big = "支付成功0.04元", lines = listOf("支付成功0.05元"), id = 4)
        assertTrue(drain().isEmpty())
    }

    @Test fun noInventedExpenseFromRewardOriginalPriceOrBalance() {
        post("支付宝支付成功", "您获得10.00元红包")
        post("支付宝支付成功", "仅需0.30元就能购买", id = 2)
        post("支付宝", "支付成功，订单金额20.00元，已优惠2.00元", id = 3)
        post("支付宝", "支付成功，点击查看更多优惠10.00元", id = 4)
        post("支付宝支付成功", "您的账户余额为100.00元", id = 5)
        post("支付宝", "您已向测试店付款0.01元，支付密码1234", id = 6)
        post("支付宝", "支付成功0.07元", big = "交易取消", id = 7)
        assertTrue(drain().isEmpty())
    }

    @Test fun multipleInboxItemsRequireCurrentIndependentProof() {
        post("支付宝", "3 条新消息", lines = listOf("支付成功￥2.00", "支付成功￥0.01"))
        post("支付宝", "支付成功￥8.00", lines = listOf("支付成功￥8.00", "查看其他通知"), id = 2)
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun sameNotificationIdentityCannotOverrideDistinctOrdersOrCards() {
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001")
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0002", posted = at + 300, event = at)
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001", id = 2, posted = at + 600)
        post("支付宝", "支付成功￥0.02，银行卡(1234)", id = 3, posted = at + 900, event = at)
        post("支付宝", "支付成功￥0.02，银行卡(5678)", id = 3, posted = at + 1_000, event = at)
        assertEquals(listOf(1L, 1L, 2L, 2L), drain().map { it.cents })
        val data = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE).all.toString()
        assertFalse("DEMO000" in data)
        assertFalse("支付成功￥" in data)
    }

    @Test fun alipayScreenNoticeAndLinkedBankChargeUseOneEntry() {
        assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay,
            "支付成功\n￥0.01\n商户：甲店\n支付方式：银行卡(1234)", at))
        post("支付宝支付成功", "付款金额：0.01元，商户：甲店", big = "点击详情", posted = at + 500)
        post("账户通知", "尾号1234卡支付宝快捷支付消费人民币0.01元，余额200元", pkg = "com.icbc", posted = at + 1_000)
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun oneWechatPaymentWithBankAndAppEvidenceIsOneEntry() {
        post("微信支付", "微信支付凭证\n付款金额：￥0.01\n支付方式：银行卡(1234)", pkg = "com.tencent.mm")
        post("账户通知", "尾号1234卡财付通快捷支付人民币0.01元，余额999.99元", pkg = "com.icbc", posted = at + 1_000)
        assertEquals(listOf(1L), drain().map { it.cents })
    }

    @Test fun commaSeparatedLabelAndDirectedReceiptNeedASettledPrice() {
        post("支付宝付款成功提醒", "付款金额：0.01，商户名称：甲店")
        post("支付宝", "付款成功，向甲店付款0.02元", id = 2)
        post("支付宝消费成功", "实付金额：0.03元", id = 3)
        post("支付宝消费提醒", "实付金额：0.04元", id = 4)
        post("支付宝", "支付成功，支付金额：0.05，付款金额：0.06", id = 5)
        post("支付宝", "支付成功，账户余额：0.07元", id = 6)
        assertEquals(listOf(1L, 2L, 3L), drain().map { it.cents })
    }

    @Test fun matchingDelayedIdCountsOnePaymentAndKeepsBothDeliveryLinksAfterReload() {
        val bare = "支付成功￥0.01"
        val full = "$bare，支付宝交易号：DEMO0001"
        for (bareFirst in listOf(false, true)) {
            reset()
            fun provisional() = post("支付宝", bare, id = 2, posted = at + 2_000)
            if (bareFirst) provisional()
            post("支付宝", full, id = 1, posted = at + 1_000)
            if (!bareFirst) provisional()
            runBlocking { withTimeout(5000) {
                LedgerStore.revision.first { book.load().entries.size == 2 }
            } }
            val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
            fun evidence() = org.json.JSONArray(prefs.getString("auto_receipts", "[]"))
            val first = if (bareFirst) 1 else 0
            val provisionalIndex = 1 - first
            val previous = evidence().getJSONObject(provisionalIndex)
            val canonical = book.load().entries[first]
            post("支付宝", full, id = 2, posted = at + 2_050, event = at + 2_000)
            for (i in 3..5) post("支付宝", full, id = i,
                posted = at + 300_000L + 30_000L * i, event = at + 1_000L * i)
            assertEquals(listOf(canonical), drain())
            // A second late delivery can arrive after the first redirect.
            val again = requireNotNull(AutoLedgerParser.parse(alipay, "支付宝", full, true))
            assertTrue(book.recordAuto(again.copy(reference = ""), "notification", "compact", at + 400_000, "late"))
            assertFalse(book.recordAuto(again, "notification", "expanded", at + 400_100, "late"))
            assertEquals(listOf(canonical), book.load().entries.filter { it.cents == 1L })
            val link = evidence().getJSONObject(provisionalIndex)
            for (key in listOf("key", "noticeId", "at")) assertEquals(previous.get(key), link.get(key))
            assertEquals(previous.getString("entryId"), link.getString("priorEntryId"))
            assertEquals(canonical.id, link.getString("entryId"))
            assertEquals(evidence().getJSONObject(first).getString("reference"), link.getString("reference"))
            val richer = requireNotNull(AutoLedgerParser.parse(alipay, "支付宝", "$full，银行卡(1234)", true))
            val notice = link.getString("noticeId")
            assertFalse(LedgerStore(context).recordAuto(richer, "notification", "again", at + 401_000, notice))
            assertEquals("1234", evidence().getJSONObject(provisionalIndex).getString("cardLast4"))
            assertFalse(prefs.all.toString().contains("DEMO0001"))
            val before = book.load()
            val kept = book.save(before, before.copy(entries = before.entries - canonical))
            assertFalse(book.recordAuto(richer, "notification", "old", at + 402_000, notice))
            assertFalse(book.recordAuto(richer, "notification", "new", at + 403_000, "another"))
            assertEquals(kept, LedgerStore(context).load())
        }
    }

    @Test fun aDifferentTransactionOrForeignExpansionDoesNotAbsorbTheSecondPayment() {
        val bare = "支付成功￥0.01"
        for (tail in listOf("支付宝交易号：DEMO0002", "美元，支付宝交易号：DEMO0001")) {
            reset()
            post("支付宝", "$bare，支付宝交易号：DEMO0001", id = 1)
            post("支付宝", bare, id = 2, posted = at + 100)
            post("支付宝", "$bare，$tail", id = 2, posted = at + 200, event = at + 100)
            assertEquals(listOf(1L, 1L), drain().map { it.cents })
        }
    }

    @Test fun richerUpdateDoesNotMaskAnotherOrderWithReusedNotificationId() {
        post("支付宝", "支付成功￥0.01")
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001", posted = at + 100, event = at)
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0002", posted = at + 200, event = at)
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001", id = 2, posted = at + 300)
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0002", id = 3, posted = at + 400)
        assertEquals(listOf(1L, 1L), drain().map { it.cents })
    }

    private fun bank(card: String, posted: Long = at + 1_000) =
        post("账户通知", "尾号${card}卡支付宝快捷支付消费人民币0.01元，余额200元", pkg = "com.icbc", posted = posted)

    @Test fun lateCardOrWalletEvidenceSurvivesRepostInEitherOrder() {
        for (bankFirst in listOf(false, true)) for ((method, count) in listOf(
            "银行卡(1234)" to 2, "余额支付" to 2, "银行卡(5678)" to 1
        )) {
            reset()
            if (bankFirst) bank("5678", at - 1_000)
            post("支付宝", "支付成功￥0.01")
            post("支付宝", "支付成功￥0.01，$method", posted = at + 100, event = at)
            post("支付宝", "支付成功￥0.01，$method", posted = at + 200, event = at)
            if (!bankFirst) bank("5678")
            val entries = drain()
            assertEquals("bankFirst=$bankFirst method=$method", List(count) { 1L }, entries.map { it.cents })
            assertEquals(1, entries.count { "尾号5678" in it.note })
        }
    }

    @Test fun sameNoticeCannotHideNewCardOrDropEvidenceFromAnIndependentCompactReceipt() {
        post("支付宝", "支付成功￥0.01")
        post("支付宝", "支付成功￥0.01，银行卡(1234)", big = "支付成功￥0.01", posted = at + 100, event = at)
        post("支付宝", "支付成功￥0.01，银行卡(5678)", posted = at + 200, event = at)
        post("支付宝", "支付成功￥0.01，银行卡(1234)", posted = at + 300, event = at)
        bank("5678")
        assertEquals(listOf(1L, 1L), drain().map { it.cents })
    }

    @Test fun unchangedPostTimeCanCompleteTheSameNoticeButNotInventAnExtraSale() {
        post("支付宝", "支付成功￥0.01")
        post("支付宝", "支付成功￥0.01，银行卡(1234)")
        post("支付宝", "支付成功￥0.01，银行卡(1234)")
        bank("5678")
        assertEquals(listOf(1L, 1L), drain().map { it.cents })
    }

    @Test fun samePostTimeCannotOverrideDistinctVerifiedTransactionsOrSplitAmbiguousReplays() {
        for (id in listOf("DEMO0001", "DEMO0002", "DEMO0001", "DEMO0002")) {
            post("支付宝", "支付成功￥0.01，支付宝交易号：$id")
        }
        post("支付宝", "支付成功￥0.01")
        post("支付宝", "支付成功￥0.01，商户：甲店")
        assertEquals(listOf(1L, 1L), drain().map { it.cents })
    }

    @Test fun retainedScreenQueuesPaymentOnlyAndCardOnlyChangesOnce() {
        for (method in listOf("银行卡(1234)", "余额支付", "银行卡(5678)")) {
            reset()
            val first = "支付成功\n￥0.01" + if ("银行卡" in method) "\n支付方式：银行卡" else ""
            AutoLedger.screen(context, alipay, first, at)
            repeat(2) { AutoLedger.screen(context, alipay, "支付成功\n￥0.01\n支付方式：$method", at + 100 + it) }
            bank("5678")
            assertEquals(method, if ("5678" in method) 1 else 2, drain().size)
        }
    }

    @Test fun genericNoticeCannotSwallowReferenceConflictingWithItsLinkedScreen() {
        for (screenFirst in listOf(true, false)) for (id in listOf("DEMO0001", "DEMO0002")) {
            reset()
            fun screen() = AutoLedger.screen(context, alipay, "支付成功\n￥0.01\n支付宝交易号：DEMO0001", at)
            if (screenFirst) screen()
            post("支付宝", "支付成功￥0.01")
            if (!screenFirst) screen()
            repeat(2) { post("支付宝", "支付成功￥0.01，支付宝交易号：$id", posted = at + 200 + it, event = at) }
            val entries = drain()
            assertEquals("screenFirst=$screenFirst id=$id", if (id == "DEMO0001") 1 else 2, entries.size)
            assertFalse(context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE).all.toString().contains("DEMO000"))
        }
    }

    @Test fun lateCardDoesNotChangeUserEditsOrRecreateDeletedEntries() {
        for (delete in listOf(true, false)) {
            reset()
            post("支付宝", "支付成功￥0.01")
            runBlocking { withTimeout(5000) { LedgerStore.revision.first { book.load().entries.size == 1 } } }
            val old = book.load()
            val kept = if (delete) emptyList() else listOf(old.entries.single().copy(note = "手动修改", account = "零钱"))
            book.save(old, old.copy(entries = kept))
            post("支付宝", "支付成功￥0.01，银行卡(1234)", posted = at + 100, event = at)
            bank("1234")
            assertEquals(kept, drain())
        }
    }

    @Test fun linkedNoticeCannotHideADifferentTransactionWhenScreenGainsAReference() {
        for (noticeFirst in listOf(true, false)) for (id in listOf("DEMO0001", "DEMO0002")) {
            reset()
            fun notice() = post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001")
            if (noticeFirst) notice()
            AutoLedger.screen(context, alipay, "支付成功\n￥0.01", at)
            if (!noticeFirst) notice()
            repeat(2) { AutoLedger.screen(context, alipay, "支付成功\n￥0.01\n支付宝交易号：$id", at + 100 + it) }
            assertEquals("noticeFirst=$noticeFirst id=$id", if (id == "DEMO0001") 1 else 2, drain().size)
        }
    }

    @Test fun conflictingLateScreenDoesNotResurrectDeletedOrEditedLinkedRows() {
        for (delete in listOf(true, false)) {
            reset()
            post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001")
            AutoLedger.screen(context, alipay, "支付成功\n￥0.01", at)
            val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
            runBlocking { withTimeout(5000) {
                LedgerStore.revision.first { org.json.JSONArray(prefs.getString("auto_receipts", "[]")).length() == 2 }
            } }
            val old = book.load()
            val kept = if (delete) emptyList() else listOf(old.entries.single().copy(account = "现金"))
            book.save(old, old.copy(entries = kept))
            AutoLedger.screen(context, alipay, "支付成功\n￥0.01\n支付宝交易号：DEMO0002", at + 100)
            assertEquals(kept, drain())
        }
    }

    @Test fun lateAlipayReferenceCannotReviveDeletedExpense() {
        post("支付宝", "支付成功￥0.01")
        runBlocking { withTimeout(5000) { LedgerStore.revision.first { book.load().entries.size == 1 } } }
        val old = book.load()
        book.save(old, old.copy(entries = emptyList()))
        post("支付宝", "支付成功￥0.01，支付宝交易号：DEMO0001", posted = at + 100, event = at)
        assertTrue(drain().isEmpty())
    }

    @Test fun refundAndPurchaseStaySeparateAndNothingRunsWhenDisabled() {
        book.setAutoEnabled(false)
        post("支付宝", "支付成功￥1.00", id = 1)
        book.setAutoEnabled(true)
        post("支付宝", "支付成功￥0.01", id = 2)
        post("支付宝", "退款到账0.01元", id = 3)
        assertEquals(listOf(LedgerKind.Expense to 1L, LedgerKind.Income to 1L),
            drain().map { it.kind to it.cents })
    }

    @Test fun walletStatementBindsItsOwnAmountAcrossNotificationViews() {
        val statement = "你有一笔27.40元的支出，点击领2.5元话费券。"
        post("交易提醒", statement)
        post("支付宝交易提醒", "一条新通知", big = statement, id = 2)
        post("交易提醒", "2 条新消息", lines = listOf("付款成功￥8.20", statement), id = 3)
        post("交易提醒", "你有一笔27.40元的支出", big = "点击领取9元优惠券", id = 4)
        assertEquals(List(4) { LedgerKind.Expense to 2740L }, drain().map { it.kind to it.cents })
        val stored = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE).all.toString()
        assertFalse(stored.contains("你有一笔") || stored.contains("话费券") || stored.contains("点击领取"))
    }

    @Test fun statementMustBeFinalUnambiguousAndFromATrustedService() {
        val statement = "您有一笔37.60元的支出"
        post("交易提醒", "点击领2.5元话费券")
        post("支付宝好友", statement, id = 2)
        post("交易提醒", statement, pkg = "other.app", id = 3)
        post("交易提醒", "预计明天$statement", id = 4)
        post("交易提醒", "$statement，交易取消", id = 5)
        post("交易提醒", "$statement，另有9.90元", id = 6)
        post("交易提醒", "$statement，退款到账37.60元", id = 7)
        post("交易提醒", "$statement，待确认", id = 8)
        post("交易提醒", "$statement，余额充值", id = 9)
        post("交易提醒", "$statement，您有一笔37.60元的收入", id = 10)
        post("交易提醒", statement, id = 11, summary = true)
        post("交易提醒", statement, id = 12, big = "您有一笔38.60元的支出")
        assertTrue(AutoLedger.lastStatus.value.contains("各栏凭证不一致"))
        post("交易提醒", "$statement，另有9.90元", id = 13)
        assertTrue(AutoLedger.lastStatus.value.contains("唯一交易金额"))
        assertFalse(AutoLedger.lastStatus.value.contains("37.60"))
        assertTrue(drain().isEmpty())
    }

    @Test fun lateStatementScreenAndBankFormOneReceiptButNotTheNextPurchase() {
        for (screenFirst in listOf(false, true)) {
            reset()
            fun screen() = AutoLedger.screen(context, alipay, "支付成功\n￥27.40\n点击领2元话费券\n银行卡(1234)", at)
            if (screenFirst) assertEquals(AutoLedger.ScreenRead.Receipt, screen())
            post("交易提醒", "你有一条新通知")
            val body = "你有一笔27.40元的支出，点击领2元话费券。"
            post("交易提醒", body, posted = at + 200, event = at)
            post("交易提醒", body, big = "你有一笔27.40元的支出，商户：示例商店", posted = at + 400, event = at)
            if (!screenFirst) assertEquals(AutoLedger.ScreenRead.Receipt, screen())
            post("银行通知", "尾号1234卡支付宝快捷支付支出27.40元，余额88.00元", pkg = "com.icbc", posted = at + 800)
            post("交易提醒", body, posted = at + 1_300)
            assertEquals(listOf(2740L, 2740L), drain().map { it.cents })
        }
    }

    @Test fun ownedVisibleReceiptNodesOnlyAndNoEditableAmount() {
        fun node(label: String) = AccessibilityNodeInfo().apply {
            packageName = alipay
            isVisibleToUser = true
            text = label
        }
        val root = node("支付成功")
        val tree = Shadow.extract<ShadowAccessibilityNodeInfo>(root)
        tree.addChild(node("￥89.00").apply { isEditable = true })
        tree.addChild(node("￥78.00").apply { isPassword = true })
        tree.addChild(node("￥67.00").apply { packageName = "other.app" })
        tree.addChild(node("￥56.00").apply { isVisibleToUser = false })
        assertEquals("支付成功", root.collectLedgerText(alipay))
        assertEquals(AutoLedger.ScreenRead.Incomplete, AutoLedger.screen(context, alipay, root.collectLedgerText(alipay), at))
        tree.addChild(node("付款金额"))
        tree.addChild(node("￥27.40"))
        tree.addChild(node("点击领1元优惠券"))
        assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, root.collectLedgerText(alipay), at + 750))
        post("交易提醒", "你有一笔27.40元的支出", posted = at + 1_000)
        assertEquals(listOf(2740L), drain().map { it.cents })
    }

    // Hold the actual persistence boundary until the consent transition is
    // complete. No sleeps and no assumption about how quickly IO is scheduled.
    private val ledgerLock get() = LedgerStore::class.java.getDeclaredField("lock")
        .apply { isAccessible = true }.get(null)!!

    private fun awaitAmount(cents: Long) = runBlocking { withTimeout(5000) {
        LedgerStore.revision.first { book.load().entries.any { it.cents == cents } }
    } }

    @Test fun queuedReceiptsBelongToOneOptInEvenIfTheClockRepeats() {
        val activated = at - 1_000
        for (reopenAt in listOf(null, activated, at + 4)) {
            reset()
            book.setAutoEnabled(false)
            book.setAutoEnabled(true, activated)
            val start = book.recoveryStart(at)!!
            val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
            synchronized(ledgerLock) {
                post("支付宝", "支付成功￥1.00")
                AutoLedger.notification(context, alipay, "支付宝", "支付成功￥2.00", "recovered", at,
                    eventAt = at, recoveryStart = start)
                assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, "支付成功\n￥3.00", at))
                AutoLedger.sms(context, "95588", "【工商银行】尾号1234消费人民币4.00元", at) { finished.complete(Unit) }
                if (reopenAt != null) {
                    book.setAutoEnabled(false, at + 1)
                    post("支付宝", "支付成功￥6.00", id = 6, posted = at + 2)
                    book.setAutoEnabled(true, reopenAt)
                }
                book.setAutoEnabled(true, at + 5) // same value, not another opt-in
            }
            runBlocking { withTimeout(5000) { finished.await() } }
            repeat(2) { post("支付宝", "支付成功￥5.00", id = 5, posted = at + 6) }
            val expected = if (reopenAt == null) listOf(100L, 200L, 300L, 400L, 500L) else listOf(500L)
            assertEquals(expected, drain().map { it.cents }.sorted())
        }
    }

    @Test fun oldAcknowledgementDoesNotHideTheFirstIdenticalFrameAfterReopening() {
        val page = "支付成功\n￥3.00"
        synchronized(ledgerLock) {
            assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, page, at))
            book.setAutoEnabled(false)
            book.setAutoEnabled(true)
        }
        post("支付宝", "支付成功￥5.00", id = 5, posted = at + 10_000)
        awaitAmount(500)
        assertFalse(AutoLedger.repeatScreen(true, at + 11_000))
        repeat(2) {
            assertEquals(AutoLedger.ScreenRead.Receipt, AutoLedger.screen(context, alipay, page, at + 11_000 + it))
        }
        assertTrue(AutoLedger.repeatScreen(true, at + 11_003))
        val entries = drain()
        assertEquals(listOf(500L, 300L), entries.map { it.cents })
        assertEquals(at + 11_000, entries.last().occurredAt!!.toInstant().toEpochMilli())
    }

    @Test fun staleSupplementCannotChangePersistedEvidence() {
        val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
        for (reopen in listOf(false, true)) {
            reset()
            val page = "支付成功\n￥1.00"
            AutoLedger.screen(context, alipay, page, at)
            awaitAmount(100)
            val original = book.load().entries.single()
            synchronized(ledgerLock) {
                AutoLedger.screen(context, alipay, page + "\n支付方式：银行卡(1234)", at + 1)
                if (reopen) book.setAutoEnabled(false)
                book.setAutoEnabled(true)
            }
            assertEquals(listOf(original), drain())
            val row = org.json.JSONArray(prefs.getString("auto_receipts", null)).getJSONObject(0)
            assertEquals(if (reopen) "" else "1234", row.optString("cardLast4"))
        }
    }

    @Test fun recoveryStartedInThePreviousOptInDoesNotReacquireItOnResume() {
        val now = System.currentTimeMillis()
        val start = now - 10_000
        book.setAutoEnabled(false)
        book.setAutoEnabled(true, start)
        post("支付宝", "支付成功￥1.00", posted = now - 5_000, activeOnly = true)
        synchronized(ledgerLock) {
            service.onListenerConnected()
            book.setAutoEnabled(false)
            book.setAutoEnabled(true, start)
        }
        val job = service.javaClass.getDeclaredField("recovery").apply { isAccessible = true }
            .get(service) as kotlinx.coroutines.Job
        runBlocking { withTimeout(5000) { job.join() } }
        assertTrue(drain().isEmpty())
    }

    @Test fun legacyOptInCanStartItsRecoveryWindowWithoutDroppingLiveEvents() {
        val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
        prefs.edit().remove("auto_enabled_since").commit()
        synchronized(ledgerLock) {
            post("支付宝", "支付成功￥1.00，支付宝交易号：DEMO0001")
            assertNull(book.recoveryStart(at))
        }
        awaitAmount(100)
        book.setAutoEnabled(false)
        book.setAutoEnabled(false)
        assertEquals(AutoLedger.ScreenRead.Retry, AutoLedger.screen(context, alipay, "支付成功\n￥2.00", at + 1))
        post("支付宝", "支付成功￥3.00", id = 3)
        book.setAutoEnabled(true, at + 2)
        AutoLedger.screen(context, alipay, "支付成功\n￥1.00\n支付宝交易号：DEMO0001", at + 3)
        assertEquals(listOf(100L), drain().map { it.cents })
        assertEquals(at + 2, LedgerStore(context).recoveryStart(at + 10))
    }

    @Test fun deferredOldWindowSampleCannotRunInOrConsumeAnotherOptIn() {
        val controller = Robolectric.buildService(LuluAccessibilityService::class.java)
        val access = controller.create().get()
        val owner = access.javaClass.getDeclaredField("instance").apply { isAccessible = true }
        val sample = access.javaClass.getDeclaredField("ledgerSample").apply { isAccessible = true }
        assertNull(owner.get(null))
        owner.set(null, access)
        try {
            val window = syntheticWindow(6, 0)
            shadowOf(access).setWindows(listOf(window))
            fun show(body: String) {
                val node = AccessibilityNodeInfo().apply {
                    packageName = alipay
                    isVisibleToUser = true
                    text = body
                }
                shadowOf(node).setAccessibilityWindowInfo(window)
                shadowOf(window).setRoot(node)
                shadowOf(access).setRootInActiveWindow(node)
            }
            show("支付处理中")
            access.onAccessibilityEvent(syntheticEvent(6, 0, alipay))
            val old = sample.get(access) as Runnable
            book.setAutoEnabled(false)
            book.setAutoEnabled(true)
            show("支付成功\n￥6.00")
            old.run()
            post("支付宝", "支付成功￥5.00", id = 5)
            awaitAmount(500)
            assertEquals(listOf(500L), book.load().entries.map { it.cents })
            show("支付处理中")
            access.onAccessibilityEvent(syntheticEvent(6, 0, alipay))
            val current = sample.get(access) as Runnable
            show("支付成功\n￥8.00")
            old.run()
            show("支付成功\n￥7.00")
            current.run()
            assertEquals(listOf(500L, 700L), drain().map { it.cents })
        } finally {
            owner.set(null, null)
            controller.destroy()
        }
    }


    @Test fun reconnectReplaysOnlyRecentActiveReceiptsInCurrentOptInWithoutGeneralFeed() {
        val now = System.currentTimeMillis()
        book.setAutoEnabled(false)
        book.setAutoEnabled(true, now - 30_000)
        val before = LuluNotificationListenerService.notifications.value
        fun active(id: Int, price: String, time: Long, event: Long = time,
                   pkg: String = alipay, summary: Boolean = false) =
            post("交易提醒", "你有一笔${price}元的支出", id = id, posted = time, event = event,
                pkg = pkg, summary = summary, activeOnly = true)
        active(1, "7.00", now - 60_000) // before opt-in
        active(2, "6.00", now - 28_000, event = 0L)
        active(3, "5.00", now - 26_000, event = now - 180_000)
        active(4, "4.00", now - 24_000, pkg = "other.app")
        active(5, "3.00", now - 22_000, summary = true)
        active(6, "2.00", now - 20_000)
        active(7, "1.00", now - 18_000)
        service.onListenerConnected()
        fun awaitReceipt(cents: Long) = runBlocking { withTimeout(5000) {
            LedgerStore.revision.first { book.load().entries.any { it.cents == cents } }
        } }
        awaitReceipt(100L)
        service.onListenerDisconnected()
        active(8, "8.00", now - 16_000)
        service.onListenerConnected()
        awaitReceipt(800L)
        assertEquals(before, LuluNotificationListenerService.notifications.value)
        post("交易提醒", "你有一笔2.00元的支出", id = 6, posted = now - 20_000)
        assertEquals(listOf(200L, 100L, 800L), drain().map { it.cents })
    }

    @Test fun noHistoryForLegacyInstallsOrReceiptsQueuedBeforeOptOut() {
        val prefs = context.getSharedPreferences("personal_ledger_v1", Context.MODE_PRIVATE)
        prefs.edit().remove("auto_enabled_since").commit()
        assertNull(book.recoveryStart(at))
        assertEquals(at, book.recoveryStart(at + 1))
        book.setAutoEnabled(false)
        assertNull(book.recoveryStart(at + 2))
        book.setAutoEnabled(true, at + 3)
        assertFalse(book.recordAuto(AutoLedgerReceipt("支付宝", LedgerKind.Expense, 700L),
            "notification", "n:demo", at + 1, recoveryStart = at))
        assertTrue(book.load().entries.isEmpty())
    }

    @Test fun disconnectRebindsOnceWhileEnabledAndAuthorizedOnly() {
        val manager = context.getSystemService(NotificationManager::class.java)!!
        val shadow = Shadow.extract<ShadowNotificationManager>(manager)
        val component = ComponentName(context, LuluNotificationListenerService::class.java)
        val before = ShadowNotificationListenerService.getRebindRequestCount()
        shadow.setNotificationListenerAccessGranted(component, false)
        service.onListenerDisconnected()
        shadow.setNotificationListenerAccessGranted(component, true)
        book.setAutoEnabled(false)
        service.onListenerDisconnected()
        assertEquals(before, ShadowNotificationListenerService.getRebindRequestCount())
        book.setAutoEnabled(true)
        repeat(3) { service.onListenerDisconnected() }
        assertEquals(before + 1, ShadowNotificationListenerService.getRebindRequestCount())
    }

    @Test fun reconnectionHasStrictTimeAndCountBounds() {
        val now = System.currentTimeMillis()
        book.setAutoEnabled(false)
        book.setAutoEnabled(true, now - 600_000)
        post("交易提醒", "你有一笔33元的支出", id = 90, posted = now - 130_000, activeOnly = true)
        for (i in 1..14) post("交易提醒", "你有一笔${i}元的支出", id = i,
            posted = now - 15_000 + 1000 * i, activeOnly = true)
        service.onListenerConnected()
        runBlocking { withTimeout(5000) {
            LedgerStore.revision.first { book.load().entries.any { it.cents == 1400L } }
        } }
        assertEquals((3..14).map { it * 100L }, drain().map { it.cents })
    }
}
