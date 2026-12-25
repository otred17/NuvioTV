package com.nuvio.tv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.core.poster.ArtworkGalleryFilter
import com.nuvio.tv.core.poster.TitleArtworkChoice
import com.nuvio.tv.core.poster.TitleArtworkCatalog
import com.nuvio.tv.core.poster.TitleArtworkSaveStatus
import com.nuvio.tv.core.poster.TitleArtworkSlot
import com.nuvio.tv.core.poster.TitleArtworkSnapshot
import com.nuvio.tv.core.poster.TitleArtworkStore
import com.nuvio.tv.core.poster.TitleArtworkTarget
import com.nuvio.tv.core.poster.artworkKey
import com.nuvio.tv.core.poster.artworkUrl
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

val LocalTitleArtwork = compositionLocalOf { TitleArtworkSnapshot() }
val LocalTitleArtworkDialog = compositionLocalOf<TitleArtworkDialogController?> { null }

data class TitleArtworkSession(val profileId: Int, val target: TitleArtworkTarget)

class TitleArtworkDialogController {
    var session by mutableStateOf<TitleArtworkSession?>(null)
        private set

    fun open(profileId: Int, target: TitleArtworkTarget) { session = TitleArtworkSession(profileId, target) }
    fun dismiss() { session = null }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TitleArtworkMenuAction(target: TitleArtworkTarget, onDismiss: () -> Unit) {
    val controller = LocalTitleArtworkDialog.current ?: return
    val profileId = LocalTitleArtwork.current.profileId
    Button(
        onClick = {
            if (profileId != null) {
                onDismiss()
                controller.open(profileId, target)
            }
        },
        enabled = profileId != null,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextPrimary
        )
    ) { Text(stringResource(R.string.title_artwork_change)) }
}

