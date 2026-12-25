package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.mal.MalCatalogService
import com.nuvio.tv.data.local.MalSettingsDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MalSettingsViewModel @Inject constructor(
    private val store: MalSettingsDataStore,
    private val catalog: MalCatalogService
) : ViewModel() {
    val settings = store.settings
    private val _saving = MutableStateFlow(false)
    val saving = _saving.asStateFlow()
    private val _invalid = MutableStateFlow(false)
    val invalid = _invalid.asStateFlow()
    private var validationJob: Job? = null

    fun toggle(toggle: MalSettingsDataStore.Toggle, value: Boolean) {
        viewModelScope.launch { store.setToggle(toggle, value) }
    }

    fun clearError() { _invalid.value = false }

    fun cancelValidation() {
        validationJob?.cancel()
        validationJob = null
        _saving.value = false
        _invalid.value = false
    }

    fun saveClientId(value: String, onSaved: () -> Unit) {
        if (_saving.value) return
        val profile = store.activeProfileId()
        val key = value.trim()
        validationJob = viewModelScope.launch {
            _saving.value = true
            _invalid.value = false
            try {
                if (key.isEmpty() || catalog.validateClientId(key)) {
                    if (profile == store.activeProfileId()) {
                        store.setValidatedClientId(profile, key)
                        onSaved()
                    }
                } else {
                    _invalid.value = true
                }
            } finally {
                _saving.value = false
            }
        }
    }
}
