package com.jiacimu.lulu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class ElevenLabsVoice(val id: String, val name: String, val category: String) {
    val isDefault: Boolean get() = category == "premade"

    val groupLabel: String get() = when (category) {
        "premade" -> "官方预设"
        "cloned", "professional", "generated" -> "自建声线"
        "shared", "community" -> "社区声线"
        else -> ""
    }
}

/** Read-only account inventory. Never changes the configured TTS voice or synthesizes a sample. */
internal class ElevenLabsVoiceCatalog(
    private val endpoint: HttpUrl,
    private val client: OkHttpClient,
) {
    companion object {
        val account = ElevenLabsVoiceCatalog(
            "https://api.elevenlabs.io/v2/voices".toHttpUrl(),
            OkHttpClient.Builder()
                .followRedirects(false) // Never forward the workspace key to another host.
                .callTimeout(12, TimeUnit.SECONDS)
                .build(),
        )
    }
    private val lock = Mutex()
    private data class Snapshot(val fingerprint: String, val loadedAt: Long, val voices: List<ElevenLabsVoice>)
    private var snapshot: Snapshot? = null

    suspend fun load(apiKey: String, refresh: Boolean): List<ElevenLabsVoice> {
        val key = apiKey.trim()
        require(key.isNotEmpty())
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return lock.withLock {
            val previous = snapshot?.takeIf { it.fingerprint == fingerprint }
            if (!refresh && previous != null &&
                System.nanoTime() - previous.loadedAt < TimeUnit.MINUTES.toNanos(3)
            ) return@withLock previous.voices

            val voices = withTimeoutOrNull(35_000) {
                withContext(Dispatchers.IO) {
                    allVoices { token ->
                        val url = endpoint.newBuilder().addQueryParameter("page_size", "100")
                            .addQueryParameter("include_total_count", "false")
                            .apply { token?.let { addQueryParameter("next_page_token", it) } }
                            .build()
                        val request = Request.Builder().url(url).header("xi-api-key", key).build()
                        client.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) throw VoiceCatalogHttpError(response.code)
                            response.body?.string() ?: throw IOException("缺少声线列表")
                        }
                    }
                }
            } ?: throw IOException("ElevenLabs 声线列表读取超时")
            snapshot = Snapshot(fingerprint, System.nanoTime(), voices)
            voices
        }
    }

    private suspend fun allVoices(fetchPage: suspend (String?) -> String): List<ElevenLabsVoice> {
        var token: String? = null
        val seenTokens = mutableSetOf<String>()
        val result = linkedMapOf<String, ElevenLabsVoice>()
        repeat(100) {
            currentCoroutineContext().ensureActive()
            val page = JSONObject(fetchPage(token))
            val voices = page.getJSONArray("voices")
            val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
            for (index in 0 until voices.length()) {
                val voice = voices.optJSONObject(index) ?: continue
                val id = voice.optString("voice_id").trim()
                if (!id.matches(idPattern) || voice.isNull("voice_id")) continue
                result.putIfAbsent(id, ElevenLabsVoice(
                    id, voice.optString("name").trim().takeUnless { voice.isNull("name") || it.isBlank() } ?: "未命名声线",
                    voice.optString("category"),
                ))
            }
            if (!page.optBoolean("has_more")) {
                return result.values.sortedWith(compareBy({ it.isDefault }, { it.name.lowercase() }, { it.id }))
            }
            token = page.optString("next_page_token").takeIf { it.isNotBlank() && it != "null" }
                ?.takeIf(seenTokens::add)
                ?: throw IOException("ElevenLabs 声线列表分页异常")
        }
        throw IOException("ElevenLabs 声线列表页数超出上限")
    }
}

internal class VoiceCatalogHttpError(val status: Int) : IOException()
