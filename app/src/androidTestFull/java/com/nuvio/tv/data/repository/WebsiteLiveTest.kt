package com.nuvio.tv.data.repository

import androidx.media3.common.MimeTypes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.ui.screens.player.WebsitePlaybackInstrumentedTest
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebsiteLiveTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private data class Work(val id: Int, val season: Int?, val episode: Int?)
    private val roots = mapOf(
        "Fasel" to "https://web12236x.faselhdx.buzz/main",
        "Anime4Up" to "https://4l.whkz7j5.shop/",
        "WitAnime" to "https://witanime.site/",
        "Qeseh" to "https://qeseh.net/",
        "TopCinema" to "https://web6.topcinema.fan/"
    )
    private fun digits(s: String) = s.map { it.digitToIntOrNull()?.digitToChar() ?: it }.joinToString("")
    private val episode = Regex("""(?i)(?:الحلقة|حلقة|episode|ep)\s*[-:]?\s*(\d{1,5})""")
    private val season = Regex("""(?i)(?:الموسم|season)\s*(\d{1,3})""")
    private val year = Regex("""\b(19\d\d|20\d\d)\b""")

    private suspend fun probe() {
        val name = requireNotNull(InstrumentationRegistry.getArguments().getString("site"))
        val root = roots.getValue(name)
        val saved = WebsiteStreams.saved(context)[name]
        val initial = requireNotNull(WebsitePages.registrationValue(root))
        val detected = try { WebsitePages.detect(root) }
            catch (e: WebsitePages.SourceAccessDenied) { error("$name HTTP " + e.status) }
        val site = detected ?: saved ?: initial
        val url = requireNotNull(WebsiteStreams.publicUrl(site.removePrefix("page|")))
        val doc = WebsitePages.page(url, registering = true) ?: run {
            var cursor = url
            val trace = mutableListOf<String>()
            repeat(6) {
                val response = WebsitePageRequest.fetch(WebsiteStreams.client,cursor)
                trace += cursor.host + "=" + response.status + "/" + (response.html?.size ?: 0)
                val next = response.location?.let { cursor.resolve(it) }?.let { WebsiteStreams.publicUrl(it.toString()) }
                    ?: error("$name unavailable: " + trace.joinToString())
                cursor = next
            }
            error("$name redirect chain: " + trace.joinToString())
        }
        val labels = doc.select("a[href]").asSequence().filter {
            it.closest("aside,footer,nav,.ads") == null &&
            WebsiteStreams.publicUrl(it.absUrl("href"))?.host == WebsiteStreams.publicUrl(doc.location())?.host
        }.map { digits(it.attr("title").ifBlank { it.text() }).trim() }
            .filter { it.length in 4..140 && (episode.containsMatchIn(it) ||
                it.contains("فيلم") || year.containsMatchIn(it)) }.distinct().take(6).toList()
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, WebsiteLookupEntry::class.java)
        val key = entry.websiteTmdb().apiKey()
        check(key.isNotBlank()) { "Missing TMDB configuration" }
        val works = linkedSetOf<Work>()
        for (label in labels) {
            val ep = episode.find(label)?.groupValues?.get(1)?.toIntOrNull()
            val ss = if (ep == null) null else season.find(label)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val title = label.split(Regex("""(?i)الحلقة|الموسم|episode|season|مترجم|مدبلج|(?:19|20)\d{2}""")).first()
                .replace(Regex("""^(?:مشاهدة\s+)?(?:فيلم|مسلسل|انمي|أنمي)\s+"""),"").trim(' ','-','(',':')
            if (title.length !in 2..90) continue
            val kind = if (ep == null) "movie" else "tv"
            val query = "https://api.themoviedb.org/3/search/$kind".toHttpUrl().newBuilder()
                .addQueryParameter("api_key",key).addQueryParameter("query",title)
                .addQueryParameter("language","ar-SA").build()
            val result = WebsiteStreams.client.newCall(Request.Builder().url(query).build()).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            } ?: continue
            val hits = JSONObject(result).optJSONArray("results") ?: continue
            for (j in 0 until minOf(2,hits.length())) {
                val id = hits.optJSONObject(j)?.optInt("id") ?: continue
                val catalog = entry.websiteIdentity().get(id.toString(), kind) ?: continue
                if (WebsitePages.matches(label, catalog, ep == null, ss, ep)) {
                    works.add(Work(id,ss,ep))
                    break
                }
            }
            if (works.size >= 2) break
        }
        if (works.isEmpty()) error("$name no verified work on home page, candidate labels=" + labels.size)
        val details = mutableListOf<String>()
        var count = 0
        var failures = 0
        for (work in works) {
            val type = if (work.episode == null) "movie" else "series"
            val base = "tmdb:" + work.id
            val id = if (work.episode == null) base else base + ":" + work.season + ":" + work.episode
            val source = WebsiteStreams.sources(context, mapOf(name to (saved ?: initial)), type, id,
                work.season,work.episode,base).single()
            val streams = source.load()
            if (streams.isEmpty()) {
                val catalog = entry.websiteIdentity().get(work.id.toString(),type)
                val target = catalog?.let { WebsitePages.route(doc,it,type=="movie",work.season,work.episode, setOf(doc.location())) }
                val page = target?.let { WebsitePages.page(it) }
                if (page != null && catalog != null) {
                    val match = WebsitePages.headingMatches(page,catalog,type=="movie",work.season,work.episode)
                    val watch = page.select("a.watch[href]").mapNotNull { WebsiteStreams.publicUrl(it.absUrl("href")) }
                        .firstOrNull { target != null && it.host == target.host && it.encodedPath.trimEnd('/') == target.encodedPath.trimEnd('/') + "/watch" }
                    val player = watch?.let { WebsitePages.page(it) } ?: page
                    details += "frameHosts=" + player.select("iframe[src]").take(3).map { WebsiteStreams.publicUrl(it.absUrl("src"))?.host } +
                        " controls=" + player.select("[data-server], [data-embed], [data-url], [data-src]").take(8).map { it.tagName() + "." + it.className().take(25) }.distinct() +
                        " watchAnchors=" + page.select("a[href]").filter { it.text().contains("مشاهدة") || it.className().contains("watch") }.take(4).map { it.className().take(25) } +
                        " host=" + target?.host + " heading=" + match + " watch=" + (watch!=null) +
                        " frames=" + player.select("iframe").size + " buttons=" + WebsitePages.playerButtons(player).size +
                        " video=" + player.select("video,source").size + " data=" + player.select("[data-url],[data-embed],[data-src],[data-server]").size
                } else details += "route=" + (target!=null) + " unreadable"
            }
            count += streams.size
            for (stream in streams) {
                val media = stream.url ?: error("Missing media URL")
                val mime = when (stream.declaredType) {
                    "hls" -> MimeTypes.APPLICATION_M3U8
                    "dash" -> MimeTypes.APPLICATION_MPD
                    else -> null
                }
                try {
                    WebsitePlaybackInstrumentedTest().playAndAssert(media,
                        stream.behaviorHints?.proxyHeaders?.request.orEmpty(), mime)
                } catch (_: AssertionError) { failures++ }
            }
            if (count > 0) break
        }
        check(saved != null && count > 0 && failures == 0) {
            "$name persisted=" + (saved != null) + " matches=" + works.size + " servers=$count failed=$failures " + details.joinToString()
        }
        println("$name persisted and rendered $count video streams")
    }

    @Test fun verifySite() {
        runBlocking(Dispatchers.IO) {
            try { withTimeout(300_000L) { probe() } }
            catch (e: java.io.IOException) { error("Network failure: " + e.javaClass.simpleName) }
        }
    }
}
