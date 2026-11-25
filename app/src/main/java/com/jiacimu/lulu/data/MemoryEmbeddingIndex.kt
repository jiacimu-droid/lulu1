package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.ModelConnection
import com.jiacimu.lulu.core.MemoryEntry
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Persistent local cache for memory embeddings.
 *
 * V3 stores independent searchable facets under a hashed memory-id directory. Deletion is a real lifecycle
 * operation instead of merely making an orphaned vector unreachable. Model identity + content
 * identity remain part of the key, so edits/model changes cannot reuse stale semantics.
 */
internal object MemoryEmbeddingIndex {
    private const val DIRECTORY = "memory_embedding_index_v2"
    private const val LEGACY_DIRECTORY = "memory_embedding_index_v1"
    private const val FACET_DIRECTORY = "memory_embedding_facets_v3"
    private const val MAX_VECTOR_DIMENSIONS = 16_384

    private var directory: File? = null
    private var facetsDirectory: File? = null
    private val lock = Any()

    fun initialize(context: Context) {
        synchronized(lock) {
            val root = context.applicationContext.filesDir
            val target = File(root, DIRECTORY)
            // App/test contexts may be recreated while this singleton survives.
            // Do not keep writing to a stale (or deleted) cache directory.
            if (directory == target && target.isDirectory && facetsDirectory?.isDirectory == true) return
            // V1 filenames did not retain any reversible memory identity, so they could not be
            // removed when a source memory was deleted. Drop that cache once during V2 migration.
            runCatching { File(root, LEGACY_DIRECTORY).deleteRecursively() }
            target.mkdirs()
            directory = target
            facetsDirectory = File(root, FACET_DIRECTORY).also { it.mkdirs() }
        }
    }

    data class Document(val key: String, val text: String, val exactExcerpt: String? = null)

    /** Metadata is a retrieval hint, not a new fact. Atomic extracted memories
     * get one vector; long legacy/manual entries also get overlapping views. */
    fun documents(connection: ModelConnection, memory: MemoryEntry): List<Document> {
        val metadata = listOf(memory.subject, memory.slot, memory.sceneKey)
            .filter(String::isNotBlank).distinct().joinToString("；")
        val body = memory.content
        val views = buildList {
            add(null to (if (body.length <= 2400) body else body.take(1200) + "\n" + body.takeLast(1200)))
            if (body.length > 650) {
                val last = (body.length - 600).coerceAtLeast(0)
                val starts = (0..last step 480).toList().let { (it + last).distinct() }
                val selected = if (starts.size <= 8) starts else
                    (0..7).map { starts[it * (starts.size - 1) / 7] }
                selected.forEach { start -> add(start to body.substring(start, minOf(start + 600, body.length))) }
            }
        }.filter { it.second.isNotBlank() }.distinctBy { it.second }
        return views.mapIndexed { index, (start, view) ->
            val text = if (metadata.isBlank()) view else "$metadata\n$view"
            val excerpt = start?.let { "【记忆原文片段字符${it + 1}-${it + view.length}/${body.length}；其余未注入】$view" }
            Document("v3|${connection.baseUrl.trimEnd('/')}|${connection.model}|${memory.id}|$index|${sha256(text)}", text, excerpt)
        }
    }

    fun key(connection: ModelConnection, memory: MemoryEntry): String =
        documents(connection, memory).first().key

    fun legacyKey(connection: ModelConnection, memory: MemoryEntry): String = buildString {
        append(connection.baseUrl.trimEnd('/'))
        append('|')
        append(connection.model)
        append('|')
        append(memory.id)
        append('|')
        append(memory.content.length)
        append('|')
        append(memory.content.hashCode())
    }

    fun get(key: String, memoryId: String): FloatArray? = synchronized(lock) {
        val file = fileFor(key, memoryId)?.takeIf(File::isFile)
            ?: legacyFileFor(key, memoryId)?.takeIf(File::isFile) ?: return@synchronized null
        val vector = runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val size = input.readInt()
                require(size in 1..MAX_VECTOR_DIMENSIONS)
                FloatArray(size) { input.readFloat() }.also { vector ->
                    require(vector.all { it.isFinite() } && vector.any { it != 0f })
                }
            }
        }.getOrNull()
        if (vector == null) {
            file.delete()
        } else {
            // Durable active facets are not LRU-evicted; avoid rewriting
            // filesystem metadata on every recall.
            Unit
        }
        vector
    }

    fun put(key: String, memoryId: String, vector: FloatArray) {
        if (memoryId.isBlank() || vector.isEmpty() || vector.size > MAX_VECTOR_DIMENSIONS ||
            vector.any { !it.isFinite() } || vector.none { it != 0f }) return
        synchronized(lock) {
            val target = fileFor(key, memoryId) ?: return
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            val saved = runCatching {
                DataOutputStream(temp.outputStream().buffered()).use { output ->
                    output.writeInt(vector.size)
                    vector.forEach(output::writeFloat)
                }
                if (target.exists() && !target.delete()) error("无法替换旧向量")
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                true
            }.getOrDefault(false)
            if (!saved) temp.delete()

        }
    }

    fun removeMemory(memoryId: String) {
        if (memoryId.isBlank()) return
        synchronized(lock) {
            facetsDirectory?.let { File(it, memoryPrefix(memoryId)).deleteRecursively() }
            val root = directory ?: return
            val prefix = memoryPrefix(memoryId)
            root.listFiles { file -> file.isFile && file.name.startsWith(prefix) }
                ?.forEach(File::delete)
        }
    }

    /** Existence check avoids loading every vector during each background scan. */
    fun has(key: String, memoryId: String): Boolean = synchronized(lock) {
        fileFor(key, memoryId)?.let { it.isFile && it.length() >= 8 } == true
    }

    fun hasLegacy(key: String, memoryId: String): Boolean = synchronized(lock) {
        legacyFileFor(key, memoryId)?.let { it.isFile && it.length() >= 8 } == true
    }

    /** Drop obsolete model/content facets only after the new set is durable. */
    fun retain(memoryId: String, keys: Set<String>) = synchronized(lock) {
        val keep = keys.mapTo(hashSetOf()) { "${sha256(it)}.vec" }
        facetsDirectory?.let { File(it, memoryPrefix(memoryId)).listFiles() }
            ?.filter { it.isFile && it.name !in keep }?.forEach(File::delete)
        // The flat legacy cache is retained as a temporary migration fallback.
        // Explicit memory deletion removes it; normal scans need no global directory walk.
        Unit
    }

    private fun fileFor(key: String, memoryId: String): File? {
        val root = facetsDirectory ?: return null
        return File(File(root, memoryPrefix(memoryId)), "${sha256(key)}.vec")
    }

    private fun legacyFileFor(key: String, memoryId: String): File? {
        val root = directory ?: return null
        return File(root, "${memoryPrefix(memoryId)}${sha256(key)}.vec")
    }

    private fun memoryPrefix(memoryId: String): String = "mem_${sha256(memoryId).take(20)}_"

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
