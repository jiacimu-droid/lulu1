package com.jiacimu.lulu

/** A decision holds a receipt OR a non-sensitive reason, never the source text. */
internal class LedgerDecision private constructor(val receipt: AutoLedgerReceipt?, val reason: LedgerRejection?) {
    constructor(receipt: AutoLedgerReceipt) : this(receipt, null)
    constructor(reason: LedgerRejection) : this(null, reason)
}

internal enum class LedgerRejection(val label: String) {
    Source("不是支付服务凭证"),
    Excluded("不是已结算交易或含风险字段"),
    Ancillary("只有优惠、余额或原价"),
    Incomplete("未确认支付或到账"),
    Ambiguous("无法确认唯一交易金额或方向"),
    Conflict("各栏凭证不一致"),
    Truncated("凭证过长，无法核实完整内容"),
}

/**
 * One authorized view, one proof. A payment assertion binds its amount and
 * direction together. A benefit can be ignored only as a whole, separate
 * clause. Unknown prices remain visible to the ambiguity checks.
 *
 * Transient only; never put these clauses into a log, a queue or storage.
 */
internal class LedgerEvidence private constructor(
    val lines: List<String>,
    val statements: List<Settlement>,
    val ancillaryOnly: Boolean,
) {
    data class Settlement(val kind: LedgerKind, val cents: Long)

    companion object {
        private val separator = Regex("""[，。；;！!]|,(?!\d{3}(?:[,.元]|$))""")
        private const val number = """[0-9]{1,10}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?"""
        private const val direction = """支出|收入|扣款|消费|收款|入账"""
        private const val subject = """(?:你|您)(?:的账户)?(?:有|新增|产生|发生)了?一笔"""
        private const val price = """(?:人民币|[¥￥])?($number)元"""
        private val byPrice = Regex("""$subject$price(?:的)?($direction)""")
        private val byDirection = Regex("""$subject($direction)(?:金额)?[：:]?$price""")
        private const val coupon = """(?:话费券|优惠券|立减券|代金券|抵扣券|满减券|折扣券|购物券|外卖券)"""
        private val benefit = Regex("""(?:点击|立即|点此|戳此|去|可)?领(?:取)?(?:最高|至多)?$price$coupon""")
        private val unboundBenefit = Regex("""元\s*的?\s*$coupon|成功后可领|完成后可领|仅需.+元(?:即可|可获)""")
        private val notFinal = Regex("""未入账|未到账|待入账|待到账|预计到账|预约扣款|预授权|交易处理中|付款处理中|扣款处理中|待核实|需确认|待处理""")
        fun promotion(text: String) = unboundBenefit.containsMatchIn(text)
        fun unsettled(text: String) = notFinal.containsMatchIn(text)
        private val sideField = Regex(
            """(?:[你您]的?)?(?:账户余额|可用余额|余额|原价|原订单金额|已优惠|优惠金额|已节省|已减免|已立减)[：:为]?(?:$price|[¥￥]$number)"""
        )

        private fun settlement(clause: String): Settlement? {
            val first = byPrice.matchEntire(clause)
            val match = first ?: byDirection.matchEntire(clause) ?: return null
            val cents = ledgerCents(match.groupValues[if (first != null) 1 else 2].replace(",", "")) ?: return null
            val name = match.groupValues[if (first != null) 2 else 1]
            val kind = if (name == "支出" || name == "扣款" || name == "消费") LedgerKind.Expense else LedgerKind.Income
            return Settlement(kind, cents)
        }

        fun collect(lines: List<String>): LedgerEvidence {
            val statements = mutableListOf<Settlement>()
            var removed = false
            val kept = lines.mapNotNull { line ->
                if ('元' !in line && '¥' !in line && '￥' !in line) return@mapNotNull line
                val parts = line.split(separator)
                val residue = parts.filter { part ->
                    val compact = part.trim().filterNot(Char::isWhitespace)
                    if (benefit.matches(compact) || sideField.matches(compact)) {
                        removed = true
                        false
                    } else {
                        settlement(compact)?.let(statements::add)
                        true
                    }
                }
                if (residue.size == parts.size) line else
                    residue.filter(String::isNotBlank).joinToString("，").takeIf(String::isNotBlank)
            }
            return LedgerEvidence(kept, statements.distinct(), removed && kept.isEmpty())
        }
    }
}
