package com.nuvio.tv.core.plugin.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.nuvio.tv.core.plugin.TestDiagnostics
import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ExtExtensionRunner"
private const val EXECUTION_TIMEOUT_MS = 120_000L
// Per-provider loadLinks cap. Mega-aggregators (Phisher StreamPlay, Ultima,
// TorraStream) scrape many source sites in parallel and happily burn through
// minutes — cap them at 60s and return the partial link set collected so far.
private const val LOADLINKS_TIMEOUT_MS = 60_000L
private const val SEARCH_TIMEOUT_MS = 20_000L
private const val LOAD_TIMEOUT_MS = 25_000L
private const val MAX_ALT_TITLES = 8
private const val MAX_PROVIDER_LINKS = 150
private const val MAX_PROVIDER_SUBTITLES = 200
private const val SEARCH_BUDGET_MS = 45_000L

/**
 * Executes external DEX extensions by bridging between NuvioTV's TMDB ID-based system
 * and the extensions' text search-based API.
 *
 * Flow: TMDB ID → title lookup → search() → match → load() → loadLinks() → LocalScraperResult
 */
@Singleton
class ExternalExtensionRunner @Inject constructor(
    private val extensionLoader: ExternalExtensionLoader,
    private val extractorRegistry: ExternalExtractorRegistry,
    private val identityLookup: CloudStreamIdentityLookup
) {
    internal suspend fun warmIdentity(id: String, type: String): CloudStreamCatalog? = identityLookup.get(id, type)
    internal fun cachedIdentity(id: String, type: String): CloudStreamCatalog? = identityLookup.cached(id, type)
    internal fun providerProfile(id: String): CloudStreamProviderProfile? = extensionLoader.cachedApi(id)?.let { api ->
        CloudStreamProviderProfile(runCatching { api.supportedTypes.map { it.name }.toSet() }.getOrDefault(emptySet()),
            runCatching { api.lang }.getOrNull())
    }

    suspend fun execute(
        scraperId: String,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (List<LocalScraperResult>) -> Unit = {}
    ): List<LocalScraperResult> = withContext(Dispatchers.IO) {
        extensionLoader.ensureExtractorsLoaded(listOf(scraperId))

        val api = extensionLoader.getApi(scraperId)
        if (api == null) {
            Log.e(TAG, "No API loaded for scraper: $scraperId")
            return@withContext emptyList()
        }

        try {
            executeInternal(api, tmdbId, mediaType, season, episode, onPartial)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Extension ${api.name} failed: ${e.javaClass.simpleName}: ${e.message}", e)
            emptyList()
        } catch (e: Error) {
            val missing = extractMissingClass(e)
            if (missing != null) {
                Log.e(TAG, "Extension ${api.name} MISSING CLASS: $missing", e)
            } else {
                Log.e(TAG, "Extension ${api.name} linkage error: ${e.javaClass.simpleName}: ${e.message}", e)
            }
            emptyList()
        }
    }

    suspend fun executeWithDiagnostics(
        scraperId: String,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        diagnostics: TestDiagnostics
    ): List<LocalScraperResult> = withContext(Dispatchers.IO) {
        extensionLoader.ensureExtractorsLoaded(listOf(scraperId), diagnostics)

        diagnostics.addStep("Loading DEX extension...")
        val apis = extensionLoader.loadExtensionWithDiagnostics(scraperId, diagnostics)
        val api = apis.firstOrNull()

        if (api == null) {
            diagnostics.addStep("No MainAPI available after load")
            return@withContext emptyList()
        }

        diagnostics.addStep("Using MainAPI: ${api.name} (${api.javaClass.simpleName})")
        val isTmdb = api is TmdbProvider
        diagnostics.addStep("Provider type: ${if (isTmdb) "TmdbProvider" else "search-based"}")

        withTimeoutOrNull(EXECUTION_TIMEOUT_MS) {
            try {
                if (isTmdb) {
                    executeTmdbProviderWithDiagnostics(api, tmdbId, mediaType, season, episode, diagnostics)
                } else {
                    executeSearchBasedWithDiagnostics(api, tmdbId, mediaType, season, episode, diagnostics)
                }
            } catch (e: Error) {
                Log.e(TAG, "Diagnostic ${api.name} error: ${e.javaClass.simpleName}: ${e.message}", e)
                diagnostics.addStep("Runtime error: ${e.javaClass.simpleName}")
                diagnostics.addStep("Detail: ${e.message?.take(300)}")
                emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "Diagnostic ${api.name} exception: ${e.javaClass.simpleName}: ${e.message}", e)
                diagnostics.addStep("Runtime exception: ${e.javaClass.simpleName}: ${e.message?.take(300)}")
                emptyList()
            }
        } ?: run {
            diagnostics.addStep("TIMEOUT after ${EXECUTION_TIMEOUT_MS}ms")
            emptyList()
        }
    }

    private suspend fun executeTmdbProviderWithDiagnostics(
        api: MainAPI, tmdbId: String, mediaType: String, season: Int?, episode: Int?,
        diagnostics: TestDiagnostics
    ): List<LocalScraperResult> {
        diagnostics.addStep("Validating TMDB identity and episode S${season}E${episode}")
        return executeTmdbProvider(api, tmdbId, mediaType, season, episode, {}).also {
            diagnostics.addStep("Validated links: ${it.size}")
        }
    }

    private suspend fun executeSearchBasedWithDiagnostics(
        api: MainAPI, tmdbId: String, mediaType: String, season: Int?, episode: Int?,
        diagnostics: TestDiagnostics
    ): List<LocalScraperResult> {
        diagnostics.addStep("Searching multilingual identity and validating S${season}E${episode}")
        return executeSearchBased(api, tmdbId, mediaType, season, episode, {}, diagnostics::addStep).also {
            diagnostics.addStep("Validated links: ${it.size}")
        }
    }

    private fun extractMissingClass(e: Error): String? {
        val msg = e.message ?: return null
        val match = Regex("""(?:L?)([\w/.]+)(?:;)?""").find(msg)
        return match?.groupValues?.get(1)?.replace('/', '.')
    }

    private suspend fun executeInternal(
        api: MainAPI,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (List<LocalScraperResult>) -> Unit
    ): List<LocalScraperResult> {
        if (api is TmdbProvider) {
            return executeTmdbProvider(api, tmdbId, mediaType, season, episode, onPartial)
        }
        return executeSearchBased(api, tmdbId, mediaType, season, episode, onPartial)
    }

    /**
     * Execute a TmdbProvider extension using the same flow as CloudStream:
     * 1. Construct the JSON that the extension's load() expects
     * 2. Call api.load(json) → extension fetches metadata, constructs its internal LinkData
     * 3. Extract the data string from the LoadResponse
     * 4. Call api.loadLinks(data, ...) → extension resolves streams
     *
     * TmdbProvider extensions (StreamPlay, Ultima, etc.) override load() to accept
     * JSON like {"id":803796,"type":"movie"}, NOT a TMDB URL. They then construct
     * their own internal data classes (LinkData) with fields like "id", "imdbId",
     * "title" etc. that differ from TmdbLink's field names.
     */
    private suspend fun executeTmdbProvider(
        api: MainAPI,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (List<LocalScraperResult>) -> Unit
    ): List<LocalScraperResult> = coroutineScope {
        val tmdbIdInt = tmdbId.toIntOrNull()?.takeIf { it > 0 } ?: return@coroutineScope emptyList()
        val isMovie = mediaType.lowercase() == "movie"
        val identity = if (!isMovie && (season == null || season > 1 || tmdbIdInt == 74823))
            async(Dispatchers.IO) { identityLookup.get(tmdbId, mediaType) } else null
        val type = if (isMovie) "movie" else "tv"

        // Construct the JSON that TmdbProvider extensions expect in load()
        // This matches what their search() returns as URLs
        val loadJson = """{"id":$tmdbIdInt,"type":"$type"}"""

        Log.d(TAG, "TmdbProvider ${api.name}: load($loadJson)")
        val loadResponse = try {
            withTimeoutOrNull(LOAD_TIMEOUT_MS) { api.load(loadJson) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "TmdbProvider ${api.name} load(json) threw: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
            null
        } catch (e: Error) {
            val missing = extractMissingClass(e)
            Log.w(TAG, "TmdbProvider ${api.name} load(json) error: ${missing ?: e.message?.take(100)}")
            null
        }

        if (loadResponse != null) {
            Log.d(TAG, "TmdbProvider ${api.name}: loaded ${loadResponse.javaClass.simpleName}")
            val data = extractData(loadResponse, mediaType, season, episode, identity?.await()?.seasons.orEmpty(), maxBroadcastEpisodes = if (tmdbIdInt == 74823) 131 else null)
            if (data != null) {
                Log.d(TAG, "TmdbProvider ${api.name}: loadLinks data=${data.take(200)}")
                return@coroutineScope executeTmdbLoadLinks(api, data, onPartial)
            }
            Log.w(TAG, "TmdbProvider ${api.name}: no data for S${season}E${episode}")
        }

        // Fallback: try with TMDB URL format (standard TmdbProvider.load())
        val tmdbUrl = if (isMovie) {
            "https://www.themoviedb.org/movie/$tmdbId"
        } else {
            "https://www.themoviedb.org/tv/$tmdbId"
        }
        Log.d(TAG, "TmdbProvider ${api.name}: fallback load($tmdbUrl)")
        val fallbackResponse = try {
            withTimeoutOrNull(LOAD_TIMEOUT_MS) { api.load(tmdbUrl) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "TmdbProvider ${api.name} fallback load(url) threw: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
            null
        } catch (e: Error) { null }

        if (fallbackResponse != null) {
            val data = extractData(fallbackResponse, mediaType, season, episode, identity?.await()?.seasons.orEmpty(), maxBroadcastEpisodes = if (tmdbIdInt == 74823) 131 else null)
            if (data != null) {
                Log.d(TAG, "TmdbProvider ${api.name}: fallback loadLinks data=${data.take(200)}")
                return@coroutineScope executeTmdbLoadLinks(api, data, onPartial)
            }
        }

        Log.w(TAG, "TmdbProvider ${api.name}: both load() paths failed")
        emptyList()
    }

    private suspend fun executeTmdbLoadLinks(
        api: MainAPI,
        data: String,
        onPartial: (List<LocalScraperResult>) -> Unit
    ): List<LocalScraperResult> {
        // Use thread-safe list so links collected during loadLinks survive timeout
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val subtitles = java.util.Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val acceptingLinks = java.util.concurrent.atomic.AtomicBoolean(true)
        val partialState = CloudStreamPartialGate()

        // Wrap loadLinks in withTimeoutOrNull so the timeout cancels only this block
        // (returning null locally) rather than propagating cancellation out and
        // discarding the already-collected link set. This is the cancellation-scope
        // trick that lets us return partial results from mega-aggregators.
        val completed = try {
            withTimeoutOrNull(LOADLINKS_TIMEOUT_MS) {
                try {
                    api.loadLinks(
                        data = data,
                        isCasting = false,
                        subtitleCallback = { file ->
                            synchronized(subtitles) {
                                if (acceptingLinks.get() && subtitles.size < MAX_PROVIDER_SUBTITLES &&
                                    subtitles.none { it.url == file.url && it.lang == file.lang }) subtitles.add(file)
                            }
                        },
                        callback = { link -> collectAndPublishLink(link, links, subtitles, acceptingLinks, api.name, onPartial, this, partialState) }
                    )
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "TmdbProvider ${api.name} loadLinks threw: ${e.javaClass.simpleName} (${links.size} links collected)")
                    false
                } catch (e: Error) {
                    val missing = extractMissingClass(e)
                    Log.w(TAG, "TmdbProvider ${api.name} loadLinks error: ${missing ?: e.message} (${links.size} links collected)")
                    false
                }
            }
        } finally {
            synchronized(links) { acceptingLinks.set(false) }
        }
        if (completed == null) {
            Log.w(TAG, "TmdbProvider ${api.name} loadLinks timed out at ${LOADLINKS_TIMEOUT_MS}ms (${links.size} links collected so far)")
        }

        if (links.isEmpty()) {
            Log.w(TAG, "TmdbProvider ${api.name}: 0 links collected")
            return emptyList()
        }

        Log.d(TAG, "TmdbProvider ${api.name}: ${links.size} links, ${subtitles.size} subs")
        val domainSubtitles = synchronized(subtitles) { subtitles.toList() }.toDomainSubtitles(api.name)
        return synchronized(links) { links.toList() }.filterValid().map { link -> link.toLocalScraperResult(api.name, domainSubtitles) }
    }

    private suspend fun executeSearchBased(
        api: MainAPI,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (List<LocalScraperResult>) -> Unit,
        onStep: (String) -> Unit = {}
    ): List<LocalScraperResult> {
        val catalog = identityLookup.get(tmdbId, mediaType) ?: return emptyList()
        val movie = mediaType.equals("movie", true)
        val requestedSeason = season ?: episode?.let {
            CloudStreamCatalogMatcher.relativeNumber(it, catalog.seasons)?.first
        }
        val providerLanguage = runCatching { api.lang }.getOrNull()
        val turkishProvider = isCloudStreamTurkish(catalog.originalLanguage) && isCloudStreamTurkish(providerLanguage)
        val titles = cloudStreamSearchTitles(catalog,
            if (movie) catalog.titles else CloudStreamCatalogMatcher.baseTitles(catalog), providerLanguage)
        val primary = titles.firstOrNull() ?: return emptyList()
        onStep("Identity: $primary (${titles.size} aliases); target S${requestedSeason}E${episode}")
        val seenUrls = mutableSetOf<String>()
        val retryableLoads = mutableSetOf<String>()
        var loadAttempts = 0
        suspend fun resolve(outcome: SearchOutcome, limit: Int = 8): String? {
            val ranked = outcome.items.orEmpty().mapNotNull { result ->
                if (!compatibleType(result.type, movie)) return@mapNotNull null
                val match = CloudStreamCatalogMatcher.matchTitle(
                    result.name, getSearchResponseYear(result) ?: extractYearFromTitle(result.name),
                    catalog, requestedSeason, movie
                ) ?: return@mapNotNull null
                result to match
            }.sortedByDescending { it.second.score }
            for ((result, searchMatch) in ranked) {
                if (loadAttempts >= limit) break
                val rawUrl = result.url.takeIf { it.isNotBlank() && it != "[]" && it != "about:blank" } ?: continue
                val url = api.fixUrl(rawUrl)
                if (!seenUrls.add(url)) continue
                loadAttempts++
                onStep("Checking candidate: ${result.name}")
                val response = try {
                    withTimeoutOrNull(if (limit <= 2) 6_000L else 10_000L) { api.load(url) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "CloudStream load failed: ${api.name}: ${e.javaClass.simpleName}")
                    null
                } catch (e: Error) {
                    Log.w(TAG, "CloudStream load linkage failure: ${api.name}: ${e.javaClass.simpleName}")
                    null
                }
                if (response == null) {
                    if (retryableLoads.add(url)) seenUrls.remove(url)
                    continue
                }
                // Recheck loaded title. A provider can redirect its search result
                // to a different show or season; never trust a search title alone.
                val loadedMatch = CloudStreamCatalogMatcher.matchTitle(
                    response.name, extractYearFromTitle(response.name), catalog, requestedSeason, movie
                ) ?: continue
                if (searchMatch.scope.season != null && loadedMatch.scope.season != null &&
                    searchMatch.scope.season != loadedMatch.scope.season) continue
                if (searchMatch.scope.part != null && loadedMatch.scope.part != null &&
                    searchMatch.scope.part != loadedMatch.scope.part) continue
                // A scoped search result with a generic loaded page may still
                // contain explicit S/E coordinates, but not an assumed S1 list.
                val scope = loadedMatch.scope.copy(part = loadedMatch.scope.part ?: searchMatch.scope.part)
                var data = extractData(response, mediaType, season, episode, catalog.seasons, scope, maxBroadcastEpisodes = if (tmdbId == "74823") 131 else null)
                // Some split-cour catalogs number Part 2 from 1. Never infer an
                // offset from list size. Use unique official episode titles only
                // when the loaded page itself establishes the requested season.
                if (data == null && !movie && (scope.part ?: 1) > 1 &&
                    loadedMatch.scope.season != null && loadedMatch.scope.season == requestedSeason) {
                    val target = if (season != null) episode else episode?.let {
                        CloudStreamCatalogMatcher.relativeNumber(it, catalog.seasons)?.second
                    }
                    if (target != null && requestedSeason != null) {
                        val names = identityLookup.episodeTitles(tmdbId, requestedSeason, catalog.originalLanguage)
                        val count = catalog.seasons.singleOrNull { it.number == requestedSeason }?.count
                        if (count != null && count > 0 && (1..count).all { names[it].orEmpty().isNotEmpty() }) {
                            data = extractByEpisodeTitle(response, requestedSeason, target, names)
                        }
                    }
                }
                if (data != null) {
                    onStep("Verified work and episode: ${response.name}")
                    Log.d(TAG, "CloudStream matched ${api.name}: requested S${season}E${episode}")
                    return data
                }
            }
            return null
        }

        val data = withTimeoutOrNull(SEARCH_BUDGET_MS) {
            val first = trySearch(api, primary, 10_000L)
            var matched = resolve(first, limit = 2)
            if (matched == null && !first.hostUnreachable && !first.unsupported && loadAttempts < 8) {
                val queries = buildList {
                    if (turkishProvider && !movie && requestedSeason != null && requestedSeason > 1) {
                        add("$primary $requestedSeason. Sezon")
                        add("$primary Sezon $requestedSeason")
                    }
                    addAll(titles.drop(1).take(2))
                    if (!movie && requestedSeason != null && requestedSeason > 1) {
                        add("$primary Season $requestedSeason")
                        titles.firstOrNull { it.any { char -> char in '\u0600'..'\u06FF' } }?.let {
                            add("$it الموسم $requestedSeason")
                        }
                        catalog.seasons.firstOrNull { it.number == requestedSeason }?.name
                            ?.takeIf { it.isNotBlank() }?.let { add("$primary $it") }
                    }
                    addAll(titles.drop(1))
                    val simplified = primary.replace(Regex("[:\\-–—]"), " ").replace(Regex("\\s+"), " ").trim()
                    if (simplified != primary) add(simplified)
                }.distinctBy { it.lowercase(java.util.Locale.ROOT) }
                    .filterNot { it.equals(primary, ignoreCase = true) }.take(MAX_ALT_TITLES + 3)
                // MainAPI objects are third-party mutable instances, not guaranteed thread-safe.
                for (query in queries) {
                    val outcome = trySearch(api, query, 6_000L)
                    if (outcome.hostUnreachable || outcome.unsupported) break
                    matched = resolve(outcome)
                    if (matched != null || loadAttempts >= 8) break
                }
            }
            // Revisit a slow primary once, or consider remaining candidates after aliases.
            if (matched == null && !first.unsupported && loadAttempts < 8) {
                val remaining = if (first.items == null) {
                    kotlinx.coroutines.delay(350L)
                    trySearch(api, primary)
                } else first
                matched = resolve(remaining)
            }
            matched
        } ?: return emptyList()

        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val subtitles = java.util.Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val acceptingLinks = java.util.concurrent.atomic.AtomicBoolean(true)
        val partialState = CloudStreamPartialGate()

        val success = try {
            withTimeoutOrNull(LOADLINKS_TIMEOUT_MS) {
                try {
                    api.loadLinks(
                        data = data,
                        isCasting = false,
                        subtitleCallback = { file ->
                            synchronized(subtitles) {
                                if (acceptingLinks.get() && subtitles.size < MAX_PROVIDER_SUBTITLES &&
                                    subtitles.none { it.url == file.url && it.lang == file.lang }) subtitles.add(file)
                            }
                        },
                        callback = { link -> collectAndPublishLink(link, links, subtitles, acceptingLinks, api.name, onPartial, this, partialState) }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "SearchBased ${api.name} loadLinks threw: ${e.javaClass.simpleName}: ${e.message}", e)
                    false
                } catch (e: Error) {
                    val missing = extractMissingClass(e)
                    Log.e(TAG, "SearchBased ${api.name} loadLinks error: ${missing ?: e.message}", e)
                    false
                }
            }
        } finally {
            synchronized(links) { acceptingLinks.set(false) }
        }
        if (success == null) {
            Log.w(TAG, "SearchBased ${api.name} loadLinks timed out at ${LOADLINKS_TIMEOUT_MS}ms (${links.size} links collected so far)")
        }

        if (success != true && links.isEmpty()) {
            Log.w(TAG, "SearchBased ${api.name}: loadLinks returned false/null, 0 links")
            return emptyList()
        }

        Log.d(TAG, "SearchBased ${api.name}: ${links.size} links, ${subtitles.size} subs")
        val domainSubtitles = synchronized(subtitles) { subtitles.toList() }.toDomainSubtitles(api.name)
        return synchronized(links) { links.toList() }.filterValid().map { link -> link.toLocalScraperResult(api.name, domainSubtitles) }
    }

    private val titleYear = Regex("""[(（](19\d{2}|20\d{2})[)）]\s*$""")
    private fun extractYearFromTitle(text: String): Int? = titleYear.find(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun getSearchResponseYear(result: SearchResponse): Int? = when (result) {
        is MovieSearchResponse -> result.year
        is TvSeriesSearchResponse -> result.year
        is AnimeSearchResponse -> result.year
        else -> null
    }

    private fun compatibleType(type: TvType?, movie: Boolean): Boolean {
        if (type == null) return true
        val movieTypes = setOf(TvType.Movie, TvType.AnimeMovie, TvType.Documentary)
        val tvTypes = setOf(TvType.TvSeries, TvType.Anime, TvType.OVA, TvType.Cartoon, TvType.AsianDrama)
        return if (movie) type !in tvTypes else type !in movieTypes
    }

    private data class SearchOutcome(
        val items: List<SearchResponse>?,
        val hostUnreachable: Boolean = false,
        val unsupported: Boolean = false // provider didn't implement search()
    )

    private suspend fun trySearch(api: MainAPI, query: String, budgetMs: Long = SEARCH_TIMEOUT_MS): SearchOutcome = try {
        val items = withTimeoutOrNull(budgetMs) { api.search(query, 1)?.items }
        SearchOutcome(items)
    } catch (e: java.net.UnknownHostException) {
        Log.e(TAG, "SearchBased ${api.name} search(\"$query\") DNS fail: ${e.message}")
        SearchOutcome(null, hostUnreachable = true)
    } catch (e: NotImplementedError) {
        // Provider (e.g. live-sports scrapers) doesn't override search(); retries
        // with alt titles will all throw the same. Short-circuit.
        Log.e(TAG, "SearchBased ${api.name}: search() not implemented; skipping provider")
        SearchOutcome(null, unsupported = true)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "SearchBased ${api.name} search(\"$query\") threw: ${e.javaClass.simpleName}: ${e.message}", e)
        SearchOutcome(null)
    } catch (e: Error) {
        val missing = extractMissingClass(e)
        Log.e(TAG, "SearchBased ${api.name} search(\"$query\") error: ${missing ?: e.message}", e)
        SearchOutcome(null)
    }

    private fun extractData(
        response: LoadResponse,
        mediaType: String,
        season: Int?,
        episode: Int?,
        seasons: List<CloudStreamSeason>,
        scope: CloudStreamScope = CloudStreamScope(),
        maxBroadcastEpisodes: Int? = null
    ): String? {
        val movie = mediaType.equals("movie", true)
        return when (response) {
            is MovieLoadResponse -> if (movie) response.dataUrl else null
            is LiveStreamLoadResponse -> if (!movie && episode == null) response.dataUrl else null
            is TvSeriesLoadResponse -> if (!movie) findEpisode(response.episodes, season, episode, seasons, scope, maxBroadcastEpisodes)?.data else null
            is AnimeLoadResponse -> if (!movie) response.episodes.values.firstNotNullOfOrNull {
                findEpisode(it, season, episode, seasons, scope, maxBroadcastEpisodes)?.data
            } else null
            else -> null
        }
    }

    private fun extractByEpisodeTitle(response: LoadResponse, season: Int, target: Int, titles: Map<Int, List<String>>): String? {
        fun select(episodes: List<Episode>): String? {
            if (episodes.any { it.season != null && it.season != 1 && it.season != season }) return null
            val index = CloudStreamCatalogMatcher.episodeTitleIndex(episodes.map { it.name }, target, titles)
                ?: return null
            return episodes.getOrNull(index)?.data?.takeIf { it.isNotBlank() }
        }
        return when (response) {
            is TvSeriesLoadResponse -> select(response.episodes)
            is AnimeLoadResponse -> response.episodes.values.firstNotNullOfOrNull(::select)
            else -> null
        }
    }

    private fun findEpisode(
        episodes: List<Episode>, season: Int?, episode: Int?, seasons: List<CloudStreamSeason>,
        scope: CloudStreamScope, maxBroadcastEpisodes: Int?
    ): Episode? {
        val index = CloudStreamCatalogMatcher.episodeIndex(
            episodes.map { CloudStreamEpisode(it.season, it.episode) }, season, episode, seasons, scope, maxBroadcastEpisodes
        ) ?: return null
        return episodes.getOrNull(index)?.takeIf { it.data.isNotBlank() }
    }

    /** First link is immediate; subsequent links are batched for at most 120ms.
     * A trailing burst is flushed even when a provider hangs until its timeout. */
    private fun collectAndPublishLink(
        link: ExtractorLink,
        links: MutableList<ExtractorLink>,
        subtitles: MutableList<SubtitleFile>,
        acceptingLinks: java.util.concurrent.atomic.AtomicBoolean,
        provider: String,
        onPartial: (List<LocalScraperResult>) -> Unit,
        scope: CoroutineScope,
        state: CloudStreamPartialGate
    ) {
        if (listOf(link).filterValid().isEmpty()) return
        fun publish() {
            if (!acceptingLinks.get() || links.size <= state.publishedCount) return
            try {
                val knownSubtitles = synchronized(subtitles) { subtitles.toList() }.toDomainSubtitles(provider)
                onPartial(links.map { it.toLocalScraperResult(provider, knownSubtitles) })
                state.markPublished(links.size)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "Partial link presentation failed: ${e.javaClass.simpleName}")
            }
        }
        synchronized(links) {
            if (!acceptingLinks.get() || links.size >= MAX_PROVIDER_LINKS || links.any { it.url == link.url }) return
            links.add(link)
            if (state.immediate(links.size)) {
                publish()
            } else if (state.requestFlush()) {
                scope.launch {
                    delay(CLOUDSTREAM_PARTIAL_DELAY_MS)
                    synchronized(links) {
                        state.flushStarted()
                        publish()
                    }
                }
            }
        }
    }

    /** Filter out broken ExtractorLinks (invalid URLs, error strings, etc.) */
    private fun List<ExtractorLink>.filterValid(): List<ExtractorLink> {
        return distinctBy { it.url }.filter { link ->
            val url = link.url
            when {
                url.isBlank() -> false
                url == "error" || url == "null" -> false
                !url.startsWith("http://") && !url.startsWith("https://") -> false
                else -> true
            }.also { valid ->
                if (!valid) Log.w(TAG, "Filtered invalid link: source=${link.source}, url=${url.take(60)}")
            }
        }
    }

    private fun List<SubtitleFile>.toDomainSubtitles(addonName: String): List<com.nuvio.tv.domain.model.Subtitle> {
        return this.mapNotNull { file ->
            val subUrl = file.url.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val lang = file.lang.takeIf { it.isNotBlank() } ?: "Unknown"
            val fileHeaders = runCatching {
                val prop = file.javaClass.methods.find { it.name == "getHeaders" }
                @Suppress("UNCHECKED_CAST")
                prop?.invoke(file) as? Map<String, String>
            }.getOrNull()?.ifEmpty { null }

            com.nuvio.tv.domain.model.Subtitle(
                id = "$lang-$subUrl",
                url = subUrl,
                lang = lang,
                addonName = addonName,
                addonLogo = null,
                isStreamProvided = true,
                headers = fileHeaders
            )
        }
    }

    private fun ExtractorLink.toLocalScraperResult(
        providerName: String,
        subtitles: List<com.nuvio.tv.domain.model.Subtitle> = emptyList()
    ): LocalScraperResult {
        val qualityStr = Qualities.getStringByInt(quality).ifEmpty { null }
        val streamType = when (type) {
            ExtractorLinkType.M3U8 -> "hls"
            ExtractorLinkType.DASH -> "dash"
            else -> null
        }
        val allHeaders = buildMap {
            putAll(headers)
            if (referer.isNotBlank()) put("Referer", referer)
        }

        return LocalScraperResult(
            title = name,
            name = source,
            url = url,
            quality = qualityStr,
            type = streamType,
            headers = allHeaders.ifEmpty { null },
            provider = providerName,
            subtitles = subtitles
        )
    }
}
