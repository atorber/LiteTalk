package dev.agentwechat.litetalk.mediacache

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Build 144 Android equivalent of iOS `BoundedRemoteImageFetcher` +
 * `MusicArtworkCache`: stream bytes with a hard cap, reject oversized
 * Content-Length before reading, decode with `inJustDecodeBounds` + `inSampleSize`,
 * and retain decoded bitmaps in a pixel-byte LRU shared across remote cover and
 * thumbnail hotspots.
 */
internal object BoundedRemoteImageCache {
    const val DEFAULT_MAX_MEMORY_BYTES = 24 * 1024 * 1024
    const val DEFAULT_MAX_ENTRIES = 128
    const val DEFAULT_MAX_IMAGE_BYTES = BoundedRemoteImages.DEFAULT_MAX_BYTES
    const val DEFAULT_USER_AGENT = "LiteTalk-Android"

    private val cache = BoundedByteLruCache<String, Bitmap>(
        maxBytes = DEFAULT_MAX_MEMORY_BYTES,
        maxEntries = DEFAULT_MAX_ENTRIES,
        sizeOf = { bitmap -> bitmap.allocationByteCount.coerceAtLeast(1) },
    )

    private fun cacheKey(url: String, maxEdge: Int): String =
        "${url}\u0000${maxEdge.coerceAtLeast(1)}"

    fun cached(url: String?, maxEdge: Int, upgradeHttp: Boolean = false): Bitmap? {
        val safe = BoundedRemoteImages.httpsUrl(url, upgradeHttp) ?: return null
        return cache.get(cacheKey(safe, maxEdge))
    }

    suspend fun load(
        url: String?,
        maxEdge: Int,
        maxBytes: Int = DEFAULT_MAX_IMAGE_BYTES,
        upgradeHttp: Boolean = false,
        userAgent: String = DEFAULT_USER_AGENT,
    ): Bitmap? = withContext(Dispatchers.IO) {
        loadBlocking(url, maxEdge, maxBytes, upgradeHttp, userAgent)
    }

    /** Blocking variant for callers that already run on a background dispatcher. */
    fun loadBlocking(
        url: String?,
        maxEdge: Int,
        maxBytes: Int = DEFAULT_MAX_IMAGE_BYTES,
        upgradeHttp: Boolean = false,
        userAgent: String = DEFAULT_USER_AGENT,
    ): Bitmap? {
        val safe = BoundedRemoteImages.httpsUrl(url, upgradeHttp) ?: return null
        if (maxBytes <= 0 || maxEdge <= 0) return null
        val key = cacheKey(safe, maxEdge)
        cache.get(key)?.let { return it }
        val bytes = fetchBounded(safe, maxBytes, userAgent) ?: return null
        val bitmap = decodeDownsampled(bytes, maxEdge) ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * Fetch bytes with a bounded stream. Redirects are followed manually up to
     * [BoundedRemoteImages.MAX_REDIRECT_HOPS], and every hop is re-validated as
     * HTTPS with a non-empty host (https→http downgrade is refused).
     */
    fun fetchBounded(
        url: String,
        maxBytes: Int,
        userAgent: String = DEFAULT_USER_AGENT,
        connectTimeoutMs: Int = BoundedRemoteImages.CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = BoundedRemoteImages.READ_TIMEOUT_MS,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        var current = BoundedRemoteImages.httpsUrl(url) ?: return null
        var hops = 0
        while (true) {
            val connection = try {
                URL(current).openConnection() as? HttpURLConnection
            } catch (_: Exception) {
                null
            } ?: return null
            var nextLocation: String? = null
            var sawRedirect = false
            val bytes = try {
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "image/*")
                connection.setRequestProperty("User-Agent", userAgent)
                val code = connection.responseCode
                when {
                    code in 300..399 && code != 304 -> {
                        sawRedirect = true
                        nextLocation = connection.getHeaderField("Location")
                        null
                    }
                    code !in 200..299 -> null
                    connection.contentLengthLong > maxBytes -> null
                    else -> connection.inputStream.use { stream ->
                        BoundedRemoteImages.readBounded(stream, maxBytes)
                    }
                }
            } catch (_: Exception) {
                null
            } finally {
                connection.disconnect()
            }
            if (sawRedirect) {
                if (hops >= BoundedRemoteImages.MAX_REDIRECT_HOPS) return null
                current = BoundedRemoteImages.redirectTarget(current, nextLocation) ?: return null
                hops++
                continue
            }
            return bytes
        }
    }

    /** Decode with bounds-only preflight and a power-of-two sample target. */
    fun decodeDownsampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
        if (bytes.isEmpty() || maxEdge <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = BoundedRemoteImages.sampleSizeFor(bounds.outWidth, bounds.outHeight, maxEdge)
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }.getOrNull()
    }

    fun clear() = cache.clear()

    fun trimToBytes(limit: Int): Int = cache.trimToBytes(limit)
}
