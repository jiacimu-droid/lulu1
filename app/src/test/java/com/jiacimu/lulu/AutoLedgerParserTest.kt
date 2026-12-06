package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class AutoLedgerParserTest {
    private val alipay = "com.eg.android.AlipayGphone"
    private val wechat = "com.tencent.mm"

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

    @Test fun excludesUncertainAndNonConsumption() {
        listOf("商品价格\n￥18.00", "支付成功\n￥18.00\n￥20.00", "支付失败\n￥18.00",
            "支付成功\n￥18.00\n转账", "支付成功\n￥18.00\n退款", "账单详情\n支付成功\n￥18.00",
            "支付成功\n￥18.00\n发送").forEach {
            assertNull(it, AutoLedgerParser.parse(alipay, "", it, false))
        }
        assertNull(AutoLedgerParser.parse("other.app", "", "支付成功\n￥18.00", false))
    }
}
