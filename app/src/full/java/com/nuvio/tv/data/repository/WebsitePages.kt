package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.plugin.cloudstream.CloudStreamCatalog
import com.nuvio.tv.core.plugin.cloudstream.CloudStreamCatalogMatcher
import com.nuvio.tv.core.plugin.cloudstream.CloudStreamIdentityLookup
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.domain.model.Stream
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.firstOrNull
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.core.plugin.cloudstream.CloudStreamSeason
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WebsiteLookupEntry {
    fun websiteIdentity(): CloudStreamIdentityLookup
    fun websiteTmdb(): TmdbService
    fun websiteMeta(): MetaRepository
}

internal object WebsitePages {
    private val slots = Semaphore(4)
    private val client by lazy {
        WebsiteStreams.client.newBuilder().callTimeout(6000, TimeUnit.MILLISECONDS).build()
    }
    // Registration is a user-initiated action; slow public redirects must not
    // inherit the much shorter timeout used by concurrent source searches.
    private val registrationClient by lazy {
        WebsiteStreams.client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    }
    private val media = setOf("mp4","m3u8","mpd","webm","mkv","m4v")
    private val coordinate = Regex("""(?iu)(?:s|season\s*|الموسم\s*)([0-9]{1,3})[\s._-]*(?:e|episode\s*|الحلقة\s*)([0-9]{1,5})(?![0-9])""")
    private val yearTag = Regex("""\(((?:19|20)[0-9]{2})\)""")
    private val trailer = Regex("""(?iu)\b(trailer|teaser|preview)\b|إعلان|اعلان|تريلر""")
    fun normalize(input: String): String? {
        val value = input.trim()
        val secure = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://", true) -> "https://" + value.substring(7)
            "://" !in value -> "https://$value"
            else -> value
        }
        return WebsiteStreams.publicUrl(secure)?.newBuilder()?.fragment(null)?.build()?.toString()
    }

    // Choose a storage format without performing any network I/O.
    internal fun registrationValue(raw: String): String? {
        val url = WebsiteStreams.publicUrl(raw) ?: return null
        return if (url.encodedPath.endsWith("/manifest.json")) WebsiteStreams.base(raw)
        else "page|$url"
    }

    internal class SourceAccessDenied(val status: Int) : java.io.IOException("HTTP $status")

    internal suspend fun page(start: HttpUrl, registering: Boolean = false): Document? = slots.withPermit {
        var url = start
        val http = if (registering) registrationClient else client
        val visited = mutableSetOf<HttpUrl>()
        repeat(if (registering) 6 else 3) {
            if (!visited.add(url)) return@withPermit null
            currentCoroutineContext().ensureActive()
            val result = WebsitePageRequest.fetch(http, url)
            if (result.status in setOf(401, 403, 429)) {
                if (registering) throw SourceAccessDenied(result.status)
                return@withPermit null
            }
            if (result.status in 300..399) {
                val next = result.location?.let { url.resolve(it) } ?: return@withPermit null
                if ((!registering && next.host != start.host) || WebsiteStreams.publicUrl(next.toString()) == null) return@withPermit null
                url = next
            } else {
                val data = result.html ?: return@withPermit null
                return@withPermit Jsoup.parse(data.inputStream(), result.charset, url.toString())
            }
        }
        null
    }

    suspend fun detect(raw: String): String? = withContext(Dispatchers.IO) {
        val url = WebsiteStreams.publicUrl(raw) ?: return@withContext null
        val api = WebsiteStreams.base(raw)
        if (url.encodedPath.endsWith("/manifest.json")) {
            return@withContext api?.takeIf { WebsiteStreams.validateSource(it) }
        }
        try {
            val document = withTimeoutOrNull(18_000L) { page(url, registering = true) }
            if (document != null && document.selectFirst("video, form, a[href], [itemprop=contentUrl], meta[property=og:video]") != null) {
                "page|${document.location()}"
            } else api?.takeIf { WebsiteStreams.validateSource(it) }
        } catch (e: CancellationException) { throw e }
        catch (e: SourceAccessDenied) { throw e }
        catch (_: Exception) { api?.takeIf { WebsiteStreams.validateSource(it) } }
    }

    internal fun matches(text: String, catalog: CloudStreamCatalog, movie: Boolean, season: Int?, episode: Int?): Boolean {
        if (text.isBlank() || text.length > 250 || trailer.containsMatchIn(text)) return false
        val cleanedLabel = text.replace(Regex("""\s*[-|]\s*(?:قصة عشق|توب سينما)\s*$"""), "")
            .replace(Regex("""\s+(?:مترجمة?|مدبلجة?)(?:\s+اون لاين)?\s*$"""), "").trim()
        val label = if (movie && catalog.year != null) cleanedLabel.removeSuffix(" ${catalog.year}") else cleanedLabel
        val title = label.map { c -> c.digitToIntOrNull()?.digitToChar() ?: c }.joinToString("")
        val coords = coordinate.findAll(title).toList()
        if (movie && coords.isNotEmpty()) return false
        if (!movie) {
            if (coords.isEmpty()) {
                val suffix = Regex("""\s+الحلقة\s*([0-9]{1,5})$""").find(title) ?: return false
                if (suffix.groupValues[1].toInt() != episode) return false
                val show = title.substring(0, suffix.range.first)
                val found = CloudStreamCatalogMatcher.matchTitle(show, null, catalog, season, false) ?: return false
                return found.scope.season == season || (found.scope.season == null && season == 1 &&
                    catalog.seasons.filter { it.number > 0 }.map { it.number }.distinct() == listOf(1))
            }
            val match = coords.singleOrNull() ?: return false
            if (match.groupValues[1].toInt() != season || match.groupValues[2].toInt() != episode) return false
        }
        val year = yearTag.find(title)?.groupValues?.get(1)?.toIntOrNull()
        if (movie && year != null && catalog.year != null && year != catalog.year) return false
        val cleaned = coordinate.replace(title," ").replace(yearTag," ").trim(' ', '-', '|')
        return CloudStreamCatalogMatcher.matchTitle(cleaned, year, catalog, season, movie) != null
    }

    internal fun headingMatches(doc: Document, catalog: CloudStreamCatalog, movie: Boolean,
                       season: Int?, episode: Int?): Boolean {
        val headings = doc.select("h1").take(8).map { it.attr("content").ifBlank { it.text() } }
            .filter { it.isNotBlank() }.ifEmpty { listOf(doc.selectFirst("meta[property=og:title]")?.attr("content") ?: doc.title()) }
        if (headings.none { matches(it, catalog, movie, season, episode) }) return false
        if (headings.any { (coordinate.containsMatchIn(it) || it.contains("الحلقة")) &&
                !matches(it, catalog, movie, season, episode) }) return false
        return true
    }

    internal fun directPlayerMedia(doc: Document): List<String> {
        val containers = "main iframe[src], .player iframe[src], .watch iframe[src], " +
            "iframe[data-src], .servers [data-url], .server [data-src], .player [data-source]"
        return doc.select(containers).asSequence().take(64)
            .filter { it.closest("aside,footer,nav,.related,.ads,.trailer,.recommendations") == null }
            .filterNot { trailer.containsMatchIn(it.attr("title") + " " + it.text() + " " + it.className()) }
            .mapNotNull { node ->
                val value = listOf("data-src", "data-source", "data-url", "src")
                    .firstNotNullOfOrNull { node.absUrl(it).takeIf(String::isNotBlank) } ?: return@mapNotNull null
                val link = WebsiteStreams.publicUrl(value) ?: return@mapNotNull null
                if (trailer.containsMatchIn(link.pathSegments.last()) ||
                    link.encodedPath.substringAfterLast('.').lowercase() !in media) return@mapNotNull null
                link.toString()
            }.distinct().take(24).toList()
    }

    internal fun links(doc: Document, catalog: CloudStreamCatalog, movie: Boolean,
                       season: Int?, episode: Int?): List<String> {
        if (!headingMatches(doc,catalog,movie,season,episode)) return emptyList()
        val html = doc.select("video[src], video source[src], a[href], meta[property=og:video], meta[property=og:video:url], [itemprop=contentUrl]")
            .asSequence().filter { it.closest("aside, footer, nav, .related, .trailer, .ads, .recommendations") == null }
            .filterNot { trailer.containsMatchIn(it.text() + " " + it.attr("title") + " " + it.className()) }
            .mapNotNull { node ->
                val raw = listOf("src","href","content").firstNotNullOfOrNull { node.absUrl(it).takeIf(String::isNotBlank) }
                    ?: return@mapNotNull null
                val link = WebsiteStreams.publicUrl(raw) ?: return@mapNotNull null
                if (trailer.containsMatchIn(link.pathSegments.last())) return@mapNotNull null
                if (link.encodedPath.substringAfterLast('.').lowercase() !in media &&
                    !node.attr("type").startsWith("video/")) return@mapNotNull null
                link.toString()
            }.distinct().take(24).toList()
        return (html + playerLinks(doc) + directPlayerMedia(doc)).distinct().take(24)
    }

    private val literal = Regex("""(?i)(?:\b(?:file|src|contentUrl)["']?\s*[:=]|\bloadSource\s*\()\s*["']([^"'\s]{1,4096})["']""")
    internal fun playerLinks(doc: Document): List<String> {
        val base = WebsiteStreams.publicUrl(doc.location()) ?: return emptyList()
        return doc.select("script:not([src]), [data-video], [data-file], [data-hls]").asSequence()
            .filter { it.closest("aside,footer,.related,.ads,.trailer,.recommendations") == null }
            .take(64).flatMap { node ->
                val code = node.data()
                if (node.tagName() != "script") sequenceOf(node.attr("data-video"),node.attr("data-file"),node.attr("data-hls"))
                else if (code.length > 131072 || !code.contains(Regex("""(?i)jwplayer|videojs|loadSource|VideoObject|\.src\s*=|\bsources\b"""))) emptySequence()
                else literal.findAll(code).map { it.groupValues[1] }
            }.filter { it.isNotBlank() }.mapNotNull {
                val raw = it.replace("\\/","/").replace("\\u0026","&")
                if ('\\' in raw || trailer.containsMatchIn(raw)) return@mapNotNull null
                val url = base.resolve(raw) ?: return@mapNotNull null
                if (url.encodedPath.substringAfterLast('.').lowercase() !in media) return@mapNotNull null
                WebsiteStreams.publicUrl(url.toString())?.toString()
            }.distinct().take(24).toList()
    }

    internal fun route(doc: Document, catalog: CloudStreamCatalog, movie: Boolean,
                       season: Int?, episode: Int?, seen: Set<String>): HttpUrl? {
        val host = WebsiteStreams.publicUrl(doc.location())?.host ?: return null
        val heading = doc.select("h1").singleOrNull()?.text().orEmpty()
        fun show(label: String) = if (movie || label.isBlank() || label.length > 200 ||
            trailer.containsMatchIn(label)) null else
            CloudStreamCatalogMatcher.matchTitle(label, null, catalog, season, false)
        val parent = show(heading)
        val digits = Regex("""(?i)^(?:episode|الحلقة|حلقة|e)\s*([0-9]{1,5})$""")
        var best = 0
        var target: HttpUrl? = null
        for (a in doc.select("a[href]").take(400)) {
            if (a.closest("aside, footer, .related, .ads, .recommendations") != null) continue
            val u = WebsiteStreams.publicUrl(a.absUrl("href"))?.newBuilder()?.fragment(null)?.build() ?: continue
            if (u.host != host || u.toString() in seen) continue
            val label = a.attr("title").ifBlank { a.text() }.trim()
            if (label.length !in 1..220 || trailer.containsMatchIn(label)) continue
            if (matches(label, catalog, movie, season, episode)) return u
            if (movie) continue
            val number = digits.matchEntire(label.map { it.digitToIntOrNull()?.digitToChar() ?: it }.joinToString(""))
                ?.groupValues?.get(1)?.toIntOrNull()
            if (parent != null && number == episode && number != null &&
                (parent.scope.season == season || (parent.scope.season == null && season == 1 &&
                    catalog.seasons.filter { it.number > 0 }.map { it.number }.distinct() == listOf(1)))) return u
            val candidate = show(label) ?: (if (parent != null && parent.scope.season == null)
                show("$heading $label") else null) ?: continue
            val rank = if (candidate.scope.season == season) 2 else 1
            if (rank > best) { best = rank; target = u }
        }
        return target
    }

    private val cinemaHost = Regex("""(?:(?:web[0-9]{1,5}\.)?topcinema\.fan|topcineema\.guru)""")

    internal fun playerButtons(doc: Document): List<Triple<String,String,String>> {
        val location = WebsiteStreams.publicUrl(doc.location()) ?: return emptyList()
        if (!cinemaHost.matches(location.host) || !location.encodedPath.trimEnd('/').endsWith("/watch")) return emptyList()
        return doc.select(".watch--servers--list li[data-id][data-server]").mapNotNull {
            val label = it.selectFirst("span")?.text()?.trim() ?: return@mapNotNull null
            val id = it.attr("data-id")
            val n = it.attr("data-server")
            if (label !in setOf("Byse","Firestream","FireStream") || !id.matches(Regex("[0-9]{1,12}")) ||
                !n.matches(Regex("[0-9]{1,2}"))) null else Triple(label,id,n)
        }.distinct().take(2)
    }

    internal fun acceptedFrame(label: String, raw: String): HttpUrl? {
        val allowed = when(label) {
            "Byse" -> "byseqekaho.com"
            "Firestream", "FireStream" -> "firestream.to"
            else -> return null
        }
        return WebsiteStreams.publicUrl(raw)?.takeIf { it.host == allowed &&
            it.encodedPath.matches(Regex("/e/[a-zA-Z0-9_-]{4,100}/?")) }
    }

    private val embedSlots = Semaphore(2)
    private suspend fun embedded(doc: Document, sourceName: String, title: String): List<Stream> {
        val detail = WebsiteStreams.publicUrl(doc.location()) ?: return emptyList()
        if (!cinemaHost.matches(detail.host)) return emptyList()
        val watch = doc.select("a.watch[href]").mapNotNull { WebsiteStreams.publicUrl(it.absUrl("href")) }
            .firstOrNull { it.host == detail.host &&
                it.encodedPath.trimEnd('/') == detail.encodedPath.trimEnd('/') + "/watch" } ?: return emptyList()
        val player = page(watch) ?: return emptyList()
        return supervisorScope {
            playerButtons(player).map { (label,id,index) -> async {
                try {
                    embedSlots.withPermit {
                        withTimeoutOrNull(6500L) {
                            val req = Request.Builder()
                                .url("https://${watch.host}/wp-content/themes/movies2023/Ajaxat/Single/Server.php")
                                .header("Referer",watch.toString()).header("Origin","https://${watch.host}")
                                .header("X-Requested-With","XMLHttpRequest")
                                .post(okhttp3.FormBody.Builder().add("id",id).add("i",index).build()).build()
                            val frame = client.newCall(req).execute().use { response ->
                                val data = response.body?.source() ?: return@use null
                                if (!response.isSuccessful || data.request(32769L)) return@use null
                                val src = Jsoup.parse(data.readUtf8(),watch.toString()).selectFirst("iframe[src]")
                                    ?.absUrl("src") ?: return@use null
                                acceptedFrame(label,src)
                            } ?: return@withTimeoutOrNull emptyList<Stream>()
                            currentCoroutineContext().ensureActive()
                            val found = java.util.concurrent.CopyOnWriteArrayList<Stream>()
                            com.lagradost.cloudstream3.utils.loadExtractor(frame.toString(),watch.toString(),{}, { link ->
                                val url = WebsiteStreams.publicUrl(link.url)
                                if (url != null && url.host != frame.host && found.size < 12) {
                                    val headers = link.headers.filterKeys { key ->
                                        key.lowercase() in setOf("referer","origin","user-agent","accept")
                                    }.toMutableMap()
                                    if (link.referer.isNotBlank()) headers["Referer"] = link.referer
                                    val hints = com.nuvio.tv.domain.model.StreamBehaviorHints(true,null,null,
                                        com.nuvio.tv.domain.model.ProxyHeaders(headers,null))
                                    found.add(Stream("$sourceName · $label",title,null,url.toString(),null,null,null,null,
                                        hints,sourceName,null,qualityValue=link.quality, declaredType=when(link.type){
                                            com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 -> "hls"
                                            com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH -> "dash"
                                            else -> null
                                        }))
                                }
                            })
                            found.toList()
                        }.orEmpty()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList<Stream>() }
                catch (_: LinkageError) { emptyList<Stream>() }
            } }.awaitAll().flatten().distinctBy { it.url }
        }
    }

    internal fun websiteContentId(id: String, movie: Boolean): String {
        if (movie) return id
        val parts = id.split(':')
        val minimum = if (parts.first().startsWith("tt") || parts.first().toIntOrNull() != null) 1 else 2
        val count = parts.asReversed().takeWhile { it.toIntOrNull() != null }.size
        return parts.dropLast(count.coerceAtMost((parts.size - minimum).coerceAtLeast(0))).joinToString(":")
    }

    internal fun episodeCoordinates(id: String, season: Int?, episode: Int?,
                                    metaSeason: Int?, metaEpisode: Int?): Pair<Int?, Int?> {
        val parts = id.split(':')
        val kitsu = parts.first().equals("kitsu", true)
        val baseSize = if (parts.first().startsWith("tt") || parts.first().toIntOrNull() != null) 1 else 2
        val suffix = parts.drop(baseSize)
        val parsedSeason = if (suffix.size == 2 && !kitsu) suffix[0].toIntOrNull() else null
        val parsedEpisode = if (suffix.size == 2 || (kitsu && suffix.size == 1)) suffix.last().toIntOrNull() else null
        return (metaSeason ?: season ?: parsedSeason) to (metaEpisode ?: episode ?: parsedEpisode)
    }

    private fun catalogFromMeta(meta: Meta): CloudStreamCatalog? {
        val title = meta.name.trim().takeIf { it.isNotBlank() } ?: return null
        val seasons = meta.videos.mapNotNull { it.season }.distinct().map { number ->
            CloudStreamSeason(number, null, null, null)
        }
        return CloudStreamCatalog(listOf(title), meta.releaseInfo?.take(4)?.toIntOrNull(), seasons, meta.language)
    }

    fun source(context: Context, name: String, raw: String, type: String, id: String,
               season: Int?, episode: Int?, contentId: String? = null): ServerStreamSource? {
        val root = WebsiteStreams.publicUrl(raw) ?: return null
        val movie = type.equals("movie", true)
        if (!movie && !type.equals("tv",true) && !type.equals("series",true)) return null
        return ServerStreamSource(name, false) {
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(22_000L) {
                    val entry = EntryPointAccessors.fromApplication(context.applicationContext, WebsiteLookupEntry::class.java)
                    val parts = id.split(':')
                    val kitsu = parts.first().equals("kitsu", true)
                    val baseId = contentId?.takeIf { it.isNotBlank() } ?: websiteContentId(id, movie)
                    val cached = entry.websiteMeta().getCachedMeta(type, baseId)
                    val number = entry.websiteTmdb().ensureTmdbId(id, type, cached?.imdbId)
                    // Non-TMDB anime IDs must use the actual catalog metadata, not guess an ID or season.
                    val meta = if (cached != null) cached else if (number == null || kitsu) {
                        withTimeoutOrNull(5_000L) {
                            (entry.websiteMeta().getMetaFromAllAddons(type, baseId)
                                .firstOrNull { it is NetworkResult.Success } as? NetworkResult.Success<Meta>)?.data
                        }
                    } else null
                    val video = meta?.videos?.firstOrNull { it.id == id }
                    val coordinates = episodeCoordinates(id, season, episode,
                        video?.season?.takeIf { kitsu || number == null }, video?.episode?.takeIf { kitsu || number == null })
                    val s = coordinates.first
                    val e = coordinates.second
                    if (!movie && (s == null || e == null || s < 0 || e < 1)) return@withTimeoutOrNull emptyList<Stream>()
                    val catalog = if (kitsu && meta != null) {
                        // Kitsu episode numbering belongs to its own catalog; never mix it with TMDB seasons.
                        catalogFromMeta(meta)
                    } else {
                        val resolved = number ?: entry.websiteTmdb().ensureTmdbId(id, type, meta?.imdbId)
                        resolved?.let { entry.websiteIdentity().get(it, type) } ?: meta?.let(::catalogFromMeta)
                    } ?: return@withTimeoutOrNull emptyList<Stream>()
                    // The user may leave settings before URL registration resolves a redirect.
                    // Only resolve the supplied root here. Keep work queries on the final origin.
                    val home = page(root, registering = true) ?: return@withTimeoutOrNull emptyList<Stream>()
                    val origin = WebsiteStreams.publicUrl(home.location()) ?: return@withTimeoutOrNull emptyList<Stream>()
                    if (origin.host != root.host && (root.topPrivateDomain() == null ||
                        root.topPrivateDomain() != origin.topPrivateDomain()) &&
                        !(root.host == "qeseh.net" && origin.host == "qesset.net") &&
                        !(cinemaHost.matches(root.host) && origin.host == "topcineema.guru")) {
                        return@withTimeoutOrNull emptyList<Stream>()
                    }
                    var matched: Document? = null
                    suspend fun urls(d: Document): List<String> {
                        if (!headingMatches(d, catalog, movie, s, e)) return emptyList()
                        val direct = links(d, catalog, movie, s, e)
                        if (direct.isNotEmpty()) return direct
                        if (cinemaHost.matches(origin.host) && d.selectFirst("a.watch[href]") != null) {
                            matched = d
                            return emptyList()
                        }
                        // Only follow a first-party watch page tied to this verified detail path.
                        val detail = WebsiteStreams.publicUrl(d.location()) ?: return emptyList()
                        val path = detail.encodedPath.trimEnd('/')
                        if (path.isEmpty() || path.endsWith("/watch")) return emptyList()
                        val watch = d.select("a[href]").asSequence()
                            .filter { it.closest("aside, footer, nav, .related, .ads, .recommendations") == null }
                            .mapNotNull { WebsiteStreams.publicUrl(it.absUrl("href")) }
                            .firstOrNull { it.host == origin.host && it.encodedPath.trimEnd('/') == "$path/watch" }
                            ?: return emptyList()
                        val player = page(watch) ?: return emptyList()
                        return links(player, catalog, movie, s, e)
                    }
                    val seen = mutableSetOf(home.location())
                    var results = urls(home)
                    suspend fun follow(start: Document) {
                        var current = start
                        repeat(3) {
                            if (matched != null || results.isNotEmpty() || seen.size >= 7) return
                            val target = route(current, catalog, movie, s, e, seen) ?: return
                            seen.add(target.toString())
                            current = page(target) ?: return
                            seen.add(current.location())
                            results = urls(current)
                        }
                    }
                    follow(home)
                    if (matched == null && results.isEmpty()) {
                        val input = home.selectFirst("form input[type=search][name], form input[name=q], form input[name=s], form input[name=search], form input[name=query]")
                        val form = input?.closest("form")
                        if (input != null && form != null && form.attr("method").ifBlank { "get" }.equals("get",true)) {
                            val action = WebsiteStreams.publicUrl(form.absUrl("action").ifBlank { home.location() })
                            if (action != null && action.host == origin.host) {
                                val titles = catalog.titles.filter { it.isNotBlank() }
                                for (title in listOfNotNull(titles.firstOrNull { t -> t.any { it in 'A'..'Z' || it in 'a'..'z' } },
                                    titles.firstOrNull { t -> t.any { it in 'ء'..'ي' } }, titles.firstOrNull()).distinct().take(2)) {
                                    if (matched != null || results.isNotEmpty() || seen.size >= 7) break
                                    val query = action.newBuilder().setQueryParameter(input.attr("name"), title).build()
                                    if (!seen.add(query.toString())) continue
                                    val found = page(query) ?: continue
                                    results = urls(found)
                                    follow(found)
                                }
                            }
                        }
                    }
                    if (results.isEmpty()) matched?.let {
                        return@withTimeoutOrNull embedded(it,name,catalog.titles.first())
                    }
                    results.map { link ->
                        Stream(name, catalog.titles.first(), null, link, null, null, null, null, null, name, null)
                    }
                }.orEmpty()
            }
        }
    }
}
