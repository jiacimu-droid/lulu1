package com.jiacimu.lulu.data

/** Lets the old turn keep its factual result without publishing a stale interpretation. */
internal object VirtualPhoneTurnHandoff {
    fun receiptOnly(
        ordinaryTurn: Boolean,
        primaryTool: String,
        hasOrderedSteps: Boolean,
        ownerSuperseded: Boolean,
    ): Boolean = ordinaryTurn && primaryTool == "background_phone" && !hasOrderedSteps && ownerSuperseded
}
