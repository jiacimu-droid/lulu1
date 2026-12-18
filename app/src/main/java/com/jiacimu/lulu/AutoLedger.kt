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
    val merchant: String = "", val category: String = "其他", val walletHint: String = "", val payment: String = "", val cardLast4: String = "",
    val reference: String = "", val orderTitle: Boolean = false)

internal fun ledgerCard(text: String): String = Regex("""(?:尾号|末四位|末尾|卡号后四位|卡[（(])\s*(\d{4})(?!\d)""").find(text)?.groupValues?.get(1).orEmpty()
internal fun ledgerPayment(text: String): String = when {
    text.contains("银行卡") || text.contains("储蓄卡") || text.contains("信用卡") || ledgerCard(text).isNotBlank() -> "银行卡"
    text.contains("零钱通") -> "零钱通"
    text.contains("零钱") -> "零钱"
    text.contains("余额宝") -> "余额宝"
    text.contains("余额支付") -> "余额"
    else -> ""
}

// Explicit settlement facts, not editable ledger categories or shop guesses.
internal fun ledgerEventType(category: String) = when (category) {
    "收到红包", "发出红包", "转账收入", "转账支出", "退款/退回" -> category
    else -> ""
}

/** Minimal, persisted receipt evidence. Legacy records may have empty optional fields. */
internal data class LedgerReceiptEvidence(val source: String, val app: String, val kind: String,
    val cents: Long, val at: Long, val walletHint: String = "", val merchant: String = "",
    val payment: String = "", val cardLast4: String = "", val reference: String = "", val eventType: String = "") {
    val isBank: Boolean get() = source.startsWith("bank_")
}

/**
 * Evidence only, after the existing parser has accepted a receipt. A bank's OWN serial
 * and a wallet's order / transaction number are different namespaces, never comparable.
 * Keep only a versioned, issuer-bound digest; no original receipt or number is persisted.
 */
internal object LedgerIdentity {
    private val serial = Regex("""(?:^|[，,；;。\n])[ \t]*(本行交易流水号|订单号|订单编号|交易单号|微信支付交易单号|支付宝交易号)[：:\s]+([A-Za-z0-9][A-Za-z0-9_-]{7,63})[ \t]*(?=[，,；;。\n]|$)""")
    private val saved = Regex("""(?:bank|order|trade|wechat|alipay)1:[a-f0-9]{64}""")
    private val boundary = Regex("""[，,；;。\n]|(?:本行交易流水号|商户订单号|订单号|订单编号|交易单号|微信支付交易单号|支付宝交易号|支付方式|付款方式|卡号|账号)[：:\s]""")
    private val account = Regex("""\d(?:[\s-]*\d){11}""")
    private val intermediary = Regex("""^(?:财付通(?:支付科技有限公司)?|微信支付|支付宝(?:（中国）网络技术有限公司)?|美团支付|云闪付)(?:[-－*＊:：·]+|$)""")

    fun digest(app: String, text: String, bank: Boolean): String {
        val fields = serial.findAll(text).mapNotNull { match ->
            val (label, number) = match.destructured
            if (bank != (label == "本行交易流水号") || number.none(Char::isDigit)) return@mapNotNull null
            val scope = when (label) {
                "本行交易流水号" -> "bank1"
                "订单号", "订单编号" -> "order1"
                "交易单号" -> "trade1"
                "微信支付交易单号" -> if (app == "微信支付") "wechat1" else return@mapNotNull null
                "支付宝交易号" -> if (app == "支付宝") "alipay1" else return@mapNotNull null
                else -> return@mapNotNull null
            }
            scope to number
        }.distinct().take(2).toList()
        // A mixed or clipped receipt is not reliable identity evidence.
        val (scope, number) = fields.singleOrNull() ?: return ""
        val digest = MessageDigest.getInstance("SHA-256").digest("$scope|$app|$number".toByteArray(Charsets.UTF_8))
        return buildString {
            append(scope).append(':')
            for (byte in digest) {
                append("0123456789abcdef"[(byte.toInt() ushr 4) and 15])
                append("0123456789abcdef"[byte.toInt() and 15])
            }
        }
    }

    fun validated(value: String): String = value.takeIf(saved::matches).orEmpty()

    fun merchant(raw: String): String = raw.substring(0, boundary.find(raw)?.range?.first ?: raw.length)
        .trim().takeUnless { account.containsMatchIn(it) }.orEmpty()

    fun counterparty(merchant: String): String =
        merchant.filterNot(Char::isWhitespace).lowercase().replaceFirst(intermediary, "")
            .removeSuffix("（分店）").removeSuffix("(分店)")

    fun conflict(a: String, b: String): Boolean =
        a.isNotBlank() && b.isNotBlank() && a != b && a.substringBefore(':') == b.substringBefore(':')
}

internal object AutoLedgerMergePolicy {
    private val nonCard = setOf("零钱", "零钱通", "余额", "余额宝")

    fun exact(a: LedgerReceiptEvidence, b: LedgerReceiptEvidence): Boolean =
        a.isBank == b.isBank && a.app == b.app && a.reference.isNotEmpty() && a.reference == b.reference

    // This can disprove a tentative match even if the first, generic notification
    // had no identifying fields. Bank and wallet references have separate issuers.
    fun differentPayment(a: String, b: String): Boolean =
        (a == "银行卡" && b in nonCard) || (b == "银行卡" && a in nonCard)

    fun distinctIdentity(a: LedgerReceiptEvidence, b: LedgerReceiptEvidence): Boolean {
        fun different(x: String, y: String) = x.isNotBlank() && y.isNotBlank() && x != y
        val otherEvent = !a.isBank && !b.isBank && a.app == b.app && different(a.eventType, b.eventType) &&
            (!exact(a, b) || a.reference.startsWith("order1:"))
        return otherEvent || different(a.cardLast4, b.cardLast4) || differentPayment(a.payment, b.payment) ||
            (a.app == b.app && a.isBank == b.isBank && LedgerIdentity.conflict(a.reference, b.reference))
    }

