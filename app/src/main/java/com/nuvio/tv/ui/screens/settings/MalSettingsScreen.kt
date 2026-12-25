@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.local.MalSettingsDataStore.Toggle
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
fun MalSettingsContent(
    viewModel: MalSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null
) {
    val state by viewModel.settings.collectAsStateWithLifecycle()
    var showKey by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SettingsDetailHeader(
            title = stringResource(R.string.mal_title),
            subtitle = stringResource(R.string.mal_subtitle)
        )
        SettingsGroupCard(modifier = Modifier.fillMaxWidth().weight(1f)) {
            val listState = rememberLazyListState()
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = NuvioTheme.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item(key = "mal_enabled") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_enabled),
                            subtitle = stringResource(R.string.mal_enabled_subtitle),
                            checked = state.enabled,
                            onToggle = { viewModel.toggle(Toggle.ENABLED, !state.enabled) },
                            modifier = Modifier.padding(top = NuvioTheme.spacing.xxs).then(
                                if (initialFocusRequester == null) Modifier else Modifier.focusRequester(initialFocusRequester)
                            )
                        )
                    }
                    item(key = "mal_client") {
                        SettingsActionRow(
                            title = stringResource(R.string.mal_client_id),
                            subtitle = stringResource(R.string.mal_client_subtitle),
                            value = stringResource(if (state.clientId.isBlank()) R.string.mal_not_configured else R.string.mal_configured),
                            onClick = { viewModel.clearError(); showKey = true }
                        )
                    }
                    item(key = "mal_top_series") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_top_series),
                            subtitle = stringResource(if (state.configured) R.string.mal_home_row else R.string.mal_fallback_row),
                            checked = state.topSeries,
                            enabled = state.enabled,
                            onToggle = { viewModel.toggle(Toggle.TOP, !state.topSeries) }
                        )
                    }
                    item(key = "mal_airing") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_airing),
                            subtitle = stringResource(R.string.mal_home_row),
                            checked = state.airing,
                            enabled = state.configured,
                            onToggle = { viewModel.toggle(Toggle.AIRING, !state.airing) }
                        )
                    }
                    item(key = "mal_movies") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_movies),
                            subtitle = stringResource(if (state.configured) R.string.mal_home_row else R.string.mal_fallback_row),
                            checked = state.movies,
                            enabled = state.enabled,
                            onToggle = { viewModel.toggle(Toggle.MOVIES, !state.movies) }
                        )
                    }
                    item(key = "mal_artwork") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_artwork),
                            subtitle = stringResource(R.string.mal_artwork_subtitle),
                            checked = state.preferArabicArtwork,
                            enabled = state.configured,
                            onToggle = { viewModel.toggle(Toggle.ARTWORK, !state.preferArabicArtwork) }
                        )
                    }
                    item(key = "mal_synopsis") {
                        SettingsToggleRow(
                            title = stringResource(R.string.mal_synopsis),
                            subtitle = stringResource(R.string.mal_synopsis_subtitle),
                            checked = state.synopsis,
                            enabled = state.enabled,
                            onToggle = { viewModel.toggle(Toggle.SYNOPSIS, !state.synopsis) }
                        )
                    }
                }
                SettingsVerticalScrollIndicators(state = listState)
            }
        }
    }

    if (showKey) {
        MalClientIdDialog(
            currentValue = state.clientId,
            viewModel = viewModel,
            onDismiss = { viewModel.cancelValidation(); showKey = false },
            onSaved = { showKey = false }
        )
    }
}

@Composable
private fun MalClientIdDialog(
    currentValue: String,
    viewModel: MalSettingsViewModel,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    var value by remember(currentValue) { mutableStateOf(currentValue) }
    val saving by viewModel.saving.collectAsStateWithLifecycle()
    val invalid by viewModel.invalid.collectAsStateWithLifecycle()
    val inputRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.mal_client_id),
        subtitle = stringResource(R.string.mal_client_dialog),
        width = 700.dp
    ) {
        Card(
            onClick = { inputRequester.requestFocus(); keyboard?.show() },
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundElevated,
                focusedContainerColor = NuvioTheme.colors.BackgroundElevated
            ),
            scale = CardDefaults.scale(focusedScale = 1f)
        ) {
            BasicTextField(
                value = value,
                onValueChange = { value = it.take(128); viewModel.clearError() },
                modifier = Modifier.fillMaxWidth().padding(14.dp).focusRequester(inputRequester),
                singleLine = true,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { keyboard?.hide() }),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = NuvioTheme.colors.TextPrimary, textDirection = TextDirection.Content
                ),
                cursorBrush = SolidColor(NuvioTheme.colors.Primary)
            )
        }
        if (invalid) Text(
            text = stringResource(R.string.mal_invalid_client),
            color = NuvioTheme.colors.TextSecondary,
            style = MaterialTheme.typography.bodySmall
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
            Button(onClick = { viewModel.saveClientId("", onSaved) }, enabled = !saving) {
                Text(stringResource(R.string.action_clear))
            }
            Button(onClick = { viewModel.saveClientId(value, onSaved) }, enabled = !saving) {
                Text(stringResource(if (saving) R.string.action_saving else R.string.action_save))
            }
        }
    }
}
