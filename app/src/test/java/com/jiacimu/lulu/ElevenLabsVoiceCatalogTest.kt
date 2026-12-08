package com.jiacimu.lulu

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ElevenLabsVoiceCatalogTest {
    @Test fun fetchesAllPagesUsesNamesAndDeduplicatesBeforeOfficialPresets() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"voices":[{"voice_id":"defaultA","name":"Adam","category":"premade"},{"voice_id":"customB","name":"青少年","category":"cloned"}],"has_more":true,"next_page_token":"a+b/c?"}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[{"voice_id":"customB","name":"重复声线"},{"voice_id":"customC","name":"萌妹","category":"generated"},{"voice_id":null,"name":"坏记录"}],"has_more":false}"""))
            val catalog = ElevenLabsVoiceCatalog(server.url("/v2/voices"), OkHttpClient())
            val voices = catalog.load("test-key", refresh = false)
            assertEquals(listOf("萌妹", "青少年", "Adam"), voices.map { it.name })
            assertEquals(setOf("customB", "customC", "defaultA"), voices.map { it.id }.toSet())
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals("GET", first.method)
            assertEquals("/v2/voices", first.requestUrl?.encodedPath)
            assertEquals("100", first.requestUrl?.queryParameter("page_size"))
            assertEquals("false", first.requestUrl?.queryParameter("include_total_count"))
            assertEquals("test-key", first.getHeader("xi-api-key"))
            assertEquals("test-key", second.getHeader("xi-api-key"))
            assertEquals("a+b/c?", second.requestUrl?.queryParameter("next_page_token"))
        }
    }

    @Test fun reusesOnlyTheSameAccountAndSupportsRefresh() = runBlocking {
        MockWebServer().use { server ->
            fun enqueue(id: String) = server.enqueue(MockResponse().setBody(
                """{"voices":[{"voice_id":"$id","name":"$id"}],"has_more":false}""",
            ))
            enqueue("first")
            enqueue("changed")
            enqueue("other")
            val catalog = ElevenLabsVoiceCatalog(server.url("/v2/voices"), OkHttpClient())
            suspend fun get(key: String, refresh: Boolean = false) = catalog.load(key, refresh).single().id
            assertEquals("first", get("key-a"))
            assertEquals("first", get("key-a"))
            assertEquals("changed", get("key-a", refresh = true))
            assertEquals("other", get("key-b"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun forbiddenOrBadPaginationDoesNotBecomeACachedEmptyList() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("do not display raw response"))
            server.enqueue(MockResponse().setBody("""{"voices":[],"has_more":true,"next_page_token":"repeat"}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[],"has_more":true,"next_page_token":"repeat"}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[],"has_more":false}"""))
            val catalog = ElevenLabsVoiceCatalog(server.url("/v2/voices"), OkHttpClient())
            val forbidden = runCatching { catalog.load("key", refresh = false) }.exceptionOrNull()
            assertEquals(403, (forbidden as? VoiceCatalogHttpError)?.status)
            assertTrue(runCatching { catalog.load("key", refresh = false) }.exceptionOrNull() is IOException)
            assertTrue(catalog.load("key", refresh = false).isEmpty())
            assertEquals(4, server.requestCount)
        }
    }
}
