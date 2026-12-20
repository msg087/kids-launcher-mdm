package com.kidslauncher.mdm.ui.discover

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Anonymous CDN client, independent of the authenticated device API. */
internal object StoreArtwork {
    private val images = LruCache<String, Bitmap>(48)
    private val slots = Semaphore(4)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(6, TimeUnit.SECONDS).build()

    suspend fun load(address: String): Bitmap? {
        val url = address.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(url.host.endsWith(".googleusercontent.com") || url.host.endsWith(".ggpht.com"))
        ) return null
        images.get(address)?.let { return it }
        return slots.withPermit {
            withContext(Dispatchers.IO) {
                images.get(address)?.let { return@withContext it }
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        val body = response.body ?: return@use null
                        if (!response.isSuccessful || body.source().request(1_048_577L)) return@use null
                        val source = ImageDecoder.createSource(ByteBuffer.wrap(body.source().readByteArray()))
                        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                            val width = info.size.width
                            val height = info.size.height
                            require(width in 1..4096 && height in 1..4096)
                            val scale = minOf(1f, 160f / maxOf(width, height))
                            decoder.setTargetSize(maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()))
                        }.also { images.put(address, it) }
                    }
                } catch (_: java.io.IOException) { null }
                catch (_: IllegalArgumentException) { null }
            }
        }
    }
}
