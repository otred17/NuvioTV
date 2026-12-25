package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.core.tmdb.ArabicPosterResolver
import com.nuvio.tv.core.tmdb.arabicPosterYear
import com.nuvio.tv.core.translate.AutoTranslator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ArabicPosterEntryPoint {
    fun arabicPosterResolver(): ArabicPosterResolver
}

/**
 * UI-only choice: show the original immediately, then an Arabic TMDB poster if
 * one exists. Landscape, square, custom covers and episode stills call this
 * with eligible=false and are never replaced.
 */
@Composable
fun rememberArabicPosterUrl(
    contentId: String,
    contentType: String,
    original: String?,
    imdbId: String? = null,
    eligible: Boolean = true,
    logo: Boolean = false,
    explicitTmdbId: Int? = null,
    title: String? = null,
    releaseInfo: String? = null,
    released: String? = null,
    allowTitleLookup: Boolean = false
): String? {
    val context = LocalContext.current
    AutoTranslator.ensureInit(context)
    if (!eligible || !AutoTranslator.enabled || contentId.isBlank()) return original
    val app = context.applicationContext
    val resolver = remember(app) {
        runCatching {
            EntryPointAccessors.fromApplication(app, ArabicPosterEntryPoint::class.java).arabicPosterResolver()
        }.getOrNull()
    } ?: return original
    val year = remember(releaseInfo, released) { arabicPosterYear(releaseInfo, released) }
    var localized by remember(resolver, contentId, contentType, imdbId, logo, explicitTmdbId, title, year, allowTitleLookup) {
        mutableStateOf(resolver.cached(contentId, contentType, imdbId, logo, explicitTmdbId, title, year, allowTitleLookup))
    }
    LaunchedEffect(resolver, contentId, contentType, imdbId, logo, explicitTmdbId, title, year, allowTitleLookup) {
        if (localized == null) {
            delay(140) // avoid unnecessary work for cards rapidly scrolled past
            localized = try {
                resolver.resolve(contentId, contentType, imdbId, logo, explicitTmdbId, title, year, allowTitleLookup)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    return localized ?: original
}

@Composable
fun rememberArabicLogoUrl(contentId: String, contentType: String, original: String?): String? =
    rememberArabicPosterUrl(contentId, contentType, original, logo = true)

/** The fallback may use public catalog metadata, never private media-server
 * titles or local library content. The source URL is only used as a local gate. */
internal fun allowArabicPosterTitleLookup(sourceAddonBaseUrl: String?): Boolean {
    val uri = runCatching { java.net.URI(sourceAddonBaseUrl ?: return false) }.getOrNull() ?: return false
    if (uri.scheme?.lowercase(java.util.Locale.ROOT) !in setOf("http", "https")) return false
    val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: return false
    // A publicly named Stremio add-on, not an IP, private server, or virtual MAL catalog.
    return '.' in host && host.any { it.isLetter() } && ':' !in host &&
        !host.endsWith(".local") && !host.endsWith(".localhost") && !host.endsWith(".internal")
}
