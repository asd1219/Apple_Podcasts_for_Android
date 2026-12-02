package com.nick.applepodcasts.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

object ArtworkLoader {

    private const val TAG = "ArtworkLoader"
    private const val MAX_ARTWORK_SIZE_PX = 512
    private const val TIMEOUT_MS = 8_000
    private const val MAX_ARTWORK_BYTES = 8 * 1024 * 1024
    private const val MAX_CACHE_KB = 6 * 1024

    private val artworkCache = object : LruCache<String, Bitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCached(url: String): Bitmap? {
        val normalized = normalizeUrl(url)
        if (normalized.isEmpty()) {
            return null
        }
        return synchronized(artworkCache) {
            artworkCache.get(normalized)
        }
    }

    suspend fun load(url: String): Bitmap? {
        val normalized = normalizeUrl(url)
        if (normalized.isEmpty()) {
            return null
        }
        getCached(normalized)?.let { return it }

        return withContext(Dispatchers.IO) {
            getCached(normalized)?.let { return@withContext it }

            var bitmap = downloadAndDecode(normalized)
            if (bitmap == null) {
                val fallbackUrl = toJpgFallbackUrl(normalized)
                if (fallbackUrl != null) {
                    bitmap = downloadAndDecode(fallbackUrl)
                }
            }
            if (bitmap != null) {
                synchronized(artworkCache) {
                    artworkCache.put(normalized, bitmap)
                }
            }
            bitmap
        }
    }

    private fun normalizeUrl(rawUrl: String): String {
        var url = rawUrl.trim()
        if (url.isEmpty()) {
            return ""
        }
        if (url.contains("mzstatic.com", ignoreCase = true)) {
            url = url
                .replace("{w}", "600")
                .replace("{h}", "600")
                .replace("{c}", "bb")
                .replace("{f}", "jpg")
        }
        return url
    }

    private fun downloadAndDecode(urlString: String): Bitmap? {
        val bytes = downloadBytes(urlString) ?: return null
        val bitmap = decodeScaledBitmap(bytes)
        if (bitmap == null) {
            Log.w(TAG, "Failed to decode artwork bitmap from: $urlString")
        }
        return bitmap
    }

    private fun toJpgFallbackUrl(url: String): String? {
        if (!url.contains("mzstatic.com", ignoreCase = true)) {
            return null
        }
        val replaced = url.replace(Regex("""\.(webp|avif)(\?.*)?$""", RegexOption.IGNORE_CASE)) { match ->
            ".jpg${match.groupValues[2]}"
        }
        return if (replaced != url) replaced else null
    }

    private fun downloadBytes(urlString: String): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotEmpty()) {
                    setRequestProperty("User-Agent", ua)
                }
                setRequestProperty("Accept", "image/jpeg, image/png, image/webp, */*")
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Artwork HTTP $code for $urlString")
                return null
            }
            val contentLength = connection.contentLengthLong
            if (contentLength > MAX_ARTWORK_BYTES) {
                Log.w(TAG, "Artwork too large ($contentLength bytes) for $urlString")
                return null
            }
            connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > MAX_ARTWORK_BYTES) {
                        Log.w(TAG, "Artwork stream exceeded limit for $urlString")
                        return null
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Artwork download error for $urlString: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun decodeScaledBitmap(bytes: ByteArray): Bitmap? {
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)

        val rawWidth = boundsOptions.outWidth
        val rawHeight = boundsOptions.outHeight
        if (rawWidth <= 0 || rawHeight <= 0) {
            return null
        }

        var sampleSize = 1
        while ((rawWidth / sampleSize) > MAX_ARTWORK_SIZE_PX * 2 ||
            (rawHeight / sampleSize) > MAX_ARTWORK_SIZE_PX * 2
        ) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            ?: return null

        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide <= MAX_ARTWORK_SIZE_PX) {
            return decoded
        }

        val scale = MAX_ARTWORK_SIZE_PX.toFloat() / maxSide.toFloat()
        val targetWidth = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true)
        if (scaled !== decoded) {
            decoded.recycle()
        }
        return scaled
    }
}
