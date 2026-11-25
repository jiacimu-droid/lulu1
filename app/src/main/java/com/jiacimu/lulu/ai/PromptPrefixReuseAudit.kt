package com.jiacimu.lulu.ai

import java.security.MessageDigest

/**
 * Local observation only. No cache warm-up request, no saved prompt text,
 * no claim that Google reused tokens. Scope does not imply the same API key.
 * Only compare full-context successful requests for one actor/model/address.
 */
internal object PromptPrefixReuseAudit {
    private const val MAX_SCOPES = 24
    private data class Section(val digest: String, val bytes: Int)
    private data class Previous(val startedAt: Long, val sections: List<Section>)
    data class Comparison(val sharedBytes: Long, val gapMillis: Long, val firstChangedSection: String)
    private val previous = LinkedHashMap<List<String>, Previous>(MAX_SCOPES, 0.75f, true)

    @Synchronized fun observe(
        scope: List<String>,
        sections: List<Pair<String, String>>,
        startedAt: Long,
    ): Comparison? {
        val nonblank = sections.filter { it.second.isNotBlank() }
        val current = nonblank.map { (_, content) ->
            val bytes = content.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            Section(digest, bytes.size)
        }
        val prior = previous[scope]
        // Requests may complete out of order. Never replace a newer observation.
        if (prior != null && startedAt <= prior.startedAt) return null
        previous[scope.toList()] = Previous(startedAt, current)
        while (previous.size > MAX_SCOPES) {
            val iterator = previous.entries.iterator()
            iterator.next()
            iterator.remove()
        }
        if (prior == null) return null
        var shared = 0L
        var index = 0
        while (index < minOf(prior.sections.size, current.size) &&
            prior.sections[index] == current[index]) {
            if (index > 0) shared += 2 // exact system join delimiter
            shared += current[index].bytes
            index++
        }
        // Only stable application-defined labels; never put section text/digests in diagnostics.
        val firstChanged = when {
            index < current.size -> nonblank[index].first
            index < prior.sections.size -> "上一请求有额外系统栏目"
            else -> ""
        }
        return Comparison(shared, (startedAt - prior.startedAt) / 1_000_000L, firstChanged)
    }
}
