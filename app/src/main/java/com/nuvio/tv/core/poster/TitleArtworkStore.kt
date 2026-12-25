package com.nuvio.tv.core.poster

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.ProfileSettingsSyncService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbImage
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

const val TITLE_ARTWORK_FEATURE = "title_artwork"

enum class TitleArtworkSlot(val key: String, val imageSize: String) {
    POSTER("poster", "w500"),
    CARD("card", "w780"),
    BACKDROP("backdrop", "w1280")
}

data class TitleArtworkTarget(
    val id: String,
    val type: String,
    val title: String = "",
    val imdbId: String? = null,
    val explicitTmdbId: Int? = null
) {
    val kind: String get() = if (type.equals("movie", true) || type.equals("film", true)) "movie" else "series"

    fun aliases(tmdbId: Int? = null, resolvedImdbId: String? = null): List<String> {
        val raw = id.trim()
        val imdb = listOf(imdbId, raw.removePrefix("imdb:").substringBefore(':'), resolvedImdbId)
            .mapNotNull { it?.trim()?.lowercase()?.takeIf(IMDB_ID::matches) }
        val tmdb = tmdbId?.takeIf { it > 0 } ?: knownTmdbId()
        return (imdb.map { "$kind|$it" } +
            listOfNotNull(tmdb?.let { "$kind|tmdb:$it" }) +
            listOfNotNull(raw.takeIf { it.isNotBlank() && it.length <= 120 }?.let { "$kind|$it" }))
            .distinct()
    }

    private fun knownTmdbId(): Int? {
        val raw = id.trim()
        if (raw.startsWith("tmdb:", ignoreCase = true)) {
            val rest = raw.substringAfter(':')
            val prefix = rest.substringBefore(':').lowercase(java.util.Locale.ROOT)
            val typedKind = when (prefix) {
                "movie", "film" -> "movie"
                "tv", "series", "show" -> "series"
                else -> null
            }
            if (typedKind != null && typedKind != kind) return null
            val value = if (typedKind == null) rest.substringBefore(':') else rest.substringAfter(':').substringBefore(':')
            return value.toIntOrNull()?.takeIf { it > 0 }
        }
        return explicitTmdbId?.takeIf { it > 0 } ?: raw.toIntOrNull()?.takeIf { it > 0 }
    }

    fun tmdbLookupId(): String? {
        val candidate = id.trim()
        val imdb = sequenceOf(candidate.removePrefix("imdb:").substringBefore(':').lowercase(),
            imdbId?.trim()?.lowercase()).filterNotNull().firstOrNull(IMDB_ID::matches)
        return imdb ?: knownTmdbId()?.let { "tmdb:$it" }
    }
}

private val IMDB_ID = Regex("tt[0-9]+")
private val SAFE_IMAGE = Regex("/[a-zA-Z0-9_.-]+\\.(?:jpg|jpeg|png|webp)", RegexOption.IGNORE_CASE)
internal fun validArtworkPath(path: String?): String? = path?.takeIf(SAFE_IMAGE::matches)

fun artworkUrl(path: String?, size: String): String? =
    validArtworkPath(path)?.let { "https://image.tmdb.org/t/p/$size$it" }

data class TitleArtworkSnapshot(val profileId: Int? = null, val entries: Map<String, String> = emptyMap()) {
    fun path(target: TitleArtworkTarget, slot: TitleArtworkSlot): String? =
        target.aliases().firstNotNullOfOrNull { alias -> validArtworkPath(entries[artworkKey(alias, slot)]) }

    fun url(target: TitleArtworkTarget, slot: TitleArtworkSlot): String? = artworkUrl(path(target, slot), slot.imageSize)
}

internal fun artworkKey(alias: String, slot: TitleArtworkSlot) = "${slot.key}|$alias"

fun MetaPreview.artworkTarget() = TitleArtworkTarget(id, apiType, name, imdbId, explicitTmdbId)

fun ContinueWatchingItem.artworkTarget(): TitleArtworkTarget = when (this) {
    is ContinueWatchingItem.InProgress -> TitleArtworkTarget(progress.contentId, progress.contentType, progress.name)
    is ContinueWatchingItem.NextUp -> TitleArtworkTarget(info.contentId, info.contentType, info.name)
}

data class TitleArtworkChoice(val path: String, val language: String?)
data class TitleArtworkCatalog(
    val aliases: List<String>,
    val posters: List<TitleArtworkChoice>,
    val backdrops: List<TitleArtworkChoice>
)

enum class TitleArtworkSaveStatus { SYNCED, LOCAL_ONLY, SYNC_PENDING }

