package dev.agentwechat.litetalk.mediacache

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL

/**
 * Pure JVM decisions shared by the bounded remote-image pipeline:
 * URL admission, power-of-two sample-size calculation, bounded stream reads and
 * a byte-budgeted LRU. Kept free of Android classes so host unit tests can cover
 * the rejection/eviction boundaries without Robolectric.
 */
internal object BoundedRemoteImages {
    const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 10_000
    const val MAX_CONSECUTIVE_ZERO_READS = 64
    const val MAX_REDIRECT_HOPS = 5

    /**
     * Only https with a non-empty host is fetchable. With [upgradeHttp], a plain
     * http URL is rewritten to https (matching iOS artwork/media behavior) and
     * anything else is still rejected. Whitespace/control characters are refused
     * before URI parsing so malformed inputs fail closed.
     */
    fun httpsUrl(raw: String?, upgradeHttp: Boolean = false): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.any { it.isWhitespace() || it.isISOControl() }) return null
        val parsed = runCatching { URL(text) }.getOrNull() ?: return null
        val scheme = parsed.protocol?.lowercase() ?: return null
        if (parsed.host.isNullOrBlank()) return null
        if (scheme == "https") return text
        if (scheme == "http" && upgradeHttp) return "https" + text.substring(4)
        return null
    }

    /**
     * Resolve one redirect hop against [currentUrl]. Every hop must stay HTTPS
     * with a non-empty host and no user-info; relative locations are allowed.
     * Returns null for blank/control/whitespace locations, https→http downgrade,
     * missing hosts, or non-standard/blocked targets.
     */
    fun redirectTarget(currentUrl: String, location: String?): String? {
        val raw = location.orEmpty()
        if (raw.isEmpty() || raw.any { it.isWhitespace() || it.isISOControl() }) return null
        val resolved = runCatching { URL(URL(currentUrl), raw) }.getOrNull() ?: return null
        if (!resolved.protocol.equals("https", ignoreCase = true)) return null
        if (resolved.host.isNullOrBlank()) return null
        if (resolved.userInfo != null) return null
        if (resolved.port > 0 && resolved.port != 443) return null
        return resolved.toString()
    }

    /**
     * Single HTTP response snapshot consumed by [fetchBoundedWithFetcher].
     * A redirect only carries [code] + [location]; a success response carries
     * bounded [bytes].
     */
    internal data class BoundedFetchResponse(
        val code: Int,
        val location: String? = null,
        val bytes: ByteArray? = null,
    )

    /**
     * Follow HTTP redirects manually with a testable fetcher callback: the
     * initial URL and every `Location` hop must remain HTTPS with a valid host,
     * at most [MAX_REDIRECT_HOPS] redirects are followed, and the body must fit
     * within [maxBytes]. `fetcher` is used by production with
     * `HttpURLConnection` (redirects disabled) and by host tests with fakes.
     */
    fun fetchBoundedWithFetcher(
        initialUrl: String,
        maxBytes: Int,
        fetcher: (String) -> BoundedFetchResponse?,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        var current = httpsUrl(initialUrl) ?: return null
        var hops = 0
        while (true) {
            val response = fetcher(current) ?: return null
            if (response.code in 300..399 && response.code != 304) {
                if (hops >= MAX_REDIRECT_HOPS) return null
                current = redirectTarget(current, response.location) ?: return null
                hops++
                continue
            }
            if (response.code !in 200..299) return null
            val bytes = response.bytes ?: return null
            if (bytes.isEmpty() || bytes.size > maxBytes) return null
            return bytes
        }
    }

    /**
     * Largest power-of-two sample such that the decoded longest edge is at most
     * [maxEdge]. Invalid inputs return 1 (decode without sampling).
     */
    fun sampleSizeFor(width: Int, height: Int, maxEdge: Int): Int {
        if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
        val longest = maxOf(width, height)
        var sample = 1
        while (longest / sample > maxEdge) sample *= 2
        return sample
    }

    /**
     * Read at most [maxBytes] from [stream]. Returns null when the stream is empty
     * or would exceed the cap, so oversized payloads fail before reaching the
     * Bitmap decoder. The read stops as soon as the cap is crossed.
     */
    fun readBounded(
        stream: InputStream,
        maxBytes: Int,
        bufferSize: Int = 16 * 1024,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        val chunk = ByteArray(bufferSize.coerceIn(1, 64 * 1024))
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        var total = 0
        var zeroReads = 0
        while (true) {
            val read = stream.read(chunk)
            if (read < 0) break
            if (read == 0) {
                // Hostile/broken streams may return 0 forever; bound consecutive zero reads.
                zeroReads++
                if (zeroReads > MAX_CONSECUTIVE_ZERO_READS) return null
                continue
            }
            zeroReads = 0
            if (read > maxBytes - total) return null
            total += read
            out.write(chunk, 0, read)
        }
        val bytes = out.toByteArray()
        return bytes.takeIf { it.isNotEmpty() }
    }
}

/**
 * Thread-safe LRU bounded by both total value cost and entry count. Callers
 * supply [sizeOf]; the image cache uses `Bitmap.allocationByteCount`.
 */
internal class BoundedByteLruCache<K, V>(
    private val maxBytes: Int,
    private val maxEntries: Int = Int.MAX_VALUE,
    private val sizeOf: (V) -> Int,
) {
    init {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val entries = LinkedHashMap<K, V>(0, 0.75f, true)
    private var totalBytes = 0

    private fun costOf(value: V): Int = sizeOf(value).coerceAtLeast(1)

    @Synchronized
    fun get(key: K): V? = entries[key]

    /** Store [value] unless its cost alone exceeds the whole budget. */
    @Synchronized
    fun put(key: K, value: V): Boolean {
        val cost = costOf(value)
        if (cost > maxBytes) return false
        entries.remove(key)?.let { totalBytes -= costOf(it) }
        entries[key] = value
        totalBytes += cost
        evict()
        return entries[key] === value
    }

    @Synchronized
    fun remove(key: K): V? {
        val removed = entries.remove(key) ?: return null
        totalBytes -= costOf(removed)
        return removed
    }

    /** Drop least-recently-used entries until total cost is at most [limit]. */
    @Synchronized
    fun trimToBytes(limit: Int): Int {
        val target = limit.coerceAtLeast(0)
        var evicted = 0
        while (totalBytes > target && entries.isNotEmpty()) {
            val iterator = entries.entries.iterator()
            val eldest = iterator.next()
            totalBytes -= costOf(eldest.value)
            iterator.remove()
            evicted++
        }
        return evicted
    }

    private fun evict() {
        while (entries.size > maxEntries || totalBytes > maxBytes) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            val eldest = iterator.next()
            totalBytes -= costOf(eldest.value)
            iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalBytes = 0
    }

    @Synchronized
    fun sizeBytes(): Int = totalBytes

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    internal fun keysSnapshot(): List<K> = entries.keys.toList()
}