    fun compatible(rows: List<LedgerReceiptEvidence>, next: LedgerReceiptEvidence, sameNotice: Boolean = false): Boolean {
        if (rows.isEmpty() || rows.any { it.kind != next.kind || it.cents != next.cents }) return false
        if (sameNotice && (rows.size != 1 || rows.first().source != next.source || rows.first().app != next.app)) return false
        val identified = rows.any { exact(it, next) }
        if (!identified && !sameNotice && rows.any { it.source == next.source ||
                kotlin.math.abs(it.at - next.at) > 120_000L }) return false
        val all = rows + next
        if (all.map { it.cardLast4 }.filter { it.isNotBlank() }.distinct().size > 1) return false
        val bank = all.filter { it.isBank }
        val wallet = all.filterNot { it.isBank }
        if (wallet.map { it.app }.distinct().size > 1 || bank.map { it.app }.distinct().size > 1) return false
        if (!identified && bank.map { it.walletHint }.filter { it.isNotBlank() }.distinct().size > 1) return false
        if (rows.any { distinctIdentity(it, next) }) return false

        // Different named merchants are contrary evidence even across SMS and app.
        // A proven shared reference can instead teach us two labels for one receipt.
        val name = LedgerIdentity.counterparty(next.merchant)
        if ((!identified || next.reference.startsWith("order1:")) && name.isNotEmpty()) {
            val known = rows.map { LedgerIdentity.counterparty(it.merchant) }.filter { it.isNotEmpty() }
            if (known.isNotEmpty() && name !in known) return false
        }
        if (bank.isEmpty() || wallet.isEmpty()) return true
        val platform = wallet.first().app
        if (wallet.any { it.payment in nonCard }) return false
        if (bank.any { it.walletHint.isNotBlank() && it.walletHint != platform }) return false
        return bank.any { it.walletHint == platform } || wallet.any { it.payment == "银行卡" }
    }
}

/** Local bank-app and SMS notification parser. No access to SMS history. */
internal object BankLedgerParser {
    private val apps = mapOf("com.icbc" to "工商银行", "com.chinamworld.bocmbci" to "中国银行",
        "com.chinamworld.main" to "建设银行", "com.android.bankabc" to "农业银行",
        "cmb.pb" to "招商银行", "com.bankcomm.Bankcomm" to "交通银行",
        "com.yitong.mbank.psbc" to "邮储银行", "com.unionpay" to "云闪付",
        "com.unionpay.mobilepay" to "云闪付", "com.citiccard.mobilebank" to "中信银行",
        "com.pingan.paces.ccms" to "平安银行", "com.spdb.spdbmobile" to "浦发银行",
        "com.cmbc.cc.mbank" to "民生银行", "com.cib.cibmb" to "兴业银行")
    private val sms = setOf("com.android.mms", "com.google.android.apps.messaging", "com.miui.mms",
        "com.samsung.android.messaging", "com.android.messaging", "com.coloros.mms", "com.vivo.mms")
    private val senders = mapOf("95588" to "工商银行", "95566" to "中国银行", "95533" to "建设银行",
        "95599" to "农业银行", "95555" to "招商银行", "95559" to "交通银行", "95580" to "邮储银行",
        "95558" to "中信银行", "95568" to "民生银行", "95595" to "光大银行", "95561" to "兴业银行",
        "95528" to "浦发银行", "95511" to "平安银行", "95577" to "华夏银行", "95508" to "广发银行")
    private val blocked = listOf("验证码", "动态密码", "支付密码", "失败", "未到账", "未入账", "未扣款",
        "待支付", "待入账", "待到账", "预计到账", "预约转账", "交易取消", "退款中", "退款申请",
        "还款提醒", "应还", "最低还款", "账单日", "额度调整", "本人账户", "本人名下", "转给自己",
        "账户互转", "信用卡还款", "银行卡充值", "钱包充值", "零钱充值", "零钱提现", "支付宝提现",
        "支付宝充值", "理财申购", "理财赎回", "美元", "港币", "港元", "日元", "欧元", "外币", "USD", "HKD", "JPY", "EUR")
    private val credits = listOf("收入", "转入", "入账", "到账", "贷记", "存入", "汇入", "收款", "退款", "退回")
    private val debits = listOf("支出", "转出", "扣款", "消费", "支付", "借记", "汇出", "取现", "付款")
    private val money = Regex("""(?:人民币|RMB|CNY|[¥￥])\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)(?![\d.,])|(?<![\d.,])([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元""")
    private val labeled = Regex("""(?:收入|转入|入账|到账|贷记|存入|汇入|收款|退款|退回|支出|转出|扣款|消费|支付|借记|汇出|取现|付款)(?:金额|交易|人民币)?\s*[：:]?\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)(?![\d.,])""")
    private val balance = Regex("""(?:账户余额|可用余额|当前余额|交易后余额|剩余余额|卡内余额|余额|可用额度|剩余额度)\s*[：:]?.*""")
    // A reversal negates the purchase; it isn't proof of a separate refund.
    // Match a transaction type attached to an amount, or a final status clause,
    // never advisory text such as “如需撤销请联系商户”.
    private val reversal = Regex(
        """(?:消费|交易|支付|扣款)已?(?:撤销|冲正)(?:成功)?(?=金额|人民币|RMB|CNY|[¥￥0-9])|""" +
            """(?:^|[，,；;。\n元]|交易状态[：:])(?:本笔|该笔|本次)?(?:消费|交易|支付|扣款)?(?:已撤销|已冲正|撤销成功|冲正成功|消费撤销|交易撤销|冲正)(?=[，,；;。！!\n]|$)"""
    )
    private fun reversed(text: String) = reversal.containsMatchIn(text.replace(" ", "").replace("\t", ""))
    fun blocks(text: String) = blocked.any { text.contains(it) } || reversed(text)
    fun mayRead(pkg: String) = pkg in apps || pkg in sms
    fun bankApp(pkg: String) = pkg in apps
    fun source(pkg: String) = if (pkg in sms) "bank_sms" else "bank_app"
    // Keep the old private-notice boundary even when the transaction was voided.
    // The issuer, sender/signature, currency and amount requirements stay identical.
    fun privateNotice(pkg: String, title: String, current: String, compact: String): Boolean {
        if (bankFields(pkg, title, current) != null) return true
        // General notifications expose the compact view. If the expanded view
        // only says "reversed", protect the independently verified compact amount.
        if (compact.isBlank() || current == compact) return false
        return (reversed(current) || reversed(compact) || (pkg !in sms && reversed(title))) &&
            bankFields(pkg, title, compact) != null
    }
    fun parse(pkg: String, title: String, body: String) = assess(pkg, title, body).receipt
    fun assess(pkg: String, title: String, body: String): LedgerDecision {
        val receipt = bankFields(pkg, title, body) ?: return LedgerDecision(LedgerRejection.Incomplete)
        return if (reversed(if (pkg in sms) body else title + "\n" + body)) LedgerDecision(LedgerRejection.Excluded)
        else LedgerDecision(receipt)
    }