internal fun artworkChoices(images: List<TmdbImage>?, originalLanguage: String? = null): List<TitleArtworkChoice> =
    images.orEmpty().mapNotNull { image ->
        validArtworkPath(image.filePath)?.let { TitleArtworkChoice(it, image.iso6391?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf(String::isNotBlank)) }
    }.sortedBy { choice ->
        val original = originalLanguage?.trim()?.lowercase(java.util.Locale.ROOT)
        when {
            choice.language == "ar" -> 0
            choice.language == "en" -> 1
            choice.language != null && choice.language == original -> 2
            choice.language == null -> 3 // Textless artwork is language independent.
            else -> 4
        }
    }.distinctBy { it.path }

@Singleton
class TitleArtworkStore @Inject constructor(
    private val profileManager: ProfileManager,
    private val stores: ProfileDataStoreFactory,
    private val tmdbService: TmdbService,
    private val tmdbApi: TmdbApi,
    private val authManager: AuthManager,
    private val syncService: ProfileSettingsSyncService
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val selections = combine(profileManager.activeProfileReady, profileManager.activeProfileId) { ready, id ->
        id.takeIf { ready }
    }.flatMapLatest { profileId ->
        if (profileId == null) flowOf(TitleArtworkSnapshot())
        else flow {
            // Never show a different profile's artwork while switching profiles.
            emit(TitleArtworkSnapshot())
            emitAll(stores.get(profileId, TITLE_ARTWORK_FEATURE).data.map { prefs ->
                TitleArtworkSnapshot(profileId, prefs.asMap().mapNotNull { (key, value) ->
                    (value as? String)?.let(::validArtworkPath)?.let { key.name to it }
                }.toMap())
            }.catch { emit(TitleArtworkSnapshot()) })
        }
    }

    suspend fun load(target: TitleArtworkTarget): TitleArtworkCatalog = coroutineScope {
        val key = tmdbService.apiKey()
        check(key.isNotBlank()) { "TMDB key missing" }
        val lookupId = target.tmdbLookupId() ?: error("TMDB identity unavailable")
        val tmdbId = tmdbService.ensureTmdbId(lookupId, target.kind, target.imdbId)
            ?.toIntOrNull()?.takeIf { it > 0 } ?: error("TMDB identity unavailable")
        // The image endpoint categorizes translations but doesn't include the
        // work's original language. Resolve it in parallel, with a short fallback
        // deadline; a metadata outage must not block the actual artwork gallery.
        val originalLanguage = async {
            try {
                withTimeoutOrNull(2_500) {
                    val details = if (target.kind == "movie") tmdbApi.getMovieDetails(tmdbId, key, null)
                        else tmdbApi.getTvDetails(tmdbId, key, null)
                    details.body()?.takeIf { details.isSuccessful && it.id == tmdbId }?.originalLanguage
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
        }
        val imdb = async { tmdbService.tmdbToImdb(tmdbId, target.kind) }
        val response = if (target.kind == "movie") tmdbApi.getMovieImages(tmdbId, key, null)
            else tmdbApi.getTvImages(tmdbId, key, null)
        check(response.isSuccessful) { "TMDB images request failed" }
        val images = response.body() ?: error("TMDB images unavailable")
        // Store both identities so selecting on a TMDB row updates IMDb-based Continue Watching too.
        val original = originalLanguage.await()
        TitleArtworkCatalog(target.aliases(tmdbId, imdb.await()), artworkChoices(images.posters, original),
            artworkChoices(images.backdrops, original))
    }

    suspend fun save(
        profileId: Int,
        catalog: TitleArtworkCatalog,
        selections: Map<TitleArtworkSlot, String?>
    ): TitleArtworkSaveStatus {
        check(profileManager.activeProfileReady.value && profileManager.activeProfileId.value == profileId && !stores.isProfileDeleted(profileId)) {
            "Active profile changed"
        }
        check(catalog.aliases.isNotEmpty())
        // Only persist images that were actually returned by the authorized TMDB API.
        selections.forEach { (slot, path) ->
            require(path == null || (if (slot == TitleArtworkSlot.POSTER) catalog.posters else catalog.backdrops).any { it.path == path })
        }
        stores.get(profileId, TITLE_ARTWORK_FEATURE).edit { prefs ->
            selections.forEach { (slot, path) ->
                catalog.aliases.forEach { alias ->
                    val key = stringPreferencesKey(artworkKey(alias, slot))
                    if (path == null) prefs.remove(key) else prefs[key] = path
                }
            }
        }
        if (!authManager.isAuthenticated) return TitleArtworkSaveStatus.LOCAL_ONLY
        if (profileManager.activeProfileId.value != profileId) return TitleArtworkSaveStatus.SYNC_PENDING
        // Use the existing profile settings channel; the ordinary observer also retries changes.
        return if (withTimeoutOrNull(8_000) { syncService.pushCurrentProfileToRemote().isSuccess } == true) TitleArtworkSaveStatus.SYNCED
        else TitleArtworkSaveStatus.SYNC_PENDING
    }
}
