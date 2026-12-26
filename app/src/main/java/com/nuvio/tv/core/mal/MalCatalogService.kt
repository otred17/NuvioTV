package com.nuvio.tv.core.mal

import android.content.Context
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.MalSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbDetailsResponse
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.data.repository.SimklIdResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.squareup.moshi.Moshi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class MalCatalogService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: MalSettingsDataStore,
    private val tmdbApi: TmdbApi,
    private val tmdbService: TmdbService,
    private val simklResolver: SimklIdResolver,
    @Named("tmdb") tmdbRetrofit: Retrofit,
    moshi: Moshi
) {
    private val malApi = Retrofit.Builder()
        .baseUrl(MAL_API_BASE + "/")
        // Client ID is sent only to the official HTTPS host; never follow redirects.
        .client(OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build())
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build().create(MalCatalogApi::class.java)
    private val tmdbSearchApi = tmdbRetrofit.create(MalTmdbSearchApi::class.java)
    private val malRequests = Semaphore(2)
    private val mapRequests = Semaphore(4)
    private val aliasRequests = Semaphore(6)
    private val discoveryRequests = Semaphore(2)

    private data class Mapping(val english: MalTmdbCandidate, val localized: TmdbDetailsResponse)
    private data class CachedMapping(val mapping: Mapping, val expiresAt: Long)
    private val mappings = ConcurrentHashMap<Int, CachedMapping>()

    private data class Available(val profile: Int, val revision: Long, val expiresAt: Long)
    @Volatile private var available: Available? = null

    val settings = settingsStore.settings

    suspend fun activeAddon(): Addon? = addonFor(settingsStore.snapshot())

    fun discoveryAddon(): Addon? =
        tmdbService.apiKey().takeIf(String::isNotBlank)?.let { tmdbDiscoveryAddon(context) }

    suspend fun discoveryCatalog(
        catalogId: String, catalogName: String, type: String, skip: Int
    ): NetworkResult<CatalogRow> {
        val list = TmdbDiscoveryList.entries.firstOrNull { it.catalogId == catalogId && (if (it.movie) "movie" else "series") == type }
            ?: return NetworkResult.Error(context.getString(R.string.discovery_unavailable))
        val key = tmdbService.apiKey().takeIf(String::isNotBlank)
            ?: return NetworkResult.Error(context.getString(R.string.discovery_unavailable))
        val profile = settingsStore.activeProfileId()
        val startPage = if (list.ranked) 1 else skip.coerceAtLeast(0) / 20 + 1
        if (list.ranked && skip > 0) return NetworkResult.Error(context.getString(R.string.discovery_unavailable))
        return try {
            val all = mutableListOf<com.nuvio.tv.data.remote.api.TmdbDiscoverResult>()
            var page = startPage
            var hasMore = false
            // Only a second page if exclusions leave a top-ten row short.
            for (attempt in 0 until (if (list.ranked) 2 else 1)) {
                if (attempt > 0 && (!hasMore || discoveryPreviews(all, list).size >= 10)) break
                val response = discoveryRequests.withPermit {
                    if (list.ranked) tmdbApi.trendingToday(list.kind, key, "ar-SA", page)
                    else tmdbApi.officialCatalog(
                        list.kind, list.endpoint, key, "ar-SA", page,
                        region = if (list == TmdbDiscoveryList.NOW_PLAYING) "SA" else null
                    )
                }
                val body = response.body()
                if (!response.isSuccessful || body == null) {
                    if (all.isEmpty()) return NetworkResult.Error(context.getString(R.string.discovery_unavailable), response.code())
                    break
                }
                all += body.results.orEmpty()
                hasMore = page < (body.totalPages ?: page) && body.results.orEmpty().isNotEmpty()
                if (hasMore) page++ else break
            }
            if (profile != settingsStore.activeProfileId()) {
                return NetworkResult.Error(context.getString(R.string.discovery_unavailable))
            }
            NetworkResult.Success(CatalogRow(
                addonId = TMDB_DISCOVERY_ID, addonName = "TMDB", addonBaseUrl = TMDB_DISCOVERY_BASE,
                catalogId = catalogId, catalogName = catalogName, type = list.type, rawType = type,
                items = discoveryPreviews(all, list), hasMore = !list.ranked && hasMore,
                supportsSkip = !list.ranked, currentPage = startPage - 1,
                skipStep = if (list.ranked) 10 else 20, nextSkip = startPage * 20
            ))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            NetworkResult.Error(context.getString(R.string.discovery_unavailable))
        }
    }

    fun addonFor(settings: MalSettings): Addon? =
        if (settings.profileId != settingsStore.activeProfileId()) null else (
            malCatalogAddon(
                settings,
                context.getString(R.string.mal_top_series),
                context.getString(R.string.mal_airing),
                context.getString(R.string.mal_movies),
                context.getString(R.string.mal_search_series),
                context.getString(R.string.mal_search_movies),
                context.getString(R.string.mal_seasonal),
                context.getString(R.string.mal_popular),
                context.getString(R.string.mal_favorite),
                context.getString(R.string.mal_seasonal_top_series),
                context.getString(R.string.mal_seasonal_top_movies)
            ) ?: malFallbackAddon(
                settings, context.getString(R.string.mal_fallback_source),
                context.getString(R.string.mal_fallback_series), context.getString(R.string.mal_fallback_movies)
            )
        )

    suspend fun validateClientId(raw: String): Boolean {
        val value = raw.trim()
        if (value.length !in 1..128 || !value.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return false
        return try {
            malRequests.withPermit { malApi.ranking(value, "tv", 1, 0).isSuccessful }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    fun hasWorkingCatalog(): Boolean {
        val state = settingsStore.settings.value
        val stamp = available ?: return false
        return state.configured && state.profileId == settingsStore.activeProfileId() &&
            stamp.profile == state.profileId && stamp.revision == state.revision &&
            stamp.expiresAt > System.currentTimeMillis()
    }

    /** Keep original entries whenever MAL is absent/unavailable, or anime identity is ambiguous. */
    fun separateTmdbItems(addonId: String, addonName: String, items: List<MetaPreview>): List<MetaPreview> =
        if (hasWorkingCatalog() && isTmdbCatalog(addonId, addonName)) {
            // The trusted mapped TMDB identity also catches rows where an addon omitted genres.
            val mapped = mappings.values.map { it.mapping }.map { mapping ->
                val actualType = if (!mapping.english.releaseDate.isNullOrBlank()) ContentType.MOVIE else ContentType.SERIES
                actualType to ("tmdb:" + mapping.english.id)
            }.toSet()
            items.filterNot { item -> isKnownAnime(item) || (item.type to item.id) in mapped }
        } else items

    suspend fun catalog(
        catalogId: String, catalogName: String, type: String, skip: Int, extraArgs: Map<String, String>
    ): NetworkResult<CatalogRow> {
        val settings = settingsStore.snapshot()
        if (!settings.configured || settings.profileId != settingsStore.activeProfileId()) {
            return NetworkResult.Error(context.getString(R.string.mal_missing_client))
        }
        val ranked = isRankedMalCatalog(catalogId)
        val movie = catalogId == MAL_MOVIES || catalogId == MAL_SEARCH_MOVIES || catalogId == MAL_SEASONAL_TOP_MOVIES
        val expectedType = if (movie) "movie" else "series"
        if (type != expectedType || catalogId !in setOf(MAL_TOP_SERIES, MAL_AIRING, MAL_MOVIES, MAL_SEASONAL, MAL_POPULAR, MAL_FAVORITE, MAL_SEARCH_SERIES, MAL_SEARCH_MOVIES, MAL_SEASONAL_TOP_SERIES, MAL_SEASONAL_TOP_MOVIES)) {
            return NetworkResult.Error(context.getString(R.string.mal_unavailable))
        }
        if (catalogId in setOf(MAL_TOP_SERIES, MAL_POPULAR, MAL_FAVORITE) && !settings.topSeries ||
            catalogId in setOf(MAL_AIRING, MAL_SEASONAL, MAL_SEASONAL_TOP_SERIES, MAL_SEASONAL_TOP_MOVIES) && !settings.airing || movie && !settings.movies && !catalogId.equals(MAL_SEARCH_MOVIES)) {
            return NetworkResult.Error(context.getString(R.string.mal_unavailable))
        }
        val offset = if (ranked) 0 else skip.coerceIn(0, 10000)
        val search = catalogId == MAL_SEARCH_SERIES || catalogId == MAL_SEARCH_MOVIES
        val query = extraArgs["search"].orEmpty().trim().take(150)
        if (search && query.length < 2) {
            return NetworkResult.Success(row(catalogId, catalogName, expectedType, offset, offset, emptyList(), false, extraArgs))
        }

        return try {
            var nextOffset = offset
            var hasMore = false
            var mapped = emptyList<MetaPreview>()
            // At most two bounded pages when the first has no safely mapped titles.
            for (attempt in 0 until (if (ranked) 3 else 2)) {
                val response = malRequests.withPermit {
                    if (search) malApi.search(settings.clientId, query, MAL_PAGE_SIZE, nextOffset)
                    else if (catalogId == MAL_SEASONAL || ranked) {
                        // MAL's seasonal list is ranked by real list-user membership, not a fictional daily score.
                        val now = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                        val season = when (now.monthValue) {
                            in 1..3 -> "winter"
                            in 4..6 -> "spring"
                            in 7..9 -> "summer"
                            else -> "fall"
                        }
                        malApi.seasonal(settings.clientId, now.year, season, limit = if (ranked) 24 else MAL_PAGE_SIZE, offset = nextOffset)
                    } else malApi.ranking(settings.clientId, when (catalogId) {
                        MAL_AIRING -> "airing"
                        MAL_MOVIES -> "movie"
                        MAL_POPULAR -> "bypopularity"
                        MAL_FAVORITE -> "favorite"
                        else -> "tv"
                    }, MAL_PAGE_SIZE, nextOffset)
                }
                val page = response.body()
                if (!response.isSuccessful || page == null) {
                    if (ranked && mapped.isNotEmpty()) break
                    if (available?.profile == settings.profileId) available = null
                    return NetworkResult.Error(context.getString(R.string.mal_unavailable), response.code())
                }
                // Only supported movies and episodic television; do not invent episode mappings for OVAs.
                val nodes = page.data.map { it.node }
                    .filter { it.id > 0 && it.nsfw != "black" && it.mediaType == (if (movie) "movie" else "tv") }
                val nextMapped = coroutineScope {
                    nodes.map { node ->
                        async {
                            mapRequests.withPermit {
                                withTimeoutOrNull(10_000L) {
                                    try {
                                        resolve(node)?.let { preview(node, it, settings) }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        null
                                    }
                                }
                            }
                        }
                    }.awaitAll().filterNotNull().distinctBy { it.id }
                }
                mapped = (mapped + nextMapped).distinctBy { it.id }.let { if (ranked) it.take(10) else it }
                nextOffset += page.data.size
                hasMore = page.data.isNotEmpty() && !page.paging?.next.isNullOrBlank()
                if ((if (ranked) mapped.size >= 10 else mapped.isNotEmpty()) || !hasMore || search) break
            }

            // A profile change or config revision while fetching must not publish stale results.
            val nowSettings = settingsStore.snapshot()
            if (nowSettings.profileId != settings.profileId || nowSettings.revision != settings.revision) {
                return NetworkResult.Error(context.getString(R.string.mal_unavailable))
            }
            if (mapped.isNotEmpty()) {
                available = Available(settings.profileId, settings.revision, System.currentTimeMillis() + 20 * 60_000L)
            }
            NetworkResult.Success(row(catalogId, catalogName, expectedType, offset, nextOffset, mapped, !ranked && hasMore, extraArgs))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (available?.profile == settings.profileId) available = null
            NetworkResult.Error(context.getString(R.string.mal_unavailable))
        }
    }

    /** No MAL data is claimed in this interim mode. Use TMDB's targeted discovery API. */
    suspend fun fallbackCatalog(
        catalogId: String, catalogName: String, type: String, skip: Int, extraArgs: Map<String, String>
    ): NetworkResult<CatalogRow> {
        val settings = settingsStore.snapshot()
        val movie = catalogId == MAL_FALLBACK_MOVIES
        if (!settings.enabled || settings.clientId.isNotBlank() ||
            catalogId !in setOf(MAL_FALLBACK_SERIES, MAL_FALLBACK_MOVIES) ||
            type != (if (movie) "movie" else "series") ||
            (movie && !settings.movies) || (!movie && !settings.topSeries)
        ) return NetworkResult.Error(context.getString(R.string.mal_missing_client))

        val key = tmdbService.apiKey().takeIf { it.isNotBlank() }
            ?: return NetworkResult.Error(context.getString(R.string.mal_unavailable))
        val offset = skip.coerceIn(0, 10000)
        val page = offset / 20 + 1
        return try {
            val response = mapRequests.withPermit {
                // Only animation with Japanese original language: no ordinary animation/live action.
                if (movie) tmdbApi.discoverMovies(
                    key, language = "ar-SA", page = page, sortBy = "popularity.desc",
                    withGenres = "16", withOriginalLanguage = "ja"
                ) else tmdbApi.discoverTv(
                    key, language = "ar-SA", page = page, sortBy = "popularity.desc",
                    withGenres = "16", withOriginalLanguage = "ja"
                )
            }
            val body = response.body()
            if (!response.isSuccessful || body == null) {
                return NetworkResult.Error(context.getString(R.string.mal_unavailable), response.code())
            }
            val entries = body.results.orEmpty()
            val contentType = if (movie) ContentType.MOVIE else ContentType.SERIES
            val items = entries.mapNotNull { item ->
                if (item.id <= 0) return@mapNotNull null
                val title = (if (movie) item.title else item.name)?.takeIf(String::isNotBlank)
                    ?: (if (movie) item.originalTitle else item.originalName)?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                val poster = image(item.posterPath, "w500") ?: image(item.backdropPath, "w780")
                    ?: return@mapNotNull null
                MetaPreview(
                    id = "tmdb:" + item.id, type = contentType, name = title,
                    poster = poster, posterShape = PosterShape.POSTER,
                    background = image(item.backdropPath, "w1280"), logo = null,
                    description = item.overview?.takeIf { settings.synopsis && it.isNotBlank() },
                    releaseInfo = (if (movie) item.releaseDate else item.firstAirDate)?.take(4),
                    imdbRating = null, genres = listOf(context.getString(R.string.mal_anime_genre)),
                    language = "ja", country = "JP"
                )
            }.distinctBy { it.id }
            val current = settingsStore.snapshot()
            if (current.profileId != settings.profileId || current.revision != settings.revision) {
                return NetworkResult.Error(context.getString(R.string.mal_unavailable))
            }
            // Deliberately do not mark MAL working or remove items from any existing TMDB row.
            NetworkResult.Success(CatalogRow(
                addonId = MAL_FALLBACK_ID, addonName = context.getString(R.string.mal_fallback_source),
                addonBaseUrl = MAL_FALLBACK_BASE, catalogId = catalogId, catalogName = catalogName,
                type = contentType, rawType = type, items = items,
                hasMore = entries.isNotEmpty() && page < (body.totalPages ?: page),
                supportsSkip = true, currentPage = page - 1, skipStep = 20,
                nextSkip = page * 20, extraArgs = extraArgs
            ))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            NetworkResult.Error(context.getString(R.string.mal_unavailable))
        }
    }

    private fun row(
        catalogId: String, catalogName: String, type: String, offset: Int, nextOffset: Int,
        items: List<MetaPreview>, hasMore: Boolean, extraArgs: Map<String, String>
    ) = CatalogRow(
        addonId = MAL_ADDON_ID, addonName = "MyAnimeList", addonBaseUrl = MAL_ADDON_BASE,
        catalogId = catalogId, catalogName = catalogName,
        type = ContentType.fromString(type), rawType = type, items = items,
        hasMore = hasMore, supportsSkip = !isRankedMalCatalog(catalogId), currentPage = offset / MAL_PAGE_SIZE,
        skipStep = if (isRankedMalCatalog(catalogId)) 10 else MAL_PAGE_SIZE, nextSkip = nextOffset, extraArgs = extraArgs
    )

    /**
     * Only a complete, unambiguous MAL entry may flatten source seasons.
     * We never synthesize a playback ID, season, episode or missing video.
     */
    suspend fun episodeLayout(meta: Meta): Meta {
        if (!isKnownAnime(meta) || meta.videos.isEmpty() || meta.type == ContentType.MOVIE) return meta
        val settings = settingsStore.snapshot()
        if (!settings.configured) return meta
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(4_000L) {
                try {
                    val nativeMalId = meta.id.takeIf { it.startsWith("mal:") }
                        ?.substringAfter("mal:")?.toIntOrNull()
                    val imdb = meta.imdbId?.takeIf { it.startsWith("tt") } ?: meta.id.takeIf { it.startsWith("tt") }
                        ?: if (meta.id.startsWith("tmdb:")) meta.id.substringAfter("tmdb:").toIntOrNull()
                            ?.let { tmdbService.tmdbToImdb(it, meta.apiType) } else null
                    val source = meta.id.substringBefore(':').lowercase(java.util.Locale.ROOT)
                    val sourceId = meta.id.substringAfter(':', "").takeIf { it.toIntOrNull()?.let { n -> n > 0 } == true }
                    val nativeAnime = source in setOf("kitsu", "anilist") && sourceId != null
                    val ids = when {
                        nativeMalId != null -> null
                        nativeAnime -> simklResolver.resolveIds(source, sourceId!!, "anime")
                        else -> imdb?.let { simklResolver.resolveIds("imdb", it) }
                    }
                    if (nativeMalId == null && ids?.type != "anime") return@withTimeoutOrNull meta
                    val malId = nativeMalId ?: ids?.mal?.toIntOrNull() ?: return@withTimeoutOrNull meta
                    val response = malRequests.withPermit { malApi.details(settings.clientId, malId) }
                    val count = response.body()?.takeIf { response.isSuccessful && it.id == malId && it.mediaType == "tv" }
                        ?.numEpisodes?.takeIf { it > 0 } ?: return@withTimeoutOrNull meta
                    val coordinates = if (nativeMalId != null || nativeAnime) {
                        val prefix = if (nativeMalId != null) "mal:$malId:" else "$source:$sourceId:"
                        meta.videos.mapNotNull { video ->
                            val ordinal = video.id.takeIf { it.startsWith(prefix) }
                                ?.removePrefix(prefix)?.toIntOrNull()
                            ordinal?.let { video.id to it }
                        }
                    } else {
                        val verifiedIds = ids ?: return@withTimeoutOrNull meta
                        val mapping = simklResolver.getEpisodeMapping(verifiedIds.simklId, verifiedIds.type)
                        meta.videos.mapNotNull { video ->
                            val season = video.imdbSeason ?: video.season
                            val episode = video.imdbEpisode ?: video.episode
                            val match = mapping.singleOrNull { it.tvdbSeason == season && it.tvdbEpisode == episode }
                            match?.let { video.id to it.animeEpisode }
                        }
                    }
                    if (settingsStore.activeProfileId() != settings.profileId) return@withTimeoutOrNull meta
                    applyVerifiedMalLayout(meta, count, coordinates)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    meta
                }
            } ?: meta
        }
    }

    private suspend fun resolve(node: MalAnimeNode): Mapping? {
        val now = System.currentTimeMillis()
        mappings[node.id]?.takeIf { it.expiresAt > now }?.let { return it.mapping }
        val key = tmdbService.apiKey().takeIf { it.isNotBlank() } ?: return null
        val movie = node.mediaType == "movie"
        val kind = if (movie) "movie" else "tv"
        // English/original aliases only. Distinct results across queries must still be unambiguous.
        val names = listOf(node.title, node.alternativeTitles?.en, node.alternativeTitles?.ja)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.distinctBy(::normalizeAnimeTitle).take(3)
        val candidates = coroutineScope {
            names.map { name -> async {
                aliasRequests.withPermit {
                    val response = tmdbSearchApi.search(kind, key, name)
                    if (response.isSuccessful) response.body()?.results.orEmpty() else emptyList()
                }
            } }.awaitAll().flatten()
        }
        val selected = selectAnimeTmdbMatch(node, candidates) ?: return null
        val details = if (movie) tmdbApi.getMovieDetails(selected.id, key, "ar-SA")
            else tmdbApi.getTvDetails(selected.id, key, "ar-SA")
        val localized = details.body()?.takeIf {
            details.isSuccessful && it.id == selected.id && isJapaneseAnimation(
                it.genres.orEmpty().map { g -> g.id }, it.originalLanguage,
                it.originCountry.orEmpty() + it.productionCountries.orEmpty().mapNotNull { c -> c.iso31661 }
            )
        } ?: return null
        val entry = Mapping(selected, localized)
        // Bound the in-memory cache; no client ID, anime user data or streaming link is stored.
        if (mappings.size >= 256) mappings.clear()
        mappings[node.id] = CachedMapping(entry, now + 30 * 60_000L)
        return entry
    }

    private fun image(path: String?, size: String): String? =
        path?.takeIf { it.startsWith("/") && !it.startsWith("//") }
            ?.let { "https://image.tmdb.org/t/p/" + size + it }

    private fun preview(node: MalAnimeNode, mapping: Mapping, settings: MalSettings): MetaPreview? {
        val movie = node.mediaType == "movie"
        val detail = mapping.localized
        val raw = mapping.english
        val title = (if (movie) detail.title else detail.name)?.takeIf(String::isNotBlank)
            ?: (if (movie) raw.title else raw.name)?.takeIf(String::isNotBlank)
            ?: node.title
        val path = if (settings.preferArabicArtwork) detail.posterPath ?: raw.posterPath
            else raw.posterPath ?: detail.posterPath
        val backdrop = detail.backdropPath ?: raw.backdropPath
        val poster = image(path, "w500") ?: image(backdrop, "w780") ?: return null
        return MetaPreview(
            // Use the same canonical identity as native TMDB recommendations.
            id = "tmdb:" + detail.id,
            type = if (movie) ContentType.MOVIE else ContentType.SERIES,
            name = title,
            poster = poster,
            posterShape = PosterShape.POSTER,
            background = image(backdrop, "w1280"),
            logo = null,
            description = detail.overview?.takeIf { settings.synopsis && it.isNotBlank() },
            releaseInfo = (if (movie) detail.releaseDate else detail.firstAirDate)?.take(4),
            // MAL scores are not IMDb scores; never put a MAL rating under an IMDb label.
            imdbRating = null,
            genres = detail.genres.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) },
            runtime = (detail.runtime ?: detail.episodeRunTime?.firstOrNull())?.toString(),
            status = detail.status,
            language = detail.originalLanguage,
            country = "JP"
        )
    }
}
