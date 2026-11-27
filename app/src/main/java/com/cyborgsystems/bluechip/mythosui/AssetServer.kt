package com.cyborgsystems.bluechip.mythosui

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/**
 * The page is served from the APK's assets at https://appassets.androidplatform.net/
 * (a name reserved for this by Android). Nothing else loads: every other request is
 * refused, and the WebView can never navigate anywhere.
 */
class AssetServer(private val ctx: Context) : WebViewClient() {
    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val START = "https://$HOST/index.html"
    }

    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true   // no navigation, ever

    override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse {
        val u = r.url
        val path = u.path?.trimStart('/') ?: ""
        if (u.scheme != "https" || u.host != HOST || path.isEmpty() || path.contains("..")) return refuse()
        return try {
            WebResourceResponse(mime(path), if (mime(path).startsWith("text/")) "utf-8" else null, ctx.assets.open(path))
        } catch (_: Exception) { refuse() }
    }

    private fun refuse() = WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun mime(p: String) = when (p.substringAfterLast('.').lowercase()) {
        "html" -> "text/html"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }
}
