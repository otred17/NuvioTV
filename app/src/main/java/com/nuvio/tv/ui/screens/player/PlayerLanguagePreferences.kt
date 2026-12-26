package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.local.AudioLanguageOption
import com.nuvio.tv.data.local.SUBTITLE_LANGUAGE_FORCED

internal fun isTurkishOriginal(language: String?): Boolean =
    language?.trim()?.lowercase(java.util.Locale.ROOT)?.substringBefore('-') in setOf("tr", "tur", "turkish", "التركية", "تركي")

internal fun resolvePreferredAudioLanguages(
    preferredAudioLanguage: String,
    secondaryPreferredAudioLanguage: String?,
    deviceLanguages: List<String>,
    contentOriginalLanguage: String? = null
): List<String> {
    fun normalize(language: String?): String? {
        val normalized = language?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when (normalized) {
            AudioLanguageOption.DEFAULT,
            AudioLanguageOption.DEVICE,
            SUBTITLE_LANGUAGE_FORCED -> null
            AudioLanguageOption.ORIGINAL -> contentOriginalLanguage?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            else -> normalized
        }
    }

    // Only when the user has not selected a specific language: Turkish originals
    // should keep their original dialogue rather than prefer a dub.
    val primary = preferredAudioLanguage.trim().lowercase()
    if (primary in setOf(AudioLanguageOption.DEFAULT, AudioLanguageOption.DEVICE) &&
        isTurkishOriginal(contentOriginalLanguage)) {
        return (listOf("tr") + listOfNotNull(normalize(secondaryPreferredAudioLanguage)) +
            if (primary == AudioLanguageOption.DEVICE) deviceLanguages.mapNotNull(::normalize) else emptyList()).distinct()
    }
    return when (primary) {
        AudioLanguageOption.DEFAULT -> listOfNotNull(
            normalize(secondaryPreferredAudioLanguage)
        ).distinct()
        AudioLanguageOption.DEVICE -> (
            deviceLanguages
            .mapNotNull(::normalize)
            + listOfNotNull(normalize(secondaryPreferredAudioLanguage))
            ).distinct()
        AudioLanguageOption.ORIGINAL -> {
            val originalLang = normalize(contentOriginalLanguage)
            if (originalLang != null) {
                listOfNotNull(
                    originalLang,
                    normalize(secondaryPreferredAudioLanguage)
                ).distinct()
            } else {
                // Fallback to device languages when original language is unknown
                (deviceLanguages
                    .mapNotNull(::normalize)
                    + listOfNotNull(normalize(secondaryPreferredAudioLanguage))
                ).distinct()
            }
        }
        else -> listOfNotNull(
            normalize(preferredAudioLanguage),
            normalize(secondaryPreferredAudioLanguage)
        ).distinct()
    }
}

internal fun preferredSubtitleLanguages(
    preferredLanguage: String, secondaryLanguage: String?, systemDefault: Boolean, contentLanguage: String?
): List<String> {
    val preferred = preferredLanguage.lowercase()
    if (preferred == "none") return emptyList()
    val secondary = secondaryLanguage?.lowercase()
    return (if (systemDefault && isTurkishOriginal(contentLanguage))
        listOfNotNull("ar", preferred, secondary) else listOfNotNull(preferred, secondary)).distinct()
}
