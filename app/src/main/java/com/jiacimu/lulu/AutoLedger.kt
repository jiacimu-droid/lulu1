package com.jiacimu.lulu

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.UUID

internal data class AutoLedgerReceipt(val app: String, val kind: LedgerKind, val cents: Long,
    val merchant: String = "", val category: String = "其他")

/** Deliberately conservative: no OCR, no network, no editable or inferred amounts. */
internal object AutoLedgerParser {
    fun app(pkg: String): String? = when (pkg) {
        "com.eg.android.AlipayGphone" -> "支付宝"
        "com.tencent.mm" -> "微信支付"
        else -> null
    }
    private val paid = listOf("支付成功", "付款成功", "交易成功", "已成功付款")
    private val received = listOf("收款成功", "收款到账", "收钱到账", "收款已到账")
    private val excluded = listOf("退款", "退回", "提现", "充值", "待支付", "支付失败",
        "待收款", "待领取", "待确认", "未收款", "转账失败", "转账中", "对方已收款", "对方已领取", "自己转账", "转给自己",
        "付款失败", "支付密码", "支付中", "账单详情", "交易记录", "账单记录", "支付取消")
    private val money = Regex("""[¥￥]\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)(?![\d.,])|(?<![\d.,])([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元""")
    private val amountOnly = Regex("""[¥￥]\s*[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?\s*元""")
    private val bareAmount = Regex("""[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})""")
    private val transferCreditHeadings = setOf("已收款", "已收钱", "收款成功", "收款到账", "已到账", "转账已到账")
    private val ownCredit = listOf("已存入零钱", "已存入你的零钱", "已存入余额", "已存入你的余额", "你已收款", "你已收钱", "你已确认收款")
    private val merchantLine = Regex("""^(?:商户名称|收款方|付款方|商家)[：:\s]+(.{1,48})$""")
    fun parse(pkg: String, title: String, body: String, notification: Boolean): AutoLedgerReceipt? {
        val app = app(pkg) ?: return null
        val lines = body.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.take(80).toList()
        val text = (title + "\n" + lines.joinToString("\n")).take(3000)
        if (excluded.any { text.contains(it) }) return null
        val transfer = text.contains("转账") || (!notification && lines.any { it in transferCreditHeadings } && ownCredit.any { text.contains(it) })
        val transferIncome = transfer && if (notification) {
            received.any { text.contains(it) } || ownCredit.any { text.contains(it) }
        } else {
            (lines.take(8).any { it in transferCreditHeadings } || lines.any { it == "转账详情" || it == "转账" }) &&
                (ownCredit.any { text.contains(it) } || lines.take(4).any { it in received })
        }
        // A transfer with no evidence of credit to the owner is ambiguous.
        if (transfer && !transferIncome) return null
        if (notification) {
            val titles = if (pkg == "com.tencent.mm") setOf("微信支付", "微信收款助手", "微信支付收款助手")
                else setOf("支付宝", "支付宝支付", "支付成功", "付款成功", "收钱到账", "收款到账", "收款成功", "支付宝收款")
            if (title.trim() !in titles) return null
        } else {
            // A live receipt heading and its own amount, not arbitrary chat
            // messages, product prices or a scrollable history of payments.
            val headings = paid + received
            if (!transferIncome && lines.take(4).none { it in headings }) return null
            if (lines.none { amountOnly.matches(it) || (transferIncome && bareAmount.matches(it)) }) return null
            if (lines.any { it == "发送" || it == "聊天详情" || it == "聊天记录" }) return null
        }
        val out = !transferIncome && (paid.any { text.contains(it) } || (notification && pkg == "com.tencent.mm" &&
            text.contains("微信支付凭证") && text.contains("付款金额")))
        val income = transferIncome || received.any { text.contains(it) }
        if (out == income) return null
        val amounts = money.findAll(text).mapNotNull {
            ledgerCents(it.groupValues[1].ifBlank { it.groupValues[2] }.replace(",", ""))
        }.distinct().toList()
        val candidates = if (transferIncome && !notification) (amounts + lines.filter { bareAmount.matches(it) }
            .mapNotNull { ledgerCents(it.replace(",", "")) }).distinct() else amounts
        val cents = candidates.singleOrNull() ?: return null
        val merchant = lines.firstNotNullOfOrNull { merchantLine.matchEntire(it)?.groupValues?.get(1) }.orEmpty()
            .takeIf { it.none(Char::isISOControl) && it.length <= 48 }.orEmpty()
        val category = if (income) "其他收入" else when {
            listOf("餐厅", "奶茶", "咖啡", "蜜雪冰城", "麦当劳", "肯德基", "外卖", "饭店").any { merchant.contains(it) } -> "餐饮"
            listOf("地铁", "公交", "滴滴", "出租车", "铁路").any { merchant.contains(it) } -> "交通"
            else -> "其他"
        }
        return AutoLedgerReceipt(app, if (income) LedgerKind.Income else LedgerKind.Expense, cents, merchant, category)
    }
}

internal object AutoLedger {
    private data class Pending(val context: Context, val receipt: AutoLedgerReceipt, val source: String,
        val key: String, val at: Long)
    private val queue = Channel<Pending>(64)
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var screenSignature: String? = null
    private var screenKey: String? = null
    private var screenAt = 0L
    private var screenQueued = false

    init {
        worker.launch {
            for (p in queue) runCatching {
                if (LedgerStore(p.context).recordAuto(p.receipt, p.source, p.key, p.at)) {
                    val direction = if (p.receipt.kind == LedgerKind.Income) "收入" else "支出"
                    val amount = java.math.BigDecimal.valueOf(p.receipt.cents, 2).toPlainString()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(p.context, "已记账 · $direction ¥$amount", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }.onFailure { android.util.Log.w("AutoLedger", "Automatic ledger write failed", it) }
        }
    }
    fun enabled(context: Context) = LedgerStore(context).autoEnabled()
    @Synchronized fun leavePaymentScreen() {
        // Preserve the last fingerprint briefly across transient window changes.
        // A later equal-amount payment receives a new key.
        if (System.currentTimeMillis() - screenAt > 20_000L) {
            screenSignature = null
            screenKey = null
            screenQueued = false
        }
    }
    @Synchronized fun screen(context: Context, pkg: String, text: String, at: Long) {
        if (!enabled(context)) { screenSignature = null; screenKey = null; screenQueued = false; return }
        val receipt = AutoLedgerParser.parse(pkg, "", text, false)
        if (receipt == null) { leavePaymentScreen(); return }
        val signature = "$pkg|${receipt.kind}|${receipt.cents}|${receipt.merchant}"
        if (screenSignature != signature || screenKey == null) {
            screenSignature = signature
            screenKey = "s:" + UUID.randomUUID().toString()
            screenAt = at
            screenQueued = false
        }
        val key = screenKey ?: return
        if (!screenQueued) screenQueued = queue.trySend(Pending(context.applicationContext, receipt, "screen", key, screenAt)).isSuccess
    }
    fun notification(context: Context, pkg: String, title: String, text: String, key: String, at: Long) {
        if (!enabled(context)) return
        val receipt = AutoLedgerParser.parse(pkg, title, text, true) ?: return
        val bytes = MessageDigest.getInstance("SHA-256").digest(("$key|$at").toByteArray(Charsets.UTF_8))
        val id = bytes.joinToString("") { "%02x".format(it) }
        queue.trySend(Pending(context.applicationContext, receipt, "notification", "n:" + id, at))
    }
}
