package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.ModelConnection

internal object MemoryModelRuntime {
    private var prefs: android.content.SharedPreferences? = null
    private data class EmbeddingFailure(val connection: ModelConnection, val count: Int, val until: Long)
    private var embeddingFailure: EmbeddingFailure? = null

    internal fun embeddingRetryDelayMs(failures: Int): Long =
        (60_000L * (1L shl (failures - 1).coerceIn(0, 4))).coerceAtMost(15L * 60_000L)

    @Synchronized
    fun embeddingBackoffMillis(connection: ModelConnection): Long =
        embeddingFailure?.takeIf { it.connection == connection }?.let {
            (it.until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
        } ?: 0L

    @Synchronized
    fun noteEmbeddingFailure(connection: ModelConnection) {
        if (embeddingConnection() != connection) return
        val count = ((embeddingFailure?.takeIf { it.connection == connection }?.count ?: 0) + 1).coerceAtMost(5)
        embeddingFailure = EmbeddingFailure(connection, count,
            android.os.SystemClock.elapsedRealtime() + embeddingRetryDelayMs(count))
    }

    @Synchronized
    fun noteEmbeddingSuccess(connection: ModelConnection) {
        if (embeddingFailure?.connection == connection) embeddingFailure = null
    }

    fun validEmbeddingBatch(vectors: List<FloatArray>?, expected: Int): Boolean =
        vectors != null && expected > 0 && vectors.size == expected &&
            vectors.first().size in 1..16_384 && vectors.all { vector ->
                vector.size == vectors.first().size && vector.all { it.isFinite() } && vector.any { it != 0f }
            }

    fun initialize(context: Context) {
        val application = context.applicationContext
        prefs = application.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
        MemoryEmbeddingIndex.initialize(application)
        MemoryVectorCalibrationStore.initialize(application)
        MemoryValidityStore.initialize(application)
        MemorySupersessionAutomation.initialize(application)
        MemoryEmbeddingLifecycle.initialize(application)
    }

    fun vectorEnabled(): Boolean = prefs?.getBoolean("memory_vector_enabled", false) == true
    fun rerankEnabled(): Boolean = prefs?.getBoolean("memory_rerank_enabled", false) == true
    fun embeddingConnection(): ModelConnection? = connection("memory_embedding")
    fun rerankConnection(): ModelConnection? = connection("memory_rerank")
    fun extractionConnection(): ModelConnection? = connection("memory_extract")

    private fun connection(prefix: String): ModelConnection? {
        val settings = prefs ?: return null
        val baseUrl = settings.getString("${prefix}_url", "").orEmpty().trim().trimEnd('/')
        val apiKey = settings.getString("${prefix}_key", "").orEmpty().trim()
        val model = settings.getString("${prefix}_model", "").orEmpty().trim()
        return if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) null else ModelConnection(baseUrl, apiKey, model)
    }
}