    private fun bankFields(pkg: String, title: String, body: String): AutoLedgerReceipt? {
        val bank = apps[pkg] ?: run {
            if (pkg !in sms) return null
            val sender = title.trim().replace(" ", "").removePrefix("+86")
            val name = senders[sender] ?: senders.values.firstOrNull { it == sender } ?: return null
            if (!body.contains("【" + name + "】") && !body.contains("[" + name + "]") &&
                !body.contains("【" + name.removePrefix("中国") + "】") &&
                !body.contains("【" + name.removeSuffix("银行") + "】")) return null
            name
        }
        val text = if (pkg in sms) body else title + "\n" + body
        if (text.length > 3000 || blocked.any(text::contains) || LedgerEvidence.unsettled(text)) return null
        val parts = text.split(Regex("""[，；;。\n]|,(?!\d{3}(?:[,.元]|$))"""))
            .map { balance.replace(it, "").trim() }.filter { it.isNotBlank() }
        val found = parts.mapNotNull { line ->
            if (LedgerEvidence.promotion(line)) return@mapNotNull null
            val refund = listOf("退款到账", "退款入账", "退款成功", "退回", "消费退款").any { line.contains(it) }
            val incoming = credits.any { line.contains(it) }
            val outgoing = debits.any { line.contains(it) }
            if (!refund && incoming == outgoing) return@mapNotNull null
            val cents = (money.findAll(line).mapNotNull {
                ledgerCents(it.groupValues[1].ifBlank { it.groupValues[2] }.replace(",", ""))
            }.toList() + labeled.findAll(line).mapNotNull {
                ledgerCents(it.groupValues[1].replace(",", ""))
            }.toList()).distinct().singleOrNull() ?: return@mapNotNull null
            Triple(if (refund || incoming) LedgerKind.Income else LedgerKind.Expense, cents, refund)
        }.distinct()
        val (kind, cents, refund) = found.singleOrNull() ?: return null
        val wallet = when {
            (text.contains("美团") || text.contains("三快")) -> "美团"
            text.contains("支付宝") && !text.contains("微信") -> "支付宝"
            text.contains("云闪付") -> "云闪付"
            (text.contains("微信支付") || text.contains("财付通")) && !text.contains("支付宝") -> "微信支付"
            else -> ""
        }
        val category = if (refund) "退款/退回" else if (kind == LedgerKind.Income) "银行卡收入" else "银行卡支出"
        val merchant = Regex("""(?:商户名称|商户|交易对方|收款方)[：:\s]+([^，,；;\n。]{1,48})""").find(text)?.groupValues?.get(1).orEmpty()
        return AutoLedgerReceipt(bank, kind, cents, merchant = LedgerIdentity.merchant(merchant), category = category, walletHint = wallet,
            payment = "银行卡", cardLast4 = ledgerCard(text),
            reference = if (text.length < 3000) LedgerIdentity.digest(bank, text, bank = true) else "")
    }
}

