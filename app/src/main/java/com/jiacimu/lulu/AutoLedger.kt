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
    private val excluded = listOf("提现", "充值", "待支付", "支付失败", "转账失败", "转账中",
        "付款失败", "支付密码", "支付中", "账单详情", "交易记录", "账单记录", "支付取消",
        "自己转账", "转给自己", "本人账户", "红包记录", "零钱明细", "余额明细", "银行卡互转",
        "退款失败", "退款中", "退款申请", "退款处理中", "退回失败", "待退款")
    private val pendingCredit = listOf("待收款", "待领取", "待确认", "未收款", "未领取")
    private val otherCredit = listOf("对方已收款", "对方已领取", "对方已收钱")
    private val ownCredit = listOf("已存入零钱", "已存入你的零钱", "已存入余额", "已存入你的余额",
        "已存入零钱通", "你已收款", "你已收钱", "你已确认收款", "你已领取", "你领取了",
        "已领取到零钱", "已领取到余额")
    private val refundDone = listOf("退款成功", "退款到账", "退款已到账", "已退款", "已退回零钱",
        "已退回余额", "已退回原支付账户", "已退回原付款账户", "红包已退回", "转账已退回", "退款已原路退回")
    private val refundOwn = listOf("已退回你的", "退回至你的", "退回到你的", "你收到退款",
        "已退回零钱", "已退回余额", "已退回原支付账户", "已退回原付款账户", "退款已原路退回")
    private val sentTransfer = listOf("转账成功", "转账已完成", "已成功转账", "你已转账", "已转账给", "已向")
    private val debitEvidence = listOf("已扣款", "已支付", "付款成功", "支付成功", "扣款成功",
        "转给", "收款方", "收款人", "已转账给", "你已转账")
    private val sentPacket = listOf("红包发送成功", "发红包成功", "红包已发送", "已发送红包",
        "你已发出红包", "你已发送红包", "红包支付成功", "红包付款成功")
    private val packetCredit = listOf("红包领取成功", "红包已领取", "已领取红包", "收到红包",
        "红包到账", "红包已到账", "你领取了红包")
    private val specialHeadings = listOf("已收款", "已收钱", "已到账", "转账已到账", "转账详情",
        "转账", "红包", "红包详情", "微信红包", "已领取", "领取成功", "已领完", "发红包")
    private val money = Regex("""[¥￥]\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)(?![\d.,])|(?<![\d.,])([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元""")
    private val amountOnly = Regex("""[¥￥]\s*[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?\s*元""")
    private val bareAmount = Regex("""[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})""")
    private val labeledAmount = Regex("""^(领取金额|实收金额|到账金额|收款金额|退款金额|退回金额|转账金额|红包金额|付款金额|支付金额|扣款金额|实付金额)[：:\s]+[¥￥]?\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元?$""")
    private val merchantLine = Regex("""^(?:商户名称|收款方|付款方|商家|收款人|付款人)[：:\s]+(.{1,48})$""")
    fun parse(pkg: String, title: String, body: String, notification: Boolean): AutoLedgerReceipt? {
        val app = app(pkg) ?: return null
        val lines = body.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.take(80).toList()
        val text = (title + "\n" + lines.joinToString("\n")).take(3000)
        fun has(words: List<String>) = words.any { text.contains(it) }
        if (has(excluded)) return null
        if (notification) {
            // Only payment-service notices, never ordinary friend/group notifications.
            val titles = if (pkg == "com.tencent.mm") setOf("微信支付", "微信收款助手", "微信支付收款助手")
                else setOf("支付宝", "支付宝支付", "支付成功", "付款成功", "收钱到账", "收款到账",
                    "收款成功", "支付宝收款", "转账成功", "退款成功", "退款到账", "红包到账")
            if (title.trim() !in titles) return null
        } else if (lines.any { it in setOf("发送", "聊天详情", "聊天记录", "输入消息", "发消息", "按住说话") }) return null

        val refund = text.contains("退款") || text.contains("退回")
        val packet = text.contains("红包")
        val transfer = text.contains("转账") || (!packet && lines.any { it in specialHeadings.take(4) } && has(ownCredit))
        val special = refund || packet || transfer
        val pending = has(pendingCredit)
        val somebodyElse = has(otherCredit)
        val credited = has(ownCredit)
        val explicitPaid = has(paid)
        val debit = has(debitEvidence)
        val headingWords = paid + received + specialHeadings + refundDone + sentTransfer + sentPacket + packetCredit
        if (!notification) {
            val receiptHeading = lines.take(8).any { it in headingWords ||
                (packet && it.endsWith("的红包") && it.length <= 48) }
            if (!receiptHeading) return null
        }

        val income: Boolean
        val category: String
        when {
            refund -> {
                // Returned money must actually have arrived; don't count another person's refund.
                if (!has(refundDone) || somebodyElse || pending || text.contains("退还给对方") ||
                    text.contains("已退给对方") || text.contains("对方退款成功")) return null
                if (!notification && !has(refundOwn) &&
                    lines.take(4).none { it == "退款成功" || it == "退款到账" || it == "退款已到账" }) return null
                income = true
                category = "退款/退回"
            }
            packet -> {
                val incoming = !pending && !somebodyElse && (credited ||
                    (notification && has(packetCredit)))
                val outgoing = !incoming && (has(sentPacket) ||
                    (debit && (notification || lines.take(4).any { it == "支付成功" || it == "付款成功" })))
                if (incoming == outgoing) return null
                income = incoming
                category = if (income) "收到红包" else "发出红包"
            }
            transfer -> {
                val incoming = !pending && !somebodyElse && (credited ||
                    has(received) || (notification && text.contains("转账到账")))
                val outgoing = !incoming && (has(sentTransfer) && debit ||
                    (explicitPaid && (text.contains("收款方") || text.contains("收款人") || text.contains("转给"))))
                if (incoming == outgoing) return null
                income = incoming
                category = if (income) "转账收入" else "转账支出"
            }
            else -> {
                val out = explicitPaid || (notification && pkg == "com.tencent.mm" &&
                    text.contains("微信支付凭证") && text.contains("付款金额"))
                val incoming = !pending && !somebodyElse && has(received)
                if (out == incoming) return null
                income = incoming
                category = ""
            }
        }

        val amounts = money.findAll(text).mapNotNull {
            ledgerCents(it.groupValues[1].ifBlank { it.groupValues[2] }.replace(",", ""))
        }.toList()
        val labels = when (category) {
            "收到红包" -> setOf("领取金额", "实收金额", "到账金额", "收款金额")
            "发出红包" -> setOf("红包金额", "付款金额", "支付金额", "扣款金额", "实付金额")
            "退款/退回" -> setOf("退款金额", "退回金额", "到账金额")
            "转账收入" -> setOf("转账金额", "到账金额", "收款金额", "实收金额")
            "转账支出" -> setOf("转账金额", "付款金额", "扣款金额", "支付金额", "实付金额")
            else -> if (income) setOf("收款金额", "实收金额", "到账金额") else setOf("付款金额", "实付金额", "支付金额", "扣款金额")
        }
        val labeled = lines.mapNotNull { line ->
            val m = labeledAmount.matchEntire(line) ?: return@mapNotNull null
            if (m.groupValues[1] !in labels) null else ledgerCents(m.groupValues[2].replace(",", ""))
        }.distinct()
        if (!notification && labeled.isEmpty() && lines.none { amountOnly.matches(it) || (special && bareAmount.matches(it)) }) return null
        val candidates = (amounts + if (special && !notification) lines.filter { bareAmount.matches(it) }
            .mapNotNull { ledgerCents(it.replace(",", "")) } else emptyList()).distinct()
        // A personal claim amount can differ from the group's total; an explicit
        // refund amount can differ from the original purchase. Never guess otherwise.
        val cents = if (category == "收到红包" || category == "退款/退回") {
            if (labeled.isNotEmpty()) labeled.singleOrNull() else candidates.singleOrNull()
        } else (candidates + labeled).distinct().singleOrNull()
        if (cents == null) return null
        val merchant = lines.firstNotNullOfOrNull { merchantLine.matchEntire(it)?.groupValues?.get(1) }.orEmpty()
            .takeIf { it.none(Char::isISOControl) && it.length <= 48 }.orEmpty()
        val finalCategory = category.ifBlank {
            if (income) "其他收入" else when {
                listOf("餐厅", "奶茶", "咖啡", "蜜雪冰城", "麦当劳", "肯德基", "外卖", "饭店").any { merchant.contains(it) } -> "餐饮"
                listOf("地铁", "公交", "滴滴", "出租车", "铁路").any { merchant.contains(it) } -> "交通"
                else -> "其他"
            }
        }
        return AutoLedgerReceipt(app, if (income) LedgerKind.Income else LedgerKind.Expense, cents, merchant, finalCategory)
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
                        android.widget.Toast.makeText(p.context, "已记账 · $direction ¥$amount · ${p.receipt.category}", android.widget.Toast.LENGTH_LONG).show()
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
