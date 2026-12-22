package com.nuvio.tv.core.plugin.cloudstream

import com.squareup.moshi.Moshi
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalRepoParserTest {
    private val parser = ExternalRepoParser(Moshi.Builder().build())

    @Test
    fun `redirected repo and plugin list resolve relative paths and skip malformed entries`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/repo/v2/repo.json"))
            server.enqueue(MockResponse().setBody("""{"name":"Demo","pluginLists":["lists/plugins.json"]}"""))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/cdn/list.json"))
            server.enqueue(MockResponse().setBody("""[
                {"name":"Sample","internalName":"sample","url":"../downloads/sample.cs3","iconUrl":"/icon.png"},
                {"name":"Broken","url":"bad.cs3"},
                {"name":"Another","internalName":"another","url":"second.cs3"}
            ]"""))
            val result = requireNotNull(parser.tryParse(server.url("/short").toString()))
            assertEquals("Demo", result.name)
            assertEquals(2, result.plugins.size)
            assertEquals(1, result.invalidEntries)
            assertEquals(server.url("/downloads/sample.cs3").toString(), result.plugins[0].url)
            assertEquals(server.url("/icon.png").toString(), result.plugins[0].iconUrl)
            assertEquals(server.url("/cdn/second.cs3").toString(), result.plugins[1].url)
        }
    }

    @Test
    fun `all unavailable plugin lists do not appear as successful empty repository`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"name":"Demo","pluginLists":["plugins.json"]}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            assertNull(parser.tryParse(server.url("/repo.json").toString()))
        }
    }

    @Test
    fun `direct wrapped plugin list accepts root-relative URL`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"plugins":[{"name":"Sample","internalName":"sample","url":"/demo.cs3"}]}"""))
            val result = requireNotNull(parser.tryParse(server.url("/list.json").toString()))
            assertEquals(server.url("/demo.cs3").toString(), result.plugins.single().url)
        }
    }

    @Test
    fun `CloudStream and GitHub browser links retain their case and query`() {
        assertEquals("https://raw.githubusercontent.com/Owner/Repo/main/repo.json?ref=ABC",
            normalizeExternalRepoLink("cloudstreamrepo://https://github.com/Owner/Repo/blob/main/repo.json?ref=ABC"))
        assertEquals("https://example.org/List.json", normalizeExternalRepoLink("cloudstreamrepo://example.org/List.json"))
    }
    @Test
    fun `wrapped short codes are not mistaken for hostnames`() {
        assertEquals("cspr", unwrapExternalRepoLink("cloudstreamrepo://cspr"))
        assertEquals(true, isExternalRepoShortCode(unwrapExternalRepoLink("cloudstreamrepo://0094")))
        assertEquals(false, isExternalRepoShortCode(unwrapExternalRepoLink("cloudstreamrepo://example.org/repo.json")))
    }

    @Test
    fun `bare hosts and encoded deep links are accepted without damaging queries`() {
        assertEquals("https://example.org/Repo.json?x=a%2Fb",
            normalizeExternalRepoLink("example.org/Repo.json?x=a%2Fb"))
        assertEquals("https://example.org/Repo.json?x=a%2Fb",
            normalizeExternalRepoLink("cloudstreamrepo://https%3A%2F%2Fexample.org%2FRepo.json%3Fx%3Da%252Fb"))
        assertEquals("https://example.org/Repo.json?x=a+b",
            normalizeExternalRepoLink("cloudstreamrepo://https://example.org/Repo.json?x=a+b"))
    }

}
