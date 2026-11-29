package com.kidslauncher.mdm.server

import android.util.Log
import com.kidslauncher.mdm.server.dto.DirectDownloadFile
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

private const val LOG_TAG = "DirectDownloader"

/**
 * Downloads a tracked app's files straight from Google Play / GitHub (server v0.25.0+) instead of
 * from the server, whose Pi Zero Wi-Fi made a 1.2 GB game take about 15 minutes. The server still
 * downloads and checks every release itself; a direct download is only installed if it's
 * byte-for-byte the server's copy (same SHA-256 and size), and anything else - no links, an error,
 * a mismatch - falls back to downloading that file from the server, as before.
 *
 * Its own plain HTTP client on purpose: the public internet, not the tailnet (no tsnet proxy),
 * and never the device's bearer token - that only ever goes to our own server.
 */
object DirectDownloader {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** Opens [file]'s link, or null (logged) if it isn't https or the source said no. */
    fun open(file: DirectDownloadFile, source: String): ResponseBody? {
        if (!isAllowedOrigin(file.url, source)) {
            Log.w(LOG_TAG, "Not an https link, skipping direct download")
            return null
        }
        var url = file.url
        repeat(MAX_REDIRECTS + 1) {
            val response = client.newCall(Request.Builder().url(url).build()).execute()
            if (response.isRedirect) {
                val next = response.header("Location")
                response.close()
                val resolved = next?.let { URI(url).resolve(it).toString() }
                if (resolved.isNullOrBlank() || !isAllowedOrigin(resolved, source)) {
                    Log.w(LOG_TAG, "Direct download redirect rejected")
                    return null
                }
                url = resolved
                return@repeat
            }
            if (!response.isSuccessful) {
                Log.w(LOG_TAG, "Direct download refused: HTTP ${response.code}")
                response.close()
                return null
            }
            return response.body
        }
        Log.w(LOG_TAG, "Direct download exceeded redirect limit")
        return null
    }

    /** True when a finished download is exactly [file]. */
    fun matches(file: DirectDownloadFile, bytes: Long, sha256: String): Boolean =
        bytes == file.size && sha256.equals(file.sha256, ignoreCase = true)

    private fun isAllowedOrigin(url: String, source: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        if (URI(url).scheme != "https") return false
        return when (source) {
            "github" -> host == "github.com" || host.endsWith(".github.com") ||
                host.endsWith(".githubusercontent.com")
            "google_play" -> host.endsWith(".google.com") || host.endsWith(".googleusercontent.com")
            else -> false
        }
    }
}

private const val MAX_REDIRECTS = 5
