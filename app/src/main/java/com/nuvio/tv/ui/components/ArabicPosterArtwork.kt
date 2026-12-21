package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.core.tmdb.ArabicPosterResolver
import com.nuvio.tv.core.translate.AutoTranslator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay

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
    eligible: Boolean = true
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
    var localized by remember(resolver, contentId, contentType, imdbId) {
        mutableStateOf(resolver.cached(contentId, contentType, imdbId))
    }
    LaunchedEffect(resolver, contentId, contentType, imdbId) {
        if (localized == null) {
            delay(140) // avoid unnecessary work for cards rapidly scrolled past
            localized = resolver.resolve(contentId, contentType, imdbId)
        }
    }
    return localized ?: original
}
