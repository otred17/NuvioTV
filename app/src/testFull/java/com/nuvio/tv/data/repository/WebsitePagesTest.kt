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
}
