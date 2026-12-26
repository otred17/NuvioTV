package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.mal.MalSettings
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MalSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profiles: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val enabled = booleanPreferencesKey("enabled")
    private val clientId = stringPreferencesKey("client_id")
    private val top = booleanPreferencesKey("top_series")
    private val airing = booleanPreferencesKey("airing")
    private val movies = booleanPreferencesKey("movies")
    private val artwork = booleanPreferencesKey("arabic_artwork")
    private val synopsis = booleanPreferencesKey("synopsis")
    private val revision = longPreferencesKey("revision")

    private fun store(profile: Int) = factory.get(profile, "mal_settings")
    fun activeProfileId(): Int = profiles.activeProfileId.value

    private fun decode(profile: Int, prefs: Preferences) = MalSettings(
        profileId = profile,
        clientId = prefs[clientId]?.takeIf { it.isNotBlank() } ?: BuildConfig.MAL_CLIENT_ID,
        enabled = prefs[enabled] ?: BuildConfig.MAL_CLIENT_ID.isNotBlank(),
        topSeries = prefs[top] ?: true,
        airing = prefs[airing] ?: true,
        movies = prefs[movies] ?: true,
        preferArabicArtwork = prefs[artwork] ?: true,
        synopsis = prefs[synopsis] ?: true,
        revision = prefs[revision] ?: 0L
    )

    val settings: StateFlow<MalSettings> = profiles.activeProfileId.flatMapLatest { profile ->
        store(profile).data.map { decode(profile, it) }
    }.stateIn(scope, SharingStarted.Eagerly, MalSettings(profileId = activeProfileId(), clientId = BuildConfig.MAL_CLIENT_ID, enabled = BuildConfig.MAL_CLIENT_ID.isNotBlank()))

    suspend fun snapshot(): MalSettings {
        val profile = activeProfileId()
        return decode(profile, store(profile).data.first())
    }

    suspend fun setValidatedClientId(profile: Int, value: String) {
        if (profile != activeProfileId()) return
        store(profile).edit { prefs ->
            prefs[clientId] = value
            if (value.isNotBlank()) prefs[enabled] = true
            prefs[revision] = (prefs[revision] ?: 0L) + 1L
        }
    }

    enum class Toggle { ENABLED, TOP, AIRING, MOVIES, ARTWORK, SYNOPSIS }

    suspend fun setToggle(toggle: Toggle, value: Boolean) {
        val profile = activeProfileId()
        val key = when (toggle) {
            Toggle.ENABLED -> enabled
            Toggle.TOP -> top
            Toggle.AIRING -> airing
            Toggle.MOVIES -> movies
            Toggle.ARTWORK -> artwork
            Toggle.SYNOPSIS -> synopsis
        }
        store(profile).edit { prefs ->
            prefs[key] = value
            prefs[revision] = (prefs[revision] ?: 0L) + 1L
        }
    }
}
