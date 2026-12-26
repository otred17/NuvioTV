package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.domain.model.Stream

/** Watch links appear immediately alongside existing providers; they never enter autoplay. */
internal object OfficialTurkishSources {
    fun sources(context: Context, type: String, id: String, season: Int?, episode: Int?): List<ServerStreamSource> {
        val match = OfficialTurkishCatalog.match(type, id, season, episode) ?: return emptyList()
        fun source(name: String, title: String, detail: String, link: String) =
            ServerStreamSource(name, false) {
                listOf(Stream(name = title, title = null, description = detail, url = null,
                    ytId = null, infoHash = null, fileIdx = null, externalUrl = link,
                    behaviorHints = null, addonName = name, addonLogo = null))
            }
        return listOf(
            source("Show TV", context.getString(R.string.official_turkish_showtv),
                context.getString(
                    if (match.exactShowTvUrl != null) R.string.official_turkish_exact
                    else R.string.official_turkish_select,
                    match.absolute
                ) + "\n" + context.getString(R.string.official_turkish_showtv_availability), match.exactShowTvUrl ?: OfficialTurkishCatalog.SHOW_TV),
            source(context.getString(R.string.official_turkish_shahid), context.getString(R.string.official_turkish_shahid),
                context.getString(R.string.official_turkish_shahid_detail) + "\n" +
                    context.getString(R.string.official_turkish_shahid_availability), OfficialTurkishCatalog.SHAHID)
        )
    }
}
