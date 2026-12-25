package com.nuvio.tv.core.poster

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.ProfileSettingsSyncService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbImage
import com.nuvio.tv.data.remote.api.TmdbImagesResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import java.io.File

class TitleArtworkStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun aliasesSeparateMoviesAndSeriesAndNeverUseForeignImageUrls() {
        val target = TitleArtworkTarget("tmdb:42", "movie", imdbId = "tt12345")
        val entries = mapOf(
            artworkKey("movie|tt12345", TitleArtworkSlot.POSTER) to "/poster.jpg",
            artworkKey("movie|tmdb:42", TitleArtworkSlot.BACKDROP) to "/background.png",
            artworkKey("series|tmdb:42", TitleArtworkSlot.POSTER) to "/series.jpg"
        )
        val snapshot = TitleArtworkSnapshot(1, entries)
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", snapshot.url(target, TitleArtworkSlot.POSTER))
        assertEquals("/background.png", snapshot.path(target, TitleArtworkSlot.BACKDROP))
        assertEquals("/series.jpg", snapshot.path(TitleArtworkTarget("tmdb:42", "series"), TitleArtworkSlot.POSTER))
        assertNull(snapshot.path(target, TitleArtworkSlot.CARD))
        assertNull(artworkUrl("https://other.example/image.jpg", "w500"))
        assertNull(artworkUrl("/../picture.jpg", "w500"))
        assertNull(TitleArtworkTarget("mal:42", "series").tmdbLookupId())
    }

    @Test
    fun explicitAndTypedTmdbAliasesAreConsistentAcrossAddons() {
        val opaque = TitleArtworkTarget("addon:work", "movie", explicitTmdbId = 42)
        assertEquals("tmdb:42", opaque.tmdbLookupId())
        assertTrue(opaque.aliases().contains("movie|tmdb:42"))
        val snapshot = TitleArtworkSnapshot(1, mapOf(artworkKey("movie|tmdb:42", TitleArtworkSlot.BACKDROP) to "/chosen.jpg"))
        assertEquals("/chosen.jpg", snapshot.path(opaque, TitleArtworkSlot.BACKDROP))
        assertEquals("/chosen.jpg", snapshot.path(TitleArtworkTarget("tmdb:movie:42", "movie"), TitleArtworkSlot.BACKDROP))
        assertNull(TitleArtworkTarget("tmdb:tv:42", "movie").tmdbLookupId())
    }

    @Test
    fun tmdbSelectionPersistsIndependentlyAndIsIsolatedByProfile() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val active = MutableStateFlow(1)
            val profile = mockk<ProfileManager> {
                every { activeProfileId } returns active
                every { activeProfileReady } returns MutableStateFlow(true)
            }
            val prefs1 = PreferenceDataStoreFactory.create(scope = scope) {
                File(temp.root, "artwork1.preferences_pb")
            }
            val prefs2 = PreferenceDataStoreFactory.create(scope = scope) {
                File(temp.root, "artwork2.preferences_pb")
            }
            val factory = mockk<ProfileDataStoreFactory> {
                every { get(1, TITLE_ARTWORK_FEATURE) } returns prefs1
                every { get(2, TITLE_ARTWORK_FEATURE) } returns prefs2
                every { isProfileDeleted(any()) } returns false
            }
            val service = mockk<TmdbService> {
                every { apiKey() } returns "test-key"
                coEvery { ensureTmdbId("tt12345", "movie", null) } returns "42"
                coEvery { tmdbToImdb(42, "movie") } returns "tt12345"
            }
            val api = mockk<TmdbApi> {
                coEvery { getMovieImages(42, "test-key", null) } returns Response.success(
                    TmdbImagesResponse(
                        posters = listOf(TmdbImage("/english.jpg", "en"), TmdbImage("/arabic.jpg", "ar")),
                        backdrops = listOf(TmdbImage("/card.jpg"), TmdbImage("/background.jpg"))
                    )
                )
            }
            var signedIn = false
            val auth = mockk<AuthManager> { every { isAuthenticated } answers { signedIn } }
            val sync = mockk<ProfileSettingsSyncService> {
                coEvery { pushCurrentProfileToRemote() } returns Result.success(Unit)
            }
            fun newStore() = TitleArtworkStore(profile, factory, service, api, auth, sync)
            val store = newStore()
            val target = TitleArtworkTarget("tt12345", "movie")
            val catalog = store.load(target)
            assertEquals("/arabic.jpg", catalog.posters.first().path)
            assertTrue(catalog.aliases.contains("movie|tmdb:42"))
            assertEquals(TitleArtworkSaveStatus.LOCAL_ONLY, store.save(1, catalog, mapOf(
                TitleArtworkSlot.POSTER to "/arabic.jpg", TitleArtworkSlot.CARD to "/card.jpg", TitleArtworkSlot.BACKDROP to "/background.jpg"
            )))
            // A newly constructed store reads the persisted choices instead of relying on dialog state.
            val reloaded = withTimeout(5_000) { newStore().selections.first { it.profileId == 1 } }
            val tmdbTarget = TitleArtworkTarget("tmdb:42", "movie")
            assertEquals("/arabic.jpg", reloaded.path(tmdbTarget, TitleArtworkSlot.POSTER))
            assertEquals("/card.jpg", reloaded.path(tmdbTarget, TitleArtworkSlot.CARD))
            assertEquals("/background.jpg", reloaded.path(tmdbTarget, TitleArtworkSlot.BACKDROP))
            store.save(1, catalog, mapOf(TitleArtworkSlot.CARD to null))
            val restored = withTimeout(5_000) { newStore().selections.first { it.profileId == 1 } }
            assertNull(restored.path(target, TitleArtworkSlot.CARD))
            assertEquals("/arabic.jpg", restored.path(target, TitleArtworkSlot.POSTER))
            assertEquals("/background.jpg", restored.path(target, TitleArtworkSlot.BACKDROP))
            active.value = 2
            val other = withTimeout(5_000) { newStore().selections.first { it.profileId == 2 } }
            assertNull(other.path(target, TitleArtworkSlot.POSTER))
            assertNull(other.path(target, TitleArtworkSlot.BACKDROP))
            val refused = runCatching { store.save(1, catalog, mapOf(TitleArtworkSlot.CARD to "/card.jpg")) }
            assertTrue(refused.isFailure)
            signedIn = true
            assertEquals(TitleArtworkSaveStatus.SYNCED, store.save(2, catalog, mapOf(TitleArtworkSlot.POSTER to "/arabic.jpg")))
            coVerify(exactly = 1) { sync.pushCurrentProfileToRemote() }
        } finally {
            scope.cancel()
        }
    }
}
