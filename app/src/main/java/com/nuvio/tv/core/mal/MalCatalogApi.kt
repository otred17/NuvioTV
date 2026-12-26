package com.nuvio.tv.core.mal

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.Query

// MyAnimeList official public data endpoints; no private user-list or token access.
// https://myanimelist.net/apiconfig/references/api/v2
internal interface MalCatalogApi {
    @GET("anime/{id}")
    suspend fun details(
        @Header("X-MAL-CLIENT-ID") clientId: String,
        @Path("id") id: Int,
        @Query("fields") fields: String = "media_type,num_episodes"
    ): Response<MalAnimeNode>

    @GET("anime/ranking")
    suspend fun ranking(
        @Header("X-MAL-CLIENT-ID") clientId: String,
        @Query("ranking_type") rankingType: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("fields") fields: String = "alternative_titles,start_date,media_type,mean,nsfw"
    ): Response<MalPage>

    @GET("anime/season/{year}/{season}")
    suspend fun seasonal(
        @Header("X-MAL-CLIENT-ID") clientId: String,
        @Path("year") year: Int,
        @Path("season") season: String,
        @Query("sort") sort: String = "anime_num_list_users",
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("fields") fields: String = "alternative_titles,start_date,media_type,mean,nsfw"
    ): Response<MalPage>

    @GET("anime")
    suspend fun search(
        @Header("X-MAL-CLIENT-ID") clientId: String,
        @Query("q") query: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("nsfw") nsfw: Boolean = false,
        @Query("fields") fields: String = "alternative_titles,start_date,media_type,mean,nsfw"
    ): Response<MalPage>
}

@JsonClass(generateAdapter = true)
internal data class MalPage(
    val data: List<MalEntry> = emptyList(),
    val paging: MalPaging? = null
)

@JsonClass(generateAdapter = true)
internal data class MalEntry(val node: MalAnimeNode)

@JsonClass(generateAdapter = true)
internal data class MalPaging(val next: String? = null)

@JsonClass(generateAdapter = true)
internal data class MalAnimeNode(
    val id: Int,
    val title: String,
    @Json(name = "alternative_titles") val alternativeTitles: MalTitles? = null,
    @Json(name = "start_date") val startDate: String? = null,
    @Json(name = "media_type") val mediaType: String? = null,
    val mean: Double? = null,
    val nsfw: String? = null,
    @Json(name = "num_episodes") val numEpisodes: Int? = null
)

@JsonClass(generateAdapter = true)
internal data class MalTitles(
    val en: String? = null,
    val ja: String? = null,
    val synonyms: List<String> = emptyList()
)

/** An isolated TMDB search endpoint, because existing CloudStream search DTOs are not artwork models. */
internal interface MalTmdbSearchApi {
    @GET("search/{kind}")
    suspend fun search(
        @Path("kind") kind: String,
        @Query("api_key") key: String,
        @Query("query") title: String,
        @Query("language") language: String = "en-US",
        @Query("include_adult") includeAdult: Boolean = false
    ): Response<MalTmdbSearchPage>
}

@JsonClass(generateAdapter = true)
internal data class MalTmdbSearchPage(val results: List<MalTmdbCandidate> = emptyList())

@JsonClass(generateAdapter = true)
internal data class MalTmdbCandidate(
    val id: Int,
    val title: String? = null,
    val name: String? = null,
    @Json(name = "original_title") val originalTitle: String? = null,
    @Json(name = "original_name") val originalName: String? = null,
    @Json(name = "release_date") val releaseDate: String? = null,
    @Json(name = "first_air_date") val firstAirDate: String? = null,
    @Json(name = "genre_ids") val genreIds: List<Int> = emptyList(),
    @Json(name = "origin_country") val originCountry: List<String> = emptyList(),
    @Json(name = "original_language") val originalLanguage: String? = null,
    @Json(name = "poster_path") val posterPath: String? = null,
    @Json(name = "backdrop_path") val backdropPath: String? = null,
    val adult: Boolean? = null
) {
    fun dateFor(movie: Boolean): String? = if (movie) releaseDate else firstAirDate
}
