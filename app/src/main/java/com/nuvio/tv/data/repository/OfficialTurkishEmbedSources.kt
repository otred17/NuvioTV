package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.domain.model.Stream

/** Only explicitly matched videos from the verified rights holder channel; manual selection only. */
internal object OfficialTurkishEmbedSources {
    fun sources(context: Context, type: String, id: String, season: Int?, episode: Int?): List<ServerStreamSource> {
        val match = OfficialTurkishCatalog.match(type, id, season, episode) ?: return emptyList()
        val link = OfficialTurkishCatalog.embeddedUrl(match) ?: return emptyList()
        val label = context.getString(R.string.official_turkish_embed_title)
        return listOf(ServerStreamSource(label, false) {
            listOf(Stream(name = label, title = null, description = context.getString(R.string.official_turkish_embed_detail),
                url = null, ytId = null, infoHash = null, fileIdx = null, externalUrl = link,
                behaviorHints = null, addonName = label, addonLogo = null))
        })
    }
}