/** Deliberately conservative: no OCR, no network, no editable or inferred amounts. */
internal object AutoLedgerParser {
    fun app(pkg: String): String? = when (pkg) {
        "com.eg.android.AlipayGphone" -> "支付宝"
        "com.tencent.mm" -> "微信支付"
        "com.sankuai.meituan" -> "美团"
        else -> null
    }
    // A chat transfer/red packet card is an invitation to collect, not proof of money.
    fun pendingNotice(pkg: String, title: String, body: String): String? {
        if (pkg != "com.tencent.mm" || title.isBlank()) return null
        val text = body.trim()
        val marker = Regex("""(?:^|[:：\s])\[(微信转账|转账|微信红包|红包)\](?:$|[\s:：])""").find(text)
            ?.groupValues?.get(1) ?: return null
        return if (marker.contains("红包")) "收到红包提醒，领取后核实入账" else "收到转账提醒，确认收款后核实入账"
    }
    private val paid = listOf("支付成功", "付款成功", "交易成功", "已成功付款", "支付完成", "付款完成", "扣款成功", "订单支付成功", "订单支付完成", "已成功支付")
    private val received = listOf("收款成功", "收款到账", "收钱到账", "收款已到账")
    private val excluded = listOf("提现", "充值", "待支付", "支付失败", "转账失败", "转账中",
        "付款失败", "支付密码", "支付中", "账单详情", "交易记录", "账单记录", "支付取消",
        "自己转账", "转给自己", "本人账户", "红包记录", "零钱明细", "余额明细", "银行卡互转",
        "退款失败", "退款中", "退款申请", "退款处理中", "退回失败", "待退款",
        "请输入金额", "请输入支付金额", "待付款", "未支付", "支付超时", "交易关闭", "支付历史", "全部账单", "历史账单", "历史订单")
    private val pendingCredit = listOf("待收款", "待领取", "待确认", "未收款", "未领取")
    private val otherCredit = listOf("对方已收款", "对方已领取", "对方已收钱", "已被接收", "已被领取")
    private val ownCredit = listOf("已存入零钱", "已存入你的零钱", "已存入余额", "已存入你的余额",
        "已存入零钱通", "你已收款", "你已收钱", "你已确认收款", "你已领取", "你领取了",
        "已领取到零钱", "已领取到余额", "已存入微信零钱", "已存入你的微信零钱", "已入账至零钱", "已存入账户")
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
    private val amountOnly = Regex("""[¥￥]\s*[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?(?:\s*元)?|[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?\s*元""")
    private val bareAmount = Regex("""[0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})""")
    private val bareDecimal = Regex("""[0-9]+(?:,[0-9]{3})*\.[0-9]{2}""")
    private val labeledAmount = Regex("""^(领取金额|实收金额|到账金额|收款金额|退款金额|退回金额|转账金额|红包金额|付款金额|支付金额|扣款金额|实付金额)[：:\s]+[¥￥]?\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元?$""")
    private val merchantLine = Regex("""^(?:商户名称|收款方|付款方|商家|收款人|付款人|商户|转账对象)[：:\s]+(.{1,48})$""")
    private val inlineMerchant = Regex("""[，,；;。]\s*(?:商户名称|商户|商家|收款方)[：:\s]+([^，,；;\n。]{1,48})""")
    private val transferMerchant = Regex("""已向([^\n，。]{1,48}?)转账""")
    private val orderName = Regex("""^订单名称[：:\s]+(.{1,48})$""")
    // Titles may include an app prefix or a service suffix; not arbitrary sender names.
    private val alipayTitle = Regex("""(?:支付宝[\s·：:｜|-]*)?(?:(?:支付|付款|扣款|交易|消费)(?:成功(?:提醒|通知)?|提醒|通知|凭证)|(?:收钱到账|收款到账|收款成功|退款成功|退款到账|转账成功|转账到账|红包到账)(?:提醒|通知)?)""")
    private val directedPayment = Regex("""^(?:您|你)?已(?:向([^，,；;。\n]{1,48}?))?(?:成功)?(?:支付|付款|消费)了?\s*[：:]?\s*(?=[￥¥\d])""", RegexOption.MULTILINE)
    private val offer = Regex("""(?:支付|付款|消费|交易)成功(?:后|可|即|得|有)|可领取|领取奖励|您获得|你获得|优惠券|满减|立减券|交易取消|待扣款|验证码|动态密码|未付款|未扣款|尚未|未成功|未完成|交易失败|扣款失败|支付处理中|付款中|已取消|美元|港元|港币|日元|欧元|外币|\b(?:USD|HKD|JPY|EUR)\b""")
    private val nonSaleAmount = Regex("""(?:账户余额|可用余额|余额|已优惠|优惠金额|优惠|已节省|立减|原价|原订单金额|原订单|可用额度)\s*[：:]?\s*[¥￥]?\s*\d[\d,]*(?:\.\d+)?\s*元?""")
    private val paymentField = Regex("""^(?:本次)?(?:付款金额|支付金额|实付(?:金额)?|扣款金额)[：:\s]*[¥￥]?\s*\d""")
    private val namedPayment = Regex("""^(?:您|你)?向[^，,；;。\n]{1,48}?(?:支付|付款)了?\s*[¥￥]?\s*\d""")
    private val clauseBreak = Regex("""[，。；;\n]|,(?!\d{3}(?:[,.元]|$))""")

    fun blocksNotice(text: String) = excluded.any(text::contains) || offer.containsMatchIn(text) ||
        LedgerEvidence.unsettled(text) || LedgerEvidence.promotion(text)

    private val headingWords = (paid + received + specialHeadings + refundDone + sentTransfer + sentPacket + packetCredit).toSet()
    private val transferHeading = Regex("""已向[^\n，。]{1,48}转账(?:成功)?""")
    private val chatControls = setOf("发送", "聊天详情", "聊天记录", "输入消息", "发消息", "按住说话")

    // Some payment views expose one accessibility description for title and price.
    private val joinedReceipt = Regex("""^(支付成功|付款成功|支付完成|交易成功|转账成功|已收款|红包发送成功|红包领取成功|已存入零钱)[，,：:\s]*([￥¥]?\s*\d{1,10}(?:\.\d{1,2})?\s*元?)$""")
    private val spacedStatus = Regex("""\s+""")

    private fun screenFields(line: String): List<String> {
        if (line.length > 64) return listOf(line)
        val compact = line.replace(spacedStatus, "")
        if (compact in headingWords || compact in ownCredit || compact in chatControls ||
            compact in pendingCredit || compact in otherCredit) return listOf(compact)
        val match = joinedReceipt.matchEntire(line) ?: return listOf(line)
        val price = match.groupValues[2].trim()
        if (!amountOnly.matches(price) && !bareDecimal.matches(price)) return listOf(line)
        return listOf(match.groupValues[1], price)
    }

    fun onlyPrice(body: String): Long? {
        if (!amountOnly.matches(body.trim())) return null
        val groups = money.find(body)?.groupValues ?: return null
        return ledgerCents(groups[1].ifEmpty { groups[2] }.replace(",", ""))
    }

    fun parse(pkg: String, title: String, body: String, notification: Boolean): AutoLedgerReceipt? =
        assess(pkg, title, body, notification).receipt

