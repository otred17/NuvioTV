package com.nuvio.tv.data.repository

import org.junit.Assert.*
import org.junit.Test

class WebsiteStreamsTest {
    @Test fun exactEpisodeOnly() {
        assertNull(WebsiteStreams.endpoint("https://example.org", "series", "tt123"))
        assertTrue(WebsiteStreams.endpoint("https://example.org/manifest.json", "series", "tt123:2:3")!!
            .endsWith("/stream/series/tt123:2:3.json"))
        assertNotNull(WebsiteStreams.endpoint("https://example.org", "movie", "tt123"))
    }
    @Test fun exactKitsuEpisodeSupported() {
        assertNotNull(WebsiteStreams.endpoint("https://example.org", "series", "kitsu:123:9"))
        assertNull(WebsiteStreams.endpoint("https://example.org", "series", "kitsu:123"))
        assertNull(WebsiteStreams.endpoint("https://example.org", "series", "kitsu:123:0"))
    }
    @Test fun rejectsUnsafeBase() {
        listOf("http://example.org", "https://127.0.0.1", "https://a.local.",
            "https://user@example.org", "https://example.org/?token=secret").forEach {
            assertNull(WebsiteStreams.base(it))
        }
    }
}