@Composable
private fun artworkSlotLabel(slot: TitleArtworkSlot): String = stringResource(when (slot) {
    TitleArtworkSlot.POSTER -> R.string.title_artwork_poster
    TitleArtworkSlot.CARD -> R.string.title_artwork_card
    TitleArtworkSlot.BACKDROP -> R.string.title_artwork_backdrop
})

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TitleArtworkDialogHost(store: TitleArtworkStore, controller: TitleArtworkDialogController) {
    val session = controller.session ?: return
    val snapshot = LocalTitleArtwork.current
    if (snapshot.profileId != session.profileId) {
        LaunchedEffect(snapshot.profileId, session) { controller.dismiss() }
        return
    }
    val scope = rememberCoroutineScope()
    var catalog by remember(session) { mutableStateOf<TitleArtworkCatalog?>(null) }
    var attempt by remember(session) { mutableStateOf(0) }
    var loadFailed by remember(session) { mutableStateOf(false) }
    var pending by remember(session) { mutableStateOf<Map<TitleArtworkSlot, String?>>(emptyMap()) }
    var slot by remember(session) { mutableStateOf(TitleArtworkSlot.POSTER) }
    var filteredPosters by remember(session, attempt) { mutableStateOf<List<TitleArtworkChoice>?>(null) }
    var filteredBackdrops by remember(session, attempt) { mutableStateOf<List<TitleArtworkChoice>?>(null) }
    var saving by remember(session) { mutableStateOf(false) }
    var saveFailed by remember(session) { mutableStateOf(false) }
    var savedStatus by remember(session) { mutableStateOf<TitleArtworkSaveStatus?>(null) }
    val firstFocus = remember(session) { FocusRequester() }
    LaunchedEffect(session) { firstFocus.requestFocus() }

    LaunchedEffect(session, attempt) {
        loadFailed = false
        catalog = null
        try {
            catalog = store.load(session.target)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    // Scan only the open image family (card and background share a single
    // filtered landscape gallery). Switching or dismissing cancels requests.
    val isPosterGallery = slot == TitleArtworkSlot.POSTER
    LaunchedEffect(session, catalog, isPosterGallery, attempt) {
        val images = catalog ?: return@LaunchedEffect
        if (if (isPosterGallery) filteredPosters != null else filteredBackdrops != null) return@LaunchedEffect
        val relevantSlots = if (isPosterGallery) listOf(TitleArtworkSlot.POSTER)
            else listOf(TitleArtworkSlot.CARD, TitleArtworkSlot.BACKDROP)
        val protectedPaths = relevantSlots.flatMap { relevant ->
            listOfNotNull(pending[relevant], snapshot.path(session.target, relevant)) +
                images.aliases.mapNotNull { snapshot.entries[artworkKey(it, relevant)] }
        }.toSet()
        val choices = if (isPosterGallery) images.posters else images.backdrops
        val filtered = try {
            ArtworkGalleryFilter.filter(choices, isPosterGallery, protectedPaths)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An interrupted CDN must not lose existing image choices.
            choices
        }
        if (isPosterGallery) filteredPosters = filtered else filteredBackdrops = filtered
    }

    NuvioDialog(
        onDismiss = { if (!saving) controller.dismiss() },
        title = stringResource(R.string.title_artwork_change),
        subtitle = session.target.title,
        width = 820.dp,
        usePlatformDefaultWidth = false,
        suppressFirstKeyUp = true,
        contentSpacing = 8.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.title_artwork_source))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            TitleArtworkSlot.entries.forEachIndexed { index, candidate ->
                Button(
                    onClick = { slot = candidate },
                    enabled = !saving,
                    modifier = Modifier.weight(1f).then(if (index == 0) Modifier.focusRequester(firstFocus) else Modifier)
                ) {
                    Text((if (slot == candidate) "✓ " else "") + artworkSlotLabel(candidate))
                }
            }
        }
        val available = catalog
        val selected = if (pending.containsKey(slot)) pending[slot] else
            available?.aliases?.firstNotNullOfOrNull { snapshot.entries[artworkKey(it, slot)] }
                ?: snapshot.path(session.target, slot)
        if (available == null) {
            Text(stringResource(if (loadFailed) R.string.title_artwork_load_error else R.string.title_artwork_loading))
            if (loadFailed) {
                Button(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.title_artwork_retry))
                }
            }
        } else {
            val choices = if (slot == TitleArtworkSlot.POSTER) filteredPosters else filteredBackdrops
            if (choices == null) Text(stringResource(R.string.title_artwork_loading))
            else if (choices.isEmpty()) Text(stringResource(R.string.title_artwork_empty))
            else {
                // The row only composes visible thumbnails, rather than loading every image.
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().height(152.dp)) {
                    items(choices, key = { it.path }) { choice ->
                        Button(
                            onClick = { pending = pending + (slot to choice.path); saveFailed = false; savedStatus = null },
                            enabled = !saving
                        ) {
                            Column {
                                AsyncImage(
                                    model = artworkUrl(choice.path, if (slot == TitleArtworkSlot.POSTER) "w185" else "w300"),
                                    contentDescription = artworkSlotLabel(slot),
                                    modifier = Modifier.size(width = if (slot == TitleArtworkSlot.POSTER) 74.dp else 156.dp, height = 110.dp),
                                    contentScale = ContentScale.Crop
                                )
                                Text(if (selected == choice.path) stringResource(R.string.title_artwork_selected)
                                    else choice.language?.uppercase() ?: stringResource(R.string.title_artwork_no_language))
                            }
                        }
                    }
                }
            }
            Button(
                onClick = { pending = pending + (slot to null); saveFailed = false; savedStatus = null },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.title_artwork_restore)) }
        }
        if (saveFailed) Text(stringResource(R.string.title_artwork_save_error))
        savedStatus?.let { status ->
            Text(stringResource(when (status) {
                TitleArtworkSaveStatus.SYNCED -> R.string.title_artwork_synced
                TitleArtworkSaveStatus.LOCAL_ONLY -> R.string.title_artwork_local
                TitleArtworkSaveStatus.SYNC_PENDING -> R.string.title_artwork_sync_pending
            }))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                enabled = available != null && pending.isNotEmpty() && !saving,
                onClick = {
                    val data = available ?: return@Button
                    saving = true
                    saveFailed = false
                    scope.launch {
                        try {
                            savedStatus = store.save(session.profileId, data, pending)
                            pending = emptyMap()
                            if (savedStatus == TitleArtworkSaveStatus.SYNCED) controller.dismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            saveFailed = true
                        } finally {
                            saving = false
                        }
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text(stringResource(if (saving) R.string.title_artwork_saving else R.string.title_artwork_save)) }
            Button(onClick = controller::dismiss, enabled = !saving, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.title_artwork_close))
            }
        }
        }
    }
}
