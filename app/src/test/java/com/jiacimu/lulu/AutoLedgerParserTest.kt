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

    @Test fun excludesUncertainAndNonConsumption() {
        listOf("商品价格\n￥18.00", "支付成功\n￥18.00\n￥20.00", "支付失败\n￥18.00",
            "支付成功\n￥18.00\n转账", "支付成功\n￥18.00\n退款", "账单详情\n支付成功\n￥18.00",
            "支付成功\n￥18.00\n发送").forEach {
            assertNull(it, AutoLedgerParser.parse(alipay, "", it, false))
        }
        assertNull(AutoLedgerParser.parse("other.app", "", "支付成功\n￥18.00", false))
    }
}
