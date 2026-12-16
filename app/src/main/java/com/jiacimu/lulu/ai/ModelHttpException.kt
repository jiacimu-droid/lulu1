package com.jiacimu.lulu.ai

internal class ModelHttpException(
    val status: Int,
    message: String,
    val providerCode: String = "",
    val providerReason: String = "",
    val keyRotationExhausted: Boolean = false,
) : IllegalStateException(message) {
    internal var verifiedLocalAcpPreparationFailure: Boolean = false
        private set

    internal fun verifiedLocalAcpPreparationFailureWithReceipt(receipt: String): ModelHttpException =
        ModelHttpException(status, receipt, providerCode, providerReason, keyRotationExhausted).also {
            it.verifiedLocalAcpPreparationFailure = true
        }
}
