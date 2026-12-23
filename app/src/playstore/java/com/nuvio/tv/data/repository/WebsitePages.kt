package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.data.mediaserver.ServerStreamSource

internal object WebsitePages {
    @Suppress("UNUSED_PARAMETER")
    fun source(context: Context, name: String, raw: String, type: String, id: String,
               season: Int?, episode: Int?, contentId: String? = null): ServerStreamSource? = null
}