    fun assess(pkg: String, title: String, body: String, notification: Boolean): LedgerDecision {
        val app = app(pkg) ?: return LedgerDecision(LedgerRejection.Source)
        if (title.length > 300 || body.length > 3_000) return LedgerDecision(LedgerRejection.Truncated)
        val rawLines = body.lineSequence().map { it.trim() }.filter { it.isNotBlank() }
            .let { if (notification) it else it.flatMap { line -> screenFields(line).asSequence() } }.take(81).toList()
        if (rawLines.size > 80) return LedgerDecision(LedgerRejection.Truncated)
        val alipayNotice = notification && app == "支付宝"
        if (notification) {
            // Only payment-service notices, never ordinary friend/group notifications.
            val titles = if (pkg == "com.tencent.mm") setOf("微信支付", "微信收款助手", "微信支付收款助手", "微信支付商家助手")
                else if (pkg == "com.sankuai.meituan") setOf("美团", "美团支付", "支付成功", "订单支付成功", "付款成功", "支付完成", "订单通知", "订单支付完成", "退款成功", "退款到账")
                else setOf("支付宝", "支付宝支付", "支付成功", "付款成功", "收钱到账", "收款到账",
                    "收款成功", "支付宝收款", "转账成功", "退款成功", "退款到账", "红包到账")
            if (title.trim() !in titles && !(alipayNotice && alipayTitle.matches(title.trim()))) return LedgerDecision(LedgerRejection.Source)
        } else {
            // Reject ordinary pages before running the payment clause parser.
            if (rawLines.any { it in chatControls }) return LedgerDecision(LedgerRejection.Source)
            if (rawLines.take(8).none { it in headingWords ||
                    (it.endsWith("的红包") && it.length <= 48) || transferHeading.matches(it) })
                return LedgerDecision(LedgerRejection.Incomplete)
        }

        val labelsWithNext = setOf("领取金额", "实收金额", "到账金额", "收款金额", "退款金额", "退回金额",
            "转账金额", "红包金额", "付款金额", "支付金额", "扣款金额", "实付金额", "商户名称", "收款方",
            "付款方", "商家", "收款人", "付款人", "订单名称", "商户", "转账对象", "支付方式")
        val raw = title + "\n" + rawLines.joinToString("\n")
        if (excluded.any(raw::contains) || LedgerEvidence.unsettled(raw)) return LedgerDecision(LedgerRejection.Excluded)
        val proof = LedgerEvidence.collect(rawLines)
        if (proof.ancillaryOnly) return LedgerDecision(LedgerRejection.Ancillary)
        if (proof.statements.size > 1) return LedgerDecision(LedgerRejection.Ambiguous)
        val settlement = proof.statements.singleOrNull()
        val lines = proof.lines.mapIndexed { i, line ->
            if (line.trimEnd('：', ':') in labelsWithNext && i + 1 < proof.lines.size)
                line.trimEnd('：', ':') + "：" + proof.lines[i + 1] else line
        }
        val text = title + "\n" + lines.joinToString("\n")
        fun has(words: List<String>) = words.any { text.contains(it) }
        if ((notification && offer.containsMatchIn(text)) || LedgerEvidence.promotion(text))
            return LedgerDecision(LedgerRejection.Excluded)
        val refund = text.contains("退款") || text.contains("退回")
        val packet = text.contains("红包")
        val directedTransfer = Regex("""已向[^\n，。]{1,48}转账""").containsMatchIn(text)
        val transfer = text.contains("转账") || (!packet && lines.any { it in specialHeadings.take(4) } && has(ownCredit))
        val special = refund || packet || transfer
        val pending = has(pendingCredit)
        val somebodyElse = has(otherCredit)
        val credited = has(ownCredit) || (!notification && pkg == "com.tencent.mm" &&
            (packet || transfer) && lines.any { it == "已存入你的零钱账户" || it == "已存入零钱账户" ||
                it == "已转入零钱" || it == "已转入你的零钱" || it == "已入账零钱" })
        val directed = if (alipayNotice && !special) directedPayment.find(text) else null
        // Never reclassify a mixed transfer, refund, pending or promotional
        // message as an ordinary purchase simply because one clause says 支出.
        if (settlement != null && (special || pending || somebodyElse))
            return LedgerDecision(LedgerRejection.Ambiguous)
        val explicitPaid = settlement?.kind == LedgerKind.Expense || has(paid) ||
            directed != null || (alipayNotice && text.contains("消费成功"))
        val debit = has(debitEvidence) || (!notification && pkg == "com.tencent.mm" &&
            lines.any { it == "转账成功" } && lines.any { it == "等待对方收款" || it == "对方待收款" })
        val income: Boolean
        val category: String
        when {
            refund -> {
                // Returned money must actually have arrived; don't count another person's refund.
                if (!has(refundDone) || somebodyElse || pending || text.contains("退还给对方") ||
                    text.contains("已退给对方") || text.contains("对方退款成功")) return LedgerDecision(LedgerRejection.Incomplete)
                if (!notification && !has(refundOwn) &&
                    lines.take(4).none { it == "退款成功" || it == "退款到账" || it == "退款已到账" }) return LedgerDecision(LedgerRejection.Incomplete)
                income = true
                category = "退款/退回"
            }
            packet -> {
                val incoming = !pending && !somebodyElse && (credited ||
                    (notification && has(packetCredit)))
                val outgoing = !incoming && (has(sentPacket) ||
                    (debit && (notification || lines.take(4).any { it == "支付成功" || it == "付款成功" })))
                if (incoming == outgoing) return LedgerDecision(LedgerRejection.Incomplete)
                income = incoming
                category = if (income) "收到红包" else "发出红包"
            }
            transfer -> {
                val incoming = !pending && !somebodyElse && (credited ||
                    has(received) || (notification && text.contains("转账到账")))
                val outgoing = !incoming && (has(sentTransfer) && (debit || directedTransfer || (pkg == "com.tencent.mm" && text.contains("转账成功") && ledgerPayment(text).isNotBlank())) ||
                    (explicitPaid && (text.contains("收款方") || text.contains("收款人") || text.contains("转给"))))
                if (incoming == outgoing) return LedgerDecision(LedgerRejection.Incomplete)
                income = incoming
                category = if (income) "转账收入" else "转账支出"
            }
            else -> {
                val out = explicitPaid || (notification && pkg == "com.tencent.mm" &&
                    text.contains("微信支付凭证") && text.contains("付款金额"))
                val incoming = !pending && !somebodyElse &&
                    (has(received) || settlement?.kind == LedgerKind.Income)
                if (out && incoming) return LedgerDecision(LedgerRejection.Ambiguous)
                if (!out && !incoming) return LedgerDecision(LedgerRejection.Incomplete)
                income = incoming
                category = ""
            }
        }

        // A coupon, remaining balance or original price is never the settled amount.
        val amountText = if (alipayNotice) nonSaleAmount.replace(text, "") else text
        val amounts = money.findAll(amountText).mapNotNull {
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
        val fields = if (alipayNotice) amountText.split(clauseBreak).map(String::trim) else lines
        val labeled = fields.mapNotNull { line ->
            val m = labeledAmount.matchEntire(line) ?: return@mapNotNull null
            if (m.groupValues[1] !in labels) null else ledgerCents(m.groupValues[2].replace(",", ""))
        }.distinct()
        if (!notification && settlement == null && labeled.isEmpty() && lines.none {
                amountOnly.matches(it) || bareDecimal.matches(it) || (special && bareAmount.matches(it))
            }) return LedgerDecision(LedgerRejection.Incomplete)
        // A success title alone must not turn a promotional or balance amount
        // into spending. Require an actual price line or a settled amount field.
        if (alipayNotice && !income && !special && directed == null && settlement == null && labeled.isEmpty() &&
            fields.none { part ->
                amountOnly.matches(part) || paymentField.containsMatchIn(part) ||
                    namedPayment.containsMatchIn(part) || directedPayment.containsMatchIn(part) ||
                    ((paid.any(part::contains) || part.contains("消费成功")) && money.containsMatchIn(part))
            }) return LedgerDecision(LedgerRejection.Incomplete)
        val candidates = (amounts + if (!notification) lines.filter { bareDecimal.matches(it) || (special && bareAmount.matches(it)) }
            .mapNotNull { ledgerCents(it.replace(",", "")) } else emptyList()).distinct()
        // A personal claim amount can differ from the group's total; an explicit
        // refund amount can differ from the original purchase. Never guess otherwise.
        val cents = if (labeled.isNotEmpty() && (category == "收到红包" || category == "退款/退回" ||
            pkg == "com.sankuai.meituan")) labeled.singleOrNull()
        else (candidates + labeled).distinct().singleOrNull()
        if (cents == null || (settlement != null && cents != settlement.cents))
            return LedgerDecision(LedgerRejection.Ambiguous)
        // An order title remains useful for display/category, not as a merchant conflict.
        val counterparty = lines.firstNotNullOfOrNull { merchantLine.matchEntire(it)?.groupValues?.get(1) }
            ?: inlineMerchant.find(text)?.groupValues?.get(1)
            ?: transferMerchant.find(text)?.groupValues?.get(1)
            ?: directed?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        val orderTitle = if (counterparty == null) lines.firstNotNullOfOrNull {
            orderName.matchEntire(it)?.groupValues?.get(1)
        } else null
        val merchant = LedgerIdentity.merchant(counterparty ?: orderTitle.orEmpty())
            .takeIf { it.none(Char::isISOControl) && it.length <= 48 }.orEmpty()
        val finalCategory = category.ifBlank {
            if (income) "其他收入" else when {
                listOf("餐厅", "奶茶", "咖啡", "蜜雪冰城", "麦当劳", "肯德基", "外卖", "饭店").any { merchant.contains(it) } -> "餐饮"
                listOf("地铁", "公交", "滴滴", "出租车", "铁路").any { merchant.contains(it) } -> "交通"
                listOf("超市", "便利店", "百货", "商城", "购物").any { merchant.contains(it) } -> "购物"
                pkg == "com.sankuai.meituan" && (text.contains("外卖") || text.contains("餐饮")) -> "餐饮"
                else -> "其他"
            }
        }
        return LedgerDecision(AutoLedgerReceipt(app, if (income) LedgerKind.Income else LedgerKind.Expense, cents, merchant, finalCategory,
            payment = ledgerPayment(text), cardLast4 = ledgerCard(text), orderTitle = orderTitle != null,
            reference = if (!income && raw.length < 3000 && rawLines.size < 80) LedgerIdentity.digest(app, raw, bank = false) else ""))
    }
}

internal object AutoLedger {
    private data class Pending(val context: Context, val receipt: AutoLedgerReceipt, val source: String,
        val key: String, val at: Long, val epoch: LedgerStore.AutoEpoch, val evidenceOnly: Boolean = false, val noticeId: String = "",
        val recoveryStart: Long? = null)
    private val queue = Channel<Pending>(64)
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var screenEpoch = LedgerStore.autoEpoch
    private var screenSignature: String? = null
    private var screenKey: String? = null
    private var screenAt = 0L
    private var screenLeftAt: Long? = null
    private var screenReference = ""
    private var screenMerchant = ""
    private var screenCard = ""
    private var screenPayment = ""
    private var screenQueued = false
    val lastStatus = kotlinx.coroutines.flow.MutableStateFlow("尚未收到支付凭证")
    private var lastPendingKey: String? = null
    private var lastScreenStatusAt = 0L

