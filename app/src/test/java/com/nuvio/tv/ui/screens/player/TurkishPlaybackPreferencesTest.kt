package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.local.AudioLanguageOption
import org.junit.Assert.*
import org.junit.Test

class TurkishPlaybackPreferencesTest {
    @Test fun prefersOriginalTurkishOnlyForDefaultAudio() {
        assertEquals(listOf("tr", "ar"), resolvePreferredAudioLanguages(AudioLanguageOption.DEVICE, null, listOf("ar"), "tr-TR"))
        assertEquals(listOf("tr"), resolvePreferredAudioLanguages(AudioLanguageOption.DEFAULT, null, listOf("en"), "tur"))
        assertEquals(listOf("ar"), resolvePreferredAudioLanguages("ar", null, listOf("en"), "tr"))
        assertEquals(listOf("en"), resolvePreferredAudioLanguages(AudioLanguageOption.DEVICE, null, listOf("en"), "ja"))
    }
    @Test fun arabicSubtitlesDefaultButExplicitChoicesWin() {
        assertEquals(listOf("ar", "en"), preferredSubtitleLanguages("en", "ar", true, "tr"))
        assertEquals(listOf("en", "ar"), preferredSubtitleLanguages("en", "ar", false, "tr"))
        assertEquals(emptyList<String>(), preferredSubtitleLanguages("none", null, true, "tr"))
        assertEquals(listOf("en"), preferredSubtitleLanguages("en", null, true, "ja"))
    }
}
