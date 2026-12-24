package com.nuvio.tv.data.repository

import com.nuvio.tv.core.plugin.cloudstream.CloudStreamCatalog
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class WebsitePagesTest {
    private val work = CloudStreamCatalog(listOf("Orbit", "مدار"), 2025, emptyList())
    @Test fun input() {
        assertEquals("https://example.org/main", WebsitePages.normalize("example.org/main"))
        assertNull(WebsitePages.normalize("https://127.0.0.1/x"))
        assertNull(WebsitePages.normalize("https://user@example.org"))
    }
    @Test fun identity() {
        assertTrue(WebsitePages.matches("Orbit S02E04", work, false, 2, 4))
        assertTrue(WebsitePages.matches("مدار الموسم ٢ الحلقة ٤", work, false, 2, 4))
        assertFalse(WebsitePages.matches("Orbit S01E04", work, false, 2, 4))
        assertFalse(WebsitePages.matches("Orbit S02E05", work, false, 2, 4))
        assertFalse(WebsitePages.matches("Orbit", work, false, 2, 4))
        assertFalse(WebsitePages.matches("Orbit (2004)", work, true, null, null))
    }
    @Test fun extract() {
        val page = Jsoup.parse("""<h1>Orbit (2025)</h1>
            <video><source src="/one.mp4"><source src="/two.m3u8"></video>
            <a href="/one.mp4">video</a><aside><video src="/ad.mp4"></video></aside>
            <a href="/trailer.mp4">Trailer</a>""", "https://example.org/")
        assertEquals(listOf("https://example.org/one.mp4", "https://example.org/two.m3u8"),
            WebsitePages.links(page, work, true, null, null))
    }

    @Test fun navigate() {
        fun next(html: String) = WebsitePages.route(Jsoup.parse(html, "https://example.org/"),
            work, false, 2, 4, emptySet())?.encodedPath
        assertEquals("/show", next("<a href=/show>مسلسل مدار</a>"))
        assertEquals("/season", next("<h1>مدار</h1><a href=/wrong>الموسم الأول</a><a href=/season>الموسم الثاني</a>"))
        assertEquals("/ep", next("<h1>مدار الموسم الثاني</h1><a href=/bad>الحلقة ٣</a><a href=/ep>الحلقة ٤</a>"))
        assertNull(next("<h1>مدار الموسم الأول</h1><a href=/bad>الحلقة ٤</a>"))
        assertNull(next("<a href=https://other.org/show>Orbit S02E04</a>"))
    }

    @Test fun players() {
        val doc = Jsoup.parse("""<h1>Orbit S02E04</h1><script>jwplayer("p").setup({sources:[{file:"/one.m3u8"},{file:'/two.mp4'}]});
            hls.loadSource('/one.m3u8'); video.src="https://127.0.0.1/a.mp4";</script>
            <div data-video="/trailer.mp4"></div><script>hls.loadSource(dynamic)</script>""", "https://example.org/")
        assertEquals(listOf("https://example.org/one.m3u8","https://example.org/two.mp4"),
            WebsitePages.links(doc, work, false, 2, 4))
        assertTrue(WebsitePages.links(doc, work, false, 2, 5).isEmpty())
    }

    @Test fun siteLabels() {
        assertTrue(WebsitePages.matches("فيلم Orbit 2025 مترجم اون لاين",work,true,null,null))
        assertTrue(WebsitePages.matches("مسلسل مدار الموسم الثاني الحلقة 1 مترجمة",work,false,2,1))
        assertFalse(WebsitePages.matches("مسلسل مدار الحلقة 1 - قصة عشق",work,false,2,1))
    }

    @Test fun repeatedHeading() {
        val d=Jsoup.parse("""<h1>Top</h1><h1 content="Orbit S02E04"></h1><video src="/one.mp4"></video>""","https://example.org/")
        assertEquals(1, WebsitePages.links(d,work,false,2,4).size)
        d.body().append("<h1>Orbit S02E05</h1>")
        assertTrue(WebsitePages.links(d,work,false,2,4).isEmpty())
    }

    @Test fun hostChecks() {
        val doc=Jsoup.parse("""<ul class="watch--servers--list"><li data-id="23" data-server="4"><span>Byse</span></li>
            <li data-id="23" data-server="5"><span>Firestream</span></li></ul>""","https://web6.topcinema.fan/demo/watch/")
        assertEquals(2,WebsitePages.playerButtons(doc).size)
        assertNull(WebsitePages.acceptedFrame("Byse","https://byseqekaho.com.example.org/e/1234"))
        assertNotNull(WebsitePages.acceptedFrame("Byse","https://byseqekaho.com/e/1234"))
        assertNull(WebsitePages.acceptedFrame("Firestream","https://firestream.to/login"))
    }
    @Test fun registrationWithoutNetwork() {
        assertEquals("page|https://example.org/main", WebsitePages.registrationValue("https://example.org/main"))
        assertEquals("https://example.org/api", WebsitePages.registrationValue("https://example.org/api/manifest.json"))
        assertNull(WebsitePages.registrationValue("https://127.0.0.1/main"))
    }

    @Test fun animeCatalogCoordinates() {
        assertEquals("kitsu:12345", WebsitePages.websiteContentId("kitsu:12345:12", false))
        assertEquals("tt1234567", WebsitePages.websiteContentId("tt1234567:2:4", false))
        assertEquals(2 to 4, WebsitePages.episodeCoordinates("tt1234567:2:4", null, null, null, null))
        assertEquals(null to 12, WebsitePages.episodeCoordinates("kitsu:12345:12", null, null, null, null))
        assertEquals(1 to 12, WebsitePages.episodeCoordinates("kitsu:12345:12", null, null, 1, 12))
        assertEquals(3 to 2, WebsitePages.episodeCoordinates("kitsu:12345:12", null, null, 3, 2))
    }

    @Test fun singleSeasonEpisodeRoute() {
        val single = work.copy(seasons = listOf(com.nuvio.tv.core.plugin.cloudstream.CloudStreamSeason(1, 20, 2025, null)))
        val doc = Jsoup.parse("<h1>Orbit</h1><a href=/ep>الحلقة 4</a>", "https://example.org/")
        assertEquals("/ep", WebsitePages.route(doc, single, false, 1, 4, emptySet())?.encodedPath)
        assertNull(WebsitePages.route(doc, work, false, 1, 4, emptySet()))
    }
    @Test fun redirectedCinemaHostIsScoped() {
        val html = """<ul class="watch--servers--list"><li data-id="42" data-server="3"><span>Byse</span></li></ul>"""
        assertEquals(1, WebsitePages.playerButtons(Jsoup.parse(html,"https://web12.topcinema.fan/title/watch")).size)
        assertTrue(WebsitePages.playerButtons(Jsoup.parse(html,"https://web12.topcinema.fan.invalid/title/watch/")).isEmpty())
    }

    @Test fun directMediaFromMatchingPlayerOnly() {
        val doc = Jsoup.parse("""<h1>Orbit S02E04</h1><main>
            <iframe src="/movie.m3u8"></iframe><iframe src="/embed/1"></iframe>
            <div class="ads"><iframe src="/ad.mp4"></iframe></div>
            <div class="servers"><button data-url="/two.mp4"></button></div>
            <iframe data-src="https://127.0.0.1/three.mp4"></iframe></main>""", "https://example.org/")
        assertEquals(listOf("https://example.org/movie.m3u8","https://example.org/two.mp4"),
            WebsitePages.links(doc,work,false,2,4))
        assertTrue(WebsitePages.links(doc,work,false,2,3).isEmpty())
    }
    @Test fun presetMigrationPreservesUserEntries() {
        val previous = mapOf("Fasel" to "page|https://example.org", "Personal" to "page|https://qeseh.net")
        val additions = WebsiteStreams.missingPresets(previous)
        assertEquals(4, additions.size)
        assertFalse("Fasel" in additions)
        assertFalse("Qeseh" in additions)
        assertTrue(WebsiteStreams.missingPresets(previous + additions).isEmpty())
    }
}
