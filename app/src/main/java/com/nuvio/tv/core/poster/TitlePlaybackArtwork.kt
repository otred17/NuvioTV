package com.nuvio.tv.core.poster

data class TitlePlaybackArtwork(val poster: String?, val backdrop: String?)

/** One title-level background shared by details, stream selection and the player.
 * Episode thumbnails remain separate; the selected backdrop always wins. */
fun TitleArtworkSnapshot.resolveTitlePlaybackArtwork(
    targets: List<TitleArtworkTarget>,
    fallbackPoster: String?,
    fallbackBackdrop: String?
): TitlePlaybackArtwork {
    val poster = targets.firstNotNullOfOrNull { url(it, TitleArtworkSlot.POSTER) } ?: fallbackPoster
    val backdrop = targets.firstNotNullOfOrNull { url(it, TitleArtworkSlot.BACKDROP) }
        ?: fallbackBackdrop?.takeIf { it.isNotBlank() } ?: poster
    return TitlePlaybackArtwork(poster, backdrop)
}
