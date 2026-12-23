package com.nuvio.tv.data.repository

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class WebsitePageRequestTest {
    private val client = OkHttpClient.Builder().followRedirects(false).build()
    @Test fun refusalAndRedirect() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("blocked"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/redirect"))
            val blocked = WebsitePageRequest.fetch(client, server.url("/"))
            assertEquals(403, blocked.status); assertNull(blocked.html)
            val redirect = WebsitePageRequest.fetch(client, server.url("/"))
            assertEquals(302, redirect.status); assertEquals("/redirect", redirect.location)
            assertEquals(2, server.requestCount)
        }
    }
    @Test fun htmlBound() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<h1>Test</h1>"))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("x".repeat(786433)))
            assertEquals("<h1>Test</h1>", WebsitePageRequest.fetch(client, server.url("/")).html?.decodeToString())
            assertNull(WebsitePageRequest.fetch(client, server.url("/")).html)
        }
    }
    @Test fun cancellation() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<h1>Test</h1>").setBodyDelay(2, TimeUnit.SECONDS))
            assertNull(withTimeoutOrNull(150L) { WebsitePageRequest.fetch(client, server.url("/")) })
        }
    }
}
