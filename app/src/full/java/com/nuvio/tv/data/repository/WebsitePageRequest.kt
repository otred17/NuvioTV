package com.nuvio.tv.data.repository

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A bounded, cancellable HTML request. Never performs redirects itself. */
internal object WebsitePageRequest {
    private const val MAX_BYTES = 786432L
    data class Result(val status: Int, val location: String?, val html: ByteArray?, val charset: String?)

    suspend fun fetch(client: OkHttpClient, url: HttpUrl): Result = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).header("Accept", "text/html,application/xhtml+xml").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    try {
                        val body = r.body
                        val type = body?.contentType()
                        val data = if (r.isSuccessful && body != null && type?.subtype in setOf("html", "xhtml+xml")) {
                            val source = body.source()
                            if (source.request(MAX_BYTES + 1)) null else source.readByteArray()
                        } else null
                        if (continuation.isActive) continuation.resume(Result(r.code, r.header("Location"), data, type?.charset()?.name()))
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
        })
    }
}
