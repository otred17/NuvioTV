package com.nuvio.tv.core.mal

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.Meta
import java.text.Normalizer
import java.util.Locale

/**
 * MAL identities are never passed to the playback layer. A TMDB match requires
 * exact normalized name, year, correct medium and Japanese animation metadata.
 */
internal fun normalizeAnimeTitle(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

internal fun isJapaneseAnimation(genreIds: List<Int>, originalLanguage: String?, countries: List<String>): Boolean =
    16 in genreIds && (originalLanguage.equals("ja", true) ||
        countries.any { it.equals("JP", true) })

internal fun selectAnimeTmdbMatch(node: MalAnimeNode, results: List<MalTmdbCandidate>): MalTmdbCandidate? {
    val year = node.startDate?.take(4)?.toIntOrNull() ?: return null
    val aliases = (listOf(node.title, node.alternativeTitles?.en, node.alternativeTitles?.ja) +
        node.alternativeTitles?.synonyms.orEmpty()).mapNotNull { raw ->
        raw?.let(::normalizeAnimeTitle)?.takeIf { it.length >= 2 }
    }.toSet()
    if (aliases.isEmpty()) return null
    val matches = results.filter { candidate ->
        candidate.id > 0 && candidate.adult != true &&
            candidate.dateFor(node.mediaType == "movie")?.take(4)?.toIntOrNull() == year &&
            isJapaneseAnimation(candidate.genreIds, candidate.originalLanguage, candidate.originCountry) &&
            listOf(candidate.title, candidate.name, candidate.originalTitle, candidate.originalName)
                .mapNotNull { it?.let(::normalizeAnimeTitle) }.any { it in aliases }
    }.distinctBy { it.id }
    // A same-year remake or duplicate title is not a safe mapping.
    return matches.singleOrNull()
}

private val animeGenreTags = setOf("anime", "أنمي", "انمي", "أنيمي", "انيمي")
private val animationGenreTags = setOf("animation", "رسوم متحركة", "الرسوم المتحركة", "رسوم متحرّكة")
private val japaneseCountryTags = setOf("jp", "japan", "اليابان", "يابان")

private fun isNativeAnimeId(id: String): Boolean = id.substringBefore(':').lowercase(Locale.ROOT) in setOf("mal", "kitsu", "anilist") && ':' in id

internal fun isKnownAnime(item: MetaPreview): Boolean = isNativeAnimeId(item.id) || isKnownAnime(item.rawType, item.genres, item.country, item.language)
internal fun isKnownAnime(item: Meta): Boolean = isNativeAnimeId(item.id) || isKnownAnime(item.rawType, item.genres, item.country, item.language)
private fun isKnownAnime(rawType: String, tags: List<String>, countryValue: String?, language: String?): Boolean {
    if (rawType.equals("anime", true)) return true
    val genres = tags.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    if (genres.any { it in animeGenreTags }) return true
    val country = countryValue.orEmpty().split(',', '،', '/', ';').map { it.trim().lowercase(Locale.ROOT) }
    val japanese = country.any { it in japaneseCountryTags } ||
        language.equals("ja", true) || language.equals("japanese", true) ||
        language == "اليابانية"
    return japanese && genres.any { it in animationGenreTags }
}

private val tmdbToken = Regex("(^|[^a-z0-9])tmdb($|[^a-z0-9])", RegexOption.IGNORE_CASE)

/** Identify only a catalog explicitly branded as TMDB, not arbitrary installed add-ons. */
internal fun isTmdbCatalog(addonId: String, addonName: String): Boolean =
    tmdbToken.containsMatchIn(addonId) || tmdbToken.containsMatchIn(addonName) ||
        addonName.trim().equals("The Movie Database", true)

data class MalSettings(
    val profileId: Int = 1,
    val clientId: String = "",
    val enabled: Boolean = false,
    val topSeries: Boolean = true,
    val airing: Boolean = true,
    val movies: Boolean = true,
    val preferArabicArtwork: Boolean = true,
    val synopsis: Boolean = true,
    val revision: Long = 0L
) {
    val configured: Boolean get() = enabled && clientId.isNotBlank()
}

/** All videos must belong to exactly one known MAL entry with no conflicting ordinal. */
internal fun applyVerifiedMalLayout(meta: Meta, count: Int, coordinates: List<Pair<String, Int>>): Meta {
    if (count <= 0 || meta.videos.size != count || coordinates.size != count) return meta
    val byId = coordinates.toMap()
    if (byId.size != count || byId.values.toSet() != (1..count).toSet()) return meta
    if (meta.videos.any { it.id !in byId } || meta.videos.map { it.id }.distinct().size != count) return meta
    return meta.copy(malEpisodeCount = count, videos = meta.videos.map { it.copy(displayEpisode = byId[it.id]) })
}

internal const val MAL_ADDON_ID = "filmr.myanimelist.catalog"
internal const val MAL_API_BASE = "https://api.myanimelist.net/v2"
internal const val MAL_ADDON_BASE = "filmr://catalog/myanimelist"
internal const val MAL_FALLBACK_ID = "filmr.anime.tmdb.fallback"
internal const val MAL_FALLBACK_BASE = "filmr://catalog/tmdb-anime"
internal const val MAL_FALLBACK_SERIES = "tmdb_anime_series_fallback"
internal const val MAL_FALLBACK_MOVIES = "tmdb_anime_movies_fallback"
internal const val MAL_PAGE_SIZE = 12
internal const val MAL_TOP_SERIES = "mal_top_series"
internal const val MAL_AIRING = "mal_airing"
internal const val MAL_MOVIES = "mal_movies"
internal const val MAL_SEASONAL = "mal_seasonal"
internal const val MAL_SEASONAL_TOP_SERIES = "mal_seasonal_top_series"
internal const val MAL_SEASONAL_TOP_MOVIES = "mal_seasonal_top_movies"
internal fun isRankedMalCatalog(id: String?) = id == MAL_SEASONAL_TOP_SERIES || id == MAL_SEASONAL_TOP_MOVIES
internal const val MAL_POPULAR = "mal_popular"
internal const val MAL_FAVORITE = "mal_favorite"
internal const val MAL_SEARCH_SERIES = "mal_search_series"
internal const val MAL_SEARCH_MOVIES = "mal_search_movies"

internal fun isMalCatalog(addonId: String, baseUrl: String): Boolean =
    addonId == MAL_ADDON_ID && baseUrl == MAL_ADDON_BASE

internal fun isAnimeFallbackCatalog(addonId: String, baseUrl: String): Boolean =
    addonId == MAL_FALLBACK_ID && baseUrl == MAL_FALLBACK_BASE

internal fun isVirtualAnimeCatalogBase(baseUrl: String): Boolean =
    baseUrl.trimEnd('/') == MAL_ADDON_BASE || baseUrl.trimEnd('/') == MAL_FALLBACK_BASE ||
        baseUrl.trimEnd('/') == TMDB_DISCOVERY_BASE

/** Virtual catalogs are local only; they do not register an installed scraper or meta provider. */
internal fun malCatalogAddon(
    settings: MalSettings,
    topName: String,
    airingName: String,
    moviesName: String,
    searchSeriesName: String,
    searchMoviesName: String,
    seasonalName: String = "Trending anime this season",
    popularName: String = "Most popular anime",
    favoriteName: String = "Fan-favorite anime",
    rankedSeriesName: String = "Top 10 anime this season",
    rankedMoviesName: String = "Top 10 anime films this season"
): Addon? {
    if (!settings.configured) return null
    fun descriptor(id: String, name: String, movie: Boolean = false, search: Boolean = false): CatalogDescriptor =
        CatalogDescriptor(
            id = id, name = name,
            type = if (movie) ContentType.MOVIE else ContentType.SERIES,
            extra = if (isRankedMalCatalog(id)) emptyList() else listOf(CatalogExtra("skip")) + if (search) listOf(CatalogExtra("search", isRequired = true)) else emptyList(),
            pageSize = if (isRankedMalCatalog(id)) 10 else MAL_PAGE_SIZE,
            showInHome = !search,
            hasExplicitShowInHome = true
        )
    val catalogs = buildList {
        if (settings.airing) {
            add(descriptor(MAL_SEASONAL_TOP_SERIES, rankedSeriesName))
            if (settings.movies) add(descriptor(MAL_SEASONAL_TOP_MOVIES, rankedMoviesName, movie = true))
            add(descriptor(MAL_SEASONAL, seasonalName))
            add(descriptor(MAL_AIRING, airingName))
        }
        if (settings.topSeries) add(descriptor(MAL_TOP_SERIES, topName))
        if (settings.movies) add(descriptor(MAL_MOVIES, moviesName, movie = true))
        if (settings.topSeries) {
            add(descriptor(MAL_POPULAR, popularName))
            add(descriptor(MAL_FAVORITE, favoriteName))
        }
        add(descriptor(MAL_SEARCH_SERIES, searchSeriesName, search = true))
        add(descriptor(MAL_SEARCH_MOVIES, searchMoviesName, movie = true, search = true))
    }
    return Addon(
        id = MAL_ADDON_ID, name = "MyAnimeList", version = "1",
        description = null, logo = null, baseUrl = MAL_ADDON_BASE,
        catalogs = catalogs,
        types = listOf(ContentType.SERIES, ContentType.MOVIE),
        resources = emptyList(),
        configVersion = settings.revision
    )
}

/** Explicitly labeled interim TMDB-only rows until the user configures their official MAL Client ID. */
internal fun malFallbackAddon(settings: MalSettings, name: String, seriesName: String, moviesName: String): Addon? {
    if (!settings.enabled || settings.clientId.isNotBlank()) return null
    val catalogs = buildList {
        if (settings.topSeries) add(CatalogDescriptor(
            type = ContentType.SERIES, id = MAL_FALLBACK_SERIES, name = seriesName,
            extra = listOf(CatalogExtra("skip")), pageSize = 20, showInHome = true, hasExplicitShowInHome = true
        ))
        if (settings.movies) add(CatalogDescriptor(
            type = ContentType.MOVIE, id = MAL_FALLBACK_MOVIES, name = moviesName,
            extra = listOf(CatalogExtra("skip")), pageSize = 20, showInHome = true, hasExplicitShowInHome = true
        ))
    }
    if (catalogs.isEmpty()) return null
    return Addon(
        id = MAL_FALLBACK_ID, name = name, version = "1",
        description = null, logo = null, baseUrl = MAL_FALLBACK_BASE,
        catalogs = catalogs, types = listOf(ContentType.SERIES, ContentType.MOVIE),
        resources = emptyList(), configVersion = settings.revision
    )
}