    init {
        worker.launch { for (p in queue) persist(p) }
    }
    private fun persist(p: Pending) {
        runCatching {
            val store = LedgerStore(p.context)
            val inserted = if (p.evidenceOnly)
                store.completeScreenEvidence(p.receipt, p.key, p.at, liveFrame = true, epoch = p.epoch)
            else store.recordAuto(p.receipt, p.source, p.key, p.at, p.noticeId, p.recoveryStart, p.epoch)
            if (p.epoch !== LedgerStore.autoEpoch) return
            if (inserted) {
                val direction = if (p.receipt.kind == LedgerKind.Income) "收入" else "支出"
                val amount = java.math.BigDecimal.valueOf(p.receipt.cents, 2).toPlainString()
                lastStatus.value = "${p.receipt.app} · 已记账 · $direction ¥$amount · ${p.receipt.category}"
                AutoLedgerReviewPopup.request(p.context)
            } else if (!p.evidenceOnly && p.recoveryStart == null && enabled(p.context)) {
                lastStatus.value = "${p.receipt.app} · 已核对，重复凭证未再次入账"
            }
        }.onFailure {
            if (p.epoch !== LedgerStore.autoEpoch) return
            lastStatus.value = "自动记账保存失败，请检查账本"
            android.util.Log.w("AutoLedger", "Automatic ledger write failed: " + it.javaClass.simpleName)
        }
    }
    // Only newly received, system-delivered SMS; never read historical inbox.
    fun sms(context: Context, sender: String, body: String, at: Long,
            epoch: LedgerStore.AutoEpoch = LedgerStore.autoEpoch, done: () -> Unit) {
        worker.launch {
            try {
                if (epoch !== LedgerStore.autoEpoch || !enabled(context)) return@launch
                val receipt = BankLedgerParser.parse("com.android.mms", sender, body) ?: return@launch
                val id = MessageDigest.getInstance("SHA-256")
                    .digest(("$sender|$at|$body").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                persist(Pending(context.applicationContext, receipt, "bank_sms_direct", "sms:" + id, at, epoch))
            } finally { done() }
        }
    }
    fun enabled(context: Context) = LedgerStore(context).autoEnabled()
    @Synchronized fun leavePaymentScreen() = markLeft(System.currentTimeMillis())

    // Start the grace period on the FIRST departure, not the last receipt frame.
    // There may be no further events until a wholly new payment several minutes later.
    private fun markLeft(at: Long) {
        if (screenKey != null && screenLeftAt == null) screenLeftAt = at
    }

    private fun returnedLater(at: Long) = screenLeftAt?.let { at - it !in 0L..2_000L } == true

    enum class ScreenRead { Receipt, Incomplete, Retry }

    /** Refresh receipt continuity without re-parsing a recently verified, identical frame. */
    @Synchronized fun repeatScreen(receipt: Boolean, at: Long): Boolean {
        if (screenEpoch !== LedgerStore.autoEpoch) return false
        if (!receipt) {
            markLeft(at)
            return true
        }
        if (screenKey == null || !screenQueued || returnedLater(at)) return false
        screenLeftAt = null
        return true
    }

    @Synchronized fun screen(context: Context, pkg: String, text: String, at: Long,
                             epoch: LedgerStore.AutoEpoch = LedgerStore.autoEpoch): ScreenRead {
        if (epoch !== LedgerStore.autoEpoch) return ScreenRead.Retry
        val active = enabled(context)
        if (!active || screenEpoch !== epoch) {
            screenEpoch = epoch
            screenSignature = null; screenKey = null; screenQueued = false; screenLeftAt = null
            screenMerchant = ""; screenCard = ""; screenPayment = ""; screenReference = ""
            lastScreenStatusAt = 0L
            if (!active) return ScreenRead.Retry
        }
        val decision = AutoLedgerParser.assess(pkg, "", text, false)
        val receipt = decision.receipt
        if (receipt == null) {
            if (at - lastScreenStatusAt > 5_000L && hasLedgerHint(text)) {
                lastScreenStatusAt = at
                lastStatus.value = "${AutoLedgerParser.app(pkg)} · 已读取页面，${decision.reason?.label}"
            }
            markLeft(at); return ScreenRead.Incomplete
        }
        // A late shop label may refine 其他 → 餐饮 without changing the transaction.
        val type = ledgerEventType(receipt.category)
        val signature = "$pkg|${receipt.kind}|${receipt.cents}|$type"
        val merchant = if (receipt.orderTitle) "" else LedgerIdentity.counterparty(receipt.merchant)
        val sameReference = receipt.reference.isNotBlank() && screenReference == receipt.reference
        val differentShop = screenMerchant.isNotBlank() && merchant.isNotBlank() && screenMerchant != merchant
        if (screenSignature != signature || screenKey == null ||
            LedgerIdentity.conflict(screenReference, receipt.reference) ||
            (!sameReference && returnedLater(at)) ||
            (differentShop && (!sameReference || receipt.reference.startsWith("order1:"))) ||
            (screenCard.isNotBlank() && receipt.cardLast4.isNotBlank() && screenCard != receipt.cardLast4) ||
            AutoLedgerMergePolicy.differentPayment(screenPayment, receipt.payment)) {
            screenSignature = signature
            screenKey = "s:" + UUID.randomUUID().toString()
            screenAt = at
            screenQueued = false
            screenMerchant = ""
            screenCard = ""
            screenPayment = ""
            screenReference = ""
        }
        screenLeftAt = null
        val key = screenKey ?: return ScreenRead.Retry
        if (screenQueued && ((screenMerchant.isBlank() && merchant.isNotEmpty()) ||
                (screenCard.isBlank() && receipt.cardLast4.isNotBlank()) ||
                (screenPayment.isBlank() && receipt.payment.isNotBlank()) ||
                (screenReference.isEmpty() && receipt.reference.isNotEmpty()))) {
            val supplement = Pending(context.applicationContext, receipt, "screen", key, screenAt, epoch, evidenceOnly = true)
            if (!queue.trySend(supplement).isSuccess) return ScreenRead.Retry
        }
        if (screenReference.isEmpty()) screenReference = receipt.reference
        if (merchant.isNotBlank()) screenMerchant = merchant
        if (receipt.cardLast4.isNotBlank()) screenCard = receipt.cardLast4
        if (receipt.payment.isNotBlank()) screenPayment = receipt.payment
        if (!screenQueued) {
            screenQueued = queue.trySend(Pending(context.applicationContext, receipt, "screen", key, screenAt, epoch)).isSuccess
            lastStatus.value = if (screenQueued) "${receipt.app} · 已识别，正在保存" else "记账队列繁忙，等待重试"
        }
        return if (screenQueued) ScreenRead.Receipt else ScreenRead.Retry
    }
    /** Each view must prove its own payment. Never append unrelated rows or pair a
     * success from one message with the price in another. Return true for bank
     * receipts, including conflicting ones, to keep them out of the general feed. */
    @Synchronized fun notification(context: Context, pkg: String, title: String, text: String, key: String,
                                   at: Long, expanded: String = "", latest: String = "",
                                   eventAt: Long = 0L, summary: Boolean = false, multiple: Boolean = false,
                                   recoveryStart: Long? = null, epoch: LedgerStore.AutoEpoch = LedgerStore.autoEpoch): Boolean {
        val bank = BankLedgerParser.mayRead(pkg)
        val current = expanded.ifBlank { text.ifBlank { latest } }.take(3000)
        if (summary || epoch !== LedgerStore.autoEpoch || !enabled(context))
            return bank && BankLedgerParser.privateNotice(pkg, title, current, text)
        // Inbox summaries may repeat a previous transaction: only its latest
        // row is current. Never let older lines supply a missing result or price.
        val views = if (multiple) listOf(latest.take(3001)) else
            listOf(expanded, text, latest).filter(String::isNotBlank).map { it.take(3001) }.distinct()
                .ifEmpty { listOf("") }
        val parsed = views.map { body ->
            if (!bank) AutoLedgerParser.assess(pkg, title, body, true)
            else BankLedgerParser.assess(pkg, title, body)
        }
        val receipts = parsed.mapNotNull { it.receipt }
        val conflict = receipts.isNotEmpty() && (views.indices.any { i ->
            val view = views[i]
            parsed[i].receipt == null && parsed[i].reason != LedgerRejection.Ancillary && (
                parsed[i].reason in setOf(LedgerRejection.Ambiguous, LedgerRejection.Truncated) ||
                (if (bank) BankLedgerParser.blocks(view) else AutoLedgerParser.blocksNotice(view)) ||
                    (competingAmount.containsMatchIn(view) && AutoLedgerParser.onlyPrice(view) != receipts.first().cents))
        } || receipts.size > 1 && receipts.any { a -> receipts.any { b -> a !== b && contradict(a, b) } })
        // Each accepted view already proves the payment on its own. Keep the card
        // and payment evidence even when only the compact view supplies them.
        val primary = receipts.firstOrNull { it.reference.isNotBlank() } ?: receipts.firstOrNull()
        val receipt = if (conflict || primary == null) null else if (receipts.size == 1) primary else primary.copy(
            category = receipts.firstOrNull { ledgerEventType(it.category).isNotBlank() }?.category ?: primary.category,
            cardLast4 = receipts.firstOrNull { it.cardLast4.isNotBlank() }?.cardLast4.orEmpty(),
            payment = receipts.firstOrNull { it.payment.isNotBlank() }?.payment.orEmpty(),
            walletHint = receipts.firstOrNull { it.walletHint.isNotBlank() }?.walletHint.orEmpty())
        if (receipt == null) {
            if (bank) return receipts.isNotEmpty() || parsed.any { it.reason == LedgerRejection.Excluded } ||
                (multiple && BankLedgerParser.privateNotice(pkg, title, current, text))
            if (recoveryStart != null) return false // Do not replay old hints on reconnect.
            val hint = AutoLedgerParser.pendingNotice(pkg, title, current)
            if (hint != null) {
                val token = "$key|$at"
                if (lastPendingKey != token) {
                    lastPendingKey = token
                    lastStatus.value = "微信 · $hint"
                }
            } else if (hasLedgerHint(title) || views.any(::hasLedgerHint)) {
                val reason = if (conflict) LedgerRejection.Conflict else
                    parsed.firstNotNullOfOrNull { it.reason?.takeUnless { r -> r == LedgerRejection.Incomplete } }
                        ?: LedgerRejection.Incomplete
                lastStatus.value = "${AutoLedgerParser.app(pkg)} · 收到通知，${reason.label}，未记账"
            }
            return false
        }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        // The Android key can be reused for another purchase. Only a stable, non-zero
        // event timestamp can identify an update across different post times.
        val noticeId = if (eventAt > 0) digest("$pkg|$key|$eventAt") else ""
        val queued = queue.trySend(Pending(context.applicationContext, receipt,
            if (bank) BankLedgerParser.source(pkg) else "notification", "n:" + digest("$key|$at"), at,
            epoch, noticeId = noticeId, recoveryStart = recoveryStart)).isSuccess
        if (recoveryStart != null && queued) return bank
        lastStatus.value = if (queued) "${receipt.app} · 已识别通知，正在保存" else "记账队列繁忙，通知未入账"
        return bank
    }

    private fun contradict(a: AutoLedgerReceipt, b: AutoLedgerReceipt): Boolean {
        fun different(x: String, y: String) = x.isNotBlank() && y.isNotBlank() && x != y
        return a.kind != b.kind || a.cents != b.cents || LedgerIdentity.conflict(a.reference, b.reference) ||
            different(ledgerEventType(a.category), ledgerEventType(b.category)) ||
            different(a.cardLast4, b.cardLast4) || different(a.payment, b.payment) || different(a.walletHint, b.walletHint) ||
            (!a.orderTitle && !b.orderTitle &&
                different(LedgerIdentity.counterparty(a.merchant), LedgerIdentity.counterparty(b.merchant)))
    }

    private val ledgerHints = listOf("转账", "红包", "收款", "支付", "付款", "交易", "支出", "收入", "扣款", "退款")
    private fun hasLedgerHint(text: String) = ledgerHints.any(text::contains)
    private val competingAmount = Regex("""[¥￥]\s*\d|\d\s*元|(?:付款|支付|扣款|实付|转账|红包|退款)金额[：:\s]+\d""")
}

/** Explicitly authorized incoming SMS only. Android verifies the broadcast sender. */
class AutoLedgerSmsReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val epoch = LedgerStore.autoEpoch
        if (intent.action != android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION ||
            !AutoLedger.enabled(context)) return
        val messages = android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return
        val sender = messages.first().originatingAddress ?: return
        if (messages.any { it.originatingAddress != sender }) return
        val body = messages.joinToString("") { it.messageBody.orEmpty() }.take(3001)
        val at = messages.first().timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        val pending = goAsync()
        AutoLedger.sms(context.applicationContext, sender, body, at, epoch) { pending.finish() }
    }
}
