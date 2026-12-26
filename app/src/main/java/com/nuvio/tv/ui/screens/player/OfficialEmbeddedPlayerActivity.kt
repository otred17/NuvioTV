package com.nuvio.tv.ui.screens.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.widget.Toast
import com.nuvio.tv.R
import com.nuvio.tv.data.repository.OfficialTurkishCatalog

/** An official embedded player, not a direct stream extractor. No Javascript bridge or media interception. */
class OfficialEmbeddedPlayerActivity : Activity() {
    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url == null || !OfficialTurkishCatalog.isEmbeddedUrl(url)) { finish(); return }
        window.setFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN,
            android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            val view = WebView(this)
            web = view
            setContentView(view)
            view.setBackgroundColor(android.graphics.Color.BLACK)
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mediaPlaybackRequiresUserGesture = true
            }
            view.webChromeClient = WebChromeClient()
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && !OfficialTurkishCatalog.isEmbeddedUrl(request.url.toString().substringBefore('?'))

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        Toast.makeText(this@OfficialEmbeddedPlayerActivity, R.string.official_turkish_open_failed, Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocus()
            view.loadUrl("$url?cc_load_policy=1&cc_lang_pref=ar&hl=ar&playsinline=1&fs=0",
                mapOf("Referer" to "https://$packageName/"))
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.official_turkish_open_failed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onStop() {
        super.onStop()
        // Never leave an independent web player running behind the native playback screen.
        finish()
    }

    override fun onDestroy() {
        web?.let { view ->
            view.stopLoading()
            view.loadUrl("about:blank")
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.destroy()
        }
        web = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "official-embed-url"
        fun open(context: Context, url: String): Boolean {
            if (!OfficialTurkishCatalog.isEmbeddedUrl(url)) return false
            try {
                context.startActivity(Intent(context, OfficialEmbeddedPlayerActivity::class.java)
                    .putExtra(EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: RuntimeException) {
                Toast.makeText(context, R.string.official_turkish_open_failed, Toast.LENGTH_LONG).show()
            }
            return true
        }
    }
}
