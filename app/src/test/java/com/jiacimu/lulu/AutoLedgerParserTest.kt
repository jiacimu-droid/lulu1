package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class AutoLedgerParserTest {
    private val alipay = "com.eg.android.AlipayGphone"
    private val wechat = "com.tencent.mm"

    @Test fun accessibilityReceiptVariants() {
        fun read(body: String) = AutoLedgerParser.parse(wechat, "", body, false)
        assertEquals(1800L, AutoLedgerParser.parse(alipay, "", "支付成功，￥18.00\n完成", false)?.cents)
        assertEquals("转账支出", read("转账成功 ¥0.01\n等待对方收款")?.category)
        assertEquals("转账收入", read("转账详情\n已 收 款\n0.01元\n已转入你的零钱")?.category)
        assertEquals("收到红包", read("朋友的红包\n0.01元\n已转入零钱")?.category)
        assertEquals("发出红包", read("红包发送成功：0.01元")?.category)
        assertNull(read("转账成功 ¥0.01"))
        assertNull(read("红包详情\n待领取\n0.01元"))
        assertNull(read("支付成功，￥18.00\n发送"))
        assertNull(read("支付成功，￥18.00\n￥20.00"))
    }

    @Test fun paidScreenUsesActualAmount() {
        val receipt = AutoLedgerParser.parse(alipay, "", "支付成功\n￥18.00\n商家：蜜雪冰城\n完成", false)
        assertNotNull(receipt)
        assertEquals(1800L, receipt!!.cents)
        assertEquals(LedgerKind.Expense, receipt.kind)
        assertEquals("餐饮", receipt.category)
    }

    @Test fun notificationRequiresPaymentTitleAndCompletion() {
        assertEquals(1800L, AutoLedgerParser.parse(alipay, "支付宝", "你已成功付款18.00元", true)?.cents)
        assertEquals(1200L, AutoLedgerParser.parse(wechat, "微信支付", "微信支付凭证\n付款金额：￥12.00", true)?.cents)
        assertEquals(LedgerKind.Income, AutoLedgerParser.parse(wechat, "微信收款助手", "收款到账￥20.00", true)?.kind)
        assertNull(AutoLedgerParser.parse(wechat, "朋友", "支付成功￥18.00", true))
        assertNull(AutoLedgerParser.parse(alipay, "支付宝", "待支付￥18.00", true))
    }

    @Test fun confirmedIncomingTransferOnly() {
        val receipt = AutoLedgerParser.parse(wechat, "", "转账\n已收款\n￥0.01\n已存入零钱", false)
        assertEquals(1L, receipt?.cents)
        assertEquals(LedgerKind.Income, receipt?.kind)
        assertEquals(1L, AutoLedgerParser.parse(wechat, "", "转账详情\n已收款\n0.01\n已存入零钱", false)?.cents)
        assertEquals(LedgerKind.Income, AutoLedgerParser.parse(alipay, "支付宝", "转账收款到账0.01元", true)?.kind)
        listOf("转账\n待收款\n￥0.01", "转账\n对方已收款\n￥0.01", "转账成功\n￥0.01",
            "转账\n已收款\n￥0.01\n发送", "转账\n已收款\n￥0.01\n已存入零钱\n￥1.00").forEach {
            assertNull(it, AutoLedgerParser.parse(wechat, "", it, false))
        }
        assertNull(AutoLedgerParser.parse(wechat, "朋友", "你已收款0.01元\n转账", true))
    }

    @Test fun recognizesAllConfirmedCashFlowTypes() {
        fun check(body: String, kind: LedgerKind, category: String, cents: Long = 1L) {
            val r = AutoLedgerParser.parse(wechat, "", body, false)
            assertEquals(body, kind, r?.kind)
            assertEquals(body, category, r?.category)
            assertEquals(body, cents, r?.cents)
        }
        check("红包详情\n0.01元\n已存入零钱", LedgerKind.Income, "收到红包")
        check("朋友的红包\n领取金额：0.01元\n红包总额：￥5.00\n已存入零钱", LedgerKind.Income, "收到红包")
        check("红包发送成功\n￥0.01", LedgerKind.Expense, "发出红包")
        check("转账成功\n￥0.01\n收款方：朋友", LedgerKind.Expense, "转账支出")
        check("转账成功\n￥0.01\n已扣款\n待收款", LedgerKind.Expense, "转账支出")
        check("退款成功\n退款金额：￥0.01\n原订单金额：￥10.00", LedgerKind.Income, "退款/退回")
        check("红包已退回\n￥0.01\n已退回零钱", LedgerKind.Income, "退款/退回")
        assertEquals("转账支出", AutoLedgerParser.parse(alipay, "支付宝", "转账成功，已扣款0.01元", true)?.category)
        assertEquals("发出红包", AutoLedgerParser.parse(wechat, "微信支付", "红包支付成功，支付金额0.01元", true)?.category)
        assertEquals("退款/退回", AutoLedgerParser.parse(alipay, "支付宝", "退款到账0.01元", true)?.category)
    }

    @Test fun neverCountsUnclaimedOrUncertainCashFlow() {
        listOf("红包详情\n待领取\n￥0.01", "朋友的红包\n已领完\n￥0.01",
            "红包详情\n对方已领取\n￥0.01", "退款中\n￥0.01", "转账成功\n￥0.01\n转给自己",
            "充值成功\n￥0.01", "转账成功\n￥0.01", "朋友的红包\n￥0.01\n已存入零钱\n￥5.00",
            "红包发送成功\n￥0.01\n发送", "退款成功\n￥0.01\n已退给对方").forEach {
            assertNull(it, AutoLedgerParser.parse(wechat, "", it, false))
        }
        assertNull(AutoLedgerParser.parse(wechat, "朋友", "红包到账0.01元", true))
    }

    @Test fun chatCardIsPendingNotIncome() {
        assertNotNull(AutoLedgerParser.pendingNotice(wechat, "朋友", "[转账]"))
        assertNotNull(AutoLedgerParser.pendingNotice(wechat, "朋友", "[微信红包]"))
        assertNull(AutoLedgerParser.pendingNotice(wechat, "朋友", "普通聊天转账0.01元"))
        assertNull(AutoLedgerParser.parse(wechat, "朋友", "[转账] 0.01元", true))
        assertNull(AutoLedgerParser.parse(wechat, "朋友", "[微信红包] 0.01元", true))
    }

    @Test fun bankNotificationsUseTransactionAmountNotBalance() {
        val sms = "com.android.mms"
        val incoming = BankLedgerParser.parse(sms, "95588", "【工商银行】您尾号1234卡转入人民币0.01元，余额人民币500.00元")
        assertEquals(1L, incoming?.cents)
        assertEquals(LedgerKind.Income, incoming?.kind)
        val outgoing = BankLedgerParser.parse("com.chinamworld.main", "账户通知", "尾号1234账户消费人民币12.50元，账户余额100.00元")
        assertEquals(1250L, outgoing?.cents)
        assertEquals(LedgerKind.Expense, outgoing?.kind)
        assertEquals("微信支付", BankLedgerParser.parse(sms, "95588", "【工商银行】您尾号1234卡消费人民币0.01元，商户微信支付")?.walletHint)
        assertNull(BankLedgerParser.parse(sms, "13812345678", "【工商银行】转入0.01元"))
        assertNull(BankLedgerParser.parse(sms, "95588", "【工商银行】验证码123456，支付0.01元"))
        assertNull(BankLedgerParser.parse(sms, "95588", "【工商银行】余额100.00元"))
        assertNull(BankLedgerParser.parse(sms, "95588", "【工商银行】预计到账0.01元"))
        assertNull(BankLedgerParser.parse("other.app", "工商银行", "到账0.01元"))
    }

    @Test fun excludesUncertainAndNonConsumption() {
        listOf("商品价格\n￥18.00", "支付成功\n￥18.00\n￥20.00", "支付失败\n￥18.00",
            "支付成功\n￥18.00\n转账", "支付成功\n￥18.00\n退款", "账单详情\n支付成功\n￥18.00",
            "支付成功\n￥18.00\n发送").forEach {
            assertNull(it, AutoLedgerParser.parse(alipay, "", it, false))
        }
        assertNull(AutoLedgerParser.parse("other.app", "", "支付成功\n￥18.00", false))
    }

    @Test fun meituanFinalResultAndActualAmount() {
        val meituan = "com.sankuai.meituan"
        val r = AutoLedgerParser.parse(meituan, "",
            "订单支付成功\n实付金额\n￥18.00\n原价￥25.00\n商户名称\n蜜雪冰城\n支付方式\n招商银行储蓄卡(1234)\n完成", false)
        assertEquals(1800L, r?.cents)
        assertEquals("蜜雪冰城", r?.merchant)
        assertEquals("银行卡", r?.payment)
        assertEquals("1234", r?.cardLast4)
        assertEquals("餐饮", r?.category)
        assertEquals(1800L, AutoLedgerParser.parse(meituan, "美团支付", "订单支付成功，实付18.00元", true)?.cents)
        listOf("待付款\n￥18.00", "历史订单\n订单支付成功\n￥18.00",
            "支付失败\n￥18.00", "请输入金额\n￥18.00").forEach {
            assertNull(it, AutoLedgerParser.parse(meituan, "", it, false))
        }
    }

    @Test fun directedWechatTransferAndSplitFields() {
        val r = AutoLedgerParser.parse(wechat, "", "已向小明转账\n￥0.01\n支付方式\n零钱", false)
        assertEquals(1L, r?.cents)
        assertEquals("小明", r?.merchant)
        assertEquals("零钱", r?.payment)
        assertEquals("转账支出", r?.category)
        assertNull(AutoLedgerParser.parse(wechat, "", "转账\n请输入金额\n￥0.01", false))
    }

    @Test fun bankSmsCarriesWalletHintAndCardSuffix() {
        val r = BankLedgerParser.parse("com.android.mms", "95588",
            "【工商银行】您尾号1234卡通过美团快捷支付消费人民币18.00元，余额人民币500.00元")
        assertEquals(1800L, r?.cents)
        assertEquals("美团", r?.walletHint)
        assertEquals("1234", r?.cardLast4)
        assertEquals("银行卡", r?.payment)
        val wechatReceipt = BankLedgerParser.parse("com.android.mms", "95588",
            "【工商银行】尾号5678卡财付通快捷支付人民币0.01元")
        assertEquals(1L, wechatReceipt?.cents)
        assertEquals("微信支付", wechatReceipt?.walletHint)
    }

    @Test fun allChannelsCanJoinOneTransactionInAnyOrder() {
        val screen = LedgerReceiptEvidence("screen", "美团", "Expense", 1800L, 1000L,
            merchant = "蜜雪冰城", payment = "银行卡", cardLast4 = "1234")
        val notice = screen.copy(source = "notification", at = 2000L, payment = "", cardLast4 = "")
        val sms = LedgerReceiptEvidence("bank_sms_direct", "工商银行", "Expense", 1800L, 3000L,
            walletHint = "美团", cardLast4 = "1234")
        val bank = sms.copy(source = "bank_app", at = 4000L)
        val receipts = listOf(screen, notice, sms, bank)
        for (first in receipts) for (second in receipts.filter { it != first }) {
            val remaining = receipts.filter { it != first && it != second }
            assertTrue(AutoLedgerMergePolicy.compatible(listOf(first), second))
            assertTrue(AutoLedgerMergePolicy.compatible(listOf(first, second), remaining[0]))
            assertTrue(AutoLedgerMergePolicy.compatible(listOf(first, second, remaining[0]), remaining[1]))
        }
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen), screen.copy(at = 2000L)))
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen), sms.copy(cardLast4 = "5678")))
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen), sms.copy(at = 122000L)))
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen), sms.copy(kind = "Income")))
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen.copy(payment = "零钱")), sms))
        assertFalse(AutoLedgerMergePolicy.compatible(listOf(screen), notice.copy(merchant = "另一家商户")))
    }

    @Test fun ownAmountReportsCrossWalletAndMustNotTurnAdsIntoMoney() {
        for ((pkg, service) in listOf(alipay to "交易提醒", wechat to "微信支付", "com.sankuai.meituan" to "美团支付")) {
            val expense = AutoLedgerParser.parse(pkg, service, "您有一笔支出：1,200.50元，点此领取2元代金券", true)
            assertEquals(pkg, LedgerKind.Expense, expense?.kind)
            assertEquals(pkg, 120050L, expense?.cents)
            val income = AutoLedgerParser.parse(pkg, service, "你有一笔 3.20 元的收入。可用余额：888元", true)
            assertEquals(pkg, LedgerKind.Income, income?.kind)
            assertEquals(pkg, 320L, income?.cents)
            assertNull(AutoLedgerParser.parse(pkg, service, "你有一笔5元的支出待确认，点击领6元优惠券", true))
            assertNull(AutoLedgerParser.parse(pkg, service, "点击领取8元优惠券", true))
            assertNull(AutoLedgerParser.parse(pkg, service, "你有一笔0.00元的支出，点击领5元代金券", true))
            assertNull(AutoLedgerParser.parse(pkg, service, "你有一笔5.00元的支出，其他金额6元", true))
            assertNull(AutoLedgerParser.parse(pkg, "", "你有一笔5.00元的支出\n发送", false))
        }
        assertNull(AutoLedgerParser.parse(alipay, "支付宝", "收款成功，您有一笔6元的支出", true))
        assertNull(AutoLedgerParser.parse(alipay, "交易提醒", "你有一笔3.00元的支出，" + "填".repeat(3000) + "支付失败", true))
    }

    @Test fun secondaryAmountsAndUnsettledStatementsCannotBecomePaymentEvidence() {
        for ((pkg, title) in listOf(alipay to "交易提醒", wechat to "微信支付", "com.sankuai.meituan" to "美团支付")) {
            listOf("你有一笔6元的收入，待入账", "你有一笔6元的支出，预约扣款",
                "支付成功，您的账户余额为100元", "支付成功即可享用8元话费券",
                "你有一笔8元的支出，支付密码", "你有一笔8元的支出，预授权").forEach {
                assertNull(it, AutoLedgerParser.parse(pkg, title, it, true))
            }
        }
        assertNull(BankLedgerParser.parse("com.icbc", "账户通知", "支付成功后可领取5元话费券"))
        assertNull(BankLedgerParser.parse("com.icbc", "交易提醒", "消费人民币6元，预授权"))
        assertEquals(600L, BankLedgerParser.parse("com.icbc", "交易提醒", "消费人民币6元，点击领2元话费券")?.cents)
    }
}
